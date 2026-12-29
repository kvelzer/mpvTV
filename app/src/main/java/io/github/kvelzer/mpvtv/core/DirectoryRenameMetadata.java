// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Pure batch preflight over caller snapshots. This class has no preferences editor or executor. */
public final class DirectoryRenameMetadata {
    /** Includes stable indexed identities; those still need index repair and writer fencing. */
    public final Map<String,String> identityMoves;
    public final Set<String> fencedUris;
    public final Map<String,Object> pathChanges;
    public final Map<String,String> indexedPathsAfter;
    /** Opaque identities are preserved, not assigned a filesystem ancestry. Resolve/refuse before execution. */
    public final Set<String> opaqueUris;
    public final long historyGeneration;
    /** Exact typed input snapshot digest. It is not a lock or a durable prepared record. */
    public final String fingerprint;
    public final String planFingerprint;
    private final boolean catalogBacked;

    private DirectoryRenameMetadata(Map<String,String> moves,Set<String> fenced,Map<String,Object> paths,
                                     Map<String,String> indexed,Set<String> opaque,long epoch,String fingerprint,String planFingerprint,boolean catalogBacked) {
        identityMoves=Collections.unmodifiableMap(new LinkedHashMap<>(moves));
        fencedUris=Collections.unmodifiableSet(new LinkedHashSet<>(fenced));
        pathChanges=Collections.unmodifiableMap(new LinkedHashMap<>(paths));
        indexedPathsAfter=Collections.unmodifiableMap(new LinkedHashMap<>(indexed));
        opaqueUris=Collections.unmodifiableSet(new LinkedHashSet<>(opaque));
        historyGeneration=epoch; this.fingerprint=fingerprint; this.planFingerprint=planFingerprint;this.catalogBacked=catalogBacked;
    }

    /**
     * indexedLocations is an explicit URI-to-canonical-path observation, never a parsed document ID.
     * Stable indexed URI predictions require later physical/index verification. Opaque identities
     * without an observed path remain explicit unresolved scope. No preflight result authorizes rename.
     */
    public static DirectoryRenameMetadata prepare(DirectoryRenamePlan plan,Map<String,?> states,
            Map<String,?> preferences,Map<String,String> indexedLocations) throws IOException {
        return prepare(plan,states,preferences,indexedLocations,false);
    }
    /** Stable aliases remain distinct saved identities; proof never merges snapshots or chooses a winner. */
    public static DirectoryRenameMetadata prepareWithCatalog(DirectoryRenamePlan plan,Map<String,?> states,
            Map<String,?> preferences,DirectoryRenameCatalog catalog)throws IOException {
        if(catalog==null)throw new IllegalArgumentException("Captured catalog required");catalog.requirePlan(plan);
        return prepare(plan,states,preferences,catalog.indexedLocations,true);
    }
    private static DirectoryRenameMetadata prepare(DirectoryRenamePlan plan,Map<String,?> states,
            Map<String,?> preferences,Map<String,String> indexedLocations,boolean verifiedAliases)throws IOException {
        if (plan==null || states==null || preferences==null || indexedLocations==null)
            throw new IllegalArgumentException("Plan and immutable input snapshots required");
        String fingerprint=fingerprint(plan,states,preferences,indexedLocations,verifiedAliases);
        try {
            DirectoryRenameInventory inventory=DirectoryRenameInventory.collect(plan,states,preferences);
            long epoch=inventory.historyGeneration;
            Map<String,JSONObject> snapshots=inventory.snapshots;Set<String> candidates=new TreeSet<>(inventory.mediaUris);
            JSONArray recent=inventory.recent;
            // Fence even currently unsaved files. New/unseen URI aliases still require a prefix/session gate.
            for (DirectoryRenamePlan.Entry entry : plan.entries) if (entry.node.kind==DirectoryRenamePlan.Kind.FILE)
                add(candidates,fileUri(plan.source+"/"+entry.relativePath));
            Map<String,String> indexed=new TreeMap<>(), owners=new TreeMap<>();
            for (Map.Entry<String,String> entry : indexedLocations.entrySet()) {
                URI uri=uri(entry.getKey());
                if (!"content".equalsIgnoreCase(uri.getScheme())) throw new IOException("Indexed observations require content URIs");
                String next=plan.mapPath(entry.getValue());
                if (!next.equals(entry.getValue())) {
                    String previous=owners.put(entry.getValue(),entry.getKey());
                    if (previous!=null && !previous.equals(entry.getKey())&&!verifiedAliases) throw new IOException("Ambiguous indexed aliases");
                    indexed.put(entry.getKey(),next);
                }
                add(candidates,entry.getKey());
            }
            Map<String,String> moves=new TreeMap<>(); Set<String> opaque=new TreeSet<>(inventory.opaqueFolders), fenced=new TreeSet<>();
            for (String candidate : candidates) {
                URI uri=uri(candidate); String next=plan.mapFileUri(candidate);
                if (indexed.containsKey(candidate)) next=candidate;
                else if ("content".equalsIgnoreCase(uri.getScheme()) && !indexedLocations.containsKey(candidate)) {
                    if ("media".equalsIgnoreCase(uri.getAuthority())) throw new IOException("Unresolved MediaStore identity");
                    opaque.add(candidate);
                }
                if (!candidate.equals(next) || indexed.containsKey(candidate)) {
                    moves.put(candidate,next); fenced.add(candidate); fenced.add(next);
                }
            }
            Set<String> destinations=new LinkedHashSet<>();
            for (Map.Entry<String,String> move : moves.entrySet()) {
                if (!destinations.add(move.getValue())) throw new IOException("Multiple source URI encodings/identities share a destination");
                if (!move.getKey().equals(move.getValue())) {
                    if (candidates.contains(move.getValue()) || moves.containsKey(move.getValue()) || states.containsKey("uri:"+move.getValue())
                            || preferences.containsKey("media_title:"+move.getValue())
                            || move.getValue().equals(preferences.get("last_media_uri")))
                        throw new IOException("Destination metadata already exists");
                    if (recent!=null) for (int i=0;i<recent.length();i++)
                        if (move.getValue().equals(recent.getJSONObject(i).getString("value")))
                            throw new IOException("Destination history already exists");
                }
            }
            // A foreign video's saved tracks can be affected without moving the video itself.
            for (Map.Entry<String,JSONObject> entry : snapshots.entrySet()) {
                Set<String> references=new LinkedHashSet<>(); validateSnapshot(entry.getValue(),references);
                boolean affected=moves.containsKey(entry.getKey());
                for (String reference : references) if (moves.containsKey(reference)) affected=true;
                if (affected) fenced.add(entry.getKey());
                JSONObject pairs=entry.getValue().optJSONObject("subtitleCompanions");
                if (pairs!=null) {
                    Map<String,String> after=new LinkedHashMap<>(); Iterator<String> keys=pairs.keys();
                    while(keys.hasNext()) {
                        String key=keys.next(), next=mapped(key,moves), value=mapped(string(pairs.get(key)),moves);
                        String previous=after.put(next,value);
                        if (previous!=null && !previous.equals(value)) throw new IOException("Conflicting mapped bitmap companion");
                    }
                }
            }
            Map<String,Object> paths=new LinkedHashMap<>();
            if (preferences.containsKey("excluded_paths")) {
                Object value=preferences.get("excluded_paths");
                if (!(value instanceof Set)) throw new IOException("Malformed excluded folder set");
                Set<String> after=new TreeSet<>(); boolean changed=false;
                for (Object item : (Set<?>)value) {
                    String before=string(item), next;
                    if (before.startsWith("/")) next=plan.mapPath(before);
                    else {
                        if (!"content".equalsIgnoreCase(uri(before).getScheme())) throw new IOException("Unknown excluded-folder identity");
                        next=before;
                    }
                    changed|=!before.equals(next); after.add(next);
                }
                if (changed) paths.put("excluded_paths",Collections.unmodifiableSet(after));
            }
            if (preferences.containsKey("subtitle_folder")) {
                String before=string(preferences.get("subtitle_folder")), next=before.isEmpty()?before:plan.mapPath(before);
                if (!before.equals(next)) paths.put("subtitle_folder",next);
            }
            return new DirectoryRenameMetadata(moves,fenced,paths,indexed,opaque,epoch,fingerprint,plan.fingerprint,verifiedAliases);
        } catch(JSONException | IllegalArgumentException invalid) { throw new IOException("Directory metadata cannot be safely planned",invalid); }
    }

    /** Observations must be recollected under a future mutation/writer gate; this check alone is not one. */
    public void revalidate(DirectoryRenamePlan plan,Map<String,?> states,Map<String,?> preferences,
                           Map<String,String> indexedLocations) throws IOException {
        if (!fingerprint.equals(prepare(plan,states,preferences,indexedLocations,catalogBacked).fingerprint))
            throw new IOException("Directory metadata confirmation is stale");
    }
    void requireCatalog(DirectoryRenameCatalog catalog)throws IOException {
        if(catalogBacked&&catalog==null)throw new IOException("Verified alias metadata requires a captured catalog record");
    }
    static void validateSnapshot(JSONObject data,Set<String> candidates) throws JSONException,IOException {
        for (String field : new String[]{"positionMs","lastWatchMs","finishedMs","fileTimeOverrideMs","expiresMs","videoProcessing",
                "decodeMode","decodeOptions","audioTrack","videoTrack","audioOffsetMs","subtitleSyncMs","zoomMode","zoomWidth",
                "zoomHeight","panX","panY","repeatA","repeatB","subtitleSpeed","playbackSpeed","aspectH","aspectV"})
            if (data.has(field) && !(data.get(field) instanceof Number)) throw new IOException("Malformed saved numeric field");
        for (String field : new String[]{"watched","subtitleSelectionSet","subtitlesVisible"})
            if (data.has(field) && !(data.get(field) instanceof Boolean)) throw new IOException("Malformed saved boolean field");
        for (String field : new String[]{"enabledSubtitleUris","loadedSubtitleUris","selectedSubtitleKeys"}) if (data.has(field)) {
            JSONArray values=data.getJSONArray(field);
            for (int i=0;i<values.length();i++) {
                String value=string(values.get(i));
                if (field.equals("selectedSubtitleKeys")) { if (value.startsWith("external:")) add(candidates,value.substring(9)); }
                else add(candidates,value);
            }
        }
        if (data.has("subtitleCompanions")) {
            JSONObject pairs=data.getJSONObject("subtitleCompanions"); Iterator<String> keys=pairs.keys();
            while(keys.hasNext()) {String key=keys.next();add(candidates,key);add(candidates,string(pairs.get(key)));}
        }
        if (data.has("externalAudioUri") && !data.isNull("externalAudioUri")) add(candidates,string(data.get("externalAudioUri")));
    }
    private static String mapped(String value,Map<String,String> moves) {return moves.containsKey(value)?moves.get(value):value;}
    private static void add(Set<String> values,String value) throws IOException {uri(value);values.add(value);}
    private static URI uri(String value) throws IOException {
        try {
            URI uri=new URI(value);
            if (!uri.isAbsolute() || value.isEmpty()) throw new IOException("Absolute media/reference URI required");
            return uri;
        }catch(URISyntaxException | NullPointerException invalid){throw new IOException("Malformed media/reference URI",invalid);}
    }
    private static String fileUri(String path) throws IOException {
        try{return DirectoryRenamePlan.fileUri(path);}catch(IllegalArgumentException invalid){throw new IOException("Invalid manifest path",invalid);}
    }
    private static String string(Object value) throws IOException {if(!(value instanceof String))throw new IOException("String metadata required");return (String)value;}
    private static long number(Map<String,?> values,String key,long fallback) throws IOException {
        if(!values.containsKey(key))return fallback;
        if(!(values.get(key) instanceof Long))throw new IOException("Long generation required");return (Long)values.get(key);
    }
    static String fingerprint(DirectoryRenamePlan plan,Map<String,?> states,Map<String,?> preferences,
                                      Map<String,String> indexed)throws IOException{return fingerprint(plan,states,preferences,indexed,false);}
    private static String fingerprint(DirectoryRenamePlan plan,Map<String,?> states,Map<String,?> preferences,
                                      Map<String,String> indexed,boolean verifiedAliases) throws IOException {
        return fingerprint(verifiedAliases?"mpvtv-directory-metadata-catalog-v1":"mpvtv-directory-metadata-v1",plan.fingerprint,states,preferences,indexed);
    }
    static String fingerprint(String domain,String scope,Map<String,?> states,Map<String,?> preferences,
                              Map<String,String> indexed)throws IOException {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();DataOutputStream data=new DataOutputStream(bytes);
        write(data,domain);write(data,scope);
        for(Map<String,?> values : java.util.Arrays.asList(states,preferences,indexed)) {
            if(values.size()>20000)throw new IOException("Metadata snapshot exceeds bounds");
            data.writeInt(values.size());
            for(Map.Entry<String,?> entry:new TreeMap<>(values).entrySet()) {
                write(data,entry.getKey());Object value=entry.getValue();
                if(value instanceof Set) {
                    write(data,"set");Set<String> sorted=new TreeSet<>();for(Object item:(Set<?>)value)sorted.add(string(item));
                    data.writeInt(sorted.size());for(String item:sorted)write(data,item);
                } else {
                    if(!(value instanceof String || value instanceof Integer || value instanceof Long || value instanceof Float || value instanceof Boolean))
                        throw new IOException("Unsupported preference snapshot value");
                    write(data,value.getClass().getName());write(data,value.toString());
                }
                if(bytes.size()>8*1024*1024)throw new IOException("Metadata snapshot exceeds byte budget");
            }
        }
        try {
            StringBuilder result=new StringBuilder();for(byte b:MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()))
                result.append(String.format(java.util.Locale.ROOT,"%02x",b&255));return result.toString();
        }catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    private static void write(DataOutputStream data,String text) throws IOException {
        try {
            ByteBuffer buffer=StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(text));
            if(buffer.remaining()>8*1024*1024-4-data.size())throw new IOException("Metadata snapshot exceeds byte budget");
            data.writeInt(buffer.remaining());byte[] bytes=new byte[buffer.remaining()];buffer.get(bytes);data.write(bytes);
        }catch(CharacterCodingException invalid){throw new IOException("Malformed Unicode metadata",invalid);}
    }
}
