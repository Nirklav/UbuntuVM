package dev.ubuntuvm.app;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;

import android.content.Context;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;
import android.widget.FrameLayout;

import java.io.IOException;

final class SharedFramebufferView extends FrameLayout implements TextureView.SurfaceTextureListener {
    record Mode(boolean hardware, int width, int height) {}

    private final Object surfaceLock = new Object();
    private final Matrix transform = new Matrix();
    private final RectF bounds = new RectF();
    private final TextureView softwareView;
    private final SurfaceView hardwareView;
    private Surface softwareSurface;
    private Surface hardwareSurface;
    private int hardwareWidth, hardwareHeight;
    private Mode mode;
    private Runnable hardwareReady;

    SharedFramebufferView(Context context) {
        super(context);
        softwareView = new TextureView(context);
        softwareView.setOpaque(false);
        softwareView.setVisibility(INVISIBLE);
        softwareView.setSurfaceTextureListener(this);
        addView(softwareView, new LayoutParams(MATCH_PARENT, MATCH_PARENT));
        hardwareView = new SurfaceView(context);
        hardwareView.setVisibility(INVISIBLE);
        hardwareView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {}

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                synchronized (surfaceLock) {
                    hardwareSurface = holder.getSurface();
                    hardwareWidth = width;
                    hardwareHeight = height;
                    surfaceLock.notifyAll();
                }
                if (hardwareReady != null) hardwareReady.run();
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                synchronized (surfaceLock) {
                    hardwareSurface = null;
                }
            }
        });
        addView(hardwareView, new LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER));
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void fit(RectF destination) {
        if (softwareView.getVisibility() != VISIBLE || destination.isEmpty()
                || bounds.equals(destination) || getWidth() == 0 || getHeight() == 0) return;
        bounds.set(destination);
        transform.setScale(bounds.width() / getWidth(), bounds.height() / getHeight());
        transform.postTranslate(bounds.left, bounds.top);
        softwareView.setTransform(transform);
    }

    void show(Mode next) {
        boolean hardware = next != null && next.hardware();
        if (hardware) {
            hardwareView.getHolder().setFixedSize(next.width(), next.height());
            fitHardware(next);
        }
        softwareView.setVisibility(next != null && !hardware ? VISIBLE : INVISIBLE);
        hardwareView.setVisibility(hardware ? VISIBLE : INVISIBLE);
        synchronized (surfaceLock) {
            mode = next;
            surfaceLock.notifyAll();
        }
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        if (mode != null && mode.hardware()) fitHardware(mode);
    }

    private void fitHardware(Mode active) {
        if (getWidth() == 0 || getHeight() == 0) return;
        float scale = Math.min((float) getWidth() / active.width(), (float) getHeight() / active.height());
        int width = Math.max(1, Math.round(active.width() * scale));
        int height = Math.max(1, Math.round(active.height() * scale));
        LayoutParams layout = (LayoutParams) hardwareView.getLayoutParams();
        if (layout.width != width || layout.height != height) {
            hardwareView.setLayoutParams(new LayoutParams(width, height, Gravity.CENTER));
        }
    }

    Surface awaitSurface(Mode requested) throws IOException {
        Surface surface = awaitWindowSurface(requested, true);
        if (surface == null) throw new IOException("Android display surface unavailable.");
        return surface;
    }

    Surface awaitWindowSurface(Mode requested, boolean firstFrame) throws IOException {
        long deadline = SystemClock.uptimeMillis() + (firstFrame ? 5000 : 250);
        synchronized (surfaceLock) {
            while (true) {
                Surface surface = requested.hardware() ? hardwareSurface : softwareSurface;
                boolean ready = !requested.hardware()
                        || (requested.width() == hardwareWidth && requested.height() == hardwareHeight);
                if (ready && requested.equals(mode) && surface != null && surface.isValid()) return surface;
                long remaining = deadline - SystemClock.uptimeMillis();
                if (remaining <= 0) return null;
                try {
                    surfaceLock.wait(remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while opening the display surface.", interrupted);
                }
            }
        }
    }

    void onHardwareReady(Runnable listener) {
        hardwareReady = listener;
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        synchronized (surfaceLock) {
            softwareSurface = new Surface(texture);
            surfaceLock.notifyAll();
        }
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
        bounds.setEmpty();
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        synchronized (surfaceLock) {
            if (softwareSurface != null) softwareSurface.release();
            softwareSurface = null;
        }
        bounds.setEmpty();
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture texture) {}
}
