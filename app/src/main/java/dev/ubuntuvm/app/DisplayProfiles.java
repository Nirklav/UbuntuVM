package dev.ubuntuvm.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;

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

    AlertDialog showEditor(Activity activity, Screen screen, GuestApps.DisplayState state,
                           Consumer<GuestApps.DisplayMode> saveMode) {
        GuestApps.DisplayMode saved = load(screen);
        GuestApps.DisplayMode initial = saved != null && state.modes().contains(saved) ? saved : state.current();
        List<Resolution> resolutions = state.modes().stream().map(Resolution::new).distinct()
                .collect(Collectors.toList());
        LinearLayout fields = new LinearLayout(activity);
        fields.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(24 * activity.getResources().getDisplayMetrics().density);
        fields.setPadding(padding, padding / 2, padding, 0);
        Spinner resolution = addField(fields, R.string.vm_display_resolution);
        Spinner scale = addField(fields, R.string.vm_display_scale);
        resolution.setAdapter(adapter(activity, resolutions.stream().map(size -> activity.getString(
                R.string.vm_display_resolution_value, size.width(), size.height())).collect(Collectors.toList())));
        int initialResolution = resolutions.indexOf(new Resolution(initial));
        resolution.setSelection(initialResolution);
        updateScales(scale, state, resolutions.get(initialResolution), initial.scale());
        resolution.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                GuestApps.DisplayMode selected = (GuestApps.DisplayMode) scale.getSelectedItem();
                updateScales(scale, state, resolutions.get(position), selected == null ? 100 : selected.scale());
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });
        AlertDialog.Builder dialog = new AlertDialog.Builder(activity)
                .setTitle(screen.label)
                .setView(fields)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.vm_display_apply, (ignored, which) ->
                        saveMode.accept((GuestApps.DisplayMode) scale.getSelectedItem()));
        if (saved != null) {
            dialog.setNeutralButton(R.string.vm_display_reset, (ignored, which) -> saveMode.accept(null));
        }
        return dialog.show();
    }

    private static Spinner addField(LinearLayout fields, int label) {
        Context context = fields.getContext();
        TextView title = new TextView(context);
        title.setText(label);
        Spinner spinner = new Spinner(context);
        spinner.setId(View.generateViewId());
        title.setLabelFor(spinner.getId());
        fields.addView(title);
        fields.addView(spinner, new LinearLayout.LayoutParams(-1, -2));
        return spinner;
    }

    private static void updateScales(Spinner spinner, GuestApps.DisplayState state, Resolution resolution,
                                     int preferredScale) {
        Context context = spinner.getContext();
        List<GuestApps.DisplayMode> modes = state.modes().stream()
                .filter(mode -> mode.width() == resolution.width() && mode.height() == resolution.height())
                .collect(Collectors.toList());
        ArrayAdapter<GuestApps.DisplayMode> choices = new ArrayAdapter<>(context,
                android.R.layout.simple_spinner_item, modes) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                return scaleLabel((TextView) super.getView(position, convertView, parent), position);
            }

            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                return scaleLabel((TextView) super.getDropDownView(position, convertView, parent), position);
            }

            private View scaleLabel(TextView label, int position) {
                label.setText(context.getString(R.string.vm_display_scale_value, getItem(position).scale()));
                return label;
            }
        };
        choices.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(choices);
        int selected = modes.indexOf(new GuestApps.DisplayMode(resolution.width(), resolution.height(), preferredScale));
        spinner.setSelection(Math.max(0, selected));
    }

    private static ArrayAdapter<String> adapter(Context context, List<String> items) {
        ArrayAdapter<String> adapter = new ArrayAdapter<>(context, android.R.layout.simple_spinner_item, items);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        return adapter;
    }
}
