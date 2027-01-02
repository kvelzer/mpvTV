// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.util.ArrayList;
import java.util.List;

/** Pure menu-entry policy for MainActivity's toolbar and selection menu. */
public final class LibraryMenuEntries {
    private static final String[] DEFAULT_CHOICES = {
        "Refresh", "View", "Sort", "Fields", "Search history", "Network shares",
        "Open URL", "Open video", "Choose folder", "All file access", "Settings",
        "Play last", "Playback history"
    };
    private static final String[] PLAYABLE_FOLDER_CHOICES = {
        "Play", "Play with decoder", "Select all", "Share", "Hide folder",
        "Properties", "Clear selection"
    };
    private static final String[] MINIMAL_SELECTION_CHOICES = {
        "Select all", "Clear selection"
    };
    private static final String[] MEDIA_SELECTION_CHOICES = {
        "Play", "Play with decoder", "Select all", "Mark as\u2026", "Rename",
        "Delete", "Move", "Copy", "Share", "Rebuild thumbnail", "Properties",
        "Clear selection"
    };

    public static final class Entry {
        public final String title;
        public final boolean enabled;

        public Entry(String title, boolean enabled) {
            this.title = title;
            this.enabled = enabled;
        }
    }

    private LibraryMenuEntries() { }

    public static List<Entry> build(
            boolean selectionMode,
            boolean hasSelectedFolders,
            boolean hasSelectedMedia,
            boolean canPlaySelection,
            boolean canRenameFolder,
            boolean canDeleteFolder,
            boolean canTransferFolder,
            boolean recoveryNeeded,
            int sdkInt) {
        String[] choices = !selectionMode
                ? DEFAULT_CHOICES
                : hasSelectedFolders
                        ? (canPlaySelection ? PLAYABLE_FOLDER_CHOICES : MINIMAL_SELECTION_CHOICES)
                        : (!hasSelectedMedia ? MINIMAL_SELECTION_CHOICES : MEDIA_SELECTION_CHOICES);
        ArrayList<Entry> out = new ArrayList<>(choices.length + 7);
        if (hasSelectedFolders) {
            out.add(new Entry("Rename folder", canRenameFolder));
            out.add(new Entry("Delete folder", canDeleteFolder));
            out.add(new Entry("Copy folder", canTransferFolder));
            out.add(new Entry("Move folder", canTransferFolder));
        }
        if (recoveryNeeded) {
            out.add(new Entry("Folder recovery details", true));
            out.add(new Entry("Retry folder recovery", true));
        }
        for (String value : choices) {
            out.add(new Entry(value, true));
            if ("Choose folder".equals(value) && sdkInt >= 23) {
                out.add(new Entry("Video access", true));
            }
        }
        return out;
    }
}
