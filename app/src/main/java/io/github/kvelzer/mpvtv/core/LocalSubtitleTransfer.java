// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** One confirmed local-source family. Caller serializes storage and state mutations. */
public final class LocalSubtitleTransfer {
    public interface Copier {
        /** Return a newly owned complete output. Execution passes move=false and owns source removal. */
        Uri copy(MediaItem source,String name,boolean move,Cancellation token,MediaRepository.TransferProgress progress)throws IOException;
    }
    public interface Progress { void transferred(MediaItem source,int completed,int total,long bytes); }
    public static final class Plan {
        public final LocalSubtitleRename.Plan family;
        public final List<LocalSubtitleRename.Entry> entries;
        public final Map<String,String> names;
        private final File folder;
        private final Uri tree;
        private final android.content.Context context;
        private Plan(LocalSubtitleRename.Plan family,boolean include,List<String> existing,File folder,Uri tree,android.content.Context context)throws IOException {
            this.family=family;this.entries=Collections.unmodifiableList(family.entries(include));
            List<String> sources=new ArrayList<>();for(LocalSubtitleRename.Entry entry:entries)sources.add(entry.source.name);
            try{names=FamilyCopyNames.choose(family.video.source.name,sources,existing);}
            catch(IllegalArgumentException failure){throw new IOException(failure.getMessage(),failure);}
            this.folder=folder;this.tree=tree;this.context=context;
        }
    }
    public static final class PendingRemoval {
        public final MediaItem source;
        public final Uri destination;
        public final Exception cause;
        public final boolean primary;
        private final LocalSubtitleRename.Entry entry;
        private final MediaRepository.MoveProof proof;
        private PendingRemoval(MediaItem source,Uri destination,Exception cause,boolean primary,LocalSubtitleRename.Entry entry,MediaRepository.MoveProof proof) {
            this.source=source;this.destination=destination;this.cause=cause;this.primary=primary;
            this.entry=entry;this.proof=proof;
        }
    }
    public static final class Outcome {
        public int completed,total;
        public boolean cancelled,metadataSaved=true;
        public Uri videoUri;
        public final LinkedHashMap<Uri,Uri> copied=new LinkedHashMap<>(),moved=new LinkedHashMap<>();
        public final List<PendingRemoval> pending=new ArrayList<>();
        public final List<String> failures=new ArrayList<>();
    }
    public static Plan plan(LocalSubtitleRename.Plan family,boolean include,File folder)throws IOException {
        File[] children=folder.listFiles();if(!folder.isDirectory()||children==null)throw new IOException("Destination folder is unavailable");
        List<String> names=new ArrayList<>();for(File child:children)names.add(child.getName());
        return new Plan(family,include,names,folder,null,null);
    }
    public static Plan plan(LocalSubtitleRename.Plan family,boolean include,Uri tree,android.content.Context context)throws IOException {
        return new Plan(family,include,documentNames(tree,context),null,tree,context);
    }
    private static List<String> documentNames(Uri tree,android.content.Context context)throws IOException {
        Uri parent=DocumentsContract.buildDocumentUriUsingTree(tree,DocumentsContract.getTreeDocumentId(tree));
        Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(parent,DocumentsContract.getDocumentId(parent));
        List<String> names=new ArrayList<>();
        try(Cursor c=context.getContentResolver().query(children,new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},null,null,null)) {
            if(c==null)throw new IOException("Destination listing unavailable");
            while(c.moveToNext())names.add(c.getString(0));
        }
        return names;
    }
    public static Outcome execute(Plan plan,boolean move,MediaRepository repository,PlaybackStateStore states,
            Cancellation token,Progress progress)throws IOException {
        Copier copier=(item,name,moving,cancel,update)->plan.folder!=null?
            repository.copyToNamed(item,plan.folder,name,moving,cancel,update):
            repository.copyToNamed(item,plan.tree,name,moving,cancel,update);
        return execute(plan,move,repository,states,token,progress,copier);
    }
    /** Inject bounded IO failures without replacing actual source validation or state repair. */
    public static Outcome execute(Plan plan,boolean move,MediaRepository repository,PlaybackStateStore states,
            Cancellation token,Progress progress,Copier copier)throws IOException {
        if(!states.repairPendingMigrations())throw new IOException("Saved file history must be repaired before another file operation");
        for(LocalSubtitleRename.Entry entry:plan.entries)entry.validate();
        List<String> occupied=new ArrayList<>();
        if(plan.folder!=null) {
            File[] children=plan.folder.listFiles();if(children==null)throw new IOException("Destination folder is unavailable");
            for(File child:children)occupied.add(child.getName());
        }else occupied=documentNames(plan.tree,plan.context);
        for(String name:plan.names.values())for(String existing:occupied)
            if(name.equalsIgnoreCase(existing))throw new IOException("Destination changed since confirmation: "+name);
        Outcome result=new Outcome();result.total=plan.entries.size();
        for(int index=0;index<plan.entries.size();index++) {
            if(token.isCancelled())break;
            LocalSubtitleRename.Entry entry=plan.entries.get(index);boolean primary=index==0;int completed=result.completed;
            MediaItem source=primary?entry.source:subtitleItem(entry.source);
            boolean destinationFresh=false;
            MediaRepository.MoveProof proof=null;
            try {
                entry.validate();
                // Own the complete output before changing state or removing its source.
                MediaRepository.TransferProgress update=bytes->{
                    if(progress!=null)progress.transferred(source,completed,result.total,bytes);
                };
                if(move)proof=repository.prepareMove(source,update);
                Uri destination=copier.copy(source,plan.names.get(source.name),false,token,move ? proof : update);
                result.copied.put(source.uri,destination);
                if(primary)result.videoUri=destination;
                if(primary && !states.remove(destination)) {
                    result.metadataSaved=false;
                    result.failures.add("Copy completed, but old destination state or history could not be cleared; sources were kept");
                    break;
                }
                destinationFresh=true;
                if(move)proof.remove(destination,token);
                result.completed++;
                if(move)result.moved.put(source.uri,destination);
            }catch(MediaRepository.MoveSourceException failure) {
                result.copied.put(source.uri,failure.destination);
                if(primary)result.videoUri=failure.destination;
                if(primary && !destinationFresh && !states.remove(failure.destination)) {
                    result.metadataSaved=false;
                    result.failures.add("Copy completed, but destination metadata needs repair; sources were kept");
                    break;
                }
                result.pending.add(new PendingRemoval(source,failure.destination,(Exception)failure.getCause(),primary,entry,proof));
                result.failures.add(source.name+": "+failure.getMessage());
                // Keep every unstarted sidecar when the primary has not moved.
                if(primary)break;
            }catch(Exception failure) {
                if(!token.isCancelled())result.failures.add(source.name+": "+message(failure));
                if(primary)break;
            }
        }
        result.cancelled=token.isCancelled();
        Uri primary=plan.family.video.source.uri;
        if(move && result.moved.containsKey(primary)) {
            LinkedHashMap<Uri,Uri> related=new LinkedHashMap<>(result.moved);related.remove(primary);
            result.metadataSaved=states.remap(primary,result.videoUri,related,repository.describe(result.videoUri).name);
            if(!result.metadataSaved)result.failures.add("Files moved, but saved playback state or history needs repair");
        }
        if(!result.cancelled && result.copied.size()<result.total)
            result.failures.add((result.total-result.copied.size())+" uncompleted file(s) remain at the source");
        return result;
    }
    /** Retained-process consent retry: remove the recorded source, never create another output. */
    public static boolean retryRemoval(PendingRemoval pending,Uri movedVideo,MediaRepository repository,PlaybackStateStore states)throws IOException {
        if(!states.repairPendingMigrations())throw new IOException("Saved file history must be repaired before source removal");
        if(!pending.primary && movedVideo==null)throw new IOException("Moved video identity is unavailable");
        pending.entry.validate();
        if(pending.proof==null)throw new IOException("Missing Move proof");
        pending.proof.remove(pending.destination,new Cancellation());
        if(pending.primary)return states.remap(pending.source.uri,pending.destination,Collections.<Uri,Uri>emptyMap(),repository.describe(pending.destination).name);
        return states.remap(movedVideo,movedVideo,Collections.singletonMap(pending.source.uri,pending.destination),null);
    }
    private static MediaItem subtitleItem(MediaItem source) {
        String extension=SubtitleRepository.extension(source.name),mime=android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
        if(extension.equals("srt"))mime="application/x-subrip";
        else if(extension.equals("ass")||extension.equals("ssa"))mime="text/x-ssa";
        else if(extension.equals("idx")||extension.equals("sub")||extension.equals("sup"))mime="application/octet-stream";
        if(mime==null)mime="text/plain";
        return new MediaItem(source.uri,source.name,mime,source.parent,source.size,source.modifiedMs,0,0,0,source.file);
    }
    private static String message(Exception failure){return failure.getMessage()==null?failure.getClass().getSimpleName():failure.getMessage();}
}
