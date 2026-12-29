// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.player;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import io.github.kvelzer.mpvtv.core.NetworkShareStore;
import io.github.kvelzer.mpvtv.core.Smb2Client;

/**
 * Loopback-only HTTP/1.1 Range streaming proxy backed by Smb2Client.
 * Allows libmpv to stream 4K MKV/MP4 files and sibling subtitles over SMB2/SMB3
 * with full RAM/disk demuxer caching and instant 64-bit byte-range seeking.
 */
public final class SmbStreamProxy implements Closeable {
  private static SmbStreamProxy active;

  public interface StreamSource {
    long length() throws IOException;
    int read(long offset, byte[] buffer, int off, int len) throws IOException;
    void close();
  }

  public interface SourceOpener {
    StreamSource open(String key) throws IOException;
  }

  private final ServerSocket server;
  private final String token;
  private final SourceOpener opener;
  private final Map<String, String> registeredKeys = new LinkedHashMap<>();
  private final Map<String, String> registeredPrefixes = new LinkedHashMap<>();
  private final ExecutorService workers = Executors.newCachedThreadPool();
  private volatile boolean closed;

  public SmbStreamProxy(SourceOpener opener) throws IOException {
    this.opener = opener;
    this.token = UUID.randomUUID().toString().replace("-", "");
    this.server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
    Thread acceptThread = new Thread(this::acceptLoop, "mpvtv-smb-proxy");
    acceptThread.setDaemon(true);
    acceptThread.start();
  }

  public static synchronized SmbStreamProxy startForShare(
      final NetworkShareStore.Share share, final String shareName) throws IOException {
    stopActive();
    SourceOpener opener = new SourceOpener() {
      @Override public StreamSource open(final String smbPath) throws IOException {
        final Smb2Client client = Smb2Client.connect(share);
        try {
          final int treeId = client.connectTree(shareName);
          final Smb2Client.FileHandle handle = client.openFile(treeId, smbPath);
          return new StreamSource() {
            @Override public long length() { return handle.length; }
            @Override public int read(long offset, byte[] buffer, int off, int len) throws IOException {
              return handle.read(offset, buffer, off, len);
            }
            @Override public void close() {
              handle.close();
              client.disconnectTree(treeId);
              client.close();
            }
          };
        } catch (IOException | RuntimeException ex) {
          client.close();
          throw ex;
        }
      }
    };
    active = new SmbStreamProxy(opener);
    return active;
  }

  public static synchronized void stopActive() {
    if (active != null) {
      active.close();
      active = null;
    }
  }

  public synchronized String register(String key, String displayName) {
    String safeName = (displayName == null || displayName.trim().isEmpty())
        ? "stream.bin" : displayName.replaceAll("[\\\\/\\p{Cntrl}]", "_");
    String encoded;
    try { encoded = URLEncoder.encode(safeName, "UTF-8").replace("+", "%20"); }
    catch (Exception ignored) { encoded = "stream.bin"; }
    String prefix = "/" + token + "/" + registeredKeys.size() + "/";
    String route = prefix + encoded;
    registeredKeys.put(route, key);
    registeredPrefixes.put(prefix, key);
    return "http://127.0.0.1:" + server.getLocalPort() + route;
  }

  private void acceptLoop() {
    while (!closed) {
      try {
        final Socket client = server.accept();
        client.setTcpNoDelay(true);
        client.setSoTimeout(30000);
        workers.execute(() -> handleClient(client));
      } catch (IOException ignored) {
        if (closed) break;
      }
    }
  }

  private void handleClient(Socket socket) {
    StreamSource source = null;
    try {
      BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
      OutputStream out = socket.getOutputStream();
      String reqLine = readLine(in);
      if (reqLine == null || reqLine.isEmpty()) return;
      String[] parts = reqLine.split(" ");
      if (parts.length < 2) return;
      String method = parts[0].toUpperCase(Locale.US);
      String rawTarget = parts[1];
      int q = rawTarget.indexOf('?');
      String route = q >= 0 ? rawTarget.substring(0, q) : rawTarget;
      String rangeHeader = null;
      String line;
      while ((line = readLine(in)) != null && !line.isEmpty()) {
        int colon = line.indexOf(':');
        if (colon > 0 && "range".equalsIgnoreCase(line.substring(0, colon).trim())) {
          rangeHeader = line.substring(colon + 1).trim();
        }
      }
      if (!"GET".equals(method) && !"HEAD".equals(method)) {
        writeSimple(out, 405, "Method Not Allowed");
        return;
      }
      String key;
      synchronized (this) {
        key = registeredKeys.get(route);
        if (key == null) {
          try { key = registeredKeys.get(URLDecoder.decode(route, "UTF-8")); }
          catch (Exception ignored) { }
        }
        if (key == null) {
          for (Map.Entry<String, String> entry : registeredPrefixes.entrySet()) {
            if (route.startsWith(entry.getKey())) {
              key = entry.getValue();
              break;
            }
          }
        }
      }
      if (key == null) {
        writeSimple(out, 404, "Not Found");
        return;
      }
      source = opener.open(key);
      long totalLen = source.length();
      long start = 0L;
      long end = totalLen > 0 ? totalLen - 1 : -1L;
      boolean partial = false;
      if (rangeHeader != null && rangeHeader.toLowerCase(Locale.US).startsWith("bytes=") && totalLen > 0) {
        String spec = rangeHeader.substring(6).trim();
        int comma = spec.indexOf(',');
        if (comma >= 0) spec = spec.substring(0, comma).trim();
        int dash = spec.indexOf('-');
        if (dash >= 0) {
          String sStr = spec.substring(0, dash).trim();
          String eStr = spec.substring(dash + 1).trim();
          if (sStr.isEmpty() && !eStr.isEmpty()) {
            long suffix = Long.parseLong(eStr);
            start = Math.max(0L, totalLen - suffix);
            end = totalLen - 1;
            partial = true;
          } else if (!sStr.isEmpty()) {
            start = Long.parseLong(sStr);
            end = eStr.isEmpty() ? totalLen - 1 : Math.min(totalLen - 1, Long.parseLong(eStr));
            partial = true;
          }
        }
      }
      if (partial && (start < 0 || start >= totalLen || end < start)) {
        out.write(("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + totalLen
            + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        return;
      }
      long contentLen = totalLen > 0 ? (end - start + 1) : 0L;
      StringBuilder hdr = new StringBuilder();
      hdr.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
      hdr.append("Accept-Ranges: bytes\r\n");
      hdr.append("Content-Type: application/octet-stream\r\n");
      hdr.append("Content-Length: ").append(contentLen).append("\r\n");
      if (partial) {
        hdr.append("Content-Range: bytes ").append(start).append('-').append(end)
            .append('/').append(totalLen).append("\r\n");
      }
      hdr.append("Connection: close\r\n\r\n");
      out.write(hdr.toString().getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      if ("HEAD".equals(method) || contentLen == 0L) return;

      byte[] buf = new byte[256 * 1024];
      long pos = start;
      long remaining = contentLen;
      while (!closed && remaining > 0) {
        int want = (int) Math.min(buf.length, remaining);
        int read = source.read(pos, buf, 0, want);
        if (read <= 0) break;
        out.write(buf, 0, read);
        pos += read;
        remaining -= read;
      }
      out.flush();
    } catch (Exception ignored) {
    } finally {
      if (source != null) source.close();
      try { socket.close(); } catch (IOException ignored) { }
    }
  }

  private static void writeSimple(OutputStream out, int code, String reason) throws IOException {
    out.write(("HTTP/1.1 " + code + " " + reason + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        .getBytes(StandardCharsets.ISO_8859_1));
    out.flush();
  }

  private static String readLine(InputStream in) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    int b;
    while ((b = in.read()) != -1) {
      if (b == '\n') break;
      if (b != '\r') buf.write(b);
      if (buf.size() > 8192) throw new IOException("Request header too long");
    }
    if (b == -1 && buf.size() == 0) return null;
    return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
  }

  @Override public void close() {
    closed = true;
    try { server.close(); } catch (IOException ignored) { }
    workers.shutdownNow();
  }
}
