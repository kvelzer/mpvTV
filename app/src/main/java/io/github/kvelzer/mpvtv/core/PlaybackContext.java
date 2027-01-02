// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import java.util.ArrayList;
import java.util.List;

/** Compact scan hints carried between players. Provider membership remains authoritative. */
public final class PlaybackContext {
    public static final int MAX_QUEUE_SIZE = 500;
    private final Bundle parents = new Bundle();
    private final ArrayList<String> queue = new ArrayList<>();

    public List<String> items() {
        return java.util.Collections.unmodifiableList(new ArrayList<>(queue));
    }

    public int queueSize() {
        return queue.size();
    }

    public String queueItem(int index) {
        return queue.get(index);
    }

    /** Zero-allocation order-sensitive signature matching PlaybackServicePolicy.queueSignature(). */
    public int queueSignature() {
        int n = queue.size();
        if (n == 0) return 0;
        int h = n;
        for (int i = 0; i < n; i++) {
            String item = queue.get(i);
            h = 31 * h + (item == null ? 0 : item.hashCode());
        }
        return h;
    }

    public void setQueue(List<String> items) {
        queue.clear();
        if (items == null) return;
        for (int i = 0; i < items.size() && queue.size() < MAX_QUEUE_SIZE; i++) {
            String item = items.get(i);
            if (item != null && !item.isEmpty()) queue.add(item);
        }
    }

    public boolean moveItem(int from, int to) {
        if (from < 0 || from >= queue.size() || to < 0 || to >= queue.size() || from == to) return false;
        String item = queue.remove(from);
        queue.add(to, item);
        return true;
    }

    public boolean removeItem(int index) {
        if (index < 0 || index >= queue.size()) return false;
        queue.remove(index);
        return true;
    }

    public static PlaybackContext fromMedia(List<MediaItem> media, ArrayList<String> queue) {
        return fromMedia(media, queue, null);
    }

    public static PlaybackContext fromMedia(List<MediaItem> media, ArrayList<String> queue, Uri current) {
        PlaybackContext result = new PlaybackContext();
        if (queue != null) result.queue.addAll(queue);
        for (MediaItem item : media)
            if ((result.queue.contains(item.uri.toString()) || item.uri.equals(current)) && item.parent.startsWith("content:"))
                result.parents.putString(item.uri.toString(), item.parent);
        return result;
    }

    public void accept(Intent intent, Uri current) {
        ArrayList<String> supplied = intent.getStringArrayListExtra("queue");
        if (supplied != null) { setQueue(supplied); }
        Bundle hints = intent.getBundleExtra("queue_parent_contexts");
        if (hints != null) for (String key : hints.keySet()) {
            if (!queue.contains(key) && !current.toString().equals(key)) continue;
            Object value = hints.get(key);
            if (value instanceof String && ((String) value).startsWith("content:"))
                parents.putString(key, (String) value);
        }
        Bundle descriptor = intent.getBundleExtra("media_context");
        if (descriptor != null && current.toString().equals(descriptor.getString("uri"))) {
            String parent = descriptor.getString("parent");
            if (parent != null && parent.startsWith("content:")) parents.putString(current.toString(), parent);
        }
    }

    public Intent apply(Intent intent, Uri target) {
        intent.putStringArrayListExtra("queue", new ArrayList<>(queue));
        intent.putExtra("queue_parent_contexts", new Bundle(parents));
        intent.removeExtra("media_context");
        String parent = parents.getString(target.toString());
        if (parent != null) {
            Bundle descriptor = new Bundle();
            descriptor.putString("uri", target.toString()); descriptor.putString("parent", parent);
            intent.putExtra("media_context", descriptor);
        }
        return intent;
    }

    /** Resolve the same queue transition for on-screen and global transport controls. */
    public Uri adjacent(Uri current, int direction, String repeat) {
        if (current == null || queue.size() < 2) return null;
        int index = queue.indexOf(current.toString()), target = index + direction;
        if ("shuffle".equals(repeat)) target = new java.util.Random().nextInt(queue.size());
        if (target < 0 || target >= queue.size()) {
            if (!"all".equals(repeat)) return null;
            target = (target + queue.size()) % queue.size();
        }
        return Uri.parse(queue.get(target));
    }

    public String verifiedParent(Context context, Uri media) {
        String hint = parents.getString(media.toString());
        if (hint == null || !"content".equals(media.getScheme())) return "Media";
        try {
            Uri directory = Uri.parse(hint);
            if (!media.getAuthority().equals(directory.getAuthority()) ||
                !DocumentsContract.isDocumentUri(context, directory) ||
                !DocumentsContract.isDocumentUri(context, media)) return "Media";
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(directory, DocumentsContract.getDocumentId(directory));
            String id = DocumentsContract.getDocumentId(media);
            try (Cursor cursor = context.getContentResolver().query(children,
                    new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID}, null, null, null)) {
                if (cursor != null) while (cursor.moveToNext())
                    if (id.equals(cursor.getString(0))) return hint;
            }
        } catch (RuntimeException unavailable) { /* Explicit subtitle selection remains available. */ }
        return "Media";
    }
}
