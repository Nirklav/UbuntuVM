package dev.ubuntuvm.app;

import android.net.LocalSocket;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

final class GuestFiles {
    private static final int CHUNK = 64 * 1024;
    private static final int TIMEOUT = 60_000;
    private final GuestApps apps;

    GuestFiles(GuestApps apps) {
        this.apps = apps;
    }

    record Entry(String name, boolean directory) {}
    record Page(List<Entry> entries, boolean hasMore) {}

    Page list(String path, String cursor) throws IOException {
        try (LocalSocket socket = apps.connect()) {
            DataInputStream input = request(socket, "FILES");
            DataOutputStream output = new DataOutputStream(socket.getOutputStream());
            writeString(output, path);
            writeString(output, cursor);
            requireSuccess(input);
            boolean more = input.readBoolean();
            int count = input.readUnsignedShort();
            if (count > 200 || (more && count == 0)) throw new IOException("Invalid directory page.");
            List<Entry> entries = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                boolean directory = input.readBoolean();
                int length = input.readUnsignedShort();
                if (length == 0 || length > 255) throw new IOException("Invalid filename length.");
                byte[] name = new byte[length];
                input.readFully(name);
                String decoded = new String(name, StandardCharsets.UTF_8);
                if (!validName(decoded)) throw new IOException("Invalid Ubuntu filename.");
                entries.add(new Entry(decoded, directory));
            }
            return new Page(entries, more);
        }
    }

    void receive(String path, OutputStream file) throws IOException {
        try (LocalSocket socket = apps.connect()) {
            DataInputStream input = request(socket, "FILE_GET");
            writeString(new DataOutputStream(socket.getOutputStream()), path);
            requireSuccess(input);
            byte[] chunk = new byte[CHUNK];
            int length;
            while ((length = input.readInt()) != 0) {
                if (length < 0 || length > chunk.length) throw new IOException("Invalid file chunk.");
                input.readFully(chunk, 0, length);
                file.write(chunk, 0, length);
            }
        }
    }

    void send(String name, InputStream file) throws IOException {
        try (LocalSocket socket = apps.connect()) {
            DataInputStream input = request(socket, "FILE_PUT");
            DataOutputStream output = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            writeString(output, name);
            output.flush();
            requireSuccess(input);
            byte[] chunk = new byte[CHUNK];
            int length;
            while ((length = file.read(chunk)) != -1) {
                if (length == 0) continue;
                output.writeInt(length);
                output.write(chunk, 0, length);
            }
            output.writeInt(0);
            output.flush();
            requireSuccess(input);
        }
    }

    private DataInputStream request(LocalSocket socket, String command) throws IOException {
        socket.setSoTimeout(TIMEOUT);
        return new DataInputStream(new BufferedInputStream(apps.request(socket, command), CHUNK));
    }

    private static void requireSuccess(DataInputStream input) throws IOException {
        if (input.readUnsignedByte() != 0) throw new IOException("Ubuntu declined the file request.");
    }

    static boolean validName(String name) {
        return !name.isEmpty() && !name.equals(".") && !name.equals("..")
                && name.indexOf('/') < 0 && name.indexOf('\0') < 0;
    }

    private static void writeString(DataOutputStream output, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 4096) throw new IOException("File path is too long.");
        output.writeShort(bytes.length);
        output.write(bytes);
    }
}
