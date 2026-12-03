package dev.ubuntuvm.app;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.LocalSocket;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

final class GuestApps {
    private static final int MAX_ICON_BYTES = 64 * 1024;
    private static final int MAX_ICON_EDGE = 96;
    private static final Pattern DIACRITICS = Pattern.compile("\\p{M}+");
    private final File path;
    private final String auth;

    record Application(String id, String name) {}

    private record SearchEntry(Application app, String nameKey, String idKey) {}

    static final class Catalog {
        private final List<Application> applications;
        private final List<SearchEntry> searchEntries;

        private Catalog(List<Application> applications) {
            this.applications = Collections.unmodifiableList(applications);
            searchEntries = new ArrayList<>(applications.size());
            for (Application app : applications) {
                searchEntries.add(new SearchEntry(app, searchKey(app.name()), searchKey(app.id())));
            }
        }

        List<Application> applications() {
            return applications;
        }

        List<Application> filter(String query) {
            String key = searchKey(query.trim());
            if (key.isEmpty()) return applications;
            List<Application> matches = new ArrayList<>();
            for (SearchEntry entry : searchEntries) {
                if (entry.nameKey().contains(key) || entry.idKey().contains(key)) matches.add(entry.app());
            }
            return matches;
        }
    }

    GuestApps(File path, String token) {
        this.path = path;
        auth = "UVAP1 " + token + "\n";
    }

    Catalog list() throws IOException {
        try (LocalSocket socket = GuestRuntime.connect(path)) {
            socket.setSoTimeout(5_000);
            DataInputStream input = new DataInputStream(new BufferedInputStream(request(socket, "LIST")));
            if (input.readUnsignedByte() != 0) throw new IOException("Ubuntu app list unavailable.");
            int count = input.readInt();
            if (count < 0 || count > 512) throw new IOException("Invalid Ubuntu app count.");
            List<Application> apps = new ArrayList<>(count);
            for (int i = 0; i < count; i++) apps.add(new Application(readString(input), readString(input)));
            return new Catalog(apps);
        }
    }

    Bitmap icon(Application app) throws IOException {
        try (LocalSocket socket = GuestRuntime.connect(path)) {
            socket.setSoTimeout(5_000);
            DataInputStream input = new DataInputStream(new BufferedInputStream(request(socket, "ICON " + app.id())));
            if (input.readUnsignedByte() != 0) return null;
            int length = input.readInt();
            if (length <= 0 || length > MAX_ICON_BYTES) throw new IOException("Invalid Ubuntu icon size.");
            byte[] png = new byte[length];
            input.readFully(png);
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(png, 0, length, options);
            if (!"image/png".equals(options.outMimeType)
                    || options.outWidth > MAX_ICON_EDGE || options.outHeight > MAX_ICON_EDGE) {
                throw new IOException("Invalid Ubuntu app icon.");
            }
            return BitmapFactory.decodeByteArray(png, 0, length);
        }
    }

    private static String searchKey(String text) {
        String decomposed = Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFD);
        return DIACRITICS.matcher(decomposed).replaceAll("");
    }

    private InputStream request(LocalSocket socket, String command) throws IOException {
        socket.getOutputStream().write((auth + command + "\n").getBytes(StandardCharsets.UTF_8));
        return socket.getInputStream();
    }

    private static String readString(DataInputStream input) throws IOException {
        int length = input.readUnsignedShort();
        if (length > 1024) throw new IOException("Invalid Ubuntu app label.");
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    final class Window implements AutoCloseable {
        private final String applicationId;
        private final int width;
        private final int height;
        private LocalSocket socket;
        private boolean closed;

        Window(String applicationId, int width, int height) {
            this.applicationId = applicationId;
            this.width = width;
            this.height = height;
        }

        LocalSocket connect(RfbSession.DesktopChannel channel) throws IOException {
            if (channel != RfbSession.DesktopChannel.INPUT) {
                throw new IOException("Unexpected Ubuntu app display channel.");
            }
            return connect("OPEN");
        }

        LocalSocket connectGpu() throws IOException {
            return connect("OPEN_GPU");
        }

        LocalSocket connectWindowFrames() throws IOException {
            return GuestRuntime.connect(new File(path.getParentFile(), "window.sock"),
                    LocalSocket.SOCKET_SEQPACKET);
        }

        private LocalSocket connect(String operation) throws IOException {
            LocalSocket opening = GuestRuntime.connect(path);
            boolean opened = false;
            try {
                synchronized (this) {
                    if (closed) throw new IOException("Ubuntu app window has closed.");
                    socket = opening;
                }
                opening.setSoTimeout(40_000);
                String command = operation + " " + width + " " + height + " " + applicationId;
                DataInputStream input = new DataInputStream(request(opening, command));
                if (input.readUnsignedByte() != 0) {
                    throw new IOException("Ubuntu declined the app window request.");
                }
                opened = true;
                return opening;
            } finally {
                if (!opened) opening.close();
            }
        }

        @Override
        public synchronized void close() {
            closed = true;
            RfbSession.closeSocket(socket);
            socket = null;
        }
    }
}
