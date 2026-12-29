// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.net.Uri;
import android.os.Bundle;
import java.io.File;

/** URI is the playback/storage identity; file is optional and never inferred from content URIs. */
public final class MediaItem {
    public final Uri uri;
    public final String name, mimeType, parent;
    public final long size, modifiedMs, durationMs;
    public final int width, height;
    public final float frameRate;
    public final File file;

    public MediaItem(Uri uri, String name, String mimeType, String parent, long size,
                     long modifiedMs, long durationMs, int width, int height, File file) {
        this(uri, name, mimeType, parent, size, modifiedMs, durationMs, width, height, 0, file);
    }
    public MediaItem(Uri uri, String name, String mimeType, String parent, long size,
                     long modifiedMs, long durationMs, int width, int height, float frameRate, File file) {
        if (uri == null) throw new IllegalArgumentException("URI required");
        this.uri = uri;
        String label = name == null ? uri.getLastPathSegment() : name;
        this.name = label == null ? "Media" : label;
        this.mimeType = mimeType == null ? "video/*" : mimeType;
        this.parent = parent == null ? "Media" : parent;
        this.size = Math.max(0, size);
        this.modifiedMs = Math.max(0, modifiedMs);
        this.durationMs = Math.max(0, durationMs);
        this.width = Math.max(0, width);
        this.height = Math.max(0, height);
        this.frameRate = Float.isNaN(frameRate) || Float.isInfinite(frameRate) ? 0 : Math.max(0, frameRate);
        this.file = file;
    }

    @Override public boolean equals(Object other) {
        return other instanceof MediaItem && uri.equals(((MediaItem) other).uri);
    }
    @Override public int hashCode() { return uri.hashCode(); }
    @Override public String toString() { return name; }
    /** Preserve trusted scan context across our picker/Activity recreation; never infer file from URI. */
    public Bundle toBundle() {
        Bundle data=new Bundle();data.putString("uri",uri.toString());data.putString("name",name);
        data.putString("mime",mimeType);data.putString("parent",parent);data.putLong("size",size);
        data.putLong("modified",modifiedMs);data.putLong("duration",durationMs);data.putInt("width",width);
        data.putInt("height",height);data.putFloat("fps",frameRate);
        if(file!=null)data.putString("file",file.getPath());return data;
    }
    public static MediaItem fromBundle(Bundle data) {
        if(data==null || data.getString("uri")==null)throw new IllegalArgumentException("Saved media URI required");
        String path=data.getString("file");
        return new MediaItem(Uri.parse(data.getString("uri")),data.getString("name"),data.getString("mime"),
            data.getString("parent"),data.getLong("size"),data.getLong("modified"),data.getLong("duration"),
            data.getInt("width"),data.getInt("height"),data.getFloat("fps"),path==null?null:new File(path));
    }
}
