// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.util.Arrays;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lock-free UI snapshot holder and single-flight background sampler for mpv's
 * demuxer-cache-state telemetry and disk-cache ceiling enforcement.
 *
 * Concurrency guarantees:
 * - UI reads via snapshot() are a single volatile field load (zero locks, zero allocs).
 * - Publication, reset(), updatePlanVersion(), and close() are serialized atomically under
 *   a private leaf stateLock against tracker-owned generation, planVersion, and monotonic
 *   sample sequence numbers, preventing stale publications across resets/resizes/close and
 *   preventing older concurrent samples from overwriting newer results.
 * - Periodic monitor callbacks carry a monotonic token so a retiring callback can never
 *   cancel a replacement monitor.
 * - Leaves zero retained threads when closed or unused (local playback).
 */
public final class CacheStateTracker {
  public static final class Snapshot {
    public static final Snapshot EMPTY = new Snapshot(0L, 0L, 0L, 0L, null, false, false, 0L);

    public final long loadGeneration;
    public final long planVersion;
    public final long fwBytes;
    public final long fileBytes;
    public final double[] seekableRanges;
    public final boolean diskCacheActive;
    public final boolean diskCacheCapped;
    public final long sampledAtUptimeMs;

    public Snapshot(long loadGeneration, long fwBytes, long fileBytes, double[] seekableRanges,
                    boolean diskCacheActive, boolean diskCacheCapped, long sampledAtUptimeMs) {
      this(loadGeneration, 0L, fwBytes, fileBytes, seekableRanges,
          diskCacheActive, diskCacheCapped, sampledAtUptimeMs);
    }

    public Snapshot(long loadGeneration, long planVersion, long fwBytes, long fileBytes,
                    double[] seekableRanges, boolean diskCacheActive, boolean diskCacheCapped,
                    long sampledAtUptimeMs) {
      this.loadGeneration = loadGeneration;
      this.planVersion = planVersion;
      this.fwBytes = Math.max(0L, fwBytes);
      this.fileBytes = Math.max(0L, fileBytes);
      this.seekableRanges = seekableRanges;
      this.diskCacheActive = diskCacheActive;
      this.diskCacheCapped = diskCacheCapped;
      this.sampledAtUptimeMs = sampledAtUptimeMs;
    }

    public long displayBytes() {
      if (diskCacheActive && fileBytes > 0L) {
        return diskCacheCapped ? (fileBytes + fwBytes) : fileBytes;
      }
      return fwBytes;
    }

    public boolean hasDiskBytes() {
      return diskCacheActive && fileBytes > 0L;
    }

    /** True when targetMs falls inside a locally cached seekable range (no network round-trip). */
    public boolean isPositionBuffered(long targetMs, long fallbackPosMs, long fallbackBufferedMs) {
      if (targetMs < 0L) return false;
      double targetSec = targetMs / 1000.0;
      double[] ranges = seekableRanges;
      if (ranges != null && ranges.length >= 2) {
        for (int i = 0; i + 1 < ranges.length; i += 2) {
          if (targetSec >= ranges[i] - 0.5 && targetSec <= ranges[i + 1] + 0.5) {
            return true;
          }
        }
        return false;
      }
      return fallbackBufferedMs > fallbackPosMs
          && targetMs >= fallbackPosMs - 500L
          && targetMs <= fallbackBufferedMs + 500L;
    }
  }

  /** Immutable token binding one in-flight sample to its exact generation, plan version, and order. */
  public static final class SampleToken {
    public final long loadGeneration;
    public final long planVersion;
    public final long sampleSeq;

    SampleToken(long loadGeneration, long planVersion, long sampleSeq) {
      this.loadGeneration = loadGeneration;
      this.planVersion = planVersion;
      this.sampleSeq = sampleSeq;
    }
  }

  public interface PeriodicCallback {
    /** Return true to remain scheduled, or false to stop only this monitor registration. */
    boolean onTick();
  }

  public static final class ParsedNativeState {
    public final long fwBytes;
    public final long fileBytes;
    public final double[] seekableRanges;

    public ParsedNativeState(long fwBytes, long fileBytes, double[] seekableRanges) {
      this.fwBytes = fwBytes;
      this.fileBytes = fileBytes;
      this.seekableRanges = seekableRanges;
    }
  }

  /**
   * Decode compact nativeReadCacheState double[] layout:
   * [0]=fwBytes, [1]=fileBytes, [2]=pairCount, [3..]=start0,end0,start1,end1,...
   * Returns null if raw array is null or malformed so caller can preserve prior valid telemetry.
   */
  public static ParsedNativeState parseNativeState(double[] raw) {
    if (raw == null || raw.length < 3) return null;
    if (Double.isNaN(raw[0]) || Double.isInfinite(raw[0])
        || Double.isNaN(raw[1]) || Double.isInfinite(raw[1])
        || Double.isNaN(raw[2]) || Double.isInfinite(raw[2])) {
      return null;
    }
    long fw = Math.max(0L, Math.round(raw[0]));
    long file = Math.max(0L, Math.round(raw[1]));
    int declaredPairs = (int) Math.max(0L, Math.round(raw[2]));
    int availablePairs = (raw.length - 3) / 2;
    int pairs = Math.min(declaredPairs, availablePairs);
    double[] ranges = null;
    if (pairs > 0) {
      double[] buf = new double[pairs * 2];
      int out = 0;
      for (int i = 0; i < pairs; i++) {
        double s = raw[3 + i * 2];
        double e = raw[3 + i * 2 + 1];
        if (!Double.isNaN(s) && !Double.isInfinite(s)
            && !Double.isNaN(e) && !Double.isInfinite(e) && e >= s) {
          buf[out++] = s;
          buf[out++] = e;
        }
      }
      if (out > 0) {
        ranges = out == buf.length ? buf : Arrays.copyOf(buf, out);
      }
    }
    return new ParsedNativeState(fw, file, ranges);
  }

  /** Pure disk-cache cap policy check (used by MpvEngine and host regression tests). */
  public static boolean shouldCapDiskCache(boolean diskCacheActive, boolean diskCacheCapped,
                                           long diskCacheLimitBytes, long fileBytes,
                                           long usableDiskBytes) {
    if (!diskCacheActive || diskCacheCapped || diskCacheLimitBytes <= 0L) return false;
    long reserveBytes = BufferPolicy.DISK_CACHE_RESERVE_MB * 1024L * 1024L;
    boolean hitLimit = fileBytes >= diskCacheLimitBytes;
    boolean lowStorage = usableDiskBytes > 0L && usableDiskBytes < reserveBytes;
    return hitLimit || lowStorage;
  }

  /** Leaf lock for tracker-owned generation/plan/sequence/snapshot state. Never nests execLock. */
  private final Object stateLock = new Object();
  private long activeGeneration;
  private long activePlanVersion;
  private long nextSampleSeq;
  private long publishedSampleSeq;
  private volatile boolean closed;
  private volatile Snapshot snapshot = Snapshot.EMPTY;

  /** Leaf lock for executor and periodic monitor registration. Never nests stateLock. */
  private final Object execLock = new Object();
  private final long idleKeepAliveMs;
  private ScheduledThreadPoolExecutor executor;
  private ScheduledFuture<?> periodicTask;
  private long periodicToken;
  private final AtomicBoolean inFlight = new AtomicBoolean(false);
  private volatile long lastRequestUptimeMs;

  public CacheStateTracker() {
    this(15_000L);
  }

  /** Construct a tracker with an explicit idle keep-alive timeout for the lazy sampler thread. */
  public CacheStateTracker(long idleKeepAliveMs) {
    this.idleKeepAliveMs = Math.max(1L, idleKeepAliveMs);
  }

  public Snapshot snapshot() {
    return snapshot;
  }

  public void reset(long newLoadGeneration) {
    reset(newLoadGeneration, 0L);
  }

  /**
   * Atomically advance to a new load generation and plan version, invalidating every
   * previously issued SampleToken and resetting the published snapshot.
   */
  public void reset(long newLoadGeneration, long newPlanVersion) {
    synchronized (stateLock) {
      if (closed) {
        snapshot = Snapshot.EMPTY;
        return;
      }
      activeGeneration = newLoadGeneration;
      activePlanVersion = newPlanVersion;
      publishedSampleSeq = ++nextSampleSeq;
      snapshot = new Snapshot(newLoadGeneration, newPlanVersion, 0L, 0L, null, false, false, 0L);
      lastRequestUptimeMs = 0L;
    }
  }

  /**
   * Atomically advance planVersion on a live buffer policy change (without reloading the stream),
   * invalidating all in-flight samples from the prior plan and updating disk-mode flags immediately.
   */
  public void updatePlanVersion(long newPlanVersion, boolean diskCacheActive, boolean diskCacheCapped) {
    synchronized (stateLock) {
      if (closed) return;
      activePlanVersion = newPlanVersion;
      publishedSampleSeq = ++nextSampleSeq;
      Snapshot prev = snapshot;
      if (prev.loadGeneration == activeGeneration) {
        snapshot = new Snapshot(prev.loadGeneration, newPlanVersion, prev.fwBytes, prev.fileBytes,
            prev.seekableRanges, diskCacheActive, diskCacheCapped, prev.sampledAtUptimeMs);
      }
      lastRequestUptimeMs = 0L;
    }
  }

  /** Capture a monotonic SampleToken bound to the tracker's current generation and planVersion. */
  public SampleToken beginSample() {
    synchronized (stateLock) {
      if (closed) return null;
      return new SampleToken(activeGeneration, activePlanVersion, ++nextSampleSeq);
    }
  }

  /** Fast check whether token is still eligible to act/publish (before running expensive probes). */
  public boolean isTokenCurrent(SampleToken token) {
    synchronized (stateLock) {
      return !closed && token != null
          && token.loadGeneration == activeGeneration
          && token.planVersion == activePlanVersion
          && token.sampleSeq > publishedSampleSeq;
    }
  }

  /**
   * Atomically publish a sampled cache state iff the tracker is still open and token still matches
   * the tracker-owned activeGeneration, activePlanVersion, and strictly advances publishedSampleSeq.
   * When parsedOk is false, preserves last valid fileBytes and seekableRanges from the same
   * generation while updating fwBytes from the fallback probe.
   */
  public Snapshot publish(SampleToken token, boolean parsedOk,
                          long fwBytes, long fileBytes, double[] seekableRanges,
                          boolean diskCacheActive, boolean diskCacheCapped, long nowUptimeMs) {
    return publishInternal(token, false, 0L, parsedOk, fwBytes, fileBytes, seekableRanges,
        diskCacheActive, diskCacheCapped, nowUptimeMs);
  }

  /**
   * Atomically publish a sample that also transitions the active plan version (e.g., disk cap hit),
   * invalidating any other concurrent sample carrying the previous planVersion.
   */
  public Snapshot publishWithPlanTransition(SampleToken token, long nextPlanVersion,
                                            boolean parsedOk, long fwBytes, long fileBytes,
                                            double[] seekableRanges, boolean diskCacheActive,
                                            boolean diskCacheCapped, long nowUptimeMs) {
    return publishInternal(token, true, nextPlanVersion, parsedOk, fwBytes, fileBytes,
        seekableRanges, diskCacheActive, diskCacheCapped, nowUptimeMs);
  }

  private Snapshot publishInternal(SampleToken token, boolean advancePlan, long nextPlanVersion,
                                   boolean parsedOk, long fwBytes, long fileBytes,
                                   double[] seekableRanges, boolean diskCacheActive,
                                   boolean diskCacheCapped, long nowUptimeMs) {
    synchronized (stateLock) {
      if (closed || token == null) {
        return snapshot;
      }
      if (token.loadGeneration != activeGeneration
          || token.planVersion != activePlanVersion
          || token.sampleSeq <= publishedSampleSeq) {
        return snapshot;
      }
      Snapshot prev = snapshot;
      long effFw = Math.max(0L, fwBytes);
      long effFile;
      double[] effRanges;
      if (parsedOk) {
        effFile = Math.max(0L, fileBytes);
        effRanges = seekableRanges;
      } else if (prev.loadGeneration == activeGeneration) {
        effFile = prev.fileBytes;
        effRanges = prev.seekableRanges;
      } else {
        effFile = Math.max(0L, fileBytes);
        effRanges = null;
      }
      long effPlan = advancePlan ? nextPlanVersion : activePlanVersion;
      if (advancePlan) {
        activePlanVersion = nextPlanVersion;
      }
      publishedSampleSeq = token.sampleSeq;
      Snapshot next = new Snapshot(activeGeneration, effPlan, effFw, effFile, effRanges,
          diskCacheActive, diskCacheCapped, nowUptimeMs);
      snapshot = next;
      return next;
    }
  }

  /**
   * Coalesced single-flight async refresh request safe to call from the Android UI thread.
   * Returns true if a background sample was actually scheduled.
   */
  public boolean requestRefreshAsync(long nowUptimeMs, long minIntervalMs, final Runnable sampleTask) {
    if (closed || sampleTask == null) return false;
    long prevReq = lastRequestUptimeMs;
    if (prevReq > 0L && (nowUptimeMs - prevReq) < minIntervalMs) return false;
    if (!inFlight.compareAndSet(false, true)) return false;
    lastRequestUptimeMs = nowUptimeMs;
    ScheduledExecutorService exec = ensureExecutor();
    if (exec == null) {
      inFlight.set(false);
      return false;
    }
    try {
      exec.execute(new Runnable() {
        @Override public void run() {
          try {
            if (!closed) sampleTask.run();
          } catch (Throwable ignored) {
          } finally {
            inFlight.set(false);
          }
        }
      });
      return true;
    } catch (RuntimeException rejected) {
      inFlight.set(false);
      return false;
    }
  }

  public boolean isSampleInFlight() {
    return inFlight.get();
  }

  /**
   * Schedule periodic background disk-cache guard on the same single-thread daemon executor.
   * Replaces any prior periodic monitor and binds the callback to a unique monotonic token so
   * a retiring callback can never cancel a newer monitor.
   */
  public long startPeriodic(long periodMs, final PeriodicCallback callback) {
    if (closed || callback == null || periodMs <= 0L) return 0L;
    ScheduledFuture<?> superseded;
    final long myToken;
    synchronized (execLock) {
      if (closed) return 0L;
      superseded = periodicTask;
      periodicTask = null;
      ScheduledExecutorService exec = ensureExecutorLocked();
      if (exec == null) {
        if (superseded != null) superseded.cancel(false);
        return 0L;
      }
      myToken = ++periodicToken;
      periodicTask = exec.scheduleWithFixedDelay(new Runnable() {
        @Override public void run() {
          synchronized (execLock) {
            if (closed || periodicToken != myToken) return;
          }
          boolean keepGoing = true;
          try {
            keepGoing = callback.onTick();
          } catch (Throwable ignored) {
          }
          if (!keepGoing) {
            stopPeriodic(myToken);
          }
        }
      }, periodMs, periodMs, TimeUnit.MILLISECONDS);
    }
    if (superseded != null) superseded.cancel(false);
    return myToken;
  }

  /** Cancel the active periodic monitor only if it still matches expectedToken. */
  public void stopPeriodic(long expectedToken) {
    if (expectedToken <= 0L) return;
    ScheduledFuture<?> task = null;
    synchronized (execLock) {
      if (periodicToken == expectedToken) {
        task = periodicTask;
        periodicTask = null;
        periodicToken++;
      }
    }
    if (task != null) task.cancel(false);
  }

  public void stopPeriodic() {
    ScheduledFuture<?> task;
    synchronized (execLock) {
      task = periodicTask;
      periodicTask = null;
      periodicToken++;
    }
    if (task != null) task.cancel(false);
  }

  public boolean hasPeriodicMonitor() {
    synchronized (execLock) {
      return periodicTask != null && !periodicTask.isCancelled();
    }
  }

  /** Current live worker count for diagnostics and host tests (0 when unused or idle-expired). */
  public int activeWorkerPoolSize() {
    synchronized (execLock) {
      return executor == null ? 0 : executor.getPoolSize();
    }
  }

  public void close() {
    synchronized (stateLock) {
      closed = true;
      publishedSampleSeq = ++nextSampleSeq;
      snapshot = Snapshot.EMPTY;
    }
    ScheduledThreadPoolExecutor exec;
    ScheduledFuture<?> task;
    synchronized (execLock) {
      task = periodicTask;
      periodicTask = null;
      periodicToken++;
      exec = executor;
      executor = null;
    }
    if (task != null) task.cancel(false);
    if (exec != null) exec.shutdownNow();
  }

  private ScheduledExecutorService ensureExecutor() {
    synchronized (execLock) {
      return ensureExecutorLocked();
    }
  }

  private ScheduledExecutorService ensureExecutorLocked() {
    if (closed) return null;
    if (executor == null) {
      ScheduledThreadPoolExecutor created = new ScheduledThreadPoolExecutor(1, new ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
          Thread t = new Thread(r, "mpvtv-cache-sampler");
          t.setDaemon(true);
          return t;
        }
      });
      created.setKeepAliveTime(idleKeepAliveMs, TimeUnit.MILLISECONDS);
      created.allowCoreThreadTimeOut(true);
      created.setRemoveOnCancelPolicy(true);
      executor = created;
    }
    return executor;
  }
}
