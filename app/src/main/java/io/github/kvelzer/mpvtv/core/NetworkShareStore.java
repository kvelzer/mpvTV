// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** Persisted user-configured SMB and WebDAV network shares (excluded from SettingsBackup). */
public final class NetworkShareStore {
  public static final String PREF_KEY = "network_shares_v1";
  public static final String PROTO_SMB = "SMB";
  public static final String PROTO_WEBDAV = "WEBDAV";

  private NetworkShareStore() {}

  public static final class Share {
    public final String id;
    public final String name;
    public final String protocol;
    public final String host;
    public final int port;
    public final String path;
    public final String username;
    public final String password;
    public final String domain;
    public final boolean useHttps;

    public Share(String id, String name, String protocol, String host, int port,
                 String path, String username, String password, String domain, boolean useHttps) {
      this.id = (id == null || id.trim().isEmpty()) ? UUID.randomUUID().toString() : id.trim();
      this.protocol = PROTO_WEBDAV.equalsIgnoreCase(protocol) ? PROTO_WEBDAV : PROTO_SMB;
      this.host = host == null ? "" : host.trim();
      this.port = port > 0 && port <= 65535 ? port : defaultPort(this.protocol, useHttps);
      this.path = path == null ? "" : path.trim();
      this.username = username == null ? "" : username.trim();
      this.password = password == null ? "" : password;
      this.domain = domain == null ? "" : domain.trim();
      this.useHttps = useHttps;
      String label = name == null ? "" : name.trim();
      this.name = label.isEmpty() ? (this.host + (this.path.isEmpty() ? "" : "/" + this.path)) : label;
    }

    public static int defaultPort(String protocol, boolean useHttps) {
      if (PROTO_WEBDAV.equalsIgnoreCase(protocol)) return useHttps ? 443 : 80;
      return 445;
    }

    public String summary() {
      if (PROTO_WEBDAV.equals(protocol)) {
        String scheme = useHttps ? "https" : "http";
        String p = (useHttps && port == 443) || (!useHttps && port == 80) ? "" : (":" + port);
        String base = path.isEmpty() ? "/" : (path.startsWith("/") ? path : "/" + path);
        return "WebDAV · " + scheme + "://" + host + p + base;
      }
      String p = port == 445 ? "" : (":" + port);
      String sh = path.isEmpty() ? "" : ("/" + path.replaceAll("^/+", ""));
      return "SMB · smb://" + host + p + sh;
    }
  }

  public static String toJson(List<Share> shares) {
    JSONArray arr = new JSONArray();
    if (shares != null) {
      for (Share s : shares) {
        try {
          JSONObject obj = new JSONObject();
          obj.put("id", s.id);
          obj.put("name", s.name);
          obj.put("protocol", s.protocol);
          obj.put("host", s.host);
          obj.put("port", s.port);
          obj.put("path", s.path);
          obj.put("username", s.username);
          obj.put("password", s.password);
          obj.put("domain", s.domain);
          obj.put("https", s.useHttps);
          arr.put(obj);
        } catch (Exception ignored) { }
      }
    }
    return arr.toString();
  }

  public static List<Share> fromJson(String raw) {
    List<Share> out = new ArrayList<>();
    if (raw == null || raw.trim().isEmpty()) return out;
    try {
      JSONArray arr = new JSONArray(raw);
      for (int i = 0; i < arr.length(); i++) {
        JSONObject obj = arr.optJSONObject(i);
        if (obj == null) continue;
        String host = obj.optString("host", "").trim();
        if (host.isEmpty()) continue;
        String proto = obj.optString("protocol", PROTO_SMB);
        boolean https = obj.optBoolean("https", false);
        int port = (int) obj.optLong("port", Share.defaultPort(proto, https));
        out.add(new Share(
            obj.optString("id", ""),
            obj.optString("name", ""),
            proto,
            host,
            port,
            obj.optString("path", ""),
            obj.optString("username", ""),
            obj.optString("password", ""),
            obj.optString("domain", ""),
            https));
      }
    } catch (Exception ignored) { }
    return out;
  }

  public static List<Share> load(SharedPreferences prefs) {
    return prefs == null ? new ArrayList<Share>() : fromJson(prefs.getString(PREF_KEY, "[]"));
  }

  public static void save(SharedPreferences prefs, List<Share> shares) {
    if (prefs != null) prefs.edit().putString(PREF_KEY, toJson(shares)).apply();
  }

  public static List<Share> upsert(SharedPreferences prefs, Share share) {
    List<Share> list = load(prefs);
    boolean replaced = false;
    for (int i = 0; i < list.size(); i++) {
      if (list.get(i).id.equals(share.id)) {
        list.set(i, share);
        replaced = true;
        break;
      }
    }
    if (!replaced) list.add(share);
    save(prefs, list);
    return list;
  }

  public static List<Share> remove(SharedPreferences prefs, String id) {
    List<Share> list = load(prefs);
    for (int i = list.size() - 1; i >= 0; i--) {
      if (list.get(i).id.equals(id)) list.remove(i);
    }
    save(prefs, list);
    return list;
  }
}
