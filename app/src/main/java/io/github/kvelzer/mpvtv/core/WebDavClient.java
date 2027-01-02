// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.StringReader;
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
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParser;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/**
 * Standalone RFC 4918 WebDAV client (HTTP/HTTPS PROPFIND Depth: 1).
 * Uses raw Socket/SSLSocket with TLS hostname verification so PROPFIND works across
 * all Android API 21-35 builds without OkHttp/HttpURLConnection method restrictions,
 * streams XML responses via standards-based SAX2 with offline entity hardening,
 * scopes credentials strictly to the configured share origin across directory
 * navigation and redirects, and supports prompt socket-level cancellation.
 */
public final class WebDavClient {
  private static final int CONNECT_TIMEOUT_MS = 10000;
  private static final int READ_TIMEOUT_MS = 15000;
  private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;
  private static final int MAX_HEADERS = 256;
  private static final int MAX_HEADER_LINE_BYTES = 16384;
  private static final int MAX_HREF_CHARS = 16384;
  private static final int MAX_NAME_CHARS = 4096;
  private static final int MAX_LENGTH_CHARS = 64;
  private static final byte[] PROPFIND_BODY = (
      "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
      + "<d:propfind xmlns:d=\"DAV:\"><d:prop>"
      + "<d:resourcetype/><d:getcontentlength/><d:displayname/>"
      + "</d:prop></d:propfind>").getBytes(StandardCharsets.UTF_8);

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

  /**
   * Return Authorization headers only when targetUrl matches the configured share's origin,
   * preventing credential leakage if a PROPFIND href resolves to another host/scheme/port.
   */
  public static String[] playbackHeaders(NetworkShareStore.Share share, String targetUrl) {
    String[] base = playbackHeaders(share);
    if (base == null || targetUrl == null || targetUrl.isEmpty()) return null;
    try {
      URL origin = new URL(buildBaseUrl(share));
      URL target = new URL(targetUrl);
      if (!sameOrigin(origin, target)) return null;
      return base;
    } catch (IOException ignored) {
      return null;
    }
  }

  /**
   * Share-aware PROPFIND listing that scopes credentials strictly to the configured share's
   * scheme/host/effective port across arbitrary directory navigation and redirects, while still
   * permitting anonymous cross-origin directory browsing (without HTTPS downgrade).
   */
  public static List<Entry> list(NetworkShareStore.Share share, String directoryUrl,
                                 Cancellation cancellation) throws IOException {
    return list(share, directoryUrl, cancellation, null, null);
  }

  public static List<Entry> list(NetworkShareStore.Share share, String directoryUrl,
                                 Cancellation cancellation, SSLSocketFactory sslFactory,
                                 HostnameVerifier hostnameVerifier) throws IOException {
    if (share == null) throw new IOException("WebDAV share is required");
    URL configuredOrigin = new URL(buildBaseUrl(share));
    String target = (directoryUrl == null || directoryUrl.isEmpty())
        ? configuredOrigin.toExternalForm() : directoryUrl;
    return listInternal(configuredOrigin, target, share.username, share.password,
        cancellation, sslFactory, hostnameVerifier);
  }

  public static List<Entry> list(String directoryUrl, String username, String password) throws IOException {
    return list(directoryUrl, username, password, null, null, null);
  }

  public static List<Entry> list(String directoryUrl, String username, String password,
                                 Cancellation cancellation) throws IOException {
    return list(directoryUrl, username, password, cancellation, null, null);
  }

  /**
   * Execute PROPFIND Depth: 1 with optional cooperative Cancellation and optional custom
   * SSLSocketFactory / HostnameVerifier (null uses system defaults).
   */
  public static List<Entry> list(String directoryUrl, String username, String password,
                                 Cancellation cancellation, SSLSocketFactory sslFactory,
                                 HostnameVerifier hostnameVerifier) throws IOException {
    URL origin = new URL(directoryUrl);
    return listInternal(origin, directoryUrl, username, password, cancellation, sslFactory, hostnameVerifier);
  }

  private static List<Entry> listInternal(URL authOrigin, String directoryUrl,
                                          String username, String password,
                                          Cancellation cancellation, SSLSocketFactory sslFactory,
                                          HostnameVerifier hostnameVerifier) throws IOException {
    if (cancellation != null) cancellation.check();
    String target = directoryUrl;
    String auth = basicAuthHeader(username, password);
    if (auth != null) validateHeaderValue(auth, "Authorization");
    boolean originHttps = "https".equalsIgnoreCase(authOrigin.getProtocol());
    final AtomicReference<Socket> activeSocket = new AtomicReference<>();
    Cancellation.Registration cancelReg = cancellation == null ? null : cancellation.onCancel(new Runnable() {
      @Override public void run() {
        Socket s = activeSocket.get();
        if (s != null) {
          try { s.close(); } catch (IOException ignored) { }
        }
      }
    });
    ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(256);
    try {
      for (int redirect = 0; redirect <= 4; redirect++) {
        if (cancellation != null) cancellation.check();
        URL url = new URL(target);
        boolean https = "https".equalsIgnoreCase(url.getProtocol());
        if (!https && !"http".equalsIgnoreCase(url.getProtocol()))
          throw new IOException("WebDAV requires HTTP or HTTPS");
        if (originHttps && !https)
          throw new IOException("WebDAV request downgraded HTTPS");
        int port = url.getPort() > 0 ? url.getPort() : (https ? 443 : 80);
        if (port < 1 || port > 65535) throw new IOException("Invalid WebDAV port");
        String host = url.getHost();
        validateHost(host);
        String requestPath = url.getPath();
        if (requestPath == null || requestPath.isEmpty()) requestPath = "/";
        if (url.getQuery() != null && !url.getQuery().isEmpty()) requestPath += "?" + url.getQuery();
        validateRequestTarget(requestPath);
        String hostHeader = (url.getPort() > 0 && url.getPort() != (https ? 443 : 80))
            ? host + ":" + port : host;
        validateHeaderValue(hostHeader, "Host");

        Socket socket = openSocket(host, port, https, cancellation, activeSocket, sslFactory, hostnameVerifier);
        try {
          OutputStream out = socket.getOutputStream();
          StringBuilder req = new StringBuilder(256);
          req.append("PROPFIND ").append(requestPath).append(" HTTP/1.1\r\n");
          req.append("Host: ").append(hostHeader).append("\r\n");
          req.append("User-Agent: ").append(NetworkRequest.DEFAULT_AGENT).append("\r\n");
          req.append("Depth: 1\r\n");
          req.append("Content-Type: application/xml; charset=utf-8\r\n");
          req.append("Content-Length: ").append(PROPFIND_BODY.length).append("\r\n");
          req.append("Connection: close\r\n");
          if (auth != null && sameOrigin(authOrigin, url)) {
            req.append("Authorization: ").append(auth).append("\r\n");
          }
          req.append("\r\n");
          out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
          out.write(PROPFIND_BODY);
          out.flush();

          BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), 8192);
          int status;
          Map<String, String> headers = new LinkedHashMap<>();
          int interim = 0;
          while (true) {
            if (cancellation != null) cancellation.check();
            String statusLine = readLine(in, lineBuf);
            if (statusLine == null || !statusLine.startsWith("HTTP/"))
              throw new IOException("Invalid WebDAV response");
            status = parseStatus(statusLine);
            headers.clear();
            int headerCount = 0;
            String line;
            while ((line = readLine(in, lineBuf)) != null && !line.isEmpty()) {
              if (++headerCount > MAX_HEADERS) throw new IOException("Too many WebDAV response headers");
              int colon = line.indexOf(':');
              if (colon > 0) {
                headers.put(line.substring(0, colon).trim().toLowerCase(Locale.US),
                    line.substring(colon + 1).trim());
              }
            }
            if (status == 100 && ++interim <= 3) continue;
            break;
          }
          if (status == 301 || status == 302 || status == 307 || status == 308) {
            String loc = headers.get("location");
            if (loc == null || loc.isEmpty()) throw new IOException("WebDAV redirect missing Location");
            validateRawLocation(loc);
            URL next = new URL(url, loc);
            if (!"http".equalsIgnoreCase(next.getProtocol()) && !"https".equalsIgnoreCase(next.getProtocol()))
              throw new IOException("Unsupported WebDAV redirect scheme");
            if ((https || originHttps) && !"https".equalsIgnoreCase(next.getProtocol()))
              throw new IOException("WebDAV redirect downgraded HTTPS");
            target = next.toExternalForm();
            continue;
          }
          if (status == 401 || status == 403)
            throw new IOException("WebDAV authentication failed (HTTP " + status + ")");
          if (status != 207 && (status < 200 || status >= 300))
            throw new IOException("WebDAV server returned HTTP " + status);

          InputStream bodyStream = openBodyStream(in, headers, cancellation);
          InputSource source = new InputSource(bodyStream);
          source.setEncoding("UTF-8");
          return parsePropfindSource(url, source, cancellation);
        } catch (IOException ex) {
          if (cancellation != null && cancellation.isCancelled()) {
            InterruptedIOException cancelled = new InterruptedIOException("WebDAV request cancelled");
            cancelled.initCause(ex);
            throw cancelled;
          }
          throw ex;
        } finally {
          activeSocket.compareAndSet(socket, null);
          try { socket.close(); } catch (IOException ignored) { }
        }
      }
      throw new IOException("Too many WebDAV redirects");
    } finally {
      if (cancelReg != null) cancelReg.close();
      Socket stray = activeSocket.getAndSet(null);
      if (stray != null) {
        try { stray.close(); } catch (IOException ignored) { }
      }
    }
  }

  private static void validateHost(String host) throws IOException {
    if (host == null || host.isEmpty() || host.length() > 253)
      throw new IOException("Invalid WebDAV host");
    for (int i = 0; i < host.length(); i++) {
      char c = host.charAt(i);
      if (c <= 0x20 || c >= 0x7F) throw new IOException("Invalid character in WebDAV host");
    }
  }

  private static void validateRequestTarget(String target) throws IOException {
    if (target == null || target.isEmpty() || target.charAt(0) != '/')
      throw new IOException("Invalid WebDAV request target");
    if (target.length() > MAX_HREF_CHARS)
      throw new IOException("WebDAV request target too long");
    for (int i = 0; i < target.length(); i++) {
      char c = target.charAt(i);
      if (c <= 0x20 || c >= 0x7F) throw new IOException("Invalid character in WebDAV request target");
    }
  }

  private static void validateHeaderValue(String value, String name) throws IOException {
    if (value == null) return;
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if ((c < 0x20 && c != '\t') || c >= 0x7F) {
        throw new IOException("Invalid character in WebDAV " + name + " header");
      }
    }
  }

  private static void validateRawLocation(String loc) throws IOException {
    if (loc.length() > MAX_HREF_CHARS) throw new IOException("WebDAV redirect Location too long");
    for (int i = 0; i < loc.length(); i++) {
      char c = loc.charAt(i);
      if (c <= 0x20 || c >= 0x7F) throw new IOException("Invalid character in WebDAV redirect Location");
    }
  }

  public static List<Entry> parsePropfindXml(URL baseUrl, String xml) throws IOException {
    if (xml == null || xml.isEmpty()) return Collections.emptyList();
    return parsePropfindSource(baseUrl, new InputSource(new StringReader(xml)), null);
  }

  private static final class CancelledSaxException extends SAXException {
    CancelledSaxException() { super("WebDAV request cancelled"); }
  }

  private static final Object SAX_FACTORY_LOCK = new Object();
  private static SAXParserFactory cachedSaxFactory;

  private static SAXParser newSafeSaxParser() throws IOException {
    try {
      synchronized (SAX_FACTORY_LOCK) {
        if (cachedSaxFactory == null) {
          SAXParserFactory factory = SAXParserFactory.newInstance();
          factory.setNamespaceAware(false);
          factory.setValidating(false);
          setFeatureQuiet(factory, "http://apache.org/xml/features/disallow-doctype-decl", true);
          setFeatureQuiet(factory, "http://xml.org/sax/features/external-general-entities", false);
          setFeatureQuiet(factory, "http://xml.org/sax/features/external-parameter-entities", false);
          setFeatureQuiet(factory, "http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
          cachedSaxFactory = factory;
        }
        return cachedSaxFactory.newSAXParser();
      }
    } catch (ParserConfigurationException | SAXException ex) {
      throw new IOException("WebDAV XML parser unavailable", ex);
    }
  }

  private static void setFeatureQuiet(SAXParserFactory factory, String feature, boolean value) {
    try {
      factory.setFeature(feature, value);
    } catch (Exception ignored) {
      // Android API 21-35 Expat SAX ignores Xerces-only features; resolveEntity enforces offline safety.
    }
  }

  /**
   * Standards-based streaming SAX2 parser for RFC 4918 PROPFIND responses.
   * Preserves literal CDATA contents, mixed text+CDATA, comments, entities, and
   * arbitrary namespace prefixes while rejecting oversized hrefs without silent truncation.
   */
  private static List<Entry> parsePropfindSource(final URL baseUrl, InputSource source,
                                                 final Cancellation cancellation) throws IOException {
    final List<Entry> dirs = new ArrayList<>();
    final List<Entry> files = new ArrayList<>();
    final String basePath = normalizePath(baseUrl.getPath());
    final boolean baseHttps = "https".equalsIgnoreCase(baseUrl.getProtocol());
    int basePort = baseUrl.getPort();
    int defPort = baseHttps ? 443 : 80;
    final String originPrefix = baseUrl.getProtocol().toLowerCase(Locale.US) + "://" + baseUrl.getHost()
        + ((basePort > 0 && basePort != defPort) ? (":" + basePort) : "");

    DefaultHandler handler = new DefaultHandler() {
      private int responseDepth;
      private int captureField; // 0=none, 1=href, 2=displayname, 3=getcontentlength
      private int captureDepth;
      private final StringBuilder hrefBuf = new StringBuilder(128);
      private final StringBuilder nameBuf = new StringBuilder(64);
      private final StringBuilder lenBuf = new StringBuilder(24);
      private boolean hasHref;
      private boolean hasName;
      private boolean hasLen;
      private boolean hrefOverflow;
      private boolean nameOverflow;
      private boolean lenOverflow;
      private boolean isCollection;

      @Override
      public InputSource resolveEntity(String publicId, String systemId) {
        return new InputSource(new StringReader(""));
      }

      @Override
      public void startElement(String uri, String localName, String qName, Attributes attrs)
          throws SAXException {
        if (cancellation != null && cancellation.isCancelled()) {
          throw new CancelledSaxException();
        }
        String local = localTagName(localName, qName);
        if (responseDepth == 0) {
          if ("response".equalsIgnoreCase(local)) {
            responseDepth = 1;
            captureField = 0;
            captureDepth = 0;
            hrefBuf.setLength(0);
            nameBuf.setLength(0);
            lenBuf.setLength(0);
            hasHref = false;
            hasName = false;
            hasLen = false;
            hrefOverflow = false;
            nameOverflow = false;
            lenOverflow = false;
            isCollection = false;
          }
          return;
        }
        responseDepth++;
        if (captureField != 0) {
          captureDepth++;
          return;
        }
        if ("collection".equalsIgnoreCase(local)) {
          isCollection = true;
        } else if (!hasHref && responseDepth == 2 && "href".equalsIgnoreCase(local)) {
          hrefBuf.setLength(0);
          hrefOverflow = false;
          captureField = 1;
          captureDepth = 1;
        } else if (!hasName && "displayname".equalsIgnoreCase(local)) {
          nameBuf.setLength(0);
          nameOverflow = false;
          captureField = 2;
          captureDepth = 1;
        } else if (!hasLen && "getcontentlength".equalsIgnoreCase(local)) {
          lenBuf.setLength(0);
          lenOverflow = false;
          captureField = 3;
          captureDepth = 1;
        }
      }

      @Override
      public void characters(char[] ch, int start, int length) throws SAXException {
        if (captureField == 0 || length <= 0) return;
        if (captureField == 1) {
          if (hrefOverflow) return;
          if (hrefBuf.length() + length > MAX_HREF_CHARS) {
            hrefOverflow = true;
            hrefBuf.setLength(0);
            return;
          }
          hrefBuf.append(ch, start, length);
        } else if (captureField == 2) {
          if (nameOverflow) return;
          if (nameBuf.length() + length > MAX_NAME_CHARS) {
            nameOverflow = true;
            nameBuf.setLength(0);
            return;
          }
          nameBuf.append(ch, start, length);
        } else if (captureField == 3) {
          if (lenOverflow) return;
          if (lenBuf.length() + length > MAX_LENGTH_CHARS) {
            lenOverflow = true;
            lenBuf.setLength(0);
            return;
          }
          lenBuf.append(ch, start, length);
        }
      }

      @Override
      public void endElement(String uri, String localName, String qName) throws SAXException {
        if (responseDepth == 0) return;
        if (captureField != 0) {
          captureDepth--;
          if (captureDepth == 0) {
            if (captureField == 1) hasHref = hrefOverflow || hrefBuf.length() > 0;
            else if (captureField == 2) hasName = nameOverflow || nameBuf.length() > 0;
            else if (captureField == 3) hasLen = lenOverflow || lenBuf.length() > 0;
            captureField = 0;
          }
        }
        responseDepth--;
        if (responseDepth == 0) {
          if (hasHref && !hrefOverflow) {
            emitEntry(baseUrl, originPrefix, basePath, baseHttps,
                hrefBuf, (hasName && !nameOverflow) ? nameBuf : null,
                (hasLen && !lenOverflow) ? lenBuf : null, isCollection, dirs, files);
          }
        }
      }
    };

    try {
      newSafeSaxParser().parse(source, handler);
    } catch (CancelledSaxException cancelled) {
      throw new InterruptedIOException("WebDAV request cancelled");
    } catch (SAXException ex) {
      if (cancellation != null && cancellation.isCancelled()) {
        InterruptedIOException cancelled = new InterruptedIOException("WebDAV request cancelled");
        cancelled.initCause(ex);
        throw cancelled;
      }
      throw new IOException("Invalid WebDAV XML response: " + ex.getMessage(), ex);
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

  private static String localTagName(String localName, String qName) {
    if (localName != null && !localName.isEmpty()) return localName;
    if (qName == null) return "";
    int colon = qName.lastIndexOf(':');
    return colon >= 0 ? qName.substring(colon + 1) : qName;
  }

  private static boolean isSimpleRootRelativePath(String href) {
    int len = href.length();
    if (len == 0 || href.charAt(0) != '/') return false;
    if (len >= 2 && href.charAt(1) == '/') return false;
    for (int i = 0; i < len; i++) {
      char c = href.charAt(i);
      if (c == '?' || c == '#' || c == '\\' || c <= ' ') return false;
      if (c == '.' && i > 0 && href.charAt(i - 1) == '/') {
        if (i + 1 == len || href.charAt(i + 1) == '/' || href.charAt(i + 1) == '.') return false;
      }
    }
    return true;
  }

  private static void emitEntry(URL baseUrl, String originPrefix, String basePath, boolean baseHttps,
                                StringBuilder hrefBuf, StringBuilder nameBuf, StringBuilder lenBuf,
                                boolean isCollection, List<Entry> dirs, List<Entry> files) {
    String rawHref = hrefBuf.toString().trim();
    if (rawHref.isEmpty()) return;
    String entryPath;
    String fullUrl;
    if (isSimpleRootRelativePath(rawHref)) {
      entryPath = normalizePath(rawHref);
      if (entryPath.equals(basePath)) return; // skip self entry
      fullUrl = originPrefix + rawHref;
    } else {
      URL resolved;
      try { resolved = new URL(baseUrl, rawHref); }
      catch (Exception ignored) { return; }
      String proto = resolved.getProtocol();
      if (!"http".equalsIgnoreCase(proto) && !"https".equalsIgnoreCase(proto)) return;
      if (baseHttps && !"https".equalsIgnoreCase(proto)) return;
      entryPath = normalizePath(resolved.getPath());
      if (entryPath.equals(basePath)) return; // skip self entry
      fullUrl = resolved.toExternalForm();
    }
    boolean isDir = isCollection || rawHref.endsWith("/");
    String name = nameBuf == null ? "" : nameBuf.toString().trim();
    if (name.isEmpty()) name = lastSegment(entryPath);
    if (name.isEmpty() || ".".equals(name) || "..".equals(name)) return;
    long size = 0L;
    if (lenBuf != null && lenBuf.length() > 0) {
      try { size = Long.parseLong(lenBuf.toString().trim()); }
      catch (NumberFormatException ignored) { }
    }
    if (isDir && !fullUrl.endsWith("/")) fullUrl += "/";
    Entry entry = new Entry(name, fullUrl, entryPath, isDir, Math.max(0L, size));
    if (isDir) dirs.add(entry);
    else files.add(entry);
  }

  private static Socket openSocket(String host, int port, boolean https,
                                   Cancellation cancellation, AtomicReference<Socket> activeSocket,
                                   SSLSocketFactory sslFactory, HostnameVerifier hostnameVerifier)
      throws IOException {
    Socket raw = new Socket();
    activeSocket.set(raw);
    try {
      if (cancellation != null) cancellation.check();
      raw.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
      raw.setSoTimeout(READ_TIMEOUT_MS);
      if (!https) return raw;
      SSLSocketFactory factory = sslFactory != null ? sslFactory : (SSLSocketFactory) SSLSocketFactory.getDefault();
      SSLSocket ssl = (SSLSocket) factory.createSocket(raw, host, port, true);
      activeSocket.set(ssl);
      try {
        ssl.setSoTimeout(READ_TIMEOUT_MS);
        boolean endpointChecked = false;
        if (hostnameVerifier == null) {
          try {
            javax.net.ssl.SSLParameters params = ssl.getSSLParameters();
            java.lang.reflect.Method setAlgo = javax.net.ssl.SSLParameters.class
                .getMethod("setEndpointIdentificationAlgorithm", String.class);
            setAlgo.invoke(params, "HTTPS");
            ssl.setSSLParameters(params);
            endpointChecked = true;
          } catch (NoSuchMethodException | IllegalAccessException
              | java.lang.reflect.InvocationTargetException ignored) {
            // Android API 21-23 lacks setEndpointIdentificationAlgorithm; verified below.
          }
        }
        ssl.startHandshake();
        if (hostnameVerifier != null) {
          if (!hostnameVerifier.verify(host, ssl.getSession())) {
            throw new SSLPeerUnverifiedException("WebDAV TLS hostname verification failed for " + host);
          }
        } else if (!endpointChecked) {
          HostnameVerifier verifier = HttpsURLConnection.getDefaultHostnameVerifier();
          if (verifier == null || !verifier.verify(host, ssl.getSession())) {
            throw new SSLPeerUnverifiedException("WebDAV TLS hostname verification failed for " + host);
          }
        }
        return ssl;
      } catch (IOException | RuntimeException ex) {
        activeSocket.compareAndSet(ssl, null);
        try { ssl.close(); } catch (IOException ignored) { }
        throw ex;
      }
    } catch (IOException | RuntimeException ex) {
      activeSocket.compareAndSet(raw, null);
      try { raw.close(); } catch (IOException ignored) { }
      throw ex;
    }
  }

  public static boolean sameOrigin(URL a, URL b) {
    if (a == null || b == null) return false;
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

  private static String readLine(InputStream in, ByteArrayOutputStream buf) throws IOException {
    buf.reset();
    int b;
    while ((b = in.read()) != -1) {
      if (b == '\n') break;
      if (b != '\r') {
        if (buf.size() >= MAX_HEADER_LINE_BYTES) throw new IOException("HTTP header line too long");
        buf.write(b);
      }
    }
    if (b == -1 && buf.size() == 0) return null;
    return buf.toString("ISO-8859-1");
  }

  private static InputStream openBodyStream(InputStream in, Map<String, String> headers,
                                            Cancellation cancellation) throws IOException {
    String te = headers.get("transfer-encoding");
    if (te != null && te.toLowerCase(Locale.US).contains("chunked")) {
      return new ChunkedInputStream(in, cancellation);
    }
    String cl = headers.get("content-length");
    if (cl != null) {
      long len;
      try { len = Long.parseLong(cl.trim()); }
      catch (NumberFormatException ex) { throw new IOException("Invalid WebDAV Content-Length: " + cl, ex); }
      if (len < 0L || len > MAX_RESPONSE_BYTES) throw new IOException("WebDAV response too large");
      return new BoundedContentLengthInputStream(in, len, cancellation);
    }
    return new BoundedCloseInputStream(in, cancellation);
  }

  private static final class ChunkedInputStream extends InputStream {
    private final InputStream in;
    private final Cancellation cancellation;
    private long remainingInChunk;
    private long totalRead;
    private boolean eof;

    ChunkedInputStream(InputStream in, Cancellation cancellation) {
      this.in = in;
      this.cancellation = cancellation;
    }

    private boolean nextChunk() throws IOException {
      if (eof) return false;
      if (cancellation != null) cancellation.check();
      long chunkLen = 0L;
      int digits = 0;
      boolean inExtension = false;
      int b;
      while ((b = in.read()) != -1) {
        if (b == '\n') break;
        if (b == '\r') continue;
        if (inExtension) continue;
        if (b == ';') { inExtension = true; continue; }
        if (b == ' ' || b == '\t') {
          if (digits > 0) inExtension = true;
          continue;
        }
        int hex = (b >= '0' && b <= '9') ? (b - '0')
            : (b >= 'a' && b <= 'f') ? (b - 'a' + 10)
            : (b >= 'A' && b <= 'F') ? (b - 'A' + 10) : -1;
        if (hex < 0) throw new IOException("Invalid chunk length");
        if (++digits > 15) throw new IOException("WebDAV response too large");
        chunkLen = (chunkLen << 4) | hex;
      }
      if (b == -1 && digits == 0) throw new IOException("Unexpected EOF in WebDAV chunk");
      if (digits == 0) throw new IOException("Invalid chunk length");
      if (chunkLen == 0L) {
        eof = true;
        return false;
      }
      if (chunkLen > MAX_RESPONSE_BYTES - totalRead) {
        throw new IOException("WebDAV response too large");
      }
      remainingInChunk = chunkLen;
      return true;
    }

    @Override public int read() throws IOException {
      byte[] one = new byte[1];
      int n = read(one, 0, 1);
      return n < 0 ? -1 : (one[0] & 0xFF);
    }

    @Override public int read(byte[] b, int off, int len) throws IOException {
      if (len == 0) return 0;
      if (eof) return -1;
      if (cancellation != null) cancellation.check();
      if (remainingInChunk == 0L && !nextChunk()) return -1;
      int toRead = (int) Math.min((long) len, remainingInChunk);
      int r = in.read(b, off, toRead);
      if (r < 0) throw new IOException("Unexpected EOF in WebDAV chunk");
      remainingInChunk -= r;
      totalRead += r;
      if (remainingInChunk == 0L) {
        int c1 = in.read();
        if (c1 == '\r') c1 = in.read();
        if (c1 != '\n') throw new IOException("Malformed WebDAV chunk terminator");
      }
      return r;
    }
  }

  private static final class BoundedContentLengthInputStream extends InputStream {
    private final InputStream in;
    private final Cancellation cancellation;
    private long remaining;

    BoundedContentLengthInputStream(InputStream in, long length, Cancellation cancellation) {
      this.in = in;
      this.remaining = length;
      this.cancellation = cancellation;
    }

    @Override public int read() throws IOException {
      if (remaining <= 0L) return -1;
      if (cancellation != null) cancellation.check();
      int b = in.read();
      if (b < 0) throw new IOException("Unexpected EOF in WebDAV response");
      remaining--;
      return b;
    }

    @Override public int read(byte[] b, int off, int len) throws IOException {
      if (len == 0) return 0;
      if (remaining <= 0L) return -1;
      if (cancellation != null) cancellation.check();
      int toRead = (int) Math.min((long) len, remaining);
      int r = in.read(b, off, toRead);
      if (r < 0) throw new IOException("Unexpected EOF in WebDAV response");
      remaining -= r;
      return r;
    }
  }

  private static final class BoundedCloseInputStream extends InputStream {
    private final InputStream in;
    private final Cancellation cancellation;
    private long totalRead;

    BoundedCloseInputStream(InputStream in, Cancellation cancellation) {
      this.in = in;
      this.cancellation = cancellation;
    }

    @Override public int read() throws IOException {
      if (cancellation != null) cancellation.check();
      int b = in.read();
      if (b >= 0 && ++totalRead > MAX_RESPONSE_BYTES) throw new IOException("WebDAV response too large");
      return b;
    }

    @Override public int read(byte[] b, int off, int len) throws IOException {
      if (len == 0) return 0;
      if (cancellation != null) cancellation.check();
      int r = in.read(b, off, len);
      if (r > 0) {
        totalRead += r;
        if (totalRead > MAX_RESPONSE_BYTES) throw new IOException("WebDAV response too large");
      }
      return r;
    }
  }

  private static String normalizePath(String path) {
    if (path == null || path.isEmpty()) return "/";
    String decoded = path;
    if (path.indexOf('%') >= 0) {
      try {
        String safe = path.indexOf('+') >= 0 ? path.replace("+", "%2B") : path;
        decoded = URLDecoder.decode(safe, "UTF-8");
      } catch (Exception ignored) {
        decoded = path;
      }
    }
    int end = decoded.length();
    while (end > 1 && decoded.charAt(end - 1) == '/') end--;
    if (end == 0) return "/";
    return end == decoded.length() ? decoded : decoded.substring(0, end);
  }

  private static String lastSegment(String normalizedPath) {
    int slash = normalizedPath.lastIndexOf('/');
    return slash >= 0 ? normalizedPath.substring(slash + 1) : normalizedPath;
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
