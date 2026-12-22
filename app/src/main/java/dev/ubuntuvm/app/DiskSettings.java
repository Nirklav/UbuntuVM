package dev.ubuntuvm.app;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.text.InputType;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.io.File;
import java.util.Locale;

final class DiskSettings {
    static final int EXPORT_REQUEST = 91;
    static final int RESTORE_REQUEST = 92;

    private DiskSettings() {}

    static String summary(Activity activity) {
        File disk = GuestDisk.existing(activity);
        if (!disk.isFile()) return activity.getString(R.string.vm_disk_missing);
        return activity.getString(R.string.vm_disk_size, GuestDisk.gib(disk.length()));
    }

    static void show(Activity activity) {
        File disk = GuestDisk.existing(activity);
        boolean exists = disk.isFile();

        int pad = VmUi.dp(activity, 20);
        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(pad, VmUi.dp(activity, 8), pad, VmUi.dp(activity, 4));

        MaterialCardView actionsCard = VmUi.surfaceCard(activity);
        LinearLayout list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        actionsCard.addView(list, new LinearLayout.LayoutParams(-1, -2));
        content.addView(actionsCard, new LinearLayout.LayoutParams(-1, -2));

        AlertDialog dialog = new MaterialAlertDialogBuilder(activity)
                .setTitle(exists ? activity.getString(R.string.vm_disk_size, GuestDisk.gib(disk.length()))
                        : activity.getString(R.string.vm_disk_missing))
                .setView(content)
                .setNegativeButton(R.string.cancel, null)
                .create();

        if (exists) {
            list.addView(actionRow(activity, R.drawable.ic_vm_disk, R.string.vm_disk_grow,
                    R.string.vm_disk_grow_desc, false, () -> {
                        dialog.dismiss();
                        grow(activity, disk.length());
                    }));
            list.addView(VmUi.divider(activity, 52));
            list.addView(actionRow(activity, R.drawable.ic_vm_folder, R.string.vm_disk_export,
                    R.string.vm_disk_export_desc, false, () -> {
                        dialog.dismiss();
                        select(activity, true);
                    }));
            list.addView(VmUi.divider(activity, 52));
            list.addView(actionRow(activity, R.drawable.ic_vm_reboot, R.string.vm_disk_restore,
                    R.string.vm_disk_restore_desc, true, () -> {
                        dialog.dismiss();
                        confirmRestore(activity);
                    }));
        } else {
            list.addView(actionRow(activity, R.drawable.ic_vm_reboot, R.string.vm_disk_restore,
                    R.string.vm_disk_restore_desc, false, () -> {
                        dialog.dismiss();
                        select(activity, false);
                    }));
        }
        dialog.show();
    }

    private static LinearLayout actionRow(Activity activity, int iconRes, int titleRes, int descRes,
                                          boolean danger, Runnable onClick) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(VmUi.dp(activity, 56));
        row.setPadding(VmUi.dp(activity, 14), VmUi.dp(activity, 12),
                VmUi.dp(activity, 14), VmUi.dp(activity, 12));
        row.setClickable(true);
        row.setFocusable(true);
        row.setBackground(new RippleDrawable(
                ColorStateList.valueOf(danger ? 0x30FFB4AB : 0x26FFFFFF),
                null, new ColorDrawable(Color.WHITE)));
        row.setOnClickListener(view -> onClick.run());

        ImageView icon = new ImageView(activity);
        icon.setImageResource(iconRes);
        icon.setImageTintList(ColorStateList.valueOf(activity.getColor(
                danger ? R.color.vm_danger : R.color.vm_accent)));
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(
                VmUi.dp(activity, 22), VmUi.dp(activity, 22));
        iconParams.setMarginEnd(VmUi.dp(activity, 14));
        row.addView(icon, iconParams);

        LinearLayout text = new LinearLayout(activity);
        text.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(activity);
        title.setText(titleRes);
        title.setTextSize(15);
        title.setTextColor(activity.getColor(danger ? R.color.vm_danger : R.color.vm_panel_text));
        text.addView(title);
        TextView desc = new TextView(activity);
        desc.setText(descRes);
        desc.setTextSize(12);
        desc.setTextColor(activity.getColor(R.color.vm_panel_secondary));
        text.addView(desc);
        row.addView(text, new LinearLayout.LayoutParams(0, -2, 1));

        ImageView chevron = new ImageView(activity);
        chevron.setImageResource(R.drawable.ic_vm_chevron_right);
        chevron.setImageTintList(ColorStateList.valueOf(activity.getColor(R.color.vm_panel_secondary)));
        row.addView(chevron, new LinearLayout.LayoutParams(VmUi.dp(activity, 20), VmUi.dp(activity, 20)));
        return row;
    }

    private static void confirmRestore(Activity activity) {
        AlertDialog dialog = new MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.vm_disk_restore)
                .setMessage(R.string.vm_disk_confirm_restore)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.vm_disk_choose_backup, (confirm, button) ->
                        select(activity, false))
                .show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(activity.getColor(R.color.vm_danger));
    }

    private static void grow(Activity activity, long current) {
        TextInputLayout box = new TextInputLayout(activity);
        box.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        box.setBoxCornerRadii(VmUi.dp(activity, 12), VmUi.dp(activity, 12),
                VmUi.dp(activity, 12), VmUi.dp(activity, 12));
        box.setBoxBackgroundColor(activity.getColor(R.color.vm_panel_surface));
        box.setHint(activity.getText(R.string.vm_disk_capacity_hint));

        TextInputEditText capacity = new TextInputEditText(box.getContext());
        capacity.setSingleLine(true);
        capacity.setInputType(InputType.TYPE_CLASS_NUMBER);
        capacity.setText(String.format(Locale.getDefault(), "%d", Math.max(8, current / GuestDisk.GIB + 1)));
        capacity.selectAll();
        box.addView(capacity, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = VmUi.dp(activity, 24);
        content.setPadding(padding, VmUi.dp(activity, 8), padding, 0);
        content.addView(box, new LinearLayout.LayoutParams(-1, -2));

        AlertDialog dialog = new MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.vm_disk_grow)
                .setMessage(R.string.vm_disk_grow_message)
                .setView(content)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.vm_disk_grow, null)
                .show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            box.setError(null);
            long target;
            try {
                String raw = capacity.getText() == null ? "" : capacity.getText().toString().trim();
                target = Math.multiplyExact(Long.parseLong(raw), (long) GuestDisk.GIB);
                if (target <= current) throw new NumberFormatException();
            } catch (ArithmeticException | NumberFormatException error) {
                box.setError(activity.getString(R.string.vm_disk_grow_invalid, GuestDisk.gib(current)));
                return;
            }
            dialog.dismiss();
            start(activity, VmService.DiskOperation.GROW, null, 0, target);
        });
    }

    private static void select(Activity activity, boolean export) {
        Intent intent = new Intent(export ? Intent.ACTION_CREATE_DOCUMENT : Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(export ? "application/gzip" : "*/*");
        if (export) intent.putExtra(Intent.EXTRA_TITLE, "UbuntuVM-system.img.gz");
        try {
            activity.startActivityForResult(intent, export ? EXPORT_REQUEST : RESTORE_REQUEST);
        } catch (ActivityNotFoundException error) {
            Toast.makeText(activity, R.string.vm_disk_no_picker, Toast.LENGTH_LONG).show();
        }
    }

    static void onResult(Activity activity, int request, Intent data) {
        Uri uri = data == null ? null : data.getData();
        if (uri == null || !"content".equals(uri.getScheme())) return;
        VmService.DiskOperation operation = request == EXPORT_REQUEST
                ? VmService.DiskOperation.EXPORT : VmService.DiskOperation.RESTORE;
        start(activity, operation, uri, data.getFlags(), 0);
    }

    private static void start(Activity activity, VmService.DiskOperation operation, Uri uri, int flags, long bytes) {
        Intent request = VmService.diskRequest(activity, operation, uri, bytes)
                .addFlags(flags & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
        try {
            activity.startForegroundService(request);
        } catch (IllegalStateException | SecurityException error) {
            Toast.makeText(activity, R.string.vm_disk_operation_failed, Toast.LENGTH_LONG).show();
        }
    }
}
