package dev.ubuntuvm.app;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.net.LocalSocket;
import android.os.Build;
import android.util.Log;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class AudioBridge implements AutoCloseable {
    private static final String TAG = "UbuntuVM";
    private static final long RECONNECT_DELAY_MS = 1500;
    private static final int HANDSHAKE_TIMEOUT_MS = 5000;
    private static final int MAX_PAYLOAD_BYTES = 65536;

    private static final int MSG_PLAYBACK_START = 0x01;
    private static final int MSG_PLAYBACK_STOP = 0x02;
    private static final int MSG_PLAYBACK_DATA = 0x03;
    private static final int MSG_CAPTURE_START = 0x11;
    private static final int MSG_CAPTURE_STOP = 0x12;
    private static final int MSG_CAPTURE_DATA = 0x13;
    private static final int MSG_CAPTURE_STATE = 0x14;
    private static final int FORMAT_S16LE = 1;

    @FunctionalInterface
    interface SocketConnector {
        LocalSocket connect() throws IOException;
    }

    private final Context context;
    private final AudioManager audioManager;
    private final SocketConnector connector;
    private final String token;
    private final Runnable onCaptureError;
    private final Runnable onBecomingNoisy;
    private final Object stateLock = new Object();
    private final Object trackLock = new Object();
    private final Object captureLock = new Object();
    private final Object writeLock = new Object();
    private final ExecutorService stateSender = Executors.newSingleThreadExecutor();
    private final AudioAttributes playbackAttributes = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
            .build();

    private volatile boolean closed;
    private volatile boolean outputMuted;
    private volatile boolean focusPaused;
    private volatile boolean focusDucked;
    private volatile boolean micEnabled;
    private volatile boolean captureRequested;
    private volatile OutputStream activeOutput;
    private volatile long captureGen;
    private volatile AudioRecord activeRecorder;

    private Thread readerThread;
    private LocalSocket activeSocket;
    private boolean noisyReceiverRegistered;
    private AudioFocusRequest focusRequest;
    private boolean hasAudioFocus;

    private AudioTrack track;
    private int trackRate;
    private int trackChannels;

    private int captureRate = 48000;
    private int captureChannels = 1;
    private Thread captureThread;

    private final AudioManager.OnAudioFocusChangeListener focusListener = focusChange -> {
        synchronized (trackLock) {
            if (closed) return;
            switch (focusChange) {
                case AudioManager.AUDIOFOCUS_LOSS -> {
                    focusPaused = true;
                    focusDucked = false;
                    hasAudioFocus = false;
                    pauseTrackLocked();
                    abandonAudioFocusLocked();
                }
                case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    focusPaused = true;
                    focusDucked = false;
                    hasAudioFocus = false;
                    pauseTrackLocked();
                }
                case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    focusDucked = true;
                    if (track != null) {
                        try {
                            track.setVolume(0.2f);
                        } catch (IllegalStateException ignored) {
                        }
                    }
                }
                case AudioManager.AUDIOFOCUS_GAIN -> {
                    focusPaused = false;
                    focusDucked = false;
                    hasAudioFocus = true;
                    if (!outputMuted && track != null) {
                        try {
                            track.setVolume(1.0f);
                            track.play();
                        } catch (IllegalStateException ignored) {
                            pauseTrackLocked();
                        }
                    }
                }
                default -> {
                }
            }
        }
    };

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            if (closed || outputMuted) return;
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())
                    && onBecomingNoisy != null) {
                onBecomingNoisy.run();
            }
        }
    };

    AudioBridge(Context context, SocketConnector connector, String token,
                Runnable onCaptureError, Runnable onBecomingNoisy) {
        this.context = context.getApplicationContext();
        this.audioManager = this.context.getSystemService(AudioManager.class);
        this.connector = connector;
        this.token = token;
        this.onCaptureError = onCaptureError;
        this.onBecomingNoisy = onBecomingNoisy;
    }

    void start() {
        synchronized (stateLock) {
            if (closed || readerThread != null) return;
            registerNoisyReceiverLocked();
            readerThread = new Thread(this::runLoop, "UbuntuVM audio bridge");
            readerThread.start();
        }
    }

    private void registerNoisyReceiverLocked() {
        if (noisyReceiverRegistered) return;
        IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                context.registerReceiver(noisyReceiver, filter);
            }
            noisyReceiverRegistered = true;
        } catch (RuntimeException error) {
            Log.w(TAG, "Cannot register noisy audio receiver", error);
        }
    }

    private void unregisterNoisyReceiverLocked() {
        if (!noisyReceiverRegistered) return;
        noisyReceiverRegistered = false;
        try {
            context.unregisterReceiver(noisyReceiver);
        } catch (RuntimeException ignored) {
        }
    }

    boolean isOutputMuted() {
        return outputMuted;
    }

    void setOutputMuted(boolean muted) {
        outputMuted = muted;
        synchronized (trackLock) {
            if (muted) {
                pauseTrackLocked();
                abandonAudioFocusLocked();
                return;
            }
            focusPaused = false;
            focusDucked = false;
            if (track == null) return;
            if (!requestAudioFocusLocked()) {
                focusPaused = true;
                return;
            }
            try {
                track.setVolume(1.0f);
                track.play();
            } catch (IllegalStateException ignored) {
                pauseTrackLocked();
            }
        }
    }

    boolean isMicrophoneEnabled() {
        return micEnabled;
    }

    void setMicrophoneEnabled(boolean enabled) {
        synchronized (stateLock) {
            if (micEnabled == enabled) return;
            micEnabled = enabled;
            updateCaptureLocked();
        }
    }

    @Override
    public void close() {
        Thread reader;
        LocalSocket socket;
        synchronized (stateLock) {
            if (closed) return;
            closed = true;
            unregisterNoisyReceiverLocked();
            captureRequested = false;
            stopCaptureLocked();
            socket = activeSocket;
            activeSocket = null;
            activeOutput = null;
            reader = readerThread;
        }
        synchronized (trackLock) {
            pauseTrackLocked();
            abandonAudioFocusLocked();
            if (reader == null) releaseTrackLocked();
        }
        stateSender.shutdownNow();
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
        if (reader != null) reader.interrupt();
    }

    private void runLoop() {
        byte[] payload = new byte[MAX_PAYLOAD_BYTES];
        while (!closed) {
            LocalSocket socket = null;
            try {
                socket = connector.connect();
                synchronized (stateLock) {
                    if (closed) break;
                    activeSocket = socket;
                }
                socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
                OutputStream output = socket.getOutputStream();
                DataInputStream input = new DataInputStream(socket.getInputStream());

                byte[] greeting = ("UVAU1 " + token + "\n").getBytes(StandardCharsets.US_ASCII);
                output.write(greeting);
                output.flush();
                if (input.readUnsignedByte() != 0) {
                    throw new IOException("Audio bridge rejected handshake.");
                }
                socket.setSoTimeout(0);

                synchronized (stateLock) {
                    if (closed) break;
                    activeOutput = output;
                }

                while (!closed) {
                    int type = input.readUnsignedByte();
                    int length = input.readInt();
                    if (length < 0 || length > MAX_PAYLOAD_BYTES) {
                        throw new IOException("Invalid audio frame length: " + length);
                    }
                    if (length > 0) input.readFully(payload, 0, length);
                    handleMessage(type, payload, length);
                }
            } catch (EOFException ignored) {
                // Guest audio bridge closed; reconnect below.
            } catch (IOException error) {
                if (!closed) Log.d(TAG, "Audio bridge disconnected: " + error.getMessage());
            } finally {
                synchronized (stateLock) {
                    captureRequested = false;
                    stopCaptureLocked();
                    activeSocket = null;
                    activeOutput = null;
                }
                synchronized (trackLock) {
                    releaseTrackLocked();
                }
                if (socket != null) {
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                    }
                }
            }

            if (!closed) {
                try {
                    Thread.sleep(RECONNECT_DELAY_MS);
                } catch (InterruptedException interrupted) {
                    if (closed) break;
                }
            }
        }
    }

    private void handleMessage(int type, byte[] payload, int length) {
        switch (type) {
            case MSG_PLAYBACK_START -> {
                if (length < 6) return;
                int rate = readIntBE(payload, 0);
                int channels = payload[4] & 0xff;
                int format = payload[5] & 0xff;
                if (format != FORMAT_S16LE || rate < 8000 || rate > 192000 || (channels != 1 && channels != 2)) {
                    return;
                }
                synchronized (trackLock) {
                    focusPaused = false;
                    focusDucked = false;
                    ensureTrackLocked(rate, channels);
                }
            }
            case MSG_PLAYBACK_STOP -> {
                synchronized (trackLock) {
                    releaseTrackLocked();
                }
            }
            case MSG_PLAYBACK_DATA -> {
                if (outputMuted || focusPaused || length <= 0) return;
                writePlayback(payload, length);
            }
            case MSG_CAPTURE_START -> {
                if (length < 6) return;
                int rate = readIntBE(payload, 0);
                int channels = payload[4] & 0xff;
                int format = payload[5] & 0xff;
                if (format != FORMAT_S16LE || rate < 8000 || rate > 192000 || (channels != 1 && channels != 2)) {
                    return;
                }
                synchronized (stateLock) {
                    captureRequested = true;
                    captureRate = rate;
                    captureChannels = channels;
                    updateCaptureLocked();
                }
            }
            case MSG_CAPTURE_STOP -> {
                synchronized (stateLock) {
                    captureRequested = false;
                    updateCaptureLocked();
                }
            }
            default -> {
            }
        }
    }

    private void writePlayback(byte[] pcm, int length) {
        AudioTrack currentTrack;
        int rate;
        int channels;
        synchronized (trackLock) {
            if (outputMuted || focusPaused || closed) return;
            if (track == null) {
                ensureTrackLocked(trackRate > 0 ? trackRate : 48000, trackChannels > 0 ? trackChannels : 2);
            }
            if (track == null || focusPaused) return;
            currentTrack = track;
            rate = trackRate;
            channels = trackChannels;
        }
        int frameBytes = channels * 2;
        int aligned = length - (length % frameBytes);
        int offset = 0;
        int zeroRetries = 0;
        while (offset < aligned && !closed && !outputMuted && !focusPaused) {
            int written;
            try {
                written = currentTrack.write(pcm, offset, aligned - offset, AudioTrack.WRITE_NON_BLOCKING);
            } catch (IllegalStateException error) {
                Log.w(TAG, "AudioTrack.write threw IllegalStateException, rebuilding", error);
                synchronized (trackLock) {
                    if (closed || outputMuted || focusPaused) return;
                    releaseTrackLocked();
                    ensureTrackLocked(rate, channels);
                    if (track == null || focusPaused) return;
                    currentTrack = track;
                }
                continue;
            }
            if (written > 0) {
                offset += written;
                zeroRetries = 0;
            } else if (written == 0) {
                if (++zeroRetries > 50) return;
                try {
                    Thread.sleep(2);
                } catch (InterruptedException interrupted) {
                    return;
                }
            } else {
                Log.w(TAG, "AudioTrack.write failed (" + written + "), rebuilding track");
                synchronized (trackLock) {
                    if (closed || outputMuted || focusPaused) return;
                    releaseTrackLocked();
                    ensureTrackLocked(rate, channels);
                    if (track == null || focusPaused) return;
                    currentTrack = track;
                }
            }
        }
    }

    private void ensureTrackLocked(int rate, int channels) {
        if (track != null && trackRate == rate && trackChannels == channels) {
            if (!outputMuted && !focusPaused) {
                if (requestAudioFocusLocked()) {
                    try {
                        track.setVolume(focusDucked ? 0.2f : 1.0f);
                        track.play();
                    } catch (IllegalStateException ignored) {
                        releaseTrackLocked();
                    }
                } else {
                    focusPaused = true;
                }
            }
            if (track != null) return;
        }
        releaseTrackLocked();
        int channelMask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
        int minBuffer = AudioTrack.getMinBufferSize(rate, channelMask, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuffer <= 0) {
            Log.w(TAG, "Invalid AudioTrack buffer size for " + rate + " Hz, " + channels + " ch");
            return;
        }
        int frameBytes = channels * 2;
        int targetBuffer = Math.max(minBuffer * 2, (rate * frameBytes) / 25); // ~40 ms minimum
        targetBuffer = ((targetBuffer + frameBytes - 1) / frameBytes) * frameBytes;
        try {
            AudioTrack built = new AudioTrack.Builder()
                    .setAudioAttributes(playbackAttributes)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(rate)
                            .setChannelMask(channelMask)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .setBufferSizeInBytes(targetBuffer)
                    .build();
            if (!outputMuted && !focusPaused) {
                if (requestAudioFocusLocked()) {
                    built.setVolume(focusDucked ? 0.2f : 1.0f);
                    built.play();
                } else {
                    focusPaused = true;
                }
            }
            track = built;
            trackRate = rate;
            trackChannels = channels;
        } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException error) {
            Log.w(TAG, "Cannot create AudioTrack", error);
        }
    }

    private void pauseTrackLocked() {
        if (track == null) return;
        try {
            track.pause();
            track.flush();
        } catch (IllegalStateException ignored) {
        }
    }

    private boolean requestAudioFocusLocked() {
        if (audioManager == null) return true;
        if (hasAudioFocus) return true;
        if (focusRequest == null) {
            focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(playbackAttributes)
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener(focusListener)
                    .build();
        }
        int result = audioManager.requestAudioFocus(focusRequest);
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        return hasAudioFocus;
    }

    private void abandonAudioFocusLocked() {
        if (audioManager != null && focusRequest != null) {
            audioManager.abandonAudioFocusRequest(focusRequest);
        }
        hasAudioFocus = false;
    }

    private void releaseTrackLocked() {
        abandonAudioFocusLocked();
        if (track == null) return;
        AudioTrack old = track;
        track = null;
        try {
            old.pause();
            old.flush();
            old.stop();
        } catch (IllegalStateException ignored) {
        }
        old.release();
    }

    private void updateCaptureLocked() {
        OutputStream output = activeOutput;
        boolean shouldCapture = !closed && output != null && captureRequested && micEnabled
                && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        if (shouldCapture) {
            if (captureThread != null && captureThread.isAlive()) return;
            long gen = ++captureGen;
            int rate = captureRate;
            int channels = captureChannels;
            Thread thread = new Thread(() -> runCapture(gen, rate, channels, output), "UbuntuVM audio capture");
            captureThread = thread;
            thread.start();
        } else {
            long gen = stopCaptureLocked();
            enqueueCaptureState(gen, output, false);
        }
    }

    private long stopCaptureLocked() {
        long gen = ++captureGen;
        AudioRecord recorder = activeRecorder;
        activeRecorder = null;
        if (recorder != null) {
            try {
                recorder.stop();
            } catch (IllegalStateException ignored) {
            }
        }
        Thread thread = captureThread;
        captureThread = null;
        if (thread != null) thread.interrupt();
        return gen;
    }

    private void runCapture(long gen, int rate, int channels, OutputStream output) {
        // Serialize AudioRecord hardware lifecycle so a restarted capture never overlaps a releasing recorder.
        synchronized (captureLock) {
            if (closed || gen != captureGen || !captureRequested || !micEnabled || activeOutput != output) {
                return;
            }
            int channelMask = channels == 1 ? AudioFormat.CHANNEL_IN_MONO : AudioFormat.CHANNEL_IN_STEREO;
            int minBuffer = AudioRecord.getMinBufferSize(rate, channelMask, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuffer <= 0) {
                Log.w(TAG, "Invalid AudioRecord buffer size for " + rate + " Hz, " + channels + " ch");
                reportCaptureFailure(gen, output);
                return;
            }
            int frameBytes = channels * 2;
            int chunkBytes = ((rate / 50) * frameBytes); // 20 ms
            int bufferBytes = Math.max(minBuffer * 2, chunkBytes * 5);

            AudioRecord recorder;
            try {
                recorder = new AudioRecord.Builder()
                        .setAudioSource(MediaRecorder.AudioSource.MIC)
                        .setAudioFormat(new AudioFormat.Builder()
                                .setSampleRate(rate)
                                .setChannelMask(channelMask)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build())
                        .setBufferSizeInBytes(bufferBytes)
                        .build();
            } catch (SecurityException | IllegalArgumentException | UnsupportedOperationException error) {
                Log.w(TAG, "Cannot create AudioRecord", error);
                reportCaptureFailure(gen, output);
                return;
            }
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                recorder.release();
                reportCaptureFailure(gen, output);
                return;
            }

            try {
                synchronized (stateLock) {
                    if (closed || gen != captureGen || !captureRequested || !micEnabled || activeOutput != output) {
                        return;
                    }
                    recorder.startRecording();
                    activeRecorder = recorder;
                }
                sendCaptureState(gen, output, true);
                byte[] buffer = new byte[chunkBytes];
                while (!closed && gen == captureGen && captureRequested && micEnabled && activeOutput == output) {
                    int read = recorder.read(buffer, 0, buffer.length);
                    if (read > 0) {
                        int aligned = read - (read % frameBytes);
                        if (aligned > 0) sendFrame(output, MSG_CAPTURE_DATA, buffer, aligned);
                    } else if (read < 0) {
                        Log.w(TAG, "AudioRecord.read failed: " + read);
                        break;
                    }
                }
            } catch (IllegalStateException | IOException error) {
                if (!closed && gen == captureGen && captureRequested && micEnabled) {
                    Log.d(TAG, "Audio capture stopped: " + error.getMessage());
                }
            } finally {
                synchronized (stateLock) {
                    if (activeRecorder == recorder) activeRecorder = null;
                    if (captureThread == Thread.currentThread()) captureThread = null;
                }
                try {
                    recorder.stop();
                } catch (IllegalStateException ignored) {
                }
                recorder.release();
                sendCaptureState(gen, output, false);
            }
        }
    }

    private void reportCaptureFailure(long gen, OutputStream output) {
        sendCaptureState(gen, output, false);
        if (onCaptureError != null && !closed && gen == captureGen) {
            onCaptureError.run();
        }
    }

    private void enqueueCaptureState(long gen, OutputStream output, boolean active) {
        if (output == null || closed) return;
        try {
            stateSender.execute(() -> sendCaptureState(gen, output, active));
        } catch (RuntimeException ignored) {
        }
    }

    private void sendCaptureState(long gen, OutputStream output, boolean active) {
        if (output == null) return;
        try {
            synchronized (writeLock) {
                if (gen != captureGen || activeOutput != output) return;
                writeFrameLocked(output, MSG_CAPTURE_STATE, new byte[]{(byte) (active ? 1 : 0)}, 1);
            }
        } catch (IOException ignored) {
        }
    }

    private void sendFrame(OutputStream output, int type, byte[] payload, int length) throws IOException {
        synchronized (writeLock) {
            if (activeOutput != output) throw new IOException("Audio socket changed");
            writeFrameLocked(output, type, payload, length);
        }
    }

    private static void writeFrameLocked(OutputStream output, int type, byte[] payload, int length) throws IOException {
        byte[] header = new byte[5];
        header[0] = (byte) type;
        header[1] = (byte) (length >>> 24);
        header[2] = (byte) (length >>> 16);
        header[3] = (byte) (length >>> 8);
        header[4] = (byte) length;
        output.write(header);
        if (length > 0) output.write(payload, 0, length);
        output.flush();
    }

    private static int readIntBE(byte[] data, int offset) {
        return ((data[offset] & 0xff) << 24)
                | ((data[offset + 1] & 0xff) << 16)
                | ((data[offset + 2] & 0xff) << 8)
                | (data[offset + 3] & 0xff);
    }
}
