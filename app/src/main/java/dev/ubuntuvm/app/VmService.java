package dev.ubuntuvm.app;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.LocalSocket;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.EOFException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.zip.ZipException;

public final class VmService extends Service {
    private static final String CHANNEL = "vm";
    private static final int NOTIFICATION = 1;
    static final String ACTION_SHUTDOWN = "dev.ubuntuvm.app.action.SHUTDOWN";
    static final String ACTION_FORCE_STOP = "dev.ubuntuvm.app.action.FORCE_STOP";
    private static final long BOOT_TIMEOUT_MS = 180_000;
    private static final int STARTUP_LOG_LIMIT = 32_768;
    private static final String INTEGRATION_MARKER = "UbuntuVM integration ";
    private static final Pattern RESTORE_READY = Pattern.compile("(?:.*\\bwait-desktop\\.sh\\[\\d+]: )?Ready!");
    private static final long CLIPBOARD_RECONNECT_MS = 2000;
    // Allow 15 seconds for mconsole, 120 seconds for guest shutdown, and process-group cleanup.
    private static final long SHUTDOWN_WAIT_SECONDS = 140;
    private static final long FORCE_STOP_WAIT_SECONDS = 3;
    private static final int UML_SHUTDOWN_TIMEOUT_EXIT = 124; // build-uml/supervisor.c
    private static final String AUDIO_PREFS = "audio";
    private static final String PREF_AUDIO_MUTED = "muted";
    private static final String PREF_MIC_ENABLED = "microphone";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService displayRequests = Executors.newSingleThreadExecutor();
    private final Connection binder = new Connection();
    // The local binder and state publication use the main thread.
    private final Map<Consumer<State>, State> observers = new LinkedHashMap<>();
    private State state = new State(Phase.IDLE, "");
    private String startupLog = "";
    private String integrationStatus = "";
    private boolean integrationFailed;
    private volatile Run active;

    public enum Phase { IDLE, STARTING, READY, STOPPING, ERROR, MAINTENANCE }

    enum DiskOperation {
        GROW(R.string.vm_disk_growing, R.string.vm_disk_grow_queued),
        EXPORT(R.string.vm_disk_exporting, R.string.vm_disk_exported),
        RESTORE(R.string.vm_disk_restoring, R.string.vm_disk_restore_queued);

        final int working;
        final int complete;

        DiskOperation(int working, int complete) {
            this.working = working;
            this.complete = complete;
        }
    }

    static Intent diskRequest(Activity activity, DiskOperation operation, Uri document, long bytes) {
        return new Intent(activity, VmService.class).setAction(operation.name()).setData(document)
                .putExtra("bytes", bytes);
    }

    public record State(Phase phase, String detail) {}

    private static final class Run {
        final UmlEngine engine;
        final ClipboardSync clipboardSync;
        final GuestRuntime.StartupCancellation startup = new GuestRuntime.StartupCancellation();
        final CompletableFuture<Process> process = new CompletableFuture<>();
        final CompletableFuture<String> stopFinished = new CompletableFuture<>();
        volatile boolean stopping;
        volatile boolean forceStopped;
        volatile boolean rebootRequested;
        volatile String console = "";
        RfbClipboardConnection clipboard;
        AudioBridge audio;
        HostSync hostSync;
        String stopReason = "";
        // Accessed only by the display request worker.
        GuestApps.DisplayMode defaultDisplayMode;

        Run(UmlEngine engine, ClipboardSync clipboardSync) {
            this.engine = engine;
            this.clipboardSync = clipboardSync;
        }

        void closeClipboard() {
            clipboardSync.close();
            if (clipboard != null) clipboard.close();
            clipboard = null;
        }

        void closeAudio() {
            if (audio != null) audio.close();
            audio = null;
        }

        void closeHostSync() {
            if (hostSync != null) hostSync.close();
            hostSync = null;
        }
    }

    public final class Connection extends Binder {
        void addObserver(Consumer<State> listener) {
            if (observers.putIfAbsent(Objects.requireNonNull(listener), state) == null) {
                listener.accept(state);
            }
        }

        void removeObserver(Consumer<State> listener) {
            observers.remove(listener);
        }

        RfbSession.Connector desktopConnector() {
            return connectorFor(active);
        }

        void setClipboardFocused(Activity window, boolean focused) {
            Run run = active;
            if (run != null && state.phase() == Phase.READY) {
                run.clipboardSync.setFocused(window, focused);
            }
        }

        void attachClipboard(RfbClipboard clipboard) {
            Run run = active;
            if (run != null && state.phase() == Phase.READY) run.clipboardSync.attach(clipboard);
        }

        void detachClipboard(RfbClipboard clipboard) {
            Run run = active;
            if (run != null) run.clipboardSync.detach(clipboard);
        }

        GuestApps applications() {
            Run run = active;
            return run != null && state.phase() == Phase.READY && !run.stopping
                    ? run.engine.applications() : null;
        }

        void loadDisplayModes(Consumer<GuestApps.DisplayState> callback) {
            requestDisplay(run -> run.engine.applications().displayModes(), callback);
        }

        void applyDisplayMode(GuestApps.DisplayMode mode, Consumer<Boolean> callback) {
            requestDisplay(run -> {
                GuestApps apps = run.engine.applications();
                if (run.defaultDisplayMode == null && mode != null) {
                    run.defaultDisplayMode = apps.displayModes().current();
                }
                GuestApps.DisplayMode target = mode == null ? run.defaultDisplayMode : mode;
                if (target != null) apps.setDisplayMode(target);
                if (mode == null) run.defaultDisplayMode = null;
                return true;
            }, callback);
        }

        String startupLog() {
            return startupLog;
        }

        String integrationStatus() {
            return integrationStatus;
        }

        void stopGuest() {
            if (active != null) requestStop(active, "");
        }

        void rebootGuest() {
            Run run = active;
            if (run != null) requestStop(run, "", true);
        }

        void forceStopGuest() {
            if (active != null) requestForceStop(active);
        }

        boolean isAudioMuted() {
            return audioPreferences().getBoolean(PREF_AUDIO_MUTED, false);
        }

        void setAudioMuted(boolean muted) {
            audioPreferences().edit().putBoolean(PREF_AUDIO_MUTED, muted).apply();
            Run run = active;
            if (run != null && run.audio != null) run.audio.setOutputMuted(muted);
        }

        boolean isMicrophoneEnabled() {
            Run run = active;
            if (run != null && run.audio != null) return run.audio.isMicrophoneEnabled();
            return audioPreferences().getBoolean(PREF_MIC_ENABLED, false)
                    && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        }

        boolean setMicrophoneEnabled(boolean enabled) {
            if (enabled) {
                if (active == null || state.phase() != Phase.READY
                        || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        audioPreferences().edit().putBoolean(PREF_MIC_ENABLED, false).apply();
                    }
                    return false;
                }
            }
            boolean applied = !enabled || updateForeground(R.string.vm_notification_running, true);
            boolean finalState = enabled && applied;
            if (!finalState && active != null && state.phase() == Phase.READY) {
                updateForeground(R.string.vm_notification_running, false);
            }
            audioPreferences().edit().putBoolean(PREF_MIC_ENABLED, finalState).apply();
            Run run = active;
            if (run != null && run.audio != null) run.audio.setMicrophoneEnabled(finalState);
            return finalState == enabled;
        }
    }

    @FunctionalInterface
    private interface DisplayRequest<T> {
        T execute(Run run) throws IOException;
    }

    private <T> void requestDisplay(DisplayRequest<T> request, Consumer<T> callback) {
        Run run = active;
        if (run == null || run.stopping || state.phase() != Phase.READY) {
            callback.accept(null);
            return;
        }
        displayRequests.execute(() -> {
            if (run != active || run.stopping) return;
            T result = null;
            try {
                result = request.execute(run);
            } catch (IOException error) {
                Log.w("UbuntuVM", "Unable to configure the Ubuntu display", error);
            }
            T completed = result;
            main.post(() -> {
                if (run == active && !run.stopping && state.phase() == Phase.READY) callback.accept(completed);
            });
        });
    }

    private RfbSession.Connector connectorFor(Run run) {
        return channel -> {
            if (run == null || active != run || run.stopping) {
                throw new IOException("Ubuntu is no longer running.");
            }
            LocalSocket socket = run.engine.connectDesktop(channel);
            if (active == run && !run.stopping) return socket;
            socket.close();
            throw new IOException("Ubuntu stopped while connecting to the desktop.");
        };
    }

    private SharedPreferences audioPreferences() {
        return getSharedPreferences(AUDIO_PREFS, MODE_PRIVATE);
    }

    private boolean updateForeground(int text, boolean includeMicrophone) {
        Notification built = notification(text);
        if (Build.VERSION.SDK_INT >= 34) {
            int base = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
            if (includeMicrophone
                    && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                try {
                    startForeground(NOTIFICATION, built, base | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
                    return true;
                } catch (SecurityException | IllegalStateException error) {
                    Log.w("UbuntuVM", "Cannot elevate foreground service for microphone", error);
                    try {
                        startForeground(NOTIFICATION, built, base);
                    } catch (SecurityException | IllegalStateException ignored) {
                    }
                    return false;
                }
            }
            startForeground(NOTIFICATION, built, base);
            return !includeMicrophone;
        }
        if (includeMicrophone
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            try {
                startForeground(NOTIFICATION, built, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
                return true;
            } catch (SecurityException | IllegalStateException error) {
                Log.w("UbuntuVM", "Cannot start microphone foreground service", error);
                try {
                    startForeground(NOTIFICATION, built);
                } catch (SecurityException | IllegalStateException ignored) {
                }
                return false;
            }
        }
        startForeground(NOTIFICATION, built);
        return !includeMicrophone;
    }

    private void handleCaptureError(Run run) {
        if (active != run || run.stopping) return;
        audioPreferences().edit().putBoolean(PREF_MIC_ENABLED, false).apply();
        if (run.audio != null) run.audio.setMicrophoneEnabled(false);
        if (state.phase() == Phase.READY) {
            updateForeground(R.string.vm_notification_running, false);
        }
    }

    private void handleBecomingNoisy(Run run) {
        if (active != run || run.stopping) return;
        binder.setAudioMuted(true);
    }

    private void openAudio(Run run) {
        run.closeAudio();
        AudioBridge bridge = new AudioBridge(this, () -> {
            if (active != run || run.stopping) {
                throw new IOException("Ubuntu is no longer running.");
            }
            LocalSocket socket = run.engine.connectAudio();
            if (active == run && !run.stopping) return socket;
            socket.close();
            throw new IOException("Ubuntu stopped while connecting audio.");
        }, run.engine.audioToken(), () -> main.post(() -> handleCaptureError(run)),
                () -> main.post(() -> handleBecomingNoisy(run)));
        SharedPreferences prefs = audioPreferences();
        bridge.setOutputMuted(prefs.getBoolean(PREF_AUDIO_MUTED, false));
        boolean wantMic = prefs.getBoolean(PREF_MIC_ENABLED, false)
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        if (wantMic) {
            boolean elevated = updateForeground(R.string.vm_notification_running, true);
            bridge.setMicrophoneEnabled(elevated);
            if (!elevated) prefs.edit().putBoolean(PREF_MIC_ENABLED, false).apply();
        }
        run.audio = bridge;
        bridge.start();
    }

    private void openHostSync(Run run) {
        run.closeHostSync();
        HostSync sync = new HostSync(this, () -> {
            if (active != run || run.stopping) {
                throw new IOException("Ubuntu is no longer running.");
            }
            LocalSocket socket = run.engine.connectSync();
            if (active == run && !run.stopping) return socket;
            socket.close();
            throw new IOException("Ubuntu stopped while connecting host sync.");
        }, run.engine.syncToken());
        run.hostSync = sync;
        sync.start();
    }

    private void openClipboard(Run run) {
        // Keep one connection per guest across Activity stops and recreation.
        if (run.clipboard != null) run.clipboardSync.detach(run.clipboard.clipboard());
        RfbClipboardConnection connection = new RfbClipboardConnection();
        run.clipboard = connection;
        run.clipboardSync.attach(connection.clipboard());
        connection.start(connectorFor(run), () -> main.postDelayed(() -> {
            if (active == run && !run.stopping && run.clipboard == connection) openClipboard(run);
        }, CLIPBOARD_RECONNECT_MS));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, getText(R.string.vm_notification_channel),
                        NotificationManager.IMPORTANCE_LOW));
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_SHUTDOWN.equals(action)) {
            if (active != null) requestStop(active, "");
            else if (state.phase() != Phase.MAINTENANCE) stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (ACTION_FORCE_STOP.equals(action)) {
            if (active != null) requestForceStop(active);
            else if (state.phase() != Phase.MAINTENANCE) stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (action != null) {
            DiskOperation operation;
            try {
                operation = DiskOperation.valueOf(action);
            } catch (IllegalArgumentException ignored) {
                if (active == null && state.phase() != Phase.MAINTENANCE) stopSelf(startId);
                return START_NOT_STICKY;
            }
            if (active != null || state.phase() == Phase.MAINTENANCE) {
                Toast.makeText(this, R.string.vm_disk_requires_shutdown, Toast.LENGTH_LONG).show();
            } else {
                maintainDisk(operation, intent.getData(), intent.getLongExtra("bytes", 0));
            }
            return START_NOT_STICKY;
        }
        if (state.phase() == Phase.MAINTENANCE) return START_NOT_STICKY;
        if (active == null) {
            startNewRun();
        }
        return START_NOT_STICKY;
    }

    private void startNewRun() {
        Run run = new Run(new UmlEngine(getApplicationContext()), new ClipboardSync(this, main));
        active = run;
        startupLog = "";
        integrationStatus = getString(R.string.vm_integration_unknown);
        integrationFailed = false;
        publish(Phase.STARTING, getString(R.string.vm_preparing_disk));
        updateForeground(R.string.vm_notification_starting, false);
        new Thread(() -> boot(run), "Ubuntu virtual machine").start();
    }

    private void maintainDisk(DiskOperation operation, Uri document, long bytes) {
        updateForeground(operation.working, false);
        publish(Phase.MAINTENANCE, getString(operation.working));
        new Thread(() -> {
            int message = operation.complete;
            try {
                switch (operation) {
                    case GROW -> GuestDisk.grow(this, bytes);
                    case EXPORT -> GuestDisk.exportImage(this, document);
                    case RESTORE -> GuestDisk.restore(this, document);
                }
            } catch (GuestDisk.InvalidImage | EOFException | ZipException error) {
                Log.w("UbuntuVM", "Invalid Ubuntu disk image", error);
                message = R.string.vm_disk_invalid_image;
            } catch (IOException | RuntimeException error) {
                Log.w("UbuntuVM", "Disk operation failed: " + operation, error);
                message = R.string.vm_disk_operation_failed;
            }
            String detail = getString(message);
            main.post(() -> {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
                publish(Phase.IDLE, detail);
            });
        }, "Ubuntu disk maintenance").start();
    }

    @Override
    public void onDestroy() {
        Run run = active;
        if (run != null) run.startup.cancel();
        observers.clear();
        displayRequests.shutdownNow();
        if (run != null) {
            run.closeClipboard();
            run.closeAudio();
            run.closeHostSync();
            if (!run.stopping) run.process.thenAccept(Process::destroy);
        }
        super.onDestroy();
    }

    private void boot(Run run) {
        String failure = "";
        boolean ready = false;
        boolean restoring = false;
        boolean restoreIntegrationChecked = false;
        Process process = null;
        StringBuilder log = new StringBuilder();
        Runnable timeout = () -> {
            if (active == run && state.phase() == Phase.STARTING) {
                Log.w("UbuntuVM", "Ubuntu startup timed out. Last console line: " + run.console);
                requestStop(run, getString(R.string.vm_boot_timeout));
            }
        };
        try {
            run.startup.throwIfCancelled();
            restoring = GuestDisk.beginRestore(this);
            process = run.engine.start(run.startup);
            run.process.complete(process);
            main.post(() -> {
                if (active == run && !run.stopping) {
                    publish(Phase.STARTING, getString(R.string.vm_booting));
                }
            });
            main.postDelayed(timeout, BOOT_TIMEOUT_MS);
            try (BufferedReader output = new BufferedReader(new InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = output.readLine()) != null) {
                    if (!line.trim().isEmpty()) run.console = line;
                    if (line.contains("UML VirGL")) Log.i("UbuntuVM", line);
                    if (!ready) {
                        log.append(line).append('\n');
                        if (log.length() > STARTUP_LOG_LIMIT) {
                            log.delete(0, log.length() - STARTUP_LOG_LIMIT);
                        }
                        if (line.startsWith(INTEGRATION_MARKER)) {
                            String event = line.substring(INTEGRATION_MARKER.length());
                            main.post(() -> handleIntegrationEvent(run, event, timeout));
                            if (restoring) {
                                if (event.equals("failed") || event.equals("boot-failed")) {
                                    throw new IOException(line);
                                }
                                // Legacy Xfce disks use their existing desktop integration.
                                if (event.startsWith("installed ") || event.equals("unsupported")) {
                                    restoreIntegrationChecked = true;
                                }
                            }
                        }
                        if (line.equals("UbuntuVM disk growing")) {
                            main.post(() -> {
                                if (active == run && !run.stopping) {
                                    publish(Phase.STARTING, getString(R.string.vm_disk_growing));
                                    main.removeCallbacks(timeout);
                                    main.postDelayed(timeout, BOOT_TIMEOUT_MS);
                                }
                            });
                        } else if (line.equals("UbuntuVM disk grow-failed")) {
                            main.post(() -> Toast.makeText(this, R.string.vm_disk_guest_grow_failed,
                                    Toast.LENGTH_LONG).show());
                        }
                    }
                    if (!ready && (restoring ? restoreIntegrationChecked && RESTORE_READY.matcher(line).matches()
                            : line.contains("Ready!"))) {
                        if (restoring) {
                            synchronized (run.startup) {
                                run.startup.throwIfCancelled();
                                GuestDisk.commitRestore(this);
                            }
                        }
                        ready = true;
                        boolean restored = restoring;
                        String bootLog = log.toString();
                        main.post(() -> {
                            if (active == run && !run.stopping) {
                                main.removeCallbacks(timeout);
                                startupLog = bootLog;
                                publish(Phase.READY, "");
                                updateForeground(R.string.vm_notification_running, false);
                                openClipboard(run);
                                openAudio(run);
                                openHostSync(run);
                                if (restored) {
                                    Toast.makeText(this, R.string.vm_disk_restored, Toast.LENGTH_LONG).show();
                                } else if (integrationFailed) {
                                    Toast.makeText(this, integrationStatus, Toast.LENGTH_LONG).show();
                                }
                            }
                        });
                    }
                }
            }
            int exit = process.waitFor();
            if (exit != 0 || !ready) {
                failure = getString(R.string.vm_engine_exited, exit);
                Log.w("UbuntuVM", failure + " Last console line: " + run.console);
            }
        } catch (GuestRuntime.StartupCancelledException cancelled) {
            run.process.completeExceptionally(cancelled);
        } catch (IOException | InterruptedException error) {
            run.process.completeExceptionally(error);
            failure = getString(error instanceof GuestRuntime.StartupException startup
                    ? startup.messageId : R.string.vm_start_failed);
            log.append(failure).append('\n').append(error);
            Log.w("UbuntuVM", failure, error);
        } finally {
            if (process != null && process.isAlive()) {
                if (!run.stopping) process.destroy();
                try {
                    process.waitFor();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            run.engine.close();
            boolean failedRestore = restoring && !ready;
            if (failedRestore) {
                try {
                    GuestDisk.rollbackRestore(this);
                    failure = getString(R.string.vm_disk_restore_failed);
                } catch (IOException error) {
                    failure = getString(R.string.vm_disk_restore_rollback_failed);
                    log.append(failure).append('\n').append(error);
                    Log.w("UbuntuVM", failure, error);
                }
            }
            String detail = failure;
            String bootLog = log.toString();
            main.post(() -> {
                main.removeCallbacks(timeout);
                if (active != run) return;
                startupLog = bootLog;
                if (run.stopping) {
                    run.stopFinished.thenAccept(shutdownDetail -> main.post(() -> {
                        String reason = failedRestore ? detail : run.stopReason;
                        if (reason.isEmpty()) reason = shutdownDetail;
                        if (reason.isEmpty() && run.process.isCompletedExceptionally()) reason = detail;
                        complete(run, reason);
                    }));
                } else {
                    complete(run, detail);
                }
            });
        }
    }

    private void handleIntegrationEvent(Run run, String event, Runnable timeout) {
        if (active != run || run.stopping || state.phase() != Phase.STARTING) return;
        if (event.startsWith("applying ")) {
            publish(Phase.STARTING, getString(R.string.vm_integration_applying));
        } else if (event.equals("desktop")) {
            publish(Phase.STARTING, getString(R.string.vm_starting_desktop));
        } else if (event.startsWith("installed ")) {
            integrationStatus = getString(R.string.vm_integration_installed, event.substring(10));
            return;
        } else if (event.equals("failed") || event.equals("boot-failed")) {
            integrationStatus = getString(R.string.vm_integration_failed);
            integrationFailed = true;
            return;
        } else if (event.equals("unsupported")) {
            integrationStatus = getString(R.string.vm_integration_unsupported);
            return;
        } else {
            return;
        }
        main.removeCallbacks(timeout);
        main.postDelayed(timeout, BOOT_TIMEOUT_MS);
    }

    private void complete(Run run, String detail) {
        if (active != run) return;
        run.closeClipboard();
        run.closeAudio();
        run.closeHostSync();
        boolean reboot = run.rebootRequested && detail.isEmpty() && !run.forceStopped;
        active = null;
        if (reboot) {
            startNewRun();
            return;
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        publish(detail.isEmpty() ? Phase.IDLE : Phase.ERROR, detail);
    }

    private void requestStop(Run run, String reason) {
        requestStop(run, reason, false);
    }

    private void requestStop(Run run, String reason, boolean reboot) {
        synchronized (run.startup) {
            if (run.stopping) return;
            run.startup.cancel();
            run.stopReason = reason;
            run.rebootRequested = reboot;
            run.stopping = true;
        }
        run.closeClipboard();
        run.closeAudio();
        run.closeHostSync();
        publish(Phase.STOPPING, "");
        updateForeground(R.string.vm_stopping, false);
        new Thread(() -> stop(run), "Ubuntu shutdown").start();
    }

    private void requestForceStop(Run run) {
        boolean alreadyStopping;
        synchronized (run.startup) {
            run.startup.cancel();
            run.forceStopped = true;
            run.rebootRequested = false;
            run.stopReason = "";
            alreadyStopping = run.stopping;
            run.stopping = true;
        }
        run.closeClipboard();
        run.closeAudio();
        run.closeHostSync();
        publish(Phase.STOPPING, "");
        updateForeground(R.string.vm_stopping, false);
        new Thread(() -> forceStop(run, alreadyStopping), "Ubuntu force stop").start();
    }

    private void forceStop(Run run, boolean alreadyStopping) {
        try {
            Process process = run.process.get();
            if (process.isAlive()) {
                try {
                    run.engine.requestForceStop();
                } catch (IOException error) {
                    Log.w("UbuntuVM", "Could not send UML supervisor force-stop command", error);
                    process.destroyForcibly();
                }
                if (!process.waitFor(FORCE_STOP_WAIT_SECONDS, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(FORCE_STOP_WAIT_SECONDS, TimeUnit.SECONDS);
                }
            }
        } catch (ExecutionException ignored) {
            // Startup failed before creating a process.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            if (!alreadyStopping) run.stopFinished.complete("");
        }
    }

    private void stop(Run run) {
        String detail = "";
        try {
            Process process = run.process.get();
            if (process.isAlive()) {
                try {
                    run.engine.requestShutdown();
                } catch (IOException error) {
                    Log.w("UbuntuVM", "Could not send the UML supervisor shutdown command", error);
                    process.destroy();
                }
                if (!process.waitFor(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                    // SIGTERM can start a fresh supervisor shutdown deadline.
                    process.destroy();
                    if (!process.waitFor(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                        detail = getString(R.string.vm_shutdown_failed);
                        process.destroyForcibly();
                        return;
                    }
                }
            }
            if (!run.forceStopped) {
                int exit = process.exitValue();
                if (exit == UML_SHUTDOWN_TIMEOUT_EXIT) {
                    detail = getString(R.string.vm_shutdown_forced);
                } else if (exit != 0) {
                    detail = getString(R.string.vm_shutdown_exited, exit);
                }
            }
        } catch (ExecutionException ignored) {
            // The boot worker reports any startup error before creating a process.
        } catch (InterruptedException interrupted) {
            if (!run.forceStopped) detail = getString(R.string.vm_shutdown_failed);
            Thread.currentThread().interrupt();
        } finally {
            if (!detail.isEmpty()) Log.w("UbuntuVM", detail);
            run.stopFinished.complete(detail);
        }
    }

    private void publish(Phase phase, String detail) {
        State published = new State(phase, detail);
        state = published;
        for (Consumer<State> listener : new ArrayList<>(observers.keySet())) {
            if (state != published) return;
            // A listener may have left or already received this state on joining again.
            State delivered = observers.get(listener);
            if (delivered != null && delivered != published) {
                observers.put(listener, published);
                listener.accept(published);
            }
        }
    }

    private Notification notification(int text) {
        PendingIntent activity = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(getApplicationInfo().loadLabel(getPackageManager()))
                .setContentText(getText(text))
                .setContentIntent(activity)
                .setOngoing(true);
        Phase currentPhase = state.phase();
        if (currentPhase == Phase.READY || currentPhase == Phase.STARTING) {
            builder.addAction(new Notification.Action.Builder(
                    null, getText(R.string.vm_notification_open), activity).build());
            PendingIntent shutdown = PendingIntent.getService(this, 1,
                    new Intent(this, VmService.class).setAction(ACTION_SHUTDOWN),
                    PendingIntent.FLAG_IMMUTABLE);
            builder.addAction(new Notification.Action.Builder(
                    null, getText(R.string.vm_shutdown), shutdown).build());
        } else if (currentPhase == Phase.STOPPING) {
            PendingIntent forceStop = PendingIntent.getService(this, 2,
                    new Intent(this, VmService.class).setAction(ACTION_FORCE_STOP),
                    PendingIntent.FLAG_IMMUTABLE);
            builder.addAction(new Notification.Action.Builder(
                    null, getText(R.string.vm_force_stop), forceStop).build());
        }
        return builder.build();
    }
}
