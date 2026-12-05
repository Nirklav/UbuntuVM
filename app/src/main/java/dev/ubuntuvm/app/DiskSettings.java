package dev.ubuntuvm.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.io.File;
import java.util.Locale;

final class DiskSettings {
    static final int EXPORT_REQUEST = 91;
    static final int RESTORE_REQUEST = 92;

    private DiskSettings() {}

    static void show(Activity activity) {
        File disk = GuestDisk.existing(activity);
        boolean exists = disk.isFile();
        CharSequence[] actions = exists ? new CharSequence[] {activity.getText(R.string.vm_disk_grow),
                activity.getText(R.string.vm_disk_export), activity.getText(R.string.vm_disk_restore)}
                : new CharSequence[] {activity.getText(R.string.vm_disk_restore)};
        new AlertDialog.Builder(activity)
                .setTitle(exists ? activity.getString(R.string.vm_disk_size, GuestDisk.gib(disk.length()))
                        : activity.getString(R.string.vm_disk_missing))
                .setItems(actions, (dialog, choice) -> {
                    if (exists && choice == 0) grow(activity, disk.length());
                    else if (exists && choice == 1) select(activity, true);
                    else if (!exists) select(activity, false);
                    else new AlertDialog.Builder(activity).setTitle(R.string.vm_disk_restore)
                                .setMessage(R.string.vm_disk_confirm_restore)
                                .setNegativeButton(R.string.cancel, null)
                                .setPositiveButton(R.string.vm_disk_choose_backup, (confirm, button) ->
                                        select(activity, false)).show();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private static void grow(Activity activity, long current) {
        EditText capacity = new EditText(activity);
        capacity.setSingleLine(true);
        capacity.setInputType(InputType.TYPE_CLASS_NUMBER);
        capacity.setHint(R.string.vm_disk_capacity_hint);
        capacity.setText(String.format(Locale.getDefault(), "%d", Math.max(8, current / GuestDisk.GIB + 1)));
        capacity.selectAll();
        LinearLayout content = new LinearLayout(activity);
        int padding = Math.round(24 * activity.getResources().getDisplayMetrics().density);
        content.setPadding(padding, 0, padding, 0);
        content.addView(capacity, new LinearLayout.LayoutParams(-1, -2));
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(R.string.vm_disk_capacity_hint)
                .setMessage(R.string.vm_disk_grow_message)
                .setView(content)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.vm_disk_grow, null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            long target;
            try {
                target = Math.multiplyExact(Long.parseLong(capacity.getText().toString()), (long) GuestDisk.GIB);
                if (target <= current) throw new NumberFormatException();
            } catch (ArithmeticException | NumberFormatException error) {
                capacity.setError(activity.getString(R.string.vm_disk_grow_invalid, GuestDisk.gib(current)));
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
