// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.player;

import java.io.BufferedInputStream;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import io.github.kvelzer.mpvtv.core.NetworkShareStore;
import io.github.kvelzer.mpvtv.core.Smb2Client;

/**
 * Loopback-only HTTP/1.1 Range streaming proxy backed by Smb2Client.
 * Allows libmpv to stream 4K MKV/MP4 files and sibling subtitles over SMB2/SMB3
 * with full RAM/disk demuxer caching and instant 64-bit byte-range seeking.
 */
public final class SmbStreamProxy implements Closeable {
  private static final int MAX_WORKERS = 8;
  private static final int TRANSFER_BUFFER_SIZE = 256 * 1024;
  private static final int SMALL_BUFFER_THRESHOLD = 32 * 1024;
  private static final int MAX_POOLED_BUFFERS = 2;
  private static final int MAX_IDLE_SMB_SESSIONS = 2;
  private static final long DEFAULT_IDLE_SMB_TTL_MS = 20_000L;

  private static SmbStreamProxy active;

  public interface StreamSource {
    long length() throws IOException;
    int read(long offset, byte[] buffer, int off, int len) throws IOException;
    void close();
  }

  /** Optional extension for sources that can unblock in-flight I/O without network traffic. */
  public interface AbortableStreamSource extends StreamSource {
    void abort();
  }

  public interface SourceOpener {
    StreamSource open(String key) throws IOException;
  }

  private final ServerSocket server;
  private final String token;
  private final SourceOpener opener;
  private final Runnable onCloseHook;
  private final Map<String, String> registeredKeys = new LinkedHashMap<>();
  private final Map<String, String> registeredPrefixes = new LinkedHashMap<>();
  private final ThreadPoolExecutor workers;
  private final Object activeLock = new Object();
  private final Set<Socket> activeSockets = new HashSet<>();
  private final Set<StreamSource> activeSources = new HashSet<>();
  private final Object bufferPoolLock = new Object();
  private final ArrayDeque<byte[]> bufferPool = new ArrayDeque<>(MAX_POOLED_BUFFERS);
  private volatile boolean closed;

  public SmbStreamProxy(SourceOpener opener) throws IOException {
    this(opener, null);
  }

  private SmbStreamProxy(SourceOpener opener, Runnable onCloseHook) throws IOException {
    this.opener = opener;
    this.onCloseHook = onCloseHook;
    this.token = UUID.randomUUID().toString().replace("-", "");
    this.server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
    final AtomicInteger workerSeq = new AtomicInteger(1);
    ThreadFactory tf = new ThreadFactory() {
      @Override public Thread newThread(Runnable r) {
        Thread t = new Thread(r, "mpvtv-smb-worker-" + workerSeq.getAndIncrement());
        t.setDaemon(true);
        return t;
      }
    };
    this.workers = new ThreadPoolExecutor(
        2, MAX_WORKERS, 30L, TimeUnit.SECONDS, new SynchronousQueue<Runnable>(), tf);
    this.workers.allowCoreThreadTimeOut(true);
    Thread acceptThread = new Thread(this::acceptLoop, "mpvtv-smb-proxy");
    acceptThread.setDaemon(true);
    acceptThread.start();
  }

  /**
   * Scoped, bounded idle SMB2/3 session pool bound exclusively to a single SmbStreamProxy
   * (one share + one credential set). Never shared globally across shares or proxies.
   * Each active HTTP request owns its own Smb2Client and opens/closes a fresh FileHandle per
   * request to preserve file freshness and prevent serializing new seeks behind obsolete reads.
   */
  private static final class ShareSessionPool implements SourceOpener, Closeable {
    private static final class IdleSession {
      final Smb2Client client;
      final int treeId;
      final long parkedAtNs;

      IdleSession(Smb2Client client, int treeId, long parkedAtNs) {
        this.client = client;
        this.treeId = treeId;
        this.parkedAtNs = parkedAtNs;
      }
    }

    private final NetworkShareStore.Share share;
    private final String shareName;
    private final long idleTtlNs;
    private final Object lock = new Object();
    private final ArrayDeque<IdleSession> idle = new ArrayDeque<>(MAX_IDLE_SMB_SESSIONS);
    private final Set<Smb2Client> activeClients = new HashSet<>();
    private final Set<Smb2Client.CancelToken> pendingConnects = new HashSet<>();
    private Thread reaperThread;
    private volatile boolean closed;

    ShareSessionPool(NetworkShareStore.Share share, String shareName, long idleTtlMs) {
      this.share = share;
      this.shareName = shareName;
      this.idleTtlNs = Math.max(0L, idleTtlMs) * 1_000_000L;
    }

    @Override public StreamSource open(String smbPath) throws IOException {
      if (closed) throw new IOException("SMB proxy closed");

      // 1. Try a fresh, untainted idle session for this exact share (LIFO).
      IdleSession reused = pollIdle();
      if (reused != null) {
        if (!registerActive(reused.client)) {
          reused.client.abort();
          throw new IOException("SMB proxy closed");
        }
        try {
          Smb2Client.FileHandle handle = reused.client.openFile(reused.treeId, smbPath);
          return wrapSource(reused.client, reused.treeId, handle);
        } catch (IOException | RuntimeException ex) {
          unregisterActive(reused.client);
          if (!reused.client.isTainted() && !closed) {
            // Transport is healthy (e.g. file-not-found / access-denied); return session and fail fast.
            parkOrAbort(reused.client, reused.treeId);
            throw ex;
          }
          // Idle socket or session expired before any HTTP bytes were sent: discard and retry ONCE fresh.
          reused.client.abort();
          if (closed) throw ex;
        }
      }

      // 2. Open a fresh SMB connection + tree + file handle (no waiting on other in-flight reads).
      return openFresh(smbPath);
    }

    private StreamSource openFresh(String smbPath) throws IOException {
      if (closed) throw new IOException("SMB proxy closed");
      Smb2Client.CancelToken ct = new Smb2Client.CancelToken();
      synchronized (lock) {
        if (closed) throw new IOException("SMB proxy closed");
        pendingConnects.add(ct);
      }
      Smb2Client client;
      try {
        client = Smb2Client.connect(share, ct);
      } finally {
        synchronized (lock) {
          pendingConnects.remove(ct);
        }
      }
      if (!registerActive(client)) {
        client.abort();
        throw new IOException("SMB proxy closed");
      }
      try {
        int treeId = client.connectTree(shareName);
        Smb2Client.FileHandle handle = client.openFile(treeId, smbPath);
        return wrapSource(client, treeId, handle);
      } catch (IOException | RuntimeException ex) {
        unregisterActive(client);
        client.abort();
        throw ex;
      }
    }

    private StreamSource wrapSource(final Smb2Client client, final int treeId,
                                    final Smb2Client.FileHandle handle) {
      return new AbortableStreamSource() {
        private boolean released;

        @Override public long length() {
          return handle.length;
        }

        @Override public int read(long offset, byte[] buffer, int off, int len) throws IOException {
          return handle.read(offset, buffer, off, len);
        }

        @Override public void abort() {
          client.abort();
        }

        @Override public void close() {
          if (released) return;
          released = true;
          boolean handleOk = false;
          if (!closed && !client.isTainted()) {
            handleOk = handle.closeCleanly();
          }
          unregisterActive(client);
          if (handleOk && !closed && !client.isTainted()) {
            parkOrAbort(client, treeId);
          } else {
            client.abort();
          }
        }
      };
    }

    private IdleSession pollIdle() {
      List<Smb2Client> stale = null;
      IdleSession picked = null;
      long now = System.nanoTime();
      synchronized (lock) {
        // Sweep any expired/tainted tail entries first so buried idle sessions never survive.
        while (!idle.isEmpty()) {
          IdleSession oldest = idle.peekLast();
          if (closed || oldest.client.isTainted() || (now - oldest.parkedAtNs) >= idleTtlNs) {
            idle.pollLast();
            if (stale == null) stale = new ArrayList<>();
            stale.add(oldest.client);
          } else {
            break;
          }
        }
        while (!idle.isEmpty()) {
          IdleSession candidate = idle.pollFirst();
          if (closed || candidate.client.isTainted() || (now - candidate.parkedAtNs) >= idleTtlNs) {
            if (stale == null) stale = new ArrayList<>();
            stale.add(candidate.client);
          } else {
            picked = candidate;
            break;
          }
        }
      }
      if (stale != null) {
        for (Smb2Client c : stale) c.abort();
      }
      return picked;
    }

    private boolean registerActive(Smb2Client client) {
      synchronized (lock) {
        if (closed) return false;
        activeClients.add(client);
        return true;
      }
    }

    private void unregisterActive(Smb2Client client) {
      synchronized (lock) {
        activeClients.remove(client);
      }
    }

    private void parkOrAbort(Smb2Client client, int treeId) {
      boolean parked = false;
      List<Smb2Client> expired = null;
      long now = System.nanoTime();
      synchronized (lock) {
        // Sweep expired tail entries before checking capacity.
        while (!idle.isEmpty()) {
          IdleSession oldest = idle.peekLast();
          if (closed || oldest.client.isTainted() || (now - oldest.parkedAtNs) >= idleTtlNs) {
            idle.pollLast();
            if (expired == null) expired = new ArrayList<>();
            expired.add(oldest.client);
          } else {
            break;
          }
        }
        if (!closed && idleTtlNs > 0L && !client.isTainted() && idle.size() < MAX_IDLE_SMB_SESSIONS) {
          idle.addFirst(new IdleSession(client, treeId, now));
          parked = true;
          ensureReaperLocked();
        }
      }
      if (expired != null) {
        for (Smb2Client c : expired) c.abort();
      }
      if (!parked) client.abort();
    }

    /** Start a single self-exiting daemon reaper while idle sessions exist (zero retained threads when empty). */
    private void ensureReaperLocked() {
      if (reaperThread != null || closed || idleTtlNs <= 0L) return;
      Thread t = new Thread(new Runnable() {
        @Override public void run() {
          reaperLoop();
        }
      }, "mpvtv-smb-reaper");
      t.setDaemon(true);
      reaperThread = t;
      t.start();
    }

    private void reaperLoop() {
      while (true) {
        List<Smb2Client> expired = null;
        synchronized (lock) {
          if (reaperThread != Thread.currentThread()) return;
          if (closed || idle.isEmpty()) {
            reaperThread = null;
            return;
          }
          long now = System.nanoTime();
          while (!idle.isEmpty()) {
            IdleSession oldest = idle.peekLast();
            if (oldest.client.isTainted() || (now - oldest.parkedAtNs) >= idleTtlNs) {
              idle.pollLast();
              if (expired == null) expired = new ArrayList<>();
              expired.add(oldest.client);
            } else {
              break;
            }
          }
          if (expired == null) {
            IdleSession oldest = idle.peekLast();
            long waitNs = idleTtlNs - (now - oldest.parkedAtNs);
            if (waitNs > 0L) {
              long waitMs = waitNs / 1_000_000L;
              int remNs = (int) (waitNs % 1_000_000L);
              try {
                lock.wait(waitMs, remNs);
              } catch (InterruptedException ignored) {
                if (closed) {
                  reaperThread = null;
                  return;
                }
              }
            }
            continue;
          }
        }
        for (Smb2Client c : expired) c.abort();
      }
    }

    /** Non-blocking teardown safe on any thread (including UI thread): zero network writes. */
    @Override public void close() {
      closed = true;
      List<Smb2Client.CancelToken> cancels;
      List<Smb2Client> toAbort = new ArrayList<>();
      synchronized (lock) {
        cancels = new ArrayList<>(pendingConnects);
        pendingConnects.clear();
        toAbort.addAll(activeClients);
        activeClients.clear();
        while (!idle.isEmpty()) {
          toAbort.add(idle.pollFirst().client);
        }
        lock.notifyAll();
      }
      for (Smb2Client.CancelToken ct : cancels) ct.cancel();
      for (Smb2Client c : toAbort) c.abort();
    }
  }

  /** Guard checked atomically under SmbStreamProxy.class before replacing any live proxy. */
  public interface LaunchGuard {
    boolean isCurrent();
  }

  public static synchronized SmbStreamProxy startForShare(
      final NetworkShareStore.Share share, final String shareName) throws IOException {
    return startForShareIfCurrent(share, shareName, null);
  }

  /**
   * Atomically verify guard before creating and again before replacing any live proxy,
   * preventing a superseded worker from closing or displacing a newer live proxy.
   * Returns null if guard is no longer current.
   */
  public static synchronized SmbStreamProxy startForShareIfCurrent(
      final NetworkShareStore.Share share, final String shareName, LaunchGuard guard) throws IOException {
    if (guard != null && !guard.isCurrent()) return null;
    SmbStreamProxy created = createForShare(share, shareName, DEFAULT_IDLE_SMB_TTL_MS);
    if (guard != null && !guard.isCurrent()) {
      created.close();
      return null;
    }
    stopActive();
    active = created;
    return active;
  }

  /** Create a share-backed proxy with an explicit idle-session TTL (used by startForShare and host tests). */
  public static SmbStreamProxy createForShare(
      final NetworkShareStore.Share share, final String shareName, long idleTtlMs) throws IOException {
    final ShareSessionPool pool = new ShareSessionPool(share, shareName, idleTtlMs);
    return new SmbStreamProxy(pool, new Runnable() {
      @Override public void run() {
        pool.close();
      }
    });
  }

  public static synchronized void stopActive() {
    if (active != null) {
      active.close();
      active = null;
    }
  }

  /** Stop the active proxy only if it is the exact given instance. */
  public static synchronized void stopIfActive(SmbStreamProxy target) {
    if (target != null && active == target) {
      active.close();
      active = null;
    }
  }

  /** Stop the active proxy only if the given loopback URL belongs to its unique port and session token. */
  public static synchronized void stopIfMatches(String url) {
    if (active != null && matchesProxyToken(url, active.server.getLocalPort(), active.token)) {
      active.close();
      active = null;
    }
  }

  /** True if an active global share proxy currently owns the given loopback URL token. */
  public static synchronized boolean hasActiveProxyForUrl(String url) {
    return active != null && !active.closed
        && matchesProxyToken(url, active.server.getLocalPort(), active.token);
  }

  /** True if two loopback proxy URLs refer to the same local proxy port and unique session token. */
  public static boolean sameProxyToken(String urlA, String urlB) {
    String tokA = extractLoopbackToken(urlA);
    return tokA != null && tokA.equals(extractLoopbackToken(urlB));
  }

  private static boolean matchesProxyToken(String url, int port, String token) {
    String extracted = extractLoopbackToken(url);
    return extracted != null && extracted.equals(port + "/" + token);
  }

  private static String extractLoopbackToken(String url) {
    if (url == null || !url.startsWith("http://127.0.0.1:")) return null;
    int firstSlash = url.indexOf('/', "http://127.0.0.1:".length());
    if (firstSlash <= "http://127.0.0.1:".length()) return null;
    int secondSlash = url.indexOf('/', firstSlash + 1);
    if (secondSlash <= firstSlash + 1) return null;
    return url.substring("http://127.0.0.1:".length(), secondSlash);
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
      Socket client = null;
      try {
        client = server.accept();
        client.setTcpNoDelay(true);
        client.setSoTimeout(30000);
        synchronized (activeLock) {
          if (closed) {
            closeQuietly(client);
            break;
          }
          activeSockets.add(client);
        }
        final Socket accepted = client;
        try {
          workers.execute(new Runnable() {
            @Override public void run() {
              handleClient(accepted);
            }
          });
        } catch (RejectedExecutionException rejected) {
          synchronized (activeLock) {
            activeSockets.remove(accepted);
          }
          try {
            accepted.setSoTimeout(500);
            writeSimple(accepted.getOutputStream(), 503, "Service Unavailable");
          } catch (IOException ignored) { }
          closeQuietly(accepted);
        }
      } catch (IOException ignored) {
        if (client != null) {
          synchronized (activeLock) { activeSockets.remove(client); }
          closeQuietly(client);
        }
        if (closed) break;
      }
    }
  }

  private void handleClient(Socket socket) {
    StreamSource source = null;
    byte[] pooledBuf = null;
    boolean headersSent = false;
    OutputStream out = null;
    try {
      BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), 4096);
      out = socket.getOutputStream();
      StringBuilder lineBuf = new StringBuilder(128);
      String reqLine = readLine(in, lineBuf);
      if (reqLine == null || reqLine.isEmpty()) return;
      String[] parts = reqLine.split(" ");
      if (parts.length < 2) return;
      String method = parts[0].toUpperCase(Locale.US);
      String rawTarget = parts[1];
      int q = rawTarget.indexOf('?');
      String route = q >= 0 ? rawTarget.substring(0, q) : rawTarget;
      String rangeHeader = null;
      String line;
      while ((line = readLine(in, lineBuf)) != null && !line.isEmpty()) {
        int colon = line.indexOf(':');
        if (colon > 0 && "range".equalsIgnoreCase(line.substring(0, colon).trim())) {
          rangeHeader = line.substring(colon + 1).trim();
        }
      }
      if (!"GET".equals(method) && !"HEAD".equals(method)) {
        headersSent = true;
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
        headersSent = true;
        writeSimple(out, 404, "Not Found");
        return;
      }
      if (closed) return;
      source = opener.open(key);
      boolean abortNow = false;
      synchronized (activeLock) {
        if (closed) {
          abortNow = true;
        } else {
          activeSources.add(source);
        }
      }
      if (abortNow) {
        abortSource(source);
        return;
      }
      long totalLen = source.length();
      long start = 0L;
      long end = totalLen > 0 ? totalLen - 1 : -1L;
      boolean partial = false;
      boolean invalidRange = false;
      if (rangeHeader != null && rangeHeader.toLowerCase(Locale.US).startsWith("bytes=") && totalLen > 0) {
        String spec = rangeHeader.substring(6).trim();
        int comma = spec.indexOf(',');
        if (comma >= 0) spec = spec.substring(0, comma).trim();
        int dash = spec.indexOf('-');
        if (dash >= 0) {
          String sStr = spec.substring(0, dash).trim();
          String eStr = spec.substring(dash + 1).trim();
          try {
            if (sStr.isEmpty() && !eStr.isEmpty()) {
              long suffix = Long.parseLong(eStr);
              if (suffix <= 0L) {
                invalidRange = true;
              } else {
                start = Math.max(0L, totalLen - suffix);
                end = totalLen - 1;
              }
              partial = true;
            } else if (!sStr.isEmpty()) {
              start = Long.parseLong(sStr);
              end = eStr.isEmpty() ? totalLen - 1 : Math.min(totalLen - 1, Long.parseLong(eStr));
              partial = true;
            }
          } catch (NumberFormatException nfe) {
            invalidRange = true;
            partial = true;
          }
        } else {
          invalidRange = true;
          partial = true;
        }
      }
      if (partial && (invalidRange || start < 0 || start >= totalLen || end < start)) {
        headersSent = true;
        out.write(("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + totalLen
            + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        return;
      }
      long contentLen = totalLen > 0 ? (end - start + 1) : 0L;
      StringBuilder hdr = new StringBuilder(192);
      hdr.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
      hdr.append("Accept-Ranges: bytes\r\n");
      hdr.append("Content-Type: application/octet-stream\r\n");
      hdr.append("Content-Length: ").append(contentLen).append("\r\n");
      if (partial) {
        hdr.append("Content-Range: bytes ").append(start).append('-').append(end)
            .append('/').append(totalLen).append("\r\n");
      }
      hdr.append("Connection: close\r\n\r\n");
      headersSent = true;
      out.write(hdr.toString().getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      if ("HEAD".equals(method) || contentLen == 0L) return;

      byte[] buf;
      if (contentLen <= SMALL_BUFFER_THRESHOLD) {
        buf = new byte[(int) contentLen];
      } else {
        pooledBuf = acquireTransferBuffer();
        buf = pooledBuf;
      }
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
      if (!headersSent && !closed && out != null) {
        try { writeSimple(out, 502, "Bad Gateway"); } catch (IOException ignored2) { }
      }
    } finally {
      if (pooledBuf != null) releaseTransferBuffer(pooledBuf);
      // Close loopback HTTP socket before SMB CMD_CLOSE so HTTP clients see prompt EOF even if SMB close stalls.
      synchronized (activeLock) {
        activeSockets.remove(socket);
      }
      closeQuietly(socket);
      if (source != null) {
        synchronized (activeLock) {
          activeSources.remove(source);
        }
        source.close();
      }
    }
  }

  private byte[] acquireTransferBuffer() {
    synchronized (bufferPoolLock) {
      byte[] buf = bufferPool.pollFirst();
      if (buf != null) return buf;
    }
    return new byte[TRANSFER_BUFFER_SIZE];
  }

  private void releaseTransferBuffer(byte[] buf) {
    if (buf == null || buf.length != TRANSFER_BUFFER_SIZE || closed) return;
    synchronized (bufferPoolLock) {
      if (!closed && bufferPool.size() < MAX_POOLED_BUFFERS) {
        bufferPool.addFirst(buf);
      }
    }
  }

  private static void abortSource(StreamSource source) {
    if (source instanceof AbortableStreamSource) {
      ((AbortableStreamSource) source).abort();
    }
  }

  private static void closeQuietly(Socket socket) {
    if (socket != null) {
      try { socket.close(); } catch (IOException ignored) { }
    }
  }

  private static void writeSimple(OutputStream out, int code, String reason) throws IOException {
    out.write(("HTTP/1.1 " + code + " " + reason + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        .getBytes(StandardCharsets.ISO_8859_1));
    out.flush();
  }

  private static String readLine(InputStream in, StringBuilder sb) throws IOException {
    sb.setLength(0);
    int b;
    while ((b = in.read()) != -1) {
      if (b == '\n') break;
      if (b != '\r') sb.append((char) b);
      if (sb.length() > 8192) throw new IOException("Request header too long");
    }
    if (b == -1 && sb.length() == 0) return null;
    return sb.toString();
  }

  /**
   * Immediately tear down listener, active HTTP sockets, active SMB reads, and idle sessions
   * without performing blocking network I/O on the calling thread.
   */
  @Override public void close() {
    closed = true;
    try { server.close(); } catch (IOException ignored) { }
    if (onCloseHook != null) {
      try { onCloseHook.run(); } catch (RuntimeException ignored) { }
    }
    List<StreamSource> sourcesToAbort;
    List<Socket> socketsToClose;
    synchronized (activeLock) {
      sourcesToAbort = new ArrayList<>(activeSources);
      activeSources.clear();
      socketsToClose = new ArrayList<>(activeSockets);
      activeSockets.clear();
    }
    for (StreamSource src : sourcesToAbort) abortSource(src);
    for (Socket s : socketsToClose) closeQuietly(s);
    synchronized (bufferPoolLock) {
      bufferPool.clear();
    }
    workers.shutdownNow();
  }
}
