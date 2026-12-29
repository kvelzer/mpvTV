// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.json.*;

/** Real same-process batch repair after a verified physical directory move. No storage/index mutation. */
public final class DirectoryRenameRepair {
    private final SharedPreferences states,preferences;
    private final DirectoryRenameJournal journal;
    private final DirectoryRenameJournal.Observer fs;
    public DirectoryRenameRepair(Context context,DirectoryRenameJournal.Observer fs) {
        if(fs==null)throw new IllegalArgumentException("Filesystem observer required");
        states=context.getSharedPreferences("media-state-v1",Context.MODE_PRIVATE);
        preferences=context.getSharedPreferences("player-preferences",Context.MODE_PRIVATE);
        journal=new DirectoryRenameJournal(new DirectoryRenameJournal.FileStore(context));this.fs=fs;
    }
    /** Commit every affected state/reference/generation once, then acknowledge the durable phase. */
    public DirectoryRenameJournal.Record repairState(String operationId)throws IOException {
        lockOrder();synchronized(DirectoryMutationGuard.FILE_ACTION_LOCK){synchronized(DirectoryRenameJournal.LOCK){
            return state(current(operationId));
        }}
    }
    /** Repair state first, then current history/titles and compare-and-set path preferences. */
    public DirectoryRenameJournal.Record repairMetadata(String operationId)throws IOException {
        lockOrder();synchronized(DirectoryMutationGuard.FILE_ACTION_LOCK){synchronized(DirectoryRenameJournal.LOCK){
            DirectoryRenameJournal.Record record=state(current(operationId));
            metadata(record);
            return record.phase==DirectoryRenameJournal.Phase.STATE_APPLIED
                ?journal.acknowledge(record,DirectoryRenameJournal.Phase.METADATA_APPLIED,fs):record;
        }}
    }
    private static void lockOrder() {
        if(Thread.holdsLock(DirectoryRenameJournal.LOCK)&&!Thread.holdsLock(DirectoryMutationGuard.FILE_ACTION_LOCK))
            throw new IllegalStateException("Acquire file-action lock before directory writer gate");
    }
    private DirectoryRenameJournal.Record current(String operationId)throws IOException {
        DirectoryMutationGuard.requireNoSessions();
        DirectoryRenameJournal.Record record=journal.load();
        if(record==null || !record.operationId.equals(operationId) || record.phase.ordinal()<DirectoryRenameJournal.Phase.MOVED.ordinal())
            throw new IOException("Matching moved operation required for metadata repair");
        if(journal.assess(record,fs).location!=DirectoryRenameJournal.Location.MOVED)
            throw new IOException("Moved directory manifest is not verified; retain recovery");
        return record;
    }
    private static String receiptKey(String kind,DirectoryRenameJournal.Record record){return "directory-repair-"+kind+":"+record.operationId;}
    private long epoch(DirectoryRenameJournal.Record record)throws IOException {
        long epoch=number(states.getAll(),"history-generation",0);
        if(epoch<record.historyGeneration || epoch==Long.MAX_VALUE)throw new IOException("Current history epoch is inconsistent");
        return epoch;
    }
    private DirectoryRenameJournal.Record state(DirectoryRenameJournal.Record record)throws IOException {
        long epoch=epoch(record);String key=receiptKey("state",record);Map<String,?> values=states.getAll();
        Receipt previous=receipt(values,key,record,"state");
        if(record.phase.ordinal()>=DirectoryRenameJournal.Phase.STATE_APPLIED.ordinal() && previous==null)
            throw new IOException("State phase has no atomic repair receipt; retain recovery");
        Map<String,Object> patch;
        if(previous!=null && previous.epoch==epoch) {
            previous.verify(values);patch=Collections.emptyMap();
            if(record.phase.ordinal()>=DirectoryRenameJournal.Phase.STATE_APPLIED.ordinal())return record;
        } else {
            if(previous!=null && previous.epoch>epoch)throw new IOException("Repair receipt is from a newer history epoch");
            patch=statePatch(record,values);
        }
        persist(states,patch,key,record,"state",epoch,previous!=null&&previous.epoch==epoch?previous.hashes:null);
        return record.phase==DirectoryRenameJournal.Phase.MOVED
            ?journal.acknowledge(record,DirectoryRenameJournal.Phase.STATE_APPLIED,fs):record;
    }
    private static Map<String,Object> statePatch(DirectoryRenameJournal.Record record,Map<String,?> values)throws IOException {
        if(values.size()>20000)throw new IOException("State repair exceeds entry budget");
        Map<String,Object> patch=new LinkedHashMap<>();Set<String> invalidated=new TreeSet<>(record.fencedUris);
        invalidated.addAll(record.identityMoves.keySet());invalidated.addAll(record.identityMoves.values());
        try {
            for(Map.Entry<String,?> entry:values.entrySet()) {
                if(entry.getKey().startsWith("pending-migration:"))throw new IOException("Unexpected older metadata migration");
                if(!entry.getKey().startsWith("uri:"))continue;
                String source=entry.getKey().substring(4),destination=mapped(source,record.identityMoves);
                if(!(entry.getValue() instanceof String))throw new IOException("Malformed saved snapshot");
                JSONObject data=new JSONObject((String)entry.getValue());
                Set<String> references=new HashSet<>();DirectoryRenameMetadata.validateSnapshot(data,references);
                boolean affectedReference=false;for(String reference:references)if(!reference.equals(mapped(reference,record.identityMoves)))affectedReference=true;
                boolean changed=affectedReference&&PlaybackStateStore.rewriteReferences(data,record.identityMoves);
                if(!source.equals(destination)) {
                    if(values.containsKey("uri:"+destination))throw new IOException("Destination state already exists; retain both snapshots");
                    patch.put(entry.getKey(),null);changed=true;
                    data.put("expiresMs",0); // This domain maps local files and verified stable indexed identities only.
                }
                if(changed){patch.put("uri:"+destination,data.toString());invalidated.add(source);invalidated.add(destination);}
            }
            for(String uri:invalidated) {
                String generation="uri-generation:"+uri;long before=number(values,generation,0);
                if(before<0 || before==Long.MAX_VALUE)throw new IOException("Identity generation cannot advance");
                patch.put(generation,before+1);
                // Include unchanged/absent affected bodies in the atomic receipt's readback scope.
                String body="uri:"+uri;if(!patch.containsKey(body))patch.put(body,values.get(body));
            }
            return patch;
        }catch(JSONException invalid){throw new IOException("Saved snapshot cannot be repaired",invalid);}
    }
    private void metadata(DirectoryRenameJournal.Record record)throws IOException {
        long epoch=epoch(record);String key=receiptKey("metadata",record);Map<String,?> values=preferences.getAll();
        Receipt previous=receipt(values,key,record,"metadata");
        if(record.phase.ordinal()>=DirectoryRenameJournal.Phase.METADATA_APPLIED.ordinal() && previous==null)
            throw new IOException("Metadata phase has no atomic repair receipt; retain recovery");
        boolean sameEpoch=previous!=null&&previous.epoch==epoch;
        if(sameEpoch)previous.verify(values);
        if(previous!=null&&previous.epoch>epoch)throw new IOException("Metadata receipt is from a newer history epoch");
        // History is shared with allowed unrelated writers. Recompute from current values,
        // rather than freezing a whole recent-list/last selection in the durable receipt.
        Map<String,Object> patch=metadataPatch(record,values,epoch);
        Iterator<Map.Entry<String,Object>> changes=patch.entrySet().iterator();
        while(changes.hasNext()){Map.Entry<String,Object> change=changes.next();if(Objects.equals(values.get(change.getKey()),change.getValue()))changes.remove();}
        if(sameEpoch&&patch.isEmpty()&&record.phase.ordinal()>=DirectoryRenameJournal.Phase.METADATA_APPLIED.ordinal())return;
        persist(preferences,patch,key,record,"metadata",epoch,sameEpoch?previous.hashes:null);
    }
    private static Map<String,Object> metadataPatch(DirectoryRenameJournal.Record record,Map<String,?> values,long epoch)throws IOException {
        if(values.size()>20000)throw new IOException("Metadata repair exceeds entry budget");
        Map<String,Object> patch=new LinkedHashMap<>();
        try {
            for(String history:Arrays.asList("recent_media","url_history"))if(values.containsKey(history)) {
                JSONArray before=new JSONArray(string(values.get(history))),after=new JSONArray();boolean changed=false;
                for(int i=0;i<before.length();i++) {
                    JSONObject item=before.getJSONObject(i);String old=string(item.get("value"));
                    if(epoch!=record.historyGeneration && affected(record,old)){changed=true;continue;}
                    String next=mapped(old,record.identityMoves);if(!old.equals(next)){item.put("value",next);changed=true;}after.put(item);
                }
                if(changed)patch.put(history,after.toString());
            }
            if(values.containsKey("last_media_uri")) {
                String old=string(values.get("last_media_uri"));
                if(epoch!=record.historyGeneration && affected(record,old)) {
                    patch.put("last_media_uri",null);patch.put("last_media_title",null);
                }else if(record.identityMoves.containsKey(old))patch.put("last_media_uri",mapped(old,record.identityMoves));
            }
            // This is the current Open URL form value, which Clear history deliberately retains.
            if(values.containsKey("last_url")) {
                String old=string(values.get("last_url")),next=mapped(old,record.identityMoves);
                if(!old.equals(next))patch.put("last_url",next);
            }
            for(Map.Entry<String,String> move:record.identityMoves.entrySet())if(!move.getKey().equals(move.getValue())) {
                String old="media_title:"+move.getKey(),next="media_title:"+move.getValue();
                if(values.containsKey(old)) {
                    String title=string(values.get(old));
                    if(values.containsKey(next))throw new IOException("Destination title already exists; retain newer metadata");
                    patch.put(old,null);patch.put(next,title);
                }
            }
            for(String name:record.pathAfter.keySet()) {
                Object actual=values.get(name),before=record.pathBefore.get(name),after=record.pathAfter.get(name);
                if(!Objects.equals(actual,before)&&!Objects.equals(actual,after))throw new IOException("Folder setting changed; retain newer value and recovery record");
                patch.put(name,after);
            }
            return patch;
        }catch(JSONException invalid){throw new IOException("History metadata cannot be repaired",invalid);}
    }
    private static boolean affected(DirectoryRenameJournal.Record record,String uri) {
        return record.fencedUris.contains(uri)||record.identityMoves.containsKey(uri)||record.identityMoves.containsValue(uri);
    }
    private static String mapped(String value,Map<String,String> moves){return moves.containsKey(value)?moves.get(value):value;}
    private static long number(Map<String,?> values,String key,long fallback)throws IOException {
        if(!values.containsKey(key))return fallback;Object value=values.get(key);
        if(!(value instanceof Long))throw new IOException("Long history/identity generation required");return (Long)value;
    }
    private static String string(Object value)throws IOException{if(!(value instanceof String))throw new IOException("String metadata required");return (String)value;}

    private static final class Receipt {
        final long epoch;final Map<String,String> hashes;
        Receipt(long epoch,Map<String,String> hashes){this.epoch=epoch;this.hashes=hashes;}
        void verify(Map<String,?> current)throws IOException {
            for(Map.Entry<String,String> entry:hashes.entrySet())if(!entry.getValue().equals(valueHash(current.get(entry.getKey()))))
                throw new IOException("Previously repaired value changed; retain recovery");
        }
    }
    private static Receipt receipt(Map<String,?> values,String key,DirectoryRenameJournal.Record record,String kind)throws IOException {
        return receipt(values,key,record.operationId,record.metadataFingerprint,record.historyGeneration,kind);
    }
    /** Structural ownership check only: completed outputs may have changed legitimately after fence release. */
    static void validateCompletedReceipt(SharedPreferences target,String kind,String operationId,String fingerprint)throws IOException {
        receipt(target.getAll(),"directory-repair-"+kind+":"+operationId,operationId,fingerprint,0,kind);
    }
    private static Receipt receipt(Map<String,?> values,String key,String operationId,String fingerprint,long minimumEpoch,String kind)throws IOException {
        if(!values.containsKey(key))return null;
        try {
            String encoded=string(values.get(key));if(encoded.length()>8*1024*1024 || encoded.getBytes(StandardCharsets.UTF_8).length>8*1024*1024)throw new IOException("Repair receipt exceeds budget");
            JSONObject data=new JSONObject(encoded);Set<String> keys=new HashSet<>();Iterator<String> it=data.keys();while(it.hasNext())keys.add(it.next());
            if(!keys.equals(new HashSet<>(Arrays.asList("version","kind","operationId","metadataFingerprint","epoch","hashes","attempt")))
                || data.getInt("version")!=1 || !kind.equals(data.getString("kind")) || !operationId.equals(data.getString("operationId"))
                || !fingerprint.equals(data.getString("metadataFingerprint")))throw new IOException("Repair receipt intent/schema differs");
            UUID.fromString(data.getString("attempt"));Object value=data.get("epoch");
            if(!(value instanceof Long || value instanceof Integer)||((Number)value).longValue()<minimumEpoch)throw new IOException("Repair receipt epoch differs");
            Map<String,String> hashes=new TreeMap<>();JSONObject entries=data.getJSONObject("hashes");it=entries.keys();
            while(it.hasNext()){String name=it.next(),hash=string(entries.get(name));if(!hash.matches("[0-9a-f]{64}"))throw new IOException("Malformed receipt hash");hashes.put(name,hash);}
            if(hashes.size()>40000)throw new IOException("Repair receipt exceeds entry budget");
            return new Receipt(((Number)value).longValue(),hashes);
        }catch(JSONException|IllegalArgumentException invalid){throw new IOException("Malformed repair receipt",invalid);}
    }
    private static void persist(SharedPreferences target,Map<String,Object> patch,String key,
            DirectoryRenameJournal.Record record,String kind,long epoch,Map<String,String> existingHashes)throws IOException {
        try {
            Map<String,String> hashes=new TreeMap<>(),readback=new TreeMap<>();if(existingHashes!=null)hashes.putAll(existingHashes);
            SharedPreferences.Editor editor=target.edit();
            for(Map.Entry<String,Object> entry:patch.entrySet()) {
                String name=entry.getKey();Object value=entry.getValue();String digest=valueHash(value);readback.put(name,digest);
                if(!kind.equals("metadata")||!Arrays.asList("recent_media","last_media_uri","last_media_title","url_history","last_url").contains(name))hashes.put(name,digest);
                if(value==null)editor.remove(name);
                else if(value instanceof String)editor.putString(name,(String)value);
                else if(value instanceof Long)editor.putLong(name,(Long)value);
                else if(value instanceof Set){Set<String> set=new TreeSet<>();for(Object item:(Set<?>)value)set.add(string(item));editor.putStringSet(name,set);}
                else throw new IOException("Unsupported batch repair type");
            }
            if(hashes.size()>40000)throw new IOException("Repair receipt exceeds entry budget");
            // A fresh nonce forces a real retry commit, including after a false-after-write result.
            String encoded=new JSONObject().put("version",1).put("kind",kind).put("operationId",record.operationId)
                .put("metadataFingerprint",record.metadataFingerprint).put("epoch",epoch).put("hashes",new JSONObject(hashes))
                .put("attempt",UUID.randomUUID().toString()).toString();
            if(encoded.getBytes(StandardCharsets.UTF_8).length>8*1024*1024)throw new IOException("Repair receipt exceeds byte budget");
            if(!editor.putString(key,encoded).commit())throw new IOException("Batch repair commit refused; physical fence retained");
            Map<String,?> after=target.getAll();
            if(!encoded.equals(after.get(key)))throw new IOException("Repair receipt readback differs");
            new Receipt(epoch,hashes).verify(after);new Receipt(epoch,readback).verify(after);
        }catch(JSONException|ClassCastException invalid){throw new IOException("Cannot encode batch repair receipt",invalid);}
    }
    private static String valueHash(Object value)throws IOException {
        String text;
        if(value==null)text="absent";
        else if(value instanceof Set){TreeSet<String> set=new TreeSet<>();for(Object item:(Set<?>)value)set.add(string(item));text="set:"+new JSONArray(set);}
        else if(value instanceof String || value instanceof Long || value instanceof Integer || value instanceof Float || value instanceof Boolean)
            text=value.getClass().getName()+":"+value;
        else throw new IOException("Unsupported receipt value type");
        try{StringBuilder out=new StringBuilder();for(byte b:MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)))out.append(String.format(Locale.ROOT,"%02x",b&255));return out.toString();}
        catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
}
