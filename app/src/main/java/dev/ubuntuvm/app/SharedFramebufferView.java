package dev.ubuntuvm.app;

import android.content.Context;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.os.SystemClock;
import android.view.Surface;
import android.view.TextureView;

import java.io.IOException;

final class SharedFramebufferView extends TextureView implements TextureView.SurfaceTextureListener {
    private final Object surfaceLock = new Object();
    private final Matrix transform = new Matrix();
    private final RectF bounds = new RectF();
    private Surface surface;

    SharedFramebufferView(Context context) {
        super(context);
        setOpaque(false);
        setSurfaceTextureListener(this);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setVisibility(INVISIBLE);
    }

    void fit(RectF destination) {
        if (getVisibility() != VISIBLE || destination.isEmpty() || bounds.equals(destination)) return;
        bounds.set(destination);
        transform.setScale(bounds.width() / getWidth(), bounds.height() / getHeight());
        transform.postTranslate(bounds.left, bounds.top);
        setTransform(transform);
    }

    Surface awaitSurface() throws IOException {
        long deadline = SystemClock.uptimeMillis() + 5000;
        synchronized (surfaceLock) {
            while (surface == null) {
                long remaining = deadline - SystemClock.uptimeMillis();
                if (remaining <= 0) throw new IOException("Android display surface unavailable.");
                try {
                    surfaceLock.wait(remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while opening the display surface.", interrupted);
                }
            }
            return surface;
        }
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        synchronized (surfaceLock) {
            surface = new Surface(texture);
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
            if (surface != null) surface.release();
            surface = null;
        }
        bounds.setEmpty();
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture texture) {}
}
