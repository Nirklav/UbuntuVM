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

    private RfbMessages() {}

    static void configureFramebuffer(DataOutputStream output) throws IOException {
        output.write(new byte[] {
                0, 0, 0, 0, 32, 24, 0, 1, 0, (byte) 255, 0, (byte) 255, 0, (byte) 255,
                16, 8, 0, 0, 0, 0
        });
        output.writeByte(2);
        output.writeByte(0);
        output.writeShort(2);
        output.writeInt(RAW);
        output.writeInt(CURSOR);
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
        output.writeByte(4);
        output.writeBoolean(pressed);
        output.writeShort(0);
        output.writeInt(keysym);
    }

    static void pointer(DataOutputStream output, int x, int y, int mask) throws IOException {
        output.writeByte(5);
        output.writeByte(mask);
        output.writeShort(x);
        output.writeShort(y);
    }
}
