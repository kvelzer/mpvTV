// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.json.*;

/**
 * Separate pre-physical record, not a Rename executor. No state/history replay or file mutation.
 * A future coordinator must connect writer/session fencing before using it to authorize storage.
 */
public final class DirectoryRenameJournal {
    /** Single-process ordering only. No multiprocess SharedPreferences guarantee is implied. */
    public static final Object LOCK=new Object();
    static File defaultFile(Context context){return new File(context.getFilesDir(),"directory-operation-v1.json");}
    public enum Phase { PREPARED, MOVED, STATE_APPLIED, METADATA_APPLIED, INDEX_REPAIRED }
    public enum Location { UNCHANGED, MOVED, UNRESOLVED }
    public interface Store {
        String read() throws IOException;
        /** Atomic same-process compare-and-commit. False must never authorize physical mutation. */
        boolean replace(String expected,String replacement) throws IOException;
    }
    public interface Observer extends DirectoryRenamePlan.FileSystem {
        /** Null only for ENOENT; permission/inspection errors must throw. */
        DirectoryRenamePlan.Node find(String path) throws IOException;
    }
    public static final class AndroidObserver implements Observer {
        private final AndroidDirectoryFileSystem fs=new AndroidDirectoryFileSystem();
        @Override public DirectoryRenamePlan.Node lstat(String path)throws IOException{return fs.lstat(path);}
        @Override public String canonical(String path)throws IOException{return fs.canonical(path);}
        @Override public List<String> children(String path)throws IOException{return fs.children(path);}
        @Override public void checkCaseTargetAbsent(String path) throws IOException { fs.checkCaseTargetAbsent(path); }
        @Override public DirectoryRenamePlan.Node find(String path)throws IOException {
            try{return fs.lstat(path);}catch(IOException failure) {
                if(failure.getCause() instanceof ErrnoException && ((ErrnoException)failure.getCause()).errno==OsConstants.ENOENT)return null;
                throw failure;
            }
        }
    }
    /** Raw checked file, separate from preferences that Clear history can edit/reset. */
    public static final class FileStore implements Store {
        private final AtomicFile file;
        public FileStore(Context context){this(defaultFile(context));}
        public FileStore(File path){if(path==null || !path.isAbsolute())throw new IllegalArgumentException("Absolute journal file required");file=new AtomicFile(path);}
        @Override public String read()throws IOException {
            synchronized(LOCK) {
                try(FileInputStream in=file.openRead()) {
                    ByteArrayOutputStream bytes=new ByteArrayOutputStream();byte[] buffer=new byte[8192];int n;
                    while((n=in.read(buffer))!=-1) {
                        if(bytes.size()>8*1024*1024-n)throw new IOException("Directory operation file exceeds bounds");
                        bytes.write(buffer,0,n);
                    }
                    return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
                }catch(FileNotFoundException absent) {
                    File parent=file.getBaseFile().getParentFile();
                    if(parent==null || !parent.isDirectory() || !parent.canRead() || !parent.canExecute())throw absent;
                    for(File candidate:Arrays.asList(file.getBaseFile(),new File(file.getBaseFile().getPath()+".bak"))) {
                        try{Os.lstat(candidate.getPath());throw absent;}
                        catch(ErrnoException error){if(error.errno!=OsConstants.ENOENT)throw new IOException("Journal absence cannot be established",error);}
                    }
                    return null;
                }
            }
        }
        @Override public boolean replace(String expected,String replacement)throws IOException {
            synchronized(LOCK) {
                if(!Objects.equals(expected,read()))return false;
                DirectoryMutationGuard.changed(file.getBaseFile());FileOutputStream out=null;
                try {
                    if(replacement==null){file.delete();return read()==null;}
                    out=file.startWrite();out.write(replacement.getBytes(StandardCharsets.UTF_8));out.getFD().sync();
                    file.finishWrite(out);out=null;
                    // AtomicFile logs some finish failures; raw-file readback must still agree.
                    return replacement.equals(read());
                }catch(IOException failure){if(out!=null)file.failWrite(out);throw failure;}
                finally{DirectoryMutationGuard.changed(file.getBaseFile());}
            }
        }
    }
    public static final class Record {
        public final String operationId,source,destination,parent,planFingerprint,metadataFingerprint;
        public final Phase phase;
        public final int version;
        /** Null for legacy records; never fabricate missing catalog evidence. */
        public final DirectoryRenameCatalog catalog;
        public final long historyGeneration,parentDevice,parentInode,sourceDevice,sourceInode;
        public final Map<String,String> identityMoves,indexedPathsAfter;
        public final Set<String> fencedUris;
        public final Map<String,Object> pathBefore,pathAfter;
        private final String encoded,intent;
        private final List<Observed> manifest;
        private Record(String encoded)throws IOException {
            try {
                if(encoded.length()>8*1024*1024 || encoded.getBytes(StandardCharsets.UTF_8).length>8*1024*1024)throw new IOException("Directory operation record exceeds bounds");
                JSONObject outer=new JSONObject(encoded);
                exact(outer,"version","operationId","phase","intent","sha256");
                long schema=integer(outer,"version");
                if(schema!=1&&schema!=2)throw new IOException("Unsupported directory operation version");version=(int)schema;
                operationId=string(outer,"operationId");
                if(!UUID.fromString(operationId).toString().equals(operationId))throw new IOException("Malformed operation ID");
                phase=Phase.valueOf(string(outer,"phase"));intent=string(outer,"intent");
                if(!checksum(version,operationId,phase,intent).equals(string(outer,"sha256")))throw new IOException("Directory operation checksum mismatch");
                JSONObject data=new JSONObject(intent);
                Set<String> expected=new HashSet<>(Arrays.asList("source","destination","parent","parentDevice","parentInode","planFingerprint","metadataFingerprint","historyGeneration","manifest","moves","fenced","indexedPathsAfter","pathBefore","pathAfter"));
                if(version==2)expected.add("catalog");exact(data,expected.toArray(new String[0]));
                source=string(data,"source");destination=string(data,"destination");parent=string(data,"parent");
                path(source);path(destination);path(parent);
                if(source.equals("/") || destination.equals("/") || source.equals(destination)
                    || !parent.equals(new java.io.File(source).getParent()) || !parent.equals(new java.io.File(destination).getParent()))throw new IOException("Invalid sibling directory intent");
                parentDevice=integer(data,"parentDevice");parentInode=integer(data,"parentInode");
                historyGeneration=integer(data,"historyGeneration");if(historyGeneration<0 || historyGeneration==Long.MAX_VALUE)throw new IOException("Invalid history epoch");
                planFingerprint=string(data,"planFingerprint");metadataFingerprint=string(data,"metadataFingerprint");
                if(!planFingerprint.matches("[0-9a-f]{64}") || !metadataFingerprint.matches("[0-9a-f]{64}"))throw new IOException("Invalid preparation digest");
                JSONArray values=data.getJSONArray("manifest");if(values.length()<1 || values.length()>10000)throw new IOException("Invalid manifest count");
                List<Observed> observations=new ArrayList<>();Map<String,DirectoryRenamePlan.Kind> seen=new HashMap<>();Set<String> objects=new HashSet<>();
                for(int i=0;i<values.length();i++) {
                    JSONArray value=values.getJSONArray(i);if(value.length()!=11)throw new IOException("Invalid manifest observation");
                    String relative=typedString(value.get(0));
                    if(i==0 ? !relative.isEmpty() : relative.isEmpty())throw new IOException("Invalid root/descendant observation");
                    if(!relative.isEmpty()){path("/"+relative);if(relative.split("/").length>64)throw new IOException("Manifest depth exceeds bounds");}
                    DirectoryRenamePlan.Kind kind=DirectoryRenamePlan.Kind.valueOf(typedString(value.get(1)));
                    if(kind!=DirectoryRenamePlan.Kind.DIRECTORY && kind!=DirectoryRenamePlan.Kind.FILE || i==0 && kind!=DirectoryRenamePlan.Kind.DIRECTORY)throw new IOException("Unsupported manifest object");
                    DirectoryRenamePlan.Node node=new DirectoryRenamePlan.Node(kind,longValue(value.get(2)),longValue(value.get(3)),longValue(value.get(4)),longValue(value.get(5)),longValue(value.get(6)),checkedInt(value.get(7)),bool(value.get(8)),bool(value.get(9)),bool(value.get(10)));
                    if(node.device!=parentDevice || kind==DirectoryRenamePlan.Kind.FILE && node.links!=1 || !node.readable || kind==DirectoryRenamePlan.Kind.DIRECTORY && !node.searchable)throw new IOException("Unsupported manifest identity/access");
                    if(seen.put(relative,kind)!=null || !objects.add(node.device+":"+node.inode))throw new IOException("Duplicate manifest identity");
                    if(!relative.isEmpty()) {
                        int slash=relative.lastIndexOf('/');String parentRelative=slash<0?"":relative.substring(0,slash);
                        if(seen.get(parentRelative)!=DirectoryRenamePlan.Kind.DIRECTORY)throw new IOException("Manifest parent missing or not a directory");
                    }
                    observations.add(new Observed(relative,node));
                }
                manifest=Collections.unmodifiableList(observations);sourceDevice=manifest.get(0).node.device;sourceInode=manifest.get(0).node.inode;
                identityMoves=strings(data.getJSONObject("moves"));indexedPathsAfter=strings(data.getJSONObject("indexedPathsAfter"));
                Set<String> fence=new TreeSet<>();JSONArray array=data.getJSONArray("fenced");for(int i=0;i<array.length();i++)fence.add(typedString(array.get(i)));fencedUris=Collections.unmodifiableSet(fence);
                pathBefore=paths(data.getJSONObject("pathBefore"));pathAfter=paths(data.getJSONObject("pathAfter"));
                if(!pathBefore.keySet().equals(pathAfter.keySet()))throw new IOException("Path preference before/after scope differs");
                catalog=version==1?null:decodeCatalog(data.getJSONObject("catalog"),source,destination,planFingerprint,manifest);
                if(catalog!=null)for(Map.Entry<String,String> indexed:indexedPathsAfter.entrySet()) {
                    String before=catalog.indexedLocations.get(indexed.getKey());
                    if(before==null||!DirectoryRenamePlan.within(source,before)||!indexed.getValue().equals(destination+before.substring(source.length()))
                            ||!indexed.getKey().equals(identityMoves.get(indexed.getKey())))
                        throw new IOException("Indexed metadata intent lacks matching captured catalog alias");
                }
                this.encoded=encoded;
            }catch(JSONException | IllegalArgumentException invalid){throw new IOException("Malformed directory operation record",invalid);}
        }
    }
    private static final class Observed {
        final String relative;final DirectoryRenamePlan.Node node;
        Observed(String relative,DirectoryRenamePlan.Node node){this.relative=relative;this.node=node;}
    }
    public static final class Recovery {
        public final Location location;public final Phase phase;public final String reason;
        private Recovery(Location location,Phase phase,String reason){this.location=location;this.phase=phase;this.reason=reason;}
    }
    private final Store store;
    public DirectoryRenameJournal(Store store){if(store==null)throw new IllegalArgumentException("Journal store required");this.store=store;}
    public Record load()throws IOException {synchronized(LOCK){String encoded=store.read();return encoded==null?null:new Record(encoded);}}

    /**
     * Persist before any future storage call. This alone does NOT fence existing app writers/sessions.
     * A false commit/readback or any exception must prevent the caller invoking storage.
     */
    public Record prepare(DirectoryRenamePlan plan,DirectoryRenameMetadata metadata,Observer fs,
                          Map<String,?> states,Map<String,?> preferences,Map<String,String> indexedLocations)throws IOException {
        synchronized(LOCK) {
            DirectoryMutationGuard.requireNoSessions();
            plan.revalidate(fs);
            return prepareValidatedTree(plan,metadata,states,preferences,indexedLocations);
        }
    }
    /** Only the gate-owning core coordinator may skip its already completed physical observation. */
    Record prepareValidatedTree(DirectoryRenamePlan plan,DirectoryRenameMetadata metadata,
                          Map<String,?> states,Map<String,?> preferences,Map<String,String> indexedLocations)throws IOException {
        return prepareValidatedTree(plan,metadata,states,preferences,indexedLocations,null);
    }
    Record prepareValidatedTree(DirectoryRenamePlan plan,DirectoryRenameMetadata metadata,
            Map<String,?> states,Map<String,?> preferences,Map<String,String> indexedLocations,
            DirectoryRenameCatalog catalog)throws IOException {
        if(!Thread.holdsLock(LOCK))throw new IllegalStateException("Directory gate required");
        synchronized(LOCK) {
            DirectoryMutationGuard.requireNoSessions();
            if(load()!=null)throw new IOException("Directory operation already needs recovery");
            if(!metadata.planFingerprint.equals(plan.fingerprint) || !metadata.opaqueUris.isEmpty())throw new IOException("Mismatched or unresolved preparation");
            metadata.requireCatalog(catalog);
            metadata.revalidate(plan,states,preferences,indexedLocations);
            if(catalog!=null) {
                catalog.requirePlan(plan);
                for(Map.Entry<String,String> indexed:indexedLocations.entrySet())
                    if(!indexed.getValue().equals(catalog.indexedLocations.get(indexed.getKey())))
                        throw new IOException("Metadata observation is not backed by captured catalog identity");
            }
            try {
                JSONObject data=new JSONObject().put("source",plan.source).put("destination",plan.destination).put("parent",plan.parent)
                    .put("parentDevice",plan.parentIdentity.device).put("parentInode",plan.parentIdentity.inode)
                    .put("planFingerprint",plan.fingerprint).put("metadataFingerprint",metadata.fingerprint).put("historyGeneration",metadata.historyGeneration);
                JSONArray manifest=new JSONArray();for(DirectoryRenamePlan.Entry entry:plan.entries) {
                    DirectoryRenamePlan.Node n=entry.node;
                    manifest.put(new JSONArray().put(entry.relativePath).put(n.kind.name()).put(n.device).put(n.inode).put(n.size).put(n.modifiedSeconds).put(n.links).put(n.mode).put(n.readable).put(n.writable).put(n.searchable));
                }
                JSONObject before=new JSONObject();for(String key:metadata.pathChanges.keySet())before.put(key,jsonValue(preferences.get(key)));
                JSONObject after=new JSONObject();for(Map.Entry<String,Object> entry:metadata.pathChanges.entrySet())after.put(entry.getKey(),jsonValue(entry.getValue()));
                data.put("manifest",manifest).put("moves",new JSONObject(metadata.identityMoves)).put("fenced",new JSONArray(new TreeSet<>(metadata.fencedUris)))
                    .put("indexedPathsAfter",new JSONObject(metadata.indexedPathsAfter)).put("pathBefore",before).put("pathAfter",after);
                if(catalog!=null)data.put("catalog",encodeCatalog(catalog));
                Record record=encode(catalog==null?1:2,UUID.randomUUID().toString(),Phase.PREPARED,data.toString());
                persist(null,record);return record;
            }catch(JSONException invalid){throw new IOException("Cannot encode prepared directory operation",invalid);}
        }
    }
    public Recovery assess(Record record,Observer fs) {
        try {
            DirectoryRenamePlan.Node parent=fs.find(record.parent);
            if(parent==null || parent.kind!=DirectoryRenamePlan.Kind.DIRECTORY || parent.device!=record.parentDevice || parent.inode!=record.parentInode || !record.parent.equals(fs.canonical(record.parent)))
                return new Recovery(Location.UNRESOLVED,record.phase,"Parent identity/path unavailable or changed");
            DirectoryRenamePlan.Node old=fs.find(record.source),next=fs.find(record.destination);
            if(old!=null && next==null && record.phase==Phase.PREPARED && matches(record,record.source,fs))
                return new Recovery(Location.UNCHANGED,record.phase,"Prepared source remains verified; abort is available");
            if(old==null && next!=null && matches(record,record.destination,fs))
                return new Recovery(Location.MOVED,record.phase,"Destination manifest verified; continue recorded repair phase");
            return new Recovery(Location.UNRESOLVED,record.phase,"Both/neither roots, unexpected object or changed manifest; retain recovery");
        }catch(IOException | IllegalArgumentException invalid){return new Recovery(Location.UNRESOLVED,record.phase,"Filesystem inspection refused; retain recovery");}
    }
    /** Caller acknowledges a completed repair phase; this method performs no repair itself. */
    public Record acknowledge(Record expected,Phase next,Observer fs)throws IOException {
        synchronized(LOCK) {
            requireCurrent(expected);
            if(next==null || next.ordinal()!=expected.phase.ordinal()+1)throw new IOException("Invalid directory operation phase transition");
            if(assess(expected,fs).location!=Location.MOVED)throw new IOException("Moved destination not verified");
            Record updated=encode(expected.version,expected.operationId,next,expected.intent);persist(expected,updated);return updated;
        }
    }
    public void abortPrepared(Record expected,Observer fs)throws IOException {
        synchronized(LOCK) {
            requireCurrent(expected);
            if(expected.phase!=Phase.PREPARED || assess(expected,fs).location!=Location.UNCHANGED)throw new IOException("Prepared operation cannot be safely aborted");
            persist(expected,null);
        }
    }
    public void complete(Record expected,Observer fs)throws IOException {
        synchronized(LOCK) {
            requireCurrent(expected);
            if(expected.phase!=Phase.INDEX_REPAIRED || assess(expected,fs).location!=Location.MOVED)throw new IOException("Directory repair not complete or destination unverified");
            persist(expected,null);
        }
    }
    private void requireCurrent(Record expected)throws IOException {
        if(expected==null || !expected.encoded.equals(store.read()))throw new IOException("Directory operation record is stale");
    }
    private void persist(Record expected,Record replacement)throws IOException {
        String before=expected==null?null:expected.encoded,after=replacement==null?null:replacement.encoded;
        if(!store.replace(before,after))throw new IOException("Directory operation commit refused; storage must not proceed");
        if(!Objects.equals(after,store.read()))throw new IOException("Directory operation readback differs; retain recovery");
    }
    private static String checksum(int version,String id,Phase phase,String intent) {
        return digest((version==1?"":"2\n")+id+"\n"+phase.name()+"\n"+intent);
    }
    private static Record encode(int version,String id,Phase phase,String intent)throws IOException {
        try{return new Record(new JSONObject().put("version",version).put("operationId",id).put("phase",phase.name()).put("intent",intent)
            .put("sha256",checksum(version,id,phase,intent)).toString());}catch(JSONException invalid){throw new IOException("Cannot encode directory operation",invalid);}
    }
    private static JSONObject encodeCatalog(DirectoryRenameCatalog catalog)throws JSONException {
        JSONArray rows=new JSONArray();for(DirectoryRenameCatalog.Row row:new TreeMap<>(catalog.recordedRows()).values())rows.put(encodeRow(row));
        JSONObject identities=new JSONObject();for(Map.Entry<String,DirectoryRenameCatalog.Row> entry:new TreeMap<>(catalog.recordedIdentities()).entrySet())identities.put(entry.getKey(),encodeRow(entry.getValue()));
        return new JSONObject().put("version",1).put("rows",rows).put("identities",identities);
    }
    private static JSONArray encodeRow(DirectoryRenameCatalog.Row row) {
        return new JSONArray().put(row.id).put(row.path).put(row.size).put(row.mediaType).put(row.pending).put(row.trashed);
    }
    private static DirectoryRenameCatalog.Row decodeRow(JSONArray row)throws IOException,JSONException {
        if(row.length()!=6)throw new IOException("Malformed catalog row schema");
        return new DirectoryRenameCatalog.Row(longValue(row.get(0)),typedString(row.get(1)),longValue(row.get(2)),checkedInt(row.get(3)),bool(row.get(4)),bool(row.get(5)));
    }
    private static DirectoryRenameCatalog decodeCatalog(JSONObject data,String source,String destination,String fingerprint,List<Observed> observations)throws IOException,JSONException {
        exact(data,"version","rows","identities");if(integer(data,"version")!=1)throw new IOException("Unsupported catalog version");
        JSONArray rows=data.getJSONArray("rows");JSONObject identities=data.getJSONObject("identities");
        if(rows.length()>DirectoryRenameCatalog.MAX_ROWS||identities.length()>DirectoryRenameCatalog.MAX_ROWS)throw new IOException("Catalog observation budget exceeded");
        List<DirectoryRenameCatalog.Row> decoded=new ArrayList<>();for(int i=0;i<rows.length();i++)decoded.add(decodeRow(rows.getJSONArray(i)));
        Map<String,DirectoryRenameCatalog.Row> aliases=new LinkedHashMap<>();Iterator<String> keys=identities.keys();
        while(keys.hasNext()){String key=keys.next();aliases.put(key,decodeRow(identities.getJSONArray(key)));}
        Map<String,DirectoryRenamePlan.Node> manifest=new LinkedHashMap<>();for(Observed entry:observations)manifest.put(entry.relative,entry.node);
        return DirectoryRenameCatalog.restore(source,destination,fingerprint,manifest,decoded,aliases);
    }
    /** Read-only recovery inspection; neither acknowledges INDEX nor removes the fence. */
    public void verifyCatalogMoved(Record expected,Observer fs,DirectoryRenameCatalog.Reader reader)throws IOException {
        if(Thread.holdsLock(LOCK)&&!Thread.holdsLock(DirectoryMutationGuard.FILE_ACTION_LOCK))
            throw new IllegalStateException("Acquire file-action lock before directory writer gate");
        synchronized(DirectoryMutationGuard.FILE_ACTION_LOCK){synchronized(LOCK){
            requireCurrent(expected);DirectoryMutationGuard.requireNoSessions();
            if(expected.catalog==null)throw new IOException("Legacy record has no captured catalog; retain recovery");
            if(assess(expected,fs).location!=Location.MOVED)throw new IOException("Moved manifest is not verified; retain recovery");
            expected.catalog.verifyMoved(reader);
            requireCurrent(expected);
            if(assess(expected,fs).location!=Location.MOVED)throw new IOException("Moved manifest changed during catalog observation");
        }}
    }
    private static boolean matches(Record record,String root,Observer fs)throws IOException {
        Map<String,List<String>> children=new TreeMap<>();
        for(Observed entry:record.manifest) {
            if(entry.node.kind==DirectoryRenamePlan.Kind.DIRECTORY)children.put(entry.relative,new ArrayList<String>());
            if(!entry.relative.isEmpty()) {
                int slash=entry.relative.lastIndexOf('/');String parent=slash<0?"":entry.relative.substring(0,slash),name=entry.relative.substring(slash+1);
                children.get(parent).add(name);
            }
            DirectoryRenamePlan.Node actual=fs.find(entry.relative.isEmpty()?root:root+"/"+entry.relative),n=entry.node;
            if(actual==null || !n.sameObject(actual) || n.mode!=actual.mode || n.size!=actual.size || n.modifiedSeconds!=actual.modifiedSeconds
                    || n.links!=actual.links || n.readable!=actual.readable || n.writable!=actual.writable || n.searchable!=actual.searchable)return false;
        }
        for(Map.Entry<String,List<String>> entry:children.entrySet()) {
            List<String> actual=fs.children(entry.getKey().isEmpty()?root:root+"/"+entry.getKey());
            if(actual==null)return false;actual=new ArrayList<>(actual);Collections.sort(actual);Collections.sort(entry.getValue());if(!actual.equals(entry.getValue()))return false;
        }
        return true;
    }
    private static Map<String,String> strings(JSONObject object)throws JSONException,IOException {
        Map<String,String> values=new TreeMap<>();Iterator<String> keys=object.keys();while(keys.hasNext()){String key=keys.next();values.put(key,string(object,key));}return Collections.unmodifiableMap(values);
    }
    private static Object jsonValue(Object value)throws IOException {
        if(value instanceof String)return value;
        if(value instanceof Set){TreeSet<String> sorted=new TreeSet<>();for(Object item:(Set<?>)value)sorted.add(typedString(item));return new JSONArray(sorted);}
        throw new IOException("Unknown path preference type");
    }
    private static Map<String,Object> paths(JSONObject object)throws JSONException,IOException {
        Map<String,Object> values=new TreeMap<>();Iterator<String> keys=object.keys();while(keys.hasNext()) {
            String key=keys.next();Object value=object.get(key);
            if(key.equals("subtitle_folder"))values.put(key,typedString(value));
            else if(key.equals("excluded_paths") && value instanceof JSONArray) {
                Set<String> set=new TreeSet<>();JSONArray array=(JSONArray)value;for(int i=0;i<array.length();i++)set.add(typedString(array.get(i)));values.put(key,Collections.unmodifiableSet(set));
            }else throw new IOException("Unknown path preference key/type");
        }return Collections.unmodifiableMap(values);
    }
    private static void exact(JSONObject data,String...fields)throws IOException {
        Set<String> actual=new HashSet<>();Iterator<String> keys=data.keys();while(keys.hasNext())actual.add(keys.next());
        if(!actual.equals(new HashSet<>(Arrays.asList(fields))))throw new IOException("Unexpected directory operation schema");
    }
    private static long integer(JSONObject data,String key)throws JSONException,IOException{return longValue(data.get(key));}
    private static long longValue(Object value)throws IOException {if(!(value instanceof Long || value instanceof Integer))throw new IOException("Integer journal value required");return ((Number)value).longValue();}
    private static int checkedInt(Object value)throws IOException{long n=longValue(value);if(n<Integer.MIN_VALUE || n>Integer.MAX_VALUE)throw new IOException("Integer out of range");return (int)n;}
    private static boolean bool(Object value)throws IOException{if(!(value instanceof Boolean))throw new IOException("Boolean journal value required");return (Boolean)value;}
    private static String string(JSONObject data,String key)throws JSONException,IOException{return typedString(data.get(key));}
    private static String typedString(Object value)throws IOException{if(!(value instanceof String))throw new IOException("String journal value required");return (String)value;}
    private static void path(String value)throws IOException {
        if(value==null || !value.startsWith("/") || value.indexOf('\0')>=0 || value.indexOf('\\')>=0 || value.contains("//") || value.length()>1 && value.endsWith("/"))throw new IOException("Invalid journal path");
        if(!value.equals("/"))for(String part:value.substring(1).split("/",-1))if(part.isEmpty() || part.equals(".") || part.equals(".."))throw new IOException("Invalid journal path component");
    }
    private static String digest(String text) {
        try{StringBuilder value=new StringBuilder();for(byte b:MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)))value.append(String.format(Locale.ROOT,"%02x",b&255));return value.toString();}
        catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
}
