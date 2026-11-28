package dev.ubuntuvm.app;

import android.net.LocalSocket;

import java.io.IOException;

interface VmEngine {
    Process start() throws IOException;

    void requestShutdown() throws IOException;

    LocalSocket connectDesktop(boolean scanout) throws IOException;

    final class StartupException extends IOException {
        final int messageId;

        StartupException(int messageId) {
            this.messageId = messageId;
        }
    }
}
