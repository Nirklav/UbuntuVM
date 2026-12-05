package dev.ubuntuvm.app;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Process;
import android.os.Trace;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** Private UML video transport. Protocol fields are big-endian. */
final class MediaCodecBridge implements AutoCloseable {
    private static final String TAG = "UbuntuVM";
    private static final int MAGIC = 0x554d4331; // UMC1
    private static final int OK = 0;
    private static final int AGAIN = 1;
    private static final int END = 2;
    private static final int UNAVAILABLE = 3;
    private static final int SEND = 1;
    private static final int RECEIVE = 2;
    private static final int FLUSH = 3;
    private static final int MAX_PACKET = 8 * 1024 * 1024;
    private static final int MAX_CONFIG = 64 * 1024;
    private static final int MAX_SESSIONS = 4;
    private static final int MSG_NOSIGNAL = 0x4000; // Linux socket flag omitted from the Android SDK.
    private static final byte[] ANNEX_B_START = {0, 0, 0, 1};

    private final String name = "ubuntuvm-codec-" + UUID.randomUUID();
    private final LocalServerSocket server;
    private final Set<LocalSocket> sessions = new HashSet<>();
    private boolean closed;

    MediaCodecBridge() throws IOException {
        server = new LocalServerSocket(name);
        new Thread(this::accept, "UML MediaCodec listener").start();
    }

    String socketName() {
        return name;
    }

    private void accept() {
        try {
            while (true) {
                LocalSocket socket = server.accept();
                int uid;
                try {
                    uid = socket.getPeerCredentials().getUid();
                } catch (IOException error) {
                    socket.close();
                    continue;
                }
                synchronized (this) {
                    if (closed || sessions.size() >= MAX_SESSIONS ||
                            uid != Process.myUid()) {
                        socket.close();
                        continue;
                    }
                    sessions.add(socket);
                }
                new Thread(() -> runSession(socket), "UML MediaCodec decoder").start();
            }
        } catch (IOException error) {
            synchronized (this) {
                if (!closed) Log.w(TAG, "UML MediaCodec listener stopped", error);
            }
        }
    }

    private void runSession(LocalSocket socket) {
        MediaCodec decoder = null;
        try (socket) {
            DataInputStream input = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            DataOutputStream output = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), 65536));
            if (input.readInt() != MAGIC) return;
            String mimeType = switch (input.readInt()) {
                case 1 -> MediaFormat.MIMETYPE_VIDEO_AVC;
                case 2 -> MediaFormat.MIMETYPE_VIDEO_VP8;
                case 3 -> MediaFormat.MIMETYPE_VIDEO_VP9;
                case 4 -> MediaFormat.MIMETYPE_VIDEO_AV1;
                default -> null;
            };
            int width = input.readInt();
            int height = input.readInt();
            int configSize = input.readInt();
            byte[] av1Config = null;
            if (mimeType != null && validSize(width, height) && configSize >= 0 && configSize <= MAX_CONFIG) {
                byte[] config = new byte[configSize];
                input.readFully(config);
                decoder = openDecoder(mimeType, width, height, config);
                if (mimeType.equals(MediaFormat.MIMETYPE_VIDEO_AV1)) av1Config = config;
            }
            output.writeInt(decoder == null ? UNAVAILABLE : OK);
            output.flush();
            if (decoder != null) new Decoder(decoder, input, output, socket.getFileDescriptor(), av1Config).run();
        } catch (EOFException ignored) {
        } catch (IOException | RuntimeException error) {
            synchronized (this) {
                if (!closed) Log.d(TAG, "UML MediaCodec session ended", error);
            }
        } finally {
            release(decoder);
            synchronized (this) {
                sessions.remove(socket);
            }
        }
    }

    private static boolean validSize(int width, int height) {
        return width > 0 && height > 0 && width <= 4096 && height <= 4096 &&
                (long) width * height <= 4096 * 2304;
    }

    private static MediaCodec openDecoder(String mime, int width, int height, byte[] config) {
        boolean av1 = mime.equals(MediaFormat.MIMETYPE_VIDEO_AV1);
        // Older guests always send empty AV1 config. Reject before acknowledging the session.
        if (av1 && !validAv1Config(config)) return null;
        MediaFormat format = MediaFormat.createVideoFormat(mime, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        if (mime.equals(MediaFormat.MIMETYPE_VIDEO_AVC)) setAvcConfig(format, config);
        if (av1) format.setByteBuffer("csd-0", ByteBuffer.wrap(config));
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder() || !info.isHardwareAccelerated() || info.isAlias()) continue;
            MediaCodec codec = null;
            try {
                if (!info.getCapabilitiesForType(mime).isFormatSupported(format)) continue;
                codec = MediaCodec.createByCodecName(info.getName());
                codec.configure(format, null, null, 0);
                codec.start();
                Log.i(TAG, "UML MediaCodec: " + info.getName() + " " + mime + " " + width + "x" + height);
                return codec;
            } catch (IOException | IllegalArgumentException | IllegalStateException error) {
                release(codec);
            }
        }
        return null;
    }

    private static boolean validAv1Config(byte[] config) {
        // av1C version 1, Main profile, 8-bit 4:2:0.
        if (config.length < 4 || config[0] != (byte) 0x81 ||
                (config[1] & 0xe0) != 0 || (config[2] & 0x7c) != 0x0c) return false;

        // configOBUs is optional. Each OBU must have a size field and fit in the record.
        for (int offset = 4; offset < config.length;) {
            int header = config[offset++] & 0xff;
            if ((header & 0x83) != 0x02) return false;
            if ((header & 0x04) != 0) offset++;
            long size = 0;
            for (int shift = 0;; shift += 7) {
                if (offset >= config.length || shift == 56) return false;
                int value = config[offset++] & 0xff;
                size |= (long) (value & 0x7f) << shift;
                if ((value & 0x80) == 0) break;
            }
            if (size > config.length - offset) return false;
            offset += (int) size;
        }
        return true;
    }

    private static void setAvcConfig(MediaFormat format, byte[] config) {
        ByteArrayOutputStream sps = new ByteArrayOutputStream();
        ByteArrayOutputStream pps = new ByteArrayOutputStream();
        int start = startCode(config, 0);
        while (start < config.length) {
            int nal = start + (config[start + 2] == 1 ? 3 : 4);
            if (nal >= config.length) break;
            int end = startCode(config, nal + 1);
            int type = config[nal] & 31;
            if (type == 7 || type == 8) {
                ByteArrayOutputStream target = type == 7 ? sps : pps;
                target.write(ANNEX_B_START, 0, ANNEX_B_START.length);
                target.write(config, nal, end - nal);
            }
            start = end;
        }
        if (sps.size() > 0 && pps.size() > 0) {
            format.setByteBuffer("csd-0", ByteBuffer.wrap(sps.toByteArray()));
            format.setByteBuffer("csd-1", ByteBuffer.wrap(pps.toByteArray()));
        }
    }

    private static int startCode(byte[] data, int offset) {
        for (int i = offset; i + 2 < data.length; i++) {
            if (data[i] == 0 && data[i + 1] == 0 &&
                    (data[i + 2] == 1 || (data[i + 2] == 0 && i + 3 < data.length && data[i + 3] == 1))) {
                return i;
            }
        }
        return data.length;
    }

    private static void release(MediaCodec decoder) {
        if (decoder != null) {
            try {
                decoder.release();
            } catch (RuntimeException error) {
                Log.w(TAG, "UML MediaCodec release failed", error);
            }
        }
    }

    private static final class Decoder {
        private final MediaCodec codec;
        private final DataInputStream input;
        private final DataOutputStream output;
        private final FileDescriptor socket;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private final byte[] row = new byte[4096];
        private final byte[] chunk = new byte[65536];
        private byte[] av1Config;
        private boolean resendAv1Config;
        private boolean ended;

        Decoder(MediaCodec codec, DataInputStream input, DataOutputStream output,
                FileDescriptor socket, byte[] av1Config) {
            this.codec = codec;
            this.input = input;
            this.output = output;
            this.socket = socket;
            this.av1Config = av1Config;
        }

        void run() throws IOException {
            while (true) {
                switch (input.readInt()) {
                    case SEND -> send();
                    case RECEIVE -> receive(input.readInt() != 0);
                    case FLUSH -> {
                        codec.flush();
                        resendAv1Config = av1Config != null;
                        ended = false;
                        output.writeInt(OK);
                    }
                    default -> throw new IOException("Invalid MediaCodec request");
                }
                output.flush();
            }
        }

        private void send() throws IOException {
            boolean endOfStream = input.readInt() != 0;
            long timestamp = input.readLong();
            int size = input.readInt();
            if (size < 0 || size > MAX_PACKET || endOfStream != (size == 0)) {
                throw new IOException("Invalid MediaCodec input size");
            }
            int index = dequeuePacketBuffer();
            ByteBuffer buffer = index < 0 ? null : codec.getInputBuffer(index);
            if (index >= 0 && (buffer == null || size > buffer.remaining())) {
                throw new IOException("MediaCodec input too large");
            }
            for (int remaining = size; remaining > 0;) {
                int bytes = Math.min(remaining, chunk.length);
                input.readFully(chunk, 0, bytes);
                if (buffer != null) buffer.put(chunk, 0, bytes);
                remaining -= bytes;
            }
            if (index < 0) {
                output.writeInt(AGAIN);
                return;
            }
            codec.queueInputBuffer(index, 0, size, timestamp,
                    endOfStream ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
            output.writeInt(OK);
        }

        private int dequeuePacketBuffer() throws IOException {
            int index = codec.dequeueInputBuffer(0);
            if (index < 0 || !resendAv1Config) return index;
            ByteBuffer buffer = codec.getInputBuffer(index);
            if (buffer == null || av1Config.length > buffer.remaining()) {
                throw new IOException("MediaCodec AV1 config too large");
            }
            buffer.put(av1Config);
            codec.queueInputBuffer(index, 0, av1Config.length, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
            resendAv1Config = false;
            return codec.dequeueInputBuffer(0);
        }

        private void receive(boolean draining) throws IOException {
            if (ended) {
                output.writeInt(END);
                return;
            }
            int index;
            do {
                index = codec.dequeueOutputBuffer(info, draining ? 20000 : 0);
                // A flush can discard the initial config until MediaCodec reports output.
                if (!resendAv1Config && (index >= 0 || index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED)) {
                    av1Config = null;
                }
            } while (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ||
                    index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED);
            if (index < 0) {
                output.writeInt(AGAIN);
                return;
            }
            try {
                ended = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                if (info.size == 0 || (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    output.writeInt(ended ? END : AGAIN);
                    return;
                }
                try (Image image = codec.getOutputImage(index)) {
                    if (image == null || image.getFormat() != ImageFormat.YUV_420_888) {
                        throw new IOException("MediaCodec did not return flexible YUV420");
                    }
                    Rect crop = image.getCropRect();
                    int width = crop.width(), height = crop.height();
                    Image.Plane[] planes = image.getPlanes();
                    if (!validSize(width, height) || planes.length != 3 ||
                            crop.left < 0 || crop.top < 0 || crop.right > image.getWidth() ||
                            crop.bottom > image.getHeight() || (crop.left & 1) != 0 || (crop.top & 1) != 0) {
                        throw new IOException("Invalid MediaCodec output geometry");
                    }
                    MediaFormat format = codec.getOutputFormat(index);
                    output.writeInt(OK);
                    output.writeInt(width);
                    output.writeInt(height);
                    output.writeLong(info.presentationTimeUs);
                    output.writeInt(format.getInteger(MediaFormat.KEY_COLOR_RANGE, 0));
                    output.writeInt(format.getInteger(MediaFormat.KEY_COLOR_STANDARD, 0));
                    output.writeInt(format.getInteger(MediaFormat.KEY_COLOR_TRANSFER, 0));
                    Trace.beginSection("UbuntuVM MediaCodec planes to guest");
                    try {
                        copyPlane(planes[0], crop.left, crop.top, width, height);
                        copyPlane(planes[1], crop.left / 2, crop.top / 2, (width + 1) / 2, (height + 1) / 2);
                        copyPlane(planes[2], crop.left / 2, crop.top / 2, (width + 1) / 2, (height + 1) / 2);
                    } finally {
                        Trace.endSection();
                    }
                }
            } finally {
                codec.releaseOutputBuffer(index, false);
            }
        }

        private void copyPlane(Image.Plane plane, int x, int y, int width, int height) throws IOException {
            ByteBuffer pixels = plane.getBuffer();
            int rowStride = plane.getRowStride(), pixelStride = plane.getPixelStride();
            long start = pixels.position() + (long) y * rowStride + (long) x * pixelStride;
            long end = start + (long) (height - 1) * rowStride + (long) (width - 1) * pixelStride;
            if (rowStride <= 0 || pixelStride <= 0 || end >= pixels.limit()) {
                throw new IOException("Invalid MediaCodec plane layout");
            }
            if (pixels.isDirect() && pixelStride == 1 && (rowStride == width || height == 1)) {
                sendPackedPlane(pixels, (int) start, (int) end + 1);
                return;
            }
            for (int i = 0; i < height; i++) {
                int offset = (int) (start + (long) i * rowStride);
                if (pixelStride == 1) {
                    pixels.position(offset);
                    pixels.get(row, 0, width);
                } else {
                    for (int j = 0; j < width; j++) row[j] = pixels.get(offset + j * pixelStride);
                }
                output.write(row, 0, width);
            }
        }

        private void sendPackedPlane(ByteBuffer pixels, int start, int end) throws IOException {
            // Keep the frame header and any previous plane ahead of the direct write.
            output.flush();
            ByteBuffer packed = pixels.duplicate();
            packed.position(start);
            packed.limit(end);
            try {
                while (packed.hasRemaining()) {
                    if (Os.sendto(socket, packed, MSG_NOSIGNAL, null, 0) <= 0) {
                        throw new EOFException("MediaCodec frame socket closed");
                    }
                }
            } catch (ErrnoException error) {
                throw error.rethrowAsIOException();
            }
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        try {
            server.close();
        } catch (IOException ignored) {}
        for (LocalSocket socket : sessions) {
            try {
                socket.shutdownInput();
                socket.shutdownOutput();
            } catch (IOException ignored) {}
        }
    }
}
