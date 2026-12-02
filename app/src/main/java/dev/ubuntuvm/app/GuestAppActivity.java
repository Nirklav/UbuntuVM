package dev.ubuntuvm.app;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Insets;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;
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
    private VmService.State vmState;
    private GuestApps.Window window;
    private RfbClipboard clipboard;
    private DesktopView display;
    private TextView status;
    private String appId;
    private boolean bound;
    private boolean resumed;
    private boolean startRequested;
    private boolean bootAttempted;
    private boolean launchFailed;
    private boolean displayed;

    static Intent launchIntent(Context context, GuestApps.Application app) {
        return new Intent(context, GuestAppActivity.class)
                .setAction(Intent.ACTION_VIEW)
                .setData(new Uri.Builder().scheme("ubuntuvm-app").appendPath(app.id()).build())
                .putExtra(LABEL, app.name())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT);
    }

    static void open(Activity from, GuestApps.Application app) {
        Rect available = from.getWindowManager().getMaximumWindowMetrics().getBounds();
        int insetX = available.width() / 8;
        int insetY = available.height() / 8;
        Rect bounds = new Rect(available);
        bounds.inset(insetX, insetY);
        from.startActivity(launchIntent(from, app), ActivityOptions.makeBasic().setLaunchBounds(bounds).toBundle());
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            vm = (VmService.Connection) binder;
            vm.addObserver(observer);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            detachClipboard();
            if (vm != null) vm.setClipboardFocused(GuestAppActivity.this, false);
            vm = null;
            vmState = null;
            if (window != null) finishAndRemoveTask();
            else failLaunch(getText(R.string.vm_service_unavailable));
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
        status.setText(R.string.vm_connecting);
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
        if (!bound) failLaunch(getText(R.string.vm_service_unavailable));
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        updateClipboardFocus();
        advanceLaunch();
    }

    @Override
    protected void onPause() {
        resumed = false;
        updateClipboardFocus();
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        updateClipboardFocus();
    }

    private void updateClipboardFocus() {
        if (vm != null) vm.setClipboardFocused(this, resumed && hasWindowFocus());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (launchFailed) retryLaunch();
    }

    private void onVmState(VmService.State state) {
        vmState = state;
        if (state.phase() == VmService.Phase.READY) updateClipboardFocus();
        if (window != null && state.phase() != VmService.Phase.READY) finishAndRemoveTask();
        else advanceLaunch();
    }

    private void advanceLaunch() {
        if (isFinishing() || launchFailed || window != null || vm == null || vmState == null) return;
        switch (vmState.phase()) {
            case STARTING -> {
                bootAttempted = true;
                status.setText(vmState.detail());
            }
            case STOPPING -> status.setText(R.string.vm_stopping);
            case READY -> openWindow();
            case IDLE, ERROR -> {
                if (bootAttempted) {
                    String detail = vmState.detail();
                    failLaunch(detail.isEmpty() ? getText(R.string.vm_guest_app_boot_interrupted) : detail);
                } else if (resumed && !startRequested) {
                    startRequested = true;
                    status.setText(R.string.vm_starting);
                    try {
                        startForegroundService(new Intent(this, VmService.class));
                    } catch (IllegalStateException | SecurityException error) {
                        Log.w("UbuntuVM", "Could not start the Ubuntu service.", error);
                        failLaunch(getText(R.string.vm_start_failed));
                    }
                }
            }
        }
    }

    private void openWindow() {
        GuestApps apps = vm.applications();
        if (apps == null) {
            failLaunch(getText(R.string.vm_guest_app_failed));
            return;
        }
        status.setText(R.string.vm_guest_app_starting);
        Rect viewport = getWindowManager().getCurrentWindowMetrics().getBounds();
        RfbSession.Size size = DesktopView.windowSize(viewport.width(), viewport.height());
        window = apps.new Window(appId, size.width(), size.height());
        display.connect(window::connect, () -> {
            displayed = true;
            status.setVisibility(View.GONE);
            display.requestFocus();
        }, () -> {
            detachClipboard();
            if (displayed) finishAndRemoveTask();
            else {
                window.close();
                window = null;
                failLaunch(getText(R.string.vm_guest_app_failed));
            }
        }, true);
        clipboard = display.clipboard();
        vm.attachClipboard(clipboard);
    }

    private void detachClipboard() {
        if (vm != null && clipboard != null) vm.detachClipboard(clipboard);
        clipboard = null;
    }

    private void failLaunch(CharSequence message) {
        launchFailed = true;
        status.setText(message);
    }

    private void retryLaunch() {
        startRequested = false;
        bootAttempted = false;
        launchFailed = false;
        status.setText(R.string.vm_connecting);
        if (!bound) {
            bound = bindService(new Intent(this, VmService.class), connection, BIND_AUTO_CREATE);
            if (!bound) failLaunch(getText(R.string.vm_service_unavailable));
        }
        advanceLaunch();
    }

    private void showControls(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        if (launchFailed) {
            menu.getMenu().add(R.string.vm_guest_apps_retry).setOnMenuItemClickListener(item -> {
                retryLaunch();
                return true;
            });
        }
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
        detachClipboard();
        if (vm != null) {
            vm.setClipboardFocused(this, false);
            vm.removeObserver(observer);
        }
        if (bound) unbindService(connection);
        if (display != null) display.disconnect();
        if (window != null) window.close();
        super.onDestroy();
    }
}
