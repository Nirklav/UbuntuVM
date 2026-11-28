package dev.ubuntuvm.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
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
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

public final class MainActivity extends Activity {
    private static final String IMMERSIVE = "immersive";
    private static final String BACKEND = "backend";
    private VmService.Connection vm;
    private VmService.Phase phase;
    private DesktopView desktop;
    private ScrollView statePanel;
    private TextView status;
    private RadioGroup backendChoices;
    private Button stateAction;
    private ImageButton controls;
    private PopupMenu menu;
    private AlertDialog shutdownDialog;
    private boolean bound;
    private boolean immersive = true;
    private VmBackend backend = VmBackend.QEMU;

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
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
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
        backendChoices = createBackendChoices();
        content.addView(backendChoices, new LinearLayout.LayoutParams(-2, -2));
        stateAction = new Button(this);
        LinearLayout.LayoutParams action = new LinearLayout.LayoutParams(-2, -2);
        action.topMargin = dp(8);
        content.addView(stateAction, action);
        statePanel.addView(content);
        return statePanel;
    }

    private RadioGroup createBackendChoices() {
        RadioGroup choices = new RadioGroup(this);
        RadioButton qemu = backendButton(R.string.vm_backend_qemu);
        RadioButton uml = backendButton(R.string.vm_backend_uml);
        choices.addView(qemu);
        choices.addView(uml);
        SharedPreferences preferences = getPreferences(MODE_PRIVATE);
        backend = VmBackend.fromName(preferences.getString(BACKEND, null));
        choices.check(backend == VmBackend.UML ? uml.getId() : qemu.getId());
        choices.setOnCheckedChangeListener((group, id) -> {
            backend = id == uml.getId() ? VmBackend.UML : VmBackend.QEMU;
            preferences.edit().putString(BACKEND, backend.name()).apply();
        });
        return choices;
    }

    private RadioButton backendButton(int label) {
        RadioButton button = new RadioButton(this);
        button.setId(View.generateViewId());
        button.setText(label);
        button.setMinHeight(dp(48));
        return button;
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
            case IDLE -> showLaunch(null);
            case STARTING -> showStatus(state.detail(), 0, null);
            case READY -> openDesktop();
            case STOPPING -> showStatus(getText(R.string.vm_stopping), 0, null);
            case ERROR -> showLaunch(state.detail());
        }
    }

    private void showLaunch(CharSequence detail) {
        showStatus(detail, R.string.vm_start, this::startGuest);
        if (BuildConfig.HAS_UML) backendChoices.setVisibility(View.VISIBLE);
    }

    private void showStatus(CharSequence text, int actionLabel, Runnable action) {
        setKeyboardVisible(false);
        status.setText(text);
        status.setVisibility(text == null || text.length() == 0 ? View.GONE : View.VISIBLE);
        backendChoices.setVisibility(View.GONE);
        stateAction.setVisibility(action == null ? View.GONE : View.VISIBLE);
        stateAction.setOnClickListener(action == null ? null : view -> action.run());
        if (action != null) stateAction.setText(actionLabel);
        statePanel.setVisibility(View.VISIBLE);
        statePanel.scrollTo(0, 0);
    }

    private void startGuest() {
        if (vm == null || (phase != VmService.Phase.IDLE && phase != VmService.Phase.ERROR)) return;
        showStatus(getText(R.string.vm_starting), 0, null);
        startForegroundService(VmService.startIntent(this, backend));
    }

    private void openDesktop() {
        if (vm == null || phase != VmService.Phase.READY) return;
        desktop.disconnect();
        showStatus(getText(R.string.vm_connecting_desktop), 0, null);
        desktop.connect(vm.desktopConnector(), () -> {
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
            if (statePanel.getVisibility() == View.GONE) {
                WindowInsets insets = desktop.getRootWindowInsets();
                boolean keyboardVisible = insets != null && insets.isVisible(WindowInsets.Type.ime());
                addAction(items, keyboardVisible ? R.string.vm_hide_keyboard : R.string.vm_show_keyboard,
                        () -> desktop.post(() -> setKeyboardVisible(!keyboardVisible)));
            }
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

    private boolean focusDesktop() {
        return phase == VmService.Phase.READY && statePanel.getVisibility() == View.GONE
                && menu == null && shutdownDialog == null && desktop.requestFocus();
    }

    private void setKeyboardVisible(boolean visible) {
        WindowInsetsController controller = desktop.getWindowInsetsController();
        if (controller == null) return;
        if (!visible) controller.hide(WindowInsets.Type.ime());
        else if (focusDesktop()) controller.show(WindowInsets.Type.ime());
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
