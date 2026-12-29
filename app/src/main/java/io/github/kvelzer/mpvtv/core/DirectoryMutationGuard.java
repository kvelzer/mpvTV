// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.Context;
import android.net.Uri;
import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;

/** Same-process writer/session fence backed by the separate physical-operation record. */
public final class DirectoryMutationGuard {
    public static final Object FILE_ACTION_LOCK=new Object();
    private static final Map<String,Cached> RECORDS=new HashMap<>();
    private static final Map<String,Boolean> DELETE_RECORDS=new HashMap<>();
    public static final String COPY_FILE_NAME="folder-copy-ledger-v1.json";
    /** Presence only: never load/recover a Copy AtomicFile or create its private directory. */
    static File copyFile(Context context){return new File(new File(context.getApplicationInfo().dataDir,"files"),COPY_FILE_NAME);}
    static boolean copyExists(File base){for(File candidate:new File[]{base,new File(base+".bak"),new File(base+".new")})try{android.system.Os.lstat(candidate.getPath());return true;}catch(android.system.ErrnoException missing){if(missing.errno!=android.system.OsConstants.ENOENT)return true;}return false;}

    private static int sessions;
    private static long publicationGeneration;
    private final WeakReference<Context> context;
    private final File file,deleteFile,copyFile,transferFile;
    private final String key,deleteKey;
    private static final class Cached {
        final DirectoryRenameJournal.Record record;final IOException failure;
        final java.util.Set<String> identities=new java.util.HashSet<>();
        Cached(DirectoryRenameJournal.Record record,IOException failure){
            this.record=record;this.failure=failure;
            if(record!=null){identities.addAll(record.fencedUris);identities.addAll(record.identityMoves.keySet());identities.addAll(record.identityMoves.values());}
        }
    }
    public DirectoryMutationGuard(Context context) {
        this.context=new WeakReference<>(context);file=DirectoryRenameJournal.defaultFile(context);key=pathKey(file);deleteFile=FolderDeleteJournal.defaultFile(context);deleteKey=pathKey(deleteFile);copyFile=copyFile(context);transferFile=FolderTransfer.journalFile(context);
    }
    static String pathKey(File file) {
        try{return file.getCanonicalPath();}catch(IOException unavailable){return file.getAbsolutePath();}
    }
    /** Every supported store write invalidates the cache, including a reported failure. */
    static void changed(File file) {
        synchronized(DirectoryRenameJournal.LOCK){RECORDS.remove(pathKey(file));DELETE_RECORDS.remove(pathKey(file));publicationGeneration++;}
    }
    /** Recovery/reinspection entry; external edits to app-private files otherwise need process restart. */
    public void reload(){synchronized(DirectoryRenameJournal.LOCK){RECORDS.remove(key);DELETE_RECORDS.remove(deleteKey);publicationGeneration++;}}
    private Cached cached() {
        Cached value=RECORDS.get(key);
        if(value==null) {
            try{value=new Cached(new DirectoryRenameJournal(new DirectoryRenameJournal.FileStore(file)).load(),null);}
            catch(IOException unavailable){value=new Cached(null,unavailable);}
            RECORDS.put(key,value);
        }
        return value;
    }
    private boolean deletePending(){Boolean value=DELETE_RECORDS.get(deleteKey);if(value==null){value=FolderDeleteJournal.exists(deleteFile);DELETE_RECORDS.put(deleteKey,value);}return value;}
    private boolean copyPending(){return copyExists(copyFile);}
    private boolean transferPending(){return FolderTransfer.journalExists(transferFile);}
    boolean pendingExceptTransfer(){synchronized(DirectoryRenameJournal.LOCK){if(copyPending()||deletePending())return true;Cached value=cached();return value.failure!=null || value.record!=null;}}
    public boolean pending(){synchronized(DirectoryRenameJournal.LOCK){return pendingExceptTransfer()||transferPending();}}
    public long publicationGeneration(){synchronized(DirectoryRenameJournal.LOCK){return publicationGeneration;}}
    /** Caller holds the journal lock through its write/commit, not just this predicate. */
    public boolean blocks(String uri,PlaybackStateStore.State state) {
        synchronized(DirectoryRenameJournal.LOCK) {
            if(copyPending()||deletePending()||transferPending())return true;
            Cached value=cached();if(value.failure!=null)return true;if(value.record==null)return false;
            try {
                if(blocksUri(value,uri))return true;
                if(state==null)return false;
                if(blocksUri(value,state.externalAudioUri))return true;
                for(String item:state.enabledSubtitleUris)if(blocksUri(value,item))return true;
                for(String item:state.loadedSubtitleUris)if(blocksUri(value,item))return true;
                for(String item:state.selectedSubtitleKeys)if(item.startsWith("external:")&&blocksUri(value,item.substring(9)))return true;
                for(Map.Entry<String,String> item:state.subtitleCompanions.entrySet())if(blocksUri(value,item.getKey())||blocksUri(value,item.getValue()))return true;
                return false;
            }catch(RuntimeException unavailable){return true;}
        }
    }
    private static boolean blocksUri(Cached cached,String value) {
        if(value==null)return false;
        if(cached.identities.contains(value))return true;
        DirectoryRenameJournal.Record record=cached.record;
        Uri uri=Uri.parse(value);
        // An unrecorded content identity has no provable filesystem location.
        // This first bounded fence keeps it unresolved rather than inventing ancestry.
        if(uri.getScheme()==null || "content".equalsIgnoreCase(uri.getScheme()))return true;
        if(!"file".equalsIgnoreCase(uri.getScheme()))return false;
        String path=uri.getPath();
        if(path==null || !path.startsWith("/") || path.indexOf('\0')>=0 || path.indexOf('\\')>=0 || path.contains("//"))return true;
        for(String component:path.split("/"))if(component.equals(".")||component.equals(".."))return true;
        // A newly introduced ancestor/leaf alias has no recorded ancestry proof.
        // Keep it fenced instead of allowing a lexical prefix miss during recovery.
        try{if(!path.equals(new File(path).getCanonicalPath()))return true;}
        catch(IOException unavailable){return true;}
        return DirectoryRenamePlan.within(record.source,path)||DirectoryRenamePlan.within(record.destination,path);
    }
    public boolean blocksPathPreference(String name) {
        return (name.equals("subtitle_folder")||name.equals("excluded_paths")||name.equals("document_trees"))&&pending();
    }
    public static final class BusyException extends IllegalArgumentException {
        public BusyException(){super("Finish folder recovery before starting playback");}
    }
    /** Held for the whole engine lifetime, including construction/background/EOF. */
    public static final class SessionLease implements AutoCloseable {
        private boolean closed;
        private SessionLease(){}
        @Override public void close(){synchronized(DirectoryRenameJournal.LOCK){if(!closed){closed=true;sessions--;}}}
    }
    public static SessionLease acquireSession(Context context) {
        synchronized(DirectoryRenameJournal.LOCK) {
            if(new DirectoryMutationGuard(context).pending())throw new BusyException();
            sessions++;return new SessionLease();
        }
    }
    static void requireNoSessions()throws IOException {
        if(!Thread.holdsLock(DirectoryRenameJournal.LOCK))throw new IllegalStateException("Directory gate required");
        if(sessions!=0)throw new IOException("Stop playback before preparing a folder operation");
    }
    public static int activeSessions(){synchronized(DirectoryRenameJournal.LOCK){return sessions;}}

    /** Immutable inspection result for confirmation; only this class can create a preview. */
    public static final class Observation {
        public final DirectoryRenameInventory inventory;
        public final DirectoryRenameCatalog catalog;
        public final DirectoryRenameMetadata metadata;
        private Observation(DirectoryRenameInventory inventory,DirectoryRenameCatalog catalog,DirectoryRenameMetadata metadata){this.inventory=inventory;this.catalog=catalog;this.metadata=metadata;}
    }
    private static void lockOrder() {
        if(Thread.holdsLock(DirectoryRenameJournal.LOCK)&&!Thread.holdsLock(FILE_ACTION_LOCK))
            throw new IllegalStateException("Acquire file-action lock before the writer gate");
    }
    private Context owner()throws IOException {Context value=context.get();if(value==null)throw new IOException("Preparation context is no longer available");return value;}
    private Observation observe(DirectoryRenamePlan plan,DirectoryRenameJournal.Observer fs,DirectoryRenameCatalog.Reader reader,
            Map<String,?> states,Map<String,?> preferences)throws IOException {
        DirectoryRenameInventory inventory=DirectoryRenameInventory.collect(plan,states,preferences);inventory.requireResolvedPaths(plan,fs);
        DirectoryRenameCatalog catalog=DirectoryRenameCatalog.capture(plan,reader,inventory.contentUris);
        return new Observation(inventory,catalog,DirectoryRenameMetadata.prepareWithCatalog(plan,states,preferences,catalog));
    }
    /** Read-only actual-store inventory and provider observation for confirmation. No commits or record. */
    public Observation inspect(DirectoryRenamePlan plan,DirectoryRenameJournal.Observer fs,DirectoryRenameCatalog.Reader reader)throws IOException {
        lockOrder();Context owner=owner();
        synchronized(FILE_ACTION_LOCK){plan.revalidate(fs);synchronized(DirectoryRenameJournal.LOCK){
            requireNoSessions();if(pending())throw new IOException("Folder recovery must finish before another operation");
            return observe(plan,fs,reader,owner.getSharedPreferences("media-state-v1",Context.MODE_PRIVATE).getAll(),owner.getSharedPreferences("player-preferences",Context.MODE_PRIVATE).getAll());
        }}
    }
    /** Re-enumerate actual stores; stale previews, new unresolved identities or changed catalog refuse. */
    public DirectoryRenameJournal.Record prepare(DirectoryRenamePlan plan,Observation confirmed,
            DirectoryRenameJournal.Observer fs,DirectoryRenameCatalog.Reader reader)throws IOException {
        if(confirmed==null)throw new IllegalArgumentException("Confirmed observation required");lockOrder();Context owner=owner();
        synchronized(FILE_ACTION_LOCK){plan.revalidate(fs);synchronized(DirectoryRenameJournal.LOCK){
            requireNoSessions();if(pending())throw new IOException("Folder recovery must finish before another operation");
            android.content.SharedPreferences states=owner.getSharedPreferences("media-state-v1",Context.MODE_PRIVATE),preferences=owner.getSharedPreferences("player-preferences",Context.MODE_PRIVATE);
            if(!states.edit().commit()||!preferences.edit().commit())throw new IOException("Cannot persist playback metadata before preparing storage");
            confirmed.catalog.requirePlan(plan);confirmed.catalog.revalidate(reader);
            Observation fresh=observe(plan,fs,reader,states.getAll(),preferences.getAll());
            if(!fresh.inventory.fingerprint.equals(confirmed.inventory.fingerprint)||!fresh.metadata.fingerprint.equals(confirmed.metadata.fingerprint))
                throw new IOException("Saved identity confirmation is stale");
            return new DirectoryRenameJournal(new DirectoryRenameJournal.FileStore(file)).prepareValidatedTree(plan,fresh.metadata,states.getAll(),preferences.getAll(),fresh.catalog.indexedLocations,fresh.catalog);
        }}
    }

    /** Production preparation drains async writes and recollects actual snapshots under the writer gate. */
    public DirectoryRenameJournal.Record prepare(DirectoryRenamePlan plan,DirectoryRenameMetadata metadata,
            DirectoryRenameJournal.Observer fs,Map<String,String> indexedLocations)throws IOException {
        return prepare(plan,metadata,fs,indexedLocations,null,null);
    }
    /** Capture-backed version2 record; old overload deliberately retains its legacy version1 schema. */
    public DirectoryRenameJournal.Record prepare(DirectoryRenamePlan plan,DirectoryRenameMetadata metadata,
            DirectoryRenameJournal.Observer fs,Map<String,String> indexedLocations,
            DirectoryRenameCatalog catalog,DirectoryRenameCatalog.Reader reader)throws IOException {
        if((catalog==null)!=(reader==null))throw new IllegalArgumentException("Catalog and reader required together");
        if(Thread.holdsLock(DirectoryRenameJournal.LOCK)&&!Thread.holdsLock(FILE_ACTION_LOCK))
            throw new IllegalStateException("Acquire file-action lock before the writer gate");
        Context owner=context.get();
        if(owner==null)throw new IOException("Preparation context is no longer available");
        synchronized(FILE_ACTION_LOCK) {
        // Slow tree observation precedes the short writer gate. Existing app file actions
        // share this outer lock; external writers remain a separate boundary.
        plan.revalidate(fs);
        synchronized(DirectoryRenameJournal.LOCK) {
            requireNoSessions();if(pending())throw new IOException("Folder recovery must finish before another operation");
            android.content.SharedPreferences states=owner.getSharedPreferences("media-state-v1",Context.MODE_PRIVATE);
            android.content.SharedPreferences preferences=owner.getSharedPreferences("player-preferences",Context.MODE_PRIVATE);
            if(!states.edit().commit()||!preferences.edit().commit())throw new IOException("Cannot persist playback metadata before preparing storage");
            if(catalog!=null){catalog.requirePlan(plan);catalog.revalidate(reader);}
            return new DirectoryRenameJournal(new DirectoryRenameJournal.FileStore(file))
                .prepareValidatedTree(plan,metadata,states.getAll(),preferences.getAll(),indexedLocations,catalog);
        }
        }
    }
}
