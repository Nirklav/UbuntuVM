package dev.ubuntuvm.app;

import android.graphics.Bitmap;
import android.net.LocalSocket;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.view.Surface;

import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

final class SharedFramebuffer implements AutoCloseable {
    private static final byte[] VERSION = "UFB1".getBytes(StandardCharsets.US_ASCII);
    private static final int CURSOR_SIZE = 64;
    private final InputStream input;
    private final OutputStream output;
    private final long memory;
    private final ByteBuffer header = ByteBuffer.allocate(8 * Integer.BYTES);

    static {
        System.loadLibrary("uml-framebuffer");
    }

    SharedFramebuffer(LocalSocket socket) throws IOException {
        input = socket.getInputStream();
        output = socket.getOutputStream();
        byte[] version = new byte[VERSION.length];
        int count = input.read(version);
        FileDescriptor[] descriptors = socket.getAncillaryFileDescriptors();
        try {
            if (count != version.length || !Arrays.equals(version, VERSION)
                    || descriptors == null || descriptors.length != 1) {
                throw new IOException("Invalid shared framebuffer handshake.");
            }
            try (ParcelFileDescriptor descriptor = ParcelFileDescriptor.dup(descriptors[0])) {
                memory = map(descriptor.getFd());
                if (memory == 0) throw new IOException("Cannot map the shared framebuffer.");
            }
        } finally {
            if (descriptors != null) {
                for (FileDescriptor descriptor : descriptors) {
                    try {
                        Os.close(descriptor);
                    } catch (ErrnoException ignored) {
                        // The connection owns any descriptors left in transit.
                    }
                }
            }
        }
    }

    record Frame(int width, int height, int x, int y, int w, int h, int hotspotX, int hotspotY) {
        boolean hasDamage() { return w != 0; }
        boolean cursorChanged() { return hotspotX != -2; }
    }

    Frame receive() throws IOException {
        if (input.read(header.array()) != header.capacity()) {
            throw new IOException("Incomplete shared framebuffer update.");
        }
        header.rewind();
        Frame frame = new Frame(header.getInt(), header.getInt(), header.getInt(), header.getInt(),
                header.getInt(), header.getInt(), header.getInt(), header.getInt());
        RfbSession.checkDimensions(frame.width(), frame.height());
        if (frame.x() < 0 || frame.y() < 0 || frame.w() < 0 || frame.h() < 0
                || (frame.w() == 0) != (frame.h() == 0)
                || frame.x() > frame.width() - frame.w() || frame.y() > frame.height() - frame.h()
                || frame.hotspotX() < -2 || frame.hotspotX() >= CURSOR_SIZE
                || frame.hotspotY() < 0 || frame.hotspotY() >= CURSOR_SIZE) {
            throw new IOException("Invalid shared framebuffer update.");
        }
        return frame;
    }

    void present(Surface surface, Frame frame) throws IOException {
        if (!present(surface, memory, frame.width(), frame.height(), frame.x(), frame.y(), frame.w(), frame.h())) {
            throw new IOException("Cannot present the shared framebuffer to Android.");
        }
    }

    RfbSession.Cursor cursor(Frame frame) {
        if (frame.hotspotX() < 0) return null;
        Bitmap bitmap = Bitmap.createBitmap(readCursor(memory), CURSOR_SIZE, CURSOR_SIZE, Bitmap.Config.ARGB_8888);
        return new RfbSession.Cursor(bitmap, frame.hotspotX(), frame.hotspotY());
    }

    void acknowledge() throws IOException {
        output.write(1);
    }

    @Override
    public void close() {
        unmap(memory);
    }

    private static native long map(int fd);
    private static native void unmap(long address);
    private static native int[] readCursor(long address);
    private static native boolean present(Surface surface, long address, int width, int height,
                                          int x, int y, int w, int h);
}
