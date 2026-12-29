// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Immutable container/stream observations. Unknown numeric values remain zero. */
public final class MediaDetails {
    public interface Properties { String get(String name); }
    public interface CancelCheck { boolean cancelled(); }
    public static final int MAX_STREAMS = 128, MAX_TAGS = 128, MAX_TEXT = 4096;
    public final String format;
    public final long durationMs;
    public final Map<String,String> tags;
    public final List<Stream> streams;
    public final boolean truncated;
    public final FileInfo fileInfo;

    /** Optional canonical path proven against the actual opened descriptor. */
    public static final class FileInfo {
        public final String path;
        public final long size, modifiedMs, device, inode;
        public FileInfo(String path,long size,long modifiedMs,long device,long inode) {
            if(path==null || !path.startsWith("/") || path.indexOf('\0')>=0 || size<0 || modifiedMs<0 || inode<=0)
                throw new IllegalArgumentException("Positive regular-file identity required");
            this.path=path;this.size=size;this.modifiedMs=modifiedMs;this.device=device;this.inode=inode;
        }
        public boolean sameObservation(FileInfo other) {
            return other!=null && path.equals(other.path) && size==other.size && modifiedMs==other.modifiedMs
                && device==other.device && inode==other.inode;
        }
    }

    public static final class Stream {
        public final String type, title, language, codec, description, profile, channelLayout;
        public final int id, width, height, sampleRate, channels;
        public final double frameRate;
        public final long bitRate;
        public final Map<String,String> tags;
        public final boolean tagsTruncated;
        private Stream(Properties source, String prefix, CancelCheck cancel) throws InterruptedIOException {
            TagRead observed = readTags(source, prefix + "mpvtv-tags/list/", cancel);
            tags = observed.values;
            tagsTruncated = observed.truncated;
            id = integer(source, prefix + "id");
            type = text(source.get(prefix + "type"));
            title = text(source.get(prefix + "title"));
            language = text(source.get(prefix + "lang"));
            codec = text(source.get(prefix + "codec"));
            String reportedDescription = text(source.get(prefix + "codec-desc"));
            // FFmpeg's canonical SubRip descriptor remains valid when mpv uses its ASS converter.
            description = reportedDescription == null && "subrip".equals(codec) ? "SubRip subtitle" : reportedDescription;
            profile = text(source.get(prefix + "codec-profile"));
            width = integer(source, prefix + "demux-w");
            height = integer(source, prefix + "demux-h");
            frameRate = number(source, prefix + "demux-fps");
            sampleRate = integer(source, prefix + "demux-samplerate");
            channels = integer(source, prefix + "demux-channel-count");
            channelLayout = text(source.get(prefix + "demux-channels"));
            bitRate = (long)Math.min(Long.MAX_VALUE, number(source, prefix + "demux-bitrate"));
        }
    }

    private MediaDetails(String format, long duration, Map<String,String> tags, List<Stream> streams, boolean truncated) {
        this(format,duration,tags,streams,truncated,null);
    }
    private MediaDetails(String format,long duration,Map<String,String> tags,List<Stream> streams,boolean truncated,FileInfo fileInfo) {
        this.format = format;
        durationMs = duration;
        this.tags = Collections.unmodifiableMap(new LinkedHashMap<>(tags));
        this.streams = Collections.unmodifiableList(new ArrayList<>(streams));
        this.truncated = truncated;
        this.fileInfo = fileInfo;
    }
    public MediaDetails withFileInfo(FileInfo file) { return new MediaDetails(format,durationMs,tags,streams,truncated,file); }
    public static MediaDetails unavailable() {
        return new MediaDetails(null, 0, Collections.emptyMap(), Collections.emptyList(), false);
    }
    public static MediaDetails read(Properties source, CancelCheck cancel) throws InterruptedIOException {
        check(cancel);
        String format = text(source.get("file-format"));
        long duration = (long)Math.min(Long.MAX_VALUE, number(source, "duration") * 1000);
        TagRead tags = readTags(source, "metadata/list/", cancel);
        boolean truncated = tags.truncated;
        List<Stream> streams = new ArrayList<>();
        int count = integer(source, "track-list/count");
        for (int i = 0; i < Math.min(MAX_STREAMS, count); i++) {
            check(cancel);
            String prefix = "track-list/" + i + "/";
            String type = source.get(prefix + "type");
            if (!("video".equals(type) || "audio".equals(type) || "sub".equals(type))) continue;
            if ("video".equals(type) && ("yes".equals(source.get(prefix + "albumart")) || "yes".equals(source.get(prefix + "image")))) continue;
            Stream stream = new Stream(source, prefix, cancel);
            streams.add(stream);
            truncated |= stream.tagsTruncated;
        }
        check(cancel);
        return new MediaDetails(format, duration, tags.values, streams, truncated || count > MAX_STREAMS);
    }
    private static final class TagRead {
        final Map<String,String> values;
        final boolean truncated;
        TagRead(Map<String,String> values, boolean truncated) {
            this.values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
            this.truncated = truncated;
        }
    }
    private static TagRead readTags(Properties source, String prefix, CancelCheck cancel) throws InterruptedIOException {
        check(cancel);
        int count = integer(source, prefix + "count");
        Map<String,String> values = new LinkedHashMap<>();
        for (int i = 0; i < Math.min(MAX_TAGS, count); i++) {
            check(cancel);
            String key = text(source.get(prefix + i + "/key"));
            String value = text(source.get(prefix + i + "/value"));
            if (key != null && value != null) values.put(key.toLowerCase(java.util.Locale.ROOT), value);
        }
        check(cancel);
        return new TagRead(values, count > MAX_TAGS);
    }
    private static void check(CancelCheck cancel) throws InterruptedIOException {
        if (cancel.cancelled() || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Metadata read cancelled");
    }
    private static String text(String value) {
        if (value == null || value.trim().isEmpty()) return null;
        value = value.trim();
        return value.length() > MAX_TEXT ? value.substring(0, MAX_TEXT) : value;
    }
    private static int integer(Properties source, String name) { return (int)Math.min(Integer.MAX_VALUE, number(source, name)); }
    private static double number(Properties source, String name) {
        try {
            double value = Double.parseDouble(source.get(name));
            return Double.isNaN(value) || Double.isInfinite(value) || value <= 0 ? 0 : value;
        } catch (RuntimeException unavailable) { return 0; }
    }
}
