package dev.ubuntuvm.app;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.net.LocalSocket;
import android.util.Log;
import android.view.PointerIcon;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class RfbSession implements AutoCloseable {
    private static final byte[] VERSION = "RFB 003.008\n".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_CURSOR_SIZE = 512;
    private final Object pixelsLock = new Object();
    private final ThreadPoolExecutor inputThread = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(256));
    private final Runnable invalidate;
    private final Runnable disconnected;
    private final Consumer<PointerIcon> cursorChanged;
    private volatile LocalSocket socket;
    private volatile DataOutputStream output;
    private volatile boolean closed;
    private Bitmap pixels;

    RfbSession(Runnable invalidate, Runnable disconnected, Consumer<PointerIcon> cursorChanged) {
        this.invalidate = invalidate;
        this.disconnected = disconnected;
        this.cursorChanged = cursorChanged;
    }

    @FunctionalInterface
    interface Connector {
        LocalSocket open() throws IOException;
    }

    @FunctionalInterface
    private interface Message {
        void write(DataOutputStream output) throws IOException;
    }

    void start(Connector connector, Runnable firstFrame) {
        new Thread(() -> read(connector, firstFrame), "Ubuntu desktop reader").start();
    }

    private void read(Connector connector, Runnable firstFrame) {
        try (LocalSocket connection = connector.open()) {
            socket = connection;
            if (closed) return;
            connection.setSoTimeout(5000);
            DataInputStream input = new DataInputStream(new BufferedInputStream(connection.getInputStream()));
            DataOutputStream stream = new DataOutputStream(connection.getOutputStream());
            int[] size = handshake(input, stream);
            int width = size[0];
            int height = size[1];
            synchronized (pixelsLock) {
                pixels = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            }
            RfbMessages.configureFramebuffer(stream);
            RfbMessages.requestUpdate(stream, width, height, false);
            output = stream;
            int[] row = new int[width];
            byte[] wire = new byte[width * 4];
            while (!closed) {
                if (readUpdate(input, width, height, row, wire)) {
                    if (firstFrame != null) {
                        connection.setSoTimeout(0);
                        firstFrame.run();
                        firstFrame = null;
                    }
                    invalidate.run();
                }
                synchronized (stream) {
                    RfbMessages.requestUpdate(stream, width, height, true);
                }
            }
        } catch (IOException error) {
            if (!closed) {
                Log.w("UbuntuVM", "Desktop connection failed.", error);
                disconnected.run();
            }
        } finally {
            close();
        }
    }

    private static int[] handshake(DataInputStream input, DataOutputStream stream) throws IOException {
        byte[] version = new byte[VERSION.length];
        input.readFully(version);
        if (!Arrays.equals(version, VERSION)) throw new IOException("Unsupported RFB version.");
        stream.write(VERSION);
        byte[] types = new byte[input.readUnsignedByte()];
        input.readFully(types);
        boolean localAccess = false;
        for (byte type : types) localAccess |= type == 1;
        if (!localAccess) throw new IOException("Unexpected RFB security type.");
        stream.writeByte(1);
        if (input.readInt() != 0) throw new IOException("RFB handshake failed.");
        stream.writeByte(1);
        int width = input.readUnsignedShort();
        int height = input.readUnsignedShort();
        if (width == 0 || height == 0 || width > 4096 || height > 4096
                || width * height > 8_294_400) {
            throw new IOException("Unsupported desktop dimensions.");
        }
        skip(input, 16);
        skip(input, input.readInt());
        return new int[]{width, height};
    }

    private boolean readUpdate(DataInputStream input, int width, int height, int[] row, byte[] wire)
            throws IOException {
        int type;
        while ((type = input.readUnsignedByte()) != 0) {
            if (type == 2) continue;
            if (type != 3) throw new IOException("Unsupported RFB server message.");
            skip(input, 3);
            skip(input, input.readInt());
        }
        input.readUnsignedByte();
        int count = input.readUnsignedShort();
        if (count > 4096) throw new IOException("Too many RFB rectangles.");
        boolean updated = false;
        boolean cursorUpdated = false;
        PointerIcon cursor = null;
        for (int rectangle = 0; rectangle < count; rectangle++) {
            int x = input.readUnsignedShort();
            int y = input.readUnsignedShort();
            int w = input.readUnsignedShort();
            int h = input.readUnsignedShort();
            int encoding = input.readInt();
            if (encoding == RfbMessages.CURSOR) {
                cursor = readCursor(input, x, y, w, h);
                cursorUpdated = true;
                continue;
            }
            if (encoding != RfbMessages.RAW || w == 0 || h == 0 || x + w > width || y + h > height) {
                throw new IOException("Invalid RFB rectangle.");
            }
            updated = true;
            for (int offset = 0; offset < h; offset++) {
                input.readFully(wire, 0, w * 4);
                for (int column = 0; column < w; column++) {
                    row[column] = readPixel(wire, column * 4);
                }
                synchronized (pixelsLock) {
                    pixels.setPixels(row, 0, w, x, y + offset, w, 1);
                }
            }
        }
        if (cursorUpdated) cursorChanged.accept(cursor);
        return updated;
    }

    private static PointerIcon readCursor(DataInputStream input, int x, int y, int width, int height)
            throws IOException {
        // TigerVNC sends an empty shape when it draws the cursor into the frame.
        if (width == 0 || height == 0) return null;
        if (width > MAX_CURSOR_SIZE || height > MAX_CURSOR_SIZE || x >= width || y >= height) {
            throw new IOException("Invalid RFB cursor dimensions or hotspot.");
        }
        int maskStride = (width + 7) / 8;
        byte[] wire = new byte[width * height * 4];
        byte[] mask = new byte[maskStride * height];
        input.readFully(wire);
        input.readFully(mask);
        int[] colors = new int[width * height];
        for (int row = 0; row < height; row++) {
            for (int col = 0; col < width; col++) {
                if ((mask[row * maskStride + col / 8] & (0x80 >> (col % 8))) != 0) {
                    int pixel = row * width + col;
                    colors[pixel] = readPixel(wire, pixel * 4);
                }
            }
        }
        Bitmap cursor = Bitmap.createBitmap(colors, width, height, Bitmap.Config.ARGB_8888);
        return PointerIcon.create(cursor, x, y);
    }

    private static int readPixel(byte[] wire, int offset) {
        return 0xff000000 | (wire[offset + 2] & 255) << 16
                | (wire[offset + 1] & 255) << 8 | (wire[offset] & 255);
    }

    private static void skip(DataInputStream input, int length) throws IOException {
        if (length < 0 || length > 1_048_576) throw new IOException("Invalid RFB message size.");
        byte[] buffer = new byte[Math.min(length, 4096)];
        while (length > 0) {
            int size = Math.min(length, buffer.length);
            input.readFully(buffer, 0, size);
            length -= size;
        }
    }

    void draw(Canvas canvas, RectF destination, Paint paint, int availableWidth, int availableHeight) {
        synchronized (pixelsLock) {
            if (pixels == null) return;
            float scale = Math.min((float) availableWidth / pixels.getWidth(),
                    (float) availableHeight / pixels.getHeight());
            float width = pixels.getWidth() * scale;
            float height = pixels.getHeight() * scale;
            float x = (availableWidth - width) / 2;
            float y = (availableHeight - height) / 2;
            destination.set(x, y, x + width, y + height);
            canvas.drawBitmap(pixels, null, destination, paint);
        }
    }

    void key(int keysym, boolean pressed) {
        send(out -> RfbMessages.key(out, keysym, pressed));
    }

    void pointer(float relativeX, float relativeY, int buttons, int wheel) {
        int width;
        int height;
        synchronized (pixelsLock) {
            if (pixels == null) return;
            width = pixels.getWidth();
            height = pixels.getHeight();
        }
        int x = Math.min(width - 1, Math.max(0, (int) (relativeX * width)));
        int y = Math.min(height - 1, Math.max(0, (int) (relativeY * height)));
        send(out -> {
            if (wheel != 0) RfbMessages.pointer(out, x, y, buttons | wheel);
            RfbMessages.pointer(out, x, y, buttons);
        });
    }

    private void send(Message message) {
        DataOutputStream stream = output;
        if (stream == null || closed) return;
        try {
            inputThread.execute(() -> {
                try {
                    synchronized (stream) {
                        message.write(stream);
                    }
                } catch (IOException error) {
                    closeSocket();
                }
            });
        } catch (RejectedExecutionException full) {
            closeSocket();
        }
    }

    @Override
    public void close() {
        closed = true;
        inputThread.shutdownNow();
        closeSocket();
    }

    private void closeSocket() {
        LocalSocket current = socket;
        if (current != null) {
            try {
                current.close();
            } catch (IOException ignored) {
                // The reader handles connection termination.
            }
        }
    }
}
