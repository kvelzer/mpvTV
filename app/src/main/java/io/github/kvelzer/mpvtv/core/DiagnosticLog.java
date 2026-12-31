// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ConfigurationInfo;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.os.Build;
import android.os.Environment;
import android.view.Display;
import android.view.WindowManager;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Opt-in crash-surviving diagnostic logging with credential/token scrubbing. */
public final class DiagnosticLog {
  public static final String PREF_KEY = "diagnostic_logging";
  private static final long MAX_APP_LOG_BYTES = 512L * 1024L;
  private static final int TAIL_APP_PREV_BYTES = 32 * 1024;
  private static final int TAIL_APP_CURR_BYTES = 128 * 1024;
  private static final int TAIL_MPV_PREV_BYTES = 64 * 1024;
  private static final int TAIL_MPV_CURR_BYTES = 256 * 1024;
  private static final int MAX_EXIT_TRACE_BYTES = 16 * 1024;

  private static final Object LOCK = new Object();
  private static volatile boolean crashHandlerInstalled;

  private static final Pattern SECRET_HEADER = Pattern.compile(
      "(?i)(authorization|proxy-authorization|cookie|set-cookie|x-api-key|api-key|x-auth-token)\\s*[:=]\\s*[^\\r\\n]+");
  private static final Pattern MEDIA_URL = Pattern.compile(
      "(?i)\\b([a-z][a-z0-9+.-]*+)://([^\\s\"<>]+)");
  private static final Pattern LONG_SEGMENT = Pattern.compile("[A-Za-z0-9._~%-]{24,}");

  private DiagnosticLog() {}

  public static boolean isEnabled(Context context) {
    if (context == null) return false;
    SharedPreferences prefs = context.getApplicationContext()
        .getSharedPreferences("player-preferences", Context.MODE_PRIVATE);
    return prefs.getBoolean(PREF_KEY, false);
  }

  public static File logDir(Context context) {
    File dir = new File(context.getApplicationContext().getCacheDir(), "diagnostic-logs");
    if (!dir.isDirectory()) dir.mkdirs();
    return dir;
  }

  public static void installCrashHandler(Context context) {
    if (crashHandlerInstalled || context == null) return;
    synchronized (LOCK) {
      if (crashHandlerInstalled) return;
      final Context app = context.getApplicationContext();
      final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
      Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
        try {
          if (isEnabled(app)) {
            StringWriter sw = new StringWriter();
            error.printStackTrace(new PrintWriter(sw));
            event(app, "CRASH", "Uncaught exception on thread " + thread.getName() + ":\n" + sw.toString());
          }
        } catch (Throwable ignored) {
        }
        if (previous != null) previous.uncaughtException(thread, error);
      });
      crashHandlerInstalled = true;
    }
  }

  /** Rotate previous mpv log and return the target path when diagnostic logging is enabled. */
  public static File prepareMpvLogFile(Context context) {
    if (!isEnabled(context)) return null;
    installCrashHandler(context);
    synchronized (LOCK) {
      File dir = logDir(context);
      File latest = new File(dir, "mpv-latest.log");
      File prev = new File(dir, "mpv-prev.log");
      if (latest.isFile() && latest.length() > 0) {
        if (prev.exists()) prev.delete();
        latest.renameTo(prev);
      }
      return latest;
    }
  }

  /** Append one scrubbed, timestamped diagnostic event when logging is enabled. */
  public static void event(Context context, String tag, String detail) {
    if (!isEnabled(context)) return;
    installCrashHandler(context);
    String line = timestampUtc() + " [" + scrub(tag) + "] " + scrub(detail == null ? "" : detail) + "\n";
    synchronized (LOCK) {
      File dir = logDir(context);
      File current = new File(dir, "app-events.log");
      if (current.isFile() && current.length() >= MAX_APP_LOG_BYTES) {
        File prev = new File(dir, "app-events.prev.log");
        if (prev.exists()) prev.delete();
        current.renameTo(prev);
      }
      try (FileOutputStream out = new FileOutputStream(current, true)) {
        out.write(line.getBytes(StandardCharsets.UTF_8));
        out.flush();
      } catch (IOException ignored) {
      }
    }
  }

  /** Scrub credentials, tokens, and query strings from log lines. */
  public static String scrub(String text) {
    if (text == null || text.isEmpty()) return "";
    String masked = SECRET_HEADER.matcher(text).replaceAll("$1: <redacted>");
    Matcher urlMatcher = MEDIA_URL.matcher(masked);
    StringBuffer sb = new StringBuffer();
    while (urlMatcher.find()) {
      String scheme = urlMatcher.group(1);
      String rest = urlMatcher.group(2);
      String clean = scrubUrlRest(rest);
      urlMatcher.appendReplacement(sb, Matcher.quoteReplacement(scheme + "://" + clean));
    }
    urlMatcher.appendTail(sb);
    return sb.toString();
  }

  private static String scrubUrlRest(String rest) {
    int q = rest.indexOf('?');
    boolean hasQuery = q >= 0;
    String base = hasQuery ? rest.substring(0, q) : rest;
    int slash = base.indexOf('/');
    String authority = slash >= 0 ? base.substring(0, slash) : base;
    String path = slash >= 0 ? base.substring(slash) : "";
    int at = authority.lastIndexOf('@');
    if (at >= 0) authority = "<redacted>@" + authority.substring(at + 1);
    if (!path.isEmpty()) {
      String[] parts = path.split("/", -1);
      StringBuilder cleanPath = new StringBuilder();
      for (int i = 0; i < parts.length; i++) {
        if (i > 0) cleanPath.append('/');
        String seg = parts[i];
        if (LONG_SEGMENT.matcher(seg).matches()) {
          int dot = seg.lastIndexOf('.');
          String ext = (dot > 0 && seg.length() - dot <= 6) ? seg.substring(dot) : "";
          cleanPath.append("<token>").append(ext);
        } else {
          cleanPath.append(seg);
        }
      }
      path = cleanPath.toString();
    }
    return authority + path + (hasQuery ? "?<redacted>" : "");
  }

  public static boolean clear(Context context) {
    synchronized (LOCK) {
      File dir = logDir(context);
      File[] files = dir.listFiles();
      if (files == null) return true;
      boolean ok = true;
      for (File f : files) if (!f.delete()) ok = false;
      return ok;
    }
  }

  /** Build a complete scrubbed diagnostic report (device info, exit reasons, app + mpv + logcat tails). */
  public static String buildReport(Context context) {
    Context app = context.getApplicationContext();
    StringBuilder out = new StringBuilder(16384);
    out.append("=== mpvTV Diagnostic Report ===\n");
    out.append("Generated UTC: ").append(timestampUtc()).append('\n');
    out.append("Logging enabled: ").append(isEnabled(app)).append('\n');
    out.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
        .append(" (device=").append(Build.DEVICE).append(", hardware=").append(Build.HARDWARE)
        .append(", board=").append(Build.BOARD).append(")\n");
    out.append("Android: SDK ").append(Build.VERSION.SDK_INT).append(" (").append(Build.VERSION.RELEASE)
        .append("), process=").append(BufferPolicy.is64BitProcess() ? "64-bit" : "32-bit")
        .append(", ABIs=").append(Arrays.toString(Build.SUPPORTED_ABIS)).append('\n');
    appendMemoryAndGles(app, out);
    appendDisplayHdr(app, out);
    appendHdmiAudio(app, out);
    if (Build.VERSION.SDK_INT >= 30) Api30.appendExitReasons(app, out);

    File dir = logDir(app);
    appendFileTail(out, "App Events (previous)", new File(dir, "app-events.prev.log"), TAIL_APP_PREV_BYTES);
    appendFileTail(out, "App Events (current)", new File(dir, "app-events.log"), TAIL_APP_CURR_BYTES);
    appendFileTail(out, "mpv Native Log (previous session)", new File(dir, "mpv-prev.log"), TAIL_MPV_PREV_BYTES);
    appendFileTail(out, "mpv Native Log (latest session)", new File(dir, "mpv-latest.log"), TAIL_MPV_CURR_BYTES);
    appendOwnLogcat(out);
    return out.toString();
  }

  /** Export a scrubbed diagnostic report to Downloads/mpvTV-Logs (fallback: app external files dir). */
  public static File exportReport(Context context) throws IOException {
    Context app = context.getApplicationContext();
    String report = buildReport(app);
    String name = "mpvTV-log-" + fileTimestampUtc() + ".txt";
    File target = chooseExportFile(app, name);
    try (FileOutputStream out = new FileOutputStream(target)) {
      out.write(report.getBytes(StandardCharsets.UTF_8));
      out.flush();
    }
    return target;
  }

  private static File chooseExportFile(Context app, String filename) throws IOException {
    File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
    if (downloads != null) {
      File publicDir = new File(downloads, "mpvTV-Logs");
      if ((publicDir.isDirectory() || publicDir.mkdirs()) && publicDir.canWrite()) {
        File candidate = new File(publicDir, filename);
        try (FileOutputStream probe = new FileOutputStream(candidate)) {
          probe.flush();
          return candidate;
        } catch (IOException ignored) {
        }
      }
    }
    File ext = app.getExternalFilesDir("logs");
    if (ext != null && (ext.isDirectory() || ext.mkdirs()))
      return new File(ext, filename);
    File fallback = logDir(app);
    return new File(fallback, filename);
  }

  private static void appendMemoryAndGles(Context app, StringBuilder out) {
    ActivityManager am = (ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
    if (am == null) return;
    ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
    am.getMemoryInfo(mi);
    ConfigurationInfo gl = am.getDeviceConfigurationInfo();
    out.append("Memory: avail=").append(mi.availMem / (1024L * 1024L)).append(" MiB, total=")
        .append(mi.totalMem / (1024L * 1024L)).append(" MiB, lowRam=").append(am.isLowRamDevice())
        .append(", heapClass=").append(am.getMemoryClass()).append('/').append(am.getLargeMemoryClass())
        .append(" MiB\n");
    if (gl != null) {
      out.append("GLES: 0x").append(Integer.toHexString(gl.reqGlEsVersion))
          .append(" (").append(gl.getGlEsVersion()).append(")\n");
    }
  }

  private static void appendDisplayHdr(Context app, StringBuilder out) {
    if (Build.VERSION.SDK_INT < 24) return;
    Api24.appendHdr(app, out);
  }

  private static void appendHdmiAudio(Context app, StringBuilder out) {
    if (Build.VERSION.SDK_INT < 23) return;
    Api23.appendAudioOutputs(app, out);
  }

  static void appendFileTail(StringBuilder out, String title, File file, int maxBytes) {
    out.append("\n--- ").append(title).append(" ---\n");
    if (!file.isFile() || file.length() == 0) {
      out.append("(empty)\n");
      return;
    }
    try {
      long len = file.length();
      long start = Math.max(0L, len - maxBytes);
      byte[] buf = new byte[(int) (len - start)];
      try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
        raf.seek(start);
        raf.readFully(buf);
      }
      String text = new String(buf, StandardCharsets.UTF_8);
      if (start > 0) {
        int nl = text.indexOf('\n');
        // The header or URI scheme may precede the retained bytes.
        text = nl < 0 ? "" : text.substring(nl + 1);
        out.append("[truncated to last ").append(buf.length).append(" of ").append(len).append(" bytes]\n");
      }
      out.append(scrub(text));
      if (!text.endsWith("\n")) out.append('\n');
    } catch (IOException ex) {
      out.append("(read error: ").append(ex.getMessage()).append(")\n");
    }
  }

  private static void appendOwnLogcat(StringBuilder out) {
    out.append("\n--- Process Logcat (recent) ---\n");
    Process proc = null;
    try {
      proc = new ProcessBuilder("logcat", "-d", "-t", "250", "-v", "threadtime").redirectErrorStream(true).start();
      final Process active = proc;
      Thread watchdog = new Thread(() -> {
        try {
          Thread.sleep(4000);
          active.destroy();
        } catch (InterruptedException ignored) {
        }
      }, "mpvtv-logcat-watchdog");
      watchdog.setDaemon(true);
      watchdog.start();
      try (BufferedReader reader = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
        String line;
        int written = 0;
        while ((line = reader.readLine()) != null && written < 64 * 1024) {
          String clean = scrub(line);
          out.append(clean).append('\n');
          written += clean.length() + 1;
        }
      } finally {
        watchdog.interrupt();
      }
    } catch (Throwable ex) {
      out.append("(logcat unavailable: ").append(ex.getMessage()).append(")\n");
    } finally {
      if (proc != null) proc.destroy();
    }
  }

  private static String timestampUtc() {
    SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
    fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
    return fmt.format(new Date());
  }

  private static String fileTimestampUtc() {
    SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
    fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
    return fmt.format(new Date());
  }

  private static final class Api23 {
    static void appendAudioOutputs(Context app, StringBuilder out) {
      AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
      if (am == null) return;
      AudioDeviceInfo[] devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
      if (devices == null) return;
      out.append("Audio outputs:");
      for (AudioDeviceInfo dev : devices) {
        int type = dev.getType();
        if (type != AudioDeviceInfo.TYPE_HDMI && type != AudioDeviceInfo.TYPE_HDMI_ARC
            && type != AudioDeviceInfo.TYPE_LINE_DIGITAL && type != 29
            && type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) continue;
        out.append(" [type=").append(type).append(" encs=").append(Arrays.toString(dev.getEncodings())).append(']');
      }
      out.append('\n');
    }
  }

  private static final class Api24 {
    static void appendHdr(Context app, StringBuilder out) {
      WindowManager wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
      Display d = wm == null ? null : wm.getDefaultDisplay();
      Display.HdrCapabilities hdr = d == null ? null : d.getHdrCapabilities();
      if (hdr == null) return;
      int[] types = hdr.getSupportedHdrTypes();
      out.append("Display HDR types: ").append(Arrays.toString(types))
          .append(" (1=DV, 2=HDR10, 3=HLG, 4=HDR10+)\n");
    }
  }

  private static final class Api30 {
    static void appendExitReasons(Context app, StringBuilder out) {
      out.append("\n--- Recent Process Exit Reasons (API 30+) ---\n");
      try {
        ActivityManager am = (ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return;
        List<android.app.ApplicationExitInfo> reasons = am.getHistoricalProcessExitReasons(app.getPackageName(), 0, 5);
        if (reasons == null || reasons.isEmpty()) {
          out.append("(none recorded)\n");
          return;
        }
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        for (android.app.ApplicationExitInfo info : reasons) {
          out.append(fmt.format(new Date(info.getTimestamp())))
              .append(" reason=").append(reasonName(info.getReason()))
              .append(" (").append(info.getReason()).append(')')
              .append(" status=").append(info.getStatus())
              .append(" pss=").append(info.getPss() / 1024L).append("MiB")
              .append(" rss=").append(info.getRss() / 1024L).append("MiB")
              .append(" desc=").append(scrub(info.getDescription())).append('\n');
          try (InputStream trace = info.getTraceInputStream()) {
            if (trace != null) {
              ByteArrayOutputStream buf = new ByteArrayOutputStream();
              byte[] chunk = new byte[4096];
              int n;
              while ((n = trace.read(chunk)) > 0 && buf.size() < MAX_EXIT_TRACE_BYTES)
                buf.write(chunk, 0, Math.min(n, MAX_EXIT_TRACE_BYTES - buf.size()));
              if (buf.size() > 0)
                out.append("  trace:\n").append(scrub(new String(buf.toByteArray(), StandardCharsets.UTF_8))).append('\n');
            }
          } catch (Throwable ignored) {
          }
        }
      } catch (Throwable ex) {
        out.append("(unavailable: ").append(ex.getMessage()).append(")\n");
      }
    }

    private static String reasonName(int r) {
      switch (r) {
        case android.app.ApplicationExitInfo.REASON_EXIT_SELF: return "EXIT_SELF";
        case android.app.ApplicationExitInfo.REASON_SIGNALED: return "SIGNALED";
        case android.app.ApplicationExitInfo.REASON_LOW_MEMORY: return "LOW_MEMORY";
        case android.app.ApplicationExitInfo.REASON_CRASH: return "CRASH";
        case android.app.ApplicationExitInfo.REASON_CRASH_NATIVE: return "CRASH_NATIVE";
        case android.app.ApplicationExitInfo.REASON_ANR: return "ANR";
        case android.app.ApplicationExitInfo.REASON_USER_REQUESTED: return "USER_REQUESTED";
        case android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "EXCESSIVE_RESOURCE";
        default: return "OTHER";
      }
    }
  }
}
