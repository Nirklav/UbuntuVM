/*
 * Copyright (C) 2026 Anton Ohol
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.ubuntuvm.app;

import java.io.DataOutputStream;
import java.io.IOException;

/**
 * Encodes RFB (RFC 6143) client-to-server messages, TigerVNC extensions,
 * and UbuntuVM's window-text input markers.
 */
final class RfbMessages {
    // RFB encoding and pseudo-encoding identifiers (RFC 6143 + extensions).
    static final int RAW = 0;
    static final int CURSOR = -239;
    static final int DESKTOP_SIZE = -223;
    static final int EXTENDED_DESKTOP_SIZE = -308;
    private static final int EXTENDED_CLIPBOARD = 0xc0a1e5ce;

    // X11 keysyms for common control keys.
    static final int BACKSPACE = 0xff08;
    static final int TAB = 0xff09;
    static final int RETURN = 0xff0d;
    static final int DELETE = 0xffff;

    // UbuntuVM window-stream text markers carried in KeyEvent padding bytes.
    static final int WINDOW_TEXT_REJECTED = 1;
    private static final int WINDOW_TEXT_CHAR = 0x0100;
    private static final int WINDOW_TEXT_FLUSH = 0x0101;

    // RFB client-to-server message types.
    private static final int MSG_SET_PIXEL_FORMAT = 0;
    private static final int MSG_SET_ENCODINGS = 2;
    private static final int MSG_FRAMEBUFFER_UPDATE_REQUEST = 3;
    private static final int MSG_KEY_EVENT = 4;
    private static final int MSG_POINTER_EVENT = 5;
    private static final int MSG_SET_DESKTOP_SIZE = 251;

    private static final int UNICODE_KEYSYM_OFFSET = 0x01000000;

    private RfbMessages() {}

    static void configureFramebuffer(DataOutputStream output, boolean resizeWindow) throws IOException {
        writeBgrx32PixelFormat(output);
        writeEncodings(output, false, resizeWindow);
    }

    static void configureEncodings(DataOutputStream output, boolean inputOnly) throws IOException {
        writeEncodings(output, inputOnly, false);
    }

    private static void writeBgrx32PixelFormat(DataOutputStream output) throws IOException {
        output.writeByte(MSG_SET_PIXEL_FORMAT);
        output.writeByte(0);
        output.writeShort(0); // 3 bytes padding
        output.writeByte(32); // bits-per-pixel
        output.writeByte(24); // depth
        output.writeByte(0);  // big-endian-flag (little-endian)
        output.writeByte(1);  // true-colour-flag
        output.writeShort(255); // red-max
        output.writeShort(255); // green-max
        output.writeShort(255); // blue-max
        output.writeByte(16); // red-shift
        output.writeByte(8);  // green-shift
        output.writeByte(0);  // blue-shift
        output.writeByte(0);
        output.writeShort(0); // 3 bytes padding
    }

    private static void writeEncodings(DataOutputStream output, boolean inputOnly, boolean resizeWindow)
            throws IOException {
        int desktopEncoding = resizeWindow ? EXTENDED_DESKTOP_SIZE : DESKTOP_SIZE;
        int[] encodings = inputOnly
                ? new int[] { desktopEncoding, EXTENDED_CLIPBOARD }
                : new int[] { RAW, CURSOR, desktopEncoding, EXTENDED_CLIPBOARD };
        output.writeByte(MSG_SET_ENCODINGS);
        output.writeByte(0); // padding
        output.writeShort(encodings.length);
        for (int encoding : encodings) {
            output.writeInt(encoding);
        }
    }

    static void resizeDesktop(DataOutputStream output, int width, int height, int id, int flags)
            throws IOException {
        output.writeByte(MSG_SET_DESKTOP_SIZE);
        output.writeByte(0); // padding
        output.writeShort(width);
        output.writeShort(height);
        output.writeByte(1); // number-of-screens
        output.writeByte(0); // padding
        output.writeInt(id);
        output.writeShort(0); // x-position
        output.writeShort(0); // y-position
        output.writeShort(width);
        output.writeShort(height);
        output.writeInt(flags);
    }

    static void requestUpdate(DataOutputStream output, int width, int height, boolean incremental)
            throws IOException {
        output.writeByte(MSG_FRAMEBUFFER_UPDATE_REQUEST);
        output.writeByte(incremental ? 1 : 0);
        output.writeShort(0); // x-position
        output.writeShort(0); // y-position
        output.writeShort(width);
        output.writeShort(height);
    }

    static void key(DataOutputStream output, int keysym, boolean pressed) throws IOException {
        writeKeyEvent(output, keysym, pressed, 0);
    }

    private static void writeKeyEvent(DataOutputStream output, int keysym, boolean pressed, int marker)
            throws IOException {
        output.writeByte(MSG_KEY_EVENT);
        output.writeByte(pressed ? 1 : 0);
        // Padding bytes are ignored by standard RFB servers and carry text markers for window-stream.
        output.writeShort(marker);
        output.writeInt(keysym);
    }

    static int characterKeysym(int codePoint) {
        return codePoint <= 0xff ? codePoint : (UNICODE_KEYSYM_OFFSET | codePoint);
    }

    static int typeText(DataOutputStream output, String text, int index, int chunkSize, boolean gpuWindow)
            throws IOException {
        int limit = Math.min(text.length(), index + chunkSize);
        int pos = index;
        while (pos < limit) {
            int cp = text.codePointAt(pos);
            pos += Character.charCount(cp);
            if (cp == '\r' && pos < text.length() && text.charAt(pos) == '\n') {
                continue;
            }
            int keysym;
            if (cp == '\n' || cp == '\r') {
                keysym = RETURN;
            } else if (cp == '\t') {
                keysym = TAB;
            } else if (Character.isISOControl(cp)) {
                continue;
            } else {
                keysym = characterKeysym(cp);
            }
            int marker = (gpuWindow && keysym != RETURN && keysym != TAB) ? WINDOW_TEXT_CHAR : 0;
            writeKeyEvent(output, keysym, true, marker);
            writeKeyEvent(output, keysym, false, marker);
        }
        if (gpuWindow && pos == text.length()) {
            writeKeyEvent(output, 0, false, WINDOW_TEXT_FLUSH);
        }
        return pos;
    }

    static void stroke(DataOutputStream output, int keysym) throws IOException {
        key(output, keysym, true);
        key(output, keysym, false);
    }

    static void pointer(DataOutputStream output, int x, int y, int mask) throws IOException {
        output.writeByte(MSG_POINTER_EVENT);
        output.writeByte(mask);
        output.writeShort(x);
        output.writeShort(y);
    }
}
