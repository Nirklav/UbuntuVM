package dev.ubuntuvm.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class SharedFileProvider extends ContentProvider {
    static final String AUTHORITY_SUFFIX = ".shared-files";

    static File prepare(Context context, String name) throws IOException {
        File root = directory(context);
        Files.createDirectories(root.toPath());
        File[] expired = root.listFiles(folder ->
                System.currentTimeMillis() - folder.lastModified() > TimeUnit.DAYS.toMillis(1));
        if (expired != null) {
            for (File folder : expired) {
                File[] children = folder.listFiles();
                if (children != null) for (File child : children) child.delete();
                folder.delete();
            }
        }
        File folder = new File(root, UUID.randomUUID().toString());
        Files.createDirectory(folder.toPath());
        return new File(folder, name);
    }

    static Uri uri(Context context, File file) {
        return new Uri.Builder().scheme("content").authority(context.getPackageName() + AUTHORITY_SUFFIX)
                .appendPath(file.getParentFile().getName()).appendPath(file.getName()).build();
    }

    static String mimeType(String name) {
        int dot = name.lastIndexOf('.');
        String type = dot < 0 ? null : MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
        return type == null ? "application/octet-stream" : type;
    }

    private static File directory(Context context) {
        return new File(context.getCacheDir(), "guest-share");
    }

    private File resolve(Uri uri) {
        List<String> path = uri.getPathSegments();
        if (path.size() != 2 || !path.get(0).matches("[0-9a-f-]{36}") || !GuestFiles.validName(path.get(1))) {
            throw new IllegalArgumentException("Invalid UbuntuVM share URI.");
        }
        return new File(new File(directory(getContext()), path.get(0)), path.get(1));
    }

    @Override public boolean onCreate() { return true; }

    @Override public String getType(Uri uri) { return mimeType(resolve(uri).getName()); }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        File file = resolve(uri);
        String[] columns = projection == null
                ? new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE } : projection;
        MatrixCursor result = new MatrixCursor(columns, 1);
        if (file.isFile()) {
            Object[] values = new Object[columns.length];
            for (int i = 0; i < columns.length; i++) {
                if (OpenableColumns.DISPLAY_NAME.equals(columns[i])) values[i] = file.getName();
                if (OpenableColumns.SIZE.equals(columns[i])) values[i] = file.length();
            }
            result.addRow(values);
        }
        return result;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("Read-only share.");
        File file = resolve(uri);
        if (!file.isFile()) throw new FileNotFoundException(file.getName());
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
}
