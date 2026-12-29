// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.io.File;
import java.util.*;

/** Folder presentation derived only from the discovered filesystem snapshot. */
public final class FilesystemFolders {
    private static final class Counts {
        int direct;
        final Set<String> children = new HashSet<>();
    }
    private final Map<String, Counts> folders = new HashMap<>();
    private String commonParent;

    public FilesystemFolders(Collection<String> mediaParents) {
        for (String parent : mediaParents) {
            // Provider IDs and synthetic parents are not filesystem paths.
            if (parent == null || !parent.startsWith("/")) continue;
            counts(parent).direct++;
            if (commonParent == null) commonParent = parent;
            while (!contains(commonParent, parent)) commonParent = new File(commonParent).getParent();
            String child = parent, ancestor;
            while ((ancestor = new File(child).getParent()) != null) {
                counts(ancestor).children.add(child);
                child = ancestor;
            }
        }
    }
    private Counts counts(String path) {
        Counts value = folders.get(path);
        if (value == null) { value = new Counts(); folders.put(path, value); }
        return value;
    }
    private static boolean contains(String parent, String path) {
        return parent.equals(path) || path.startsWith(parent.endsWith("/") ? parent : parent + "/");
    }
    public String commonParent() { return commonParent; }
    public int directVideos(String path) { Counts value = folders.get(path); return value == null ? 0 : value.direct; }
    public int childFolders(String path) { Counts value = folders.get(path); return value == null ? 0 : value.children.size(); }
    public String description(String path, boolean nested) {
        int videos = directVideos(path), children = nested ? childFolders(path) : 0;
        String value = videos > 0 || children == 0 ? videos + (videos == 1 ? " video" : " videos") : "";
        if (children > 0) value += (value.isEmpty() ? "" : ", ") + children + (children == 1 ? " folder" : " folders");
        return value;
    }
}
