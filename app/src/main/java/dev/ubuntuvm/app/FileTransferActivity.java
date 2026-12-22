package dev.ubuntuvm.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.provider.OpenableColumns;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.progressindicator.CircularProgressIndicator;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

public class FileTransferActivity extends AppCompatActivity {
    private final ExecutorService transfers = Executors.newSingleThreadExecutor();
    private final List<GuestFiles.Entry> entries = new ArrayList<>();
    private final Consumer<VmService.State> observer = this::showState;
    private VmService.Connection vm;
    private VmService.Phase phase;
    private boolean bound;
    private boolean busy;
    private boolean incoming;
    private boolean requested;
    private boolean importFinished;
    private String path = "";
    private String cursor = "";
    private List<Uri> sources = List.of();
    private MaterialToolbar toolbar;
    private CircularProgressIndicator progress;
    private TextView status;
    private MaterialButton action;
    private MaterialButton up;
    private MaterialButton more;
    private ArrayAdapter<GuestFiles.Entry> entryAdapter;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            vm = (VmService.Connection) service;
            vm.addObserver(observer);
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            vm = null;
            setStatus(getString(R.string.vm_service_unavailable), false);
            action.setEnabled(false);
        }
    };

    static void browse(Activity activity) {
        activity.startActivity(new Intent(activity, FileTransferActivity.class));
    }

    protected boolean receivesFiles() { return false; }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        incoming = receivesFiles();
        if (incoming) {
            try {
                sources = sharedUris(getIntent());
            } catch (RuntimeException error) {
                Log.w("UbuntuVM", "Invalid file share intent", error);
            }
            if (sources.isEmpty()) {
                Toast.makeText(this, R.string.vm_share_invalid, Toast.LENGTH_LONG).show();
                finish();
                return;
            }
        } else if (saved != null) {
            path = saved.getString("path", "");
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(getColor(R.color.vm_canvas));

        toolbar = new MaterialToolbar(this);
        toolbar.setBackgroundColor(getColor(R.color.vm_panel_background));
        toolbar.setTitle(incoming ? R.string.vm_share_import : R.string.vm_share_ubuntu);
        toolbar.setTitleTextColor(getColor(R.color.vm_panel_text));
        toolbar.setSubtitleTextColor(getColor(R.color.vm_panel_secondary));
        toolbar.setNavigationIcon(R.drawable.ic_vm_back);
        toolbar.setNavigationIconTint(getColor(R.color.vm_panel_text));
        toolbar.setNavigationContentDescription(R.string.vm_back);
        toolbar.setNavigationOnClickListener(view -> finish());
        root.addView(toolbar, new LinearLayout.LayoutParams(-1, -2));
        root.addView(VmUi.divider(this, 0));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = VmUi.dp(this, 16);
        content.setPadding(padding, padding, padding, padding);

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        progress = new CircularProgressIndicator(this);
        progress.setIndeterminate(true);
        progress.setIndicatorSize(VmUi.dp(this, 20));
        progress.setTrackThickness(VmUi.dp(this, 2));
        progress.setIndicatorColor(getColor(R.color.vm_accent));
        progress.setVisibility(View.VISIBLE);
        LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(-2, -2);
        progressParams.setMarginEnd(VmUi.dp(this, 10));
        statusRow.addView(progress, progressParams);

        status = new TextView(this);
        status.setTextSize(15);
        status.setTextColor(getColor(R.color.vm_panel_secondary));
        status.setText(R.string.vm_connecting);
        statusRow.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams statusRowParams = new LinearLayout.LayoutParams(-1, -2);
        statusRowParams.bottomMargin = VmUi.dp(this, 12);
        content.addView(statusRow, statusRowParams);

        action = new MaterialButton(this);
        action.setAllCaps(false);
        action.setCornerRadius(VmUi.dp(this, 22));
        action.setText(R.string.vm_share_import);
        action.setVisibility(incoming ? View.VISIBLE : View.GONE);
        action.setEnabled(false);
        action.setOnClickListener(view -> beginImport());
        content.addView(action, new LinearLayout.LayoutParams(-2, -2));

        if (!incoming) {
            up = new MaterialButton(this, null,
                    com.google.android.material.R.attr.materialButtonOutlinedStyle);
            up.setAllCaps(false);
            up.setCornerRadius(VmUi.dp(this, 14));
            up.setText(R.string.vm_share_up);
            up.setVisibility(View.GONE);
            up.setOnClickListener(view -> openDirectory(path.substring(0, Math.max(0, path.lastIndexOf('/')))));
            LinearLayout.LayoutParams upParams = new LinearLayout.LayoutParams(-2, -2);
            upParams.bottomMargin = VmUi.dp(this, 8);
            content.addView(up, upParams);

            ListView list = new ListView(this);
            list.setDivider(null);
            entryAdapter = new ArrayAdapter<>(this, 0, entries) {
                @Override
                public View getView(int position, View recycled, ViewGroup parent) {
                    LinearLayout row = recycled == null ? createEntryRow() : (LinearLayout) recycled;
                    GuestFiles.Entry entry = getItem(position);
                    ImageView icon = (ImageView) row.getChildAt(0);
                    TextView name = (TextView) row.getChildAt(1);
                    ImageView chevron = (ImageView) row.getChildAt(2);
                    icon.setImageResource(entry.directory() ? R.drawable.ic_vm_folder : R.drawable.ic_vm_file);
                    icon.setImageTintList(ColorStateList.valueOf(getColor(
                            entry.directory() ? R.color.vm_accent : R.color.vm_panel_secondary)));
                    name.setText(entry.name());
                    chevron.setVisibility(entry.directory() ? View.VISIBLE : View.GONE);
                    return row;
                }
            };
            list.setAdapter(entryAdapter);
            list.setOnItemClickListener((parent, view, position, id) -> select(entries.get(position)));
            content.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));

            more = new MaterialButton(this, null,
                    com.google.android.material.R.attr.materialButtonOutlinedStyle);
            more.setAllCaps(false);
            more.setCornerRadius(VmUi.dp(this, 14));
            more.setText(R.string.vm_share_more);
            more.setVisibility(View.GONE);
            more.setOnClickListener(view -> loadDirectory());
            LinearLayout.LayoutParams moreParams = new LinearLayout.LayoutParams(-1, -2);
            moreParams.topMargin = VmUi.dp(this, 8);
            content.addView(more, moreParams);
        }

        root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        FrameLayout layout = new FrameLayout(this);
        layout.setBackgroundColor(getColor(R.color.vm_canvas));
        layout.setOnApplyWindowInsetsListener(DesktopView::applyWindowInsetsPadding);
        layout.addView(root, new FrameLayout.LayoutParams(-1, -1));
        setContentView(layout);
        bound = bindService(new Intent(this, VmService.class), connection, BIND_AUTO_CREATE);
        if (!bound) setStatus(getString(R.string.vm_service_unavailable), false);
    }

    private LinearLayout createEntryRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(VmUi.dp(this, 52));
        row.setPadding(VmUi.dp(this, 12), VmUi.dp(this, 10), VmUi.dp(this, 12), VmUi.dp(this, 10));
        row.setBackground(VmUi.roundedRipple(this, R.color.vm_canvas, 12, 0x26FFFFFF));

        ImageView icon = new ImageView(this);
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(
                VmUi.dp(this, 22), VmUi.dp(this, 22));
        iconParams.setMarginEnd(VmUi.dp(this, 14));
        row.addView(icon, iconParams);

        TextView name = new TextView(this);
        name.setTextSize(15);
        name.setTextColor(getColor(R.color.vm_panel_text));
        row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));

        ImageView chevron = new ImageView(this);
        chevron.setImageResource(R.drawable.ic_vm_chevron_right);
        chevron.setImageTintList(ColorStateList.valueOf(getColor(R.color.vm_panel_secondary)));
        row.addView(chevron, new LinearLayout.LayoutParams(VmUi.dp(this, 20), VmUi.dp(this, 20)));
        return row;
    }

    private void setStatus(CharSequence text, boolean showProgress) {
        progress.setVisibility(showProgress ? View.VISIBLE : View.GONE);
        status.setText(text);
        status.setVisibility(text == null || text.length() == 0 ? View.GONE : View.VISIBLE);
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString("path", path);
    }

    @Override protected void onDestroy() {
        if (vm != null) vm.removeObserver(observer);
        if (bound) unbindService(connection);
        transfers.shutdownNow();
        super.onDestroy();
    }

    private void showState(VmService.State state) {
        VmService.Phase previous = phase;
        phase = state.phase();
        if (busy || importFinished) return;
        if (incoming) {
            boolean ready = phase == VmService.Phase.READY;
            boolean canStart = phase == VmService.Phase.IDLE || phase == VmService.Phase.ERROR;
            action.setEnabled(ready || canStart);
            action.setText(ready ? R.string.vm_share_import : R.string.vm_share_start_import);
            if (requested && ready) {
                beginImport();
            } else if (phase == VmService.Phase.STARTING || phase == VmService.Phase.MAINTENANCE) {
                setStatus(state.detail(), true);
            } else if (phase == VmService.Phase.STOPPING) {
                requested = false;
                setStatus(getString(R.string.vm_stopping), true);
            } else {
                if (phase == VmService.Phase.ERROR) requested = false;
                setStatus(state.detail().isEmpty() || phase == VmService.Phase.IDLE
                        ? getResources().getQuantityString(R.plurals.vm_share_received, sources.size(), sources.size())
                        : state.detail(), false);
            }
        } else if (phase == VmService.Phase.READY) {
            if (previous != phase) openDirectory(path);
        } else {
            toolbar.setSubtitle(null);
            setStatus(getString(R.string.vm_share_guest_stopped), false);
            entries.clear();
            entryAdapter.notifyDataSetChanged();
            up.setVisibility(View.GONE);
            more.setVisibility(View.GONE);
        }
    }

    private void beginImport() {
        GuestApps apps = vm == null ? null : vm.applications();
        if (apps == null) {
            if (phase != VmService.Phase.IDLE && phase != VmService.Phase.ERROR) return;
            requested = true;
            action.setEnabled(false);
            setStatus(getString(R.string.vm_starting), true);
            try {
                startForegroundService(new Intent(this, VmService.class));
            } catch (IllegalStateException | SecurityException error) {
                requested = false;
                setStatus(getString(R.string.vm_start_failed), false);
                action.setEnabled(true);
            }
            return;
        }
        requested = false;
        busy = true;
        action.setVisibility(View.GONE);
        setStatus(getString(R.string.vm_share_copying), true);
        transfers.execute(() -> {
            GuestFiles files = new GuestFiles(apps);
            int copied = 0;
            for (Uri source : sources) {
                if (Thread.currentThread().isInterrupted()) return;
                try (InputStream data = getContentResolver().openInputStream(source)) {
                    if (data == null) throw new FileNotFoundException();
                    files.send(displayName(source), data);
                    copied++;
                } catch (IOException | RuntimeException error) {
                    Log.w("UbuntuVM", "Could not import a shared file", error);
                }
            }
            int count = copied;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                busy = false;
                importFinished = true;
                setStatus(count == sources.size()
                        ? getResources().getQuantityString(R.plurals.vm_share_imported, count, count)
                        : getResources().getQuantityString(R.plurals.vm_share_partial, sources.size(),
                                count, sources.size()), false);
                action.setText(android.R.string.ok);
                action.setVisibility(View.VISIBLE);
                action.setEnabled(true);
                action.setOnClickListener(view -> finish());
            });
        });
    }

    private List<Uri> sharedUris(Intent intent) {
        Set<Uri> uris = new LinkedHashSet<>();
        if ((intent.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0) return List.of();
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            addSharedUri(uris, intent.getParcelableExtra(Intent.EXTRA_STREAM));
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            ArrayList<Uri> supplied = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (supplied != null) for (Object item : supplied) addSharedUri(uris, item);
        } else {
            return List.of();
        }
        ClipData clip = intent.getClipData();
        if (clip != null) for (int i = 0; i < clip.getItemCount(); i++) addSharedUri(uris, clip.getItemAt(i).getUri());
        return List.copyOf(uris);
    }

    private void addSharedUri(Set<Uri> uris, Object item) {
        if (!(item instanceof Uri uri) || !"content".equals(uri.getScheme())) return;
        String authority = uri.getAuthority();
        String ours = getPackageName() + SharedFileProvider.AUTHORITY_SUFFIX;
        if (authority == null || authority.equals(ours) || authority.endsWith("@" + ours)) return;
        if (checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                == PackageManager.PERMISSION_GRANTED) uris.add(uri);
    }

    private String displayName(Uri uri) {
        try (Cursor result = getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (result != null && result.moveToFirst()) {
                int column = result.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                String name = column >= 0 ? result.getString(column) : null;
                if (name != null && GuestFiles.validName(name) && !name.startsWith(".")
                        && name.getBytes(StandardCharsets.UTF_8).length <= 255) return name;
            }
        } catch (UnsupportedOperationException ignored) {
            // Some content providers only implement stream access.
        }
        return "shared-file";
    }

    private void openDirectory(String next) {
        path = next;
        cursor = "";
        entries.clear();
        entryAdapter.notifyDataSetChanged();
        toolbar.setSubtitle(location());
        more.setVisibility(View.GONE);
        up.setVisibility(path.isEmpty() ? View.GONE : View.VISIBLE);
        loadDirectory();
    }

    private void loadDirectory() {
        GuestApps apps = vm == null ? null : vm.applications();
        if (busy || apps == null) return;
        busy = true;
        setBrowseButtons(false);
        String folder = path;
        String after = cursor;
        setStatus(getString(R.string.vm_share_loading), true);
        transfers.execute(() -> {
            GuestFiles.Page page = null;
            try {
                page = new GuestFiles(apps).list(folder, after);
            } catch (IOException error) {
                Log.w("UbuntuVM", "Could not list Ubuntu files", error);
            }
            GuestFiles.Page loaded = page;
            runOnUiThread(() -> {
                if (!finishBrowseWork()) return;
                if (loaded == null) {
                    setStatus(getString(R.string.vm_share_list_failed), false);
                    more.setText(R.string.vm_guest_apps_retry);
                    more.setVisibility(View.VISIBLE);
                    return;
                }
                for (GuestFiles.Entry entry : loaded.entries()) {
                    entries.add(entry);
                    cursor = entry.name();
                }
                entryAdapter.notifyDataSetChanged();
                toolbar.setSubtitle(location());
                setStatus(entries.isEmpty() ? getString(R.string.vm_share_empty, location()) : "", false);
                more.setText(R.string.vm_share_more);
                more.setVisibility(loaded.hasMore() ? View.VISIBLE : View.GONE);
            });
        });
    }

    private void select(GuestFiles.Entry entry) {
        GuestApps apps = vm == null ? null : vm.applications();
        if (busy || apps == null) return;
        String selected = path.isEmpty() ? entry.name() : path + "/" + entry.name();
        if (entry.directory()) {
            openDirectory(selected);
            return;
        }
        busy = true;
        setBrowseButtons(false);
        setStatus(getString(R.string.vm_share_copying), true);
        transfers.execute(() -> {
            File file = null;
            try {
                file = SharedFileProvider.prepare(this, entry.name());
                try (OutputStream output = new BufferedOutputStream(Files.newOutputStream(file.toPath()))) {
                    new GuestFiles(apps).receive(selected, output);
                }
            } catch (IOException | RuntimeException error) {
                Log.w("UbuntuVM", "Could not share the Ubuntu file", error);
                if (file != null) {
                    file.delete();
                    file.getParentFile().delete();
                    file = null;
                }
            }
            File shared = file;
            runOnUiThread(() -> {
                if (!finishBrowseWork()) return;
                setStatus("", false);
                if (shared == null) Toast.makeText(this, R.string.vm_share_failed, Toast.LENGTH_LONG).show();
                else share(shared);
            });
        });
    }

    private boolean finishBrowseWork() {
        if (isDestroyed() || isFinishing()) return false;
        busy = false;
        setBrowseButtons(true);
        if (phase == VmService.Phase.READY) return true;
        toolbar.setSubtitle(null);
        setStatus(getString(R.string.vm_share_guest_stopped), false);
        entries.clear();
        entryAdapter.notifyDataSetChanged();
        up.setVisibility(View.GONE);
        more.setVisibility(View.GONE);
        return false;
    }

    private String location() {
        return path.isEmpty() ? getString(R.string.vm_share_home) : "~/" + path;
    }

    private void setBrowseButtons(boolean enabled) {
        up.setEnabled(enabled);
        more.setEnabled(enabled);
    }

    private void share(File file) {
        Uri uri = SharedFileProvider.uri(this, file);
        Intent send = new Intent(Intent.ACTION_SEND).setType(SharedFileProvider.mimeType(file.getName()))
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(ClipData.newRawUri(file.getName(), uri));
        startActivity(Intent.createChooser(send, getText(R.string.vm_share_ubuntu)));
    }
}
