// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.IdentityHashMap;
import java.util.Collections;
import java.util.TreeMap;
import java.util.UUID;
import java.util.zip.GZIPInputStream;

/** User-owned REST credentials only. Blocking and cancellation-aware; call from a worker. */
public final class SubtitleSearchProvider {
    public static final String DEFAULT_OPENSUBTITLES_ENDPOINT = "https://api.opensubtitles.com/api/v1";
    public enum Kind { GENERIC_JSON, OPENSUBTITLES_REST }
    public enum Error { CONFIGURATION, AUTHORIZATION, LIMIT, NETWORK, SERVER, RESPONSE, NOT_FOUND, WRITE, CANCELLED }
    public static final class ProviderException extends IOException {
        public final Error error;
        public final int httpStatus;
        ProviderException(Error error, String message, int status, Throwable cause) {
            super(message, cause); this.error = error; this.httpStatus = status;
        }
    }
    public static final class LoginResult {
        public final String token, baseUrl, level;
        public final int allowedDownloads;
        public LoginResult(String token, String baseUrl, int allowedDownloads, String level) {
            this.token = token; this.baseUrl = baseUrl;
            this.allowedDownloads = allowedDownloads; this.level = level;
        }
    }
    public interface SessionListener {
        void onSessionUpdated(LoginResult session);
    }
    public static final class Config {
        public Kind kind = Kind.GENERIC_JSON;
        /** Full generic search URL, or OpenSubtitles REST base ending in /api/v1. */
        public String endpoint = "", apiKey = "", bearerToken = "", userAgent = "mpvTV/1.0";
        public String username = "", password = "", baseUrl = "";
        public boolean anonymousDownloads;
        public SessionListener sessionListener;
        public String apiKeyHeader = "Api-Key", queryParameter = "query", languageParameter = "languages";
        public String resultArrayField = "data", titleField = "title", languageField = "language";
        public String idField = "id", downloadField = "download_url", fileNameField = "file_name";
        public File downloadDir;
        public int connectTimeoutMs = 15000, readTimeoutMs = 15000;
        public int maxDownloadBytes = 20 * 1024 * 1024;
    }
    public static final class Result {
        public final String id, title, language, fileName, downloadUrl;
        public final long fileId;
        public final boolean hashMatch, hearingImpaired;
        public Result(String id, String title, String language, String fileName, String downloadUrl,
                      long fileId, boolean hashMatch, boolean hearingImpaired) {
            this.id = id; this.title = title; this.language = language; this.fileName = fileName;
            this.downloadUrl = downloadUrl; this.fileId = fileId; this.hashMatch = hashMatch; this.hearingImpaired = hearingImpaired;
        }
        @Override public String toString() { return title + (language.isEmpty() ? "" : " (" + language + ")"); }
    }
    private final Config config;
    private final Map<HttpURLConnection, Cancellation.Registration> connections = Collections.synchronizedMap(new IdentityHashMap<HttpURLConnection, Cancellation.Registration>());
    public SubtitleSearchProvider(Config config) { this.config = config; }

    /** File-size + LE64 head/tail sum; caller may omit the hash for nonseekable sources. */
    public static String movieHash(File file, Cancellation cancellation) throws IOException {
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            FileChannel channel = input.getChannel();
            long length = channel.size(), sum = length;
            int chunk = (int) Math.min(65536, length);
            for (long offset : new long[]{0, length - chunk}) {
                ByteBuffer bytes = ByteBuffer.allocate(chunk).order(ByteOrder.LITTLE_ENDIAN);
                while (bytes.hasRemaining()) {
                    cancellation.check();
                    int read = channel.read(bytes, offset + bytes.position());
                    if (read < 0) throw new IOException("Media changed while calculating hash");
                }
                bytes.flip();
                while (bytes.remaining() >= 8) sum += bytes.getLong();
            }
            return String.format(Locale.US, "%016x", sum);
        }
    }

    public LoginResult login(Cancellation cancellation) throws ProviderException {
        try {
            checkConfig(); cancellation.check();
            if (config.kind != Kind.OPENSUBTITLES_REST)
                throw failure(Error.CONFIGURATION, "Login is supported for OpenSubtitles REST only", 0, null);
            String user = config.username == null ? "" : config.username.trim();
            String pass = config.password == null ? "" : config.password;
            if (user.isEmpty() || pass.isEmpty())
                throw failure(Error.CONFIGURATION, "Enter your OpenSubtitles username and password", 0, null);
            String base = effectiveEndpoint();
            JSONObject body = new JSONObject();
            body.put("username", user);
            body.put("password", pass);
            Object response = json(join(base, "login"), base, body.toString(), true, false, cancellation);
            if (!(response instanceof JSONObject))
                throw failure(Error.RESPONSE, "Invalid OpenSubtitles login response", 0, null);
            JSONObject obj = (JSONObject) response;
            String token = obj.optString("token", "").trim();
            if (token.isEmpty())
                throw failure(Error.AUTHORIZATION, "OpenSubtitles login did not return a session token", 0, null);
            String resolvedBase = resolveBaseUrl(base, obj.optString("base_url", ""));
            JSONObject userObj = obj.optJSONObject("user");
            int allowed = userObj == null ? -1 : (int) userObj.optLong("allowed_downloads", -1);
            String level = userObj == null ? "" : userObj.optString("level", "");
            config.bearerToken = token;
            config.baseUrl = resolvedBase;
            LoginResult result = new LoginResult(token, resolvedBase, allowed, level);
            SessionListener listener = config.sessionListener;
            if (listener != null) listener.onSessionUpdated(result);
            return result;
        } catch (ProviderException e) { throw e; }
        catch (InterruptedIOException e) { throw failure(cancellation.isCancelled() ? Error.CANCELLED : Error.NETWORK, "Subtitle login interrupted", 0, e); }
        catch (JSONException e) { throw failure(Error.RESPONSE, "Invalid subtitle login response", 0, e); }
        catch (IOException e) { throw failure(cancellation.isCancelled() ? Error.CANCELLED : Error.NETWORK, "Subtitle login connection failed", 0, e); }
        catch (RuntimeException e) { throw failure(Error.RESPONSE, "Invalid subtitle login data", 0, e); }
    }

    public List<Result> search(String query, String language, String movieHash, long movieSize,
                               Cancellation cancellation) throws ProviderException {
        try {
            checkConfig(); cancellation.check();
            String base = activeApiBase();
            String endpoint = config.kind == Kind.OPENSUBTITLES_REST ? join(base, "subtitles") : base;
            if (config.kind == Kind.OPENSUBTITLES_REST) {
                // OpenSubtitles REST API v1 redirects unsorted or uppercase parameters with HTTP 301.
                TreeMap<String, String> params = new TreeMap<>();
                String normalizedLangs = normalizeLanguages(language);
                if (!normalizedLangs.isEmpty()) params.put(config.languageParameter.toLowerCase(Locale.US), normalizedLangs);
                if (movieHash != null && !movieHash.trim().isEmpty())
                    params.put("moviehash", movieHash.trim().toLowerCase(Locale.US));
                if (query != null && !query.trim().isEmpty())
                    params.put(config.queryParameter.toLowerCase(Locale.US), query.trim().toLowerCase(Locale.US));
                for (Map.Entry<String, String> entry : params.entrySet()) {
                    endpoint = parameter(endpoint, entry.getKey(), entry.getValue());
                }
            } else {
                endpoint = parameter(endpoint, config.queryParameter, query);
                endpoint = parameter(endpoint, config.languageParameter, language);
                endpoint = parameter(endpoint, "moviehash", movieHash);
                if (movieSize > 0) endpoint = parameter(endpoint, "moviebytesize", Long.toString(movieSize));
            }
            boolean useBearer = !(config.kind == Kind.OPENSUBTITLES_REST && config.anonymousDownloads);
            Object response;
            try {
                response = json(endpoint, base, null, true, useBearer, cancellation);
            } catch (ProviderException auth) {
                if (useBearer && config.kind == Kind.OPENSUBTITLES_REST && auth.error == Error.AUTHORIZATION
                        && auth.httpStatus == 401 && hasAccountCredentials()) {
                    login(cancellation);
                    String refreshedBase = activeApiBase();
                    String refreshedEndpoint = endpoint.startsWith(base)
                            ? refreshedBase + endpoint.substring(base.length()) : endpoint;
                    response = json(refreshedEndpoint, refreshedBase, null, true, true, cancellation);
                } else {
                    throw auth;
                }
            }
            JSONArray data;
            if (response instanceof JSONArray) data = (JSONArray) response;
            else if (response instanceof JSONObject) data = ((JSONObject) response).optJSONArray(config.resultArrayField);
            else data = null;
            if (data == null) throw failure(Error.RESPONSE, "Provider returned no result array", 0, null);
            ArrayList<Result> results = new ArrayList<>();
            for (int i = 0; i < data.length(); i++) {
                cancellation.check();
                JSONObject row = data.optJSONObject(i);
                if (row == null) continue;
                if (config.kind == Kind.OPENSUBTITLES_REST) {
                    JSONObject attributes = row.optJSONObject("attributes");
                    if (attributes == null) continue;
                    JSONArray files = attributes.optJSONArray("files");
                    if (files == null) continue;
                    for (int j = 0; j < files.length(); j++) {
                        JSONObject file = files.optJSONObject(j);
                        if (file == null || file.optLong("file_id", -1) < 0) continue;
                        String name = file.optString("file_name", "subtitle.srt");
                        results.add(new Result(row.optString("id", ""), attributes.optString("release", name),
                                attributes.optString("language", ""), name, "", file.optLong("file_id"),
                                attributes.optBoolean("moviehash_match"), attributes.optBoolean("hearing_impaired")));
                    }
                } else {
                    String link = row.optString(config.downloadField, "");
                    if (link.isEmpty()) continue;
                    link = new URL(new URL(base), link).toExternalForm();
                    results.add(new Result(row.optString(config.idField, Integer.toString(i)),
                            row.optString(config.titleField, "Subtitle"), row.optString(config.languageField, ""),
                            row.optString(config.fileNameField, "subtitle.srt"), link, -1, false, false));
                }
            }
            return results;
        } catch (ProviderException e) { throw e; }
        catch (InterruptedIOException e) { throw failure(cancellation.isCancelled() ? Error.CANCELLED : Error.NETWORK, "Subtitle search interrupted", 0, e); }
        catch (JSONException e) { throw failure(Error.RESPONSE, "Invalid subtitle search response", 0, e); }
        catch (IOException e) { throw failure(cancellation.isCancelled() ? Error.CANCELLED : Error.NETWORK, "Subtitle search connection failed", 0, e); }
        catch (RuntimeException e) { throw failure(Error.RESPONSE, "Invalid subtitle search data", 0, e); }
    }

    public File download(Result result, Cancellation cancellation) throws ProviderException {
        File staging = null;
        HttpURLConnection connection = null;
        boolean committed = false;
        try {
            checkConfig(); cancellation.check();
            if (config.downloadDir == null) throw failure(Error.CONFIGURATION, "Choose a subtitle cache folder", 0, null);
            if (!config.downloadDir.isDirectory() && !config.downloadDir.mkdirs()) throw failure(Error.WRITE, "Cannot create subtitle cache", 0, null);
            String link = result.downloadUrl, name = result.fileName;
            if (config.kind == Kind.OPENSUBTITLES_REST) {
                boolean useBearer = !config.anonymousDownloads;
                if (useBearer && (config.bearerToken == null || config.bearerToken.trim().isEmpty())
                        && hasAccountCredentials()) {
                    login(cancellation);
                }
                JSONObject body = new JSONObject(); body.put("file_id", result.fileId);
                String payload = body.toString();
                Object response;
                try {
                    String apiBase = activeApiBase();
                    response = json(join(apiBase, "download"), apiBase, payload, true, useBearer, cancellation);
                } catch (ProviderException auth) {
                    if (useBearer && auth.error == Error.AUTHORIZATION && auth.httpStatus == 401
                            && hasAccountCredentials()) {
                        login(cancellation);
                        String refreshedBase = activeApiBase();
                        response = json(join(refreshedBase, "download"), refreshedBase, payload, true, true, cancellation);
                    } else {
                        throw auth;
                    }
                }
                if (!(response instanceof JSONObject)) throw failure(Error.RESPONSE, "Invalid download ticket", 0, null);
                link = ((JSONObject) response).optString("link", "");
                name = ((JSONObject) response).optString("file_name", name);
            }
            if (link == null || link.isEmpty()) throw failure(Error.NOT_FOUND, "Subtitle download link missing", 0, null);
            // Use a unique destination: provider filenames never replace a user's existing subtitle.
            name = safeFileName(name);
            File target = new File(config.downloadDir, UUID.randomUUID().toString().substring(0, 8) + "-" + name);
            try { staging = File.createTempFile("download-", ".part", config.downloadDir); }
            catch (IOException e) { throw failure(Error.WRITE, "Cannot create subtitle cache file", 0, e); }
            connection = connect(link, activeApiBase(), null, config.kind == Kind.GENERIC_JSON, true, false, cancellation);
            try (InputStream raw = connection.getInputStream(); InputStream input = decodedStream(raw, connection);
                 FileOutputStream output = cacheOutput(staging)) {
                byte[] buffer = new byte[8192]; int count, total = 0;
                while ((count = input.read(buffer)) >= 0) {
                    cancellation.check(); total += count;
                    if (total > config.maxDownloadBytes) throw failure(Error.RESPONSE, "Subtitle download too large", 0, null);
                    try { output.write(buffer, 0, count); }
                    catch (IOException e) { throw failure(Error.WRITE, "Cannot write subtitle cache", 0, e); }
                }
                if (total == 0) throw failure(Error.NOT_FOUND, "Subtitle download is empty", 0, null);
                try { output.getFD().sync(); }
                catch (IOException e) { throw failure(Error.WRITE, "Cannot save subtitle cache", 0, e); }
            }
            cancellation.check();
            if (!staging.renameTo(target)) throw failure(Error.WRITE, "Cannot finish subtitle download", 0, null);
            committed = true; return target;
        } catch (ProviderException e) { throw e; }
        catch (InterruptedIOException e) { throw failure(cancellation.isCancelled() ? Error.CANCELLED : Error.NETWORK, "Subtitle download interrupted", 0, e); }
        catch (JSONException e) { throw failure(Error.RESPONSE, "Invalid subtitle download response", 0, e); }
        catch (IOException e) { throw failure(cancellation.isCancelled() ? Error.CANCELLED : Error.NETWORK, "Subtitle download failed", 0, e); }
        catch (SecurityException e) { throw failure(Error.WRITE, "Subtitle cache access denied", 0, e); }
        catch (RuntimeException e) { throw failure(Error.RESPONSE, "Invalid subtitle download data", 0, e); }
        finally {
            if (connection != null) release(connection);
            if (!committed && staging != null) staging.delete();
        }
    }

    private Object json(String endpoint, String originBase, String body, boolean credentials,
                        boolean includeBearer, Cancellation cancellation) throws IOException, JSONException {
        HttpURLConnection connection = connect(endpoint, originBase, body, credentials, includeBearer, true, cancellation);
        try (InputStream raw = connection.getInputStream(); InputStream input = decodedStream(raw, connection)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(); byte[] buffer = new byte[8192]; int count;
            while ((count = input.read(buffer)) >= 0) {
                cancellation.check();
                if (bytes.size() + count > 2 * 1024 * 1024) throw failure(Error.RESPONSE, "Provider response too large", 0, null);
                bytes.write(buffer, 0, count);
            }
            return new JSONTokener(new String(bytes.toByteArray(), Charset.forName("UTF-8"))).nextValue();
        } finally { release(connection); }
    }
    private HttpURLConnection connect(String address, String originBase, String body, boolean credentials,
                                      boolean includeBearer, boolean expectJson, Cancellation cancellation) throws IOException {
        URL origin = new URL(originBase), url = new URL(address);
        for (int redirects = 0; redirects <= 5; redirects++) {
            cancellation.check();
            if (!url.getProtocol().equals("https") && !url.getProtocol().equals("http")) throw failure(Error.RESPONSE, "Provider URL must use HTTP or HTTPS", 0, null);
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connections.put(connection, cancellation.onCancel(new Runnable() { @Override public void run() { connection.disconnect(); } }));
            try {
            connection.setConnectTimeout(config.connectTimeoutMs); connection.setReadTimeout(config.readTimeoutMs);
            connection.setInstanceFollowRedirects(false); connection.setRequestProperty("User-Agent", config.userAgent);
            connection.setRequestProperty("Accept", expectJson ? "application/json" : "*/*");
            connection.setRequestProperty("Accept-Encoding", "gzip");
            if (credentials && sameOrigin(origin, url)) {
                String keyHeader = config.kind == Kind.OPENSUBTITLES_REST ? "Api-Key" : config.apiKeyHeader;
                if (config.apiKey != null && !config.apiKey.isEmpty() && keyHeader != null && !keyHeader.isEmpty())
                    connection.setRequestProperty(keyHeader, config.apiKey);
                if (includeBearer && config.bearerToken != null && !config.bearerToken.isEmpty())
                    connection.setRequestProperty("Authorization", "Bearer " + config.bearerToken);
            }
                cancellation.check();
                if (body != null) {
                    connection.setRequestMethod("POST"); connection.setDoOutput(true);
                    connection.setRequestProperty("Content-Type", "application/json");
                    byte[] bytes = body.getBytes(Charset.forName("UTF-8")); connection.setFixedLengthStreamingMode(bytes.length);
                    try (OutputStream output = connection.getOutputStream()) { output.write(bytes); }
                }
                int status = connection.getResponseCode(); cancellation.check();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || body != null) throw failure(Error.RESPONSE, "Unexpected provider redirect", status, null);
                    URL next = new URL(url, location);
                    if (url.getProtocol().equals("https") && !next.getProtocol().equals("https")) throw failure(Error.RESPONSE, "Provider redirect changes secure transport", status, null);
                    release(connection); url = next; continue;
                }
                if (status < 200 || status >= 300) {
                    Error error = status == 401 || status == 403 ? Error.AUTHORIZATION : status == 429 || status == 406 ? Error.LIMIT
                            : status == 404 ? Error.NOT_FOUND : Error.SERVER;
                    throw failure(error, "Subtitle provider returned HTTP " + status, status, null);
                }
                return connection;
            } catch (IOException | RuntimeException e) { release(connection); throw e; }
        }
        throw failure(Error.RESPONSE, "Too many provider redirects", 0, null);
    }
    private boolean hasAccountCredentials() {
        return config.username != null && !config.username.trim().isEmpty()
                && config.password != null && !config.password.isEmpty();
    }
    private String effectiveEndpoint() {
        String raw = config.endpoint == null ? "" : config.endpoint.trim();
        if (raw.isEmpty() && config.kind == Kind.OPENSUBTITLES_REST)
            return DEFAULT_OPENSUBTITLES_ENDPOINT;
        return raw;
    }
    private String activeApiBase() {
        String base = effectiveEndpoint();
        if (config.kind == Kind.OPENSUBTITLES_REST && !config.anonymousDownloads
                && config.baseUrl != null && !config.baseUrl.trim().isEmpty()) {
            String resolved = resolveBaseUrl(base, config.baseUrl);
            if (!resolved.isEmpty()) return resolved;
        }
        return base;
    }
    static String resolveBaseUrl(String configuredEndpoint, String returnedBaseUrl) {
        if (returnedBaseUrl == null || returnedBaseUrl.trim().isEmpty()) return "";
        try {
            URL configured = new URL(configuredEndpoint);
            String raw = returnedBaseUrl.trim().replaceAll("/+$", "");
            URL candidate;
            if (raw.startsWith("http://") || raw.startsWith("https://")) {
                candidate = new URL(raw);
            } else {
                String path = configured.getPath();
                if (path == null || path.isEmpty() || "/".equals(path)) path = "/api/v1";
                candidate = new URL(configured.getProtocol() + "://" + raw + path);
            }
            if ("https".equalsIgnoreCase(configured.getProtocol())
                    && !"https".equalsIgnoreCase(candidate.getProtocol()))
                return "";
            String host = candidate.getHost().toLowerCase(Locale.US);
            String cfgHost = configured.getHost().toLowerCase(Locale.US);
            boolean trusted = host.equals(cfgHost)
                    || host.equals("opensubtitles.com")
                    || host.endsWith(".opensubtitles.com");
            if (!trusted) return "";
            String path = candidate.getPath();
            if (path == null || path.isEmpty() || "/".equals(path)) {
                String cfgPath = configured.getPath();
                path = (cfgPath == null || cfgPath.isEmpty() || "/".equals(cfgPath)) ? "/api/v1" : cfgPath;
                int port = candidate.getPort();
                String hostPort = port > 0 ? candidate.getHost() + ":" + port : candidate.getHost();
                return candidate.getProtocol() + "://" + hostPort + path;
            }
            return candidate.toExternalForm().replaceAll("/+$", "");
        } catch (Exception ignored) {
            return "";
        }
    }
    static String normalizeLanguages(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "";
        String[] parts = raw.split(",");
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            String code = part.trim().toLowerCase(Locale.US);
            if (code.isEmpty()) continue;
            if (out.length() > 0) out.append(',');
            out.append(code);
        }
        return out.toString();
    }
    private void checkConfig() throws ProviderException {
        try {
            URL endpoint = new URL(effectiveEndpoint());
            if (!endpoint.getProtocol().equals("http") && !endpoint.getProtocol().equals("https")) throw new IOException();
            if (config.kind == Kind.OPENSUBTITLES_REST) {
                if (!"https".equalsIgnoreCase(endpoint.getProtocol()) && !isLoopbackHost(endpoint.getHost()))
                    throw failure(Error.CONFIGURATION, "OpenSubtitles REST requires an HTTPS service URL", 0, null);
                if (config.apiKey == null || config.apiKey.trim().isEmpty())
                    throw failure(Error.CONFIGURATION, "Provide your OpenSubtitles REST API key", 0, null);
            }
            if (config.connectTimeoutMs <= 0 || config.readTimeoutMs <= 0 || config.maxDownloadBytes <= 0)
                throw failure(Error.CONFIGURATION, "Use positive provider timeouts and download size limit", 0, null);
        } catch (ProviderException e) { throw e; }
        catch (Exception e) { throw failure(Error.CONFIGURATION, "Configure a subtitle provider URL", 0, e); }
    }
    private static boolean isLoopbackHost(String host) {
        if (host == null) return false;
        String low = host.trim().toLowerCase(Locale.US);
        return "localhost".equals(low) || "127.0.0.1".equals(low) || "::1".equals(low) || "[::1]".equals(low);
    }
    /** True when two URL strings resolve to the same scheme, host, and effective port. */
    public static boolean sameOrigin(String urlA, String urlB) {
        if (urlA == null || urlB == null) return false;
        String a = urlA.trim(), b = urlB.trim();
        if (a.isEmpty() || b.isEmpty()) return false;
        try {
            return sameOrigin(new URL(a), new URL(b));
        } catch (Exception ignored) {
            return false;
        }
    }
    private static boolean sameOrigin(URL a, URL b) {
        int portA = a.getPort() < 0 ? a.getDefaultPort() : a.getPort();
        int portB = b.getPort() < 0 ? b.getDefaultPort() : b.getPort();
        return a.getProtocol().equalsIgnoreCase(b.getProtocol()) && a.getHost().equalsIgnoreCase(b.getHost()) && portA == portB;
    }
    private void release(HttpURLConnection connection) {
        Cancellation.Registration registration = connections.remove(connection);
        if (registration != null) registration.close();
        connection.disconnect();
    }
    private static FileOutputStream cacheOutput(File file) throws ProviderException {
        try { return new FileOutputStream(file); }
        catch (IOException e) { throw failure(Error.WRITE, "Cannot open subtitle cache", 0, e); }
    }
    private static InputStream decodedStream(InputStream input, HttpURLConnection connection) throws IOException {
        return "gzip".equalsIgnoreCase(connection.getContentEncoding()) ? new GZIPInputStream(input) : input;
    }
    private static String join(String base, String path) { return base.replaceAll("/+$", "") + "/" + path; }
    private static String parameter(String url, String key, String value) throws IOException {
        if (value == null || value.trim().isEmpty()) return url;
        return url + (url.contains("?") ? "&" : "?") + URLEncoder.encode(key, "UTF-8") + "=" + URLEncoder.encode(value, "UTF-8");
    }
    private static String safeFileName(String name) {
        String value = name == null ? "subtitle.srt" : name.replaceAll("[\\\\/\\p{Cntrl}]", "_");
        if (value.isEmpty() || value.equals(".") || value.equals("..")) value = "subtitle.srt";
        if (value.length() > 160) value = value.substring(value.length() - 160);
        if (!value.contains(".")) value += ".srt";
        return value;
    }
    private static ProviderException failure(Error error, String message, int status, Throwable cause) { return new ProviderException(error, message, status, cause); }
}
