package dev.ubuntuvm.app;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.CircularProgressIndicator;

import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Collectors;

final class DisplayProfiles {
    enum Screen {
        COVER(R.string.vm_display_cover),
        UNFOLDED(R.string.vm_display_unfolded),
        EXTERNAL(R.string.vm_display_external);

        final int label;

        Screen(int label) {
            this.label = label;
        }
    }

    private record Resolution(int width, int height) {
        Resolution(GuestApps.DisplayMode mode) {
            this(mode.width(), mode.height());
        }
    }

    private final SharedPreferences settings;

    DisplayProfiles(Context context) {
        settings = context.getSharedPreferences("display_profiles", Context.MODE_PRIVATE);
    }

    static Screen screen(Activity activity) {
        Display display = activity.getDisplay();
        if (display == null) return Screen.COVER;
        int uiMode = activity.getResources().getConfiguration().uiMode & Configuration.UI_MODE_TYPE_MASK;
        if (display.getDisplayId() != Display.DEFAULT_DISPLAY || uiMode == Configuration.UI_MODE_TYPE_DESK) {
            return Screen.EXTERNAL;
        }
        // Use the panel shape so rotating or resizing an Android window does not switch profiles.
        Display.Mode mode = display.getMode();
        int shorter = Math.min(mode.getPhysicalWidth(), mode.getPhysicalHeight());
        int longer = Math.max(mode.getPhysicalWidth(), mode.getPhysicalHeight());
        return longer * 2 < shorter * 3 ? Screen.UNFOLDED : Screen.COVER;
    }

    GuestApps.DisplayMode load(Screen screen) {
        String key = screen.name();
        if (!settings.contains(key + "_scale")) return null;
        return new GuestApps.DisplayMode(settings.getInt(key + "_width", 0),
                settings.getInt(key + "_height", 0), settings.getInt(key + "_scale", 0));
    }

    String summary(Context context, Screen screen) {
        GuestApps.DisplayMode saved = load(screen);
        if (saved == null) return context.getString(R.string.vm_display_reset);
        return context.getString(R.string.vm_display_resolution_value, saved.width(), saved.height())
                + " · " + context.getString(R.string.vm_display_scale_value, saved.scale());
    }

    void save(Screen screen, GuestApps.DisplayMode mode) {
        String key = screen.name();
        SharedPreferences.Editor edit = settings.edit();
        if (mode == null) {
            edit.remove(key + "_width").remove(key + "_height").remove(key + "_scale");
        } else {
            edit.putInt(key + "_width", mode.width()).putInt(key + "_height", mode.height())
                    .putInt(key + "_scale", mode.scale());
        }
        edit.apply();
    }

    static AlertDialog showLoading(Activity activity, Screen screen) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int pad = VmUi.dp(activity, 24);
        row.setPadding(pad, VmUi.dp(activity, 16), pad, VmUi.dp(activity, 8));

        CircularProgressIndicator spinner = new CircularProgressIndicator(activity);
        spinner.setIndeterminate(true);
        spinner.setIndicatorSize(VmUi.dp(activity, 24));
        spinner.setTrackThickness(VmUi.dp(activity, 3));
        spinner.setIndicatorColor(activity.getColor(R.color.vm_accent));
        LinearLayout.LayoutParams spinnerParams = new LinearLayout.LayoutParams(-2, -2);
        spinnerParams.setMarginEnd(VmUi.dp(activity, 14));
        row.addView(spinner, spinnerParams);

        TextView text = new TextView(activity);
        text.setText(R.string.vm_display_loading);
        text.setTextSize(14);
        text.setTextColor(activity.getColor(R.color.vm_panel_secondary));
        row.addView(text, new LinearLayout.LayoutParams(0, -2, 1));

        return new MaterialAlertDialogBuilder(activity)
                .setTitle(screen.label)
                .setView(row)
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    AlertDialog showEditor(Activity activity, Screen screen, GuestApps.DisplayState state,
                           Consumer<GuestApps.DisplayMode> saveMode) {
        GuestApps.DisplayMode saved = load(screen);
        GuestApps.DisplayMode initial = saved != null && state.modes().contains(saved) ? saved : state.current();
        List<Resolution> resolutions = state.modes().stream().map(Resolution::new).distinct()
                .collect(Collectors.toList());

        final GuestApps.DisplayMode[] selectedMode = {initial};

        LinearLayout fields = new LinearLayout(activity);
        fields.setOrientation(LinearLayout.VERTICAL);
        int pad = VmUi.dp(activity, 20);
        fields.setPadding(pad, VmUi.dp(activity, 8), pad, VmUi.dp(activity, 16));

        TextView scaleTitle = VmUi.sectionLabel(activity, R.string.vm_display_scale);
        LinearLayout.LayoutParams scaleTitleParams = new LinearLayout.LayoutParams(-1, -2);
        scaleTitleParams.bottomMargin = VmUi.dp(activity, 8);
        fields.addView(scaleTitle, scaleTitleParams);

        ChipGroup scaleGroup = new ChipGroup(activity);
        scaleGroup.setSingleSelection(true);
        scaleGroup.setSelectionRequired(true);
        scaleGroup.setChipSpacingHorizontal(VmUi.dp(activity, 8));
        scaleGroup.setChipSpacingVertical(VmUi.dp(activity, 6));
        LinearLayout.LayoutParams scaleGroupParams = new LinearLayout.LayoutParams(-1, -2);
        scaleGroupParams.bottomMargin = VmUi.dp(activity, 18);
        fields.addView(scaleGroup, scaleGroupParams);

        TextView resTitle = VmUi.sectionLabel(activity, R.string.vm_display_resolution);
        LinearLayout.LayoutParams resTitleParams = new LinearLayout.LayoutParams(-1, -2);
        resTitleParams.bottomMargin = VmUi.dp(activity, 8);
        fields.addView(resTitle, resTitleParams);

        ChipGroup resolutionGroup = new ChipGroup(activity);
        resolutionGroup.setSingleSelection(true);
        resolutionGroup.setSelectionRequired(true);
        resolutionGroup.setChipSpacingHorizontal(VmUi.dp(activity, 8));
        resolutionGroup.setChipSpacingVertical(VmUi.dp(activity, 6));
        fields.addView(resolutionGroup, new LinearLayout.LayoutParams(-1, -2));

        Runnable[] rebuildScales = new Runnable[1];
        final Resolution[] currentRes = {new Resolution(initial)};
        rebuildScales[0] = () -> {
            scaleGroup.removeAllViews();
            List<GuestApps.DisplayMode> modes = state.modes().stream()
                    .filter(mode -> mode.width() == currentRes[0].width()
                            && mode.height() == currentRes[0].height())
                    .collect(Collectors.toList());
            int preferredScale = selectedMode[0] == null ? 100 : selectedMode[0].scale();
            GuestApps.DisplayMode fallback = modes.isEmpty() ? null : modes.get(0);
            GuestApps.DisplayMode matched = fallback;
            for (GuestApps.DisplayMode mode : modes) {
                if (mode.scale() == preferredScale) {
                    matched = mode;
                    break;
                }
            }
            selectedMode[0] = matched;
            for (GuestApps.DisplayMode mode : modes) {
                Chip chip = VmUi.choiceChip(activity,
                        activity.getString(R.string.vm_display_scale_value, mode.scale()));
                chip.setId(View.generateViewId());
                chip.setTag(mode);
                scaleGroup.addView(chip);
                if (mode.equals(matched)) chip.setChecked(true);
            }
        };

        scaleGroup.setOnCheckedStateChangeListener((group, checkedIds) -> {
            if (!checkedIds.isEmpty()) {
                View chip = group.findViewById(checkedIds.get(0));
                if (chip != null && chip.getTag() instanceof GuestApps.DisplayMode mode) {
                    selectedMode[0] = mode;
                }
            }
        });

        for (Resolution size : resolutions) {
            Chip chip = VmUi.choiceChip(activity,
                    activity.getString(R.string.vm_display_resolution_value, size.width(), size.height()));
            chip.setId(View.generateViewId());
            chip.setTag(size);
            resolutionGroup.addView(chip);
            if (size.equals(currentRes[0])) chip.setChecked(true);
        }
        rebuildScales[0].run();

        resolutionGroup.setOnCheckedStateChangeListener((group, checkedIds) -> {
            if (!checkedIds.isEmpty()) {
                View chip = group.findViewById(checkedIds.get(0));
                if (chip != null && chip.getTag() instanceof Resolution res) {
                    currentRes[0] = res;
                    rebuildScales[0].run();
                }
            }
        });

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(fields);

        MaterialAlertDialogBuilder dialog = new MaterialAlertDialogBuilder(activity)
                .setTitle(screen.label)
                .setView(scroll)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.vm_display_apply, (ignored, which) -> {
                    if (selectedMode[0] != null) saveMode.accept(selectedMode[0]);
                });
        if (saved != null) {
            dialog.setNeutralButton(R.string.vm_display_reset, (ignored, which) -> saveMode.accept(null));
        }
        return dialog.show();
    }
}
