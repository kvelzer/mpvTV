// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.util.Arrays;
import java.util.List;

/**
 * Pure-Java opt-in subtitle synchronization utilities:
 * 1. Exact 1-click snap-to-heard-line offset calculation.
 * 2. Standard film/broadcast FPS drift speed presets (23.976 / 24 / 25 fps).
 * 3. Fast subtitle-to-subtitle alignment (constant offset + FPS ratio) against
 *    a reference subtitle track (embedded or external) with monotonic 1-to-1
 *    cue matching, minimum coverage, and competing-peak ambiguity rejection.
 */
public final class SubtitleAutoSync {
  public static final double FPS_23_976 = 24000.0 / 1001.0;
  public static final double FPS_24 = 24.0;
  public static final double FPS_25 = 25.0;

  public static final class SpeedPreset {
    public final String label;
    public final double speed;
    SpeedPreset(String label, double speed) {
      this.label = label;
      this.speed = speed;
    }
  }

  public static final SpeedPreset[] SPEED_PRESETS = {
      new SpeedPreset("100.0% (Original / Reset)", 1.0),
      new SpeedPreset("23.976 → 25 fps (104.27%)", FPS_25 / FPS_23_976),
      new SpeedPreset("25 → 23.976 fps (95.90%)", FPS_23_976 / FPS_25),
      new SpeedPreset("23.976 → 24 fps (100.10%)", FPS_24 / FPS_23_976),
      new SpeedPreset("24 → 23.976 fps (99.90%)", FPS_23_976 / FPS_24),
      new SpeedPreset("24 → 25 fps (104.17%)", FPS_25 / FPS_24),
      new SpeedPreset("25 → 24 fps (96.00%)", FPS_24 / FPS_25),
  };

  public static final class Alignment {
    public final long offsetMs;
    public final double speed;
    public final String speedLabel;
    public final int matchedCues;
    public final int referenceCues;
    public final double confidence;

    public Alignment(long offsetMs, double speed, String speedLabel,
                     int matchedCues, int referenceCues, double confidence) {
      this.offsetMs = offsetMs;
      this.speed = speed;
      this.speedLabel = speedLabel;
      this.matchedCues = matchedCues;
      this.referenceCues = referenceCues;
      this.confidence = confidence;
    }
  }

  private static final long MAX_OFFSET_MS = 120_000L;
  private static final int COARSE_BIN_MS = 100;
  private static final long MATCH_TOLERANCE_MS = 350L;
  private static final long COMPETING_PEAK_SEP_MS = 1_000L;
  private static final double MIN_PEAK_UNIQUENESS_RATIO = 1.20;

  private SubtitleAutoSync() {}

  /**
   * Compute subtitleSyncMs so that a cue starting at cueStartMs displays at playerHeardMs
   * under the active subtitleSpeed (matching SubtitleParser.subtitleTime / playerTime).
   */
  public static long offsetForHeardCue(long playerHeardMs, long cueStartMs, double speed) {
    double safeSpeed = Double.isNaN(speed) || Double.isInfinite(speed) ? 1.0 : Math.max(0.001, speed);
    return Math.round(playerHeardMs - (cueStartMs / safeSpeed));
  }

  /** Extract sorted cue start timestamps in milliseconds from parsed text cues. */
  public static long[] cueStarts(List<SubtitleCue> cues) {
    if (cues == null || cues.isEmpty()) return new long[0];
    long[] starts = new long[cues.size()];
    for (int i = 0; i < cues.size(); i++) starts[i] = cues.get(i).startMs;
    Arrays.sort(starts);
    return deduplicate(starts);
  }

  /**
   * Align target cue start timestamps onto reference cue start timestamps.
   * Returns null if inputs are too sparse, cancelled, low-confidence, or ambiguous.
   */
  public static Alignment align(long[] targetStartsMs, long[] referenceStartsMs) {
    return align(targetStartsMs, referenceStartsMs, null);
  }

  /** Cancellable variant of {@link #align(long[], long[])}. */
  public static Alignment align(long[] targetStartsMs, long[] referenceStartsMs,
                                Cancellation cancellation) {
    if (targetStartsMs == null || referenceStartsMs == null) return null;
    if (cancellation != null && cancellation.isCancelled()) return null;
    long[] target = deduplicate(sortedCopy(targetStartsMs));
    long[] ref = deduplicate(sortedCopy(referenceStartsMs));
    if (target.length < 3 || ref.length < 3) return null;

    long refSpanMs = ref[ref.length - 1] - ref[0];
    boolean trySpeedRatios = ref.length >= 8 && refSpanMs >= 180_000L;

    Candidate base = alignFixedSpeed(target, ref, 1.0, "100.0%", cancellation);
    if (cancellation != null && cancellation.isCancelled()) return null;
    Candidate best = base;

    if (trySpeedRatios) {
      double[] ratios = {
          FPS_25 / FPS_23_976, FPS_23_976 / FPS_25,
          FPS_24 / FPS_23_976, FPS_23_976 / FPS_24,
          FPS_25 / FPS_24, FPS_24 / FPS_25
      };
      String[] labels = {
          "104.27% (23.976 → 25 fps)", "95.90% (25 → 23.976 fps)",
          "100.10% (23.976 → 24 fps)", "99.90% (24 → 23.976 fps)",
          "104.17% (24 → 25 fps)", "96.00% (25 → 24 fps)"
      };
      // Rank all non-1.0 speed candidates independently first so order never biases selection.
      Candidate bestScaled = null;
      for (int i = 0; i < ratios.length; i++) {
        if (cancellation != null && cancellation.isCancelled()) return null;
        Candidate cand = alignFixedSpeed(target, ref, ratios[i], labels[i], cancellation);
        if (cand != null && isStrictlyBetter(cand, bestScaled)) {
          bestScaled = cand;
        }
      }
      // Require a clear improvement (+15% score & +2 matched cues) before changing speed from 1.0.
      if (bestScaled != null && (base == null
          || (bestScaled.score > base.score * 1.15 && bestScaled.matched >= base.matched + 2))) {
        best = bestScaled;
      }
    }

    if (best == null) return null;
    int minMatched = ref.length <= 20
        ? Math.max(3, (int) Math.ceil(ref.length * 0.35))
        : Math.max(6, (int) Math.ceil(ref.length * 0.25));
    if (best.matched < minMatched) return null;
    if (best.secondPeakScore > 0.0 && best.score < best.secondPeakScore * MIN_PEAK_UNIQUENESS_RATIO) {
      return null;
    }
    double confidence = Math.min(1.0, (double) best.matched / (double) ref.length);
    return new Alignment(best.offsetMs, best.speed, best.speedLabel,
        best.matched, ref.length, confidence);
  }

  private static boolean isStrictlyBetter(Candidate cand, Candidate incumbent) {
    if (incumbent == null) return true;
    if (cand.score != incumbent.score) return cand.score > incumbent.score;
    if (cand.matched != incumbent.matched) return cand.matched > incumbent.matched;
    return Math.abs(cand.offsetMs) < Math.abs(incumbent.offsetMs);
  }

  private static final class Candidate {
    final long offsetMs;
    final double speed;
    final String speedLabel;
    final int matched;
    final double score;
    final double secondPeakScore;
    Candidate(long offsetMs, double speed, String speedLabel, int matched, double score,
              double secondPeakScore) {
      this.offsetMs = offsetMs;
      this.speed = speed;
      this.speedLabel = speedLabel;
      this.matched = matched;
      this.score = score;
      this.secondPeakScore = secondPeakScore;
    }
  }

  private static Candidate alignFixedSpeed(long[] target, long[] ref, double speed,
                                           String speedLabel, Cancellation cancellation) {
    if (cancellation != null && cancellation.isCancelled()) return null;
    long[] scaled = new long[target.length];
    for (int i = 0; i < target.length; i++) scaled[i] = Math.round(target[i] / speed);

    int numBins = (int) ((2 * MAX_OFFSET_MS) / COARSE_BIN_MS) + 1;
    int[] hist = new int[numBins];
    for (long r : ref) {
      long lo = r - MAX_OFFSET_MS;
      long hi = r + MAX_OFFSET_MS;
      int idx = lowerBound(scaled, lo);
      while (idx < scaled.length && scaled[idx] <= hi) {
        long diff = r - scaled[idx];
        int bin = (int) ((diff + MAX_OFFSET_MS + (COARSE_BIN_MS / 2)) / COARSE_BIN_MS);
        if (bin >= 0 && bin < numBins) {
          hist[bin] += 2;
          if (bin > 0) hist[bin - 1] += 1;
          if (bin + 1 < numBins) hist[bin + 1] += 1;
        }
        idx++;
      }
    }

    // Collect top 6 well-separated coarse peaks (at least 1000 ms apart).
    int[] peakBins = new int[6];
    int peakCount = 0;
    for (int k = 0; k < 6; k++) {
      int bestBin = -1, bestVal = 0;
      for (int b = 0; b < numBins; b++) {
        if (hist[b] <= bestVal) continue;
        boolean near = false;
        for (int p = 0; p < peakCount; p++) {
          if (Math.abs(b - peakBins[p]) < 10) { near = true; break; }
        }
        if (!near) { bestVal = hist[b]; bestBin = b; }
      }
      if (bestBin < 0 || bestVal == 0) break;
      peakBins[peakCount++] = bestBin;
    }
    if (peakCount == 0) return null;

    Candidate[] peakBest = new Candidate[peakCount];
    Candidate best = null;
    for (int p = 0; p < peakCount; p++) {
      if (cancellation != null && cancellation.isCancelled()) return null;
      long center = (long) peakBins[p] * COARSE_BIN_MS - MAX_OFFSET_MS;
      Candidate localBest = null;
      for (long off = center - 350; off <= center + 350; off += 25) {
        if (off < -MAX_OFFSET_MS || off > MAX_OFFSET_MS) continue;
        Candidate c = evaluateOneToOne(scaled, ref, off, speed, speedLabel, 0.0);
        if (isStrictlyBetter(c, localBest)) localBest = c;
      }
      peakBest[p] = localBest;
      if (localBest != null && isStrictlyBetter(localBest, best)) best = localBest;
    }
    if (best == null || best.matched == 0) return null;

    // Median residual snap over 1-to-1 matched pairs for sub-25ms precision.
    long[] residuals = new long[ref.length];
    int count = collectMatchedResiduals(scaled, ref, best.offsetMs, residuals);
    if (count >= 3) {
      Arrays.sort(residuals, 0, count);
      long medianErr = residuals[count / 2];
      long refinedOff = best.offsetMs + medianErr;
      if (refinedOff >= -MAX_OFFSET_MS && refinedOff <= MAX_OFFSET_MS) {
        Candidate refined = evaluateOneToOne(scaled, ref, refinedOff, speed, speedLabel, 0.0);
        if (refined.score >= best.score) best = refined;
      }
    }

    // Track strongest competing well-separated peak to detect ambiguous/periodic timelines.
    double secondPeak = 0.0;
    for (int p = 0; p < peakCount; p++) {
      Candidate alt = peakBest[p];
      if (alt == null) continue;
      if (Math.abs(alt.offsetMs - best.offsetMs) >= COMPETING_PEAK_SEP_MS
          && alt.score > secondPeak) {
        secondPeak = alt.score;
      }
    }
    return new Candidate(best.offsetMs, best.speed, best.speedLabel,
        best.matched, best.score, secondPeak);
  }

  /**
   * Monotonic 1-to-1 two-pointer alignment scorer over sorted scaled target and reference cues.
   * Each target cue and reference cue can participate in at most one matched pair.
   */
  private static Candidate evaluateOneToOne(long[] scaled, long[] ref, long offsetMs,
                                            double speed, String speedLabel, double secondPeak) {
    int matched = 0;
    double score = 0.0;
    int j = 0;
    for (int i = 0; i < ref.length; i++) {
      long targetPos = ref[i] - offsetMs;
      while (j < scaled.length && scaled[j] < targetPos - MATCH_TOLERANCE_MS) j++;
      if (j >= scaled.length) break;
      long err = Math.abs(targetPos - scaled[j]);
      if (err > MATCH_TOLERANCE_MS) continue;
      // If the next target cue is closer to this ref cue and does not belong better to ref[i+1], advance.
      if (j + 1 < scaled.length) {
        long nextErr = Math.abs(targetPos - scaled[j + 1]);
        if (nextErr < err) {
          boolean betterForNextRef = i + 1 < ref.length
              && Math.abs((ref[i + 1] - offsetMs) - scaled[j + 1]) < nextErr;
          if (!betterForNextRef) {
            j++;
            err = nextErr;
          }
        }
      }
      matched++;
      score += 1.0 - (err / (double) (MATCH_TOLERANCE_MS + 50L));
      j++;
    }
    return new Candidate(offsetMs, speed, speedLabel, matched, score, secondPeak);
  }

  private static int collectMatchedResiduals(long[] scaled, long[] ref, long offsetMs,
                                             long[] residualsOut) {
    int count = 0;
    int j = 0;
    for (int i = 0; i < ref.length; i++) {
      long targetPos = ref[i] - offsetMs;
      while (j < scaled.length && scaled[j] < targetPos - MATCH_TOLERANCE_MS) j++;
      if (j >= scaled.length) break;
      long signed = targetPos - scaled[j];
      if (Math.abs(signed) > MATCH_TOLERANCE_MS) continue;
      if (j + 1 < scaled.length) {
        long nextSigned = targetPos - scaled[j + 1];
        if (Math.abs(nextSigned) < Math.abs(signed)) {
          boolean betterForNextRef = i + 1 < ref.length
              && Math.abs((ref[i + 1] - offsetMs) - scaled[j + 1]) < Math.abs(nextSigned);
          if (!betterForNextRef) {
            j++;
            signed = nextSigned;
          }
        }
      }
      residualsOut[count++] = signed;
      j++;
    }
    return count;
  }

  private static int lowerBound(long[] arr, long key) {
    int lo = 0, hi = arr.length;
    while (lo < hi) {
      int mid = (lo + hi) >>> 1;
      if (arr[mid] < key) lo = mid + 1;
      else hi = mid;
    }
    return lo;
  }

  private static long[] sortedCopy(long[] in) {
    long[] copy = Arrays.copyOf(in, in.length);
    Arrays.sort(copy);
    return copy;
  }

  private static long[] deduplicate(long[] sorted) {
    if (sorted.length <= 1) return sorted;
    long[] out = new long[sorted.length];
    int n = 0;
    for (long v : sorted) {
      if (v < 0) continue;
      if (n == 0 || v - out[n - 1] >= 150L) out[n++] = v;
    }
    return n == out.length ? out : Arrays.copyOf(out, n);
  }
}
