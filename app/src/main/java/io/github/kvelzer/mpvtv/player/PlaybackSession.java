// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.player;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import io.github.kvelzer.mpvtv.core.PlaybackServicePolicy;
import io.github.kvelzer.mpvtv.core.PlaybackStateStore;
import io.github.kvelzer.mpvtv.core.AudioEffects;
import io.github.kvelzer.mpvtv.core.SeekTarget;
import io.github.kvelzer.mpvtv.core.DirectoryMutationGuard;
/** Single app session retained across activity recreation and background playback. */
public final class PlaybackSession {
  /** Listener registered only while PlaybackService is alive; never starts an absent service. */
  public interface StateListener {
    void onPlaybackStateChanged(PlaybackSession session);
  }
  private static volatile StateListener stateListener;
  public static void setStateListener(StateListener listener) {
    stateListener = listener;
  }
  public static void clearStateListener(StateListener listener) {
    if (stateListener == listener) stateListener = null;
  }
  private static final ExecutorService TEARDOWN = createTeardownExecutor();
  private static ExecutorService createTeardownExecutor() {
    ThreadPoolExecutor exec = new ThreadPoolExecutor(1, 1, 15L, TimeUnit.SECONDS,
        new LinkedBlockingQueue<Runnable>(), r -> {
          Thread t = new Thread(r, "mpvtv-session-teardown");
          t.setDaemon(true);
          return t;
        });
    exec.allowCoreThreadTimeOut(true);
    return exec;
  }
  private static PlaybackSession current;
  private static Future<?> pendingTeardown;
  public MediaEngine engine;
  public Uri uri;
  public io.github.kvelzer.mpvtv.core.NetworkRequest networkRequest;
  public String title, decoder;
  public final io.github.kvelzer.mpvtv.core.PlaybackContext playbackContext = new io.github.kvelzer.mpvtv.core.PlaybackContext();
  public PlaybackStateStore.State state;
  private final PlaybackStateStore store;
  private PlaybackFocus focus;
  private final Context context;
  private final DirectoryMutationGuard.SessionLease directoryLease;
  public AudioEffects.State audioEffects;
  private AudioEffects.State appliedAudioState;
  private String appliedAudioFilters;
  public double temporaryPlaybackSpeed;
  private boolean trackingPosition;
  private boolean ended;
  private long sleepDeadline;
  private boolean hasSavedSnapshot;
  private String lastSavedUri;
  private long lastSavedPosMs;
  private long lastSavedElapsedMs;
  private long lastSavedSettingsFingerprint;
  private long pendingSettingsFingerprint;
  private long lastSettingsChangeElapsedMs;
  public volatile boolean activityAttached;

  private void notifyStateChanged() {
    StateListener listener = stateListener;
    if (listener != null) listener.onPlaybackStateChanged(this);
  }
  public void setActivityAttached(boolean attached) {
    if (activityAttached != attached) {
      activityAttached = attached;
      notifyStateChanged();
    }
  }
  /** Wake an already-active PlaybackService immediately on activity-local transport transitions. */
  public void notifyPlaybackTransition() {
    notifyStateChanged();
  }
  /**
   * Record a user setting mutation (speed, offsets, zoom/aspect, A-B repeat, tracks, etc.)
   * and wake any active PlaybackService so MediaSession stays fresh while disk persistence
   * coalesces rapid slider/repeat edits via SETTINGS_SAVE_DEBOUNCE_MS.
   */
  public void notifySettingsChanged() {
    if (state != null) {
      long fp = state.settingsFingerprint();
      long now = android.os.SystemClock.elapsedRealtime();
      if (fp != pendingSettingsFingerprint || fp != lastSavedSettingsFingerprint) {
        pendingSettingsFingerprint = fp;
        lastSettingsChangeElapsedMs = now;
      }
    }
    notifyStateChanged();
  }
  /**
   * Remaining milliseconds until a debounced settings-only checkpoint should run,
   * 0 when settings are clean, or -1 when dirty and ready to persist now.
   */
  public long pendingSettingsSaveDelayMs() {
    if (engine == null || ended || !trackingPosition || !engine.isReady() || state == null) return 0L;
    long fp = state.settingsFingerprint();
    long now = android.os.SystemClock.elapsedRealtime();
    if (fp != pendingSettingsFingerprint) {
      pendingSettingsFingerprint = fp;
      lastSettingsChangeElapsedMs = now;
    }
    return PlaybackServicePolicy.settingsSaveActionMs(
        hasSavedSnapshot, lastSavedSettingsFingerprint, fp, lastSettingsChangeElapsedMs, now);
  }
  private PlaybackSession(Context c, Uri uri, String title, String decoder, io.github.kvelzer.mpvtv.core.NetworkRequest request,
      DirectoryMutationGuard.SessionLease directoryLease) {
    this.directoryLease = directoryLease;
    try {
    this.context = c.getApplicationContext();
    this.uri = uri;
    this.networkRequest = request;
    this.title = title;
    this.decoder = decoder;
    store = new PlaybackStateStore(c);
    state = store.read(uri);
    audioEffects = AudioEffects.read(store.preferences());
    engine = MpvEngine.available() ? new MpvEngine(c, decoder) : new PlatformEngine(c);
    if (engine instanceof MpvEngine) {
      MpvEngine nativeEngine = (MpvEngine) engine;
      nativeEngine.enablePropertyCache();
      if (requiresSoftwareRenderer(c, decoder)) nativeEngine.enableSoftwareRenderer();
      else if (("HW".equals(decoder) || "Auto".equals(decoder)) && !isEmulatedGraphics())
        nativeEngine.enableNativeHardwareSurface();
    }
    focus = new PlaybackFocus(c, store.preferences(), engine);
    } catch (RuntimeException | Error failure) {
      try {
        if (focus != null) focus.close();
        if (engine != null) { engine.release(); engine = null; }
        directoryLease.close();
      } catch (RuntimeException | Error teardown) { failure.addSuppressed(teardown); }
      throw failure;
    }
  }
  private static boolean isEmulatedGraphics() {
    String hw = android.os.Build.HARDWARE == null ? "" : android.os.Build.HARDWARE.toLowerCase(java.util.Locale.US);
    String prod = android.os.Build.PRODUCT == null ? "" : android.os.Build.PRODUCT.toLowerCase(java.util.Locale.US);
    String fp = android.os.Build.FINGERPRINT == null ? "" : android.os.Build.FINGERPRINT.toLowerCase(java.util.Locale.US);
    String model = android.os.Build.MODEL == null ? "" : android.os.Build.MODEL.toLowerCase(java.util.Locale.US);
    return hw.contains("redroid") || hw.contains("ranchu") || hw.contains("goldfish")
        || prod.contains("redroid") || prod.contains("sdk_gphone") || prod.contains("emulator") || prod.contains("vbox")
        || fp.contains("redroid") || fp.startsWith("generic/") || fp.startsWith("generic_x86") || fp.startsWith("generic_arm")
        || model.contains("emulator") || model.contains("android sdk built for");
  }
  private static boolean requiresSoftwareRenderer(Context c, String decoder) {
    android.app.ActivityManager manager =
        (android.app.ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
    android.content.pm.ConfigurationInfo info =
        manager == null ? null : manager.getDeviceConfigurationInfo();
    int gles = info == null ? 0 : info.reqGlEsVersion;
    if (gles < 0x20000) return true;
    // On real GLES 3.0+ phones, SW disables hardware decoding (hwdec=no) while
    // keeping GPU rendering (vo=gpu-next) so HDR10/HDR10+/HLG tone-mapping works.
    if ("SW".equals(decoder)) return gles < 0x30000 || isEmulatedGraphics();
    return false;
  }
  private static void awaitPendingTeardown() {
    if (pendingTeardown == null) return;
    try {
      pendingTeardown.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException) throw (RuntimeException) cause;
      if (cause instanceof Error) throw (Error) cause;
      throw new RuntimeException(cause);
    } finally {
      pendingTeardown = null;
    }
  }
  public static synchronized PlaybackSession obtain(
      Context c, Uri uri, String title, String decoder) {
    return obtain(c, uri, title, decoder, io.github.kvelzer.mpvtv.core.NetworkRequest.create(uri.toString(), null, null));
  }
  private static final String REATTACH = "io.github.kvelzer.mpvtv.reattach";
  private final String notificationToken = java.util.UUID.randomUUID().toString();
  public void markNotification(Intent open) {
    open.putExtra(REATTACH, notificationToken);
  }
  public boolean isNotificationReattach(Intent open) {
    return !ended && engine != null && !backgroundError && current() == this
        && notificationToken.equals(open.getStringExtra(REATTACH))
        && open.getData() != null && isSanitizedTarget(open.getData())
        && decoder.equals(open.getStringExtra("decoder"))
        && !open.hasExtra("headers") && !open.hasExtra("position")
        && !open.hasExtra("decode_mode") && !open.hasExtra("subs")
        && !open.hasExtra("subs.enable") && !open.hasExtra("video_list");
  }
  public boolean matchesUri(Uri target) {
    return target != null && io.github.kvelzer.mpvtv.core.NetworkRequest.sanitizedUri(uri.toString())
        .equals(io.github.kvelzer.mpvtv.core.NetworkRequest.sanitizedUri(target.toString()));
  }
  private boolean isSanitizedTarget(Uri target) {
    String value = target.toString();
    return io.github.kvelzer.mpvtv.core.NetworkRequest.sanitizedUri(value).equals(value) && matchesUri(target);
  }
  private boolean matchesTarget(Uri target, io.github.kvelzer.mpvtv.core.NetworkRequest request) {
    if (uri.equals(target) && networkRequest.equals(request)) return true;
    String safeTarget = target.toString();
    if (!isSanitizedTarget(target) || !request.url.equals(safeTarget)) return false;
    io.github.kvelzer.mpvtv.core.NetworkRequest plain = io.github.kvelzer.mpvtv.core.NetworkRequest.create(
        safeTarget, null, store.preferences().getString("http_user_agent", ""));
    // A notification carries no inline credentials or explicit headers. Also
    // accept the same explicit header set, but never a different one.
    return request.equals(plain) || request.headers.equals(networkRequest.headers);
  }
  private boolean preservesLiveQueue(List<String> incoming) {
    if (incoming == null || incoming.isEmpty()) return true;
    List<String> live = playbackContext.items();
    if (incoming.size() != live.size()) return false;
    for (int i = 0; i < live.size(); i++)
      if (!io.github.kvelzer.mpvtv.core.NetworkRequest.sanitizedUri(incoming.get(i))
          .equals(io.github.kvelzer.mpvtv.core.NetworkRequest.sanitizedUri(live.get(i)))) return false;
    return true;
  }
  private void preserveRawQueueForReopen(Context c, Uri target) {
    // PlayerActivity accepts its intent after obtain() returns. Replace only a
    // missing or sanitized-equivalent queue before that acceptance; a genuinely
    // different incoming queue remains authoritative.
    if (!(c instanceof Activity) || !isSanitizedTarget(target)) return;
    Intent intent = ((Activity) c).getIntent();
    if (intent == null) return;
    ArrayList<String> incoming = intent.getStringArrayListExtra("queue");
    if (preservesLiveQueue(incoming))
      intent.putStringArrayListExtra("queue", new ArrayList<>(playbackContext.items()));
  }
  public static synchronized PlaybackSession obtain(Context c, Uri uri, String title, String decoder,
      io.github.kvelzer.mpvtv.core.NetworkRequest request) {
    if (current != null && current.engine != null && !current.ended && current.store.isCurrentState(current.state) && current.decoder.equals(decoder) && current.matchesTarget(uri, request)) {
      current.preserveRawQueueForReopen(c, uri);
      return current;
    }
    awaitPendingTeardown();
    DirectoryMutationGuard.SessionLease lease = DirectoryMutationGuard.acquireSession(c);
    boolean constructionStarted = false;
    Uri replacedUri = current != null ? current.uri : null;
    try {
      if (current != null) current.close();
      current = null;
      if (replacedUri != null && !SmbStreamProxy.sameProxyToken(replacedUri.toString(), uri.toString())) {
        SmbStreamProxy.stopIfMatches(replacedUri.toString());
      }
      constructionStarted = true;
      current = new PlaybackSession(c, uri, title, decoder, request, lease);
      return current;
    } catch (RuntimeException | Error failure) { if (!constructionStarted) lease.close(); throw failure; }
  }
  public static synchronized PlaybackSession current() {
    return current;
  }
  public static synchronized void stop() {
    if (current != null) {
      PlaybackSession closing = current;
      current = null;
      closing.close();
    }
    awaitPendingTeardown();
  }
  /** Save state and stop audio immediately on the caller thread, then destroy native engine off-thread. */
  public static synchronized void stopAsync() {
    if (current == null) return;
    final PlaybackSession closing = current;
    current = null;
    try { closing.save(); }
    finally {
      if (closing.focus != null) closing.focus.close();
      final Future<?> prior = pendingTeardown;
      pendingTeardown = TEARDOWN.submit(() -> {
        if (prior != null) {
          try { prior.get(); }
          catch (InterruptedException e) { Thread.currentThread().interrupt(); }
          catch (ExecutionException ignored) { }
        }
        closing.releaseEngineAndLease();
      });
    }
  }
  private final SeekTarget seekTarget = new SeekTarget();
  private boolean pausedEnd;

  /** Presentation, transport controls and persistence use the same timeline. */
  public long position() {
    long clock = engine.position();
    if (!seekTarget.active()) return clock;
    return seekTarget.position(clock, engine.isPlaying(), android.os.SystemClock.elapsedRealtime());
  }

  public long queueStep(long delta, boolean repeating) {
    pausedEnd = false;
    return seekTarget.queueStep(position(), delta, engine.duration(), repeating);
  }

  public boolean hasPendingSeek() {
    return seekTarget.queued();
  }

  public void cancelSeek() {
    seekTarget.clear();
    pausedEnd = false;
  }

  public void seekExact(long position) {
    seekTarget.queue(position, engine.duration());
    commitSeekInternal(false);
  }

  public void commitSeek() {
    boolean allowFast = engine != null && engine.isPlaying()
        && store.preferences().getBoolean("fast_seek", true);
    commitSeekInternal(allowFast);
  }

  private void commitSeekInternal(boolean allowFast) {
    if (!seekTarget.queued()) return;
    if (engine == null || !engine.isReady() || ended) {
      cancelSeek();
      return;
    }
    long beforeClock = engine.position();
    long duration = engine.duration();
    boolean playing = engine.isPlaying();
    boolean fast = allowFast && playing && seekTarget.allowsKeyframe();
    long target = seekTarget.dispatch(android.os.SystemClock.elapsedRealtime(), fast, beforeClock);
    boolean terminal = duration > 0 && target >= duration - 1 && !playing;
    if (terminal) fast = false;
    boolean accepted = false;
    try {
      accepted = fast ? engine.seekKeyframe(target) : engine.seekExact(target);
      pausedEnd = accepted && terminal;
    } finally {
      if (!accepted) cancelSeek();
      else notifyStateChanged();
    }
  }

  /** mpv may not produce an EOF event after a paused terminal seek. */
  public boolean takePausedEnd() {
    if (!pausedEnd) return false;
    pausedEnd = false;
    return true;
  }

  public String pollEvent() {
    if (takePausedEnd()) return "end-file";
    String event = engine.pollEvent();
    if (event != null && event.startsWith("error:")) cancelSeek();
    return event;
  }

  public void save() { save(false); }
  public void saveAsync() { save(true); }
  /**
   * Periodic background checkpoint called by PlaybackService. Skips redundant flash writes
   * while paused with unchanged position and throttles active playback checkpoints to 5 s,
   * while explicit save()/saveAsync() callers continue persisting immediately.
   */
  public void savePeriodicAsync() {
    if (engine == null || ended || !trackingPosition || !engine.isReady() || uri == null) return;
    long pos = position();
    long now = android.os.SystemClock.elapsedRealtime();
    String curUri = uri.toString();
    boolean posDirty = PlaybackServicePolicy.shouldSavePeriodic(
        hasSavedSnapshot, lastSavedUri, lastSavedPosMs, lastSavedElapsedMs,
        curUri, pos, engine.isPlaying(), now);
    long settingsAction = pendingSettingsSaveDelayMs();
    if (!posDirty && settingsAction >= 0L) {
      return;
    }
    saveAt(pos, now, true);
  }
  private void save(boolean asynchronous) {
    if (engine != null && !ended && trackingPosition && engine.isReady()) {
      saveAt(position(), android.os.SystemClock.elapsedRealtime(), asynchronous);
    }
  }
  private void saveAt(long pos, long nowElapsedMs, boolean asynchronous) {
    state.positionMs = pos;
    state.lastWatchMs = System.currentTimeMillis();
    long fp = state.settingsFingerprint();
    if (store.savePlayback(uri, state, asynchronous)) {
      hasSavedSnapshot = true;
      lastSavedUri = uri == null ? null : uri.toString();
      lastSavedPosMs = pos;
      lastSavedElapsedMs = nowElapsedMs;
      lastSavedSettingsFingerprint = fp;
      pendingSettingsFingerprint = fp;
    }
  }
  public boolean canReattach() {
    return engine != null && engine.isReady() && trackingPosition && store.isCurrentState(state);
  }
  public boolean hasEnded() { return ended; }
  public boolean hasSleepTimer() { return sleepDeadline > 0L; }
  public boolean updateAudioEffects(AudioEffects.State next) {
    if (!(engine instanceof MpvEngine) || !engine.isReady()) return false;
    String filters = audioFilters(next);
    if (!filters.equals(appliedAudioFilters)
        && !((MpvEngine) engine).setAudioFilters(filters)) return false;
    appliedAudioFilters = filters;
    audioEffects = next.copy();
    appliedAudioState = audioEffects.copy();
    AudioEffects.save(store.preferences(), audioEffects);
    return true;
  }
  public boolean refreshAudioEffects() {
    if (!(engine instanceof MpvEngine) || !engine.isReady()) return false;
    if (appliedAudioFilters != null && appliedAudioState != null
        && audioEffects.stereo == 0 && audioEffects.sameSettings(appliedAudioState)) {
      return true;
    }
    String filters = audioFilters(audioEffects);
    if (filters.equals(appliedAudioFilters)) {
      appliedAudioState = audioEffects.copy();
      return true;
    }
    if (!((MpvEngine) engine).setAudioFilters(filters)) return false;
    appliedAudioFilters = filters;
    appliedAudioState = audioEffects.copy();
    return true;
  }
  /** Periodic service tick audio-effect refresh: avoid sticky headset Binder queries while paused. */
  public boolean refreshPeriodicAudioEffects() {
    if (!(engine instanceof MpvEngine) || !engine.isReady()) return false;
    if (!engine.isPlaying() && appliedAudioFilters != null
        && appliedAudioState != null && audioEffects.sameSettings(appliedAudioState)) {
      return true;
    }
    return refreshAudioEffects();
  }
  private String audioFilters(AudioEffects.State value) {
    if (value.stereo == 0) return AudioEffects.filters(value, false, false);
    int channels = engine instanceof MpvEngine ? ((MpvEngine) engine).audioChannelCount() : 0;
    // Orientation/headset state affects only Auto stereo routing.
    if (value.stereo != 3 || channels == 1) return AudioEffects.filters(value, false, false, channels);
    android.view.WindowManager window = (android.view.WindowManager)
        context.getSystemService(Context.WINDOW_SERVICE);
    boolean reverse = context.getResources().getConfiguration().orientation
        == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        && window.getDefaultDisplay().getRotation() == android.view.Surface.ROTATION_270;
    android.content.Intent headset = context.registerReceiver(null,
        new android.content.IntentFilter(android.content.Intent.ACTION_HEADSET_PLUG));
    boolean wired = headset != null && headset.getIntExtra("state", 0) == 1;
    return AudioEffects.filters(value, reverse, wired, channels);
  }
  public void beginLoading() {
    beginLoading(true);
  }
  public void beginLoading(boolean resetPlayIntent) {
    cancelSeek();
    ended = false;
    openingNext = backgroundError = false;
    if (resetPlayIntent) playWhenReady = true;
    appliedAudioFilters = null;
    appliedAudioState = null;
    hasSavedSnapshot = false;
    lastSavedSettingsFingerprint = 0L;
    pendingSettingsFingerprint = 0L;
    trackingPosition = false;
  }
  public void beginPlayback() {
    ended = false;
    trackingPosition = true;
    if (state != null) {
      pendingSettingsFingerprint = state.settingsFingerprint();
    }
  }
  public void setSleepTimer(int minutes) {
    sleepDeadline = minutes <= 0 ? 0 : android.os.SystemClock.elapsedRealtime() + minutes * 60000L;
    notifyStateChanged();
  }
  public boolean checkSleepTimer() {
    if (sleepDeadline > 0 && android.os.SystemClock.elapsedRealtime() >= sleepDeadline) {
      sleepDeadline = 0;
      requestPause();
      save();
      return true;
    }
    return false;
  }
  public void completed() {
    completed(false);
  }
  public void completed(boolean continuing) {
    cancelSeek();
    trackingPosition = false;
    hasSavedSnapshot = false;
    lastSavedSettingsFingerprint = 0L;
    pendingSettingsFingerprint = 0L;
    ended = true;
    playWhenReady = continuing;
    if (focus != null) focus.pauseRequested();
    store.saveCompleted(uri,state);
    state.positionMs = 0;
    if(!continuing){state.repeatA = -1;state.repeatB = -1;}
    notifyStateChanged();
  }
  private boolean openingNext, playWhenReady = true, backgroundError;
  private long nextPosition;
  private String[] queueHeaders;
  private String headerOrigin = "";
  private static String safeOrigin(String address) {
    try { return io.github.kvelzer.mpvtv.core.NetworkRequest.httpOrigin(address); }
    catch (IllegalArgumentException invalid) { return ""; }
  }
  public void setQueueHeaders(String[] values) {
    headerOrigin = safeOrigin(networkRequest.url);
    queueHeaders = values == null ? null : values.clone();
  }
  public String[] headersFor(Uri target) {
    if (target == null) return null;
    String address = target.toString(), active = uri.toString();
    String safeAddress = io.github.kvelzer.mpvtv.core.NetworkRequest.sanitizedUri(address);
    if (io.github.kvelzer.mpvtv.core.NetworkRequest.sanitizedUri(active).equals(safeAddress)) {
      // Only an exact active URI or its secret-free spelling may recover the
      // live request. Differing explicit userinfo/pipe headers must not.
      if (!active.equals(address) && !safeAddress.equals(address)) return null;
      if (networkRequest.headers.isEmpty()) return null;
      String[] result = new String[networkRequest.headers.size() * 2];
      int index = 0;
      for (java.util.Map.Entry<String, String> header : networkRequest.headers.entrySet()) {
        result[index++] = header.getKey();
        result[index++] = header.getValue();
      }
      return result;
    }
    if (queueHeaders == null || headerOrigin.isEmpty()) return null;
    address = address.split("[|]", 2)[0];
    return headerOrigin.equals(safeOrigin(address))
        ? queueHeaders.clone() : null;
  }
  public Uri adjacent(boolean forward) {
    return adjacent(forward ? 1 : -1, "none");
  }
  public Uri adjacent(int direction, String repeat) {
    int size = playbackContext.queueSize();
    if (uri == null || size < 2) return null;
    String active = uri.toString();
    int index = -1;
    for (int i = 0; i < size; i++) {
      if (active.equals(playbackContext.queueItem(i))) {
        index = i;
        break;
      }
    }
    if (index < 0) {
      String safe = io.github.kvelzer.mpvtv.core.NetworkRequest.sanitizedUri(active);
      for (int i = 0; i < size; i++) {
        if (!safe.equals(io.github.kvelzer.mpvtv.core.NetworkRequest.sanitizedUri(playbackContext.queueItem(i)))) continue;
        index = i;
        break;
      }
    }
    // An unmatched active URI must not turn Next into an implicit first item.
    if (index < 0) return null;
    int target = index + direction;
    if ("shuffle".equals(repeat)) target = new java.util.Random().nextInt(size);
    if (target < 0 || target >= size) {
      if (!"all".equals(repeat)) return null;
      target = (target + size) % size;
    }
    return Uri.parse(playbackContext.queueItem(target));
  }
  public boolean isOpeningNext() { return openingNext; }
  public boolean playWhenReady() { return playWhenReady; }
  public boolean pauseActionAvailable() {
    return openingNext || engine == null || !engine.isReady() ? playWhenReady : engine.isPlaying();
  }
  public boolean playbackFailed() { return backgroundError; }
  public void requestPlay() {
    playWhenReady = true;
    if (!openingNext && engine != null) engine.play();
    notifyStateChanged();
  }
  public void requestPause() {
    playWhenReady = false;
    if (engine != null) engine.pause();
    notifyStateChanged();
  }
  private void backgroundFailure() {
    openingNext = playWhenReady = trackingPosition = false;
    ended = backgroundError = true;
    if (engine != null) engine.pause();
  }
  /** Drive EOF, A-B repeat, repeat-one, and queue advance when PlayerActivity is closed in background play. */
  public synchronized boolean pollBackgroundEvents(Context appContext) {
    if (activityAttached || engine == null || ended) return false;
    boolean changed = false;
    if (!openingNext && engine.isReady() && state.repeatA >= 0 && state.repeatB > state.repeatA
        && !seekTarget.active() && engine.position() >= state.repeatB) {
      seekExact(state.repeatA);
      changed = true;
    }
    for (int i = 0; i < 8; i++) {
      String event = pollEvent();
      if (event == null) break;
      if (event.startsWith("error:")) {
        backgroundFailure();
        return true;
      }
      if ("file-loaded".equals(event) && openingNext && engine.isReady()) {
        try {
          openingNext = false;
          engine.setSpeed(state.playbackSpeed);
          engine.setAudioDelay(state.audioOffsetMs / 1000.0);
          if (nextPosition > 0) seekExact(nextPosition);
          beginPlayback();
          if (playWhenReady) engine.play(); else engine.pause();
        } catch (RuntimeException failure) { backgroundFailure(); }
        return true;
      }
      if ("end-file".equals(event) && !openingNext) {
        long loopA = state.repeatA;
        boolean loop = loopA >= 0 && state.repeatB > loopA;
        String repeat = store.preferences().getString("repeat", "none");
        boolean again = loop || "one".equals(repeat);
        Uri next = again ? uri : adjacent(1, repeat);
        completed(again);
        if (next == null) return true;
        try {
          if (!next.equals(uri)) {
            io.github.kvelzer.mpvtv.core.NetworkRequest request = io.github.kvelzer.mpvtv.core.NetworkRequest.create(
                next.toString(), headersFor(next), store.preferences().getString("http_user_agent", ""));
            PlaybackStateStore.State nextState = store.read(next);
            title = new io.github.kvelzer.mpvtv.core.SubtitleRepository(appContext).displayName(next);
            networkRequest = request;
            uri = next;
            state = nextState;
            if (engine instanceof MpvEngine) ((MpvEngine) engine).clearTemporaryNetworkBuffer();
          }
          beginLoading();
          nextPosition = loop ? loopA : !again && "resume".equals(store.resumePolicy()) ? state.positionMs : 0;
          openingNext = true;
          engine.pause();
          engine.open(Uri.parse(networkRequest.url), networkRequest.headers);
        } catch (Exception failure) { backgroundFailure(); }
        return true;
      }
    }
    return changed;
  }
  private void releaseEngineAndLease() {
    // If engine teardown throws, retain its lease: releasing it would falsely
    // authorize a directory operation while that reader may still be alive.
    if (engine != null) { engine.release(); engine = null; }
    directoryLease.close();
  }
  private void close() {
    try { save(); }
    finally {
      if (focus != null) focus.close();
      releaseEngineAndLease();
    }
  }
}
