// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

import io.github.kvelzer.mpvtv.core.BorrowedDescriptorRegistry;
import io.github.kvelzer.mpvtv.core.BufferPolicy;
import io.github.kvelzer.mpvtv.core.CacheStateTracker;
import io.github.kvelzer.mpvtv.core.ObservedPlaybackState;
import io.github.kvelzer.mpvtv.core.PlaybackEventState;
import io.github.kvelzer.mpvtv.core.PlaybackServicePolicy;
import io.github.kvelzer.mpvtv.core.SeekTarget;
import java.io.Closeable;
import java.util.ArrayList;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Repeatable host regression tests for ObservedPlaybackState, CacheStateTracker, and
 * PlaybackEventState:
 * - observed property parity & real vs displayed seek position
 * - native cache-state parsing & error fallback
 * - atomic publish vs reset/close & monotonic concurrent sample ordering
 * - coherent planVersion revalidation across live resize & disk cap transitions
 * - periodic monitor token isolation (retiring callback never cancels replacement)
 * - split-lock pollEvent vs open/stop/release & track/chapter metadata invalidation races
 */
public final class PlaybackStateHostTest {
  private static int passed = 0;

  private static void check(boolean cond, String msg) {
    if (!cond) throw new AssertionError("FAIL: " + msg);
    passed++;
  }

  private static void testObservedStateParity() {
    ObservedPlaybackState empty = ObservedPlaybackState.EMPTY;
    check(empty.positionMs() == 0L, "Empty position 0");
    check(empty.durationMs() == 0L, "Empty duration 0");
    check(empty.width() == 0 && empty.height() == 0, "Empty dims 0");
    check(!empty.isPauseNo(), "Empty pause is not playing");
    check(!empty.isBufferingYes(), "Empty paused-for-cache is false");
    check(empty.bufferPercentage() == 0, "Empty bufferPercentage 0");
    check(empty.bufferedPositionMs() == 0L, "Empty bufferedPositionMs 0");
    check(empty.cacheDurationMs() == 0L, "Empty cacheDurationMs 0");
    check(empty.cacheSpeedBytesPerSec() == 0L, "Empty cacheSpeed 0");
    check("".equals(empty.currentSubtitleText()), "Empty subtitle text");

    double[] nums = new double[ObservedPlaybackState.NUM_COUNT];
    nums[ObservedPlaybackState.NUM_TIME_POS] = 123.456;
    nums[ObservedPlaybackState.NUM_DURATION] = 3600.5;
    nums[ObservedPlaybackState.NUM_PAUSE] = 0.0; // "no" -> playing
    nums[ObservedPlaybackState.NUM_DWIDTH] = 3840.0;
    nums[ObservedPlaybackState.NUM_DHEIGHT] = 2160.0;
    nums[ObservedPlaybackState.NUM_PAUSED_FOR_CACHE] = 1.0; // "yes" -> buffering
    nums[ObservedPlaybackState.NUM_CACHE_BUFFERING_STATE] = 67.8;
    nums[ObservedPlaybackState.NUM_DEMUXER_CACHE_TIME] = 150.0;
    nums[ObservedPlaybackState.NUM_DEMUXER_CACHE_DURATION] = 24.25;
    nums[ObservedPlaybackState.NUM_CACHE_SPEED] = 4_500_000.4;
    String[] strs = new String[] {"Line 1", "Line 2", "2", "1", "3", "4"};
    ObservedPlaybackState s = ObservedPlaybackState.fromBuffers(nums, strs);

    check(s.positionMs() == 123_456L, "Position ms");
    check(s.durationMs() == 3_600_500L, "Duration ms");
    check(s.width() == 3840 && s.height() == 2160, "4K dims");
    check(s.isPauseNo(), "pause=0.0 means playing");
    check(s.isBufferingYes(), "pausedForCache=1.0 means buffering");
    check(s.bufferPercentage() == 67, "Buffer pct truncated & clamped");
    check(s.bufferedPositionMs() == 123_456L + 24_250L, "bufferedPosition prefers demuxer-cache-duration");
    check(s.cacheDurationMs() == 24_250L, "cacheDurationMs from demuxer-cache-duration");
    check(s.cacheSpeedBytesPerSec() == 4_500_000L, "cacheSpeed rounded");
    check("Line 1\nLine 2".equals(s.currentSubtitleText()), "Dual subtitle join");
    check("3".equals(s.selectedTrackId("sub")) && "4".equals(s.secondarySid), "Sub track IDs");
    check("2".equals(s.selectedTrackId("audio")) && "1".equals(s.selectedTrackId("video")), "Audio/Video IDs");

    // Non-zero-PTS fallback when demuxer-cache-duration is 0/NaN
    nums[ObservedPlaybackState.NUM_DEMUXER_CACHE_DURATION] = Double.NaN;
    nums[ObservedPlaybackState.NUM_DEMUXER_CACHE_TIME] = 140.0;
    nums[ObservedPlaybackState.NUM_CACHE_BUFFERING_STATE] = 150.0;
    nums[ObservedPlaybackState.NUM_CACHE_SPEED] = 0.0;
    ObservedPlaybackState s2 = ObservedPlaybackState.fromBuffers(nums, new String[] {"Only primary", "", "2", "1", "3", "no"});
    check(s2.bufferedPositionMs() == 140_000L, "Fallback to demuxer-cache-time");
    check(s2.cacheDurationMs() == 140_000L - 123_456L, "Fallback cacheDurationMs");
    check(s2.bufferPercentage() == 100, "Buffer pct clamped to 100");
    check(s2.cacheSpeedBytesPerSec() == 0L, "Zero observed cache speed returns 0 cleanly");
    check("Only primary".equals(s2.currentSubtitleText()), "Primary-only subtitle text");

    // Immediate update after accepted set("pause", "yes")
    ObservedPlaybackState paused = s.withUpdatedProperty("pause", "yes");
    check(!paused.isPauseNo(), "withUpdatedProperty pause=yes immediately marks paused");
    check(s.isPauseNo(), "Original snapshot remains immutable");
    ObservedPlaybackState swapped = s.withUpdatedProperty("sid", "9").withUpdatedProperty("secondary-sid", "no");
    check("9".equals(swapped.sid) && "no".equals(swapped.secondarySid), "Track ID immediate update");
  }

  private static void testRealVsDisplayedSeekPosition() {
    SeekTarget seek = new SeekTarget();
    double[] nums = new double[ObservedPlaybackState.NUM_COUNT];
    nums[ObservedPlaybackState.NUM_TIME_POS] = 100.0;
    nums[ObservedPlaybackState.NUM_DURATION] = 600.0;
    nums[ObservedPlaybackState.NUM_PAUSE] = 0.0;
    ObservedPlaybackState obs = ObservedPlaybackState.fromBuffers(nums, new String[ObservedPlaybackState.STR_COUNT]);

    long target = seek.queueStep(obs.positionMs(), 10_000L, obs.durationMs(), false);
    check(target == 110_000L, "Queued +10s target");
    long displayed = seek.position(obs.positionMs(), obs.isPauseNo(), 1000L);
    check(displayed == 110_000L && obs.positionMs() == 100_000L,
        "Displayed seek position (110s) stays distinct from real observed decoder clock (100s)");

    seek.dispatch(1000L, false, obs.positionMs());
    check(seek.position(obs.positionMs(), true, 1200L) == 110_000L, "In-flight seek holds target before decoder settles");
    nums[ObservedPlaybackState.NUM_TIME_POS] = 110.05;
    ObservedPlaybackState settled = ObservedPlaybackState.fromBuffers(nums, new String[ObservedPlaybackState.STR_COUNT]);
    check(seek.position(settled.positionMs(), true, 1400L) == 110_050L && !seek.active(),
        "Settled observed clock releases SeekTarget cleanly");
  }

  private static void testNativeCacheStateParsingAndFallback() {
    long fiveGiB = 5L * 1024L * 1024L * 1024L + 12345L;
    double[] raw = new double[] {24_000_000.0, (double) fiveGiB, 2.0, 10.0, 35.5, 120.0, 180.25};
    CacheStateTracker.ParsedNativeState parsed = CacheStateTracker.parseNativeState(raw);
    check(parsed != null, "Valid native cache array parsed");
    check(parsed.fwBytes == 24_000_000L && parsed.fileBytes == fiveGiB, "Exact 64-bit byte counts preserved");
    check(parsed.seekableRanges != null && parsed.seekableRanges.length == 4
        && parsed.seekableRanges[0] == 10.0 && parsed.seekableRanges[3] == 180.25, "Parsed 2 seekable ranges");

    check(CacheStateTracker.parseNativeState(null) == null, "Null native array rejected");
    check(CacheStateTracker.parseNativeState(new double[] {1.0, 2.0}) == null, "Short array rejected");
    check(CacheStateTracker.parseNativeState(new double[] {Double.NaN, 0.0, 0.0}) == null, "NaN fwBytes rejected");
    CacheStateTracker.ParsedNativeState filtered = CacheStateTracker.parseNativeState(
        new double[] {1024.0, 0.0, 2.0, 50.0, 10.0, 20.0, 30.0});
    check(filtered != null && filtered.seekableRanges != null && filtered.seekableRanges.length == 2
        && filtered.seekableRanges[0] == 20.0 && filtered.seekableRanges[1] == 30.0,
        "Inverted range filtered out while valid range preserved");

    CacheStateTracker tracker = new CacheStateTracker();
    try {
      tracker.reset(1L, 1L);
      CacheStateTracker.SampleToken t1 = tracker.beginSample();
      tracker.publish(t1, true, 10_000L, 500_000L, new double[] {10.0, 40.0}, true, false, 100L);
      CacheStateTracker.SampleToken t2 = tracker.beginSample();
      CacheStateTracker.Snapshot afterErr = tracker.publish(t2, false, 12_000L, 0L, null, true, false, 200L);
      check(afterErr.fwBytes == 12_000L && afterErr.fileBytes == 500_000L
          && afterErr.seekableRanges != null && afterErr.seekableRanges.length == 2,
          "Fallback publish preserves prior valid fileBytes and seekableRanges");
      check(afterErr.displayBytes() == 500_000L && afterErr.hasDiskBytes(), "Uncapped disk displayBytes");
      CacheStateTracker.SampleToken t3 = tracker.beginSample();
      CacheStateTracker.Snapshot capped = tracker.publish(t3, true, 8_000L, 500_000L,
          new double[] {10.0, 40.0}, true, true, 300L);
      check(capped.displayBytes() == 508_000L, "Capped disk displayBytes sums fileBytes + fwBytes");
    } finally {
      tracker.close();
    }
  }

  private static void testBufferedRangeAccuracy() {
    CacheStateTracker.Snapshot withRanges = new CacheStateTracker.Snapshot(
        1L, 1024L, 0L, new double[] {10.0, 35.0, 120.0, 180.0}, false, false, 100L);
    check(withRanges.isPositionBuffered(20_000L, 0L, 0L), "Inside first range");
    check(withRanges.isPositionBuffered(9_600L, 0L, 0L), "Within -0.5s tolerance");
    check(withRanges.isPositionBuffered(35_400L, 0L, 0L), "Within +0.5s tolerance");
    check(!withRanges.isPositionBuffered(60_000L, 0L, 200_000L), "Gap between ranges is not buffered");
    check(withRanges.isPositionBuffered(150_000L, 0L, 0L), "Inside second range");
    check(!withRanges.isPositionBuffered(-100L, 0L, 100_000L), "Negative target rejected");

    CacheStateTracker.Snapshot noRanges = CacheStateTracker.Snapshot.EMPTY;
    check(noRanges.isPositionBuffered(15_000L, 10_000L, 30_000L), "Fallback buffered inside [pos, buffered]");
    check(!noRanges.isPositionBuffered(40_000L, 10_000L, 30_000L), "Fallback unbuffered past buffered");
  }

  private static void testDiskCacheCapPolicy() {
    long gib = 1024L * 1024L * 1024L;
    long reserve = BufferPolicy.DISK_CACHE_RESERVE_MB * 1024L * 1024L;
    check(!CacheStateTracker.shouldCapDiskCache(false, false, gib, gib * 2, 100L), "Inactive disk never caps");
    check(!CacheStateTracker.shouldCapDiskCache(true, true, gib, gib * 2, 100L), "Already capped never recaps");
    check(!CacheStateTracker.shouldCapDiskCache(true, false, gib, gib / 2, reserve + 100_000_000L),
        "Under limit with reserve stays active");
    check(CacheStateTracker.shouldCapDiskCache(true, false, gib, gib, reserve + 100_000_000L),
        "Hitting disk limit triggers cap");
    check(CacheStateTracker.shouldCapDiskCache(true, false, gib, 1024L, reserve - 1L),
        "Dropping below 768 MB storage reserve triggers cap");
    check(!CacheStateTracker.shouldCapDiskCache(true, false, gib, 1024L, 0L),
        "Unknown usableDiskBytes=0 does not spuriously cap");
  }

  /**
   * Regression tests for Batch 4b concurrency invariants in CacheStateTracker:
   * 1. Stale token captured before reset(2) cannot publish after reset(2) (Codex reproducer).
   * 2. Older concurrent sample cannot overwrite newer published sample in the same generation.
   * 3. Live buffer plan resize (updatePlanVersion) and cap transition (publishWithPlanTransition)
   *    invalidate stale tokens atomically.
   * 4. Close atomically fences publish() and reset() under concurrent stress.
   */
  private static void testAtomicPublicationOrderingAndPlanCoherence() throws Exception {
    CacheStateTracker tracker = new CacheStateTracker();
    try {
      // 1. Exact stale-capture interleaving reproducer: reset(1), beginSample(), reset(2), publish()
      tracker.reset(1L);
      CacheStateTracker.SampleToken staleGen1 = tracker.beginSample();
      check(staleGen1 != null && staleGen1.loadGeneration == 1L, "Captured gen=1 token");
      tracker.reset(2L);
      check(!tracker.isTokenCurrent(staleGen1), "gen=1 token invalidated immediately by reset(2)");
      CacheStateTracker.Snapshot afterStale = tracker.publish(
          staleGen1, true, 123L, 456L, new double[] {0.0, 99.0}, true, false, 1000L);
      check(afterStale.loadGeneration == 2L && afterStale.fwBytes == 0L
          && afterStale.fileBytes == 0L && afterStale.seekableRanges == null,
          "Stale gen=1 publish rejected atomically after reset(2)");
      check(tracker.snapshot().loadGeneration == 2L && tracker.snapshot().fwBytes == 0L,
          "Tracker snapshot remained clean gen=2");

      // 2. Older concurrent sample in SAME generation cannot overwrite newer sample
      tracker.reset(3L, 10L);
      CacheStateTracker.SampleToken older = tracker.beginSample();
      CacheStateTracker.SampleToken newer = tracker.beginSample();
      check(older != null && newer != null && newer.sampleSeq > older.sampleSeq,
          "Monotonic sample sequence assigned");
      tracker.publish(newer, true, 200_000L, 500_000L, new double[] {10.0, 60.0}, true, false, 2000L);
      check(!tracker.isTokenCurrent(older), "Older token marked stale once newer sample published");
      CacheStateTracker.Snapshot staleCap = tracker.publishWithPlanTransition(
          older, 11L, true, 50_000L, 100_000L, null, true, true, 2100L);
      check(staleCap.planVersion == 10L && !staleCap.diskCacheCapped
          && tracker.beginSample().planVersion == 10L,
          "Slow disk probe cannot advance the plan after a newer Properties sample");
      CacheStateTracker.Snapshot afterOld = tracker.publish(
          older, true, 50_000L, 100_000L, new double[] {0.0, 10.0}, true, false, 1500L);
      check(afterOld.fwBytes == 200_000L && afterOld.fileBytes == 500_000L
          && afterOld.sampledAtUptimeMs == 2000L,
          "Older concurrent sample rejected; newer telemetry preserved");

      // 3. Live buffer resize (enlarging disk limit or switching disk->RAM) invalidates in-flight sample
      CacheStateTracker.SampleToken preResize = tracker.beginSample();
      // Live resize enlarges limit -> advances planVersion 10 -> 11, uncapped disk
      tracker.updatePlanVersion(11L, true, false);
      check(!tracker.isTokenCurrent(preResize), "Pre-resize token invalidated by updatePlanVersion");
      tracker.publishWithPlanTransition(
          preResize, 12L, true, 200_000L, 500_000L, new double[] {10.0, 60.0}, true, true, 2100L);
      check(tracker.snapshot().planVersion == 11L && !tracker.snapshot().diskCacheCapped,
          "Stale pre-resize sample cannot cap newly enlarged disk buffer");

      // Live disk -> RAM switch updates snapshot flags immediately while keeping fwBytes
      tracker.updatePlanVersion(12L, false, false);
      check(!tracker.snapshot().diskCacheActive && !tracker.snapshot().hasDiskBytes()
          && tracker.snapshot().fwBytes == 200_000L && tracker.snapshot().planVersion == 12L,
          "Live disk->RAM switch reflected immediately in volatile snapshot");

      // Cap transition atomically advances planVersion and invalidates concurrent uncapped sibling
      tracker.reset(4L, 20L);
      CacheStateTracker.SampleToken capWinner = tracker.beginSample();
      CacheStateTracker.SampleToken lateUncapped = tracker.beginSample();
      // Note: capWinner has smaller sampleSeq than lateUncapped, simulating an earlier sample hitting cap
      CacheStateTracker.Snapshot capped = tracker.publishWithPlanTransition(
          capWinner, 21L, true, 16_000L, 1_000_000L, new double[] {0.0, 120.0}, true, true, 3000L);
      check(capped.diskCacheCapped && capped.planVersion == 21L, "Cap transition committed planVersion=21");
      // lateUncapped still carries stale planVersion=20 -> MUST be rejected even with higher sampleSeq!
      CacheStateTracker.Snapshot afterLate = tracker.publish(
          lateUncapped, true, 32_000L, 1_000_000L, new double[] {0.0, 125.0}, true, false, 3100L);
      check(afterLate.diskCacheCapped && afterLate.planVersion == 21L && afterLate.fwBytes == 16_000L,
          "Concurrent pre-cap sample cannot uncap snapshot after publishWithPlanTransition");

      // Same loadGeneration reused after reset() still rejects pre-reset token via monotonic sampleSeq
      CacheStateTracker.SampleToken preSameGenReset = tracker.beginSample();
      tracker.reset(4L, 21L);
      tracker.publish(preSameGenReset, true, 777L, 888L, null, false, false, 3200L);
      check(tracker.snapshot().fwBytes == 0L, "Pre-reset token rejected even if generation/plan numbers match");
    } finally {
      tracker.close();
    }

    // 4. Multi-threaded stress: concurrent publish() vs reset() and close()
    for (int iter = 0; iter < 150; iter++) {
      final CacheStateTracker t = new CacheStateTracker();
      t.reset(1L, 1L);
      final CacheStateTracker.SampleToken tok = t.beginSample();
      final CountDownLatch go = new CountDownLatch(1);
      final boolean testClose = (iter % 2 == 0);
      Thread writer = new Thread(() -> {
        try { go.await(); } catch (InterruptedException ignored) { }
        t.publish(tok, true, 999L, 888L, new double[] {0.0, 5.0}, true, false, 100L);
      });
      Thread mutator = new Thread(() -> {
        try { go.await(); } catch (InterruptedException ignored) { }
        if (testClose) {
          t.close();
        } else {
          t.reset(2L, 2L);
        }
      });
      writer.start();
      mutator.start();
      go.countDown();
      writer.join(2000);
      mutator.join(2000);
      if (testClose) {
        check(t.snapshot() == CacheStateTracker.Snapshot.EMPTY,
            "Concurrent publish vs close left EMPTY snapshot iter=" + iter);
        t.reset(99L, 99L);
        check(t.snapshot() == CacheStateTracker.Snapshot.EMPTY,
            "Post-close reset cannot resurrect snapshot iter=" + iter);
      } else {
        CacheStateTracker.Snapshot snap = t.snapshot();
        check(snap.loadGeneration == 2L && snap.fwBytes == 0L && snap.fileBytes == 0L,
            "Concurrent publish vs reset(2) never left stale gen=1 data iter=" + iter);
        t.close();
      }
    }
  }

  /**
   * Regression test: an old periodic monitor callback returning false after being replaced
   * must NEVER cancel the replacement monitor.
   */
  private static void testPeriodicMonitorReplacementIsolation() throws Exception {
    CacheStateTracker tracker = new CacheStateTracker();
    try {
      CountDownLatch m1Entered = new CountDownLatch(1);
      CountDownLatch m1Release = new CountDownLatch(1);
      AtomicInteger m1Ticks = new AtomicInteger(0);
      AtomicInteger m2Ticks = new AtomicInteger(0);
      CountDownLatch m2ReachedThree = new CountDownLatch(1);

      long tok1 = tracker.startPeriodic(15L, () -> {
        m1Ticks.incrementAndGet();
        m1Entered.countDown();
        try { m1Release.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        return false; // Retiring monitor requests self-stop after replacement is already installed!
      });
      check(tok1 > 0L, "First periodic monitor registered");
      check(m1Entered.await(2, TimeUnit.SECONDS), "First periodic monitor entered onTick");

      // While M1 is mid-callback, install replacement monitor M2
      long tok2 = tracker.startPeriodic(15L, () -> {
        if (m2Ticks.incrementAndGet() >= 3) m2ReachedThree.countDown();
        return true;
      });
      check(tok2 > tok1, "Replacement periodic monitor received distinct token");

      // Release M1 so it returns false -> triggers stopPeriodic(tok1), which must NOT cancel M2
      m1Release.countDown();
      check(m2ReachedThree.await(2, TimeUnit.SECONDS),
          "Replacement monitor M2 stayed alive and ticked >= 3 times despite M1 returning false");
      check(tracker.hasPeriodicMonitor(), "Replacement monitor still active");

      // Explicit stopPeriodic with stale tok1 must NOT cancel M2
      tracker.stopPeriodic(tok1);
      check(tracker.hasPeriodicMonitor(), "Stale stopPeriodic(tok1) did not cancel M2");

      // Explicit stopPeriodic with current tok2 stops M2 cleanly
      tracker.stopPeriodic(tok2);
      check(!tracker.hasPeriodicMonitor(), "stopPeriodic(tok2) cancelled M2 cleanly");
    } finally {
      tracker.close();
    }
  }

  private static void testSingleFlightCoalescingStaleRejectionAndTeardown() throws Exception {
    CacheStateTracker tracker = new CacheStateTracker();
    tracker.reset(1L, 1L);
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger runs = new AtomicInteger(0);

    long t0 = System.nanoTime();
    boolean scheduledFirst = tracker.requestRefreshAsync(1000L, 1000L, () -> {
      CacheStateTracker.SampleToken tok = tracker.beginSample();
      runs.incrementAndGet();
      entered.countDown();
      try { release.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
      tracker.publish(tok, true, 999_999L, 0L, new double[] {0.0, 10.0}, false, false, 1250L);
    });
    check(scheduledFirst, "First async refresh scheduled");
    check(entered.await(2, TimeUnit.SECONDS), "Background sampler entered");
    for (int i = 0; i < 10; i++) {
      boolean extra = tracker.requestRefreshAsync(5000L + i * 1000L, 1000L, () -> runs.incrementAndGet());
      check(!extra, "Coalesced duplicate while sample in flight iter " + i);
    }
    long uiElapsedMs = (System.nanoTime() - t0) / 1_000_000L;
    check(uiElapsedMs < 200, "UI-thread async requests never blocked (elapsed=" + uiElapsedMs + " ms)");

    // Bump loadGeneration mid-flight -> stale snapshot MUST be rejected
    tracker.reset(2L, 2L);
    release.countDown();
    long deadline = System.nanoTime() + 2_000_000_000L;
    while (tracker.isSampleInFlight() && System.nanoTime() < deadline) Thread.sleep(5);
    check(!tracker.isSampleInFlight(), "In-flight flag cleared after sample finished");
    check(runs.get() == 1, "Single-flight ran exactly 1 sample, got " + runs.get());
    check(tracker.snapshot().loadGeneration == 2L && tracker.snapshot().fwBytes == 0L
        && tracker.snapshot().seekableRanges == null,
        "Stale gen=1 snapshot rejected after reset(2)");

    // Subsequent fresh sample on gen=2 succeeds
    CountDownLatch secondDone = new CountDownLatch(1);
    boolean scheduledSecond = tracker.requestRefreshAsync(10_000L, 1000L, () -> {
      CacheStateTracker.SampleToken tok = tracker.beginSample();
      tracker.publish(tok, true, 4_194_304L, 0L, new double[] {5.0, 25.0}, false, false, 10_010L);
      secondDone.countDown();
    });
    check(scheduledSecond && secondDone.await(2, TimeUnit.SECONDS), "Fresh gen=2 sample completed");
    check(tracker.snapshot().fwBytes == 4_194_304L && tracker.snapshot().isPositionBuffered(15_000L, 0L, 0L),
        "Fresh gen=2 snapshot published cleanly");

    // Close shuts down daemon thread cleanly and rejects further scheduling/publication
    CacheStateTracker.SampleToken preClose = tracker.beginSample();
    tracker.close();
    check(!tracker.requestRefreshAsync(20_000L, 0L, () -> runs.incrementAndGet()),
        "Closed tracker refuses async refresh");
    check(tracker.beginSample() == null, "Closed tracker beginSample returns null");
    tracker.publish(preClose, true, 12345L, 0L, null, false, false, 20_000L);
    check(tracker.snapshot() == CacheStateTracker.Snapshot.EMPTY, "Closed tracker stays EMPTY");
    Thread.sleep(60);
    int alive = 0;
    for (Thread t : Thread.getAllStackTraces().keySet()) {
      if (t.isAlive() && "mpvtv-cache-sampler".equals(t.getName())) alive++;
    }
    check(alive == 0, "Zero retained mpvtv-cache-sampler threads after close, got " + alive);
  }

  /**
   * Regression tests for PlaybackEventState split-locking correctness vs open(), stopPlayback(),
   * release(), tracks(), and chapters().
   */
  private static void testPlaybackEventStateSplitLocking() throws Exception {
    PlaybackEventState<String, String> state = new PlaybackEventState<>();

    // 1. Stale file-loaded from File 1 must not mark File 2 ready after beginTransition()
    long ep1 = state.beginTransition("Opening");
    long ep2 = state.beginTransition("Opening");
    check(state.applyPolledEvent(ep1, "file-loaded") == null,
        "Stale file-loaded from prior epoch discarded");
    check(!state.isReady() && "Opening".equals(state.status()),
        "Ready stays false and status stays Opening after stale file-loaded");

    // 2. Real file-loaded for File 2 succeeds; stale end-file / error from File 1 must not disturb File 2
    check("file-loaded".equals(state.applyPolledEvent(ep2, "file-loaded")),
        "Current epoch file-loaded accepted");
    check(state.isReady() && "".equals(state.status()), "File 2 marked ready");
    check(state.applyPolledEvent(ep1, "end-file") == null,
        "Stale end-file from File 1 discarded");
    check(state.isReady(), "File 2 remains ready after stale end-file");
    check(state.applyPolledEvent(ep1, "error:stale network error") == null,
        "Stale error from File 1 discarded");
    check(state.isReady() && "".equals(state.status()),
        "File 2 ready & status unaffected by stale error");

    // 3. Stale trackMetadata & chapterMetadata reads racing with track-list-changed / file-loaded
    long tvBefore = state.trackVersion();
    // Simulate pollEvent receiving track-list-changed while tracks() was reading old tracks
    check("track-list-changed".equals(state.applyPolledEvent(ep2, "track-list-changed")),
        "track-list-changed accepted");
    check(!state.cacheTracks(tvBefore, Arrays.asList("old-sub")),
        "Stale track list rejected after concurrent track-list-changed");
    check(state.tracksIfValid() == null, "trackMetadata remains null so next call refreshes");

    long tvFresh = state.trackVersion();
    check(state.cacheTracks(tvFresh, Arrays.asList("audio-1", "sub-1")),
        "Fresh track list cached at current version");
    check(state.tracksIfValid() != null && state.tracksIfValid().size() == 2,
        "Cached track list readable");

    long cvBefore = state.chapterVersion();
    // Simulate file-loaded arriving while chapters() was reading old chapters
    state.applyPolledEvent(ep2, "file-loaded");
    check(!state.cacheChapters(cvBefore, Collections.singletonList("old-chapter")),
        "Stale chapters rejected after concurrent file-loaded");
    check(state.chaptersIfValid() == null, "chapterMetadata remains null after invalidation");
    long cvFresh = state.chapterVersion();
    check(state.cacheChapters(cvFresh, Arrays.asList("Ch1", "Ch2")),
        "Fresh chapters cached at current version");
    check(state.chaptersIfValid() != null && state.chaptersIfValid().size() == 2,
        "Cached chapters readable");

    // 4. Stale observed state & events rejected after markReleased()
    double[] nums = new double[ObservedPlaybackState.NUM_COUNT];
    nums[ObservedPlaybackState.NUM_TIME_POS] = 42.0;
    nums[ObservedPlaybackState.NUM_PAUSE] = 0.0;
    ObservedPlaybackState playingObs = ObservedPlaybackState.fromBuffers(
        nums, new String[ObservedPlaybackState.STR_COUNT]);
    check(state.publishObserved(ep2, playingObs), "Observed state published on active epoch");
    check(state.observed().positionMs() == 42_000L, "Published observed state visible");

    state.markReleased();
    check(state.isReleased() && !state.isReady() && state.observed() == ObservedPlaybackState.EMPTY,
        "markReleased clears ready and observed");
    check(!state.publishObserved(ep2, playingObs),
        "Stale observed state cannot resurrect after markReleased");
    check(state.observed() == ObservedPlaybackState.EMPTY, "Observed stays EMPTY after rejected publish");
    check(state.applyPolledEvent(ep2, "file-loaded") == null && !state.isReady(),
        "Released state rejects file-loaded");
    check(!state.cacheTracks(state.trackVersion(), Collections.singletonList("x"))
        && state.tracksIfValid() == null,
        "Released state rejects track caching");

    // 5. Multi-threaded interleaving stress: concurrent pollEvent/syncObserved vs open/release/tracks
    for (int iter = 0; iter < 150; iter++) {
      final PlaybackEventState<String, String> st = new PlaybackEventState<>();
      final long e1 = st.beginTransition("Opening");
      final long tv1 = st.trackVersion();
      final boolean doRelease = (iter % 2 == 0);
      final CountDownLatch go = new CountDownLatch(1);
      final AtomicReference<String> polledAccepted = new AtomicReference<>();
      final AtomicBoolean staleTrackCached = new AtomicBoolean(false);

      Thread poller = new Thread(() -> {
        try { go.await(); } catch (InterruptedException ignored) { }
        st.publishObserved(e1, playingObs);
        polledAccepted.set(st.applyPolledEvent(e1, "file-loaded"));
      });
      Thread lifecycle = new Thread(() -> {
        try { go.await(); } catch (InterruptedException ignored) { }
        if (doRelease) {
          st.markReleased();
        } else {
          st.beginTransition("Opening");
        }
        staleTrackCached.set(st.cacheTracks(tv1, Collections.singletonList("stale")));
      });
      poller.start();
      lifecycle.start();
      go.countDown();
      poller.join(2000);
      lifecycle.join(2000);

      check(!st.isReady(), "After concurrent transition/release, ready must be false iter=" + iter);
      check(!staleTrackCached.get() && st.tracksIfValid() == null,
          "Stale track cache rejected after concurrent transition/release iter=" + iter);
      if (doRelease) {
        check(st.observed() == ObservedPlaybackState.EMPTY,
            "After concurrent release, observed must be EMPTY iter=" + iter);
      }
    }
  }

  private static void testPlaybackServicePolicyAndCadences() {
    // 1. NotificationKey deduplication across every field
    int q1 = PlaybackServicePolicy.queueSignature(Arrays.asList("file:///a.mkv", "file:///b.mkv"));
    int q2 = PlaybackServicePolicy.queueSignature(Arrays.asList("file:///b.mkv", "file:///a.mkv"));
    check(q1 != q2, "Queue signature is order-sensitive");
    check(PlaybackServicePolicy.queueSignature(Collections.<String>emptyList()) == 0,
        "Empty queue signature is zero");

    PlaybackServicePolicy.NotificationKey base = new PlaybackServicePolicy.NotificationKey(
        100, "http://host/v.mkv", "HW", "Movie", "Playing", true, false, true, true, false, q1);
    PlaybackServicePolicy.NotificationKey same = new PlaybackServicePolicy.NotificationKey(
        100, "http://host/v.mkv", "HW", "Movie", "Playing", true, false, true, true, false, q1);
    check(base.equals(same) && base.hashCode() == same.hashCode(), "Identical NotificationKeys match");
    check(!base.equals(new PlaybackServicePolicy.NotificationKey(
        101, "http://host/v.mkv", "HW", "Movie", "Playing", true, false, true, true, false, q1)),
        "Different sessionIdentity invalidates NotificationKey");
    check(!base.equals(new PlaybackServicePolicy.NotificationKey(
        100, "http://host/v.mkv", "HW", "Movie", "Paused", false, false, true, false, false, q1)),
        "Play->Pause invalidates NotificationKey");
    check(!base.equals(new PlaybackServicePolicy.NotificationKey(
        100, "http://host/v.mkv", "HW", "Movie", "Playing", true, false, true, true, false, q2)),
        "Reordered queue invalidates NotificationKey");

    // 2. MetadataKey deduplication
    PlaybackServicePolicy.MetadataKey m1 = new PlaybackServicePolicy.MetadataKey("Movie", 3_600_000L);
    PlaybackServicePolicy.MetadataKey m2 = new PlaybackServicePolicy.MetadataKey("Movie", 3_600_000L);
    PlaybackServicePolicy.MetadataKey m3 = new PlaybackServicePolicy.MetadataKey("Movie", 3_601_000L);
    check(m1.equals(m2) && m1.hashCode() == m2.hashCode() && !m1.equals(m3),
        "MetadataKey deduplicates identical title+duration and catches changes");

    // 3. MediaSession PlaybackState extrapolation & drift detection
    long acts = 0xFFL;
    int PLAYING = PlaybackServicePolicy.STATE_PLAYING;
    int PAUSED = 2;
    check(PlaybackServicePolicy.shouldUpdatePlaybackState(
        false, 0, 0, 0, 1.0f, 0, PLAYING, acts, 10_000L, 1.0f, 1000L, false),
        "First PlaybackState always pushes");
    check(!PlaybackServicePolicy.shouldUpdatePlaybackState(
        true, PLAYING, acts, 10_000L, 1.0f, 1000L, PLAYING, acts, 12_050L, 1.0f, 3000L, false),
        "Steady 1.0x playback matching extrapolation skips redundant Binder IPC");
    check(!PlaybackServicePolicy.shouldUpdatePlaybackState(
        true, PLAYING, acts, 10_000L, 1.5f, 1000L, PLAYING, acts, 13_000L, 1.5f, 3000L, false),
        "Steady 1.5x playback matching extrapolation skips redundant Binder IPC");
    check(PlaybackServicePolicy.shouldUpdatePlaybackState(
        true, PLAYING, acts, 10_000L, 1.0f, 1000L, PLAYING, acts, 22_000L, 1.0f, 3000L, false),
        "Seek while playing (>1500ms drift) triggers PlaybackState update");
    check(!PlaybackServicePolicy.shouldUpdatePlaybackState(
        true, PAUSED, acts, 22_000L, 1.0f, 3000L, PAUSED, acts, 22_000L, 1.0f, 60_000L, false),
        "Paused unchanged skips all PlaybackState Binder IPCs");
    check(PlaybackServicePolicy.shouldUpdatePlaybackState(
        true, PAUSED, acts, 22_000L, 1.0f, 3000L, PAUSED, acts, 32_000L, 1.0f, 5000L, false),
        "Paused seek (>500ms) triggers PlaybackState update");
    check(PlaybackServicePolicy.shouldUpdatePlaybackState(
        true, PLAYING, acts, 10_000L, 1.0f, 1000L, PLAYING, acts, 11_000L, 2.0f, 2000L, false),
        "Speed change triggers PlaybackState update");
    check(PlaybackServicePolicy.shouldUpdatePlaybackState(
        true, PLAYING, acts, 10_000L, 1.0f, 1000L, PAUSED, acts, 11_000L, 1.0f, 2000L, false),
        "State transition triggers PlaybackState update");

    // 4. Periodic save throttle: zero flash writes when paused unchanged, 5s throttle when playing
    check(PlaybackServicePolicy.shouldSavePeriodic(
        false, null, 0L, 0L, "file:///a.mkv", 5000L, true, 1000L),
        "First periodic save proceeds");
    check(!PlaybackServicePolicy.shouldSavePeriodic(
        true, "file:///a.mkv", 5000L, 1000L, "file:///a.mkv", 5000L, false, 300_000L),
        "Paused unchanged position skips flash write indefinitely");
    check(PlaybackServicePolicy.shouldSavePeriodic(
        true, "file:///a.mkv", 5000L, 1000L, "file:///a.mkv", 15_000L, false, 2000L),
        "Paused seek (>=500ms) saves once");
    check(!PlaybackServicePolicy.shouldSavePeriodic(
        true, "file:///a.mkv", 5000L, 1000L, "file:///a.mkv", 8000L, true, 4000L),
        "Active playing <5s throttles periodic flash write");
    check(PlaybackServicePolicy.shouldSavePeriodic(
        true, "file:///a.mkv", 5000L, 1000L, "file:///a.mkv", 10_000L, true, 6000L),
        "Active playing >=5s with >=1s progress triggers periodic save");
    check(PlaybackServicePolicy.shouldSavePeriodic(
        true, "file:///a.mkv", 5000L, 1000L, "file:///b.mkv", 5000L, false, 2000L),
        "URI change triggers periodic save");

    // 5. Adaptive service/player/cache cadences
    check(PlaybackServicePolicy.nextServiceUpdateDelayMs(false, true, false, false, false, false) == 1000L,
        "Background service keeps 1s cadence");
    check(PlaybackServicePolicy.nextServiceUpdateDelayMs(true, true, false, false, false, false) == 2000L,
        "Foreground playing service uses 2s cadence");
    check(PlaybackServicePolicy.nextServiceUpdateDelayMs(true, false, false, false, false, false) == 5000L,
        "Foreground paused service backs off to 5s cadence");
    check(PlaybackServicePolicy.nextServiceUpdateDelayMs(true, false, false, false, false, true) == 1000L,
        "Active sleep timer keeps 1s cadence");

    check(PlaybackServicePolicy.nextPlayerTickDelayMs(false, false, false, false, false, false, false, false) == 30L,
        "Startup tick stays 30ms");
    check(PlaybackServicePolicy.nextPlayerTickDelayMs(true, true, false, false, false, false, false, false) == 200L,
        "Playing tick stays 200ms");
    check(PlaybackServicePolicy.nextPlayerTickDelayMs(true, false, false, true, false, false, false, false) == 200L,
        "Paused with visible controls stays 200ms");
    check(PlaybackServicePolicy.nextPlayerTickDelayMs(true, false, false, false, false, false, false, false) == 1000L,
        "Paused with hidden controls backs off to 1000ms");
    check(PlaybackServicePolicy.nextPlayerTickDelayMs(true, false, false, true, true, false, false, false) == 1000L,
        "Paused in PiP backs off to 1000ms even if controls flag was true");
    check(PlaybackServicePolicy.nextPlayerTickDelayMs(true, false, false, false, false, true, false, false) == 200L,
        "Pending seek keeps 200ms tick");

    check(PlaybackServicePolicy.networkCacheSampleIntervalMs(true, false, false, false, 0L, false) == 1000L,
        "Visible controls keep 1s cache sampling");
    check(PlaybackServicePolicy.networkCacheSampleIntervalMs(true, true, false, false, 0L, false) == 0L,
        "Paused PiP with 0 speed and RAM cache stops waking cache sampler");
    check(PlaybackServicePolicy.networkCacheSampleIntervalMs(false, false, false, true, 0L, false) == 5000L,
        "Hidden playing network stream samples at 5s to keep seekableRanges fresh");
    check(PlaybackServicePolicy.networkCacheSampleIntervalMs(false, false, false, false, 500_000L, false) == 0L,
        "Paused hidden stream skips UI-driven cache sampling even if libmpv retains stale cache-speed");
    check(PlaybackServicePolicy.networkCacheSampleIntervalMs(false, false, false, false, 0L, false) == 0L,
        "Paused idle RAM-cached stream skips cache sampling completely");
    check(PlaybackServicePolicy.networkCacheSampleIntervalMs(false, false, false, false, 0L, true) == 0L,
        "Paused hidden disk-cached stream relies on MpvEngine disk monitor without redundant UI sampling");
  }

  private static void testCacheStateTrackerIdleThreadExpiryAndRespawn() throws Exception {
    CacheStateTracker tracker = new CacheStateTracker(60L);
    try {
      check(tracker.activeWorkerPoolSize() == 0, "Zero sampler threads before first network request");
      final CountDownLatch firstDone = new CountDownLatch(1);
      final java.util.concurrent.atomic.AtomicReference<String> threadName =
          new java.util.concurrent.atomic.AtomicReference<>();
      check(tracker.requestRefreshAsync(1000L, 500L, new Runnable() {
        @Override public void run() {
          threadName.set(Thread.currentThread().getName());
          firstDone.countDown();
        }
      }), "Initial async refresh scheduled");
      check(firstDone.await(2, TimeUnit.SECONDS), "Initial async refresh executed");
      check("mpvtv-cache-sampler".equals(threadName.get()), "Sampler runs on named daemon thread");

      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      while (tracker.activeWorkerPoolSize() > 0 && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
      check(tracker.activeWorkerPoolSize() == 0,
          "Idle cache sampler thread expired cleanly without requiring close()");

      // Start periodic monitor, then stopPeriodic(), and verify removeOnCancelPolicy allows expiry!
      final CountDownLatch tickRan = new CountDownLatch(1);
      tracker.startPeriodic(20L, new CacheStateTracker.PeriodicCallback() {
        @Override public boolean onTick() {
          tickRan.countDown();
          return true;
        }
      });
      check(tickRan.await(2, TimeUnit.SECONDS), "Re-spawned periodic monitor executed");
      tracker.stopPeriodic();
      deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      while (tracker.activeWorkerPoolSize() > 0 && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
      check(tracker.activeWorkerPoolSize() == 0,
          "After stopPeriodic(), cancelled future is purged and sampler thread expires back to 0");
    } finally {
      tracker.close();
    }
  }

  private static final class TrackedFd implements Closeable {
    final int id;
    int closeCount;
    TrackedFd(int id) { this.id = id; }
    @Override public void close() { closeCount++; }
  }

  private static void testBorrowedDescriptorRegistryLifecycleProof() {
    // 1. Barrier formula checks (loadfile.c terminate_playback ordering)
    check(BorrowedDescriptorRegistry.computeSafeReclaimBeforeEntryId("fd://40", 0L, 0L, 0L) == 0L,
        "While old removed entry still drains (path!=null, playingId==0), barrier fails closed (0)");
    check(BorrowedDescriptorRegistry.computeSafeReclaimBeforeEntryId("fd://40", 0L, 1L, 2L) == 0L,
        "While old entry still drains with next queued (path!=null, playingId==0), barrier fails closed (0)");
    check(BorrowedDescriptorRegistry.computeSafeReclaimBeforeEntryId(null, 0L, -1L, 0L) == 0L,
        "Unavailable playlist/count (-1) fails closed (0)");
    check(BorrowedDescriptorRegistry.computeSafeReclaimBeforeEntryId("fd://41", 2L, 1L, 2L) == 2L,
        "Once entry 2 is playing (playingId==2), all retired entries < 2 are provably torn down");
    check(BorrowedDescriptorRegistry.computeSafeReclaimBeforeEntryId(null, 0L, 0L, 0L) == Long.MAX_VALUE,
        "Once path==null and playlistCount==0 (truly idle after stop), all retired entries are safe");
    check(BorrowedDescriptorRegistry.computeSafeReclaimBeforeEntryId(null, 0L, 1L, 3L) == 3L,
        "In idle gap before queued entry 3 starts (path==null, firstQueued==3), entries < 3 are safe");

    // 2. stopPlayback() retires without eager close; release() closes strictly after nativeDestroy()
    BorrowedDescriptorRegistry<TrackedFd> reg = new BorrowedDescriptorRegistry<>();
    TrackedFd pipe1 = new TrackedFd(40);
    TrackedFd sub1 = new TrackedFd(41);
    reg.beginActiveEntry(10L, 1L, pipe1);
    reg.attachToActive(sub1);
    check(reg.activeCount() == 2 && reg.soleActive() == null, "Main + sub descriptors tracked under entry 1");

    reg.retireActive();
    check(reg.activeCount() == 0 && reg.retiredCount() == 2, "stopPlayback retires without eager close");
    check(pipe1.closeCount == 0 && sub1.closeCount == 0,
        "Borrowed fd:// descriptors stay open while cmd_stop PT_STOP drains asynchronously");
    // Simulate still-draining mpv core (path != null, playingId == 0)
    check(reg.reclaimSafe(BorrowedDescriptorRegistry.computeSafeReclaimBeforeEntryId("fd://40", 0L, 0L, 0L)) == 0,
        "Reclaim while draining closes 0 FDs");
    check(pipe1.closeCount == 0 && sub1.closeCount == 0, "Still open while draining");

    // 3. Same-engine replacement (entry 2 starts -> entry 1 reclaimed; entry 2 stays open)
    TrackedFd pipe2 = new TrackedFd(42);
    reg.beginActiveEntry(11L, 2L, pipe2);
    check(reg.soleActive() == pipe2, "soleActive returns single active descriptor for inspectionFile()");
    check(reg.reclaimSafe(BorrowedDescriptorRegistry.computeSafeReclaimBeforeEntryId("fd://42", 2L, 1L, 2L)) == 2,
        "Advancing to playing entry 2 reclaims entry 1 main + sub FDs");
    check(pipe1.closeCount == 1 && sub1.closeCount == 1 && pipe2.closeCount == 0,
        "Entry 1 FDs closed exactly once; entry 2 FD remains open");

    // 4. Epoch-fenced async EOF/error retirement never touches a newer concurrent open()
    reg.retireActiveIfEpoch(10L);
    check(reg.activeCount() == 1 && pipe2.closeCount == 0,
        "Stale epoch EOF/error cannot retire newer entry 2");
    reg.retireActiveIfEpoch(11L);
    check(reg.activeCount() == 0 && reg.retiredCount() == 1 && pipe2.closeCount == 0,
        "Matching epoch EOF/error retires entry 2 cleanly");
    check(reg.reclaimSafe(BorrowedDescriptorRegistry.computeSafeReclaimBeforeEntryId(null, 0L, 0L, 0L)) == 1,
        "Post-EOF idle barrier closes failed/finished entry 2 FD");
    check(pipe2.closeCount == 1 && reg.retiredCount() == 0, "Entry 2 FD closed once");

    // 5. Repeated 50 same-engine content-pipe replacements stay strictly O(1) bounded
    List<TrackedFd> created = new ArrayList<>();
    for (int i = 0; i < 50; i++) {
      long entryId = 100L + i;
      reg.retireActive();
      TrackedFd fd = new TrackedFd(100 + i);
      created.add(fd);
      reg.beginActiveEntry(20L + i, entryId, fd);
      reg.reclaimSafe(BorrowedDescriptorRegistry.computeSafeReclaimBeforeEntryId(
          "fd://" + fd.id, entryId, 1L, entryId));
      check(reg.activeCount() == 1 && reg.retiredCount() == 0,
          "Same-engine replacement stays O(1) bounded at step " + i);
    }
    for (int i = 0; i < 49; i++) {
      check(created.get(i).closeCount == 1, "Replaced pipe " + i + " closed exactly once");
    }
    check(created.get(49).closeCount == 0, "Current active pipe still open");

    // 6. Unreadable entryId (0) falls back fail-closed to Long.MAX_VALUE until closeAllAfterDestroy()
    reg.retireActive();
    TrackedFd unknownOwner = new TrackedFd(999);
    reg.beginActiveEntry(99L, 0L, unknownOwner);
    reg.retireActive();
    check(reg.reclaimSafe(500L) == 1 && created.get(49).closeCount == 1 && unknownOwner.closeCount == 0,
        "Known entry 149 (<500) reclaimed while unreadable entryId fails closed (not reclaimed by entry barrier)");
    check(reg.closeAllAfterDestroy() == 1 && unknownOwner.closeCount == 1,
        "closeAllAfterDestroy() closes remaining fail-closed descriptors strictly after nativeDestroy()");
    check(reg.closeAllAfterDestroy() == 0 && unknownOwner.closeCount == 1,
        "Second closeAllAfterDestroy() is a safe no-op (zero double-close)");
  }

  private static void testPausedSettingsDebounceAndZeroCopyQueueSignature() {
    // 1. Debounced settings checkpoint policy
    long fpA = 111L, fpB = 222L, fpC = 333L;
    check(PlaybackServicePolicy.settingsSaveActionMs(false, 0L, fpA, 1000L, 1000L) < 0L,
        "Unsaved session persists immediately");
    check(PlaybackServicePolicy.settingsSaveActionMs(true, fpA, fpA, 1000L, 900_000L) == 0L,
        "Unchanged paused settings return 0L (zero flash writes)");
    // Simulate 20 rapid slider steps every 50 ms: every step resets lastDirtyChange -> >0L (no write!)
    long t = 5000L;
    for (int step = 0; step < 20; step++) {
      long action = PlaybackServicePolicy.settingsSaveActionMs(true, fpA, fpB + step, t, t + 40L);
      check(action > 0L && action <= PlaybackServicePolicy.SETTINGS_SAVE_DEBOUNCE_MS,
          "Slider step " + step + " coalesced (zero immediate flash write)");
      t += 50L;
    }
    // 1000 ms after last slider step -> returns -1L (single durable checkpoint!)
    check(PlaybackServicePolicy.settingsSaveActionMs(true, fpA, fpC, t, t + 999L) == 1L,
        "1ms before debounce window stays coalesced");
    check(PlaybackServicePolicy.settingsSaveActionMs(true, fpA, fpC, t, t + 1000L) < 0L,
        "At debounce expiry triggers single async checkpoint");
    // Once saved (savedFp == fpC) -> 0L again
    check(PlaybackServicePolicy.settingsSaveActionMs(true, fpC, fpC, t, t + 60_000L) == 0L,
        "After checkpoint, unchanged paused state returns to 0 writes");
  }

  public static void main(String[] args) throws Exception {
    testObservedStateParity();
    testRealVsDisplayedSeekPosition();
    testNativeCacheStateParsingAndFallback();
    testBufferedRangeAccuracy();
    testDiskCacheCapPolicy();
    testAtomicPublicationOrderingAndPlanCoherence();
    testPeriodicMonitorReplacementIsolation();
    testSingleFlightCoalescingStaleRejectionAndTeardown();
    testPlaybackEventStateSplitLocking();
    testPlaybackServicePolicyAndCadences();
    testCacheStateTrackerIdleThreadExpiryAndRespawn();
    testBorrowedDescriptorRegistryLifecycleProof();
    testPausedSettingsDebounceAndZeroCopyQueueSignature();
    System.out.println("PlaybackStateHostTest PASS (" + passed + " checks)");
  }
}
