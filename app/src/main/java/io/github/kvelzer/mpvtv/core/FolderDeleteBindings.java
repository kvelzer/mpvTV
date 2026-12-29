// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.io.*;
import java.net.*;
import java.util.*;

/** Read-only per-object discovery/saved-alias binding; never guesses a content URI's path or writes preferences. */
public final class FolderDeleteBindings {
    public static final class Discovered {
        public final String uri,path;
        public Discovered(String uri,String path){this.uri=uri;this.path=path;}
    }
    public final Map<String,Set<String>> aliases;
    public final Set<String> mediaUris,subtitleUris;
    public final DirectoryRenameInventory inventory;
    public final String fingerprint;
    private final List<Discovered> discovered;
    private final Map<String,DirectoryRenameCatalog.Row> indexed;
    private final String planFingerprint;
    private final Map<String,String> locations;
    private FolderDeleteBindings(FolderDeletePlan plan,DirectoryRenameInventory inventory,List<Discovered> discovered,
            Map<String,Set<String>> aliases,Map<String,DirectoryRenameCatalog.Row> indexed,Map<String,String> locations)throws IOException {
        this.locations=Collections.unmodifiableMap(new TreeMap<>(locations));
        this.inventory=inventory;this.discovered=Collections.unmodifiableList(new ArrayList<>(discovered));this.indexed=Collections.unmodifiableMap(new TreeMap<>(indexed));planFingerprint=plan.fingerprint;
        Map<String,Set<String>> all=new TreeMap<>();Set<String> media=new TreeSet<>(),subtitles=new TreeSet<>();
        for(FolderDeletePlan.Entry entry:plan.entries) {
            Set<String> values=Collections.unmodifiableSet(new TreeSet<>(aliases.get(entry.path)));all.put(entry.path,values);
            (entry.role==FolderDeletePlan.Role.VIDEO?media:subtitles).addAll(values);
        }
        this.aliases=Collections.unmodifiableMap(all);mediaUris=Collections.unmodifiableSet(media);subtitleUris=Collections.unmodifiableSet(subtitles);
        Map<String,String> proof=new TreeMap<>();for(Map.Entry<String,Set<String>> entry:all.entrySet())for(String uri:entry.getValue())proof.put(uri,entry.getKey());
        for(Map.Entry<String,DirectoryRenameCatalog.Row> entry:indexed.entrySet())proof.put("row:"+entry.getKey(),row(entry.getValue()));
        fingerprint=DirectoryRenameMetadata.fingerprint("mpvtv-folder-delete-bindings-v1",plan.fingerprint+":"+inventory.fingerprint,Collections.emptyMap(),Collections.emptyMap(),proof);
    }
    public static FolderDeleteBindings capture(FolderDeletePlan plan,DirectoryRenamePlan.FileSystem fs,
            DirectoryRenameCatalog.Reader reader,Collection<Discovered> discovered,Map<String,?> states,Map<String,?> preferences)throws IOException {
        if(plan==null||fs==null||reader==null||discovered==null)throw new IllegalArgumentException("Complete physical/discovery/catalog observations required");
        if(discovered.size()>10000)throw new IOException("Discovery bindings exceed bounds");
        plan.revalidate(fs);
        DirectoryRenameInventory inventory=DirectoryRenameInventory.collectForDeletion(plan.fingerprint,states,preferences);
        if(!inventory.opaqueFolders.isEmpty())throw new IOException("Configured document ancestry is unresolved");
        for(String path:inventory.filesystemFolders){requirePath(path);if(!path.equals(fs.canonical(path)))throw new IOException("Configured folder alias unresolved");DirectoryRenamePlan.Node n=fs.lstat(path);if(n.kind!=DirectoryRenamePlan.Kind.DIRECTORY||!n.readable||!n.searchable)throw new IOException("Configured folder unavailable");}
        Map<String,FolderDeletePlan.Entry> targets=new TreeMap<>();Map<String,Set<String>> aliases=new TreeMap<>();
        for(FolderDeletePlan.Entry entry:plan.entries){verify(entry.observation,fs.lstat(entry.path));targets.put(entry.path,entry);Set<String> values=new TreeSet<>();values.add(DirectoryRenamePlan.fileUri(entry.path));aliases.put(entry.path,values);}
        Map<String,DirectoryRenameCatalog.Row> indexed=new TreeMap<>();Set<String> candidates=new TreeSet<>(inventory.mediaUris);
        Map<String,Object> liveStates=new TreeMap<>();for(Map.Entry<String,?> e:states.entrySet())if(!e.getKey().startsWith("uri-generation:"))liveStates.put(e.getKey(),e.getValue());
        Set<String> live=DirectoryRenameInventory.collectForDeletion(plan.fingerprint,liveStates,preferences).mediaUris;
        candidates.retainAll(live); // Generation-only tombstones invalidate old writers; they do not assert live storage.
        List<Discovered> frozen=new ArrayList<>();Set<String> represented=new TreeSet<>();Map<String,String> discoveryOwners=new HashMap<>();
        for(Discovered item:discovered) {
            if(item==null)throw new IOException("Missing discovered identity");requirePath(item.path);uri(item.uri);
            if(!item.path.equals(fs.canonical(item.path)))throw new IOException("Discovered filesystem alias unresolved");
            FolderDeletePlan.Entry target=targets.get(item.path);
            if(target==null||target.role!=FolderDeletePlan.Role.VIDEO)throw new IOException("Discovery binding must describe exactly the planned primary files");
            String prior=discoveryOwners.put(item.uri,item.path);if(prior!=null)throw new IOException("Duplicate discovered identity");
            represented.add(item.path);candidates.add(item.uri);frozen.add(new Discovered(item.uri,item.path));
        }
        for(FolderDeletePlan.Entry entry:plan.entries)if(entry.role==FolderDeletePlan.Role.VIDEO&&!represented.contains(entry.path))throw new IOException("Planned primary missing from actual discovery");
        // Survey actual row identities for affected targets. Retained/nested rows are not deletion targets.
        List<DirectoryRenameCatalog.Row> rows=reader.tree(plan.folder);if(rows==null||rows.size()>10000)throw new IOException("Catalog scope unavailable");
        Set<String> rowPaths=new HashSet<>();Set<Long> rowIds=new HashSet<>();
        for(DirectoryRenameCatalog.Row row:rows) {
            validate(row);if(!DirectoryRenamePlan.within(plan.folder,row.path))throw new IOException("Catalog escaped selected folder");
            FolderDeletePlan.Entry target=targets.get(row.path);if(target==null)continue;
            if(!rowPaths.add(row.path)||!rowIds.add(row.id))throw new IOException("Ambiguous target catalog identity");
            ready(row,target.observation);if(target.role==FolderDeletePlan.Role.VIDEO&&row.mediaType!=3)throw new IOException("Indexed primary is not a video row");String canonical=reader.fileUri(row.id);DirectoryRenameCatalog.Row lookup=reader.lookup(canonical);validate(lookup);
            if(!row(row).equals(row(lookup)))throw new IOException("Catalog row and actual Files alias disagree");
            verify(target.observation,reader.open(canonical));candidates.add(canonical);indexed.put(canonical,row);
        }
        Map<String,String> resolved=new TreeMap<>();
        for(String candidate:candidates) {
            URI uri=uri(candidate);String path;
            if("file".equals(uri.getScheme())) {
                if(uri.getRawAuthority()!=null||uri.getRawQuery()!=null||uri.getRawFragment()!=null)throw new IOException("Noncanonical file URI");
                path=uri.getPath();requirePath(path);
                if(!candidate.equals(DirectoryRenamePlan.fileUri(path))||!path.equals(fs.canonical(path)))throw new IOException("Saved file spelling/alias unresolved");
                DirectoryRenamePlan.Node node=fs.lstat(path);if(node.kind!=DirectoryRenamePlan.Kind.FILE||!node.readable||node.links!=1)throw new IOException("Saved local object unavailable");
                if(targets.containsKey(path))verify(targets.get(path).observation,node);
            }else if("content".equals(uri.getScheme())) {
                if(!"media".equals(uri.getRawAuthority())||uri.getRawQuery()!=null||uri.getRawFragment()!=null)throw new IOException("Opaque saved content ancestry unresolved");
                String rawPath=uri.getRawPath();if(rawPath==null||!rawPath.matches("/(external|external_primary)/(file/[1-9][0-9]*|(video|audio|images)/media/[1-9][0-9]*)"))throw new IOException("Unsupported MediaStore identity shape");
                DirectoryRenameCatalog.Row row=reader.lookup(candidate);validate(row);path=row.path;
                try {if(row.id!=Long.parseLong(rawPath.substring(rawPath.lastIndexOf('/')+1)))throw new IOException("Requested and observed indexed IDs disagree");}catch(NumberFormatException invalid){throw new IOException("Indexed identity overflow",invalid);}
                int expectedType=rawPath.contains("/video/")?3:rawPath.contains("/audio/")?2:rawPath.contains("/images/")?1:-1;
                if(expectedType>=0&&row.mediaType!=expectedType)throw new IOException("Typed alias media type differs from canonical row");
                if(row.pending||row.trashed||row.mediaType<0)throw new IOException("Saved indexed object is pending/trashed/untyped");
                if(!path.equals(fs.canonical(path)))throw new IOException("Indexed object filesystem alias unresolved");
                DirectoryRenamePlan.Node node=fs.lstat(path);ready(row,node);verify(node,reader.open(candidate));
                if(targets.containsKey(path))verify(targets.get(path).observation,node);
                indexed.put(candidate,row);
            }else {
                if(uri.getScheme().equalsIgnoreCase("file")||uri.getScheme().equalsIgnoreCase("content"))throw new IOException("Noncanonical local URI scheme");
                continue; // Remote identities have no fabricated filesystem ancestry.
            }
            resolved.put(candidate,path);if(aliases.containsKey(path))aliases.get(path).add(candidate);
        }
        for(Discovered item:frozen)if(!item.path.equals(resolved.get(item.uri)))throw new IOException("Actual discovery URI and recorded physical path disagree");
        return new FolderDeleteBindings(plan,inventory,frozen,aliases,indexed,resolved);
    }
    Set<String> mediaAndSubtitleUris(){Set<String> names=new TreeSet<>(mediaUris);names.addAll(subtitleUris);return names;}
    Map<String,String> recordedLocations(){return locations;}
    Map<String,DirectoryRenameCatalog.Row> recordedRows(){return indexed;}
    void requirePlan(FolderDeletePlan plan)throws IOException {if(!plan.fingerprint.equals(planFingerprint))throw new IOException("Bindings belong to another deletion proposal");}
    public void revalidate(FolderDeletePlan plan,DirectoryRenamePlan.FileSystem fs,DirectoryRenameCatalog.Reader reader,
            Collection<Discovered> current,Map<String,?> states,Map<String,?> preferences)throws IOException {
        if(!plan.fingerprint.equals(planFingerprint)||!fingerprint.equals(capture(plan,fs,reader,current,states,preferences).fingerprint))throw new IOException("Deletion identity confirmation changed");
    }
    private static void ready(DirectoryRenameCatalog.Row row,DirectoryRenamePlan.Node node)throws IOException {
        if(row.pending||row.trashed||row.mediaType<0||node.kind!=DirectoryRenamePlan.Kind.FILE||row.size!=node.size)throw new IOException("Catalog and regular-file target disagree");
    }
    private static String row(DirectoryRenameCatalog.Row row){return row.id+":"+row.size+":"+row.mediaType+":"+row.pending+":"+row.trashed+":"+row.path;}
    private static void validate(DirectoryRenameCatalog.Row row)throws IOException {if(row==null||row.id<=0||row.size< -1||row.mediaType< -1)throw new IOException("Malformed catalog observation");requirePath(row.path);}
    private static void verify(DirectoryRenamePlan.Node expected,DirectoryRenamePlan.Node actual)throws IOException {
        if(!expected.sameObject(actual)||actual.kind!=DirectoryRenamePlan.Kind.FILE||expected.size!=actual.size||expected.modifiedSeconds!=actual.modifiedSeconds||actual.links!=1)throw new IOException("File/provider object differs from confirmed target");
    }
    static void requirePath(String value)throws IOException {
        if(value==null||!value.startsWith("/")||value.equals("/")||value.endsWith("/")||value.indexOf('\\')>=0||value.indexOf('\0')>=0)throw new IOException("Canonical absolute non-root path required");
        for(String part:value.substring(1).split("/",-1))if(part.isEmpty()||part.equals(".")||part.equals(".."))throw new IOException("Ambiguous filesystem components");
        try{java.nio.charset.StandardCharsets.UTF_8.newEncoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(value));}catch(java.nio.charset.CharacterCodingException invalid){throw new IOException("Malformed Unicode path",invalid);}
    }
    private static URI uri(String value)throws IOException {try{URI result=new URI(value);if(!result.isAbsolute())throw new IOException("Absolute identity required");return result;}catch(URISyntaxException|NullPointerException invalid){throw new IOException("Malformed identity",invalid);}}
}
