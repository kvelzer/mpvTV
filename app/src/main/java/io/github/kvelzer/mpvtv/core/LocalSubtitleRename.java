// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.net.Uri;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

/** Confirmed filesystem-only family rename. Provider families require a separate operation plan. */
public final class LocalSubtitleRename {
    public interface Renamer { Uri rename(MediaItem item, String name) throws IOException; }
    public static final class Entry {
        public final MediaItem source;
        public final String targetName;
        private final long length, modified;
        private Entry(MediaItem source, String targetName) {
            this.source=source;this.targetName=targetName;
            length=source.file.length();modified=source.file.lastModified();
        }
        void validate() throws IOException {
            File file=source.file.getAbsoluteFile();
            if(!new File(file.getParentFile().getCanonicalFile(),file.getName()).equals(file.getCanonicalFile()))
                throw new IOException("Linked or changed file: "+source.name);
            if(!source.file.isFile() || source.file.length()!=length || source.file.lastModified()!=modified)
                throw new IOException("File changed since confirmation: "+source.name);
        }
    }
    public static final class Plan {
        public final Entry video;
        public final List<Entry> subtitles;
        public final List<String> sharedOwners;
        private final File directory;
        private Plan(Entry video,List<Entry> subtitles,List<String> owners,File directory) {
            this.video=video;this.subtitles=Collections.unmodifiableList(subtitles);
            sharedOwners=Collections.unmodifiableList(owners);this.directory=directory;
        }
        public List<Entry> entries(boolean includeSubtitles) {
            List<Entry> entries=new ArrayList<>();entries.add(video);
            if(includeSubtitles)entries.addAll(subtitles);return entries;
        }
    }
    public static final class Outcome {
        public Uri videoUri;
        public int completed, total;
        public boolean metadataSaved;
        public final List<String> failures=new ArrayList<>();
        public final LinkedHashMap<Uri,Uri> renamed=new LinkedHashMap<>();
    }

    public static Plan plan(MediaItem media,String newName) throws IOException {
        return plan(media,newName,null);
    }
    public static Plan plan(MediaItem media,String newName,String audioUri) throws IOException {
        validName(newName);
        if(media.file==null || !media.file.isFile())throw new IOException("A known local video file is required");
        File source=media.file.getAbsoluteFile(),canonical=source.getCanonicalFile();
        if(!new File(source.getParentFile().getCanonicalFile(),source.getName()).equals(canonical))throw new IOException("Linked or ambiguous file paths are not supported by local family rename");
        File directory=source.getParentFile(),canonicalDirectory=directory.getCanonicalFile();File[] children=directory.listFiles();
        if(children==null)throw new IOException("Video folder is unavailable");
        String oldStem=stem(source.getName()),newStem=stem(newName);
        List<Entry> subtitles=new ArrayList<>();List<String> owners=new ArrayList<>();
        for(File child:children) {
            if(!child.isFile() || !new File(canonicalDirectory,child.getName()).equals(child.getCanonicalFile()))continue;
            String name=child.getName();
            boolean audio = !child.equals(source) && Uri.fromFile(child).toString().equals(audioUri)
                && name.toLowerCase(Locale.US).matches(".+\\.(ac3|eac3|dts|aac|m4a|flac|mp3|wav|opus|ogg|mka|wma)");
            if(audio || SubtitleRepository.matches(oldStem,name)) {
                String suffix=subtitleSuffix(oldStem,name);
                if(suffix==null)continue;
                String target=newStem+suffix;
                MediaItem item=new MediaItem(Uri.fromFile(child),name,"application/octet-stream",directory.getPath(),
                    child.length(),child.lastModified(),0,0,0,child);
                subtitles.add(new Entry(item,target));
            }
        }
        for(File child:children)if(child.isFile() && !child.equals(source) && MediaRepository.isVideo(child.getName()) && new File(canonicalDirectory,child.getName()).equals(child.getCanonicalFile())) {
            for(Entry subtitle:subtitles)if(SubtitleRepository.matches(stem(child.getName()),subtitle.source.name)) {
                owners.add(child.getName());break;
            }
        }
        Collections.sort(subtitles,(a,b)->a.source.name.compareTo(b.source.name));Collections.sort(owners);
        return new Plan(new Entry(media,newName),subtitles,owners,directory);
    }
    private static String subtitleSuffix(String mediaStem,String name) {
        String base=mediaStem.toLowerCase(Locale.US);
        for(int dot=name.indexOf('.',1);dot>=0;dot=name.indexOf('.',dot+1))
            if(name.substring(0,dot).toLowerCase(Locale.US).equals(base))return name.substring(dot);
        return null;
    }
    public static String editableStem(String name) {
        return name == null ? "" : stem(name);
    }
    public static String preserveExtension(String originalName, String requestedName) {
        if (requestedName == null) return "";
        String trimmed = requestedName.trim();
        if (trimmed.isEmpty() || originalName == null) return trimmed;
        int origDot = originalName.lastIndexOf('.');
        if (origDot <= 0 || origDot >= originalName.length() - 1) return trimmed;
        String origExt = originalName.substring(origDot);
        if (trimmed.endsWith(".")) {
            String base = trimmed;
            while (base.endsWith(".")) base = base.substring(0, base.length()-1).trim();
            return base.isEmpty() ? "" : base + origExt;
        }
        int reqDot = trimmed.lastIndexOf('.');
        if (reqDot <= 0 || reqDot >= trimmed.length() - 1) return trimmed + origExt;
        return trimmed;
    }
    private static String stem(String name) {int dot=name.lastIndexOf('.');return dot>0?name.substring(0,dot):name;}
    private static void validName(String name) throws IOException {
        if(name==null || name.trim().isEmpty() || name.equals(".") || name.equals("..") ||
            name.indexOf('/')>=0 || name.indexOf('\\')>=0 || name.indexOf('\0')>=0)throw new IOException("Invalid file name");
    }
    private static void validate(Plan plan,List<Entry> entries) throws IOException {
        File[] children=plan.directory.listFiles();if(children==null)throw new IOException("Video folder is unavailable");
        HashSet<String> targets=new HashSet<>();
        for(Entry entry:entries) {
            entry.validate();validName(entry.targetName);
            if(!entry.source.file.getCanonicalFile().getParentFile().equals(plan.directory.getCanonicalFile()))throw new IOException("Source left the confirmed folder");
            if(!targets.add(entry.targetName.toLowerCase(Locale.US)))throw new IOException("Two files would have the same destination name");
            for(File child:children)if(child.getName().equalsIgnoreCase(entry.targetName) && !child.equals(entry.source.file))
                throw new IOException("A file with that name exists: "+entry.targetName);
        }
    }
    public static Outcome execute(Plan plan,boolean includeSubtitles,MediaRepository repository,PlaybackStateStore states) throws IOException {
        return execute(plan,includeSubtitles,repository,states,repository::rename);
    }
    /** Caller serializes mutations. The seam injects bounded per-file IO refusal in disposable tests. */
    public static Outcome execute(Plan plan,boolean includeSubtitles,MediaRepository repository,PlaybackStateStore states,Renamer renamer) throws IOException {
        if(!states.repairPendingMigrations())throw new IOException("Saved file history must be repaired before another file operation");
        List<Entry> entries=plan.entries(includeSubtitles);validate(plan,entries);
        Outcome result=new Outcome();result.total=entries.size();
        Entry primary=plan.video;
        result.videoUri=primary.source.file.getName().equals(primary.targetName)?primary.source.uri:renamer.rename(primary.source,primary.targetName);
        result.completed++;result.renamed.put(primary.source.uri,result.videoUri);
        String actualName=repository.describe(result.videoUri).name;
        boolean expected=actualName.equals(primary.targetName) && new File(plan.directory,primary.targetName).isFile();
        LinkedHashMap<Uri,Uri> related=new LinkedHashMap<>();
        for(int index=1;index<entries.size();index++) {
            Entry entry=entries.get(index);
            if(!expected) {result.failures.add(entry.source.name+": video received an unexpected destination name; companion was kept");continue;}
            try {
                // Recheck before each mutation; earlier successful files are never replayed here.
                validate(plan,Collections.singletonList(entry));
                Uri next=entry.source.file.getName().equals(entry.targetName)?entry.source.uri:renamer.rename(entry.source,entry.targetName);
                related.put(entry.source.uri,next);result.renamed.put(entry.source.uri,next);result.completed++;
            }catch(Exception failure){result.failures.add(entry.source.name+": "+(failure.getMessage()==null?failure.getClass().getSimpleName():failure.getMessage()));}
        }
        if(!expected)result.failures.add("Video renamed to "+actualName+"; related files were kept");
        result.metadataSaved=states.remap(primary.source.uri,result.videoUri,related,actualName);
        if(!result.metadataSaved)result.failures.add("Files changed, but saved playback state or history needs repair");
        return result;
    }
}
