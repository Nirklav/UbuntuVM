package dev.ubuntuvm.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Handler;
import android.os.PersistableBundle;
import android.os.SystemClock;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Shares plain text between Android and the X11 sessions of one running guest. */
final class ClipboardSync implements AutoCloseable {
    private static final String CLIPBOARD_RUN = "dev.ubuntuvm.app.clipboard.run";
    private final ClipboardManager androidClipboard;
    private final CharSequence label;
    private final Handler main;
    private final long runId = SystemClock.elapsedRealtimeNanos();
    private final Set<RfbClipboard> displays = new HashSet<>();
    private final ClipboardManager.OnPrimaryClipChangedListener androidListener = this::readAndroid;
    private Activity focusedWindow;
    private byte[] text;
    private long lastChange;
    private long lastAndroidRead = -1;
    private boolean androidHasText;

    ClipboardSync(Context context, Handler main) {
        androidClipboard = context.getSystemService(ClipboardManager.class);
        label = context.getText(R.string.vm_desktop);
        this.main = main;
        androidClipboard.addPrimaryClipChangedListener(androidListener);
    }

    void setFocused(Activity window, boolean focused) {
        if (focused) {
            focusedWindow = window;
            readAndroid();
        } else if (focusedWindow == window) {
            focusedWindow = null;
        }
    }

    void attach(RfbClipboard display) {
        if (!displays.add(display)) return;
        display.setListener(new RfbClipboard.Listener() {
            @Override
            public void ready() {
                main.post(() -> {
                    if (displays.contains(display) && text != null) display.send(text, lastChange);
                });
            }

            @Override
            public void copied(String value, long timestamp) {
                main.post(() -> readGuest(display, value, timestamp));
            }
        });
    }

    void detach(RfbClipboard display) {
        if (displays.remove(display)) display.setListener(null);
    }

    private ClipDescription androidDescription() {
        // Android only lets a regular app read the clipboard while it has window focus.
        return focusedWindow != null && focusedWindow.hasWindowFocus()
                ? androidClipboard.getPrimaryClipDescription() : null;
    }

    private void readAndroid() {
        ClipDescription description = androidDescription();
        if (description == null || description.getTimestamp() == lastAndroidRead) return;
        if (isOwnClip(description)) return;
        ClipData clip = androidClipboard.getPrimaryClip();
        if (clip == null) return;
        if (isOwnClip(clip.getDescription())) return;
        lastAndroidRead = clip.getDescription().getTimestamp();
        CharSequence value = clip.getItemAt(0).getText();
        byte[] encoded = value == null || value.length() == 0 ? null : RfbClipboard.encodeText(value.toString());
        if (lastAndroidRead < lastChange) {
            androidHasText = text != null && Arrays.equals(encoded, text);
            return;
        }
        lastChange = lastAndroidRead;
        androidHasText = encoded != null;
        if (encoded != null && !Arrays.equals(encoded, text)) publish(encoded, null);
    }

    private void readGuest(RfbClipboard source, String value, long timestamp) {
        if (!displays.contains(source) || timestamp < lastChange) return;
        ClipDescription description = androidDescription();
        if (description != null && description.getTimestamp() > timestamp
                && description.getTimestamp() != lastAndroidRead && !isOwnClip(description)) {
            // A native copy can arrive while the guest is still supplying its selection.
            readAndroid();
            return;
        }
        byte[] encoded = RfbClipboard.encodeText(value);
        if (encoded == null) return;
        lastChange = timestamp;
        if (Arrays.equals(encoded, text)) {
            if (androidHasText && (description != null || focusedWindow == null)) return;
        } else {
            publish(encoded, source);
        }
        androidHasText = true;
        // Android allows writes without focus, so switching to another app can be immediate.
        ClipData clip = ClipData.newPlainText(label, value);
        PersistableBundle extras = new PersistableBundle();
        extras.putLong(CLIPBOARD_RUN, runId);
        clip.getDescription().setExtras(extras);
        androidClipboard.setPrimaryClip(clip);
    }

    private boolean isOwnClip(ClipDescription description) {
        PersistableBundle extras = description.getExtras();
        return extras != null && extras.getLong(CLIPBOARD_RUN) == runId;
    }

    private void publish(byte[] encoded, RfbClipboard source) {
        text = encoded;
        for (RfbClipboard display : displays) {
            if (display != source) display.send(encoded, lastChange);
        }
    }

    @Override
    public void close() {
        androidClipboard.removePrimaryClipChangedListener(androidListener);
        focusedWindow = null;
        for (RfbClipboard display : displays) display.setListener(null);
        displays.clear();
        text = null;
    }
}
