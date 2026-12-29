// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.os.Build;
import android.os.Process;

/** Pure buffer sizing calculation and 32-bit/low-RAM safety clamping for demuxer caches. */
public final class BufferPolicy {
    public static final int MIN_BUFFER_MB = 8;
    public static final int DEFAULT_BUFFER_MB = 64;
    public static final int MAX_BUFFER_MB = 2048;
    public static final int MAX_BUFFER_MB_64BIT = MAX_BUFFER_MB;
    public static final int MAX_BUFFER_MB_32BIT = MAX_BUFFER_MB;
    public static final int DEFAULT_BACK_BUFFER_PERCENT = 15;
    public static final int MIN_BACK_BUFFER_PERCENT = 5;
    public static final int MAX_BACK_BUFFER_PERCENT = 50;
    public static final int DISK_CACHE_RESERVE_MB = 768;
    public static final int MIN_USABLE_DISK_FOR_CACHE_MB = 1024;
    public static final int LOW_RAM_MAX_MB = 64;
    public static final int RAM_MAX_MB_32BIT = 128;
    public static final int RAM_MAX_MB_64BIT = 256;
    public static final int RAM_MAX_MB_HIGH_MEM = 512;
    public static final long HIGH_RAM_DEVICE_MB = 3072L;
    public static final int NORMAL_RAM_MAX_MB = RAM_MAX_MB_64BIT;

    public static final class Plan {
        public final int forwardMb;
        public final int backMb;
        public final int readaheadSecs;
        public final boolean cacheOnDisk;
        public final int diskLimitMb;
        public final int backPercent;

        public Plan(int forwardMb, int backMb, int readaheadSecs, boolean cacheOnDisk) {
            this(forwardMb, backMb, readaheadSecs, cacheOnDisk, cacheOnDisk ? forwardMb : 0,
                    DEFAULT_BACK_BUFFER_PERCENT);
        }

        public Plan(int forwardMb, int backMb, int readaheadSecs, boolean cacheOnDisk, int diskLimitMb) {
            this(forwardMb, backMb, readaheadSecs, cacheOnDisk, diskLimitMb, DEFAULT_BACK_BUFFER_PERCENT);
        }

        public Plan(int forwardMb, int backMb, int readaheadSecs, boolean cacheOnDisk,
                int diskLimitMb, int backPercent) {
            this.forwardMb = forwardMb;
            this.backMb = backMb;
            this.readaheadSecs = readaheadSecs;
            this.cacheOnDisk = cacheOnDisk;
            this.diskLimitMb = cacheOnDisk ? Math.max(0, diskLimitMb) : 0;
            this.backPercent = clampBackPercent(backPercent);
        }

        public int totalRamMb() {
            return forwardMb + backMb;
        }
    }

    private BufferPolicy() { }

    public static int clampBackPercent(int percent) {
        return Math.max(MIN_BACK_BUFFER_PERCENT, Math.min(MAX_BACK_BUFFER_PERCENT, percent));
    }

    public static boolean supports512MbRam(boolean lowRam, long totalRamMb) {
        return !lowRam && totalRamMb >= HIGH_RAM_DEVICE_MB;
    }

    /**
     * Size a network demuxer buffer up to 2 GB. Buffers up to the device RAM threshold
     * (up to 512 MB on >=3 GB RAM devices, 256 MB on 64-bit, 128 MB on smaller 32-bit)
     * stay in RAM as a sliding ring buffer split into (100 - backPercent)% forward and
     * backPercent% backward (minimum 4 MiB each, sum strictly <= ramCap). Larger targets
     * spill to an unlinked disk cache capped by diskLimitMb while keeping the in-RAM
     * packet-header budget lean and proportionally split.
     */
    public static Plan forNetwork(int requestedMb, boolean is64Bit, boolean lowRam,
            long availRamMb, long usableDiskMb) {
        return compute(requestedMb, DEFAULT_BACK_BUFFER_PERCENT, is64Bit, lowRam, 0L, availRamMb, usableDiskMb);
    }

    public static Plan forNetwork(int requestedMb, boolean is64Bit, boolean lowRam,
            long totalRamMb, long availRamMb, long usableDiskMb) {
        return compute(requestedMb, DEFAULT_BACK_BUFFER_PERCENT, is64Bit, lowRam, totalRamMb, availRamMb, usableDiskMb);
    }

    public static Plan forNetwork(int requestedMb, int backPercent, boolean is64Bit, boolean lowRam,
            long totalRamMb, long availRamMb, long usableDiskMb) {
        return compute(requestedMb, backPercent, is64Bit, lowRam, totalRamMb, availRamMb, usableDiskMb);
    }

    public static Plan compute(int requestedMb, boolean is64Bit, boolean lowRam,
            long availRamMb, long usableDiskMb) {
        return compute(requestedMb, DEFAULT_BACK_BUFFER_PERCENT, is64Bit, lowRam, 0L, availRamMb, usableDiskMb);
    }

    public static Plan compute(int requestedMb, boolean is64Bit, boolean lowRam,
            long totalRamMb, long availRamMb, long usableDiskMb) {
        return compute(requestedMb, DEFAULT_BACK_BUFFER_PERCENT, is64Bit, lowRam, totalRamMb, availRamMb, usableDiskMb);
    }

    public static Plan compute(int requestedMb, int backPercent, boolean is64Bit, boolean lowRam,
            long totalRamMb, long availRamMb, long usableDiskMb) {
        int target = Math.max(MIN_BUFFER_MB, Math.min(MAX_BUFFER_MB, requestedMb));
        int pct = clampBackPercent(backPercent);
        boolean highRam = supports512MbRam(lowRam, totalRamMb);
        int baseAbiRamMax = is64Bit ? RAM_MAX_MB_64BIT : RAM_MAX_MB_32BIT;
        int ramThreshold = highRam ? RAM_MAX_MB_HIGH_MEM : baseAbiRamMax;
        int ramCap = lowRam
                ? LOW_RAM_MAX_MB
                : (int) Math.max(32L, Math.min(ramThreshold,
                        availRamMb > 0 ? availRamMb / (highRam ? 2L : 4L) : 128L));
        boolean wantDisk = target > ramThreshold;
        int totalRamBudget;
        boolean cacheOnDisk;
        int diskLimitMb = 0;
        if (wantDisk && usableDiskMb > MIN_USABLE_DISK_FOR_CACHE_MB) {
            int diskCap = (int) Math.min(MAX_BUFFER_MB,
                    Math.max(0L, usableDiskMb - DISK_CACHE_RESERVE_MB));
            if (diskCap > ramCap) {
                cacheOnDisk = true;
                diskLimitMb = Math.min(target, diskCap);
                // Keep in-RAM packet header / disk-full fallback lean when caching to disk.
                totalRamBudget = Math.min(ramCap, baseAbiRamMax);
            } else {
                totalRamBudget = Math.min(target, ramCap);
                cacheOnDisk = false;
            }
        } else {
            totalRamBudget = Math.min(target, ramCap);
            cacheOnDisk = false;
        }
        int backMb = Math.max(4, Math.min(totalRamBudget - 4, Math.round(totalRamBudget * pct / 100f)));
        int forwardMb = Math.max(4, totalRamBudget - backMb);
        int readaheadSecs;
        if (cacheOnDisk) {
            readaheadSecs = diskLimitMb >= 2048 ? 7200
                    : diskLimitMb >= 512 ? 3600 : 1800;
        } else {
            readaheadSecs = totalRamBudget >= 512 ? 1200 : totalRamBudget >= 128 ? 600 : 300;
        }
        return new Plan(forwardMb, backMb, readaheadSecs, cacheOnDisk, diskLimitMb, pct);
    }

    /**
     * Compute the effective byte cap for a live disk-cache adjustment, accounting for bytes
     * already allocated in the active unlinked disk cache file and preserving the storage reserve.
     * Returns 0 when disk caching cannot safely exceed the RAM budget.
     */
    public static long computeLiveDiskLimitBytes(int requestedMb, long existingFileBytes,
            long usableDiskBytes, int ramCapMb) {
        long requestedBytes = Math.max(MIN_BUFFER_MB, Math.min(MAX_BUFFER_MB, requestedMb)) * 1024L * 1024L;
        long reserveBytes = DISK_CACHE_RESERVE_MB * 1024L * 1024L;
        long minUsableBytes = MIN_USABLE_DISK_FOR_CACHE_MB * 1024L * 1024L;
        long safeExisting = Math.max(0L, existingFileBytes);
        long safeUsable = Math.max(0L, usableDiskBytes);
        if (safeExisting == 0L && safeUsable <= minUsableBytes) return 0L;
        long headroom = Math.max(0L, safeUsable - reserveBytes);
        long maxDiskBytes = Math.min(MAX_BUFFER_MB * 1024L * 1024L, safeExisting + headroom);
        long effective = Math.min(requestedBytes, maxDiskBytes);
        long ramBytes = Math.max(0L, ramCapMb) * 1024L * 1024L;
        return effective > ramBytes ? effective : 0L;
    }

    public static boolean is64BitProcess() {
        if (Build.VERSION.SDK_INT >= 23) return Api23.is64Bit();
        String abi = Build.CPU_ABI;
        return abi != null && abi.contains("64");
    }

    private static final class Api23 {
        static boolean is64Bit() { return Process.is64Bit(); }
    }
}
