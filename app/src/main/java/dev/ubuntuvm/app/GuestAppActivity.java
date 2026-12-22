package dev.ubuntuvm.app;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;
import android.view.Gravity;
import android.view.PointerIcon;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.progressindicator.CircularProgressIndicator;

import java.util.List;
import java.util.function.Consumer;

public final class GuestAppActivity extends AppCompatActivity {
    private static final String LABEL = "app_name";
    private final Consumer<VmService.State> observer = this::onVmState;
    private VmService.Connection vm;
    private VmService.State vmState;
    private AppWindow window;
    private DesktopView display;
    private DesktopKeyboard keyboard;
    private LinearLayout statusContainer;
    private CircularProgressIndicator statusProgress;
    private TextView status;
    private VmPanel panel;
    private String appId;
    private boolean bound;
    private boolean resumed;
    private boolean startRequested;
    private boolean bootAttempted;
    private LaunchFailure launchFailure;
    private boolean displayed;

    private record LaunchFailure(int message, String detail) {}

    private record RetainedState(AppWindow window, DesktopView.Pointer pointer, boolean startRequested,
                                 boolean bootAttempted, LaunchFailure launchFailure) {}

    private static final class AppWindow implements AutoCloseable {
        final VmService.Connection vm;
        final GuestApps.Window brokerWindow;
        final RfbSession session = new RfbSession(true);

        AppWindow(VmService.Connection vm, GuestApps.Window brokerWindow) {
            this.vm = vm;
            this.brokerWindow = brokerWindow;
            vm.attachClipboard(session.clipboard());
        }

        @Override
        public void close() {
            vm.detachClipboard(session.clipboard());
            session.close();
            brokerWindow.close();
        }
    }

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
            clearVmConnection();
            onVmUnavailable();
        }
    };

    @Override
    @SuppressWarnings("deprecation") // Android 11–12 use the old task description constructor.
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        RetainedState retained = (RetainedState) getLastCustomNonConfigurationInstance();
        if (retained != null) {
            window = retained.window();
            startRequested = retained.startRequested();
            bootAttempted = retained.bootAttempted();
            launchFailure = retained.launchFailure();
        }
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
        layout.setBackgroundColor(getColor(R.color.vm_canvas));
        layout.setOnApplyWindowInsetsListener(DesktopView::applyWindowInsetsPadding);
        display = new DesktopView(this);
        display.setContentDescription(label);
        layout.addView(display, new FrameLayout.LayoutParams(-1, -1));

        statusContainer = new LinearLayout(this);
        statusContainer.setOrientation(LinearLayout.VERTICAL);
        statusContainer.setGravity(Gravity.CENTER);
        statusContainer.setPadding(VmUi.dp(this, 24), VmUi.dp(this, 24),
                VmUi.dp(this, 24), VmUi.dp(this, 24));
        statusProgress = new CircularProgressIndicator(this);
        statusProgress.setIndeterminate(true);
        statusProgress.setIndicatorSize(VmUi.dp(this, 32));
        statusProgress.setTrackThickness(VmUi.dp(this, 3));
        statusProgress.setIndicatorColor(getColor(R.color.vm_accent));
        LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(-2, -2);
        progressParams.bottomMargin = VmUi.dp(this, 14);
        statusContainer.addView(statusProgress, progressParams);

        status = new TextView(this);
        status.setGravity(Gravity.CENTER);
        status.setTextSize(15);
        status.setTextColor(getColor(R.color.vm_panel_secondary));
        status.setText(R.string.vm_connecting);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        statusContainer.addView(status, new LinearLayout.LayoutParams(-2, -2));
        layout.addView(statusContainer, new FrameLayout.LayoutParams(-1, -1));

        ImageButton controls = VmUi.floatingControlButton(this, R.drawable.ic_vm_controls,
                R.string.vm_guest_app_controls);
        controls.setPointerIcon(PointerIcon.getSystemIcon(this, PointerIcon.TYPE_ARROW));
        controls.setOnClickListener(view -> showControls());
        FrameLayout.LayoutParams anchor = new FrameLayout.LayoutParams(
                VmUi.dp(this, 48), VmUi.dp(this, 48), Gravity.CENTER_VERTICAL | Gravity.END);
        anchor.setMarginEnd(VmUi.dp(this, 12));
        layout.addView(controls, anchor);

        keyboard = DesktopKeyboard.addTo(layout, display);
        setContentView(layout);
        if (window != null) {
            display.setPointerPosition(retained.pointer());
            attachWindow();
        } else if (launchFailure != null) {
            showLaunchFailure();
        }
        if (isFinishing()) return;
        bound = bindService(new Intent(this, VmService.class), connection, BIND_AUTO_CREATE);
        if (!bound) onVmUnavailable();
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
    protected void onStop() {
        dismissPanel();
        super.onStop();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (panel != null) panel.updateWidth(this);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        updateClipboardFocus();
    }

    private void updateClipboardFocus() {
        boolean focused = resumed && hasWindowFocus();
        if (vm != null) vm.setClipboardFocused(this, focused);
        if (window != null) window.session.setWindowFocused(focused);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (launchFailure != null) retryLaunch();
    }

    private void onVmState(VmService.State state) {
        vmState = state;
        if (state.phase() == VmService.Phase.READY) updateClipboardFocus();
        if (window != null && (state.phase() != VmService.Phase.READY || window.vm != vm)) {
            closeWindow();
            finishAndRemoveTask();
        } else {
            advanceLaunch();
        }
    }

    private void advanceLaunch() {
        if (isFinishing() || launchFailure != null || window != null || vm == null || vmState == null) return;
        switch (vmState.phase()) {
            case STARTING -> {
                bootAttempted = true;
                statusProgress.setVisibility(View.VISIBLE);
                status.setText(vmState.detail());
            }
            case STOPPING -> {
                statusProgress.setVisibility(View.VISIBLE);
                status.setText(R.string.vm_stopping);
            }
            case MAINTENANCE -> {
                statusProgress.setVisibility(View.VISIBLE);
                status.setText(vmState.detail());
            }
            case READY -> openWindow();
            case IDLE, ERROR -> {
                if (bootAttempted) {
                    failLaunch(R.string.vm_guest_app_boot_interrupted, vmState.detail());
                } else if (resumed && !startRequested) {
                    startRequested = true;
                    statusProgress.setVisibility(View.VISIBLE);
                    status.setText(R.string.vm_starting);
                    try {
                        startForegroundService(new Intent(this, VmService.class));
                    } catch (IllegalStateException | SecurityException error) {
                        Log.w("UbuntuVM", "Could not start the Ubuntu service.", error);
                        failLaunch(R.string.vm_start_failed);
                    }
                }
            }
        }
    }

    private void openWindow() {
        GuestApps apps = vm.applications();
        if (apps == null) {
            failLaunch(R.string.vm_guest_app_failed);
            return;
        }
        Rect viewport = getWindowManager().getCurrentWindowMetrics().getBounds();
        RfbSession.Size size = DesktopView.windowSize(viewport.width(), viewport.height());
        AppWindow opening = new AppWindow(vm, apps.new Window(appId, size.width(), size.height()));
        window = opening;
        attachWindow();
        updateClipboardFocus();
        opening.session.start(opening.brokerWindow);
    }

    private void attachWindow() {
        statusProgress.setVisibility(View.VISIBLE);
        status.setText(R.string.vm_guest_app_starting);
        display.attachSession(window.session, () -> {
            displayed = true;
            statusContainer.setVisibility(View.GONE);
            keyboard.setVisibility(View.VISIBLE);
            display.requestFocus();
        }, () -> {
            closeWindow();
            if (displayed) finishAndRemoveTask();
            else failLaunch(R.string.vm_guest_app_failed);
        });
    }

    private void closeWindow() {
        if (window != null) {
            if (display != null && display.isShowing(window.session)) display.detachSession();
            window.close();
            window = null;
        }
    }

    private void clearVmConnection() {
        if (vm != null) {
            vm.setClipboardFocused(this, false);
            vm.removeObserver(observer);
            vm = null;
        }
        vmState = null;
    }

    private void onVmUnavailable() {
        if (window != null) {
            closeWindow();
            finishAndRemoveTask();
        } else {
            failLaunch(R.string.vm_service_unavailable);
        }
    }

    private void failLaunch(int message) {
        failLaunch(message, "");
    }

    private void failLaunch(int message, String detail) {
        launchFailure = new LaunchFailure(message, detail);
        showLaunchFailure();
    }

    private void showLaunchFailure() {
        statusProgress.setVisibility(View.GONE);
        status.setText(launchFailure.detail().isEmpty()
                ? getText(launchFailure.message()) : launchFailure.detail());
    }

    private void retryLaunch() {
        startRequested = false;
        bootAttempted = false;
        launchFailure = null;
        statusProgress.setVisibility(View.VISIBLE);
        status.setText(R.string.vm_connecting);
        if (!bound) {
            bound = bindService(new Intent(this, VmService.class), connection, BIND_AUTO_CREATE);
            if (!bound) onVmUnavailable();
        }
        advanceLaunch();
    }

    private void showControls() {
        if (panel != null) return;
        VmPanel opened = new VmPanel(this);
        if (displayed) {
            opened.addQuickToggles(List.of(
                    new VmPanel.QuickTile(
                            R.drawable.ic_vm_keyboard, R.drawable.ic_vm_keyboard,
                            R.string.vm_quick_keyboard, R.string.vm_quick_keyboard,
                            keyboard::isKeyboardVisible, true, () -> display.post(keyboard::toggleKeyboard)),
                    new VmPanel.QuickTile(
                            R.drawable.ic_vm_touchpad, R.drawable.ic_vm_touchpad,
                            R.string.vm_quick_direct_touch, R.string.vm_quick_touchpad,
                            keyboard::isDirectTouch, false, keyboard::toggleTouchMode)
            ));
            opened.addSection(R.string.vm_controls_display_input)
                    .addSwitch(R.drawable.ic_vm_keyboard, R.string.vm_extra_keys_bar, null,
                            keyboard.isExtraKeysVisible(), keyboard::setExtraKeysVisible);
        }
        VmPanel.Section session = opened.addSection(R.string.vm_controls_session);
        if (launchFailure != null) {
            session.addRow(R.drawable.ic_vm_reconnect, R.string.vm_guest_apps_retry, null, false, this::retryLaunch);
        }
        session.addDangerRow(R.drawable.ic_vm_force_stop,
                displayed ? R.string.vm_guest_app_quit : R.string.vm_guest_app_close,
                null, () -> {
                    if (displayed) display.closeApp();
                    else finishAndRemoveTask();
                });

        panel = opened;
        opened.setOnDismissListener(dismissed -> {
            if (panel != opened) return;
            panel = null;
            Runnable selected = opened.selectedAction();
            if (selected != null && resumed) selected.run();
            if (displayed) display.requestFocus();
        });
        opened.show();
    }

    private void dismissPanel() {
        VmPanel opened = panel;
        panel = null;
        if (opened != null) opened.dismiss();
    }

    @Override
    @SuppressWarnings("deprecation") // Retains the live broker session across config changes.
    public Object onRetainCustomNonConfigurationInstance() {
        if (isFinishing()) return null;
        DesktopView.Pointer pointer = window == null ? null : display.pointerPosition();
        RetainedState retained = new RetainedState(window, pointer, startRequested, bootAttempted, launchFailure);
        // The replacement activity owns the session while this instance detaches its view.
        window = null;
        return retained;
    }

    @Override
    protected void onDestroy() {
        dismissPanel();
        if (window != null) closeWindow();
        else if (display != null) display.detachSession();
        clearVmConnection();
        if (bound) unbindService(connection);
        super.onDestroy();
    }
}
