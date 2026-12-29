// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.util.*;
import org.json.*;

/** Idempotent current-epoch metadata repair. Never mutates physical storage or provider rows. */
public final class FolderDeleteRepair {
    /** Caller must re-prove recorded removals and broken default tracks, including alias ownership. */
    public interface Proof { Set<String> verify(FolderDeleteJournal.Record record)throws IOException; }
    private static final String COMPLETION="folder-delete-completion-v1", NAVIGATION="directory-navigation-generation";
    private final SharedPreferences states,preferences;
    private final FolderDeleteJournal journal;
    private final Proof proof;
    public FolderDeleteRepair(Context context,Proof proof){this(context,new FolderDeleteJournal(context),proof);}
    /** Checked journal seam supports commit faults; this class still requires the common writer/session gate. */
    public FolderDeleteRepair(Context context,FolderDeleteJournal journal,Proof proof){
        if(context==null||journal==null||proof==null)throw new IllegalArgumentException("Actual preferences, durable journal and removal proof required");
        states=context.getSharedPreferences("media-state-v1",0);preferences=context.getSharedPreferences("player-preferences",0);this.journal=journal;this.proof=proof;
    }
    private static void order(){if(Thread.holdsLock(DirectoryRenameJournal.LOCK)&&!Thread.holdsLock(DirectoryMutationGuard.FILE_ACTION_LOCK))throw new IllegalStateException("File-action lock before writer gate required");}
    private FolderDeleteJournal.Record current(String id)throws IOException {
        DirectoryMutationGuard.requireNoSessions();FolderDeleteJournal.Record record=journal.load();
        if(record==null||!record.operationId.equals(id)||record.phase==FolderDeleteJournal.Phase.FILES)throw new IOException("Matching resolved Delete operation required");return record;
    }
    /** Rechecks proof and repairs both preference files; retains the physical record and writer fence. */
    public FolderDeleteJournal.Record repair(String id)throws IOException {
        order();synchronized(DirectoryMutationGuard.FILE_ACTION_LOCK){synchronized(DirectoryRenameJournal.LOCK){return repairLocked(id);}}
    }
    private FolderDeleteJournal.Record repairLocked(String id)throws IOException {
        FolderDeleteJournal.Record record=current(id);Set<String> broken=proof.verify(record);if(broken==null)throw new IOException("Removal proof unavailable");broken=new TreeSet<>(broken);
        if(broken.size()>20000)throw new IOException("Broken track proof exceeds bounds");for(String uri:broken)FolderDeletePatch.local(uri);
        String scope=FolderDeleteJournal.hash(record.outcomeFingerprint+":"+new JSONArray(broken).toString());long epoch=epoch(record);
        apply(record,scope,epoch,broken,"state",states);
        apply(record,scope,epoch,broken,"metadata",preferences);
        Set<String> after=proof.verify(record);if(after==null||!broken.equals(after)||epoch!=epoch(record))throw new IOException("Removal proof/history epoch changed during repair");
        FolderDeleteJournal.Record fresh=current(id);if(!fresh.outcomeFingerprint.equals(record.outcomeFingerprint))throw new IOException("Delete outcomes changed during repair");
        return fresh;
    }
    private long epoch(FolderDeleteJournal.Record record)throws IOException {
        Object value=states.getAll().get("history-generation");long epoch=value==null?0:value instanceof Long?(Long)value:-1;
        if(epoch<record.historyGeneration||epoch==Long.MAX_VALUE)throw new IOException("Current Delete history epoch inconsistent");return epoch;
    }
    private static String key(String kind,String id){return "folder-delete-repair-"+kind+":"+id;}
    private void apply(FolderDeleteJournal.Record record,String scope,long epoch,Set<String> broken,String kind,SharedPreferences target)throws IOException {
        Map<String,?> values=target.getAll();Receipt previous=receipt(values,key(kind,record.operationId),kind,record.operationId,record.intentFingerprint,scope,record.historyGeneration,record.removedUris());
        if(record.phase==FolderDeleteJournal.Phase.COMPLETE&&previous==null)throw new IOException("Completed Delete phase lacks atomic receipt");
        Map<String,Object> patch;Map<String,String> hashes=null;
        if(previous!=null&&previous.epoch==epoch){previous.verify(values);patch=Collections.emptyMap();hashes=previous.hashes;}
        else {
            if(previous!=null&&previous.epoch>epoch)throw new IOException("Delete receipt is from a newer epoch");
            FolderDeletePatch proposal=FolderDeletePatch.prepare(record.removedUris(),broken,states.getAll(),preferences.getAll());
            patch=new TreeMap<>(kind.equals("state")?proposal.state:proposal.metadata);
            if(kind.equals("state"))for(String uri:proposal.invalidated){String body="uri:"+uri;if(!patch.containsKey(body))patch.put(body,values.get(body));}
        }
        persist(target,patch,kind,record.operationId,record.intentFingerprint,scope,epoch,hashes);
    }
    /** Commit completion ownership before removing the physical record. A retry never replays storage. */
    public void finish(String id)throws IOException {
        order();synchronized(DirectoryMutationGuard.FILE_ACTION_LOCK){synchronized(DirectoryRenameJournal.LOCK){
            if(journal.load()==null){JSONObject marker=completion();if(marker==null||!id.equals(string(marker,"operationId")))throw new IOException("No matching Delete completion owner");cleanupLocked();return;}
            FolderDeleteJournal.Record record=repairLocked(id);markCompletion(record);
            if(record.phase==FolderDeleteJournal.Phase.REPAIR)record=journal.phase(record,FolderDeleteJournal.Phase.COMPLETE);
            // Proof/receipts must still pass at release, including retries from a durable COMPLETE phase.
            record=repairLocked(id);journal.complete(record);cleanupLocked();
        }}
    }
    /** Structural cleanup only after fence release; legitimate later writes need not match old output hashes. */
    public void cleanupCompleted()throws IOException {order();synchronized(DirectoryMutationGuard.FILE_ACTION_LOCK){synchronized(DirectoryRenameJournal.LOCK){cleanupLocked();}}}
    private void markCompletion(FolderDeleteJournal.Record record)throws IOException {
        JSONObject old=completion();if(old!=null&&(!record.operationId.equals(string(old,"operationId"))||!record.intentFingerprint.equals(string(old,"intentFingerprint"))))throw new IOException("Another Delete completion needs cleanup");
        Object raw=preferences.getAll().get(NAVIGATION);long before=raw==null?0:raw instanceof Long?(Long)raw:-1;
        if(before<0||old==null&&before==Long.MAX_VALUE)throw new IOException("Navigation generation cannot advance");long next=old==null?before+1:before;
        try {
            String marker=new JSONObject().put("version",1).put("operationId",record.operationId).put("intentFingerprint",record.intentFingerprint).put("navigationGeneration",next).put("attempt",UUID.randomUUID().toString()).toString();
            if(!preferences.edit().putString(COMPLETION,marker).putLong(NAVIGATION,next).commit()||!marker.equals(preferences.getAll().get(COMPLETION))||!Long.valueOf(next).equals(preferences.getAll().get(NAVIGATION)))throw new IOException("Delete completion commit needs retry");
        }catch(JSONException invalid){throw new IOException("Cannot encode Delete completion",invalid);}
    }
    private JSONObject completion()throws IOException {
        if(!preferences.contains(COMPLETION))return null;
        try {
            String raw=typed(preferences.getAll().get(COMPLETION));if(raw.length()>2048)throw new IOException("Delete completion exceeds bounds");JSONObject data=FolderDeleteJournal.json(raw);
            FolderDeleteJournal.exact(data,"version","operationId","intentFingerprint","navigationGeneration","attempt");
            if(FolderDeleteJournal.integer(data,"version")!=1||!uuid(string(data,"operationId"))||!uuid(string(data,"attempt")))throw new IOException("Invalid Delete completion ownership");FolderDeleteJournal.digest(data,"intentFingerprint");
            long generation=FolderDeleteJournal.integer(data,"navigationGeneration");if(generation<1||!Long.valueOf(generation).equals(preferences.getAll().get(NAVIGATION)))throw new IOException("Delete navigation completion differs");return data;
        }catch(JSONException invalid){throw new IOException("Malformed Delete completion",invalid);}
    }
    private void cleanupLocked()throws IOException {
        JSONObject marker=completion();if(marker==null||journal.load()!=null)return;
        String id=string(marker,"operationId"),intent=string(marker,"intentFingerprint");
        // Receipts may already be absent after a successful earlier cleanup step.
        receipt(states.getAll(),key("state",id),"state",id,intent,null,0,null);receipt(preferences.getAll(),key("metadata",id),"metadata",id,intent,null,0,null);
        String stateKey=key("state",id),metadataKey=key("metadata",id);
        if(!states.edit().putString("folder-delete-cleanup-state-attempt",UUID.randomUUID().toString()).remove(stateKey).commit()||states.contains(stateKey))throw new IOException("Delete state receipt cleanup needs retry");
        if(!preferences.edit().putString("folder-delete-cleanup-metadata-attempt",UUID.randomUUID().toString()).remove(metadataKey).remove(COMPLETION).commit()||preferences.contains(metadataKey)||preferences.contains(COMPLETION)) {
            preferences.edit().putString(COMPLETION,marker.toString()).commit();throw new IOException("Delete metadata cleanup needs retry");
        }
    }
    private static final class Receipt {
        final long epoch;final Map<String,String> hashes;
        Receipt(long epoch,Map<String,String> hashes){this.epoch=epoch;this.hashes=hashes;}
        void verify(Map<String,?> values)throws IOException{for(Map.Entry<String,String> item:hashes.entrySet())if(!item.getValue().equals(valueHash(values.get(item.getKey()))))throw new IOException("Previously repaired Delete output changed; retain recovery");}
    }
    private static Receipt receipt(Map<String,?> values,String key,String kind,String id,String intent,String scope,long minimum,Set<String> removed)throws IOException {
        if(!values.containsKey(key))return null;
        try {
            JSONObject outer=FolderDeleteJournal.json(typed(values.get(key)));FolderDeleteJournal.exact(outer,"payload","sha256");String payload=string(outer,"payload");if(!FolderDeleteJournal.hash(payload).equals(FolderDeleteJournal.digest(outer,"sha256")))throw new IOException("Delete receipt checksum differs");
            JSONObject data=FolderDeleteJournal.json(payload);FolderDeleteJournal.exact(data,"version","kind","operationId","intentFingerprint","scopeFingerprint","epoch","hashes","attempt");
            if(FolderDeleteJournal.integer(data,"version")!=1||!kind.equals(string(data,"kind"))||!id.equals(string(data,"operationId"))||!intent.equals(FolderDeleteJournal.digest(data,"intentFingerprint"))||!uuid(string(data,"attempt")))throw new IOException("Delete receipt intent/schema differs");
            String actual=FolderDeleteJournal.digest(data,"scopeFingerprint");if(scope!=null&&!scope.equals(actual))throw new IOException("Delete outcomes/broken-track proof differs from receipt");long epoch=FolderDeleteJournal.integer(data,"epoch");if(epoch<minimum||epoch==Long.MAX_VALUE)throw new IOException("Delete receipt epoch inconsistent");
            Map<String,String> hashes=new TreeMap<>();JSONObject entries=data.getJSONObject("hashes");Iterator<String> names=entries.keys();while(names.hasNext()){String name=names.next();if(!allowed(kind,name))throw new IOException("Delete receipt key outside owned schema");hashes.put(name,FolderDeleteJournal.digest(entries,name));}
            if(hashes.size()>40000)throw new IOException("Delete receipt exceeds key budget");
            if(kind.equals("state")&&removed!=null)for(String uri:removed)if(!hashes.containsKey("uri:"+uri)||!hashes.containsKey("uri-generation:"+uri))throw new IOException("Delete receipt omits a removed alias generation/body");
            return new Receipt(epoch,hashes);
        }catch(JSONException invalid){throw new IOException("Malformed Delete repair receipt",invalid);}
    }
    private static boolean allowed(String kind,String key){return kind.equals("state")?(key.startsWith("uri:")||key.startsWith("uri-generation:")):(Arrays.asList("recent_media","url_history","last_media_uri","last_media_title","last_url").contains(key)||key.startsWith("media_title:"));}
    /** Validate the largest affected-key union before any physical intent or removal. No writes. */
    static void preflight(Set<String> removed,Set<String> broken,Map<String,?> states,Map<String,?> preferences)throws IOException {
        FolderDeletePatch proposal=FolderDeletePatch.prepare(removed,broken,states,preferences);
        Map<String,Object> state=new TreeMap<>(proposal.state);
        for(String uri:proposal.invalidated){String body="uri:"+uri;if(!state.containsKey(body))state.put(body,states.get(body));}
        String id="00000000-0000-0000-0000-000000000000",digest="0000000000000000000000000000000000000000000000000000000000000000";
        encodeReceipt(state,"state",id,digest,digest,Long.MAX_VALUE-1,null,new TreeMap<>());
        encodeReceipt(proposal.metadata,"metadata",id,digest,digest,Long.MAX_VALUE-1,null,new TreeMap<>());
    }
    private static String encodeReceipt(Map<String,Object> patch,String kind,String id,String intent,String scope,long epoch,Map<String,String> existing,Map<String,String> hashes)throws IOException {
        try {
            if(existing!=null)hashes.putAll(existing);
            for(Map.Entry<String,Object> item:patch.entrySet()) {
                if(!allowed(kind,item.getKey())||kind.equals("metadata")&&item.getValue()!=null&&!(item.getValue() instanceof String))throw new IOException("Delete patch outside owned schema/type");
                hashes.put(item.getKey(),valueHash(item.getValue()));
            }
            if(hashes.size()>40000)throw new IOException("Delete receipt exceeds key budget");
            String payload=new JSONObject().put("version",1).put("kind",kind).put("operationId",id).put("intentFingerprint",intent).put("scopeFingerprint",scope).put("epoch",epoch).put("hashes",new JSONObject(hashes)).put("attempt",UUID.randomUUID().toString()).toString();
            String receipt=new JSONObject().put("payload",payload).put("sha256",FolderDeleteJournal.hash(payload)).toString();
            // Use the exact recovery parser, including its UTF-8 and canonical encoding limits.
            FolderDeleteJournal.json(receipt);return receipt;
        }catch(JSONException invalid){throw new IOException("Cannot encode Delete receipt",invalid);}
    }
    private static void persist(SharedPreferences target,Map<String,Object> patch,String kind,String id,String intent,String scope,long epoch,Map<String,String> existing)throws IOException {
        Map<String,String> hashes=new TreeMap<>();String receipt=encodeReceipt(patch,kind,id,intent,scope,epoch,existing,hashes);SharedPreferences.Editor edit=target.edit();
        for(Map.Entry<String,Object> item:patch.entrySet()) {
            Object value=item.getValue();if(value==null)edit.remove(item.getKey());else if(value instanceof String)edit.putString(item.getKey(),(String)value);else if(value instanceof Long)edit.putLong(item.getKey(),(Long)value);else throw new IOException("Unsupported Delete patch type");
        }
        if(!edit.putString(key(kind,id),receipt).commit())throw new IOException("Delete repair commit refused; retain fence");Map<String,?> after=target.getAll();
        if(!receipt.equals(after.get(key(kind,id))))throw new IOException("Delete receipt readback differs");new Receipt(epoch,hashes).verify(after);
    }
    private static boolean uuid(String raw){try{return UUID.fromString(raw).toString().equals(raw);}catch(IllegalArgumentException invalid){return false;}}
    private static String typed(Object value)throws IOException{if(!(value instanceof String))throw new IOException("String Delete receipt required");return (String)value;}
    private static String string(JSONObject data,String key)throws IOException{try{return FolderDeleteJournal.text(data,key);}catch(JSONException invalid){throw new IOException("Missing Delete receipt field",invalid);}}
    private static String valueHash(Object value)throws IOException {
        if(value!=null&&!(value instanceof String||value instanceof Long))throw new IOException("Unsupported Delete receipt value");
        return FolderDeleteJournal.hash(value==null?"absent":value.getClass().getName()+":"+value);
    }
}
