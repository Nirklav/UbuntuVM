package dev.ubuntuvm.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.LocalSocket;
import android.net.Network;
import android.os.Build;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;

final class HostSync implements AutoCloseable {
    private static final String TAG = "UbuntuVM";
    private static final int SOCKET_TIMEOUT_MS = 5000;
    private static final int MAX_RETRIES = 3;
    private static final long RETRY_DELAY_MS = 1000;

    @FunctionalInterface
    interface SocketConnector {
        LocalSocket connect() throws IOException;
    }

    private final Context context;
    private final SocketConnector connector;
    private final String authHeader;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "UbuntuVM host sync");
        thread.setDaemon(true);
        return thread;
    });
    private final ConnectivityManager connectivity;

    private volatile boolean closed;
    private volatile boolean started;
    private String lastDnsSent;
    private boolean networkCallbackRegistered;
    private boolean timeReceiverRegistered;

    private final ConnectivityManager.NetworkCallback networkCallback = new ConnectivityManager.NetworkCallback() {
        @Override
        public void onAvailable(Network network) {
            if (closed || connectivity == null) return;
            queueDns(GuestRuntime.collectDnsServers(connectivity.getLinkProperties(network)));
        }

        @Override
        public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
            if (closed) return;
            queueDns(GuestRuntime.collectDnsServers(linkProperties));
        }

        @Override
        public void onLost(Network network) {
            if (closed) return;
            queueDns(GuestRuntime.activeDnsServers(context));
        }
    };

    private final BroadcastReceiver timeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            if (closed) return;
            queueTime();
        }
    };

    HostSync(Context context, SocketConnector connector, String token) {
        this.context = context.getApplicationContext();
        this.connector = connector;
        this.authHeader = "UVSY1 " + token + "\n";
        this.connectivity = this.context.getSystemService(ConnectivityManager.class);
    }

    synchronized void start() {
        if (closed || started) return;
        started = true;
        if (connectivity != null) {
            try {
                connectivity.registerDefaultNetworkCallback(networkCallback);
                networkCallbackRegistered = true;
            } catch (RuntimeException error) {
                Log.w(TAG, "Cannot register network callback for DNS sync", error);
            }
        }
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_TIME_CHANGED);
        filter.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        filter.addAction(Intent.ACTION_DATE_CHANGED);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(timeReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                context.registerReceiver(timeReceiver, filter);
            }
            timeReceiverRegistered = true;
        } catch (RuntimeException error) {
            Log.w(TAG, "Cannot register time receiver for clock sync", error);
        }
        queueDns(GuestRuntime.activeDnsServers(context));
        queueTime();
    }

    private void queueDns(String dns) {
        if (closed) return;
        String normalized = dns == null ? "" : dns;
        submit(() -> {
            if (closed) return;
            if (normalized.equals(lastDnsSent)) return;
            String command = normalized.isEmpty() ? "DNS" : "DNS " + normalized;
            if (sendCommand(() -> command)) {
                lastDnsSent = normalized;
            }
        });
    }

    private void queueTime() {
        if (closed) return;
        submit(() -> {
            if (closed) return;
            sendCommand(() -> {
                long epochUsec = System.currentTimeMillis() * 1000L;
                String tz = TimeZone.getDefault().getID();
                return (tz != null && !tz.isEmpty() && tz.indexOf(' ') < 0)
                        ? "TIME " + epochUsec + " " + tz
                        : "TIME " + epochUsec;
            });
        });
    }

    private void submit(Runnable task) {
        if (closed) return;
        try {
            executor.execute(task);
        } catch (RejectedExecutionException ignored) {
            // Shutting down concurrently with a network or time callback.
        }
    }

    private boolean sendCommand(Supplier<String> commandSupplier) {
        for (int attempt = 0; attempt < MAX_RETRIES && !closed; attempt++) {
            String command = commandSupplier.get();
            byte[] payload = (authHeader + command + "\n").getBytes(StandardCharsets.US_ASCII);
            try (LocalSocket socket = connector.connect()) {
                socket.setSoTimeout(SOCKET_TIMEOUT_MS);
                OutputStream out = socket.getOutputStream();
                out.write(payload);
                out.flush();
                InputStream in = socket.getInputStream();
                int status = in.read();
                if (status == 0) return true;
                Log.w(TAG, "Guest host-sync rejected command: " + command.split(" ")[0]);
                return false;
            } catch (IOException error) {
                if (closed) return false;
                if (attempt + 1 < MAX_RETRIES) {
                    try {
                        Thread.sleep(RETRY_DELAY_MS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                } else {
                    Log.d(TAG, "Host sync unavailable for " + command.split(" ")[0] + ": " + error.getMessage());
                }
            }
        }
        return false;
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        if (networkCallbackRegistered && connectivity != null) {
            try {
                connectivity.unregisterNetworkCallback(networkCallback);
            } catch (RuntimeException ignored) {
            }
            networkCallbackRegistered = false;
        }
        if (timeReceiverRegistered) {
            try {
                context.unregisterReceiver(timeReceiver);
            } catch (RuntimeException ignored) {
            }
            timeReceiverRegistered = false;
        }
        executor.shutdownNow();
    }
}
