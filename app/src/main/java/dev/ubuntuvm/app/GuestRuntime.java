package dev.ubuntuvm.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;

final class GuestRuntime {
    private static final long DISK_SIZE = 4L * 1024 * 1024 * 1024;

    private GuestRuntime() {}

    static void requireArm64() throws VmEngine.StartupException {
        if (!Arrays.asList(Build.SUPPORTED_ABIS).contains("arm64-v8a")) {
            throw new VmEngine.StartupException(R.string.vm_requires_arm64);
        }
    }

    static List<String> bootParameters(Context context) {
        List<String> parameters = new ArrayList<>();
        parameters.add("systemd.clock-usec=" + System.currentTimeMillis() * 1000L);
        ConnectivityManager connectivity = context.getSystemService(ConnectivityManager.class);
        if (connectivity == null) return parameters;
        LinkProperties link = connectivity.getLinkProperties(connectivity.getActiveNetwork());
        if (link == null) return parameters;
        String dns = link.getDnsServers().stream()
                .filter(address -> address instanceof Inet4Address
                        && !address.isLoopbackAddress() && !address.isAnyLocalAddress())
                .map(InetAddress::getHostAddress)
                .distinct()
                .limit(3)
                .collect(Collectors.joining(","));
        if (!dns.isEmpty()) parameters.add("podroid.dns=" + dns);
        return parameters;
    }

    static File diskDirectory(Context context) {
        return new File(context.getFilesDir(), "vm");
    }

    static void installBootAsset(Context context, File directory, String name) throws IOException {
        File file = new File(directory, name);
        File temporary = new File(directory, name + ".part");
        Files.createDirectories(file.toPath().getParent());
        try (InputStream source = context.getAssets().open("runtime/" + name)) {
            Files.copy(source, temporary.toPath(), StandardCopyOption.REPLACE_EXISTING);
            Files.move(temporary.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary.toPath());
        }
    }

    static File prepareDisk(Context context) throws IOException {
        File directory = diskDirectory(context);
        Files.createDirectories(directory.toPath());
        File file = new File(directory, "system.img");
        if (file.exists()) return file;

        File previousUmlDisk = new File(context.getFilesDir(), "uml/system.img");
        if (previousUmlDisk.isFile()) {
            Files.move(previousUmlDisk.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE);
            return file;
        }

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
            if (source.read() != -1) throw new VmEngine.StartupException(R.string.vm_image_too_large);
            disk.setLength(position);
            disk.getFD().sync();
        } catch (IOException error) {
            Files.deleteIfExists(temporary.toPath());
            throw error;
        }
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE);
        return file;
    }

    static LocalSocket connect(File path) throws IOException {
        return connect(path, LocalSocket.SOCKET_STREAM);
    }

    static LocalSocket connect(File path, int type) throws IOException {
        LocalSocket socket = new LocalSocket(type);
        try {
            socket.connect(new LocalSocketAddress(
                    path.getAbsolutePath(), LocalSocketAddress.Namespace.FILESYSTEM));
            return socket;
        } catch (IOException error) {
            socket.close();
            throw error;
        }
    }
}
