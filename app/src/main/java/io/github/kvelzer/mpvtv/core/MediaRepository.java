// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.CancellationSignal;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.webkit.MimeTypeMap;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Blocking storage operations. Call from a worker and display Result.warnings. */
public final class MediaRepository {
    private static final Object INDEX_STATE_LOCK = new Object();
    private final Context context;
    private final SharedPreferences indexState;
    public MediaRepository(Context context) {
        this.context = context.getApplicationContext();
        indexState = this.context.getSharedPreferences("library-index", 0);
    }
    private boolean indexedFileConfirmedMissing(String path) {
        synchronized (INDEX_STATE_LOCK) {
            return indexState.getStringSet("confirmed-missing", Collections.<String>emptySet()).contains(path);
        }
    }
    private void markIndexedFileMissing(String path, boolean missing) throws IOException {
        synchronized (INDEX_STATE_LOCK) {
            Set<String> current = indexState.getStringSet("confirmed-missing", Collections.<String>emptySet());
            if (current.contains(path) == missing) return;
            Set<String> updated = new HashSet<>(current);
            if (missing) updated.add(path); else updated.remove(path);
            // Serialize overlapping repositories and commit before later denial/process recreation.
            if (!indexState.edit().putStringSet("confirmed-missing", updated).commit())
                throw new IOException("Cannot preserve the confirmed missing media index entry");
        }
    }
    public static final class Config {
        public final List<File> fileRoots = new ArrayList<>();
        public final List<Uri> documentTrees = new ArrayList<>();
        public final List<String> excludedPaths = new ArrayList<>();
        public boolean includeHidden = false, respectNomedia = true, readFileMetadata = false;
        public boolean includeMediaStore = true;
    }
    public static final class Result {
        public final List<MediaItem> items;
        public final List<String> warnings;
        public final DocumentFolders documentFolders;
        Result(List<MediaItem> items, List<String> warnings, DocumentFolders documentFolders) {
            this.items = Collections.unmodifiableList(items); this.warnings = Collections.unmodifiableList(warnings);
            this.documentFolders = documentFolders;
        }
    }
    public enum Sort { NAME, DATE, SIZE, DURATION, RESOLUTION, TYPE, FOLDER, WATCH_STATE, WATCH_TIME, FRAME_RATE }
    public interface StateLookup { PlaybackStateStore.State state(Uri uri); }
    public interface MarkerLookup { PlaybackStateStore.MarkerState marker(Uri uri); }
    public interface TransferProgress { void transferred(long bytes); }
    public static final class MoveSourceException extends IOException {
        public final Uri destination;
        public MoveSourceException(Uri destination,Exception failure) {
            super("Copy completed at "+destination+"; source removal failed: "+safeMessage(failure),failure);
            this.destination=destination;
        }
    }
    public static final class TransferCleanupException extends IOException {
        public final Uri destination;
        public TransferCleanupException(Uri destination,Throwable failure) {
            super("Partial destination could not be removed: "+destination,failure);this.destination=destination;
        }
    }
    /** One copy, including the time spent waiting for a provider consent dialog.
     * The caller may defer removal until destination history has been cleared. */
    public final class MoveProof implements TransferProgress {
        private final MediaItem source;
        private final long size;
        private final StructStat identity;
        private final TransferProgress progress;
        private TransferSummary written;
        private Uri destination;
        private StructStat outputIdentity;

        private MoveProof(MediaItem item, TransferProgress update) throws IOException {
            source = item;
            progress = update;
            size = sourceSize(item);
            requireMoveSize(size);
            identity = fileIdentity(item.uri);
        }
        @Override public void transferred(long bytes) {
            if (progress != null) progress.transferred(bytes);
        }
        private void bind(Uri target, TransferSummary copy) throws IOException {
            if (destination != null || source.uri.equals(target) || copy.bytes != size)
                throw new IOException("Unexpected Move output or source length");
            outputIdentity = fileIdentity(target);
            destination = target;
            written = copy;
        }
        public void remove(Uri target, Cancellation token) throws MoveSourceException {
            try {
                token.check();
                if (written == null || !destination.equals(target))
                    throw new IOException("Missing verified Move output");
                StructStat output = fileIdentity(target);
                if (outputIdentity != null && (output.st_dev != outputIdentity.st_dev
                        || output.st_ino != outputIdentity.st_ino))
                    throw new IOException("Move destination was replaced");
                verifyLive(target, output, token);
                verifyLive(source.uri, identity, token);
                checkIdentity(target, output);
                checkIdentity(source.uri, identity);
                token.check();
                delete(source);
            } catch (IOException | SecurityException failure) {
                throw new MoveSourceException(target, failure);
            }
        }
        private void verifyLive(Uri uri, StructStat expected, Cancellation token) throws IOException {
            checkIdentity(uri, expected);
            try (InputStream input = expected != null ? new FileInputStream(uri.getPath())
                    : context.getContentResolver().openInputStream(uri)) {
                if (input == null) throw new IOException("Move file unavailable");
                if (expected != null) checkDescriptor((FileInputStream) input, expected);
                verifyTransfer(size, true, written, -1, readDigest(input, token));
                if (expected != null) checkDescriptor((FileInputStream) input, expected);
            }
        }
    }
    public MoveProof prepareMove(MediaItem item, TransferProgress progress) throws IOException {
        return new MoveProof(item, progress);
    }
    private static void bindMove(TransferProgress progress, Uri target, TransferSummary written) throws IOException {
        if (progress instanceof MoveProof) ((MoveProof) progress).bind(target, written);
    }
    static void requireMoveSize(long size) throws IOException {
        if (size < 0) throw new IOException("Move requires a known source size");
    }
    private static StructStat fileIdentity(Uri uri) throws IOException {
        if (!"file".equals(uri.getScheme())) return null;
        try {
            StructStat info = Os.lstat(uri.getPath());
            if (!OsConstants.S_ISREG(info.st_mode)) throw new IOException("Expected a regular Move file");
            return info;
        } catch (ErrnoException error) { throw new IOException("Cannot identify Move file", error); }
    }
    private static void checkIdentity(Uri uri, StructStat expected) throws IOException {
        if (expected != null) checkStat(expected, fileIdentity(uri));
    }
    static void checkDescriptor(FileInputStream input, StructStat expected) throws IOException {
        try { checkStat(expected, Os.fstat(input.getFD())); }
        catch (ErrnoException error) { throw new IOException("Cannot verify open Move file", error); }
    }
    private static void checkStat(StructStat a, StructStat b) throws IOException {
        if (a.st_dev != b.st_dev || a.st_ino != b.st_ino || a.st_size != b.st_size
                || a.st_mtime != b.st_mtime || a.st_ctime != b.st_ctime
                || (Build.VERSION.SDK_INT >= 27 && !Api27Times.same(a, b)))
            throw new IOException("Move file changed");
    }
    private static final class Api27Times {
        static boolean same(StructStat a, StructStat b) {
            return a.st_mtim.tv_nsec == b.st_mtim.tv_nsec && a.st_ctim.tv_nsec == b.st_ctim.tv_nsec;
        }
    }

    /** Per-discover() memoization context; strictly scoped to one scan so filesystem changes are never stale. */
    private static final class ScanContext {
        final String[] excludedCanonical;
        final String[] excludedFallback;
        final List<File> canonicalRoots;
        final Map<String, Boolean> dirEligible = new HashMap<>();
        final Map<String, Boolean> inspectable = new HashMap<>();

        ScanContext(Config config) {
            List<String> excl = new ArrayList<>();
            List<String> exclFallback = new ArrayList<>();
            for (String excluded : config.excludedPaths) {
                if (excluded == null || excluded.startsWith("content:")) continue;
                try {
                    excl.add(new File(excluded).getCanonicalPath());
                } catch (IOException | SecurityException unreadable) {
                    // Never drop an exclusion if canonicalization fails on an unavailable mount;
                    // match normalized absolute path as a fail-closed fallback.
                    String fallback = normalizeFallbackPath(new File(excluded).getAbsolutePath());
                    if (!fallback.isEmpty()) exclFallback.add(fallback);
                }
            }
            excludedCanonical = excl.toArray(new String[0]);
            excludedFallback = exclFallback.toArray(new String[0]);
            canonicalRoots = new ArrayList<>(config.fileRoots.size());
            for (File root : config.fileRoots) {
                if (root == null) continue;
                try {
                    canonicalRoots.add(root.getCanonicalFile());
                } catch (IOException | SecurityException unreadable) {
                    // Do not abort discovery because one root cannot be canonicalized;
                    // scanFiles handles per-root warnings individually, and an unreadable
                    // root cannot prove indexed files missing.
                }
            }
        }

        private static String normalizeFallbackPath(String path) {
            if (path == null) return "";
            while (path.length() > 1 && path.endsWith(File.separator)) {
                path = path.substring(0, path.length() - 1);
            }
            return path;
        }

        boolean isExcluded(String canonicalPath, String rawAbsolutePath) {
            for (String base : excludedCanonical) {
                if (canonicalPath.equals(base) || canonicalPath.startsWith(base + File.separator)) return true;
            }
            if (excludedFallback.length > 0) {
                String normRaw = rawAbsolutePath == null ? "" : normalizeFallbackPath(rawAbsolutePath);
                for (String base : excludedFallback) {
                    if (canonicalPath.equals(base) || canonicalPath.startsWith(base + File.separator)
                        || normRaw.equals(base) || normRaw.startsWith(base + File.separator)) return true;
                }
            }
            return false;
        }

        boolean isInspectable(File directory) {
            String key = directory.getPath();
            Boolean cached = inspectable.get(key);
            if (cached != null) return cached;
            boolean ok = inspectableDirectory(directory);
            inspectable.put(key, ok);
            return ok;
        }
    }

    public Result discover(Config config, Cancellation cancellation) throws IOException {
        LinkedHashMap<String, MediaItem> found = new LinkedHashMap<>();
        ArrayList<String> warnings = new ArrayList<>();
        DocumentFolders.Builder documentFolders = new DocumentFolders.Builder();
        Set<String> visited = new HashSet<>();
        ScanContext scanCtx = new ScanContext(config);
        if (config.includeMediaStore) scanMediaStore(config, cancellation, found, warnings, scanCtx);
        for (File root : config.fileRoots) {
            try { scanFiles(root, config, cancellation, found, visited, warnings, scanCtx); }
            catch (java.io.InterruptedIOException e) { throw e; }
            catch (IOException | SecurityException e) { warnings.add("Folder scan: " + safeMessage(e)); }
        }
        for (Uri tree : config.documentTrees) {
            cancellation.check();
            try {
                Uri root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
                if(config.excludedPaths.contains(root.toString()))continue;
                scanDocuments(root, null, documentFolderName(root, cancellation, warnings), config, cancellation,
                        found, new HashSet<String>(), warnings, documentFolders);
            } catch (RuntimeException e) { warnings.add("Document folder unavailable: " + safeMessage(e)); }
        }
        cancellation.check();
        List<MediaItem> items = new ArrayList<>(found.values());
        sort(items, Sort.NAME, true);
        return new Result(items, warnings, documentFolders.build());
    }

    private void scanMediaStore(Config config, Cancellation cancellation, Map<String, MediaItem> found,
                                List<String> warnings, ScanContext scanCtx) throws IOException {
        String[] columns = {MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.MIME_TYPE, MediaStore.Video.Media.SIZE, MediaStore.Video.Media.DATE_MODIFIED,
                MediaStore.Video.Media.DURATION, MediaStore.Video.Media.WIDTH, MediaStore.Video.Media.HEIGHT,
                MediaStore.Video.Media.DATA};
        Set<String> confirmedMissing;
        synchronized (INDEX_STATE_LOCK) {
            confirmedMissing = new HashSet<>(indexState.getStringSet("confirmed-missing", Collections.<String>emptySet()));
        }
        CancellationSignal signal=new CancellationSignal();
        try (Cancellation.Registration registration=cancellation.onCancel(new Runnable(){@Override public void run(){signal.cancel();}});
             Cursor c = context.getContentResolver().query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, columns, null, null, null, signal)) {
            if (c == null) { warnings.add("Media index unavailable"); return; }
            while (c.moveToNext()) {
                cancellation.check();
                String path = c.getString(8), name = c.getString(1);
                if (name != null && !config.includeHidden && name.startsWith(".")) continue;
                File file = path == null ? null : new File(path);
                String canonical = null;
                if (file != null) {
                    canonical = file.getCanonicalPath();
                    if (file.exists()) {
                        if (confirmedMissing.remove(canonical)) markIndexedFileMissing(canonical, false);
                    } else if (indexedFileMissing(file, canonical, config, scanCtx)) {
                        if (confirmedMissing.add(canonical)) markIndexedFileMissing(canonical, true);
                        continue;
                    } else if (confirmedMissing.contains(canonical)) {
                        continue;
                    }
                    if (!eligibleFile(file, canonical, config, scanCtx)) continue;
                }
                Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, c.getLong(0));
                String parent = file == null ? "Media" : file.getParent();
                MediaItem item = new MediaItem(uri, name, c.getString(2), parent, c.getLong(3),
                        c.getLong(4) * 1000, c.getLong(5), c.getInt(6), c.getInt(7), file);
                found.put(canonical == null ? uri.toString() : canonical, item);
            }
        } catch (SecurityException e) { warnings.add("Grant access to videos or choose a folder"); }
        catch (RuntimeException e) { warnings.add("Media index: " + safeMessage(e)); }
    }

    /** A missing parent is conclusive only inside a currently readable scan root. */
    static boolean indexedFileMissing(File file, Config config) throws IOException {
        return indexedFileMissing(file, file.getCanonicalPath(), config, null);
    }

    private static boolean indexedFileMissing(File file, String canonicalPath, Config config, ScanContext scanCtx) throws IOException {
        File path = new File(canonicalPath);
        if (path.exists()) return false;
        File parent = path.getParentFile();
        if (parent == null) return false;
        // Keep inaccessible index entries: absence behind a denied directory is unknown.
        if (parent.exists()) return scanCtx != null ? scanCtx.isInspectable(parent) : inspectableDirectory(parent);
        File ancestor = parent;
        while (ancestor != null && !ancestor.exists()) ancestor = ancestor.getParentFile();
        if (ancestor == null || !(scanCtx != null ? scanCtx.isInspectable(ancestor) : inspectableDirectory(ancestor))) return false;
        List<File> roots = scanCtx != null ? scanCtx.canonicalRoots : null;
        int rootCount = roots != null ? roots.size() : config.fileRoots.size();
        for (int i = 0; i < rootCount; i++) {
            File known = roots != null ? roots.get(i) : config.fileRoots.get(i).getCanonicalFile();
            if (!(scanCtx != null ? scanCtx.isInspectable(known) : inspectableDirectory(known))) continue;
            String base = known.getPath(), nearest = ancestor.getPath();
            if (nearest.equals(base) || nearest.startsWith(base.endsWith(File.separator) ? base : base + File.separator)) return true;
        }
        return false;
    }
    private static boolean inspectableDirectory(File directory) {
        // Shared-storage FUSE may report access flags even when enumeration is denied.
        return directory.isDirectory() && directory.canRead() && directory.canExecute() && directory.listFiles() != null;
    }

    private void scanFiles(File file, Config config, Cancellation cancellation, Map<String, MediaItem> found,
                           Set<String> visited, List<String> warnings, ScanContext scanCtx) throws IOException {
        cancellation.check();
        String name = file.getName();
        if (!config.includeHidden && name.startsWith(".")) return;
        boolean isDir = file.isDirectory();
        if (!isDir) {
            if (!isVideo(name) || !file.isFile()) return;
            String path = file.getCanonicalPath();
            if (!eligibleFile(file, path, config, scanCtx)) return;
            if (!visited.add(path)) return;
            if (!found.containsKey(path)) {
                MediaItem item = new MediaItem(Uri.fromFile(file), name, mime(name), file.getParent(),
                        file.length(), file.lastModified(), 0, 0, 0, file);
                if (config.readFileMetadata) item = metadata(item);
                found.put(path, item);
            }
            return;
        }
        String path = file.getCanonicalPath();
        if (!eligibleDir(file, path, config, scanCtx)) return;
        if (!visited.add(path)) return;
        File[] children = file.listFiles();
        if (children == null) { warnings.add("Folder cannot be read: " + name); return; }
        for (File child : children) {
            try { scanFiles(child, config, cancellation, found, visited, warnings, scanCtx); }
            catch (java.io.InterruptedIOException e) { throw e; }
            catch (IOException | SecurityException e) { warnings.add("Unreadable entry: " + child.getName()); }
        }
    }

    private static boolean eligibleFile(File file, String canonicalPath, Config config, ScanContext scanCtx) {
        if (file == null) return false;
        if (!config.includeHidden && file.getName().startsWith(".")) return false;
        if (scanCtx.isExcluded(canonicalPath, file.getAbsolutePath())) return false;
        return checkAncestors(file.getParentFile(), config, scanCtx);
    }

    private static boolean eligibleDir(File dir, String canonicalPath, Config config, ScanContext scanCtx) {
        if (dir == null) return false;
        if (!config.includeHidden && dir.getName().startsWith(".")) return false;
        if (scanCtx.isExcluded(canonicalPath, dir.getAbsolutePath())) return false;
        return checkAncestors(dir, config, scanCtx);
    }

    private static boolean checkAncestors(File dir, Config config, ScanContext scanCtx) {
        if (dir == null) return true;
        String key = dir.getPath();
        Boolean cached = scanCtx.dirEligible.get(key);
        if (cached != null) return cached;
        boolean ok = true;
        if (!config.includeHidden && dir.getName().startsWith(".")) ok = false;
        else if (config.respectNomedia && new File(dir, ".nomedia").exists()) ok = false;
        else ok = checkAncestors(dir.getParentFile(), config, scanCtx);
        scanCtx.dirEligible.put(key, ok);
        return ok;
    }

    private String documentFolderName(Uri uri,Cancellation cancellation,List<String> warnings)throws IOException {
        cancellation.check();CancellationSignal signal=new CancellationSignal();
        try(Cancellation.Registration registration=cancellation.onCancel(new Runnable(){@Override public void run(){signal.cancel();}});
            Cursor cursor=context.getContentResolver().query(uri,new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},null,null,null,signal)){
            cancellation.check();if(cursor!=null&&cursor.moveToFirst())return cursor.getString(0);
        }catch(RuntimeException unavailable){cancellation.check();warnings.add("Document folder name unavailable: "+safeMessage(unavailable));}
        return "Chosen folder";
    }

    private void scanDocuments(Uri parent, String ancestor, String displayName, Config config, Cancellation cancellation, Map<String, MediaItem> found,
                               Set<String> visited, List<String> warnings, DocumentFolders.Builder documentFolders) throws IOException {
        cancellation.check();
        if (!visited.add(parent.toString()) || config.excludedPaths.contains(parent.toString())) return;
        documentFolders.add(parent.toString(),ancestor,displayName);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent));
        ArrayList<Doc> docs = new ArrayList<>();
        CancellationSignal signal=new CancellationSignal();
        try (Cancellation.Registration registration=cancellation.onCancel(new Runnable(){@Override public void run(){signal.cancel();}});
             Cursor c = context.getContentResolver().query(children, new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED}, null, null, null, signal)) {
            if (c == null) { warnings.add("Document folder cannot be read"); return; }
            while (c.moveToNext()) {
                cancellation.check();
                Doc doc = new Doc(c.getString(0), c.getString(1), c.getString(2), c.getLong(3), c.getLong(4));
                if (config.respectNomedia && ".nomedia".equals(doc.name)) return;
                docs.add(doc);
            }
        } catch (SecurityException e) { warnings.add("Document folder access revoked"); return; }
        catch (RuntimeException e) { warnings.add("Document folder: " + safeMessage(e)); return; }
        for (Doc doc : docs) {
            cancellation.check();
            if (doc.name == null || (!config.includeHidden && doc.name.startsWith("."))) continue;
            Uri uri = DocumentsContract.buildDocumentUriUsingTree(parent, doc.id);
            if (DocumentsContract.Document.MIME_TYPE_DIR.equals(doc.mime)) scanDocuments(uri, parent.toString(), doc.name, config, cancellation, found, visited, warnings, documentFolders);
            else if (doc.mime != null && (doc.mime.startsWith("video/") || isVideo(doc.name))) {
                MediaItem item = new MediaItem(uri, doc.name, doc.mime, parent.toString(), doc.size, doc.modified, 0, 0, 0, null);
                if (config.readFileMetadata) item = metadata(item);
                found.put(uri.toString(), item);
            }
        }
    }
    private static final class Doc {
        final String id, name, mime; final long size, modified;
        Doc(String id, String name, String mime, long size, long modified) {
            this.id = id; this.name = name; this.mime = mime; this.size = size; this.modified = modified;
        }
    }

    private static final Set<String> VIDEO_EXTENSIONS = new HashSet<>(Arrays.asList(
            "mp4", "mkv", "webm", "avi", "mov", "mpeg", "mpg", "m4v", "3gp", "3g2",
            "flv", "f4v", "wmv", "asf", "vob", "ts", "mts", "m2ts", "rm", "rmvb", "ogv", "divx"));

    public MediaItem metadata(MediaItem item) {
        return MetadataRepository.get(context).readBlocking(item);
    }
    public static boolean isVideo(String name) {
        if (name == null) return false;
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot + 1 >= name.length()) return false;
        int extLen = name.length() - (dot + 1);
        if (extLen > 5) return false;
        return VIDEO_EXTENSIONS.contains(name.substring(dot + 1).toLowerCase(Locale.US));
    }
    private static String mime(String name) {
        String type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(SubtitleRepository.extension(name));
        return type == null ? "video/*" : type;
    }
    public static List<MediaItem> filter(List<MediaItem> items, String query) {
        ArrayList<MediaItem> output = new ArrayList<>();
        for (MediaItem item : items) {
            if (LibrarySearch.matches(item.name,query)) output.add(item);
        }
        return output;
    }
    public static Map<String, List<MediaItem>> folders(List<MediaItem> items) {
        Map<String, List<MediaItem>> result = new LinkedHashMap<>();
        for (MediaItem item : items) {
            List<MediaItem> folder = result.get(item.parent);
            if (folder == null) { folder = new ArrayList<>(); result.put(item.parent, folder); }
            folder.add(item);
        }
        return result;
    }
    public static void sort(List<MediaItem> items, final Sort sort, final boolean ascending) {
        sortByMarkers(items, sort, ascending, null, 7, 0L, Long.MIN_VALUE);
    }
    public static void sort(List<MediaItem> items, final Sort sort, final boolean ascending, final StateLookup states) {
        MediaItem candidate = lastPlayed(items, states);
        PlaybackStateStore.State selected = candidate == null ? null : states.state(candidate.uri);
        long threshold = selected == null ? Long.MIN_VALUE : LibraryMarkers.badgeThreshold(selected.lastWatchMs, selected.finishedMs);
        sort(items,sort,ascending,states,7,System.currentTimeMillis(),threshold);
    }
    public static MediaItem lastPlayed(List<MediaItem> items, StateLookup states) {
        MediaItem candidate = null; long latest = 0;
        if (states != null) for (MediaItem item : items) {
            long watch = states.state(item.uri).lastWatchMs;
            if (watch > latest) { latest = watch; candidate = item; }
        }
        return candidate;
    }
    public static MediaItem lastPlayedByMarkers(List<MediaItem> items, MarkerLookup markers) {
        MediaItem candidate = null; long latest = 0;
        if (markers != null) for (MediaItem item : items) {
            long watch = markers.marker(item.uri).lastWatchMs;
            if (watch > latest) { latest = watch; candidate = item; }
        }
        return candidate;
    }
    public static void sort(List<MediaItem> items, final Sort sort, final boolean ascending,
                            final StateLookup states, final int newDays, final long now, final long threshold) {
        MarkerLookup markers = states == null ? null : new MarkerLookup() {
            @Override public PlaybackStateStore.MarkerState marker(Uri uri) {
                return PlaybackStateStore.MarkerState.from(states.state(uri));
            }
        };
        sortByMarkers(items, sort, ascending, markers, newDays, now, threshold);
    }

    /** Precomputed per-item sort key avoiding O(N log N) state lookups, flag recomputations, and suffix allocations. */
    static final class SortKey {
        final MediaItem item;
        final int flags;
        final long lastWatchMs;
        final String suffix;
        final int originalIndex;

        SortKey(MediaItem item, int flags, long lastWatchMs, String suffix, int originalIndex) {
            this.item = item;
            this.flags = flags;
            this.lastWatchMs = lastWatchMs;
            this.suffix = suffix;
            this.originalIndex = originalIndex;
        }
    }

    static SortKey makeSortKey(MediaItem item, int originalIndex, Sort sort, MarkerLookup markers,
                               int newDays, long now, long threshold) {
        PlaybackStateStore.MarkerState s = markers == null ? PlaybackStateStore.MarkerState.EMPTY : markers.marker(item.uri);
        int flags = LibraryMarkers.flags(s.watched, s.lastWatchMs, s.finishedMs, s.fileTimeOverrideMs,
                item.modifiedMs, newDays, now, threshold);
        String suffix = sort == Sort.TYPE ? sortSuffix(item) : null;
        return new SortKey(item, flags, s.lastWatchMs, suffix, originalIndex);
    }

    static int compareSortKeys(SortKey ka, SortKey kb, Sort sort, boolean ascending, boolean hasMarkers) {
        MediaItem a = ka.item, b = kb.item;
        int value;
        switch (sort) {
            case DATE: value = Long.compare(a.modifiedMs, b.modifiedMs); break;
            case SIZE: value = Long.compare(a.size, b.size); break;
            case DURATION: value = Long.compare(a.durationMs, b.durationMs); break;
            case RESOLUTION: value = compareResolution(a, b); break;
            case TYPE: value = compareTypeStrings(ka.suffix, kb.suffix); break;
            case FOLDER: value = a.parent.compareToIgnoreCase(b.parent); break;
            case FRAME_RATE: value = Float.compare(a.frameRate, b.frameRate); break;
            case WATCH_TIME: value = hasMarkers ? Long.compare(ka.lastWatchMs, kb.lastWatchMs) : 0; break;
            case WATCH_STATE: value = LibraryMarkers.compareStatus(ka.flags, kb.flags); break;
            default: value = naturalCompare(a.name, b.name);
        }
        if (value != 0) return ascending ? value : -value;
        // Compound sort rules reverse only the selected primary key.
        // Local Path compares only its parent key; equal parents retain input order.
        if (sort == Sort.FOLDER) return 0;
        if (sort == Sort.RESOLUTION) { value = Float.compare(b.frameRate, a.frameRate); if (value != 0) return value; }
        if (sort == Sort.FRAME_RATE) { value = compareResolution(b, a); if (value != 0) return value; }
        if (sort != Sort.NAME) { value = naturalCompare(a.name, b.name); if (value != 0) return value; }
        if (sort != Sort.WATCH_STATE) { value = LibraryMarkers.compareStatus(ka.flags, kb.flags); if (value != 0) return value; }
        if (sort != Sort.WATCH_TIME && hasMarkers) { value = Long.compare(kb.lastWatchMs, ka.lastWatchMs); if (value != 0) return value; }
        return 0; // Stable input ties; no invented URI comparison for compound choices.
    }

    public static void sortByMarkers(List<MediaItem> items, final Sort sort, final boolean ascending,
                                     final MarkerLookup markers, final int newDays, final long now, final long threshold) {
        final int n = items.size();
        if (n <= 1) return;
        final boolean hasMarkers = markers != null;
        final SortKey[] keys = new SortKey[n];
        for (int i = 0; i < n; i++) {
            keys[i] = makeSortKey(items.get(i), i, sort, markers, newDays, now, threshold);
        }
        Arrays.sort(keys, new Comparator<SortKey>() {
            @Override public int compare(SortKey ka, SortKey kb) {
                return compareSortKeys(ka, kb, sort, ascending, hasMarkers);
            }
        });
        for (int i = 0; i < n; i++) {
            items.set(i, keys[i].item);
        }
    }
    /** Reference local-video key compares coded height, then coded width, rather than area. */
    private static int compareResolution(MediaItem a,MediaItem b){
        int height=Integer.compare(a.height,b.height);
        return height!=0?height:Integer.compare(a.width,b.width);
    }
    private static int compareTypeStrings(String left, String right){
        return left==null?(right==null?0:-1):right==null?1:left.compareToIgnoreCase(right);
    }
    private static String sortSuffix(MediaItem item){
        String name=item.file!=null?item.file.getName():item.name;
        int dot=name.lastIndexOf('.');return dot<0?null:name.substring(dot+1);
    }
    /** Replacement ordering: decimal runs compare by magnitude without integer overflow. */
    public static int naturalCompare(String a, String b) {
        int left = 0, right = 0;
        while (left < a.length() && right < b.length()) {
            char x = Character.toLowerCase(a.charAt(left)), y = Character.toLowerCase(b.charAt(right));
            if (x >= '0' && x <= '9' && y >= '0' && y <= '9') {
                int endA = left, endB = right;
                while (endA < a.length() && a.charAt(endA) >= '0' && a.charAt(endA) <= '9') endA++;
                while (endB < b.length() && b.charAt(endB) >= '0' && b.charAt(endB) <= '9') endB++;
                int significantA = left, significantB = right;
                while (significantA < endA - 1 && a.charAt(significantA) == '0') significantA++;
                while (significantB < endB - 1 && b.charAt(significantB) == '0') significantB++;
                int value = Integer.compare(endA - significantA, endB - significantB);
                if (value != 0) return value;
                for (int i = 0; i < endA - significantA; i++) {
                    value = a.charAt(significantA + i) - b.charAt(significantB + i);
                    if (value != 0) return value;
                }
                // Equal magnitudes still order their written digits. The
                // natural sort places Clip02 before Clip2 rather than
                // leaving that decision to URI identity or a later suffix.
                for (int i = 0; i < Math.min(endA - left, endB - right); i++) {
                    value = a.charAt(left + i) - b.charAt(right + i);
                    if (value != 0) return value;
                }
                value = Integer.compare(endA - left, endB - right);
                if (value != 0) return value;
                left = endA; right = endB;
            } else { if (x != y) return x - y; left++; right++; }
        }
        return Integer.compare(a.length() - left, b.length() - right);
    }

    public InputStream open(MediaItem item) throws IOException {
        if ("file".equals(item.uri.getScheme())) return new FileInputStream(new File(item.uri.getPath()));
        InputStream stream = context.getContentResolver().openInputStream(item.uri);
        if (stream == null) throw new IOException("Media source unavailable");
        return stream;
    }
    private long sourceSize(MediaItem item) {
        if(item.file!=null)return item.file.length();
        if("file".equals(item.uri.getScheme()))return new File(item.uri.getPath()).length();
        return uriSize(item.uri);
    }
    /** Metadata length is advisory for Copy and mandatory for Move; unknown remains -1. */
    private long uriSize(Uri uri) {
        long size=-1;
        try(AssetFileDescriptor descriptor=context.getContentResolver().openAssetFileDescriptor(uri,"r")) {
            if(descriptor!=null)size=descriptor.getLength();
        }catch(IOException|RuntimeException ignored) { }
        if(size>=0)return size;
        try(Cursor cursor=context.getContentResolver().query(uri,new String[]{OpenableColumns.SIZE},null,null,null)) {
            if(cursor!=null&&cursor.moveToFirst()) {
                int column=cursor.getColumnIndex(OpenableColumns.SIZE);
                if(column>=0&&!cursor.isNull(column))size=cursor.getLong(column);
            }
        }catch(RuntimeException ignored) { }
        return size;
    }
    public MediaItem describe(Uri uri) {
        if ("file".equals(uri.getScheme())) {
            File file = new File(uri.getPath());
            return new MediaItem(uri, file.getName(), mime(file.getName()), file.getParent(), file.length(), file.lastModified(), 0, 0, 0, file);
        }
        String name = uri.getLastPathSegment(), type = null, parent = "Media"; long size = 0;
        try {
            type = context.getContentResolver().getType(uri);
            try (Cursor c = context.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
                if (c != null && c.moveToFirst()) { name = c.getString(0); size = c.getLong(1); }
            }
            // Document IDs are opaque. Only an actual directory scan supplies positive parent context.
        } catch (RuntimeException ignored) { }
        return new MediaItem(uri, name, type, parent, size, 0, 0, 0, 0, null);
    }
    public Uri rename(MediaItem item, String name) throws IOException {
        validName(name);
        if (DocumentsContract.isDocumentUri(context, item.uri)) {
            Uri renamed = DocumentsContract.renameDocument(context.getContentResolver(), item.uri, name);
            if (renamed == null) throw new IOException("Provider refused rename");
            return renamed;
        }
        if ("content".equals(item.uri.getScheme()) && Build.VERSION.SDK_INT >= 29) {
            ContentValues values = new ContentValues(); values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            if (context.getContentResolver().update(item.uri, values, null, null) <= 0) throw new IOException("Provider refused rename");
            return item.uri;
        }
        if (item.file != null && item.file.getParentFile().canWrite()) {
            File target = new File(item.file.getParentFile(), name);
            if (target.exists()) throw new IOException("A file with that name exists");
            if (!item.file.renameTo(target)) throw new IOException("File rename failed");
            scan(item.file, target);
            if ("content".equals(item.uri.getScheme())) try {
                ContentValues values = new ContentValues(); values.put(MediaStore.MediaColumns.DATA, target.getPath()); values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                if (context.getContentResolver().update(item.uri, values, null, null) > 0) return item.uri;
            } catch (RuntimeException ignored) { }
            return Uri.fromFile(target);
        }
        throw new IOException("Source cannot be renamed; choose a writable document folder");
    }
    public void delete(MediaItem item) throws IOException {
        if (DocumentsContract.isDocumentUri(context, item.uri)) {
            if (!DocumentsContract.deleteDocument(context.getContentResolver(), item.uri)) throw new IOException("Provider refused deletion");
        } else if ("content".equals(item.uri.getScheme())) {
            if (context.getContentResolver().delete(item.uri, null, null) <= 0) throw new IOException("Provider refused deletion");
        } else if (item.file != null) {
            if (!item.file.delete()) throw new IOException("File deletion failed");
            scan(item.file);
        } else throw new IOException("Source cannot be deleted");
    }
    public Uri copyTo(MediaItem item, File folder, boolean move, Cancellation cancellation) throws IOException {
        return copyTo(item,folder,move,cancellation,null);
    }
    public Uri copyTo(MediaItem item, File folder, boolean move, Cancellation cancellation, TransferProgress progress) throws IOException {
        return copyToFile(item,folder,item.name,false,move,cancellation,progress);
    }
    /** Exact family name: conflict is an error, never an independent alternate. */
    public Uri copyToNamed(MediaItem item, File folder, String name, boolean move, Cancellation cancellation, TransferProgress progress) throws IOException {
        return copyToFile(item,folder,name,true,move,cancellation,progress);
    }
    private Uri copyToFile(final MediaItem item,File folder,String name,boolean exact,final boolean move,final Cancellation cancellation,TransferProgress progress)throws IOException {
        cancellation.check();
        final MoveProof proof = move ? prepareMove(item, progress) : null;
        return copyVerifiedFile(folder,name,exact,move,sourceSize(item),new FileTransferSource() {
            @Override public InputStream open() throws IOException { return MediaRepository.this.open(item); }
        },cancellation,move ? proof : progress,new FileTransferCompletion() {
            @Override public void complete(File target) throws IOException {
                scan(target);
                if(move)proof.remove(Uri.fromFile(target),cancellation);
            }
        });
    }
    interface FileTransferSource { InputStream open() throws IOException; }
    interface FileTransferCompletion { void complete(File target) throws IOException; }
    /** Local-file state machine is host-testable; completion runs only after target readback verification. */
    static Uri copyVerifiedFile(File folder,String name,boolean exact,boolean move,long expectedSize,
            FileTransferSource source,Cancellation cancellation,TransferProgress progress,
            FileTransferCompletion completion)throws IOException {
        cancellation.check();
        if (!folder.isDirectory()) throw new IOException("Destination is not a folder");
        validName(name);
        if(exact) {
            File[] children=folder.listFiles();if(children==null)throw new IOException("Destination listing unavailable");
            for(File child:children)if(child.getName().equalsIgnoreCase(name))throw new IOException("Destination name already exists: "+name);
        }
        File target = null;
        File staging = File.createTempFile(".mpvtv-", ".part", folder);
        boolean committed = false;
        Throwable failure=null;
        try {
            TransferSummary written;
            try (InputStream input = source.open(); FileOutputStream output = new FileOutputStream(staging)) {
                written=transfer(input,output,cancellation,progress);output.getFD().sync();
            }
            cancellation.check();
            // Reserve a free name before committing; never overwrite an existing copy.
            for(int attempt=0;attempt<(exact?1:10000);attempt++) {
                cancellation.check();File candidate=new File(folder,attempt==0?name:CopyNames.numbered(name,attempt));
                if(candidate.createNewFile()){target=candidate;break;}
            }
            if(target==null)throw new IOException(exact?"Destination name already exists: "+name:"No free destination name");
            cancellation.check();
            if (!staging.renameTo(target)) throw new IOException("Cannot finish copy");
            try(InputStream input=new FileInputStream(target)) {
                verifyTransfer(expectedSize,move,written,target.length(),readDigest(input,cancellation));
            }
            bindMove(progress, Uri.fromFile(target), written);
            committed=true;completion.complete(target);
            return Uri.fromFile(target);
        }catch(IOException|RuntimeException error){failure=error;throw error;}
        finally {
            if (!committed) {
                boolean removed=!staging.exists() || staging.delete();
                if(target!=null && target.exists() && !target.delete())throw new TransferCleanupException(Uri.fromFile(target),failure);
                if(!removed)throw new TransferCleanupException(Uri.fromFile(staging),failure);
            }
        }
    }
    public Uri copyTo(MediaItem item, Uri tree, boolean move, Cancellation cancellation) throws IOException {
        return copyTo(item,tree,move,cancellation,null);
    }
    public Uri copyTo(MediaItem item, Uri tree, boolean move, Cancellation cancellation, TransferProgress progress) throws IOException {
        return copyToDocument(item,tree,item.name,false,move,cancellation,progress);
    }
    public Uri copyToNamed(MediaItem item,Uri tree,String name,boolean move,Cancellation cancellation,TransferProgress progress)throws IOException {
        return copyToDocument(item,tree,name,true,move,cancellation,progress);
    }
    private Uri copyToDocument(MediaItem item,Uri tree,String requestedName,boolean exact,boolean move,Cancellation cancellation,TransferProgress progress)throws IOException {
        cancellation.check();validName(requestedName);long expectedSize=sourceSize(item);
        MoveProof proof = move ? prepareMove(item, progress) : null;
        if (move) progress = proof;
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        Set<String> names=new HashSet<>(),identities=new HashSet<>();
        identities.add(DocumentsContract.getDocumentId(parent));
        Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(parent,DocumentsContract.getDocumentId(parent));
        try(Cursor c=context.getContentResolver().query(children,new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME,DocumentsContract.Document.COLUMN_DOCUMENT_ID},null,null,null)) {
            if(c==null)throw new IOException("Destination listing unavailable");
            while(c.moveToNext()){cancellation.check();String name=c.getString(0);if(name!=null)names.add(exact?name.toLowerCase(java.util.Locale.US):name);identities.add(c.getString(1));}
        }
        String name=requestedName;int number=0;
        if(exact && names.contains(name.toLowerCase(java.util.Locale.US)))throw new IOException("Destination name already exists: "+name);
        while(!exact && names.contains(name)){if(++number>=10000)throw new IOException("No free destination name");name=CopyNames.numbered(requestedName,number);}
        cancellation.check();
        Uri target = DocumentsContract.createDocument(context.getContentResolver(), parent, item.mimeType, name);
        if (target == null) throw new IOException("Cannot create destination document");
        {
            // A returned URI is not owned output until its identity and immediate
            // parent are verified. Unexpected identities must never enter cleanup.
            if(!parent.getAuthority().equals(target.getAuthority()) || !DocumentsContract.isDocumentUri(context,target))
                throw new IOException("Provider returned an unexpected document; it was left untouched");
            String targetId=DocumentsContract.getDocumentId(target);
            if(identities.contains(targetId))
                throw new IOException("Provider returned an existing document; it was left untouched");
            boolean immediateChild=false;
            try(Cursor c=context.getContentResolver().query(children,new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID},null,null,null)) {
                if(c==null)throw new IOException("Cannot verify destination parent; returned document was left untouched");
                while(c.moveToNext())if(targetId.equals(c.getString(0)))immediateChild=true;
            }
            if(!immediateChild)throw new IOException("Provider returned a document outside the destination folder; it was left untouched");
        }
        boolean committed = false;
        Throwable failure=null;
        try {
            if(exact && !name.equals(describe(target).name))throw new IOException("Provider changed planned destination name; transfer was stopped");
            TransferSummary written;
            try (InputStream input = open(item); OutputStream output = context.getContentResolver().openOutputStream(target, "w")) {
                if (output == null) throw new IOException("Destination unavailable");
                written=transfer(input,output,cancellation,progress);output.flush();
            }
            cancellation.check();
            try(InputStream input=context.getContentResolver().openInputStream(target)) {
                if(input==null)throw new IOException("Destination cannot be read for verification");
                verifyTransfer(expectedSize,move,written,uriSize(target),readDigest(input,cancellation));
            }
            bindMove(progress, target, written);
            committed = true;
            if (move) proof.remove(target,cancellation);
            return target;
        }catch(IOException|RuntimeException error){failure=error;throw error;}
        finally {
            if (!committed) {
                try {
                    if(!DocumentsContract.deleteDocument(context.getContentResolver(),target))throw new IOException("Provider refused partial output deletion");
                }catch(Exception cleanup){
                    TransferCleanupException result=new TransferCleanupException(target,failure);
                    result.addSuppressed(cleanup);throw result;
                }
            }
        }
    }
    public Intent shareIntent(MediaItem item) throws IOException {
        Uri share = item.uri;
        if ("file".equals(share.getScheme())) share = SharedMediaProvider.register(context, item.file == null ? new File(share.getPath()) : item.file);
        Intent intent = new Intent(Intent.ACTION_SEND).setType(item.mimeType).putExtra(Intent.EXTRA_STREAM, share)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setClipData(android.content.ClipData.newRawUri(item.name, share));
        return intent;
    }
    /** Share each selected file with an explicit read grant and matching ClipData. */
    public Intent shareIntent(List<MediaItem> items) throws IOException {
        if (items == null || items.isEmpty()) throw new IOException("Select media to share");
        if (items.size() == 1) return shareIntent(items.get(0));
        ArrayList<Uri> streams = new ArrayList<>();
        boolean videos = true, audio = true;
        for (MediaItem item : items) {
            Uri stream = item.uri;
            if ("file".equals(stream.getScheme()))
                stream = SharedMediaProvider.register(context, item.file == null ? new File(stream.getPath()) : item.file);
            streams.add(stream);
            videos &= item.mimeType != null && item.mimeType.startsWith("video/");
            audio &= item.mimeType != null && item.mimeType.startsWith("audio/");
        }
        android.content.ClipData clip = android.content.ClipData.newRawUri(items.get(0).name, streams.get(0));
        for (int i = 1; i < streams.size(); i++) clip.addItem(new android.content.ClipData.Item(streams.get(i)));
        Intent intent = new Intent(Intent.ACTION_SEND_MULTIPLE).setType(videos ? "video/*" : audio ? "audio/*" : "*/*")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, streams).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setClipData(clip);
        return intent;
    }
    static final class TransferSummary {
        final long bytes;
        final byte[] sha256;
        TransferSummary(long bytes,byte[] sha256) { this.bytes=bytes;this.sha256=sha256; }
    }
    static TransferSummary transfer(InputStream input, OutputStream output, Cancellation cancellation) throws IOException {
        return transfer(input,output,cancellation,null);
    }
    static TransferSummary transfer(InputStream input, OutputStream output, Cancellation cancellation, TransferProgress progress) throws IOException {
        MessageDigest hash=newSha256();byte[] buffer = new byte[65536]; int count;
        long bytes=0;
        cancellation.check();
        while ((count = input.read(buffer)) >= 0) {
            cancellation.check();output.write(buffer, 0, count);hash.update(buffer,0,count);bytes+=count;
            if(progress!=null)progress.transferred(bytes);
            cancellation.check();
        }
        return new TransferSummary(bytes,hash.digest());
    }
    private static TransferSummary readDigest(InputStream input,Cancellation cancellation)throws IOException {
        MessageDigest hash=newSha256();byte[] buffer=new byte[65536];int count;long bytes=0;
        cancellation.check();
        while((count=input.read(buffer))>=0) {
            cancellation.check();
            if(count>0){hash.update(buffer,0,count);bytes+=count;}
        }
        return new TransferSummary(bytes,hash.digest());
    }
    private static MessageDigest newSha256() {
        try{return MessageDigest.getInstance("SHA-256");}
        catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    private static void verifyTransfer(long expectedSize,boolean move,TransferSummary written,
            long targetSize,TransferSummary readback)throws IOException {
        if (move) requireMoveSize(expectedSize);
        if(expectedSize>=0&&written.bytes!=expectedSize)throw new IOException("Source size changed during transfer");
        if(targetSize>=0&&targetSize!=written.bytes)throw new IOException("Destination size mismatch");
        if(readback.bytes!=written.bytes||!MessageDigest.isEqual(readback.sha256,written.sha256))
            throw new IOException("Destination readback verification failed");
    }
    private void scan(File... files) {
        String[] paths = new String[files.length];
        for (int i = 0; i < files.length; i++) paths[i] = files[i].getPath();
        MediaScannerConnection.scanFile(context, paths, null, null);
    }
    private static void validName(String name) throws IOException {
        if (name == null || name.trim().isEmpty() || name.equals(".") || name.equals("..")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) throw new IOException("Invalid file name");
    }
    private static String safeMessage(Exception e) { return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(); }
}
