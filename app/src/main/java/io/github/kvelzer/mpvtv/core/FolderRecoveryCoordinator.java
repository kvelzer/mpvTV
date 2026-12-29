// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.IOException;
import java.util.*;

/** Startup dispatch and inspection only. Recovery never starts or repeats a physical operation. */
public final class FolderRecoveryCoordinator {
    public enum Kind { NONE, RENAME, DELETE, UNCOMMITTED_RENAME, UNCOMMITTED_DELETE, CONFLICT, UNREADABLE }
    public static final class Snapshot {
        public final Kind kind;
        public final DirectoryRenameJournal.Record rename;
        public final FolderDeleteJournal.Record deletion;
        public final String problem;
        public final boolean cleanupPending;
        private Snapshot(Kind kind,DirectoryRenameJournal.Record rename,FolderDeleteJournal.Record deletion,String problem,boolean cleanupPending){
            this.kind=kind;this.rename=rename;this.deletion=deletion;this.problem=problem;this.cleanupPending=cleanupPending;
        }
        public boolean pending(){return kind!=Kind.NONE;}
        public boolean needsAttention(){return pending()||cleanupPending;}
        public boolean unverified(){if(deletion!=null)for(FolderDeleteJournal.Entry e:deletion.entries)if(e.status==FolderDeleteJournal.Status.UNVERIFIED)return true;return false;}
    }
    public static final class Outcome {
        public final Snapshot before,after;
        public final DirectoryRenameCoordinator.Outcome rename;
        public final FolderDeleteExecutor.Result deletion;
        private Outcome(Snapshot before,Snapshot after,DirectoryRenameCoordinator.Outcome rename,FolderDeleteExecutor.Result deletion){this.before=before;this.after=after;this.rename=rename;this.deletion=deletion;}
    }
    /** Test seam for actual executor dispatch. Factories must implement recovery only, never execution. */
    public interface Recovery {
        DirectoryRenameCoordinator.Outcome rename(Context context)throws IOException;
        FolderDeleteExecutor.Result deletion(Context context)throws IOException;
    }
    private static final Recovery ANDROID=new Recovery(){
        public DirectoryRenameCoordinator.Outcome rename(Context c)throws IOException{return new DirectoryRenameCoordinator(c).recover();}
        public FolderDeleteExecutor.Result deletion(Context c)throws IOException{return new FolderDeleteExecutor(c).recover();}
    };
    private final Context context;
    private SharedPreferences preferences;
    private final Recovery recovery;
    public FolderRecoveryCoordinator(Context context){this(context,ANDROID);}
    public FolderRecoveryCoordinator(Context context,Recovery recovery){
        if(context==null||recovery==null)throw new IllegalArgumentException("Actual context and recovery required");
        this.context=context.getApplicationContext();this.recovery=recovery;
    }
    private static void order(){if(Thread.holdsLock(DirectoryRenameJournal.LOCK)&&!Thread.holdsLock(DirectoryMutationGuard.FILE_ACTION_LOCK))throw new IllegalStateException("File-action lock before writer gate required");}
    private static boolean exists(File f)throws IOException{try{Os.lstat(f.getPath());return true;}catch(ErrnoException e){if(e.errno==OsConstants.ENOENT)return false;throw new IOException("Cannot establish journal presence",e);}}
    private static boolean committed(File f)throws IOException{return exists(f)||exists(new File(f+".bak"));}
    private SharedPreferences preferences(){if(preferences==null)preferences=context.getSharedPreferences("player-preferences",0);return preferences;}
    private boolean cleanup(){return preferences().contains("directory-completion-v1")||preferences().contains("folder-delete-completion-v1");}
    /** Loads only private journals. No storage observer, native library, provider query or receipt repair. */
    public Snapshot inspect(){
        order();synchronized(DirectoryMutationGuard.FILE_ACTION_LOCK){synchronized(DirectoryRenameJournal.LOCK){return inspectLocked();}}
    }
    private Snapshot inspectLocked(){
        // Copy records/variants are protected before preferences or another journal can recover.
        if(DirectoryMutationGuard.copyExists(DirectoryMutationGuard.copyFile(context)))return new Snapshot(Kind.UNREADABLE,null,null,"A Copy record requires verified recovery. The record and playback protection remain in place.",false);
        boolean cleanup=cleanup();
        try{
            File rename=DirectoryRenameJournal.defaultFile(context),deletion=FolderDeleteJournal.defaultFile(context);
            boolean r=committed(rename),d=committed(deletion),rn=exists(new File(rename+".new")),dn=exists(new File(deletion+".new"));
            if((r||rn)&&(d||dn))return new Snapshot(Kind.CONFLICT,null,null,"Two folder operation journals are present. Automatic recovery is paused.",cleanup);
            if(r){DirectoryRenameJournal.Record record=new DirectoryRenameJournal(new DirectoryRenameJournal.FileStore(rename)).load();if(record==null)throw new IOException("Rename journal disappeared during inspection");return new Snapshot(Kind.RENAME,record,null,"",cleanup);}
            if(d){FolderDeleteJournal.Record record=new FolderDeleteJournal(context).load();if(record==null)throw new IOException("Delete journal disappeared during inspection");return new Snapshot(Kind.DELETE,null,record,"",cleanup);}
            return new Snapshot(rn?Kind.UNCOMMITTED_RENAME:dn?Kind.UNCOMMITTED_DELETE:Kind.NONE,null,null,"",cleanup);
        }catch(IOException|RuntimeException failure){return new Snapshot(Kind.UNREADABLE,null,null,"The saved folder operation cannot be read: "+message(failure),cleanup);}
    }
    private static String message(Throwable e){return e.getMessage()==null?e.getClass().getSimpleName():e.getMessage();}
    /** No pending operation needs permissions or a physical recovery factory; completion-only cleanup is structural. */
    public Outcome recover()throws IOException{
        order();synchronized(DirectoryMutationGuard.FILE_ACTION_LOCK){synchronized(DirectoryRenameJournal.LOCK){
            Snapshot before=inspectLocked();DirectoryRenameCoordinator.Outcome renamed=null;FolderDeleteExecutor.Result deleted=null;
            if(before.kind==Kind.CONFLICT||before.kind==Kind.UNREADABLE)throw new IOException(before.problem);
            if(before.pending())DirectoryMutationGuard.requireNoSessions();
            switch(before.kind){
                case DELETE:
                    if(before.deletion.version!=2||before.deletion.evidence==null)throw new IOException("This older Delete record lacks physical recovery evidence. It remains protected.");
                    if(before.unverified())throw new IOException("A deletion could not be verified. Automatic recovery is paused; the saved operation and playback protection remain in place.");
                    deleted=recovery.deletion(context);break;
                case RENAME:renamed=recovery.rename(context);break;
                case UNCOMMITTED_DELETE:new FolderDeleteJournal(context).discardUncommitted();break;
                case UNCOMMITTED_RENAME:
                    // .new alone never authorized a storage call. Recheck both committed spellings.
                    File file=DirectoryRenameJournal.defaultFile(context);
                    if(committed(file)||!new DirectoryRenameJournal.FileStore(file).replace(null,null))throw new IOException("Cannot discard uncommitted Rename preparation");break;
                default:break;
            }
            Snapshot after=inspectLocked();if(after.pending())throw new IOException("Folder recovery remains pending; no further operation is authorized");
            if(preferences().contains("directory-completion-v1"))new DirectoryRenameCoordinator(context).recover();
            if(preferences().contains("folder-delete-completion-v1"))new FolderDeleteRepair(context,record->{throw new IOException("Completion-only cleanup must never request physical proof");}).cleanupCompleted();
            new DirectoryMutationGuard(context).reload();after=inspectLocked();
            if(after.needsAttention())throw new IOException("Folder recovery cleanup remains pending");
            if(deleted!=null)for(FolderDeleteJournal.Entry e:deleted.entries)if(e.removed())for(String uri:e.aliases)ThumbnailRepository.get(context).invalidate(android.net.Uri.parse(uri));
            return new Outcome(before,after,renamed,deleted);
        }}
    }
}
