package dev.ubuntuvm.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedDispatcher;

import java.io.IOException;
import java.util.ArrayList;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

final class VmPanel extends Dialog {
    private final Executor main;
    private final LinearLayout root;
    private final LinearLayout controls;
    private final LinearLayout entries;
    private LinearLayout catalog;
    private boolean catalogOnly;
    private Runnable selectedAction;

    private record CatalogActions(Consumer<GuestApps.Application> select, Consumer<GuestApps.Application> pin) {}

    VmPanel(Activity activity) {
        super(activity, android.R.style.Theme_Material_Dialog_NoActionBar);
        main = activity.getMainExecutor();
        root = column();
        controls = column();
        controls.addView(header(R.string.vm_controls, false));
        entries = column();
        entries.setPadding(dp(16), 0, dp(16), dp(16));
        ScrollView scroll = new ScrollView(getContext());
        scroll.addView(entries);
        controls.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        root.addView(controls, new LinearLayout.LayoutParams(-1, -1));

        Window window = getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND
                | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        window.setDimAmount(0.42f);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED);
        setCanceledOnTouchOutside(true);
        setContentView(root);
        updateWidth(activity);
    }

    void updateWidth(Activity activity) {
        int width = activity.getWindowManager().getCurrentWindowMetrics().getBounds().width();
        int panelWidth = Math.min(dp(400), Math.max(1, width - dp(16)));
        getWindow().setLayout(panelWidth, WindowManager.LayoutParams.MATCH_PARENT);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::goBack);
        }
    }

    @Override
    @SuppressLint("GestureBackNavigation") // Android 13+ uses the dispatcher registered above.
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        goBack();
    }

    private void goBack() {
        if (catalog == null || catalogOnly) {
            dismiss();
            return;
        }
        WindowInsetsController insets = getWindow().getInsetsController();
        if (insets != null) insets.hide(WindowInsets.Type.ime());
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        root.removeView(catalog);
        catalog = null;
        controls.setVisibility(View.VISIBLE);
    }

    void addCatalog(Runnable open) {
        LinearLayout action = column();
        action.setPadding(dp(16), dp(13), dp(16), dp(13));
        TextView title = label(R.string.vm_guest_apps, 18, R.color.vm_accent_ink);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        action.addView(title);
        action.addView(label(R.string.vm_guest_apps_description, 14, R.color.vm_accent_ink));
        action.setScreenReaderFocusable(true);
        action.setBackground(ripple(R.color.vm_accent, 16, 0x302F1712));
        action.setFocusable(true);
        action.setOnClickListener(view -> open.run());
        entries.addView(action, new LinearLayout.LayoutParams(-1, -2));
    }

    void addSection(int title) {
        TextView heading = label(title, 14, R.color.vm_panel_secondary);
        heading.setPadding(dp(12), dp(18), dp(12), dp(4));
        heading.setAccessibilityHeading(true);
        entries.addView(heading);
    }

    void addAction(int title, Runnable action) {
        TextView row = actionRow();
        row.setText(title);
        row.setOnClickListener(view -> choose(action));
        entries.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }

    void addInfo(CharSequence message) {
        TextView text = new TextView(getContext());
        text.setTextSize(14);
        text.setTextColor(getContext().getColor(R.color.vm_panel_secondary));
        text.setText(message);
        text.setPadding(dp(12), dp(4), dp(12), dp(4));
        entries.addView(text, new LinearLayout.LayoutParams(-1, -2));
    }

    Runnable selectedAction() {
        return selectedAction;
    }

    private void choose(Runnable action) {
        selectedAction = action;
        dismiss();
    }

    void showCatalog(GuestApps apps, Consumer<GuestApps.Application> selectApp,
                     Consumer<GuestApps.Application> pinApp) {
        catalogOnly = pinApp == null;
        controls.setVisibility(View.GONE);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        catalog = column();
        catalog.setFocusableInTouchMode(true);
        catalog.addView(header(catalogOnly ? R.string.vm_guest_app_shortcut_picker : R.string.vm_guest_apps,
                !catalogOnly));
        LinearLayout content = column();
        content.setPadding(dp(16), 0, dp(16), dp(16));
        catalog.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        root.addView(catalog, new LinearLayout.LayoutParams(-1, -1));
        catalog.requestFocus();
        loadApps(catalog, content, apps, new CatalogActions(selectApp, pinApp));
    }

    private void loadApps(View page, LinearLayout content, GuestApps apps, CatalogActions actions) {
        content.removeAllViews();
        if (apps == null) {
            showLoadError(page, content, null, actions);
            return;
        }
        ProgressBar spinner = new ProgressBar(getContext());
        spinner.setIndeterminateTintList(ColorStateList.valueOf(color(R.color.vm_accent)));
        LinearLayout.LayoutParams progress = new LinearLayout.LayoutParams(dp(24), dp(24));
        progress.setMargins(dp(12), dp(12), dp(12), dp(8));
        content.addView(spinner, progress);
        addMessage(content, R.string.vm_guest_apps_loading);
        new Thread(() -> {
            try {
                GuestApps.Catalog installed = apps.list();
                main.execute(() -> {
                    if (!isShowing() || catalog != page) return;
                    content.removeAllViews();
                    if (installed.applications().isEmpty()) addMessage(content, R.string.vm_guest_apps_empty);
                    else showAppList(content, installed, actions);
                });
            } catch (IOException error) {
                Log.w("UbuntuVM", "Cannot list Ubuntu apps.", error);
                main.execute(() -> {
                    if (isShowing() && catalog == page) showLoadError(page, content, apps, actions);
                });
            }
        }, "Ubuntu application list").start();
    }

    private void showLoadError(View page, LinearLayout content, GuestApps apps, CatalogActions actions) {
        content.removeAllViews();
        addMessage(content, R.string.vm_guest_apps_unavailable);
        if (apps == null) return;
        TextView retry = actionRow();
        retry.setText(R.string.vm_guest_apps_retry);
        retry.setOnClickListener(view -> loadApps(page, content, apps, actions));
        content.addView(retry);
    }

    private void showAppList(LinearLayout content, GuestApps.Catalog installed, CatalogActions actions) {
        EditText search = new EditText(getContext());
        search.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setSingleLine();
        search.setTextSize(16);
        search.setTextColor(color(R.color.vm_panel_text));
        search.setHintTextColor(color(R.color.vm_panel_secondary));
        search.setHint(R.string.vm_guest_apps_search);
        search.setImeOptions(EditorInfo.IME_ACTION_DONE);
        search.setMinHeight(dp(48));
        search.setPadding(dp(14), dp(8), dp(14), dp(8));
        search.setBackground(shape(R.color.vm_panel_surface, 12));
        content.addView(search, new LinearLayout.LayoutParams(-1, -2));

        ListView list = new ListView(getContext());
        list.setDivider(null);
        list.setItemsCanFocus(true);
        ArrayAdapter<GuestApps.Application> adapter = new ArrayAdapter<>(getContext(),
                android.R.layout.simple_list_item_1, new ArrayList<>(installed.applications())) {
            @Override
            public View getView(int position, View recycled, ViewGroup parent) {
                LinearLayout row = recycled == null ? appRow() : (LinearLayout) recycled;
                GuestApps.Application app = getItem(position);
                TextView name = (TextView) row.getChildAt(0);
                ImageButton pin = (ImageButton) row.getChildAt(1);
                name.setText(app.name());
                name.setOnClickListener(view -> choose(() -> actions.select().accept(app)));
                if (actions.pin() == null) {
                    pin.setVisibility(View.GONE);
                } else {
                    pin.setContentDescription(getContext().getString(R.string.vm_guest_app_shortcut_add_named, app.name()));
                    pin.setOnClickListener(view -> choose(() -> actions.pin().accept(app)));
                }
                return row;
            }
        };
        list.setAdapter(adapter);
        LinearLayout.LayoutParams listSize = new LinearLayout.LayoutParams(-1, 0, 1);
        listSize.topMargin = dp(8);
        content.addView(list, listSize);
        TextView noMatches = addMessage(content, R.string.vm_guest_apps_no_matches);
        list.setEmptyView(noMatches);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                adapter.setNotifyOnChange(false);
                adapter.clear();
                adapter.addAll(installed.filter(text.toString()));
                adapter.notifyDataSetChanged();
                list.setSelection(0);
            }
            @Override public void afterTextChanged(Editable text) {}
        });
    }

    private LinearLayout appRow() {
        LinearLayout row = new LinearLayout(getContext());
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = actionRow();
        row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));

        ImageButton pin = new ImageButton(getContext());
        pin.setImageResource(android.R.drawable.ic_input_add);
        pin.setImageTintList(ColorStateList.valueOf(color(R.color.vm_accent)));
        pin.setBackground(ripple(R.color.vm_panel_background, 24, 0x30FFFFFF));
        pin.setTooltipText(getContext().getText(R.string.vm_guest_app_shortcut_add));
        row.addView(pin, new LinearLayout.LayoutParams(dp(48), dp(48)));
        return row;
    }

    private LinearLayout header(int title, boolean back) {
        LinearLayout row = new LinearLayout(getContext());
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPaddingRelative(dp(8), dp(8), dp(8), dp(8));
        ImageButton button = new ImageButton(getContext());
        button.setImageResource(back ? R.drawable.ic_vm_back : R.drawable.ic_vm_close);
        button.setContentDescription(getContext().getText(back ? R.string.vm_controls_back : R.string.vm_controls_close));
        button.setBackground(ripple(R.color.vm_panel_background, 24, 0x30FFFFFF));
        button.setOnClickListener(view -> goBack());
        if (back) row.addView(button, new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView heading = label(title, 22, R.color.vm_panel_text);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        heading.setAccessibilityHeading(true);
        heading.setPaddingRelative(dp(12), 0, dp(4), 0);
        row.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        if (!back) row.addView(button, new LinearLayout.LayoutParams(dp(48), dp(48)));
        return row;
    }

    private TextView actionRow() {
        TextView row = new TextView(getContext());
        row.setTextSize(16);
        row.setTextColor(color(R.color.vm_panel_text));
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinHeight(dp(48));
        row.setPadding(dp(12), dp(8), dp(12), dp(8));
        row.setFocusable(true);
        row.setBackground(ripple(R.color.vm_panel_background, 10, 0x30FFFFFF));
        return row;
    }

    private TextView addMessage(LinearLayout content, int title) {
        TextView message = label(title, 15, R.color.vm_panel_secondary);
        message.setPadding(dp(12), dp(10), dp(12), dp(10));
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(message, new LinearLayout.LayoutParams(-1, -2));
        return message;
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(getContext());
        column.setOrientation(LinearLayout.VERTICAL);
        column.setBackgroundColor(color(R.color.vm_panel_background));
        return column;
    }

    private TextView label(int text, int size, int color) {
        TextView label = new TextView(getContext());
        label.setText(text);
        label.setTextSize(size);
        label.setTextColor(color(color));
        return label;
    }

    private RippleDrawable ripple(int color, int radius, int highlight) {
        return new RippleDrawable(ColorStateList.valueOf(highlight), shape(color, radius), null);
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(radius));
        shape.setColor(color(color));
        return shape;
    }

    private int color(int resource) {
        return getContext().getColor(resource);
    }

    private int dp(int value) {
        return Math.round(value * getContext().getResources().getDisplayMetrics().density);
    }
}
