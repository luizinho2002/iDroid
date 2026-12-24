// SPDX-License-Identifier: GPL-3.0-or-later

package com.idroid.hybrid.store;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.List;

/**
 * Read-only content provider for catalogs and IPAs downloaded by the hybrid store. Files live
 * in {@code files/hybrid-ipa/} and are served as {@code content://dev.idroid.panel.hybridipa/<name>}
 * so {@code InstallActivity} can read them through a granted URI permission and hand them to
 * the guest installer.
 */
public final class HybridIpaFileProvider extends ContentProvider {
    public static final String AUTHORITY = "dev.idroid.panel.hybridipa";
    private static final String DIR_NAME = "hybrid-ipa";

    /** Directory shared with {@link IpaDownloadManager}; created on demand. */
    public static File baseDir(Context context) {
        File dir = new File(context.getApplicationContext().getFilesDir(), DIR_NAME);
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    /** Content URI for a downloaded IPA. */
    public static Uri uriFor(Context context, File file) {
        return new Uri.Builder().scheme("content").authority(AUTHORITY)
                .appendPath(file.getName()).build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    private File fileFor(Uri uri) throws FileNotFoundException {
        Context context = getContext();
        if (context == null || uri == null || !AUTHORITY.equals(uri.getAuthority()))
            throw new FileNotFoundException("unknown authority");
        List<String> segments = uri.getPathSegments();
        if (segments == null || segments.size() != 1)
            throw new FileNotFoundException("bad path " + uri);
        String name = segments.get(0);
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0)
            throw new FileNotFoundException("bad name");
        File base = baseDir(context);
        File file = new File(base, name);
        try {
            String basePath = base.getCanonicalPath();
            String filePath = file.getCanonicalPath();
            if (!filePath.startsWith(basePath + File.separator))
                throw new FileNotFoundException("outside store directory");
        } catch (IOException e) {
            throw new FileNotFoundException("cannot resolve file");
        }
        return file;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
                        String sortOrder) {
        File file;
        try {
            file = fileFor(uri);
        } catch (FileNotFoundException e) {
            return null;
        }
        if (!file.isFile()) return null;
        String[] columns = projection;
        if (columns == null) columns = new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(columns, 1);
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String column : columns) {
            if (OpenableColumns.DISPLAY_NAME.equals(column)) row.add(file.getName());
            else if (OpenableColumns.SIZE.equals(column)) row.add(file.length());
            else row.add(null);
        }
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        try {
            File file = fileFor(uri);
            if (file.isFile()) {
                String name = file.getName().toLowerCase(java.util.Locale.ROOT);
                if (name.endsWith(".ipa") || name.endsWith(".tipa"))
                    return "application/x-ios-app";
                if (name.endsWith(".json")) return "application/json";
                return "application/octet-stream";
            }
        } catch (FileNotFoundException ignored) {
        }
        return null;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new SecurityException("read-only provider");
        File file = fileFor(uri);
        if (!file.isFile()) throw new FileNotFoundException(uri.toString());
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read-only provider");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only provider");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only provider");
    }
}
