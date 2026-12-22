package dev.ubuntuvm.app;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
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
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.CircularProgressIndicator;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

public class MainActivity extends AppCompatActivity {
    private static final String IMMERSIVE = "immersive";
    private static final String PENDING_MIC_ENABLE = "pending_mic_enable";
    private static final int REQUEST_MICROPHONE = 1;
    private final boolean pickingShortcut;
    private VmService.Connection vm;
    private VmService.Phase phase;
    private DesktopView desktop;
    private ScrollView statePanel;
    private LinearLayout launchBrand;
    private CircularProgressIndicator stateProgress;
    private TextView status;
    private MaterialButton stateAction;
    private MaterialCardView launchCard;
    private TextView diskSummary;
    private TextView settingsSummary;
    private MaterialButton startupLogAction;
    private ImageButton controls;
    private VmPanel panel;
    private AlertDialog shutdownDialog;
    private AlertDialog vmSettingsDialog;
    private AlertDialog displaySettings;
    private DisplayProfiles displayProfiles;
    private DisplayProfiles.Screen displayProfile;
    private DesktopKeyboard keyboard;
    private boolean bound;
    private boolean resumed;
    private boolean shortcutBootRequested;
    private boolean shortcutSelected;
    private boolean openCatalogWhenReady;
    private boolean pendingMicEnable;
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
        if (savedInstanceState != null) {
            immersive = savedInstanceState.getBoolean(IMMERSIVE, true);
            pendingMicEnable = savedInstanceState.getBoolean(PENDING_MIC_ENABLE, false);
        }
        getWindow().setDecorFitsSystemWindows(false);

        FrameLayout layout = new FrameLayout(this);
        layout.setBackgroundColor(getColor(R.color.vm_canvas));
        layout.setOnApplyWindowInsetsListener(DesktopView::applyWindowInsetsPadding);

        desktop = new DesktopView(this);
        displayProfiles = new DisplayProfiles(this);
        layout.addView(desktop, new FrameLayout.LayoutParams(-1, -1));
        layout.addView(createStatePanel(), new FrameLayout.LayoutParams(-1, -1));

        controls = VmUi.floatingControlButton(this, R.drawable.ic_vm_controls, R.string.vm_controls);
        controls.setPointerIcon(PointerIcon.getSystemIcon(this, PointerIcon.TYPE_ARROW));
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
        launchBrand.addView(icon, new LinearLayout.LayoutParams(dp(84), dp(84)));

        TextView name = new TextView(this);
        name.setText(R.string.app_name);
        name.setTextSize(30);
        name.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        name.setTextColor(getColor(R.color.vm_panel_text));
        name.setAccessibilityHeading(true);
        LinearLayout.LayoutParams nameSize = new LinearLayout.LayoutParams(-2, -2);
        nameSize.topMargin = dp(12);
        nameSize.bottomMargin = dp(8);
        launchBrand.addView(name, nameSize);
        content.addView(launchBrand, new LinearLayout.LayoutParams(-2, -2));

        stateProgress = new CircularProgressIndicator(this);
        stateProgress.setIndeterminate(true);
        stateProgress.setIndicatorSize(dp(32));
        stateProgress.setTrackThickness(dp(3));
        stateProgress.setIndicatorColor(getColor(R.color.vm_accent));
        LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(-2, -2);
        progressParams.bottomMargin = dp(14);
        content.addView(stateProgress, progressParams);

        status = new TextView(this);
        status.setTextSize(15);
        status.setTextColor(getColor(R.color.vm_panel_secondary));
        status.setGravity(Gravity.CENTER);
        status.setMaxWidth(dp(420));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(status, new LinearLayout.LayoutParams(-2, -2));

        stateAction = new MaterialButton(this);
        stateAction.setAllCaps(false);
        stateAction.setMinHeight(dp(52));
        stateAction.setMinimumWidth(dp(200));
        stateAction.setCornerRadius(dp(26));
        stateAction.setTextSize(16);
        LinearLayout.LayoutParams actionParams = new LinearLayout.LayoutParams(-2, -2);
        actionParams.topMargin = dp(20);
        content.addView(stateAction, actionParams);

        launchCard = VmUi.surfaceCard(this);
        LinearLayout cardRows = new LinearLayout(this);
        cardRows.setOrientation(LinearLayout.VERTICAL);

        cardRows.addView(launchRow(R.drawable.ic_vm_apps, R.string.vm_guest_apps,
                getText(R.string.vm_guest_apps_description), true, () -> startGuest(true), null));
        cardRows.addView(VmUi.divider(this, 52));
        TextView[] diskSubHolder = new TextView[1];
        cardRows.addView(launchRow(R.drawable.ic_vm_disk, R.string.vm_disk_title,
                "", false, () -> DiskSettings.show(this), diskSubHolder));
        diskSummary = diskSubHolder[0];
        cardRows.addView(VmUi.divider(this, 52));
        TextView[] settingsSubHolder = new TextView[1];
        cardRows.addView(launchRow(R.drawable.ic_vm_settings, R.string.vm_settings,
                "", false, () -> showVmSettings(false), settingsSubHolder));
        settingsSummary = settingsSubHolder[0];

        launchCard.addView(cardRows, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(dp(340), -2);
        cardParams.topMargin = dp(24);
        content.addView(launchCard, cardParams);

        startupLogAction = new MaterialButton(this, null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle);
        startupLogAction.setAllCaps(false);
        startupLogAction.setCornerRadius(dp(20));
        startupLogAction.setText(R.string.vm_startup_log);
        startupLogAction.setOnClickListener(view -> showStartupLog());
        LinearLayout.LayoutParams logParams = new LinearLayout.LayoutParams(-2, -2);
        logParams.topMargin = dp(16);
        content.addView(startupLogAction, logParams);

        statePanel.addView(content);
        return statePanel;
    }

    private LinearLayout launchRow(int iconRes, int titleRes, CharSequence subtitle, boolean accentIcon,
                                   Runnable onClick, TextView[] subtitleOut) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));
        row.setPadding(dp(16), dp(12), dp(14), dp(12));
        row.setClickable(true);
        row.setFocusable(true);
        row.setBackground(new RippleDrawable(
                ColorStateList.valueOf(0x26FFFFFF), null, new ColorDrawable(Color.WHITE)));
        row.setOnClickListener(view -> onClick.run());

        ImageView icon = new ImageView(this);
        icon.setImageResource(iconRes);
        icon.setImageTintList(ColorStateList.valueOf(
                getColor(accentIcon ? R.color.vm_accent : R.color.vm_panel_secondary)));
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(22), dp(22));
        iconParams.setMarginEnd(dp(14));
        row.addView(icon, iconParams);

        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText(titleRes);
        title.setTextSize(15);
        title.setTextColor(getColor(R.color.vm_panel_text));
        text.addView(title);
        TextView sub = new TextView(this);
        sub.setText(subtitle);
        sub.setTextSize(12);
        sub.setTextColor(getColor(R.color.vm_panel_secondary));
        text.addView(sub);
        if (subtitleOut != null) subtitleOut[0] = sub;
        row.addView(text, new LinearLayout.LayoutParams(0, -2, 1));

        ImageView chevron = new ImageView(this);
        chevron.setImageResource(R.drawable.ic_vm_chevron_right);
        chevron.setImageTintList(ColorStateList.valueOf(getColor(R.color.vm_panel_secondary)));
        row.addView(chevron, new LinearLayout.LayoutParams(dp(20), dp(20)));
        return row;
    }

    private void refreshLaunchSummaries() {
        if (diskSummary != null) diskSummary.setText(DiskSettings.summary(this));
        if (settingsSummary != null) settingsSummary.setText(VmConfig.load(this).summary(this));
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!pickingShortcut) getSystemService(DisplayManager.class).registerDisplayListener(displayListener, null);
        bound = bindService(new Intent(this, VmService.class), connection, BIND_AUTO_CREATE);
        if (!bound) showStatus(getText(R.string.vm_service_unavailable), false, 0, null);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        refreshLaunchSummaries();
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
        if (vmSettingsDialog != null) vmSettingsDialog.dismiss();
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
        outState.putBoolean(PENDING_MIC_ENABLE, pendingMicEnable);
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
        if (phase != next) {
            dismissPanel();
            dismissShutdownDialog();
        }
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
            showStatus(getText(R.string.vm_connecting), true, 0, null);
            return;
        }
        switch (state.phase()) {
            case IDLE -> showLaunch(state.detail());
            case STARTING, MAINTENANCE -> showStatus(state.detail(), true, 0, null);
            case READY -> {
                updateClipboardFocus();
                openDesktop();
                openPendingCatalog();
                applyPendingMicrophone();
            }
            case STOPPING -> showStatus(getText(R.string.vm_stopping), true, R.string.vm_force_stop,
                    this::confirmForceStop);
            case ERROR -> {
                showLaunch(state.detail());
                showStartupLogAction();
            }
        }
    }

    private void showLaunch(CharSequence detail) {
        openCatalogWhenReady = false;
        showStatus(detail, false, R.string.vm_start, () -> startGuest(false));
        launchBrand.setVisibility(View.VISIBLE);
        launchCard.setVisibility(View.VISIBLE);
        refreshLaunchSummaries();
    }

    private void showShortcutState(VmService.State state) {
        controls.setVisibility(View.GONE);
        if (state == null) {
            showStatus(getText(R.string.vm_connecting), true, 0, null);
            return;
        }
        switch (state.phase()) {
            case IDLE, ERROR -> {
                if (shortcutBootRequested) {
                    showShortcutBootFailure(state.detail().isEmpty()
                            ? getText(R.string.vm_guest_app_boot_interrupted) : state.detail());
                    showStartupLogAction();
                } else {
                    showStatus(getText(R.string.vm_starting), true, 0, null);
                }
            }
            case STARTING -> {
                shortcutBootRequested = true;
                showStatus(state.detail(), true, 0, null);
            }
            case STOPPING -> showStatus(getText(R.string.vm_stopping), true, R.string.vm_force_stop,
                    this::confirmForceStop);
            case MAINTENANCE -> showStatus(state.detail(), true, 0, null);
            case READY -> showStatus(null, false, 0, null);
        }
        advanceShortcutPicker();
    }

    private void showShortcutBootFailure(CharSequence message) {
        showStatus(message, false, R.string.vm_guest_apps_retry, () -> {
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
                showStatus(getText(R.string.vm_guest_app_shortcut_loading), true, 0, null);
                GuestAppShortcut.pin(this, apps, app, true);
            }, null);
        } else if (!shortcutBootRequested && (phase == VmService.Phase.IDLE || phase == VmService.Phase.ERROR)) {
            shortcutBootRequested = true;
            showStatus(getText(R.string.vm_starting), true, 0, null);
            try {
                startForegroundService(new Intent(this, VmService.class));
            } catch (IllegalStateException | SecurityException error) {
                showShortcutBootFailure(getText(R.string.vm_start_failed));
            }
        }
    }

    private void showStatus(CharSequence text, boolean busy, int actionLabel, Runnable action) {
        WindowInsetsController controller = desktop.getWindowInsetsController();
        if (controller != null) controller.hide(WindowInsets.Type.ime());
        keyboard.setVisibility(View.GONE);
        launchBrand.setVisibility(View.GONE);
        launchCard.setVisibility(View.GONE);
        startupLogAction.setVisibility(View.GONE);
        stateProgress.setVisibility(busy ? View.VISIBLE : View.GONE);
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
        String logText = vm.startupLog();
        TextView text = new TextView(this);
        text.setText(logText);
        text.setTextIsSelectable(true);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextSize(12);
        text.setTextColor(getColor(R.color.vm_panel_text));
        text.setPadding(dp(20), dp(12), dp(20), dp(12));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(text);
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.vm_startup_log)
                .setView(scroll)
                .setNeutralButton(R.string.vm_log_copy, (dialog, which) -> {
                    ClipboardManager clipboard = getSystemService(ClipboardManager.class);
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(ClipData.newPlainText(getText(R.string.vm_startup_log), logText));
                        Toast.makeText(this, R.string.vm_log_copied, Toast.LENGTH_SHORT).show();
                    }
                })
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private void startGuest(boolean openCatalog) {
        if (vm == null || (phase != VmService.Phase.IDLE && phase != VmService.Phase.ERROR)) return;
        openCatalogWhenReady = openCatalog;
        showStatus(getText(R.string.vm_starting), true, 0, null);
        startForegroundService(new Intent(this, VmService.class));
    }

    private void openDesktop() {
        if (vm == null || phase != VmService.Phase.READY) return;
        desktop.disconnect();
        showStatus(getText(R.string.vm_connecting_desktop), true, 0, null);
        desktop.connect(vm.desktopConnector(), () -> {
            statePanel.setVisibility(View.GONE);
            keyboard.setVisibility(View.VISIBLE);
            focusDesktop();
            refreshDisplayProfile();
        }, () -> {
            showStatus(getText(R.string.vm_desktop_unavailable), false, R.string.vm_reconnect, this::openDesktop);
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
        AlertDialog loading = DisplayProfiles.showLoading(this, screen);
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
            boolean desktopVisible = statePanel.getVisibility() == View.GONE;
            List<VmPanel.QuickTile> quickTiles = new ArrayList<>();
            if (desktopVisible) {
                quickTiles.add(new VmPanel.QuickTile(
                        R.drawable.ic_vm_keyboard, R.drawable.ic_vm_keyboard,
                        R.string.vm_quick_keyboard, R.string.vm_quick_keyboard,
                        keyboard::isKeyboardVisible, true, () -> desktop.post(keyboard::toggleKeyboard)));
                quickTiles.add(new VmPanel.QuickTile(
                        R.drawable.ic_vm_touchpad, R.drawable.ic_vm_touchpad,
                        R.string.vm_quick_direct_touch, R.string.vm_quick_touchpad,
                        keyboard::isDirectTouch, false, keyboard::toggleTouchMode));
            }
            quickTiles.add(new VmPanel.QuickTile(
                    R.drawable.ic_vm_volume_on, R.drawable.ic_vm_volume_off,
                    R.string.vm_quick_audio, R.string.vm_quick_audio,
                    () -> vm != null && !vm.isAudioMuted(), false, () -> {
                        if (vm != null) vm.setAudioMuted(!vm.isAudioMuted());
                    }));
            quickTiles.add(new VmPanel.QuickTile(
                    R.drawable.ic_vm_mic_on, R.drawable.ic_vm_mic_off,
                    R.string.vm_quick_mic, R.string.vm_quick_mic,
                    () -> vm != null && vm.isMicrophoneEnabled(), false, this::toggleMicrophone));
            opened.addQuickToggles(quickTiles);

            opened.addCatalog(catalog);

            opened.addSection(R.string.vm_controls_workspace)
                    .addRow(R.drawable.ic_vm_folder, R.string.vm_share_ubuntu, null, true,
                            () -> FileTransferActivity.browse(this));

            if (desktopVisible) {
                VmPanel.Section displayInput = opened.addSection(R.string.vm_controls_display_input);
                if (displayProfile != null) {
                    displayInput.addRow(R.drawable.ic_vm_display, R.string.vm_display_profiles,
                            displayProfiles.summary(this, displayProfile), true, this::showDisplaySettings);
                }
                displayInput.addSwitch(R.drawable.ic_vm_keyboard, R.string.vm_extra_keys_bar, null,
                        keyboard.isExtraKeysVisible(), keyboard::setExtraKeysVisible);
                if (!isInMultiWindowMode()) {
                    displayInput.addSwitch(R.drawable.ic_vm_display, R.string.vm_hide_system_bars, null,
                            immersive, checked -> {
                                immersive = checked;
                                updateSystemBars();
                            });
                }
            }

            VmPanel.Section system = opened.addSection(R.string.vm_controls_system);
            system.addRow(R.drawable.ic_vm_settings, R.string.vm_settings,
                    VmConfig.load(this).summary(this), true, () -> showVmSettings(true));
            system.addRow(R.drawable.ic_vm_reconnect, R.string.vm_reconnect, null, false, this::openDesktop);
            system.addRow(R.drawable.ic_vm_minimize, R.string.vm_minimize, null, false, () -> moveTaskToBack(true));
            String startupLog = vm.startupLog();
            if (!startupLog.isEmpty()) {
                system.addSubpageRow(R.drawable.ic_vm_info, R.string.vm_startup_log,
                        vm.integrationStatus(), () -> opened.showStartupLogPage(startupLog));
            } else {
                system.addRow(R.drawable.ic_vm_info, R.string.vm_integration, vm.integrationStatus(),
                        false, null);
            }

            opened.setPowerBar(this::confirmReboot, this::confirmShutdown, this::confirmForceStop);
        } else {
            opened.addSection(R.string.vm_controls_session)
                    .addRow(R.drawable.ic_vm_minimize, R.string.vm_minimize, null, false,
                            () -> moveTaskToBack(true))
                    .addDangerRow(R.drawable.ic_vm_force_stop, R.string.vm_cancel_startup, null, () -> {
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

    private void toggleMicrophone() {
        if (vm == null) return;
        if (vm.isMicrophoneEnabled()) {
            vm.setMicrophoneEnabled(false);
        } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            if (!vm.setMicrophoneEnabled(true)) {
                Toast.makeText(this, R.string.vm_mic_unavailable, Toast.LENGTH_LONG).show();
            }
        } else {
            dismissPanel();
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_MICROPHONE);
        }
    }

    private void dismissPanel() {
        VmPanel opened = panel;
        panel = null;
        if (opened != null) opened.dismiss();
    }

    private void dismissShutdownDialog() {
        AlertDialog dialog = shutdownDialog;
        shutdownDialog = null;
        if (dialog != null) dialog.dismiss();
    }

    private void showShutdownDialog(AlertDialog dialog, boolean dangerPositive) {
        dismissShutdownDialog();
        shutdownDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (shutdownDialog == dialog) shutdownDialog = null;
            focusDesktop();
        });
        dialog.show();
        if (dangerPositive) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(getColor(R.color.vm_danger));
        }
    }

    private void confirmShutdown() {
        showShutdownDialog(new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.vm_shutdown_title)
                .setMessage(R.string.vm_shutdown_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.vm_shutdown, (dialog, choice) -> {
                    if (vm != null) vm.stopGuest();
                })
                .create(), false);
    }

    private void confirmReboot() {
        showShutdownDialog(new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.vm_reboot_title)
                .setMessage(R.string.vm_shutdown_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.vm_reboot, (dialog, choice) -> {
                    if (vm != null) vm.rebootGuest();
                })
                .create(), false);
    }

    private void confirmForceStop() {
        showShutdownDialog(new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.vm_force_stop_title)
                .setMessage(R.string.vm_force_stop_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.vm_force_stop, (dialog, choice) -> {
                    if (vm != null) vm.forceStopGuest();
                })
                .create(), true);
    }

    private void showVmSettings(boolean vmRunning) {
        if (vmSettingsDialog != null) return;
        vmSettingsDialog = VmConfig.showDialog(this, vmRunning);
        vmSettingsDialog.setOnDismissListener(dialog -> {
            vmSettingsDialog = null;
            refreshLaunchSummaries();
            focusDesktop();
        });
    }

    private boolean focusDesktop() {
        return phase == VmService.Phase.READY && statePanel.getVisibility() == View.GONE
                && panel == null && shutdownDialog == null && vmSettingsDialog == null
                && displaySettings == null && desktop.requestFocus();
    }

    private void applyPendingMicrophone() {
        if (!pendingMicEnable || vm == null || phase != VmService.Phase.READY) return;
        pendingMicEnable = false;
        if (!vm.setMicrophoneEnabled(true)) {
            Toast.makeText(this, R.string.vm_mic_unavailable, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_MICROPHONE) return;
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (!granted) {
            pendingMicEnable = false;
            Toast.makeText(this, R.string.vm_mic_permission_denied, Toast.LENGTH_LONG).show();
            return;
        }
        pendingMicEnable = true;
        applyPendingMicrophone();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (phase == VmService.Phase.READY && event.getKeyCode() == KeyEvent.KEYCODE_BACK
                && event.isFromSource(InputDevice.SOURCE_MOUSE)) return true;
        return super.dispatchKeyEvent(event);
    }

    private int dp(int value) {
        return VmUi.dp(this, value);
    }
}
