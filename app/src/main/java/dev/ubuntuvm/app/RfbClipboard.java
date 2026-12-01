package dev.ubuntuvm.app;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

final class RfbClipboard {
    private static final int TEXT = 1;
    private static final int CAPS = 1 << 24;
    private static final int REQUEST = 1 << 25;
    private static final int PEEK = 1 << 26;
    private static final int NOTIFY = 1 << 27;
    private static final int PROVIDE = 1 << 28;
    private static final int FORMATS = 0xffff;
    private static final int FEATURES = TEXT | REQUEST | PEEK | NOTIFY | PROVIDE;
    // Leave room for the length, terminator and zlib overhead in TigerVNC's 256 KiB limit.
    private static final int MAX_TEXT_BYTES = 250 * 1024;
    private static final int MAX_MESSAGE_BYTES = 1024 * 1024;

    private final RfbInputQueue output;
    private boolean available;
    private boolean closed;
    private byte[] localText;
    private Consumer<String> receiver;
    private boolean waitingForData;

    RfbClipboard(RfbInputQueue output) {
        this.output = output;
    }

    synchronized boolean available() {
        return available && !closed;
    }

    static byte[] encodeText(String text) {
        if (text.length() >= MAX_TEXT_BYTES || text.indexOf('\0') >= 0) return null;
        byte[] bytes = text.replace("\r\n", "\n").replace('\r', '\n').replace("\n", "\r\n")
                .getBytes(StandardCharsets.UTF_8);
        return bytes.length < MAX_TEXT_BYTES ? bytes : null;
    }

    synchronized boolean send(byte[] text) {
        if (!available() || !offer(NOTIFY | TEXT)) return false;
        // Xvnc can wait until a guest app pastes before requesting the data.
        localText = text;
        return true;
    }

    synchronized boolean request(Consumer<String> receiver) {
        if (!available() || this.receiver != null || !offer(PEEK)) return false;
        this.receiver = receiver;
        waitingForData = false;
        return true;
    }

    synchronized void cancelRequest(Consumer<String> receiver) {
        if (this.receiver == receiver) {
            this.receiver = null;
            waitingForData = false;
        }
    }

    synchronized void close() {
        closed = true;
        receiver = null;
        waitingForData = false;
        localText = null;
    }

    void read(DataInputStream input) throws IOException {
        input.readUnsignedByte();
        input.readUnsignedShort();
        int length = input.readInt();
        if (length == Integer.MIN_VALUE) throw new IOException("Invalid RFB clipboard length.");
        if (length >= 0 || -length < Integer.BYTES) {
            // The original cut-text messages carry Latin-1 only.
            skip(input, Math.abs(length));
            return;
        }
        int flags = input.readInt();
        int payloadLength = -length - Integer.BYTES;
        byte[] payload = null;
        if (payloadLength <= MAX_MESSAGE_BYTES) {
            payload = new byte[payloadLength];
            input.readFully(payload);
        } else {
            skip(input, payloadLength);
        }
        handle(flags, payload);
    }

    private static void skip(DataInputStream input, int length) throws IOException {
        if (input.skipBytes(length) != length) throw new IOException("Incomplete RFB clipboard message.");
    }

    private synchronized void handle(int flags, byte[] payload) {
        if (closed) return;
        if ((flags & CAPS) != 0) {
            int expectedLength = Integer.BYTES * Integer.bitCount(flags & FORMATS);
            if (payload != null && payload.length == expectedLength && (flags & FEATURES) == FEATURES) {
                // Request guest text explicitly by advertising a zero unsolicited size.
                available = output.offer(out -> write(out, CAPS | FEATURES, new byte[Integer.BYTES]));
            }
            return;
        }
        if (!available) return;
        switch (flags & ~FORMATS) {
            case REQUEST -> {
                if ((flags & TEXT) != 0 && localText != null) provideText();
            }
            case PEEK -> offer(localText == null ? NOTIFY : NOTIFY | TEXT);
            case NOTIFY -> {
                if (receiver == null) return;
                if ((flags & TEXT) == 0) completeRequest(null);
                else if (!waitingForData) {
                    waitingForData = offer(REQUEST | TEXT);
                    if (!waitingForData) completeRequest(null);
                }
            }
            case PROVIDE -> {
                if (waitingForData && (flags & TEXT) != 0) completeRequest(decodeText(payload));
            }
            default -> { }
        }
    }

    private void provideText() {
        byte[] text = localText;
        output.offer(out -> {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream data = new DataOutputStream(new DeflaterOutputStream(bytes))) {
                data.writeInt(text.length + 1);
                data.write(text);
                data.writeByte(0);
            }
            write(out, PROVIDE | TEXT, bytes.toByteArray());
        });
    }

    private void completeRequest(String text) {
        Consumer<String> callback = receiver;
        receiver = null;
        waitingForData = false;
        callback.accept(text);
    }

    private static String decodeText(byte[] payload) {
        if (payload == null) return null;
        try (DataInputStream data = new DataInputStream(new InflaterInputStream(
                new ByteArrayInputStream(payload)))) {
            int length = data.readInt();
            if (length <= 0 || length > MAX_TEXT_BYTES) return null;
            byte[] text = new byte[length];
            data.readFully(text);
            if (text[length - 1] != 0) return null;
            String value = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(text, 0, length - 1)).toString();
            return value.indexOf('\0') < 0 ? value.replace("\r\n", "\n") : null;
        } catch (IOException error) {
            return null;
        }
    }

    private boolean offer(int flags) {
        return output.offer(out -> write(out, flags, null));
    }

    private static void write(DataOutputStream out, int flags, byte[] payload) throws IOException {
        out.writeByte(6); // ClientCutText.
        out.writeByte(0);
        out.writeShort(0);
        out.writeInt(-Integer.BYTES - (payload == null ? 0 : payload.length));
        out.writeInt(flags);
        if (payload != null) out.write(payload);
    }
}
