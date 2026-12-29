// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.Context;
import android.system.OsConstants;
import java.io.*;
import java.util.*;

/** Confirmed per-file execution; recovery NEVER invokes its native backend. Not a UI or provider-row deleter. */
public final class FolderDeleteExecutor {
    public interface Discovery { Collection<FolderDeleteBindings.Discovered> current()throws IOException; }
    /** Explicit low-level seam for fault tests. The default backend is checked native API2 only. */
    public interface Backend { boolean available(); Outcome unlink(FolderDeleteJournal.Entry entry)throws IOException; }
    public static final class Outcome {
        public final boolean removed,verified;public final int errno;
        public Outcome(boolean removed,boolean verified,int errno){if(verified&&!removed||errno<0||verified&&errno!=0)throw new IllegalArgumentException("Invalid unlink outcome");this.removed=removed;this.verified=verified;this.errno=errno;}
    }
    public static final Backend NATIVE=new Backend(){
        public boolean available(){return NativeFileOps.unlinkAvailable();}
        public Outcome unlink(FolderDeleteJournal.Entry e)throws IOException {
            NativeFileOps.UnlinkResult r=NativeFileOps.unlinkFile(new File(e.path).getParent(),new File(e.path).getName(),e.parent.device,e.parent.inode,e.node.device,e.node.inode,e.node.size,e.node.modifiedSeconds);
            boolean exact=r.parentDevice==e.parent.device&&r.parentInode==e.parent.inode&&r.sourceDevice==e.node.device&&r.sourceInode==e.node.inode&&r.sourceSize==e.node.size&&r.sourceMtime==e.node.modifiedSeconds;
            return new Outcome(r.removed,r.identityVerified&&exact,r.identityVerified&&!exact?OsConstants.ESTALE:r.errno);
        }
    };
    public static final class Result {
        public final String operationId;public final List<FolderDeleteJournal.Entry> entries;public final boolean recovered;
        private Result(FolderDeleteJournal.Record record,boolean recovered){operationId=record.operationId;entries=record.entries;this.recovered=recovered;}
    }
    private final Context context;private final FolderDeleteJournal journal;private final FolderDeleteEvidence.Observer observer;
    private final DirectoryRenameCatalog.Reader catalog;private final Backend backend;
    public FolderDeleteExecutor(Context context)throws IOException{this(context,new FolderDeleteJournal(context),new AndroidFolderDeleteObserver(context),new AndroidDirectoryCatalog(context),NATIVE);}
    /** Actual preferences/journal remain mandatory even with injected observation/backend faults. */
    public FolderDeleteExecutor(Context context,FolderDeleteJournal journal,FolderDeleteEvidence.Observer observer,DirectoryRenameCatalog.Reader catalog,Backend backend){
        if(context==null||journal==null||observer==null||catalog==null||backend==null)throw new IllegalArgumentException("Complete execution/recovery components required");
        this.context=context;this.journal=journal;this.observer=observer;this.catalog=catalog;this.backend=backend;
    }
    private static void order(){if(Thread.holdsLock(DirectoryRenameJournal.LOCK)&&!Thread.holdsLock(DirectoryMutationGuard.FILE_ACTION_LOCK))throw new IllegalStateException("File-action lock before writer gate required");}
    private FolderDeleteRepair repair(){return new FolderDeleteRepair(context,journal,r->{if(r.evidence==null)throw new IOException("Legacy physical evidence unavailable");return r.evidence.verify(r,observer);});}
    private FolderDeleteJournal.Record current(String id)throws IOException {
        DirectoryMutationGuard.requireNoSessions();FolderDeleteJournal.Record r=journal.load();if(r==null||!r.operationId.equals(id)||r.evidence==null)throw new IOException("Matching version2 Delete intent required");return r;
    }
    private void durable(FolderDeleteJournal.Record expected)throws IOException {
        FolderDeleteJournal.Record r=current(expected.operationId);if(r.phase!=expected.phase||!r.intentFingerprint.equals(expected.intentFingerprint)||!r.outcomeFingerprint.equals(expected.outcomeFingerprint))throw new IOException("Delete acknowledgement not durably readable; no storage authorized");
    }
    /** Fresh confirmation only. Failed commits propagate; callers recover rather than retry this physical loop. */
    public Result execute(FolderDeletePlan plan,FolderDeleteBindings bindings,FolderDeleteEvidence evidence,Discovery discovery,Cancellation cancellation)throws IOException {
        if(discovery==null||cancellation==null)throw new IllegalArgumentException("Fresh discovery and cancellation required");order();
        synchronized(DirectoryMutationGuard.FILE_ACTION_LOCK){synchronized(DirectoryRenameJournal.LOCK){
            DirectoryMutationGuard.requireNoSessions();if(!backend.available())throw new IOException("Checked native unlink unavailable; no intent prepared");cancellation.check();
            if(journal.load()!=null||new DirectoryMutationGuard(context).pending())throw new IOException("Finish existing physical recovery before a new operation");repair().cleanupCompleted();
            bindings.revalidate(plan,observer,catalog,discovery.current(),context.getSharedPreferences("media-state-v1",0).getAll(),context.getSharedPreferences("player-preferences",0).getAll());
            cancellation.check();FolderDeleteJournal.Record record=journal.prepare(plan,bindings,observer,evidence);durable(record);
            for(FolderDeleteJournal.Entry original:record.entries){
                record=current(record.operationId);FolderDeleteJournal.Entry entry=record.entry(original.path);if(entry.status!=FolderDeleteJournal.Status.PENDING)throw new IOException("A physical entry was already admitted; recover without replay");
                try{record.evidence.inspectFiles(record,observer,false);}catch(IOException changed){journal.outcome(record,entry.path,FolderDeleteJournal.Status.CONFLICT,OsConstants.ESTALE,"Pre-unlink evidence changed");throw changed;}
                if(cancellation.isCancelled()){
                    record=journal.keepPending(record,"Cancelled before admission");durable(record);break;
                }
                boolean owners=true;for(String path:entry.owners)owners&=record.entry(path).removed();
                if(!owners){record=journal.outcome(record,entry.path,FolderDeleteJournal.Status.KEPT,0,"Selected owner retained; sidecar protected");continue;}
                record=journal.outcome(record,entry.path,FolderDeleteJournal.Status.INFLIGHT,0,"");durable(record);
                Outcome result;
                try{result=backend.unlink(entry);}catch(RuntimeException|LinkageError uncertain){throw new IOException("Native call did not return a trustworthy outcome; retain INFLIGHT",uncertain);}
                if(result==null)throw new IOException("Missing native result; retain INFLIGHT");
                if(result.removed&&!result.verified){journal.outcome(record,entry.path,FolderDeleteJournal.Status.UNVERIFIED,result.errno,"Native mutation is unverified; never automatically replay or resolve");throw new IOException("Unverified native removal retains explicit conflict");}
                Set<String> absent;
                try{absent=record.evidence.inspectFiles(record,observer,true);}catch(IOException changed){journal.outcome(record,entry.path,result.removed?FolderDeleteJournal.Status.UNVERIFIED:FolderDeleteJournal.Status.CONFLICT,OsConstants.ESTALE,"Post-call physical/alias evidence changed");throw changed;}
                if(result.removed&&!absent.contains(entry.path)){journal.outcome(record,entry.path,FolderDeleteJournal.Status.UNVERIFIED,OsConstants.ESTALE,"Reported removal lacks namespace absence proof");throw new IOException("Native removal lacks physical absence proof");}
                FolderDeleteJournal.Status status=absent.contains(entry.path)?(result.removed?FolderDeleteJournal.Status.REMOVED:FolderDeleteJournal.Status.ABSENT):FolderDeleteJournal.Status.KEPT;
                record=journal.outcome(record,entry.path,status,result.removed?0:result.errno,status==FolderDeleteJournal.Status.ABSENT?"Confirmed namespace absence after refused call; no inode-removal inference":status==FolderDeleteJournal.Status.KEPT?"Refused call; expected object and aliases retained":"Verified native result and physical absence");
            }
            return finish(record,false);
        }}
    }
    /** Reads and repairs only. Never checks backend availability or calls backend.unlink, including after process death. */
    public Result recover()throws IOException {
        order();synchronized(DirectoryMutationGuard.FILE_ACTION_LOCK){synchronized(DirectoryRenameJournal.LOCK){
            DirectoryMutationGuard.requireNoSessions();FolderDeleteJournal.Record record=journal.load();if(record==null){repair().cleanupCompleted();return null;}if(record.evidence==null)throw new IOException("Legacy intent has no physical recovery evidence");
            if(record.phase==FolderDeleteJournal.Phase.FILES){
                for(FolderDeleteJournal.Entry original:record.entries){
                    record=current(record.operationId);FolderDeleteJournal.Entry entry=record.entry(original.path);
                    if(entry.status==FolderDeleteJournal.Status.UNVERIFIED)throw new IOException("Known unverified mutation requires explicit resolution; no automatic storage or pruning");
                    Set<String> absent=record.evidence.inspectFiles(record,observer,true);
                    if(entry.status==FolderDeleteJournal.Status.PENDING)record=journal.outcome(record,entry.path,FolderDeleteJournal.Status.KEPT,0,"Interrupted before admission; never resumed storage");
                    else if(entry.status==FolderDeleteJournal.Status.INFLIGHT||entry.status==FolderDeleteJournal.Status.CONFLICT){
                        boolean missing=absent.contains(entry.path);record=journal.outcome(record,entry.path,missing?FolderDeleteJournal.Status.ABSENT:FolderDeleteJournal.Status.KEPT,0,missing?"Interrupted operation; proven namespace absence only":"Interrupted operation; expected object/aliases retained, no storage replay");
                    }
                }
            }
            return finish(record,true);
        }}
    }
    private Result finish(FolderDeleteJournal.Record record,boolean recovered)throws IOException {
        if(record.phase==FolderDeleteJournal.Phase.FILES){record.evidence.inspectFiles(record,observer,false);record=journal.phase(record,FolderDeleteJournal.Phase.REPAIR);}
        Result result=new Result(record,recovered);repair().finish(record.operationId);return result;
    }
}
