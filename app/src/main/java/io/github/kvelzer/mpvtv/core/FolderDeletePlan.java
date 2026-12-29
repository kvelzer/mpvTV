// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

/** Read-only single-folder media deletion proposal. This class cannot delete files or commit state. */
public final class FolderDeletePlan {
    public interface Classifier {
        boolean isVideo(String name);
        boolean isSubtitle(String name);
        boolean matches(String videoName, String subtitleName);
    }
    public enum Role { VIDEO, SUBTITLE }
    public static final class Entry {
        public final String path;
        public final Role role;
        public final DirectoryRenamePlan.Node observation;
        /** Selected video paths that must succeed before a future executor may remove this sidecar. */
        public final List<String> owners;
        private Entry(String path, Role role, DirectoryRenamePlan.Node observation,List<String> owners) {
            this.path=path; this.role=role; this.observation=observation;this.owners=Collections.unmodifiableList(new ArrayList<>(owners));
        }
    }
    public final String folder, allowedRoot, fingerprint;
    public final boolean recursive, includeSubtitles;
    public final List<Entry> entries;
    /** Matching subtitles retained because an unselected physical video also owns them. */
    public final Map<String,List<String>> sharedSubtitles;
    /** All physical files in the observed scope that are outside the proposed deletion. */
    public final List<String> retainedFiles;
    public final long bytes;
    public final int videos, subtitles;
    private final Set<String> represented;
    private final Map<String,DirectoryRenamePlan.Node> observed;
    private final Map<String,List<String>> listings;
    private final DirectoryRenamePlan.Limits limits;
    private final Classifier classifier;

    private FolderDeletePlan(String folder,String allowedRoot,boolean recursive,boolean includeSubtitles,
            Set<String> represented,DirectoryRenamePlan.Limits limits,Classifier classifier,
            Map<String,DirectoryRenamePlan.Node> observed,Map<String,List<String>> listings,
            List<Entry> entries,Map<String,List<String>> shared,List<String> retained)throws IOException {
        this.folder=folder;this.allowedRoot=allowedRoot;this.recursive=recursive;this.includeSubtitles=includeSubtitles;
        this.represented=Collections.unmodifiableSet(new TreeSet<>(represented));this.limits=limits;this.classifier=classifier;
        this.observed=Collections.unmodifiableMap(new TreeMap<>(observed));
        this.listings=Collections.unmodifiableMap(new TreeMap<>(listings));
        this.entries=Collections.unmodifiableList(new ArrayList<>(entries));
        sharedSubtitles=Collections.unmodifiableMap(new TreeMap<>(shared));retainedFiles=Collections.unmodifiableList(new ArrayList<>(retained));
        long total=0;int v=0,s=0;
        for(Entry e:entries) {
            if(e.observation.size>Long.MAX_VALUE-total)throw new IOException("Deletion size overflow");
            total+=e.observation.size;if(e.role==Role.VIDEO)v++;else s++;
        }
        bytes=total;videos=v;subtitles=s;fingerprint=digest();
    }
    /** representedVideos must come from the caller's complete frozen discovery scope, with its filters already applied. */
    public static FolderDeletePlan prepare(DirectoryRenamePlan.FileSystem fs,String folder,String allowedRoot,
            Set<String> representedVideos,boolean recursive,boolean includeSubtitles,
            Classifier classifier,DirectoryRenamePlan.Limits limits)throws IOException {
        if(fs==null||representedVideos==null||classifier==null||limits==null)throw new IllegalArgumentException("Explicit filesystem, discovery, classifier and bounds required");
        path(folder);path(allowedRoot);
        if(folder.equals(allowedRoot)||!DirectoryRenamePlan.within(allowedRoot,folder))throw new IOException("Select a folder strictly inside the allowed storage root");
        if(!folder.equals(fs.canonical(folder))||!allowedRoot.equals(fs.canonical(allowedRoot)))throw new IOException("Filesystem aliases are outside this deletion domain");
        if(representedVideos.size()>limits.entries)throw new IOException("Discovery inventory exceeds bounds");
        Set<String> represented=new TreeSet<>();for(String video:representedVideos){path(video);represented.add(video);}
        Survey survey=new Survey(fs,limits);survey.walk(folder,0,recursive);
        List<Entry> entries=new ArrayList<>();Set<String> selected=new TreeSet<>(),identities=new HashSet<>();
        for(Map.Entry<String,DirectoryRenamePlan.Node> item:survey.observed.entrySet()) {
            String file=item.getKey();DirectoryRenamePlan.Node node=item.getValue();
            if(node.kind==DirectoryRenamePlan.Kind.FILE&&represented.contains(file)&&classifier.isVideo(name(file))) {
                validateTarget(file,node,survey.observed);
                if(!identities.add(node.device+":"+node.inode))throw new IOException("Two selected paths identify one object");
                selected.add(file);entries.add(new Entry(file,Role.VIDEO,node,Collections.<String>emptyList()));
            }
        }
        // Stale in-scope discovery must not silently shrink the confirmed operation.
        for(String file:represented)if(inScope(folder,file,recursive)) {
            DirectoryRenamePlan.Node node=survey.observed.get(file);
            if(node==null||node.kind!=DirectoryRenamePlan.Kind.FILE||!classifier.isVideo(name(file)))throw new IOException("Represented video is absent or changed type");
        }
        if(selected.isEmpty())throw new IOException("No represented videos in this folder scope");
        Map<String,List<String>> shared=new TreeMap<>();Set<String> included=new TreeSet<>(selected);
        if(includeSubtitles)for(Map.Entry<String,DirectoryRenamePlan.Node> item:survey.observed.entrySet()) {
            String subtitle=item.getKey();DirectoryRenamePlan.Node node=item.getValue();
            if(node.kind!=DirectoryRenamePlan.Kind.FILE||!classifier.isSubtitle(name(subtitle)))continue;
            List<String> selectedOwners=new ArrayList<>(),others=new ArrayList<>();
            for(String child:survey.listings.get(parent(subtitle))) {
                String candidate=parent(subtitle)+"/"+child;DirectoryRenamePlan.Node video=survey.observed.get(candidate);
                if(video==null||video.kind!=DirectoryRenamePlan.Kind.FILE||!classifier.isVideo(child)||!classifier.matches(child,name(subtitle)))continue;
                if(selected.contains(candidate))selectedOwners.add(candidate);else others.add(candidate);
            }
            if(selectedOwners.isEmpty())continue;
            if(!others.isEmpty()){shared.put(subtitle,Collections.unmodifiableList(others));continue;}
            validateTarget(subtitle,node,survey.observed);
            if(!identities.add(node.device+":"+node.inode))throw new IOException("Associated file aliases another target");
            included.add(subtitle);entries.add(new Entry(subtitle,Role.SUBTITLE,node,selectedOwners));
        }
        Collections.sort(entries,(a,b)->a.role==b.role?a.path.compareTo(b.path):a.role.compareTo(b.role));List<String> retained=new ArrayList<>();
        for(Map.Entry<String,DirectoryRenamePlan.Node> item:survey.observed.entrySet())if(item.getValue().kind==DirectoryRenamePlan.Kind.FILE&&!included.contains(item.getKey()))retained.add(item.getKey());
        return new FolderDeletePlan(folder,allowedRoot,recursive,includeSubtitles,represented,limits,classifier,survey.observed,survey.listings,entries,shared,retained);
    }
    Map<String,DirectoryRenamePlan.Node> observations(){return observed;}
    DirectoryRenamePlan.Node observation(String path)throws IOException {DirectoryRenamePlan.Node value=observed.get(path);if(value==null)throw new IOException("Path outside confirmed survey");return value;}
    public void revalidate(DirectoryRenamePlan.FileSystem fs)throws IOException {revalidate(fs,represented);}
    /** Re-observe before confirmation/execution. This is not a writer fence, native unlink primitive or durable deletion journal. */
    public void revalidate(DirectoryRenamePlan.FileSystem fs,Set<String> currentRepresentedVideos)throws IOException {
        FolderDeletePlan current=prepare(fs,folder,allowedRoot,currentRepresentedVideos,recursive,includeSubtitles,classifier,limits);
        if(!fingerprint.equals(current.fingerprint))throw new IOException("Folder deletion proposal changed; confirm a new scope");
    }
    private static void validateTarget(String path,DirectoryRenamePlan.Node node,Map<String,DirectoryRenamePlan.Node> observed)throws IOException {
        DirectoryRenamePlan.Node parent=observed.get(parent(path));
        if(node.links!=1||!node.readable||parent==null||!parent.writable||!parent.searchable)throw new IOException("Unlinked readable file and writable traversable parent required");
    }
    private static final class Survey {
        final DirectoryRenamePlan.FileSystem fs;final DirectoryRenamePlan.Limits limits;
        final Map<String,DirectoryRenamePlan.Node> observed=new TreeMap<>();final Map<String,List<String>> listings=new TreeMap<>();
        Survey(DirectoryRenamePlan.FileSystem fs,DirectoryRenamePlan.Limits limits){this.fs=fs;this.limits=limits;}
        DirectoryRenamePlan.Node observe(String path)throws IOException {
            if(observed.containsKey(path))return observed.get(path);
            if(observed.size()>=limits.entries)throw new IOException("Folder survey exceeds entry bounds");
            DirectoryRenamePlan.Node node=fs.lstat(path);
            if(node==null||node.kind==DirectoryRenamePlan.Kind.LINK||node.kind==DirectoryRenamePlan.Kind.OTHER||!path.equals(fs.canonical(path)))throw new IOException("Uninspectable or linked folder entry");
            observed.put(path,node);return node;
        }
        void walk(String folder,int depth,boolean recursive)throws IOException {
            if(depth>limits.depth)throw new IOException("Folder survey exceeds depth bounds");
            DirectoryRenamePlan.Node node=observe(folder);
            if(node.kind!=DirectoryRenamePlan.Kind.DIRECTORY||!node.readable||!node.searchable)throw new IOException("Readable traversable folder required");
            List<String> raw=fs.children(folder);if(raw==null||raw.size()>limits.entries)throw new IOException("Unavailable or excessive folder listing");
            List<String> children=new ArrayList<>(raw);Set<String> unique=new HashSet<>();
            for(String child:children){leaf(child);if(!unique.add(child))throw new IOException("Duplicate folder child");}
            Collections.sort(children);
            listings.put(folder,Collections.unmodifiableList(children));
            for(String child:children) {
                String path=folder+"/"+child;DirectoryRenamePlan.Node value=observe(path);
                if(recursive&&value.kind==DirectoryRenamePlan.Kind.DIRECTORY)walk(path,depth+1,true);
            }
            // Detect ordinary concurrent discovery changes without claiming a filesystem transaction.
            List<String> after=fs.children(folder);if(after==null)throw new IOException("Folder listing became unavailable");after=new ArrayList<>(after);Collections.sort(after);
            if(!children.equals(after)||!same(node,fs.lstat(folder)))throw new IOException("Folder changed during survey");
        }
    }
    private static boolean same(DirectoryRenamePlan.Node a,DirectoryRenamePlan.Node b) {
        return a.sameObject(b)&&a.size==b.size&&a.modifiedSeconds==b.modifiedSeconds&&a.links==b.links&&a.mode==b.mode&&a.readable==b.readable&&a.writable==b.writable&&a.searchable==b.searchable;
    }
    private static boolean inScope(String folder,String file,boolean recursive){return recursive?DirectoryRenamePlan.within(folder,file):folder.equals(parent(file));}
    private static String parent(String file){return new File(file).getParent();}
    private static String name(String file){return new File(file).getName();}
    private static void leaf(String name)throws IOException {
        if(name==null||name.isEmpty()||name.equals(".")||name.equals("..")||name.indexOf('/')>=0||name.indexOf('\\')>=0||name.indexOf('\0')>=0)throw new IOException("Invalid folder entry name");
        for(int i=0;i<name.length();i++)if(Character.isSurrogate(name.charAt(i))){if(!Character.isHighSurrogate(name.charAt(i))||i+1>=name.length()||!Character.isLowSurrogate(name.charAt(++i)))throw new IOException("Invalid UTF-16 path");}
    }
    private static void path(String value)throws IOException {
        if(value==null||!value.startsWith("/")||value.equals("/")||value.endsWith("/"))throw new IOException("Canonical absolute non-root path required");
        for(String part:value.substring(1).split("/",-1))leaf(part);
    }
    private String digest()throws IOException {
        try {
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();DataOutputStream out=new DataOutputStream(bytes);
            string(out,"folder-delete-plan-v1");string(out,folder);string(out,allowedRoot);out.writeBoolean(recursive);out.writeBoolean(includeSubtitles);
            out.writeInt(represented.size());for(String file:represented)string(out,file);
            out.writeInt(observed.size());for(Map.Entry<String,DirectoryRenamePlan.Node> item:observed.entrySet()) {
                string(out,item.getKey());DirectoryRenamePlan.Node n=item.getValue();out.writeInt(n.kind.ordinal());out.writeLong(n.device);out.writeLong(n.inode);out.writeLong(n.size);out.writeLong(n.modifiedSeconds);out.writeLong(n.links);out.writeInt(n.mode);out.writeBoolean(n.readable);out.writeBoolean(n.writable);out.writeBoolean(n.searchable);
            }
            out.writeInt(listings.size());for(Map.Entry<String,List<String>> item:listings.entrySet()){string(out,item.getKey());out.writeInt(item.getValue().size());for(String child:item.getValue())string(out,child);}
            out.writeInt(entries.size());for(Entry entry:entries){string(out,entry.path);out.writeInt(entry.role.ordinal());out.writeInt(entry.owners.size());for(String owner:entry.owners)string(out,owner);}
            out.writeInt(sharedSubtitles.size());for(Map.Entry<String,List<String>> item:sharedSubtitles.entrySet()){string(out,item.getKey());out.writeInt(item.getValue().size());for(String owner:item.getValue())string(out,owner);}
            out.flush();byte[] digest=MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray());StringBuilder hex=new StringBuilder();for(byte b:digest)hex.append(String.format(Locale.US,"%02x",b&255));return hex.toString();
        }catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    private static void string(DataOutputStream out,String text)throws IOException {byte[] bytes=text.getBytes(StandardCharsets.UTF_8);out.writeInt(bytes.length);out.write(bytes);}
}
