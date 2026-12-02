package dev.ubuntuvm.app;

import android.net.LocalSocket;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

final class RfbClipboardConnection implements AutoCloseable {
    private final RfbInputQueue output = new RfbInputQueue();
    private final RfbClipboard clipboard = new RfbClipboard(output);
    private volatile LocalSocket socket;
    private volatile boolean closed;

    RfbClipboard clipboard() {
        return clipboard;
    }

    void start(RfbSession.Connector connector, Runnable disconnected) {
        new Thread(() -> read(connector, disconnected), "Ubuntu clipboard connection").start();
    }

    private void read(RfbSession.Connector connector, Runnable disconnected) {
        try (LocalSocket connection = connector.open(RfbSession.DesktopChannel.INPUT)) {
            socket = connection;
            if (closed) return;
            connection.setSoTimeout(5000);
            DataInputStream input = new DataInputStream(new BufferedInputStream(connection.getInputStream()));
            DataOutputStream stream = new DataOutputStream(connection.getOutputStream());
            RfbSession.handshake(input, stream);
            // Keep the server's per-client selection state without subscribing to frames.
            RfbMessages.configureEncodings(stream, true);
            connection.setSoTimeout(0);
            new Thread(() -> write(stream), "Ubuntu clipboard output").start();
            while (!closed) RfbSession.readServerMessage(input, input.readUnsignedByte(), clipboard);
        } catch (IOException error) {
            if (!closed) Log.w("UbuntuVM", "Clipboard connection failed.", error);
        } finally {
            close();
            disconnected.run();
        }
    }

    private void write(DataOutputStream stream) {
        try {
            output.write(stream);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            close();
        } catch (IOException error) {
            if (!closed) Log.w("UbuntuVM", "Clipboard output failed.", error);
            close();
        }
    }

    @Override
    public void close() {
        closed = true;
        clipboard.close();
        output.close();
        RfbSession.closeSocket(socket);
    }
}
