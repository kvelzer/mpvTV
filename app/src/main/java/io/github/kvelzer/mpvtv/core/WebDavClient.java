// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Standalone RFC 4918 WebDAV client (HTTP/HTTPS PROPFIND Depth: 1).
 * Uses raw Socket/SSLSocket so PROPFIND works across all Android API 21-35 builds
 * without OkHttp/HttpURLConnection method restrictions.
 */
public final class WebDavClient {
  private static final int CONNECT_TIMEOUT_MS = 10000;
  private static final int READ_TIMEOUT_MS = 15000;
  private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;
  private static final byte[] PROPFIND_BODY = (
      "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
      + "<d:propfind xmlns:d=\"DAV:\"><d:prop>"
      + "<d:resourcetype/><d:getcontentlength/><d:displayname/>"
      + "</d:prop></d:propfind>").getBytes(StandardCharsets.UTF_8);

  private static final Pattern RESPONSE_BLOCK = Pattern.compile(
      "<(?:[A-Za-z0-9_-]+:)?response(?:\\s[^>]*)?>(.*?)</(?:[A-Za-z0-9_-]+:)?response>",
      Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
  private static final Pattern HREF_TAG = Pattern.compile(
      "<(?:[A-Za-z0-9_-]+:)?href(?:\\s[^>]*)?>(.*?)</(?:[A-Za-z0-9_-]+:)?href>",
      Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
  private static final Pattern DISPLAYNAME_TAG = Pattern.compile(
      "<(?:[A-Za-z0-9_-]+:)?displayname(?:\\s[^>]*)?>(.*?)</(?:[A-Za-z0-9_-]+:)?displayname>",
      Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
  private static final Pattern LENGTH_TAG = Pattern.compile(
      "<(?:[A-Za-z0-9_-]+:)?getcontentlength(?:\\s[^>]*)?>(.*?)</(?:[A-Za-z0-9_-]+:)?getcontentlength>",
      Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
  private static final Pattern COLLECTION_TAG = Pattern.compile(
      "<(?:[A-Za-z0-9_-]+:)?collection(?:\\s[^>]*)?/?>",
      Pattern.CASE_INSENSITIVE);

  private WebDavClient() {}

  public static final class Entry {
    public final String name;
    public final String url;
    public final String path;
    public final boolean directory;
    public final long size;

    public Entry(String name, String url, String path, boolean directory, long size) {
      this.name = name;
      this.url = url;
      this.path = path;
      this.directory = directory;
      this.size = size;
    }
  }

  public static String buildBaseUrl(NetworkShareStore.Share share) {
    String scheme = share.useHttps ? "https" : "http";
    boolean defaultPort = (share.useHttps && share.port == 443) || (!share.useHttps && share.port == 80);
    String hostPort = defaultPort ? share.host : (share.host + ":" + share.port);
    String path = share.path == null ? "" : share.path.trim();
    if (path.isEmpty()) path = "/";
    else if (!path.startsWith("/")) path = "/" + path;
    if (!path.endsWith("/")) path = path + "/";
    return scheme + "://" + hostPort + encodePath(path);
  }

  private static String encodePath(String path) {
    StringBuilder out = new StringBuilder(path.length() + 8);
    for (int i = 0; i < path.length(); ) {
      char c = path.charAt(i);
      if (c == '%' && i + 2 < path.length()
          && isHex(path.charAt(i + 1)) && isHex(path.charAt(i + 2))) {
        out.append(c).append(path.charAt(i + 1)).append(path.charAt(i + 2));
        i += 3;
      } else if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
          || c == '/' || c == '-' || c == '_' || c == '.' || c == '~' || c == ':' || c == '@' || c == '!' || c == '$') {
        out.append(c);
        i++;
      } else {
        byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
        for (byte b : utf8) {
          out.append('%');
          out.append(HEX[(b >>> 4) & 0x0F]);
          out.append(HEX[b & 0x0F]);
        }
        i++;
      }
    }
    return out.toString();
  }

  private static final char[] HEX = "0123456789ABCDEF".toCharArray();
  private static boolean isHex(char c) {
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
  }

  public static String basicAuthHeader(String username, String password) {
    if (username == null || username.isEmpty()) return null;
    byte[] raw = (username + ":" + (password == null ? "" : password)).getBytes(StandardCharsets.UTF_8);
    return "Basic " + base64Encode(raw);
  }

  public static String[] playbackHeaders(NetworkShareStore.Share share) {
    String auth = basicAuthHeader(share.username, share.password);
    if (auth == null) return null;
    return new String[] {"Authorization", auth};
  }

  public static List<Entry> list(String directoryUrl, String username, String password) throws IOException {
    String target = directoryUrl;
    String auth = basicAuthHeader(username, password);
    URL origin = new URL(target);
    for (int redirect = 0; redirect <= 4; redirect++) {
      URL url = new URL(target);
      boolean https = "https".equalsIgnoreCase(url.getProtocol());
      if (!https && !"http".equalsIgnoreCase(url.getProtocol()))
        throw new IOException("WebDAV requires HTTP or HTTPS");
      int port = url.getPort() > 0 ? url.getPort() : (https ? 443 : 80);
      String requestPath = url.getPath();
      if (requestPath == null || requestPath.isEmpty()) requestPath = "/";
      if (url.getQuery() != null && !url.getQuery().isEmpty()) requestPath += "?" + url.getQuery();
      String hostHeader = (url.getPort() > 0 && url.getPort() != (https ? 443 : 80))
          ? url.getHost() + ":" + port : url.getHost();
      Socket socket = openSocket(url.getHost(), port, https);
      try {
        OutputStream out = socket.getOutputStream();
        StringBuilder req = new StringBuilder();
        req.append("PROPFIND ").append(requestPath).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(hostHeader).append("\r\n");
        req.append("User-Agent: mpvTVPlayer/1.0\r\n");
        req.append("Depth: 1\r\n");
        req.append("Content-Type: application/xml; charset=utf-8\r\n");
        req.append("Content-Length: ").append(PROPFIND_BODY.length).append("\r\n");
        req.append("Connection: close\r\n");
        if (auth != null && sameOrigin(origin, url)) {
          req.append("Authorization: ").append(auth).append("\r\n");
        }
        req.append("\r\n");
        out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.write(PROPFIND_BODY);
        out.flush();

        BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
        String statusLine = readLine(in);
        if (statusLine == null || !statusLine.startsWith("HTTP/"))
          throw new IOException("Invalid WebDAV response");
        int status = parseStatus(statusLine);
        Map<String, String> headers = new LinkedHashMap<>();
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
          int colon = line.indexOf(':');
          if (colon > 0) {
            headers.put(line.substring(0, colon).trim().toLowerCase(Locale.US),
                line.substring(colon + 1).trim());
          }
        }
        if (status == 301 || status == 302 || status == 307 || status == 308) {
          String loc = headers.get("location");
          if (loc == null || loc.isEmpty()) throw new IOException("WebDAV redirect missing Location");
          URL next = new URL(url, loc);
          if (https && !"https".equalsIgnoreCase(next.getProtocol()))
            throw new IOException("WebDAV redirect downgraded HTTPS");
          target = next.toExternalForm();
          continue;
        }
        if (status == 401 || status == 403)
          throw new IOException("WebDAV authentication failed (HTTP " + status + ")");
        if (status != 207 && (status < 200 || status >= 300))
          throw new IOException("WebDAV server returned HTTP " + status);

        byte[] payload = readBody(in, headers);
        String xml = new String(payload, StandardCharsets.UTF_8);
        return parsePropfindXml(url, xml);
      } finally {
        try { socket.close(); } catch (IOException ignored) { }
      }
    }
    throw new IOException("Too many WebDAV redirects");
  }

  public static List<Entry> parsePropfindXml(URL baseUrl, String xml) throws IOException {
    List<Entry> dirs = new ArrayList<>();
    List<Entry> files = new ArrayList<>();
    String basePath = normalizePath(baseUrl.getPath());
    Matcher resp = RESPONSE_BLOCK.matcher(xml);
    while (resp.find()) {
      String block = resp.group(1);
      Matcher hrefMatch = HREF_TAG.matcher(block);
      if (!hrefMatch.find()) continue;
      String rawHref = unescapeXml(hrefMatch.group(1).trim());
      if (rawHref.isEmpty()) continue;
      URL resolved;
      try { resolved = new URL(baseUrl, rawHref); }
      catch (Exception ignored) { continue; }
      String entryPath = normalizePath(resolved.getPath());
      if (entryPath.equals(basePath)) continue; // skip self entry
      boolean isDir = COLLECTION_TAG.matcher(block).find() || rawHref.endsWith("/");
      String name = "";
      Matcher nameMatch = DISPLAYNAME_TAG.matcher(block);
      if (nameMatch.find()) name = unescapeXml(nameMatch.group(1).trim());
      if (name.isEmpty()) name = lastSegment(entryPath);
      if (name.isEmpty() || ".".equals(name) || "..".equals(name)) continue;
      long size = 0;
      Matcher lenMatch = LENGTH_TAG.matcher(block);
      if (lenMatch.find()) {
        try { size = Long.parseLong(lenMatch.group(1).trim()); }
        catch (NumberFormatException ignored) { }
      }
      String fullUrl = resolved.toExternalForm();
      if (isDir && !fullUrl.endsWith("/")) fullUrl += "/";
      Entry entry = new Entry(name, fullUrl, entryPath, isDir, Math.max(0L, size));
      if (isDir) dirs.add(entry);
      else files.add(entry);
    }
    Comparator<Entry> byName = new Comparator<Entry>() {
      @Override public int compare(Entry a, Entry b) {
        return a.name.compareToIgnoreCase(b.name);
      }
    };
    Collections.sort(dirs, byName);
    Collections.sort(files, byName);
    List<Entry> out = new ArrayList<>(dirs.size() + files.size());
    out.addAll(dirs);
    out.addAll(files);
    return out;
  }

  private static Socket openSocket(String host, int port, boolean https) throws IOException {
    if (https) {
      Socket raw = new Socket();
      raw.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
      raw.setSoTimeout(READ_TIMEOUT_MS);
      SSLSocket ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
          .createSocket(raw, host, port, true);
      ssl.setSoTimeout(READ_TIMEOUT_MS);
      ssl.startHandshake();
      return ssl;
    }
    Socket s = new Socket();
    s.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
    s.setSoTimeout(READ_TIMEOUT_MS);
    return s;
  }

  private static boolean sameOrigin(URL a, URL b) {
    int pa = a.getPort() > 0 ? a.getPort() : a.getDefaultPort();
    int pb = b.getPort() > 0 ? b.getPort() : b.getDefaultPort();
    return a.getProtocol().equalsIgnoreCase(b.getProtocol())
        && a.getHost().equalsIgnoreCase(b.getHost()) && pa == pb;
  }

  private static int parseStatus(String statusLine) throws IOException {
    String[] parts = statusLine.split(" ");
    if (parts.length < 2) throw new IOException("Malformed HTTP status: " + statusLine);
    try { return Integer.parseInt(parts[1].trim()); }
    catch (NumberFormatException ex) { throw new IOException("Invalid HTTP status: " + statusLine, ex); }
  }

  private static String readLine(InputStream in) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    int b;
    while ((b = in.read()) != -1) {
      if (b == '\n') break;
      if (b != '\r') buf.write(b);
      if (buf.size() > 16384) throw new IOException("HTTP header line too long");
    }
    if (b == -1 && buf.size() == 0) return null;
    return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
  }

  private static byte[] readBody(InputStream in, Map<String, String> headers) throws IOException {
    String te = headers.get("transfer-encoding");
    if (te != null && te.toLowerCase(Locale.US).contains("chunked")) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      while (true) {
        String lenLine = readLine(in);
        if (lenLine == null) break;
        int semi = lenLine.indexOf(';');
        if (semi >= 0) lenLine = lenLine.substring(0, semi);
        int chunkLen;
        try { chunkLen = Integer.parseInt(lenLine.trim(), 16); }
        catch (NumberFormatException ex) { throw new IOException("Invalid chunk length: " + lenLine, ex); }
        if (chunkLen <= 0) break;
        if (out.size() + chunkLen > MAX_RESPONSE_BYTES) throw new IOException("WebDAV response too large");
        byte[] chunk = new byte[chunkLen];
        int off = 0;
        while (off < chunkLen) {
          int r = in.read(chunk, off, chunkLen - off);
          if (r < 0) throw new IOException("Unexpected EOF in WebDAV chunk");
          off += r;
        }
        out.write(chunk);
        readLine(in); // trailing CRLF
      }
      return out.toByteArray();
    }
    String cl = headers.get("content-length");
    if (cl != null) {
      int len;
      try { len = Integer.parseInt(cl.trim()); }
      catch (NumberFormatException ex) { len = -1; }
      if (len >= 0) {
        if (len > MAX_RESPONSE_BYTES) throw new IOException("WebDAV response too large");
        byte[] data = new byte[len];
        int off = 0;
        while (off < len) {
          int r = in.read(data, off, len - off);
          if (r < 0) break;
          off += r;
        }
        return off == len ? data : java.util.Arrays.copyOf(data, off);
      }
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[8192];
    int n;
    while ((n = in.read(buf)) >= 0) {
      if (out.size() + n > MAX_RESPONSE_BYTES) throw new IOException("WebDAV response too large");
      out.write(buf, 0, n);
    }
    return out.toByteArray();
  }

  private static String normalizePath(String path) {
    if (path == null || path.isEmpty()) return "/";
    String decoded;
    try { decoded = URLDecoder.decode(path.replace("+", "%2B"), "UTF-8"); }
    catch (Exception ignored) { decoded = path; }
    while (decoded.length() > 1 && decoded.endsWith("/"))
      decoded = decoded.substring(0, decoded.length() - 1);
    return decoded.isEmpty() ? "/" : decoded;
  }

  private static String lastSegment(String normalizedPath) {
    int slash = normalizedPath.lastIndexOf('/');
    return slash >= 0 ? normalizedPath.substring(slash + 1) : normalizedPath;
  }

  private static String unescapeXml(String s) {
    if (s == null || s.indexOf('&') < 0) return s == null ? "" : s;
    return s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&apos;", "'");
  }

  private static final char[] B64 =
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

  private static String base64Encode(byte[] data) {
    StringBuilder out = new StringBuilder(((data.length + 2) / 3) * 4);
    for (int i = 0; i < data.length; i += 3) {
      int b0 = data[i] & 0xFF;
      int b1 = (i + 1 < data.length) ? (data[i + 1] & 0xFF) : 0;
      int b2 = (i + 2 < data.length) ? (data[i + 2] & 0xFF) : 0;
      out.append(B64[b0 >>> 2]);
      out.append(B64[((b0 & 3) << 4) | (b1 >>> 4)]);
      out.append(i + 1 < data.length ? B64[((b1 & 0x0F) << 2) | (b2 >>> 6)] : '=');
      out.append(i + 2 < data.length ? B64[b2 & 0x3F] : '=');
    }
    return out.toString();
  }
}
