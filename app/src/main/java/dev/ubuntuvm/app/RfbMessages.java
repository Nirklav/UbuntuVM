/*
 * Adapted from ExTV/Podroid VncClient.kt, v1.3.0.
 * Copyright (C) 2024-2026 Podroid contributors
 * SPDX-License-Identifier: GPL-2.0-only
 */
package dev.ubuntuvm.app;

import java.io.DataOutputStream;
import java.io.IOException;

final class RfbMessages {
    static final int RAW = 0;
    static final int CURSOR = -239;
    static final int DESKTOP_SIZE = -223;
    static final int EXTENDED_DESKTOP_SIZE = -308;
    private static final int EXTENDED_CLIPBOARD = 0xc0a1e5ce;
    static final int BACKSPACE = 0xff08;
    static final int TAB = 0xff09;
    static final int RETURN = 0xff0d;
    static final int DELETE = 0xffff;
    static final int WINDOW_TEXT_REJECTED = 1;
    private static final int WINDOW_TEXT = 0x0100;
    private static final int WINDOW_TEXT_END = 0x0101;

    private RfbMessages() {}

    static void configureFramebuffer(DataOutputStream output, boolean resizeWindow) throws IOException {
        output.write(new byte[] {
                0, 0, 0, 0, 32, 24, 0, 1, 0, (byte) 255, 0, (byte) 255, 0, (byte) 255,
                16, 8, 0, 0, 0, 0
        });
        configureEncodings(output, false, resizeWindow);
    }

    static void configureEncodings(DataOutputStream output, boolean inputOnly) throws IOException {
        configureEncodings(output, inputOnly, false);
    }

    private static void configureEncodings(DataOutputStream output, boolean inputOnly, boolean resizeWindow)
            throws IOException {
        output.writeByte(2);
        output.writeByte(0);
        output.writeShort(inputOnly ? 2 : 4);
        if (!inputOnly) {
            output.writeInt(RAW);
            output.writeInt(CURSOR);
        }
        output.writeInt(resizeWindow ? EXTENDED_DESKTOP_SIZE : DESKTOP_SIZE);
        output.writeInt(EXTENDED_CLIPBOARD);
    }

    static void resizeDesktop(DataOutputStream output, int width, int height, int id, int flags)
            throws IOException {
        output.writeByte(251);
        output.writeByte(0);
        output.writeShort(width);
        output.writeShort(height);
        output.writeByte(1);
        output.writeByte(0);
        output.writeInt(id);
        output.writeInt(0); // The single screen starts at (0, 0).
        output.writeShort(width);
        output.writeShort(height);
        output.writeInt(flags);
    }

    static void requestUpdate(DataOutputStream output, int width, int height, boolean incremental)
            throws IOException {
        output.writeByte(3);
        output.writeBoolean(incremental);
        output.writeInt(0);
        output.writeShort(width);
        output.writeShort(height);
    }

    static void key(DataOutputStream output, int keysym, boolean pressed) throws IOException {
        key(output, keysym, pressed, 0);
    }

    private static void key(DataOutputStream output, int keysym, boolean pressed, int flags)
            throws IOException {
        output.writeByte(4);
        output.writeBoolean(pressed);
        // The window helper's reserved bytes are ignored by earlier guests.
        output.writeShort(flags);
        output.writeInt(keysym);
    }

    static int characterKeysym(int codePoint) {
        return codePoint <= 255 ? codePoint : 0x01000000 | codePoint;
    }

    static int typeText(DataOutputStream output, String text, int index, int chunkSize, boolean gpuWindow)
            throws IOException {
        int end = Math.min(text.length(), index + chunkSize);
        while (index < end) {
            int codePoint = text.codePointAt(index);
            index += Character.charCount(codePoint);
            if (codePoint == '\r' && index < text.length() && text.charAt(index) == '\n') continue;
            int keysym = switch (codePoint) {
                case '\n', '\r' -> RETURN;
                case '\t' -> TAB;
                default -> Character.isISOControl(codePoint) ? 0 : characterKeysym(codePoint);
            };
            if (keysym != 0) {
                int flags = gpuWindow && keysym != RETURN && keysym != TAB ? WINDOW_TEXT : 0;
                key(output, keysym, true, flags);
                key(output, keysym, false, flags);
            }
        }
        if (gpuWindow && index == text.length()) key(output, 0, false, WINDOW_TEXT_END);
        return index;
    }

    static void stroke(DataOutputStream output, int keysym) throws IOException {
        key(output, keysym, true);
        key(output, keysym, false);
    }

    static void pointer(DataOutputStream output, int x, int y, int mask) throws IOException {
        output.writeByte(5);
        output.writeByte(mask);
        output.writeShort(x);
        output.writeShort(y);
    }
}
