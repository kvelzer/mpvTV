// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Lossless JSON backup & restore for mpvTV user settings.
 * Excludes playback history, device-local SAF grants, and private API credentials.
 */
public final class SettingsBackup {
  public static final String FORMAT = "mpvtv-settings-v1";
  public static final String EXPORT_DIR_NAME = "mpvTV-Settings";
  private static final int MAX_IMPORT_BYTES = 1024 * 1024;

  private SettingsBackup() {}

  public static final class ExportResult {
    public final String displayPath;
    public final int count;
    public final String json;

    public ExportResult(String displayPath, int count, String json) {
      this.displayPath = displayPath;
      this.count = count;
      this.json = json;
    }
  }

  public static boolean isExcludedKey(String key) {
    if (key == null || key.isEmpty()) return true;
    return "search_history".equals(key)
        || "url_history".equals(key)
        || "recent_media".equals(key)
        || "last_media_uri".equals(key)
        || "last_media_title".equals(key)
        || "document_trees".equals(key)
        || "history_generation".equals(key)
        || "subtitle_provider_url".equals(key)
        || "subtitle_provider_key_header".equals(key)
        || "subtitle_provider_api_key".equals(key)
        || "subtitle_provider_token".equals(key)
        || "subtitle_provider_username".equals(key)
        || "subtitle_provider_password".equals(key)
        || "subtitle_provider_base_url".equals(key)
        || NetworkShareStore.PREF_KEY.equals(key)
        || key.startsWith("media_title:");
  }

  /** Serialize user preferences to a deterministic, typed JSON document. */
  public static String toJson(Map<String, ?> all) throws JSONException {
    JSONObject root = new JSONObject();
    root.put("app", "io.github.kvelzer.mpvtv");
    root.put("format", FORMAT);
    root.put("exportedUtc", timestampUtc());
    JSONObject entries = new JSONObject();
    if (all != null) {
      TreeSet<String> keys = new TreeSet<>(all.keySet());
      for (String k : keys) {
        if (isExcludedKey(k)) continue;
        Object val = all.get(k);
        if (val == null) continue;
        JSONObject item = new JSONObject();
        if (val instanceof Boolean) {
          item.put("t", "b");
          item.put("v", ((Boolean) val).booleanValue());
        } else if (val instanceof Integer) {
          item.put("t", "i");
          item.put("v", ((Integer) val).intValue());
        } else if (val instanceof Long) {
          item.put("t", "l");
          item.put("v", ((Long) val).longValue());
        } else if (val instanceof Float) {
          item.put("t", "f");
          item.put("v", ((Float) val).doubleValue());
        } else if (val instanceof String) {
          item.put("t", "s");
          item.put("v", val);
        } else if (val instanceof Set<?>) {
          item.put("t", "ss");
          JSONArray arr = new JSONArray();
          TreeSet<String> sorted = new TreeSet<>();
          for (Object elem : (Set<?>) val) {
            if (elem != null) sorted.add(String.valueOf(elem));
          }
          for (String s : sorted) arr.put(s);
          item.put("v", arr);
        } else {
          continue;
        }
        entries.put(k, item);
      }
    }
    root.put("settings", entries);
    return root.toString();
  }

  /** Parse and validate a typed settings JSON document into SharedPreferences-compatible values. */
  public static Map<String, Object> fromJson(String json) throws IOException {
    if (json == null || json.trim().isEmpty()) {
      throw new IOException("Empty settings file");
    }
    try {
      JSONObject root = new JSONObject(json);
      if (!FORMAT.equals(root.optString("format"))) {
        throw new IOException("Unsupported settings backup format");
      }
      JSONObject entries = root.optJSONObject("settings");
      if (entries == null) {
        throw new IOException("Missing settings object");
      }
      Map<String, Object> out = new LinkedHashMap<>();
      Iterator<String> it = entries.keys();
      while (it.hasNext()) {
        String key = it.next();
        if (isExcludedKey(key)) continue;
        JSONObject item = entries.optJSONObject(key);
        if (item == null || !item.has("v") || item.isNull("v")) continue;
        String type = item.optString("t");
        if ("b".equals(type)) {
          out.put(key, item.optBoolean("v"));
        } else if ("i".equals(type)) {
          out.put(key, item.optInt("v"));
        } else if ("l".equals(type)) {
          out.put(key, item.optLong("v"));
        } else if ("f".equals(type)) {
          double d = item.optDouble("v", Double.NaN);
          if (!Double.isNaN(d)) out.put(key, (float) d);
        } else if ("s".equals(type)) {
          out.put(key, item.getString("v"));
        } else if ("ss".equals(type)) {
          JSONArray arr = item.getJSONArray("v");
          Set<String> set = new HashSet<>();
          for (int i = 0; i < arr.length(); i++) {
            set.add(arr.getString(i));
          }
          out.put(key, set);
        }
      }
      return out;
    } catch (JSONException ex) {
      throw new IOException("Invalid settings JSON: " + ex.getMessage(), ex);
    }
  }

  /** Apply parsed settings into SharedPreferences (preserving history, SAF grants, and secrets). */
  public static int apply(SharedPreferences prefs, Map<String, Object> values) {
    SharedPreferences.Editor ed = prefs.edit();
    for (String existing : prefs.getAll().keySet()) {
      if (!isExcludedKey(existing)) ed.remove(existing);
    }
    int count = 0;
    for (Map.Entry<String, Object> e : values.entrySet()) {
      String k = e.getKey();
      Object v = e.getValue();
      if (isExcludedKey(k) || v == null) continue;
      if (v instanceof Boolean) ed.putBoolean(k, (Boolean) v);
      else if (v instanceof Integer) ed.putInt(k, (Integer) v);
      else if (v instanceof Long) ed.putLong(k, (Long) v);
      else if (v instanceof Float) ed.putFloat(k, (Float) v);
      else if (v instanceof String) ed.putString(k, (String) v);
      else if (v instanceof Set<?>) {
        Set<String> copy = new HashSet<>();
        for (Object o : (Set<?>) v) if (o != null) copy.add(String.valueOf(o));
        ed.putStringSet(k, copy);
      } else {
        continue;
      }
      count++;
    }
    ed.commit();
    return count;
  }

  /** Export user settings to Downloads/mpvTV-Settings (MediaStore on API 29+ fallback, then app dir). */
  public static ExportResult exportToFile(Context context) throws IOException {
    Context app = context.getApplicationContext();
    SharedPreferences prefs = app.getSharedPreferences("player-preferences", Context.MODE_PRIVATE);
    Map<String, ?> all = prefs.getAll();
    String json;
    int count;
    try {
      json = toJson(all);
      count = fromJson(json).size();
    } catch (JSONException ex) {
      throw new IOException("Could not encode settings: " + ex.getMessage(), ex);
    }
    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
    String filename = "mpvTV-settings-" + fileTimestampUtc() + ".json";

    File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
    if (downloads != null) {
      File publicDir = new File(downloads, EXPORT_DIR_NAME);
      if ((publicDir.isDirectory() || publicDir.mkdirs()) && publicDir.canWrite()) {
        File candidate = new File(publicDir, filename);
        try (FileOutputStream out = new FileOutputStream(candidate)) {
          out.write(bytes);
          out.flush();
          return new ExportResult(candidate.getAbsolutePath(), count, json);
        } catch (IOException ignored) {
        }
      }
    }

    if (Build.VERSION.SDK_INT >= 29) {
      String mediaPath = Api29.writeToDownloads(app, filename, bytes);
      if (mediaPath != null) {
        return new ExportResult(mediaPath, count, json);
      }
    }

    File ext = app.getExternalFilesDir("settings");
    File dir = (ext != null && (ext.isDirectory() || ext.mkdirs()))
        ? ext : new File(app.getFilesDir(), "settings");
    dir.mkdirs();
    File fallback = new File(dir, filename);
    try (FileOutputStream out = new FileOutputStream(fallback)) {
      out.write(bytes);
      out.flush();
    }
    return new ExportResult(fallback.getAbsolutePath(), count, json);
  }

  /** List locally discoverable settings backup files (newest first) for D-pad TV import. */
  public static List<File> listLocalBackups(Context context) {
    Context app = context.getApplicationContext();
    List<File> dirs = new ArrayList<>();
    File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
    if (downloads != null) {
      dirs.add(new File(downloads, EXPORT_DIR_NAME));
      dirs.add(downloads);
    }
    File ext = app.getExternalFilesDir("settings");
    if (ext != null) dirs.add(ext);
    dirs.add(new File(app.getFilesDir(), "settings"));

    List<File> found = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (File dir : dirs) {
      if (dir == null || !dir.isDirectory()) continue;
      File[] files = dir.listFiles();
      if (files == null) continue;
      for (File f : files) {
        if (!f.isFile()) continue;
        String lower = f.getName().toLowerCase(Locale.US);
        if (!lower.endsWith(".json")) continue;
        if (dir.equals(downloads) && !lower.startsWith("mpvtv-settings")) continue;
        String path = f.getAbsolutePath();
        if (seen.add(path)) found.add(f);
      }
    }
    Collections.sort(found, new Comparator<File>() {
      @Override public int compare(File a, File b) {
        return Long.compare(b.lastModified(), a.lastModified());
      }
    });
    return found;
  }

  public static int importFromFile(Context context, File file) throws IOException {
    try (InputStream in = new FileInputStream(file)) {
      return importFromStream(context, in);
    }
  }

  public static int importFromUri(Context context, Uri uri) throws IOException {
    ContentResolver cr = context.getContentResolver();
    try (InputStream in = cr.openInputStream(uri)) {
      if (in == null) throw new IOException("Cannot open selected file");
      return importFromStream(context, in);
    }
  }

  private static int importFromStream(Context context, InputStream in) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    byte[] chunk = new byte[4096];
    int total = 0;
    int n;
    while ((n = in.read(chunk)) != -1) {
      total += n;
      if (total > MAX_IMPORT_BYTES) throw new IOException("Settings file is too large");
      buf.write(chunk, 0, n);
    }
    String json = new String(buf.toByteArray(), StandardCharsets.UTF_8);
    Map<String, Object> parsed = fromJson(json);
    SharedPreferences prefs = context.getApplicationContext()
        .getSharedPreferences("player-preferences", Context.MODE_PRIVATE);
    return apply(prefs, parsed);
  }

  private static String timestampUtc() {
    SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
    fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
    return fmt.format(new Date());
  }

  private static String fileTimestampUtc() {
    SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
    fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
    return fmt.format(new Date());
  }

  private static final class Api29 {
    static String writeToDownloads(Context app, String filename, byte[] bytes) {
      ContentResolver cr = app.getContentResolver();
      ContentValues cv = new ContentValues();
      cv.put(MediaStore.MediaColumns.DISPLAY_NAME, filename);
      cv.put(MediaStore.MediaColumns.MIME_TYPE, "application/json");
      cv.put(MediaStore.MediaColumns.RELATIVE_PATH,
          Environment.DIRECTORY_DOWNLOADS + "/" + EXPORT_DIR_NAME);
      Uri uri = null;
      try {
        uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
        if (uri == null) return null;
        try (OutputStream out = cr.openOutputStream(uri)) {
          if (out == null) {
            cr.delete(uri, null, null);
            return null;
          }
          out.write(bytes);
          out.flush();
        }
        return Environment.DIRECTORY_DOWNLOADS + "/" + EXPORT_DIR_NAME + "/" + filename;
      } catch (Exception ex) {
        if (uri != null) {
          try { cr.delete(uri, null, null); } catch (Exception ignored) {}
        }
        return null;
      }
    }
  }
}
