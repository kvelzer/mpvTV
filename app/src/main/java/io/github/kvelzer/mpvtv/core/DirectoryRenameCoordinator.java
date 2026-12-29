// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import java.io.File;
import java.io.IOException;
import java.util.*;
import org.json.*;

/** Strict directory executor and restart recovery. Never scans, rewrites provider rows or retries storage. */
public final class DirectoryRenameCoordinator {
    private static final String COMPLETION="directory-completion-v1", NAVIGATION="directory-navigation-generation";
    private final Context context;
    private final DirectoryRenameJournal.Observer fs;
    private final DirectoryRenameCatalog.Reader suppliedReader;
    private final DirectoryRenameJournal journal;
    private final SharedPreferences states,preferences;
    public enum Kind { NONE, ABORTED, REFUSED, COMPLETED }
    public static final class Outcome {
        public final Kind kind;
        public final DirectoryRenameJournal.Record record;
        public final int errno;
        private Outcome(Kind kind,DirectoryRenameJournal.Record record,int errno){this.kind=kind;this.record=record;this.errno=errno;}
    }
    public DirectoryRenameCoordinator(Context context){this(context,new DirectoryRenameJournal.AndroidObserver(),null);}
    /** Explicit observers support isolated component qualification; production uses the Android adapters. */
    public DirectoryRenameCoordinator(Context context,DirectoryRenameJournal.Observer fs,DirectoryRenameCatalog.Reader reader){
        this.context=context.getApplicationContext();this.fs=fs;suppliedReader=reader;
        journal=new DirectoryRenameJournal(new DirectoryRenameJournal.FileStore(this.context));
        states=this.context.getSharedPreferences("media-state-v1",0);preferences=this.context.getSharedPreferences("player-preferences",0);
    }
    private DirectoryRenameCatalog.Reader reader()throws IOException{return suppliedReader==null?new AndroidDirectoryCatalog(context):suppliedReader;}
    private static void lockOrder(){if(Thread.holdsLock(DirectoryRenameJournal.LOCK)&&!Thread.holdsLock(DirectoryMutationGuard.FILE_ACTION_LOCK))throw new IllegalStateException("Acquire file-action lock before writer gate");}
    public static long navigationGeneration(SharedPreferences preferences){return preferences.getLong(NAVIGATION,0);}
    public DirectoryMutationGuard.Observation inspect(DirectoryRenamePlan plan)throws IOException {
        return new DirectoryMutationGuard(context).inspect(plan,fs,reader());
    }
    /** This is the only coordinator entry that invokes a physical primitive, exactly once after durable preparation. */
    public Outcome execute(DirectoryRenamePlan plan,DirectoryMutationGuard.Observation confirmed)throws IOException {
        lockOrder();synchronized(DirectoryMutationGuard.FILE_ACTION_LOCK){synchronized(DirectoryRenameJournal.LOCK){
            DirectoryMutationGuard.requireNoSessions();cleanupCompleted();
            if(!NativeFileOps.bridgeAvailable())throw new IOException("Strict folder rename is unavailable in this build");
            DirectoryRenameCatalog.Reader catalog=reader();
            DirectoryRenameJournal.Record record=new DirectoryMutationGuard(context).prepare(plan,confirmed,fs,catalog);
            if(journal.assess(record,fs).location!=DirectoryRenameJournal.Location.UNCHANGED)throw new IOException("Prepared tree changed; retain folder recovery");
            record.catalog.revalidate(catalog);
            NativeFileOps.Result result=NativeFileOps.renameDirectory(record.parent,new File(record.source).getName(),new File(record.destination).getName(),record.parentDevice,record.parentInode,record.sourceDevice,record.sourceInode);
            if(!result.renamed) {
                if(journal.assess(record,fs).location!=DirectoryRenameJournal.Location.UNCHANGED)throw new IOException("Rename refused but tree is unresolved; retain folder recovery");
                journal.abortPrepared(record,fs);return new Outcome(Kind.REFUSED,record,result.errno);
            }
            if(!result.identityVerified)throw new IOException("Rename reported an unverified destination; retain folder recovery");
            return finish(record,catalog);
        }}
    }
    /** Never invokes storage mutation: unchanged preparation aborts, a proven move finishes, ambiguity retains the fence. */
    public Outcome recover()throws IOException {
        lockOrder();synchronized(DirectoryMutationGuard.FILE_ACTION_LOCK){synchronized(DirectoryRenameJournal.LOCK){
            DirectoryRenameJournal.Record record=journal.load();
            if(record==null){cleanupCompleted();return new Outcome(Kind.NONE,null,0);}
            DirectoryMutationGuard.requireNoSessions();DirectoryRenameJournal.Recovery recovery=journal.assess(record,fs);
            if(recovery.location==DirectoryRenameJournal.Location.UNCHANGED){journal.abortPrepared(record,fs);return new Outcome(Kind.ABORTED,record,0);}
            if(recovery.location!=DirectoryRenameJournal.Location.MOVED)throw new IOException(recovery.reason);
            return finish(record,reader());
        }}
    }
    private Outcome finish(DirectoryRenameJournal.Record record,DirectoryRenameCatalog.Reader catalog)throws IOException {
        // Prove stable IDs/working URI objects BEFORE any state receipt is committed.
        journal.verifyCatalogMoved(record,fs,catalog);
        if(record.phase==DirectoryRenameJournal.Phase.PREPARED)record=journal.acknowledge(record,DirectoryRenameJournal.Phase.MOVED,fs);
        record=new DirectoryRenameRepair(context,fs).repairMetadata(record.operationId);
        journal.verifyCatalogMoved(record,fs,catalog);
        Set<String> identities=new TreeSet<>(record.fencedUris);identities.addAll(record.identityMoves.keySet());identities.addAll(record.identityMoves.values());
        for(DirectoryRenameCatalog.Row row:record.catalog.recordedRows().values())if(row.mediaType>=0) {
            for(String volume:Arrays.asList("external","external_primary")) {
                identities.add("content://media/"+volume+"/file/"+row.id);
                String collection=row.mediaType==3?"video":row.mediaType==2?"audio":row.mediaType==1?"images":null;
                if(collection!=null)identities.add("content://media/"+volume+"/"+collection+"/media/"+row.id);
            }
        }
        for(String identity:identities)ThumbnailRepository.get(context).invalidate(Uri.parse(identity));
        markCompletion(record);
        if(record.phase==DirectoryRenameJournal.Phase.METADATA_APPLIED)record=journal.acknowledge(record,DirectoryRenameJournal.Phase.INDEX_REPAIRED,fs);
        // Current epoch/receipts and both physical/provider proofs must still pass at fence release.
        record=new DirectoryRenameRepair(context,fs).repairMetadata(record.operationId);
        journal.verifyCatalogMoved(record,fs,catalog);journal.complete(record,fs);
        cleanupCompleted();return new Outcome(Kind.COMPLETED,record,0);
    }
    private void markCompletion(DirectoryRenameJournal.Record record)throws IOException {
        try {
            JSONObject prior=completion();
            if(prior!=null&&(!prior.getString("operationId").equals(record.operationId)||!prior.getString("metadataFingerprint").equals(record.metadataFingerprint)))throw new IOException("Another completion requires cleanup");
            long before=navigationGeneration(preferences);if(before<0||prior==null&&before==Long.MAX_VALUE)throw new IOException("Navigation generation cannot advance");
            long next=prior==null?before+1:before;
            // Fresh nonce forces a real retry after SharedPreferences false-after-memory/file failures.
            String value=new JSONObject().put("version",1).put("operationId",record.operationId).put("metadataFingerprint",record.metadataFingerprint).put("navigationGeneration",next).put("attempt",UUID.randomUUID().toString()).toString();
            if(!preferences.edit().putString(COMPLETION,value).putLong(NAVIGATION,next).commit()||!value.equals(preferences.getString(COMPLETION,null))||navigationGeneration(preferences)!=next)throw new IOException("Cannot commit completion marker; retain recovery");
        }catch(JSONException|ClassCastException invalid){throw new IOException("Invalid completion metadata",invalid);}
    }
    private JSONObject completion()throws IOException {
        if(!preferences.contains(COMPLETION))return null;
        try {
            String raw=preferences.getString(COMPLETION,null);if(raw==null||raw.length()>1024)throw new IOException("Invalid completion marker");JSONObject value=new JSONObject(raw);Set<String> keys=new HashSet<>();Iterator<String> it=value.keys();while(it.hasNext())keys.add(it.next());
            if(!keys.equals(new HashSet<>(Arrays.asList("version","operationId","metadataFingerprint","navigationGeneration","attempt")))||!(value.get("version") instanceof Integer)||value.getInt("version")!=1
                ||!UUID.fromString(value.getString("operationId")).toString().equals(value.getString("operationId"))||!value.getString("metadataFingerprint").matches("[0-9a-f]{64}")
                ||!UUID.fromString(value.getString("attempt")).toString().equals(value.getString("attempt"))
                ||!(value.get("navigationGeneration") instanceof Long||value.get("navigationGeneration") instanceof Integer)||value.getLong("navigationGeneration")<1||value.getLong("navigationGeneration")!=navigationGeneration(preferences))throw new IOException("Completion marker differs from current navigation generation");
            return value;
        }catch(JSONException|ClassCastException|IllegalArgumentException invalid){throw new IOException("Malformed completion marker",invalid);}
    }
    /** Clean only receipts named by our synced completion marker, and only AFTER the physical record is absent. */
    private void cleanupCompleted()throws IOException {
        JSONObject marker=completion();if(marker==null)return;
        if(journal.load()!=null)return; // A pending record still needs both receipts, including at INDEX_REPAIRED.
        try {
            String id=marker.getString("operationId"),fingerprint=marker.getString("metadataFingerprint");
            DirectoryRenameRepair.validateCompletedReceipt(states,"state",id,fingerprint);
            DirectoryRenameRepair.validateCompletedReceipt(preferences,"metadata",id,fingerprint);
            String stateKey="directory-repair-state:"+id,metadataKey="directory-repair-metadata:"+id;
            if(!states.edit().putString("directory-cleanup-state-attempt",UUID.randomUUID().toString()).remove(stateKey).commit()||states.contains(stateKey))throw new IOException("Completed state receipt cleanup needs retry");
            if(!preferences.edit().putString("directory-cleanup-metadata-attempt",UUID.randomUUID().toString()).remove(metadataKey).remove(COMPLETION).commit()||preferences.contains(metadataKey)||preferences.contains(COMPLETION)) {
                // commit(false) can already have removed the marker in memory. Keep a retry owner
                // visible in this process too; a fresh process also accepts either durable result.
                preferences.edit().putString(COMPLETION,marker.toString()).commit();
                throw new IOException("Completed metadata receipt cleanup needs retry");
            }
        }catch(JSONException invalid){throw new IOException("Invalid completed operation identity",invalid);}
    }
}
