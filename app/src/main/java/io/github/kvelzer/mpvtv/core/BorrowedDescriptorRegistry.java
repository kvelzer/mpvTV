// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.io.Closeable;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Lifecycle-safe owner for borrowed raw-integer descriptors handed to libmpv via fd://.
 *
 * Pinned libmpv's cmd_stop() only sets PT_STOP asynchronously, and stream_file.c's fd://
 * borrows the integer FD without dup(). Closing a borrowed FD before libmpv finishes
 * uninit_demuxer() + mp_abort_playback_async() lets the OS reuse that FD number while mpv
 * may still read from it.
 *
 * This registry never closes active descriptors eagerly on stop/replacement; instead it
 * retires them with their monotonic mpv playlist entry ID and reclaims them only when either:
 * 1. libmpv's core thread proves teardown via computeSafeReclaimBeforeEntryId(...) > ownerEntryId, or
 * 2. mpv_terminate_destroy() has completed synchronously (closeAllAfterDestroy()).
 */
public final class BorrowedDescriptorRegistry<T extends Closeable> {
  private static final class Entry<T extends Closeable> {
    final long ownerEntryId;
    final T descriptor;

    Entry(long ownerEntryId, T descriptor) {
      this.ownerEntryId = ownerEntryId;
      this.descriptor = descriptor;
    }
  }

  private final List<Entry<T>> active = new ArrayList<>();
  private final List<Entry<T>> retired = new ArrayList<>();
  private long activeEpoch;
  private long currentEntryId;

  /**
   * Compute the exclusive upper bound of retired playlist entry IDs that are 100% provably
   * closed by libmpv's core thread (per loadfile.c terminate_playback ordering):
   * - mpctx->filename (property "path") is cleared to NULL strictly after uninit_sub_all(),
   *   uninit_demuxer(), mp_abort_playback_async(), and MPV_EVENT_END_FILE.
   * - mpctx->playing (playlist-playing-pos -> playlist/<pos>/id) advances monotonically to a
   *   new entry ID strictly after the prior entry's terminate_playback finishes.
   *
   * Returns 0 (fail-closed: reclaim nothing) whenever an old removed entry may still be
   * draining or any property query was unavailable.
   */
  public static long computeSafeReclaimBeforeEntryId(
      String currentPath, long playingEntryId, long playlistCount, long firstQueuedEntryId) {
    if (playingEntryId > 0L) {
      return playingEntryId;
    }
    if (currentPath == null) {
      if (playlistCount == 0L) {
        return Long.MAX_VALUE;
      }
      if (playlistCount > 0L && firstQueuedEntryId > 0L) {
        return firstQueuedEntryId;
      }
    }
    return 0L;
  }

  /** Set the active entry ID for a newly loaded playlist entry and optionally register its main FD. */
  public synchronized void beginActiveEntry(long entryId, T mainDescriptor) {
    beginActiveEntry(0L, entryId, mainDescriptor);
  }

  /** Set the active epoch + entry ID for a newly loaded playlist entry and register its main FD. */
  public synchronized void beginActiveEntry(long epoch, long entryId, T mainDescriptor) {
    activeEpoch = epoch;
    currentEntryId = entryId > 0L ? entryId : Long.MAX_VALUE;
    if (mainDescriptor != null) {
      active.add(new Entry<>(currentEntryId, mainDescriptor));
    }
  }

  /** Attach an auxiliary borrowed descriptor (e.g. sub-add / audio-add fd://) to the active entry. */
  public synchronized void attachToActive(T descriptor) {
    if (descriptor == null) return;
    long owner = currentEntryId > 0L ? currentEntryId : Long.MAX_VALUE;
    active.add(new Entry<>(owner, descriptor));
  }

  /**
   * Move all active descriptors into the retired queue without closing them yet.
   * Call on stopPlayback() or open() replacement before barrier verification.
   */
  public synchronized void retireActive() {
    if (!active.isEmpty()) {
      retired.addAll(active);
      active.clear();
    }
    currentEntryId = 0L;
  }

  /**
   * Epoch-fenced retirement for async EOF/error callbacks: retires active descriptors only if
   * activeEpoch still matches expectedEpoch, so a concurrent open() replacement is never touched.
   */
  public synchronized void retireActiveIfEpoch(long expectedEpoch) {
    if (activeEpoch == expectedEpoch) {
      retireActive();
    }
  }

  /**
   * Close all retired descriptors whose ownerEntryId < safeBeforeEntryId.
   * Never closes active descriptors, and never closes anything when safeBeforeEntryId <= 0.
   * Returns the number of descriptors closed.
   */
  public int reclaimSafe(long safeBeforeEntryId) {
    if (safeBeforeEntryId <= 0L) return 0;
    List<T> toClose = null;
    synchronized (this) {
      if (retired.isEmpty()) return 0;
      Iterator<Entry<T>> it = retired.iterator();
      while (it.hasNext()) {
        Entry<T> entry = it.next();
        if (entry.ownerEntryId < safeBeforeEntryId) {
          if (toClose == null) toClose = new ArrayList<>();
          toClose.add(entry.descriptor);
          it.remove();
        }
      }
    }
    return closeQuietly(toClose);
  }

  /** Unconditionally close all active and retired descriptors strictly after mpv_terminate_destroy(). */
  public int closeAllAfterDestroy() {
    List<T> toClose;
    synchronized (this) {
      toClose = new ArrayList<>(active.size() + retired.size());
      for (Entry<T> e : active) toClose.add(e.descriptor);
      for (Entry<T> e : retired) toClose.add(e.descriptor);
      active.clear();
      retired.clear();
      currentEntryId = 0L;
    }
    return closeQuietly(toClose);
  }

  public synchronized boolean hasRetired() {
    return !retired.isEmpty();
  }

  public synchronized int activeCount() {
    return active.size();
  }

  public synchronized int retiredCount() {
    return retired.size();
  }

  public synchronized T soleActive() {
    return active.size() == 1 ? active.get(0).descriptor : null;
  }

  private int closeQuietly(List<T> list) {
    if (list == null || list.isEmpty()) return 0;
    int closed = 0;
    for (T d : list) {
      try { d.close(); } catch (Exception ignored) { }
      closed++;
    }
    return closed;
  }
}
