package dev.ubuntuvm.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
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
import android.widget.Toast;

import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

public final class MainActivity extends Activity {
    private static final String IMMERSIVE = "immersive";
    private static final long CLIPBOARD_TIMEOUT_MS = 5000;
    private final Handler main = new Handler(Looper.getMainLooper());
    private VmService.Connection vm;
    private VmService.Phase phase;
    private DesktopView desktop;
    private ScrollView statePanel;
    private TextView status;
    private Button stateAction;
    private ImageButton controls;
    private PopupMenu menu;
    private AlertDialog shutdownDialog;
    private AlertDialog guestAppPicker;
    private ClipboardRequest clipboardRequest;
    private Boolean clipboardToUbuntu;
    private boolean bound;
    private boolean resumed;
    private boolean immersive = true;

    private final Consumer<VmService.State> stateObserver = this::showState;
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
    protected void onResume() {
        super.onResume();
        resumed = true;
        transferClipboardIfFocused();
    }

    @Override
    protected void onPause() {
        resumed = false;
        clearClipboardTransfer();
        super.onPause();
    }

    @Override
    protected void onStop() {
        if (shutdownDialog != null) shutdownDialog.dismiss();
        if (guestAppPicker != null) guestAppPicker.dismiss();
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
    public void onMultiWindowModeChanged(boolean inMultiWindowMode, Configuration newConfig) {
        super.onMultiWindowModeChanged(inMultiWindowMode, newConfig);
        if (menu != null) menu.dismiss();
        updateSystemBars();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            updateSystemBars();
            transferClipboardIfFocused();
        }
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
        if (phase != VmService.Phase.READY) {
            if (guestAppPicker != null) guestAppPicker.dismiss();
            clearClipboardTransfer();
            desktop.disconnect();
        }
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
    }

    private void showStatus(CharSequence text, int actionLabel, Runnable action) {
        setKeyboardVisible(false);
        status.setText(text);
        status.setVisibility(text == null || text.length() == 0 ? View.GONE : View.VISIBLE);
        stateAction.setVisibility(action == null ? View.GONE : View.VISIBLE);
        stateAction.setOnClickListener(action == null ? null : view -> action.run());
        if (action != null) stateAction.setText(actionLabel);
        statePanel.setVisibility(View.VISIBLE);
        statePanel.scrollTo(0, 0);
    }

    private void startGuest() {
        if (vm == null || (phase != VmService.Phase.IDLE && phase != VmService.Phase.ERROR)) return;
        showStatus(getText(R.string.vm_starting), 0, null);
        startForegroundService(new Intent(this, VmService.class));
    }

    private void openDesktop() {
        if (vm == null || phase != VmService.Phase.READY) return;
        clearClipboardTransfer();
        desktop.disconnect();
        showStatus(getText(R.string.vm_connecting_desktop), 0, null);
        desktop.connect(vm.desktopConnector(), () -> {
            statePanel.setVisibility(View.GONE);
            focusDesktop();
        }, () -> {
            clearClipboardTransfer();
            showStatus(getText(R.string.vm_desktop_unavailable), R.string.vm_reconnect, this::openDesktop);
        });
    }

    private void showControls() {
        if (menu != null || vm == null) return;
        PopupMenu popup = new PopupMenu(this, controls, Gravity.END);
        Menu items = popup.getMenu();
        if (phase == VmService.Phase.READY) {
            addAction(items, R.string.vm_guest_apps, this::showGuestApps);
            if (statePanel.getVisibility() == View.GONE) {
                WindowInsets insets = desktop.getRootWindowInsets();
                boolean keyboardVisible = insets != null && insets.isVisible(WindowInsets.Type.ime());
                addAction(items, keyboardVisible ? R.string.vm_hide_keyboard : R.string.vm_show_keyboard,
                        () -> desktop.post(() -> setKeyboardVisible(!keyboardVisible)));
                addAction(items, R.string.vm_clipboard_send, () -> clipboardToUbuntu = true);
                addAction(items, R.string.vm_clipboard_receive, () -> clipboardToUbuntu = false);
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
            transferClipboardIfFocused();
        });
        menu = popup;
        popup.show();
    }

    private void showGuestApps() {
        GuestApps apps = vm == null ? null : vm.applications();
        if (guestAppPicker != null || apps == null) return;
        AlertDialog loading = new AlertDialog.Builder(this)
                .setTitle(R.string.vm_guest_apps)
                .setMessage(R.string.vm_guest_apps_loading)
                .setNegativeButton(R.string.cancel, null)
                .create();
        showGuestAppPicker(loading);
        new Thread(() -> {
            try {
                List<GuestApps.Application> installed = apps.list();
                main.post(() -> {
                    if (guestAppPicker != loading) return;
                    loading.dismiss();
                    AlertDialog.Builder picker = new AlertDialog.Builder(this)
                            .setTitle(R.string.vm_guest_apps)
                            .setNegativeButton(R.string.cancel, null);
                    if (installed.isEmpty()) {
                        picker.setMessage(R.string.vm_guest_apps_empty);
                    } else {
                        CharSequence[] names = installed.stream().map(GuestApps.Application::name)
                                .toArray(CharSequence[]::new);
                        picker.setItems(names, (dialog, index) -> GuestAppActivity.open(this, installed.get(index)));
                    }
                    showGuestAppPicker(picker.create());
                });
            } catch (IOException error) {
                Log.w("UbuntuVM", "Cannot list Ubuntu apps.", error);
                main.post(() -> {
                    if (guestAppPicker == loading) loading.setMessage(getText(R.string.vm_guest_apps_unavailable));
                });
            }
        }, "Ubuntu application list").start();
    }

    private void showGuestAppPicker(AlertDialog picker) {
        guestAppPicker = picker;
        picker.setOnDismissListener(dialog -> {
            if (guestAppPicker == picker) guestAppPicker = null;
        });
        picker.show();
    }

    private boolean canAccessClipboard() {
        return resumed && hasWindowFocus() && vm != null && phase == VmService.Phase.READY
                && menu == null && shutdownDialog == null;
    }

    private void transferClipboardIfFocused() {
        if (!canAccessClipboard()) return;
        ClipboardRequest request = clipboardRequest;
        if (request != null && request.received) {
            clearClipboardRequest();
            if (request.clipboard.available()) receiveClipboard(request.text);
            else showClipboardStatus(R.string.vm_clipboard_unavailable);
        }
        Boolean direction = clipboardToUbuntu;
        clipboardToUbuntu = null;
        if (direction != null) transferClipboard(direction);
    }

    private void transferClipboard(boolean toUbuntu) {
        if (clipboardRequest != null) return;
        RfbClipboard clipboard = vm.clipboard();
        if (clipboard == null || !clipboard.available()) {
            showClipboardStatus(R.string.vm_clipboard_unavailable);
            return;
        }
        if (toUbuntu) sendClipboard(clipboard);
        else requestClipboard(clipboard);
    }

    private void sendClipboard(RfbClipboard clipboard) {
        ClipboardManager manager = getSystemService(ClipboardManager.class);
        ClipData clip = manager.getPrimaryClip();
        CharSequence text = clip == null || clip.getItemCount() == 0 ? null : clip.getItemAt(0).getText();
        if (text == null || text.length() == 0) {
            showClipboardStatus(R.string.vm_clipboard_android_empty);
            return;
        }
        byte[] encoded = RfbClipboard.encodeText(text.toString());
        if (encoded == null) {
            showClipboardStatus(R.string.vm_clipboard_unsupported_text);
            return;
        }
        showClipboardStatus(clipboard.send(encoded) ? R.string.vm_clipboard_sent : R.string.vm_clipboard_unavailable);
    }

    private void requestClipboard(RfbClipboard clipboard) {
        ClipboardRequest request = new ClipboardRequest(clipboard);
        if (clipboard.request(request)) {
            clipboardRequest = request;
            main.postDelayed(request, request, CLIPBOARD_TIMEOUT_MS);
        } else {
            showClipboardStatus(R.string.vm_clipboard_unavailable);
        }
    }

    private void receiveClipboard(String text) {
        if (text == null || text.isEmpty()) {
            showClipboardStatus(R.string.vm_clipboard_ubuntu_empty);
            return;
        }
        getSystemService(ClipboardManager.class)
                .setPrimaryClip(ClipData.newPlainText(getText(R.string.vm_desktop), text));
        if (Build.VERSION.SDK_INT < 33) showClipboardStatus(R.string.vm_clipboard_received);
    }

    private void clearClipboardTransfer() {
        clipboardToUbuntu = null;
        clearClipboardRequest();
    }

    private void clearClipboardRequest() {
        ClipboardRequest request = clipboardRequest;
        if (request == null) return;
        clipboardRequest = null;
        request.clipboard.cancelRequest(request);
        main.removeCallbacksAndMessages(request);
    }

    private final class ClipboardRequest implements Consumer<String>, Runnable {
        private final RfbClipboard clipboard;
        private boolean received;
        private String text;

        ClipboardRequest(RfbClipboard clipboard) {
            this.clipboard = clipboard;
        }

        @Override
        public void accept(String result) {
            main.postDelayed(() -> {
                if (clipboardRequest != this) return;
                main.removeCallbacks(this, this);
                received = true;
                text = result;
                transferClipboardIfFocused();
            }, this, 0);
        }

        @Override
        public void run() {
            if (clipboardRequest != this) return;
            clearClipboardRequest();
            if (canAccessClipboard()) showClipboardStatus(R.string.vm_clipboard_timed_out);
        }
    }

    private void showClipboardStatus(int message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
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
            transferClipboardIfFocused();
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
