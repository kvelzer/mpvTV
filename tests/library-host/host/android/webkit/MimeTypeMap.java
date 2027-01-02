// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package android.webkit;

public final class MimeTypeMap {
    private static final MimeTypeMap INSTANCE = new MimeTypeMap();
    public static MimeTypeMap getSingleton() { return INSTANCE; }
    public String getMimeTypeFromExtension(String extension) {
        if ("mp4".equals(extension)) return "video/mp4";
        if ("mkv".equals(extension)) return "video/x-matroska";
        if ("webm".equals(extension)) return "video/webm";
        return null;
    }
}
