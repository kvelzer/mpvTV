// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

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
import java.util.UUID;

/** Register non-exported, grantUriPermissions=true at applicationId + ".share". */
public final class SharedMediaProvider extends ContentProvider {
    private static final String REGISTRY = "shared-media";
    public static Uri register(Context context, File file) throws IOException {
        if (!file.isFile() || !file.canRead()) throw new IOException("Shared file is unavailable");
        String token = UUID.randomUUID().toString();
        android.content.SharedPreferences registry = context.getSharedPreferences(REGISTRY, Context.MODE_PRIVATE);
        android.content.SharedPreferences.Editor editor = registry.edit();
        long now = System.currentTimeMillis();
        for (String key : registry.getAll().keySet()) if (key.startsWith("time:")) {
            long time = registry.getLong(key, 0);
            if (time + 7L * 24 * 60 * 60 * 1000 < now) { editor.remove(key); editor.remove(key.substring(5)); }
        }
        if (!editor.putString(token, file.getCanonicalPath()).putLong("time:" + token, now).commit()) throw new IOException("Cannot register shared file");
        return new Uri.Builder().scheme("content").authority(context.getPackageName() + ".share").appendPath(token).build();
    }
    private File resolve(Uri uri) throws FileNotFoundException {
        if (!uri.getAuthority().equals(getContext().getPackageName() + ".share") || uri.getPathSegments().size() != 1)
            throw new FileNotFoundException("Unknown shared file");
        String path = getContext().getSharedPreferences(REGISTRY, Context.MODE_PRIVATE).getString(uri.getLastPathSegment(), null);
        if (path == null) throw new FileNotFoundException("Unknown shared file");
        File file = new File(path);
        if (!file.isFile()) throw new FileNotFoundException("Shared file no longer exists");
        return file;
    }
    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) {
        try {
            String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(SubtitleRepository.extension(resolve(uri).getName()));
            return mime == null ? "application/octet-stream" : mime;
        } catch (FileNotFoundException e) { return "application/octet-stream"; }
    }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("Read-only shared file");
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        try {
            File file = resolve(uri);
            String[] columns = projection == null ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
            MatrixCursor result = new MatrixCursor(columns);
            Object[] values = new Object[columns.length];
            for (int i = 0; i < columns.length; i++) {
                if (OpenableColumns.DISPLAY_NAME.equals(columns[i])) values[i] = file.getName();
                else if (OpenableColumns.SIZE.equals(columns[i])) values[i] = file.length();
            }
            result.addRow(values); return result;
        } catch (FileNotFoundException e) { return null; }
    }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException("Read-only provider"); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { throw new UnsupportedOperationException("Read-only provider"); }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { throw new UnsupportedOperationException("Read-only provider"); }
}
