// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.net.Uri;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Visible-scope library view planner for MainActivity.render() and playLast().
 *
 * Preserves exact legacy folder/tree ordering, duplicate-basename tie breaking,
 * last-played resolution, and marker semantics while:
 * - Sorting only visible scope items when inside a folder or subfolder (never the whole library).
 * - Using O(N) per-folder min-rank extraction + O(K log K) folder sort for root folder/tree views
 *   instead of O(N log N) sorting of every hidden item across all folders.
 */
public final class LibraryPlanner {
    private LibraryPlanner() { }

    public interface FolderLabeler {
        String label(String folderPath);
    }

    public interface TreeRootResolver {
        String treeRoot(String contentParent);
    }

    public static final class FolderEntry {
        public final String path;
        public final String label;
        public final String description;
        public final int count;

        FolderEntry(String path, String label, String description, int count) {
            this.path = path;
            this.label = label;
            this.description = description;
            this.count = count;
        }
    }

    public static final class LastPlayedResolution {
        public final MediaItem scopedItem;
        public final Uri candidateUri;
        public final long badgeThreshold;

        LastPlayedResolution(MediaItem scopedItem, Uri candidateUri, long badgeThreshold) {
            this.scopedItem = scopedItem;
            this.candidateUri = candidateUri;
            this.badgeThreshold = badgeThreshold;
        }
    }

    public static final class Plan {
        public final List<FolderEntry> folders;
        public final List<MediaItem> items;
        public final LastPlayedResolution lastPlayed;

        Plan(List<FolderEntry> folders, List<MediaItem> items, LastPlayedResolution lastPlayed) {
            this.folders = folders;
            this.items = items;
            this.lastPlayed = lastPlayed;
        }
    }

    /** Compute visible scope without sorting or rebuilding UI rows (used by render and playLast). */
    public static List<MediaItem> visibleScope(List<MediaItem> media, DocumentFolders documentFolders,
                                               int libraryView, String folder, String query) {
        boolean hasQuery = query != null && !query.isEmpty();
        List<MediaItem> filtered = hasQuery ? MediaRepository.filter(media, query) : media;
        if (folder == null || hasQuery) return filtered;
        ArrayList<MediaItem> scope = new ArrayList<>();
        for (int i = 0; i < filtered.size(); i++) {
            MediaItem item = filtered.get(i);
            if (folder.equals(item.parent)
                || (libraryView == 1 && treeChild(folder, item.parent, documentFolders) != null)) {
                scope.add(item);
            }
        }
        return scope;
    }

    public static LastPlayedResolution resolveLastPlayed(List<MediaItem> scope,
                                                         MediaRepository.MarkerLookup markers,
                                                         boolean globalOverride,
                                                         Uri globalLastPlayedUri) {
        MediaItem scopedItem = MediaRepository.lastPlayedByMarkers(scope, markers);
        Uri candidate = scopedItem == null ? null : scopedItem.uri;
        if (globalOverride && globalLastPlayedUri != null) candidate = globalLastPlayedUri;
        PlaybackStateStore.MarkerState candidateState = candidate == null ? null : markers.marker(candidate);
        long threshold = candidateState == null ? Long.MIN_VALUE
            : LibraryMarkers.badgeThreshold(candidateState.lastWatchMs, candidateState.finishedMs);
        return new LastPlayedResolution(scopedItem, candidate, threshold);
    }

    public static String treeChild(String current, String parent, DocumentFolders documentFolders) {
        if (current == null || parent == null) return null;
        if (current.startsWith("content:") || parent.startsWith("content:")) {
            return documentFolders.child(current, parent);
        }
        int curLen = current.length();
        if (parent.length() <= curLen || !parent.startsWith(current)
            || parent.charAt(curLen) != File.separatorChar) {
            return null;
        }
        int slash = parent.indexOf(File.separatorChar, curLen + 1);
        return slash < 0 ? parent : parent.substring(0, slash);
    }

    private static final class Bucket {
        final String key;
        int count;
        MediaRepository.SortKey minKey;

        Bucket(String key, MediaRepository.SortKey firstKey) {
            this.key = key;
            this.count = 1;
            this.minKey = firstKey;
        }
    }

    private static int compareBucketsByMinKey(Bucket a, Bucket b, MediaRepository.Sort sort,
                                              boolean comparisonAscending, boolean hasMarkers) {
        int cmp = MediaRepository.compareSortKeys(a.minKey, b.minKey, sort, comparisonAscending, hasMarkers);
        if (cmp != 0) return cmp;
        return Integer.compare(a.minKey.originalIndex, b.minKey.originalIndex);
    }

    private static void sortBuckets(Bucket[] buckets, final MediaRepository.Sort sort,
                                    final boolean sortAscending, final boolean comparisonAscending,
                                    final boolean hasMarkers, final FolderLabeler labeler) {
        if (buckets.length <= 1) return;
        // First establish the exact encounter order produced by sorting items with compareSortKeys.
        Arrays.sort(buckets, new Comparator<Bucket>() {
            @Override public int compare(Bucket a, Bucket b) {
                return compareBucketsByMinKey(a, b, sort, comparisonAscending, hasMarkers);
            }
        });
        // For Sort.NAME, folder rows are then stably sorted by natural folder label (matching MainActivity.sortFolderRows).
        if (sort == MediaRepository.Sort.NAME) {
            final Map<String, String> labelCache = new HashMap<>(buckets.length * 2);
            for (int i = 0; i < buckets.length; i++) {
                labelCache.put(buckets[i].key, labeler.label(buckets[i].key));
            }
            Arrays.sort(buckets, new Comparator<Bucket>() {
                @Override public int compare(Bucket a, Bucket b) {
                    int v = MediaRepository.naturalCompare(labelCache.get(a.key), labelCache.get(b.key));
                    return sortAscending ? v : -v;
                }
            });
        }
    }

    public static Plan plan(List<MediaItem> media,
                            DocumentFolders documentFolders,
                            int libraryView,
                            String folder,
                            String query,
                            MediaRepository.Sort sort,
                            boolean sortAscending,
                            boolean comparisonAscending,
                            MediaRepository.MarkerLookup markers,
                            boolean globalOverride,
                            Uri globalLastPlayedUri,
                            int newDays,
                            long now,
                            FolderLabeler labeler,
                            TreeRootResolver treeRootResolver) {
        List<MediaItem> scope = visibleScope(media, documentFolders, libraryView, folder, query);
        return planFromScope(scope, documentFolders, libraryView, folder, query,
            sort, sortAscending, comparisonAscending, markers,
            globalOverride, globalLastPlayedUri, newDays, now, labeler, treeRootResolver);
    }

    public static Plan planFromScope(List<MediaItem> scope,
                                     DocumentFolders documentFolders,
                                     int libraryView,
                                     String folder,
                                     String query,
                                     MediaRepository.Sort sort,
                                     boolean sortAscending,
                                     boolean comparisonAscending,
                                     MediaRepository.MarkerLookup markers,
                                     boolean globalOverride,
                                     Uri globalLastPlayedUri,
                                     int newDays,
                                     long now,
                                     FolderLabeler labeler,
                                     TreeRootResolver treeRootResolver) {
        boolean hasQuery = query != null && !query.isEmpty();
        LastPlayedResolution lastPlayed = resolveLastPlayed(scope, markers, globalOverride, globalLastPlayedUri);
        long threshold = lastPlayed.badgeThreshold;
        boolean hasMarkers = markers != null;

        // 1. Tree view (libraryView == 1, no search query): operate strictly on visible scope!
        if (libraryView == 1 && !hasQuery) {
            ArrayList<String> parents = new ArrayList<>(scope.size());
            for (int i = 0; i < scope.size(); i++) parents.add(scope.get(i).parent);
            FilesystemFolders fs = new FilesystemFolders(parents);
            String commonParent = fs.commonParent();

            Map<String, Bucket> bucketMap = new HashMap<>();
            ArrayList<MediaItem> direct = new ArrayList<>();
            for (int i = 0; i < scope.size(); i++) {
                MediaItem item = scope.get(i);
                String bucketKey;
                if (folder == null) {
                    if (item.parent.startsWith("content:")) {
                        bucketKey = treeRootResolver.treeRoot(item.parent);
                    } else if (commonParent != null) {
                        if (item.parent.equals(commonParent)) {
                            direct.add(item);
                            continue;
                        }
                        bucketKey = treeChild(commonParent, item.parent, documentFolders);
                    } else {
                        bucketKey = item.parent;
                    }
                } else {
                    if (item.parent.equals(folder)) {
                        direct.add(item);
                        continue;
                    }
                    bucketKey = treeChild(folder, item.parent, documentFolders);
                }
                if (bucketKey == null) continue;
                MediaRepository.SortKey key = MediaRepository.makeSortKey(
                        item, i, sort, markers, newDays, now, threshold);
                Bucket b = bucketMap.get(bucketKey);
                if (b == null) {
                    bucketMap.put(bucketKey, new Bucket(bucketKey, key));
                } else {
                    b.count++;
                    if (MediaRepository.compareSortKeys(key, b.minKey, sort, comparisonAscending, hasMarkers) < 0) {
                        b.minKey = key;
                    }
                }
            }
            Bucket[] buckets = bucketMap.values().toArray(new Bucket[0]);
            sortBuckets(buckets, sort, sortAscending, comparisonAscending, hasMarkers, labeler);
            ArrayList<FolderEntry> folderRows = new ArrayList<>(buckets.length);
            for (Bucket b : buckets) {
                String desc = b.key.startsWith("/") ? fs.description(b.key, true) : (b.count + " videos");
                folderRows.add(new FolderEntry(b.key, labeler.label(b.key), desc, b.count));
            }
            MediaRepository.sortByMarkers(direct, sort, comparisonAscending, markers, newDays, now, threshold);
            return new Plan(folderRows, direct, lastPlayed);
        }

        // 2. Root All-Folders view (folder == null, libraryView == 0, no search query): O(N) min-rank + O(K log K)!
        if (folder == null && libraryView == 0 && !hasQuery) {
            Map<String, Bucket> bucketMap = new HashMap<>();
            for (int i = 0; i < scope.size(); i++) {
                MediaItem item = scope.get(i);
                MediaRepository.SortKey key = MediaRepository.makeSortKey(
                        item, i, sort, markers, newDays, now, threshold);
                Bucket b = bucketMap.get(item.parent);
                if (b == null) {
                    bucketMap.put(item.parent, new Bucket(item.parent, key));
                } else {
                    b.count++;
                    if (MediaRepository.compareSortKeys(key, b.minKey, sort, comparisonAscending, hasMarkers) < 0) {
                        b.minKey = key;
                    }
                }
            }
            Bucket[] buckets = bucketMap.values().toArray(new Bucket[0]);
            sortBuckets(buckets, sort, sortAscending, comparisonAscending, hasMarkers, labeler);
            ArrayList<FolderEntry> folderRows = new ArrayList<>(buckets.length);
            for (Bucket b : buckets) {
                String desc = b.count + (b.count == 1 ? " video" : " videos");
                folderRows.add(new FolderEntry(b.key, labeler.label(b.key), desc, b.count));
            }
            return new Plan(folderRows, Collections.<MediaItem>emptyList(), lastPlayed);
        }

        // 3. Inside a folder (libraryView == 0, folder != null), Files view (libraryView == 2), or Search:
        //    Sort strictly the visible scope items!
        ArrayList<MediaItem> visibleItems = new ArrayList<>(scope);
        MediaRepository.sortByMarkers(visibleItems, sort, comparisonAscending, markers, newDays, now, threshold);
        return new Plan(Collections.<FolderEntry>emptyList(), visibleItems, lastPlayed);
    }
}
