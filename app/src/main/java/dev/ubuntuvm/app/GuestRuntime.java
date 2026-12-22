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
    private GuestRuntime() {}

    static final class StartupException extends IOException {
        final int messageId;

        StartupException(int messageId) {
            this.messageId = messageId;
        }
    }

    static final class StartupCancelledException extends IOException {}

    static final class StartupCancellation {
        private volatile boolean cancelled;

        synchronized void cancel() {
            cancelled = true;
        }

        void throwIfCancelled() throws StartupCancelledException {
            if (cancelled) throw new StartupCancelledException();
        }

        synchronized Process launch(ProcessBuilder builder) throws IOException {
            throwIfCancelled();
            return builder.start();
        }
    }

    static void requireArm64() throws StartupException {
        if (!Arrays.asList(Build.SUPPORTED_ABIS).contains("arm64-v8a")) {
            throw new StartupException(R.string.vm_requires_arm64);
        }
    }

    static List<String> bootParameters(Context context) {
        List<String> parameters = new ArrayList<>();
        parameters.add("systemd.clock-usec=" + System.currentTimeMillis() * 1000L);
        String dns = activeDnsServers(context);
        if (!dns.isEmpty()) parameters.add("podroid.dns=" + dns);
        return parameters;
    }

    static String activeDnsServers(Context context) {
        ConnectivityManager connectivity = context.getSystemService(ConnectivityManager.class);
        if (connectivity == null) return "";
        return collectDnsServers(connectivity.getLinkProperties(connectivity.getActiveNetwork()));
    }

    static String collectDnsServers(LinkProperties link) {
        if (link == null) return "";
        return link.getDnsServers().stream()
                .filter(address -> address instanceof Inet4Address
                        && !address.isLoopbackAddress() && !address.isAnyLocalAddress())
                .map(InetAddress::getHostAddress)
                .distinct()
                .limit(3)
                .collect(Collectors.joining(","));
    }

    static synchronized File prepareDisk(Context context, StartupCancellation startup) throws IOException {
        startup.throwIfCancelled();
        File file = GuestDisk.path(context);
        File directory = file.getParentFile();
        Files.createDirectories(directory.toPath());
        if (file.exists()) return file;

        File previousUmlDisk = GuestDisk.existing(context);
        if (previousUmlDisk.isFile()) {
            Files.move(previousUmlDisk.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE);
            return file;
        }

        File temporary = new File(directory, "system.img.part");
        try {
            extractDisk(context, temporary, startup);
            startup.throwIfCancelled();
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE);
            return file;
        } finally {
            Files.deleteIfExists(temporary.toPath());
        }
    }

    private static void extractDisk(Context context, File temporary, StartupCancellation startup)
            throws IOException {
        startup.throwIfCancelled();
        try (DataInputStream source = new DataInputStream(
                new GZIPInputStream(context.getAssets().open("runtime/system.imgz"), 64 * 1024));
             RandomAccessFile disk = new RandomAccessFile(temporary, "rw")) {
            disk.setLength(0);
            byte[] buffer = new byte[64 * 1024];
            long position = 0;
            while (position < GuestDisk.BASE_SIZE) {
                startup.throwIfCancelled();
                int count = (int) Math.min(buffer.length, GuestDisk.BASE_SIZE - position);
                source.readFully(buffer, 0, count);
                int first = 0;
                while (first < count && buffer[first] == 0) first++;
                if (first < count) disk.write(buffer, 0, count);
                else disk.seek(position + count);
                position += count;
            }
            startup.throwIfCancelled();
            if (source.read() != -1) throw new StartupException(R.string.vm_image_too_large);
            disk.setLength(position);
            startup.throwIfCancelled();
            disk.getFD().sync();
        }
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
