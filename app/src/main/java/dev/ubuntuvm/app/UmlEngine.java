package dev.ubuntuvm.app;

import android.content.Context;
import android.net.LocalSocket;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

final class UmlEngine implements VmEngine {
    private final Context context;
    private final File directory;
    private final File desktop;
    private Process supervisor;

    UmlEngine(Context context) {
        this.context = context;
        directory = new File(context.getFilesDir(), "uml");
        desktop = new File(directory, "desktop.sock");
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
        Files.deleteIfExists(desktop.toPath());
        Files.deleteIfExists(directory.toPath().resolve("guest/mconsole"));
        Files.deleteIfExists(directory.toPath().resolve("guest/pid"));

        List<String> arguments = new ArrayList<>(List.of(
                launcher.getAbsolutePath(), program.getAbsolutePath(), router.getAbsolutePath(),
                kernel.getAbsolutePath(), desktop.getAbsolutePath(),
                "stub_exe=" + stub.getAbsolutePath(), "mem=2048M", "ubd0=" + disk.getAbsolutePath(),
                "root=/dev/ubda", "rw", "seccomp=auto", "con=null", "con0=null,fd:1",
                "uml_dir=" + directory.getAbsolutePath(), "umid=guest"));
        arguments.addAll(GuestRuntime.bootParameters(context));
        ProcessBuilder builder = new ProcessBuilder(arguments);
        builder.directory(directory);
        builder.environment().put("TMPDIR", directory.getAbsolutePath());
        builder.redirectErrorStream(true);
        supervisor = builder.start();
        return supervisor;
    }

    @Override
    public LocalSocket connectDesktop(boolean scanout) throws IOException {
        if (scanout) throw new IOException("UML has no separate display socket.");
        return GuestRuntime.connect(desktop);
    }

    @Override
    public void requestShutdown() throws IOException {
        Process running = supervisor;
        if (running != null && running.isAlive()) {
            running.getOutputStream().write('q');
            running.getOutputStream().flush();
        }
    }
}
