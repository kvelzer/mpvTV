// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.player;

import android.net.Uri;
import android.view.Surface;
import java.util.List;

/** App-owned playback boundary; engine internals are deliberately independent. */
public interface MediaEngine {
  final class Track {
    public final int id;
    public final String type, name, language, codec;
    public final boolean selected, forced;
    public Track(int id, String type, String name, String language, boolean selected) {
      this(id, type, name, language, selected, null, false);
    }
    public Track(int id, String type, String name, String language, boolean selected,
        String codec, boolean forced) {
      this.id = id;
      this.type = type;
      this.name = name;
      this.language = language;
      this.selected = selected;
      this.codec = codec;
      this.forced = forced;
    }
  }
  interface PlaybackGate {
    boolean playRequested();
    void pauseRequested();
    double volume(double requested);
  }
  default void setPlaybackGate(PlaybackGate gate) {
    if (gate != null) throw new UnsupportedOperationException("Playback admission is unsupported");
  }
  void setSurface(Surface surface);
  void open(Uri uri) throws Exception;
  void open(Uri uri, java.util.Map<String, String> headers) throws Exception;
  void play();
  void pause();
  boolean isPlaying();
  boolean isReady();
  boolean isBuffering();
  int bufferPercentage();
  long bufferedPosition();
  void seek(long millis);
  /** Fast keyframe seek for responsive skipping during active playback. */
  default boolean seekKeyframe(long millis) { seek(millis); return true; }
  /** Discrete steps must not snap back to the same preceding keyframe. */
  default boolean seekExact(long millis) { seek(millis); return true; }
  long position();
  long duration();
  int width();
  int height();
  void setSpeed(double speed);
  void setVolume(double volume);
  void setAudioDelay(double seconds);
  void setSubtitleDelay(double seconds);
  void setSubtitleSpeed(double factor);
  void setSubtitleScale(double factor);
  void setSubtitlePosition(int percent);
  void setSubtitleVisible(boolean visible);
  void addSubtitle(Uri uri) throws Exception;
  void addAudio(Uri uri) throws Exception;
  List<Track> tracks();
  void selectTrack(String type, int id);
  String status();
  String pollEvent();
  void release();
}
