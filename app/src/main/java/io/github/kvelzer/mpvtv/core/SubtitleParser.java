// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Independent text parser; styled ASS and bitmap formats remain native-engine tracks. */
public final class SubtitleParser {
    private static final Pattern ARROW = Pattern.compile("^\\s*(\\d{1,3}:\\d{2}:\\d{2}[.,]\\d{1,3}|\\d{1,3}:\\d{2}[.,]\\d{1,3})\\s*-->\\s*(\\d{1,3}:\\d{2}:\\d{2}[.,]\\d{1,3}|\\d{1,3}:\\d{2}[.,]\\d{1,3})(.*)$");
    private static final Pattern MICRO = Pattern.compile("^\\{(\\d+)\\}\\{(\\d+)\\}(.*)$");
    private static final Pattern MICRO_OPEN = Pattern.compile("^\\{(\\d+)\\}\\{\\}(.*)$");
    private static final Pattern VTT_TIMESTAMP = Pattern.compile("<(?:\\d{2,}:)?\\d{2}:\\d{2}\\.\\d{3}>");
    private static final Pattern POWERDIVX = Pattern.compile(
            "^\\{(\\d{1,7}:\\d{1,2}:\\d{1,2})\\}\\{(\\d{1,7}:\\d{1,2}:\\d{1,2})\\}(.*)$");
    private static final Pattern MPL = Pattern.compile("^\\[(\\d+)\\]\\[(\\d+)\\](.*)$");
    private static final Pattern MPL_OPEN = Pattern.compile("^\\[(\\d+)\\]\\[\\](.*)$");
    private static final Pattern SUBVIEWER = Pattern.compile("^\\s*(\\d{1,3}:\\d{2}:\\d{2}[.]\\d{1,3}),\\s*(\\d{1,3}:\\d{2}:\\d{2}[.]\\d{1,3})\\s*$");
    private static final Pattern TM = Pattern.compile("^(\\d{1,3}:\\d{2}:\\d{2})[:=](.*)$");
    private static final Comparator<SubtitleCue> CUE_ORDER = new Comparator<SubtitleCue>() {
        @Override public int compare(SubtitleCue a, SubtitleCue b) { return Long.compare(a.startMs, b.startMs); }
    };
    private SubtitleParser() { }

    public static List<SubtitleCue> parse(String text, String format, double videoFps) throws IOException {
        return parse(text, format, videoFps, false);
    }

    /** Match clock carry observed in the native text subtitle playback path. */
    public static List<SubtitleCue> parseForPlayback(String text, String format, double videoFps)
            throws IOException {
        return parse(text, format, videoFps, true);
    }

    private static List<SubtitleCue> parse(String text, String format, double videoFps, boolean carrySeconds)
            throws IOException {
        String normalized = text.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n');
        String kind = format == null ? "" : format.toLowerCase(Locale.US);
        String[] lines = normalized.split("\n", -1);
        ArrayList<SubtitleCue> cues = new ArrayList<>();
        if (kind.equals("psb")) {
            for (String line : lines) {
                Matcher match = POWERDIVX.matcher(line);
                if (!match.matches()) continue;
                addTimed(cues, match, match.group(3).replace('|', '\n'), "", false);
            }
        } else if (kind.equals("srt") || kind.equals("vtt") || hasTimingLine(lines, ARROW)) {
            for (int i = 0; i < lines.length; i++) {
                if (lines[i].startsWith("NOTE") || lines[i].equals("STYLE") || lines[i].equals("REGION")) {
                    while (i + 1 < lines.length && !lines[i + 1].trim().isEmpty()) i++;
                    continue;
                }
                Matcher match = ARROW.matcher(lines[i]);
                if (!match.matches()) continue;
                StringBuilder cue = new StringBuilder();
                while (i + 1 < lines.length && !lines[i + 1].trim().isEmpty()) {
                    if (cue.length() > 0) cue.append('\n');
                    cue.append(lines[++i]);
                }
                String cueText = cue.toString();
                addTimed(cues, match, kind.equals("vtt") ? cleanWebVtt(cueText) : cueText,
                        match.group(3).trim(), carrySeconds);
            }
        } else if (kind.equals("mpl") || kind.equals("mpl2") || hasTimingLine(lines, MPL)) {
            for (String line : lines) {
                Matcher match = MPL.matcher(line);
                if (match.matches()) {
                    long start = frameNumber(match.group(1)), end = frameNumber(match.group(2));
                    if (start >= 0 && end >= 0)
                        add(cues, start * 100, end * 100, match.group(3).replace('|', '\n'), "");
                }
            }
        } else if (kind.equals("microdvd") || normalized.trim().startsWith("{")) {
            double fps = microDvdFrameRate(lines, videoFps);
            for (String line : lines) {
                Matcher match = MICRO.matcher(line);
                if (!match.matches()) continue;
                long start = frameNumber(match.group(1)), end = frameNumber(match.group(2));
                if (start < 0 || end < 0) continue;
                if (start == end && (start == 0 || start == 1)) {
                    try {
                        double declared = Double.parseDouble(match.group(3).trim());
                        if (declared > 0 && finite(declared)) continue;
                    } catch (NumberFormatException ignored) { }
                }
                add(cues, Math.round(start * 1000.0 / fps), Math.round(end * 1000.0 / fps),
                        match.group(3).replace('|', '\n'), "");
            }
        } else if (kind.equals("subviewer") || hasTimingLine(lines, SUBVIEWER)) {
            for (int i = 0; i < lines.length; i++) {
                Matcher match = SUBVIEWER.matcher(lines[i]);
                if (!match.matches()) continue;
                StringBuilder cue = new StringBuilder();
                while (i + 1 < lines.length && !lines[i + 1].trim().isEmpty()) {
                    if (cue.length() > 0) cue.append('\n');
                    cue.append(lines[++i].replace("[br]", "\n"));
                }
                addTimed(cues, match, cue.toString(), "", carrySeconds);
            }
        } else if (kind.equals("tmplayer") || kind.equals("txt")) {
            ArrayList<SubtitleCue> entries = new ArrayList<>();
            for (String line : lines) {
                Matcher match = TM.matcher(line);
                if (match.matches()) {
                    try {
                        long start = timestamp(match.group(1), carrySeconds);
                        entries.add(new SubtitleCue(start, start + 3000, match.group(2).replace('|', '\n'), ""));
                    } catch (IOException invalidTime) {
                        // Only valid starts participate in timing the preceding cue.
                    }
                }
            }
            // The decoder orders records by time before setting each duration.
            if (carrySeconds) Collections.sort(entries, CUE_ORDER);
            for (int i = 0; i < entries.size(); i++) {
                SubtitleCue entry = entries.get(i);
                long end = i + 1 < entries.size() ? entries.get(i + 1).startMs : entry.endMs;
                add(cues, entry.startMs, end, entry.text, "");
            }
        } else throw new IOException("Subtitle format requires the playback engine: " + kind);
        if (cues.isEmpty() && !normalized.trim().isEmpty()) throw new IOException("No recognizable subtitle cues");
        Collections.sort(cues, CUE_ORDER);
        return Collections.unmodifiableList(cues);
    }

    private static double microDvdFrameRate(String[] lines, double videoFps) {
        Matcher match = MICRO.matcher("");
        for (String line : lines) {
            if (!match.reset(line).matches()) continue;
            String start = match.group(1);
            if (!start.equals(match.group(2)) || !(start.equals("0") || start.equals("1"))) continue;
            try {
                double declared = Double.parseDouble(match.group(3).trim());
                if (declared > 0 && finite(declared)) return declared;
            } catch (NumberFormatException ignored) { }
        }
        return videoFps > 0 && finite(videoFps) ? videoFps : 25.0;
    }

    private static String cleanWebVtt(String text) {
        return VTT_TIMESTAMP.matcher(text).replaceAll("");
    }

    private static void add(List<SubtitleCue> cues, long start, long end, String text, String settings) {
        if (start >= 0 && end > start && !text.trim().isEmpty()) cues.add(new SubtitleCue(start, end, text, settings));
    }
    private static void addTimed(List<SubtitleCue> cues, Matcher timing, String text, String settings,
                                 boolean carrySeconds) {
        try {
            add(cues, timestamp(timing.group(1), carrySeconds), timestamp(timing.group(2), carrySeconds),
                    text, settings);
        } catch (IOException invalidTime) {
            // The next cue remains independently playable.
        }
    }
    private static boolean hasTimingLine(String[] lines, Pattern timing) {
        Matcher matcher = timing.matcher("");
        for (String line : lines) if (matcher.reset(line).matches()) return true;
        return false;
    }

    /** True when the parsed cues contain the entire plain-text presentation. */
    public static boolean canComposePlainText(String source, String format, List<SubtitleCue> cues) {
        boolean mpl = "mpl".equals(format) || "mpl2".equals(format);
        if (cues.isEmpty() || (!mpl && !"srt".equals(format))) return false;
        String[] lines = source.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        if (mpl) {
            Matcher record = MPL.matcher("");
            for (String line : lines)
                if (!line.trim().isEmpty() && !record.reset(line).matches()) return false;
        } else {
            Matcher timing = ARROW.matcher("");
            Matcher number = Pattern.compile("^\\s*\\d+\\s*$").matcher("");
            for (int i = 0; i < lines.length; i++) {
                if (lines[i].trim().isEmpty()) continue;
                if (number.reset(lines[i]).matches()) i++;
                if (i == lines.length || !timing.reset(lines[i]).matches()) return false;
                while (i + 1 < lines.length && !lines[i + 1].trim().isEmpty())
                    if (timing.reset(lines[++i]).matches()) return false;
            }
        }
        for (SubtitleCue cue : cues) {
            String text = cue.text;
            if (!cue.settings.isEmpty() || text.indexOf('<') >= 0 || text.indexOf('&') >= 0
                    || text.indexOf('{') >= 0 || text.indexOf('\\') >= 0) return false;
            if (mpl)
                for (String line : text.split("\n", -1))
                    if (line.trim().startsWith("/")) return false;
        }
        return true;
    }

    /** Prepare MPL2 text for native playback while keeping its style markers. */
    public static String prepareMpl2ForNative(String text) {
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        if (hasTimingLine(lines, ARROW) || !hasTimingLine(lines, MPL)) return text;
        StringBuilder filtered = new StringBuilder(text.length());
        Matcher cue = MPL.matcher("");
        Matcher open = MPL_OPEN.matcher("");
        int records = 0;
        for (String line : lines) {
            if (cue.reset(line).matches()) {
                long start = frameNumber(cue.group(1)), end = frameNumber(cue.group(2));
                if (start < 0 || end < start) continue;
                records++;
            } else if (open.reset(line).matches()) {
                if (frameNumber(open.group(1)) < 0) continue;
                records++;
            }
            filtered.append(line).append('\n');
        }
        if (records == 0) return "";
        while (filtered.length() > 0 && filtered.charAt(filtered.length() - 1) == '\n')
            filtered.setLength(filtered.length() - 1);
        // FFmpeg probes two MPL2 records and needs bytes after the second line.
        // The empty interval supports probing a one-cue file and produces no packet.
        if (records == 1) filtered.append("\n[0][0]");
        return filtered.append("\n\n").toString();
    }

    /** Reject frame numbers that can wrap in the native MicroDVD demuxer. */
    public static String prepareMicroDvdForNative(String text, String format) {
        if (!"microdvd".equals(format) && !text.trim().startsWith("{")) return text;
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        if (hasTimingLine(lines, ARROW) || hasTimingLine(lines, MPL)) return text;
        Matcher cue = MICRO.matcher("");
        Matcher open = MICRO_OPEN.matcher("");
        boolean removed = false;
        StringBuilder filtered = new StringBuilder(text.length());
        for (String line : lines) {
            boolean invalid = false;
            if (cue.reset(line).matches()) {
                long start = frameNumber(cue.group(1)), end = frameNumber(cue.group(2));
                invalid = start < 0 || end < start;
            } else if (open.reset(line).matches()) {
                invalid = frameNumber(open.group(1)) < 0;
            }
            if (invalid) {
                removed = true;
                continue;
            }
            filtered.append(line).append('\n');
        }
        if (!removed) return text;
        return filtered.length() == 0 ? "" : filtered.substring(0, filtered.length() - 1);
    }

    private static long frameNumber(String input) {
        try {
            long value = Long.parseLong(input);
            return value >= 0 && value <= 1000000000L ? value : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }
    public static long timestamp(String input) throws IOException {
        return timestamp(input, false);
    }
    private static long timestamp(String input, boolean carrySeconds) throws IOException {
        String[] parts = input.replace(',', '.').split(":");
        if (parts.length != 2 && parts.length != 3) throw new IOException("Invalid subtitle timestamp");
        try {
            long hours = parts.length == 3 ? Long.parseLong(parts[0]) : 0;
            long minutes = Long.parseLong(parts[parts.length - 2]);
            double seconds = Double.parseDouble(parts[parts.length - 1]);
            if (hours < 0 || hours > 1000000 || minutes < 0 || (parts.length == 3 && minutes >= 60)
                    || !finite(seconds) || seconds < 0 || seconds >= (carrySeconds ? 100 : 60))
                throw new NumberFormatException();
            return hours * 3600000 + minutes * 60000 + Math.round(seconds * 1000);
        } catch (NumberFormatException e) { throw new IOException("Invalid subtitle timestamp", e); }
    }
    public static long subtitleTime(long playerMs, long syncMs, double speed) {
        return (long) Math.floor((playerMs - (double) syncMs) * Math.max(0.001, finiteSpeed(speed)));
    }
    public static long playerTime(long cueMs, long syncMs, double speed) {
        long at = (long) Math.ceil(cueMs / Math.max(0.001, finiteSpeed(speed)) + syncMs);
        // Keep seek targets consistent with the forward clock at floating-point boundaries.
        if (at < Long.MAX_VALUE && subtitleTime(at, syncMs, speed) < cueMs) return at + 1;
        if (at > Long.MIN_VALUE && subtitleTime(at - 1, syncMs, speed) >= cueMs) return at - 1;
        return at;
    }
    private static boolean finite(double value) { return !Double.isNaN(value) && !Double.isInfinite(value); }
    private static double finiteSpeed(double speed) { return finite(speed) ? speed : 1.0; }
    public static List<SubtitleCue> active(List<SubtitleCue> cues, long playerMs, long syncMs, double speed) {
        long at = subtitleTime(playerMs, syncMs, speed);
        ArrayList<SubtitleCue> active = new ArrayList<>();
        for (SubtitleCue cue : cues) {
            if (cue.startMs > at) break;
            if (cue.contains(at)) active.add(cue);
        }
        return active;
    }

    /** Detect whether an active cue started while another cue still occupied caption space. */
    public static boolean hasActiveCueWithEarlierOverlap(List<SubtitleCue> cues, long subtitleMs) {
        long earlierEnd = Long.MIN_VALUE;
        for (SubtitleCue cue : cues) {
            if (cue.startMs > subtitleMs) break;
            if (cue.startMs < earlierEnd && cue.contains(subtitleMs)) return true;
            earlierEnd = Math.max(earlierEnd, cue.endMs);
        }
        return false;
    }
    public static long adjacentCue(List<SubtitleCue> cues, long playerMs, long syncMs, double speed, boolean next) {
        if (next) {
            for (SubtitleCue cue : cues) {
                long at = Math.max(0, playerTime(cue.startMs, syncMs, speed));
                if (at > playerMs) return at;
            }
            return -1;
        }
        long clock = subtitleTime(playerMs, syncMs, speed);
        long latest = -1, preceding = -1, activeStart = -1;
        int activeCount = 0;
        for (SubtitleCue cue : cues) {
            long at = Math.max(0, playerTime(cue.startMs, syncMs, speed));
            if (at > playerMs) break;
            if (at < playerMs && at > latest) {
                preceding = latest;
                latest = at;
            }
            if (cue.contains(clock)) {
                activeStart = at;
                activeCount++;
            }
        }
        // Skip the sole active cue's start, even if there is no preceding cue.
        return activeCount == 1 && latest == activeStart ? preceding : latest;
    }
}
