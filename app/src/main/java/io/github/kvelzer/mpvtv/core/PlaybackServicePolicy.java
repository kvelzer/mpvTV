// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.util.List;

/**
 * Pure, lock-free power & churn reduction policies for PlaybackService, PlaybackSession,
 * and PlayerActivity tick/cache/persistence cadences. Kept free of UI dependencies so
 * standalone host suites can verify every branch deterministically.
 */
public final class PlaybackServicePolicy {
  public static final int STATE_PLAYING = 3;
  public static final long PLAYBACK_STATE_DRIFT_MS = 1500L;
  public static final long PAUSED_POSITION_DRIFT_MS = 500L;
  public static final long PERIODIC_SAVE_INTERVAL_MS = 5000L;
  public static final long PLAYING_SAVE_DRIFT_MS = 1000L;
  public static final long PAUSED_SAVE_DRIFT_MS = 500L;
  public static final long MAX_PLAYING_HEARTBEAT_MS = 15000L;
  public static final long SETTINGS_SAVE_DEBOUNCE_MS = 1000L;

  public static final long SERVICE_UPDATE_ACTIVE_BG_MS = 1000L;
  public static final long SERVICE_UPDATE_FG_PLAYING_MS = 2000L;
  public static final long SERVICE_UPDATE_FG_IDLE_MS = 5000L;

  public static final long PLAYER_TICK_STARTUP_MS = 30L;
  public static final long PLAYER_TICK_ACTIVE_MS = 200L;
  public static final long PLAYER_TICK_PAUSED_HIDDEN_MS = 1000L;

  public static final long CACHE_SAMPLE_VISIBLE_MS = 1000L;
  public static final long CACHE_SAMPLE_HIDDEN_ACTIVE_MS = 5000L;

  private PlaybackServicePolicy() { }

  /** Immutable signature for foreground notification + session-activity deduplication. */
  public static final class NotificationKey {
    public final int sessionIdentity;
    public final String sanitizedUri;
    public final String decoder;
    public final String title;
    public final String contentText;
    public final boolean ongoing;
    public final boolean hasPrev;
    public final boolean hasNext;
    public final boolean pauseActionAvailable;
    public final boolean ended;
    public final int queueSignature;

    public NotificationKey(int sessionIdentity, String sanitizedUri, String decoder, String title,
                           String contentText, boolean ongoing, boolean hasPrev, boolean hasNext,
                           boolean pauseActionAvailable, boolean ended, int queueSignature) {
      this.sessionIdentity = sessionIdentity;
      this.sanitizedUri = sanitizedUri == null ? "" : sanitizedUri;
      this.decoder = decoder == null ? "" : decoder;
      this.title = title == null ? "" : title;
      this.contentText = contentText == null ? "" : contentText;
      this.ongoing = ongoing;
      this.hasPrev = hasPrev;
      this.hasNext = hasNext;
      this.pauseActionAvailable = pauseActionAvailable;
      this.ended = ended;
      this.queueSignature = queueSignature;
    }

    @Override public boolean equals(Object o) {
      if (this == o) return true;
      if (!(o instanceof NotificationKey)) return false;
      NotificationKey other = (NotificationKey) o;
      return sessionIdentity == other.sessionIdentity
          && ongoing == other.ongoing
          && hasPrev == other.hasPrev
          && hasNext == other.hasNext
          && pauseActionAvailable == other.pauseActionAvailable
          && ended == other.ended
          && queueSignature == other.queueSignature
          && sanitizedUri.equals(other.sanitizedUri)
          && decoder.equals(other.decoder)
          && title.equals(other.title)
          && contentText.equals(other.contentText);
    }

    @Override public int hashCode() {
      int h = sessionIdentity;
      h = 31 * h + sanitizedUri.hashCode();
      h = 31 * h + decoder.hashCode();
      h = 31 * h + title.hashCode();
      h = 31 * h + contentText.hashCode();
      h = 31 * h + (ongoing ? 1 : 0);
      h = 31 * h + (hasPrev ? 1 : 0);
      h = 31 * h + (hasNext ? 1 : 0);
      h = 31 * h + (pauseActionAvailable ? 1 : 0);
      h = 31 * h + (ended ? 1 : 0);
      h = 31 * h + queueSignature;
      return h;
    }
  }

  /** Immutable signature for MediaMetadata deduplication. */
  public static final class MetadataKey {
    public final String title;
    public final long durationMs;

    public MetadataKey(String title, long durationMs) {
      this.title = title == null ? "" : title;
      this.durationMs = durationMs;
    }

    @Override public boolean equals(Object o) {
      if (this == o) return true;
      if (!(o instanceof MetadataKey)) return false;
      MetadataKey other = (MetadataKey) o;
      return durationMs == other.durationMs && title.equals(other.title);
    }

    @Override public int hashCode() {
      return 31 * title.hashCode() + (int) (durationMs ^ (durationMs >>> 32));
    }
  }

  /** Stable order-sensitive signature for queue lists without copying/allocating sanitized arrays. */
  public static int queueSignature(List<String> items) {
    if (items == null || items.isEmpty()) return 0;
    int h = items.size();
    for (int i = 0; i < items.size(); i++) {
      String item = items.get(i);
      h = 31 * h + (item == null ? 0 : item.hashCode());
    }
    return h;
  }

  /**
   * Decide whether MediaSession.setPlaybackState() must be pushed to SystemUI/MediaSessionService.
   * Android's PlaybackState linearly extrapolates position during STATE_PLAYING from
   * (prevPosMs, prevSpeed, prevUpdateElapsedMs), so steady playback and unchanged pauses need
   * zero redundant Binder IPCs until state, actions, speed, or position drift changes.
   */
  public static boolean shouldUpdatePlaybackState(
      boolean hasPrevious, int prevState, long prevActions, long prevPosMs, float prevSpeed,
      long prevUpdateElapsedMs, int curState, long curActions, long curPosMs, float curSpeed,
      long nowElapsedMs, boolean force) {
    if (force || !hasPrevious) return true;
    if (curState != prevState || curActions != prevActions) return true;
    if (Float.compare(curSpeed, prevSpeed) != 0) return true;
    if (curState == STATE_PLAYING && nowElapsedMs >= prevUpdateElapsedMs) {
      long elapsed = nowElapsedMs - prevUpdateElapsedMs;
      long expected = prevPosMs + Math.round(elapsed * (double) curSpeed);
      return Math.abs(curPosMs - expected) > PLAYBACK_STATE_DRIFT_MS;
    }
    return Math.abs(curPosMs - prevPosMs) > PAUSED_POSITION_DRIFT_MS;
  }

  /**
   * Decide whether periodic background persistence should write media-state-v1.xml.
   * Explicit saves (pause/seek/stop/EOF/track-picker) bypass this throttle and write immediately.
   * While paused with unchanged position, returns false so zero redundant flash writes occur.
   */
  public static boolean shouldSavePeriodic(
      boolean hasPrevious, String prevUri, long prevPosMs, long prevSavedElapsedMs,
      String curUri, long curPosMs, boolean playing, long nowElapsedMs) {
    if (curUri == null || curUri.isEmpty()) return false;
    if (!hasPrevious || !curUri.equals(prevUri)) return true;
    long posDelta = Math.abs(curPosMs - prevPosMs);
    if (!playing) {
      return posDelta >= PAUSED_SAVE_DRIFT_MS;
    }
    long elapsed = nowElapsedMs - prevSavedElapsedMs;
    if (elapsed < 0L) return true;
    if (elapsed >= PERIODIC_SAVE_INTERVAL_MS && posDelta >= PLAYING_SAVE_DRIFT_MS) return true;
    return elapsed >= MAX_PLAYING_HEARTBEAT_MS;
  }

  /**
   * Decide whether a debounced settings-only checkpoint is needed.
   * Returns:
   * - 0L when settings match the last persisted fingerprint (zero writes needed),
   * - -1L when settings are dirty and the debounce window has elapsed (persist now),
   * - >0L remaining milliseconds until the debounce window elapses (coalesce slider/repeat steps).
   */
  public static long settingsSaveActionMs(
      boolean hasPrevious, long savedFingerprint, long currentFingerprint,
      long lastDirtyChangeElapsedMs, long nowElapsedMs) {
    if (!hasPrevious) return -1L;
    if (currentFingerprint == savedFingerprint) return 0L;
    long elapsed = nowElapsedMs - lastDirtyChangeElapsedMs;
    if (elapsed < 0L || elapsed >= SETTINGS_SAVE_DEBOUNCE_MS) return -1L;
    return SETTINGS_SAVE_DEBOUNCE_MS - elapsed;
  }

  /** Adaptive delay for PlaybackService's periodic update handler. */
  public static long nextServiceUpdateDelayMs(
      boolean activityAttached, boolean playing, boolean buffering,
      boolean openingNext, boolean ended, boolean hasSleepTimer) {
    if (!activityAttached || openingNext || buffering || hasSleepTimer) {
      return SERVICE_UPDATE_ACTIVE_BG_MS;
    }
    return (playing && !ended) ? SERVICE_UPDATE_FG_PLAYING_MS : SERVICE_UPDATE_FG_IDLE_MS;
  }

  /** Adaptive delay for PlayerActivity's UI tick handler. */
  public static long nextPlayerTickDelayMs(
      boolean applied, boolean playing, boolean buffering,
      boolean controlsVisible, boolean inPip, boolean hasPendingSeek,
      boolean dragging, boolean ended) {
    if (!applied) return PLAYER_TICK_STARTUP_MS;
    if (playing || buffering || (controlsVisible && !inPip) || hasPendingSeek || dragging) {
      return PLAYER_TICK_ACTIVE_MS;
    }
    return PLAYER_TICK_PAUSED_HIDDEN_MS;
  }

  /**
   * Minimum interval for async demuxer-cache-state sampling, or <= 0 to skip sampling completely
   * when paused with hidden controls (or in PiP) and not buffering so the lazy sampler thread
   * goes idle and exits. Note: when disk caching is active and uncapped, MpvEngine's own 4 s
   * periodic disk monitor enforces the ceiling independently of UI-driven sampling.
   */
  public static long networkCacheSampleIntervalMs(
      boolean controlsVisible, boolean inPip, boolean overlayVisible,
      boolean playing, long cacheSpeedBps, boolean diskCacheActive) {
    if ((controlsVisible && !inPip) || overlayVisible) {
      return CACHE_SAMPLE_VISIBLE_MS;
    }
    return playing ? CACHE_SAMPLE_HIDDEN_ACTIVE_MS : 0L;
  }
}
