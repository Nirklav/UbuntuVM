package dev.ubuntuvm.app;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

final class VmConfig {
    private static final String PREFS = "vm_config";
    private static final String KEY_RAM_MB = "ram_mb";
    private static final String KEY_VCPUS = "vcpus";
    private static final String KEY_PORT_FORWARDS = "port_forwards";

    static final int DEFAULT_RAM_MB = 4096;
    static final int MIN_RAM_MB = 1024;
    static final int MAX_RAM_MB = 16384;
    static final int DEFAULT_VCPUS = 4;
    static final int MAX_PORT_FORWARDS = 16;
    static final int MIN_HOST_PORT = 1024;
    static final int MAX_PORT = 65535;
    static final int MIN_RESERVED_GUEST_PORT = 5900;
    static final int MAX_RESERVED_GUEST_PORT = 5903;

    record PortForward(int hostPort, int guestPort) {
        String format() {
            return hostPort + ":" + guestPort;
        }
    }

    private final int ramMb;
    private final int vcpus;
    private final List<PortForward> portForwards;

    private VmConfig(int ramMb, int vcpus, List<PortForward> portForwards) {
        this.ramMb = ramMb;
        this.vcpus = vcpus;
        this.portForwards = Collections.unmodifiableList(portForwards);
    }

    int ramMb() {
        return ramMb;
    }

    int vcpus() {
        return vcpus;
    }

    List<PortForward> portForwards() {
        return portForwards;
    }

    String summary(Context context) {
        int ramGb = Math.max(1, ramMb / 1024);
        if (portForwards.isEmpty()) {
            return context.getString(R.string.vm_settings_summary, ramGb, vcpus);
        }
        return context.getString(R.string.vm_settings_summary_ports, ramGb, vcpus, portForwards.size());
    }

    String portForwardsEnv() {
        if (portForwards.isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < portForwards.size(); i++) {
            if (i > 0) out.append(',');
            out.append(portForwards.get(i).format());
        }
        return out.toString();
    }

    static VmConfig load(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int maxRam = maxRamMb(context);
        int defaultRam = Math.min(DEFAULT_RAM_MB, maxRam);
        int savedRam = prefs.getInt(KEY_RAM_MB, defaultRam);
        int ram = Math.max(MIN_RAM_MB, Math.min(savedRam, maxRam));
        int maxCpu = maxVcpus();
        int savedCpu = prefs.getInt(KEY_VCPUS, Math.min(DEFAULT_VCPUS, maxCpu));
        int cpus = Math.max(1, Math.min(savedCpu, maxCpu));
        List<PortForward> forwards = parsePortForwards(prefs.getString(KEY_PORT_FORWARDS, ""));
        return new VmConfig(ram, cpus, forwards);
    }

    static void save(Context context, int ramMb, int vcpus, List<PortForward> forwards) {
        int clampedRam = Math.max(MIN_RAM_MB, Math.min(ramMb, maxRamMb(context)));
        int clampedCpu = Math.max(1, Math.min(vcpus, maxVcpus()));
        List<PortForward> sanitized = sanitizeForwards(forwards);
        VmConfig config = new VmConfig(clampedRam, clampedCpu, sanitized);
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_RAM_MB, config.ramMb)
                .putInt(KEY_VCPUS, config.vcpus)
                .putString(KEY_PORT_FORWARDS, config.portForwardsEnv())
                .apply();
    }

    static int maxVcpus() {
        return Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), 8));
    }

    static int maxRamMb(Context context) {
        ActivityManager am = context.getSystemService(ActivityManager.class);
        if (am == null) return DEFAULT_RAM_MB;
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(info);
        long totalMb = info.totalMem / (1024L * 1024L);
        if (totalMb <= 0) return DEFAULT_RAM_MB;
        int threeQuarters = (int) Math.min(MAX_RAM_MB, (totalMb * 3L) / 4L);
        return Math.max(MIN_RAM_MB, Math.min(threeQuarters, (int) Math.min(MAX_RAM_MB, totalMb)));
    }

    static List<Integer> ramOptionsMb(Context context) {
        int limit = maxRamMb(context);
        int[] candidates = {1024, 2048, 3072, 4096, 6144, 8192, 12288, 16384};
        List<Integer> options = new ArrayList<>();
        for (int candidate : candidates) {
            if (candidate <= limit) options.add(candidate);
        }
        if (options.isEmpty()) options.add(Math.min(DEFAULT_RAM_MB, limit));
        return options;
    }

    static boolean isReservedGuestPort(int guestPort) {
        return guestPort >= MIN_RESERVED_GUEST_PORT && guestPort <= MAX_RESERVED_GUEST_PORT;
    }

    static List<PortForward> parsePortForwards(String spec) {
        if (spec == null || spec.isEmpty()) return List.of();
        List<PortForward> parsed = new ArrayList<>();
        for (String token : spec.split(",")) {
            String trimmed = token.trim();
            int colon = trimmed.indexOf(':');
            if (colon <= 0 || colon >= trimmed.length() - 1) continue;
            try {
                int host = Integer.parseInt(trimmed.substring(0, colon).trim());
                int guest = Integer.parseInt(trimmed.substring(colon + 1).trim());
                if (host >= MIN_HOST_PORT && host <= MAX_PORT && guest >= 1 && guest <= MAX_PORT
                        && !isReservedGuestPort(guest)) {
                    parsed.add(new PortForward(host, guest));
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return sanitizeForwards(parsed);
    }

    private static List<PortForward> sanitizeForwards(List<PortForward> input) {
        List<PortForward> result = new ArrayList<>();
        Set<Integer> usedHostPorts = new LinkedHashSet<>();
        for (PortForward entry : input) {
            if (entry.hostPort < MIN_HOST_PORT || entry.hostPort > MAX_PORT
                    || entry.guestPort < 1 || entry.guestPort > MAX_PORT
                    || isReservedGuestPort(entry.guestPort)) continue;
            if (!usedHostPorts.add(entry.hostPort)) continue;
            result.add(entry);
            if (result.size() >= MAX_PORT_FORWARDS) break;
        }
        return result;
    }

    static AlertDialog showDialog(Activity activity, boolean vmRunning) {
        VmConfig current = load(activity);
        List<Integer> ramChoices = ramOptionsMb(activity);
        if (!ramChoices.contains(current.ramMb())) {
            ramChoices = new ArrayList<>(ramChoices);
            ramChoices.add(current.ramMb());
            Collections.sort(ramChoices);
        }
        final List<Integer> finalRamChoices = ramChoices;
        int maxCpu = maxVcpus();
        final int[] selectedRam = {current.ramMb()};
        final int[] selectedCpu = {current.vcpus()};
        List<PortForward> workingForwards = new ArrayList<>(current.portForwards());

        int pad = VmUi.dp(activity, 20);
        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(pad, VmUi.dp(activity, 8), pad, VmUi.dp(activity, 16));

        if (vmRunning) {
            MaterialCardView banner = new MaterialCardView(activity);
            banner.setCardBackgroundColor(activity.getColor(R.color.vm_accent_container));
            banner.setRadius(VmUi.dp(activity, 12));
            banner.setCardElevation(0);
            banner.setStrokeWidth(0);
            TextView note = new TextView(activity);
            note.setText(R.string.vm_settings_restart_note);
            note.setTextSize(13);
            note.setTextColor(activity.getColor(R.color.vm_accent));
            note.setPadding(VmUi.dp(activity, 12), VmUi.dp(activity, 10), VmUi.dp(activity, 12), VmUi.dp(activity, 10));
            banner.addView(note);
            LinearLayout.LayoutParams bannerParams = new LinearLayout.LayoutParams(-1, -2);
            bannerParams.bottomMargin = VmUi.dp(activity, 16);
            content.addView(banner, bannerParams);
        }

        TextView ramTitle = VmUi.sectionLabel(activity, R.string.vm_settings_ram);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(-1, -2);
        titleParams.bottomMargin = VmUi.dp(activity, 8);
        content.addView(ramTitle, titleParams);

        ChipGroup ramGroup = new ChipGroup(activity);
        ramGroup.setSingleSelection(true);
        ramGroup.setSelectionRequired(true);
        ramGroup.setChipSpacingHorizontal(VmUi.dp(activity, 8));
        ramGroup.setChipSpacingVertical(VmUi.dp(activity, 6));
        for (int mb : finalRamChoices) {
            Chip chip = VmUi.choiceChip(activity, activity.getString(R.string.vm_settings_ram_value, mb / 1024));
            chip.setId(View.generateViewId());
            chip.setTag(mb);
            ramGroup.addView(chip);
            if (mb == current.ramMb()) chip.setChecked(true);
        }
        ramGroup.setOnCheckedStateChangeListener((group, checkedIds) -> {
            if (!checkedIds.isEmpty()) {
                View chip = group.findViewById(checkedIds.get(0));
                if (chip != null && chip.getTag() instanceof Integer val) selectedRam[0] = val;
            }
        });
        LinearLayout.LayoutParams ramParams = new LinearLayout.LayoutParams(-1, -2);
        ramParams.bottomMargin = VmUi.dp(activity, 18);
        content.addView(ramGroup, ramParams);

        TextView cpuTitle = VmUi.sectionLabel(activity, R.string.vm_settings_vcpus);
        LinearLayout.LayoutParams cpuTitleParams = new LinearLayout.LayoutParams(-1, -2);
        cpuTitleParams.bottomMargin = VmUi.dp(activity, 8);
        content.addView(cpuTitle, cpuTitleParams);

        ChipGroup cpuGroup = new ChipGroup(activity);
        cpuGroup.setSingleSelection(true);
        cpuGroup.setSelectionRequired(true);
        cpuGroup.setChipSpacingHorizontal(VmUi.dp(activity, 8));
        cpuGroup.setChipSpacingVertical(VmUi.dp(activity, 6));
        for (int c = 1; c <= maxCpu; c++) {
            Chip chip = VmUi.choiceChip(activity, activity.getString(R.string.vm_settings_vcpu_value, c));
            chip.setId(View.generateViewId());
            chip.setTag(c);
            cpuGroup.addView(chip);
            if (c == current.vcpus()) chip.setChecked(true);
        }
        cpuGroup.setOnCheckedStateChangeListener((group, checkedIds) -> {
            if (!checkedIds.isEmpty()) {
                View chip = group.findViewById(checkedIds.get(0));
                if (chip != null && chip.getTag() instanceof Integer val) selectedCpu[0] = val;
            }
        });
        LinearLayout.LayoutParams cpuParams = new LinearLayout.LayoutParams(-1, -2);
        cpuParams.bottomMargin = VmUi.dp(activity, 18);
        content.addView(cpuGroup, cpuParams);

        TextView pfTitle = VmUi.sectionLabel(activity, R.string.vm_settings_port_forwards);
        LinearLayout.LayoutParams pfTitleParams = new LinearLayout.LayoutParams(-1, -2);
        pfTitleParams.bottomMargin = VmUi.dp(activity, 4);
        content.addView(pfTitle, pfTitleParams);

        TextView pfHint = new TextView(activity);
        pfHint.setText(R.string.vm_settings_port_forwards_hint);
        pfHint.setTextSize(12);
        pfHint.setTextColor(activity.getColor(R.color.vm_panel_secondary));
        LinearLayout.LayoutParams hintParams = new LinearLayout.LayoutParams(-1, -2);
        hintParams.bottomMargin = VmUi.dp(activity, 10);
        content.addView(pfHint, hintParams);

        MaterialCardView listCard = VmUi.surfaceCard(activity);
        LinearLayout listContainer = new LinearLayout(activity);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        listCard.addView(listContainer, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams listCardParams = new LinearLayout.LayoutParams(-1, -2);
        listCardParams.bottomMargin = VmUi.dp(activity, 12);
        content.addView(listCard, listCardParams);

        Runnable[] refreshList = new Runnable[1];
        refreshList[0] = () -> {
            listContainer.removeAllViews();
            if (workingForwards.isEmpty()) {
                TextView empty = new TextView(activity);
                empty.setText(R.string.vm_settings_port_forwards_empty);
                empty.setTextSize(13);
                empty.setTextColor(activity.getColor(R.color.vm_panel_secondary));
                empty.setPadding(VmUi.dp(activity, 14), VmUi.dp(activity, 12),
                        VmUi.dp(activity, 14), VmUi.dp(activity, 12));
                listContainer.addView(empty);
                return;
            }
            for (int i = 0; i < workingForwards.size(); i++) {
                if (i > 0) listContainer.addView(VmUi.divider(activity, 14));
                PortForward rule = workingForwards.get(i);
                LinearLayout row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(VmUi.dp(activity, 14), VmUi.dp(activity, 4),
                        VmUi.dp(activity, 6), VmUi.dp(activity, 4));
                TextView label = new TextView(activity);
                label.setText(String.format(Locale.ROOT, "127.0.0.1:%d  →  Ubuntu:%d",
                        rule.hostPort(), rule.guestPort()));
                label.setTextSize(14);
                label.setTextColor(activity.getColor(R.color.vm_panel_text));
                row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));

                ImageButton remove = new ImageButton(activity);
                remove.setImageResource(R.drawable.ic_vm_delete);
                remove.setImageTintList(ColorStateList.valueOf(activity.getColor(R.color.vm_danger)));
                remove.setContentDescription(activity.getText(R.string.vm_settings_port_remove));
                remove.setBackground(VmUi.roundedRipple(activity, R.color.vm_panel_surface, 20, 0x30FFB4AB));
                int index = i;
                remove.setOnClickListener(v -> {
                    workingForwards.remove(index);
                    refreshList[0].run();
                });
                row.addView(remove, new LinearLayout.LayoutParams(VmUi.dp(activity, 40), VmUi.dp(activity, 40)));
                listContainer.addView(row, new LinearLayout.LayoutParams(-1, -2));
            }
        };
        refreshList[0].run();

        LinearLayout addRow = new LinearLayout(activity);
        addRow.setOrientation(LinearLayout.HORIZONTAL);
        addRow.setGravity(Gravity.CENTER_VERTICAL);
        InputFilter[] portFilters = new InputFilter[]{new InputFilter.LengthFilter(5)};

        TextInputLayout hostBox = portInputBox(activity, R.string.vm_settings_host_port_hint);
        TextInputEditText hostInput = portEditText(hostBox, portFilters);

        TextInputLayout guestBox = portInputBox(activity, R.string.vm_settings_guest_port_hint);
        TextInputEditText guestInput = portEditText(guestBox, portFilters);

        TextView portError = new TextView(activity);
        portError.setTextSize(12);
        portError.setTextColor(activity.getColor(R.color.vm_danger));
        portError.setVisibility(View.GONE);
        LinearLayout.LayoutParams errorParams = new LinearLayout.LayoutParams(-1, -2);
        errorParams.topMargin = VmUi.dp(activity, 6);

        MaterialButton addButton = new MaterialButton(activity, null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle);
        addButton.setText(R.string.vm_settings_port_add);
        addButton.setCornerRadius(VmUi.dp(activity, 12));
        addButton.setInsetTop(0);
        addButton.setInsetBottom(0);

        java.util.function.BooleanSupplier tryAddPending = () -> {
            portError.setVisibility(View.GONE);
            String hostText = hostInput.getText() == null ? "" : hostInput.getText().toString().trim();
            String guestText = guestInput.getText() == null ? "" : guestInput.getText().toString().trim();
            if (hostText.isEmpty() && guestText.isEmpty()) return true;
            if (workingForwards.size() >= MAX_PORT_FORWARDS) {
                showPortError(portError, R.string.vm_settings_port_limit);
                return false;
            }
            int hostPort;
            int guestPort;
            try {
                hostPort = Integer.parseInt(hostText);
                guestPort = Integer.parseInt(guestText);
            } catch (NumberFormatException error) {
                showPortError(portError, R.string.vm_settings_port_invalid);
                return false;
            }
            if (hostPort < MIN_HOST_PORT || hostPort > MAX_PORT || guestPort < 1 || guestPort > MAX_PORT) {
                showPortError(portError, R.string.vm_settings_port_invalid);
                return false;
            }
            if (isReservedGuestPort(guestPort)) {
                showPortError(portError, R.string.vm_settings_port_reserved);
                return false;
            }
            for (PortForward existing : workingForwards) {
                if (existing.hostPort() == hostPort) {
                    showPortError(portError, R.string.vm_settings_port_duplicate);
                    return false;
                }
            }
            workingForwards.add(new PortForward(hostPort, guestPort));
            hostInput.setText("");
            guestInput.setText("");
            refreshList[0].run();
            return true;
        };

        addButton.setOnClickListener(v -> {
            String hostText = hostInput.getText() == null ? "" : hostInput.getText().toString().trim();
            String guestText = guestInput.getText() == null ? "" : guestInput.getText().toString().trim();
            if (hostText.isEmpty() && guestText.isEmpty()) {
                showPortError(portError, R.string.vm_settings_port_invalid);
                return;
            }
            tryAddPending.getAsBoolean();
        });

        LinearLayout.LayoutParams hostParams = new LinearLayout.LayoutParams(0, -2, 1);
        hostParams.setMarginEnd(VmUi.dp(activity, 8));
        addRow.addView(hostBox, hostParams);

        LinearLayout.LayoutParams guestParams = new LinearLayout.LayoutParams(0, -2, 1);
        guestParams.setMarginEnd(VmUi.dp(activity, 8));
        addRow.addView(guestBox, guestParams);

        addRow.addView(addButton, new LinearLayout.LayoutParams(-2, VmUi.dp(activity, 48)));
        content.addView(addRow, new LinearLayout.LayoutParams(-1, -2));
        content.addView(portError, errorParams);

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(content);

        AlertDialog dialog = new MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.vm_settings)
                .setView(scroll)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.vm_settings_save, null)
                .show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (!tryAddPending.getAsBoolean()) return;
            save(activity, selectedRam[0], selectedCpu[0], workingForwards);
            Toast.makeText(activity, vmRunning ? R.string.vm_settings_saved_restart
                    : R.string.vm_settings_saved, Toast.LENGTH_SHORT).show();
            dialog.dismiss();
        });
        return dialog;
    }

    private static TextInputLayout portInputBox(Context context, int hintRes) {
        TextInputLayout box = new TextInputLayout(context);
        box.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        box.setBoxCornerRadii(VmUi.dp(context, 12), VmUi.dp(context, 12),
                VmUi.dp(context, 12), VmUi.dp(context, 12));
        box.setBoxBackgroundColor(context.getColor(R.color.vm_panel_surface));
        box.setHint(context.getText(hintRes));
        return box;
    }

    private static TextInputEditText portEditText(TextInputLayout box, InputFilter[] filters) {
        TextInputEditText input = new TextInputEditText(box.getContext());
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setSingleLine(true);
        input.setTextSize(14);
        input.setFilters(filters);
        input.setPadding(VmUi.dp(box.getContext(), 12), VmUi.dp(box.getContext(), 12),
                VmUi.dp(box.getContext(), 12), VmUi.dp(box.getContext(), 12));
        box.addView(input, new LinearLayout.LayoutParams(-1, -2));
        return input;
    }

    private static void showPortError(TextView errorView, int messageRes) {
        errorView.setText(messageRes);
        errorView.setVisibility(View.VISIBLE);
    }
}
