package dev.ubuntuvm.app;

import android.content.Context;
import android.net.LocalSocket;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

final class UmlEngine implements VmEngine {
    private final Context context;
    private final File directory;
    private Process supervisor;
    private MediaCodecBridge mediaCodec;

    UmlEngine(Context context) {
        this.context = context;
        directory = new File(context.getFilesDir(), "uml");
    }

    @Override
    public Process start() throws IOException {
        GuestRuntime.requireArm64();
        File nativeDirectory = new File(context.getApplicationInfo().nativeLibraryDir);
        File launcher = new File(nativeDirectory, "libubuntuvm-launcher.so");
        File program = new File(nativeDirectory, "libuml-supervisor.so");
        File router = new File(nativeDirectory, "libqemu-system-aarch64.so");
        File kernel = new File(nativeDirectory, "libuml-kernel.so");
        File stub = new File(nativeDirectory, "libuml-stub.so");
        for (File executable : List.of(launcher, program, router, kernel, stub)) {
            if (!executable.canExecute()) throw new StartupException(R.string.vm_uml_runtime_missing);
        }

        Files.createDirectories(directory.toPath());
        File disk = GuestRuntime.prepareDisk(context);
        GuestRuntime.installBootAsset(context, directory, "keymaps/en-us");
        for (String path : List.of("desktop.sock", "scanout.sock", "framebuffer.sock", "virtio-gpu.sock",
                "guest/mconsole", "guest/pid")) {
            Files.deleteIfExists(directory.toPath().resolve(path));
        }

        List<String> arguments = new ArrayList<>(List.of(
                launcher.getAbsolutePath(), program.getAbsolutePath(), router.getAbsolutePath(),
                kernel.getAbsolutePath(), new File(directory, "desktop.sock").getAbsolutePath(),
                "stub_exe=" + stub.getAbsolutePath(), "mem=2048M", "ubd0=" + disk.getAbsolutePath(),
                "root=/dev/ubda", "rw", "seccomp=auto", "con=null", "con0=null,fd:1",
                "uml_dir=" + directory.getAbsolutePath(), "umid=guest"));
        arguments.addAll(GuestRuntime.bootParameters(context));
        try {
            mediaCodec = new MediaCodecBridge();
            arguments.add("uml_codec_socket=" + mediaCodec.socketName());
        } catch (IOException error) {
            Log.w("UbuntuVM", "Cannot start the UML MediaCodec bridge", error);
        }
        ProcessBuilder builder = new ProcessBuilder(arguments);
        builder.directory(directory);
        builder.environment().put("TMPDIR", directory.getAbsolutePath());
        builder.redirectErrorStream(true);
        supervisor = builder.start();
        return supervisor;
    }

    @Override
    public LocalSocket connectDesktop(DesktopChannel channel) throws IOException {
        return switch (channel) {
            case INPUT -> GuestRuntime.connect(new File(directory, "desktop.sock"));
            case SCANOUT -> GuestRuntime.connect(new File(directory, "scanout.sock"));
            case FRAMEBUFFER -> GuestRuntime.connect(new File(directory, "framebuffer.sock"),
                    LocalSocket.SOCKET_SEQPACKET);
        };
    }

    @Override
    public void requestShutdown() throws IOException {
        Process running = supervisor;
        if (running != null && running.isAlive()) {
            running.getOutputStream().write('q');
            running.getOutputStream().flush();
        }
    }

    @Override
    public void close() {
        if (mediaCodec != null) {
            mediaCodec.close();
            mediaCodec = null;
        }
    }
}
