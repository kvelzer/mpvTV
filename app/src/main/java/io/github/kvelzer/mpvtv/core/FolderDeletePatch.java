// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.io.IOException;
import java.net.*;
import java.util.*;
import org.json.*;

/** Pure current-epoch pruning proposal for confirmed absent files. Caller supplies durable receipts and physical proof. */
public final class FolderDeletePatch {
    /** Null values mean removal; unchanged keys never appear. */
    public final Map<String,Object> state,metadata;
    public final Set<String> invalidated;
    public final long historyGeneration;
    public final String inputFingerprint;
    private FolderDeletePatch(Map<String,Object> state,Map<String,Object> metadata,Set<String> invalidated,long epoch,String fingerprint) {
        this.state=Collections.unmodifiableMap(new TreeMap<>(state));this.metadata=Collections.unmodifiableMap(new TreeMap<>(metadata));this.invalidated=Collections.unmodifiableSet(new TreeSet<>(invalidated));historyGeneration=epoch;inputFingerprint=fingerprint;
    }
    public static FolderDeletePatch prepare(Set<String> removed,Set<String> brokenTracks,Map<String,?> states,Map<String,?> preferences)throws IOException {
        if(removed==null||brokenTracks==null||states==null||preferences==null)throw new IllegalArgumentException("Confirmed URI sets/current typed snapshots required");
        if(removed.size()>20000||brokenTracks.size()>20000)throw new IOException("Deleted identity budget exceeded");
        Set<String> deleted=new TreeSet<>(removed),broken=new TreeSet<>(brokenTracks);Map<String,String> scope=new TreeMap<>();
        for(String uri:deleted){local(uri);scope.put("removed:"+uri,uri);}for(String uri:broken){local(uri);scope.put("broken:"+uri,uri);}
        String fingerprint=DirectoryRenameMetadata.fingerprint("mpvtv-delete-patch-v1","current-epoch",states,preferences,scope);
        long epoch=number(states,"history-generation");if(epoch<0||epoch==Long.MAX_VALUE)throw new IOException("Invalid history epoch");
        Map<String,Object> patch=new TreeMap<>(),metadata=new TreeMap<>();Set<String> invalidated=new TreeSet<>(deleted);
        try {
            for(Map.Entry<String,?> entry:states.entrySet()) {
                String key=entry.getKey();
                if(key.startsWith("pending-migration:"))throw new IOException("Finish older metadata migration before deletion");
                if(key.startsWith("uri-generation:")){absolute(key.substring(15));long generation=number(states,key);if(generation<0||generation==Long.MAX_VALUE)throw new IOException("Invalid existing generation");}
                if(!key.startsWith("uri:"))continue;
                if(!(entry.getValue() instanceof String))throw new IOException("Saved snapshot must be a JSON string");
                String identity=key.substring(4);absolute(identity);JSONObject data=new JSONObject((String)entry.getValue());Set<String> references=new HashSet<>();DirectoryRenameMetadata.validateSnapshot(data,references);
                if(deleted.contains(identity)){patch.put(key,null);continue;}
                if(prune(data,deleted,broken)){patch.put(key,data.toString());invalidated.add(identity);}
            }
            for(String uri:invalidated) {
                String key="uri-generation:"+uri;long before=number(states,key);if(before<0||before==Long.MAX_VALUE)throw new IOException("Cannot advance affected identity generation");patch.put(key,before+1);
            }
            for(String name:Arrays.asList("recent_media","url_history"))if(preferences.containsKey(name)) {
                Object raw=preferences.get(name);if(!(raw instanceof String))throw new IOException("History must be typed JSON");JSONArray before=new JSONArray((String)raw),after=new JSONArray();boolean changed=false;
                if(before.length()>20000)throw new IOException("History budget exceeded");
                for(int i=0;i<before.length();i++) {
                    JSONObject item=before.getJSONObject(i);Object value=item.get("value");if(!(value instanceof String)||!new URI((String)value).isAbsolute()||item.has("at")&&!(item.get("at") instanceof Number))throw new IOException("Malformed saved history entry");
                    if(deleted.contains(value))changed=true;else after.put(item);
                }
                if(changed)metadata.put(name,after.toString());
            }
            for(String name:Arrays.asList("last_media_uri","last_url"))if(preferences.containsKey(name)) {
                Object value=preferences.get(name);if(!(value instanceof String))throw new IOException("Malformed last identity");
                if(!name.equals("last_url")||!((String)value).isEmpty())absolute((String)value);
                if(deleted.contains(value)){metadata.put(name,null);if(name.equals("last_media_uri"))metadata.put("last_media_title",null);}
            }
            if(preferences.containsKey("last_media_title")&&!(preferences.get("last_media_title") instanceof String))throw new IOException("Malformed last title");
            for(Map.Entry<String,?> entry:preferences.entrySet())if(entry.getKey().startsWith("media_title:")) {
                if(!(entry.getValue() instanceof String))throw new IOException("Malformed saved media title");absolute(entry.getKey().substring(12));if(deleted.contains(entry.getKey().substring(12)))metadata.put(entry.getKey(),null);
            }
            return new FolderDeletePatch(patch,metadata,invalidated,epoch,fingerprint);
        }catch(JSONException|ClassCastException|URISyntaxException malformed){throw new IOException("Cannot safely prepare deletion reference/history repair",malformed);}
    }
    private static boolean prune(JSONObject data,Set<String> removed,Set<String> broken)throws JSONException,IOException {
        String before=data.toString();Set<String> unusable=new HashSet<>(removed);JSONObject pairs=data.optJSONObject("subtitleCompanions");
        if(pairs!=null){Iterator<String> keys=pairs.keys();while(keys.hasNext()){String key=keys.next();if(removed.contains(pairs.getString(key)))unusable.add(key);}}
        for(String key:broken) {
            String explicit=pairs==null?null:pairs.optString(key,null);
            if(explicit==null||explicit.isEmpty()||removed.contains(explicit))unusable.add(key);
        }
        for(String name:Arrays.asList("loadedSubtitleUris","enabledSubtitleUris","selectedSubtitleKeys"))if(data.has(name)) {
            JSONArray values=data.getJSONArray(name),kept=new JSONArray();boolean changed=false;
            for(int i=0;i<values.length();i++) {
                String key=values.getString(i),uri=name.equals("selectedSubtitleKeys")?(key.startsWith("external:")?key.substring(9):null):key;
                if(uri!=null&&unusable.contains(uri))changed=true;else kept.put(key);
            }
            if(changed)data.put(name,kept);
        }
        if(pairs!=null) {
            JSONObject kept=new JSONObject();boolean changed=false;Iterator<String> keys=pairs.keys();while(keys.hasNext()) {
                String key=keys.next(),value=pairs.getString(key);
                if(unusable.contains(key)||removed.contains(value))changed=true;else kept.put(key,value);
            }
            if(changed)data.put("subtitleCompanions",kept);
        }
        if(data.has("externalAudioUri")&&!data.isNull("externalAudioUri")) {
            Object value=data.get("externalAudioUri");if(!(value instanceof String))throw new IOException("Malformed external audio identity");
            if(removed.contains(value)){data.put("externalAudioUri",JSONObject.NULL);data.put("audioTrack",-1);}
        }
        return !before.equals(data.toString());
    }
    private static long number(Map<String,?> values,String key)throws IOException {Object value=values.get(key);if(value==null&&!values.containsKey(key))return 0;if(!(value instanceof Long))throw new IOException("Long generation required");return (Long)value;}
    private static void absolute(String value)throws IOException {try{if(value==null||value.isEmpty()||!new URI(value).isAbsolute())throw new IOException("Absolute saved identity required");}catch(URISyntaxException invalid){throw new IOException("Malformed saved identity",invalid);}}
    static void local(String value)throws IOException {
        try {URI uri=new URI(value);String scheme=uri.getScheme();if(!uri.isAbsolute()||!Arrays.asList("file","content").contains(scheme)||uri.getRawQuery()!=null||uri.getRawFragment()!=null)throw new IOException("Bound local deleted identity required");
            if(scheme.equals("file")){FolderDeleteBindings.requirePath(uri.getPath());if(uri.getRawAuthority()!=null||!value.equals(DirectoryRenamePlan.fileUri(uri.getPath())))throw new IOException("Canonical deleted file URI required");}
            else if(!"media".equals(uri.getRawAuthority())||!uri.getRawPath().matches("/(external|external_primary)/(file/[1-9][0-9]*|(video|audio|images)/media/[1-9][0-9]*)"))throw new IOException("Proven MediaStore identity required");
        }catch(URISyntaxException|NullPointerException|IllegalArgumentException invalid){throw new IOException("Malformed deleted identity",invalid);}
    }
}
