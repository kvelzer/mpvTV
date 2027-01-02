// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Collections;

/** Per-URI atomic playback state snapshots stored in SharedPreferences. */
public final class PlaybackStateStore {
    private static final Object HISTORY_LOCK = DirectoryRenameJournal.LOCK;
    private static final long REMOTE_RETENTION_MS = 7L * 24 * 60 * 60 * 1000;
    private static final int MAX_MARKER_CACHE = 512;
    private static final class CachedMarker {
        final String raw;
        final MarkerState state;
        final long expiresMs;
        CachedMarker(String raw, MarkerState state, long expiresMs) {
            this.raw = raw; this.state = state; this.expiresMs = expiresMs;
        }
    }
    private final SharedPreferences states, preferences;
    private final DirectoryMutationGuard directoryGuard;
    private final Map<String, CachedMarker> markerCache = new java.util.HashMap<>();
    public PlaybackStateStore(Context context) {
        states = context.getSharedPreferences("media-state-v1", Context.MODE_PRIVATE);
        preferences = context.getSharedPreferences("player-preferences", Context.MODE_PRIVATE);
        directoryGuard = new DirectoryMutationGuard(context);
    }
    public SharedPreferences preferences() { return preferences; }
    public boolean isCurrentState(State state) {
        synchronized(HISTORY_LOCK) {
            return !directoryGuard.blocks(state.identityUri,state)
                && state.historyGeneration == states.getLong("history-generation", 0)
                && (state.identityUri == null || state.identityGeneration ==
                    states.getLong(generationKey(state.identityUri), 0));
        }
    }

    /** Lightweight immutable library-marker projection avoiding full playback JSON/list allocation. */
    public static final class MarkerState {
        public static final MarkerState EMPTY = new MarkerState(false, 0L, 0L, 0L);
        public final boolean watched;
        public final long lastWatchMs, finishedMs, fileTimeOverrideMs;

        public MarkerState(boolean watched, long lastWatchMs, long finishedMs, long fileTimeOverrideMs) {
            this.watched = watched;
            this.lastWatchMs = lastWatchMs;
            this.finishedMs = finishedMs;
            this.fileTimeOverrideMs = fileTimeOverrideMs;
        }

        public static MarkerState from(State state) {
            if (state == null) return EMPTY;
            if (!state.watched && state.lastWatchMs == 0L && state.finishedMs == 0L && state.fileTimeOverrideMs == 0L)
                return EMPTY;
            return new MarkerState(state.watched, state.lastWatchMs, state.finishedMs, state.fileTimeOverrideMs);
        }
    }

    public static final class State {
        private long historyGeneration;
        private String identityUri;
        private long identityGeneration;
        public long positionMs, lastWatchMs, finishedMs, fileTimeOverrideMs, expiresMs;
        public int videoProcessing, decodeMode, decodeOptions, audioTrack = -1, videoTrack = -1;
        public long audioOffsetMs, subtitleSyncMs;
        public String externalAudioUri;
        public double subtitleSpeed = 1, playbackSpeed = 1;
        public int zoomMode = 0, zoomWidth, zoomHeight, panX, panY;
        public float aspectH, aspectV;
        public long repeatA = -1, repeatB = -1;
        public boolean watched, subtitleSelectionSet, subtitlesVisible = true;
        public final List<String> enabledSubtitleUris = new ArrayList<>();
        public final List<String> selectedSubtitleKeys = new ArrayList<>();
        public final List<String> loadedSubtitleUris = new ArrayList<>();
        public final Map<String, String> subtitleCompanions = new LinkedHashMap<>();

        /**
         * Fast, zero-allocation deterministic fingerprint over all persisted settings fields
         * (excluding positionMs, lastWatchMs, finishedMs, fileTimeOverrideMs, expiresMs, watched,
         * and historyGeneration) so paused user setting changes trigger a debounced checkpoint
         * while unchanged paused state performs zero flash writes.
         */
        public long settingsFingerprint() {
            long h = 0xcbf29ce484222325L;
            h = mix(h, videoProcessing);
            h = mix(h, decodeMode);
            h = mix(h, decodeOptions);
            h = mix(h, audioTrack);
            h = mix(h, videoTrack);
            h = mix(h, audioOffsetMs);
            h = mixString(h, externalAudioUri);
            h = mix(h, subtitleSyncMs);
            h = mix(h, Double.doubleToLongBits(subtitleSpeed));
            h = mix(h, Double.doubleToLongBits(playbackSpeed));
            h = mix(h, zoomMode);
            h = mix(h, zoomWidth);
            h = mix(h, zoomHeight);
            h = mix(h, panX);
            h = mix(h, panY);
            h = mix(h, Float.floatToIntBits(aspectH));
            h = mix(h, Float.floatToIntBits(aspectV));
            h = mix(h, repeatA);
            h = mix(h, repeatB);
            h = mix(h, subtitleSelectionSet ? 1L : 0L);
            h = mix(h, subtitlesVisible ? 1L : 0L);
            h = mixStrings(h, enabledSubtitleUris);
            h = mixStrings(h, selectedSubtitleKeys);
            h = mixStrings(h, loadedSubtitleUris);
            h = mix(h, subtitleCompanions.size());
            for (Map.Entry<String, String> entry : subtitleCompanions.entrySet()) {
                h = mixString(h, entry.getKey());
                h = mixString(h, entry.getValue());
            }
            return h;
        }

        private static long mix(long h, long v) {
            return (h ^ v) * 0x100000001b3L;
        }

        private static long mixString(long h, String s) {
            if (s == null) return mix(h, -1L);
            h = mix(h, s.length());
            for (int i = 0; i < s.length(); i++) {
                h = mix(h, s.charAt(i));
            }
            return h;
        }

        private static long mixStrings(long h, List<String> list) {
            h = mix(h, list.size());
            for (int i = 0; i < list.size(); i++) {
                h = mixString(h, list.get(i));
            }
            return h;
        }
    }

    public synchronized State read(Uri uri) {
        synchronized(HISTORY_LOCK) {
            State state = readSnapshot(uri); bind(state, uri); return state;
        }
    }

    /**
     * Read only library-display/sort marker fields without allocating State lists,
     * reading default playback preferences, or binding identity generations.
     * Expired snapshots delegate to read(uri) to preserve exact migration/cleanup semantics.
     * Synchronized on this before HISTORY_LOCK to preserve total lock order across expiry paths.
     */
    public synchronized MarkerState readMarkerState(Uri uri) {
        synchronized(HISTORY_LOCK) {
            String k = key(uri);
            String value = states.getString(k, null);
            if (value == null) return MarkerState.EMPTY;
            return parseMarkerState(uri, k, value, System.currentTimeMillis());
        }
    }

    /**
     * Batch-read library markers for a set of items under a single (this -> HISTORY_LOCK) acquisition.
     * Returns only non-empty marker entries; absent URIs correspond to MarkerState.EMPTY.
     * Never parses, migrates, or removes unrelated entries outside the requested items.
     */
    public synchronized Map<Uri, MarkerState> readMarkerStates(java.util.Collection<MediaItem> items) {
        if (items == null || items.isEmpty()) return Collections.emptyMap();
        synchronized(HISTORY_LOCK) {
            Map<String, ?> all = states.getAll();
            if (all.isEmpty()) return Collections.emptyMap();
            long now = System.currentTimeMillis();
            Map<Uri, MarkerState> out = null;
            if (all.size() * 2 <= items.size()) {
                // Index raw stored strings by canonical URI without parsing or mutating unrelated history.
                Map<String, String> rawByCanonical = null;
                for (Map.Entry<String, ?> entry : all.entrySet()) {
                    String prefKey = entry.getKey();
                    if (!prefKey.startsWith("uri:") || !(entry.getValue() instanceof String)) continue;
                    if (rawByCanonical == null) rawByCanonical = new java.util.HashMap<>();
                    rawByCanonical.put(prefKey.substring(4), (String) entry.getValue());
                }
                if (rawByCanonical == null) return Collections.emptyMap();
                for (MediaItem item : items) {
                    String canonical = canonicalIdentity(item.uri);
                    String raw = rawByCanonical.get(canonical);
                    if (raw == null) continue;
                    MarkerState ms = parseMarkerState(item.uri, "uri:" + canonical, raw, now);
                    if (ms != MarkerState.EMPTY) {
                        if (out == null) out = new java.util.HashMap<>();
                        out.put(item.uri, ms);
                    }
                }
            } else {
                for (MediaItem item : items) {
                    String prefKey = key(item.uri);
                    Object raw = all.get(prefKey);
                    if (!(raw instanceof String)) continue;
                    MarkerState ms = parseMarkerState(item.uri, prefKey, (String) raw, now);
                    if (ms != MarkerState.EMPTY) {
                        if (out == null) out = new java.util.HashMap<>();
                        out.put(item.uri, ms);
                    }
                }
            }
            return out == null ? Collections.<Uri, MarkerState>emptyMap() : out;
        }
    }

    private MarkerState parseMarkerState(Uri uri, String prefKey, String raw, long now) {
        CachedMarker cached = markerCache.get(prefKey);
        if (cached != null && (cached.raw == raw || cached.raw.equals(raw))) {
            if (cached.expiresMs == 0L || cached.expiresMs >= now) return cached.state;
        }
        try {
            JSONObject data = new JSONObject(raw);
            long expires = data.optLong("expiresMs", 0);
            if (expires > 0 && expires < now) {
                markerCache.remove(prefKey);
                Uri resolved = uri != null ? uri : Uri.parse(prefKey.substring(4));
                return MarkerState.from(read(resolved));
            }
            boolean watched = data.optBoolean("watched");
            long lastWatchMs = data.optLong("lastWatchMs");
            long finishedMs = data.optLong("finishedMs");
            long fileTimeOverrideMs = data.optLong("fileTimeOverrideMs");
            MarkerState result = (!watched && lastWatchMs == 0L && finishedMs == 0L && fileTimeOverrideMs == 0L)
                ? MarkerState.EMPTY
                : new MarkerState(watched, lastWatchMs, finishedMs, fileTimeOverrideMs);
            if (markerCache.size() >= MAX_MARKER_CACHE && !markerCache.containsKey(prefKey)) {
                markerCache.clear();
            }
            markerCache.put(prefKey, new CachedMarker(raw, result, expires));
            return result;
        } catch (JSONException e) {
            markerCache.remove(prefKey);
            if (!directoryGuard.pending()) states.edit().remove(prefKey).apply();
            return MarkerState.EMPTY;
        }
    }

    /** Release the in-memory raw JSON marker cache under memory pressure without mutating storage. */
    public synchronized void clearCache() {
        markerCache.clear();
    }
    private State readSnapshot(Uri uri) {
        String value = states.getString(key(uri), null);
        if (value == null) return freshState();
        try {
            JSONObject data = new JSONObject(value);
            long expires = data.optLong("expiresMs", 0);
            if (expires > 0 && expires < System.currentTimeMillis()) {
                if (libraryUri(uri)) {
                    // Older development builds expired content-backed state.
                    // Reset that playback cache once, retaining library marks.
                    State retained = freshState();
                    retained.lastWatchMs = data.optLong("lastWatchMs");
                    retained.finishedMs = data.optLong("finishedMs");
                    retained.fileTimeOverrideMs = data.optLong("fileTimeOverrideMs");
                    retained.watched = data.optBoolean("watched");
                    save(uri, retained);
                    return retained;
                }
                // API21 can complete a queued apply after the next synchronous playback save.
                // Finish expiry removal before exposing the fresh state to that save.
                if(!directoryGuard.blocks(uri.toString(),null))states.edit().remove(key(uri)).commit();
                return freshState();
            }
            State state = new State();
            state.historyGeneration = states.getLong("history-generation", 0);
            state.positionMs = Math.max(0, data.optLong("positionMs"));
            state.lastWatchMs = data.optLong("lastWatchMs"); state.finishedMs = data.optLong("finishedMs");
            state.fileTimeOverrideMs = data.optLong("fileTimeOverrideMs");
            state.expiresMs = expires; state.watched = data.optBoolean("watched");
            state.videoProcessing = data.optInt("videoProcessing", 0);
            state.decodeMode = data.optInt("decodeMode"); state.decodeOptions = data.optInt("decodeOptions");
            state.audioTrack = data.optInt("audioTrack", -1); state.videoTrack = data.optInt("videoTrack", -1);
            state.audioOffsetMs = data.optLong("audioOffsetMs"); state.externalAudioUri = nullString(data, "externalAudioUri");
            state.subtitleSyncMs = data.optLong("subtitleSyncMs"); state.subtitleSpeed = validSubtitleSpeed(data.optDouble("subtitleSpeed", 1));
            state.playbackSpeed = validPlaybackSpeed(data.optDouble("playbackSpeed", 1));
            state.zoomMode = data.optInt("zoomMode", 0); state.zoomWidth = data.optInt("zoomWidth"); state.zoomHeight = data.optInt("zoomHeight");
            state.panX = data.optInt("panX"); state.panY = data.optInt("panY");
            state.aspectH = (float) data.optDouble("aspectH", 0); state.aspectV = (float) data.optDouble("aspectV", 0);
            state.repeatA = data.optLong("repeatA", -1); state.repeatB = data.optLong("repeatB", -1);
            JSONArray subtitles = data.optJSONArray("enabledSubtitleUris");
            if (subtitles != null) for (int i = 0; i < subtitles.length(); i++) {
                String subtitle = subtitles.optString(i, ""); if (!subtitle.isEmpty()) state.enabledSubtitleUris.add(subtitle);
            }
            state.subtitleSelectionSet = data.optBoolean("subtitleSelectionSet", false);
            state.subtitlesVisible = data.optBoolean("subtitlesVisible", true);
            readStrings(data.optJSONArray("selectedSubtitleKeys"), state.selectedSubtitleKeys);
            readStrings(data.optJSONArray("loadedSubtitleUris"), state.loadedSubtitleUris);
            JSONObject pairs = data.optJSONObject("subtitleCompanions");
            if (pairs != null) {
                java.util.Iterator<String> keys = pairs.keys();
                while (keys.hasNext()) { String source = keys.next(), companion = pairs.optString(source, "");
                    if (!source.isEmpty() && !companion.isEmpty()) state.subtitleCompanions.put(source, companion);
                }
            }
            // Old snapshots only recorded enabled external URI strings.
            if (!data.has("subtitleSelectionSet") && !state.enabledSubtitleUris.isEmpty()) {
                state.subtitleSelectionSet = true;
                for (String source : state.enabledSubtitleUris)
                    state.selectedSubtitleKeys.add("external:" + source);
            }
            for (String source : state.enabledSubtitleUris)
                if (!state.loadedSubtitleUris.contains(source)) state.loadedSubtitleUris.add(source);
            return state;
        } catch (JSONException e) { if(!directoryGuard.pending())states.edit().remove(key(uri)).apply(); return freshState(); }
    }

    public synchronized boolean save(Uri uri, State state) { return save(uri, state, false); }
    /** Update memory now; write periodic progress without blocking the UI thread. */
    public synchronized boolean saveAsync(Uri uri, State state) { return save(uri, state, true); }
    /** Playback progress must not overwrite concurrent library marker edits. */
    public synchronized boolean savePlayback(Uri uri,State state,boolean asynchronous) {
        synchronized(HISTORY_LOCK) {
            if(!acceptIdentity(uri,state))return false;
            State latest=read(uri);
            state.finishedMs=latest.finishedMs;state.fileTimeOverrideMs=latest.fileTimeOverrideMs;
            state.watched=latest.watched;
            return save(uri,state,asynchronous);
        }
    }
    /** Stored completion is separate from live settings used by a continuing loop. */
    public synchronized boolean saveCompleted(Uri uri,State live) {
        synchronized(HISTORY_LOCK) {
            if(!acceptIdentity(uri,live))return false;
            State latest=read(uri);long now=System.currentTimeMillis();
            live.lastWatchMs=now;live.finishedMs=now;live.watched=true;
            live.fileTimeOverrideMs=latest.fileTimeOverrideMs;
            State persisted=preferences.getBoolean("remember_selections",true)?live:freshState();
            try {
                persisted.expiresMs=libraryUri(uri)?0:now+REMOTE_RETENTION_MS;
                JSONObject data=snapshot(persisted);data.put("positionMs",0);data.put("repeatA",-1);data.put("repeatB",-1);
                data.put("lastWatchMs",now);data.put("finishedMs",now);data.put("watched",true);
                data.put("fileTimeOverrideMs",latest.fileTimeOverrideMs);
                return states.edit().putString(key(uri),data.toString()).commit();
            }catch(JSONException failure){return false;}
        }
    }
    private boolean save(Uri uri, State state, boolean asynchronous) {
        synchronized(HISTORY_LOCK) {
        // A live session opened before Clear history must not restore its old snapshot.
        if (!acceptIdentity(uri,state)) return false;
        state.expiresMs = libraryUri(uri) ? 0 : System.currentTimeMillis() + REMOTE_RETENTION_MS;
        try {
            SharedPreferences.Editor edit = states.edit().putString(key(uri), snapshot(state).toString());
            if (asynchronous) { edit.apply(); return true; }
            return edit.commit();
        } catch (JSONException e) { return false; }
        }
    }
    private static JSONObject snapshot(State state) throws JSONException {
            JSONObject data = new JSONObject();
            data.put("positionMs", Math.max(0, state.positionMs));
            data.put("lastWatchMs", state.lastWatchMs); data.put("finishedMs", state.finishedMs); data.put("watched", state.watched);
            data.put("fileTimeOverrideMs", state.fileTimeOverrideMs);
            data.put("videoProcessing", state.videoProcessing);
            data.put("expiresMs", state.expiresMs); data.put("decodeMode", state.decodeMode); data.put("decodeOptions", state.decodeOptions);
            data.put("audioTrack", state.audioTrack); data.put("videoTrack", state.videoTrack); data.put("audioOffsetMs", state.audioOffsetMs);
            data.put("externalAudioUri", storedUri(state.externalAudioUri)); data.put("subtitleSyncMs", state.subtitleSyncMs);
            data.put("subtitleSpeed", validSubtitleSpeed(state.subtitleSpeed)); data.put("playbackSpeed", validPlaybackSpeed(state.playbackSpeed));
            data.put("zoomMode", state.zoomMode); data.put("zoomWidth", state.zoomWidth); data.put("zoomHeight", state.zoomHeight);
            data.put("panX", state.panX); data.put("panY", state.panY); data.put("aspectH", state.aspectH); data.put("aspectV", state.aspectV);
            data.put("repeatA", state.repeatA); data.put("repeatB", state.repeatB); data.put("enabledSubtitleUris", storedUris(state.enabledSubtitleUris));
            data.put("subtitleSelectionSet", state.subtitleSelectionSet);
            data.put("subtitlesVisible", state.subtitlesVisible);
            data.put("selectedSubtitleKeys", storedSubtitleKeys(state.selectedSubtitleKeys));
            data.put("loadedSubtitleUris", storedUris(state.loadedSubtitleUris));
            data.put("subtitleCompanions", storedCompanions(state.subtitleCompanions));
            return data;
    }
    private static String storedUri(String value) { return value == null ? null : NetworkRequest.sanitizedUri(value); }
    private static JSONArray storedUris(List<String> values) {
        JSONArray result = new JSONArray();
        for (String value : values) result.put(storedUri(value));
        return result;
    }
    private static JSONArray storedSubtitleKeys(List<String> values) {
        JSONArray result = new JSONArray();
        for (String value : values) result.put(value != null && value.startsWith("external:")
            ? "external:" + NetworkRequest.sanitizedUri(value.substring(9)) : value);
        return result;
    }
    private static JSONObject storedCompanions(Map<String,String> values) throws JSONException {
        JSONObject result = new JSONObject();
        for (Map.Entry<String,String> entry : values.entrySet()) {
            String key = NetworkRequest.sanitizedUri(entry.getKey()), value = storedUri(entry.getValue());
            String previous = result.optString(key, null);
            if (result.has(key) && (value == null ? previous != null : !value.equals(previous)))
                throw new JSONException("Conflicting sanitized subtitle companion");
            result.put(key, value);
        }
        return result;
    }
    /** All saved media, including unscanned identities; age overrides survive. */
    public synchronized boolean clearHistory() {
        synchronized(HISTORY_LOCK) {
        long generation = states.getLong("history-generation", 0) + 1;
        SharedPreferences.Editor edit = states.edit();
        try {
            for (String name : states.getAll().keySet()) if (name.startsWith("uri:")) {
                Uri uri = Uri.parse(name.substring(4)); State old = read(uri);
                if (old.fileTimeOverrideMs == 0) edit.remove(name);
                else {
                    State fresh = freshState(); fresh.fileTimeOverrideMs = old.fileTimeOverrideMs;
                    fresh.expiresMs = libraryUri(uri) ? 0 : System.currentTimeMillis() + REMOTE_RETENTION_MS;
                    edit.putString(name, snapshot(fresh).toString());
                }
            }
            for (String name : states.getAll().keySet()) if (name.startsWith("uri-generation:") || name.startsWith("pending-migration:")) edit.remove(name);
            if (!edit.putLong("history-generation", generation).commit()) return false;
        } catch (JSONException failure) { return false; }
        SharedPreferences.Editor historyEdit = preferences.edit().remove("search_history").remove("url_history").remove("last_url")
            .remove("subtitle_query_history").remove("recent_media").remove("last_media_uri")
            .remove("last_media_title");
        for (String name : preferences.getAll().keySet()) if (name.startsWith("media_title:")) historyEdit.remove(name);
        return historyEdit.commit();
        }
    }
    public synchronized boolean clearPosition(Uri uri) {
        State state = read(uri); state.positionMs = 0; state.repeatA = -1; state.repeatB = -1;
        return save(uri, state);
    }
    public synchronized boolean markWatched(Uri uri, boolean watched, boolean finished) {
        State state = read(uri); state.watched = watched; state.lastWatchMs = System.currentTimeMillis();
        if (finished) { state.finishedMs = state.lastWatchMs; state.positionMs = 0; state.repeatA = -1; state.repeatB = -1; }
        return save(uri, state);
    }
    public synchronized boolean markAs(Uri uri, LibraryMarkers.Marker marker) {
        State state = read(uri);
        LibraryMarkers.Snapshot next = LibraryMarkers.apply(marker, state.lastWatchMs,
            state.finishedMs, state.fileTimeOverrideMs, System.currentTimeMillis());
        state.lastWatchMs = next.lastWatchMs; state.finishedMs = next.finishedMs;
        state.fileTimeOverrideMs = next.fileTimeOverrideMs; state.watched = next.watched;
        return save(uri, state);
    }
    public synchronized boolean remove(Uri uri) {
        return remove(uri, false);
    }
    synchronized boolean removeForTransfer(Uri uri) {
        return remove(uri, true);
    }
    private boolean blockedByGuard(boolean forTransfer) {
        return forTransfer
            ? (!FolderTransfer.isRunning() || directoryGuard.pendingExceptTransfer())
            : directoryGuard.pending();
    }
    private boolean remove(Uri uri, boolean forTransfer) {
        synchronized(HISTORY_LOCK) {
            if(blockedByGuard(forTransfer))return false;
            String identity=canonicalIdentity(uri);
            if(!repairPendingMigrations(forTransfer))return failedMigration(Collections.singletonMap(identity,""));
            try {
                Map<String,String> moves=Collections.singletonMap(identity, ""), titles=Collections.emptyMap();
                String pending=pendingKey(), request=migrationRequest(moves,titles);
                if (!states.edit().remove(key(uri)).putLong(generationKey(uri.toString()), nextGeneration(uri.toString())).putString(pending,request).commit()) return false;
                return finishMetadata(pending,moves,titles);
            } catch(JSONException failure) { return false; }
        }
    }
    /** Pass acknowledged deletions and broken default tracks; live explicit companion bindings survive. */
    public synchronized boolean forgetDeletedFiles(java.util.Set<Uri> deletedMedia,
            java.util.Set<Uri> deletedSubtitles, java.util.Set<Uri> brokenSubtitleTracks) {
        return changeDeletedFiles(deletedMedia,deletedSubtitles,brokenSubtitleTracks,true);
    }
    /** Validate pending repair and prospective references before the caller mutates storage. */
    public synchronized boolean canForgetDeletedFiles(java.util.Set<Uri> deletedMedia,
            java.util.Set<Uri> deletedSubtitles, java.util.Set<Uri> brokenSubtitleTracks) {
        return changeDeletedFiles(deletedMedia,deletedSubtitles,brokenSubtitleTracks,false);
    }
    private boolean changeDeletedFiles(java.util.Set<Uri> deletedMedia,java.util.Set<Uri> deletedSubtitles,
            java.util.Set<Uri> brokenSubtitleTracks,boolean apply) {
        synchronized(HISTORY_LOCK) {
            if(directoryGuard.pending())return false;
            java.util.Set<String> media=uriStrings(deletedMedia), subtitles=uriStrings(deletedSubtitles), broken=uriStrings(brokenSubtitleTracks);
            if(media==null || subtitles==null || broken==null)return false;
            if(media.isEmpty() && subtitles.isEmpty() && broken.isEmpty())return true;
            if(!repairPendingMigrations())return apply?failedPruning():false;
            try {
                Map<String,JSONObject> snapshots=new LinkedHashMap<>();
                java.util.Set<String> inferred=new java.util.HashSet<>(broken);
                boolean prune=!subtitles.isEmpty() || !broken.isEmpty();
                for(Map.Entry<String,?> entry:states.getAll().entrySet())if(prune && entry.getKey().startsWith("uri:")) {
                    JSONObject data=new JSONObject((String)entry.getValue());snapshots.put(entry.getKey().substring(4),data);
                    JSONObject pairs=data.optJSONObject("subtitleCompanions");
                    if(pairs!=null) {
                        java.util.Iterator<String> keys=pairs.keys();
                        while(keys.hasNext()){String index=keys.next();if(subtitles.contains(pairs.getString(index)))inferred.add(index);}
                    }
                }
                Map<String,String> moves=new LinkedHashMap<>();for(String uri:media)moves.put(uri,"");
                Map<String,String> titles=Collections.emptyMap();
                if(!moves.isEmpty())historyChanges(moves,titles);
                SharedPreferences.Editor edit=states.edit();
                java.util.Set<String> invalidated=new java.util.HashSet<>(media);
                for(String uri:media)edit.remove(key(uri));
                for(Map.Entry<String,JSONObject> entry:snapshots.entrySet()) {
                    String uri=entry.getKey();
                    if(media.contains(uri))continue;
                    JSONObject pairs=entry.getValue().optJSONObject("subtitleCompanions");
                    java.util.Set<String> unusable=new java.util.HashSet<>(subtitles);
                    for(String track:inferred) {
                        String companion=pairs==null?null:pairs.optString(track,null);
                        if(companion==null || companion.isEmpty() || subtitles.contains(companion))unusable.add(track);
                    }
                    if(pruneSubtitleReferences(entry.getValue(),unusable,subtitles)) {
                        edit.putString(key(uri),entry.getValue().toString());invalidated.add(uri);
                    }
                }
                for(String uri:invalidated)edit.putLong(generationKey(uri),nextGeneration(uri));
                String pending=null;
                if(!moves.isEmpty()){pending=pendingKey();edit.putString(pending,migrationRequest(moves,titles));}
                if(!apply)return true;
                if(!edit.commit())return failedPruning();
                return pending==null || finishMetadata(pending,moves,titles);
            }catch(JSONException | ClassCastException malformed){return apply?failedPruning():false;}
        }
    }
    private static java.util.Set<String> uriStrings(java.util.Set<Uri> values) {
        if(values==null)return null;
        java.util.Set<String> result=new java.util.HashSet<>();
        for(Uri uri:values){if(uri==null || uri.toString().isEmpty())return null;result.add(NetworkRequest.sanitizedUri(uri.toString()));}
        return result;
    }
    private boolean failedPruning() {
        // Unknown malformed dependencies can belong to any live media snapshot. Keep stored bodies.
        Object epoch=states.getAll().get("history-generation");long generation=epoch instanceof Long?(Long)epoch:0;
        states.edit().putLong("history-generation",generation==Long.MAX_VALUE?0:generation+1).commit();return false;
    }
    private static boolean pruneSubtitleReferences(JSONObject data,java.util.Set<String> unusable,
            java.util.Set<String> deleted) throws JSONException {
        String before=data.toString();
        for(String field:new String[]{"loadedSubtitleUris","enabledSubtitleUris","selectedSubtitleKeys"}) {
            JSONArray values=data.optJSONArray(field);if(values==null)continue;
            JSONArray kept=new JSONArray();
            for(int index=0;index<values.length();index++) {
                String value=values.getString(index),uri=value;
                if(field.equals("selectedSubtitleKeys")) {
                    if(!value.startsWith("external:")){kept.put(value);continue;}
                    uri=value.substring(9);
                }
                if(!unusable.contains(uri))kept.put(value);
            }
            data.put(field,kept);
        }
        JSONObject pairs=data.optJSONObject("subtitleCompanions");
        if(pairs!=null) {
            JSONObject kept=new JSONObject();java.util.Iterator<String> keys=pairs.keys();
            while(keys.hasNext()){String key=keys.next(),value=pairs.getString(key);if(!unusable.contains(key)&&!deleted.contains(value))kept.put(key,value);}
            data.put("subtitleCompanions",kept);
        }
        return !before.equals(data.toString());
    }
    /** Global marker selection includes saved remote/unavailable identities. */
    public synchronized Uri lastPlayedUri() {
        synchronized(HISTORY_LOCK) {
            Uri candidate = null; long latest = 0;
            long now = System.currentTimeMillis();
            for (Map.Entry<String, ?> entry : states.getAll().entrySet()) {
                String name = entry.getKey();
                if (!name.startsWith("uri:") || !(entry.getValue() instanceof String)) continue;
                MarkerState ms = parseMarkerState(null, name, (String) entry.getValue(), now);
                if (ms.lastWatchMs > latest) {
                    latest = ms.lastWatchMs;
                    candidate = Uri.parse(name.substring(4));
                }
            }
            return candidate;
        }
    }
    public synchronized boolean remap(Uri oldUri, Uri newUri) {
        return remap(oldUri, newUri, Collections.<Uri,Uri>emptyMap(), null);
    }
    public synchronized boolean remap(Uri oldUri, Uri newUri, Map<Uri,Uri> related, String newTitle) {
        return remap(oldUri, newUri, related, newTitle, false);
    }
    synchronized boolean remapForTransfer(Uri oldUri, Uri newUri, Map<Uri,Uri> related, String newTitle) {
        return remap(oldUri, newUri, related, newTitle, true);
    }
    private boolean remap(Uri oldUri, Uri newUri, Map<Uri,Uri> related, String newTitle, boolean forTransfer) {
        synchronized(HISTORY_LOCK) {
            if(blockedByGuard(forTransfer))return false;
            if (oldUri.equals(newUri) && related.isEmpty() && newTitle == null) return true;
            LinkedHashMap<String,String> moves = new LinkedHashMap<>();
            for (Map.Entry<Uri,Uri> entry : related.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) return false;
                moves.put(canonicalIdentity(entry.getKey()), canonicalIdentity(entry.getValue()));
            }
            String old = canonicalIdentity(oldUri), next = canonicalIdentity(newUri);
            if (moves.containsKey(old) && !next.equals(moves.get(old))) return false;
            moves.put(old, next);
            Map<String,String> titles = new LinkedHashMap<>();
            if (newTitle != null) titles.put(next, NetworkRequest.sanitizedTitle(newTitle));
            return migrate(moves, titles, forTransfer);
        }
    }
    private boolean migrate(Map<String,String> moves, Map<String,String> titles, boolean forTransfer) {
        try {
            String request=migrationRequest(moves,titles);
            for(Map.Entry<String,?> entry:states.getAll().entrySet())
                if(entry.getKey().startsWith("pending-migration:") && request.equals(entry.getValue()))
                    return finishMetadata(entry.getKey(),moves,titles);
            if(!repairPendingMigrations(forTransfer))return failedMigration(moves);
            java.util.HashSet<String> destinations = new java.util.HashSet<>();
            for (Map.Entry<String,String> entry : moves.entrySet()) {
                if (!destinations.add(entry.getValue())) return failedMigration(moves);
                if (!entry.getKey().equals(entry.getValue()) && states.contains(key(entry.getValue()))) return failedMigration(moves);
            }
            // Validate metadata before state migration, while still invalidating physical identities on failure.
            historyChanges(moves, titles);
            SharedPreferences.Editor edit = states.edit();
            java.util.HashSet<String> invalidated = new java.util.HashSet<>();
            invalidated.addAll(titles.keySet());
            for (Map.Entry<String,String> entry : moves.entrySet()) if (!entry.getKey().equals(entry.getValue())) {
                invalidated.add(entry.getKey()); invalidated.add(entry.getValue());
            }
            for (Map.Entry<String,?> entry : states.getAll().entrySet()) if (entry.getKey().startsWith("uri:")) {
                String source = entry.getKey().substring(4), destination = mapped(source, moves);
                JSONObject data = new JSONObject((String)entry.getValue());
                boolean changed = rewriteReferences(data, moves);
                if (!source.equals(destination)) {
                    edit.remove(entry.getKey());
                    data.put("expiresMs", libraryUri(Uri.parse(destination)) ? 0 : System.currentTimeMillis() + REMOTE_RETENTION_MS);
                }
                if (changed || !source.equals(destination)) {
                    edit.putString(key(destination), data.toString());
                    invalidated.add(source); invalidated.add(destination);
                }
            }
            for (String uri : invalidated) edit.putLong(generationKey(uri), nextGeneration(uri));
            String pending=pendingKey(); edit.putString(pending,request);
            if (!edit.commit()) return false;
            return finishMetadata(pending,moves,titles);
        } catch(JSONException | ClassCastException failure) { return failedMigration(moves); }
    }
    private boolean failedMigration(Map<String,String> moves) {
        SharedPreferences.Editor edit=states.edit();
        java.util.HashSet<String> identities=new java.util.HashSet<>(moves.keySet());identities.addAll(moves.values());
        for(String uri:identities)if(!uri.isEmpty())edit.putLong(generationKey(uri),nextGeneration(uri));
        edit.commit(); return false;
    }
    private boolean finishMetadata(String pending,Map<String,String> moves,Map<String,String> titles)throws JSONException {
        // A durable state-side record lets a second-file failure repair metadata without replaying storage.
        if(!historyChanges(moves,titles).commit())return false;
        return states.edit().remove(pending).commit();
    }
    public synchronized boolean repairPendingMigrations() {
        return repairPendingMigrations(false);
    }
    synchronized boolean repairPendingMigrationsForTransfer() {
        return repairPendingMigrations(true);
    }
    private boolean repairPendingMigrations(boolean forTransfer) {
        synchronized(HISTORY_LOCK) {
            if(blockedByGuard(forTransfer))return false;
            int pendingCount=0;
            for(String key:states.getAll().keySet())if(key.startsWith("pending-migration:"))pendingCount++;
            if(pendingCount>1)return false; // Ambiguous legacy ordering requires explicit repair, not arbitrary replay.
            boolean complete=true;
            for(Map.Entry<String,?> entry:states.getAll().entrySet())if(entry.getKey().startsWith("pending-migration:")) {
                try {
                    JSONObject request=new JSONObject((String)entry.getValue());
                    if(!finishMetadata(entry.getKey(),stringMap(request.getJSONObject("moves")),stringMap(request.getJSONObject("titles"))))complete=false;
                }catch(JSONException|ClassCastException failure){complete=false;}
            }
            return complete;
        }
    }
    private static String pendingKey() { return "pending-migration:"+java.util.UUID.randomUUID(); }
    private static String migrationRequest(Map<String,String> moves,Map<String,String> titles)throws JSONException {
        return new JSONObject().put("moves",new JSONObject(new java.util.TreeMap<>(moves)))
            .put("titles",new JSONObject(new java.util.TreeMap<>(titles))).toString();
    }
    private static Map<String,String> stringMap(JSONObject object)throws JSONException {
        Map<String,String> values=new LinkedHashMap<>();java.util.Iterator<String> keys=object.keys();
        while(keys.hasNext()){String key=keys.next();values.put(key,object.getString(key));}return values;
    }
    private SharedPreferences.Editor historyChanges(Map<String,String> moves, Map<String,String> titles) throws JSONException {
        SharedPreferences.Editor edit = preferences.edit();
        if (preferences.contains("recent_media")) {
            JSONArray before = new JSONArray(preferences.getString("recent_media", "[]")), after = new JSONArray();
            java.util.HashSet<String> seen = new java.util.HashSet<>();
            for (int i=0; i<before.length(); i++) {
                JSONObject item = before.getJSONObject(i); String value = mapped(item.getString("value"), moves);
                if (!value.isEmpty() && seen.add(value)) { item.put("value",value); after.put(item); }
            }
            edit.putString("recent_media",after.toString());
        }
        String last = preferences.getString("last_media_uri",null);
        if (last != null) {
            String next = mapped(NetworkRequest.sanitizedUri(last),moves);
            if (next.isEmpty()) edit.remove("last_media_uri").remove("last_media_title");
            else {
                edit.putString("last_media_uri",next);
                String title = titles.containsKey(next) ? titles.get(next) : preferences.getString("last_media_title",null);
                if (title != null) edit.putString("last_media_title",NetworkRequest.sanitizedTitle(title));
            }
        }
        for (Map.Entry<String,String> move : moves.entrySet()) {
            String old = "media_title:"+move.getKey(), next = "media_title:"+move.getValue();
            if (!move.getKey().equals(move.getValue())) {
                edit.remove(old);
                if (!move.getValue().isEmpty() && preferences.contains(old))
                    edit.putString(next,NetworkRequest.sanitizedTitle(preferences.getString(old,"Video")));
            }
        }
        for (Map.Entry<String,String> title : titles.entrySet())
            edit.putString("media_title:"+NetworkRequest.sanitizedUri(title.getKey()),NetworkRequest.sanitizedTitle(title.getValue()));
        return edit;
    }
    static boolean rewriteReferences(JSONObject data, Map<String,String> moves) throws JSONException {
        String before = data.toString();
        for (String field : new String[]{"enabledSubtitleUris","loadedSubtitleUris","selectedSubtitleKeys"}) {
            JSONArray values = data.optJSONArray(field); if (values == null) continue;
            JSONArray rewritten = new JSONArray(); java.util.HashSet<String> seen = new java.util.HashSet<>();
            for (int i=0; i<values.length(); i++) {
                String value = values.getString(i);
                if (field.equals("selectedSubtitleKeys")) {
                    if (value.startsWith("external:")) value = "external:" + mapped(value.substring(9),moves);
                } else value = mapped(value,moves);
                if (seen.add(value)) rewritten.put(value);
            }
            data.put(field,rewritten);
        }
        JSONObject pairs = data.optJSONObject("subtitleCompanions");
        if (pairs != null) {
            JSONObject rewritten = new JSONObject(); java.util.Iterator<String> keys = pairs.keys();
            while (keys.hasNext()) {
                String key=keys.next(), next=mapped(key,moves), value=mapped(pairs.getString(key),moves);
                if (rewritten.has(next) && !value.equals(rewritten.getString(next))) throw new JSONException("Conflicting subtitle companion");
                rewritten.put(next,value);
            }
            data.put("subtitleCompanions",rewritten);
        }
        String audio = nullString(data,"externalAudioUri");
        if (audio != null) data.put("externalAudioUri",mapped(audio,moves));
        return !before.equals(data.toString());
    }
    private static String mapped(String value, Map<String,String> moves) {
        return NetworkRequest.sanitizedUri(moves.containsKey(value) ? moves.get(value) : value);
    }
    private void bind(State state, Uri uri) {
        state.identityUri = canonicalIdentity(uri); state.identityGeneration = states.getLong(generationKey(state.identityUri),0);
    }
    private boolean acceptIdentity(Uri uri, State state) {
        String id = canonicalIdentity(uri);
        if (directoryGuard.blocks(id,state) || !isCurrentState(state)
                || state.identityUri != null && !state.identityUri.equals(id)) return false;
        if (state.identityUri == null) bind(state,uri);
        return true;
    }
    private long nextGeneration(String uri) { return states.getLong(generationKey(uri),0)+1; }
    private static String generationKey(String uri) {
        return "uri-generation:" + (isPlainLocalUri(uri) ? uri : NetworkRequest.sanitizedUri(uri));
    }
    public synchronized void prune() {
        synchronized(HISTORY_LOCK) {
        if(directoryGuard.pending())return;
        long now = System.currentTimeMillis(); SharedPreferences.Editor editor = states.edit();
        for (Map.Entry<String, ?> entry : states.getAll().entrySet()) {
            if (!(entry.getValue() instanceof String)) continue;
            try {
                long expires = new JSONObject((String) entry.getValue()).optLong("expiresMs");
                if (expires > 0 && expires < now) {
                    if (entry.getKey().startsWith("uri:") && libraryUri(Uri.parse(entry.getKey().substring("uri:".length()))))
                        read(Uri.parse(entry.getKey().substring("uri:".length())));
                    else editor.remove(entry.getKey());
                }
            } catch (JSONException e) { editor.remove(entry.getKey()); }
        }
        editor.apply();
        }
    }
    private static boolean libraryUri(Uri uri) {
        return "file".equalsIgnoreCase(uri.getScheme()) || "content".equalsIgnoreCase(uri.getScheme());
    }
    public State freshState() {
        State state = new State();
        state.historyGeneration = states.getLong("history-generation", 0);
        state.videoProcessing = VideoProcessing.defaultProcessing(integerPreference("default_deinterlacer", 0));
        state.playbackSpeed = validPlaybackSpeed(integerPreference("default_playback_speed", 100) / 100.0);
        state.audioOffsetMs = Math.round(floatPreference("audio_delay", 0) * 1000);
        state.subtitleSyncMs = Math.round(floatPreference("subtitle_default_sync", 0) * 1000);
        state.zoomMode = integerPreference("video_zoom", 0);
        return state;
    }
    public String resumePolicy() { return preferences.getString("resume_last", "ask"); }
    public int libraryView() { return integerPreference("library_view_mode", 0); }
    /** ListPreference writes strings. Never migrate these to integers on read. */
    public static long seekStepMs(SharedPreferences preferences) {
        int seconds = 10;
        try {
            String value = preferences.getString("seek_step_seconds", "10");
            if (value != null) seconds = Integer.parseInt(value.trim());
        } catch (ClassCastException legacy) {
            Object value = preferences.getAll().get("seek_step_seconds");
            if (value instanceof Number) seconds = ((Number) value).intValue();
        } catch (NumberFormatException malformed) {
            // Keep the default for an invalid stored interval.
        }
        return Math.max(1, Math.min(300, seconds)) * 1000L;
    }
    public boolean grid() { return preferences.getBoolean("grid", false); }
    /** Accept and migrate early EditTextPreference string values before typed consumers read them. */
    public int integerPreference(String key, int fallback) {
        synchronized(HISTORY_LOCK) {
        try { return preferences.getInt(key, fallback); } catch (ClassCastException legacy) { }
        Object value = preferences.getAll().get(key);
        if (value instanceof Integer) return (Integer) value;
        if (value instanceof String) try {
            int migrated = Integer.parseInt((String) value); preferences.edit().putInt(key, migrated).apply(); return migrated;
        } catch (NumberFormatException ignored) { }
        if (value != null) preferences.edit().putInt(key, fallback).apply();
        return fallback;
        }
    }
    public float floatPreference(String key, float fallback) {
        synchronized(HISTORY_LOCK) {
        try { return preferences.getFloat(key, fallback); } catch (ClassCastException legacy) { }
        Object value = preferences.getAll().get(key);
        if (value instanceof Float) return (Float) value;
        if (value instanceof String || value instanceof Number) try {
            float migrated = Float.parseFloat(value.toString());
            if (!Float.isNaN(migrated) && !Float.isInfinite(migrated)) { preferences.edit().putFloat(key, migrated).apply(); return migrated; }
        } catch (NumberFormatException ignored) { }
        if (value != null) preferences.edit().putFloat(key, fallback).apply();
        return fallback;
        }
    }
    public synchronized void recordHistory(String name, String value) {
        synchronized(HISTORY_LOCK) {
        if (value == null || value.trim().isEmpty()) return;
        if(!"search_history".equals(name))value = value.trim();
        if ("recent_media".equals(name) || "url_history".equals(name)) {
            value = NetworkRequest.sanitizedUri(value);
            if (value.isEmpty() || directoryGuard.blocks(value, null)) return;
        }
        preferences.edit().putString(name,newHistory(name,value).toString()).apply();
        }
    }
    /** Keep Open URL history and its current form value under the same directory writer gate. */
    public synchronized boolean rememberUrl(String value) {
        synchronized(HISTORY_LOCK) {
            if(value==null||value.trim().isEmpty())return false;
            value=NetworkRequest.sanitizedUri(value);
            if(value.isEmpty() || directoryGuard.blocks(value,null))return false;
            return preferences.edit().putString("url_history",newHistory("url_history",value).toString()).putString("last_url",value).commit();
        }
    }
    public synchronized boolean rememberMedia(Uri uri,State state,String title,boolean last) {
        synchronized(HISTORY_LOCK) {
            if(!acceptIdentity(uri,state))return false;
            String stored = canonicalIdentity(uri), storedTitle = NetworkRequest.sanitizedTitle(title);
            SharedPreferences.Editor edit=preferences.edit().putString("recent_media",newHistory("recent_media",stored).toString())
                .putString("media_title:"+stored,storedTitle);
            if(last)edit.putString("last_media_uri",stored).putString("last_media_title",storedTitle);
            return edit.commit();
        }
    }
    private JSONArray newHistory(String name,String value) {
        if("search_history".equals(name))return newSearchHistory(value);
        boolean media = "recent_media".equals(name) || "url_history".equals(name);
        if (media) value = NetworkRequest.sanitizedUri(value);
        JSONArray history = new JSONArray();
        java.util.Set<String> seen = new java.util.HashSet<>();
        try {
            JSONObject newest = new JSONObject(); newest.put("value", value); newest.put("at", System.currentTimeMillis()); history.put(newest);
            seen.add(value.toLowerCase(java.util.Locale.US));
            JSONArray old = new JSONArray(preferences.getString(name, "[]"));
            long cutoff = System.currentTimeMillis() - 60L * 24 * 60 * 60 * 1000;
            for (int i = 0; i < old.length() && history.length() < 50; i++) {
                JSONObject entry = old.optJSONObject(i);
                if (entry == null || entry.optLong("at") < cutoff) continue;
                String oldValue = entry.optString("value");
                if (media) oldValue = NetworkRequest.sanitizedUri(oldValue);
                if (!oldValue.isEmpty() && seen.add(oldValue.toLowerCase(java.util.Locale.US))) {
                    entry.put("value",oldValue); history.put(entry);
                }
            }
        } catch (JSONException ignored) { }
        return history;
    }
    private JSONArray newSearchHistory(String value) {
        List<JSONObject> items=new ArrayList<>();java.util.Set<String> seen=new java.util.HashSet<>();
        long now=System.currentTimeMillis()/1000*1000,cutoff=now-60L*24*60*60*1000;
        try {
            items.add(new JSONObject().put("value",value).put("at",now));seen.add(value);
            JSONArray old=new JSONArray(preferences.getString("search_history","[]"));
            for(int i=0;i<old.length();i++) {
                JSONObject item=old.optJSONObject(i);
                if(item!=null && item.optLong("at")>=cutoff && seen.add(item.optString("value")))items.add(item);
            }
        }catch(JSONException ignored) { }
        Collections.sort(items,(a,b)->Long.compare(b.optLong("at"),a.optLong("at")));
        JSONArray result=new JSONArray();for(JSONObject item:items)result.put(item);return result;
    }
    public List<String> history(String name) {
        List<String> result = new ArrayList<>();
        try {
            JSONArray entries = new JSONArray(preferences.getString(name, "[]"));
            if("search_history".equals(name)) {
                List<JSONObject> items=new ArrayList<>();for(int i=0;i<entries.length();i++)if(entries.optJSONObject(i)!=null)items.add(entries.optJSONObject(i));
                Collections.sort(items,(a,b)->Long.compare(b.optLong("at"),a.optLong("at")));
                java.util.Set<String> seen=new java.util.HashSet<>();for(JSONObject item:items)if(seen.add(item.optString("value")))result.add(item.optString("value"));
                return Collections.unmodifiableList(result);
            }
            long cutoff = System.currentTimeMillis() - 60L * 24 * 60 * 60 * 1000;
            boolean media = "recent_media".equals(name) || "url_history".equals(name);
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.optJSONObject(i);
                if (entry == null || entry.optLong("at") < cutoff) continue;
                String value = entry.optString("value");
                if (media) value = NetworkRequest.sanitizedUri(value);
                if (!value.isEmpty() && (!media || seen.add(value.toLowerCase(java.util.Locale.US)))) result.add(value);
            }
        } catch (JSONException ignored) { }
        return Collections.unmodifiableList(result);
    }
    private static boolean isPlainLocalUri(String raw) {
        if (raw == null) return false;
        int len = raw.length();
        if (len < 6 || raw.charAt(0) <= ' ' || raw.charAt(len - 1) <= ' ') return false;
        return raw.startsWith("file:") || raw.startsWith("content:");
    }
    private static String canonicalIdentity(Uri uri) {
        if (uri == null) throw new IllegalArgumentException("URI required");
        String raw = uri.toString();
        return isPlainLocalUri(raw) ? raw : NetworkRequest.sanitizedUri(raw);
    }
    private static String key(Uri uri) { return "uri:" + canonicalIdentity(uri); }
    private static String key(String uri) {
        return "uri:" + (isPlainLocalUri(uri) ? uri : NetworkRequest.sanitizedUri(uri));
    }
    private static void readStrings(JSONArray array, List<String> target) {
        if (array == null) return;
        for (int i = 0; i < array.length(); i++) {
            String value = array.optString(i, "");
            if (!value.isEmpty() && !target.contains(value)) target.add(value);
        }
    }
    private static String nullString(JSONObject data, String key) { return data.isNull(key) ? null : data.optString(key, null); }
    private static double validPlaybackSpeed(double speed) {
        return Double.isNaN(speed) || Double.isInfinite(speed) ? 1 : Math.max(.25, Math.min(4, speed));
    }
    private static double validSubtitleSpeed(double speed) {
        return Double.isNaN(speed) || Double.isInfinite(speed) ? 1 : Math.max(.001, speed);
    }
}
