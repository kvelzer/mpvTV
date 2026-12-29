// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.player;

import android.content.Context;
import android.net.Uri;
import java.io.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import io.github.kvelzer.mpvtv.core.SubtitleCue;
import io.github.kvelzer.mpvtv.core.SubtitleParser;
import io.github.kvelzer.mpvtv.core.SubtitleRepository;
import io.github.kvelzer.mpvtv.core.PgsSubtitleMuxer;
import io.github.kvelzer.mpvtv.core.Cancellation;

/** Preserves subtitle timing and tags while converting legacy text for native rendering. */
public final class SubtitleInput {
  private final Context context;
  private final Cancellation cancellation = new Cancellation();
  private final SubtitleRepository repository;
  private final List<File> temporary = new ArrayList<>();
  private boolean closed;
  public SubtitleInput(Context context) {
    this.context = context.getApplicationContext();
    repository = new SubtitleRepository(this.context, cancellation);
  }
  public Cancellation cancellation() { return cancellation; }
  public Uri materialize(Uri original) throws IOException {
    if (!"http".equalsIgnoreCase(original.getScheme()) && !"https".equalsIgnoreCase(original.getScheme()))
      return original;
    File local = io.github.kvelzer.mpvtv.core.RemoteSubtitle.download(original.toString(),
        SubtitleRepository.extension(original.getLastPathSegment()),
        new File(context.getCacheDir(), "subtitle-input"), cancellation, SubtitleRepository.TEXT_LIMIT);
    synchronized (this) {
      if (closed) {
        local.delete();
        throw new IOException("Playback has closed");
      }
      temporary.add(local);
    }
    return Uri.fromFile(local);
  }
  public Uri prepare(Uri uri, SubtitleRepository.Track track, String requestedCharset)
      throws IOException { return prepare(uri, track, requestedCharset, null); }
  public Uri prepare(Uri uri, SubtitleRepository.Track track, String requestedCharset, Uri companion)
      throws IOException {
    uri = materialize(uri);
    if ("psb".equals(track.format)) return preparePowerDivx(track.cues);
    if ("idx".equals(track.format) || "vobsub".equals(track.format))
      return prepareVobSub(uri, track, companion);
    if ("sup".equals(track.format)) return preparePgs(uri);
    cancellation.check();
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (InputStream input = repository.open(uri)) {
      if (input == null)
        throw new IOException("Subtitle source unavailable");
      byte[] buffer = new byte[8192];
      int count;
      while ((count = input.read(buffer)) >= 0) {
        cancellation.check();
        if (bytes.size() + count > SubtitleRepository.TEXT_LIMIT)
          throw new IOException("Subtitle exceeds 20 MiB text limit");
        bytes.write(buffer, 0, count);
      }
    }
    SubtitleRepository.Decoded decoded =
        SubtitleRepository.decode(bytes.toByteArray(), requestedCharset);
    String text = decoded.text;
    if ("mpl".equals(track.format) || "mpl2".equals(track.format))
      text = SubtitleParser.prepareMpl2ForNative(text);
    else if ("sub".equals(track.format) || "microdvd".equals(track.format))
      text = SubtitleParser.prepareMicroDvdForNative(text, track.format);
    if (text.equals(decoded.text) && "UTF-8".equalsIgnoreCase(decoded.charset)
        && "file".equalsIgnoreCase(uri.getScheme()))
      return uri;
    File directory = new File(context.getCacheDir(), "subtitle-input");
    if (!directory.isDirectory() && !directory.mkdirs())
      throw new IOException("Subtitle cache unavailable");
    String ext = (track.format == null || track.format.isEmpty() || !track.format.matches("[a-z0-9]+"))
        ? "srt" : track.format;
    File file = File.createTempFile("text-", "." + ext, directory);
    try (Writer output = new OutputStreamWriter(new FileOutputStream(file), "UTF-8")) {
      output.write(text);
    } catch (IOException ex) {
      file.delete();
      throw ex;
    }
    synchronized (this) {
      if (closed) {
        file.delete();
        throw new IOException("Playback has closed");
      }
      temporary.add(file);
    }
    return Uri.fromFile(file);
  }
  private Uri preparePgs(Uri uri) throws IOException {
    File file = null;
    try {
      try (InputStream input = repository.open(uri)) {
        synchronized (this) {
          if (closed) throw new IOException("Playback has closed");
        }
        File directory = new File(context.getCacheDir(), "subtitle-input");
        if (!directory.isDirectory() && !directory.mkdirs())
          throw new IOException("Subtitle cache unavailable");
        file = File.createTempFile("pgs-", ".mks", directory);
        PgsSubtitleMuxer.convert(input, file, 200L * 1024 * 1024);
      }
      synchronized (this) {
        if (closed) throw new IOException("Playback has closed");
        temporary.add(file);
      }
      return Uri.fromFile(file);
    } catch (IOException | RuntimeException failure) {
      if (file != null) file.delete();
      throw failure;
    }
  }
  private Uri preparePowerDivx(List<SubtitleCue> cues) throws IOException {
    if (cues.isEmpty()) throw new IOException("No recognizable subtitle cues");
    File directory = new File(context.getCacheDir(), "subtitle-input");
    if (!directory.isDirectory() && !directory.mkdirs())
      throw new IOException("Subtitle cache unavailable");
    File file = File.createTempFile("powerdivx-", ".srt", directory);
    try {
      try (Writer output = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file), "UTF-8"))) {
        int index = 0;
        for (SubtitleCue cue : cues) {
          cancellation.check();
          output.write(Integer.toString(++index));
          output.write("\n" + srtTimestamp(cue.startMs) + " --> " + srtTimestamp(cue.endMs) + "\n");
          for (String line : cue.text.split("\\n", -1)) {
            // An empty line in SubRip terminates the cue.
            output.write(line.trim().isEmpty() ? "\u00a0" : line);
            output.write('\n');
          }
          output.write('\n');
        }
      }
      synchronized (this) {
        if (closed) throw new IOException("Playback has closed");
        temporary.add(file);
      }
      return Uri.fromFile(file);
    } catch (IOException | RuntimeException failure) {
      file.delete();
      throw failure;
    }
  }
  private static String srtTimestamp(long millis) {
    return String.format(Locale.US, "%02d:%02d:%02d,%03d",
        millis / 3600000, millis / 60000 % 60, millis / 1000 % 60, millis % 1000);
  }
  private Uri prepareVobSub(Uri uri, SubtitleRepository.Track track, Uri companion) throws IOException {
    boolean indexSelected = "idx".equals(track.format);
    String needed = indexSelected ? "sub" : "idx";
    if (companion == null && "file".equals(uri.getScheme())) {
      File selected = new File(uri.getPath());
      String name = selected.getName(); int dot = name.lastIndexOf('.');
      String target = (dot < 0 ? name : name.substring(0, dot)) + "." + needed;
      File[] siblings = selected.getParentFile() == null ? null : selected.getParentFile().listFiles();
      if (siblings != null) for (File file : siblings)
        if (file.isFile() && target.equalsIgnoreCase(file.getName())) { companion = Uri.fromFile(file); break; }
    }
    if (companion == null)
      throw new IOException("Choose both matching .idx and .sub files when opening VobSub subtitles");
    String companionName = new SubtitleRepository(context).displayName(companion);
    if (!needed.equals(SubtitleRepository.extension(companionName)))
      throw new IOException("The matching VobSub file must end in ." + needed);
    Uri indexSource = indexSelected ? uri : companion, bitmapSource = indexSelected ? companion : uri;
    File directory = new File(context.getCacheDir(), "subtitle-input");
    if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Subtitle cache unavailable");
    File index = File.createTempFile("vobsub-", ".idx", directory);
    File data = new File(directory, index.getName().substring(0, index.getName().length() - 4) + ".sub");
    try {
      copyBounded(indexSource, index, SubtitleRepository.TEXT_LIMIT);
      copyBounded(bitmapSource, data, 200L * 1024 * 1024);
      synchronized (this) {
        if (closed) throw new IOException("Playback has closed");
        temporary.add(index); temporary.add(data);
      }
      return Uri.fromFile(index);
    } catch (IOException | RuntimeException error) { index.delete(); data.delete(); throw error; }
  }
  private void copyBounded(Uri source, File output, long limit) throws IOException {
    try (InputStream input = repository.open(source);
         OutputStream stream = new FileOutputStream(output)) {
      if (input == null) throw new IOException("Subtitle source unavailable");
      byte[] buffer = new byte[8192]; long total = 0;
      while (true) {
        cancellation.check();
        int count = input.read(buffer);
        if (count < 0) break;
        if (count == 0) { int value = input.read(); if (value < 0) break; buffer[0] = (byte) value; count = 1; }
        total += count;
        if (total > limit) throw new IOException("VobSub file exceeds its size limit");
        stream.write(buffer, 0, count);
      }
      if (total == 0) throw new IOException("VobSub file is empty");
    }
  }
  public void close() {
    synchronized (this) {
      closed = true;
      for (File file : temporary) file.delete();
      temporary.clear();
    }
    cancellation.cancel();
  }
}
