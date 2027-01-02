// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.FutureTask;
import java.util.zip.GZIPOutputStream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/** Controlled host oracles only: no Android playback, native support, or live account claim. */
public final class NetworkOnlineHostTest {
    private static int checks;
    private static final byte[] SUBTITLE = (
            "1\n00:00:01,000 --> 00:00:03,000\nControlled host subtitle\n")
            .getBytes(StandardCharsets.UTF_8);

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    private interface ProviderCall { void run() throws Exception; }

    private static SubtitleSearchProvider.ProviderException expectProviderError(
            SubtitleSearchProvider.Error expected, String label, ProviderCall call) {
        try {
            call.run();
            throw new AssertionError(label + ": expected " + expected);
        } catch (SubtitleSearchProvider.ProviderException error) {
            check(error.error == expected, label + ": expected " + expected + " but got " + error.error);
            return error;
        } catch (Exception error) {
            throw new AssertionError(label + ": unexpected " + error, error);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Pass the project root");
        protocolCandidates(new File(args[0], "app/src/main/AndroidManifest.xml"));
        sanitizationContract();
        File temporary = Files.createTempDirectory("mpvtv-network-online-host").toFile();
        try (FixtureServer fixture = new FixtureServer()) {
            playbackStateContract(new File(args[0]), temporary);
            providerBehavior(fixture, temporary);
            int before = fixture.requests.get();
            File cache = new File(temporary, "remote");
            String once = fixture.base() + "/once.srt";
            File local = RemoteSubtitle.download(once, "srt", cache, new Cancellation(), SUBTITLE.length);
            check(Arrays.equals(Files.readAllBytes(local.toPath()), SUBTITLE)
                    && Arrays.equals(Files.readAllBytes(local.toPath()), SUBTITLE)
                    && fixture.requests.get() == before + 1, "Parse and native preparation share one download");
            check(local.delete(), "Release session subtitle fixture");
            try {
                RemoteSubtitle.download(fixture.base() + "/subtitle.srt", "srt", cache, new Cancellation(), 1);
                throw new AssertionError("Oversized subtitle accepted");
            } catch (IOException expected) { check(cache.list().length == 0, "No partial download after overflow"); }
            Cancellation inFlight = new Cancellation();
            FutureTask<Boolean> download = new FutureTask<>(() -> {
                try {
                    RemoteSubtitle.download(fixture.base() + "/slow.srt", "srt", cache, inFlight, 1024);
                    return false;
                } catch (IOException expected) {
                    return inFlight.isCancelled();
                }
            });
            new Thread(download, "subtitle-test").start();
            check(fixture.partial.await(5, TimeUnit.SECONDS), "Slow subtitle began streaming");
            try {
                check(!download.isDone(), "Partial response remains on worker");
                inFlight.cancel();
            } finally {
                fixture.resume.countDown();
            }
            check(download.get(5, TimeUnit.SECONDS) && cache.list().length == 0,
                    "In-flight cancellation removes incomplete subtitle");
            Cancellation stopped = new Cancellation();
            stopped.cancel();
            before = fixture.requests.get();
            try {
                RemoteSubtitle.download(once, "srt", cache, stopped, 1024);
                throw new AssertionError("Cancelled subtitle accepted");
            } catch (IOException expected) {
                check(fixture.requests.get() == before && cache.list().length == 0, "Cancelled before network access");
            }
            subtitleTransportFailures(cache);
        } finally {
            deleteTree(temporary);
        }
        System.out.println("NetworkOnlineHostTest: " + checks + " checks passed (host-only; no playback or live-provider claim)");
    }

    // Run last in this standalone test JVM. The URL handler factory is process-wide.
    private static void subtitleTransportFailures(File cache) throws Exception {
        class Fault extends java.net.URLStreamHandler {
            Cancellation token;
            String phase;
            boolean cancel;
            void fail(String at) {
                if (!phase.equals(at)) return;
                if (cancel) token.cancel();
                throw new IllegalStateException(at);
            }
            @Override protected java.net.URLConnection openConnection(java.net.URL url) {
                return new java.net.HttpURLConnection(url) {
                    public void connect() {}
                    public void disconnect() {}
                    public boolean usingProxy() { return false; }
                    public int getResponseCode() { fail("response"); return 200; }
                    public InputStream getInputStream() {
                        return new InputStream() {
                            public int read() { fail("read"); return -1; }
                            public void close() { fail("close"); }
                        };
                    }
                };
            }
        }
        Fault fault = new Fault();
        java.net.URL.setURLStreamHandlerFactory(protocol -> "http".equals(protocol) ? fault : null);
        for (String phase : new String[]{"response", "read", "close"}) {
            for (boolean cancel : new boolean[]{true, false}) {
                fault.token = new Cancellation();
                fault.phase = phase;
                fault.cancel = cancel;
                try {
                    RemoteSubtitle.download("http://fixture.invalid/test.srt", "srt", cache, fault.token, 128);
                    throw new AssertionError("Unexpected success during " + phase);
                } catch (java.io.InterruptedIOException expected) {
                    check(cancel && expected.getCause() instanceof IllegalStateException
                            && phase.equals(expected.getCause().getMessage()), "Cancellation during " + phase);
                } catch (IllegalStateException expected) {
                    check(!cancel && phase.equals(expected.getMessage()), "Preserve unrelated " + phase + " errors");
                }
                check(cache.list().length == 0, "Remove partial file after " + phase);
            }
        }
    }

    private static void sanitizationContract() {
        String raw = "https://u:p@host.example/v.mp4|Authorization=Bearer%20secret";
        check("https://host.example/v.mp4".equals(NetworkRequest.sanitizedUri(raw)),
                "Stored network URI strips credentials and pipe headers");
        check("https://host.example/v.mp4".equals(NetworkRequest.sanitizedTitle(raw)),
                "Stored URI title strips credentials and pipe headers");
        check("Movie".equals(NetworkRequest.sanitizedTitle("Movie|Authorization=Bearer secret")),
                "Display titles cannot retain pipe headers");
        String file = "file:///tmp/a@b/movie.mp4|X-Local=unchanged";
        String content = "content://u:p@provider/movie|X-Local=unchanged";
        check(file.equals(NetworkRequest.sanitizedUri(file))
                        && content.equals(NetworkRequest.sanitizedUri(content))
                        && file.equals(NetworkRequest.sanitizedTitle(file))
                        && content.equals(NetworkRequest.sanitizedTitle(content)),
                "Local file and content URIs remain byte-for-byte intact");
        check("rtsp://host.example/live".equals(
                        NetworkRequest.sanitizedUri("rtsp://u:p@host.example/live|Cookie=secret"))
                        && "ftp://host.example/movie".equals(
                        NetworkRequest.sanitizedUri("ftp://u:p@host.example/movie")),
                "Credential stripping covers other network schemes");
        NetworkRequest live = NetworkRequest.create(raw, new String[] {"X-Test", "retained"}, "Test-Agent");
        check("https://u:p@host.example/v.mp4".equals(live.url)
                        && "Bearer secret".equals(live.headers.get("Authorization"))
                        && "retained".equals(live.headers.get("X-Test"))
                        && "Test-Agent".equals(live.headers.get("User-Agent")),
                "Live NetworkRequest retains its URL, parsed credentials, headers, and user agent");
    }

    private static File resolveAndroidSdkFile(File project, String... relativeCandidates) {
        List<File> roots = new java.util.ArrayList<>();
        for (String env : new String[] {System.getenv("ANDROID_HOME"), System.getenv("ANDROID_SDK_ROOT")}) {
            if (env != null && !env.trim().isEmpty()) roots.add(new File(env.trim()));
        }
        roots.add(new File(project, ".tools/android-sdk"));
        for (File root : roots) {
            for (String rel : relativeCandidates) {
                File candidate = new File(root, rel);
                if (candidate.isFile()) return candidate;
            }
        }
        return new File(new File(project, ".tools/android-sdk"), relativeCandidates[0]);
    }

    /** Compile the real store with the existing Android host shadows without changing this suite's runner. */
    private static void playbackStateContract(File project, File temporary) throws Exception {
        File classes = new File(temporary, "state-classes");
        check(classes.mkdirs(), "Create isolated PlaybackStateStore host classes");
        File androidJar = resolveAndroidSdkFile(project, "platforms/android-35/android.jar");
        File lambdaStubs = resolveAndroidSdkFile(project,
                "build-tools/35.0.0/core-lambda-stubs.jar",
                "build-tools/android-15/core-lambda-stubs.jar");
        String bootclasspath = lambdaStubs.getAbsolutePath() + File.pathSeparator + androidJar.getAbsolutePath();
        List<String> arguments = new java.util.ArrayList<>(Arrays.asList(
                "-encoding", "UTF-8", "-source", "8", "-target", "8",
                "-bootclasspath", bootclasspath, "-d", classes.getAbsolutePath()));
        collectJava(new File(project, "app/src/main/java/io/github/kvelzer/mpvtv/core"), arguments);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        check(compiler != null, "Host JDK provides a compiler");
        check(compiler.run(null, null, null, arguments.toArray(new String[0])) == 0,
                "Real PlaybackStateStore and core dependencies compile against Android 35");
        File playerStubs = new File(temporary, "notification-player-stubs");
        File hostOverrides = new File(temporary, "notification-host-overrides");
        writeNotificationSources(playerStubs, hostOverrides);
        arguments = new java.util.ArrayList<>(Arrays.asList(
                "-encoding", "UTF-8", "-source", "8", "-target", "8",
                "-bootclasspath", bootclasspath, "-cp", classes.getAbsolutePath(), "-d", classes.getAbsolutePath()));
        arguments.add(new File(project, "app/src/main/java/io/github/kvelzer/mpvtv/player/MediaEngine.java").getAbsolutePath());
        arguments.add(new File(project, "app/src/main/java/io/github/kvelzer/mpvtv/player/SmbStreamProxy.java").getAbsolutePath());
        arguments.add(new File(project, "app/src/main/java/io/github/kvelzer/mpvtv/player/PlaybackSession.java").getAbsolutePath());
        arguments.add(new File(project, "app/src/main/java/io/github/kvelzer/mpvtv/PlaybackService.java").getAbsolutePath());
        collectJava(playerStubs, arguments);
        check(compiler.run(null, null, null, arguments.toArray(new String[0])) == 0,
                "Real PlaybackSession and PlaybackService compile against Android 35");
        arguments = new java.util.ArrayList<>(Arrays.asList(
                "-encoding", "UTF-8", "-source", "8", "-target", "8",
                "-bootclasspath", bootclasspath, "-cp", classes.getAbsolutePath(), "-d", classes.getAbsolutePath()));
        collectJava(new File(project, "tests/core/host"), arguments);
        arguments.removeIf(source -> source.endsWith("/android/content/Context.java")
                || source.endsWith("/android/content/Intent.java") || source.endsWith("/android/net/Uri.java"));
        collectJava(hostOverrides, arguments);
        check(compiler.run(null, null, null, arguments.toArray(new String[0])) == 0,
                "Android host shadows and notification reopen probe compile over the real player");
        File hostRoot = null;
        ClassLoader platform = ClassLoader.getSystemClassLoader().getParent();
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[] {
                classes.toURI().toURL(), androidJar.toURI().toURL() }, platform)) {
            Class<?> contextType = loader.loadClass("android.content.Context");
            Class<?> hostContextType = loader.loadClass("io.github.kvelzer.mpvtv.core.HostContext");
            java.lang.reflect.Constructor<?> contextConstructor = hostContextType.getDeclaredConstructor();
            contextConstructor.setAccessible(true);
            Object context = contextConstructor.newInstance();
            File files = (File) contextType.getMethod("getFilesDir").invoke(context);
            hostRoot = files.getParentFile();
            Class<?> storeType = loader.loadClass("io.github.kvelzer.mpvtv.core.PlaybackStateStore");
            Object store = storeType.getConstructor(contextType).newInstance(context);
            Class<?> stateType = loader.loadClass("io.github.kvelzer.mpvtv.core.PlaybackStateStore$State");
            Class<?> uriType = loader.loadClass("android.net.Uri");
            Class<?> preferencesType = loader.loadClass("android.content.SharedPreferences");
            Class<?> editorType = loader.loadClass("android.content.SharedPreferences$Editor");
            Object preferences = storeType.getMethod("preferences").invoke(store);
            Object states = contextType.getMethod("getSharedPreferences", String.class, int.class)
                    .invoke(context, "media-state-v1", 0);
            String raw = "https://u:p@host.example/v.mp4|Authorization=Bearer%20secret";
            String identity = "https://u:p@host.example/v.mp4";
            String safe = "https://host.example/v.mp4";
            long now = System.currentTimeMillis();
            String legacy = "[{\"value\":\"" + raw + "\",\"at\":" + now + "},"
                    + "{\"value\":\"" + safe + "\",\"at\":" + now + "}]";
            putPreference(preferencesType, editorType, preferences, "url_history", legacy);
            putPreference(preferencesType, editorType, preferences, "recent_media", legacy);
            check((Boolean) storeType.getMethod("rememberUrl", String.class).invoke(store,
                            " https://other:secret@host.example/v.mp4|Cookie=secret "),
                    "Open URL remembers a normalized network location");
            storeType.getMethod("recordHistory", String.class, String.class)
                    .invoke(store, "url_history", raw);
            @SuppressWarnings("unchecked") List<String> urls = (List<String>) storeType
                    .getMethod("history", String.class).invoke(store, "url_history");
            check(urls.size() == 1 && safe.equals(urls.get(0))
                            && safe.equals(preference(preferencesType, preferences, "last_url")),
                    "Open URL history sanitizes legacy rows and deduplicates normalized equivalents");

            Object uri = uriType.getMethod("parse", String.class).invoke(null, identity);
            Object state = storeType.getMethod("read", uriType).invoke(store, uri);
            stateType.getField("externalAudioUri").set(state, raw);
            @SuppressWarnings("unchecked") List<String> enabled = (List<String>) stateType
                    .getField("enabledSubtitleUris").get(state);
            @SuppressWarnings("unchecked") List<String> loaded = (List<String>) stateType
                    .getField("loadedSubtitleUris").get(state);
            @SuppressWarnings("unchecked") List<String> selected = (List<String>) stateType
                    .getField("selectedSubtitleKeys").get(state);
            @SuppressWarnings("unchecked") Map<String, String> companions = (Map<String, String>) stateType
                    .getField("subtitleCompanions").get(state);
            enabled.add(raw); loaded.add(raw); selected.add("external:" + raw); companions.put(raw, raw);
            check((Boolean) storeType.getMethod("save", uriType, stateType).invoke(store, uri, state),
                    "Per-media state accepts a live in-memory network session");
            check(raw.equals(stateType.getField("externalAudioUri").get(state)),
                    "Persistence sanitization does not mutate live playback state");
            check((Boolean) storeType.getMethod("rememberMedia", uriType, stateType, String.class, boolean.class)
                            .invoke(store, uri, state, raw, true),
                    "Recent, last, and per-media title metadata commit");
            @SuppressWarnings("unchecked") List<String> recent = (List<String>) storeType
                    .getMethod("history", String.class).invoke(store, "recent_media");
            check(recent.size() == 1 && safe.equals(recent.get(0)),
                    "Recent media history normalizes and deduplicates credential variants");
            check(safe.equals(preference(preferencesType, preferences, "last_media_uri"))
                            && safe.equals(preference(preferencesType, preferences, "last_media_title"))
                            && safe.equals(preference(preferencesType, preferences, "media_title:" + safe)),
                    "Last media and per-media titles use only sanitized URI/title values");
            @SuppressWarnings("unchecked") Map<String, Object> stateValues = (Map<String, Object>) preferencesType
                    .getMethod("getAll").invoke(states);
            @SuppressWarnings("unchecked") Map<String, Object> preferenceValues = (Map<String, Object>) preferencesType
                    .getMethod("getAll").invoke(preferences);
            check(stateValues.containsKey("uri:" + safe),
                    "Per-media state keys strip authority userinfo");
            String persisted = stateValues.toString() + preferenceValues.toString();
            check(!persisted.contains("u:p") && !persisted.contains("other:secret")
                            && !persisted.contains("Authorization") && !persisted.contains("Bearer")
                            && !persisted.contains("Cookie"),
                    "No raw credentials or pipe headers reach either SharedPreferences store");
            Class<?> probeType = loader.loadClass("io.github.kvelzer.mpvtv.core.NotificationReopenProbe");
            checks += (Integer) probeType.getMethod("run", contextType).invoke(null, context);
        } finally {
            if (hostRoot != null) deleteTree(hostRoot);
        }
    }

    private static void writeNotificationSources(File playerStubs, File hostOverrides) throws IOException {
        writeSource(playerStubs, "io/github/kvelzer/mpvtv/player/PlatformEngine.java",
                "package io.github.kvelzer.mpvtv.player;",
                "import android.content.Context;",
                "import android.net.Uri;",
                "import android.view.Surface;",
                "import java.util.Collections;",
                "import java.util.List;",
                "import java.util.Map;",
                "public class PlatformEngine implements MediaEngine {",
                "  public PlatformEngine(Context context) { }",
                "  public void setSurface(Surface surface) { }",
                "  public void open(Uri uri) { }",
                "  public void open(Uri uri, Map<String, String> headers) { }",
                "  public void play() { }",
                "  public void pause() { }",
                "  public boolean isPlaying() { return false; }",
                "  public boolean isReady() { return false; }",
                "  public boolean isBuffering() { return false; }",
                "  public int bufferPercentage() { return 0; }",
                "  public long bufferedPosition() { return 0; }",
                "  public void seek(long millis) { }",
                "  public long position() { return 0; }",
                "  public long duration() { return 0; }",
                "  public int width() { return 0; }",
                "  public int height() { return 0; }",
                "  public void setSpeed(double speed) { }",
                "  public void setVolume(double volume) { }",
                "  public void setAudioDelay(double seconds) { }",
                "  public void setSubtitleDelay(double seconds) { }",
                "  public void setSubtitleSpeed(double factor) { }",
                "  public void setSubtitleScale(double factor) { }",
                "  public void setSubtitlePosition(int percent) { }",
                "  public void setSubtitleVisible(boolean visible) { }",
                "  public void addSubtitle(Uri uri) { }",
                "  public void addAudio(Uri uri) { }",
                "  public List<Track> tracks() { return Collections.emptyList(); }",
                "  public void selectTrack(String type, int id) { }",
                "  public String status() { return \"\"; }",
                "  public String pollEvent() { return null; }",
                "  public void release() { }",
                "}");
        writeSource(playerStubs, "io/github/kvelzer/mpvtv/player/MpvEngine.java",
                "package io.github.kvelzer.mpvtv.player;",
                "import android.content.Context;",
                "public final class MpvEngine extends PlatformEngine {",
                "  public MpvEngine(Context context, String decoder) { super(context); }",
                "  public static boolean available() { return false; }",
                "  public void enablePropertyCache() { }",
                "  public void enableSoftwareRenderer() { }",
                "  public void enableNativeHardwareSurface() { }",
                "  public boolean setAudioFilters(String filters) { return true; }",
                "  public int audioChannelCount() { return 2; }",
                "  public void clearTemporaryNetworkBuffer() { }",
                "}");
        writeSource(playerStubs, "io/github/kvelzer/mpvtv/player/PlaybackFocus.java",
                "package io.github.kvelzer.mpvtv.player;",
                "import android.content.Context;",
                "import android.content.SharedPreferences;",
                "public final class PlaybackFocus implements AutoCloseable {",
                "  public PlaybackFocus(Context context, SharedPreferences preferences, MediaEngine engine) { }",
                "  public void pauseRequested() { }",
                "  public void close() { }",
                "}");
        writeSource(playerStubs, "io/github/kvelzer/mpvtv/PlayerActivity.java",
                "package io.github.kvelzer.mpvtv;", "public final class PlayerActivity { }");
        writeSource(playerStubs, "io/github/kvelzer/mpvtv/R.java",
                "package io.github.kvelzer.mpvtv;", "public final class R {",
                "  public static final class string { public static final int app_name = 1; }", "}");
        writeSource(hostOverrides, "android/os/SystemClock.java",
                "package android.os;",
                "public final class SystemClock {",
                "  public static long nowMs = 1000L;",
                "  public static long elapsedRealtime() { return nowMs; }",
                "  public static long uptimeMillis() { return nowMs; }",
                "}");
        writeSource(hostOverrides, "android/content/BroadcastReceiver.java",
                "package android.content;",
                "public abstract class BroadcastReceiver {",
                "  public abstract void onReceive(Context context, Intent intent);",
                "}");
        writeSource(hostOverrides, "android/app/Service.java",
                "package android.app;",
                "import android.content.Context;",
                "import android.content.SharedPreferences;",
                "import android.content.pm.ApplicationInfo;",
                "import java.io.File;",
                "public class Service extends Context {",
                "  public SharedPreferences getSharedPreferences(String name, int mode) { return null; }",
                "  public File getFilesDir() { return null; }",
                "  public ApplicationInfo getApplicationInfo() { return null; }",
                "}");
        writeSource(hostOverrides, "android/app/Activity.java",
                "package android.app;",
                "import android.content.Context;",
                "import android.content.Intent;",
                "public abstract class Activity extends Context {",
                "  private Intent intent = new Intent();",
                "  public Intent getIntent() { return intent; }",
                "  public void setIntent(Intent value) { intent = value; }",
                "}");
        writeSource(hostOverrides, "android/os/Looper.java",
                "package android.os;",
                "public class Looper {",
                "  public static Looper getMainLooper() { return new Looper(); }",
                "}");
        writeSource(hostOverrides, "android/os/Handler.java",
                "package android.os;", "public class Handler {",
                "  public Handler(Looper looper) { }", "}");
        writeSource(hostOverrides, "android/content/Context.java",
                "package android.content;",
                "import android.content.pm.ApplicationInfo;",
                "import java.io.File;",
                "public abstract class Context {",
                "  public static final int MODE_PRIVATE = 0;",
                "  public abstract SharedPreferences getSharedPreferences(String name, int mode);",
                "  public abstract File getFilesDir();",
                "  public abstract ApplicationInfo getApplicationInfo();",
                "  public Context getApplicationContext() { return this; }",
                "  public ContentResolver getContentResolver() { return null; }",
                "}");
        writeSource(hostOverrides, "android/net/Uri.java",
                "package android.net;",
                "import java.io.File;",
                "public final class Uri {",
                "  private final String value;",
                "  private final java.net.URI parsed;",
                "  private Uri(String value) {",
                "    this.value = value;",
                "    int pipe = value.indexOf('|');",
                "    this.parsed = java.net.URI.create(pipe < 0 ? value : value.substring(0, pipe));",
                "  }",
                "  public static Uri parse(String value) { return new Uri(value); }",
                "  public static Uri fromFile(File file) { return parse(file.toURI().toString()); }",
                "  public String getScheme() { return parsed.getScheme(); }",
                "  public String getAuthority() { return parsed.getAuthority(); }",
                "  public String getPath() { return parsed.getPath(); }",
                "  public String getLastPathSegment() {",
                "    String path = getPath();",
                "    if (path == null) return null;",
                "    int slash = path.lastIndexOf('/');",
                "    return path.substring(slash + 1);",
                "  }",
                "  @Override public String toString() { return value; }",
                "  @Override public boolean equals(Object other) {",
                "    return other instanceof Uri && value.equals(other.toString());",
                "  }",
                "  @Override public int hashCode() { return value.hashCode(); }",
                "}");
        writeSource(hostOverrides, "android/content/Intent.java",
                "package android.content;",
                "import android.net.Uri;",
                "import android.os.Bundle;",
                "import java.util.ArrayList;",
                "import java.util.LinkedHashMap;",
                "import java.util.Map;",
                "public final class Intent {",
                "  private final Map<String, Object> extras = new LinkedHashMap<>();",
                "  private Uri data;",
                "  public Intent() { }",
                "  public Intent(Context context, Class<?> activity) { }",
                "  public Intent setData(Uri value) { data = value; return this; }",
                "  public Uri getData() { return data; }",
                "  public Intent putExtra(String name, String value) { extras.put(name, value); return this; }",
                "  public Intent putExtra(String name, String[] value) { extras.put(name, value); return this; }",
                "  public Intent putExtra(String name, long value) { extras.put(name, value); return this; }",
                "  public String getStringExtra(String name) {",
                "    Object value = extras.get(name);",
                "    return value instanceof String ? (String) value : null;",
                "  }",
                "  public boolean hasExtra(String name) { return extras.containsKey(name); }",
                "  public Intent addFlags(int flags) { return this; }",
                "  public Intent putStringArrayListExtra(String name, ArrayList<String> value) {",
                "    extras.put(name, value); return this;",
                "  }",
                "  @SuppressWarnings(\"unchecked\") public ArrayList<String> getStringArrayListExtra(String name) {",
                "    return (ArrayList<String>) extras.get(name);",
                "  }",
                "  public Intent putExtra(String name, Bundle value) { extras.put(name, value); return this; }",
                "  public Bundle getBundleExtra(String name) {",
                "    Object value = extras.get(name);",
                "    return value instanceof Bundle ? (Bundle) value : null;",
                "  }",
                "  public void removeExtra(String name) { extras.remove(name); }",
                "}");
        writeSource(hostOverrides, "io/github/kvelzer/mpvtv/core/NotificationReopenProbe.java",
                "package io.github.kvelzer.mpvtv.core;",
                "import android.content.Context;",
                "import android.content.Intent;",
                "import android.net.Uri;",
                "import java.lang.reflect.Method;",
                "import io.github.kvelzer.mpvtv.PlaybackService;",
                "import io.github.kvelzer.mpvtv.player.MediaEngine;",
                "import io.github.kvelzer.mpvtv.player.PlaybackSession;",
                "import io.github.kvelzer.mpvtv.player.SmbStreamProxy;",
                "public final class NotificationReopenProbe {",
                "  private static int checks;",
                "  private static void check(boolean condition, String message) {",
                "    checks++;",
                "    if (!condition) throw new AssertionError(message);",
                "  }",
                "  public static int run(Context context) throws Exception {",
                "    checks = 0;",
                "    PlaybackService service = new PlaybackService();",
                "    scenario(context, service, \"https://u:p@h/v.mp4\", \"https://h/v.mp4\", \"Basic dTpw\",",
                "        \"https://other:q@h/v.mp4\");",
                "    scenario(context, service, \"https://h/v.mp4|Authorization=x\", \"https://h/v.mp4\", \"x\",",
                "        \"https://h/v.mp4|Authorization=y\");",
                "    queuedScenario(context, service);",
                "    smbLifecycleScenario(context);",
                "    sessionTransitionAndPausedSettingsScenario(context);",
                "    return checks;",
                "  }",
                "  private static void scenario(Context context, PlaybackService service, String raw, String safe,",
                "      String authorization, String changedRaw) throws Exception {",
                "    try {",
                "      NetworkRequest liveRequest = NetworkRequest.create(raw, null, \"\");",
                "      PlaybackSession live = PlaybackSession.obtain(context, Uri.parse(raw), raw, \"Auto\", liveRequest);",
                "      MediaEngine engine = live.engine;",
                "      Method playerIntent = PlaybackService.class.getDeclaredMethod(",
                "          \"playerIntent\", PlaybackSession.class, Uri.class, boolean.class);",
                "      playerIntent.setAccessible(true);",
                "      Intent open = (Intent) playerIntent.invoke(service, live, live.uri, false);",
                "      check(live.isNotificationReattach(open), \"Notification preserves existing activity session\");",
                "      Intent replay = (Intent) playerIntent.invoke(service, live, live.uri, true);",
                "      check(!live.isNotificationReattach(replay), \"Replay is a real override\");",
                "      check(!live.isNotificationReattach(new Intent().setData(open.getData()).putExtra(\"decoder\", \"Auto\")),",
                "          \"Matching external launch is not a notification\");",
                "      check(safe.equals(open.getData().toString()), \"Notification target is sanitized: \" + raw);",
                "      check(safe.equals(open.getStringExtra(\"title\")) && !open.hasExtra(\"headers\"),",
                "          \"Notification intent carries neither inline nor extra credentials: \" + raw);",
                "      NetworkRequest safeRequest = NetworkRequest.create(safe, null, \"\");",
                "      PlaybackSession reopened = PlaybackSession.obtain(",
                "          context, open.getData(), safe, \"Auto\", safeRequest);",
                "      check(reopened == live && reopened.engine == engine,",
                "          \"Safe notification target reuses the live engine: \" + raw);",
                "      check(reopened.networkRequest == liveRequest",
                "              && authorization.equals(reopened.networkRequest.headers.get(\"Authorization\")),",
                "          \"Safe notification target retains in-memory authorization: \" + raw);",
                "      check(hasAuthorization(reopened.headersFor(open.getData()), authorization),",
                "          \"Sanitized active URI resolves live headers: \" + raw);",
                "      check(reopened.headersFor(Uri.parse(\"https://h/other.mp4\")) == null",
                "              && reopened.headersFor(Uri.parse(\"https://other.example/v.mp4\")) == null",
                "              && reopened.headersFor(Uri.parse(changedRaw)) == null,",
                "          \"Active headers are confined to the exact canonical target: \" + raw);",
                "      PlaybackSession changed = PlaybackSession.obtain(context, Uri.parse(changedRaw), changedRaw,",
                "          \"Auto\", NetworkRequest.create(changedRaw, null, \"\"));",
                "      check(changed != live, \"Different explicit credentials or headers replace the session: \" + raw);",
                "      PlaybackSession restored = PlaybackSession.obtain(context, Uri.parse(raw), raw, \"Auto\",",
                "          NetworkRequest.create(raw, null, \"\"));",
                "      String other = \"https://h/other.mp4\";",
                "      PlaybackSession otherSession = PlaybackSession.obtain(context, Uri.parse(other), other,",
                "          \"Auto\", NetworkRequest.create(other, null, \"\"));",
                "      check(otherSession != restored, \"A different URL replaces the live session: \" + raw);",
                "      PlaybackSession restoredAgain = PlaybackSession.obtain(context, Uri.parse(raw), raw, \"Auto\",",
                "          NetworkRequest.create(raw, null, \"\"));",
                "      NetworkRequest altered = NetworkRequest.create(",
                "          safe, new String[] {\"Authorization\", \"different\"}, \"\");",
                "      PlaybackSession alteredSession = PlaybackSession.obtain(",
                "          context, Uri.parse(safe), safe, \"Auto\", altered);",
                "      check(alteredSession != restoredAgain,",
                "          \"Differing explicit headers on a safe URI replace the session: \" + raw);",
                "    } finally {",
                "      PlaybackSession.stop();",
                "    }",
                "  }",
                "  private static final class ReopenActivity extends android.app.Activity {",
                "    private final Context delegate;",
                "    ReopenActivity(Context value) { delegate = value; }",
                "    @Override public android.content.SharedPreferences getSharedPreferences(String name, int mode) {",
                "      return delegate.getSharedPreferences(name, mode);",
                "    }",
                "    @Override public java.io.File getFilesDir() { return delegate.getFilesDir(); }",
                "    @Override public android.content.pm.ApplicationInfo getApplicationInfo() {",
                "      return delegate.getApplicationInfo();",
                "    }",
                "  }",
                "  private static void queuedScenario(Context context, PlaybackService service) throws Exception {",
                "    String raw = \"https://u:p@h/v.mp4|Authorization=Bearer%20tok\";",
                "    String safe = \"https://h/v.mp4\", next = \"https://h/next.mp4\";",
                "    try {",
                "      NetworkRequest liveRequest = NetworkRequest.create(raw, null, \"\");",
                "      PlaybackSession live = PlaybackSession.obtain(context, Uri.parse(raw), raw, \"Auto\", liveRequest);",
                "      live.playbackContext.setQueue(java.util.Arrays.asList(raw, next));",
                "      MediaEngine engine = live.engine;",
                "      Method playerIntent = PlaybackService.class.getDeclaredMethod(",
                "          \"playerIntent\", PlaybackSession.class, Uri.class, boolean.class);",
                "      playerIntent.setAccessible(true);",
                "      Intent open = (Intent) playerIntent.invoke(service, live, Uri.parse(safe), false);",
                "      java.util.List<String> pendingQueue = open.getStringArrayListExtra(\"queue\");",
                "      String serialized = open.getData() + \" \" + open.getStringExtra(\"title\") + \" \" + pendingQueue;",
                "      check(safe.equals(open.getData().toString()) && pendingQueue.equals(java.util.Arrays.asList(safe, next)),",
                "          \"Queued notification PendingIntent retains only sanitized targets\");",
                "      check(!open.hasExtra(\"headers\") && !serialized.contains(\"u:p\")",
                "              && !serialized.contains(\"Authorization\") && !serialized.contains(\"Bearer\"),",
                "          \"Queued notification PendingIntent contains no userinfo or authorization\");",
                "      ReopenActivity activity = new ReopenActivity(context);",
                "      activity.setIntent(open);",
                "      PlaybackSession reopened = PlaybackSession.obtain(activity, open.getData(), safe, \"Auto\",",
                "          NetworkRequest.create(safe, null, \"\"));",
                "      reopened.playbackContext.accept(open, open.getData());",
                "      check(reopened == live && reopened.engine == engine && reopened.networkRequest == liveRequest,",
                "          \"Queued sanitized reopen preserves the live authenticated session\");",
                "      check(reopened.playbackContext.items().equals(java.util.Arrays.asList(raw, next)),",
                "          \"Sanitized PendingIntent queue cannot overwrite the live raw queue\");",
                "      reopened.playbackContext.setQueue(pendingQueue);",
                "      Uri adjacent = reopened.adjacent(true);",
                "      check(adjacent != null && next.equals(adjacent.toString()),",
                "          \"Next matches a sanitized active URI and advances instead of repeating current\");",
                "      reopened.playbackContext.setQueue(java.util.Arrays.asList(raw, next));",
                "      for (int empty = 0; empty < 2; empty++) {",
                "        Intent reopen = (Intent) playerIntent.invoke(service, live, Uri.parse(safe), false);",
                "        if (empty == 0) reopen.removeExtra(\"queue\");",
                "        else reopen.putStringArrayListExtra(\"queue\", new java.util.ArrayList<String>());",
                "        activity.setIntent(reopen);",
                "        PlaybackSession reused = PlaybackSession.obtain(activity, reopen.getData(), safe, \"Auto\",",
                "            NetworkRequest.create(safe, null, \"\"));",
                "        reused.playbackContext.accept(reopen, reopen.getData());",
                "        check(reused == live && reused.playbackContext.items().equals(java.util.Arrays.asList(raw, next)),",
                "            \"Null or empty reopen queue preserves the live raw queue: \" + empty);",
                "      }",
                "    } finally {",
                "      PlaybackSession.stop();",
                "    }",
                "  }",
                "  private static void smbLifecycleScenario(Context context) throws Exception {",
                "    NetworkShareStore.Share share = new NetworkShareStore.Share(",
                "        \"s\", \"Lab\", \"SMB\", \"127.0.0.1\", 445, \"LAB\", \"\", \"\", \"\", false);",
                "    SmbStreamProxy proxy = SmbStreamProxy.startForShare(share, \"LAB\");",
                "    String smbUrl = proxy.register(\"movie.mkv\", \"movie.mkv\");",
                "    try {",
                "      PlaybackSession.obtain(context, Uri.parse(smbUrl), \"movie.mkv\", \"Auto\",",
                "          NetworkRequest.create(smbUrl, null, \"\"));",
                "      check(SmbStreamProxy.hasActiveProxyForUrl(smbUrl), \"SMB proxy active for live session\");",
                "      // Decoder switch on same SMB URI must preserve the active SMB proxy.",
                "      PlaybackSession.obtain(context, Uri.parse(smbUrl), \"movie.mkv\", \"SW\",",
                "          NetworkRequest.create(smbUrl, null, \"\"));",
                "      check(SmbStreamProxy.hasActiveProxyForUrl(smbUrl),",
                "          \"Same-URI decoder switch preserves active SMB proxy\");",
                "      // Replacing with a different URI must stop the previous SMB proxy.",
                "      String other = \"https://h/other.mp4\";",
                "      PlaybackSession.obtain(context, Uri.parse(other), \"other.mp4\", \"Auto\",",
                "          NetworkRequest.create(other, null, \"\"));",
                "      check(!SmbStreamProxy.hasActiveProxyForUrl(smbUrl),",
                "          \"Session replacement with different URI stops previous SMB proxy\");",
                "    } finally {",
                "      PlaybackSession.stop();",
                "      SmbStreamProxy.stopActive();",
                "    }",
                "  }",
                "  private static void sessionTransitionAndPausedSettingsScenario(Context context) throws Exception {",
                "    final String url = \"https://h/transitions.mp4\";",
                "    final java.util.concurrent.atomic.AtomicInteger wakeCount = new java.util.concurrent.atomic.AtomicInteger(0);",
                "    final java.util.concurrent.atomic.AtomicReference<PlaybackSession> lastWoken =",
                "        new java.util.concurrent.atomic.AtomicReference<>();",
                "    final boolean[] playingFlag = {true};",
                "    final long[] posFlag = {15000L};",
                "    android.os.SystemClock.nowMs = 10_000L;",
                "    try {",
                "      PlaybackSession live = PlaybackSession.obtain(context, Uri.parse(url), \"Transitions\", \"Auto\",",
                "          NetworkRequest.create(url, null, \"\"));",
                "      live.engine = new io.github.kvelzer.mpvtv.player.PlatformEngine(context) {",
                "        @Override public boolean isReady() { return true; }",
                "        @Override public boolean isPlaying() { return playingFlag[0]; }",
                "        @Override public long position() { return posFlag[0]; }",
                "        @Override public long duration() { return 600_000L; }",
                "        @Override public void play() { playingFlag[0] = true; }",
                "        @Override public void pause() { playingFlag[0] = false; }",
                "        @Override public boolean seekExact(long millis) { posFlag[0] = millis; return true; }",
                "        @Override public boolean seekKeyframe(long millis) { posFlag[0] = millis; return true; }",
                "      };",
                "      live.beginPlayback();",
                "      PlaybackSession.setStateListener(null);",
                "      live.requestPause();",
                "      live.requestPlay();",
                "      live.setActivityAttached(true);",
                "      check(wakeCount.get() == 0, \"No wake fired when PlaybackService is absent\");",
                "      PlaybackSession.StateListener active = new PlaybackSession.StateListener() {",
                "        @Override public void onPlaybackStateChanged(PlaybackSession s) {",
                "          wakeCount.incrementAndGet();",
                "          lastWoken.set(s);",
                "        }",
                "      };",
                "      PlaybackSession.StateListener stale = new PlaybackSession.StateListener() {",
                "        @Override public void onPlaybackStateChanged(PlaybackSession s) { }",
                "      };",
                "      PlaybackSession.setStateListener(active);",
                "      PlaybackSession.clearStateListener(stale);",
                "      live.requestPause();",
                "      check(wakeCount.get() == 1 && lastWoken.get() == live, \"Pause wakes active service immediately\");",
                "      live.requestPlay();",
                "      check(wakeCount.get() == 2, \"Play wakes active service immediately\");",
                "      live.seekExact(45_000L);",
                "      check(wakeCount.get() == 3 && posFlag[0] == 45_000L, \"Seek wakes active service immediately\");",
                "      live.setActivityAttached(false);",
                "      check(wakeCount.get() == 4 && !live.activityAttached, \"Detach wakes active service immediately\");",
                "      live.setActivityAttached(false);",
                "      check(wakeCount.get() == 4, \"Idempotent detach does not spuriously wake service\");",
                "      live.setSleepTimer(15);",
                "      check(wakeCount.get() == 5 && live.hasSleepTimer(), \"Sleep timer wakes active service immediately\");",
                "      live.requestPause();",
                "      live.save();",
                "      io.github.kvelzer.mpvtv.core.PlaybackStateStore store = new io.github.kvelzer.mpvtv.core.PlaybackStateStore(context);",
                "      io.github.kvelzer.mpvtv.core.PlaybackStateStore.State initialRead = store.read(Uri.parse(url));",
                "      check(Math.abs(initialRead.playbackSpeed - 1.0) < 0.001 && initialRead.audioOffsetMs == 0L,",
                "          \"Initial paused state saved\");",
                "      android.os.SystemClock.nowMs += 60_000L;",
                "      check(live.pendingSettingsSaveDelayMs() == 0L, \"Unchanged paused settings report 0 delay\");",
                "      String rawBeforeIdle = context.getSharedPreferences(\"media-state-v1\", 0)",
                "          .getString(\"uri:\" + url, null);",
                "      live.savePeriodicAsync();",
                "      String rawAfterIdle = context.getSharedPreferences(\"media-state-v1\", 0)",
                "          .getString(\"uri:\" + url, null);",
                "      check(rawBeforeIdle != null && rawBeforeIdle.equals(rawAfterIdle),",
                "          \"Unchanged paused periodic check performs zero writes\");",
                "      for (int i = 1; i <= 10; i++) {",
                "        android.os.SystemClock.nowMs += 50L;",
                "        live.state.playbackSpeed = 1.0 + i * 0.05;",
                "        live.state.audioOffsetMs = i * 50L;",
                "        live.notifySettingsChanged();",
                "        live.savePeriodicAsync();",
                "      }",
                "      io.github.kvelzer.mpvtv.core.PlaybackStateStore.State midDrag = store.read(Uri.parse(url));",
                "      check(Math.abs(midDrag.playbackSpeed - 1.0) < 0.001 && midDrag.audioOffsetMs == 0L,",
                "          \"Rapid slider/offset drag writes zero times before debounce window\");",
                "      long remDelay = live.pendingSettingsSaveDelayMs();",
                "      check(remDelay > 0L && remDelay <= 1000L, \"Pending settings debounce schedules <=1s wake\");",
                "      android.os.SystemClock.nowMs += 1000L;",
                "      live.savePeriodicAsync();",
                "      io.github.kvelzer.mpvtv.core.PlaybackStateStore.State persisted = store.read(Uri.parse(url));",
                "      check(Math.abs(persisted.playbackSpeed - 1.5) < 0.001 && persisted.audioOffsetMs == 500L,",
                "          \"Paused speed and audio offset persisted after debounce without position movement\");",
                "      check(live.pendingSettingsSaveDelayMs() == 0L, \"Clean after debounced settings checkpoint\");",
                "      long fp0 = live.state.settingsFingerprint();",
                "      live.state.subtitleSyncMs = 250L;",
                "      check(live.state.settingsFingerprint() != fp0, \"settingsFingerprint detects subtitleSyncMs\");",
                "      long fp1 = live.state.settingsFingerprint();",
                "      live.state.zoomMode = 2;",
                "      check(live.state.settingsFingerprint() != fp1, \"settingsFingerprint detects zoomMode\");",
                "      long fp2 = live.state.settingsFingerprint();",
                "      live.state.repeatA = 1000L; live.state.repeatB = 5000L;",
                "      check(live.state.settingsFingerprint() != fp2, \"settingsFingerprint detects A-B repeat\");",
                "      long fp3 = live.state.settingsFingerprint();",
                "      live.state.positionMs = 99999L; live.state.lastWatchMs = 99999L;",
                "      check(live.state.settingsFingerprint() == fp3, \"settingsFingerprint ignores positionMs/lastWatchMs\");",
                "      live.playbackContext.setQueue(java.util.Arrays.asList(\"file:///a.mkv\", \"file:///b.mkv\", \"file:///c.mkv\"));",
                "      check(live.playbackContext.queueSize() == 3 && \"file:///b.mkv\".equals(live.playbackContext.queueItem(1)),",
                "          \"Zero-copy queueSize()/queueItem() expose exact items\");",
                "      check(live.playbackContext.queueSignature() == io.github.kvelzer.mpvtv.core.PlaybackServicePolicy.queueSignature(live.playbackContext.items()),",
                "          \"Zero-copy queueSignature() matches list signature\");",
                "      int sigBeforeMove = live.playbackContext.queueSignature();",
                "      live.playbackContext.moveItem(0, 2);",
                "      check(live.playbackContext.queueSignature() == io.github.kvelzer.mpvtv.core.PlaybackServicePolicy.queueSignature(live.playbackContext.items())",
                "              && live.playbackContext.queueSignature() != sigBeforeMove,",
                "          \"Zero-copy queueSignature() tracks moveItem()\");",
                "      live.playbackContext.removeItem(1);",
                "      check(live.playbackContext.queueSignature() == io.github.kvelzer.mpvtv.core.PlaybackServicePolicy.queueSignature(live.playbackContext.items()),",
                "          \"Zero-copy queueSignature() tracks removeItem()\");",
                "      PlaybackSession.clearStateListener(active);",
                "      int countAfterClear = wakeCount.get();",
                "      live.requestPlay();",
                "      check(wakeCount.get() == countAfterClear, \"Cleared listener receives zero further wakes\");",
                "    } finally {",
                "      PlaybackSession.setStateListener(null);",
                "      PlaybackSession.stop();",
                "    }",
                "  }",
                "  private static boolean hasAuthorization(String[] headers, String expected) {",
                "    if (headers == null) return false;",
                "    for (int i = 0; i + 1 < headers.length; i += 2)",
                "      if (\"Authorization\".equalsIgnoreCase(headers[i]) && expected.equals(headers[i + 1])) return true;",
                "    return false;",
                "  }",
                "}");
    }

    private static void writeSource(File root, String relative, String... lines) throws IOException {
        File output = new File(root, relative);
        File parent = output.getParentFile();
        if (!parent.mkdirs() && !parent.isDirectory()) throw new IOException("Cannot create " + parent);
        Files.write(output.toPath(), (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private static void collectJava(File directory, List<String> sources) {
        File[] files = directory.listFiles();
        if (files == null) throw new AssertionError("Source directory unavailable: " + directory);
        Arrays.sort(files);
        for (File file : files) {
            if (file.isDirectory()) collectJava(file, sources);
            else if (file.getName().endsWith(".java")) sources.add(file.getAbsolutePath());
        }
    }

    private static void putPreference(Class<?> preferencesType, Class<?> editorType, Object preferences,
            String key, String value) throws Exception {
        Object editor = preferencesType.getMethod("edit").invoke(preferences);
        editorType.getMethod("putString", String.class, String.class).invoke(editor, key, value);
        check((Boolean) editorType.getMethod("commit").invoke(editor), "Seed legacy " + key);
    }

    private static String preference(Class<?> type, Object preferences, String key) throws Exception {
        return (String) type.getMethod("getString", String.class, String.class).invoke(preferences, key, "");
    }

    private static void protocolCandidates(File manifestPath) throws Exception {
        Document manifest = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifestPath);
        NodeList nodes = manifest.getElementsByTagName("data");
        String[] protocols = {"http", "https", "rtsp", "rtp", "udp", "ftp"};
        for (String protocol : protocols) {
            boolean declared = false;
            for (int i = 0; i < nodes.getLength(); i++) {
                Element data = (Element) nodes.item(i);
                if (protocol.equals(data.getAttribute("android:scheme"))) declared = true;
            }
            check(declared, protocol + ": browsable v1.0 protocol remains declared");

            NetworkRequest request = NetworkRequest.create(
                    protocol + "://127.0.0.1:12345/stream|X-Protocol=" + protocol,
                    null, null);
            check(request.url.equals(protocol + "://127.0.0.1:12345/stream"),
                    protocol + ": request preparation removes only the header suffix");
            check("keep-alive".equals(request.headers.get("Connection")),
                    protocol + ": candidate receives the network connection header");
            check(NetworkRequest.DEFAULT_AGENT.equals(request.headers.get("User-Agent")),
                    protocol + ": candidate receives the replacement user agent");
            check(protocol.equals(request.headers.get("X-Protocol")),
                    protocol + ": candidate preserves its controlled suffix header");
        }
        for (String pruned : new String[] {"rtmp", "mms"}) {
            boolean declared = false;
            for (int i = 0; i < nodes.getLength(); i++) {
                Element data = (Element) nodes.item(i);
                if (pruned.equals(data.getAttribute("android:scheme"))) declared = true;
            }
            check(!declared, pruned + ": unverified scheme pruned from v1.0 manifest");
        }
        NetworkRequest local = NetworkRequest.create("file:///tmp/movie|X-Protocol=file", null, null);
        check(local.url.endsWith("|X-Protocol=file") && local.headers.isEmpty(),
                "Local input is not reclassified as a network protocol");
        NetworkRequest undeclared = NetworkRequest.create("gopher://example.test/stream|X-Test=value", null, null);
        check(undeclared.url.endsWith("|X-Test=value") && undeclared.headers.isEmpty(),
                "An undeclared scheme receives no unsupported network preparation claim");
    }

    private static void providerBehavior(FixtureServer fixture, File temporary) throws Exception {
        File cache = new File(temporary, "cache");
        SubtitleSearchProvider.Config config = new SubtitleSearchProvider.Config();
        config.endpoint = fixture.base() + "/search";
        config.apiKey = "controlled-key";
        config.bearerToken = "controlled-token";
        config.apiKeyHeader = "X-Test-Key";
        config.downloadDir = cache;
        config.connectTimeoutMs = 2000;
        config.readTimeoutMs = 2000;
        SubtitleSearchProvider provider = new SubtitleSearchProvider(config);

        List<SubtitleSearchProvider.Result> generic = provider.search(
                "Fixture title", "en,es", "0123456789abcdef", 1234, new Cancellation());
        check(generic.size() == 1, "Generic controlled search returns one normalized result");
        SubtitleSearchProvider.Result selected = generic.get(0);
        check(selected.id.equals("one") && selected.title.equals("Fixture")
                        && selected.language.equals("en") && selected.fileName.equals("fixture.srt"),
                "Generic result fields retain provider metadata");
        check(selected.downloadUrl.equals(fixture.base() + "/subtitle.srt"),
                "Generic relative download URL resolves against the configured endpoint");
        check(fixture.lastTarget.contains("query=Fixture+title")
                        && fixture.lastTarget.contains("languages=en%2Ces")
                        && fixture.lastTarget.contains("moviehash=0123456789abcdef")
                        && fixture.lastTarget.contains("moviebytesize=1234"),
                "Search encodes query, languages, media hash, and media size");
        check("controlled-key".equals(fixture.lastApiKey)
                        && "Bearer controlled-token".equals(fixture.lastAuthorization),
                "Only controlled user-owned credentials are sent to the loopback provider");

        File downloaded = provider.download(selected, new Cancellation());
        check(downloaded.isFile() && downloaded.getParentFile().equals(cache)
                        && downloaded.getName().endsWith("-fixture.srt"),
                "Successful generic download commits a unique cache file");
        check(Arrays.equals(SUBTITLE, Files.readAllBytes(downloaded.toPath())),
                "Gzip download yields the exact controlled subtitle bytes");
        check(cacheFiles(cache).length == 1 && !cacheFiles(cache)[0].endsWith(".part"),
                "Successful download leaves one committed file and no staging file");

        config.kind = SubtitleSearchProvider.Kind.OPENSUBTITLES_REST;
        config.endpoint = fixture.base() + "/api/v1";
        config.apiKeyHeader = "Api-Key";
        List<SubtitleSearchProvider.Result> rest = provider.search(
                "Fixture Movie", "EN, sk ", "0123456789ABCDEF", 0, new Cancellation());
        check(fixture.lastTarget.equals("/api/v1/subtitles?languages=en%2Csk&moviehash=0123456789abcdef&query=fixture+movie"),
                "OpenSubtitles REST sorts and lowercases search query parameters to avoid 301 redirects");
        check("application/json".equals(fixture.lastAccept)
                        && "mpvTV/1.0".equals(fixture.lastUserAgent),
                "OpenSubtitles REST sends Accept: application/json and mpvTV/1.0 User-Agent");
        check(rest.size() == 1 && rest.get(0).fileId == 42 && rest.get(0).id.equals("99"),
                "Loopback REST normalization keeps nested file ID separate from subtitle ID");
        check(rest.get(0).hashMatch && rest.get(0).hearingImpaired
                        && rest.get(0).title.equals("REST fixture"),
                "Loopback REST normalization retains match and accessibility metadata");
        File restDownload = provider.download(rest.get(0), new Cancellation());
        check(restDownload.isFile() && restDownload.getName().endsWith("-rest.srt")
                        && Arrays.equals(SUBTITLE, Files.readAllBytes(restDownload.toPath())),
                "Loopback REST ticket downloads the selected controlled file");
        check("POST".equals(fixture.ticketMethod) && fixture.ticketBody.equals("{\"file_id\":42}"),
                "REST download ticket posts the nested file_id, never a live account request");

        // Verify OpenSubtitles /login, VIP base_url resolution, and automatic 401 refresh.
        SubtitleSearchProvider.Config loginCfg = new SubtitleSearchProvider.Config();
        loginCfg.kind = SubtitleSearchProvider.Kind.OPENSUBTITLES_REST;
        loginCfg.endpoint = fixture.base() + "/api/v1";
        loginCfg.apiKey = "controlled-key";
        loginCfg.username = "demo-user";
        loginCfg.password = "demo-pass";
        loginCfg.downloadDir = new File(temporary, "login-cache");
        final SubtitleSearchProvider.LoginResult[] observedSession = new SubtitleSearchProvider.LoginResult[1];
        loginCfg.sessionListener = new SubtitleSearchProvider.SessionListener() {
            @Override public void onSessionUpdated(SubtitleSearchProvider.LoginResult session) {
                observedSession[0] = session;
            }
        };
        SubtitleSearchProvider loginProvider = new SubtitleSearchProvider(loginCfg);
        fixture.requireFreshToken = true;
        try {
            File autoLoginDownload = loginProvider.download(rest.get(0), new Cancellation());
            check(autoLoginDownload.isFile() && fixture.loginRequests.get() == 1
                            && observedSession[0] != null && "fresh-jwt".equals(observedSession[0].token)
                            && observedSession[0].allowedDownloads == 100
                            && "VIP Member".equals(observedSession[0].level),
                    "OpenSubtitles download auto-logs in with username/password and updates session listener");
            loginCfg.bearerToken = "expired-jwt";
            File refreshedDownload = loginProvider.download(rest.get(0), new Cancellation());
            check(refreshedDownload.isFile() && fixture.loginRequests.get() == 2
                            && "fresh-jwt".equals(loginCfg.bearerToken),
                    "OpenSubtitles download auto-refreshes expired JWT on HTTP 401 and retries");
        } finally {
            fixture.requireFreshToken = false;
        }
        // Anonymous mode omits Authorization, skips /login, and bypasses cached VIP baseUrl on search & download.
        int loginsBeforeAnon = fixture.loginRequests.get();
        loginCfg.anonymousDownloads = true;
        loginCfg.baseUrl = "https://vip-api.opensubtitles.com/api/v1";
        List<SubtitleSearchProvider.Result> anonSearch = loginProvider.search("Clip", "en", null, 0, new Cancellation());
        check(anonSearch.size() == 1 && fixture.loginRequests.get() == loginsBeforeAnon
                        && fixture.lastAuthorization.isEmpty() && "controlled-key".equals(fixture.lastApiKey),
                "OpenSubtitles anonymous search sends only Api-Key without Authorization and bypasses cached VIP baseUrl");
        File anonDownload = loginProvider.download(rest.get(0), new Cancellation());
        check(anonDownload.isFile() && fixture.loginRequests.get() == loginsBeforeAnon
                        && fixture.ticketAuthorization.isEmpty() && "controlled-key".equals(fixture.ticketApiKey),
                "OpenSubtitles anonymous download sends only Api-Key without Authorization or /login");
        fixture.requireFreshToken = true;
        try {
            expectProviderError(SubtitleSearchProvider.Error.AUTHORIZATION, "HTTP 401",
                    () -> loginProvider.download(rest.get(0), new Cancellation()));
            check(fixture.loginRequests.get() == loginsBeforeAnon,
                    "Rejected anonymous download returns AUTHORIZATION without triggering /login even when credentials are saved");
        } finally {
            fixture.requireFreshToken = false;
        }
        // Re-enabling authenticated mode resumes JWT auth and automatic /login refresh.
        loginCfg.anonymousDownloads = false;
        loginCfg.baseUrl = "";
        loginCfg.bearerToken = "";
        fixture.requireFreshToken = true;
        try {
            File reAuthDownload = loginProvider.download(rest.get(0), new Cancellation());
            check(reAuthDownload.isFile() && fixture.loginRequests.get() == loginsBeforeAnon + 1
                            && "Bearer fresh-jwt".equals(fixture.ticketAuthorization),
                    "Re-enabling authenticated mode resumes /login and Bearer authorization");
        } finally {
            fixture.requireFreshToken = false;
        }
        // Non-loopback cleartext HTTP OpenSubtitles endpoint must be rejected to protect credentials.
        SubtitleSearchProvider.Config httpOsCfg = new SubtitleSearchProvider.Config();
        httpOsCfg.kind = SubtitleSearchProvider.Kind.OPENSUBTITLES_REST;
        httpOsCfg.endpoint = "http://api.opensubtitles.com/api/v1";
        httpOsCfg.apiKey = "controlled-key";
        expectProviderError(SubtitleSearchProvider.Error.CONFIGURATION, "HTTPS",
                () -> new SubtitleSearchProvider(httpOsCfg).search("Clip", "en", null, 0, new Cancellation()));
        check(SubtitleSearchProvider.sameOrigin("https://api.opensubtitles.com/api/v1", "https://api.opensubtitles.com/other")
                        && !SubtitleSearchProvider.sameOrigin("https://api.opensubtitles.com/api/v1", "https://evil.example/api/v1")
                        && !SubtitleSearchProvider.sameOrigin("https://api.opensubtitles.com/api/v1", "http://api.opensubtitles.com/api/v1"),
                "sameOrigin enforces matching scheme, host, and port for credential origin checks");
        check("https://vip-api.opensubtitles.com/api/v1".equals(
                        SubtitleSearchProvider.resolveBaseUrl(
                                SubtitleSearchProvider.DEFAULT_OPENSUBTITLES_ENDPOINT, "vip-api.opensubtitles.com"))
                        && SubtitleSearchProvider.resolveBaseUrl(
                                SubtitleSearchProvider.DEFAULT_OPENSUBTITLES_ENDPOINT, "evil.example.com").isEmpty()
                        && SubtitleSearchProvider.resolveBaseUrl(
                                SubtitleSearchProvider.DEFAULT_OPENSUBTITLES_ENDPOINT, "http://vip-api.opensubtitles.com/api/v1").isEmpty(),
                "OpenSubtitles base_url resolves trusted VIP hosts and rejects untrusted or downgraded URLs");

        String[] retained = cacheFiles(cache);
        config.kind = SubtitleSearchProvider.Kind.GENERIC_JSON;
        config.apiKeyHeader = "X-Test-Key";

        config.endpoint = fixture.base() + "/unauthorized";
        SubtitleSearchProvider.ProviderException unauthorized = expectProviderError(
                SubtitleSearchProvider.Error.AUTHORIZATION, "HTTP 401",
                () -> provider.search("test", "en", null, 0, new Cancellation()));
        check(unauthorized.httpStatus == 401, "HTTP 401 remains distinguishable from other provider failures");

        config.endpoint = fixture.base() + "/limited";
        SubtitleSearchProvider.ProviderException limited = expectProviderError(
                SubtitleSearchProvider.Error.LIMIT, "HTTP 429",
                () -> provider.search("test", "en", null, 0, new Cancellation()));
        check(limited.httpStatus == 429, "HTTP 429 retains its limit status");

        config.endpoint = fixture.base() + "/invalid";
        expectProviderError(SubtitleSearchProvider.Error.RESPONSE, "Invalid JSON",
                () -> provider.search("test", "en", null, 0, new Cancellation()));

        config.endpoint = fixture.base() + "/empty";
        check(provider.search("test", "en", null, 0, new Cancellation()).isEmpty(),
                "A valid empty result array is empty, not an invalid-response error");

        SubtitleSearchProvider.Config offlineConfig = new SubtitleSearchProvider.Config();
        offlineConfig.endpoint = "http://127.0.0.1:" + unusedLocalPort() + "/search";
        offlineConfig.downloadDir = cache;
        offlineConfig.connectTimeoutMs = 500;
        offlineConfig.readTimeoutMs = 500;
        SubtitleSearchProvider offline = new SubtitleSearchProvider(offlineConfig);
        SubtitleSearchProvider.ProviderException disconnected = expectProviderError(
                SubtitleSearchProvider.Error.NETWORK, "Offline loopback endpoint",
                () -> offline.search("test", "en", null, 0, new Cancellation()));
        check(disconnected.httpStatus == 0, "Offline failure has no fabricated HTTP status");

        config.endpoint = fixture.base() + "/search";
        SubtitleSearchProvider.Result emptyDownload = new SubtitleSearchProvider.Result(
                "empty", "Empty", "en", "empty.srt", fixture.base() + "/empty-download",
                -1, false, false);
        expectProviderError(SubtitleSearchProvider.Error.NOT_FOUND, "Empty download",
                () -> provider.download(emptyDownload, new Cancellation()));
        check(Arrays.equals(retained, cacheFiles(cache)),
                "Empty download removes staging and retains prior cache files without a new attachment");

        File cacheBlocker = new File(temporary, "cache-blocker");
        Files.write(cacheBlocker.toPath(), new byte[]{1});
        config.downloadDir = cacheBlocker;
        int beforeWrite = fixture.requests.get();
        expectProviderError(SubtitleSearchProvider.Error.WRITE, "Uncreatable cache directory",
                () -> provider.download(selected, new Cancellation()));
        check(fixture.requests.get() == beforeWrite,
                "A local cache write failure occurs before any provider download request");
        check(Arrays.equals(retained, cacheFiles(cache)),
                "Write failure does not alter previously committed subtitles");

        config.downloadDir = cache;
        int beforeCancel = fixture.requests.get();
        Cancellation cancelled = new Cancellation();
        cancelled.cancel();
        expectProviderError(SubtitleSearchProvider.Error.CANCELLED, "Pre-cancelled search",
                () -> provider.search("test", "en", null, 0, cancelled));
        expectProviderError(SubtitleSearchProvider.Error.CANCELLED, "Pre-cancelled download",
                () -> provider.download(selected, cancelled));
        check(fixture.requests.get() == beforeCancel && Arrays.equals(retained, cacheFiles(cache)),
                "Cancellation performs no request and leaves no new cache attachment");

        config.kind = SubtitleSearchProvider.Kind.OPENSUBTITLES_REST;
        config.endpoint = fixture.base() + "/api/v1";
        config.apiKey = "";
        int beforeConfiguration = fixture.requests.get();
        expectProviderError(SubtitleSearchProvider.Error.CONFIGURATION, "Missing local REST API key",
                () -> provider.search("test", "en", null, 0, new Cancellation()));
        check(fixture.requests.get() == beforeConfiguration,
                "Missing REST credentials fail locally; the deferred live account is never contacted");
        check(Arrays.equals(retained, cacheFiles(cache)),
                "All controlled failures retain exactly the two earlier successful cache files");
    }

    private static int unusedLocalPort() throws IOException {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            return socket.getLocalPort();
        }
    }

    private static String[] cacheFiles(File cache) {
        String[] names = cache.list();
        if (names == null) throw new AssertionError("Cache directory unavailable: " + cache);
        Arrays.sort(names);
        return names;
    }

    private static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        if (!file.delete() && file.exists()) file.deleteOnExit();
    }

    private static final class FixtureServer implements AutoCloseable {
        private final HttpServer server;
        final CountDownLatch partial = new CountDownLatch(1), resume = new CountDownLatch(1);
        final AtomicInteger requests = new AtomicInteger(), singleUse = new AtomicInteger(), loginRequests = new AtomicInteger();
        volatile boolean requireFreshToken = false;
        volatile String lastTarget = "", lastApiKey = "", lastAuthorization = "", lastAccept = "", lastUserAgent = "";
        volatile String ticketMethod = "", ticketBody = "", ticketApiKey = "", ticketAuthorization = "";

        FixtureServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", new HttpHandler() {
                @Override public void handle(HttpExchange exchange) throws IOException { serve(exchange); }
            });
            server.start();
        }

        String base() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

        private void serve(HttpExchange exchange) throws IOException {
            requests.incrementAndGet();
            lastTarget = exchange.getRequestURI().toString();
            lastApiKey = value(exchange.getRequestHeaders().getFirst("X-Test-Key"));
            if (lastApiKey.isEmpty()) lastApiKey = value(exchange.getRequestHeaders().getFirst("Api-Key"));
            lastAuthorization = value(exchange.getRequestHeaders().getFirst("Authorization"));
            lastAccept = value(exchange.getRequestHeaders().getFirst("Accept"));
            lastUserAgent = value(exchange.getRequestHeaders().getFirst("User-Agent"));
            String requestBody = new String(readAll(exchange.getRequestBody()), StandardCharsets.UTF_8);
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/api/v1/download")) {
                ticketMethod = exchange.getRequestMethod();
                ticketBody = requestBody;
                ticketApiKey = lastApiKey;
                ticketAuthorization = lastAuthorization;
            }
            if (path.equals("/api/v1/login")) {
                loginRequests.incrementAndGet();
                if ("POST".equals(exchange.getRequestMethod()) && requestBody.contains("\"demo-user\"")
                        && requestBody.contains("\"demo-pass\"") && lastAuthorization.isEmpty()) {
                    respond(exchange, 200, ("{\"token\":\"fresh-jwt\",\"base_url\":\"127.0.0.1:"
                            + server.getAddress().getPort()
                            + "\",\"user\":{\"allowed_downloads\":100,\"level\":\"VIP Member\"}}")
                            .getBytes(StandardCharsets.UTF_8), false);
                } else {
                    respond(exchange, 401, "{}".getBytes(StandardCharsets.UTF_8), false);
                }
            } else if (path.equals("/slow.srt")) {
                exchange.sendResponseHeaders(200, SUBTITLE.length);
                try (java.io.OutputStream out = exchange.getResponseBody()) {
                    out.write(SUBTITLE, 0, 1);
                    out.flush();
                    partial.countDown();
                    resume.await(2, TimeUnit.SECONDS);
                    out.write(SUBTITLE, 1, SUBTITLE.length - 1);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            } else if (path.equals("/once.srt")) {
                respond(exchange, singleUse.incrementAndGet() == 1 ? 200 : 410, SUBTITLE, false);
            } else if (path.equals("/search")) {
                respond(exchange, 200, ("{\"data\":[{\"id\":\"one\",\"title\":\"Fixture\","
                        + "\"language\":\"en\",\"file_name\":\"fixture.srt\","
                        + "\"download_url\":\"/subtitle.srt\"}]}").getBytes(StandardCharsets.UTF_8), false);
            } else if (path.equals("/api/v1/subtitles")) {
                respond(exchange, 200, ("{\"data\":[{\"id\":\"99\",\"attributes\":{"
                        + "\"release\":\"REST fixture\",\"language\":\"en\","
                        + "\"moviehash_match\":true,\"hearing_impaired\":true,"
                        + "\"files\":[{\"file_id\":42,\"file_name\":\"rest.srt\"}]}}]}")
                        .getBytes(StandardCharsets.UTF_8), false);
            } else if (path.equals("/api/v1/download")) {
                if (requireFreshToken && !"Bearer fresh-jwt".equals(lastAuthorization)) {
                    respond(exchange, 401, "{}".getBytes(StandardCharsets.UTF_8), false);
                } else {
                    respond(exchange, 200, ("{\"link\":\"" + base() + "/subtitle.srt\","
                            + "\"file_name\":\"rest.srt\"}").getBytes(StandardCharsets.UTF_8), false);
                }
            } else if (path.equals("/subtitle.srt")) {
                respond(exchange, 200, SUBTITLE, true);
            } else if (path.equals("/unauthorized")) {
                respond(exchange, 401, new byte[]{'{', '}'}, false);
            } else if (path.equals("/limited")) {
                respond(exchange, 429, new byte[]{'{', '}'}, false);
            } else if (path.equals("/invalid")) {
                respond(exchange, 200, "{\"data\":".getBytes(StandardCharsets.UTF_8), false);
            } else if (path.equals("/empty")) {
                respond(exchange, 200, "{\"data\":[]}".getBytes(StandardCharsets.UTF_8), false);
            } else if (path.equals("/empty-download")) {
                respond(exchange, 200, new byte[0], false);
            } else {
                respond(exchange, 404, new byte[0], false);
            }
        }

        private static String value(String value) { return value == null ? "" : value; }

        private static byte[] readAll(InputStream input) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            int count;
            while ((count = input.read(buffer)) >= 0) bytes.write(buffer, 0, count);
            return bytes.toByteArray();
        }

        private static void respond(HttpExchange exchange, int status, byte[] plain, boolean gzip)
                throws IOException {
            byte[] body = plain;
            if (gzip) {
                ByteArrayOutputStream compressed = new ByteArrayOutputStream();
                try (GZIPOutputStream output = new GZIPOutputStream(compressed)) { output.write(plain); }
                body = compressed.toByteArray();
                exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            }
            exchange.getResponseHeaders().set("Content-Type", gzip ? "text/plain" : "application/json");
            exchange.getResponseHeaders().set("Connection", "close");
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                try (OutputStream output = exchange.getResponseBody()) { output.write(body); }
            } else {
                exchange.close();
            }
        }

        @Override public void close() { server.stop(0); }
    }
}
