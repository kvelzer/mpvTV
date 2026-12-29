// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.*;
import java.nio.*;
import java.nio.charset.*;
import java.security.*;
import java.util.*;
import org.json.*;

/** Durable per-file intent/outcomes only. Never unlinks a file, replays storage or writes playback preferences. */
public final class FolderDeleteJournal {
    public enum Phase { FILES, REPAIR, COMPLETE }
    public enum Status { PENDING, INFLIGHT, REMOVED, ABSENT, KEPT, CONFLICT, UNVERIFIED }
    static File defaultFile(Context context){return new File(context.getFilesDir(),"folder-delete-v1.json");}
    static boolean exists(Context context) {return exists(defaultFile(context));}
    static boolean exists(File base) {
        for(File file:Arrays.asList(base,new File(base+".bak"),new File(base+".new")))try{Os.lstat(file.getPath());return true;}catch(ErrnoException missing){if(missing.errno!=OsConstants.ENOENT)return true;}
        return false;
    }
    public static final class Entry {
        public final String path,reason;public final FolderDeletePlan.Role role;
        public final DirectoryRenamePlan.Node node,parent;
        public final Set<String> aliases;public final List<String> owners;
        public final Status status;public final int errno;
        private Entry(String path,FolderDeletePlan.Role role,DirectoryRenamePlan.Node node,DirectoryRenamePlan.Node parent,
                Set<String> aliases,List<String> owners,Status status,int errno,String reason){this.path=path;this.role=role;this.node=node;this.parent=parent;this.aliases=Collections.unmodifiableSet(new TreeSet<>(aliases));this.owners=Collections.unmodifiableList(new ArrayList<>(owners));this.status=status;this.errno=errno;this.reason=reason;}
        public boolean removed(){return status==Status.REMOVED||status==Status.ABSENT;}
    }
    public static final class Record {
        public final String operationId,folder,allowedRoot,planFingerprint,bindingFingerprint,intentFingerprint,outcomeFingerprint;
        public final int version;public final FolderDeleteEvidence evidence;
        public final long historyGeneration;public final Phase phase;public final DirectoryRenamePlan.Node root;
        public final List<Entry> entries;private final String encoded;private final JSONObject payload;
        private Record(String encoded)throws IOException {
            try {
                JSONObject outer=json(encoded);exact(outer,"version","payload","sha256");long v=integer(outer,"version");if(v!=1&&v!=2)throw new IOException("Unsupported delete envelope");version=(int)v;
                String raw=text(outer,"payload");if(!hash(raw).equals(text(outer,"sha256")))throw new IOException("Delete journal checksum differs");
                payload=json(raw);exact(payload,"operationId","phase","intent","outcomes");operationId=text(payload,"operationId");if(!UUID.fromString(operationId).toString().equals(operationId))throw new IOException("Invalid delete operation UUID");phase=Phase.valueOf(text(payload,"phase"));
                JSONObject intent=payload.getJSONObject("intent");if(version==1)exact(intent,"folder","allowedRoot","planFingerprint","bindingFingerprint","historyGeneration","root","entries");else exact(intent,"folder","allowedRoot","planFingerprint","bindingFingerprint","historyGeneration","root","entries","evidence");intentFingerprint=hash(intent.toString());
                folder=text(intent,"folder");allowedRoot=text(intent,"allowedRoot");FolderDeleteBindings.requirePath(folder);FolderDeleteBindings.requirePath(allowedRoot);if(folder.equals(allowedRoot)||!DirectoryRenamePlan.within(allowedRoot,folder))throw new IOException("Delete root escapes declared storage scope");
                planFingerprint=digest(intent,"planFingerprint");bindingFingerprint=digest(intent,"bindingFingerprint");historyGeneration=integer(intent,"historyGeneration");if(historyGeneration<0||historyGeneration==Long.MAX_VALUE)throw new IOException("Invalid delete history epoch");root=node(intent.getJSONObject("root"),true);
                JSONArray data=intent.getJSONArray("entries"),outcomes=payload.getJSONArray("outcomes");if(data.length()<1||data.length()>10000||outcomes.length()!=data.length())throw new IOException("Delete outcome/entry count differs");
                List<Entry> all=new ArrayList<>();Set<String> paths=new HashSet<>(),uris=new HashSet<>();Map<String,Entry> byPath=new TreeMap<>();String prior="";
                for(int i=0;i<data.length();i++) {
                    JSONObject value=data.getJSONObject(i),result=outcomes.getJSONObject(i);exact(value,"path","role","node","parent","aliases","owners");exact(result,"status","errno","reason");String path=text(value,"path");FolderDeleteBindings.requirePath(path);if(path.equals(folder)||!DirectoryRenamePlan.within(folder,path)||!paths.add(path))throw new IOException("Invalid or duplicate delete target");
                    FolderDeletePlan.Role role=FolderDeletePlan.Role.valueOf(text(value,"role"));String order=role.ordinal()+":"+path;if(order.compareTo(prior)<=0)throw new IOException("Delete entries must be uniquely ordered, primary first");prior=order;
                    DirectoryRenamePlan.Node expected=node(value.getJSONObject("node"),false),parent=node(value.getJSONObject("parent"),true);
                    Set<String> aliases=new TreeSet<>();JSONArray names=value.getJSONArray("aliases");if(names.length()<1||names.length()>20000)throw new IOException("Delete alias bounds exceeded");for(int j=0;j<names.length();j++){Object alias=names.get(j);if(!(alias instanceof String))throw new IOException("Delete alias must be string");FolderDeletePatch.local((String)alias);if(!aliases.add((String)alias)||!uris.add((String)alias))throw new IOException("Delete alias belongs to multiple targets");if(((String)alias).startsWith("file:")&&!new java.net.URI((String)alias).getPath().equals(path))throw new IOException("Saved file alias has another path");}
                    if(!aliases.contains(DirectoryRenamePlan.fileUri(path)))throw new IOException("Canonical file identity missing from delete intent");
                    List<String> owners=new ArrayList<>();JSONArray dependencies=value.getJSONArray("owners");for(int j=0;j<dependencies.length();j++){Object owner=dependencies.get(j);if(!(owner instanceof String)||owners.contains(owner))throw new IOException("Duplicate/malformed selected owner");FolderDeleteBindings.requirePath((String)owner);owners.add((String)owner);}if(role==FolderDeletePlan.Role.VIDEO&&!owners.isEmpty()||role==FolderDeletePlan.Role.SUBTITLE&&owners.isEmpty())throw new IOException("Invalid sidecar dependency set");
                    Status status=Status.valueOf(text(result,"status"));if(status==Status.UNVERIFIED&&version!=2)throw new IOException("Unverified mutation requires physical evidence intent");long error=integer(result,"errno");String reason=text(result,"reason");if(error<0||error>Integer.MAX_VALUE||reason.length()>1024)throw new IOException("Invalid recorded delete result");if((status==Status.PENDING||status==Status.INFLIGHT||status==Status.REMOVED)&&error!=0)throw new IOException("Unexpected error for delete phase");
                    Entry entry=new Entry(path,role,expected,parent,aliases,owners,status,(int)error,reason);all.add(entry);byPath.put(path,entry);
                    if(phase!=Phase.FILES&&(status==Status.PENDING||status==Status.INFLIGHT||status==Status.CONFLICT||status==Status.UNVERIFIED))throw new IOException("Unresolved physical entry cannot reach repair phase");
                }
                for(Entry entry:all)for(String owner:entry.owners) {
                    Entry video=byPath.get(owner);if(video==null||video.role!=FolderDeletePlan.Role.VIDEO||!new File(owner).getParent().equals(new File(entry.path).getParent()))throw new IOException("Sidecar owner is not a selected same-parent primary");
                    if((entry.removed()||entry.status==Status.INFLIGHT||entry.status==Status.UNVERIFIED)&&!video.removed())throw new IOException("Sidecar mutation requires every primary owner removed");
                }
                entries=Collections.unmodifiableList(all);evidence=version==2?FolderDeleteEvidence.restore(intent.getJSONObject("evidence")):null;if(evidence!=null)evidence.requireRecord(this);outcomeFingerprint=hash(intentFingerprint+":"+outcomes.toString());this.encoded=encoded;
            }catch(JSONException|java.net.URISyntaxException|IllegalArgumentException invalid){throw new IOException("Malformed delete recovery record",invalid);}
        }
        public Set<String> removedUris(){Set<String> values=new TreeSet<>();for(Entry entry:entries)if(entry.removed())values.addAll(entry.aliases);return Collections.unmodifiableSet(values);}
        public Entry entry(String path)throws IOException{for(Entry e:entries)if(e.path.equals(path))return e;throw new IOException("Unknown delete target");}
    }
    private final DirectoryRenameJournal.Store store;private final Context context;
    public FolderDeleteJournal(Context context){this.context=context.getApplicationContext();store=new DirectoryRenameJournal.FileStore(defaultFile(this.context));}
    /** Explicit compare-and-commit store seam for fault tests; callers still own the common writer gate. */
    public FolderDeleteJournal(DirectoryRenameJournal.Store store){if(store==null)throw new IllegalArgumentException("Checked store required");this.store=store;context=null;}
    public Record load()throws IOException{synchronized(DirectoryRenameJournal.LOCK){String value=store.read();return value==null?null:new Record(value);}}
    private static void lock(){if(!Thread.holdsLock(DirectoryMutationGuard.FILE_ACTION_LOCK)||!Thread.holdsLock(DirectoryRenameJournal.LOCK))throw new IllegalStateException("File-action then writer lock required");}
    public Record prepare(FolderDeletePlan plan,FolderDeleteBindings bindings,DirectoryRenamePlan.FileSystem fs)throws IOException {
        return prepareInternal(plan,bindings,fs,null);
    }
    /** Physical-evidence intent; the observer is read-only and preparation authorizes no unlink by itself. */
    public Record prepare(FolderDeletePlan plan,FolderDeleteBindings bindings,FolderDeleteEvidence.Observer observer,FolderDeleteEvidence evidence)throws IOException {
        if(evidence==null)throw new IllegalArgumentException("Durable physical evidence required");
        evidence.requirePrepared(plan,bindings,observer);return prepareInternal(plan,bindings,observer,evidence);
    }
    private Record prepareInternal(FolderDeletePlan plan,FolderDeleteBindings bindings,DirectoryRenamePlan.FileSystem fs,FolderDeleteEvidence evidence)throws IOException {
        lock();DirectoryMutationGuard.requireNoSessions();bindings.requirePlan(plan);plan.revalidate(fs);
        if(load()!=null||context!=null&&new DirectoryMutationGuard(context).pending())throw new IOException("Existing physical recovery must finish first");
        if(context!=null) {
            android.content.SharedPreferences states=context.getSharedPreferences("media-state-v1",0),preferences=context.getSharedPreferences("player-preferences",0);
            if(!states.edit().commit()||!preferences.edit().commit())throw new IOException("Cannot drain saved metadata before delete intent");
            if(!DirectoryRenameInventory.collectForDeletion(plan.fingerprint,states.getAll(),preferences.getAll()).fingerprint.equals(bindings.inventory.fingerprint))throw new IOException("Saved identity confirmation changed before preparation");
            if(evidence!=null)FolderDeleteRepair.preflight(bindings.mediaAndSubtitleUris(),evidence.possibleBroken(),states.getAll(),preferences.getAll());
        }
        if(evidence!=null)evidence.requirePrepared(plan,bindings,(FolderDeleteEvidence.Observer)fs);
        try {
            JSONObject intent=new JSONObject().put("folder",plan.folder).put("allowedRoot",plan.allowedRoot).put("planFingerprint",plan.fingerprint).put("bindingFingerprint",bindings.fingerprint).put("historyGeneration",bindings.inventory.historyGeneration).put("root",node(plan.observation(plan.folder)));
            JSONArray entries=new JSONArray(),outcomes=new JSONArray();
            for(FolderDeletePlan.Entry entry:plan.entries) {
                entries.put(new JSONObject().put("path",entry.path).put("role",entry.role.name()).put("node",node(entry.observation)).put("parent",node(plan.observation(new File(entry.path).getParent()))).put("aliases",new JSONArray(bindings.aliases.get(entry.path))).put("owners",new JSONArray(entry.owners)));
                outcomes.put(new JSONObject().put("status",Status.PENDING.name()).put("errno",0).put("reason",""));
            }
            intent.put("entries",entries);if(evidence!=null)intent.put("evidence",evidence.json());Record record=record(new JSONObject().put("operationId",UUID.randomUUID().toString()).put("phase",Phase.FILES.name()).put("intent",intent).put("outcomes",outcomes),evidence==null?1:2);
            if(!store.replace(null,record.encoded))throw new IOException("Cannot commit physical delete intent; no deletion authorized");return record;
        }catch(JSONException invalid){throw new IOException("Cannot encode delete intent",invalid);}
    }
    public Record outcome(Record before,String path,Status next,int errno,String reason)throws IOException {
        lock();Record current=current(before);if(current.phase!=Phase.FILES)throw new IOException("Physical phase already closed");Entry old=current.entry(path);
        boolean allowed=old.status==Status.PENDING&&(next==Status.INFLIGHT||next==Status.KEPT||next==Status.CONFLICT)||old.status==Status.INFLIGHT&&(next==Status.REMOVED||next==Status.ABSENT||next==Status.KEPT||next==Status.CONFLICT||next==Status.UNVERIFIED)||old.status==Status.CONFLICT&&(next==Status.ABSENT||next==Status.KEPT);
        if(!allowed)throw new IOException("Refuse repeated or invalid physical transition");
        try{JSONObject payload=new JSONObject(current.payload.toString());int index=current.entries.indexOf(old);payload.getJSONArray("outcomes").put(index,new JSONObject().put("status",next.name()).put("errno",errno).put("reason",reason));return save(current,record(payload,current.version));}catch(JSONException invalid){throw new IOException("Cannot encode delete outcome",invalid);}
    }
    /** Resolve only never-admitted entries in one atomic commit after the caller's whole-file proof.
     * No physical work is authorized. Uncertain admitted outcomes must be resolved separately. */
    public Record keepPending(Record before,String reason)throws IOException {
        lock();Record current=current(before);
        if(current.phase!=Phase.FILES||current.evidence==null)throw new IOException("Version2 physical phase required for stopping");
        try {
            JSONObject payload=new JSONObject(current.payload.toString());JSONArray outcomes=payload.getJSONArray("outcomes");boolean changed=false;
            for(int i=0;i<current.entries.size();i++){
                Status status=current.entries.get(i).status;
                if(status==Status.INFLIGHT||status==Status.CONFLICT||status==Status.UNVERIFIED)throw new IOException("Uncertain admitted entry cannot be batched as kept");
                if(status==Status.PENDING){outcomes.put(i,new JSONObject().put("status",Status.KEPT.name()).put("errno",0).put("reason",reason));changed=true;}
            }
            if(!changed)throw new IOException("No unstarted entries to keep");
            return save(current,record(payload,current.version));
        }catch(JSONException invalid){throw new IOException("Cannot encode stopped delete outcomes",invalid);}
    }
    public Record phase(Record before,Phase next)throws IOException {
        lock();Record current=current(before);if(next.ordinal()!=current.phase.ordinal()+1)throw new IOException("Delete phase cannot be skipped or repeated");
        try{JSONObject payload=new JSONObject(current.payload.toString()).put("phase",next.name());return save(current,record(payload,current.version));}catch(JSONException invalid){throw new IOException("Cannot encode delete phase",invalid);}
    }
    /** A standalone AtomicFile .new never authorized storage; clear only that uncommitted private preparation. */
    public void discardUncommitted()throws IOException {
        lock();DirectoryMutationGuard.requireNoSessions();if(context==null)throw new IOException("Physical private store required");
        File base=defaultFile(context);for(File file:Arrays.asList(base,new File(base+".bak")))try{Os.lstat(file.getPath());throw new IOException("Committed delete intent must be recovered");}catch(ErrnoException missing){if(missing.errno!=OsConstants.ENOENT)throw new IOException("Cannot establish uncommitted intent",missing);}
        if(load()!=null||!store.replace(null,null))throw new IOException("Cannot discard uncommitted delete preparation");
    }
    public void complete(Record before)throws IOException{lock();Record current=current(before);if(current.phase!=Phase.COMPLETE)throw new IOException("Repair phase must finish before fence release");if(!store.replace(current.encoded,null))throw new IOException("Delete recovery record removal needs retry");}
    private Record current(Record expected)throws IOException{Record actual=load();if(expected==null||actual==null||!actual.encoded.equals(expected.encoded))throw new IOException("Delete operation changed; reread durable outcome");return actual;}
    private Record save(Record before,Record after)throws IOException{if(!store.replace(before.encoded,after.encoded))throw new IOException("Cannot commit delete outcome; retain intent and do not replay storage");return after;}
    private static Record record(JSONObject payload,int version)throws IOException,JSONException{String body=payload.toString();return new Record(new JSONObject().put("version",version).put("payload",body).put("sha256",hash(body)).toString());}
    static JSONObject node(DirectoryRenamePlan.Node node)throws JSONException {return new JSONObject().put("kind",node.kind.name()).put("device",node.device).put("inode",node.inode).put("size",node.size).put("mtime",node.modifiedSeconds).put("links",node.links).put("mode",node.mode).put("readable",node.readable).put("writable",node.writable).put("searchable",node.searchable);}
    static DirectoryRenamePlan.Node node(JSONObject value,boolean directory)throws IOException,JSONException {
        exact(value,"kind","device","inode","size","mtime","links","mode","readable","writable","searchable");DirectoryRenamePlan.Kind kind=DirectoryRenamePlan.Kind.valueOf(text(value,"kind"));long device=integer(value,"device"),inode=integer(value,"inode"),size=integer(value,"size"),links=integer(value,"links"),mode=integer(value,"mode");
        if(kind!=(directory?DirectoryRenamePlan.Kind.DIRECTORY:DirectoryRenamePlan.Kind.FILE)||device<0||inode<=0||size<0||links<1||!directory&&links!=1||mode<0||mode>Integer.MAX_VALUE)throw new IOException("Invalid physical delete object");
        for(String flag:Arrays.asList("readable","writable","searchable"))if(!(value.get(flag) instanceof Boolean))throw new IOException("Typed access flags required");
        return new DirectoryRenamePlan.Node(kind,device,inode,size,integer(value,"mtime"),links,(int)mode,value.getBoolean("readable"),value.getBoolean("writable"),value.getBoolean("searchable"));
    }
    static JSONObject json(String text)throws IOException,JSONException {
        if(text==null||text.length()>8*1024*1024)throw new IOException("Delete record exceeds bounds");bytes(text);boolean string=false,escape=false;int depth=0;
        for(int i=0;i<text.length();i++){char c=text.charAt(i);if(string){if(escape)escape=false;else if(c=='\\')escape=true;else if(c=='"')string=false;}else if(c=='"')string=true;else if(c=='{'||c=='['){if(++depth>32)throw new IOException("Delete record nesting exceeds bounds");}else if(c=='}'||c==']')depth--;}
        JSONObject value=new JSONObject(text);if(!value.toString().equals(text))throw new IOException("Noncanonical or duplicate-key delete encoding");return value;
    }
    static void exact(JSONObject object,String... keys)throws IOException {Set<String> actual=new HashSet<>();Iterator<String> it=object.keys();while(it.hasNext())actual.add(it.next());if(!actual.equals(new HashSet<>(Arrays.asList(keys))))throw new IOException("Unknown or missing delete fields");}
    static String text(JSONObject object,String key)throws JSONException,IOException{Object value=object.get(key);if(!(value instanceof String))throw new IOException("String field required");return (String)value;}
    static long integer(JSONObject object,String key)throws JSONException,IOException{Object value=object.get(key);if(!(value instanceof Integer||value instanceof Long))throw new IOException("Integer field required");return ((Number)value).longValue();}
    static String digest(JSONObject object,String key)throws JSONException,IOException{String value=text(object,key);if(!value.matches("[0-9a-f]{64}"))throw new IOException("Invalid delete fingerprint");return value;}
    private static byte[] bytes(String text)throws IOException{try{ByteBuffer b=StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT).encode(CharBuffer.wrap(text));if(b.remaining()>8*1024*1024)throw new IOException("Delete record byte budget exceeded");byte[] out=new byte[b.remaining()];b.get(out);return out;}catch(CharacterCodingException invalid){throw new IOException("Malformed delete record Unicode",invalid);}}
    static String hash(String text)throws IOException{try{StringBuilder h=new StringBuilder();for(byte b:MessageDigest.getInstance("SHA-256").digest(bytes(text)))h.append(String.format(Locale.US,"%02x",b&255));return h.toString();}catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}}
}
