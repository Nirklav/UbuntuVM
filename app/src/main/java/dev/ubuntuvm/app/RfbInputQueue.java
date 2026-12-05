package dev.ubuntuvm.app;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;

final class RfbInputQueue implements AutoCloseable {
    private static final int CAPACITY = 256;
    private static final int MAX_PENDING_TEXT = 1_048_576;
    private static final int TEXT_CHUNK_SIZE = 512;

    private final Deque<Message> pending = new ArrayDeque<>();
    private final Set<Integer> pressedKeys = new HashSet<>();
    private Pointer nextMovement;
    private int pointerButtons;
    private int pressedButtons;
    private int pendingTextLength;
    private boolean closed;

    @FunctionalInterface
    interface Message {
        void write(DataOutputStream output) throws IOException;

        default boolean hasRemaining() {
            return false;
        }
    }

    private record Pointer(int x, int y, int buttons, int wheel, boolean movement) implements Message {
        @Override
        public void write(DataOutputStream output) throws IOException {
            if (wheel != 0) RfbMessages.pointer(output, x, y, buttons | wheel);
            RfbMessages.pointer(output, x, y, buttons);
        }
    }

    private static final class Text implements Message {
        private final String value;
        private final boolean gpuWindow;
        private int offset;

        Text(String value, boolean gpuWindow) {
            this.value = value;
            this.gpuWindow = gpuWindow;
        }

        @Override
        public void write(DataOutputStream output) throws IOException {
            offset = RfbMessages.typeText(output, value, offset, TEXT_CHUNK_SIZE, gpuWindow);
        }

        @Override
        public boolean hasRemaining() {
            return offset < value.length();
        }
    }

    synchronized void key(int code, int keysym, boolean pressed, boolean repeat) {
        if (closed) return;
        if (!pressed) {
            if (pressedKeys.remove(code)) enqueue(output -> RfbMessages.key(output, keysym, false));
            return;
        }
        boolean newPress = !pressedKeys.contains(code);
        if ((newPress && repeat) || !makeRoom(newPress ? 2 : 1)) return;
        pressedKeys.add(code);
        enqueue(output -> RfbMessages.key(output, keysym, true));
    }

    synchronized void pointer(int x, int y, int buttons, int wheel) {
        if (closed) return;
        // Only a fresh physical press can introduce a button that overload caused us to skip.
        int newButtons = buttons & ~pointerButtons;
        pointerButtons = buttons;
        int heldButtons = pressedButtons & buttons;
        int released = Integer.bitCount(pressedButtons & ~buttons);
        if (newButtons == 0 && released == 0 && wheel == 0) {
            nextMovement = new Pointer(x, y, heldButtons, 0, true);
            notifyAll();
            return;
        }

        int nextButtons = heldButtons | newButtons;
        if (!makeRoom(1 + Integer.bitCount(newButtons) - released)) {
            if (released == 0) return;
            nextButtons = heldButtons;
            wheel = 0;
        }
        pressedButtons = nextButtons;
        enqueue(new Pointer(x, y, nextButtons, wheel, false));
    }

    synchronized boolean typeText(CharSequence value, boolean gpuWindow) {
        if (value.length() == 0) return true;
        if (closed || value.length() > MAX_PENDING_TEXT - pendingTextLength || !makeRoom(1)) return false;
        Text text = new Text(value.toString(), gpuWindow);
        pendingTextLength += text.value.length();
        enqueue(text);
        return true;
    }

    synchronized boolean offer(Message message) {
        if (closed || !makeRoom(1)) return false;
        enqueue(message);
        return true;
    }

    private int usedSlots() {
        // Each accepted down reserves space for its eventual up.
        return pending.size() + pressedKeys.size() + Integer.bitCount(pressedButtons);
    }

    private boolean makeRoom(int slots) {
        int excess = usedSlots() + slots - CAPACITY;
        if (excess <= 0) return true;
        for (Iterator<Message> iterator = pending.iterator(); iterator.hasNext();) {
            if (isMovement(iterator.next())) {
                iterator.remove();
                if (--excess == 0) return true;
            }
        }
        return false;
    }

    private static boolean isMovement(Message message) {
        return message instanceof Pointer pointer && pointer.movement();
    }

    private void enqueue(Message message) {
        // The latest movement stays replaceable until the next ordered message.
        if (nextMovement != null) {
            if (usedSlots() < CAPACITY - 1) pending.addLast(nextMovement);
            nextMovement = null;
        }
        pending.addLast(message);
        notifyAll();
    }

    private synchronized Message take() throws InterruptedException {
        while (!closed && pending.isEmpty() && nextMovement == null) wait();
        Message message = pending.pollFirst();
        if (message == null) {
            message = nextMovement;
            nextMovement = null;
        }
        if (message instanceof Text text) pendingTextLength -= text.value.length();
        return message;
    }

    void write(DataOutputStream stream) throws IOException, InterruptedException {
        DataOutputStream output = new DataOutputStream(new BufferedOutputStream(stream));
        Message message;
        while ((message = take()) != null) {
            do {
                // Legacy framebuffer requests share the stream with input.
                synchronized (stream) {
                    message.write(output);
                    output.flush();
                }
            } while (message.hasRemaining() && !isClosed());
        }
    }

    private synchronized boolean isClosed() {
        return closed;
    }

    @Override
    public synchronized void close() {
        closed = true;
        pending.clear();
        nextMovement = null;
        pressedKeys.clear();
        pendingTextLength = 0;
        notifyAll();
    }
}
