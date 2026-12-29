// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors
package io.github.kvelzer.mpvtv.core;

import java.io.IOException;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Real owned host files plus injected observation faults; no Android or native mutation. */
public final class DirectoryRenamePlanTest {
    private static int checks;
    private static final List<String> passed=new ArrayList<>();
    private static void check(boolean condition,String name) {
        checks++; if (!condition) throw new AssertionError(name); passed.add(name);
    }
    private interface Operation { void run() throws Exception; }
    private static void refused(Operation op,String name) throws Exception {
        try { op.run(); } catch(IOException | IllegalArgumentException expected) { check(true,name); return; }
        throw new AssertionError("Accepted: "+name);
    }
    private static class HostFs implements DirectoryRenamePlan.FileSystem {
        @Override public DirectoryRenamePlan.Node lstat(String path) throws IOException {
            Map<String,Object> s=Files.readAttributes(Paths.get(path),"unix:*",LinkOption.NOFOLLOW_LINKS);
            int mode=((Number)s.get("mode")).intValue(), type=mode&0170000;
            return new DirectoryRenamePlan.Node(type==0040000?DirectoryRenamePlan.Kind.DIRECTORY
                :type==0100000?DirectoryRenamePlan.Kind.FILE:type==0120000?DirectoryRenamePlan.Kind.LINK:DirectoryRenamePlan.Kind.OTHER,
                ((Number)s.get("dev")).longValue(),((Number)s.get("ino")).longValue(),((Number)s.get("size")).longValue(),
                ((java.nio.file.attribute.FileTime)s.get("lastModifiedTime")).toMillis()/1000,
                ((Number)s.get("nlink")).longValue(),mode,Files.isReadable(Paths.get(path)),Files.isWritable(Paths.get(path)),Files.isExecutable(Paths.get(path)));
        }
        @Override public String canonical(String path) throws IOException { return Paths.get(path).toRealPath().toString(); }
        @Override public void checkCaseTargetAbsent(String path) throws IOException {
            if (!Files.notExists(Paths.get(path),LinkOption.NOFOLLOW_LINKS)) throw new IOException("Occupied or unknown");
        }
        @Override public List<String> children(String path) throws IOException {
            List<String> names=new ArrayList<>(); try(DirectoryStream<Path> stream=Files.newDirectoryStream(Paths.get(path))) {
                for (Path p : stream) names.add(p.getFileName().toString());
            } return names;
        }
    }
    private static DirectoryRenamePlan.Node altered(DirectoryRenamePlan.Node n,DirectoryRenamePlan.Kind kind,long dev,long ino,boolean read,boolean write,boolean search) {
        return new DirectoryRenamePlan.Node(kind,dev,ino,n.size,n.modifiedSeconds,n.links,n.mode,read,write,search);
    }
    private static void write(Path path,String data) throws IOException { Files.write(path,data.getBytes(StandardCharsets.UTF_8)); }
    private static Map<String,String> snapshot(Path root) throws IOException {
        Map<String,String> result=new TreeMap<>();
        try(java.util.stream.Stream<Path> paths=Files.walk(root)) {
            for (Path p : (Iterable<Path>)paths::iterator) {
                Map<String,Object> s=Files.readAttributes(p,"unix:dev,ino,mode,size,lastModifiedTime",LinkOption.NOFOLLOW_LINKS);
                result.put(root.relativize(p).toString(),s.toString()+(Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)?Base64.getEncoder().encodeToString(Files.readAllBytes(p)):""));
            }
        } return result;
    }
    private static void cleanup(Path root) throws IOException {
        try(java.util.stream.Stream<Path> paths=Files.walk(root)) {
            for (Path p : (Iterable<Path>)paths.sorted(Comparator.reverseOrder())::iterator) Files.delete(p);
        }
    }
    public static void main(String[] args) throws Exception {
        Path owned=Files.createTempDirectory(Paths.get(args[0]),"owned-").toRealPath();
        try {
            Path root=Files.createDirectory(owned.resolve("A %_ 🎬")), sub=Files.createDirectory(root.resolve("Child"));
            Files.createDirectory(sub.resolve("Empty"));
            for (String name : Arrays.asList("movie.mp4","caption.en.srt","bitmap.idx","bitmap.sub","sound.flac",".hidden","notes.txt","plus+hash# 字幕.txt"))
                write(root.resolve(name),name+" payload");
            write(sub.resolve("nested.mp4"),"nested data");
            Path sibling=Files.createDirectory(owned.resolve("A %_ 🎬-other")); write(sibling.resolve("untouched"),"outside");
            HostFs fs=new HostFs(); String src=root.toString(), target="B #+ 字幕", dst=owned.resolve(target).toString();
            List<String> roots=new ArrayList<>(Collections.singletonList(owned.toString()));
            Map<String,String> before=snapshot(owned);
            DirectoryRenamePlan p=DirectoryRenamePlan.prepare(fs,src,target,roots,DirectoryRenamePlan.Limits.DEFAULT);
            check(p.source.equals(src)&&p.destination.equals(dst)&&p.parent.equals(owned.toString()),"Canonical sibling rename intent");
            check(p.files==9&&p.directories==3&&p.entries.size()==12,"Manifest includes all files and empty directories");
            long actualBytes=0; for (DirectoryRenamePlan.Entry e : p.entries) if(e.node.kind==DirectoryRenamePlan.Kind.FILE) actualBytes+=Files.size(root.resolve(e.relativePath));
            check(p.fileBytes==actualBytes,"Confirmation size includes documents, hidden files, audio and subtitles");
            check(p.entries.stream().anyMatch(e->e.relativePath.equals("Child/Empty")),"Empty nested directory is explicit");
            check(p.entries.stream().anyMatch(e->e.relativePath.equals(".hidden")),"Hidden file is explicit");
            p.revalidate(fs); check(snapshot(owned).equals(before),"Prepare and revalidation leave exact bytes, object identity, modes and mtimes unchanged");
            check(!Files.exists(Paths.get(dst)),"Planning does not create a destination");
            check(p.fingerprint.matches("[0-9a-f]{64}")&&p.fingerprint.equals(DirectoryRenamePlan.prepare(fs,src,target,roots,DirectoryRenamePlan.Limits.DEFAULT).fingerprint),"Repeated same observations yield stable digest");
            HostFs reversed=new HostFs(){@Override public List<String> children(String path)throws IOException { List<String> names=super.children(path);Collections.reverse(names);return names;}};
            check(p.fingerprint.equals(DirectoryRenamePlan.prepare(reversed,src,target,roots,DirectoryRenamePlan.Limits.DEFAULT).fingerprint),"Filesystem enumeration order cannot alter plan");
            roots.clear(); check(p.allowedRoots.equals(Collections.singletonList(owned.toString())),"Caller scope list cannot mutate published plan");
            try{p.entries.clear();throw new AssertionError("Mutable entries");}catch(UnsupportedOperationException expected){check(true,"Published manifest immutable");}
            try{p.allowedRoots.clear();throw new AssertionError("Mutable roots");}catch(UnsupportedOperationException expected){check(true,"Published canonical scopes immutable");}
            check(p.mapPath(src).equals(dst)&&p.mapPath(src+"/Child/nested.mp4").equals(dst+"/Child/nested.mp4"),"Root and nested filesystem mappings");
            check(p.mapPath(sibling.toString()).equals(sibling.toString())&&p.mapPath(owned.toString()).equals(owned.toString()),"Component boundaries preserve sibling prefix and ancestor");
            String uriBase=new java.net.URI("file","",owned.toString()+"/",null).toASCIIString();
            String expectedTarget=uriBase+"B%20%23%2B%20%E5%AD%97%E5%B9%95/";
            Map<String,String> encodedNames=new LinkedHashMap<>();encodedNames.put("movie.mp4","movie.mp4");encodedNames.put("plus+hash# 字幕.txt","plus%2Bhash%23%20%E5%AD%97%E5%B9%95.txt");encodedNames.put("literal%20_🎬.srt","literal%2520_%F0%9F%8E%AC.srt");
            for (Map.Entry<String,String> name:encodedNames.entrySet()) {
                String old=new java.net.URI("file","",src+"/"+name.getKey(),null).toASCIIString();
                check(p.mapFileUri(old).equals(expectedTarget+name.getValue()),"Affected file URI uses literal Android path encoding: "+name.getKey());
            }
            check(p.mapFileUri(new java.net.URI("file",null,src+"/movie.mp4",null).toASCIIString()).equals(expectedTarget+"movie.mp4"),"Single-slash file URI normalized only when affected");
            check(DirectoryRenamePlan.fileUri("/").equals("file:///"),"Root file URI has three slashes");
            check(DirectoryRenamePlan.fileUri("/safeAZaz09_-!.~'()*/+;:@&=$,?#[]% 🎬.srt").equals("file:///safeAZaz09_-!.~'()*/%2B%3B%3A%40%26%3D%24%2C%3F%23%5B%5D%25%20%F0%9F%8E%AC.srt"),"Literal Android allowlist/uppercase UTF8 escapes for all reserved characters");
            check(DirectoryRenamePlan.fileUri("/é/字幕/🎬/%20").equals("file:///%C3%A9/%E5%AD%97%E5%B9%95/%F0%9F%8E%AC/%2520"),"Multibyte Unicode and literal percent never use modified UTF8 or double decode");
            String plusInput=new java.net.URI("file","",src+"/plus+hash# 字幕.txt",null).toASCIIString();
            check(p.mapFileUri(plusInput).equals(p.mapFileUri(plusInput.replace("+","%2b"))),"Affected equivalent escaped/literal plus inputs produce the same app spelling");
            for(String invalid:Arrays.asList("relative","/a/../b","/a//b","/a/","/a\\b","/a\0b","/a\uD800"))refused(()->DirectoryRenamePlan.fileUri(invalid),"Strict URI encoder rejects nonnormalized/malformed path");
            for(String value:Arrays.asList("content://provider/opaque/A%2Fmovie","https://example.test/A/movie","external:embedded:0","","file:///outside/a%20b"))
                check(p.mapFileUri(value).equals(value),"Nonaffected identity preserved: "+value);
            for(String value:Arrays.asList("file://localhost/a","file:relative","file:///a?query","file:///a#fragment","file:///a%2Fb","file:///a%5Cb","file:///a%00b","file:///a%FFb","file:///a%","file:///a%ED%A0%80","file:///a/../b","file:///a//b"))
                refused(()->p.mapFileUri(value),"Ambiguous/malformed file identity refused: "+value);
            for(String value:Arrays.asList("relative","/a/../b","/a/./b","/a//b","/a/","/a\\b","/a\0b","/a\uD800"))
                refused(()->p.mapPath(value),"Noncanonical lexical path refused: "+value.replace('\0','?'));
            List<String> scope=Collections.singletonList(owned.toString());
            DirectoryRenamePlan casePlan=DirectoryRenamePlan.prepare(fs,src,"a %_ 🎬",scope,DirectoryRenamePlan.Limits.DEFAULT);
            casePlan.revalidate(fs);
            refused(()->casePlan.revalidate(new HostFs(){
                @Override public void checkCaseTargetAbsent(String path)throws IOException { throw new IOException("Aliased source"); }
            }),"Case-folding storage refuses destination alias");
            for(String name:Arrays.asList("",".","..","other/path","back\\slash","nul\0name","\uD800","A %_ 🎬",String.join("",Collections.nCopies(128,"é"))))
                refused(()->DirectoryRenamePlan.prepare(fs,src,name,scope,DirectoryRenamePlan.Limits.DEFAULT),"Invalid or identical destination refused");
            refused(()->DirectoryRenamePlan.prepare(fs,src,target,Collections.emptyList(),DirectoryRenamePlan.Limits.DEFAULT),"Explicit storage scope required");
            refused(()->DirectoryRenamePlan.prepare(fs,owned.toString(),target,scope,DirectoryRenamePlan.Limits.DEFAULT),"Storage scope root cannot be renamed");
            refused(()->DirectoryRenamePlan.prepare(fs,"/",target,scope,DirectoryRenamePlan.Limits.DEFAULT),"Filesystem root cannot be renamed");
            refused(()->DirectoryRenamePlan.prepare(fs,src,target,Collections.singletonList(sub.toString()),DirectoryRenamePlan.Limits.DEFAULT),"Outside allowed scope refused");
            refused(()->DirectoryRenamePlan.prepare(fs,src,target,scope,new DirectoryRenamePlan.Limits(11,64)),"Manifest count budget refuses complete operation rather than truncating");
            refused(()->DirectoryRenamePlan.prepare(fs,src,target,scope,new DirectoryRenamePlan.Limits(10000,1)),"Manifest depth budget refuses rather than truncating");
            for(int kind=0;kind<3;kind++) {
                Path collision=owned.resolve(kind==2?target.toLowerCase(Locale.ROOT):target);
                if(kind==0)write(collision,"existing");else Files.createDirectory(collision);
                refused(()->p.revalidate(fs),"Existing file/empty/case-equivalent destination refuses stale plan"); Files.delete(collision);
            }
            Path link=owned.resolve("RootLink"); Files.createSymbolicLink(link,root);
            refused(()->DirectoryRenamePlan.prepare(fs,link.toString(),target,scope,DirectoryRenamePlan.Limits.DEFAULT),"Leaf symlink source refused"); Files.delete(link);
            Path alias=owned.resolve("AliasParent"); Files.createSymbolicLink(alias,owned);
            DirectoryRenamePlan aliasPlan=DirectoryRenamePlan.prepare(fs,alias.resolve(root.getFileName()).toString(),target,scope,DirectoryRenamePlan.Limits.DEFAULT);
            check(aliasPlan.source.equals(src),"Ordinary ancestor alias canonicalizes to the same verified root"); Files.delete(alias);
            refused(()->aliasPlan.revalidate(fs),"Removed ancestor alias invalidates confirmation");
            Path nestedLink=root.resolve("linked");Files.createSymbolicLink(nestedLink,sibling);
            refused(()->p.revalidate(fs),"Nested symlink refuses whole plan without following outside contents");Files.delete(nestedLink);
            Path hardlink=root.resolve("hardlinked");Files.createLink(hardlink,root.resolve("movie.mp4"));
            refused(()->p.revalidate(fs),"Multiply-linked file refused rather than inventing alias ownership");Files.delete(hardlink);
            Path changed=root.resolve("notes.txt");write(changed,"changed length");refused(()->p.revalidate(fs),"Changed descendant invalidates confirmation");
            DirectoryRenamePlan fresh=DirectoryRenamePlan.prepare(fs,src,target,scope,DirectoryRenamePlan.Limits.DEFAULT);
            Files.createDirectory(root.resolve("AddedEmpty"));refused(()->fresh.revalidate(fs),"Added empty directory invalidates confirmation");Files.delete(root.resolve("AddedEmpty"));
            for(String fault:Arrays.asList("parent-id","source-id","mounted","special","unreadable","unsearchable","readonly-parent")) {
                HostFs faulty=new HostFs(){@Override public DirectoryRenamePlan.Node lstat(String path)throws IOException {
                    DirectoryRenamePlan.Node n=super.lstat(path);boolean isParent=path.equals(owned.toString()),isRoot=path.equals(src),isFile=path.equals(root.resolve("movie.mp4").toString());
                    return altered(n,fault.equals("special")&&isFile?DirectoryRenamePlan.Kind.OTHER:n.kind,
                        fault.equals("mounted")&&isFile?n.device+1:n.device,
                        (fault.equals("parent-id")&&isParent || fault.equals("source-id")&&isRoot)?n.inode+1:n.inode,
                        !(fault.equals("unreadable")&&isFile)&&n.readable,!(fault.equals("readonly-parent")&&isParent)&&n.writable,
                        !(fault.equals("unsearchable")&&isRoot)&&n.searchable);
                }};
                refused(()->fresh.revalidate(faulty),"Injected filesystem fault refuses: "+fault);
            }
            HostFs denied=new HostFs(){@Override public List<String> children(String path)throws IOException {if(path.equals(src))throw new IOException("Denied");return super.children(path);}};
            refused(()->DirectoryRenamePlan.prepare(denied,src,target,scope,DirectoryRenamePlan.Limits.DEFAULT),"Directory listing errors propagate without partial plan");
            HostFs duplicate=new HostFs(){@Override public List<String> children(String path)throws IOException{List<String> names=super.children(path);if(path.equals(src))names.add(names.get(0));return names;}};
            refused(()->DirectoryRenamePlan.prepare(duplicate,src,target,scope,DirectoryRenamePlan.Limits.DEFAULT),"Duplicate listing observations refused");
            HostFs listingRace=new HostFs(){int rootLists;@Override public List<String> children(String path)throws IOException{List<String> names=super.children(path);if(path.equals(src)&&++rootLists>1)names.add("appeared-after-traversal");return names;}};
            refused(()->DirectoryRenamePlan.prepare(listingRace,src,target,scope,DirectoryRenamePlan.Limits.DEFAULT),"Second listing detects same-timestamp directory insertion");
            Path empty=Files.createDirectory(owned.resolve("EmptySource"));
            DirectoryRenamePlan e=DirectoryRenamePlan.prepare(fs,empty.toString(),"EmptyDest",scope,new DirectoryRenamePlan.Limits(1,0));
            check(e.files==0&&e.directories==1&&e.entries.size()==1&&e.fileBytes==0,"Empty physical directory has a meaningful complete plan");
            check(!Files.exists(Paths.get(dst))&&Files.readAllBytes(sibling.resolve("untouched")).length==7,"All negative preparations leave physical source/destination and outside bytes intact");
        } finally {cleanup(owned);}
        check(!Files.exists(owned),"Only authored host fixture removed on exit");
        for(String name:passed)System.out.println("PASS "+name);
        System.out.println("Directory rename planning: "+checks+" checks passed");
    }
}
