// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

import io.github.kvelzer.mpvtv.core.Cancellation;
import io.github.kvelzer.mpvtv.core.NetworkBrowseCoordinator;
import io.github.kvelzer.mpvtv.core.NetworkShareStore;
import io.github.kvelzer.mpvtv.core.RemoteSubtitle;
import io.github.kvelzer.mpvtv.core.WebDavClient;
import io.github.kvelzer.mpvtv.player.CertificateBundle;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

/**
 * Repeatable host regression tests for HTTP/WebDAV transport, streaming XML parsing,
 * redirects & credential origin scoping, live loopback TLS hostname verification,
 * prompt socket cancellation, RemoteSubtitle redirect/size safety, and CertificateBundle.
 */
public final class HttpWebDavHostTest {
  private static int passed = 0;

  private static void check(boolean cond, String msg) {
    if (!cond) throw new AssertionError("FAIL: " + msg);
    passed++;
  }

  private static final String SAMPLE_XML =
      "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
      + "<!-- WebDAV listing comment with <d:response><d:href>/fake/</d:href></d:response> -->\n"
      + "<D:multistatus xmlns:D=\"DAV:\">\n"
      + "  <D:response>\n"
      + "    <D:href>/dav/</D:href>\n"
      + "    <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat>\n"
      + "  </D:response>\n"
      + "  <D:response data-note=\"a>b\">\n"
      + "    <D:href>/dav/Anime%20Folder/</D:href>\n"
      + "    <D:propstat><D:prop><D:resourcetype><D:collection /></D:resourcetype>"
      + "    <D:displayname><![CDATA[Anime <HD> & More]]></D:displayname></D:prop></D:propstat>\n"
      + "  </D:response>\n"
      + "  <response>\n"
      + "    <href>/dav/Episode%2001.mkv</href>\n"
      + "    <propstat><prop><resourcetype/><getcontentlength>5368709120</getcontentlength>"
      + "    <displayname>Episode &#35;1 &#x26; Extras.mkv</displayname></prop></propstat>\n"
      + "  </response>\n"
      + "  <D:response>\n"
      + "    <D:href>file:///etc/passwd</D:href>\n"
      + "  </D:response>\n"
      + "  <D:response>\n"
      + "    <D:href>http://downgrade.example/movie.mkv</D:href>\n"
      + "  </D:response>\n"
      + "</D:multistatus>\n";

  private static String readHttpRequest(Socket s) throws IOException {
    InputStream in = s.getInputStream();
    byte[] buf = new byte[8192];
    int total = 0;
    while (total < buf.length) {
      int r = in.read(buf, total, buf.length - total);
      if (r <= 0) break;
      total += r;
      String text = new String(buf, 0, total, StandardCharsets.ISO_8859_1);
      int headerEnd = text.indexOf("\r\n\r\n");
      if (headerEnd >= 0) {
        if (text.startsWith("GET ") || text.contains("</d:propfind>")) break;
      }
    }
    return new String(buf, 0, total, StandardCharsets.ISO_8859_1);
  }

  private static SSLContext loadSslContext(File p12) throws Exception {
    KeyStore ks = KeyStore.getInstance("PKCS12");
    try (FileInputStream fis = new FileInputStream(p12)) {
      ks.load(fis, "testpass".toCharArray());
    }
    KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    kmf.init(ks, "testpass".toCharArray());
    TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    tmf.init(ks);
    SSLContext ctx = SSLContext.getInstance("TLS");
    ctx.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
    return ctx;
  }

  private static void testStreamingXmlParserAndOriginHeaders() throws Exception {
    URL httpsBase = new URL("https://nas.example:8443/dav/");
    List<WebDavClient.Entry> entries = WebDavClient.parsePropfindXml(httpsBase, SAMPLE_XML);
    check(entries.size() == 2, "Filtered self, comment, file://, and https->http downgrade; got " + entries.size());
    check(entries.get(0).directory && "Anime <HD> & More".equals(entries.get(0).name),
        "CDATA displayname & directory sorted first");
    check("https://nas.example:8443/dav/Anime%20Folder/".equals(entries.get(0).url),
        "Root-relative directory URL preserves origin & port");
    check(!entries.get(1).directory && "Episode #1 & Extras.mkv".equals(entries.get(1).name)
        && entries.get(1).size == 5368709120L,
        "Numeric & hex XML entities decoded and 64-bit size preserved");

    // Origin-scoped playbackHeaders
    NetworkShareStore.Share share = new NetworkShareStore.Share(
        "s1", "NAS", NetworkShareStore.PROTO_WEBDAV, "nas.example", 8443, "/dav/", "alice", "secret", "", true);
    String[] same = WebDavClient.playbackHeaders(share, "https://nas.example:8443/dav/Episode%2001.mkv");
    check(same != null && same.length == 2 && "Authorization".equals(same[0]) && same[1].startsWith("Basic "),
        "Same-origin WebDAV file receives Basic auth headers");
    check(WebDavClient.playbackHeaders(share, "https://evil.example:8443/dav/Episode%2001.mkv") == null,
        "Cross-host WebDAV URL receives NO credentials");
    check(WebDavClient.playbackHeaders(share, "http://nas.example:8443/dav/Episode%2001.mkv") == null,
        "Downgraded scheme WebDAV URL receives NO credentials");
    check(WebDavClient.playbackHeaders(share, "https://nas.example:9000/dav/Episode%2001.mkv") == null,
        "Cross-port WebDAV URL receives NO credentials");

    // Relative, absolute same-origin, and dot-segment href fallback paths
    String relXml = "<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\">"
        + "<d:response><d:href>Sub%20Dir/Movie.mkv</d:href></d:response>"
        + "<d:response><d:href>https://nas.example:8443/dav/Abs.mkv</d:href></d:response>"
        + "<d:response><d:href>sub/../DotResolved.mkv</d:href></d:response>"
        + "</d:multistatus>";
    List<WebDavClient.Entry> relEntries = WebDavClient.parsePropfindXml(httpsBase, relXml);
    check(relEntries.size() == 3, "Relative, absolute, and dot-segment hrefs parsed; got " + relEntries.size());
    check("https://nas.example:8443/dav/Abs.mkv".equals(relEntries.get(0).url)
        && "https://nas.example:8443/dav/DotResolved.mkv".equals(relEntries.get(1).url)
        && "https://nas.example:8443/dav/Sub%20Dir/Movie.mkv".equals(relEntries.get(2).url),
        "Fallback URL resolution matches exact expected URLs");
  }

  private static void testChunkedAnd100ContinueAndErrorGuards() throws Exception {
    byte[] xmlBytes = ("<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\">"
        + "<d:response><d:href>/dav/</d:href></d:response>"
        + "<d:response><d:href>/dav/Clip.mp4</d:href><d:propstat><d:prop><d:getcontentlength>1024</d:getcontentlength></d:prop></d:propstat></d:response>"
        + "</d:multistatus>").getBytes(StandardCharsets.UTF_8);

    // 1. 100 Continue + chunked body with chunk extension
    try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
      Thread srv = new Thread(() -> {
        try (Socket s = ss.accept()) {
          readHttpRequest(s);
          OutputStream out = s.getOutputStream();
          out.write("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 207 Multi-Status\r\nTransfer-Encoding: chunked\r\n\r\n"
              .getBytes(StandardCharsets.ISO_8859_1));
          int half = xmlBytes.length / 2;
          out.write((Integer.toHexString(half) + ";ext=1\r\n").getBytes(StandardCharsets.ISO_8859_1));
          out.write(xmlBytes, 0, half);
          out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
          out.write((Integer.toHexString(xmlBytes.length - half) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
          out.write(xmlBytes, half, xmlBytes.length - half);
          out.write("\r\n0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
          out.flush();
        } catch (IOException ignored) { }
      });
      srv.setDaemon(true);
      srv.start();
      List<WebDavClient.Entry> list = WebDavClient.list(
          "http://127.0.0.1:" + ss.getLocalPort() + "/dav/", "u", "p");
      check(list.size() == 1 && "Clip.mp4".equals(list.get(0).name) && list.get(0).size == 1024L,
          "100 Continue + chunked PROPFIND with chunk extension succeeded");
    }

    // 2. Truncated Content-Length MUST throw IOException (not silently return partial list)
    try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
      Thread srv = new Thread(() -> {
        try (Socket s = ss.accept()) {
          readHttpRequest(s);
          OutputStream out = s.getOutputStream();
          out.write(("HTTP/1.1 207 Multi-Status\r\nContent-Length: " + (xmlBytes.length + 500) + "\r\n\r\n")
              .getBytes(StandardCharsets.ISO_8859_1));
          out.write(xmlBytes);
          out.flush();
        } catch (IOException ignored) { }
      });
      srv.setDaemon(true);
      srv.start();
      boolean threw = false;
      try {
        WebDavClient.list("http://127.0.0.1:" + ss.getLocalPort() + "/dav/", "", "");
      } catch (IOException expected) {
        threw = expected.getMessage() != null && expected.getMessage().contains("EOF");
      }
      check(threw, "Truncated Content-Length rejected with EOF IOException");
    }

    // 3. Chunk-length integer overflow (0x7fffffff) MUST throw IOException, never OOM
    try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
      Thread srv = new Thread(() -> {
        try (Socket s = ss.accept()) {
          readHttpRequest(s);
          OutputStream out = s.getOutputStream();
          out.write("HTTP/1.1 207 Multi-Status\r\nTransfer-Encoding: chunked\r\n\r\n7fffffff\r\n"
              .getBytes(StandardCharsets.ISO_8859_1));
          out.flush();
        } catch (IOException ignored) { }
      });
      srv.setDaemon(true);
      srv.start();
      boolean threw = false;
      try {
        WebDavClient.list("http://127.0.0.1:" + ss.getLocalPort() + "/dav/", "", "");
      } catch (IOException expected) {
        threw = expected.getMessage() != null && expected.getMessage().contains("too large");
      }
      check(threw, "Chunk length 0x7fffffff rejected safely without OOM");
    }

    // 4. Excessive response headers (> 256) rejected
    try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
      Thread srv = new Thread(() -> {
        try (Socket s = ss.accept()) {
          readHttpRequest(s);
          OutputStream out = s.getOutputStream();
          StringBuilder sb = new StringBuilder("HTTP/1.1 207 Multi-Status\r\n");
          for (int i = 0; i < 300; i++) sb.append("X-Spam-").append(i).append(": v\r\n");
          sb.append("\r\n");
          out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
          out.flush();
        } catch (IOException ignored) { }
      });
      srv.setDaemon(true);
      srv.start();
      boolean threw = false;
      try {
        WebDavClient.list("http://127.0.0.1:" + ss.getLocalPort() + "/dav/", "", "");
      } catch (IOException expected) {
        threw = expected.getMessage() != null && expected.getMessage().contains("Too many");
      }
      check(threw, "Excessive response header count rejected");
    }
  }

  private static void testWebDavRedirectsAndOriginAuthScoping() throws Exception {
    final List<String> originReqs = Collections.synchronizedList(new ArrayList<>());
    final List<String> crossOriginReqs = Collections.synchronizedList(new ArrayList<>());
    byte[] xmlBytes = ("<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\">"
        + "<d:response><d:href>/final/</d:href></d:response>"
        + "<d:response><d:href>/final/Video.mkv</d:href></d:response>"
        + "</d:multistatus>").getBytes(StandardCharsets.UTF_8);

    try (ServerSocket s1 = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
         ServerSocket s2 = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
      int p1 = s1.getLocalPort();
      int p2 = s2.getLocalPort();
      Thread t1 = new Thread(() -> {
        for (int i = 0; i < 2; i++) {
          try (Socket s = s1.accept()) {
            String req = readHttpRequest(s);
            originReqs.add(req);
            OutputStream out = s.getOutputStream();
            if (req.startsWith("PROPFIND /start/")) {
              // Same-origin 301 redirect
              out.write("HTTP/1.1 301 Moved Permanently\r\nLocation: /step2/\r\nContent-Length: 0\r\n\r\n"
                  .getBytes(StandardCharsets.ISO_8859_1));
            } else {
              // Cross-origin (different port) 307 redirect
              out.write(("HTTP/1.1 307 Temporary Redirect\r\nLocation: http://127.0.0.1:" + p2 + "/final/\r\nContent-Length: 0\r\n\r\n")
                  .getBytes(StandardCharsets.ISO_8859_1));
            }
            out.flush();
          } catch (IOException ignored) { }
        }
      });
      Thread t2 = new Thread(() -> {
        try (Socket s = s2.accept()) {
          String req = readHttpRequest(s);
          crossOriginReqs.add(req);
          OutputStream out = s.getOutputStream();
          out.write(("HTTP/1.1 207 Multi-Status\r\nContent-Length: " + xmlBytes.length + "\r\n\r\n")
              .getBytes(StandardCharsets.ISO_8859_1));
          out.write(xmlBytes);
          out.flush();
        } catch (IOException ignored) { }
      });
      t1.setDaemon(true); t2.setDaemon(true);
      t1.start(); t2.start();

      List<WebDavClient.Entry> entries = WebDavClient.list(
          "http://127.0.0.1:" + p1 + "/start/", "alice", "secret");
      check(entries.size() == 1 && "Video.mkv".equals(entries.get(0).name),
          "Redirect chain (301 same-origin -> 307 cross-origin) resolved final listing");
      check(originReqs.size() == 2 && originReqs.get(0).contains("Authorization: Basic ")
          && originReqs.get(1).contains("Authorization: Basic "),
          "Same-origin redirect preserved Authorization header");
      check(crossOriginReqs.size() == 1 && !crossOriginReqs.get(0).contains("Authorization:"),
          "Cross-origin redirect STRIPPED Authorization header");
    }

    // Redirect loop limit (> 4 redirects) and missing Location and 401/500 error mapping
    try (ServerSocket ss = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
      Thread srv = new Thread(() -> {
        for (int i = 0; i < 8; i++) {
          try (Socket s = ss.accept()) {
            String req = readHttpRequest(s);
            OutputStream out = s.getOutputStream();
            if (req.startsWith("PROPFIND /loop")) {
              out.write("HTTP/1.1 302 Found\r\nLocation: /loop\r\nContent-Length: 0\r\n\r\n"
                  .getBytes(StandardCharsets.ISO_8859_1));
            } else if (req.startsWith("PROPFIND /noloc")) {
              out.write("HTTP/1.1 302 Found\r\nContent-Length: 0\r\n\r\n"
                  .getBytes(StandardCharsets.ISO_8859_1));
            } else if (req.startsWith("PROPFIND /auth")) {
              out.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n"
                  .getBytes(StandardCharsets.ISO_8859_1));
            } else {
              out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\n\r\n"
                  .getBytes(StandardCharsets.ISO_8859_1));
            }
            out.flush();
          } catch (IOException ignored) { }
        }
      });
      srv.setDaemon(true);
      srv.start();
      int port = ss.getLocalPort();
      boolean loopThrew = false;
      try { WebDavClient.list("http://127.0.0.1:" + port + "/loop", "", ""); }
      catch (IOException ex) { loopThrew = ex.getMessage() != null && ex.getMessage().contains("Too many WebDAV redirects"); }
      check(loopThrew, "Infinite WebDAV redirect loop capped cleanly");

      boolean noLocThrew = false;
      try { WebDavClient.list("http://127.0.0.1:" + port + "/noloc", "", ""); }
      catch (IOException ex) { noLocThrew = ex.getMessage() != null && ex.getMessage().contains("missing Location"); }
      check(noLocThrew, "WebDAV redirect missing Location rejected");

      boolean authThrew = false;
      try { WebDavClient.list("http://127.0.0.1:" + port + "/auth", "u", "bad"); }
      catch (IOException ex) { authThrew = ex.getMessage() != null && ex.getMessage().contains("authentication failed"); }
      check(authThrew, "WebDAV HTTP 401 mapped cleanly");

      boolean errThrew = false;
      try { WebDavClient.list("http://127.0.0.1:" + port + "/err", "", ""); }
      catch (IOException ex) { errThrew = ex.getMessage() != null && ex.getMessage().contains("HTTP 503"); }
      check(errThrew, "WebDAV HTTP 503 mapped cleanly");
    }
  }

  private static void testWebDavPromptCancellation() throws Exception {
    CountDownLatch serverReceived = new CountDownLatch(1);
    CountDownLatch releaseServer = new CountDownLatch(1);
    try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
      Thread srv = new Thread(() -> {
        try (Socket s = ss.accept()) {
          readHttpRequest(s);
          serverReceived.countDown();
          releaseServer.await(3, TimeUnit.SECONDS);
        } catch (Exception ignored) { }
      });
      srv.setDaemon(true);
      srv.start();

      Cancellation cancellation = new Cancellation();
      AtomicReference<Throwable> err = new AtomicReference<>();
      CountDownLatch done = new CountDownLatch(1);
      long t0 = System.nanoTime();
      Thread worker = new Thread(() -> {
        try {
          WebDavClient.list("http://127.0.0.1:" + ss.getLocalPort() + "/slow/", "", "", cancellation);
        } catch (Throwable ex) {
          err.set(ex);
        } finally {
          done.countDown();
        }
      });
      worker.start();
      check(serverReceived.await(2, TimeUnit.SECONDS), "Stalled WebDAV server received request");
      long cancelStart = System.nanoTime();
      cancellation.cancel();
      check(done.await(2, TimeUnit.SECONDS), "Cancelled WebDAV worker exited promptly");
      long unblockMs = (System.nanoTime() - cancelStart) / 1_000_000L;
      long totalMs = (System.nanoTime() - t0) / 1_000_000L;
      releaseServer.countDown();
      check(err.get() instanceof InterruptedIOException,
          "Cancelled WebDAV threw InterruptedIOException, got " + err.get());
      check(unblockMs < 300 && totalMs < 1500,
          "Prompt cancellation unblocked in " + unblockMs + " ms (total " + totalMs + " ms)");
    }
  }

  private static void testLiveLoopbackTlsHostnameVerificationAndDowngrade(File workDir) throws Exception {
    SSLContext validCtx = loadSslContext(new File(workDir, "valid.p12"));
    SSLContext mismatchCtx = loadSslContext(new File(workDir, "mismatch.p12"));
    byte[] xmlBytes = ("<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\">"
        + "<d:response><d:href>/tls/</d:href></d:response>"
        + "<d:response><d:href>/tls/Secure.mkv</d:href></d:response>"
        + "</d:multistatus>").getBytes(StandardCharsets.UTF_8);

    // 1. Valid SAN=IP:127.0.0.1 certificate succeeds with default endpoint verification
    SSLServerSocketFactory validSsf = validCtx.getServerSocketFactory();
    try (SSLServerSocket ss = (SSLServerSocket) validSsf.createServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
      Thread srv = new Thread(() -> {
        try (Socket s = ss.accept()) {
          readHttpRequest(s);
          OutputStream out = s.getOutputStream();
          out.write(("HTTP/1.1 207 Multi-Status\r\nContent-Length: " + xmlBytes.length + "\r\n\r\n")
              .getBytes(StandardCharsets.ISO_8859_1));
          out.write(xmlBytes);
          out.flush();
        } catch (IOException ignored) { }
      });
      srv.setDaemon(true);
      srv.start();

      List<WebDavClient.Entry> entries = WebDavClient.list(
          "https://127.0.0.1:" + ss.getLocalPort() + "/tls/", "u", "p",
          null, validCtx.getSocketFactory(), null);
      check(entries.size() == 1 && "Secure.mkv".equals(entries.get(0).name),
          "Live HTTPS WebDAV with matching SAN=IP:127.0.0.1 succeeded");
    }

    // 2. Mismatched CN=wrong.example.test certificate MUST be rejected by TLS hostname verification
    SSLServerSocketFactory mismatchSsf = mismatchCtx.getServerSocketFactory();
    try (SSLServerSocket ss = (SSLServerSocket) mismatchSsf.createServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
      Thread srv = new Thread(() -> {
        try (Socket s = ss.accept()) {
          readHttpRequest(s);
        } catch (IOException ignored) { }
      });
      srv.setDaemon(true);
      srv.start();

      boolean rejected = false;
      try {
        WebDavClient.list("https://127.0.0.1:" + ss.getLocalPort() + "/tls/", "u", "p",
            null, mismatchCtx.getSocketFactory(), null);
      } catch (IOException expected) {
        rejected = true;
      }
      check(rejected, "Live HTTPS WebDAV rejected mismatched TLS hostname CN=wrong.example.test");
    }

    // 3. Live HTTPS -> HTTP 302 redirect downgrade MUST be rejected
    try (SSLServerSocket ss = (SSLServerSocket) validSsf.createServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
      Thread srv = new Thread(() -> {
        try (Socket s = ss.accept()) {
          readHttpRequest(s);
          OutputStream out = s.getOutputStream();
          out.write("HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:80/plain/\r\nContent-Length: 0\r\n\r\n"
              .getBytes(StandardCharsets.ISO_8859_1));
          out.flush();
        } catch (IOException ignored) { }
      });
      srv.setDaemon(true);
      srv.start();

      boolean rejected = false;
      try {
        WebDavClient.list("https://127.0.0.1:" + ss.getLocalPort() + "/tls/", "u", "p",
            null, validCtx.getSocketFactory(), null);
      } catch (IOException expected) {
        rejected = expected.getMessage() != null && expected.getMessage().contains("downgraded HTTPS");
      }
      check(rejected, "Live HTTPS->HTTP WebDAV redirect downgrade rejected");
    }
  }

  private static void testRemoteSubtitleRedirectsAndLimits(File workDir) throws Exception {
    File subDir = new File(workDir, "remote-subs");
    byte[] srtBytes = "1\n00:00:01,000 --> 00:00:02,000\nHello redirect\n".getBytes(StandardCharsets.UTF_8);

    // 1. Live HTTP 302 redirect succeeds & downloads exact SRT
    try (ServerSocket ss = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
      Thread srv = new Thread(() -> {
        for (int i = 0; i < 2; i++) {
          try (Socket s = ss.accept()) {
            String req = readHttpRequest(s);
            OutputStream out = s.getOutputStream();
            if (req.startsWith("GET /old.srt")) {
              out.write("HTTP/1.1 302 Found\r\nLocation: /new.srt\r\nContent-Length: 0\r\n\r\n"
                  .getBytes(StandardCharsets.ISO_8859_1));
            } else {
              out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + srtBytes.length + "\r\n\r\n")
                  .getBytes(StandardCharsets.ISO_8859_1));
              out.write(srtBytes);
            }
            out.flush();
          } catch (IOException ignored) { }
        }
      });
      srv.setDaemon(true);
      srv.start();
      File downloaded = RemoteSubtitle.download(
          "http://127.0.0.1:" + ss.getLocalPort() + "/old.srt", "srt", subDir, new Cancellation(), 65536);
      check(downloaded.isFile() && downloaded.length() == srtBytes.length,
          "RemoteSubtitle followed live 302 redirect and saved subtitle");
      downloaded.delete();
    }

    // 2. Fail-fast Content-Length limit rejection without writing temp file leftovers
    try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
      Thread srv = new Thread(() -> {
        try (Socket s = ss.accept()) {
          readHttpRequest(s);
          OutputStream out = s.getOutputStream();
          out.write("HTTP/1.1 200 OK\r\nContent-Length: 999999\r\n\r\n"
              .getBytes(StandardCharsets.ISO_8859_1));
          out.flush();
        } catch (IOException ignored) { }
      });
      srv.setDaemon(true);
      srv.start();
      boolean rejected = false;
      try {
        RemoteSubtitle.download(
            "http://127.0.0.1:" + ss.getLocalPort() + "/huge.srt", "srt", subDir, new Cancellation(), 1024);
      } catch (IOException expected) {
        rejected = expected.getMessage() != null && expected.getMessage().contains("size limit");
      }
      check(rejected, "RemoteSubtitle rejected oversized Content-Length before streaming");
      File[] leftovers = subDir.listFiles();
      check(leftovers == null || leftovers.length == 0, "No leftover temp file after failed RemoteSubtitle download");
    }

    // 3. Live HTTPS -> HTTP redirect downgrade rejected in RemoteSubtitle
    SSLContext validCtx = loadSslContext(new File(workDir, "valid.p12"));
    javax.net.ssl.SSLSocketFactory prevSsl = javax.net.ssl.HttpsURLConnection.getDefaultSSLSocketFactory();
    javax.net.ssl.HostnameVerifier prevHv = javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier();
    try (SSLServerSocket ss = (SSLServerSocket) validCtx.getServerSocketFactory()
        .createServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
      javax.net.ssl.HttpsURLConnection.setDefaultSSLSocketFactory(validCtx.getSocketFactory());
      javax.net.ssl.HttpsURLConnection.setDefaultHostnameVerifier((h, sess) -> "127.0.0.1".equals(h));
      Thread srv = new Thread(() -> {
        try (Socket s = ss.accept()) {
          readHttpRequest(s);
          OutputStream out = s.getOutputStream();
          out.write("HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:80/plain.srt\r\nContent-Length: 0\r\n\r\n"
              .getBytes(StandardCharsets.ISO_8859_1));
          out.flush();
        } catch (IOException ignored) { }
      });
      srv.setDaemon(true);
      srv.start();
      boolean rejected = false;
      try {
        RemoteSubtitle.download(
            "https://127.0.0.1:" + ss.getLocalPort() + "/sec.srt", "srt", subDir, new Cancellation(), 65536);
      } catch (IOException expected) {
        rejected = expected.getMessage() != null && expected.getMessage().contains("downgraded HTTPS");
      }
      check(rejected, "RemoteSubtitle rejected HTTPS->HTTP redirect downgrade");
    } finally {
      javax.net.ssl.HttpsURLConnection.setDefaultSSLSocketFactory(prevSsl);
      javax.net.ssl.HttpsURLConnection.setDefaultHostnameVerifier(prevHv);
    }
  }

  private static void testCertificateBundleAssemblyAndFingerprintCache(File workDir) throws Exception {
    File cacheDir = new File(workDir, "cert-cache");
    File sysDir = new File(workDir, "cert-sys");
    File userDir = new File(workDir, "cert-user");
    cacheDir.mkdirs(); sysDir.mkdirs(); userDir.mkdirs();

    String pem1 = "junk header\n-----BEGIN CERTIFICATE-----\nQUJDREVGRw==\n-----END CERTIFICATE-----\njunk tail\n";
    String pem2 = "-----BEGIN CERTIFICATE-----\nSElKS0xNTg==\n-----END CERTIFICATE-----\n";
    try (FileOutputStream fos = new FileOutputStream(new File(sysDir, "a.0"))) {
      fos.write(pem1.getBytes(StandardCharsets.US_ASCII));
    }
    File bundle1 = CertificateBundle.assemble(cacheDir, new File[] {sysDir}, userDir);
    check(bundle1.isFile() && bundle1.length() > 0, "Cold CertificateBundle assembly produced PEM bundle");
    long mtime1 = bundle1.lastModified();
    Thread.sleep(20);
    // Second call with unchanged fingerprint MUST reuse existing file without rewriting
    File bundle2 = CertificateBundle.assemble(cacheDir, new File[] {sysDir}, userDir);
    check(bundle2.equals(bundle1) && bundle2.lastModified() == mtime1,
        "Matching fingerprint reused cached PEM bundle without rewrite");
    // Adding a user cert changes fingerprint and forces clean rebuild
    try (FileOutputStream fos = new FileOutputStream(new File(userDir, "b.0"))) {
      fos.write(pem2.getBytes(StandardCharsets.US_ASCII));
    }
    File bundle3 = CertificateBundle.assemble(cacheDir, new File[] {sysDir}, userDir);
    byte[] content = new byte[(int) bundle3.length()];
    try (FileInputStream fis = new FileInputStream(bundle3)) { fis.read(content); }
    String text = new String(content, StandardCharsets.US_ASCII);
    check(text.contains("QUJDREVGRw==") && text.contains("SElKS0xNTg=="),
        "Updated cert directory invalidated fingerprint and assembled both system and user certs");
  }

  private static void testSaxCdataEdgeCasesOverflowAndXxeRefusal() throws Exception {
    URL httpsBase = new URL("https://nas.example:8443/dav/");

    // 1. Overlapping CDATA terminator (<![CDATA[Anime [HD]]]>) + second ordinary response (exact regression)
    //    AND literal CDATA entities NOT double-unescaped + mixed text/CDATA + CDATA inside <href>
    //    AND empty 404 propstat before 200 propstat + nested <owner><href> ignored.
    StringBuilder hugeHref = new StringBuilder("/dav/");
    for (int i = 0; i < 17000; i++) hugeHref.append('a');
    hugeHref.append(".mkv");
    String edgeXml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
        + "<D:multistatus xmlns:D=\"DAV:\">\n"
        + "  <D:response>\n"
        + "    <D:href>/dav/Anime%20HD/</D:href>\n"
        + "    <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype>"
        + "    <D:displayname><![CDATA[Anime [HD]]]></D:displayname></D:prop></D:propstat>\n"
        + "  </D:response>\n"
        + "  <D:response>\n"
        + "    <D:href><![CDATA[/dav/Literal%20[1].mkv]]></D:href>\n"
        + "    <D:propstat><D:prop><D:displayname><![CDATA[A &amp; B &#35;1]]></D:displayname></D:prop></D:propstat>\n"
        + "  </D:response>\n"
        + "  <D:response>\n"
        + "    <D:href>/dav/Mixed.mkv</D:href>\n"
        + "    <D:propstat><D:prop><D:displayname>Foo <![CDATA[&amp; [HD]]]> &amp; Bar</D:displayname></D:prop></D:propstat>\n"
        + "  </D:response>\n"
        + "  <D:response>\n"
        + "    <D:propstat><D:prop><D:displayname/><D:lockdiscovery><D:activelock><D:owner><D:href>/wrong/owner</D:href></D:owner></D:activelock></D:lockdiscovery></D:prop><D:status>HTTP/1.1 404 Not Found</D:status></D:propstat>\n"
        + "    <D:href>/dav/OrderTest.mkv</D:href>\n"
        + "    <D:propstat><D:prop><D:displayname>OrderTest.mkv</D:displayname><D:getcontentlength>4096</D:getcontentlength></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>\n"
        + "  </D:response>\n"
        + "  <D:response>\n"
        + "    <D:href>" + hugeHref + "</D:href>\n"
        + "    <D:propstat><D:prop><D:displayname>TruncatedShouldSkip.mkv</D:displayname></D:prop></D:propstat>\n"
        + "  </D:response>\n"
        + "</D:multistatus>\n";

    List<WebDavClient.Entry> entries = WebDavClient.parsePropfindXml(httpsBase, edgeXml);
    check(entries.size() == 4,
        "Parsed 4 valid entries and skipped oversized href without truncation; got " + entries.size());
    check(entries.get(0).directory && "Anime [HD]".equals(entries.get(0).name),
        "Overlapping CDATA terminator preserved exact name 'Anime [HD]', got '" + entries.get(0).name + "'");
    check("A &amp; B &#35;1".equals(entries.get(1).name)
        && "https://nas.example:8443/dav/Literal%20[1].mkv".equals(entries.get(1).url),
        "Literal CDATA entities preserved without double-unescaping, got '" + entries.get(1).name + "'");
    check("Foo &amp; [HD] & Bar".equals(entries.get(2).name),
        "Mixed text + CDATA preserved literal CDATA and decoded outside entity, got '" + entries.get(2).name + "'");
    check("OrderTest.mkv".equals(entries.get(3).name)
        && "https://nas.example:8443/dav/OrderTest.mkv".equals(entries.get(3).url)
        && entries.get(3).size == 4096L,
        "Empty 404 propstat & nested owner href did not hijack response href/displayname");

    // 2. Chunked UTF-8 multi-byte + CDATA terminator split right across chunk boundaries
    String utf8Xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">"
        + "<D:response><D:href>/dav/</D:href></D:response>"
        + "<D:response><D:href>/dav/%E6%97%A5%E6%9C%AC%E8%AA%9E.mkv</D:href>"
        + "<D:propstat><D:prop><D:displayname><![CDATA[日本語 [HD]]]></D:displayname></D:prop></D:propstat></D:response>"
        + "</D:multistatus>";
    byte[] utf8Bytes = utf8Xml.getBytes(StandardCharsets.UTF_8);
    try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
      Thread srv = new Thread(() -> {
        try (Socket s = ss.accept()) {
          readHttpRequest(s);
          OutputStream out = s.getOutputStream();
          out.write("HTTP/1.1 207 Multi-Status\r\nTransfer-Encoding: chunked\r\n\r\n"
              .getBytes(StandardCharsets.ISO_8859_1));
          // Send 2-byte chunks to split both multi-byte UTF-8 chars and the "]]>" terminator!
          for (int off = 0; off < utf8Bytes.length; off += 2) {
            int n = Math.min(2, utf8Bytes.length - off);
            out.write((Integer.toHexString(n) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.write(utf8Bytes, off, n);
            out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
          }
          out.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
          out.flush();
        } catch (IOException ignored) { }
      });
      srv.setDaemon(true);
      srv.start();
      List<WebDavClient.Entry> splitList = WebDavClient.list(
          "http://127.0.0.1:" + ss.getLocalPort() + "/dav/", "", "");
      check(splitList.size() == 1 && "日本語 [HD]".equals(splitList.get(0).name),
          "2-byte chunked UTF-8 & CDATA boundary split decoded cleanly: " + splitList.get(0).name);
    }

    // 3. DOCTYPE / XXE MUST be refused offline without ever contacting external entity server
    AtomicBoolean xxeHit = new AtomicBoolean(false);
    try (ServerSocket trap = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
      trap.setSoTimeout(1500);
      Thread trapSrv = new Thread(() -> {
        try (Socket s = trap.accept()) {
          xxeHit.set(true);
        } catch (IOException ignored) { }
      });
      trapSrv.setDaemon(true);
      trapSrv.start();
      String xxeXml = "<?xml version=\"1.0\"?>"
          + "<!DOCTYPE foo [ <!ENTITY xxe SYSTEM \"http://127.0.0.1:" + trap.getLocalPort() + "/leak\"> ]>"
          + "<D:multistatus xmlns:D=\"DAV:\"><D:response><D:href>/dav/a.mkv</D:href>"
          + "<D:propstat><D:prop><D:displayname>&xxe;</D:displayname></D:prop></D:propstat></D:response></D:multistatus>";
      boolean xxeBlocked = false;
      try {
        List<WebDavClient.Entry> res = WebDavClient.parsePropfindXml(httpsBase, xxeXml);
        xxeBlocked = !xxeHit.get() && (res.isEmpty() || !res.get(0).name.contains("leak"));
      } catch (IOException expected) {
        xxeBlocked = !xxeHit.get();
      }
      check(xxeBlocked && !xxeHit.get(), "DOCTYPE/XXE blocked offline without contacting trap server");
    }
  }

  private static void testShareScopedNavigationAndRawHttpValidation() throws Exception {
    final List<String> originAReqs = Collections.synchronizedList(new ArrayList<>());
    final List<String> originBReqs = Collections.synchronizedList(new ArrayList<>());
    byte[] xmlA = ("<?xml version=\"1.0\"?><D:multistatus xmlns:D=\"DAV:\">"
        + "<D:response><D:href>/dav/My%20Show%20%26%20Extras/</D:href></D:response>"
        + "<D:response><D:href>/dav/My%20Show%20%26%20Extras/Ep1.mkv</D:href></D:response>"
        + "</D:multistatus>").getBytes(StandardCharsets.UTF_8);
    byte[] xmlB = ("<?xml version=\"1.0\"?><D:multistatus xmlns:D=\"DAV:\">"
        + "<D:response><D:href>/public/</D:href></D:response>"
        + "<D:response><D:href>/public/Anon.mkv</D:href></D:response>"
        + "</D:multistatus>").getBytes(StandardCharsets.UTF_8);

    try (ServerSocket sA = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
         ServerSocket sB = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
      int pA = sA.getLocalPort();
      int pB = sB.getLocalPort();
      Thread tA = new Thread(() -> {
        for (int i = 0; i < 2; i++) {
          try (Socket s = sA.accept()) {
            String req = readHttpRequest(s);
            originAReqs.add(req);
            OutputStream out = s.getOutputStream();
            if (req.startsWith("PROPFIND /badloc/")) {
              out.write("HTTP/1.1 302 Found\r\nLocation: /bad target\r\nContent-Length: 0\r\n\r\n"
                  .getBytes(StandardCharsets.ISO_8859_1));
            } else {
              out.write(("HTTP/1.1 207 Multi-Status\r\nContent-Length: " + xmlA.length + "\r\n\r\n")
                  .getBytes(StandardCharsets.ISO_8859_1));
              out.write(xmlA);
            }
            out.flush();
          } catch (IOException ignored) { }
        }
      });
      Thread tB = new Thread(() -> {
        try (Socket s = sB.accept()) {
          String req = readHttpRequest(s);
          originBReqs.add(req);
          OutputStream out = s.getOutputStream();
          out.write(("HTTP/1.1 207 Multi-Status\r\nContent-Length: " + xmlB.length + "\r\n\r\n")
              .getBytes(StandardCharsets.ISO_8859_1));
          out.write(xmlB);
          out.flush();
        } catch (IOException ignored) { }
      });
      tA.setDaemon(true); tB.setDaemon(true);
      tA.start(); tB.start();

      NetworkShareStore.Share shareA = new NetworkShareStore.Share(
          "w1", "OriginA", NetworkShareStore.PROTO_WEBDAV, "127.0.0.1", pA, "/dav/", "alice", "secret", "", false);

      // 1. Same-origin directory hop preserves %20/%26 encodings AND sends Authorization
      List<WebDavClient.Entry> listA = WebDavClient.list(
          shareA, "http://127.0.0.1:" + pA + "/dav/My%20Show%20%26%20Extras/", null);
      check(listA.size() == 1 && "Ep1.mkv".equals(listA.get(0).name),
          "Share-aware same-origin directory listing succeeded");
      check(originAReqs.size() == 1
          && originAReqs.get(0).startsWith("PROPFIND /dav/My%20Show%20%26%20Extras/ HTTP/1.1\r\n")
          && originAReqs.get(0).contains("Authorization: Basic "),
          "Same-origin directory preserved URL encodings and sent Basic Authorization");

      // 2. Cross-origin directory hop (different port) succeeds anonymously WITHOUT leaking Authorization
      List<WebDavClient.Entry> listB = WebDavClient.list(
          shareA, "http://127.0.0.1:" + pB + "/public/", null);
      check(listB.size() == 1 && "Anon.mkv".equals(listB.get(0).name),
          "Share-aware cross-origin directory listing succeeded anonymously");
      check(originBReqs.size() == 1 && !originBReqs.get(0).contains("Authorization:"),
          "Cross-origin directory hop stripped share Authorization header");

      // 3. HTTPS-configured share refuses cleartext HTTP cross-origin directory hop
      NetworkShareStore.Share httpsShare = new NetworkShareStore.Share(
          "w2", "HttpsShare", NetworkShareStore.PROTO_WEBDAV, "127.0.0.1", pA, "/dav/", "alice", "secret", "", true);
      boolean downgradeRejected = false;
      try {
        WebDavClient.list(httpsShare, "http://127.0.0.1:" + pB + "/public/", null);
      } catch (IOException expected) {
        downgradeRejected = expected.getMessage() != null && expected.getMessage().contains("downgraded HTTPS");
      }
      check(downgradeRejected, "HTTPS share refused cleartext HTTP directory navigation");

      // 4. Raw HTTP request target / host / Location injection rejected BEFORE socket writes
      boolean crlfTargetRejected = false;
      try {
        WebDavClient.list(shareA, "http://127.0.0.1:" + pA + "/dav/ok\r\nX-Injected: 1", null);
      } catch (IOException expected) {
        crlfTargetRejected = expected.getMessage() != null && expected.getMessage().contains("Invalid character");
      }
      check(crlfTargetRejected, "CR/LF in WebDAV request target rejected before socket write");

      boolean spaceTargetRejected = false;
      try {
        WebDavClient.list(shareA, "http://127.0.0.1:" + pA + "/dav/bad space/", null);
      } catch (IOException expected) {
        spaceTargetRejected = expected.getMessage() != null && expected.getMessage().contains("Invalid character");
      }
      check(spaceTargetRejected, "Unencoded space in WebDAV request target rejected before socket write");

      boolean badLocRejected = false;
      try {
        WebDavClient.list(shareA, "http://127.0.0.1:" + pA + "/badloc/", null);
      } catch (IOException expected) {
        badLocRejected = expected.getMessage() != null && expected.getMessage().contains("Location");
      }
      check(badLocRejected, "Invalid whitespace in redirect Location rejected before next hop");
    }
  }

  private static void testNetworkBrowseCoordinatorInvariants() throws Exception {
    NetworkBrowseCoordinator coord = new NetworkBrowseCoordinator(1, 2, 5L);
    try {
      // 1. Old dialog cancelByDialog() MUST NOT invalidate newer superseding request
      AtomicInteger h1CancelCount = new AtomicInteger();
      AtomicInteger h2CancelCount = new AtomicInteger();
      NetworkBrowseCoordinator.BrowseHandle h1 = coord.begin(h1CancelCount::incrementAndGet);
      NetworkBrowseCoordinator.BrowseHandle h2 = coord.begin(h2CancelCount::incrementAndGet);
      check(!h1.isCurrent() && h2.isCurrent(), "Newer begin() supersedes h1 and activates h2");
      long h2Gen = h2.gen;
      h1.cancelByDialog();
      check(h2.isCurrent() && coord.currentGeneration() == h2Gen && h2CancelCount.get() == 0,
          "Old dialog h1.cancelByDialog() did NOT advance h2 generation or invalidate h2");

      // Cancelling the CURRENT dialog DOES invalidate it
      h2.cancelByDialog();
      check(!h2.isCurrent() && coord.currentGeneration() == h2Gen + 1L,
          "Current dialog h2.cancelByDialog() invalidated h2");

      // 2. Bounded queue saturation invokes onRejected cleanly without throwing RejectedExecutionException
      CountDownLatch holdWorker = new CountDownLatch(1);
      CountDownLatch workerStarted = new CountDownLatch(1);
      NetworkBrowseCoordinator.BrowseHandle active = coord.begin(null);
      // Fill 1 worker + 2 queue slots by running 3 tasks on the current handle, then 4th saturates!
      check(coord.submit(active, () -> {
        workerStarted.countDown();
        try { holdWorker.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
      }, null), "First task accepted by bounded worker");
      check(workerStarted.await(2, TimeUnit.SECONDS), "Worker started executing");
      CountDownLatch skipped = new CountDownLatch(1);
      AtomicBoolean staleWorkRan = new AtomicBoolean(false);
      check(coord.submit(active, () -> staleWorkRan.set(true), null, skipped::countDown),
          "Queue slot 1 accepted");
      check(coord.submit(active, () -> { }, null), "Queue slot 2 accepted");
      AtomicBoolean rejectedCalled = new AtomicBoolean(false);
      boolean accepted4 = coord.submit(active, () -> { }, () -> rejectedCalled.set(true));
      check(!accepted4 && rejectedCalled.get() && active.isCancelled(),
          "Bounded queue saturation cleanly invoked onRejected without throwing");
      holdWorker.countDown();
      check(skipped.await(2, TimeUnit.SECONDS) && !staleWorkRan.get(),
          "Cancelled queued request dismisses progress without starting network work");

      // 3. Rapid supersessions dispatch cancel actions on bounded cancel pool (never spawning > 2 threads)
      CountDownLatch cancelsDone = new CountDownLatch(10);
      AtomicInteger maxCancelThreadIndex = new AtomicInteger(0);
      for (int i = 0; i < 10; i++) {
        coord.begin(() -> {
          String name = Thread.currentThread().getName();
          int dash = name.lastIndexOf('-');
          if (dash > 0) {
            try {
              int idx = Integer.parseInt(name.substring(dash + 1));
              maxCancelThreadIndex.accumulateAndGet(idx, Math::max);
            } catch (NumberFormatException ignored) { }
          }
          cancelsDone.countDown();
        });
      }
      // Supersede the 10th handle too so all 10 cancel actions fire
      coord.begin(null);
      check(cancelsDone.await(3, TimeUnit.SECONDS), "All 10 cancel actions ran on bounded cancel pool");
      check(maxCancelThreadIndex.get() <= NetworkBrowseCoordinator.DEFAULT_CANCEL_WORKERS,
          "Cancel pool never spawned beyond " + NetworkBrowseCoordinator.DEFAULT_CANCEL_WORKERS
              + " workers (saw max index " + maxCancelThreadIndex.get() + ")");
    } finally {
      coord.shutdown();
    }
  }

  public static void main(String[] args) throws Exception {
    File workDir = new File(args[0]);
    testStreamingXmlParserAndOriginHeaders();
    testSaxCdataEdgeCasesOverflowAndXxeRefusal();
    testShareScopedNavigationAndRawHttpValidation();
    testNetworkBrowseCoordinatorInvariants();
    testChunkedAnd100ContinueAndErrorGuards();
    testWebDavRedirectsAndOriginAuthScoping();
    testWebDavPromptCancellation();
    testLiveLoopbackTlsHostnameVerificationAndDowngrade(workDir);
    testRemoteSubtitleRedirectsAndLimits(workDir);
    testCertificateBundleAssemblyAndFingerprintCache(workDir);
    System.out.println("HttpWebDavHostTest PASS (" + passed + " checks)");
  }
}
