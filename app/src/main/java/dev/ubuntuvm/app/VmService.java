package dev.ubuntuvm.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.LocalSocket;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class VmService extends Service {
    private static final String CHANNEL = "vm";
    private static final String EXTRA_BACKEND = "dev.ubuntuvm.app.backend";
    private static final int NOTIFICATION = 1;
    private static final long BOOT_TIMEOUT_MS = 180_000;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Connection binder = new Connection();
    private Consumer<State> observer;
    private State state = new State(Phase.IDLE, "");
    private volatile Run active;

    public enum Phase { IDLE, STARTING, READY, STOPPING, ERROR }

    public record State(Phase phase, String detail) {}

    private static final class Run {
        final VmBackend backend;
        final VmEngine engine;
        final CompletableFuture<Process> process = new CompletableFuture<>();
        final CompletableFuture<Void> stopFinished = new CompletableFuture<>();
        volatile boolean stopping;
        volatile String console = "";
        String stopReason = "";

        Run(VmBackend backend, VmEngine engine) {
            this.backend = backend;
            this.engine = engine;
        }
    }

    static Intent startIntent(Context context, VmBackend backend) {
        return new Intent(context, VmService.class).putExtra(EXTRA_BACKEND, backend.name());
    }

    public final class Connection extends Binder {
        void observe(Consumer<State> listener) {
            observer = listener;
            if (listener != null) listener.accept(state);
        }

        RfbSession.Connector desktopConnector() {
            Run run = active;
            return channel -> {
                if (run == null || active != run || run.stopping) {
                    throw new IOException("Ubuntu is no longer running.");
                }
                LocalSocket socket = run.engine.connectDesktop(channel);
                if (active == run && !run.stopping) return socket;
                if (socket != null) socket.close();
                throw new IOException("Ubuntu stopped while connecting to the desktop.");
            };
        }

        void stopGuest() {
            if (active != null) requestStop(active, "");
        }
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
        if (active == null) {
            VmBackend backend = VmBackend.fromName(intent == null ? null : intent.getStringExtra(EXTRA_BACKEND));
            Run run = new Run(backend, backend.create(getApplicationContext()));
            active = run;
            publish(Phase.STARTING, getString(R.string.vm_preparing_disk));
            startForeground(NOTIFICATION, notification(R.string.vm_notification_starting));
            new Thread(() -> boot(run), "Ubuntu virtual machine").start();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        if (active != null) active.process.thenAccept(Process::destroy);
        super.onDestroy();
    }

    private void boot(Run run) {
        String failure = "";
        boolean ready = false;
        Process process = null;
        try {
            process = run.engine.start();
            run.process.complete(process);
            main.post(() -> {
                if (active == run && !run.stopping) {
                    publish(Phase.STARTING, getString(R.string.vm_booting));
                }
            });
            main.postDelayed(() -> {
                if (active == run && state.phase() == Phase.STARTING) {
                    Log.w("UbuntuVM", "Ubuntu desktop startup timed out. Last console line: " + run.console);
                    requestStop(run, getString(R.string.vm_boot_timeout));
                }
            }, BOOT_TIMEOUT_MS);
            try (BufferedReader output = new BufferedReader(new InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = output.readLine()) != null) {
                    if (!line.trim().isEmpty()) run.console = line;
                    if (line.contains("UML VirGL")) Log.i("UbuntuVM", line);
                    if (!ready && line.contains("Ready!")) {
                        ready = true;
                        main.post(() -> {
                            if (active == run && !run.stopping) {
                                getSystemService(NotificationManager.class)
                                        .notify(NOTIFICATION, notification(R.string.vm_notification_running));
                                publish(Phase.READY, "");
                            }
                        });
                    }
                }
            }
            int exit = process.waitFor();
            if (exit != 0 || !ready) {
                failure = getString(R.string.vm_engine_exited, run.backend.name(), Integer.toString(exit));
                Log.w("UbuntuVM", failure + " Last console line: " + run.console);
            }
        } catch (IOException | InterruptedException error) {
            run.process.completeExceptionally(error);
            failure = getString(error instanceof VmEngine.StartupException startup
                    ? startup.messageId : R.string.vm_start_failed);
            Log.w("UbuntuVM", failure, error);
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
                try {
                    process.waitFor();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            run.engine.close();
            String detail = failure;
            main.post(() -> {
                if (active != run) return;
                if (run.stopping) {
                    run.stopFinished.thenRun(() -> main.post(() -> complete(run, run.stopReason)));
                } else {
                    complete(run, detail);
                }
            });
        }
    }

    private void complete(Run run, String detail) {
        if (active != run) return;
        active = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        publish(detail.isEmpty() ? Phase.IDLE : Phase.ERROR, detail);
    }

    private void requestStop(Run run, String reason) {
        if (run.stopping) return;
        run.stopping = true;
        run.stopReason = reason;
        publish(Phase.STOPPING, "");
        new Thread(() -> stop(run), "Ubuntu shutdown").start();
    }

    private void stop(Run run) {
        try {
            Process process = run.process.get();
            if (!process.isAlive()) return;
            try {
                run.engine.requestShutdown();
                if (process.waitFor(20, TimeUnit.SECONDS)) return;
            } catch (IOException ignored) {
                // The monitor may not be available during early boot.
            }
            process.destroy();
            if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly();
        } catch (ExecutionException ignored) {
            // Startup failed before creating a process.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            run.stopFinished.complete(null);
        }
    }

    private void publish(Phase phase, String detail) {
        state = new State(phase, detail);
        if (observer != null) observer.accept(state);
    }

    private Notification notification(int text) {
        PendingIntent activity = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(getApplicationInfo().loadLabel(getPackageManager()))
                .setContentText(getText(text))
                .setContentIntent(activity)
                .setOngoing(true)
                .build();
    }
}
