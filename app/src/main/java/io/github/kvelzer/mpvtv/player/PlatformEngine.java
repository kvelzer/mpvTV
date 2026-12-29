// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.player;

import android.content.Context;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.net.Uri;
import android.os.Build;
import android.view.Surface;
import java.util.ArrayList;
import java.util.List;

/** Android platform playback path, independently implemented from public APIs. */
public final class PlatformEngine implements MediaEngine {
  private final Context context;
  private final MediaPlayer player = new MediaPlayer();
  private boolean ready, playWhenReady = true;
  private boolean buffering;
  private int bufferPercentage;
  private long pendingSeek;
  private boolean pendingExact;
  private double speed = 1;
  private String status = "Opening", event;
  private Surface surface;
  private volatile PlaybackGate playbackGate;
  public PlatformEngine(Context context) {
    this.context = context.getApplicationContext();
    player.setOnPreparedListener(p -> {
      ready = true;
      status = "";
      event = "file-loaded";
      if (pendingSeek > 0)
        seek(pendingSeek, pendingExact);
      if (playWhenReady)
        play();
      if (speed != 1.0) {
        try { setSpeed(speed); } catch (RuntimeException ignored) { }
      }
    });
    player.setOnErrorListener((p, what, extra) -> {
      status = "Playback failed (" + what + ", " + extra + ")";
      event = "error:" + status;
      return true;
    });
    player.setOnCompletionListener(p -> {
      event = "end-file";
      playWhenReady = false;
    });
    player.setOnBufferingUpdateListener((p, percentage) -> bufferPercentage = Math.max(0, Math.min(100, percentage)));
    player.setOnInfoListener((p, what, extra) -> {
      if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) buffering = true;
      if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) buffering = false;
      return false;
    });
  }
  @Override public void setPlaybackGate(PlaybackGate gate) {
    playbackGate = gate;
    if (gate != null) playWhenReady = false;
  }
  @Override
  public void setSurface(Surface surface) {
    this.surface = surface;
    player.setSurface(surface);
  }
  @Override
  public void open(Uri uri) throws Exception {
    open(uri, java.util.Collections.emptyMap());
  }
  @Override
  public void open(Uri uri, java.util.Map<String, String> headers) throws Exception {
    ready = false;
    buffering = false; bufferPercentage = 0;
    status = "Opening";
    pendingSeek = 0;
    pendingExact = false;
    player.reset();
    player.setSurface(surface);
    player.setDataSource(context, uri, headers);
    player.prepareAsync();
  }
  @Override
  public void play() {
    PlaybackGate gate = playbackGate;
    playWhenReady = gate == null || gate.playRequested();
    if (ready && playWhenReady)
      player.start();
    else if (isPlaying())
      player.pause();
  }
  @Override
  public void pause() {
    PlaybackGate gate = playbackGate;
    if (gate != null) gate.pauseRequested();
    playWhenReady = false;
    if (isPlaying())
      player.pause();
  }
  @Override
  public boolean isPlaying() {
    try {
      return ready && player.isPlaying();
    } catch (IllegalStateException ex) {
      return false;
    }
  }
  @Override
  public boolean isReady() {
    return ready;
  }
  @Override public boolean isBuffering() { return ready && buffering; }
  @Override public int bufferPercentage() { return bufferPercentage; }
  @Override public long bufferedPosition() { return (long) (duration() * (bufferPercentage / 100.0)); }
  @Override
  public void seek(long millis) {
    seek(millis, false);
  }
  @Override
  public boolean seekExact(long millis) {
    seek(millis, true);
    return true;
  }
  private void seek(long millis, boolean exact) {
    pendingSeek = Math.max(0, millis);
    pendingExact = exact;
    if (ready) {
      if (Build.VERSION.SDK_INT >= 26) {
        boolean fastSeek = !exact && context.getSharedPreferences("player-preferences", Context.MODE_PRIVATE)
            .getBoolean("fast_seek", true);
        player.seekTo(pendingSeek, fastSeek ? MediaPlayer.SEEK_PREVIOUS_SYNC : MediaPlayer.SEEK_CLOSEST);
      } else
        player.seekTo((int) Math.min(Integer.MAX_VALUE, pendingSeek));
    }
  }
  @Override
  public long position() {
    try {
      return ready ? player.getCurrentPosition() : pendingSeek;
    } catch (IllegalStateException ex) {
      return 0;
    }
  }
  @Override
  public long duration() {
    try {
      return ready ? player.getDuration() : 0;
    } catch (IllegalStateException ex) {
      return 0;
    }
  }
  @Override
  public int width() {
    return ready ? player.getVideoWidth() : 0;
  }
  @Override
  public int height() {
    return ready ? player.getVideoHeight() : 0;
  }
  @Override
  public void setSpeed(double value) {
    speed = value;
    if (ready && Build.VERSION.SDK_INT >= 23)
      try {
        player.setPlaybackParams(new PlaybackParams().setSpeed((float) value).setPitch(1));
      } catch (Exception ex) {
        status = "Playback speed is unavailable for this media";
      }
  }
  @Override
  public void setVolume(double value) {
    PlaybackGate gate = playbackGate;
    if (gate != null) value = gate.volume(Math.min(1, value));
    float v = (float) Math.max(0, Math.min(1, value));
    player.setVolume(v, v);
  }
  @Override
  public void setAudioDelay(double value) {
    if (value != 0)
      status = "Audio sync requires the software playback engine";
  }
  @Override
  public void setSubtitleDelay(double value) {}
  @Override
  public void setSubtitleSpeed(double value) {}
  @Override
  public void setSubtitleScale(double value) {}
  @Override
  public void setSubtitlePosition(int value) {}
  @Override
  public void setSubtitleVisible(boolean value) {}
  @Override
  public void addSubtitle(Uri uri) throws Exception {
    player.addTimedTextSource(context, uri, MediaPlayer.MEDIA_MIMETYPE_TEXT_SUBRIP);
  }
  @Override
  public void addAudio(Uri uri) throws Exception {
    throw new UnsupportedOperationException("External audio requires the software playback engine");
  }
  @Override
  public List<Track> tracks() {
    List<Track> result = new ArrayList<>();
    if (!ready)
      return result;
    MediaPlayer.TrackInfo[] infos = player.getTrackInfo();
    for (int i = 0; i < infos.length; i++) {
      int t = infos[i].getTrackType();
      if (t != MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO
          && t != MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_VIDEO
          && t != MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT
          && t != MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_SUBTITLE) continue;
      String type = t == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO ? "audio"
          : (t == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT
                || t == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_SUBTITLE)
          ? "sub"
          : "video";
      int selected = -1;
      try {
        selected = player.getSelectedTrack(t);
      } catch (Exception ignored) {
      }
      result.add(new Track(i, type, "Track " + (i + 1), infos[i].getLanguage(), selected == i));
    }
    return result;
  }
  @Override
  public void selectTrack(String type, int id) {
    if (ready)
      try {
        if (id >= 0)
          player.selectTrack(id);
      } catch (Exception ex) {
        status = "Track selection failed";
      }
  }
  @Override
  public String status() {
    return status;
  }
  @Override
  public String pollEvent() {
    String value = event;
    event = null;
    return value;
  }
  @Override
  public void release() {
    ready = false;
    player.release();
  }
}
