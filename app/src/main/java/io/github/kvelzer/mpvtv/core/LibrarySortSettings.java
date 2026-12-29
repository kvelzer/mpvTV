// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.SharedPreferences;

/** Independently authored per-choice sort direction, including development-state migration. */
public final class LibrarySortSettings {
    private final SharedPreferences preferences;
    public LibrarySortSettings(SharedPreferences preferences) {
        this.preferences = preferences;
        if (preferences.contains("sort_ascending")) {
            String key = directionKey(selected());
            SharedPreferences.Editor editor = preferences.edit();
            if (!preferences.contains(key))
                editor.putBoolean(key, preferences.getBoolean("sort_ascending", true));
            editor.remove("sort_ascending").apply();
        }
    }
    public MediaRepository.Sort selected() {
        try { return MediaRepository.Sort.valueOf(preferences.getString("sort", "NAME")); }
        catch (IllegalArgumentException invalid) { return MediaRepository.Sort.NAME; }
    }
    public void select(MediaRepository.Sort sort) { preferences.edit().putString("sort", sort.name()).apply(); }
    public boolean ascending(MediaRepository.Sort sort) {
        return preferences.getBoolean(directionKey(sort), defaultAscending(sort));
    }
    /** Path sort reverses a positive base key against a descending default. */
    public boolean comparisonAscending(MediaRepository.Sort sort) {
        boolean direction=ascending(sort);
        return sort==MediaRepository.Sort.FOLDER?!direction:direction;
    }
    public void reverse() {
        MediaRepository.Sort sort = selected();
        preferences.edit().putBoolean(directionKey(sort), !ascending(sort)).apply();
    }
    private static String directionKey(MediaRepository.Sort sort) { return "sort_ascending." + sort.name(); }
    private static boolean defaultAscending(MediaRepository.Sort sort) {
        return sort == MediaRepository.Sort.NAME || sort == MediaRepository.Sort.WATCH_STATE
            || sort == MediaRepository.Sort.TYPE;
    }
}
