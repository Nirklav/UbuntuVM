package dev.ubuntuvm.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

@SuppressLint("ViewConstructor") // Created in code with its target desktop.
final class DesktopKeyboard extends LinearLayout {
    private static final String DIRECT_TOUCH = "direct_touch";
    private static final String EXTRA_KEYS = "extra_keys";
    private final DesktopView desktop;
    private final SharedPreferences preferences;
    private final HorizontalScrollView keysScroll;
    private final LinearLayout keys;
    private final TextView ctrl;
    private final TextView alt;
    private final TextView shift;
    private final TextView meta;
    private final SharedPreferences.OnSharedPreferenceChangeListener preferenceListener =
            (settings, key) -> applyPreferences();

    static DesktopKeyboard addTo(FrameLayout layout, DesktopView desktop) {
        DesktopKeyboard keyboard = new DesktopKeyboard(layout.getContext(), desktop);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        params.setMarginEnd(keyboard.dp(12));
        params.setMarginStart(keyboard.dp(8));
        params.bottomMargin = keyboard.dp(8);
        layout.addView(keyboard, params);
        keyboard.setVisibility(GONE);
        return keyboard;
    }

    private DesktopKeyboard(Context context, DesktopView desktop) {
        super(context);
        this.desktop = desktop;
        preferences = context.getSharedPreferences("desktop_input", Context.MODE_PRIVATE);
        setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        keysScroll = new HorizontalScrollView(context);
        keysScroll.setHorizontalScrollBarEnabled(false);
        keys = new LinearLayout(context);
        keys.setGravity(Gravity.CENTER_VERTICAL);
        keysScroll.addView(keys);
        LayoutParams scrollParams = new LayoutParams(0, -2, 1);
        scrollParams.setMarginEnd(dp(8));
        addView(keysScroll, scrollParams);

        addKey(R.string.vm_key_escape, () -> desktop.pressExtraKey(KeyEvent.KEYCODE_ESCAPE, 0xff1b));
        addKey(R.string.vm_key_tab, () -> desktop.pressExtraKey(KeyEvent.KEYCODE_TAB, RfbMessages.TAB));
        ctrl = addKey(R.string.vm_key_ctrl, () -> desktop.toggleExtraModifier(KeyEvent.KEYCODE_CTRL_LEFT, 0xffe3));
        alt = addKey(R.string.vm_key_alt, () -> desktop.toggleExtraModifier(KeyEvent.KEYCODE_ALT_LEFT, 0xffe9));
        shift = addKey(R.string.vm_key_shift, () -> desktop.toggleExtraModifier(KeyEvent.KEYCODE_SHIFT_LEFT, 0xffe1));
        meta = addKey(R.string.vm_key_super, () -> desktop.toggleExtraModifier(KeyEvent.KEYCODE_META_LEFT, 0xffeb));

        addKey(R.string.vm_key_left, () -> desktop.pressExtraKey(KeyEvent.KEYCODE_DPAD_LEFT, 0xff51));
        addKey(R.string.vm_key_down, () -> desktop.pressExtraKey(KeyEvent.KEYCODE_DPAD_DOWN, 0xff54));
        addKey(R.string.vm_key_up, () -> desktop.pressExtraKey(KeyEvent.KEYCODE_DPAD_UP, 0xff52));
        addKey(R.string.vm_key_right, () -> desktop.pressExtraKey(KeyEvent.KEYCODE_DPAD_RIGHT, 0xff53));

        addKey(R.string.vm_key_home, () -> desktop.pressExtraKey(KeyEvent.KEYCODE_MOVE_HOME, 0xff50));
        addKey(R.string.vm_key_end, () -> desktop.pressExtraKey(KeyEvent.KEYCODE_MOVE_END, 0xff57));
        addKey(R.string.vm_key_pgup, () -> desktop.pressExtraKey(KeyEvent.KEYCODE_PAGE_UP, 0xff55));
        addKey(R.string.vm_key_pgdn, () -> desktop.pressExtraKey(KeyEvent.KEYCODE_PAGE_DOWN, 0xff56));
        addKey(R.string.vm_key_del, () -> desktop.pressExtraKey(KeyEvent.KEYCODE_FORWARD_DEL, RfbMessages.DELETE));

        for (int n = 1; n <= 12; n++) {
            int keycode = KeyEvent.KEYCODE_F1 + (n - 1);
            int keysym = 0xffbe + (n - 1);
            addKeyText("F" + n, () -> desktop.pressExtraKey(keycode, keysym));
        }

        desktop.onExtraModifiersChanged(() -> {
            ctrl.setSelected(desktop.isExtraModifierActive(KeyEvent.KEYCODE_CTRL_LEFT));
            alt.setSelected(desktop.isExtraModifierActive(KeyEvent.KEYCODE_ALT_LEFT));
            shift.setSelected(desktop.isExtraModifierActive(KeyEvent.KEYCODE_SHIFT_LEFT));
            meta.setSelected(desktop.isExtraModifierActive(KeyEvent.KEYCODE_META_LEFT));
        });

        ImageButton toggle = VmUi.floatingControlButton(context, R.drawable.ic_vm_keyboard, R.string.vm_show_keyboard);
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

    boolean isDirectTouch() {
        return preferences.getBoolean(DIRECT_TOUCH, false);
    }

    void toggleTouchMode() {
        togglePreference(DIRECT_TOUCH);
    }

    boolean isExtraKeysVisible() {
        return preferences.getBoolean(EXTRA_KEYS, false);
    }

    void setExtraKeysVisible(boolean visible) {
        preferences.edit().putBoolean(EXTRA_KEYS, visible).apply();
    }

    private void togglePreference(String key) {
        preferences.edit().putBoolean(key, !preferences.getBoolean(key, false)).apply();
    }

    private void applyPreferences() {
        desktop.setDirectTouch(preferences.getBoolean(DIRECT_TOUCH, false));
        boolean showKeys = preferences.getBoolean(EXTRA_KEYS, false);
        keysScroll.setVisibility(showKeys ? VISIBLE : GONE);
        if (!showKeys) desktop.clearExtraModifiers();
    }

    boolean isKeyboardVisible() {
        WindowInsets insets = getRootWindowInsets();
        return insets != null && insets.isVisible(WindowInsets.Type.ime());
    }

    void toggleKeyboard() {
        WindowInsetsController controller = desktop.getWindowInsetsController();
        if (controller == null) return;
        if (isKeyboardVisible()) {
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

    private TextView addKey(int label, Runnable press) {
        return addKeyText(getContext().getText(label), press);
    }

    private TextView addKeyText(CharSequence label, Runnable press) {
        TextView key = new TextView(getContext());
        key.setSingleLine(true);
        key.setText(label);
        key.setTextSize(13);
        key.setGravity(Gravity.CENTER);
        key.setTextColor(new ColorStateList(
                new int[][]{{android.R.attr.state_selected}, {}},
                new int[]{getContext().getColor(R.color.vm_accent), getContext().getColor(R.color.vm_panel_text)}));
        key.setMinWidth(dp(42));
        key.setPadding(dp(11), 0, dp(11), 0);
        key.setBackground(keyBackground());
        key.setClickable(true);
        key.setFocusable(true);
        key.setOnClickListener(view -> {
            if (desktop.requestFocus()) press.run();
        });
        LayoutParams params = new LayoutParams(LayoutParams.WRAP_CONTENT, dp(40));
        params.setMarginEnd(dp(6));
        keys.addView(key, params);
        return key;
    }

    private RippleDrawable keyBackground() {
        GradientDrawable normal = new GradientDrawable();
        normal.setCornerRadius(dp(10));
        normal.setColor(0xE02A222E);
        normal.setStroke(dp(1), 0x44FFFFFF);

        GradientDrawable selected = new GradientDrawable();
        selected.setCornerRadius(dp(10));
        selected.setColor(getContext().getColor(R.color.vm_accent_container));
        selected.setStroke(dp(1), getContext().getColor(R.color.vm_accent));

        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_selected}, selected);
        states.addState(new int[]{}, normal);
        return new RippleDrawable(ColorStateList.valueOf(0x40FFB08A), states, null);
    }

    private int dp(int value) {
        return VmUi.dp(getContext(), value);
    }
}
