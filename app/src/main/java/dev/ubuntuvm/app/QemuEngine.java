package dev.ubuntuvm.app;

import android.content.Context;
import android.net.LocalSocket;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

final class QemuEngine implements VmEngine {
    private final Context context;
    private final File directory;

    QemuEngine(Context context) {
        this.context = context;
        directory = GuestRuntime.diskDirectory(context);
    }

    @Override
    public Process start() throws IOException {
        GuestRuntime.requireArm64();
        File nativeDirectory = new File(context.getApplicationInfo().nativeLibraryDir);
        File executable = new File(nativeDirectory, "libqemu-system-aarch64.so");
        File launcher = new File(nativeDirectory, "libubuntuvm-launcher.so");
        if (!executable.canExecute() || !launcher.canExecute()) {
            throw new StartupException(R.string.vm_runtime_missing);
        }
        GuestRuntime.prepareDisk(context);
        for (String asset : List.of("kernel", "initrd", "keymaps/en-us")) {
            GuestRuntime.installBootAsset(context, directory, asset);
        }
        Files.deleteIfExists(new File(directory, "qmp.sock").toPath());
        Files.deleteIfExists(new File(directory, "desktop.sock").toPath());
        Files.deleteIfExists(new File(directory, "scanout.sock").toPath());

        ProcessBuilder builder = new ProcessBuilder(List.of(
                launcher.getAbsolutePath(),
                executable.getAbsolutePath(),
                "-machine", "virt",
                "-accel", "tcg,thread=multi",
                "-cpu", "max",
                "-smp", "2",
                "-m", "2048",
                "-display", "none",
                "-L", ".",
                "-device", "virtio-gpu-pci,xres=1600,yres=900",
                "-vnc", "unix:scanout.sock",
                "-nodefaults",
                "-serial", "stdio",
                "-monitor", "none",
                "-qmp", "unix:qmp.sock,server=on,wait=off",
                "-kernel", "kernel",
                "-initrd", "initrd",
                "-append", kernelCommandLine(),
                "-drive", "file=system.img,format=raw,if=none,id=system,file.locking=on",
                "-device", "virtio-blk-pci,drive=system",
                "-netdev", "user,id=net,restrict=off,hostfwd=unix:"
                        + new File(directory, "desktop.sock").getAbsolutePath() + "-:5900",
                "-device", "virtio-net-pci,netdev=net,romfile="
        ));
        builder.directory(directory);
        builder.environment().put("TMPDIR", directory.getAbsolutePath());
        builder.environment().put("HOME", directory.getAbsolutePath());
        builder.redirectErrorStream(true);
        return builder.start();
    }

    private String kernelCommandLine() {
        return "root=/dev/vda rw rootwait console=ttyAMA0 ubuntuvm.display=virtio-gpu "
                + String.join(" ", GuestRuntime.bootParameters(context));
    }

    @Override
    public LocalSocket connectDesktop(DesktopChannel channel) throws IOException {
        return switch (channel) {
            case INPUT -> connect("desktop.sock");
            case SCANOUT -> connect("scanout.sock");
            case FRAMEBUFFER -> null;
        };
    }

    @Override
    public void requestShutdown() throws IOException {
        try (LocalSocket socket = connect("qmp.sock")) {
            socket.setSoTimeout(2000);
            BufferedReader input = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            if (input.readLine() == null) throw new IOException("QEMU monitor closed.");
            execute(socket, input, "qmp_capabilities");
            execute(socket, input, "system_powerdown");
        }
    }

    private LocalSocket connect(String name) throws IOException {
        return GuestRuntime.connect(new File(directory, name));
    }

    private static void execute(LocalSocket socket, BufferedReader input, String command)
            throws IOException {
        socket.getOutputStream().write(
                ("{\"execute\":\"" + command + "\"}\n").getBytes(StandardCharsets.UTF_8));
        for (int index = 0; index < 16; index++) {
            String line = input.readLine();
            if (line == null) break;
            try {
                JSONObject response = new JSONObject(line);
                if (response.has("return")) return;
                if (response.has("error")) throw new IOException("QEMU rejected " + command);
            } catch (JSONException error) {
                throw new IOException("Invalid QEMU monitor response.", error);
            }
        }
        throw new IOException("QEMU monitor did not acknowledge " + command);
    }
}
