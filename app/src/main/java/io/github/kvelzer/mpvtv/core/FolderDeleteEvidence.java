// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;

/** Immutable pre-mutation observations; no unlink, provider mutation or preference writes. */
public final class FolderDeleteEvidence {
    public enum Format { OTHER, INDEX, DATA }
    public interface Observer extends DirectoryRenamePlan.FileSystem {
        /** Null only for observed ENOENT; permission, ENOTDIR and lookup errors must throw. */
        DirectoryRenamePlan.Node find(String path)throws IOException;
        /** Read bounded bytes through a no-follow pinned descriptor matching expected before and after. */
        byte[] prefix(String path,DirectoryRenamePlan.Node expected,int limit)throws IOException;
        /** One fixed primary catalog version, independent of whether an individual row still exists. */
        String catalogVersion()throws IOException;
        /** Null only after an exact zero-row query; enforce collection/canonical identity consistency. */
        Indexed index(String alias)throws IOException;
        DirectoryRenamePlan.Node open(String alias)throws IOException;
    }
    public static final class Indexed {
        public final long id,size,added;
        public final int type;
        public final String path,volume;
        public final boolean pending,trashed;
        public Indexed(long id,String path,long size,int type,boolean pending,boolean trashed,long added,String volume){this.id=id;this.path=path;this.size=size;this.type=type;this.pending=pending;this.trashed=trashed;this.added=added;this.volume=volume;}
        boolean same(Indexed other){return other!=null&&id==other.id&&size==other.size&&type==other.type&&pending==other.pending&&trashed==other.trashed&&added==other.added&&path.equals(other.path)&&volume.equals(other.volume);}
    }
    public static final class Witness {
        public final String path,headerHash;public final Format format;public final DirectoryRenamePlan.Node node;
        Witness(String path,DirectoryRenamePlan.Node node,Format format,String hash){this.path=path;this.node=node;this.format=format;headerHash=hash;}
    }
    public final String folder,allowedRoot,planFingerprint,bindingFingerprint,catalogVersion,fingerprint;
    public final Map<String,Witness> files;
    public final Map<String,DirectoryRenamePlan.Node> directories;
    public final Map<String,String> aliases,defaults;
    public final Map<String,Indexed> indexed;
    private final String encoded;
    private FolderDeleteEvidence(JSONObject data)throws IOException {
        try {
            FolderDeleteJournal.exact(data,"version","folder","allowedRoot","planFingerprint","bindingFingerprint","catalogVersion","files","directories","aliases","indexed","defaults");
            if(FolderDeleteJournal.integer(data,"version")!=1)throw new IOException("Unsupported removal evidence");
            folder=text(data,"folder");allowedRoot=text(data,"allowedRoot");path(folder,allowedRoot);FolderDeleteBindings.requirePath(allowedRoot);
            planFingerprint=FolderDeleteJournal.digest(data,"planFingerprint");bindingFingerprint=FolderDeleteJournal.digest(data,"bindingFingerprint");catalogVersion=text(data,"catalogVersion");if(catalogVersion.isEmpty()||catalogVersion.length()>4096)throw new IOException("Catalog version required");
            Map<String,DirectoryRenamePlan.Node> dirs=new TreeMap<>();JSONObject values=data.getJSONObject("directories");bounds(values,10000);
            for(String p:keys(values)){if(!p.equals(allowedRoot))path(p,allowedRoot);dirs.put(p,FolderDeleteJournal.node(values.getJSONObject(p),true));}
            if(!dirs.containsKey(allowedRoot)||!dirs.containsKey(folder))throw new IOException("Storage and operation roots must be witnessed");for(String p:dirs.keySet())if(!p.equals(allowedRoot))requireParents(p,dirs,allowedRoot);directories=Collections.unmodifiableMap(dirs);
            Map<String,Witness> all=new TreeMap<>();values=data.getJSONObject("files");bounds(values,10000);
            for(String p:keys(values)){
                path(p,allowedRoot);requireParents(p,dirs,allowedRoot);JSONObject value=values.getJSONObject(p);FolderDeleteJournal.exact(value,"node","format","headerHash");DirectoryRenamePlan.Node node=FolderDeleteJournal.node(value.getJSONObject("node"),false);Format format=Format.valueOf(text(value,"format"));String hash=text(value,"headerHash");
                if(bitmap(p)){if(!hash.matches("[0-9a-f]{64}"))throw new IOException("Bitmap classification needs a prefix hash");if(format==Format.INDEX&&!extension(p).equals("idx")||format==Format.DATA&&!extension(p).equals("sub"))throw new IOException("Bitmap extension and format differ");}else if(format!=Format.OTHER||!hash.isEmpty())throw new IOException("Non-bitmap classification differs");
                all.put(p,new Witness(p,node,format,hash));
            }
            files=Collections.unmodifiableMap(all);
            Map<String,String> names=new TreeMap<>();values=data.getJSONObject("aliases");bounds(values,20000);
            for(String alias:keys(values)){FolderDeletePatch.local(alias);String p=text(values,alias);if(!all.containsKey(p))throw new IOException("Alias lacks a physical witness");if(alias.startsWith("file:")&&!DirectoryRenamePlan.fileUri(p).equals(alias))throw new IOException("File alias spelling differs");names.put(alias,p);}
            for(String p:all.keySet())if(!p.equals(names.get(DirectoryRenamePlan.fileUri(p))))throw new IOException("Canonical file witness alias missing");aliases=Collections.unmodifiableMap(names);
            Map<String,Indexed> rows=new TreeMap<>();values=data.getJSONObject("indexed");bounds(values,20000);
            for(String alias:keys(values)){Indexed row=indexed(values.getJSONObject(alias));if(!alias.startsWith("content:")||!row.path.equals(names.get(alias)))throw new IOException("Indexed witness alias differs");validateAlias(alias,row);rows.put(alias,row);}
            for(String alias:names.keySet())if(alias.startsWith("content:")&&!rows.containsKey(alias))throw new IOException("Content witness needs its generation/volume observation");indexed=Collections.unmodifiableMap(rows);
            Map<String,String> edges=new TreeMap<>();values=data.getJSONObject("defaults");bounds(values,10000);
            for(String p:keys(values)){
                String peer=text(values,p);Witness a=all.get(p),b=all.get(peer);
                if(a==null||b==null||a.format==Format.OTHER||b.format==Format.OTHER||a.format==b.format||!parent(p).equals(parent(peer))||!stem(p).equalsIgnoreCase(stem(peer)))throw new IOException("Invalid classified default bitmap pair");edges.put(p,peer);
            }
            for(Map.Entry<String,String> edge:edges.entrySet())if(!edge.getKey().equals(edges.get(edge.getValue())))throw new IOException("Default bitmap pair must be reciprocal");defaults=Collections.unmodifiableMap(edges);
            encoded=data.toString();fingerprint=FolderDeleteJournal.hash(encoded);
        }catch(JSONException|IllegalArgumentException invalid){throw new IOException("Malformed removal evidence",invalid);}
    }
    public static FolderDeleteEvidence capture(FolderDeletePlan plan,FolderDeleteBindings bindings,Observer observer,Map<String,?> states,Map<String,?> preferences)throws IOException {
        bindings.requirePlan(plan);plan.revalidate(observer);
        String version=observer.catalogVersion();Map<String,DirectoryRenamePlan.Node> dirs=new TreeMap<>();Map<String,Witness> files=new TreeMap<>();Map<String,String> aliases=new TreeMap<>(bindings.recordedLocations());
        Set<String> paths=new TreeSet<>(aliases.values());for(FolderDeletePlan.Entry e:plan.entries)paths.add(e.path);
        for(String p:plan.observations().keySet())if(bitmap(p)&&plan.observations().get(p).kind==DirectoryRenamePlan.Kind.FILE)paths.add(p);
        // Include actual same-parent default candidates even for saved tracks outside the selected folder.
        for(String p:new ArrayList<>(paths))if(bitmap(p)){
            path(p,plan.allowedRoot);addParents(p,plan.allowedRoot,observer,dirs);
            for(String leaf:observer.children(parent(p)))if(bitmap(leaf)&&stem(leaf).equalsIgnoreCase(stem(p)))paths.add(parent(p)+"/"+leaf);
            if(paths.size()>10000)throw new IOException("Bitmap witness budget exceeded");
        }
        for(String p:paths){path(p,plan.allowedRoot);addParents(p,plan.allowedRoot,observer,dirs);DirectoryRenamePlan.Node node=observer.lstat(p);regular(node);byte[] head=bitmap(p)?observer.prefix(p,node,256):new byte[0];files.put(p,new Witness(p,node,classify(p,head),bitmap(p)?bytesHash(head):""));aliases.put(DirectoryRenamePlan.fileUri(p),p);}
        Map<String,Indexed> rows=new TreeMap<>();
        for(Map.Entry<String,DirectoryRenameCatalog.Row> e:bindings.recordedRows().entrySet()){
            Indexed now=observer.index(e.getKey());DirectoryRenameCatalog.Row old=e.getValue();
            if(now==null||now.id!=old.id||!now.path.equals(old.path)||now.size!=old.size||now.type!=old.mediaType||now.pending!=old.pending||now.trashed!=old.trashed)throw new IOException("Catalog changed before removal proof");
            if(!files.containsKey(now.path))throw new IOException("Indexed witness escaped bound paths");sameFile(files.get(now.path).node,observer.open(e.getKey()));rows.put(e.getKey(),now);
        }
        Map<String,String> edges=new TreeMap<>();
        for(Witness a:files.values())if(a.format!=Format.OTHER){List<Witness> peers=new ArrayList<>();
            for(Witness b:files.values())if(!a.path.equals(b.path)&&parent(a.path).equals(parent(b.path))&&stem(a.path).equalsIgnoreCase(stem(b.path))&&bitmap(b.path)&&!extension(a.path).equals(extension(b.path)))peers.add(b);
            if(peers.size()>1)throw new IOException("Ambiguous case-folded default bitmap companion");if(peers.size()==1&&peers.get(0).format!=Format.OTHER&&peers.get(0).format!=a.format)edges.put(a.path,peers.get(0).path);
        }
        FolderDeleteEvidence result=encode(plan,bindings,version,dirs,files,aliases,rows,edges);result.requirePrepared(plan,bindings,observer);
        Set<String> removed=new TreeSet<>();for(Set<String> names:bindings.aliases.values())removed.addAll(names);Set<String> broken=result.possibleBroken();FolderDeleteRepair.preflight(removed,broken,states,preferences);
        return result;
    }
    private static FolderDeleteEvidence encode(FolderDeletePlan plan,FolderDeleteBindings binding,String version,Map<String,DirectoryRenamePlan.Node> dirs,Map<String,Witness> files,Map<String,String> aliases,Map<String,Indexed> rows,Map<String,String> edges)throws IOException {
        try {
            JSONObject directories=new JSONObject(),members=new JSONObject(),indexed=new JSONObject();
            for(Map.Entry<String,DirectoryRenamePlan.Node> e:dirs.entrySet())directories.put(e.getKey(),FolderDeleteJournal.node(e.getValue()));
            for(Witness w:files.values())members.put(w.path,new JSONObject().put("node",FolderDeleteJournal.node(w.node)).put("format",w.format.name()).put("headerHash",w.headerHash));
            for(Map.Entry<String,Indexed> e:rows.entrySet())indexed.put(e.getKey(),json(e.getValue()));
            return new FolderDeleteEvidence(new JSONObject().put("version",1).put("folder",plan.folder).put("allowedRoot",plan.allowedRoot).put("planFingerprint",plan.fingerprint).put("bindingFingerprint",binding.fingerprint).put("catalogVersion",version).put("files",members).put("directories",directories).put("aliases",new JSONObject(aliases)).put("indexed",indexed).put("defaults",new JSONObject(edges)));
        }catch(JSONException invalid){throw new IOException("Cannot encode removal evidence",invalid);}
    }
    JSONObject json()throws IOException {try{return FolderDeleteJournal.json(encoded);}catch(JSONException invalid){throw new IOException(invalid);}}
    static FolderDeleteEvidence restore(JSONObject data)throws IOException{return new FolderDeleteEvidence(data);}
    void requireRecord(FolderDeleteJournal.Record record)throws IOException {
        if(!folder.equals(record.folder)||!allowedRoot.equals(record.allowedRoot)||!planFingerprint.equals(record.planFingerprint)||!bindingFingerprint.equals(record.bindingFingerprint))throw new IOException("Removal evidence belongs to another intent");
        if(!record.root.sameObject(directories.get(folder)))throw new IOException("Delete root evidence differs");
        for(FolderDeleteJournal.Entry e:record.entries){if(!e.parent.sameObject(directories.get(parent(e.path))))throw new IOException("Delete parent evidence differs");Witness w=files.get(e.path);if(w==null)throw new IOException("Delete target lacks evidence");sameFile(w.node,e.node);Set<String> names=aliasesFor(e.path);if(!names.equals(e.aliases))throw new IOException("Delete target aliases differ from evidence");}
    }
    public void requirePrepared(FolderDeletePlan plan,FolderDeleteBindings binding,Observer observer)throws IOException {
        binding.requirePlan(plan);if(!plan.fingerprint.equals(planFingerprint)||!binding.fingerprint.equals(bindingFingerprint))throw new IOException("Stale physical confirmation");plan.revalidate(observer);verify(observer,Collections.emptySet());
        for(FolderDeletePlan.Entry e:plan.entries){Witness w=files.get(e.path);if(w==null||!aliasesFor(e.path).equals(binding.aliases.get(e.path)))throw new IOException("Selected target evidence differs");sameFile(e.observation,w.node);}
    }
    public Set<String> verify(FolderDeleteJournal.Record record,Observer observer)throws IOException {
        if(record.evidence==null||!record.evidence.fingerprint.equals(fingerprint)||record.phase==FolderDeleteJournal.Phase.FILES)throw new IOException("Resolved version2 physical intent required");requireRecord(record);
        Set<String> removed=new TreeSet<>();for(FolderDeleteJournal.Entry e:record.entries)if(e.removed())removed.add(e.path);verify(observer,removed);
        Set<String> broken=new TreeSet<>();for(Map.Entry<String,String> e:defaults.entrySet())if(!removed.contains(e.getKey())&&removed.contains(e.getValue()))broken.addAll(aliasesFor(e.getKey()));return Collections.unmodifiableSet(broken);
    }
    /** Whole-snapshot proof during FILES; optional missing admitted entries are namespace observations only. */
    Set<String> inspectFiles(FolderDeleteJournal.Record record,Observer observer,boolean inspectInterrupted)throws IOException {
        if(record.evidence==null||!record.evidence.fingerprint.equals(fingerprint)||record.phase!=FolderDeleteJournal.Phase.FILES)throw new IOException("Matching version2 physical phase required");requireRecord(record);
        Set<String> absent=new TreeSet<>();
        for(FolderDeleteJournal.Entry entry:record.entries){
            if(entry.status==FolderDeleteJournal.Status.UNVERIFIED)throw new IOException("Known unverified native mutation requires explicit resolution");
            if(entry.removed())absent.add(entry.path);
            else if(inspectInterrupted&&(entry.status==FolderDeleteJournal.Status.INFLIGHT||entry.status==FolderDeleteJournal.Status.CONFLICT)&&observer.find(entry.path)==null)absent.add(entry.path);
        }
        verify(observer,absent);return Collections.unmodifiableSet(absent);
    }
    private void verify(Observer observer,Set<String> removed)throws IOException {
        if(!catalogVersion.equals(observer.catalogVersion()))throw new IOException("Catalog database version changed");
        for(Map.Entry<String,DirectoryRenamePlan.Node> e:directories.entrySet()){DirectoryRenamePlan.Node now=observer.find(e.getKey());if(!e.getKey().equals(observer.canonical(e.getKey()))||!e.getValue().sameObject(now)||!now.readable||!now.searchable)throw new IOException("Removal ancestor identity/access changed");}
        for(Witness w:files.values()){
            if(!w.path.equals(observer.canonical(w.path)))throw new IOException("Removal witness spelling changed");DirectoryRenamePlan.Node now=observer.find(w.path);
            if(removed.contains(w.path)){if(now!=null)throw new IOException("Removed target path is present or replaced");continue;}
            sameFile(w.node,now);if(bitmap(w.path)&&!w.headerHash.equals(bytesHash(observer.prefix(w.path,w.node,256))))throw new IOException("Bitmap classification bytes changed");
        }
        for(Map.Entry<String,Indexed> e:indexed.entrySet()){
            Indexed now=observer.index(e.getKey());boolean gone=removed.contains(e.getValue().path);
            if(now==null){if(!gone)throw new IOException("Live indexed identity disappeared");continue;}
            if(!e.getValue().same(now))throw new IOException("Indexed identity/path/generation reused or changed");if(!gone)sameFile(files.get(now.path).node,observer.open(e.getKey()));
        }
        for(Map.Entry<String,String> e:defaults.entrySet()){
            Set<String> expected=new TreeSet<>();if(!removed.contains(e.getValue()))expected.add(new File(e.getValue()).getName());Set<String> actual=new TreeSet<>();
            for(String leaf:observer.children(parent(e.getKey())))if(bitmap(leaf)&&!extension(leaf).equals(extension(e.getKey()))&&stem(leaf).equalsIgnoreCase(stem(e.getKey())))actual.add(leaf);
            if(!actual.equals(expected))throw new IOException("Default companion namespace changed");
        }
        if(!catalogVersion.equals(observer.catalogVersion()))throw new IOException("Catalog changed during removal proof");
    }
    Set<String> possibleBroken(){Set<String> names=new TreeSet<>();for(String path:defaults.keySet())names.addAll(aliasesFor(path));return names;}
    private Set<String> aliasesFor(String p){Set<String> names=new TreeSet<>();for(Map.Entry<String,String> e:aliases.entrySet())if(p.equals(e.getValue()))names.add(e.getKey());return names;}
    private static void addParents(String file,String root,Observer observer,Map<String,DirectoryRenamePlan.Node> dirs)throws IOException {
        String p=parent(file);while(true){if(!p.equals(root))path(p,root);if(!dirs.containsKey(p)){DirectoryRenamePlan.Node n=observer.lstat(p);if(n.kind!=DirectoryRenamePlan.Kind.DIRECTORY||!n.readable||!n.searchable||!p.equals(observer.canonical(p)))throw new IOException("Unresolved removal witness ancestor");dirs.put(p,n);}if(p.equals(root))break;p=parent(p);}
    }
    private static void requireParents(String file,Map<String,DirectoryRenamePlan.Node> dirs,String root)throws IOException {String p=parent(file);while(true){if(!dirs.containsKey(p))throw new IOException("Unwitnessed ancestor");if(p.equals(root))break;p=parent(p);}}
    private static void path(String p,String root)throws IOException {FolderDeleteBindings.requirePath(p);if(root==null||p.equals(root)||!DirectoryRenamePlan.within(root,p))throw new IOException("Witness escapes declared storage root");}
    private static void regular(DirectoryRenamePlan.Node n)throws IOException {if(n==null||n.kind!=DirectoryRenamePlan.Kind.FILE||n.links!=1||!n.readable)throw new IOException("Readable single-link regular witness required");}
    static void sameFile(DirectoryRenamePlan.Node expected,DirectoryRenamePlan.Node actual)throws IOException {regular(actual);if(!expected.sameObject(actual)||expected.size!=actual.size||expected.modifiedSeconds!=actual.modifiedSeconds)throw new IOException("Physical witness replaced or changed");}
    private static boolean bitmap(String p){return extension(p).equals("idx")||extension(p).equals("sub");}
    private static String extension(String p){String n=new File(p).getName();int dot=n.lastIndexOf('.');return dot<0?"":n.substring(dot+1).toLowerCase(Locale.US);}
    private static String stem(String p){String n=new File(p).getName();int dot=n.lastIndexOf('.');return dot<0?n:n.substring(0,dot);}
    private static String parent(String p){return new File(p).getParent();}
    private static Format classify(String p,byte[] head){if(extension(p).equals("idx")&&new String(head,StandardCharsets.UTF_8).replace("\ufeff","").trim().toLowerCase(Locale.US).startsWith("# vobsub index file"))return Format.INDEX;if(extension(p).equals("sub")&&head.length>=3&&head[0]==0&&head[1]==0&&head[2]==1)return Format.DATA;return Format.OTHER;}
    private static String bytesHash(byte[] bytes)throws IOException {StringBuilder value=new StringBuilder();for(byte b:bytes)value.append(String.format(Locale.US,"%02x",b&255));return FolderDeleteJournal.hash(value.toString());}
    private static String text(JSONObject o,String k)throws IOException,JSONException{return FolderDeleteJournal.text(o,k);}
    private static List<String> keys(JSONObject o){List<String> keys=new ArrayList<>();Iterator<String> it=o.keys();while(it.hasNext())keys.add(it.next());Collections.sort(keys);return keys;}
    private static void bounds(JSONObject o,int limit)throws IOException{if(o.length()>limit)throw new IOException("Removal evidence exceeds bounds");}
    private static void validateAlias(String uri,Indexed row)throws IOException {try{URI u=new URI(uri);String path=u.getRawPath();long id=Long.parseLong(path.substring(path.lastIndexOf('/')+1));int type=path.contains("/video/")?3:path.contains("/audio/")?2:path.contains("/images/")?1:-1;if(row.id!=id||type>=0&&type!=row.type)throw new IOException("Indexed alias collection/ID differs");}catch(java.net.URISyntaxException|NumberFormatException invalid){throw new IOException(invalid);}}
    private static JSONObject json(Indexed r)throws JSONException{return new JSONObject().put("id",r.id).put("path",r.path).put("size",r.size).put("type",r.type).put("pending",r.pending).put("trashed",r.trashed).put("added",r.added).put("volume",r.volume);}
    private static Indexed indexed(JSONObject o)throws IOException,JSONException {
        FolderDeleteJournal.exact(o,"id","path","size","type","pending","trashed","added","volume");long id=FolderDeleteJournal.integer(o,"id"),size=FolderDeleteJournal.integer(o,"size"),type=FolderDeleteJournal.integer(o,"type"),added=FolderDeleteJournal.integer(o,"added");String path=text(o,"path"),volume=text(o,"volume");FolderDeleteBindings.requirePath(path);
        if(id<=0||size<0||type<0||type>6||added<0||!volume.equals("external_primary")||!(o.get("pending") instanceof Boolean)||!(o.get("trashed") instanceof Boolean)||o.getBoolean("pending")||o.getBoolean("trashed"))throw new IOException("Invalid primary indexed witness");return new Indexed(id,path,size,(int)type,false,false,added,volume);
    }
}
