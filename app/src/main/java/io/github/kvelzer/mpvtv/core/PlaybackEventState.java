// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.util.List;

/**
 * Concurrency-safe lifecycle, event, observed-snapshot, and metadata-cache
 * coordinator for MpvEngine.
 *
 * Allows pollEvent() to run off MpvEngine's coarse monitor without risking:
 * - stale file-loaded / end-file / error events crossing open(), stopPlayback(), or release(),
 * - stale ObservedPlaybackState resurrection after release(),
 * - stale track/chapter metadata pinning or NullPointerExceptions when invalidations race
 *   with metadata reads.
 *
 * All fast reads (isReady, isReleased, status, observed) are lock-free volatile loads.
 * Internal lock is strictly a leaf lock and never invokes callbacks or JNI.
 */
public final class PlaybackEventState<T, C> {
  private final Object lock = new Object();
  private long epoch;
  private long trackVersion;
  private long chapterVersion;
  private volatile boolean released;
  private volatile boolean ready;
  private volatile String status = "Opening";
  private volatile ObservedPlaybackState observed = ObservedPlaybackState.EMPTY;
  private List<T> trackMetadata;
  private List<C> chapterMetadata;

  public boolean isReady() {
    return ready && !released;
  }

  public boolean isReleased() {
    return released;
  }

  public String status() {
    return status;
  }

  public ObservedPlaybackState observed() {
    return observed;
  }

  public long epoch() {
    synchronized (lock) {
      return epoch;
    }
  }

  public void setStatus(String value) {
    synchronized (lock) {
      if (!released) {
        status = value == null ? "" : value;
      }
    }
  }

  /**
   * Advance the lifecycle epoch on open() or stopPlayback(), invalidating any
   * in-flight polled event or metadata snapshot from the prior playback item.
   */
  public long beginTransition(String nextStatus) {
    synchronized (lock) {
      if (released) return epoch;
      epoch++;
      ready = false;
      if (nextStatus != null) {
        status = nextStatus;
      }
      trackVersion++;
      trackMetadata = null;
      chapterVersion++;
      chapterMetadata = null;
      return epoch;
    }
  }

  /** Permanently fence off all subsequent event, metadata, and observed-state publications. */
  public void markReleased() {
    synchronized (lock) {
      released = true;
      epoch++;
      ready = false;
      trackVersion++;
      trackMetadata = null;
      chapterVersion++;
      chapterMetadata = null;
      observed = ObservedPlaybackState.EMPTY;
    }
  }

  /** Publish an observed snapshot only if expectedEpoch is still current and not released. */
  public boolean publishObserved(long expectedEpoch, ObservedPlaybackState next) {
    synchronized (lock) {
      if (released || expectedEpoch != epoch || next == null) {
        return false;
      }
      observed = next;
      return true;
    }
  }

  /**
   * Commit a polled native event only if expectedEpoch still matches the active epoch and
   * the engine has not been released. Returns the accepted event string, or null if discarded.
   */
  public String applyPolledEvent(long expectedEpoch, String event) {
    synchronized (lock) {
      if (released || expectedEpoch != epoch || event == null) {
        return null;
      }
      if ("track-list-changed".equals(event)) {
        trackVersion++;
        trackMetadata = null;
      } else if (event.startsWith("error:")) {
        ready = false;
        status = event.substring(6);
      } else if ("file-loaded".equals(event)) {
        trackVersion++;
        trackMetadata = null;
        chapterVersion++;
        chapterMetadata = null;
        ready = true;
        status = "";
      } else if ("end-file".equals(event)) {
        ready = false;
      }
      return event;
    }
  }

  public void invalidateTracks() {
    synchronized (lock) {
      trackVersion++;
      trackMetadata = null;
    }
  }

  public long trackVersion() {
    synchronized (lock) {
      return trackVersion;
    }
  }

  public List<T> tracksIfValid() {
    synchronized (lock) {
      return released ? null : trackMetadata;
    }
  }

  /** Store track metadata only if no invalidation or release occurred since expectedVersion. */
  public boolean cacheTracks(long expectedVersion, List<T> tracks) {
    synchronized (lock) {
      if (released || expectedVersion != trackVersion) {
        return false;
      }
      trackMetadata = tracks;
      return true;
    }
  }

  public long chapterVersion() {
    synchronized (lock) {
      return chapterVersion;
    }
  }

  public List<C> chaptersIfValid() {
    synchronized (lock) {
      return released ? null : chapterMetadata;
    }
  }

  /** Store chapter metadata only if no invalidation or release occurred since expectedVersion. */
  public boolean cacheChapters(long expectedVersion, List<C> chapters) {
    synchronized (lock) {
      if (released || expectedVersion != chapterVersion) {
        return false;
      }
      chapterMetadata = chapters;
      return true;
    }
  }
}
