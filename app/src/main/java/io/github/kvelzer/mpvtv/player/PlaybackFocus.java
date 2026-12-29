// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

/** Session-owned playback admission. User intent is separate from paused output. */
public final class PlaybackFocus implements MediaEngine.PlaybackGate, AutoCloseable {
  interface Backend {
    int request(AudioManager.OnAudioFocusChangeListener listener);
    void abandon();
  }
  interface Notice {
    void waiting();
    void unavailable();
    void clear();
  }
  private final SharedPreferences preferences;
  private final MediaEngine engine;
  private final Handler handler;
  private final Backend backend;
  private final Notice notice;
  private boolean wanted, held, registered, ducked, closed, unavailable, internalAction;
  private boolean retryScheduled, feedbackShown;
  private int failures;
  private long epoch;
  private double baseGain = 1;
  private final SharedPreferences.OnSharedPreferenceChangeListener changed;
  private final Runnable retry = () -> retryFocus();

  public PlaybackFocus(Context context, SharedPreferences preferences, MediaEngine engine) {
    this(preferences, engine, new Handler(Looper.getMainLooper()),
        new AndroidBackend(context), new ToastNotice(context));
  }
  PlaybackFocus(SharedPreferences preferences, MediaEngine engine, Handler handler,
      Backend backend, Notice notice) {
    this.preferences = preferences;
    this.engine = engine;
    this.handler = handler;
    this.backend = backend;
    this.notice = notice;
    changed = (prefs, key) -> {
      if ("audio_focus".equals(key) || "player_mute".equals(key))
        this.handler.post(() -> preferenceChanged(key));
    };
    engine.setPlaybackGate(this);
    preferences.registerOnSharedPreferenceChangeListener(changed);
    refreshGain();
  }
  private boolean enabled() { return preferences.getBoolean("audio_focus", true); }

  @Override public synchronized boolean playRequested() {
    if (closed) return false;
    if (internalAction) return wanted && (held || unavailable || !enabled());
    if (!wanted) { failures = 0; feedbackShown = false; }
    wanted = true;
    if (!enabled() || unavailable) return true;
    if (!engine.isReady()) return false;
    return held || request();
  }
  @Override public synchronized void pauseRequested() {
    if (closed || internalAction) return;
    wanted = false;
    ducked = false;
    cancelRetry();
    abandon();
    clearNotice();
    refreshGain();
  }
  @Override public synchronized double volume(double requested) {
    baseGain = Math.max(0, Math.min(2, requested));
    return preferences.getBoolean("player_mute", false) ? 0 : baseGain * (ducked ? .3 : 1);
  }
  private boolean request() {
    cancelRetry();
    abandon();
    final long token = epoch;
    registered = true;
    try {
      int result = backend.request(change -> handler.post(() -> focusChanged(token, change)));
      held = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
      if (held) {
        failures = 0;
        ducked = false;
        clearNotice();
        refreshGain();
      } else {
        failures++;
        if (failures >= 5 && !feedbackShown) {
          feedbackShown = true;
          try { notice.waiting(); } catch (RuntimeException ignored) { }
        }
        scheduleRetry();
      }
      return held;
    } catch (SecurityException deniedByPlatform) {
      abandon();
      unavailable = true;
      clearNotice();
      try { notice.unavailable(); } catch (RuntimeException ignored) { }
      return wanted;
    } catch (RuntimeException temporaryFailure) {
      held = false;
      scheduleRetry();
      return false;
    }
  }
  private synchronized void retryFocus() {
    retryScheduled = false;
    if (closed || !wanted || held || unavailable || !enabled() || !engine.isReady()) return;
    request();
    // A successful request return is not a delivered GAIN callback. Preserve the
    // observed explicit-Play recovery boundary rather than inventing a callback.
    if (unavailable && wanted) playOutput();
  }
  private void scheduleRetry() {
    if (!closed && wanted && enabled() && !unavailable && !retryScheduled) {
      retryScheduled = true;
      handler.postDelayed(retry, 1000);
    }
  }
  private void cancelRetry() {
    handler.removeCallbacks(retry);
    retryScheduled = false;
  }
  private void abandon() {
    epoch++;
    boolean release = registered;
    registered = held = false;
    if (release) {
      try { backend.abandon(); }
      catch (RuntimeException failure) {
        android.util.Log.w("mpvTVFocus", "Cannot abandon audio focus", failure);
      }
    }
  }
  private synchronized void focusChanged(long token, int change) {
    if (closed || !registered || token != epoch || unavailable || !enabled()) return;
    if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
      ducked = true;
      refreshGain();
    } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
      held = false;
      cancelRetry();
      pauseOutput();
    } else if (change == AudioManager.AUDIOFOCUS_LOSS) {
      wanted = false;
      ducked = false;
      cancelRetry();
      abandon();
      pauseOutput();
      refreshGain();
    } else if (change == AudioManager.AUDIOFOCUS_GAIN
        || change == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
        || change == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE) {
      cancelRetry();
      held = true;
      ducked = false;
      clearNotice();
      refreshGain();
      if (wanted) playOutput();
    }
  }
  private synchronized void preferenceChanged(String key) {
    if (closed) return;
    if ("player_mute".equals(key)) { refreshGain(); return; }
    unavailable = false;
    if (!enabled()) {
      cancelRetry();
      abandon();
      ducked = false;
      clearNotice();
      refreshGain();
      if (wanted) playOutput();
    } else if (wanted && !unavailable) {
      if (engine.isReady() && (held || request())) playOutput();
      else pauseOutput();
    }
  }
  private void playOutput() {
    internalAction = true;
    try { engine.play(); } finally { internalAction = false; }
  }
  private void pauseOutput() {
    internalAction = true;
    try { engine.pause(); } finally { internalAction = false; }
  }
  private void refreshGain() {
    try { engine.setVolume(baseGain); }
    catch (RuntimeException failure) { android.util.Log.w("mpvTVFocus", "Cannot update audio gain", failure); }
  }
  private void clearNotice() {
    try { notice.clear(); } catch (RuntimeException ignored) { }
  }
  @Override public synchronized void close() {
    if (closed) return;
    closed = true;
    wanted = false;
    cancelRetry();
    try { pauseOutput(); }
    catch (RuntimeException failure) { android.util.Log.w("mpvTVFocus", "Cannot pause closing output", failure); }
    try { preferences.unregisterOnSharedPreferenceChangeListener(changed); }
    catch (RuntimeException failure) { android.util.Log.w("mpvTVFocus", "Cannot unregister focus preferences", failure); }
    finally { abandon(); clearNotice(); }
  }

  private static final class AndroidBackend implements Backend {
    private final AudioManager audio;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private AudioManager.OnAudioFocusChangeListener listener;
    private Object request;
    AndroidBackend(Context context) {
      audio = (AudioManager) context.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
    }
    @Override public int request(AudioManager.OnAudioFocusChangeListener listener) {
      this.listener = listener;
      if (Build.VERSION.SDK_INT >= 26) {
        request = Api26.create(listener, handler);
        return Api26.request(audio, request);
      }
      return audio.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
    }
    @Override public void abandon() {
      try {
        if (Build.VERSION.SDK_INT >= 26 && request != null) Api26.abandon(audio, request);
        else if (listener != null) audio.abandonAudioFocus(listener);
      } finally { request = null; listener = null; }
    }
  }
  /** Keep API26-only types out of the legacy controller's field signatures. */
  private static final class Api26 {
    static Object create(AudioManager.OnAudioFocusChangeListener listener, Handler handler) {
      return new android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
          .setAudioAttributes(new android.media.AudioAttributes.Builder()
              .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
              .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build())
          .setOnAudioFocusChangeListener(listener, handler).build();
    }
    static int request(AudioManager audio, Object request) {
      return audio.requestAudioFocus((android.media.AudioFocusRequest) request);
    }
    static void abandon(AudioManager audio, Object request) {
      audio.abandonAudioFocusRequest((android.media.AudioFocusRequest) request);
    }
  }
  private static final class ToastNotice implements Notice {
    private final Context context;
    private Toast toast;
    ToastNotice(Context context) { this.context = context.getApplicationContext(); }
    private void show(String text) {
      clear();
      toast = Toast.makeText(context, text, Toast.LENGTH_LONG);
      toast.show();
    }
    @Override public void waiting() { show("Waiting for audio focus"); }
    @Override public void unavailable() { show("Audio focus handling is unavailable"); }
    @Override public void clear() { if (toast != null) { toast.cancel(); toast = null; } }
  }
}
