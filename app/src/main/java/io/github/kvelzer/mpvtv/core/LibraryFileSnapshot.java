// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.provider.MediaStore;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.File;
import java.util.regex.Pattern;

/** Stat-backed library headers, separate from metadata reader descriptor proof. */
public final class LibraryFileSnapshot {
    private static final Pattern MEDIA_STORE_VIDEO_PATTERN =
        Pattern.compile("/(external|external_primary)/video/media/[1-9][0-9]*");
    public final String path;
    public final long size, modifiedMs;
    private final long device, inode, modifiedSeconds;

    private LibraryFileSnapshot(File file, StructStat stat) {
        path = file.getPath(); size = stat.st_size;
        modifiedSeconds = stat.st_mtime;
        modifiedMs = modifiedSeconds > 0 ? Math.min(Long.MAX_VALUE / 1000, modifiedSeconds) * 1000 : 0;
        device = stat.st_dev; inode = stat.st_ino;
    }

    public boolean sameObservation(LibraryFileSnapshot other) {
        return other != null && path.equals(other.path) && size == other.size
            && modifiedSeconds == other.modifiedSeconds && device == other.device && inode == other.inode;
    }

    static boolean mediaStoreVideo(Uri uri) {
        return "content".equals(uri.getScheme()) && "media".equals(uri.getAuthority())
            && uri.getQuery() == null && uri.getFragment() == null && uri.getPath() != null
            && MEDIA_STORE_VIDEO_PATTERN.matcher(uri.getPath()).matches();
    }

    boolean matchesMediaRow(String rowPath, String name, long bytes, long modified) throws java.io.IOException {
        return rowPath != null && name != null && new File(rowPath).getCanonicalPath().equals(path)
            && name.equals(new File(path).getName()) && bytes == size && modified == modifiedSeconds;
    }

    /** Only an existing scan alias of a file URI or the platform video index is eligible. */
    public static LibraryFileSnapshot observe(Context context, MediaItem item, Cancellation cancel) {
        if (item.file == null || cancel.isCancelled()) return null;
        boolean direct = "file".equals(item.uri.getScheme());
        if (!direct && !mediaStoreVideo(item.uri)) return null;
        try {
            cancel.check();
            File file = item.file.getCanonicalFile();
            if (direct && (item.uri.getPath() == null
                    || !new File(item.uri.getPath()).getCanonicalFile().equals(file))) return null;
            StructStat stat = Os.stat(file.getPath());
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size < 0) return null;
            LibraryFileSnapshot result = new LibraryFileSnapshot(file, stat);
            if (direct) return cancel.isCancelled() ? null : result;
            CancellationSignal signal = new CancellationSignal();
            String[] columns = {MediaStore.Video.Media.DATA, MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.SIZE, MediaStore.Video.Media.DATE_MODIFIED};
            try (Cancellation.Registration registration = cancel.onCancel(signal::cancel);
                 Cursor cursor = context.getContentResolver().query(item.uri, columns, null, null, null, signal)) {
                if (cursor == null || cursor.getCount() != 1 || !cursor.moveToFirst()) return null;
                for (int i = 0; i < columns.length; i++) if (cursor.isNull(i)) return null;
                return !cancel.isCancelled() && result.matchesMediaRow(cursor.getString(0), cursor.getString(1),
                    cursor.getLong(2), cursor.getLong(3)) ? result : null;
            }
        } catch (Exception unavailable) { return null; }
    }
}
