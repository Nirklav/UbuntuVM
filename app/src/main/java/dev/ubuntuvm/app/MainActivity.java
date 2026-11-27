package dev.ubuntuvm.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.IBinder;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.PointerIcon;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;

public final class MainActivity extends Activity {
    private static final String IMMERSIVE = "immersive";
    private VmService.Connection vm;
    private VmService.Phase phase;
    private DesktopView desktop;
    private ScrollView statePanel;
    private TextView status;
    private Button stateAction;
    private ImageButton controls;
    private PopupMenu menu;
    private AlertDialog shutdownDialog;
    private boolean bound;
    private boolean immersive = true;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            vm = (VmService.Connection) binder;
            vm.observe(MainActivity.this::showState);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            vm = null;
            showState(null);
        }
    };

    @Override
    @SuppressWarnings("deprecation") // Enable edge-to-edge on Android 11 through 14.
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) immersive = savedInstanceState.getBoolean(IMMERSIVE, true);
        getWindow().setDecorFitsSystemWindows(false);

        FrameLayout layout = new FrameLayout(this);
        layout.setBackgroundColor(0xff100f11);
        layout.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return insets;
        });

        desktop = new DesktopView(this);
        layout.addView(desktop, new FrameLayout.LayoutParams(-1, -1));
        layout.addView(createStatePanel(), new FrameLayout.LayoutParams(-1, -1));

        controls = new ImageButton(this);
        controls.setImageResource(android.R.drawable.ic_menu_more);
        controls.setImageTintList(ColorStateList.valueOf(0xffffffff));
        controls.setContentDescription(getText(R.string.vm_controls));
        controls.setTooltipText(getText(R.string.vm_controls));
        controls.setPointerIcon(PointerIcon.getSystemIcon(this, PointerIcon.TYPE_ARROW));
        controls.setBackground(controlBackground());
        controls.setOnClickListener(view -> showControls());
        FrameLayout.LayoutParams anchor = new FrameLayout.LayoutParams(
                dp(48), dp(48), Gravity.END | Gravity.CENTER_VERTICAL);
        anchor.setMarginEnd(dp(12));
        layout.addView(controls, anchor);

        setContentView(layout);
        showState(null);
    }

    private ScrollView createStatePanel() {
        statePanel = new ScrollView(this);
        statePanel.setFillViewport(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER);
        content.setPadding(dp(24), dp(24), dp(24), dp(24));
        status = new TextView(this);
        status.setTextSize(16);
        status.setGravity(Gravity.CENTER);
        status.setMaxWidth(dp(480));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(status, new LinearLayout.LayoutParams(-2, -2));
        stateAction = new Button(this);
        LinearLayout.LayoutParams action = new LinearLayout.LayoutParams(-2, -2);
        action.topMargin = dp(8);
        content.addView(stateAction, action);
        statePanel.addView(content);
        return statePanel;
    }

    private RippleDrawable controlBackground() {
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(0xb0221f28);
        circle.setStroke(dp(1), 0x80ffffff);
        return new RippleDrawable(ColorStateList.valueOf(0x50ffffff), circle, null);
    }

    @Override
    protected void onStart() {
        super.onStart();
        bound = bindService(new Intent(this, VmService.class), connection, BIND_AUTO_CREATE);
        if (!bound) showStatus(getText(R.string.vm_service_unavailable), 0, null);
    }

    @Override
    protected void onStop() {
        if (shutdownDialog != null) shutdownDialog.dismiss();
        if (vm != null) vm.observe(null);
        if (bound) unbindService(connection);
        bound = false;
        vm = null;
        showState(null);
        super.onStop();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean(IMMERSIVE, immersive);
    }

    @Override
    public void onMultiWindowModeChanged(boolean inMultiWindowMode, Configuration newConfig) {
        super.onMultiWindowModeChanged(inMultiWindowMode, newConfig);
        if (menu != null) menu.dismiss();
        updateSystemBars();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) updateSystemBars();
    }

    private void updateSystemBars() {
        WindowInsetsController controller = getWindow().getInsetsController();
        if (controller == null) return;
        int bars = WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars();
        if (phase == VmService.Phase.READY && immersive && !isInMultiWindowMode()) {
            controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            controller.hide(bars);
        } else {
            controller.show(bars);
        }
    }

    private void showState(VmService.State state) {
        phase = state == null ? null : state.phase();
        if (menu != null) menu.dismiss();
        boolean active = phase == VmService.Phase.STARTING || phase == VmService.Phase.READY;
        controls.setVisibility(active ? View.VISIBLE : View.GONE);
        updateSystemBars();
        if (phase != VmService.Phase.READY) desktop.disconnect();
        if (state == null) {
            showStatus(getText(R.string.vm_connecting), 0, null);
            return;
        }
        switch (state.phase()) {
            case IDLE -> showStatus(null, R.string.vm_start, this::startGuest);
            case STARTING -> showStatus(state.detail(), 0, null);
            case READY -> openDesktop();
            case STOPPING -> showStatus(getText(R.string.vm_stopping), 0, null);
            case ERROR -> showStatus(state.detail(), R.string.vm_start, this::startGuest);
        }
    }

    private void showStatus(CharSequence text, int actionLabel, Runnable action) {
        status.setText(text);
        status.setVisibility(text == null || text.length() == 0 ? View.GONE : View.VISIBLE);
        stateAction.setVisibility(action == null ? View.GONE : View.VISIBLE);
        stateAction.setOnClickListener(action == null ? null : view -> action.run());
        if (action != null) stateAction.setText(actionLabel);
        statePanel.setVisibility(View.VISIBLE);
        statePanel.scrollTo(0, 0);
    }

    private void startGuest() {
        if (vm == null) return;
        showStatus(getText(R.string.vm_starting), 0, null);
        startForegroundService(new Intent(this, VmService.class));
    }

    private void openDesktop() {
        if (vm == null || phase != VmService.Phase.READY) return;
        desktop.disconnect();
        showStatus(getText(R.string.vm_connecting_desktop), 0, null);
        desktop.connect(vm::connectDesktop, () -> {
            statePanel.setVisibility(View.GONE);
            focusDesktop();
        }, () -> showStatus(getText(R.string.vm_desktop_unavailable),
                R.string.vm_reconnect, this::openDesktop));
    }

    private void showControls() {
        if (menu != null || vm == null) return;
        PopupMenu popup = new PopupMenu(this, controls, Gravity.END);
        Menu items = popup.getMenu();
        if (phase == VmService.Phase.READY) {
            if (!isInMultiWindowMode()) {
                addAction(items, immersive ? R.string.vm_show_bars : R.string.vm_hide_bars, () -> {
                    immersive = !immersive;
                    updateSystemBars();
                });
            }
            addAction(items, R.string.vm_reconnect, this::openDesktop);
            addAction(items, R.string.vm_minimize, () -> moveTaskToBack(true));
            addAction(items, R.string.vm_shutdown_menu, this::confirmShutdown);
        } else if (phase == VmService.Phase.STARTING) {
            addAction(items, R.string.vm_minimize, () -> moveTaskToBack(true));
            addAction(items, R.string.vm_cancel_startup, () -> {
                if (vm != null) vm.stopGuest();
            });
        }
        if (items.size() == 0) return;
        popup.setOnDismissListener(dismissed -> {
            menu = null;
            focusDesktop();
        });
        menu = popup;
        popup.show();
    }

    private void confirmShutdown() {
        shutdownDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.vm_shutdown_title)
                .setMessage(R.string.vm_shutdown_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.vm_shutdown, (dialog, choice) -> {
                    if (vm != null) vm.stopGuest();
                })
                .create();
        shutdownDialog.setOnDismissListener(dialog -> {
            shutdownDialog = null;
            focusDesktop();
        });
        shutdownDialog.show();
    }

    private void focusDesktop() {
        if (phase == VmService.Phase.READY && statePanel.getVisibility() == View.GONE
                && menu == null && shutdownDialog == null) desktop.requestFocus();
    }

    private static void addAction(Menu menu, int label, Runnable action) {
        menu.add(label).setOnMenuItemClickListener(item -> {
            action.run();
            return true;
        });
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (phase == VmService.Phase.READY && event.getKeyCode() == KeyEvent.KEYCODE_BACK
                && event.isFromSource(InputDevice.SOURCE_MOUSE)) return true;
        return super.dispatchKeyEvent(event);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
