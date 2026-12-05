package dev.ubuntuvm.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.IBinder;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.PointerIcon;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.function.Consumer;

public class MainActivity extends Activity {
    private static final String IMMERSIVE = "immersive";
    private final boolean pickingShortcut;
    private VmService.Connection vm;
    private VmService.Phase phase;
    private DesktopView desktop;
    private ScrollView statePanel;
    private LinearLayout launchBrand;
    private TextView status;
    private Button stateAction;
    private Button guestAppsAction;
    private Button diskAction;
    private Button startupLogAction;
    private ImageButton controls;
    private VmPanel panel;
    private AlertDialog shutdownDialog;
    private AlertDialog displaySettings;
    private DisplayProfiles displayProfiles;
    private DisplayProfiles.Screen displayProfile;
    private DesktopKeyboard keyboard;
    private boolean bound;
    private boolean resumed;
    private boolean shortcutBootRequested;
    private boolean shortcutSelected;
    private boolean openCatalogWhenReady;
    private boolean immersive = true;

    public MainActivity() {
        this(false);
    }

    MainActivity(boolean pickingShortcut) {
        this.pickingShortcut = pickingShortcut;
    }

    private final Consumer<VmService.State> stateObserver = this::showState;
    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int id) { refreshDisplayProfile(); }

        @Override
        public void onDisplayRemoved(int id) { refreshDisplayProfile(); }

        @Override
        public void onDisplayChanged(int id) { refreshDisplayProfile(); }
    };
    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            if (!bound) return;
            clearVmConnection();
            vm = (VmService.Connection) binder;
            vm.addObserver(stateObserver);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            clearVmConnection();
            showState(null);
        }
    };

    private void clearVmConnection() {
        if (vm != null) {
            vm.setClipboardFocused(this, false);
            vm.removeObserver(stateObserver);
            vm = null;
        }
    }

    @Override
    @SuppressWarnings("deprecation") // Enable edge-to-edge on Android 11 through 14.
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) immersive = savedInstanceState.getBoolean(IMMERSIVE, true);
        getWindow().setDecorFitsSystemWindows(false);

        FrameLayout layout = new FrameLayout(this);
        layout.setBackgroundColor(0xff100f11);
        layout.setOnApplyWindowInsetsListener(DesktopView::applyWindowInsetsPadding);

        desktop = new DesktopView(this);
        displayProfiles = new DisplayProfiles(this);
        layout.addView(desktop, new FrameLayout.LayoutParams(-1, -1));
        layout.addView(createStatePanel(), new FrameLayout.LayoutParams(-1, -1));

        controls = new ImageButton(this);
        controls.setImageResource(R.drawable.ic_vm_controls);
        controls.setImageTintList(ColorStateList.valueOf(0xffffffff));
        controls.setContentDescription(getText(R.string.vm_controls));
        controls.setTooltipText(getText(R.string.vm_controls));
        controls.setPointerIcon(PointerIcon.getSystemIcon(this, PointerIcon.TYPE_ARROW));
        controls.setBackground(controlBackground());
        controls.setOnClickListener(view -> showControls(false));
        FrameLayout.LayoutParams anchor = new FrameLayout.LayoutParams(
                dp(48), dp(48), Gravity.END | Gravity.CENTER_VERTICAL);
        anchor.setMarginEnd(dp(12));
        layout.addView(controls, anchor);
        keyboard = DesktopKeyboard.addTo(layout, desktop);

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
        launchBrand = new LinearLayout(this);
        launchBrand.setOrientation(LinearLayout.VERTICAL);
        launchBrand.setGravity(Gravity.CENTER);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.mipmap.ic_launcher);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        launchBrand.addView(icon, new LinearLayout.LayoutParams(dp(80), dp(80)));
        TextView name = new TextView(this);
        name.setText(R.string.app_name);
        name.setTextSize(32);
        name.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        name.setTextColor(getColor(R.color.vm_panel_text));
        name.setAccessibilityHeading(true);
        LinearLayout.LayoutParams nameSize = new LinearLayout.LayoutParams(-2, -2);
        nameSize.topMargin = dp(10);
        nameSize.bottomMargin = dp(12);
        launchBrand.addView(name, nameSize);
        content.addView(launchBrand, new LinearLayout.LayoutParams(-2, -2));
        status = new TextView(this);
        status.setTextSize(16);
        status.setGravity(Gravity.CENTER);
        status.setMaxWidth(dp(480));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(status, new LinearLayout.LayoutParams(-2, -2));
        stateAction = new Button(this);
        stateAction.setAllCaps(false);
        stateAction.setMinHeight(dp(48));
        stateAction.setTextColor(getColor(R.color.vm_accent_ink));
        stateAction.setBackgroundTintList(ColorStateList.valueOf(getColor(R.color.vm_accent)));
        LinearLayout.LayoutParams action = new LinearLayout.LayoutParams(-2, -2);
        action.topMargin = dp(8);
        content.addView(stateAction, action);
        guestAppsAction = new Button(this, null, android.R.attr.borderlessButtonStyle);
        guestAppsAction.setAllCaps(false);
        guestAppsAction.setMinHeight(dp(48));
        guestAppsAction.setText(R.string.vm_guest_apps);
        guestAppsAction.setTextColor(getColor(R.color.vm_accent));
        guestAppsAction.setOnClickListener(view -> startGuest(true));
        content.addView(guestAppsAction, new LinearLayout.LayoutParams(-2, -2));
        diskAction = new Button(this, null, android.R.attr.borderlessButtonStyle);
        diskAction.setAllCaps(false);
        diskAction.setMinHeight(dp(48));
        diskAction.setText(R.string.vm_disk_title);
        diskAction.setOnClickListener(view -> DiskSettings.show(this));
        content.addView(diskAction, new LinearLayout.LayoutParams(-2, -2));
        startupLogAction = new Button(this, null, android.R.attr.borderlessButtonStyle);
        startupLogAction.setAllCaps(false);
        startupLogAction.setMinHeight(dp(48));
        startupLogAction.setText(R.string.vm_startup_log);
        startupLogAction.setOnClickListener(view -> showStartupLog());
        content.addView(startupLogAction, new LinearLayout.LayoutParams(-2, -2));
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
        if (!pickingShortcut) getSystemService(DisplayManager.class).registerDisplayListener(displayListener, null);
        bound = bindService(new Intent(this, VmService.class), connection, BIND_AUTO_CREATE);
        if (!bound) showStatus(getText(R.string.vm_service_unavailable), 0, null);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        updateClipboardFocus();
        refreshDisplayProfile();
        if (pickingShortcut) advanceShortcutPicker();
        else openPendingCatalog();
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (displaySettings != null) displaySettings.dismiss();
        updateClipboardFocus();
        super.onPause();
    }

    @Override
    protected void onStop() {
        if (!pickingShortcut) getSystemService(DisplayManager.class).unregisterDisplayListener(displayListener);
        dismissPanel();
        if (shutdownDialog != null) shutdownDialog.dismiss();
        clearVmConnection();
        if (bound) unbindService(connection);
        bound = false;
        showState(null);
        super.onStop();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean(IMMERSIVE, immersive);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result == RESULT_OK && (request == DiskSettings.EXPORT_REQUEST || request == DiskSettings.RESTORE_REQUEST)) {
            DiskSettings.onResult(this, request, data);
        }
    }

    @Override
    public void onMultiWindowModeChanged(boolean inMultiWindowMode, Configuration newConfig) {
        super.onMultiWindowModeChanged(inMultiWindowMode, newConfig);
        if (pickingShortcut) {
            if (panel != null) panel.updateWidth(this);
        } else {
            dismissPanel();
        }
        updateSystemBars();
        refreshDisplayProfile();
    }

    @Override
    public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if (panel != null) panel.updateWidth(this);
        refreshDisplayProfile();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        updateClipboardFocus();
        if (hasFocus) {
            updateSystemBars();
            refreshDisplayProfile();
        }
    }

    private void updateClipboardFocus() {
        if (vm != null && !pickingShortcut) {
            vm.setClipboardFocused(this, resumed && hasWindowFocus());
        }
    }

    private void updateSystemBars() {
        WindowInsetsController controller = getWindow().getInsetsController();
        if (controller == null) return;
        int bars = WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars();
        if (phase == VmService.Phase.READY && immersive && !pickingShortcut && !isInMultiWindowMode()) {
            controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            controller.hide(bars);
        } else {
            controller.show(bars);
        }
    }

    private void showState(VmService.State state) {
        VmService.Phase next = state == null ? null : state.phase();
        if (phase != next) dismissPanel();
        phase = next;
        if (pickingShortcut) {
            showShortcutState(state);
            return;
        }
        boolean active = phase == VmService.Phase.STARTING || phase == VmService.Phase.READY;
        controls.setVisibility(active ? View.VISIBLE : View.GONE);
        updateSystemBars();
        if (phase != VmService.Phase.READY) {
            displayProfile = null;
            if (displaySettings != null) displaySettings.dismiss();
            desktop.disconnect();
        }
        if (state == null) {
            showStatus(getText(R.string.vm_connecting), 0, null);
            return;
        }
        switch (state.phase()) {
            case IDLE -> showLaunch(state.detail());
            case STARTING, MAINTENANCE -> showStatus(state.detail(), 0, null);
            case READY -> {
                updateClipboardFocus();
                openDesktop();
                openPendingCatalog();
            }
            case STOPPING -> showStatus(getText(R.string.vm_stopping), 0, null);
            case ERROR -> {
                showLaunch(state.detail());
                showStartupLogAction();
            }
        }
    }

    private void showLaunch(CharSequence detail) {
        openCatalogWhenReady = false;
        showStatus(detail, R.string.vm_start, () -> startGuest(false));
        launchBrand.setVisibility(View.VISIBLE);
        guestAppsAction.setVisibility(View.VISIBLE);
        diskAction.setVisibility(View.VISIBLE);
    }

    private void showShortcutState(VmService.State state) {
        controls.setVisibility(View.GONE);
        if (state == null) {
            showStatus(getText(R.string.vm_connecting), 0, null);
            return;
        }
        switch (state.phase()) {
            case IDLE, ERROR -> {
                if (shortcutBootRequested) {
                    showShortcutBootFailure(state.detail().isEmpty()
                            ? getText(R.string.vm_guest_app_boot_interrupted) : state.detail());
                    showStartupLogAction();
                } else {
                    showStatus(getText(R.string.vm_starting), 0, null);
                }
            }
            case STARTING -> {
                shortcutBootRequested = true;
                showStatus(state.detail(), 0, null);
            }
            case STOPPING -> showStatus(getText(R.string.vm_stopping), 0, null);
            case MAINTENANCE -> showStatus(state.detail(), 0, null);
            case READY -> showStatus(null, 0, null);
        }
        advanceShortcutPicker();
    }

    private void showShortcutBootFailure(CharSequence message) {
        showStatus(message, R.string.vm_guest_apps_retry, () -> {
            shortcutBootRequested = false;
            advanceShortcutPicker();
        });
    }

    private void advanceShortcutPicker() {
        if (!resumed || vm == null || phase == null || shortcutSelected || isFinishing()) return;
        if (phase == VmService.Phase.READY && panel == null) {
            shortcutBootRequested = true;
            GuestApps apps = vm.applications();
            VmPanel opened = new VmPanel(this);
            panel = opened;
            opened.setOnDismissListener(dismissed -> {
                if (panel != opened) return;
                panel = null;
                Runnable selected = opened.selectedAction();
                if (selected == null) finish();
                else selected.run();
            });
            opened.show();
            opened.showCatalog(apps, app -> {
                shortcutSelected = true;
                showStatus(getText(R.string.vm_guest_app_shortcut_loading), 0, null);
                GuestAppShortcut.pin(this, apps, app, true);
            }, null);
        } else if (!shortcutBootRequested && (phase == VmService.Phase.IDLE || phase == VmService.Phase.ERROR)) {
            shortcutBootRequested = true;
            showStatus(getText(R.string.vm_starting), 0, null);
            try {
                startForegroundService(new Intent(this, VmService.class));
            } catch (IllegalStateException | SecurityException error) {
                showShortcutBootFailure(getText(R.string.vm_start_failed));
            }
        }
    }

    private void showStatus(CharSequence text, int actionLabel, Runnable action) {
        WindowInsetsController controller = desktop.getWindowInsetsController();
        if (controller != null) controller.hide(WindowInsets.Type.ime());
        keyboard.setVisibility(View.GONE);
        launchBrand.setVisibility(View.GONE);
        guestAppsAction.setVisibility(View.GONE);
        diskAction.setVisibility(View.GONE);
        startupLogAction.setVisibility(View.GONE);
        status.setText(text);
        status.setVisibility(text == null || text.length() == 0 ? View.GONE : View.VISIBLE);
        stateAction.setVisibility(action == null ? View.GONE : View.VISIBLE);
        stateAction.setOnClickListener(action == null ? null : view -> action.run());
        if (action != null) stateAction.setText(actionLabel);
        statePanel.setVisibility(View.VISIBLE);
        statePanel.scrollTo(0, 0);
    }

    private void showStartupLogAction() {
        if (vm != null && !vm.startupLog().isEmpty()) startupLogAction.setVisibility(View.VISIBLE);
    }

    private void showStartupLog() {
        if (vm == null || vm.startupLog().isEmpty()) return;
        TextView text = new TextView(this);
        text.setText(vm.startupLog());
        text.setTextIsSelectable(true);
        text.setTypeface(Typeface.MONOSPACE);
        text.setPadding(dp(24), dp(12), dp(24), dp(12));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(text);
        new AlertDialog.Builder(this)
                .setTitle(R.string.vm_startup_log)
                .setView(scroll)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private void startGuest(boolean openCatalog) {
        if (vm == null || (phase != VmService.Phase.IDLE && phase != VmService.Phase.ERROR)) return;
        openCatalogWhenReady = openCatalog;
        showStatus(getText(R.string.vm_starting), 0, null);
        startForegroundService(new Intent(this, VmService.class));
    }

    private void openDesktop() {
        if (vm == null || phase != VmService.Phase.READY) return;
        desktop.disconnect();
        showStatus(getText(R.string.vm_connecting_desktop), 0, null);
        desktop.connect(vm.desktopConnector(), () -> {
            statePanel.setVisibility(View.GONE);
            keyboard.setVisibility(View.VISIBLE);
            focusDesktop();
            refreshDisplayProfile();
        }, () -> {
            showStatus(getText(R.string.vm_desktop_unavailable), R.string.vm_reconnect, this::openDesktop);
        });
    }

    private void refreshDisplayProfile() {
        if (pickingShortcut || !resumed || vm == null || phase != VmService.Phase.READY
                || statePanel.getVisibility() != View.GONE) return;
        DisplayProfiles.Screen screen = DisplayProfiles.screen(this);
        if (displayProfile == screen) return;
        displayProfile = screen;
        if (displaySettings != null) displaySettings.dismiss();
        applyDisplayProfile(screen, displayProfiles.load(screen));
    }

    private void applyDisplayProfile(DisplayProfiles.Screen screen, GuestApps.DisplayMode mode) {
        vm.applyDisplayMode(mode, success -> {
            if (success == null && resumed && displayProfile == screen) {
                Toast.makeText(this, R.string.vm_display_apply_failed, Toast.LENGTH_LONG).show();
            }
        });
    }

    private void showDisplaySettings() {
        if (displaySettings != null || vm == null || displayProfile == null) return;
        DisplayProfiles.Screen screen = displayProfile;
        AlertDialog loading = new AlertDialog.Builder(this).setTitle(screen.label)
                .setMessage(R.string.vm_display_loading).setNegativeButton(R.string.cancel, null).show();
        trackDisplaySettings(loading);
        vm.loadDisplayModes(state -> {
            if (displaySettings != loading || !loading.isShowing() || !resumed) return;
            loading.dismiss();
            if (state == null) {
                Toast.makeText(this, R.string.vm_display_unavailable, Toast.LENGTH_LONG).show();
                return;
            }
            trackDisplaySettings(displayProfiles.showEditor(this, screen, state, mode -> {
                if (vm == null || displayProfile != screen) return;
                displayProfiles.save(screen, mode);
                applyDisplayProfile(screen, mode);
            }));
        });
    }

    private void trackDisplaySettings(AlertDialog dialog) {
        displaySettings = dialog;
        dialog.setOnDismissListener(ignored -> {
            if (displaySettings == dialog) displaySettings = null;
            focusDesktop();
        });
    }

    private void openPendingCatalog() {
        if (!openCatalogWhenReady || !resumed || phase != VmService.Phase.READY) return;
        openCatalogWhenReady = false;
        showControls(true);
    }

    private void showControls(boolean openCatalog) {
        if (panel != null || vm == null
                || (phase != VmService.Phase.READY && phase != VmService.Phase.STARTING)) return;
        VmPanel opened = new VmPanel(this);
        Runnable catalog = () -> {
            GuestApps apps = vm.applications();
            opened.showCatalog(apps, app -> GuestAppActivity.open(this, app),
                    app -> GuestAppShortcut.pin(this, apps, app, false));
        };
        if (phase == VmService.Phase.READY) {
            opened.addCatalog(catalog);
            opened.addAction(R.string.vm_share_ubuntu, () -> FileTransferActivity.browse(this));
            if (statePanel.getVisibility() == View.GONE) {
                opened.addAction(keyboard.keyboardAction(), () -> desktop.post(keyboard::toggleKeyboard));
                if (displayProfile != null) opened.addAction(R.string.vm_display_profiles, this::showDisplaySettings);
                opened.addAction(keyboard.touchAction(), keyboard::toggleTouchMode);
                opened.addAction(keyboard.extraKeysAction(), keyboard::toggleExtraKeys);
            }
            opened.addSection(R.string.vm_controls_session);
            if (!isInMultiWindowMode()) {
                opened.addAction(immersive ? R.string.vm_show_bars : R.string.vm_hide_bars, () -> {
                    immersive = !immersive;
                    updateSystemBars();
                });
            }
            opened.addAction(R.string.vm_reconnect, this::openDesktop);
            opened.addAction(R.string.vm_minimize, () -> moveTaskToBack(true));
            opened.addAction(R.string.vm_shutdown_menu, this::confirmShutdown);
            opened.addSection(R.string.vm_integration);
            opened.addInfo(vm.integrationStatus());
            if (!vm.startupLog().isEmpty()) opened.addAction(R.string.vm_startup_log, this::showStartupLog);
        } else {
            opened.addAction(R.string.vm_minimize, () -> moveTaskToBack(true));
            opened.addAction(R.string.vm_cancel_startup, () -> {
                if (vm != null) vm.stopGuest();
            });
        }
        panel = opened;
        opened.setOnDismissListener(dismissed -> {
            if (panel != opened) return;
            panel = null;
            Runnable selected = opened.selectedAction();
            if (selected != null && resumed) selected.run();
            focusDesktop();
        });
        opened.show();
        if (openCatalog) catalog.run();
    }

    private void dismissPanel() {
        VmPanel opened = panel;
        panel = null;
        if (opened != null) opened.dismiss();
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
                && panel == null && shutdownDialog == null && displaySettings == null && desktop.requestFocus();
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
