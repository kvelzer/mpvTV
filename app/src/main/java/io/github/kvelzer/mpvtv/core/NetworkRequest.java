// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/** Per-open HTTP options. Credentials are kept in memory, outside playback snapshots. */
public final class NetworkRequest {
    public static final String DEFAULT_AGENT = "mpvTVPlayer/1.0.3";
    public final String url;
    public final Map<String, String> headers;
    private NetworkRequest(String url, Map<String, String> headers) {
        this.url = url;
        this.headers = Collections.unmodifiableMap(headers);
    }
    public static NetworkRequest create(String address, String[] extras, String configuredAgent) {
        String url = address.trim();
        TreeMap<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (!networkUri(url)) return new NetworkRequest(url, headers);
        int pipe = url.indexOf('|');
        String suffix = pipe < 0 ? null : url.substring(pipe + 1);
        if (pipe >= 0) url = url.substring(0, pipe);
        put(headers, "Connection", "keep-alive");
        try {
            String credentials = new URI(url).getUserInfo();
            if (credentials != null) put(headers, "Authorization", "Basic " + base64(credentials.getBytes(StandardCharsets.UTF_8)));
        } catch (java.net.URISyntaxException ignored) { }
        String agent = configuredAgent == null ? "" : configuredAgent.trim();
        put(headers, "User-Agent", agent.isEmpty() ? DEFAULT_AGENT : agent);
        // Ignore odd-length header arrays (key/value pairs required).
        if (extras != null && extras.length % 2 == 0) {
            if (extras.length > 128) throw new IllegalArgumentException("Too many HTTP headers");
            for (int i = 0; i < extras.length; i += 2) put(headers, extras[i], extras[i + 1]);
        }
        if (suffix != null) for (String item : suffix.split("&")) {
            int equals = item.indexOf('=');
            if (equals <= 0 || equals == item.length() - 1) continue;
            try {
                String key = URLDecoder.decode(item.substring(0, equals), "UTF-8").trim();
                String value = URLDecoder.decode(item.substring(equals + 1), "UTF-8");
                if (!key.isEmpty() && !value.trim().isEmpty()) put(headers, key, value);
            } catch (java.io.UnsupportedEncodingException impossible) { throw new AssertionError(impossible); }
        }
        if (headers.size() > 64) throw new IllegalArgumentException("Too many HTTP headers");
        int total = 0;
        for (Map.Entry<String, String> entry : headers.entrySet()) total += entry.getKey().length() + entry.getValue().length();
        if (total > 32768) throw new IllegalArgumentException("HTTP headers exceed size limit");
        return new NetworkRequest(url, headers);
    }
    private static void put(Map<String, String> target, String name, String value) {
        if (name != null && name.length() > 256 || value != null && value.length() > 32768)
            throw new IllegalArgumentException("HTTP header exceeds size limit");
        if (name == null || value == null || !name.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+"))
            throw new IllegalArgumentException("Invalid HTTP header name");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c < 32 && c != '\t') || c == 127) throw new IllegalArgumentException("Invalid HTTP header value");
        }
        target.put(name, value.trim());
    }
    /** mpv's string-list parser escapes commas; trailing OWS protects a final backslash. */
    public static String mpvHeaders(Map<String, String> headers) {
        StringBuilder result = new StringBuilder();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (result.length() > 0) result.append(',');
            result.append(entry.getKey()).append(": ").append(entry.getValue().replace(",", "\\,")).append(' ');
        }
        return result.toString();
    }
    public static boolean isAllowedScheme(String scheme) {
        if (scheme == null || scheme.isEmpty()) return false;
        switch (scheme.toLowerCase(java.util.Locale.US)) {
            case "content":
            case "file":
            case "android.resource":
            case "http":
            case "https":
            case "rtsp":
            case "rtp":
            case "udp":
            case "ftp":
            case "rtmp":
            case "rtmps":
            case "mmsh":
            case "mmst":
                return true;
            default:
                return false;
        }
    }
    private static boolean networkUri(String value) {
        int colon = value.indexOf(':');
        String scheme = colon < 0 ? "" : value.substring(0, colon).toLowerCase(java.util.Locale.US);
        return scheme.startsWith("http") || scheme.startsWith("mms")
            || scheme.startsWith("rt") || scheme.equals("smb") || scheme.equals("ftp") || scheme.equals("udp");
    }
    /** Strip inline |Header=... suffixes and authority userinfo before displaying or persisting a URI. */
    public static String sanitizedUri(String raw) {
        if (raw == null) return "";
        String value = raw.trim();
        if (!networkUri(value)) return value;
        int pipe = value.indexOf('|');
        if (pipe >= 0) value = value.substring(0, pipe).trim();
        int authStart = value.indexOf("://");
        if (authStart >= 0) {
            int hostStart = authStart + 3;
            int pathStart = value.indexOf('/', hostStart);
            int queryStart = value.indexOf('?', hostStart);
            int fragStart = value.indexOf('#', hostStart);
            int authEnd = value.length();
            if (pathStart >= 0) authEnd = Math.min(authEnd, pathStart);
            if (queryStart >= 0) authEnd = Math.min(authEnd, queryStart);
            if (fragStart >= 0) authEnd = Math.min(authEnd, fragStart);
            int at = value.lastIndexOf('@', authEnd - 1);
            if (at >= hostStart) value = value.substring(0, hostStart) + value.substring(at + 1);
        }
        return value;
    }
    /** Titles can be either display labels or URIs; neither may expose inline headers. */
    public static String sanitizedTitle(String raw) {
        if (raw == null) return "";
        String value = raw.trim();
        int colon = value.indexOf(':');
        String scheme = colon < 0 ? "" : value.substring(0, colon).toLowerCase(java.util.Locale.US);
        if (scheme.equals("file") || scheme.equals("content")) return value;
        int pipe = value.indexOf('|');
        if (pipe >= 0) value = value.substring(0, pipe).trim();
        return sanitizedUri(value);
    }
    /** Compatibility name for callers using the original storage-only helper. */
    public static String scrubForStorage(String raw) { return sanitizedUri(raw); }
    /** mpv key/value options require brackets around values containing commas. */
    public static String streamOptions(boolean http, String origin) {
        String retry = http ? "reconnect=1,reconnect_streamed=1,reconnect_on_network_error=1,"
                + "reconnect_on_http_error=[429,500,502,503,504],reconnect_delay_max=5" : "";
        if (origin.isEmpty()) return retry;
        return retry + (retry.isEmpty() ? "" : ",") + "mpvtv_headers_origin=" + origin;
    }
    public static String httpOrigin(String url) {
        try {
            URI uri = new URI(url);
            String scheme = uri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return "";
            String host = uri.getHost();
            if (host == null || host.length() > 253) throw new IllegalArgumentException("Invalid HTTP host");
            int port = uri.getPort();
            if (port < 0) port = "https".equalsIgnoreCase(scheme) ? 443 : 80;
            if (port > 65535) throw new IllegalArgumentException("Invalid HTTP port");
            return scheme.toLowerCase(java.util.Locale.US) + "://" + host.toLowerCase(java.util.Locale.US) + ":" + port;
        } catch (java.net.URISyntaxException error) { throw new IllegalArgumentException("Invalid HTTP URL", error); }
    }
    private static String base64(byte[] bytes) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < bytes.length; i += 3) {
            int count = Math.min(3, bytes.length - i);
            int bits = (bytes[i] & 255) << 16 | (count > 1 ? (bytes[i + 1] & 255) << 8 : 0)
                | (count > 2 ? bytes[i + 2] & 255 : 0);
            out.append(alphabet.charAt(bits >>> 18)).append(alphabet.charAt(bits >>> 12 & 63));
            out.append(count > 1 ? alphabet.charAt(bits >>> 6 & 63) : '=').append(count > 2 ? alphabet.charAt(bits & 63) : '=');
        }
        return out.toString();
    }
    @Override public boolean equals(Object other) {
        if (!(other instanceof NetworkRequest)) return false;
        NetworkRequest request = (NetworkRequest) other;
        return url.equals(request.url) && headers.equals(request.headers);
    }
    @Override public int hashCode() {
        int hash = 0;
        for (Map.Entry<String, String> entry : headers.entrySet())
            hash += entry.getKey().toLowerCase(java.util.Locale.US).hashCode() ^ entry.getValue().hashCode();
        return 31 * url.hashCode() + hash;
    }
}
