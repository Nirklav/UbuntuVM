package dev.ubuntuvm.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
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
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import com.google.android.material.card.MaterialCardView;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.progressindicator.CircularProgressIndicator;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class VmPanel extends Dialog {
    private final Executor main;
    private final LinearLayout root;
    private final LinearLayout controls;
    private final LinearLayout entries;
    private final LinearLayout footer;
    private LinearLayout subpage;
    private boolean subpageOnly;
    private Runnable selectedAction;

    private record CatalogActions(Consumer<GuestApps.Application> select, Consumer<GuestApps.Application> pin) {}

    static final class QuickTile {
        final int activeIcon;
        final int inactiveIcon;
        final int activeLabel;
        final int inactiveLabel;
        final BooleanSupplier isActive;
        final boolean dismissOnClick;
        final Runnable onClick;

        QuickTile(int activeIcon, int inactiveIcon, int activeLabel, int inactiveLabel,
                  BooleanSupplier isActive, boolean dismissOnClick, Runnable onClick) {
            this.activeIcon = activeIcon;
            this.inactiveIcon = inactiveIcon;
            this.activeLabel = activeLabel;
            this.inactiveLabel = inactiveLabel;
            this.isActive = isActive;
            this.dismissOnClick = dismissOnClick;
            this.onClick = onClick;
        }
    }

    final class Section {
        private final LinearLayout list;
        private int count;

        private Section(LinearLayout list) {
            this.list = list;
        }

        Section addRow(int iconRes, int titleRes, CharSequence subtitle, boolean showChevron, Runnable action) {
            return addRow(iconRes, getContext().getText(titleRes), subtitle, showChevron, false, true, action);
        }

        Section addSubpageRow(int iconRes, int titleRes, CharSequence subtitle, Runnable openSubpage) {
            return addRow(iconRes, getContext().getText(titleRes), subtitle, true, false, false, openSubpage);
        }

        Section addDangerRow(int iconRes, int titleRes, CharSequence subtitle, Runnable action) {
            return addRow(iconRes, getContext().getText(titleRes), subtitle, false, true, true, action);
        }

        private Section addRow(int iconRes, CharSequence title, CharSequence subtitle,
                               boolean showChevron, boolean danger, boolean dismissOnClick, Runnable action) {
            if (count > 0) list.addView(VmUi.divider(getContext(), iconRes != 0 ? 52 : 16));
            count++;

            LinearLayout row = new LinearLayout(getContext());
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(52));
            row.setPadding(dp(14), dp(10), dp(14), dp(10));
            row.setFocusable(true);
            row.setClickable(action != null);
            if (action != null) {
                row.setBackground(new RippleDrawable(
                        ColorStateList.valueOf(danger ? 0x30FFB4AB : 0x26FFFFFF), null,
                        new ColorDrawable(Color.WHITE)));
                row.setOnClickListener(view -> {
                    if (dismissOnClick) choose(action);
                    else action.run();
                });
            }

            if (iconRes != 0) {
                ImageView icon = new ImageView(getContext());
                icon.setImageResource(iconRes);
                icon.setImageTintList(ColorStateList.valueOf(
                        color(danger ? R.color.vm_danger : R.color.vm_panel_secondary)));
                LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(22), dp(22));
                iconParams.setMarginEnd(dp(14));
                row.addView(icon, iconParams);
            }

            LinearLayout textColumn = new LinearLayout(getContext());
            textColumn.setOrientation(LinearLayout.VERTICAL);
            TextView titleView = new TextView(getContext());
            titleView.setText(title);
            titleView.setTextSize(15);
            titleView.setTextColor(color(danger ? R.color.vm_danger : R.color.vm_panel_text));
            textColumn.addView(titleView);
            if (subtitle != null && subtitle.length() > 0) {
                TextView subView = new TextView(getContext());
                subView.setText(subtitle);
                subView.setTextSize(12);
                subView.setTextColor(color(R.color.vm_panel_secondary));
                textColumn.addView(subView);
            }
            row.addView(textColumn, new LinearLayout.LayoutParams(0, -2, 1));

            if (showChevron) {
                ImageView chevron = new ImageView(getContext());
                chevron.setImageResource(R.drawable.ic_vm_chevron_right);
                chevron.setImageTintList(ColorStateList.valueOf(color(R.color.vm_panel_secondary)));
                row.addView(chevron, new LinearLayout.LayoutParams(dp(20), dp(20)));
            }

            list.addView(row, new LinearLayout.LayoutParams(-1, -2));
            return this;
        }

        Section addSwitch(int iconRes, int titleRes, CharSequence subtitle,
                          boolean initialChecked, Consumer<Boolean> onToggle) {
            if (count > 0) list.addView(VmUi.divider(getContext(), iconRes != 0 ? 52 : 16));
            count++;

            LinearLayout row = new LinearLayout(getContext());
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(52));
            row.setPadding(dp(14), dp(8), dp(12), dp(8));
            row.setFocusable(true);
            row.setClickable(true);
            row.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(0x26FFFFFF), null, new ColorDrawable(Color.WHITE)));

            if (iconRes != 0) {
                ImageView icon = new ImageView(getContext());
                icon.setImageResource(iconRes);
                icon.setImageTintList(ColorStateList.valueOf(color(R.color.vm_panel_secondary)));
                LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(22), dp(22));
                iconParams.setMarginEnd(dp(14));
                row.addView(icon, iconParams);
            }

            LinearLayout textColumn = new LinearLayout(getContext());
            textColumn.setOrientation(LinearLayout.VERTICAL);
            TextView titleView = new TextView(getContext());
            titleView.setText(titleRes);
            titleView.setTextSize(15);
            titleView.setTextColor(color(R.color.vm_panel_text));
            textColumn.addView(titleView);
            if (subtitle != null && subtitle.length() > 0) {
                TextView subView = new TextView(getContext());
                subView.setText(subtitle);
                subView.setTextSize(12);
                subView.setTextColor(color(R.color.vm_panel_secondary));
                textColumn.addView(subView);
            }
            row.addView(textColumn, new LinearLayout.LayoutParams(0, -2, 1));

            MaterialSwitch toggle = new MaterialSwitch(getContext());
            toggle.setChecked(initialChecked);
            toggle.setFocusable(false);
            toggle.setOnCheckedChangeListener((button, checked) -> onToggle.accept(checked));
            row.addView(toggle, new LinearLayout.LayoutParams(-2, -2));
            row.setOnClickListener(view -> toggle.toggle());

            list.addView(row, new LinearLayout.LayoutParams(-1, -2));
            return this;
        }
    }

    VmPanel(Activity activity) {
        super(activity, R.style.Theme_UbuntuVM_PanelDialog);
        main = activity.getMainExecutor();
        root = new LinearLayout(getContext());
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(panelBackground());

        controls = new LinearLayout(getContext());
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.addView(header(R.string.vm_controls, false, null));

        entries = new LinearLayout(getContext());
        entries.setOrientation(LinearLayout.VERTICAL);
        entries.setPadding(dp(16), dp(4), dp(16), dp(16));
        ScrollView scroll = new ScrollView(getContext());
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.addView(entries);
        controls.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        footer = new LinearLayout(getContext());
        footer.setOrientation(LinearLayout.VERTICAL);
        footer.setVisibility(View.GONE);
        controls.addView(footer, new LinearLayout.LayoutParams(-1, -2));

        root.addView(controls, new LinearLayout.LayoutParams(-1, -1));

        Window window = getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND
                | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        window.setDimAmount(0.5f);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED);
        setCanceledOnTouchOutside(true);
        setContentView(root);
        updateWidth(activity);
    }

    private GradientDrawable panelBackground() {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color(R.color.vm_panel_background));
        float r = dp(24);
        bg.setCornerRadii(new float[]{r, r, 0, 0, 0, 0, r, r});
        return bg;
    }

    void updateWidth(Activity activity) {
        int width = activity.getWindowManager().getCurrentWindowMetrics().getBounds().width();
        int panelWidth = Math.min(dp(380), Math.max(1, width - dp(16)));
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
        if (subpage == null || subpageOnly) {
            dismiss();
            return;
        }
        WindowInsetsController insets = getWindow().getInsetsController();
        if (insets != null) insets.hide(WindowInsets.Type.ime());
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        root.removeView(subpage);
        subpage = null;
        controls.setVisibility(View.VISIBLE);
    }

    void addQuickToggles(List<QuickTile> tiles) {
        if (tiles.isEmpty()) return;
        LinearLayout grid = new LinearLayout(getContext());
        grid.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams gridParams = new LinearLayout.LayoutParams(-1, -2);
        gridParams.bottomMargin = dp(12);

        for (int i = 0; i < tiles.size(); i += 2) {
            LinearLayout row = new LinearLayout(getContext());
            row.setOrientation(LinearLayout.HORIZONTAL);
            if (i > 0) {
                LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(-1, -2);
                rowParams.topMargin = dp(8);
                grid.addView(row, rowParams);
            } else {
                grid.addView(row, new LinearLayout.LayoutParams(-1, -2));
            }

            View first = createQuickTileView(tiles.get(i));
            LinearLayout.LayoutParams firstParams = new LinearLayout.LayoutParams(0, -2, 1);
            if (i + 1 < tiles.size()) firstParams.setMarginEnd(dp(8));
            row.addView(first, firstParams);

            if (i + 1 < tiles.size()) {
                View second = createQuickTileView(tiles.get(i + 1));
                row.addView(second, new LinearLayout.LayoutParams(0, -2, 1));
            }
        }
        entries.addView(grid, gridParams);
    }

    private View createQuickTileView(QuickTile tile) {
        LinearLayout tileView = new LinearLayout(getContext());
        tileView.setOrientation(LinearLayout.HORIZONTAL);
        tileView.setGravity(Gravity.CENTER_VERTICAL);
        tileView.setPadding(dp(12), dp(12), dp(12), dp(12));
        tileView.setMinimumHeight(dp(50));
        tileView.setFocusable(true);
        tileView.setClickable(true);

        ImageView icon = new ImageView(getContext());
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(20), dp(20));
        iconParams.setMarginEnd(dp(10));
        tileView.addView(icon, iconParams);

        TextView label = new TextView(getContext());
        label.setTextSize(13);
        label.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        label.setMaxLines(1);
        tileView.addView(label, new LinearLayout.LayoutParams(0, -2, 1));

        Runnable refresh = () -> {
            boolean active = tile.isActive.getAsBoolean();
            icon.setImageResource(active ? tile.activeIcon : tile.inactiveIcon);
            label.setText(active ? tile.activeLabel : tile.inactiveLabel);
            int bgColor = active ? R.color.vm_accent_container : R.color.vm_panel_surface;
            int fgColor = active ? R.color.vm_accent : R.color.vm_panel_text;
            int strokeColor = active ? color(R.color.vm_accent) : 0x33FFFFFF;
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(14));
            bg.setColor(color(bgColor));
            bg.setStroke(dp(1), strokeColor);
            tileView.setBackground(new RippleDrawable(ColorStateList.valueOf(0x30FFB08A), bg, null));
            icon.setImageTintList(ColorStateList.valueOf(color(fgColor)));
            label.setTextColor(color(fgColor));
        };
        refresh.run();

        tileView.setOnClickListener(view -> {
            if (tile.dismissOnClick) {
                choose(tile.onClick);
            } else {
                tile.onClick.run();
                refresh.run();
            }
        });
        return tileView;
    }

    void addCatalog(Runnable open) {
        LinearLayout action = new LinearLayout(getContext());
        action.setOrientation(LinearLayout.HORIZONTAL);
        action.setGravity(Gravity.CENTER_VERTICAL);
        action.setPadding(dp(16), dp(14), dp(14), dp(14));

        ImageView icon = new ImageView(getContext());
        icon.setImageResource(R.drawable.ic_vm_apps);
        icon.setImageTintList(ColorStateList.valueOf(color(R.color.vm_accent_ink)));
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(24), dp(24));
        iconParams.setMarginEnd(dp(14));
        action.addView(icon, iconParams);

        LinearLayout textColumn = new LinearLayout(getContext());
        textColumn.setOrientation(LinearLayout.VERTICAL);
        TextView title = label(R.string.vm_guest_apps, 16, R.color.vm_accent_ink);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        textColumn.addView(title);
        textColumn.addView(label(R.string.vm_guest_apps_description, 13, R.color.vm_accent_ink));
        action.addView(textColumn, new LinearLayout.LayoutParams(0, -2, 1));

        ImageView chevron = new ImageView(getContext());
        chevron.setImageResource(R.drawable.ic_vm_chevron_right);
        chevron.setImageTintList(ColorStateList.valueOf(color(R.color.vm_accent_ink)));
        action.addView(chevron, new LinearLayout.LayoutParams(dp(20), dp(20)));

        action.setScreenReaderFocusable(true);
        action.setBackground(VmUi.roundedRipple(getContext(), R.color.vm_accent, 16, 0x302F1712));
        action.setFocusable(true);
        action.setOnClickListener(view -> open.run());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(10);
        entries.addView(action, params);
    }

    Section addSection(int titleRes) {
        if (titleRes != 0) {
            TextView heading = VmUi.sectionLabel(getContext(), titleRes);
            heading.setPadding(dp(4), dp(10), dp(4), dp(6));
            entries.addView(heading, new LinearLayout.LayoutParams(-1, -2));
        }
        MaterialCardView card = VmUi.surfaceCard(getContext());
        LinearLayout list = new LinearLayout(getContext());
        list.setOrientation(LinearLayout.VERTICAL);
        card.addView(list, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(-1, -2);
        cardParams.bottomMargin = dp(6);
        entries.addView(card, cardParams);
        return new Section(list);
    }

    void setPowerBar(Runnable reboot, Runnable shutdown, Runnable forceStop) {
        footer.removeAllViews();
        footer.setVisibility(View.VISIBLE);
        footer.addView(VmUi.divider(getContext(), 0));

        LinearLayout bar = new LinearLayout(getContext());
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(dp(16), dp(12), dp(16), dp(16));

        bar.addView(powerButton(R.drawable.ic_vm_reboot, R.string.vm_reboot, false, reboot),
                powerButtonParams(true));
        bar.addView(powerButton(R.drawable.ic_vm_power, R.string.vm_shutdown, false, shutdown),
                powerButtonParams(true));
        bar.addView(powerButton(R.drawable.ic_vm_force_stop, R.string.vm_force_stop, true, forceStop),
                powerButtonParams(false));

        footer.addView(bar, new LinearLayout.LayoutParams(-1, -2));
    }

    private LinearLayout.LayoutParams powerButtonParams(boolean marginEnd) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
        if (marginEnd) params.setMarginEnd(dp(8));
        return params;
    }

    private View powerButton(int iconRes, int labelRes, boolean danger, Runnable action) {
        LinearLayout button = new LinearLayout(getContext());
        button.setOrientation(LinearLayout.VERTICAL);
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(6), dp(10), dp(6), dp(10));
        button.setFocusable(true);
        button.setClickable(true);
        button.setBackground(VmUi.roundedRipple(getContext(),
                danger ? R.color.vm_danger_container : R.color.vm_panel_surface,
                14, danger ? 0x35FFB4AB : 0x26FFFFFF));

        ImageView icon = new ImageView(getContext());
        icon.setImageResource(iconRes);
        icon.setImageTintList(ColorStateList.valueOf(
                color(danger ? R.color.vm_danger : R.color.vm_panel_text)));
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(20), dp(20));
        iconParams.bottomMargin = dp(4);
        button.addView(icon, iconParams);

        TextView text = new TextView(getContext());
        text.setText(labelRes);
        text.setTextSize(12);
        text.setMaxLines(1);
        text.setGravity(Gravity.CENTER);
        text.setTextColor(color(danger ? R.color.vm_danger : R.color.vm_panel_text));
        button.addView(text, new LinearLayout.LayoutParams(-1, -2));

        button.setOnClickListener(view -> choose(action));
        return button;
    }

    Runnable selectedAction() {
        return selectedAction;
    }

    private void choose(Runnable action) {
        selectedAction = action;
        dismiss();
    }

    void showStartupLogPage(String logText) {
        ImageButton copy = new ImageButton(getContext());
        copy.setImageResource(R.drawable.ic_vm_copy);
        copy.setImageTintList(ColorStateList.valueOf(color(R.color.vm_accent)));
        copy.setContentDescription(getContext().getText(R.string.vm_log_copy));
        copy.setTooltipText(getContext().getText(R.string.vm_log_copy));
        copy.setBackground(VmUi.roundedRipple(getContext(), R.color.vm_panel_background, 24, 0x30FFFFFF));
        copy.setOnClickListener(view -> {
            ClipboardManager clipboard = getContext().getSystemService(ClipboardManager.class);
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText(
                        getContext().getText(R.string.vm_startup_log), logText));
                Toast.makeText(getContext(), R.string.vm_log_copied, Toast.LENGTH_SHORT).show();
            }
        });

        ScrollView scroll = new ScrollView(getContext());
        MaterialCardView card = VmUi.surfaceCard(getContext());
        TextView text = new TextView(getContext());
        text.setText(logText);
        text.setTextIsSelectable(true);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextSize(12);
        text.setTextColor(color(R.color.vm_panel_text));
        text.setPadding(dp(14), dp(14), dp(14), dp(14));
        card.addView(text, new LinearLayout.LayoutParams(-1, -2));
        scroll.addView(card, new ViewGroup.LayoutParams(-1, -2));

        openSubpage(R.string.vm_startup_log, false, copy, scroll);
    }

    void showCatalog(GuestApps apps, Consumer<GuestApps.Application> selectApp,
                     Consumer<GuestApps.Application> pinApp) {
        boolean catalogOnly = pinApp == null;
        LinearLayout content = new LinearLayout(getContext());
        content.setOrientation(LinearLayout.VERTICAL);
        LinearLayout page = openSubpage(
                catalogOnly ? R.string.vm_guest_app_shortcut_picker : R.string.vm_guest_apps,
                catalogOnly, null, content);
        loadApps(page, content, apps, new CatalogActions(selectApp, pinApp));
    }

    private LinearLayout openSubpage(int titleRes, boolean only, View trailingAction, View body) {
        subpageOnly = only;
        controls.setVisibility(View.GONE);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        if (subpage != null) root.removeView(subpage);
        subpage = new LinearLayout(getContext());
        subpage.setOrientation(LinearLayout.VERTICAL);
        subpage.setFocusableInTouchMode(true);
        subpage.addView(header(titleRes, !only, trailingAction));

        LinearLayout wrapper = new LinearLayout(getContext());
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(dp(16), dp(4), dp(16), dp(16));
        wrapper.addView(body, new LinearLayout.LayoutParams(-1, -1));
        subpage.addView(wrapper, new LinearLayout.LayoutParams(-1, 0, 1));

        root.addView(subpage, new LinearLayout.LayoutParams(-1, -1));
        subpage.requestFocus();
        return subpage;
    }

    private void loadApps(View page, LinearLayout content, GuestApps apps, CatalogActions actions) {
        content.removeAllViews();
        if (apps == null) {
            showLoadError(page, content, null, actions);
            return;
        }
        LinearLayout loading = new LinearLayout(getContext());
        loading.setOrientation(LinearLayout.HORIZONTAL);
        loading.setGravity(Gravity.CENTER_VERTICAL);
        loading.setPadding(dp(8), dp(12), dp(8), dp(12));
        CircularProgressIndicator spinner = new CircularProgressIndicator(getContext());
        spinner.setIndeterminate(true);
        spinner.setIndicatorSize(dp(24));
        spinner.setTrackThickness(dp(3));
        spinner.setIndicatorColor(color(R.color.vm_accent));
        LinearLayout.LayoutParams progress = new LinearLayout.LayoutParams(-2, -2);
        progress.setMarginEnd(dp(12));
        loading.addView(spinner, progress);
        loading.addView(label(R.string.vm_guest_apps_loading, 14, R.color.vm_panel_secondary));
        content.addView(loading, new LinearLayout.LayoutParams(-1, -2));

        new Thread(() -> {
            try {
                GuestApps.Catalog installed = apps.list();
                main.execute(() -> {
                    if (!isShowing() || subpage != page) return;
                    content.removeAllViews();
                    if (installed.applications().isEmpty()) addMessage(content, R.string.vm_guest_apps_empty);
                    else showAppList(content, installed, actions);
                });
            } catch (IOException error) {
                Log.w("UbuntuVM", "Cannot list Ubuntu apps.", error);
                main.execute(() -> {
                    if (isShowing() && subpage == page) showLoadError(page, content, apps, actions);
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
        retry.setTextColor(color(R.color.vm_accent));
        retry.setOnClickListener(view -> loadApps(page, content, apps, actions));
        content.addView(retry);
    }

    private void showAppList(LinearLayout content, GuestApps.Catalog installed, CatalogActions actions) {
        TextInputLayout searchBox = new TextInputLayout(getContext());
        searchBox.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        searchBox.setBoxCornerRadii(dp(14), dp(14), dp(14), dp(14));
        searchBox.setBoxBackgroundColor(color(R.color.vm_panel_surface));
        searchBox.setHintEnabled(false);
        searchBox.setEndIconMode(TextInputLayout.END_ICON_CLEAR_TEXT);

        TextInputEditText search = new TextInputEditText(searchBox.getContext());
        search.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setSingleLine();
        search.setTextSize(15);
        search.setTextColor(color(R.color.vm_panel_text));
        search.setHintTextColor(color(R.color.vm_panel_secondary));
        search.setHint(R.string.vm_guest_apps_search);
        search.setImeOptions(EditorInfo.IME_ACTION_DONE);
        search.setPadding(dp(14), dp(12), dp(14), dp(12));
        searchBox.addView(search, new LinearLayout.LayoutParams(-1, -2));
        content.addView(searchBox, new LinearLayout.LayoutParams(-1, -2));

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
        pin.setImageResource(R.drawable.ic_vm_pin);
        pin.setImageTintList(ColorStateList.valueOf(color(R.color.vm_accent)));
        pin.setBackground(VmUi.roundedRipple(getContext(), R.color.vm_panel_background, 24, 0x30FFFFFF));
        pin.setTooltipText(getContext().getText(R.string.vm_guest_app_shortcut_add));
        row.addView(pin, new LinearLayout.LayoutParams(dp(44), dp(44)));
        return row;
    }

    private LinearLayout header(int title, boolean back, View trailingAction) {
        LinearLayout row = new LinearLayout(getContext());
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPaddingRelative(dp(10), dp(12), dp(10), dp(8));
        ImageButton button = new ImageButton(getContext());
        button.setImageResource(back ? R.drawable.ic_vm_back : R.drawable.ic_vm_close);
        button.setImageTintList(ColorStateList.valueOf(color(R.color.vm_panel_text)));
        button.setContentDescription(getContext().getText(back ? R.string.vm_controls_back : R.string.vm_controls_close));
        button.setBackground(VmUi.roundedRipple(getContext(), R.color.vm_panel_background, 24, 0x30FFFFFF));
        button.setOnClickListener(view -> goBack());
        if (back) row.addView(button, new LinearLayout.LayoutParams(dp(44), dp(44)));
        TextView heading = label(title, 20, R.color.vm_panel_text);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        heading.setAccessibilityHeading(true);
        heading.setPaddingRelative(dp(10), 0, dp(4), 0);
        row.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        if (trailingAction != null) {
            row.addView(trailingAction, new LinearLayout.LayoutParams(dp(44), dp(44)));
        }
        if (!back) row.addView(button, new LinearLayout.LayoutParams(dp(44), dp(44)));
        return row;
    }

    private TextView actionRow() {
        TextView row = new TextView(getContext());
        row.setTextSize(15);
        row.setTextColor(color(R.color.vm_panel_text));
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinHeight(dp(48));
        row.setPadding(dp(12), dp(8), dp(12), dp(8));
        row.setFocusable(true);
        row.setBackground(VmUi.roundedRipple(getContext(), R.color.vm_panel_background, 12, 0x30FFFFFF));
        return row;
    }

    private TextView addMessage(LinearLayout content, int title) {
        TextView message = label(title, 14, R.color.vm_panel_secondary);
        message.setPadding(dp(12), dp(10), dp(12), dp(10));
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(message, new LinearLayout.LayoutParams(-1, -2));
        return message;
    }

    private TextView label(int text, int size, int colorRes) {
        TextView label = new TextView(getContext());
        label.setText(text);
        label.setTextSize(size);
        label.setTextColor(color(colorRes));
        return label;
    }

    private int color(int resource) {
        return getContext().getColor(resource);
    }

    private int dp(int value) {
        return VmUi.dp(getContext(), value);
    }
}
