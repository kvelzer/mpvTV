// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.io.IOException;
import java.util.*;

/** Read-only observed-catalog checks. Not a rename authorization, journal phase, or index repair. */
public final class DirectoryRenameCatalog {
    public static final int MAX_ROWS=10000;
    public static final class Row {
        public final long id,size;
        public final String path;
        public final int mediaType;
        public final boolean pending,trashed;
        /** Directory rows may have unknown size/media type (-1); regular files require both. */
        public Row(long id,String path,long size,int mediaType,boolean pending,boolean trashed) {
            this.id=id;this.path=path;this.size=size;this.mediaType=mediaType;
            this.pending=pending;this.trashed=trashed;
        }
    }
    public interface Reader {
        /** One fixed catalog/volume per reader; include exact root and descendants, pending and trashed. */
        List<Row> tree(String canonicalRoot)throws IOException;
        /** Exactly one observed row, or throw. Do not infer ancestry from opaque IDs. */
        Row lookup(String uri)throws IOException;
        /** Open read-only and fstat the working provider descriptor, not merely its reported _data. */
        DirectoryRenamePlan.Node open(String uri)throws IOException;
        /** Canonical, no-follow observation for directory catalog rows. */
        DirectoryRenamePlan.Node observePath(String canonicalPath)throws IOException;
        String fileUri(long id);
    }
    public final Map<String,String> indexedLocations;
    public final int rowCount;
    public final String source,destination,planFingerprint;
    private final Map<String,DirectoryRenamePlan.Node> manifest;
    private final Map<String,Row> rows,identities;
    private DirectoryRenameCatalog(String source,String destination,String planFingerprint,Map<String,DirectoryRenamePlan.Node> manifest,
            Map<String,Row> rows,Map<String,Row> identities,Map<String,String> locations) {
        this.source=source;this.destination=destination;this.planFingerprint=planFingerprint;this.manifest=Collections.unmodifiableMap(new LinkedHashMap<>(manifest));
        this.rows=Collections.unmodifiableMap(new LinkedHashMap<>(rows));
        this.identities=Collections.unmodifiableMap(new LinkedHashMap<>(identities));
        indexedLocations=Collections.unmodifiableMap(new LinkedHashMap<>(locations));rowCount=rows.size();
    }
    /** Reject observed stale destinations and bind affected saved identities to actual manifest objects. */
    public static DirectoryRenameCatalog capture(DirectoryRenamePlan plan,Reader reader,Collection<String> uris)throws IOException {
        if(plan==null||reader==null||uris==null)throw new IllegalArgumentException("Plan, catalog and saved identities required");
        if(uris.size()>MAX_ROWS)throw new IOException("Indexed identity budget exceeded");
        Map<String,DirectoryRenamePlan.Node> manifest=new LinkedHashMap<>();
        for(DirectoryRenamePlan.Entry entry:plan.entries)manifest.put(entry.relativePath,entry.node);
        return observe(plan.source,plan.destination,plan.fingerprint,manifest,reader,uris);
    }
    private static DirectoryRenameCatalog observe(String source,String destination,String fingerprint,
            Map<String,DirectoryRenamePlan.Node> manifest,Reader reader,Collection<String> uris)throws IOException {
        requireEmpty(reader,destination);
        Map<String,Row> rows=survey(source,reader.tree(source),manifest,reader),identities=new LinkedHashMap<>();
        for(String uri:uris) {
            if(uri==null||identities.containsKey(uri))throw new IOException("Null or duplicate indexed identity");
            identities.put(uri,reader.lookup(uri));
        }
        DirectoryRenameCatalog result=restore(source,destination,fingerprint,manifest,new ArrayList<>(rows.values()),identities);
        for(Map.Entry<String,Row> entry:identities.entrySet())if(within(source,entry.getValue().path))
            verifyOpen(reader,entry.getKey(),manifest.get(relative(source,entry.getValue().path)));
        return result;
    }
    /** Package-only decoded observations: no filesystem access and no authorization to mutate. */
    static DirectoryRenameCatalog restore(String source,String destination,String fingerprint,
            Map<String,DirectoryRenamePlan.Node> manifest,List<Row> values,Map<String,Row> identities)throws IOException {
        if(source==null||destination==null||fingerprint==null||!fingerprint.matches("[0-9a-f]{64}")
                ||manifest==null||manifest.isEmpty()||manifest.size()>MAX_ROWS||identities==null||identities.size()>MAX_ROWS)
            throw new IOException("Invalid catalog intent or observation budget");
        validate(new Row(1,source,0,0,false,false));validate(new Row(1,destination,0,0,false,false));
        if(source.equals(destination)||!Objects.equals(new java.io.File(source).getParent(),new java.io.File(destination).getParent()))
            throw new IOException("Catalog requires distinct sibling roots");
        Map<String,Row> rows=validateRows(source,values,manifest);Map<String,String> locations=new LinkedHashMap<>();
        for(Map.Entry<String,Row> entry:identities.entrySet()) {
            String uri=entry.getKey();
            try {
                java.net.URI parsed=new java.net.URI(uri);
                if(!"content".equals(parsed.getScheme())||parsed.getRawAuthority()==null||parsed.getRawAuthority().isEmpty())
                    throw new IOException("Explicit content identity required");
            }catch(java.net.URISyntaxException|NullPointerException invalid){throw new IOException("Malformed catalog identity",invalid);}
            Row row=entry.getValue();validate(row);
            if(within(destination,row.path))throw new IOException("Destination indexed identity already exists");
            if(within(source,row.path)) {
                String relative=relative(source,row.path);Row observed=rows.get(relative);
                if(observed==null||!same(observed,row))throw new IOException("Indexed alias disagrees with catalog survey");
                if(manifest.get(relative).kind!=DirectoryRenamePlan.Kind.FILE)throw new IOException("Saved media URI identifies a directory");
            }
            locations.put(uri,row.path);
        }
        return new DirectoryRenameCatalog(source,destination,fingerprint,manifest,rows,identities,locations);
    }
    Map<String,Row> recordedRows(){return rows;}
    Map<String,Row> recordedIdentities(){return identities;}
    void requirePlan(DirectoryRenamePlan plan)throws IOException {
        if(!source.equals(plan.source)||!destination.equals(plan.destination)||!planFingerprint.equals(plan.fingerprint))
            throw new IOException("Catalog belongs to a different physical plan");
    }
    /** Reobserve before physical mutation. Caller still owns filesystem/journal/writer/session checks. */
    public void revalidate(Reader reader)throws IOException {
        DirectoryRenameCatalog now=observe(source,destination,planFingerprint,manifest,reader,identities.keySet());
        if(!sameRows(rows,now.rows)||!sameRows(identities,now.identities))
            throw new IOException("Directory catalog confirmation is stale");
    }
    /** Stable regular-file IDs only. Directory catalog IDs may be recreated; physical IDs must match. */
    public void verifyMoved(Reader reader)throws IOException {
        requireEmpty(reader,source);
        Map<String,Row> after=survey(destination,reader.tree(destination),manifest,reader);
        Set<String> beforeFiles=filePaths(rows),afterFiles=filePaths(after);
        if(!beforeFiles.equals(afterFiles))throw new IOException("Moved regular-file catalog scope changed");
        for(Map.Entry<String,Row> entry:rows.entrySet()) {
            if(!beforeFiles.contains(entry.getKey()))continue;
            Row before=entry.getValue(),next=after.get(entry.getKey());
            if(!sameMoved(before,next,destination+(entry.getKey().isEmpty()?"":"/"+entry.getKey())))
                throw new IOException("Moved indexed identity changed; retain recovery");
        }
        for(Map.Entry<String,Row> entry:identities.entrySet()) {
            Row before=entry.getValue(),next=reader.lookup(entry.getKey());validate(next);
            if(within(source,before.path)) {
                if(!sameMoved(before,next,destination+before.path.substring(source.length())))throw new IOException("Moved saved URI is stale or changed");
                verifyOpen(reader,entry.getKey(),manifest.get(relative(source,before.path)));
            }else if(!same(before,next))throw new IOException("Unrelated indexed identity changed");
        }
    }
    private Set<String> filePaths(Map<String,Row> values) {
        Set<String> paths=new HashSet<>();
        for(String path:values.keySet())if(manifest.get(path).kind==DirectoryRenamePlan.Kind.FILE)paths.add(path);
        return paths;
    }
    private static Map<String,Row> survey(String root,List<Row> values,Map<String,DirectoryRenamePlan.Node> manifest,Reader reader)throws IOException {
        Map<String,Row> rows=validateRows(root,values,manifest);
        for(Map.Entry<String,Row> entry:rows.entrySet()) {
            Row row=entry.getValue();DirectoryRenamePlan.Node node=manifest.get(entry.getKey());
            if(node.kind==DirectoryRenamePlan.Kind.FILE)verifyOpen(reader,reader.fileUri(row.id),node);
            else {
                DirectoryRenamePlan.Node actual=reader.observePath(row.path);
                if(!node.sameObject(actual)||!actual.readable||!actual.searchable)
                    throw new IOException("Directory catalog row does not match physical manifest object");
            }
        }
        return rows;
    }
    private static Map<String,Row> validateRows(String root,List<Row> values,Map<String,DirectoryRenamePlan.Node> manifest)throws IOException {
        if(values==null||values.size()>MAX_ROWS)throw new IOException("Catalog survey unavailable or exceeds bounds");
        Map<String,Row> rows=new LinkedHashMap<>();Set<Long> ids=new HashSet<>();
        for(Row row:values) {
            validate(row);
            if(!within(root,row.path))throw new IOException("Catalog returned an out-of-scope row");
            String relative=relative(root,row.path);DirectoryRenamePlan.Node node=manifest.get(relative);
            if(node==null)throw new IOException("Catalog row has no matching physical manifest entry");
            if(rows.put(relative,row)!=null||!ids.add(row.id))throw new IOException("Ambiguous catalog identities");
            if(row.pending||row.trashed)throw new IOException("Pending or trashed indexed object");
            if(node.kind==DirectoryRenamePlan.Kind.FILE) {
                if(row.mediaType<0)throw new IOException("Regular-file media type is unavailable");
                if(row.size!=node.size)throw new IOException("Catalog and physical file sizes disagree");
            }else if(node.kind!=DirectoryRenamePlan.Kind.DIRECTORY||row.mediaType>0)
                throw new IOException("Invalid directory catalog kind or media type");
        }
        return rows;
    }
    private static void requireEmpty(Reader reader,String root)throws IOException {
        List<Row> rows=reader.tree(root);
        if(rows==null||!rows.isEmpty())throw new IOException("Expected catalog scope is not empty");
    }
    private static void verifyOpen(Reader reader,String uri,DirectoryRenamePlan.Node expected)throws IOException {
        DirectoryRenamePlan.Node actual=reader.open(uri);
        if(!expected.sameObject(actual)||actual.size!=expected.size||actual.modifiedSeconds!=expected.modifiedSeconds||actual.links!=1)
            throw new IOException("Provider descriptor differs from planned file: expected="+expected.device+":"+expected.inode+", actual="+(actual!=null?actual.device+":"+actual.inode:"absent")+", object="+expected.sameObject(actual)+", size="+(actual!=null&&actual.size==expected.size)+", mtime="+(actual!=null&&actual.modifiedSeconds==expected.modifiedSeconds)+", links="+(actual!=null?actual.links:-1));
    }
    private static void validate(Row row)throws IOException {
        if(row==null||row.id<=0||row.size< -1||row.mediaType< -1||row.path==null||!row.path.startsWith("/")
                ||row.path.equals("/")||row.path.endsWith("/")||row.path.indexOf('\0')>=0)
            throw new IOException("Malformed catalog row");
        for(String part:row.path.substring(1).split("/",-1))
            if(part.isEmpty()||part.equals(".")||part.equals(".."))throw new IOException("Noncanonical catalog path");
    }
    private static boolean within(String root,String path){return path.equals(root)||path.startsWith(root+"/");}
    private static String relative(String root,String path){return path.equals(root)?"":path.substring(root.length()+1);}
    private static boolean sameMoved(Row a,Row b,String path){return a.id==b.id&&b.path.equals(path)&&a.size==b.size&&a.mediaType==b.mediaType&&a.pending==b.pending&&a.trashed==b.trashed;}
    private static boolean same(Row a,Row b){return sameMoved(a,b,a.path);}
    private static boolean sameRows(Map<String,Row> a,Map<String,Row> b){if(!a.keySet().equals(b.keySet()))return false;for(String key:a.keySet())if(!same(a.get(key),b.get(key)))return false;return true;}
}
