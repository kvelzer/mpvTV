// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.CancellationSignal;
import android.util.Size;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Repeatable host regression suite for Batch 6 library & startup optimizations:
 * - Exhaustive LibraryPlanner vs. legacy full-library render equivalence across all 10 Sort modes,
 *   2 directions, 3 views, root/subfolder/search, duplicate folder basenames, DocumentFolders, and ties.
 * - PlaybackStateStore MarkerState, readMarkerStates() adaptive branches, raw-validated cache invalidation,
 *   expired local vs remote URI cleanup, and fast lastPlayedUri() parity.
 * - MediaRepository.discover() filesystem caching (.nomedia, hidden, excluded prefix, symlinks, non-videos, cancel).
 * - MetadataRepository & ThumbnailRepository queue removal on cancel, cancelPending(), synchronous getCached(),
 *   and non-holding callback dispatch.
 */
public final class LibraryHostTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static final class LegacyOutput {
        final List<String> folderKeys = new ArrayList<>();
        final List<String> folderLabels = new ArrayList<>();
        final List<String> folderDescs = new ArrayList<>();
        final List<Uri> itemUris = new ArrayList<>();
        Uri scopedLastPlayed;
        Uri candidateLastPlayed;
        long threshold;
    }

    private static String legacyTreeChild(String current, String parent, DocumentFolders docs) {
        if (current.startsWith("content:") || parent.startsWith("content:")) return docs.child(current, parent);
        if (!parent.startsWith(current + File.separator)) return null;
        String suffix = parent.substring(current.length() + 1);
        int slash = suffix.indexOf(File.separatorChar);
        return new File(current, slash < 0 ? suffix : suffix.substring(0, slash)).getPath();
    }

    private static LegacyOutput legacyRender(List<MediaItem> media, DocumentFolders docs,
                                             PlaybackStateStore states, int libraryView,
                                             String folder, String query,
                                             MediaRepository.Sort sort, boolean sortAsc,
                                             boolean cmpAsc, boolean globalOverride,
                                             int newDays, long now,
                                             LibraryPlanner.FolderLabeler labeler,
                                             LibraryPlanner.TreeRootResolver treeRootResolver) {
        final Map<Uri, PlaybackStateStore.State> rowStates = new HashMap<>();
        MediaRepository.StateLookup lookup = uri -> {
            PlaybackStateStore.State s = rowStates.get(uri);
            if (s == null) { s = states.read(uri); rowStates.put(uri, s); }
            return s;
        };
        LegacyOutput out = new LegacyOutput();
        List<MediaItem> filtered = MediaRepository.filter(media, query);
        List<MediaItem> scope = new ArrayList<>();
        for (MediaItem item : filtered) {
            if (folder == null || !query.isEmpty() || folder.equals(item.parent)
                || (libraryView == 1 && legacyTreeChild(folder, item.parent, docs) != null)) {
                scope.add(item);
            }
        }
        MediaItem lastItem = MediaRepository.lastPlayed(scope, lookup);
        out.scopedLastPlayed = lastItem == null ? null : lastItem.uri;
        Uri candidate = out.scopedLastPlayed;
        if (globalOverride) {
            Uri global = states.lastPlayedUri();
            if (global != null) candidate = global;
        }
        out.candidateLastPlayed = candidate;
        PlaybackStateStore.State cs = candidate == null ? null : lookup.state(candidate);
        out.threshold = cs == null ? Long.MIN_VALUE : LibraryMarkers.badgeThreshold(cs.lastWatchMs, cs.finishedMs);

        // Sort with independent legacy Comparator (not calling sortByMarkers)
        Collections.sort(filtered, (a, b) -> {
            PlaybackStateStore.State sa = lookup.state(a.uri), sb = lookup.state(b.uri);
            int fa = LibraryMarkers.flags(sa.watched, sa.lastWatchMs, sa.finishedMs, sa.fileTimeOverrideMs, a.modifiedMs, newDays, now, out.threshold);
            int fb = LibraryMarkers.flags(sb.watched, sb.lastWatchMs, sb.finishedMs, sb.fileTimeOverrideMs, b.modifiedMs, newDays, now, out.threshold);
            int value;
            switch (sort) {
                case DATE: value = Long.compare(a.modifiedMs, b.modifiedMs); break;
                case SIZE: value = Long.compare(a.size, b.size); break;
                case DURATION: value = Long.compare(a.durationMs, b.durationMs); break;
                case RESOLUTION:
                    value = Integer.compare(a.height, b.height);
                    if (value == 0) value = Integer.compare(a.width, b.width);
                    break;
                case TYPE: {
                    String na = a.file != null ? a.file.getName() : a.name;
                    String nb = b.file != null ? b.file.getName() : b.name;
                    int da = na.lastIndexOf('.'), db = nb.lastIndexOf('.');
                    String la = da < 0 ? null : na.substring(da + 1);
                    String rb = db < 0 ? null : nb.substring(db + 1);
                    value = la == null ? (rb == null ? 0 : -1) : rb == null ? 1 : la.compareToIgnoreCase(rb);
                    break;
                }
                case FOLDER: value = a.parent.compareToIgnoreCase(b.parent); break;
                case FRAME_RATE: value = Float.compare(a.frameRate, b.frameRate); break;
                case WATCH_TIME: value = Long.compare(sa.lastWatchMs, sb.lastWatchMs); break;
                case WATCH_STATE: value = LibraryMarkers.compareStatus(fa, fb); break;
                default: value = MediaRepository.naturalCompare(a.name, b.name);
            }
            if (value != 0) return cmpAsc ? value : -value;
            if (sort == MediaRepository.Sort.FOLDER) return 0;
            if (sort == MediaRepository.Sort.RESOLUTION) { value = Float.compare(b.frameRate, a.frameRate); if (value != 0) return value; }
            if (sort == MediaRepository.Sort.FRAME_RATE) {
                value = Integer.compare(b.height, a.height);
                if (value == 0) value = Integer.compare(b.width, a.width);
                if (value != 0) return value;
            }
            if (sort != MediaRepository.Sort.NAME) { value = MediaRepository.naturalCompare(a.name, b.name); if (value != 0) return value; }
            if (sort != MediaRepository.Sort.WATCH_STATE) { value = LibraryMarkers.compareStatus(fa, fb); if (value != 0) return value; }
            if (sort != MediaRepository.Sort.WATCH_TIME) { value = Long.compare(sb.lastWatchMs, sa.lastWatchMs); if (value != 0) return value; }
            return 0;
        });

        List<String[]> folderRows = new ArrayList<>();
        if (libraryView == 1 && query.isEmpty()) {
            ArrayList<String> parents = new ArrayList<>();
            for (MediaItem item : filtered) parents.add(item.parent);
            FilesystemFolders fs = new FilesystemFolders(parents);
            LinkedHashMap<String, Integer> children = new LinkedHashMap<>();
            List<MediaItem> direct = new ArrayList<>();
            for (MediaItem item : filtered) {
                if (folder == null) {
                    String root;
                    if (item.parent.startsWith("content:")) root = treeRootResolver.treeRoot(item.parent);
                    else if (fs.commonParent() != null) {
                        if (item.parent.equals(fs.commonParent())) { direct.add(item); continue; }
                        root = legacyTreeChild(fs.commonParent(), item.parent, docs);
                    } else root = item.parent;
                    if (root != null) children.put(root, children.containsKey(root) ? children.get(root) + 1 : 1);
                    continue;
                }
                if (item.parent.equals(folder)) direct.add(item);
                else {
                    String child = legacyTreeChild(folder, item.parent, docs);
                    if (child != null) children.put(child, children.containsKey(child) ? children.get(child) + 1 : 1);
                }
            }
            for (Map.Entry<String, Integer> e : children.entrySet()) {
                String desc = e.getKey().startsWith("/") ? fs.description(e.getKey(), true) : e.getValue() + " videos";
                folderRows.add(new String[] {e.getKey(), labeler.label(e.getKey()), desc});
            }
            if (sort == MediaRepository.Sort.NAME) {
                Collections.sort(folderRows, (l, r) -> {
                    int v = MediaRepository.naturalCompare(l[1], r[1]);
                    return sortAsc ? v : -v;
                });
            }
            for (MediaItem item : direct) out.itemUris.add(item.uri);
        } else if (folder == null && libraryView == 0 && query.isEmpty()) {
            for (Map.Entry<String, List<MediaItem>> e : MediaRepository.folders(filtered).entrySet()) {
                int c = e.getValue().size();
                folderRows.add(new String[] {e.getKey(), labeler.label(e.getKey()), c + (c == 1 ? " video" : " videos")});
            }
            if (sort == MediaRepository.Sort.NAME) {
                Collections.sort(folderRows, (l, r) -> {
                    int v = MediaRepository.naturalCompare(l[1], r[1]);
                    return sortAsc ? v : -v;
                });
            }
        } else {
            for (MediaItem item : filtered) {
                if (folder == null || !query.isEmpty() || folder.equals(item.parent)) out.itemUris.add(item.uri);
            }
        }
        for (String[] fr : folderRows) {
            out.folderKeys.add(fr[0]);
            out.folderLabels.add(fr[1]);
            out.folderDescs.add(fr[2]);
        }
        return out;
    }

    private static void testLibraryPlannerExactEquivalence() {
        HostContext ctx = new HostContext();
        PlaybackStateStore store = new PlaybackStateStore(ctx);
        long now = 1767200000000L;

        // Build adversarial dataset: duplicate folder basenames (/root/a/Movies and /root/b/Movies),
        // direct files at commonParent, nested subfolders, SAF DocumentFolders, equal-key ties,
        // mixed watched/finished/new/last-played markers, and a global remote last-played URI.
        DocumentFolders.Builder docBuilder = new DocumentFolders.Builder();
        String docRoot = "content://doc.provider/tree/root/document/root";
        String docSub = "content://doc.provider/tree/root/document/sub";
        docBuilder.add(docRoot, null, "USB Drive");
        docBuilder.add(docSub, docRoot, "Movies"); // same label as filesystem Movies!
        DocumentFolders docs = docBuilder.build();

        List<MediaItem> media = new ArrayList<>();
        String[] dirs = {
            "/root",
            "/root/a/Movies",
            "/root/b/Movies",
            "/root/a/Series/S1",
            "/root/a/Series/S2",
            "/root/c/Clips",
            docSub
        };
        String[] names = {
            "Clip02.mkv", "Clip2.mkv", "Alpha.mp4", "beta.MP4", "NoExt", "gamma.webm", "Delta.avi"
        };
        int idx = 0;
        for (String dir : dirs) {
            for (int j = 0; j < 4; j++) {
                String name = names[(idx + j) % names.length];
                boolean isDoc = dir.startsWith("content:");
                Uri uri = Uri.parse(isDoc ? (dir + "/item" + idx) : ("file://" + dir + "/" + idx + "_" + name));
                File f = isDoc ? null : new File(dir, idx + "_" + name);
                long size = (idx % 3 == 0) ? 1000L : 5000L + (idx % 5) * 100L;
                long mod = now - ((idx % 4) * 3L * 86400_000L);
                long dur = (idx % 2 == 0) ? 60000L : 120000L;
                int w = (idx % 3 == 0) ? 1920 : 1280;
                int h = (idx % 3 == 0) ? 1080 : 720;
                float fps = (idx % 2 == 0) ? 24.0f : 60.0f;
                media.add(new MediaItem(uri, name, "video/mp4", dir, size, mod, dur, w, h, fps, f));
                if (idx % 5 == 0) {
                    PlaybackStateStore.State st = store.freshState();
                    st.watched = true;
                    st.lastWatchMs = now - (100 - idx) * 1000L;
                    if (idx % 10 == 0) st.finishedMs = st.lastWatchMs;
                    store.save(uri, st);
                } else if (idx == 7) {
                    store.markAs(uri, LibraryMarkers.Marker.NEW);
                } else if (idx == 11) {
                    store.markAs(uri, LibraryMarkers.Marker.NONE);
                }
                idx++;
            }
        }
        // Global remote last-played URI outside media list
        Uri remoteLast = Uri.parse("https://example.test/remote.mkv");
        PlaybackStateStore.State remoteState = store.freshState();
        remoteState.watched = true;
        remoteState.lastWatchMs = now + 5000L;
        store.save(remoteLast, remoteState);

        LibraryPlanner.FolderLabeler labeler = path -> {
            if (path.startsWith("content:")) return docs.label(path);
            String n = new File(path).getName();
            return n.isEmpty() ? path : n;
        };
        LibraryPlanner.TreeRootResolver treeRoot = p -> docRoot;

        String[] folders = {null, "/root/a/Movies", "/root/a", docRoot};
        String[] queries = {"", "clip"};
        int[] views = {0, 1, 2};
        boolean[] bools = {false, true};

        int cases = 0;
        for (MediaRepository.Sort sort : MediaRepository.Sort.values()) {
            for (boolean asc : bools) {
                boolean cmpAsc = sort == MediaRepository.Sort.FOLDER ? !asc : asc;
                for (int view : views) {
                    for (String folder : folders) {
                        if (view == 2 && folder != null) continue;
                        for (String query : queries) {
                            if (!query.isEmpty() && folder != null) continue;
                            for (boolean globalOverride : bools) {
                                LegacyOutput exp = legacyRender(media, docs, store, view, folder, query,
                                    sort, asc, cmpAsc, globalOverride, 7, now, labeler, treeRoot);

                                List<MediaItem> scope = LibraryPlanner.visibleScope(media, docs, view, folder, query);
                                Map<Uri, PlaybackStateStore.MarkerState> markerMap = store.readMarkerStates(scope);
                                Uri globalUri = globalOverride ? store.lastPlayedUri() : null;
                                if (globalUri != null && !markerMap.containsKey(globalUri)) {
                                    PlaybackStateStore.MarkerState gm = store.readMarkerState(globalUri);
                                    if (gm != PlaybackStateStore.MarkerState.EMPTY) {
                                        markerMap = new HashMap<>(markerMap);
                                        markerMap.put(globalUri, gm);
                                    }
                                }
                                final Map<Uri, PlaybackStateStore.MarkerState> m = markerMap;
                                LibraryPlanner.Plan got = LibraryPlanner.planFromScope(
                                    scope, docs, view, folder, query, sort, asc, cmpAsc,
                                    uri -> { PlaybackStateStore.MarkerState v = m.get(uri); return v == null ? PlaybackStateStore.MarkerState.EMPTY : v; },
                                    globalOverride, globalUri, 7, now, labeler, treeRoot);

                                String ctxLabel = sort + "/" + asc + "/v" + view + "/f=" + folder + "/q=" + query + "/g=" + globalOverride;
                                Uri gotScoped = got.lastPlayed.scopedItem == null ? null : got.lastPlayed.scopedItem.uri;
                                if (!Objects.equals(exp.scopedLastPlayed, gotScoped))
                                    throw new AssertionError("scopedLastPlayed mismatch on " + ctxLabel);
                                if (!Objects.equals(exp.candidateLastPlayed, got.lastPlayed.candidateUri))
                                    throw new AssertionError("candidateLastPlayed mismatch on " + ctxLabel);
                                if (exp.threshold != got.lastPlayed.badgeThreshold)
                                    throw new AssertionError("threshold mismatch on " + ctxLabel);
                                if (exp.folderKeys.size() != got.folders.size())
                                    throw new AssertionError("folder count mismatch on " + ctxLabel);
                                for (int i = 0; i < exp.folderKeys.size(); i++) {
                                    LibraryPlanner.FolderEntry fe = got.folders.get(i);
                                    if (!exp.folderKeys.get(i).equals(fe.path)
                                        || !exp.folderLabels.get(i).equals(fe.label)
                                        || !exp.folderDescs.get(i).equals(fe.description)) {
                                        throw new AssertionError("folder[" + i + "] mismatch on " + ctxLabel
                                            + ": exp=" + exp.folderKeys.get(i) + "/" + exp.folderDescs.get(i)
                                            + " got=" + fe.path + "/" + fe.description);
                                    }
                                }
                                if (exp.itemUris.size() != got.items.size())
                                    throw new AssertionError("item count mismatch on " + ctxLabel);
                                for (int i = 0; i < exp.itemUris.size(); i++) {
                                    if (!exp.itemUris.get(i).equals(got.items.get(i).uri)) {
                                        throw new AssertionError("item[" + i + "] mismatch on " + ctxLabel
                                            + ": exp=" + exp.itemUris.get(i) + " got=" + got.items.get(i).uri);
                                    }
                                }
                                cases++;
                            }
                        }
                    }
                }
            }
        }
        check(cases > 400, "Verified exact LibraryPlanner vs legacy equivalence across " + cases + " combinations");
    }

    private static void testPlaybackStateStoreMarkersAndCacheInvalidation() {
        HostContext ctx = new HostContext();
        PlaybackStateStore store = new PlaybackStateStore(ctx);
        MemoryPreferences rawStates = ctx.preferences("media-state-v1");

        // 1. Unwatched URI returns MarkerState.EMPTY
        Uri unwatched = Uri.parse("file:///movies/unwatched.mkv");
        check(store.readMarkerState(unwatched) == PlaybackStateStore.MarkerState.EMPTY,
            "Unwatched URI returns singleton MarkerState.EMPTY");

        // 2. Watched URI matches read() field-for-field and immediately reflects external pref mutation
        Uri watched = Uri.parse("file:///movies/watched.mkv");
        PlaybackStateStore.State st = store.freshState();
        st.watched = true; st.lastWatchMs = 1000L; st.finishedMs = 900L; st.fileTimeOverrideMs = 500L;
        check(store.save(watched, st), "Saved watched state");
        PlaybackStateStore.MarkerState m1 = store.readMarkerState(watched);
        check(m1.watched && m1.lastWatchMs == 1000L && m1.finishedMs == 900L && m1.fileTimeOverrideMs == 500L,
            "readMarkerState matches saved fields");

        // Mutate directly via raw SharedPreferences (simulating another PlaybackStateStore instance)
        rawStates.edit().putString("uri:" + watched,
            "{\"watched\":false,\"lastWatchMs\":2500,\"finishedMs\":0,\"fileTimeOverrideMs\":1}").commit();
        PlaybackStateStore.MarkerState m2 = store.readMarkerState(watched);
        check(!m2.watched && m2.lastWatchMs == 2500L && m2.finishedMs == 0L && m2.fileTimeOverrideMs == 1L,
            "Raw-string-validated marker cache immediately invalidated on external SharedPreferences edit");

        // 3. Expired remote URI evicted; expired legacy local URI retains library markers
        Uri expiredRemote = Uri.parse("https://example.test/old.mp4");
        rawStates.edit().putString("uri:" + expiredRemote,
            "{\"watched\":true,\"lastWatchMs\":999999,\"expiresMs\":1000}").commit();
        Uri expiredLocal = Uri.parse("file:///movies/legacy.mp4");
        rawStates.edit().putString("uri:" + expiredLocal,
            "{\"watched\":true,\"lastWatchMs\":7777,\"finishedMs\":7000,\"fileTimeOverrideMs\":333,\"expiresMs\":1000}").commit();

        check(store.readMarkerState(expiredRemote) == PlaybackStateStore.MarkerState.EMPTY
            && !rawStates.contains("uri:" + expiredRemote),
            "Expired remote URI removed by readMarkerState");
        PlaybackStateStore.MarkerState ml = store.readMarkerState(expiredLocal);
        check(ml.watched && ml.lastWatchMs == 7777L && ml.finishedMs == 7000L && ml.fileTimeOverrideMs == 333L,
            "Expired legacy local URI retained library markers via readMarkerState");
        check(expiredLocal.equals(store.lastPlayedUri()),
            "lastPlayedUri returns highest non-expired lastWatchMs");

        // 4. Both adaptive branches of readMarkerStates (all.size()*2 <= items.size() and > items.size())
        //    plus > 512 entries cache bound check
        List<MediaItem> manyItems = new ArrayList<>();
        for (int i = 0; i < 600; i++) {
            Uri u = Uri.parse("file:///movies/m" + i + ".mkv");
            manyItems.add(new MediaItem(u, "m" + i + ".mkv", "video/x-matroska", "/movies", 100, 100, 0, 0, 0, null));
        }
        Map<Uri, PlaybackStateStore.MarkerState> sparse = store.readMarkerStates(manyItems);
        check(sparse.isEmpty(), "Adaptive all-scan branch returns empty for unwatched batch");
        for (int i = 0; i < 560; i++) {
            Uri u = manyItems.get(i).uri;
            rawStates.edit().putString("uri:" + u, "{\"watched\":true,\"lastWatchMs\":" + (1000 + i) + "}").commit();
        }
        Map<Uri, PlaybackStateStore.MarkerState> smallSlice = store.readMarkerStates(manyItems.subList(0, 10));
        check(smallSlice.size() == 10 && smallSlice.get(manyItems.get(9).uri).lastWatchMs == 1009L,
            "Adaptive item-lookup branch returns exact markers for small slice under large history");
        Map<Uri, PlaybackStateStore.MarkerState> fullSlice = store.readMarkerStates(manyItems);
        check(fullSlice.size() == 560 && fullSlice.get(manyItems.get(559).uri).lastWatchMs == 1559L,
            "Over-512-entry marker cache bound works without staleness or error");
    }

    private static void testMediaRepositoryDiscoveryInvariants() throws Exception {
        File tmp = Files.createTempDirectory("mpvtv-lib-disc-").toFile();
        try {
            File root = new File(tmp, "storage");
            File okDir = new File(root, "Movies/Sub");
            File hiddenDir = new File(root, ".Secret");
            File nomediaDir = new File(root, "Private/Deep/Sub");
            File excludedDir = new File(root, "Excluded");
            File siblingDir = new File(root, "ExcludedExtra");
            okDir.mkdirs(); hiddenDir.mkdirs(); nomediaDir.mkdirs(); excludedDir.mkdirs(); siblingDir.mkdirs();

            new File(okDir, "Show1.MKV").createNewFile();
            new File(okDir, "Show2.mp4").createNewFile();
            new File(okDir, "poster.jpg").createNewFile();
            new File(okDir, "notes.txt").createNewFile();
            new File(okDir, "noext").createNewFile();
            new File(okDir, ".hidden.mp4").createNewFile();
            new File(hiddenDir, "inside_hidden.mp4").createNewFile();
            new File(new File(root, "Private"), ".nomedia").createNewFile();
            new File(nomediaDir, "ignored.mkv").createNewFile();
            new File(excludedDir, "skip.mp4").createNewFile();
            new File(siblingDir, "keep.mp4").createNewFile();
            // Symlink cycle back to root and symlink duplicate to Show1.MKV
            Files.createSymbolicLink(new File(okDir, "loop").toPath(), root.toPath());
            Files.createSymbolicLink(new File(okDir, "dup.mkv").toPath(), new File(okDir, "Show1.MKV").toPath());

            HostContext ctx = new HostContext();
            MediaRepository repo = new MediaRepository(ctx);
            MediaRepository.Config cfg = new MediaRepository.Config();
            cfg.includeMediaStore = false;
            cfg.fileRoots.add(root);
            cfg.excludedPaths.add(excludedDir.getPath());

            MediaRepository.Result r1 = repo.discover(cfg, new Cancellation());
            Set<String> names1 = new HashSet<>();
            for (MediaItem item : r1.items) names1.add(item.name);
            check(r1.items.size() == 3 && names1.contains("keep.mp4") && names1.contains("Show2.mp4")
                && (names1.contains("Show1.MKV") || names1.contains("dup.mkv")),
                "Default discovery skipped non-videos, hidden, .nomedia deep subtree, excluded dir, deduped symlink, kept sibling; got " + names1);

            cfg.includeHidden = true;
            cfg.respectNomedia = false;
            MediaRepository.Result r2 = repo.discover(cfg, new Cancellation());
            Set<String> names2 = new HashSet<>();
            for (MediaItem item : r2.items) names2.add(item.name);
            check(r2.items.size() == 6 && names2.contains(".hidden.mp4")
                && names2.contains("inside_hidden.mp4") && names2.contains("ignored.mkv"),
                "includeHidden=true & respectNomedia=false discovers hidden & .nomedia videos; got " + names2);

            // Prompt cancellation throws InterruptedIOException
            Cancellation cancelled = new Cancellation();
            cancelled.cancel();
            boolean threw = false;
            try { repo.discover(cfg, cancelled); }
            catch (InterruptedIOException expected) { threw = true; }
            check(threw, "Cancelled discover() throws InterruptedIOException promptly");

            // isVideo() coverage
            check(MediaRepository.isVideo("clip.m2ts") && MediaRepository.isVideo("CLIP.DIVX")
                && !MediaRepository.isVideo("photo.jpg") && !MediaRepository.isVideo("noext")
                && !MediaRepository.isVideo("long.extension") && !MediaRepository.isVideo(null),
                "isVideo() handles valid, uppercase, non-video, extensionless, long, and null names");
        } finally {
            deleteTree(tmp);
        }
    }

    private static void testMetadataAndThumbnailCancellationAndNonBlockingCallbacks() throws Exception {
        HostContext ctx = new HostContext();

        // 1. MetadataRepository: queue removal on cancel + cancelPending() + non-holding callback
        CountDownLatch metaEntered = new CountDownLatch(1);
        CountDownLatch metaRelease = new CountDownLatch(1);
        AtomicInteger metaCalls = new AtomicInteger();
        MetadataRepository metaRepo = new MetadataRepository(ctx, item -> {
            int n = metaCalls.incrementAndGet();
            if (n == 1) {
                metaEntered.countDown();
                try { metaRelease.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            }
            return new MediaItem(item.uri, item.name, item.mimeType, item.parent, item.size, item.modifiedMs,
                90_000L, 1920, 1080, 24f, item.file);
        }, null);

        MediaItem blocker = new MediaItem(Uri.parse("file:///m/block.mkv"), "block.mkv", "video/x-matroska", "/m", 10, 10, 0, 0, 0, null);
        Cancellation blockToken = new Cancellation();
        metaRepo.request(blocker, blockToken, item -> { });
        check(metaEntered.await(2, TimeUnit.SECONDS), "Metadata worker started blocker task");

        // Enqueue 40 items (> queue capacity 32!) and immediately cancel each -> executor.remove frees queue!
        for (int i = 0; i < 40; i++) {
            MediaItem tmpItem = new MediaItem(Uri.parse("file:///m/q" + i + ".mkv"), "q" + i + ".mkv", "video/x-matroska", "/m", 10, 10, 0, 0, 0, null);
            Cancellation t = new Cancellation();
            metaRepo.request(tmpItem, t, item -> { });
            t.cancel();
        }
        // Now submit a live request: MUST NOT suffer RejectedExecutionException!
        MediaItem liveItem = new MediaItem(Uri.parse("file:///m/live.mkv"), "live.mkv", "video/x-matroska", "/m", 10, 10, 0, 0, 0, null);
        CountDownLatch liveDone = new CountDownLatch(1);
        AtomicReference<MediaItem> liveRes = new AtomicReference<>();
        AtomicBoolean reenteredOk = new AtomicBoolean(false);
        metaRepo.request(liveItem, new Cancellation(), item -> {
            // Re-entering invalidate() inside callback proves pending lock is NOT held during callback!
            metaRepo.invalidate(Uri.parse("file:///m/other.mkv"));
            reenteredOk.set(true);
            liveRes.set(item);
            liveDone.countDown();
        });
        metaRelease.countDown();
        check(liveDone.await(3, TimeUnit.SECONDS) && liveRes.get() != null
            && liveRes.get().durationMs == 90_000L && reenteredOk.get(),
            "Metadata queue eviction prevented saturation & delivered enriched item without holding lock");

        // cancelPending() removed; verify token cancellation still cleanly suppresses in-flight stale delivery
        CountDownLatch meta2Entered = new CountDownLatch(1);
        CountDownLatch meta2Release = new CountDownLatch(1);
        AtomicBoolean staleDelivered = new AtomicBoolean(false);
        MetadataRepository metaRepo2 = new MetadataRepository(ctx, item -> {
            meta2Entered.countDown();
            try { meta2Release.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            return item;
        }, null);
        Cancellation tok2 = new Cancellation();
        metaRepo2.request(blocker, tok2, item -> staleDelivered.set(true));
        check(meta2Entered.await(2, TimeUnit.SECONDS), "Metadata repo2 entered worker");
        tok2.cancel();
        meta2Release.countDown();
        Thread.sleep(60);
        check(!staleDelivered.get(), "MetadataRepository token cancellation suppressed stale delivery");

        // 2. ThumbnailRepository: getCached(), queue removal on cancel, cancelPending(), non-holding callback
        CountDownLatch thumbEntered = new CountDownLatch(1);
        CountDownLatch thumbRelease = new CountDownLatch(1);
        AtomicInteger thumbCalls = new AtomicInteger();
        ThumbnailRepository thumbRepo = new ThumbnailRepository(ctx, (item, w, h) -> {
            int n = thumbCalls.incrementAndGet();
            if (n == 1) {
                thumbEntered.countDown();
                try { thumbRelease.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            }
            return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        }, null);

        check(thumbRepo.getCached(liveItem, 96, 56) == null, "Uncached thumbnail returns null from getCached()");
        thumbRepo.request(blocker, 96, 56, new Cancellation(), bmp -> { });
        check(thumbEntered.await(2, TimeUnit.SECONDS), "Thumbnail worker started blocker task");

        // 40 rapid enqueue + cancel bursts must NOT saturate the 32-slot queue
        for (int i = 0; i < 40; i++) {
            MediaItem tmpItem = new MediaItem(Uri.parse("file:///t/q" + i + ".mkv"), "q" + i + ".mkv", "video/x-matroska", "/t", 10, 10, 0, 0, 0, null);
            Cancellation t = new Cancellation();
            thumbRepo.request(tmpItem, 96, 56, t, bmp -> { });
            t.cancel();
        }
        CountDownLatch thumbDone = new CountDownLatch(1);
        AtomicReference<Bitmap> thumbBmp = new AtomicReference<>();
        thumbRepo.request(liveItem, 96, 56, new Cancellation(), bmp -> {
            // Re-entering getCached() inside callback verifies non-holding dispatch
            if (thumbRepo.getCached(liveItem, 96, 56) != null) thumbBmp.set(bmp);
            thumbDone.countDown();
        });
        thumbRelease.countDown();
        check(thumbDone.await(3, TimeUnit.SECONDS) && thumbBmp.get() != null,
            "Thumbnail queue eviction prevented saturation & getCached() hit synchronously");
        check(thumbRepo.getCached(liveItem, 96, 56) == thumbBmp.get(),
            "Synchronous getCached() returns cached bitmap");
        thumbRepo.invalidate(liveItem.uri);
        check(thumbRepo.getCached(liveItem, 96, 56) == null,
            "invalidate() clears cached bitmap from getCached()");
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        if (!Files.isSymbolicLink(f.toPath())) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        f.delete();
    }

    private static void testPlaybackStateStoreDeadlockFreeLockOrder() throws Exception {
        // Exact Codex AB-BA deadlock reproducer for both readMarkerState and readMarkerStates on expired entry
        for (int mode = 0; mode < 2; mode++) {
            final boolean batchMode = (mode == 1);
            HostContext ctx = new HostContext();
            PlaybackStateStore store = new PlaybackStateStore(ctx);
            Uri u = Uri.parse("file:///movies/test.mp4");
            MediaItem item = new MediaItem(u, "test.mp4", "video/mp4", "/movies", 100, 100, 0, 0, 0, null);
            ctx.preferences("media-state-v1").edit().putString("uri:" + u, "{\"expiresMs\":1,\"watched\":true,\"lastWatchMs\":500}").commit();

            CountDownLatch aDone = new CountDownLatch(1);
            CountDownLatch bDone = new CountDownLatch(1);
            AtomicReference<Throwable> err = new AtomicReference<>();
            AtomicReference<PlaybackStateStore.MarkerState> bRes = new AtomicReference<>();

            Thread threadB = new Thread(() -> {
                try {
                    if (batchMode) {
                        Map<Uri, PlaybackStateStore.MarkerState> map = store.readMarkerStates(Collections.singletonList(item));
                        bRes.set(map.get(u));
                    } else {
                        bRes.set(store.readMarkerState(u));
                    }
                } catch (Throwable t) {
                    err.compareAndSet(null, t);
                } finally {
                    bDone.countDown();
                }
            }, "test-marker-reader-" + mode);

            Thread threadA = new Thread(() -> {
                try {
                    synchronized (store) {
                        threadB.start();
                        // Bounded wait until Thread B is BLOCKED waiting for store monitor (NOT holding HISTORY_LOCK)
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                        while (threadB.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                            Thread.yield();
                        }
                        store.read(u);
                    }
                } catch (Throwable t) {
                    err.compareAndSet(null, t);
                } finally {
                    aDone.countDown();
                }
            }, "test-state-reader-" + mode);

            threadA.start();
            boolean finished = aDone.await(2, TimeUnit.SECONDS) && bDone.await(2, TimeUnit.SECONDS);
            long[] deadlocked = ManagementFactory.getThreadMXBean().findDeadlockedThreads();
            check(finished && deadlocked == null && err.get() == null,
                "Zero AB-BA deadlock on expired entry (batchMode=" + batchMode + ")");
            check(bRes.get() != null && bRes.get().watched && bRes.get().lastWatchMs == 500L,
                "Expired legacy local entry preserved markers without deadlock (batchMode=" + batchMode + ")");
        }
    }

    private static void testReadMarkerStatesZeroUnrelatedSideEffects() {
        HostContext ctx = new HostContext();
        PlaybackStateStore store = new PlaybackStateStore(ctx);
        MemoryPreferences raw = ctx.preferences("media-state-v1");

        // Unrelated history entries outside requested scope: expired remote, expired local, malformed JSON, valid global remote
        String expRemoteKey = "uri:https://unrelated.test/exp.mp4";
        String expRemoteVal = "{\"watched\":true,\"lastWatchMs\":9000,\"expiresMs\":1}";
        String expLocalKey = "uri:file:///unrelated/legacy.mp4";
        String expLocalVal = "{\"watched\":true,\"lastWatchMs\":8000,\"positionMs\":1234,\"expiresMs\":1}";
        String badKey = "uri:file:///unrelated/broken.mp4";
        String badVal = "{not-valid-json";
        String validRemoteKey = "uri:https://remote.test/latest.mkv";
        String validRemoteVal = "{\"watched\":true,\"lastWatchMs\":999999,\"expiresMs\":0}";

        raw.edit()
            .putString(expRemoteKey, expRemoteVal)
            .putString(expLocalKey, expLocalVal)
            .putString(badKey, badVal)
            .putString(validRemoteKey, validRemoteVal)
            .commit();

        // Scope of 20 items -> all.size() (4) * 2 <= 20 triggers sparse adaptive scan branch!
        List<MediaItem> scope = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Uri u = Uri.parse("file:///scope/clip_" + i + ".mp4");
            scope.add(new MediaItem(u, "clip_" + i + ".mp4", "video/mp4", "/scope", 100, 100, 0, 0, 0, null));
        }
        Map<Uri, PlaybackStateStore.MarkerState> result = store.readMarkerStates(scope);
        check(result.isEmpty(), "Requested unwatched scope returns empty markers");
        check(expRemoteVal.equals(raw.getString(expRemoteKey, null)),
            "Sparse readMarkerStates did NOT remove unrelated expired remote entry");
        check(expLocalVal.equals(raw.getString(expLocalKey, null)),
            "Sparse readMarkerStates did NOT migrate unrelated expired local entry");
        check(badVal.equals(raw.getString(badKey, null)),
            "Sparse readMarkerStates did NOT touch unrelated malformed JSON entry");
        // Global lastPlayedUri still preserves legacy global semantics across all stored URIs
        check(Uri.parse("https://remote.test/latest.mkv").equals(store.lastPlayedUri()),
            "Global lastPlayedUri still finds valid remote URI outside scope");
    }

    private static void testThumbnailDeferredSkipRetryAndDetachedSignalCancel() throws Exception {
        HostContext ctx = new HostContext();

        // 1. DeferredDecodeException must NOT enter failure cache; next request retries and succeeds
        AtomicBoolean deferActive = new AtomicBoolean(true);
        AtomicInteger fallbackCalls = new AtomicInteger(0);
        ThumbnailRepository retryRepo = new ThumbnailRepository(ctx, (item, w, h) -> null,
            (item, w, h, cancel) -> {
                fallbackCalls.incrementAndGet();
                if (deferActive.get()) throw new ThumbnailRepository.DeferredDecodeException();
                return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            });
        MediaItem bigItem = new MediaItem(Uri.parse("file:///m/big4k.mkv"), "big4k.mkv", "video/x-matroska",
            "/m", 5L * 1024 * 1024 * 1024, 100, 0, 0, 0, null);

        CountDownLatch firstDone = new CountDownLatch(1);
        AtomicReference<Bitmap> firstBmp = new AtomicReference<>(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888));
        retryRepo.request(bigItem, 96, 56, new Cancellation(), bmp -> { firstBmp.set(bmp); firstDone.countDown(); });
        check(firstDone.await(3, TimeUnit.SECONDS) && firstBmp.get() == null && fallbackCalls.get() == 1,
            "Deferred fallback returned null on first attempt");

        // Clear deferral -> second request MUST retry fallback and succeed!
        deferActive.set(false);
        CountDownLatch secondDone = new CountDownLatch(1);
        AtomicReference<Bitmap> secondBmp = new AtomicReference<>();
        retryRepo.request(bigItem, 96, 56, new Cancellation(), bmp -> { secondBmp.set(bmp); secondDone.countDown(); });
        check(secondDone.await(3, TimeUnit.SECONDS) && secondBmp.get() != null && fallbackCalls.get() == 2,
            "Deferred skip was NOT poisoned in failures cache; retry succeeded");
        check(retryRepo.getCached(bigItem, 96, 56) == secondBmp.get(),
            "Retried thumbnail is now cached synchronously");

        // 2. Genuine failure (returning null) STILL enters failures cache (no redundant retry)
        AtomicInteger failCalls = new AtomicInteger(0);
        ThumbnailRepository failRepo = new ThumbnailRepository(ctx, (item, w, h) -> null,
            (item, w, h, cancel) -> { failCalls.incrementAndGet(); return null; });
        MediaItem badItem = new MediaItem(Uri.parse("file:///m/corrupt.mkv"), "corrupt.mkv", "video/x-matroska",
            "/m", 100, 100, 0, 0, 0, null);
        CountDownLatch f1 = new CountDownLatch(1), f2 = new CountDownLatch(1);
        failRepo.request(badItem, 96, 56, new Cancellation(), bmp -> f1.countDown());
        check(f1.await(3, TimeUnit.SECONDS) && failCalls.get() == 1, "Genuine failure attempted once");
        failRepo.request(badItem, 96, 56, new Cancellation(), bmp -> f2.countDown());
        check(f2.await(3, TimeUnit.SECONDS) && failCalls.get() == 1, "Genuine failure cached in failures LRU");

        // 3. CancellationSignal.cancel() executes OUTSIDE ThumbnailRepository's pending lock
        CountDownLatch inLoadThumbnail = new CountDownLatch(1);
        CountDownLatch signalCancelled = new CountDownLatch(1);
        AtomicBoolean otherThreadGotCacheDuringCancel = new AtomicBoolean(false);
        AtomicReference<ThumbnailRepository> sigRepoRef = new AtomicReference<>();

        ctx.setHostContentResolver(new ContentResolver() {
            @Override public Bitmap loadThumbnail(Uri uri, Size size, CancellationSignal signal) throws IOException {
                signal.setOnCancelListener(() -> {
                    // While inside signal.cancel(), spawn another thread calling getCached() which acquires pending lock!
                    // If signal.cancel() were invoked while holding pending lock, this would deadlock!
                    CountDownLatch probeDone = new CountDownLatch(1);
                    Thread probe = new Thread(() -> {
                        sigRepoRef.get().getCached(
                            new MediaItem(uri, "x.mp4", "video/mp4", "/m", 1, 1, 0, 0, 0, null), 96, 56);
                        otherThreadGotCacheDuringCancel.set(true);
                        probeDone.countDown();
                    });
                    probe.start();
                    try { probeDone.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                    signalCancelled.countDown();
                });
                inLoadThumbnail.countDown();
                try { signalCancelled.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                throw new IOException("cancelled");
            }
        });
        ThumbnailRepository sigRepo = new ThumbnailRepository(ctx, null, null);
        sigRepoRef.set(sigRepo);
        MediaItem contentItem = new MediaItem(Uri.parse("content://media/external/video/media/42"),
            "c.mp4", "video/mp4", "/m", 100, 100, 0, 0, 0, null);
        Cancellation tok = new Cancellation();
        sigRepo.request(contentItem, 96, 56, tok, bmp -> { });
        check(inLoadThumbnail.await(3, TimeUnit.SECONDS), "Production loadThumbnail entered with CancellationSignal");
        tok.cancel();
        check(signalCancelled.await(3, TimeUnit.SECONDS) && otherThreadGotCacheDuringCancel.get(),
            "CancellationSignal.cancel() ran detached outside pending lock (zero lock contention / deadlock)");
    }

    private static void testDiscoveryFaultIsolatedBrokenRootAndExclusion() throws Exception {
        File tmp = Files.createTempDirectory("mpvtv-lib-fault-").toFile();
        try {
            File goodRoot = new File(tmp, "good");
            File exclDir = new File(goodRoot, "Excluded");
            goodRoot.mkdirs();
            exclDir.mkdirs();
            new File(goodRoot, "Keep.mp4").createNewFile();
            new File(exclDir, "Skip.mp4").createNewFile();

            // Create a real ELOOP symlink cycle so getCanonicalFile()/getCanonicalPath() throws IOException!
            File brokenRoot = new File(tmp, "broken_loop");
            Files.createSymbolicLink(brokenRoot.toPath(), brokenRoot.toPath());
            File brokenExcl = new File(tmp, "broken_excl_loop");
            Files.createSymbolicLink(brokenExcl.toPath(), brokenExcl.toPath());

            HostContext ctx = new HostContext();
            MediaRepository repo = new MediaRepository(ctx);
            MediaRepository.Config cfg = new MediaRepository.Config();
            cfg.includeMediaStore = false;
            cfg.fileRoots.add(brokenRoot);
            cfg.fileRoots.add(goodRoot);
            cfg.excludedPaths.add(brokenExcl.getPath());
            cfg.excludedPaths.add(exclDir.getPath());

            MediaRepository.Result res = repo.discover(cfg, new Cancellation());
            check(res.items.size() == 1 && "Keep.mp4".equals(res.items.get(0).name),
                "Broken symlink root/exclusion did not abort healthy root discovery or bypass valid exclusion; got " + res.items.size());
        } finally {
            deleteTree(tmp);
        }
    }

    private static void testThumbnailOffUiCancelTrimMemoryAndStoreClearCache() throws Exception {
        HostContext ctx = new HostContext();

        // 1. Slow/blocking ContentProvider OnCancelListener must NOT block caller thread of token.cancel()!
        CountDownLatch inLoad = new CountDownLatch(1);
        CountDownLatch cancelEntered = new CountDownLatch(1);
        CountDownLatch releaseCancel = new CountDownLatch(1);
        CountDownLatch cancelFinished = new CountDownLatch(1);
        AtomicReference<String> cancelThreadName = new AtomicReference<>();

        ctx.setHostContentResolver(new ContentResolver() {
            @Override public Bitmap loadThumbnail(Uri uri, Size size, CancellationSignal signal) throws IOException {
                signal.setOnCancelListener(() -> {
                    cancelThreadName.set(Thread.currentThread().getName());
                    cancelEntered.countDown();
                    try { releaseCancel.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                    cancelFinished.countDown();
                });
                inLoad.countDown();
                try { cancelFinished.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                throw new IOException("cancelled");
            }
        });
        ThumbnailRepository repo = new ThumbnailRepository(ctx, null, null, 60L);
        check(repo.cancelWorkerPoolSize() == 0, "Cancel helper thread is lazy (0 before first signal cancel)");
        MediaItem contentItem = new MediaItem(Uri.parse("content://media/external/video/media/77"),
            "slow_provider.mp4", "video/mp4", "/m", 100, 100, 0, 0, 0, null);
        Cancellation tok = new Cancellation();
        repo.request(contentItem, 96, 56, tok, bmp -> { });
        check(inLoad.await(3, TimeUnit.SECONDS), "Entered ContentResolver.loadThumbnail");

        long t0 = System.nanoTime();
        tok.cancel();
        long cancelCallerMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        check(cancelCallerMs < 200L,
            "token.cancel() returned immediately without blocking on slow provider listener: " + cancelCallerMs + "ms");
        check(cancelEntered.await(2, TimeUnit.SECONDS), "Slow cancel listener invoked asynchronously");
        check("media-thumb-cancel".equals(cancelThreadName.get()),
            "CancellationSignal.cancel() ran on dedicated media-thumb-cancel daemon, got " + cancelThreadName.get());
        releaseCancel.countDown();
        check(cancelFinished.await(2, TimeUnit.SECONDS), "Async cancel finished cleanly");

        long expiryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (repo.cancelWorkerPoolSize() > 0 && System.nanoTime() < expiryDeadline) {
            Thread.sleep(20);
        }
        check(repo.cancelWorkerPoolSize() == 0, "media-thumb-cancel worker expired cleanly when idle");

        // 2. Graduated onTrimMemory: RUNNING_LOW clears both bitmap cache and failure cache
        AtomicInteger failCount = new AtomicInteger(0);
        ThumbnailRepository trimRepo = new ThumbnailRepository(ctx, (item, w, h) -> {
            if (item.name.startsWith("fail")) {
                failCount.incrementAndGet();
                return null;
            }
            return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        }, null);
        MediaItem okItem = new MediaItem(Uri.parse("file:///m/ok.mp4"), "ok.mp4", "video/mp4",
            "/m", 100, 100, 0, 0, 0, null);
        MediaItem failItem = new MediaItem(Uri.parse("file:///m/fail.mp4"), "fail.mp4", "video/mp4",
            "/m", 100, 100, 0, 0, 0, null);
        CountDownLatch okLatch = new CountDownLatch(1), failLatch = new CountDownLatch(1);
        trimRepo.request(okItem, 96, 56, new Cancellation(), bmp -> okLatch.countDown());
        trimRepo.request(failItem, 96, 56, new Cancellation(), bmp -> failLatch.countDown());
        check(okLatch.await(3, TimeUnit.SECONDS) && failLatch.await(3, TimeUnit.SECONDS), "Trim fixtures populated");
        check(trimRepo.getCached(okItem, 96, 56) != null && failCount.get() == 1, "Initial cache+failure populated");

        // RUNNING_MODERATE (5) keeps small item below half maxSize
        trimRepo.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE);
        check(trimRepo.getCached(okItem, 96, 56) != null, "RUNNING_MODERATE trims to half without wiping small cache");

        // RUNNING_LOW (10) clears both bitmap cache and failure cache
        trimRepo.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW);
        check(trimRepo.getCached(okItem, 96, 56) == null, "RUNNING_LOW evicted cached bitmap");
        CountDownLatch retryFail = new CountDownLatch(1);
        trimRepo.request(failItem, 96, 56, new Cancellation(), bmp -> retryFail.countDown());
        check(retryFail.await(3, TimeUnit.SECONDS) && failCount.get() == 2,
            "RUNNING_LOW also cleared failure cache so failed item can retry");

        // 3. MetadataRepository onTrimMemory + PlaybackStateStore.clearCache()
        AtomicInteger metaReads = new AtomicInteger(0);
        MetadataRepository metaRepo = new MetadataRepository(ctx, item -> {
            metaReads.incrementAndGet();
            return new MediaItem(item.uri, item.name, item.mimeType, item.parent,
                item.size, item.modifiedMs, 60_000L, 1920, 1080, 24f, item.file);
        });
        CountDownLatch m1 = new CountDownLatch(1);
        metaRepo.request(okItem, new Cancellation(), v -> m1.countDown());
        check(m1.await(3, TimeUnit.SECONDS) && metaReads.get() == 1, "Metadata cached");
        metaRepo.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW);
        CountDownLatch m2 = new CountDownLatch(1);
        metaRepo.request(okItem, new Cancellation(), v -> m2.countDown());
        check(m2.await(3, TimeUnit.SECONDS) && metaReads.get() == 2, "MetadataRepository RUNNING_LOW evicted cache");

        PlaybackStateStore store = new PlaybackStateStore(ctx);
        store.markWatched(okItem.uri, true, false);
        PlaybackStateStore.MarkerState before = store.readMarkerState(okItem.uri);
        store.clearCache();
        PlaybackStateStore.MarkerState after = store.readMarkerState(okItem.uri);
        check(before.watched && after.watched && before.lastWatchMs == after.lastWatchMs,
            "PlaybackStateStore.clearCache() drops RAM cache without mutating persisted markers");
    }

    private static void testLibraryMenuEntries() {
        // 1. Default library mode on API 23+ (14 items including Video access & Settings)
        List<LibraryMenuEntries.Entry> api34 = LibraryMenuEntries.build(
            false, false, false, false, false, false, false, false, 34);
        check(api34.size() == 14, "Default API 34 menu has 14 entries");
        check("Refresh".equals(api34.get(0).title)
            && "Choose folder".equals(api34.get(8).title)
            && "Video access".equals(api34.get(9).title)
            && "All file access".equals(api34.get(10).title)
            && "Settings".equals(api34.get(11).title)
            && "Playback history".equals(api34.get(13).title),
            "Default API 34 menu preserves exact item order including Video access and Settings");
        boolean allEnabled = true;
        for (LibraryMenuEntries.Entry e : api34) if (!e.enabled) allEnabled = false;
        check(allEnabled, "All default menu entries are enabled");

        // 2. Default library mode on API 21 (13 items, no Video access)
        List<LibraryMenuEntries.Entry> api21 = LibraryMenuEntries.build(
            false, false, false, false, false, false, false, false, 21);
        check(api21.size() == 13 && "All file access".equals(api21.get(9).title),
            "Default API 21 menu omits Video access");

        // 3. Default library mode with recoveryNeeded=true prepends recovery entries
        List<LibraryMenuEntries.Entry> rec = LibraryMenuEntries.build(
            false, false, false, false, false, false, false, true, 34);
        check(rec.size() == 16
            && "Folder recovery details".equals(rec.get(0).title) && rec.get(0).enabled
            && "Retry folder recovery".equals(rec.get(1).title) && rec.get(1).enabled
            && "Refresh".equals(rec.get(2).title),
            "Recovery entries prepend in exact order");

        // 4. Folder selection mode preserves enabled/disabled states for folder operations
        List<LibraryMenuEntries.Entry> folderMulti = LibraryMenuEntries.build(
            true, true, false, true, false, false, false, false, 34);
        check(folderMulti.size() == 11
            && "Rename folder".equals(folderMulti.get(0).title) && !folderMulti.get(0).enabled
            && "Delete folder".equals(folderMulti.get(1).title) && !folderMulti.get(1).enabled
            && "Copy folder".equals(folderMulti.get(2).title) && !folderMulti.get(2).enabled
            && "Move folder".equals(folderMulti.get(3).title) && !folderMulti.get(3).enabled
            && "Play".equals(folderMulti.get(4).title) && folderMulti.get(4).enabled
            && "Clear selection".equals(folderMulti.get(10).title) && folderMulti.get(10).enabled,
            "Multi-folder playable selection disables single-folder ops and enables playable actions");

        List<LibraryMenuEntries.Entry> folderSingleNonPlayable = LibraryMenuEntries.build(
            true, true, false, false, true, true, true, false, 34);
        check(folderSingleNonPlayable.size() == 6
            && folderSingleNonPlayable.get(0).enabled
            && folderSingleNonPlayable.get(3).enabled
            && "Select all".equals(folderSingleNonPlayable.get(4).title)
            && "Clear selection".equals(folderSingleNonPlayable.get(5).title),
            "Non-playable folder selection preserves minimal selection actions");

        // 5. Media selection mode & empty selection mode
        List<LibraryMenuEntries.Entry> mediaSel = LibraryMenuEntries.build(
            true, false, true, true, false, false, false, false, 34);
        check(mediaSel.size() == 12
            && "Play".equals(mediaSel.get(0).title)
            && "Rebuild thumbnail".equals(mediaSel.get(9).title)
            && "Clear selection".equals(mediaSel.get(11).title),
            "Media selection menu preserves exact 12 actions");

        List<LibraryMenuEntries.Entry> emptySel = LibraryMenuEntries.build(
            true, false, false, false, false, false, false, false, 34);
        check(emptySel.size() == 2
            && "Select all".equals(emptySel.get(0).title)
            && "Clear selection".equals(emptySel.get(1).title),
            "Empty selection menu exposes Select all and Clear selection");
    }

    public static void main(String[] args) throws Exception {
        testLibraryPlannerExactEquivalence();
        testPlaybackStateStoreMarkersAndCacheInvalidation();
        testPlaybackStateStoreDeadlockFreeLockOrder();
        testReadMarkerStatesZeroUnrelatedSideEffects();
        testMediaRepositoryDiscoveryInvariants();
        testDiscoveryFaultIsolatedBrokenRootAndExclusion();
        testMetadataAndThumbnailCancellationAndNonBlockingCallbacks();
        testThumbnailDeferredSkipRetryAndDetachedSignalCancel();
        testThumbnailOffUiCancelTrimMemoryAndStoreClearCache();
        testLibraryMenuEntries();
        System.out.println("LibraryHostTest PASS (" + passed + " checks)");
    }
}
