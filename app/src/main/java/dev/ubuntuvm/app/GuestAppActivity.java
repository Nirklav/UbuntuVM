package dev.ubuntuvm.app;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Insets;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.PopupMenu;
import android.widget.TextView;

import java.util.function.Consumer;

public final class GuestAppActivity extends Activity {
    private static final String LABEL = "app_name";
    private final Consumer<VmService.State> observer = this::onVmState;
    private VmService.Connection vm;
    private GuestApps.Window window;
    private DesktopView display;
    private TextView status;
    private String appId;
    private boolean bound;
    private boolean displayed;

    static void open(Activity from, GuestApps.Application app) {
        Intent intent = new Intent(from, GuestAppActivity.class)
                .setData(new Uri.Builder().scheme("ubuntuvm-app").appendPath(app.id()).build())
                .putExtra(LABEL, app.name())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT);
        Rect available = from.getWindowManager().getMaximumWindowMetrics().getBounds();
        int insetX = available.width() / 8;
        int insetY = available.height() / 8;
        Rect bounds = new Rect(available);
        bounds.inset(insetX, insetY);
        from.startActivity(intent, ActivityOptions.makeBasic().setLaunchBounds(bounds).toBundle());
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            vm = (VmService.Connection) binder;
            vm.addObserver(observer);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            vm = null;
            finishAndRemoveTask();
        }
    };

    @Override
    @SuppressWarnings("deprecation") // Android 11–12 use the old task description constructor.
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Uri data = getIntent().getData();
        String label = getIntent().getStringExtra(LABEL);
        if (data == null || label == null || (appId = data.getLastPathSegment()) == null) {
            finishAndRemoveTask();
            return;
        }
        setTitle(label);
        if (Build.VERSION.SDK_INT >= 33) {
            setTaskDescription(new ActivityManager.TaskDescription.Builder().setLabel(label).build());
        } else {
            setTaskDescription(new ActivityManager.TaskDescription(label));
        }
        getWindow().setDecorFitsSystemWindows(false);

        FrameLayout layout = new FrameLayout(this);
        layout.setBackgroundColor(0xff100f11);
        layout.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return insets;
        });
        display = new DesktopView(this);
        display.setContentDescription(label);
        layout.addView(display, new FrameLayout.LayoutParams(-1, -1));
        status = new TextView(this);
        status.setGravity(Gravity.CENTER);
        status.setText(R.string.vm_guest_app_starting);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        layout.addView(status, new FrameLayout.LayoutParams(-1, -1));

        ImageButton controls = new ImageButton(this);
        controls.setImageResource(android.R.drawable.ic_menu_more);
        controls.setContentDescription(getText(R.string.vm_guest_app_controls));
        controls.setTooltipText(getText(R.string.vm_guest_app_controls));
        controls.setAlpha(0.8f);
        controls.setOnClickListener(this::showControls);
        int buttonSize = Math.round(48f * getResources().getDisplayMetrics().density);
        layout.addView(controls, new FrameLayout.LayoutParams(buttonSize, buttonSize,
                Gravity.CENTER_VERTICAL | Gravity.END));
        setContentView(layout);
        bound = bindService(new Intent(this, VmService.class), connection, BIND_AUTO_CREATE);
        if (!bound) status.setText(R.string.vm_service_unavailable);
    }

    private void onVmState(VmService.State state) {
        if (state.phase() != VmService.Phase.READY) {
            finishAndRemoveTask();
            return;
        }
        if (window != null || vm == null) return;
        GuestApps apps = vm.applications();
        if (apps == null) {
            finishAndRemoveTask();
            return;
        }
        Rect viewport = getWindowManager().getCurrentWindowMetrics().getBounds();
        RfbSession.Size size = DesktopView.windowSize(viewport.width(), viewport.height());
        window = apps.new Window(appId, size.width(), size.height());
        display.connect(window::connect, () -> {
            displayed = true;
            status.setVisibility(View.GONE);
            display.requestFocus();
        }, () -> {
            if (displayed) finishAndRemoveTask();
            else status.setText(R.string.vm_guest_app_failed);
        }, true);
    }

    private void showControls(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        if (displayed) {
            WindowInsets insets = display.getRootWindowInsets();
            boolean keyboardVisible = insets != null && insets.isVisible(WindowInsets.Type.ime());
            menu.getMenu().add(keyboardVisible ? R.string.vm_hide_keyboard : R.string.vm_show_keyboard)
                    .setOnMenuItemClickListener(item -> {
                        if (keyboardVisible) getWindow().getInsetsController().hide(WindowInsets.Type.ime());
                        else if (display.requestFocus()) {
                            display.post(() -> getSystemService(InputMethodManager.class).showSoftInput(display, 0));
                        }
                        return true;
                    });
        }
        menu.getMenu().add(displayed ? R.string.vm_guest_app_quit : R.string.vm_guest_app_close)
                .setOnMenuItemClickListener(item -> {
            if (displayed) display.closeApp();
            else finishAndRemoveTask();
            return true;
        });
        menu.show();
    }

    @Override
    protected void onDestroy() {
        if (vm != null) vm.removeObserver(observer);
        if (bound) unbindService(connection);
        if (display != null) display.disconnect();
        if (window != null) window.close();
        super.onDestroy();
    }
}
