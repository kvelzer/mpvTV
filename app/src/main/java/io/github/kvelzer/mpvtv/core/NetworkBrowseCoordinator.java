// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Bounded, generation-scoped coordinator for SMB/WebDAV network share browsing and cancellation.
 *
 * Concurrency invariants:
 * - Bounded worker queue (never unbounded LinkedBlockingQueue) and bounded cancel pool
 *   (never spawns an unbounded thread per cancellation).
 * - Both pools allow core thread timeout so zero threads are retained when idle.
 * - Cancelling an old dialog advances generation ONLY via compareAndSet on its own generation,
 *   so an old dialog cancel can never invalidate a newer superseding request.
 * - Saturation rejects gracefully via callback (never throws RejectedExecutionException on UI).
 */
public final class NetworkBrowseCoordinator {
  public static final int DEFAULT_MAX_WORKERS = 4;
  public static final int DEFAULT_QUEUE_CAPACITY = 8;
  public static final int DEFAULT_CANCEL_WORKERS = 2;
  public static final int DEFAULT_CANCEL_QUEUE = 16;

  private final ThreadPoolExecutor workPool;
  private final ThreadPoolExecutor cancelPool;
  private final AtomicLong generation = new AtomicLong(0L);
  private final AtomicReference<BrowseHandle> active = new AtomicReference<>();

  public NetworkBrowseCoordinator() {
    this(DEFAULT_MAX_WORKERS, DEFAULT_QUEUE_CAPACITY, 15L);
  }

  public NetworkBrowseCoordinator(int maxWorkers, int queueCapacity, long keepAliveSec) {
    this.workPool = createBoundedPool("mpvtv-network-shares", maxWorkers, queueCapacity, keepAliveSec);
    this.cancelPool = createBoundedPool("mpvtv-network-cancel", DEFAULT_CANCEL_WORKERS,
        DEFAULT_CANCEL_QUEUE, keepAliveSec);
  }

  private static ThreadPoolExecutor createBoundedPool(final String prefix, int maxWorkers,
                                                      int queueCapacity, long keepAliveSec) {
    final AtomicLong seq = new AtomicLong(0L);
    ThreadPoolExecutor pool = new ThreadPoolExecutor(
        Math.max(1, maxWorkers), Math.max(1, maxWorkers),
        Math.max(1L, keepAliveSec), TimeUnit.SECONDS,
        new ArrayBlockingQueue<Runnable>(Math.max(1, queueCapacity)),
        new ThreadFactory() {
          @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, prefix + "-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
          }
        });
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }

  public final class BrowseHandle {
    public final long gen;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final AtomicBoolean cancelDispatched = new AtomicBoolean(false);
    private final Runnable cancelAction;

    BrowseHandle(long gen, Runnable cancelAction) {
      this.gen = gen;
      this.cancelAction = cancelAction;
    }

    public boolean isCancelled() {
      return cancelled.get();
    }

    public boolean isCurrent() {
      return !cancelled.get() && generation.get() == gen;
    }

    /**
     * Cancel ONLY this request (e.g., from its loading dialog's OnCancelListener).
     * Advances generation via compareAndSet(gen, gen + 1) so cancelling an old dialog
     * can NEVER invalidate a newer request that already superseded it.
     */
    public void cancelByDialog() {
      cancelled.set(true);
      generation.compareAndSet(gen, gen + 1L);
      active.compareAndSet(this, null);
      dispatchCancelOnce();
    }

    void supersede() {
      cancelled.set(true);
      dispatchCancelOnce();
    }

    public void finish() {
      active.compareAndSet(this, null);
    }

    private void dispatchCancelOnce() {
      if (cancelAction == null) return;
      if (!cancelDispatched.compareAndSet(false, true)) return;
      try {
        cancelPool.execute(new Runnable() {
          @Override public void run() {
            try { cancelAction.run(); } catch (Throwable ignored) { }
          }
        });
      } catch (RejectedExecutionException saturated) {
        // Bounded cancel queue saturated; never spawn unbounded threads or throw on UI.
      }
    }
  }

  /** Start a new browse generation, superseding and cancelling any prior active request off-UI. */
  public BrowseHandle begin(Runnable cancelAction) {
    long gen = generation.incrementAndGet();
    BrowseHandle handle = new BrowseHandle(gen, cancelAction);
    BrowseHandle previous = active.getAndSet(handle);
    if (previous != null) previous.supersede();
    return handle;
  }

  /**
   * Submit work to the bounded browse pool. Never throws RejectedExecutionException;
   * if saturated or shut down, marks handle cancelled and invokes onRejected cleanly.
   */
  public boolean submit(final BrowseHandle handle, final Runnable work, final Runnable onRejected) {
    return submit(handle, work, onRejected, null);
  }

  /** onSkipped runs on the worker when supersession prevents queued work from starting. */
  public boolean submit(final BrowseHandle handle, final Runnable work, final Runnable onRejected,
                        final Runnable onSkipped) {
    if (handle == null || work == null || !handle.isCurrent()) {
      if (onRejected != null) onRejected.run();
      return false;
    }
    try {
      workPool.execute(new Runnable() {
        @Override public void run() {
          try {
            if (!handle.isCurrent()) {
              if (onSkipped != null) onSkipped.run();
              return;
            }
            work.run();
          } finally {
            handle.finish();
          }
        }
      });
      return true;
    } catch (RejectedExecutionException rejected) {
      handle.cancelByDialog();
      if (onRejected != null) onRejected.run();
      return false;
    }
  }

  public long currentGeneration() {
    return generation.get();
  }

  public void shutdown() {
    BrowseHandle prev = active.getAndSet(null);
    if (prev != null) prev.supersede();
    workPool.shutdownNow();
    cancelPool.shutdownNow();
  }
}
