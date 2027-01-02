// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

/**
 * Immutable snapshot of libmpv's observed playback properties.
 * Published atomically across threads so UI ticks and PlaybackService read
 * position, duration, dimensions, pause/buffering state, cache metrics, and
 * active subtitle/track IDs with zero JNI calls, zero lock contention, and
 * zero string/double parsing churn when unchanged.
 */
public final class ObservedPlaybackState {
  public static final int NUM_TIME_POS = 0;
  public static final int NUM_DURATION = 1;
  public static final int NUM_PAUSE = 2;
  public static final int NUM_DWIDTH = 3;
  public static final int NUM_DHEIGHT = 4;
  public static final int NUM_PAUSED_FOR_CACHE = 5;
  public static final int NUM_CACHE_BUFFERING_STATE = 6;
  public static final int NUM_DEMUXER_CACHE_TIME = 7;
  public static final int NUM_DEMUXER_CACHE_DURATION = 8;
  public static final int NUM_CACHE_SPEED = 9;
  public static final int NUM_COUNT = 10;

  public static final int STR_SUB_TEXT = 0;
  public static final int STR_SECONDARY_SUB_TEXT = 1;
  public static final int STR_AID = 2;
  public static final int STR_VID = 3;
  public static final int STR_SID = 4;
  public static final int STR_SECONDARY_SID = 5;
  public static final int STR_COUNT = 6;

  public static final ObservedPlaybackState EMPTY = new ObservedPlaybackState(
      Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN,
      Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN,
      null, null, null, null, null, null);

  public final double timePos;
  public final double duration;
  public final double pause;
  public final double dwidth;
  public final double dheight;
  public final double pausedForCache;
  public final double cacheBufferingState;
  public final double demuxerCacheTime;
  public final double demuxerCacheDuration;
  public final double cacheSpeed;

  public final String subText;
  public final String secondarySubText;
  public final String aid;
  public final String vid;
  public final String sid;
  public final String secondarySid;

  public ObservedPlaybackState(
      double timePos, double duration, double pause, double dwidth, double dheight,
      double pausedForCache, double cacheBufferingState,
      double demuxerCacheTime, double demuxerCacheDuration, double cacheSpeed,
      String subText, String secondarySubText,
      String aid, String vid, String sid, String secondarySid) {
    this.timePos = timePos;
    this.duration = duration;
    this.pause = pause;
    this.dwidth = dwidth;
    this.dheight = dheight;
    this.pausedForCache = pausedForCache;
    this.cacheBufferingState = cacheBufferingState;
    this.demuxerCacheTime = demuxerCacheTime;
    this.demuxerCacheDuration = demuxerCacheDuration;
    this.cacheSpeed = cacheSpeed;
    this.subText = subText;
    this.secondarySubText = secondarySubText;
    this.aid = aid;
    this.vid = vid;
    this.sid = sid;
    this.secondarySid = secondarySid;
  }

  public static ObservedPlaybackState fromBuffers(double[] nums, String[] strs) {
    if (nums == null || nums.length < NUM_COUNT || strs == null || strs.length < STR_COUNT) {
      return EMPTY;
    }
    return new ObservedPlaybackState(
        nums[NUM_TIME_POS], nums[NUM_DURATION], nums[NUM_PAUSE],
        nums[NUM_DWIDTH], nums[NUM_DHEIGHT], nums[NUM_PAUSED_FOR_CACHE],
        nums[NUM_CACHE_BUFFERING_STATE], nums[NUM_DEMUXER_CACHE_TIME],
        nums[NUM_DEMUXER_CACHE_DURATION], nums[NUM_CACHE_SPEED],
        strs[STR_SUB_TEXT], strs[STR_SECONDARY_SUB_TEXT],
        strs[STR_AID], strs[STR_VID], strs[STR_SID], strs[STR_SECONDARY_SID]);
  }

  private static double finiteOrZero(double v) {
    return (Double.isNaN(v) || Double.isInfinite(v)) ? 0.0 : v;
  }

  public long positionMs() {
    return Math.round(finiteOrZero(timePos) * 1000.0);
  }

  public long durationMs() {
    return Math.round(finiteOrZero(duration) * 1000.0);
  }

  public int width() {
    return (int) finiteOrZero(dwidth);
  }

  public int height() {
    return (int) finiteOrZero(dheight);
  }

  /** Matches legacy `"no".equals(displayProperty("pause"))` exactly (NaN/unset -> false). */
  public boolean isPauseNo() {
    return pause == 0.0;
  }

  /** Matches legacy `"yes".equals(displayProperty("paused-for-cache"))` exactly. */
  public boolean isBufferingYes() {
    return pausedForCache == 1.0;
  }

  public int bufferPercentage() {
    return Math.max(0, Math.min(100, (int) finiteOrZero(cacheBufferingState)));
  }

  public long bufferedPositionMs() {
    if (demuxerCacheDuration > 0.0 && !Double.isInfinite(demuxerCacheDuration) && !Double.isNaN(demuxerCacheDuration)) {
      return positionMs() + Math.round(demuxerCacheDuration * 1000.0);
    }
    if (demuxerCacheTime >= 0.0 && !Double.isInfinite(demuxerCacheTime) && !Double.isNaN(demuxerCacheTime)) {
      return (long) (demuxerCacheTime * 1000.0);
    }
    return 0L;
  }

  public long cacheDurationMs() {
    if (demuxerCacheDuration > 0.0 && !Double.isInfinite(demuxerCacheDuration) && !Double.isNaN(demuxerCacheDuration)) {
      return Math.round(demuxerCacheDuration * 1000.0);
    }
    return Math.max(0L, bufferedPositionMs() - positionMs());
  }

  public long cacheSpeedBytesPerSec() {
    return cacheSpeed > 0.0 && !Double.isInfinite(cacheSpeed) && !Double.isNaN(cacheSpeed)
        ? Math.round(cacheSpeed) : 0L;
  }

  public String currentSubtitleText() {
    String primary = subText == null ? "" : subText;
    return secondarySubText == null || secondarySubText.isEmpty() ? primary
        : primary.isEmpty() ? secondarySubText
        : primary + "\n" + secondarySubText;
  }

  public String selectedTrackId(String type) {
    if ("sub".equals(type)) return sid;
    if ("audio".equals(type)) return aid;
    return vid;
  }

  public static double parseBoolProp(String value) {
    if ("yes".equals(value)) return 1.0;
    if ("no".equals(value)) return 0.0;
    return Double.NaN;
  }

  public static double parseDoubleProp(String value) {
    if (value == null || value.isEmpty()) return Double.NaN;
    try {
      return Double.parseDouble(value);
    } catch (NumberFormatException ignored) {
      return Double.NaN;
    }
  }

  /** Return a copy with one observed property updated immediately after an accepted set(). */
  public ObservedPlaybackState withUpdatedProperty(String name, String value) {
    if (name == null) return this;
    if ("pause".equals(name)) {
      return new ObservedPlaybackState(timePos, duration, parseBoolProp(value), dwidth, dheight,
          pausedForCache, cacheBufferingState, demuxerCacheTime, demuxerCacheDuration, cacheSpeed,
          subText, secondarySubText, aid, vid, sid, secondarySid);
    }
    if ("aid".equals(name)) {
      return new ObservedPlaybackState(timePos, duration, pause, dwidth, dheight,
          pausedForCache, cacheBufferingState, demuxerCacheTime, demuxerCacheDuration, cacheSpeed,
          subText, secondarySubText, value, vid, sid, secondarySid);
    }
    if ("vid".equals(name)) {
      return new ObservedPlaybackState(timePos, duration, pause, dwidth, dheight,
          pausedForCache, cacheBufferingState, demuxerCacheTime, demuxerCacheDuration, cacheSpeed,
          subText, secondarySubText, aid, value, sid, secondarySid);
    }
    if ("sid".equals(name)) {
      return new ObservedPlaybackState(timePos, duration, pause, dwidth, dheight,
          pausedForCache, cacheBufferingState, demuxerCacheTime, demuxerCacheDuration, cacheSpeed,
          subText, secondarySubText, aid, vid, value, secondarySid);
    }
    if ("secondary-sid".equals(name)) {
      return new ObservedPlaybackState(timePos, duration, pause, dwidth, dheight,
          pausedForCache, cacheBufferingState, demuxerCacheTime, demuxerCacheDuration, cacheSpeed,
          subText, secondarySubText, aid, vid, sid, value);
    }
    if ("sub-text".equals(name)) {
      return new ObservedPlaybackState(timePos, duration, pause, dwidth, dheight,
          pausedForCache, cacheBufferingState, demuxerCacheTime, demuxerCacheDuration, cacheSpeed,
          value, secondarySubText, aid, vid, sid, secondarySid);
    }
    if ("secondary-sub-text".equals(name)) {
      return new ObservedPlaybackState(timePos, duration, pause, dwidth, dheight,
          pausedForCache, cacheBufferingState, demuxerCacheTime, demuxerCacheDuration, cacheSpeed,
          subText, value, aid, vid, sid, secondarySid);
    }
    return this;
  }
}
