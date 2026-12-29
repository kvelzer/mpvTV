// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.player;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import io.github.kvelzer.mpvtv.core.PlaybackStateStore;

/** Stores logical choices independently of whichever renderer currently displays them. */
public final class SubtitleSelection {
  private final MediaEngine engine;
  private final PlaybackStateStore.State state;
  private final List<MediaEngine.Track> supplemental = new ArrayList<>();
  private final Map<Integer, String> external = new LinkedHashMap<>();
  public SubtitleSelection(MediaEngine engine, PlaybackStateStore.State state) {
    this.engine = engine;
    this.state = state;
  }
  public String key(MediaEngine.Track track) {
    if (!"sub".equals(track.type))
      return null;
    String uri = external.get(track.id);
    if (uri == null && engine instanceof MpvEngine)
      uri = ((MpvEngine) engine).subtitleUri(track.id);
    return uri == null ? "embedded:" + track.id : "external:" + uri;
  }
  public boolean selected(MediaEngine.Track track) {
    return state.subtitleSelectionSet ? state.selectedSubtitleKeys.contains(key(track))
                                      : track.selected;
  }
  public List<MediaEngine.Track> resolve() {
    List<MediaEngine.Track> all = tracks(), result = new ArrayList<>();
    if (state.subtitleSelectionSet) {
      for (String selected : state.selectedSubtitleKeys)
        for (MediaEngine.Track track : all)
          if (selected.equals(key(track))) {
            result.add(track);
            break;
          }
    } else
      for (MediaEngine.Track track : all)
        if ("sub".equals(track.type) && track.selected)
          result.add(track);
    return result;
  }
  public List<MediaEngine.Track> tracks() {
    List<MediaEngine.Track> all = new ArrayList<>(engine.tracks());
    all.addAll(supplemental);
    return all;
  }
  public void registerText(String uri, String title) {
    if (external.containsValue(uri))
      return;
    int id = -100 - supplemental.size();
    external.put(id, uri);
    supplemental.add(new MediaEngine.Track(id, "sub", title, null, false));
  }
  public void clearTransient() {
    supplemental.clear();
    external.clear();
  }
  public void choose(List<MediaEngine.Track> tracks) {
    state.subtitleSelectionSet = true;
    state.selectedSubtitleKeys.clear();
    state.enabledSubtitleUris.clear();
    for (MediaEngine.Track track : tracks) {
      String key = key(track);
      if (key == null || state.selectedSubtitleKeys.contains(key))
        continue;
      state.selectedSubtitleKeys.add(key);
      if (key.startsWith("external:"))
        state.enabledSubtitleUris.add(key.substring(9));
    }
    state.subtitlesVisible = !state.selectedSubtitleKeys.isEmpty();
  }
  public void selectExternal(String uri, boolean replace) {
    if (replace)
      state.selectedSubtitleKeys.clear();
    if (!state.subtitleSelectionSet && !replace)
      for (MediaEngine.Track track : resolve()) {
        String key = key(track);
        if (key != null && !state.selectedSubtitleKeys.contains(key))
          state.selectedSubtitleKeys.add(key);
      }
    state.subtitleSelectionSet = true;
    String key = "external:" + uri;
    if (!state.selectedSubtitleKeys.contains(key))
      state.selectedSubtitleKeys.add(key);
    state.enabledSubtitleUris.clear();
    for (String selected : state.selectedSubtitleKeys)
      if (selected.startsWith("external:"))
        state.enabledSubtitleUris.add(selected.substring(9));
    state.subtitlesVisible = true;
  }
}
