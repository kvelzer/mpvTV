// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.net.Uri;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** One confirmed local family; partial storage results stay separate from reference repair. */
public final class LocalSubtitleDelete {
    public interface Deleter { void delete(MediaItem item) throws IOException; }
    public static final class Outcome {
        public int total;
        public boolean metadataSaved;
        public final Set<Uri> deleted=new HashSet<>();
        public final List<String> failures=new ArrayList<>();
    }
    public static Outcome execute(LocalSubtitleRename.Plan plan,boolean includeSubtitles,
            MediaRepository repository,PlaybackStateStore states) throws IOException {
        return execute(plan,includeSubtitles,repository,states,repository::delete);
    }
    public static Outcome execute(LocalSubtitleRename.Plan plan,boolean includeSubtitles,
            MediaRepository repository,PlaybackStateStore states,Deleter deleter) throws IOException {
        List<LocalSubtitleRename.Entry> entries=plan.entries(includeSubtitles);
        Set<Uri> plannedSubtitles=new HashSet<>();
        for(LocalSubtitleRename.Entry entry:entries){entry.validate();if(entry!=plan.video)plannedSubtitles.add(entry.source.uri);}
        if(!states.canForgetDeletedFiles(Collections.singleton(plan.video.source.uri),plannedSubtitles,Collections.<Uri>emptySet()))
            throw new IOException("Saved file state must be repaired before deletion");
        Outcome result=new Outcome();result.total=entries.size();
        // A primary refusal must leave every associated file untouched, including consent retries.
        deleter.delete(plan.video.source);result.deleted.add(plan.video.source.uri);
        Set<Uri> subtitles=new HashSet<>();
        for(int index=1;index<entries.size();index++) {
            LocalSubtitleRename.Entry entry=entries.get(index);
            try{entry.validate();deleter.delete(entry.source);result.deleted.add(entry.source.uri);subtitles.add(entry.source.uri);}
            catch(Exception failure){result.failures.add(entry.source.name+": "+(failure.getMessage()==null?failure.getClass().getSimpleName():failure.getMessage()));}
        }
        Set<Uri> broken=new HashSet<>();
        for(LocalSubtitleRename.Entry track:plan.subtitles) {
            if(subtitles.contains(track.source.uri))continue;
            boolean index=isVobSubIndex(track.source.file),data=isVobSubData(track.source.file);
            if(!index && !data)continue;
            String name=track.source.name;int dot=name.lastIndexOf('.');
            if(dot<0)continue;String companion=name.substring(0,dot)+(index?".sub":".idx");
            for(LocalSubtitleRename.Entry candidate:plan.subtitles)
                if(candidate.source.name.equalsIgnoreCase(companion) && subtitles.contains(candidate.source.uri))broken.add(track.source.uri);
        }
        result.metadataSaved=states.forgetDeletedFiles(Collections.singleton(plan.video.source.uri),subtitles,broken);
        if(!result.metadataSaved)result.failures.add("Files deleted, but saved playback references or history needs repair");
        return result;
    }
    private static boolean isVobSubData(File file) {
        if(!SubtitleRepository.extension(file.getName()).equals("sub") || !file.isFile())return false;
        try(FileInputStream input=new FileInputStream(file)){return input.read()==0&&input.read()==0&&input.read()==1;}
        catch(IOException unavailable){return false;}
    }
    private static boolean isVobSubIndex(File file) {
        if(!SubtitleRepository.extension(file.getName()).equals("idx") || !file.isFile())return false;
        // Prove the index format before treating a surviving file as a broken default bitmap track.
        try(BufferedReader reader=new BufferedReader(new InputStreamReader(new FileInputStream(file),"UTF-8"))) {
            char[] header=new char[256];int count=reader.read(header);
            return count>0 && new String(header,0,count).replace("\ufeff","").trim().toLowerCase(Locale.US).startsWith("# vobsub index file");
        }catch(IOException unavailable){return false;}
    }
}
