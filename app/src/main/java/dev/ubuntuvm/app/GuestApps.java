package dev.ubuntuvm.app;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.LocalSocket;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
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

    GuestApps(File path, String token) {
        this.path = path;
        auth = "UVAP1 " + token + "\n";
    }

    List<Application> list() throws IOException {
        try (LocalSocket socket = GuestRuntime.connect(path)) {
            socket.setSoTimeout(5_000);
            DataInputStream input = request(socket, "LIST");
            if (input.readUnsignedByte() != 0) throw new IOException("Ubuntu app list unavailable.");
            int count = input.readInt();
            if (count < 0 || count > 512) throw new IOException("Invalid Ubuntu app count.");
            List<Application> apps = new ArrayList<>(count);
            for (int i = 0; i < count; i++) apps.add(new Application(readString(input), readString(input)));
            return apps;
        }
    }

    Bitmap icon(Application app) throws IOException {
        try (LocalSocket socket = GuestRuntime.connect(path)) {
            socket.setSoTimeout(5_000);
            DataInputStream input = request(socket, "ICON " + app.id());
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

    static List<Application> filter(List<Application> installed, String query) {
        String key = searchKey(query.trim());
        if (key.isEmpty()) return installed;
        List<Application> matches = new ArrayList<>();
        for (Application app : installed) {
            if (searchKey(app.name()).contains(key) || searchKey(app.id()).contains(key)) matches.add(app);
        }
        return matches;
    }

    private static String searchKey(String text) {
        String decomposed = Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFD);
        return DIACRITICS.matcher(decomposed).replaceAll("");
    }

    private DataInputStream request(LocalSocket socket, String command) throws IOException {
        socket.getOutputStream().write((auth + command + "\n").getBytes(StandardCharsets.UTF_8));
        return new DataInputStream(socket.getInputStream());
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
            LocalSocket opening = GuestRuntime.connect(path);
            boolean opened = false;
            try {
                synchronized (this) {
                    if (closed) throw new IOException("Ubuntu app window has closed.");
                    socket = opening;
                }
                opening.setSoTimeout(40_000);
                String command = "OPEN " + width + " " + height + " " + applicationId;
                if (request(opening, command).readUnsignedByte() != 0) {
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
            if (socket == null) return;
            try {
                socket.close();
            } catch (IOException ignored) {
                // The guest releases the app display when the connection ends.
            }
            socket = null;
        }
    }
}
