package dev.ubuntuvm.app;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.net.LocalSocket;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

final class RfbSession implements AutoCloseable {
    private static final byte[] VERSION = "RFB 003.008\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] INPUT_SERVER = "UbuntuVM-virtio-gpu-input".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_DIMENSION = 4096;
    private static final int ROWS_PER_COPY = 16;
    private static final int MAX_CURSOR_SIZE = 512;
    private static final int MAX_DELETE_KEYS = 4096;
    private static final int GPU_RELEASE_TIMEOUT_MS = 5_000;
    private final Object pixelsLock = new Object();
    private final RfbInputQueue inputEvents = new RfbInputQueue();
    private final RfbClipboard clipboard = new RfbClipboard(inputEvents);
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile SharedFramebufferView sharedDisplay;
    private final boolean resizeWindow;
    private volatile Listener listener;
    // These events are recorded on the main thread, even between view attachments.
    private Cursor cursor;
    private boolean cursorKnown;
    private boolean ready;
    private boolean disconnected;
    private SharedFramebufferView.Mode sharedMode;
    private volatile boolean gpuWindow;
    private boolean windowFocused;
    private volatile LocalSocket socket;
    private volatile LocalSocket framebufferSocket;
    private volatile boolean inputReady;
    private volatile boolean closed;
    private Bitmap pixels;
    private int width, height;
    private Size requestedSize;
    private Size sentSize;
    private Size serverSize;
    private Screen resizeScreen;
    private Size refusedSize;

    RfbSession(boolean resizeWindow) {
        this.resizeWindow = resizeWindow;
    }

    record Cursor(Bitmap bitmap, int hotspotX, int hotspotY) {}

    record DesktopInfo(int width, int height, boolean inputOnly) {}

    record Size(int width, int height) {}

    private record Screen(int id, int flags) {}

    enum DesktopChannel { INPUT, FRAMEBUFFER }

    @FunctionalInterface
    interface Connector {
        LocalSocket open(DesktopChannel channel) throws IOException;
    }

    interface Listener {
        void redraw();

        void firstFrame();

        void disconnected();

        void textRejected();

        void cursorChanged(Cursor cursor);

        void sharedModeChanged(SharedFramebufferView.Mode mode);
    }

    // Attachment and event delivery other than redraw are confined to the main thread.
    void setListener(Listener listener, SharedFramebufferView view) {
        sharedDisplay = view;
        this.listener = listener;
        if (listener == null) return;
        if (sharedMode != null) listener.sharedModeChanged(sharedMode);
        if (cursorKnown) listener.cursorChanged(cursor);
        if (ready) listener.firstFrame();
        if (disconnected && this.listener == listener) listener.disconnected();
    }

    boolean resizesWindow() {
        return resizeWindow;
    }

    void start(Connector connector) {
        new Thread(() -> read(connector, null), "Ubuntu desktop reader").start();
    }

    void start(GuestApps.Window window) {
        new Thread(() -> read(window::connect, window), "Ubuntu app reader").start();
    }

    RfbClipboard clipboard() {
        return clipboard;
    }

    private void read(Connector connector, GuestApps.Window window) {
        try {
            if (window != null && readGpuWindow(window)) return;
            if (!closed) readDesktop(connector);
        } catch (IOException error) {
            if (!closed) {
                Log.w("UbuntuVM", "Desktop connection failed.", error);
                main.post(() -> {
                    disconnected = true;
                    if (listener != null) listener.disconnected();
                });
            }
        } finally {
            close();
        }
    }

    private void readDesktop(Connector connector) throws IOException {
        try (LocalSocket connection = connector.open(DesktopChannel.INPUT)) {
            socket = connection;
            if (closed) return;
            connection.setSoTimeout(5000);
            DataInputStream input = new DataInputStream(new BufferedInputStream(connection.getInputStream()));
            DataOutputStream stream = new DataOutputStream(connection.getOutputStream());
            DesktopInfo desktop = handshake(input, stream);
            if (desktop.inputOnly()) {
                if (closed) return;
                if (sharedDisplay == null) throw new IOException("Unexpected shared framebuffer.");
                try (LocalSocket framebuffer = connector.open(DesktopChannel.FRAMEBUFFER)) {
                    framebufferSocket = framebuffer;
                    if (closed) return;
                    RfbMessages.configureEncodings(stream, true);
                    connection.setSoTimeout(0);
                    startInput(stream);
                    new Thread(() -> readClipboardMessages(input), "Ubuntu clipboard reader").start();
                    readShared(framebuffer);
                }
            } else {
                readFrames(connection, input, stream, desktop);
            }
        }
    }

    private boolean readGpuWindow(GuestApps.Window window) throws IOException {
        boolean presented = false;
        LocalSocket broker = null;
        DataInputStream input = null;
        try (LocalSocket frames = window.connectWindowFrames()) {
            framebufferSocket = frames;
            if (closed) return true;
            frames.setSoTimeout(5000);
            try (SharedFramebuffer framebuffer = new SharedFramebuffer(frames, true)) {
                broker = window.requestGpu();
                socket = broker;
                if (closed) return true;
                input = new DataInputStream(new BufferedInputStream(broker.getInputStream()));
                int status = input.read();
                if (status != 0) {
                    // A refusal holds no reservation. OPEN can still succeed if only the GPU slots are full.
                    Log.i("UbuntuVM", "VirGL window unavailable. Opening a TigerVNC window.");
                    return false;
                }
                broker.setSoTimeout(5000);
                DataOutputStream output = new DataOutputStream(broker.getOutputStream());
                int stream = input.readInt();
                if (stream == 0) throw new IOException("Invalid VirGL window stream.");

                SharedFramebufferView.Mode mode = null;
                while (!closed) {
                    int resource = input.readInt();
                    if (resource == 0) {
                        if (!presented || input.readInt() != RfbMessages.WINDOW_TEXT_REJECTED) {
                            throw new IOException("Invalid VirGL window status.");
                        }
                        main.post(() -> {
                            if (listener != null) listener.textRejected();
                        });
                        continue;
                    }
                    int width = input.readUnsignedShort();
                    int height = input.readUnsignedShort();
                    checkDimensions(width, height);
                    framebuffer.requestWindowFrame(stream, resource, width, height);
                    SharedFramebuffer.Frame frame = framebuffer.receive();
                    if (!frame.hardware() || !frame.usable()
                            || frame.width() != width || frame.height() != height) {
                        throw new IOException("Invalid VirGL window frame.");
                    }
                    framebuffer.waitForWindowCopy();
                    var next = new SharedFramebufferView.Mode(true, width, height);
                    if (!next.equals(mode)) {
                        mode = next;
                        showSharedMode(mode);
                    }
                    Surface surface = null;
                    SharedFramebufferView view = sharedDisplay;
                    if (view != null) surface = view.awaitWindowSurface(mode, !presented);
                    if (closed) return true;
                    if (surface == null) {
                        if (!presented) throw new IOException("Android window surface unavailable.");
                        framebuffer.discardWindowFrame();
                    } else if (!framebuffer.present(surface, frame, view.refreshRate())) {
                        if (!presented || surface.isValid()) {
                            throw new IOException("Cannot present the VirGL window buffer.");
                        }
                        framebuffer.discardWindowFrame();
                        surface = null;
                    }
                    framebuffer.acknowledge(false);
                    synchronized (output) {
                        output.writeByte(1); // The guest can draw into its source pixmap again.
                    }
                    if (surface == null) continue;
                    synchronized (pixelsLock) {
                        this.width = width;
                        this.height = height;
                    }
                    if (!presented) {
                        presented = true;
                        broker.setSoTimeout(0);
                        synchronized (this) {
                            gpuWindow = true;
                            startInput(output);
                            sendResize();
                            sendWindowFocus();
                        }
                        frameReady();
                    }
                    redraw();
                }
                return true;
            }
        } catch (IOException | LinkageError error) {
            if (closed) return true;
            if (presented) throw new IOException("VirGL window disconnected.", error);
            Log.i("UbuntuVM", "VirGL window unavailable. " + error);
            if (input != null) awaitGpuRelease(broker, input);
            return closed;
        } finally {
            closeSocket(broker);
            socket = null;
            framebufferSocket = null;
            if (!presented) showSharedMode(null);
        }
    }

    private void awaitGpuRelease(LocalSocket broker, DataInputStream input) throws IOException {
        // EOF on this connection arrives after the guest has stopped the app and released its reservation.
        try {
            broker.shutdownOutput();
        } catch (IOException ignored) {
            // The guest may have already closed its side. Confirm EOF below.
        }
        long deadline = SystemClock.elapsedRealtime() + GPU_RELEASE_TIMEOUT_MS;
        byte[] pending = new byte[1024];
        try {
            while (!closed) {
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0) throw new IOException("GPU window teardown timed out.");
                broker.setSoTimeout((int) remaining);
                if (input.read(pending) == -1) return;
            }
        } catch (IOException error) {
            if (!closed) throw new IOException("Cannot confirm that the Ubuntu GPU window closed.", error);
        }
    }

    private void readShared(LocalSocket connection) throws IOException {
        connection.setSoTimeout(5000);
        try (SharedFramebuffer framebuffer = new SharedFramebuffer(connection)) {
            SharedFramebufferView.Mode mode = null;
            boolean started = false;
            while (!closed) {
                SharedFramebuffer.Frame frame = framebuffer.receive();
                boolean resized = false;
                boolean fallback = !frame.usable();
                if (frame.hasDamage() && !fallback) {
                    if (mode == null || mode.hardware() != frame.hardware()
                            || mode.width() != frame.width() || mode.height() != frame.height()) {
                        if (mode != null && mode.hardware() && !frame.hardware()) framebuffer.useSoftware();
                        mode = new SharedFramebufferView.Mode(frame.hardware(), frame.width(), frame.height());
                        showSharedMode(mode);
                    }
                    try {
                        SharedFramebufferView view = sharedDisplay;
                        if (view == null) throw new IOException("Android display surface detached.");
                        Surface surface = view.awaitSurface(mode);
                        if (closed) return;
                        fallback = !framebuffer.present(surface, frame, view.refreshRate());
                    } catch (IOException error) {
                        if (!frame.hardware()) throw error;
                        if (closed) return;
                        fallback = true;
                    }
                    if (!fallback) {
                        synchronized (pixelsLock) {
                            resized = width != frame.width() || height != frame.height();
                            width = frame.width();
                            height = frame.height();
                        }
                    }
                }
                if (frame.cursorChanged()) updateCursor(framebuffer.cursor(frame));
                framebuffer.acknowledge(fallback);
                if (frame.hasDamage() && !fallback && !started) {
                    connection.setSoTimeout(0);
                    frameReady();
                    started = true;
                }
                if (resized) redraw();
            }
        } catch (LinkageError error) {
            throw new IOException("Cannot initialize the shared framebuffer.", error);
        } finally {
            showSharedMode(null);
            updateCursor(null);
        }
    }

    private void readClipboardMessages(DataInputStream input) {
        try {
            while (!closed) readServerMessage(input, input.readUnsignedByte(), clipboard);
        } catch (IOException error) {
            if (!closed) {
                Log.w("UbuntuVM", "Desktop input connection failed.", error);
                closeSockets();
            }
        }
    }

    private void readFrames(LocalSocket connection, DataInputStream input, DataOutputStream stream,
                            DesktopInfo desktop)
            throws IOException {
        replaceFramebuffer(desktop.width(), desktop.height());
        RfbMessages.configureFramebuffer(stream, resizeWindow);
        RfbMessages.requestUpdate(stream, desktop.width(), desktop.height(), false);
        startInput(stream);
        int[] colors = new int[MAX_DIMENSION * ROWS_PER_COPY];
        byte[] wire = new byte[colors.length * 4];
        boolean started = false;
        while (!closed) {
            Bitmap previous = pixels;
            if (readUpdate(input, colors, wire)) {
                if (!started) {
                    connection.setSoTimeout(0);
                    frameReady();
                    started = true;
                }
                redraw();
            }
            synchronized (stream) {
                RfbMessages.requestUpdate(stream, pixels.getWidth(), pixels.getHeight(), pixels == previous);
            }
        }
    }

    private void frameReady() {
        main.post(() -> {
            ready = true;
            if (listener != null) listener.firstFrame();
        });
    }

    private void redraw() {
        Listener current = listener;
        if (current != null) current.redraw();
    }

    private void updateCursor(Cursor shape) {
        main.post(() -> {
            cursor = shape;
            cursorKnown = true;
            if (listener != null) listener.cursorChanged(shape);
        });
    }

    private void showSharedMode(SharedFramebufferView.Mode mode) {
        main.post(() -> {
            sharedMode = mode;
            if (listener != null) listener.sharedModeChanged(mode);
        });
    }

    private void replaceFramebuffer(int width, int height) {
        synchronized (pixelsLock) {
            pixels = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            this.width = width;
            this.height = height;
        }
    }

    static DesktopInfo handshake(DataInputStream input, DataOutputStream stream) throws IOException {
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
        checkDimensions(width, height);
        skip(input, 16);
        int nameLength = input.readInt();
        if (nameLength == INPUT_SERVER.length) {
            byte[] name = new byte[nameLength];
            input.readFully(name);
            return new DesktopInfo(width, height, Arrays.equals(name, INPUT_SERVER));
        }
        skip(input, nameLength);
        return new DesktopInfo(width, height, false);
    }

    static void checkDimensions(int width, int height) throws IOException {
        if (width <= 0 || height <= 0 || width > MAX_DIMENSION || height > MAX_DIMENSION
                || width * height > 8_294_400) {
            throw new IOException("Unsupported desktop dimensions.");
        }
    }

    private boolean readUpdate(DataInputStream input, int[] colors, byte[] wire)
            throws IOException {
        int type;
        while ((type = input.readUnsignedByte()) != 0) {
            readServerMessage(input, type, clipboard);
        }
        int count = readUpdateRectangleCount(input);
        boolean updated = false;
        boolean cursorUpdated = false;
        Cursor cursor = null;
        for (int rectangle = 0; rectangle < count; rectangle++) {
            int x = input.readUnsignedShort();
            int y = input.readUnsignedShort();
            int w = input.readUnsignedShort();
            int h = input.readUnsignedShort();
            int encoding = input.readInt();
            if (encoding == RfbMessages.EXTENDED_DESKTOP_SIZE && resizeWindow) {
                if (!readScreenLayout(input, x, y, w, h)) continue;
            } else if (encoding != RfbMessages.DESKTOP_SIZE) {
                if (encoding == RfbMessages.CURSOR) {
                    cursor = readCursor(input, x, y, w, h);
                    cursorUpdated = true;
                    continue;
                }
                if (encoding != RfbMessages.RAW || w == 0 || h == 0
                        || x + w > pixels.getWidth() || y + h > pixels.getHeight()) {
                    throw new IOException("Invalid RFB rectangle.");
                }
                readPixels(input, colors, wire, x, y, w, h);
                updated = true;
                continue;
            }
            if (w != pixels.getWidth() || h != pixels.getHeight()) {
                checkDimensions(w, h);
                replaceFramebuffer(w, h);
                updated = false;
            }
        }
        if (cursorUpdated) updateCursor(cursor);
        return updated;
    }

    private void readPixels(DataInputStream input, int[] colors, byte[] wire, int x, int y, int w, int h)
            throws IOException {
        for (int offset = 0; offset < h; offset += ROWS_PER_COPY) {
            int rows = Math.min(ROWS_PER_COPY, h - offset);
            int pixelCount = w * rows;
            input.readFully(wire, 0, pixelCount * 4);
            for (int pixel = 0; pixel < pixelCount; pixel++) {
                colors[pixel] = readPixel(wire, pixel * 4);
            }
            synchronized (pixelsLock) {
                pixels.setPixels(colors, 0, w, x, y + offset, w, rows);
            }
        }
    }

    private boolean readScreenLayout(DataInputStream input, int reason, int result, int width, int height)
            throws IOException {
        int screens = input.readUnsignedByte();
        skip(input, 3);
        Screen screen = null;
        if (screens == 1) {
            int id = input.readInt();
            skip(input, 8);
            screen = new Screen(id, input.readInt());
        } else {
            skip(input, screens * 16);
        }
        if (result == 0) checkDimensions(width, height);
        synchronized (this) {
            if (reason == 1) {
                refusedSize = result == 0 ? null : sentSize;
                sentSize = null;
            }
            if (result == 0) {
                serverSize = new Size(width, height);
                resizeScreen = screen;
            }
            sendResize();
        }
        return result == 0;
    }

    synchronized void requestSize(Size size) {
        if (!size.equals(requestedSize)) refusedSize = null;
        requestedSize = size;
        sendResize();
    }

    private void sendResize() {
        Size size = requestedSize;
        if (gpuWindow) {
            if (size != null && !size.equals(sentSize) && inputEvents.offer(output ->
                    RfbMessages.resizeDesktop(output, size.width(), size.height(), 0, 0))) {
                sentSize = size;
            }
            return;
        }
        Screen screen = resizeScreen;
        if (screen == null || size == null || sentSize != null || size.equals(serverSize) || size.equals(refusedSize)) {
            return;
        }
        if (inputEvents.offer(output -> RfbMessages.resizeDesktop(output, size.width(), size.height(),
                screen.id(), screen.flags()))) {
            sentSize = size;
        }
    }

    synchronized void setWindowFocused(boolean focused) {
        if (focused == windowFocused) return;
        windowFocused = focused;
        sendWindowFocus();
    }

    private void sendWindowFocus() {
        if (gpuWindow) {
            boolean focused = windowFocused;
            inputEvents.offer(output -> {
                output.writeByte(2);
                output.writeBoolean(focused);
            });
        }
    }

    void refreshWindow() {
        if (gpuWindow) inputEvents.offer(output -> output.writeByte(3));
    }

    void closeApp() {
        if (!resizeWindow || !inputReady) return;
        if (gpuWindow) {
            inputEvents.offer(output -> output.writeByte(7));
            return;
        }
        inputEvents.offer(output -> {
            RfbMessages.key(output, 0xffe9, true); // Left Alt
            RfbMessages.stroke(output, 0xffc1); // F4
            RfbMessages.key(output, 0xffe9, false);
        });
    }

    static void readServerMessage(DataInputStream input, int type, RfbClipboard clipboard)
            throws IOException {
        switch (type) {
            case 0 -> readInputUpdate(input);
            case 2 -> { } // Bell.
            case 3 -> clipboard.read(input);
            default -> throw new IOException("Unsupported RFB server message.");
        }
    }

    private static void readInputUpdate(DataInputStream input) throws IOException {
        int count = readUpdateRectangleCount(input);
        for (int rectangle = 0; rectangle < count; rectangle++) {
            input.readInt(); // DesktopSize ignores the x and y coordinates.
            int width = input.readUnsignedShort();
            int height = input.readUnsignedShort();
            if (input.readInt() != RfbMessages.DESKTOP_SIZE) {
                throw new IOException("Unexpected rectangle on the RFB input connection.");
            }
            // DesktopSize has no payload. The shared framebuffer supplies the display dimensions.
            checkDimensions(width, height);
        }
    }

    private static int readUpdateRectangleCount(DataInputStream input) throws IOException {
        input.readUnsignedByte();
        int count = input.readUnsignedShort();
        if (count > 4096) throw new IOException("Too many RFB rectangles.");
        return count;
    }

    private static Cursor readCursor(DataInputStream input, int x, int y, int width, int height)
            throws IOException {
        // An empty shape means the server draws the cursor into the frame.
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
        return new Cursor(cursor, x, y);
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
            if (width == 0 || height == 0) return;
            float scale = Math.min((float) availableWidth / width, (float) availableHeight / height);
            float scaledWidth = width * scale;
            float scaledHeight = height * scale;
            float x = (availableWidth - scaledWidth) / 2;
            float y = (availableHeight - scaledHeight) / 2;
            destination.set(x, y, x + scaledWidth, y + scaledHeight);
            if (pixels != null) canvas.drawBitmap(pixels, null, destination, paint);
        }
    }

    void key(int code, int keysym, boolean pressed, boolean repeat) {
        if (inputReady) inputEvents.key(code, keysym, pressed, repeat);
    }

    boolean typeText(CharSequence text) {
        return text.length() == 0 || (inputReady && inputEvents.typeText(text, gpuWindow));
    }

    boolean deleteText(int before, int after) {
        if (!inputReady) return false;
        return inputEvents.offer(out -> {
            for (int i = 0; i < Math.min(before, MAX_DELETE_KEYS); i++) {
                RfbMessages.stroke(out, RfbMessages.BACKSPACE);
            }
            for (int i = 0; i < Math.min(after, MAX_DELETE_KEYS); i++) {
                RfbMessages.stroke(out, RfbMessages.DELETE);
            }
        });
    }

    void pointer(float relativeX, float relativeY, int buttons, int wheel) {
        if (!inputReady) return;
        int width;
        int height;
        synchronized (pixelsLock) {
            if (this.width == 0 || this.height == 0) return;
            width = this.width;
            height = this.height;
        }
        int x = Math.min(width - 1, Math.max(0, (int) (relativeX * width)));
        int y = Math.min(height - 1, Math.max(0, (int) (relativeY * height)));
        inputEvents.pointer(x, y, buttons, wheel);
    }

    private void startInput(DataOutputStream stream) {
        inputReady = true;
        new Thread(() -> {
            try {
                inputEvents.write(stream);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            } catch (IOException error) {
                inputEvents.close();
                closeSockets();
            }
        }, "Ubuntu desktop input").start();
    }

    @Override
    public void close() {
        closed = true;
        clipboard.close();
        inputEvents.close();
        closeSockets();
    }

    private void closeSockets() {
        closeSocket(socket);
        closeSocket(framebufferSocket);
    }

    static void closeSocket(LocalSocket current) {
        if (current != null) {
            try {
                current.shutdownInput();
            } catch (IOException ignored) {
                // The connection may already be closed.
            }
            try {
                current.shutdownOutput();
            } catch (IOException ignored) {
                // The connection may already be closed.
            }
            try {
                current.close();
            } catch (IOException ignored) {
                // The reader handles connection termination.
            }
        }
    }
}
