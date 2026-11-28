package dev.ubuntuvm.app;

import android.net.LocalSocket;

import java.io.IOException;

interface VmEngine extends AutoCloseable {
    Process start() throws IOException;

    void requestShutdown() throws IOException;

    enum DesktopChannel { INPUT, SCANOUT, FRAMEBUFFER }

    LocalSocket connectDesktop(DesktopChannel channel) throws IOException;

    @Override
    default void close() {}

    final class StartupException extends IOException {
        final int messageId;

        StartupException(int messageId) {
            this.messageId = messageId;
        }
    }
}
