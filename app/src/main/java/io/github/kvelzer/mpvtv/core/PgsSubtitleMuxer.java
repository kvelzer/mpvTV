// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Retain PGS display sets and original presentation times in an indexed Matroska cache. */
public final class PgsSubtitleMuxer {
    private static final int DISPLAY_SET_LIMIT = 20 * 1024 * 1024;
    private static final int CUE_LIMIT = 65536;
    private PgsSubtitleMuxer() {}

    public static void convert(InputStream input, File output, long byteLimit) throws IOException {
        if (input == null) throw new IOException("Subtitle source unavailable");
        try (RandomAccessFile file = new RandomAccessFile(output, "rw")) {
            file.setLength(0);
            file.write(element(0x1a45dfa3L, join(
                integer(0x4286, 1), integer(0x42f7, 1), integer(0x42f2, 4), integer(0x42f3, 8),
                text(0x4282, "matroska"), integer(0x4287, 4), integer(0x4285, 2))));
            file.write(id(0x18538067));
            file.write(new byte[]{1, -1, -1, -1, -1, -1, -1, -1}); // Unknown Segment size.
            long segmentStart = file.getFilePointer();
            long seekHeadPosition = file.getFilePointer();
            file.write(seekHead(0));
            file.write(element(0x1549a966, join(integer(0x2ad7b1, 1000000),
                text(0x4d80, "mpvTV"), text(0x5741, "mpvTV"))));
            file.write(element(0x1654ae6b, element(0xae, join(integer(0xd7, 1), integer(0x73c5, 1),
                integer(0x83, 17), integer(0x9c, 0), text(0x86, "S_HDMV/PGS"), text(0x22b59c, "und")))));
            ByteArrayOutputStream displaySet = new ByteArrayOutputStream();
            List<long[]> cues = new ArrayList<>();
            long bytes = 0, timestamp = -1, previousRaw = -1, wrap = 0, lastTimestamp = -1;
            int sets = 0;
            boolean epoch = false;
            while (true) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Subtitle loading cancelled");
                int first = input.read();
                if (first < 0) break;
                byte[] header = new byte[13]; header[0] = (byte) first;
                readFully(input, header, 1, 12);
                if (header[0] != 'P' || header[1] != 'G') throw new IOException("Invalid PGS packet header");
                int size = ((header[11] & 255) << 8) | (header[12] & 255);
                bytes += 13L + size;
                if (bytes > byteLimit) throw new IOException("Bitmap subtitle exceeds 200 MiB limit");
                if (displaySet.size() + 3L + size > DISPLAY_SET_LIMIT)
                    throw new IOException("PGS display set exceeds 20 MiB limit");
                byte[] payload = new byte[size]; readFully(input, payload, 0, size);
                int type = header[10] & 255;
                if (type == 0x16) {
                    if (size < 11 || timestamp >= 0) throw new IOException("Invalid PGS presentation sequence");
                    long raw = ((header[2] & 255L) << 24) | ((header[3] & 255L) << 16)
                        | ((header[4] & 255L) << 8) | (header[5] & 255L);
                    if (previousRaw > 0xc0000000L && raw < 0x40000000L) wrap += 1L << 32;
                    timestamp = (raw + wrap) / 90; // Matroska milliseconds, without shifting first cue.
                    if (timestamp < lastTimestamp) throw new IOException("PGS presentation timestamps are not ordered");
                    previousRaw = raw;
                    epoch = (payload[7] & 0xc0) != 0;
                }
                displaySet.write(header, 10, 3); displaySet.write(payload);
                if (type != 0x80) continue;
                if (size != 0 || timestamp < 0) throw new IOException("Invalid PGS display-set terminator");
                long clusterPosition = file.getFilePointer() - segmentStart;
                byte[] time = integer(0xe7, timestamp);
                byte[] data = displaySet.toByteArray();
                byte[] blockHeader = header(0xa3, data.length + 4L);
                byte[] clusterHeader = header(0x1f43b675, time.length + blockHeader.length + 4L + data.length);
                file.write(clusterHeader); file.write(time); file.write(blockHeader);
                file.write(new byte[]{(byte) 0x81, 0, 0, (byte) (epoch || sets == 0 ? 0x80 : 0)});
                file.write(data);
                if (epoch || sets == 0) {
                    if (cues.size() >= CUE_LIMIT) throw new IOException("PGS exceeds 65536 indexed epochs");
                    cues.add(new long[]{timestamp, clusterPosition});
                }
                lastTimestamp = timestamp; timestamp = -1; epoch = false; sets++; displaySet.reset();
            }
            if (displaySet.size() != 0 || sets == 0) throw new IOException("Incomplete or empty PGS subtitle");
            long cuePosition = file.getFilePointer() - segmentStart;
            ByteArrayOutputStream index = new ByteArrayOutputStream();
            for (long[] cue : cues) index.write(element(0xbb, join(integer(0xb3, cue[0]),
                element(0xb7, join(integer(0xf7, 1), integer(0xf1, cue[1]))))));
            file.write(element(0x1c53bb6b, index.toByteArray()));
            file.seek(seekHeadPosition); file.write(seekHead(cuePosition));
        }
    }
    private static void readFully(InputStream input, byte[] data, int start, int size) throws IOException {
        int end = start + size;
        while (start < end) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Subtitle loading cancelled");
            int count = input.read(data, start, end - start);
            if (count < 0) throw new EOFException("Truncated PGS packet");
            if (count == 0) { int value = input.read(); if (value < 0) throw new EOFException("Truncated PGS packet"); data[start++] = (byte) value; }
            else start += count;
        }
    }
    private static byte[] seekHead(long position) throws IOException {
        byte[] fixed = new byte[8]; for (int n = 7; n >= 0; n--) { fixed[n] = (byte) position; position >>>= 8; }
        return element(0x114d9b74, element(0x4dbb, join(element(0x53ab, id(0x1c53bb6b)), element(0x53ac, fixed))));
    }
    private static byte[] integer(long key, long value) throws IOException { return element(key, id(value)); }
    private static byte[] text(long key, String value) throws IOException { return element(key, value.getBytes(StandardCharsets.UTF_8)); }
    private static byte[] id(long value) {
        int size = 1; while (size < 8 && value >>> (size * 8) != 0) size++;
        byte[] bytes = new byte[size]; for (int n = size - 1; n >= 0; n--) { bytes[n] = (byte) value; value >>>= 8; }
        return bytes;
    }
    private static byte[] header(long key, long size) throws IOException {
        int width = 1; while (width < 8 && size >= (1L << (7 * width)) - 1) width++;
        byte[] length = new byte[width]; long encoded = size | (1L << (7 * width));
        for (int n = width - 1; n >= 0; n--) { length[n] = (byte) encoded; encoded >>>= 8; }
        return join(id(key), length);
    }
    private static byte[] element(long key, byte[] value) throws IOException { return join(header(key, value.length), value); }
    private static byte[] join(byte[]... values) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream(); for (byte[] value : values) result.write(value); return result.toByteArray();
    }
}
