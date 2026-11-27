package dev.ubuntuvm.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;

final class QemuEngine implements VmEngine {
    private static final long DISK_SIZE = 4L * 1024 * 1024 * 1024;
    private final Context context;
    private final File directory;

    QemuEngine(Context context) {
        this.context = context;
        directory = new File(context.getFilesDir(), "vm");
    }

    @Override
    public Process start() throws IOException {
        if (!Arrays.asList(Build.SUPPORTED_ABIS).contains("arm64-v8a")) {
            throw new StartupException(R.string.vm_requires_arm64);
        }
        File nativeDirectory = new File(context.getApplicationInfo().nativeLibraryDir);
        File executable = new File(nativeDirectory, "libqemu-system-aarch64.so");
        File launcher = new File(nativeDirectory, "libubuntuvm-launcher.so");
        if (!executable.canExecute() || !launcher.canExecute()) {
            throw new StartupException(R.string.vm_runtime_missing);
        }
        Files.createDirectories(directory.toPath());
        install("kernel");
        install("initrd");
        installDisk();
        Files.deleteIfExists(new File(directory, "qmp.sock").toPath());
        Files.deleteIfExists(new File(directory, "desktop.sock").toPath());

        ProcessBuilder builder = new ProcessBuilder(List.of(
                launcher.getAbsolutePath(),
                executable.getAbsolutePath(),
                "-machine", "virt",
                "-accel", "tcg,thread=multi",
                "-cpu", "max",
                "-smp", "2",
                "-m", "2048",
                "-display", "none",
                "-nodefaults",
                "-serial", "stdio",
                "-monitor", "none",
                "-qmp", "unix:qmp.sock,server=on,wait=off",
                "-kernel", "kernel",
                "-initrd", "initrd",
                "-append", kernelCommandLine(),
                "-drive", "file=system.img,format=raw,if=none,id=system",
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
        String commandLine = "root=/dev/vda rw rootwait console=ttyAMA0 systemd.clock-usec="
                + System.currentTimeMillis() * 1000L;
        ConnectivityManager connectivity = context.getSystemService(ConnectivityManager.class);
        if (connectivity == null) return commandLine;
        LinkProperties link = connectivity.getLinkProperties(connectivity.getActiveNetwork());
        if (link == null) return commandLine;
        String dns = link.getDnsServers().stream()
                .filter(address -> address instanceof Inet4Address
                        && !address.isLoopbackAddress() && !address.isAnyLocalAddress())
                .map(InetAddress::getHostAddress)
                .distinct()
                .limit(3)
                .collect(Collectors.joining(","));
        // The installed Ubuntu image reads this parameter during networking setup.
        return dns.isEmpty() ? commandLine : commandLine + " podroid.dns=" + dns;
    }

    private void install(String name) throws IOException {
        File file = new File(directory, name);
        File temporary = new File(directory, name + ".part");
        try (InputStream source = context.getAssets().open("runtime/" + name)) {
            Files.copy(source, temporary.toPath(), StandardCopyOption.REPLACE_EXISTING);
            Files.move(temporary.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary.toPath());
        }
    }

    private void installDisk() throws IOException {
        File file = new File(directory, "system.img");
        if (file.exists()) return;
        File temporary = new File(directory, "system.img.part");
        try (DataInputStream source = new DataInputStream(
                new GZIPInputStream(context.getAssets().open("runtime/system.imgz")));
             RandomAccessFile disk = new RandomAccessFile(temporary, "rw")) {
            disk.setLength(0);
            byte[] buffer = new byte[64 * 1024];
            long position = 0;
            while (position < DISK_SIZE) {
                int count = (int) Math.min(buffer.length, DISK_SIZE - position);
                source.readFully(buffer, 0, count);
                int first = 0;
                while (first < count && buffer[first] == 0) first++;
                if (first < count) disk.write(buffer, 0, count);
                else disk.seek(position + count);
                position += count;
            }
            if (source.read() != -1) throw new StartupException(R.string.vm_image_too_large);
            disk.setLength(position);
            disk.getFD().sync();
        } catch (IOException error) {
            Files.deleteIfExists(temporary.toPath());
            throw error;
        }
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE);
    }

    @Override
    public LocalSocket connectDesktop() throws IOException {
        return connect("desktop.sock");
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
        LocalSocket socket = new LocalSocket();
        try {
            socket.connect(new LocalSocketAddress(
                    new File(directory, name).getAbsolutePath(), LocalSocketAddress.Namespace.FILESYSTEM));
            return socket;
        } catch (IOException error) {
            socket.close();
            throw error;
        }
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
