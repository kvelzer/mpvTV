// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.DocumentsContract;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.AtomicFile;
import android.webkit.MimeTypeMap;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Whole-folder Copy/Move through a unique staging directory and a durable journal.
 * Existing destinations are never overwritten. Move uses strict two-phase execution:
 * all entries are copied, published, digest-verified, and state-repaired before any
 * local source file is unlinked via checked identity verification.
 */
public final class FolderTransfer {
    private static final int MAX_ENTRIES = 4096, MAX_DEPTH = 64, BUFFER = 64 * 1024;
    static final String JOURNAL = "folder-transfer-v1.json";
    private static final Object RUN_LOCK = new Object();
    private static volatile boolean running;

    public interface Progress {
        void update(int completed, int total, long bytes, String name);
    }
    private interface DestinationVerifier {
        boolean matches(String destination,long expectedSize,String expectedDigest,Cancellation cancellation)throws IOException;
    }

    public static final class Proposal {
        public final String source;
        public final Uri destinationTree;
        public final boolean move;
        public final int files, directories;
        public final long bytes;
        private final Record record;
        private Proposal(Record record, int directories) {
            this.record = record;
            source = record.source;
            destinationTree = Uri.parse(record.tree);
            move = record.move;
            files = record.entries.size();
            this.directories = directories;
            long total = 0;
            for (Entry entry : record.entries) total += entry.size;
            bytes = total;
        }
        public Result execute(Context context, Cancellation cancellation, Progress progress) throws IOException {
            return run(context, record, cancellation, progress, false);
        }
    }

    public static final class Result {
        public final Uri destination;
        public final int files;
        public final boolean move, recovered;
        public final List<String> warnings;
        // Never retry KEPT paths automatically: they can now belong to another file.
        public boolean needsReview() { return move && !warnings.isEmpty(); }
        private Result(Uri destination, int files, boolean move, boolean recovered, List<String> warnings) {
            this.destination = destination;
            this.files = files;
            this.move = move;
            this.recovered = recovered;
            this.warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
        }
    }

    private static final class Entry {
        String relative, status = "PENDING", destination, tempDestination, sha256;
        long size;
        long parentDev = -1, parentIno = -1, sourceDev = -1, sourceIno = -1, sourceMtime;
        boolean video, subtitle, stateRepaired;
        Entry() { }
        Entry(String relative, long size, boolean video, boolean subtitle,
                long parentDev, long parentIno, long sourceDev, long sourceIno, long sourceMtime) {
            this.relative = relative;
            this.size = size;
            this.video = video;
            this.subtitle = subtitle;
            this.parentDev = parentDev;
            this.parentIno = parentIno;
            this.sourceDev = sourceDev;
            this.sourceIno = sourceIno;
            this.sourceMtime = sourceMtime;
        }
        JSONObject json() throws JSONException {
            JSONObject value = new JSONObject();
            value.put("relative", relative).put("size", size).put("status", status)
                    .put("video", video).put("subtitle", subtitle).put("stateRepaired", stateRepaired);
            if (parentDev >= 0) value.put("parentDev", parentDev);
            if (parentIno >= 0) value.put("parentIno", parentIno);
            if (sourceDev >= 0) value.put("sourceDev", sourceDev);
            if (sourceIno >= 0) value.put("sourceIno", sourceIno);
            if (sourceIno >= 0) value.put("sourceMtime", sourceMtime);
            if (destination != null) value.put("destination", destination);
            if (tempDestination != null) value.put("tempDestination", tempDestination);
            if (sha256 != null) value.put("sha256", sha256);
            return value;
        }
        static Entry read(JSONObject value) throws JSONException, IOException {
            Entry entry = new Entry();
            entry.relative = relative(value.getString("relative"));
            entry.size = value.getLong("size");
            entry.status = value.getString("status");
            entry.video = value.optBoolean("video");
            entry.subtitle = value.optBoolean("subtitle");
            entry.stateRepaired = value.optBoolean("stateRepaired");
            entry.parentDev = value.optLong("parentDev", -1);
            entry.parentIno = value.optLong("parentIno", -1);
            entry.sourceDev = value.optLong("sourceDev", -1);
            entry.sourceIno = value.optLong("sourceIno", -1);
            entry.sourceMtime = value.optLong("sourceMtime", 0);
            entry.destination = value.isNull("destination") ? null : value.optString("destination", null);
            entry.tempDestination = value.isNull("tempDestination") ? null : value.optString("tempDestination", null);
            entry.sha256 = value.isNull("sha256") ? null : value.optString("sha256", null);
            if (entry.size < 0 || !("PENDING".equals(entry.status) || "COPIED".equals(entry.status)
                    || "REMOVED".equals(entry.status) || "KEPT".equals(entry.status)
                    || "ABSENT".equals(entry.status) || "UNVERIFIED".equals(entry.status)))
                throw new IOException("Invalid folder transfer entry");
            return entry;
        }
    }

    private static final class Record {
        int version = 2;
        String id, source, tree, stage, finalUri, phase = "COPYING";
        boolean move;
        final List<Entry> entries = new ArrayList<>();
        final List<String> directories = new ArrayList<>();
        final List<String> warnings = new ArrayList<>();
        JSONObject json() throws JSONException {
            JSONObject value = new JSONObject();
            value.put("version", version).put("id", id).put("source", source).put("tree", tree)
                    .put("move", move).put("phase", phase);
            if (stage != null) value.put("stage", stage);
            if (finalUri != null) value.put("finalUri", finalUri);
            JSONArray outputs = new JSONArray();
            for (Entry entry : entries) outputs.put(entry.json());
            value.put("entries", outputs);
            value.put("directories", new JSONArray(directories));
            value.put("warnings", new JSONArray(warnings));
            return value;
        }
        static Record read(JSONObject value) throws JSONException, IOException {
            int version = value.getInt("version");
            if (version != 1 && version != 2) throw new IOException("Unsupported folder transfer journal");
            Record record = new Record();
            record.version = version;
            record.id = value.getString("id");
            try { UUID.fromString(record.id); } catch (IllegalArgumentException bad) { throw new IOException("Invalid transfer id", bad); }
            record.source = new File(value.getString("source")).getCanonicalPath();
            record.tree = value.getString("tree");
            record.move = value.getBoolean("move");
            record.phase = value.getString("phase");
            if (!"COPYING".equals(record.phase) && !"FINALIZING".equals(record.phase)
                    && !"CLEANING_SOURCE".equals(record.phase))
                throw new IOException("Invalid folder transfer phase");
            record.stage = value.isNull("stage") ? null : value.optString("stage", null);
            record.finalUri = value.isNull("finalUri") ? null : value.optString("finalUri", null);
            JSONArray entries = value.getJSONArray("entries");
            if (entries.length() > MAX_ENTRIES) throw new IOException("Transfer journal is too large");
            Set<String> paths = new HashSet<>();
            for (int i = 0; i < entries.length(); i++) {
                Entry entry = Entry.read(entries.getJSONObject(i));
                if (!paths.add(entry.relative)) throw new IOException("Duplicate transfer entry");
                record.entries.add(entry);
            }
            JSONArray directories = value.optJSONArray("directories");
            if (directories != null) for (int i = 0; i < directories.length(); i++)
                record.directories.add(relativeDirectory(directories.getString(i)));
            JSONArray warnings = value.optJSONArray("warnings");
            if (warnings != null) for (int i = 0; i < warnings.length(); i++) record.warnings.add(warnings.getString(i));
            return record;
        }
    }

    private FolderTransfer() { }

    public static boolean isRunning() {
        return running;
    }

    static File journalFile(Context context) {
        File files = context.getFilesDir();
        File dataRoot = files != null && files.getParentFile() != null
                ? files.getParentFile()
                : (context.getApplicationInfo().dataDir != null
                        ? new File(context.getApplicationInfo().dataDir)
                        : null);
        if (dataRoot != null) return new File(new File(dataRoot, "no_backup"), JOURNAL);
        return new File(files, JOURNAL);
    }

    static boolean journalExists(File base) {
        for (File candidate : Arrays.asList(base, new File(base + ".bak"))) {
            try {
                Os.lstat(candidate.getPath());
                return true;
            } catch (ErrnoException missing) {
                if (missing.errno != OsConstants.ENOENT) return true;
            }
        }
        return false;
    }

    public static boolean recoveryPending(Context context) {
        return journalExists(journalFile(context));
    }

    /** Scan a local folder without writing. The destination is an ACTION_OPEN_DOCUMENT_TREE URI. */
    public static Proposal prepare(Context context, String source, Uri destinationTree,
            boolean move, Cancellation cancellation) throws IOException {
        synchronized (DirectoryMutationGuard.FILE_ACTION_LOCK) {
            synchronized (DirectoryRenameJournal.LOCK) {
                DirectoryMutationGuard.requireNoSessions();
                if (new DirectoryMutationGuard(context).pending())
                    throw new IOException("Finish the interrupted folder operation first");
            }
        }
        if (source == null || destinationTree == null || !"content".equals(destinationTree.getScheme()))
            throw new IOException("Choose a document destination folder");
        File root = new File(source).getCanonicalFile();
        if (!root.isDirectory() || !source.equals(root.getPath()))
            throw new IOException("A canonical readable local source folder is required");
        rejectSourceDestinationOverlap(context, root, destinationTree);
        Record record = new Record();
        record.id = UUID.randomUUID().toString();
        record.source = root.getPath();
        record.tree = destinationTree.toString();
        record.move = move;
        int[] directories = {0};
        scan(root, root, 0, record, directories, cancellation);
        if (record.entries.size() + record.directories.size() > MAX_ENTRIES)
            throw new IOException("Folder exceeds the 4096-entry transfer limit");
        Collections.sort(record.directories);
        Collections.sort(record.entries, (left, right) -> left.relative.compareTo(right.relative));
        return new Proposal(record, directories[0]);
    }

    private static void scan(File root, File folder, int depth, Record record, int[] count,
            Cancellation cancellation) throws IOException {
        cancellation.check();
        if (depth > MAX_DEPTH) throw new IOException("Folder nesting exceeds 64 levels");
        File[] children = folder.listFiles();
        if (children == null) throw new IOException("Cannot read source folder: " + folder);
        StructStat dirStat = lstatOrThrow(folder, "Cannot stat source folder: ");
        Set<String> folded = new HashSet<>();
        for (File child : children) {
            cancellation.check();
            File canonical = child.getCanonicalFile();
            if (!canonical.equals(child.getAbsoluteFile()))
                throw new IOException("Linked or aliased source entries are not supported: " + child);
            String name = child.getName();
            if (name.isEmpty() || ".".equals(name) || "..".equals(name) || name.indexOf('/') >= 0
                    || !folded.add(name.toLowerCase(Locale.ROOT)))
                throw new IOException("Unsafe or case-equivalent source name: " + name);
            String relative = recordRelative(record, root, canonical);
            StructStat childStat = lstatOrThrow(canonical, "Cannot stat source entry: ");
            if (OsConstants.S_ISDIR(childStat.st_mode)) {
                count[0]++;
                record.directories.add(relative);
                scan(root, canonical, depth + 1, record, count, cancellation);
            } else if (OsConstants.S_ISREG(childStat.st_mode)) {
                if (!canonical.canRead()) throw new IOException("Unreadable source file: " + canonical);
                if (record.move && childStat.st_nlink != 1)
                    throw new IOException("Hardlinked source files cannot be safely moved: " + canonical);
                record.entries.add(new Entry(relative, childStat.st_size, MediaRepository.isVideo(name),
                        SubtitleRepository.isSubtitle(name), dirStat.st_dev, dirStat.st_ino,
                        childStat.st_dev, childStat.st_ino, childStat.st_mtime));
            } else {
                throw new IOException("Special source entries are not supported: " + child);
            }
        }
    }

    private static StructStat lstatOrThrow(File path, String prefix) throws IOException {
        try {
            return Os.lstat(path.getPath());
        } catch (ErrnoException e) {
            throw new IOException(prefix + path, e);
        }
    }

    private static String recordRelative(Record record, File root, File file) throws IOException {
        String path = file.getPath(), base = root.getPath();
        if (!path.startsWith(base + File.separator)) throw new IOException("Source escaped its folder");
        return relative(path.substring(base.length() + 1).replace(File.separatorChar, '/'));
    }

    private static File resolveVolumeRoot(Context context, String volumeId) {
        if ("primary".equals(volumeId)) return Environment.getExternalStorageDirectory();
        if (Build.VERSION.SDK_INT >= 30) {
            File dir = Api30.volumeDirectory(context, volumeId);
            if (dir != null) return dir;
        }
        File[] appDirs = context.getExternalFilesDirs(null);
        if (appDirs != null) {
            String marker = "/" + volumeId + "/";
            for (File appDir : appDirs) {
                if (appDir == null) continue;
                String path = appDir.getPath();
                int idx = path.indexOf(marker);
                if (idx >= 0) return new File(path.substring(0, idx + volumeId.length() + 1));
            }
        }
        File candidate = new File("/storage", volumeId);
        return candidate.isDirectory() ? candidate : null;
    }

    private static void rejectSourceDestinationOverlap(Context context, File source, Uri tree) throws IOException {
        String id;
        try { id = DocumentsContract.getTreeDocumentId(tree); }
        catch (RuntimeException bad) { throw new IOException("Invalid document destination", bad); }
        int colon = id.indexOf(':');
        if (colon <= 0) return;
        String volumeId = id.substring(0, colon);
        String relative = id.substring(colon + 1);
        File volumeRoot = resolveVolumeRoot(context, volumeId);
        if (volumeRoot != null) {
            File destination = relative.isEmpty() ? volumeRoot.getCanonicalFile()
                    : new File(volumeRoot, relative).getCanonicalFile();
            String base = source.getPath(), target = destination.getPath();
            if (target.equals(base) || target.startsWith(base + File.separator))
                throw new IOException("The destination cannot be the source folder or its subfolder");
        }
    }

    /** Resume the one interrupted operation. No unrecorded destination is adopted or deleted. */
    public static Result recover(Context context, Cancellation cancellation, Progress progress) throws IOException {
        Record record;
        synchronized (DirectoryMutationGuard.FILE_ACTION_LOCK) {
            synchronized (DirectoryRenameJournal.LOCK) {
                record = read(context);
            }
        }
        if (record == null) throw new IOException("No interrupted folder Copy/Move");
        return run(context, record, cancellation, progress, true);
    }

    private static Result run(Context context, Record record, Cancellation cancellation,
            Progress progress, boolean recovery) throws IOException {
        synchronized (RUN_LOCK) {
            if (running) throw new IOException("Another folder Copy/Move is already running");
            running = true;
        }
        try {
            synchronized (DirectoryMutationGuard.FILE_ACTION_LOCK) {
                synchronized (DirectoryRenameJournal.LOCK) {
                    DirectoryMutationGuard.requireNoSessions();
                    if (!recovery && new DirectoryMutationGuard(context).pending())
                        throw new IOException("Finish the pending folder operation before starting another");
                    Record current = read(context);
                    if (recovery) {
                        if (current == null || !current.id.equals(record.id))
                            throw new IOException("Folder transfer recovery record changed");
                    } else {
                        if (current != null) throw new IOException("Another folder Copy/Move is already active");
                        save(context, record);
                        DirectoryMutationGuard.changed(journalFile(context));
                    }
                }
            }
            boolean recovered = recovery || !"COPYING".equals(record.phase) || record.stage != null;
            try {
                Uri tree = Uri.parse(record.tree);
                Uri destinationRoot = DocumentsContract.buildDocumentUriUsingTree(tree,
                        DocumentsContract.getTreeDocumentId(tree));
                if ("COPYING".equals(record.phase)) {
                    if (record.stage == null) {
                        String stagingName = ".mpvTV-" + record.id + ".partial";
                        if (children(context, destinationRoot).containsKey(stagingName.toLowerCase(Locale.ROOT)))
                            throw new IOException("The unique staging folder already exists");
                        Uri createdStage = DocumentsContract.createDocument(context.getContentResolver(), destinationRoot,
                                DocumentsContract.Document.MIME_TYPE_DIR, stagingName);
                        if (createdStage == null) throw new IOException("Destination refused staging-folder creation");
                        record.stage = createdStage.toString();
                        save(context, record);
                        writeMarker(context, createdStage, record.id);
                    }
                    Uri stage = locateFolderByMarker(context, record.stage, destinationRoot, record.id,
                            "The recorded staging folder is unavailable; restore destination access and retry");
                    record.stage = stage.toString();
                    Map<String, Uri> directories = new HashMap<>();
                    directories.put("", stage);
                    for (String relative : record.directories) {
                        cancellation.check();
                        Uri parent = directories.get(parent(relative));
                        if (parent == null) throw new IOException("Transfer directory parent is unavailable");
                        String name = name(relative);
                        Uri directory = findChild(context, parent, name, true);
                        if (directory == null) directory = DocumentsContract.createDocument(context.getContentResolver(),
                                parent, DocumentsContract.Document.MIME_TYPE_DIR, name);
                        if (directory == null) throw new IOException("Cannot create destination folder: " + relative);
                        directories.put(relative, directory);
                    }
                    int completed = 0;
                    for (Entry entry : record.entries) {
                        cancellation.check();
                        File source = canonicalSourceEntry(record, entry);
                        Uri parent = directories.get(parent(entry.relative));
                        if (parent == null) throw new IOException("Destination parent is unavailable: " + entry.relative);
                        if ("PENDING".equals(entry.status)) {
                            if (!source.isFile()) throw new IOException("Source file is unavailable: " + source);
                            verifySourceIdentity(entry, source);
                            copyEntry(context, record, entry, source, parent, cancellation);
                        }
                        Uri output = Uri.parse(entry.destination);
                        if (entry.size != size(context, output) || !entry.sha256.equals(digest(context, output, cancellation)))
                            throw new IOException("Copied output failed verification: " + entry.relative);
                        completed++;
                        if (progress != null) progress.update(completed, record.entries.size(), entry.size, entry.relative);
                    }
                    record.phase = "FINALIZING";
                    save(context, record);
                }

                Uri finalFolder = null;
                if ("FINALIZING".equals(record.phase)) {
                    Uri stageOrFinal = locateFolderByMarker(context,
                            record.finalUri != null ? record.finalUri : record.stage,
                            destinationRoot, record.id,
                            "Cannot locate the recorded staged folder; no files were overwritten");
                    finalFolder = finalizeFolder(context, record, destinationRoot, stageOrFinal);
                    rebindOutputs(context, record, finalFolder, cancellation);
                    repairStates(context, record, cancellation);
                    if (record.move) {
                        for (Entry entry : record.entries) {
                            if (entry.destination == null || entry.sha256 == null
                                    || (!"COPIED".equals(entry.status) && !"REMOVED".equals(entry.status))) {
                                throw new IOException("Cannot delete sources before all copies are verified: " + entry.relative);
                            }
                        }
                        record.phase = "CLEANING_SOURCE";
                        save(context, record);
                    }
                }

                if ("CLEANING_SOURCE".equals(record.phase)) {
                    finalFolder = locateFolderByMarker(context,
                            record.finalUri != null ? record.finalUri : record.stage,
                            destinationRoot, record.id,
                            "Published destination folder could not be verified before source removal");
                    cleanMovedSources(context, record, cancellation, progress);
                }

                if (finalFolder == null) {
                    throw new IOException("Destination folder was not finalized");
                }
                Result result = new Result(finalFolder, record.entries.size(), record.move, recovered, record.warnings);
                deleteJournal(context);
                return result;
            } catch (IOException | RuntimeException | Error failure) {
                // Keep the journal and staged outputs for explicit recovery after permission/storage repair.
                try { save(context, record); } catch (Exception suppressed) { failure.addSuppressed(suppressed); }
                throw failure;
            }
        } finally {
            synchronized (RUN_LOCK) {
                running = false;
            }
        }
    }

    private static File canonicalSourceEntry(Record record, Entry entry) throws IOException {
        File source = new File(record.source, entry.relative.replace('/', File.separatorChar)).getCanonicalFile();
        if (!source.getPath().startsWith(record.source + File.separator))
            throw new IOException("Source entry escaped its folder");
        return source;
    }

    private static void verifySourceIdentity(Entry entry, File source) throws IOException {
        if (entry.sourceIno <= 0) return;
        StructStat current = lstatOrThrow(source, "Cannot stat source file: ");
        if (!OsConstants.S_ISREG(current.st_mode))
            throw new IOException("Source file is no longer a regular file: " + entry.relative);
        if (current.st_dev != entry.sourceDev || current.st_ino != entry.sourceIno
                || current.st_size != entry.size || current.st_mtime != entry.sourceMtime)
            throw new IOException("Source file changed before Copy: " + entry.relative);
    }

    private static void copyEntry(Context context, Record record, Entry entry, File source,
            Uri parent, Cancellation cancellation) throws IOException {
        String leaf = name(entry.relative), temporaryName = "." + leaf + "." + record.id + ".part";
        Uri existing = findChild(context, parent, leaf, false);
        if (existing != null) {
            if (entry.sha256 != null && size(context, existing) == entry.size
                    && entry.sha256.equals(digest(context, existing, cancellation))) {
                entry.destination = existing.toString();
                entry.tempDestination = null;
                entry.status = "COPIED";
                save(context, record);
                return;
            }
            throw new IOException("An unrecorded destination file occupies: " + entry.relative);
        }
        if (entry.tempDestination != null) {
            Uri staleTemp = Uri.parse(entry.tempDestination);
            if (entry.sha256 != null) {
                try {
                    if (size(context, staleTemp) == entry.size
                            && entry.sha256.equals(digest(context, staleTemp, cancellation))) {
                        Uri renamedUri = DocumentsContract.renameDocument(
                                context.getContentResolver(), staleTemp, leaf);
                        if (renamedUri == null)
                            throw new IOException("Destination refused completed-file publication: " + entry.relative);
                        if (!leaf.equals(displayName(context, renamedUri))) {
                            try { DocumentsContract.deleteDocument(context.getContentResolver(), renamedUri); }
                            catch (RuntimeException ignored) { }
                            throw new IOException("Destination altered published filename: " + entry.relative);
                        }
                        if (size(context, renamedUri) != entry.size)
                            throw new IOException("Published output has the wrong size");
                        entry.destination = renamedUri.toString();
                        entry.tempDestination = null;
                        entry.status = "COPIED";
                        save(context, record);
                        return;
                    }
                } catch (IOException | RuntimeException ignored) { }
            }
            try { DocumentsContract.deleteDocument(context.getContentResolver(), staleTemp); }
            catch (RuntimeException ignored) { }
            entry.tempDestination = null;
            entry.sha256 = null;
            save(context, record);
        }
        Uri temporary = DocumentsContract.createDocument(context.getContentResolver(), parent,
                mime(leaf), temporaryName);
        if (temporary == null) throw new IOException("Cannot create destination file: " + entry.relative);
        boolean published = false;
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            long total = 0;
            ParcelFileDescriptor descriptor = context.getContentResolver().openFileDescriptor(temporary, "rw");
            if (descriptor == null) throw new IOException("Cannot open destination output");
            try (InputStream input = new FileInputStream(source);
                    FileOutputStream output = new FileOutputStream(descriptor.getFileDescriptor())) {
                byte[] buffer = new byte[BUFFER];
                while (true) {
                    cancellation.check();
                    int count = input.read(buffer);
                    if (count < 0) break;
                    if (count == 0) continue;
                    if (total + count > entry.size) throw new IOException("Source grew during Copy: " + entry.relative);
                    output.write(buffer, 0, count);
                    hash.update(buffer, 0, count);
                    total += count;
                }
                if (total != entry.size) throw new IOException("Source changed during Copy: " + entry.relative);
                output.getFD().sync();
            } finally { descriptor.close(); }
            entry.sha256 = hex(hash.digest());
            entry.tempDestination = temporary.toString();
            save(context, record);
            Uri renamedUri = DocumentsContract.renameDocument(context.getContentResolver(), temporary, leaf);
            if (renamedUri == null) throw new IOException("Destination refused completed-file publication: " + entry.relative);
            temporary = renamedUri;
            published = true;
            if (!leaf.equals(displayName(context, temporary)))
                throw new IOException("Destination altered published filename: " + entry.relative);
            if (size(context, temporary) != entry.size) throw new IOException("Published output has the wrong size");
            entry.destination = temporary.toString();
            entry.tempDestination = null;
            entry.status = "COPIED";
            save(context, record);
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        finally {
            if (!published) {
                try { DocumentsContract.deleteDocument(context.getContentResolver(), temporary); }
                catch (RuntimeException ignored) { }
            }
        }
    }

    private static void cleanMovedSources(final Context context, Record record,
            Cancellation cancellation, Progress progress) throws IOException {
        cleanMovedSources(context,record,cancellation,progress,new DestinationVerifier() {
            @Override public boolean matches(String destination,long expectedSize,String expectedDigest,Cancellation token)throws IOException {
                return copiedOutputMatches(context,destination,expectedSize,expectedDigest,token);
            }
        });
    }
    private static void cleanMovedSources(Context context, Record record,
            Cancellation cancellation, Progress progress,DestinationVerifier verifier) throws IOException {
        int completed = 0;
        boolean unverified = false,outputFailure = false;
        for (Entry entry : record.entries) {
            cancellation.check();
            if ("COPIED".equals(entry.status)) {
                // Re-read the live published output immediately before any source unlink.
                if(!verifier.matches(entry.destination,entry.size,entry.sha256,cancellation)) {
                    entry.status="KEPT";outputFailure=true;
                    record.warnings.add("Destination changed or unreadable; source kept: "+entry.relative);
                } else {
                    File source = canonicalSourceEntry(record, entry);
                    if (!source.exists()) {
                        entry.status = "ABSENT";
                        record.warnings.add("Source already absent: " + entry.relative);
                    } else if (!sourceDigestMatches(source, entry, cancellation)) {
                        entry.status = "KEPT";
                        record.warnings.add("Source changed or unreadable; kept: " + entry.relative);
                    } else if (entry.sourceIno > 0 && NativeFileOps.unlinkAvailable()) {
                        cancellation.check();
                        NativeFileOps.UnlinkResult res = NativeFileOps.unlinkFile(
                                source.getParent(), source.getName(),
                                entry.parentDev, entry.parentIno,
                                entry.sourceDev, entry.sourceIno, entry.size, entry.sourceMtime);
                        if (res.identityVerified) {
                            entry.status = "REMOVED";
                        } else if (!res.removed && res.errno == OsConstants.ENOENT) {
                            entry.status = "ABSENT";
                            record.warnings.add("Source already absent: " + entry.relative);
                        } else if (!res.removed) {
                            entry.status = "KEPT";
                            record.warnings.add("Source changed or busy (error " + res.errno + "); kept: " + entry.relative);
                        } else {
                            entry.status = "UNVERIFIED";
                            unverified = true;
                            record.warnings.add("Source removal could not be verified: " + entry.relative);
                        }
                    } else {
                        // A legacy record or missing bridge cannot bind deletion to a verified inode.
                        entry.status = "KEPT";
                        record.warnings.add("Checked source removal unavailable; kept: " + entry.relative);
                    }
                }
                save(context, record);
            } else if ("UNVERIFIED".equals(entry.status)) {
                unverified = true;
            } else if("KEPT".equals(entry.status)
                    && !verifier.matches(entry.destination,entry.size,entry.sha256,cancellation)) {
                // A recovery pass must not clear a journal whose bad output previously retained a source.
                outputFailure=true;
            }
            completed++;
            if (progress != null) progress.update(completed, record.entries.size(), entry.size, entry.relative);
        }
        removeSourceDirectories(record, cancellation);
        if(outputFailure)
            throw new IOException("Move destination failed final verification; affected sources and recovery journal were retained.");
        if (unverified) {
            throw new IOException("Move copied and published all files, but one or more source removals could not be verified. Recovery journal retained.");
        }
    }

    private static boolean copiedOutputMatches(Context context,String destination,long expectedSize,
            String expectedDigest,Cancellation cancellation)throws IOException {
        if(destination==null||expectedDigest==null)return false;
        try {
            Uri output=Uri.parse(destination);
            return size(context,output)==expectedSize&&expectedDigest.equals(digest(context,output,cancellation));
        }catch(IOException|RuntimeException unavailable) {
            cancellation.check();
            return false;
        }
    }

    private static boolean sourceDigestMatches(File source, Entry entry, Cancellation cancellation)
            throws IOException {
        if (!source.isFile() || source.length() != entry.size || entry.sha256 == null) return false;
        try {
            StructStat identity = entry.sourceIno > 0 ? lstatOrThrow(source, "Cannot identify source: ") : null;
            if (identity != null && (identity.st_dev != entry.sourceDev || identity.st_ino != entry.sourceIno
                    || identity.st_size != entry.size || identity.st_mtime != entry.sourceMtime
                    || identity.st_nlink != 1 || !OsConstants.S_ISREG(identity.st_mode))) return false;
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            try (FileInputStream in = new FileInputStream(source)) {
                if (identity != null) MediaRepository.checkDescriptor(in, identity);
                byte[] buffer = new byte[BUFFER];
                int count;
                while ((count = in.read(buffer)) >= 0) {
                    cancellation.check();
                    if (count > 0) hash.update(buffer, 0, count);
                }
                if (identity != null) MediaRepository.checkDescriptor(in, identity);
                return entry.sha256.equals(hex(hash.digest()));
            }
        } catch (Exception unavailable) {
            cancellation.check();
            return false;
        }
    }

    private static Uri finalizeFolder(Context context, Record record, Uri destinationRoot, Uri stage)
            throws IOException {
        if (record.finalUri != null) {
            Uri known = Uri.parse(record.finalUri);
            if (markerMatches(context, known, record.id)) return known;
        }
        if (markerMatches(context, stage, record.id)) {
            Map<String, Document> occupied = children(context, destinationRoot);
            String original = new File(record.source).getName(), selected = null;
            for (int i = 0; i < 10000; i++) {
                String candidate = i == 0 ? original : CopyNames.numbered(original, i);
                Document existing = occupied.get(candidate.toLowerCase(Locale.ROOT));
                if (existing == null || existing.uri.equals(stage)) { selected = candidate; break; }
            }
            if (selected == null) throw new IOException("No collision-free destination folder name");
            Uri renamed = DocumentsContract.renameDocument(context.getContentResolver(), stage, selected);
            if (renamed == null) throw new IOException("Destination refused final folder publication");
            if (!selected.equals(displayName(context, renamed)))
                throw new IOException("Destination altered published folder name");
            record.finalUri = renamed.toString();
            save(context, record);
            return renamed;
        }
        // renameDocument may have completed immediately before process death.
        for (Document candidate : children(context, destinationRoot).values())
            if (candidate.directory && markerMatches(context, candidate.uri, record.id)) {
                record.finalUri = candidate.uri.toString();
                save(context, record);
                return candidate.uri;
            }
        throw new IOException("Cannot locate the recorded staged folder; no files were overwritten");
    }

    private static Uri locateFolderByMarker(Context context, String preferredUri, Uri destinationRoot,
            String id, String failureMessage) throws IOException {
        if (preferredUri != null) {
            Uri recorded = Uri.parse(preferredUri);
            if (markerMatches(context, recorded, id)) return recorded;
        }
        for (Document candidate : children(context, destinationRoot).values())
            if (candidate.directory && markerMatches(context, candidate.uri, id))
                return candidate.uri;
        throw new IOException(failureMessage);
    }

    /** A provider may include the staged root name in every descendant document ID. */
    private static void rebindOutputs(Context context, Record record, Uri finalFolder,
            Cancellation cancellation) throws IOException {
        Map<String, Uri> directories = new HashMap<>();
        directories.put("", finalFolder);
        for (String relative : record.directories) {
            Uri parent = directories.get(parent(relative));
            if (parent == null) throw new IOException("Published directory parent is unavailable");
            Uri directory = findChild(context, parent, name(relative), true);
            if (directory == null) throw new IOException("Published directory is unavailable: " + relative);
            directories.put(relative, directory);
        }
        for (Entry entry : record.entries) {
            cancellation.check();
            Uri parent = directories.get(parent(entry.relative));
            Uri output = parent == null ? null : findChild(context, parent, name(entry.relative), false);
            if (output == null || size(context, output) != entry.size
                    || !entry.sha256.equals(digest(context, output, cancellation)))
                throw new IOException("Published output failed verification: " + entry.relative);
            entry.destination = output.toString();
        }
        save(context, record);
    }

    private static void repairStates(Context context, Record record, Cancellation cancellation) throws IOException {
        PlaybackStateStore states = new PlaybackStateStore(context);
        synchronized (DirectoryMutationGuard.FILE_ACTION_LOCK) {
            synchronized (DirectoryRenameJournal.LOCK) {
                DirectoryMutationGuard.requireNoSessions();
                if (!states.repairPendingMigrationsForTransfer())
                    throw new IOException("Saved playback history needs repair");
                for (Entry entry : record.entries) {
                    cancellation.check();
                    if (entry.stateRepaired) continue;
                    Uri destination = Uri.parse(entry.destination), source = Uri.fromFile(
                            new File(record.source, entry.relative.replace('/', File.separatorChar)));
                    if (entry.video) {
                        Map<Uri, Uri> related = new LinkedHashMap<>();
                        String parent = parent(entry.relative);
                        for (Entry subtitle : record.entries) if (subtitle.subtitle && parent(subtitle.relative).equals(parent)
                                && SubtitleRepository.matches(stem(name(entry.relative)), name(subtitle.relative)))
                            related.put(Uri.fromFile(new File(record.source, subtitle.relative.replace('/', File.separatorChar))),
                                    Uri.parse(subtitle.destination));
                        if (record.move) {
                            if (!states.remapForTransfer(source, destination, related, name(entry.relative)))
                                throw new IOException("Cannot update saved state for " + entry.relative);
                        } else {
                            if (!states.removeForTransfer(destination))
                                throw new IOException("Cannot clear stale destination state");
                            for (Uri sidecar : related.values()) if (!states.removeForTransfer(sidecar))
                                throw new IOException("Cannot clear stale subtitle state");
                        }
                    }
                    entry.stateRepaired = true;
                    save(context, record);
                }
            }
        }
    }

    private static String stem(String name) {
        int dot = name.lastIndexOf('.');
        return dot <= 0 ? name : name.substring(0, dot);
    }

    private static void removeSourceDirectories(Record record, Cancellation cancellation) {
        List<String> deepest = new ArrayList<>(record.directories);
        java.util.Collections.sort(deepest, (left, right) -> Integer.compare(right.length(), left.length()));
        for (String relative : deepest) {
            try { cancellation.check(); } catch (IOException stopped) { return; }
            File directory = new File(record.source, relative.replace('/', File.separatorChar));
            if (directory.isDirectory() && !directory.delete())
                record.warnings.add("Source folder kept because it is not empty or is busy: " + directory);
        }
        File root = new File(record.source);
        if (root.isDirectory() && !root.delete())
            record.warnings.add("Source folder kept because it is not empty or is busy: " + root);
    }

    private static void writeMarker(Context context, Uri stage, String id) throws IOException {
        Uri marker = DocumentsContract.createDocument(context.getContentResolver(), stage,
                "text/plain", markerName(id));
        if (marker == null) throw new IOException("Cannot write transfer recovery marker");
        try (OutputStream output = context.getContentResolver().openOutputStream(marker, "w")) {
            if (output == null) throw new IOException("Cannot open transfer recovery marker");
            output.write(("mpvTV folder transfer\n" + id + "\n").getBytes(StandardCharsets.UTF_8));
            output.flush();
        }
    }

    private static String markerName(String id) { return ".mpvtv-transfer-" + id; }

    private static boolean markerMatches(Context context, Uri folder, String id) {
        try {
            Uri marker = findChild(context, folder, markerName(id), false);
            if (marker == null) return false;
            byte[] bytes = new byte[128];
            int count;
            try (InputStream input = context.getContentResolver().openInputStream(marker)) {
                if (input == null) return false;
                count = input.read(bytes);
            }
            return count > 0 && new String(bytes, 0, count, StandardCharsets.UTF_8).contains(id);
        } catch (IOException | RuntimeException unavailable) { return false; }
    }

    private static final class Document {
        final Uri uri;
        final boolean directory;
        Document(Uri uri, boolean directory) { this.uri = uri; this.directory = directory; }
    }

    private static Map<String, Document> children(Context context, Uri parent) throws IOException {
        Uri query = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent));
        Map<String, Document> result = new HashMap<>();
        try (Cursor cursor = context.getContentResolver().query(query, new String[] {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null)) {
            if (cursor == null) throw new IOException("Destination folder listing unavailable");
            while (cursor.moveToNext()) {
                String name = cursor.getString(1), id = cursor.getString(0), mime = cursor.getString(2);
                if (name == null || id == null) continue;
                Uri uri = DocumentsContract.buildDocumentUriUsingTree(parent, id);
                result.put(name.toLowerCase(Locale.ROOT), new Document(uri,
                        DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)));
            }
        } catch (SecurityException denied) { throw new IOException("Destination folder access denied", denied); }
        return result;
    }

    private static Uri findChild(Context context, Uri parent, String name, boolean directory) throws IOException {
        Document found = children(context, parent).get(name.toLowerCase(Locale.ROOT));
        return found == null || found.directory != directory ? null : found.uri;
    }

    private static String displayName(Context context, Uri uri) throws IOException {
        try (Cursor cursor = context.getContentResolver().query(uri,
                new String[] {DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst() || cursor.isNull(0))
                throw new IOException("Output display name unavailable");
            return cursor.getString(0);
        } catch (SecurityException denied) { throw new IOException("Output access denied", denied); }
    }

    private static long size(Context context, Uri uri) throws IOException {
        try (Cursor cursor = context.getContentResolver().query(uri,
                new String[] {DocumentsContract.Document.COLUMN_SIZE}, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst() || cursor.isNull(0)) throw new IOException("Output size unavailable");
            return cursor.getLong(0);
        } catch (SecurityException denied) { throw new IOException("Output access denied", denied); }
    }

    private static String digest(Context context, Uri uri, Cancellation cancellation) throws IOException {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            try (InputStream input = context.getContentResolver().openInputStream(uri)) {
                if (input == null) throw new IOException("Output cannot be read for verification");
                byte[] buffer = new byte[BUFFER];
                while (true) {
                    cancellation.check();
                    int count = input.read(buffer);
                    if (count < 0) break;
                    if (count > 0) hash.update(buffer, 0, count);
                }
            }
            return hex(hash.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static String mime(String name) {
        String extension = SubtitleRepository.extension(name), type = MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(extension);
        return type == null ? "application/octet-stream" : type;
    }

    private static String parent(String relative) {
        int slash = relative.lastIndexOf('/');
        return slash < 0 ? "" : relative.substring(0, slash);
    }
    private static String name(String relative) {
        int slash = relative.lastIndexOf('/');
        return slash < 0 ? relative : relative.substring(slash + 1);
    }
    private static String relative(String value) throws IOException {
        if (value == null || value.isEmpty() || value.startsWith("/") || value.endsWith("/")
                || value.indexOf('\0') >= 0 || value.indexOf('\\') >= 0) throw new IOException("Invalid relative path");
        for (String part : value.split("/", -1)) if (part.isEmpty() || ".".equals(part) || "..".equals(part))
            throw new IOException("Unsafe relative path");
        return value;
    }
    private static String relativeDirectory(String value) throws IOException { return relative(value); }
    private static String hex(byte[] bytes) {
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte item : bytes) value.append(String.format(Locale.US, "%02x", item & 255));
        return value.toString();
    }

    private static AtomicFile journal(Context context) {
        return new AtomicFile(journalFile(context));
    }
    private static Record read(Context context) throws IOException {
        AtomicFile file = journal(context);
        if (!journalExists(file.getBaseFile())) return null;
        try (FileInputStream input = file.openRead()) {
            byte[] buffer = new byte[8192];
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            int count, total = 0;
            while ((count = input.read(buffer)) >= 0) {
                total += count;
                if (total > 8 * 1024 * 1024) throw new IOException("Transfer journal exceeds 8 MiB");
                bytes.write(buffer, 0, count);
            }
            return Record.read(new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8)));
        } catch (JSONException malformed) { throw new IOException("Malformed folder transfer journal", malformed); }
    }
    private static void save(Context context, Record record) throws IOException {
        AtomicFile file = journal(context);
        File parent = file.getBaseFile().getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory())
            throw new IOException("Cannot create folder transfer journal directory");
        FileOutputStream output = null;
        try {
            output = file.startWrite();
            output.write(record.json().toString().getBytes(StandardCharsets.UTF_8));
            output.getFD().sync();
            file.finishWrite(output);
        } catch (IOException | RuntimeException | JSONException failure) {
            if (output != null) file.failWrite(output);
            if (failure instanceof IOException) throw (IOException) failure;
            throw new IOException("Cannot persist folder transfer journal", failure);
        }
    }
    private static void deleteJournal(Context context) throws IOException {
        File base = journalFile(context);
        synchronized (DirectoryRenameJournal.LOCK) {
            new AtomicFile(base).delete();
            File pending = new File(base + ".new");
            if (pending.exists()) pending.delete();
            DirectoryMutationGuard.changed(base);
        }
        if (journalExists(base)) throw new IOException("Cannot clear completed transfer journal");
    }

    private static final class Api30 {
        static File volumeDirectory(Context context, String volumeId) {
            StorageManager sm = (StorageManager) context.getSystemService(Context.STORAGE_SERVICE);
            if (sm == null) return null;
            for (StorageVolume volume : sm.getStorageVolumes()) {
                String uuid = volume.getUuid();
                if (uuid != null && uuid.equalsIgnoreCase(volumeId)) {
                    File dir = volume.getDirectory();
                    if (dir != null) return dir;
                }
            }
            return null;
        }
    }
}
