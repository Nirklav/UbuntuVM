package dev.ubuntuvm.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;

@SuppressLint("ViewConstructor") // Created in code with its target desktop.
final class DesktopKeyboard extends LinearLayout {
    private static final String DIRECT_TOUCH = "direct_touch";
    private static final String EXTRA_KEYS = "extra_keys";
    private final DesktopView desktop;
    private final SharedPreferences preferences;
    private final LinearLayout keys;
    private final Button ctrl;
    private final Button alt;
    private final SharedPreferences.OnSharedPreferenceChangeListener preferenceListener =
            (settings, key) -> applyPreferences();

    static DesktopKeyboard addTo(FrameLayout layout, DesktopView desktop) {
        DesktopKeyboard keyboard = new DesktopKeyboard(layout.getContext(), desktop);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(-2, -2, Gravity.END | Gravity.BOTTOM);
        params.setMarginEnd(keyboard.dp(8));
        params.bottomMargin = keyboard.dp(4);
        layout.addView(keyboard, params);
        keyboard.setVisibility(GONE);
        return keyboard;
    }

    private DesktopKeyboard(Context context, DesktopView desktop) {
        super(context);
        this.desktop = desktop;
        preferences = context.getSharedPreferences("desktop_input", Context.MODE_PRIVATE);
        setGravity(Gravity.CENTER_VERTICAL);
        keys = new LinearLayout(context);
        addView(keys);
        addKey(R.string.vm_key_escape, () -> desktop.pressExtraKey(KeyEvent.KEYCODE_ESCAPE, 0xff1b));
        addKey(R.string.vm_key_tab, () -> desktop.pressExtraKey(KeyEvent.KEYCODE_TAB, RfbMessages.TAB));
        ctrl = addKey(R.string.vm_key_ctrl, () -> desktop.toggleExtraModifier(KeyEvent.KEYCODE_CTRL_LEFT, 0xffe3));
        alt = addKey(R.string.vm_key_alt, () -> desktop.toggleExtraModifier(KeyEvent.KEYCODE_ALT_LEFT, 0xffe9));
        desktop.onExtraModifiersChanged(() -> {
            ctrl.setSelected(desktop.isExtraModifierActive(KeyEvent.KEYCODE_CTRL_LEFT));
            alt.setSelected(desktop.isExtraModifierActive(KeyEvent.KEYCODE_ALT_LEFT));
        });

        ImageButton toggle = new ImageButton(context);
        toggle.setImageResource(R.drawable.ic_vm_keyboard);
        toggle.setImageTintList(ColorStateList.valueOf(getContext().getColor(R.color.vm_panel_text)));
        toggle.setBackgroundTintList(keyColors());
        toggle.setOnClickListener(view -> toggleKeyboard());
        addView(toggle, new LayoutParams(dp(48), dp(48)));
        setKeyboardLabel(toggle, false);
        setOnApplyWindowInsetsListener((view, insets) -> {
            setKeyboardLabel(toggle, insets.isVisible(WindowInsets.Type.ime()));
            return insets;
        });
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        preferences.registerOnSharedPreferenceChangeListener(preferenceListener);
        applyPreferences();
    }

    @Override
    protected void onDetachedFromWindow() {
        preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener);
        super.onDetachedFromWindow();
    }

    int touchAction() {
        return preferences.getBoolean(DIRECT_TOUCH, false) ? R.string.vm_use_touchpad : R.string.vm_use_direct_touch;
    }

    void toggleTouchMode() {
        togglePreference(DIRECT_TOUCH);
    }

    int extraKeysAction() {
        return preferences.getBoolean(EXTRA_KEYS, false) ? R.string.vm_hide_extra_keys : R.string.vm_show_extra_keys;
    }

    void toggleExtraKeys() {
        togglePreference(EXTRA_KEYS);
    }

    private void togglePreference(String key) {
        preferences.edit().putBoolean(key, !preferences.getBoolean(key, false)).apply();
    }

    private void applyPreferences() {
        desktop.setDirectTouch(preferences.getBoolean(DIRECT_TOUCH, false));
        boolean showKeys = preferences.getBoolean(EXTRA_KEYS, false);
        keys.setVisibility(showKeys ? VISIBLE : GONE);
        if (!showKeys) desktop.clearExtraModifiers();
    }

    int keyboardAction() {
        WindowInsets insets = getRootWindowInsets();
        return insets != null && insets.isVisible(WindowInsets.Type.ime())
                ? R.string.vm_hide_keyboard : R.string.vm_show_keyboard;
    }

    void toggleKeyboard() {
        WindowInsetsController controller = desktop.getWindowInsetsController();
        if (controller == null) return;
        if (keyboardAction() == R.string.vm_hide_keyboard) {
            controller.hide(WindowInsets.Type.ime());
            desktop.clearExtraModifiers();
        } else if (desktop.requestFocus()) {
            controller.show(WindowInsets.Type.ime());
        }
    }

    private void setKeyboardLabel(View toggle, boolean visible) {
        CharSequence label = getContext().getText(visible ? R.string.vm_hide_keyboard : R.string.vm_show_keyboard);
        toggle.setContentDescription(label);
        toggle.setTooltipText(label);
    }

    private Button addKey(int label, Runnable press) {
        Button key = new Button(getContext());
        key.setAllCaps(false);
        key.setText(label);
        key.setTextColor(getContext().getColor(R.color.vm_panel_text));
        key.setMinWidth(0);
        key.setPadding(0, 0, 0, 0);
        key.setBackgroundTintList(keyColors());
        key.setOnClickListener(view -> {
            if (desktop.requestFocus()) press.run();
        });
        keys.addView(key, new LayoutParams(dp(42), dp(48)));
        return key;
    }

    private static ColorStateList keyColors() {
        return new ColorStateList(new int[][]{{android.R.attr.state_selected}, {}},
                new int[]{0xff7e4229, 0xe0221f28});
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
