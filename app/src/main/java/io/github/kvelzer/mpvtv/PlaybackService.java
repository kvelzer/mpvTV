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
import io.github.kvelzer.mpvtv.core.PlaybackStateStore;
import io.github.kvelzer.mpvtv.core.SubtitleRepository;
import io.github.kvelzer.mpvtv.player.PlaybackSession;
import io.github.kvelzer.mpvtv.player.SmbStreamProxy;
public final class PlaybackService extends Service {
  private final Handler handler = new Handler(Looper.getMainLooper());
  private MediaSession mediaSession;
  private SharedPreferences preferences;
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
    android.content.pm.PackageManager pm = c.getPackageManager();
    return pm != null && (pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
        || pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TELEVISION)
        || pm.hasSystemFeature("android.software.leanback_only"));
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
  private final Runnable update = new Runnable() {
    public void run() {
      PlaybackSession s = PlaybackSession.current();
      if (s != null) {
        s.pollBackgroundEvents(PlaybackService.this);
        s.checkSleepTimer();
        s.refreshAudioEffects();
        s.saveAsync();
        refresh(s);
        handler.postDelayed(this, 1000);
      } else
        stopSelf();
    }
  };
  @Override
  public void onCreate() {
    super.onCreate();
    preferences = new PlaybackStateStore(this).preferences();
    mediaSession = new MediaSession(this, getString(R.string.app_name));
    mediaSession.setCallback(new MediaSession.Callback() {
      public void onPlay() {
        PlaybackSession s = PlaybackSession.current();
        if (s != null) {
          playSession(s);
          if (PlaybackSession.current() == s && !s.hasEnded()) refresh(s);
        }
      }
      public void onPause() {
        PlaybackSession s = PlaybackSession.current();
        if (s != null) {
          s.requestPause();
          refresh(s);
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
    if (intent != null && "pause".equals(intent.getAction()))
      s.requestPause();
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
    refresh(s);
    handler.removeCallbacks(update);
    handler.postDelayed(update, 1000);
    return START_NOT_STICKY;
  }
  private void promoteOpening() {
    if (Build.VERSION.SDK_INT >= 26)
      startForeground(1, Api26.builder(this)
          .setSmallIcon(android.R.drawable.ic_media_play).setContentTitle(getString(R.string.app_name))
          .setContentText("Opening…").setStyle(new Notification.MediaStyle()
              .setMediaSession(mediaSession.getSessionToken())).build());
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
    refresh(s);
  }
  private void skipSession(PlaybackSession s, int direction) {
    Uri target = s.adjacent(direction, preferences.getString("repeat", "none"));
    if (target == null) return;
    s.save();
    sendPlayerAction(playerAction(s, target, false, direction > 0 ? 2 : 3));
  }
  private void refresh(PlaybackSession s) {
    PendingIntent content=playerAction(s,false);
    mediaSession.setSessionActivity(content);
    String title = NetworkRequest.sanitizedTitle(s.title);
    String repeat = preferences.getString("repeat", "none");
    boolean hasPrev = s.adjacent(-1, repeat) != null;
    boolean hasNext = s.adjacent(1, repeat) != null;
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
        .setContentText(s.playbackFailed()?"Playback failed":s.isOpeningNext()?(s.pauseActionAvailable()?"Opening…":"Paused"):s.hasEnded()?"Finished":s.engine.isPlaying() && s.engine.isBuffering() ? "Buffering" : s.engine.isPlaying() ? "Playing" : "Paused")
        .setContentIntent(content)
        .setOngoing(s.engine.isPlaying())
        .setStyle(style);
    if (hasPrev)
      b.addAction(android.R.drawable.ic_media_previous, "Previous", action("prev"));
    b.addAction(
        s.pauseActionAvailable() ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
        s.pauseActionAvailable() ? "Pause" : "Play",s.hasEnded()?playerAction(s,true):action(s.pauseActionAvailable() ? "pause" : "play"));
    if (hasNext)
      b.addAction(android.R.drawable.ic_media_next, "Next", action("next"));
    b.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", action("stop"));
    startForeground(1, b.build());
    mediaSession.setMetadata(new MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, s.engine.duration())
            .build());
    long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SEEK_TO
        | PlaybackState.ACTION_FAST_FORWARD | PlaybackState.ACTION_REWIND
        | PlaybackState.ACTION_STOP;
    if (hasNext)
      actions |= PlaybackState.ACTION_SKIP_TO_NEXT;
    if (hasPrev)
      actions |= PlaybackState.ACTION_SKIP_TO_PREVIOUS;
    mediaSession.setPlaybackState(new PlaybackState.Builder()
            .setActions(actions)
            .setState(
                s.playbackFailed()?PlaybackState.STATE_ERROR:s.isOpeningNext()?(s.pauseActionAvailable()?PlaybackState.STATE_BUFFERING:PlaybackState.STATE_PAUSED):s.hasEnded()?PlaybackState.STATE_STOPPED:s.engine.isPlaying() && s.engine.isBuffering() ? PlaybackState.STATE_BUFFERING
                    : s.engine.isPlaying() ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                s.position(), (float) (s.temporaryPlaybackSpeed > 0
                    ? s.temporaryPlaybackSpeed : s.state.playbackSpeed))
            .build());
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
    handler.removeCallbacksAndMessages(null);
    unregisterReceiver(noisy);
    preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener);
    mediaSession.release();
    super.onDestroy();
  }
}
