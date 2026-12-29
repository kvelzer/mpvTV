// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.*;
import org.json.*;

/** Read-only inventory of the application's persisted identity/reference/root schema. */
public final class DirectoryRenameInventory {
    public final Set<String> mediaUris,contentUris,fileUris,otherUris,filesystemFolders,opaqueFolders;
    public final long historyGeneration;
    public final String fingerprint;
    final Map<String,JSONObject> snapshots;
    final JSONArray recent;
    private DirectoryRenameInventory(Set<String> media,Set<String> folders,Set<String> opaque,
            Map<String,JSONObject> snapshots,JSONArray recent,long epoch,String fingerprint)throws IOException {
        mediaUris=immutable(media);filesystemFolders=immutable(folders);opaqueFolders=immutable(opaque);
        Set<String> content=new TreeSet<>(),files=new TreeSet<>(),other=new TreeSet<>();
        for(String value:media) {
            String scheme=uri(value).getScheme();
            if(scheme.equalsIgnoreCase("content"))content.add(value);
            else if(scheme.equalsIgnoreCase("file"))files.add(value);else other.add(value);
        }
        contentUris=immutable(content);fileUris=immutable(files);otherUris=immutable(other);
        this.snapshots=Collections.unmodifiableMap(snapshots);this.recent=recent;
        historyGeneration=epoch;this.fingerprint=fingerprint;
    }
    public static DirectoryRenameInventory collect(DirectoryRenamePlan plan,Map<String,?> states,Map<String,?> preferences)throws IOException {
        if(plan==null||states==null||preferences==null)throw new IllegalArgumentException("Plan and typed preference snapshots required");
        return collect(states,preferences,DirectoryRenameMetadata.fingerprint(plan,states,preferences,Collections.emptyMap()),value->plan.mapPath(value));
    }
    /** Same known-schema inventory without fabricating a Rename destination for deletion. */
    public static DirectoryRenameInventory collectForDeletion(String planFingerprint,Map<String,?> states,Map<String,?> preferences)throws IOException {
        if(planFingerprint==null||!planFingerprint.matches("[0-9a-f]{64}")||states==null||preferences==null)throw new IllegalArgumentException("Deletion fingerprint and typed snapshots required");
        return collect(states,preferences,DirectoryRenameMetadata.fingerprint("mpvtv-folder-delete-inventory-v1",planFingerprint,states,preferences,Collections.emptyMap()),value->{
            if(value==null||!value.startsWith("/")||value.equals("/")||value.endsWith("/")||value.indexOf(92)>=0||value.indexOf(0)>=0)throw new IOException("Canonical configured folder path required");
            for(String part:value.substring(1).split("/",-1))if(part.isEmpty()||part.equals(".")||part.equals(".."))throw new IOException("Ambiguous configured folder path");
            return value;
        });
    }
    private interface PathCheck {String check(String value)throws IOException;}
    private static DirectoryRenameInventory collect(Map<String,?> states,Map<String,?> preferences,String fingerprint,PathCheck paths)throws IOException {
        try {
            long epoch=number(states,"history-generation",0);
            if(epoch<0||epoch==Long.MAX_VALUE)throw new IOException("Invalid history generation");
            Set<String> media=new TreeSet<>(),folders=new TreeSet<>(),opaque=new TreeSet<>();Map<String,JSONObject> snapshots=new TreeMap<>();
            for(Map.Entry<String,?> entry:states.entrySet()) {
                String key=entry.getKey();
                if(key.startsWith("pending-migration:"))throw new IOException("Existing metadata repair must finish first");
                if(key.startsWith("uri-generation:")) {
                    long generation=number(states,key,0);if(generation<0||generation==Long.MAX_VALUE)throw new IOException("Invalid identity generation");
                    add(media,key.substring(15));
                }
                if(key.startsWith("uri:")) {
                    String identity=key.substring(4);add(media,identity);JSONObject body=new JSONObject(string(entry.getValue()));
                    DirectoryRenameMetadata.validateSnapshot(body,media);snapshots.put(identity,body);
                }
                if(media.size()>20000)throw new IOException("Saved identity inventory exceeds bounds");
            }
            JSONArray recent=null;
            for(String name:Arrays.asList("recent_media","url_history"))if(preferences.containsKey(name)) {
                JSONArray history=new JSONArray(string(preferences.get(name)));if(history.length()>20000)throw new IOException("Saved history exceeds bounds");
                for(int i=0;i<history.length();i++) {
                    JSONObject item=history.getJSONObject(i);add(media,string(item.get("value")));
                    if(item.has("at")&&!(item.get("at") instanceof Number))throw new IOException("Malformed recent timestamp");
                }
                if(name.equals("recent_media"))recent=history;
            }
            if(preferences.containsKey("last_media_uri"))add(media,string(preferences.get("last_media_uri")));
            if(preferences.containsKey("last_media_title"))string(preferences.get("last_media_title"));
            if(preferences.containsKey("last_url")){String value=string(preferences.get("last_url"));if(!value.isEmpty())add(media,value);}
            for(Map.Entry<String,?> entry:preferences.entrySet())if(entry.getKey().startsWith("media_title:")) {
                add(media,entry.getKey().substring(12));string(entry.getValue());
            }
            if(preferences.containsKey("subtitle_folder")) {
                String value=string(preferences.get("subtitle_folder"));if(!value.isEmpty()){paths.check(value);folders.add(value);}
            }
            for(String name:Arrays.asList("document_trees","excluded_paths"))if(preferences.containsKey(name)) {
                Object value=preferences.get(name);if(!(value instanceof Set))throw new IOException("Malformed configured folder set");
                for(Object item:(Set<?>)value) {
                    String path=string(item);
                    if(name.equals("excluded_paths")&&path.startsWith("/")){paths.check(path);folders.add(path);}
                    else {URI parsed=uri(path);if(!parsed.getScheme().equalsIgnoreCase("content")||parsed.getRawAuthority()==null)throw new IOException("Explicit document folder URI required");opaque.add(path);}
                }
            }
            if(media.size()>20000)throw new IOException("Saved identity inventory exceeds bounds");
            return new DirectoryRenameInventory(media,folders,opaque,snapshots,recent,epoch,fingerprint);
        }catch(JSONException|IllegalArgumentException invalid){throw new IOException("Saved identities cannot be safely inventoried",invalid);}
    }
    /** No opaque ancestry guesses or silent filesystem alias omissions in the initial executor domain. */
    public void requireResolvedPaths(DirectoryRenamePlan plan,DirectoryRenamePlan.FileSystem fs)throws IOException {
        if(!opaqueFolders.isEmpty())throw new IOException("Resolve configured document-folder ancestry before folder rename");
        for(String value:fileUris) {
            try {
                plan.mapFileUri(value);String path=uri(value).getPath();
                if(path==null||!path.equals(fs.canonical(path)))throw new IOException("Saved filesystem alias requires explicit object resolution");
                DirectoryRenamePlan.Node node=fs.lstat(path);
                if(node.kind!=DirectoryRenamePlan.Kind.FILE||!node.readable||node.links!=1)throw new IOException("Saved local file must be an inspectable single-link regular object");
            }catch(IllegalArgumentException invalid){throw new IOException("Unresolved saved file identity",invalid);}
        }
        for(String path:filesystemFolders) {
            if(!path.equals(fs.canonical(path)))throw new IOException("Configured folder alias requires explicit object resolution");
            DirectoryRenamePlan.Node node=fs.lstat(path);
            if(node.kind!=DirectoryRenamePlan.Kind.DIRECTORY||!node.readable||!node.searchable)throw new IOException("Configured folder must be inspectable and traversable");
        }
    }
    private static Set<String> immutable(Set<String> values){return Collections.unmodifiableSet(new TreeSet<>(values));}
    private static void add(Set<String> values,String value)throws IOException{uri(value);values.add(value);}
    private static URI uri(String value)throws IOException {
        try{URI uri=new URI(value);if(!uri.isAbsolute()||value.isEmpty())throw new IOException("Absolute saved identity required");return uri;}
        catch(URISyntaxException|NullPointerException invalid){throw new IOException("Malformed saved identity",invalid);}
    }
    private static String string(Object value)throws IOException{if(!(value instanceof String))throw new IOException("String metadata required");return (String)value;}
    private static long number(Map<String,?> values,String key,long fallback)throws IOException {
        if(!values.containsKey(key))return fallback;Object value=values.get(key);if(!(value instanceof Long))throw new IOException("Long generation required");return (Long)value;
    }
}
