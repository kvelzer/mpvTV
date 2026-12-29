// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Read-only, bounded physical-directory preparation. No storage or metadata writes. */
public final class DirectoryRenamePlan {
    public enum Kind { DIRECTORY, FILE, LINK, OTHER }

    /** lstat object identity and observable attributes, never a followed leaf. */
    public static final class Node {
        public final Kind kind;
        public final long device, inode, size, modifiedSeconds, links;
        public final int mode;
        public final boolean readable, writable, searchable;
        public Node(Kind kind, long device, long inode, long size, long modifiedSeconds,
                    long links, int mode, boolean readable, boolean writable, boolean searchable) {
            if (kind == null || size < 0 || links < 1) throw new IllegalArgumentException("Invalid filesystem observation");
            this.kind=kind; this.device=device; this.inode=inode; this.size=size;
            this.modifiedSeconds=modifiedSeconds; this.links=links; this.mode=mode;
            this.readable=readable; this.writable=writable; this.searchable=searchable;
        }
        public boolean sameObject(Node other) {
            return other != null && kind == other.kind && device == other.device && inode == other.inode;
        }
        private boolean sameObservation(Node other) {
            return sameObject(other) && size == other.size && modifiedSeconds == other.modifiedSeconds
                && links == other.links && mode == other.mode && readable == other.readable
                && writable == other.writable && searchable == other.searchable;
        }
    }

    /** Implementations must report lookup/list errors, not silently return an empty directory. */
    public interface FileSystem {
        Node lstat(String absolutePath) throws IOException;
        String canonical(String absolutePath) throws IOException;
        List<String> children(String absoluteDirectory) throws IOException;
        default void checkCaseTargetAbsent(String path) throws IOException {
            throw new IOException("Storage cannot verify a case-only rename");
        }
    }
    public static final class Limits {
        public static final Limits DEFAULT = new Limits(10000, 64);
        public final int entries, depth;
        public Limits(int entries, int depth) {
            if (entries < 1 || entries > 10000 || depth < 0 || depth > 64)
                throw new IllegalArgumentException("Unsupported manifest limits");
            this.entries=entries; this.depth=depth;
        }
    }
    public static final class Entry {
        /** Empty for the selected root; includes empty directories and unrecognized files. */
        public final String relativePath;
        public final Node node;
        private Entry(String relativePath, Node node) { this.relativePath=relativePath; this.node=node; }
    }

    public final String requestedSource, source, destination, parent, sourceName, targetName;
    public final Node parentIdentity;
    public final List<Entry> entries;
    public final List<String> allowedRoots;
    public final long fileBytes;
    public final int files, directories;
    /** A manifest/intent digest, not file-content hashing or a writer lock. */
    public final String fingerprint;
    private final Limits limits;

    private DirectoryRenamePlan(String requestedSource, String source, String targetName, Node parentIdentity,
                                List<String> allowedRoots, Limits limits, List<Entry> entries) throws IOException {
        this.requestedSource=requestedSource; this.source=source; this.targetName=targetName;
        this.parent=new File(source).getParent(); this.sourceName=new File(source).getName();
        this.destination=child(parent,targetName); this.parentIdentity=parentIdentity;
        this.allowedRoots=Collections.unmodifiableList(new ArrayList<>(allowedRoots)); this.limits=limits;
        this.entries=Collections.unmodifiableList(new ArrayList<>(entries));
        long bytes=0; int fileCount=0, directoryCount=0;
        for (Entry entry : entries) {
            if (entry.node.kind == Kind.FILE) {
                if (entry.node.size > Long.MAX_VALUE-bytes) throw new IOException("Directory size overflow");
                bytes+=entry.node.size; fileCount++;
            } else directoryCount++;
        }
        fileBytes=bytes; files=fileCount; directories=directoryCount;
        fingerprint=digest();
    }

    /** Explicit allowed storage roots prevent renaming a volume/root or an out-of-scope tree. */
    public static DirectoryRenamePlan prepare(FileSystem fs, String requestedSource, String targetName,
                                              List<String> allowedRoots, Limits limits) throws IOException {
        if (fs == null || limits == null || allowedRoots == null || allowedRoots.isEmpty())
            throw new IllegalArgumentException("Filesystem, bounds and allowed storage roots required");
        path(requestedSource); leaf(targetName);
        if (requestedSource.equals("/")) throw new IOException("Cannot rename a storage root");
        Node requested=fs.lstat(requestedSource);
        if (requested.kind != Kind.DIRECTORY) throw new IOException("Source must be an unlinked directory");
        String source=fs.canonical(requestedSource); path(source);
        if (source.equals("/")) throw new IOException("Cannot rename a storage root");
        List<String> roots=new ArrayList<>(); boolean contained=false;
        for (String root : allowedRoots) {
            path(root); String canonical=fs.canonical(root); path(canonical);
            if (source.equals(canonical)) throw new IOException("Cannot rename an allowed storage root");
            if (within(canonical,source)) contained=true;
            if (!roots.contains(canonical)) roots.add(canonical);
        }
        if (!contained) throw new IOException("Directory outside allowed storage roots");
        Collections.sort(roots);
        Node sourceNode=fs.lstat(source);
        if (!requested.sameObject(sourceNode)) throw new IOException("Source alias changed during preparation");
        String parent=new File(source).getParent(), sourceName=new File(source).getName();
        if (!parent.equals(fs.canonical(new File(requestedSource).getParent())))
            throw new IOException("Source parent alias changed during preparation");
        if (sourceName.equals(targetName)) throw new IOException("Different name required");
        path(child(parent,targetName));
        if (sourceName.equalsIgnoreCase(targetName)) fs.checkCaseTargetAbsent(child(parent,targetName));
        Node parentNode=fs.lstat(parent);
        if (parentNode.kind != Kind.DIRECTORY || !parentNode.readable || !parentNode.writable || !parentNode.searchable)
            throw new IOException("Parent directory must be readable, writable and traversable");
        if (sourceNode.device != parentNode.device) throw new IOException("Mount-root rename unsupported");
        List<String> siblings=children(fs,parent);
        for (String sibling : siblings) if (!sibling.equals(sourceName) && sibling.equalsIgnoreCase(targetName))
            throw new IOException("Destination or case-equivalent name already exists");
        List<Entry> entries=new ArrayList<>();
        Map<String,List<String>> listings=new LinkedHashMap<>();
        walk(fs,source,"",0,limits,parentNode.device,entries,new HashSet<String>(),listings);
        if (!sourceNode.sameObservation(entries.get(0).node)) throw new IOException("Source changed during preparation");
        // A second observation catches changes during traversal, without claiming an atomic snapshot.
        for (Entry entry : entries) if (!entry.node.sameObservation(fs.lstat(resolve(source,entry.relativePath))))
            throw new IOException("Directory tree changed during preparation");
        for (Map.Entry<String,List<String>> listing : listings.entrySet())
            if (!listing.getValue().equals(children(fs,listing.getKey()))) throw new IOException("Directory listing changed during preparation");
        if (!parentNode.sameObject(fs.lstat(parent))) throw new IOException("Parent changed during preparation");
        return new DirectoryRenamePlan(requestedSource,source,targetName,parentNode,roots,limits,entries);
    }

    /** Rebuild and compare immediately before preparing the durable journal. Still no mutation. */
    public void revalidate(FileSystem fs) throws IOException {
        DirectoryRenamePlan current=prepare(fs,requestedSource,targetName,allowedRoots,limits);
        if (!fingerprint.equals(current.fingerprint)) throw new IOException("Confirmed directory plan is stale");
    }

    /** Canonical filesystem paths only. Opaque document IDs must never be passed here. */
    public String mapPath(String absolutePath) {
        path(absolutePath);
        if (!within(source,absolutePath)) return absolutePath;
        return destination+absolutePath.substring(source.length());
    }

    /** Preserve non-file identities. Reject ambiguous file URI authorities, queries and encodings. */
    public String mapFileUri(String value) {
        if (value == null) throw new IllegalArgumentException("URI required");
        if (!value.regionMatches(true,0,"file:",0,5)) return value;
        try {
            URI uri=new URI(value);
            if (uri.isOpaque() || uri.getRawAuthority() != null && !uri.getRawAuthority().isEmpty()
                    || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawPath() == null)
                throw new IllegalArgumentException("Unambiguous local file URI required");
            String raw=uri.getRawPath();
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            for (int i=0; i<raw.length();) {
                if (raw.charAt(i)=='%') {
                    int decoded=Integer.parseInt(raw.substring(i+1,i+3),16);
                    if (decoded=='/' || decoded=='\\' || decoded==0) throw new IllegalArgumentException("Encoded path separator/NUL");
                    bytes.write(decoded); i+=3;
                } else {
                    int end=raw.indexOf('%',i); if (end<0) end=raw.length();
                    byte[] literal=utf8(raw.substring(i,end)); bytes.write(literal,0,literal.length); i=end;
                }
            }
            String decoded=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
            String mapped=mapPath(decoded);
            return mapped.equals(decoded) ? value : fileUri(mapped);
        } catch (URISyntaxException | CharacterCodingException invalid) {
            throw new IllegalArgumentException("Malformed local file URI",invalid);
        }
    }

    /** Pure strict UTF-8 equivalent of Android Uri.fromFile for a normalized absolute path. */
    public static String fileUri(String absolutePath) {
        path(absolutePath);
        StringBuilder result=new StringBuilder("file://");
        final String hex="0123456789ABCDEF";
        for(byte encoded:utf8(absolutePath)) {
            int value=encoded&255;
            if(value>='A'&&value<='Z'||value>='a'&&value<='z'||value>='0'&&value<='9'
                    ||"_-!.~'()*/".indexOf(value)>=0)result.append((char)value);
            else result.append('%').append(hex.charAt(value>>>4)).append(hex.charAt(value&15));
        }
        return result.toString();
    }

    private static void walk(FileSystem fs,String source,String relative,int depth,Limits limits,long device,
                             List<Entry> entries,Set<String> objects,Map<String,List<String>> listings) throws IOException {
        if (depth>limits.depth || entries.size()>=limits.entries) throw new IOException("Directory manifest exceeds bounds");
        String absolute=resolve(source,relative); path(absolute); Node node=fs.lstat(absolute);
        if (node.kind!=Kind.DIRECTORY && node.kind!=Kind.FILE) throw new IOException("Linked or special descendant unsupported");
        if (!node.readable || node.kind==Kind.DIRECTORY && !node.searchable) throw new IOException("Uninspectable descendant");
        if (node.device!=device || node.kind==Kind.FILE && node.links!=1)
            throw new IOException("Mounted or multiply-linked descendant unsupported");
        if (!objects.add(node.device+":"+node.inode)) throw new IOException("Repeated filesystem object");
        entries.add(new Entry(relative,node));
        if (node.kind==Kind.DIRECTORY) {
            List<String> names=children(fs,absolute); listings.put(absolute,names);
            for (String name : names)
                walk(fs,source,relative.isEmpty()?name:relative+"/"+name,depth+1,limits,device,entries,objects,listings);
        }
    }
    private static List<String> children(FileSystem fs,String directory) throws IOException {
        List<String> observed=fs.children(directory);
        if (observed==null) throw new IOException("Unable to list directory");
        List<String> sorted=new ArrayList<>(observed); Set<String> seen=new HashSet<>();
        for (String name : sorted) { leaf(name); if (!seen.add(name)) throw new IOException("Duplicate directory entry"); }
        Collections.sort(sorted); return sorted;
    }
    private static String child(String parent,String leaf) { return parent.equals("/")?"/"+leaf:parent+"/"+leaf; }
    private static String resolve(String root,String relative) { return relative.isEmpty()?root:root+"/"+relative; }
    static boolean within(String root,String value) { return value.equals(root) || value.startsWith(root.equals("/")?"/":root+"/"); }
    private static void path(String value) {
        if (value==null || !value.startsWith("/") || value.indexOf('\\')>=0 || value.contains("//")
                || value.length()>1 && value.endsWith("/") || utf8(value).length>4095)
            throw new IllegalArgumentException("Normalized absolute filesystem path required");
        if (!value.equals("/")) for (String part : value.substring(1).split("/",-1)) leaf(part);
    }
    private static void leaf(String value) {
        if (value==null || value.isEmpty() || value.equals(".") || value.equals("..") || value.indexOf('/')>=0
                || value.indexOf('\\')>=0 || utf8(value).length>255) throw new IllegalArgumentException("Plain bounded filename required");
    }
    private static byte[] utf8(String value) {
        if (value.indexOf('\0')>=0) throw new IllegalArgumentException("NUL in filesystem path");
        try {
            ByteBuffer buffer=StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value));
            byte[] bytes=new byte[buffer.remaining()]; buffer.get(bytes); return bytes;
        } catch (CharacterCodingException invalid) { throw new IllegalArgumentException("Invalid Unicode filename",invalid); }
    }
    private String digest() throws IOException {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream(); DataOutputStream data=new DataOutputStream(bytes);
        write(data,"mpvtv-directory-plan-v1"); write(data,requestedSource); write(data,source); write(data,destination);
        data.writeLong(parentIdentity.device); data.writeLong(parentIdentity.inode);
        data.writeInt(limits.entries); data.writeInt(limits.depth); data.writeInt(allowedRoots.size());
        for (String root : allowedRoots) write(data,root);
        data.writeInt(entries.size());
        for (Entry entry : entries) {
            Node node=entry.node; write(data,entry.relativePath); data.writeInt(node.kind.ordinal());
            data.writeLong(node.device); data.writeLong(node.inode); data.writeLong(node.size);
            data.writeLong(node.modifiedSeconds); data.writeLong(node.links); data.writeInt(node.mode);
            data.writeBoolean(node.readable); data.writeBoolean(node.writable); data.writeBoolean(node.searchable);
        }
        try {
            byte[] hash=MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()); StringBuilder text=new StringBuilder();
            for (byte part : hash) text.append(String.format(java.util.Locale.ROOT,"%02x",part&255)); return text.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private static void write(DataOutputStream data,String value) throws IOException {
        byte[] bytes=utf8(value); data.writeInt(bytes.length); data.write(bytes);
    }
}
