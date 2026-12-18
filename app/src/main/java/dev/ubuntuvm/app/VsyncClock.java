package dev.ubuntuvm.app;

import java.io.File;
import java.io.IOException;

final class VsyncClock {
    private static final long PHASE_OFFSET_NS = 4_000_000L;
    private static final Object LOCK = new Object();
    private static long address;
    private static long lastVsyncNs;
    private static long lastPeriodNs;

    static {
        System.loadLibrary("uml-framebuffer");
    }

    private VsyncClock() {}

    static File prepare(File directory) throws IOException {
        File file = new File(directory, "vsync.shm");
        long mapped = SharedFramebuffer.openVsyncShm(file.getAbsolutePath());
        if (mapped == 0) {
            throw new IOException("Cannot initialize VSYNC shared memory.");
        }
        synchronized (LOCK) {
            if (address != 0) SharedFramebuffer.closeVsyncShm(address);
            address = mapped;
            if (lastVsyncNs > 0 && lastPeriodNs > 0) {
                SharedFramebuffer.updateVsyncShm(address, lastVsyncNs, lastPeriodNs, PHASE_OFFSET_NS);
            }
        }
        return file;
    }

    static void publish(long vsyncNs, long periodNs) {
        if (vsyncNs <= 0 || periodNs <= 0) return;
        synchronized (LOCK) {
            lastVsyncNs = vsyncNs;
            lastPeriodNs = periodNs;
            if (address != 0) {
                SharedFramebuffer.updateVsyncShm(address, vsyncNs, periodNs, PHASE_OFFSET_NS);
            }
        }
    }

    static void close() {
        synchronized (LOCK) {
            if (address != 0) {
                SharedFramebuffer.closeVsyncShm(address);
                address = 0;
            }
        }
    }
}
