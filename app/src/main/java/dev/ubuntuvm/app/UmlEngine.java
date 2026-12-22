package dev.ubuntuvm.app;

import android.content.Context;
import android.net.LocalSocket;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class UmlEngine implements AutoCloseable {
    private static final String INTEGRATION_IMAGE = "integration.cpio.gz";
    private final Context context;
    private final File directory;
    private final String appsToken = UUID.randomUUID().toString().replace("-", "");
    private final String audioToken = UUID.randomUUID().toString().replace("-", "");
    private final String syncToken = UUID.randomUUID().toString().replace("-", "");
    private volatile Process supervisor;
    private MediaCodecBridge mediaCodec;

    UmlEngine(Context context) {
        this.context = context;
        directory = new File(context.getFilesDir(), "uml");
    }

    Process start(GuestRuntime.StartupCancellation startup) throws IOException {
        startup.throwIfCancelled();
        GuestRuntime.requireArm64();
        File nativeDirectory = new File(context.getApplicationInfo().nativeLibraryDir);
        File launcher = new File(nativeDirectory, "libubuntuvm-launcher.so");
        File program = new File(nativeDirectory, "libuml-supervisor.so");
        File router = new File(nativeDirectory, "libuml-network.so");
        File graphics = new File(nativeDirectory, "libuml-graphics.so");
        File kernel = new File(nativeDirectory, "libuml-kernel.so");
        File stub = new File(nativeDirectory, "libuml-stub.so");
        for (File executable : List.of(launcher, program, router, graphics, kernel, stub)) {
            if (!executable.canExecute()) {
                throw new GuestRuntime.StartupException(R.string.vm_uml_runtime_missing);
            }
        }

        Files.createDirectories(directory.toPath());
        File disk = GuestRuntime.prepareDisk(context, startup);
        stageIntegration(startup);
        startup.throwIfCancelled();
        for (String path : List.of("desktop.sock", "apps.sock", "audio.sock", "sync.sock",
                "framebuffer.sock", "window.sock",
                "virtio-gpu.sock", "vsync.shm",
                "guest/mconsole", "guest/pid")) {
            Files.deleteIfExists(directory.toPath().resolve(path));
        }

        VmConfig config = VmConfig.load(context);
        List<String> arguments = new ArrayList<>(List.of(
                launcher.getAbsolutePath(), program.getAbsolutePath(), router.getAbsolutePath(),
                graphics.getAbsolutePath(), kernel.getAbsolutePath(),
                "stub_exe=" + stub.getAbsolutePath(),
                "mem=" + config.ramMb() + "M", "ncpus=" + config.vcpus(),
                "ubd0=" + disk.getAbsolutePath(),
                "root=/dev/ubda", "rw", "initrd=" + INTEGRATION_IMAGE, "rdinit=/init",
                "seccomp=auto", "con=null", "con0=null,fd:1",
                "uml_dir=" + directory.getAbsolutePath(), "umid=guest",
                "ubuntuvm.apps_token=" + appsToken,
                "ubuntuvm.audio_token=" + audioToken,
                "ubuntuvm.sync_token=" + syncToken));
        arguments.addAll(GuestRuntime.bootParameters(context));
        if (GuestDisk.needsGrowth(disk)) arguments.add("ubuntuvm.grow_root=1");
        startup.throwIfCancelled();
        try {
            mediaCodec = new MediaCodecBridge();
            arguments.add("uml_codec_socket=" + mediaCodec.socketName());
        } catch (IOException error) {
            Log.w("UbuntuVM", "Cannot start the UML MediaCodec bridge", error);
        }
        try {
            File vsyncShm = VsyncClock.prepare(directory);
            arguments.add("uml_vsync_shm=" + vsyncShm.getAbsolutePath());
        } catch (IOException | LinkageError error) {
            Log.w("UbuntuVM", "Cannot initialize UML VSYNC sync", error);
        }
        ProcessBuilder builder = new ProcessBuilder(arguments);
        builder.directory(directory);
        builder.environment().put("TMPDIR", directory.getAbsolutePath());
        String portForwards = config.portForwardsEnv();
        if (!portForwards.isEmpty()) {
            builder.environment().put("UBUNTUVM_PORT_FORWARDS", portForwards);
        } else {
            builder.environment().remove("UBUNTUVM_PORT_FORWARDS");
        }
        builder.redirectErrorStream(true);
        supervisor = startup.launch(builder);
        return supervisor;
    }

    private void stageIntegration(GuestRuntime.StartupCancellation startup) throws IOException {
        try (InputStream input = context.getAssets().open("runtime/integration.cpioz");
             OutputStream output = Files.newOutputStream(directory.toPath().resolve(INTEGRATION_IMAGE))) {
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                startup.throwIfCancelled();
                output.write(buffer, 0, count);
            }
        }
    }

    LocalSocket connectDesktop(RfbSession.DesktopChannel channel) throws IOException {
        return switch (channel) {
            case INPUT -> GuestRuntime.connect(new File(directory, "desktop.sock"));
            case FRAMEBUFFER -> GuestRuntime.connect(new File(directory, "framebuffer.sock"),
                    LocalSocket.SOCKET_SEQPACKET);
        };
    }

    GuestApps applications() {
        return new GuestApps(new File(directory, "apps.sock"), appsToken);
    }

    LocalSocket connectAudio() throws IOException {
        return GuestRuntime.connect(new File(directory, "audio.sock"));
    }

    String audioToken() {
        return audioToken;
    }

    LocalSocket connectSync() throws IOException {
        return GuestRuntime.connect(new File(directory, "sync.sock"));
    }

    String syncToken() {
        return syncToken;
    }

    void requestShutdown() throws IOException {
        Process running = supervisor;
        if (running != null && running.isAlive()) {
            running.getOutputStream().write('q');
            running.getOutputStream().flush();
        }
    }

    void requestForceStop() throws IOException {
        Process running = supervisor;
        if (running != null && running.isAlive()) {
            running.getOutputStream().write('k');
            running.getOutputStream().flush();
        }
    }

    @Override
    public void close() {
        VsyncClock.close();
        if (mediaCodec != null) {
            mediaCodec.close();
            mediaCodec = null;
        }
        try {
            Files.deleteIfExists(directory.toPath().resolve(INTEGRATION_IMAGE));
        } catch (IOException error) {
            Log.w("UbuntuVM", "Could not remove the staged integration image", error);
        }
    }
}
