package dev.ubuntuvm.app;

import android.graphics.Bitmap;
import android.net.LocalSocket;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;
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
    private static final byte[] HARDWARE_VERSION = "UFB2".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] WINDOW_VERSION = "UFW1".getBytes(StandardCharsets.US_ASCII);
    private static final int HARDWARE_FRAME = -1;
    private static final int CURSOR_SIZE = 64;
    private final InputStream input;
    private final OutputStream output;
    private final long memory;
    private final long hardware;
    private final ByteBuffer header = ByteBuffer.allocate(8 * Integer.BYTES);

    static {
        System.loadLibrary("uml-framebuffer");
    }

    SharedFramebuffer(LocalSocket socket) throws IOException {
        this(socket, false);
    }

    SharedFramebuffer(LocalSocket socket, boolean window) throws IOException {
        input = socket.getInputStream();
        output = socket.getOutputStream();
        byte[] version = new byte[VERSION.length];
        int count = input.read(version);
        FileDescriptor[] descriptors = socket.getAncillaryFileDescriptors();
        try {
            if (window) {
                if (count != version.length || !Arrays.equals(version, WINDOW_VERSION)
                        || descriptors != null) {
                    throw new IOException("Invalid VirGL window handshake.");
                }
                memory = 0;
                hardware = openHardware(socket);
                return;
            }
            boolean supportsHardware = Arrays.equals(version, HARDWARE_VERSION);
            if (count != version.length || (!supportsHardware && !Arrays.equals(version, VERSION))
                    || descriptors == null || descriptors.length != 1) {
                throw new IOException("Invalid shared framebuffer handshake.");
            }
            try (ParcelFileDescriptor descriptor = ParcelFileDescriptor.dup(descriptors[0])) {
                memory = map(descriptor.getFd());
                if (memory == 0) throw new IOException("Cannot map the shared framebuffer.");
            }
            try {
                hardware = supportsHardware ? openHardware(socket) : 0;
            } catch (IOException | LinkageError error) {
                unmap(memory);
                throw error;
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

    void requestWindowFrame(int stream, int resource, int width, int height) throws IOException {
        output.write(ByteBuffer.allocate(5 * Integer.BYTES)
                .putInt(4).putInt(stream).putInt(resource).putInt(width).putInt(height).array());
    }

    void waitForWindowCopy() throws IOException {
        if (!waitForCopy(hardware)) throw new IOException("VirGL window copy did not finish.");
    }

    void discardWindowFrame() throws IOException {
        if (!discardHardware(hardware)) throw new IOException("Cannot release the VirGL window buffer.");
    }

    private static long openHardware(LocalSocket socket) throws IOException {
        try (ParcelFileDescriptor descriptor = ParcelFileDescriptor.dup(socket.getFileDescriptor())) {
            long state = openHardware(descriptor.getFd());
            if (state == 0) throw new IOException("Cannot open the hardware framebuffer.");
            return state;
        }
    }

    record Frame(int width, int height, int x, int y, int w, int h, int hotspotX, int hotspotY,
                 boolean hardware, boolean usable) {
        boolean hasDamage() { return w != 0; }
        boolean cursorChanged() { return hotspotX != -2; }
    }

    Frame receive() throws IOException {
        int status = hardware == 0
                ? (input.read(header.array()) == header.capacity() ? 1 : 0)
                : receiveHardware(hardware, header.array());
        if (status == 0) {
            throw new IOException("Incomplete shared framebuffer update.");
        }
        header.rewind();
        int width = header.getInt(), height = header.getInt();
        int x = header.getInt(), y = header.getInt(), w = header.getInt(), h = header.getInt();
        int hotX = header.getInt(), hotY = header.getInt();
        boolean hardwareFrame = hardware != 0 && x == HARDWARE_FRAME;
        Frame frame = hardwareFrame ? new Frame(width, height, 0, 0, width, height, hotX, hotY, true, status == 1)
                : new Frame(width, height, x, y, w, h, hotX, hotY, false, true);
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

    boolean present(Surface surface, Frame frame, float refreshRate) throws IOException {
        if (frame.hardware()) return presentHardware(hardware, surface, refreshRate);
        if (!present(surface, memory, frame.width(), frame.height(), frame.x(), frame.y(), frame.w(), frame.h())) {
            throw new IOException("Cannot present the shared framebuffer to Android.");
        }
        return true;
    }

    RfbSession.Cursor cursor(Frame frame) {
        if (frame.hotspotX() < 0) return null;
        int[] colors = readCursor(memory);
        for (int color : colors) {
            if ((color >>> 24) != 0) {
                Bitmap bitmap = Bitmap.createBitmap(colors, CURSOR_SIZE, CURSOR_SIZE, Bitmap.Config.ARGB_8888);
                return new RfbSession.Cursor(bitmap, frame.hotspotX(), frame.hotspotY());
            }
        }
        return null;
    }

    void acknowledge(boolean fallback) throws IOException {
        if (fallback) {
            Log.w("UbuntuVM", "Hardware framebuffer unavailable, using shared memory.");
            useSoftware();
        }
        output.write(fallback ? 2 : 1);
    }

    void useSoftware() {
        disableHardware(hardware);
    }

    @Override
    public void close() {
        if (hardware != 0) closeHardware(hardware);
        if (memory != 0) unmap(memory);
    }

    private static native long map(int fd);
    private static native void unmap(long address);
    private static native int[] readCursor(long address);
    private static native boolean present(Surface surface, long address, int width, int height,
                                          int x, int y, int w, int h);
    private static native long openHardware(int fd);
    private static native int receiveHardware(long address, byte[] header);
    private static native boolean waitForCopy(long address);
    private static native boolean discardHardware(long address);
    private static native boolean presentHardware(long address, Surface surface, float frameRate);
    private static native void disableHardware(long address);
    private static native void closeHardware(long address);
    static native long openVsyncShm(String path);
    static native void updateVsyncShm(long address, long vsyncNs, long periodNs, long phaseOffsetNs);
    static native void closeVsyncShm(long address);
}
