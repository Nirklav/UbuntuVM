package dev.ubuntuvm.app;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Bitmap;
import android.graphics.drawable.Icon;
import android.util.Log;
import android.widget.Toast;

import java.io.IOException;

final class GuestAppShortcut {
    private GuestAppShortcut() {}

    static void pin(Activity activity, GuestApps apps, GuestApps.Application app, boolean fromPicker) {
        new Thread(() -> {
            Bitmap artwork = null;
            try {
                artwork = apps.icon(app);
            } catch (IOException error) {
                Log.d("UbuntuVM", "Using the UbuntuVM icon for " + app.id(), error);
            }
            Bitmap bitmap = artwork;
            activity.runOnUiThread(() -> requestPin(activity, app, bitmap, fromPicker));
        }, "Ubuntu app icon").start();
    }

    private static void requestPin(Activity activity, GuestApps.Application app, Bitmap bitmap, boolean fromPicker) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        ShortcutManager manager = activity.getSystemService(ShortcutManager.class);
        try {
            Icon icon = bitmap == null ? Icon.createWithResource(activity, R.mipmap.ic_launcher)
                    : Icon.createWithBitmap(bitmap);
            ShortcutInfo shortcut = new ShortcutInfo.Builder(activity, app.id())
                    .setShortLabel(app.name().trim().isEmpty() ? app.id() : app.name())
                    .setIcon(icon)
                    .setIntent(GuestAppActivity.launchIntent(activity, app))
                    .build();
            if (fromPicker) {
                Intent result = manager.createShortcutResultIntent(shortcut);
                if (result != null) activity.setResult(Activity.RESULT_OK, result);
                else showFailure(activity, R.string.vm_guest_app_shortcut_unsupported);
            } else if (!manager.isRequestPinShortcutSupported()) {
                showFailure(activity, R.string.vm_guest_app_shortcut_unsupported);
            } else if (!manager.requestPinShortcut(shortcut, null)) {
                showFailure(activity, R.string.vm_guest_app_shortcut_failed);
            }
        } catch (IllegalStateException | IllegalArgumentException error) {
            Log.w("UbuntuVM", "Could not create Ubuntu app shortcut.", error);
            showFailure(activity, R.string.vm_guest_app_shortcut_failed);
        } finally {
            if (fromPicker) activity.finish();
        }
    }

    private static void showFailure(Activity activity, int message) {
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
    }
}
