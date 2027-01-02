// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv;
import android.app.*;
import android.content.*;
import android.media.*;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.*;
import io.github.kvelzer.mpvtv.core.NetworkRequest;
import io.github.kvelzer.mpvtv.core.PlaybackServicePolicy;
import io.github.kvelzer.mpvtv.core.PlaybackStateStore;
import io.github.kvelzer.mpvtv.core.SubtitleRepository;
import io.github.kvelzer.mpvtv.player.PlaybackSession;
import io.github.kvelzer.mpvtv.player.SmbStreamProxy;
import java.util.concurrent.atomic.AtomicBoolean;
public final class PlaybackService extends Service {
  private static volatile Boolean cachedHardwareTv;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final AtomicBoolean wakePending = new AtomicBoolean(false);
  private volatile boolean serviceDestroyed;
  private MediaSession mediaSession;
  private SharedPreferences preferences;
  private PlaybackServicePolicy.NotificationKey lastNotificationKey;
  private PlaybackServicePolicy.MetadataKey lastMetadataKey;
  private boolean hasPlaybackState;
  private int lastPlaybackStateCode;
  private long lastPlaybackActions;
  private long lastPlaybackPositionMs;
  private float lastPlaybackSpeed;
  private long lastPlaybackStateElapsedMs;
  private final PlaybackSession.StateListener sessionStateListener =
      new PlaybackSession.StateListener() {
        @Override public void onPlaybackStateChanged(PlaybackSession session) {
          requestImmediateUpdate();
        }
      };
  private final SharedPreferences.OnSharedPreferenceChangeListener preferenceListener =
      new SharedPreferences.OnSharedPreferenceChangeListener() {
        public void onSharedPreferenceChanged(SharedPreferences shared, String key) {
          if ("media_buttons".equals(key) && mediaSession != null)
            mediaSession.setActive(shared.getBoolean("media_buttons", true));
        }
      };
  private boolean isTelevision(Context c) {
    if (preferences != null && preferences.getBoolean("tv_mode", false)) return true;
    android.app.UiModeManager um = (android.app.UiModeManager) c.getSystemService(Context.UI_MODE_SERVICE);
    if (um != null && um.getCurrentModeType() == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION)
      return true;
    Boolean hw = cachedHardwareTv;
    if (hw != null) return hw;
    android.content.pm.PackageManager pm = c.getPackageManager();
    boolean detected = pm != null && (pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
        || pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TELEVISION)
        || pm.hasSystemFeature("android.software.leanback_only"));
    cachedHardwareTv = detected;
    return detected;
  }
  private boolean hdmiWasPlugged;
  private final BroadcastReceiver noisy = new BroadcastReceiver() {
    public void onReceive(Context c, Intent i) {
      String act = i == null ? null : i.getAction();
      if (Intent.ACTION_SCREEN_OFF.equals(act)) {
        if (isTelevision(c)) {
          PlaybackSession s = PlaybackSession.current();
          if (s != null) s.requestPause();
        }
        return;
      }
      if (AudioManager.ACTION_HDMI_AUDIO_PLUG.equals(act)) {
        int state = i.getIntExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE, -1);
        boolean was = hdmiWasPlugged;
        hdmiWasPlugged = state == 1;
        if (was && state == 0 && (preferences == null || preferences.getBoolean("pause_on_headset_disconnected", true))) {
          PlaybackSession s = PlaybackSession.current();
          if (s != null) s.requestPause();
        }
        return;
      }
      if (preferences != null && !preferences.getBoolean("pause_on_headset_disconnected", true))
        return;
      PlaybackSession s = PlaybackSession.current();
      if (s != null)
        s.requestPause();
    }
  };
  private void scheduleUpdate(PlaybackSession s) {
    if (serviceDestroyed) return;
    boolean playing = s.engine != null && s.engine.isPlaying();
    boolean buffering = s.engine != null && s.engine.isBuffering();
    long delayMs = PlaybackServicePolicy.nextServiceUpdateDelayMs(
        s.activityAttached, playing, buffering, s.isOpeningNext(), s.hasEnded(), s.hasSleepTimer());
    long settingsDelayMs = s.pendingSettingsSaveDelayMs();
    if (settingsDelayMs > 0L && settingsDelayMs < delayMs) {
      delayMs = settingsDelayMs;
    }
    handler.removeCallbacks(update);
    handler.postDelayed(update, delayMs);
  }
  private void runUpdateStep(PlaybackSession s) {
    if (serviceDestroyed) return;
    s.pollBackgroundEvents(PlaybackService.this);
    s.checkSleepTimer();
    s.refreshPeriodicAudioEffects();
    s.savePeriodicAsync();
    refresh(s, false);
    scheduleUpdate(s);
  }
  /** Coalesce activity/session transitions onto one immediate service update without starting an absent service. */
  private void requestImmediateUpdate() {
    if (serviceDestroyed) return;
    if (wakePending.compareAndSet(false, true)) {
      handler.removeCallbacks(update);
      handler.post(wakeUpdate);
    }
  }
  private final Runnable wakeUpdate = new Runnable() {
    public void run() {
      wakePending.set(false);
      if (serviceDestroyed) return;
      PlaybackSession s = PlaybackSession.current();
      if (s != null) {
        runUpdateStep(s);
      } else {
        stopSelf();
      }
    }
  };
  private final Runnable update = new Runnable() {
    public void run() {
      if (serviceDestroyed) return;
      PlaybackSession s = PlaybackSession.current();
      if (s != null) {
        runUpdateStep(s);
      } else
        stopSelf();
    }
  };
  @Override
  public void onCreate() {
    super.onCreate();
    serviceDestroyed = false;
    PlaybackSession.setStateListener(sessionStateListener);
    preferences = new PlaybackStateStore(this).preferences();
    mediaSession = new MediaSession(this, getString(R.string.app_name));
    mediaSession.setCallback(new MediaSession.Callback() {
      public void onPlay() {
        PlaybackSession s = PlaybackSession.current();
        if (s != null) {
          playSession(s);
          if (PlaybackSession.current() == s && !s.hasEnded()) {
            refresh(s, false);
            scheduleUpdate(s);
          }
        }
      }
      public void onPause() {
        PlaybackSession s = PlaybackSession.current();
        if (s != null) {
          s.requestPause();
          s.saveAsync();
          refresh(s, false);
          scheduleUpdate(s);
        }
      }
      public void onSeekTo(long p) {
        PlaybackSession s = PlaybackSession.current();
        if (s != null) seekSession(s, p, false);
      }
      public void onFastForward() {
        PlaybackSession s = PlaybackSession.current();
        if (s != null) seekSession(s, PlaybackStateStore.seekStepMs(preferences), true);
      }
      public void onRewind() {
        PlaybackSession s = PlaybackSession.current();
        if (s != null) seekSession(s, -PlaybackStateStore.seekStepMs(preferences), true);
      }
      public void onSkipToNext() {
        PlaybackSession s = PlaybackSession.current();
        if (s != null) skipSession(s, 1);
      }
      public void onSkipToPrevious() {
        PlaybackSession s = PlaybackSession.current();
        if (s != null) skipSession(s, -1);
      }
      public void onStop() {
        PlaybackSession stopping = PlaybackSession.current();
        Uri stoppingUri = stopping != null ? stopping.uri : null;
        PlaybackSession.stop();
        if (stoppingUri != null) SmbStreamProxy.stopIfMatches(stoppingUri.toString());
        stopSelf();
      }
    });
    mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
        | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
    preferences.registerOnSharedPreferenceChangeListener(preferenceListener);
    mediaSession.setActive(preferences.getBoolean("media_buttons", true));
    if (Build.VERSION.SDK_INT >= 26) {
      Api26.ensureChannel(this);
      // Promotion must precede session inspection: rapid cancel/retry can clear
      // the session before onStartCommand runs for a foreground start request.
      promoteOpening();
    }
    IntentFilter noisyFilter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
    noisyFilter.addAction(AudioManager.ACTION_HDMI_AUDIO_PLUG);
    noisyFilter.addAction(Intent.ACTION_SCREEN_OFF);
    if (Build.VERSION.SDK_INT >= 33)
      Api33.registerNoisy(this, noisy, noisyFilter);
    else
      registerReceiver(noisy, noisyFilter);
  }
  @Override
  public int onStartCommand(Intent intent, int flags, int id) {
    // A new foreground start can reuse an existing service, bypassing onCreate.
    // Fulfil that request before a cancelled session can take the stopSelf branch.
    promoteOpening();
    PlaybackSession s = PlaybackSession.current();
    if (s == null) {
      stopSelf();
      return START_NOT_STICKY;
    }
    if (intent != null && "pause".equals(intent.getAction())) {
      s.requestPause();
      s.saveAsync();
    }
    if (intent != null && "play".equals(intent.getAction()))
      playSession(s);
    if (intent != null && "prev".equals(intent.getAction()))
      skipSession(s, -1);
    if (intent != null && "next".equals(intent.getAction()))
      skipSession(s, 1);
    if (intent != null && "stop".equals(intent.getAction())) {
      int targetId = intent.getIntExtra("session_identity", 0);
      if (targetId == 0 || System.identityHashCode(s) == targetId) {
        Uri stoppingUri = s.uri;
        PlaybackSession.stop();
        if (stoppingUri != null) SmbStreamProxy.stopIfMatches(stoppingUri.toString());
        stopSelf();
      }
      return START_NOT_STICKY;
    }
    refresh(s, true);
    scheduleUpdate(s);
    return START_NOT_STICKY;
  }
  private void promoteOpening() {
    if (Build.VERSION.SDK_INT >= 26) {
      lastNotificationKey = null;
      startForeground(1, Api26.builder(this)
          .setSmallIcon(android.R.drawable.ic_media_play).setContentTitle(getString(R.string.app_name))
          .setContentText("Opening…").setStyle(new Notification.MediaStyle()
              .setMediaSession(mediaSession.getSessionToken())).build());
    }
  }
  private static int pendingFlags() {
    return PendingIntent.FLAG_UPDATE_CURRENT
        | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
  }
  private PendingIntent action(String action) {
    return PendingIntent.getService(this, action.hashCode(),
        new Intent(this, PlaybackService.class).setAction(action),
        pendingFlags());
  }
  private Intent playerIntent(PlaybackSession s, Uri target, boolean replay) {
    String title = target.equals(s.uri) ? s.title : new SubtitleRepository(this).displayName(target);
    Uri safeTarget = Uri.parse(NetworkRequest.sanitizedUri(target.toString()));
    Intent open = new Intent(this, PlayerActivity.class)
                      .setData(safeTarget)
                      .putExtra("title", NetworkRequest.sanitizedTitle(title))
                      .putExtra("decoder", s.decoder);
    // The active session is recovered by its sanitized target; never serialize
    // its in-memory authorization into a notification PendingIntent.
    String[] headers = s.matchesUri(target) ? null : s.headersFor(target);
    if (headers != null) open.putExtra("headers", headers);
    s.playbackContext.apply(open, safeTarget);
    java.util.ArrayList<String> queue = open.getStringArrayListExtra("queue");
    if (queue != null) {
      java.util.ArrayList<String> safeQueue = new java.util.ArrayList<>(queue.size());
      for (String item : queue) safeQueue.add(NetworkRequest.sanitizedUri(item));
      open.putStringArrayListExtra("queue", safeQueue);
    }
    open.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    if(replay)open.putExtra("position",0L);
    else if (target.equals(s.uri)) s.markNotification(open);
    return open;
  }
  private PendingIntent playerAction(PlaybackSession s, Uri target, boolean replay, int requestCode) {
    Bundle options=null;
    if(Build.VERSION.SDK_INT>=34)options=Api34.creatorBgAllow();
    return PendingIntent.getActivity(this,requestCode,playerIntent(s,target,replay),
        pendingFlags(),options);
  }
  private PendingIntent playerAction(PlaybackSession s,boolean replay) {
    return playerAction(s, s.uri, replay, replay ? 1 : 0);
  }
  private void playSession(PlaybackSession s) {
    if(!s.hasEnded()){s.requestPlay();return;}
    sendPlayerAction(playerAction(s,true));
  }
  private void sendPlayerAction(PendingIntent player) {
    try {
      Bundle options=null;
      if(Build.VERSION.SDK_INT>=34)options=Api34.senderBgAllow();
      if(options==null)player.send();
      else player.send(this,0,null,null,null,null,options);
    }catch(PendingIntent.CanceledException cancelled){stopSelf();}
  }
  private void seekSession(PlaybackSession s, long requested, boolean relative) {
    if (s.hasEnded() || s.engine == null || !s.engine.isReady()) return;
    if (relative) {
      s.queueStep(requested, false);
      s.commitSeek();
    } else {
      s.seekExact(requested);
    }
    refresh(s, false);
    scheduleUpdate(s);
  }
  private void skipSession(PlaybackSession s, int direction) {
    Uri target = s.adjacent(direction, preferences.getString("repeat", "none"));
    if (target == null) return;
    s.save();
    sendPlayerAction(playerAction(s, target, false, direction > 0 ? 2 : 3));
  }
  private void refresh(PlaybackSession s, boolean force) {
    String title = NetworkRequest.sanitizedTitle(s.title);
    String repeat = preferences.getString("repeat", "none");
    boolean hasPrev = s.adjacent(-1, repeat) != null;
    boolean hasNext = s.adjacent(1, repeat) != null;
    boolean playing = s.engine.isPlaying();
    boolean buffering = s.engine.isBuffering();
    boolean failed = s.playbackFailed();
    boolean openingNext = s.isOpeningNext();
    boolean ended = s.hasEnded();
    boolean pauseAction = s.pauseActionAvailable();
    String contentText = failed ? "Playback failed"
        : openingNext ? (pauseAction ? "Opening…" : "Paused")
        : ended ? "Finished"
        : playing && buffering ? "Buffering"
        : playing ? "Playing" : "Paused";
    String sanitizedUri = s.uri == null ? "" : NetworkRequest.sanitizedUri(s.uri.toString());
    PlaybackServicePolicy.NotificationKey notifKey = new PlaybackServicePolicy.NotificationKey(
        System.identityHashCode(s), sanitizedUri, s.decoder, title, contentText,
        playing, hasPrev, hasNext, pauseAction, ended,
        s.playbackContext.queueSignature());
    if (force || !notifKey.equals(lastNotificationKey)) {
      PendingIntent content = playerAction(s, false);
      mediaSession.setSessionActivity(content);
      Notification.Builder b = Build.VERSION.SDK_INT >= 26
          ? Api26.builder(this)
          : new Notification.Builder(this);
      Notification.MediaStyle style = new Notification.MediaStyle()
          .setMediaSession(mediaSession.getSessionToken());
      if (hasPrev && hasNext) style.setShowActionsInCompactView(0, 1, 2);
      else if (hasPrev || hasNext) style.setShowActionsInCompactView(0, 1);
      else style.setShowActionsInCompactView(0);
      b.setSmallIcon(android.R.drawable.ic_media_play)
          .setContentTitle(title)
          .setContentText(contentText)
          .setContentIntent(content)
          .setOngoing(playing)
          .setStyle(style);
      if (hasPrev)
        b.addAction(android.R.drawable.ic_media_previous, "Previous", action("prev"));
      b.addAction(
          pauseAction ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
          pauseAction ? "Pause" : "Play",
          ended ? playerAction(s, true) : action(pauseAction ? "pause" : "play"));
      if (hasNext)
        b.addAction(android.R.drawable.ic_media_next, "Next", action("next"));
      b.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", action("stop"));
      startForeground(1, b.build());
      lastNotificationKey = notifKey;
    }
    long durationMs = s.engine.duration();
    PlaybackServicePolicy.MetadataKey metaKey = new PlaybackServicePolicy.MetadataKey(title, durationMs);
    if (force || !metaKey.equals(lastMetadataKey)) {
      mediaSession.setMetadata(new MediaMetadata.Builder()
              .putString(MediaMetadata.METADATA_KEY_TITLE, title)
              .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
              .build());
      lastMetadataKey = metaKey;
    }
    long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SEEK_TO
        | PlaybackState.ACTION_FAST_FORWARD | PlaybackState.ACTION_REWIND
        | PlaybackState.ACTION_STOP;
    if (hasNext)
      actions |= PlaybackState.ACTION_SKIP_TO_NEXT;
    if (hasPrev)
      actions |= PlaybackState.ACTION_SKIP_TO_PREVIOUS;
    int stateCode = failed ? PlaybackState.STATE_ERROR
        : openingNext ? (pauseAction ? PlaybackState.STATE_BUFFERING : PlaybackState.STATE_PAUSED)
        : ended ? PlaybackState.STATE_STOPPED
        : playing && buffering ? PlaybackState.STATE_BUFFERING
        : playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED;
    long posMs = s.position();
    float speed = (float) (s.temporaryPlaybackSpeed > 0
        ? s.temporaryPlaybackSpeed : s.state.playbackSpeed);
    long nowElapsedMs = SystemClock.elapsedRealtime();
    if (PlaybackServicePolicy.shouldUpdatePlaybackState(
        hasPlaybackState, lastPlaybackStateCode, lastPlaybackActions,
        lastPlaybackPositionMs, lastPlaybackSpeed, lastPlaybackStateElapsedMs,
        stateCode, actions, posMs, speed, nowElapsedMs, force)) {
      mediaSession.setPlaybackState(new PlaybackState.Builder()
              .setActions(actions)
              .setState(stateCode, posMs, speed)
              .build());
      hasPlaybackState = true;
      lastPlaybackStateCode = stateCode;
      lastPlaybackActions = actions;
      lastPlaybackPositionMs = posMs;
      lastPlaybackSpeed = speed;
      lastPlaybackStateElapsedMs = nowElapsedMs;
    }
  }
  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }
  private static final class Api26 {
    static void ensureChannel(Context context) {
      NotificationChannel c =
          new NotificationChannel("playback", "Playback", NotificationManager.IMPORTANCE_LOW);
      ((NotificationManager) context.getSystemService(NOTIFICATION_SERVICE))
          .createNotificationChannel(c);
    }
    static Notification.Builder builder(Context context) {
      return new Notification.Builder(context, "playback");
    }
  }
  private static final class Api33 {
    static void registerNoisy(Context context, BroadcastReceiver receiver, IntentFilter filter) {
      context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
    }
  }
  private static final class Api34 {
    static Bundle creatorBgAllow() {
      return ActivityOptions.makeBasic()
          .setPendingIntentCreatorBackgroundActivityStartMode(
              ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
          .toBundle();
    }
    static Bundle senderBgAllow() {
      return ActivityOptions.makeBasic()
          .setPendingIntentBackgroundActivityStartMode(
              ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
          .toBundle();
    }
  }
  @Override
  public void onDestroy() {
    serviceDestroyed = true;
    PlaybackSession.clearStateListener(sessionStateListener);
    wakePending.set(false);
    handler.removeCallbacksAndMessages(null);
    unregisterReceiver(noisy);
    preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener);
    mediaSession.release();
    super.onDestroy();
  }
}
