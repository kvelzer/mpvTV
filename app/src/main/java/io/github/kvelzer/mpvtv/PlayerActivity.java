// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv;

import android.app.*;
import android.content.*;
import android.content.pm.ActivityInfo;
import android.graphics.*;
import android.media.AudioManager;
import android.net.Uri;
import android.os.*;
import android.text.Html;
import android.view.*;
import android.widget.*;
import java.io.File;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.concurrent.*;
import io.github.kvelzer.mpvtv.core.*;
import io.github.kvelzer.mpvtv.player.*;

public final class PlayerActivity extends Activity
    implements TextureView.SurfaceTextureListener, SurfaceHolder.Callback {
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final ExecutorService workers = createPlayerWorker();
  private static ExecutorService createPlayerWorker() {
    ThreadPoolExecutor exec = new ThreadPoolExecutor(1, 1, 15L, TimeUnit.SECONDS,
        new LinkedBlockingQueue<Runnable>(), r -> {
          Thread t = new Thread(r, "mpvtv-player-worker");
          t.setDaemon(true);
          return t;
        });
    exec.allowCoreThreadTimeOut(true);
    return exec;
  }
  private PlaybackSession session;
  private MediaEngine engine;
  private PlaybackStateStore store;
  private PlaybackStateStore.State state;
  private FrameLayout root;
  private View video;
  private SurfaceHolder softwareHolder;
  private SurfaceView subOverlay;
  private SurfaceHolder subOverlayHolder;
  private Surface surface;
  private LinearLayout top, bottom, bottomButtons, bottomButtonsSecond, bottomLeft, bottomRight;
  private final List<View> bottomActions = new ArrayList<>();
  private final List<View> bottomLeftActions = new ArrayList<>();
  private final List<View> bottomRightActions = new ArrayList<>();
  private boolean bottomActionsTwoRows;
  private int subtitleSafeInsetLeft, subtitleSafeInsetRight;
  private static Intent pendingRelaunchIntent;
  private TextView title, chapterLabel, time, endTime, bufferInfo, subtitle, hud, status;
  private LinearLayout skipRow;
  private TextView skipIntroButton;
  private List<MpvEngine.Chapter> cachedChapters = Collections.emptyList();
  private String lastChapterLabelText = "";
  private boolean displayModeOverridden, frameRateAlwaysApplied;
  private long lastBackPressMs;
  private boolean showRemainingTime;
  private String lastTimeText = "", lastEndTimeText = "", lastBufferText = "";
  private int lastSeekProgress = -1, lastSeekSecondary = -1;
  private Boolean lastKeepScreenOn;
  private Boolean lastPlayButtonPlaying;
  private String lastVolumeContentDesc;
  private long lastVolumeQueryMs;
  private int cachedMaxStreamVolume;
  private long lastCacheSpeedBps, lastCacheBufferedBytes;
  private LinearLayout recoveryPanel;
  private ProgressBar loadingIndicator;
  private Button retryButton, cancelButton;
  private final NetworkPlayback networkPlayback = new NetworkPlayback(30000, 30000);
  private boolean networkSource, networkStopped, networkEnded, localOpenFailed;
  private long lastPlaybackPosition, lastPlaybackDuration;
  private boolean secureUri, stickyPlayback;
  private final List<Uri> intentSubtitleUris = new ArrayList<>();
  private final Set<Uri> intentEnabledSubtitles = new HashSet<>();
  private boolean explicitSubtitleSelection;
  private TextView speedButton, decoderButton;
  private String lastDecoderLabel = "";
  private int lockMode, kidsCornerStage;
  private FrameLayout lockOverlay;
  private double softwareVolumeBoost = 1.0;
  private final Runnable commitPendingSeek = this::flushPendingSeek;
  private ChapterSeekBar seek;
  private IconView play, volumeButton;
  private Uri uri;
  private String mediaTitle, decoder;
  private ArrayList<String> queue;
  private boolean loaded, applied, surfaceAttached, surfaceValid, surfacePreDetached, playbackServiceStarted, openingSettings, activityStarted, tickRunning, tickWakeRequested, restoringSession, startPositionApplied, dragging, locked, controls = true, destroyed, reopening, backgrounding;
  private long restoreGeneration;
  private String[] lastRequestHeaders;
  private AlertDialog autoSyncProgressDialog;
  private Cancellation autoSyncCancellation;
  private int knownVideoWidth, knownVideoHeight, knownViewWidth, knownViewHeight;
  private boolean explicitPosition;
  private boolean reattaching, reusedSession;
  private boolean enteringPip;
  private boolean pipActionPlaying, pipActionInitialized;
  private final ControlAutoHide controlAutoHide = new ControlAutoHide();
  private final IdleDimmer idleDimmer = new IdleDimmer();
  private View idleDimOverlay;
  private boolean wokeFromIdleDim;
  private long systemVolumeUntil;
  private boolean temporarySpeed;
  private double speedBeforeHold;
  private boolean holdConsumed, popupOpen;
  private View moreButton;
  private AlertDialog chapterDialog;
  private PopupMenu playerPopup;
  private List<MpvEngine.Chapter> displayedChapters;
  private int currentChapter = -1;
  private long holdStartedAt;
  private long lastRemoteSeekMs;
  private long remoteSeekHoldStartMs;
  private int remoteSeekDirection;
  private boolean remoteSeekHeld;

  private float zoom = 1, panX, panY, downX, downY, brightness = .6f;
  private boolean hdrBoostApplied, manualBrightnessAdjusted, dvFallbackApplied, subFallbackApplied;
  private long gestureStart;
  private int gestureVolume;
  private final List<SubtitleRepository.Track> textTracks = new ArrayList<>();
  private final List<SubtitleRepository.Track> cueTracks = new ArrayList<>();
  private final Map<String, SubtitleRepository.Track> subtitleDocuments = new LinkedHashMap<>();
  private SubtitleSelection subtitleSelection;
  private boolean composingSubtitles, styledSubtitleSelection, manualSubtitleSelection;
  private List<SubtitleRepository.Track> plainSubtitleTracks = Collections.emptyList();
  private SubtitleRepository.Track nativeCueSwipeTrack;
  private long plainCaptionStart, plainCaptionEnd;
  private String captionPayload;
  private double subtitleScale = 1;
  private Integer subtitlePosition, subtitlePadding;
  private int lastAppliedPanelHeight = -1;
  private float captionDownX, captionDownY, captionOriginX, captionSpanX, captionSpanY;
  private float captionStartSize;
  private double captionStartScale;
  private Integer captionStartPosition, captionStartPadding;
  private int captionGesture;
  private boolean captionHit, captionAlternate, captionUsesPadding, videoCaptionSwipe;
  private AudioManager audio;
  private ScaleGestureDetector scale;
  private GestureDetector gestures;
  private final VideoTransformGesture transformGesture = new VideoTransformGesture();
  private double transformSpan;
  private static final int PICK_SUBTITLE = 30, PICK_AUDIO = 31;
  private int pickerRequest;
  private ArrayList<Uri> pickedSubtitles;
  private Uri pickedAudio;
  private SubtitlesUi.Session subtitleSearchSession;
  private static volatile boolean crashHandlerInstalled;
  private static void installCrashLogger(Context c) {
    if (crashHandlerInstalled) return;
    crashHandlerInstalled = true;
    final Context app = c.getApplicationContext();
    final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
    Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
      try {
        java.io.StringWriter sw = new java.io.StringWriter();
        e.printStackTrace(new java.io.PrintWriter(sw));
        String report = "Time: " + new java.util.Date() + "\nThread: " + t.getName() + "\n" + sw;
        java.io.File out = new java.io.File(app.getFilesDir(), "last-crash.txt");
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
          fos.write(report.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
      } catch (Throwable ignored) {}
      if (prev != null) prev.uncaughtException(t, e);
    });
  }
  @Override
  public void onCreate(Bundle saved) {
    installCrashLogger(this);
    if (pendingRelaunchIntent != null) {
      setIntent(pendingRelaunchIntent);
      pendingRelaunchIntent = null;
    }
    super.onCreate(saved);
    CertificateBundle.warmAsync(this);
    setVolumeControlStream(AudioManager.STREAM_MUSIC);
    audio = (AudioManager) getSystemService(AUDIO_SERVICE);
    store = new PlaybackStateStore(this);
    if (store.preferences().getBoolean("keep_screen_on", true))
      getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    showRemainingTime = store.preferences().getBoolean("show_remaining_time", false);
    controls = store.preferences().getBoolean("show_controls_on_start", true);
    lockMode = store.integerPreference("lock_mode", 0);
    uri = getIntent().getData();
    if (!validateLaunchUri(uri)) {
      finish();
      return;
    }
    if (saved != null && uri.equals(saved.getParcelable("picker_media"))) {
      pickerRequest = saved.getInt("picker_request");
      pickedAudio = saved.getParcelable("picked_audio");
      pickedSubtitles = saved.getParcelableArrayList("picked_subtitles");
    }
    String sourceScheme = uri.getScheme();
    networkSource = sourceScheme != null && !"file".equalsIgnoreCase(sourceScheme)
        && !"content".equalsIgnoreCase(sourceScheme) && !"android.resource".equalsIgnoreCase(sourceScheme);
    networkPlayback.begin(android.os.SystemClock.elapsedRealtime());
    secureUri = getIntent().getBooleanExtra("secure_uri", false);
    stickyPlayback = getIntent().getBooleanExtra("sticky", false);
    mediaTitle = getIntent().getStringExtra("title");
    if (mediaTitle == null || mediaTitle.trim().isEmpty())
      mediaTitle = getIntent().getStringExtra("filename");
    if (mediaTitle == null || mediaTitle.trim().isEmpty())
      mediaTitle = new SubtitleRepository(this).displayName(uri);
    mediaTitle = NetworkRequest.sanitizedTitle(mediaTitle);
    if (!BufferPolicy.is64BitProcess())
      io.github.kvelzer.mpvtv.core.ThumbnailRepository.get(this).clear();
    PlaybackSession previousSession=PlaybackSession.current();
    boolean notificationReturn = previousSession != null && previousSession.isNotificationReattach(getIntent());
    if (notificationReturn) uri = previousSession.uri;
    if(previousSession!=null && previousSession.uri.equals(uri) && !store.isCurrentState(previousSession.state))
      mediaTitle=store.preferences().getString("media_title:"+NetworkRequest.scrubForStorage(uri.toString()),mediaTitle);
    decoder = getIntent().getStringExtra("decoder");
    if (decoder == null && getIntent().getExtras() != null && getIntent().getExtras().containsKey("decode_mode")) {
      Object dm = getIntent().getExtras().get("decode_mode");
      int modeVal = dm instanceof Number ? ((Number) dm).intValue() : 0;
      if (modeVal == 1) decoder = "HW";
      else if (modeVal == 2) decoder = "SW";
      else if (modeVal == 4) decoder = "HW (GPU)";
    }
    if (decoder == null)
      decoder = "Auto";
    if ("Auto".equals(decoder) && store.preferences().getBoolean("remember_decoder", false)) {
      int savedDecoder = store.read(uri).decodeMode;
      if (savedDecoder == 1)
        decoder = "HW";
      else if (savedDecoder == 2)
        decoder = "HW (GPU)";
      else if (savedDecoder == 3)
        decoder = "SW";
    }
    if ("Auto".equals(decoder)) {
      String prefDec = store.preferences().getString(
          networkSource ? "default_video_decoder_net" : "default_video_decoder_local", "Auto");
      if ("HW".equals(prefDec) || "HW (GPU)".equals(prefDec) || "SW".equals(prefDec))
        decoder = prefDec;
    }
    queue = getIntent().getStringArrayListExtra("queue");
    if (queue == null) {
      queue = parseVideoListExtra(getIntent());
    }
    parseSubtitleExtras(getIntent());
    try {
      String[] intentHeaders = getIntent().getStringArrayExtra("headers");
      NetworkRequest request = (intentHeaders == null && previousSession != null
          && previousSession.uri.equals(uri) && !previousSession.hasEnded())
          ? previousSession.networkRequest
          : NetworkRequest.create(uri.toString(), intentHeaders,
              store.preferences().getString("http_user_agent", ""));
      session = PlaybackSession.obtain(this, uri, mediaTitle, decoder, request);
      if (intentHeaders != null) session.setQueueHeaders(intentHeaders);
    } catch (IllegalArgumentException error) {
      Ui.message(this, error.getMessage()); finish(); return;
    }
    reusedSession = previousSession != null && session == previousSession;
    session.setActivityAttached(true);
    if (!queue.isEmpty() && getIntent().getStringArrayListExtra("queue") == null)
      session.playbackContext.setQueue(queue);
    if (notificationReturn && reusedSession)
      queue = new ArrayList<>(session.playbackContext.items());
    else
      session.playbackContext.accept(getIntent(), uri);
    if (getIntent().hasExtra("orientation")) {
      setRequestedOrientation(getIntent().getIntExtra("orientation", ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED));
    } else {
      applySavedOrientation();
    }
    engine = session.engine;
    // CPU window output must also work when GLES2 UI acceleration is absent.
    // TextureView output enables acceleration before any content is attached.
    if (!(engine instanceof MpvEngine) || !((MpvEngine) engine).usesSoftwareRenderer())
      getWindow().addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
    state = session.state;
    reattaching = session.canReattach();
    if (!reattaching && !store.preferences().getBoolean("remember_selections", true)) {
      PlaybackStateStore.State defaults = store.freshState();
      state.audioTrack = -1;
      state.videoTrack = -1;
      state.audioOffsetMs = defaults.audioOffsetMs;
      state.externalAudioUri = null;
      state.subtitleSyncMs = defaults.subtitleSyncMs;
      state.subtitleSpeed = 1;
      state.playbackSpeed = defaults.playbackSpeed;
      state.zoomMode = defaults.zoomMode;
      state.zoomWidth = state.zoomHeight = state.panX = state.panY = 0;
      state.aspectH = state.aspectV = 0;
      state.enabledSubtitleUris.clear();
      state.loadedSubtitleUris.clear();
      state.selectedSubtitleKeys.clear();
      state.subtitleSelectionSet = false;
      state.subtitlesVisible = true;
    }
    // A supplied enable list is exhaustive, even if empty or unmatched.
    if (explicitSubtitleSelection && !reattaching) {
      state.subtitleSelectionSet = true;
      state.selectedSubtitleKeys.clear();
      state.enabledSubtitleUris.clear();
      state.subtitlesVisible = false;
      intentEnabledSubtitles.retainAll(intentSubtitleUris);
    } else if (reattaching) {
      intentEnabledSubtitles.clear();
    }
    loaded = reattaching;
    // Launch offsets are consumed once. Recreating the Activity keeps its live
    // session position rather than seeking back to the original Intent offset.
    if (!reattaching && getIntent().getExtras() != null
        && (saved == null || getIntent().getBooleanExtra("mpvtv_relaunch", false))) {
      Object requested = getIntent().getExtras().get("position");
      if (requested instanceof Number) {
        state.positionMs = Math.max(0, ((Number) requested).longValue());
        explicitPosition = true;
      }
    }
    state.decodeMode = "HW".equals(decoder) ? 1
        : "HW (GPU)".equals(decoder)        ? 2
        : "SW".equals(decoder)              ? 3
                                            : 0;
    lastPlaybackPosition = state.positionMs;
    zoom = state.zoomWidth > 0 ? state.zoomWidth / 1000f : 1;
    panX = state.panX;
    panY = state.panY;
    buildUi();
    DiagnosticLog.event(this, "Player", "onCreate decoder=" + decoder
        + " network=" + networkSource + " tv=" + Ui.isTelevision(this)
        + " uri=" + (secureUri ? "(protected)" : uri));
    subtitleSelection = new SubtitleSelection(engine, state);
    handler.post(tick);
  }
  private void buildUi() {
    root = new FrameLayout(this);
    root.setMotionEventSplittingEnabled(false);
    root.setBackgroundColor(Color.BLACK);
    setContentView(root);
    if (engine instanceof MpvEngine && (((MpvEngine) engine).usesSoftwareRenderer()
        || ((MpvEngine) engine).usesNativeHardwareSurface())) {
      SurfaceView window = new SurfaceView(this);
      softwareHolder = window.getHolder();
      if (((MpvEngine) engine).usesSoftwareRenderer())
        softwareHolder.setFormat(PixelFormat.RGBX_8888);
      softwareHolder.addCallback(this);
      video = window;
    } else {
      TextureView texture = new TextureView(this);
      texture.setSurfaceTextureListener(this);
      video = texture;
    }
    video.setContentDescription("Video output");
    root.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
    if (engine instanceof MpvEngine && ((MpvEngine) engine).usesNativeHardwareSurface()) {
      subOverlay = new SurfaceView(this);
      subOverlay.setZOrderMediaOverlay(true);
      subOverlayHolder = subOverlay.getHolder();
      subOverlayHolder.setFormat(PixelFormat.RGBA_8888);
      subOverlayHolder.addCallback(new SurfaceHolder.Callback() {
        @Override public void surfaceCreated(SurfaceHolder holder) {
          if (destroyed || reopening || !(engine instanceof MpvEngine)) return;
          int w = subOverlay.getWidth(), h = subOverlay.getHeight();
          if (updateSubOverlayFixedSize(holder, w, h)) return;
          ((MpvEngine) engine).setSubtitleOverlaySurface(holder.getSurface());
        }
        @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
          if (destroyed || reopening || !(engine instanceof MpvEngine)) return;
          if (updateSubOverlayFixedSize(holder, width, height)) return;
          ((MpvEngine) engine).setSubtitleOverlaySurface(holder.getSurface());
        }
        @Override public void surfaceDestroyed(SurfaceHolder holder) {
          if (engine instanceof MpvEngine) ((MpvEngine) engine).setSubtitleOverlaySurface(null);
        }
      });
      root.addView(subOverlay, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
    }
    subtitle = new SubtitleAppearance.CaptionTextView(this);
    subtitle.setTextSize(SubtitleAppearance.textSizeSp(this, store.preferences()));
    subtitle.setTextColor(Color.WHITE);
    subtitle.setGravity(Gravity.CENTER);
    subtitle.setShadowLayer(3, 1, 1, Color.BLACK);
    subtitle.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 24));
    root.addView(subtitle, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
    if (store.preferences().contains("subtitle_position"))
      subtitlePosition = store.integerPreference("subtitle_position", 95);
    if (store.preferences().contains("subtitle_bottom_padding"))
      subtitlePadding = store.integerPreference("subtitle_bottom_padding", SubtitlePadding.DEFAULT_DP);
    subtitleScale = Math.max(.5, Math.min(4, store.floatPreference("subtitle_scale", 1)));
    boolean tv = Ui.isTelevision(this);
    top = new LinearLayout(this);
    top.setGravity(Gravity.CENTER_VERTICAL);
    top.setBackground(Ui.verticalGradient(0x90000000, 0x00000000));
    if (tv) top.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
    else top.setPadding(0, 0, Ui.dp(this, 4), Ui.dp(this, 6));
    top.setMinimumHeight(Ui.dp(this, tv ? 72 : 56));
    root.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
    Ui.applySystemBarInsets(top, true, false, true);
    addIcon(top, "Back", v -> onBackPressed());
    LinearLayout titleColumn = new LinearLayout(this);
    titleColumn.setOrientation(LinearLayout.VERTICAL);
    titleColumn.setGravity(Gravity.CENTER_VERTICAL);
    title = Ui.text(this, mediaTitle, tv ? 18 : 16, 0xdcffffff);
    title.setSingleLine(true);
    title.setEllipsize(android.text.TextUtils.TruncateAt.END);
    titleColumn.addView(title, new LinearLayout.LayoutParams(-1, -2));
    chapterLabel = Ui.text(this, "", tv ? 13 : 11, 0xb8bfe3ff);
    chapterLabel.setSingleLine(true);
    chapterLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
    chapterLabel.setVisibility(View.GONE);
    titleColumn.addView(chapterLabel, new LinearLayout.LayoutParams(-1, -2));
    top.addView(titleColumn, new LinearLayout.LayoutParams(0, -1, 1));
    decoderButton = Ui.text(this, decoder, tv ? 15 : 12, 0xdcffffff);
    decoderButton.setSingleLine(true);
    decoderButton.setGravity(Gravity.CENTER);
    decoderButton.setMinWidth(Ui.dp(this, 44));
    decoderButton.setMinHeight(Ui.dp(this, 32));
    decoderButton.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4));
    decoderButton.setContentDescription("Decoder " + decoder);
    decoderButton.setFocusable(true);
    decoderButton.setBackground(Ui.pillFocusDrawable(this, 14, 0x30000000, 0x88ffffff));
    LinearLayout.LayoutParams modeParams = new LinearLayout.LayoutParams(-2, Ui.dp(this, 32));
    modeParams.setMargins(Ui.dp(this, 4), 0, Ui.dp(this, 4), 0);
    top.addView(decoderButton, modeParams);
    decoderButton.setOnClickListener(v -> decoderDialog());
    addIcon(top, "Audio", v -> tracks("audio"));
    addIcon(top, "Subtitles", v -> tracks("sub"));
    moreButton = addIcon(top, "More", this::menu);
    bottom = new LinearLayout(this);
    bottom.setOrientation(1);
    bottom.setBackground(Ui.verticalGradient(0x00000000, 0x9c000000));
    if (tv) bottom.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 8));
    else bottom.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 4));
    FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
    root.addView(bottom, bp);
    Ui.applySystemBarInsets(bottom, false, true, true);
    LinearLayout timeline = new LinearLayout(this);
    timeline.setGravity(Gravity.CENTER_VERTICAL);
    time = Ui.text(this, "00:00", tv ? 15 : 12, 0xd0ffffff);
    endTime = Ui.text(this, "00:00", tv ? 15 : 12, 0xd0ffffff);
    time.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 4), 0);
    endTime.setPadding(Ui.dp(this, 4), 0, Ui.dp(this, 12), 0);
    endTime.setOnClickListener(v -> {
      showRemainingTime = !showRemainingTime;
      store.preferences().edit().putBoolean("show_remaining_time", showRemainingTime).apply();
      lastEndTimeText = "";
      refreshVisibleControls();
    });
    timeline.addView(time);
    seek = new ChapterSeekBar(this);
    seek.setId(View.generateViewId());
    seek.setMax(10000);
    seek.setKeyProgressIncrement(250);
    seek.setMinimumHeight(Ui.dp(this, 48));
    seek.setContentDescription("Playback position");
    Ui.stylePlayerSeekBar(seek);
    timeline.addView(seek, new LinearLayout.LayoutParams(0, Ui.dp(this, 48), 1));
    timeline.addView(endTime);
    skipIntroButton = Ui.text(this, "Skip Intro", tv ? 14 : 12, Color.WHITE);
    skipIntroButton.setSingleLine(true);
    skipIntroButton.setGravity(Gravity.CENTER);
    skipIntroButton.setPadding(Ui.dp(this, 14), Ui.dp(this, 6), Ui.dp(this, 14), Ui.dp(this, 6));
    skipIntroButton.setMinHeight(Ui.dp(this, 36));
    skipIntroButton.setFocusable(true);
    skipIntroButton.setBackground(Ui.pillFocusDrawable(this, 18, 0xb01e2b38, 0xffffffff));
    skipIntroButton.setVisibility(View.GONE);
    skipIntroButton.setOnClickListener(v -> skipIntroOrChapter());
    skipRow = new LinearLayout(this);
    skipRow.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
    skipRow.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 2));
    skipRow.setVisibility(View.GONE);
    skipRow.addView(skipIntroButton, new LinearLayout.LayoutParams(-2, -2));
    bottom.addView(skipRow, new LinearLayout.LayoutParams(-1, -2));
    bottom.addView(timeline);
    LinearLayout actionRows = new LinearLayout(this);
    actionRows.setOrientation(LinearLayout.VERTICAL);
    bottom.addView(actionRows, new LinearLayout.LayoutParams(-1, -2));
    bottomButtons = new LinearLayout(this);
    bottomButtons.setGravity(Gravity.CENTER);
    actionRows.addView(bottomButtons, new LinearLayout.LayoutParams(-1, Ui.dp(this, 56)));
    bottomButtonsSecond = new LinearLayout(this);
    bottomButtonsSecond.setGravity(Gravity.CENTER);
    bottomButtonsSecond.setVisibility(View.GONE);
    actionRows.addView(bottomButtonsSecond, new LinearLayout.LayoutParams(-1, Ui.dp(this, 56)));
    bottomLeft = new LinearLayout(this);
    bottomLeft.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
    bottomRight = new LinearLayout(this);
    bottomRight.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
    boolean showPrevNext = store.preferences().getBoolean("show_prev_next", true);
    IconView lockBtn = addIcon(bottomLeft, "Lock", v -> enterLockMode());
    if (tv) lockBtn.setVisibility(View.GONE);
    bottomLeftActions.add(lockBtn);
    bottomActions.add(lockBtn);
    TextView speed = Ui.text(this, Math.round(state.playbackSpeed * 100) + "%", tv ? 15 : 13, 0xdcffffff);
    speedButton = speed;
    speed.setGravity(Gravity.CENTER);
    speed.setMinWidth(Ui.dp(this, 48));
    speed.setMinHeight(Ui.dp(this, 48));
    Ui.makeFocusable(speed, 6, 0x00000000);
    bottomLeft.addView(speed, new LinearLayout.LayoutParams(Ui.dp(this, 56), -1));
    bottomLeftActions.add(speed);
    bottomActions.add(speed);
    speed.setOnClickListener(v -> speedDialog());
    updateSpeedButton();
    IconView prevBtn = addIcon(bottomLeft, "Previous", v -> next(-1));
    if (!showPrevNext) prevBtn.setVisibility(View.GONE);
    bottomLeftActions.add(prevBtn);
    bottomActions.add(prevBtn);
    bottomButtons.addView(bottomLeft, new LinearLayout.LayoutParams(0, -1, 1));
    play = addIcon(bottomButtons, "Pause", v -> togglePause());
    play.setId(View.generateViewId());
    bottomActions.add(play);
    IconView nextBtn = addIcon(bottomRight, "Next", v -> next(1));
    if (!showPrevNext) nextBtn.setVisibility(View.GONE);
    bottomRightActions.add(nextBtn);
    bottomActions.add(nextBtn);
    IconView aspectBtn = addIcon(bottomRight, "Aspect", v -> cycleZoomMode());
    bottomRightActions.add(aspectBtn);
    bottomActions.add(aspectBtn);
    volumeButton = addIcon(bottomRight, "Volume", v -> volumeDialog());
    bottomRightActions.add(volumeButton);
    bottomActions.add(volumeButton);
    updateVolumeButton();
    TextView rotate = Ui.text(this, "↻", 26, 0xdcffffff);
    rotate.setGravity(Gravity.CENTER);
    rotate.setMinWidth(Ui.dp(this, 48));
    rotate.setMinHeight(Ui.dp(this, 48));
    Ui.makeFocusable(rotate, 6, 0x00000000);
    if (tv) rotate.setVisibility(View.GONE);
    bottomRight.addView(rotate, new LinearLayout.LayoutParams(Ui.dp(this, 48), -1));
    bottomRightActions.add(rotate);
    bottomActions.add(rotate);
    rotate.setOnClickListener(v -> rotate());
    rotate.setContentDescription("Rotate");
    bottomButtons.addView(bottomRight, new LinearLayout.LayoutParams(0, -1, 1));
    seek.setNextFocusDownId(play.getId());
    play.setNextFocusUpId(seek.getId());
    bufferInfo = Ui.text(this, "", tv ? 13 : 11, 0xc8bfe3ff);
    bufferInfo.setGravity(Gravity.END);
    bufferInfo.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 4));
    bufferInfo.setVisibility(View.GONE);
    bottom.addView(bufferInfo, new LinearLayout.LayoutParams(-1, -2));
    status = Ui.text(this, "Opening…", 15, 0xe6ffffff);
    status.setGravity(Gravity.CENTER);
    status.setPadding(0, Ui.dp(this, 6), 0, 0);
    recoveryPanel = new LinearLayout(this); recoveryPanel.setOrientation(LinearLayout.VERTICAL);
    recoveryPanel.setGravity(Gravity.CENTER); recoveryPanel.setPadding(Ui.dp(this,20),Ui.dp(this,14),Ui.dp(this,20),Ui.dp(this,14));
    recoveryPanel.setBackground(Ui.roundedBackground(this, 12, 0x96000000));
    loadingIndicator = new ProgressBar(this);
    loadingIndicator.setContentDescription("Playback loading");
    recoveryPanel.addView(loadingIndicator, new LinearLayout.LayoutParams(Ui.dp(this,40),Ui.dp(this,40)));
    recoveryPanel.addView(status, new LinearLayout.LayoutParams(-1,-2));
    LinearLayout recoveryButtons = new LinearLayout(this); recoveryButtons.setGravity(Gravity.CENTER);
    recoveryButtons.setPadding(0, Ui.dp(this, 8), 0, 0);
    retryButton = new Button(this); retryButton.setText("Retry"); retryButton.setTextColor(Color.WHITE);
    retryButton.setBackground(Ui.focusDrawable(this, 6, 0xff2b3a4a));
    retryButton.setMinHeight(Ui.dp(this, 44)); retryButton.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 16), 0);
    retryButton.setContentDescription("Retry network playback");
    retryButton.setVisibility(View.GONE); retryButton.setOnClickListener(v -> retryNetworkPlayback());
    cancelButton = new Button(this); cancelButton.setText("Cancel"); cancelButton.setTextColor(Color.WHITE);
    cancelButton.setBackground(Ui.focusDrawable(this, 6, 0xff2b3a4a));
    cancelButton.setMinHeight(Ui.dp(this, 44)); cancelButton.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 16), 0);
    cancelButton.setContentDescription("Cancel network playback");
    cancelButton.setVisibility(networkSource ? View.VISIBLE : View.GONE); cancelButton.setOnClickListener(v -> cancelNetworkPlayback());
    LinearLayout.LayoutParams rbp = new LinearLayout.LayoutParams(-2, -2);
    rbp.setMargins(Ui.dp(this, 6), 0, Ui.dp(this, 6), 0);
    recoveryButtons.addView(retryButton, rbp); recoveryButtons.addView(cancelButton, rbp); recoveryPanel.addView(recoveryButtons);
    root.addView(recoveryPanel, new FrameLayout.LayoutParams(Ui.dp(this,320),-2,Gravity.CENTER));
    if (!controls) {
      top.setVisibility(View.GONE);
      bottom.setVisibility(View.GONE);
    } else if (tv) {
      play.post(play::requestFocus);
    }
    hud = Ui.text(this, "", 20, 0xe6ffffff);
    hud.setGravity(Gravity.CENTER);
    hud.setPadding(Ui.dp(this, 22), Ui.dp(this, 12), Ui.dp(this, 22), Ui.dp(this, 12));
    hud.setBackground(Ui.roundedBackground(this, 12, 0x88000000));
    hud.setVisibility(View.GONE);
    root.addView(hud, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
    idleDimOverlay = new View(this);
    idleDimOverlay.setBackgroundColor(0xEB000000);
    idleDimOverlay.setVisibility(View.GONE);
    idleDimOverlay.setClickable(false);
    idleDimOverlay.setFocusable(false);
    root.addView(idleDimOverlay, new FrameLayout.LayoutParams(-1, -1));
    seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      public void onStartTrackingTouch(SeekBar s) {
        dragging = true;
      }
      public void onStopTrackingTouch(SeekBar s) {
        dragging = false;
        if (!playerAvailable()) return;
        seekPlayback(s.getProgress() * engine.duration() / 10000);
      }
      public void onProgressChanged(SeekBar s, int p, boolean user) {
        if (user && playerAvailable()) {
          long target = p * engine.duration() / 10000;
          time.setText(Ui.time(target));
          if (!dragging) {
            controlAutoHide.interaction(android.os.SystemClock.uptimeMillis(), controlHideDelay());
            seekPlayback(target);
          }
        }
      }
    });
    scale = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
      public boolean onScaleBegin(ScaleGestureDetector detector) {
        transformGesture.begin(zoom, panX, panY, detector.getFocusX(), detector.getFocusY(),
            !locked && store.preferences().getBoolean("gesture_zoom", true));
        return true;
      }
      public boolean onScale(ScaleGestureDetector detector) {
        return true;
      }
      public void onScaleEnd(ScaleGestureDetector detector) {
        transformGesture.finish();
        state.panX = Math.round(panX);
        state.panY = Math.round(panY);
        state.zoomWidth = Math.round(zoom * 1000);
        if (session != null) session.notifySettingsChanged();
      }
    });
    gestures = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
      public boolean onDown(android.view.MotionEvent e) {
        return true;
      }
      public boolean onSingleTapConfirmed(android.view.MotionEvent e) {
        if (playerAvailable() && !locked)
          toggleControls();
        return true;
      }
      public boolean onDoubleTap(android.view.MotionEvent e) {
        if (!locked && store.preferences().getBoolean("gesture_double_tap", true)) {
          float w = root != null ? root.getWidth() : 0;
          long step = seekStepMs();
          if (w > 0 && e.getX() < w / 3f)
            seekByDelta(-step);
          else if (w > 0 && e.getX() > w * 2f / 3f)
            seekByDelta(step);
          else
            togglePause();
        }
        return true;
      }
    });
    gestures.setIsLongpressEnabled(false);
    root.setOnTouchListener((v, event) -> videoTouch(event));
    subtitle.setOnTouchListener((v, event) -> subtitleTouch(event, true));
    root.setOnApplyWindowInsetsListener((view, insets) -> {
      updateSubtitleSafeInsets(insets);
      return insets;
    });
    bottom.addOnLayoutChangeListener((view, left, top, right, bottomEdge,
        oldLeft, oldTop, oldRight, oldBottom) -> {
      updateBottomActionLayout();
      int panelHeight = controls && bottom.getVisibility() == View.VISIBLE ? bottomEdge - top : 0;
      if (panelHeight != lastAppliedPanelHeight) {
        bottom.post(this::applySubtitleGeometry);
      }
    });
    root.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
      if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
        transform();
        updateBottomActionLayout();
        applySubtitlePlacement();
      }
    });
    if (root.isAttachedToWindow()) root.requestApplyInsets();
    root.post(this::applySubtitlePlacement);
  }
  private void updateBottomActionLayout() {
    if (bottom == null || bottomButtons == null) return;
    int available = bottom.getWidth() - bottom.getPaddingLeft() - bottom.getPaddingRight();
    if (available > 0) updateBottomActionLayout(available);
  }
  private void updateBottomActionLayout(int availableWidth) {
    boolean twoRows = availableWidth < Ui.dp(this, 360);
    if (twoRows == bottomActionsTwoRows) return;
    View focused = getCurrentFocus();
    if (twoRows) {
      if (bottomLeft.getParent() != null) bottomButtons.removeView(bottomLeft);
      if (bottomRight.getParent() != null) bottomButtons.removeView(bottomRight);
      int split = (bottomActions.size() + 1) / 2;
      for (int i = 0; i < bottomActions.size(); i++) {
        View action = bottomActions.get(i);
        LinearLayout destination = i >= split ? bottomButtonsSecond : bottomButtons;
        if (action.getParent() != destination) {
          ViewParent parent = action.getParent();
          if (parent instanceof ViewGroup) ((ViewGroup) parent).removeView(action);
          destination.addView(action);
        }
      }
    } else {
      bottomButtons.removeAllViews();
      bottomButtonsSecond.removeAllViews();
      bottomLeft.removeAllViews();
      bottomRight.removeAllViews();
      for (View action : bottomLeftActions) {
        ViewParent parent = action.getParent();
        if (parent instanceof ViewGroup) ((ViewGroup) parent).removeView(action);
        bottomLeft.addView(action);
      }
      for (View action : bottomRightActions) {
        ViewParent parent = action.getParent();
        if (parent instanceof ViewGroup) ((ViewGroup) parent).removeView(action);
        bottomRight.addView(action);
      }
      ViewParent playParent = play.getParent();
      if (playParent instanceof ViewGroup) ((ViewGroup) playParent).removeView(play);
      bottomButtons.addView(bottomLeft, new LinearLayout.LayoutParams(0, -1, 1));
      bottomButtons.addView(play);
      bottomButtons.addView(bottomRight, new LinearLayout.LayoutParams(0, -1, 1));
    }
    bottomButtonsSecond.setVisibility(twoRows ? View.VISIBLE : View.GONE);
    bottomActionsTwoRows = twoRows;
    if (focused != null && bottomActions.contains(focused)) focused.requestFocus();
    bottom.post(this::applySubtitleGeometry);
  }
  private void updateSubtitleSafeInsets(WindowInsets insets) {
    int left, right;
    if (Build.VERSION.SDK_INT >= 30) {
      int[] safe = Api30Insets.systemBarsAndCutout(insets);
      left = safe[0];
      right = safe[1];
    } else {
      left = insets.getSystemWindowInsetLeft();
      right = insets.getSystemWindowInsetRight();
      if (Build.VERSION.SDK_INT >= 28) {
        int[] cutout = Api28Insets.safeSides(insets);
        left = Math.max(left, cutout[0]);
        right = Math.max(right, cutout[1]);
      }
    }
    if (left == subtitleSafeInsetLeft && right == subtitleSafeInsetRight) return;
    subtitleSafeInsetLeft = left;
    subtitleSafeInsetRight = right;
    applySubtitleGeometry();
  }
  private static final class Api30Insets {
    static int[] systemBarsAndCutout(WindowInsets insets) {
      android.graphics.Insets safe =
          insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
      return new int[] {safe.left, safe.right};
    }
  }
  private static final class Api30Storage {
    static boolean isExternalStorageManager() {
      return Environment.isExternalStorageManager();
    }
  }
  private static final class Api28Insets {
    static int[] safeSides(WindowInsets insets) {
      DisplayCutout cutout = insets.getDisplayCutout();
      return cutout == null ? new int[] {0, 0}
          : new int[] {cutout.getSafeInsetLeft(), cutout.getSafeInsetRight()};
    }
  }
  private IconView addIcon(LinearLayout parent, String name, View.OnClickListener action) {
    IconView icon = new IconView(this, name, 0xd8ffffff);
    parent.addView(icon, new LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48)));
    icon.setOnClickListener(action);
    return icon;
  }
  @Override
  public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
    texture.setDefaultBufferSize(width, height);
    surface = new Surface(texture);
    attachSurface(surface, width, height);
  }
  private void attachSurface(Surface target, int width, int height) {
    if (reopening || destroyed || engine == null) return;
    try {
      engine.setSurface(target);
      surfaceAttached = true;
      if (engine instanceof MpvEngine)
        ((MpvEngine) engine).resizeSurface(width, height);
      if (!loaded) {
        loaded = true;
        if (root != null && root.getHeight() > 0) applySubtitlePlacement();
        else applySubtitleScaling();
        session.beginLoading(!reusedSession);
        networkPlayback.begin(android.os.SystemClock.elapsedRealtime());
        if (engine instanceof MpvEngine && explicitPosition && state != null && state.positionMs > 1000L) {
          ((MpvEngine) engine).setOption("start",
              String.format(Locale.US, "%.3f", state.positionMs / 1000.0));
          startPositionApplied = true;
        } else {
          startPositionApplied = false;
        }
        engine.open(Uri.parse(session.networkRequest.url), session.networkRequest.headers);
        engine.pause();
      } else if (engine.isReady()) {
        applyHdrDisplayMode();
        applyDisplayFrameRate();
        transform();
        updateDecoderButton();
        startPlaybackService();
      }
    } catch (Exception ex) {
      if (networkSource) {
        status.setText(ex.getMessage());
        failNetworkPlayback(ex.getMessage());
      } else {
        failLocalPlayback();
      }
    }
  }
  @Override
  public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int w, int h) {
    texture.setDefaultBufferSize(w, h);
    if (engine instanceof MpvEngine)
      ((MpvEngine) engine).resizeSurface(w, h);
    transform();
    applySubtitlePlacement();
    applySubtitleSelection();
  }
  private boolean allowsBackgroundPlayback() {
    return backgrounding || enteringPip
        || (store != null && store.preferences().getBoolean("background_play", false))
        || (Build.VERSION.SDK_INT >= 26 && Api26.isInPip(this));
  }
  @Override
  public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
    surfaceAttached = false;
    resetDisplayFrameRate(surface);
    if (engine != null) {
      try {
        if (!allowsBackgroundPlayback() && engine.isPlaying()) engine.pause();
      } catch (Exception ignored) {
      }
      try {
        engine.setSurface(null);
      } catch (Exception ignored) {
      }
    }
    if (surface != null) {
      surface.release();
      surface = null;
    }
    return true;
  }
  @Override
  public void onSurfaceTextureUpdated(SurfaceTexture texture) {}
  @Override
  public void surfaceCreated(SurfaceHolder holder) {
    if (holder != softwareHolder || destroyed) return;
    surfaceValid = true;
    surfacePreDetached = false;
    Rect bounds = holder.getSurfaceFrame();
    DiagnosticLog.event(this, "Player", "surfaceCreated picker=" + pickerRequest
        + " bounds=" + bounds.width() + "x" + bounds.height());
    attachSurface(holder.getSurface(), bounds.width(), bounds.height());
  }
  @Override
  public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    if (holder != softwareHolder || destroyed || reopening || !playerAvailable()) return;
    if (engine instanceof MpvEngine && !((MpvEngine) engine).usesSoftwareRenderer())
      ((MpvEngine) engine).resizeSurface(width, height);
    transform();
    applySubtitlePlacement();
    applySubtitleSelection();
  }
  @Override
  public void surfaceDestroyed(SurfaceHolder holder) {
    if (holder != softwareHolder) return;
    surfaceValid = false;
    surfaceAttached = false;
    DiagnosticLog.event(this, "Player", "surfaceDestroyed picker=" + pickerRequest
        + " preDetached=" + surfacePreDetached);
    resetDisplayFrameRate(holder.getSurface());
    if (surfacePreDetached) {
      return;
    }
    if (engine != null) {
      try {
        if (!allowsBackgroundPlayback() && engine.isPlaying()) engine.pause();
      } catch (Exception ignored) {}
      if (engine instanceof MpvEngine) {
        try { ((MpvEngine) engine).setSubtitleOverlaySurface(null); } catch (Exception ignored) {}
      }
      try { engine.setSurface(null); } catch (Exception ignored) {}
    }
    // The framework owns this Surface; only TextureView wrappers are released by us.
  }
  /**
   * Launch SettingsActivity; on Android TV using zero-copy hardware surface without background
   * playback, detach the native video output on a worker thread first so Codec2 teardown never
   * stalls Settings on the main thread while keeping surfaceDestroyed() contract-safe.
   */
  void openSettings(final String section) {
    if (destroyed || isFinishing() || reopening) return;
    final Intent intent = new Intent(this, SettingsActivity.class);
    if (section != null && !section.isEmpty()) intent.putExtra("section", section);
    boolean allowBg = allowsBackgroundPlayback();
    if (!Ui.isTelevision(this) || allowBg || !ownsSession()
        || !(engine instanceof MpvEngine) || !((MpvEngine) engine).usesNativeHardwareSurface()
        || surfacePreDetached) {
      startActivity(intent);
      return;
    }
    if (openingSettings) return;
    openingSettings = true;
    handler.removeCallbacks(tick);
    flushPendingSeek();
    session.save();
    session.requestPause();
    resetDisplayFrameRate(activeSurface());
    final MpvEngine nativeEngine = (MpvEngine) engine;
    final PlaybackSession activeSession = session;
    new Thread(() -> {
      boolean detached = false;
      try { nativeEngine.setSubtitleOverlaySurface(null); } catch (Exception ignored) {}
      try {
        nativeEngine.setSurface(null);
        detached = true;
      } catch (Exception ignored) {
        detached = false;
      }
      final boolean ok = detached;
      runOnUiThread(() -> {
        openingSettings = false;
        if (destroyed || isFinishing()) return;
        if (ok && session == activeSession) {
          surfacePreDetached = true;
          surfaceAttached = false;
        }
        try {
          startActivity(intent);
        } catch (RuntimeException ex) {
          surfacePreDetached = false;
          throw ex;
        }
      });
    }, "mpvtv-settings-detach").start();
  }
  private void startPlaybackService() {
    if (destroyed || reopening || !activityStarted) return;
    try {
      Intent service = new Intent(this, PlaybackService.class);
      if (Build.VERSION.SDK_INT >= 26)
        startForegroundService(service);
      else
        startService(service);
      playbackServiceStarted = true;
    } catch (Exception ex) {
      DiagnosticLog.event(this, "Player", "startPlaybackService failed=" + ex.getMessage());
    }
  }
  private void stopPlaybackService() {
    if (!playbackServiceStarted) return;
    playbackServiceStarted = false;
    try {
      stopService(new Intent(this, PlaybackService.class));
    } catch (Exception ignored) { }
  }
  private void wakeTickSoon() {
    if (!activityStarted || destroyed || reopening || networkStopped || localOpenFailed || engine == null)
      return;
    if (tickRunning) {
      tickWakeRequested = true;
      return;
    }
    handler.removeCallbacks(tick);
    handler.post(tick);
  }
  private void clearKeepScreenOn() {
    lastKeepScreenOn = false;
    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
  }
  private final Runnable tick = new Runnable() {
    public void run() {
      if (!activityStarted || destroyed || reopening || networkStopped || localOpenFailed || engine == null)
        return;
      tickRunning = true;
      tickWakeRequested = false;
      boolean playing = false, buffering = false;
      boolean inPip = Build.VERSION.SDK_INT >= 26 && Api26.isInPip(PlayerActivity.this);
      try {
        try {
          if (session != null && session.checkSleepTimer())
            showHud("Sleep timer");
          for (int i = 0; i < 8; i++) {
            String event = session.pollEvent();
            if (event == null)
              break;
            if ("end-file".equals(event)) {
              completePlaybackEnd();
              if (!activityStarted || destroyed || reopening || networkStopped || localOpenFailed || engine == null) return;
            }
            if (event.startsWith("error:")) {
              status.setText(event.substring(6));
              status.setVisibility(View.VISIBLE);
            }
          }
          if (!activityStarted || destroyed || reopening || networkStopped || localOpenFailed || engine == null) return;
          if (engine.isReady() && !applied) {
            applied = true;
            applyState();
            if (!activityStarted || destroyed || reopening || networkStopped || localOpenFailed || engine == null) return;
            applyHdrDisplayMode();
            if (!activityStarted || destroyed || reopening || networkStopped || localOpenFailed || engine == null) return;
            applyDisplayFrameRate();
            transform();
            autoSubtitles();
            if (!activityStarted || destroyed || reopening || networkStopped || localOpenFailed || engine == null) return;
          }
          if (applied && engine.isReady()) applyPickedTracks();
          if (applied) {
            int videoWidth = engine.width(), videoHeight = engine.height();
            boolean dimsChanged = videoWidth > 0 && videoHeight > 0
                && (videoWidth != knownVideoWidth || videoHeight != knownVideoHeight);
            if (videoWidth > 0 && videoHeight > 0
                && (dimsChanged || video.getWidth() != knownViewWidth || video.getHeight() != knownViewHeight)) {
              knownVideoWidth = videoWidth;
              knownVideoHeight = videoHeight;
              knownViewWidth = video.getWidth();
              knownViewHeight = video.getHeight();
              transform();
              if (dimsChanged) {
                if ("HW (GPU)".equals(decoder) && isUnsupportedUhdHwPlus(videoWidth, videoHeight)) {
                  DiagnosticLog.event(PlayerActivity.this, "Player", "hwplus_uhd_tv_auto_fallback "
                      + videoWidth + "x" + videoHeight);
                  Ui.message(PlayerActivity.this, "HW (GPU) is not supported for 4K video on this TV; switched to HW");
                  reopenWithDecoder("HW");
                  return;
                }
                applyHdrDisplayMode();
                if (!activityStarted || destroyed || reopening || networkStopped || localOpenFailed || engine == null) return;
                applyDisplayFrameRate();
                applySubtitleSelection();
                updateDecoderButton();
                if (!activityStarted || destroyed || reopening || networkStopped || localOpenFailed || engine == null) return;
              }
            }
            long pos = session.position(), duration = engine.duration();
            if (engine.isReady()) {
              lastPlaybackPosition = pos;
              if (duration > 0) lastPlaybackDuration = duration;
            }
            if (controls && !inPip) refreshControlsState(pos, duration);
            updatePipActions();
            updateSubtitles(engine.position());
            updateChapterSelection(pos);
            if (state.repeatA >= 0 && state.repeatB > state.repeatA && pos >= state.repeatB)
              session.seekExact(state.repeatA);
            if (status.getVisibility() == View.VISIBLE && engine.status().isEmpty())
              status.setVisibility(View.GONE);
          }
          updateNetworkPlayback(inPip);
        } catch (Exception ex) {
          status.setText(ex.getMessage());
          status.setVisibility(View.VISIBLE);
        }
        boolean keepOn = store.preferences().getBoolean("keep_screen_on", true)
            && engine != null && !destroyed && !networkStopped && !localOpenFailed;
        if (lastKeepScreenOn == null || lastKeepScreenOn.booleanValue() != keepOn) {
          lastKeepScreenOn = keepOn;
          if (keepOn) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
          else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        if (temporarySpeed && engine != null && !engine.isPlaying()) endTemporarySpeed();
        long nowMs = android.os.SystemClock.uptimeMillis();
        playing = engine != null && engine.isPlaying();
        buffering = engine != null && engine.isBuffering();
        boolean dimEligible = engine != null && applied && engine.isReady() && !buffering
            && hasWindowFocus() && !inPip && !dragging && !popupOpen
            && (recoveryPanel == null || recoveryPanel.getVisibility() != View.VISIBLE);
        boolean shouldDim = idleDimmer.update(nowMs, idleDimTimeoutMs(),
            engine != null && !playing, dimEligible);
        setIdleDimmed(shouldDim);
        if (controls && !inPip && engine != null
            && controlAutoHide.due(nowMs, controlHideDelay(), systemVolumeUntil,
                store.preferences().getBoolean("interface_auto_hide", true), playing && !buffering,
                engine.width() > 0 && engine.height() > 0, controls,
                locked || dragging || temporarySpeed || popupOpen || !hasWindowFocus() || inPip)
            && !shouldSuppressControlAutoHide())
          setControlsVisible(false);
      } finally {
        tickRunning = false;
      }
      if (activityStarted && !destroyed && !reopening && !networkStopped && !localOpenFailed && engine != null) {
        handler.removeCallbacks(this);
        if (tickWakeRequested) {
          tickWakeRequested = false;
          handler.post(this);
        } else {
          long nextDelay = PlaybackServicePolicy.nextPlayerTickDelayMs(
              applied, playing, buffering, controls, inPip,
              session != null && session.hasPendingSeek(), dragging,
              session != null && session.hasEnded());
          handler.postDelayed(this, nextDelay);
        }
      }
    }
  };
  private void updateNetworkPlayback(boolean inPip) {
    if (localOpenFailed) return;
    if (!networkSource) {
      boolean visible = !engine.status().isEmpty();
      recoveryPanel.setVisibility(visible ? View.VISIBLE : View.GONE);
      if (visible) { status.setVisibility(View.VISIBLE); status.setText("Opening".equals(engine.status()) ? "Opening…" : engine.status()); }
      loadingIndicator.setVisibility("Opening".equals(engine.status()) ? View.VISIBLE : View.GONE);
      return;
    }
    if (networkEnded) { recoveryPanel.setVisibility(View.GONE); return; }
    NetworkPlayback.Phase phase = networkPlayback.update(android.os.SystemClock.elapsedRealtime(),
        engine.isReady(), engine.isBuffering(), engine.isPlaying(), engine.isReady() ? "" : engine.status());
    if (phase == NetworkPlayback.Phase.FAILED) { failNetworkPlayback(networkPlayback.failure()); return; }
    boolean visible = phase != NetworkPlayback.Phase.PLAYABLE;
    if (engine instanceof MpvEngine && engine.isReady()) {
      MpvEngine mpv = (MpvEngine) engine;
      lastCacheSpeedBps = mpv.cacheSpeedBytesPerSec();
      long sampleInterval = PlaybackServicePolicy.networkCacheSampleIntervalMs(
          controls, inPip, visible, engine.isPlaying(), lastCacheSpeedBps, mpv.isDiskCacheActive());
      if (sampleInterval > 0L) {
        mpv.requestCacheStateRefreshAsync(sampleInterval);
      }
      lastCacheBufferedBytes = mpv.cacheSnapshot().displayBytes();
    }
    recoveryPanel.setVisibility(visible ? View.VISIBLE : View.GONE);
    if (visible) {
      status.setVisibility(View.VISIBLE); loadingIndicator.setVisibility(View.VISIBLE);
      if (phase == NetworkPlayback.Phase.OPENING) {
        status.setText("Opening…");
      } else {
        StringBuilder sb = new StringBuilder("Buffering ").append(engine.bufferPercentage()).append('%');
        if (lastCacheBufferedBytes > 0) sb.append(" · ").append(formatBytesMb(lastCacheBufferedBytes));
        if (lastCacheSpeedBps > 0) sb.append(" · ").append(formatByteRate(lastCacheSpeedBps));
        status.setText(sb.toString());
      }
    }
  }
  private void sampleNetworkCacheStats() {
    if (!networkSource || !(engine instanceof MpvEngine)) return;
    MpvEngine mpv = (MpvEngine) engine;
    mpv.requestCacheStateRefreshAsync(1000L);
    lastCacheSpeedBps = mpv.cacheSpeedBytesPerSec();
    lastCacheBufferedBytes = mpv.cacheSnapshot().displayBytes();
  }
  private static String formatBytesMb(long bytes) {
    if (bytes >= 1024L * 1024L * 1024L)
      return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    if (bytes >= 1024L * 1024L)
      return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    if (bytes >= 1024L)
      return String.format(Locale.US, "%.0f KB", bytes / 1024.0);
    return bytes + " B";
  }
  private static String formatByteRate(long bytesPerSec) {
    if (bytesPerSec >= 1024L * 1024L)
      return String.format(Locale.US, "%.1f MB/s", bytesPerSec / (1024.0 * 1024.0));
    if (bytesPerSec >= 1024L)
      return String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0);
    return bytesPerSec + " B/s";
  }
  private void refreshVisibleControls() {
    if (applied && playerAvailable()) refreshControlsState(session.position(), engine.duration());
  }
  private void refreshControlsState(long pos, long duration) {
    if (!dragging) {
      int prog = duration > 0 ? (int) Math.min(10000, Math.max(0, pos * 10000L / duration)) : 0;
      if (prog != lastSeekProgress) {
        lastSeekProgress = prog;
        seek.setProgress(prog);
      }
      String t = Ui.time(pos);
      if (!t.equals(lastTimeText)) {
        lastTimeText = t;
        time.setText(t);
      }
    }
    String end = showRemainingTime && duration > 0
        ? "-" + Ui.time(Math.max(0, duration - pos)) : Ui.time(duration);
    if (!end.equals(lastEndTimeText)) {
      lastEndTimeText = end;
      endTime.setText(end);
    }
    long bufferedMs = engine.bufferedPosition();
    int sec = duration > 0 ? (int) Math.min(10000, Math.max(0, bufferedMs * 10000.0 / duration)) : 0;
    if (sec != lastSeekSecondary) {
      lastSeekSecondary = sec;
      seek.setSecondaryProgress(sec);
    }
    updatePlayButton(engine.isPlaying());
    updateVolumeButton(false);
    updateChapterOverlay(pos, duration);
    if (bufferInfo != null) {
      if (!networkSource) {
        if (bufferInfo.getVisibility() != View.GONE) bufferInfo.setVisibility(View.GONE);
      } else {
        long aheadMs = (engine instanceof MpvEngine)
            ? ((MpvEngine) engine).cacheDurationMs()
            : Math.max(0, bufferedMs - pos);
        sampleNetworkCacheStats();
        long speedBps = lastCacheSpeedBps;
        long bufferedBytes = lastCacheBufferedBytes;
        boolean diskBytes = engine instanceof MpvEngine && ((MpvEngine) engine).hasDiskCacheBytes();
        boolean buffering = engine.isBuffering();
        StringBuilder sb = new StringBuilder();
        if (buffering) {
          sb.append("Buffering ").append(engine.bufferPercentage()).append('%');
          if (bufferedBytes > 0) sb.append(" · ").append(formatBytesMb(bufferedBytes)).append(diskBytes ? " disk" : "");
          if (speedBps > 0) sb.append(" · ").append(formatByteRate(speedBps));
        } else if (aheadMs >= 1000 || bufferedBytes > 0 || speedBps > 0) {
          long aheadSec = aheadMs / 1000;
          if (aheadSec > 0) {
            String aheadText = aheadSec >= 60
                ? (aheadSec / 60) + "m " + (aheadSec % 60) + "s" : aheadSec + "s";
            sb.append("+").append(aheadText);
          }
          if (bufferedBytes > 0) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(formatBytesMb(bufferedBytes));
            if (diskBytes) sb.append(" disk");
          }
          if (speedBps > 0) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(formatByteRate(speedBps));
          }
        }
        String info = sb.toString();
        if (info.isEmpty()) {
          if (bufferInfo.getVisibility() != View.GONE) bufferInfo.setVisibility(View.GONE);
        } else {
          if (!info.equals(lastBufferText)) {
            lastBufferText = info;
            bufferInfo.setText(info);
          }
          if (bufferInfo.getVisibility() != View.VISIBLE) bufferInfo.setVisibility(View.VISIBLE);
        }
      }
    }
  }
  private void cycleZoomMode() {
    int[] modes = {0, 1, 2, 3};
    String[] labels = {"Fit to screen", "Stretch", "Crop", "100%"};
    int nextIdx = 0;
    for (int i = 0; i < modes.length; i++) {
      if (state.zoomMode == modes[i]) { nextIdx = (i + 1) % modes.length; break; }
    }
    state.zoomMode = modes[nextIdx];
    zoom = 1;
    panX = panY = 0;
    state.panX = state.panY = 0;
    state.zoomWidth = 1000;
    transform();
    if (session != null) session.notifySettingsChanged();
    showHud(labels[nextIdx]);
  }
  private void failNetworkPlayback(String reason) {
    if (networkStopped) return;
    DiagnosticLog.event(this, "Player", "failNetworkPlayback decoder=" + decoder + " reason=" + reason);
    networkStopped = true;
    clearKeepScreenOn();
    String message = reason == null || reason.isEmpty() ? "Unable to play the network stream." : reason;
    networkPlayback.fail(message);
    if (applied) state.positionMs = lastPlaybackPosition;
    if (session != null) session.cancelSeek();
    handler.removeCallbacks(commitPendingSeek);
    if (playbackServiceStarted) {
      // A rapid open failure can precede PlaybackService.onCreate(). Stopping the
      // pending foreground service directly would then violate its startup contract.
      // Route stop through onStartCommand so onCreate() can promote it first.
      playbackServiceStarted = false;
      Intent stop = new Intent(this, PlaybackService.class).setAction("stop");
      if (session != null) stop.putExtra("session_identity", System.identityHashCode(session));
      try {
        if (Build.VERSION.SDK_INT >= 26 && activityStarted)
          startForegroundService(stop);
        else
          stopService(new Intent(this, PlaybackService.class));
      } catch (Exception ignored) { }
    }
    // Failed native input is already closed. Interrupt an active/preparing input
    // asynchronously so a stalled socket never ANRs the main thread.
    if (engine != null && (engine.isReady() || "Opening".equals(engine.status()))) PlaybackSession.stopAsync();
    setControlsVisible(false);
    recoveryPanel.setVisibility(View.VISIBLE); loadingIndicator.setVisibility(View.GONE);
    status.setVisibility(View.VISIBLE); status.setText(message);
    retryButton.setVisibility(View.VISIBLE); cancelButton.setVisibility(View.VISIBLE);
    retryButton.post(retryButton::requestFocus);
  }
  private void retryNetworkPlayback() {
    Intent next = new Intent(this, PlayerActivity.class)
        .setData(uri)
        .putExtra("title", mediaTitle)
        .putExtra("position", state.positionMs)
        .putExtra("decoder", decoder)
        .setFlags(getIntent().getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION));
    if (session != null) session.playbackContext.apply(next, uri);
    forwardSessionExtras(next, false, true);
    reopening = true;
    PlaybackSession.stopAsync();
    session = null;
    engine = null;
    relaunchSelf(next);
  }
  private void failLocalPlayback() {
    if (localOpenFailed) return;
    DiagnosticLog.event(this, "Player", "failLocalPlayback decoder=" + decoder
        + " status=" + (engine == null ? "null" : engine.status()));
    localOpenFailed = true;
    clearKeepScreenOn();
    handler.removeCallbacks(tick);
    if (session != null) session.requestPause();
    else if (engine != null) engine.pause();
    setControlsVisible(false);
    recoveryPanel.setVisibility(View.VISIBLE);
    loadingIndicator.setVisibility(View.GONE);
    status.setVisibility(View.VISIBLE);
    status.setText("Unable to play this media.");
    retryButton.setVisibility(View.VISIBLE);
    cancelButton.setVisibility(View.VISIBLE);
    retryButton.post(retryButton::requestFocus);
  }
  private void cancelNetworkPlayback() {
    networkStopped = true;
    localOpenFailed = true;
    deliverPlaybackResult("user");
    stopPlaybackService(); PlaybackSession.stopAsync();
    if (uri != null && "127.0.0.1".equals(uri.getHost())) SmbStreamProxy.stopIfMatches(uri.toString());
    finish();
  }
  private void applyState() {
    startPlaybackService();
    if (engine instanceof MpvEngine && ((MpvEngine) engine).canDeinterlace()
        && !((MpvEngine) engine).setVideoProcessing(state.videoProcessing))
      Ui.message(this, "Saved deinterlacing could not be applied");
    if (!session.refreshAudioEffects() && engine instanceof MpvEngine)
      Ui.message(this, "Saved audio effects could not be applied");
    applySubtitleSelection();
    if (destroyed || reopening || engine == null) return;
    engine.setSpeed(state.playbackSpeed);
    updateSpeedButton();
    updateDecoderButton();
    loadChapterMarkers();
    if (DiagnosticLog.isEnabled(this) && engine instanceof MpvEngine) {
      MpvEngine mpv = (MpvEngine) engine;
      DiagnosticLog.event(this, "Player", "applyState label=" + decoderDisplayLabel()
          + " diag=" + mpv.diagnostics() + " hdr=" + mpv.isHdrVideo()
          + " dv=" + mpv.isDolbyVisionStream() + " dv5=" + mpv.isDolbyVisionProfile5());
    }
    boolean muted = store.preferences().getBoolean("player_mute", false);
    engine.setVolume(muted ? 0 : softwareVolumeBoost);
    engine.setAudioDelay(state.audioOffsetMs / 1000.0);
    engine.setSubtitleDelay(state.subtitleSyncMs / 1000.0);
    engine.setSubtitleSpeed(state.subtitleSpeed);
    applySubtitlePlacement();
    if (state.audioTrack >= 0)
      engine.selectTrack("audio", state.audioTrack);
    if (state.videoTrack >= 0)
      engine.selectTrack("video", state.videoTrack);
    if (!reattaching && state.externalAudioUri != null) {
      try {
        engine.addAudio(Uri.parse(state.externalAudioUri));
      } catch (Exception ex) {
        Ui.message(this, "External audio is unavailable: " + ex.getMessage());
      }
    }
    if (!secureUri) store.rememberMedia(uri, state, mediaTitle, true);
    if (startPositionApplied && engine instanceof MpvEngine)
      ((MpvEngine) engine).setOption("start", "none");
    if (reattaching && !explicitPosition) {
      startPositionApplied = false;
      return;
    }
    final long resumePosition = state.positionMs;
    if (!explicitPosition && resumePosition > 1000 && "ask".equals(store.resumePolicy())) {
      CheckBox remember = new CheckBox(this);
      remember.setText("Use by default");
      AlertDialog resumeDialog = new AlertDialog.Builder(this)
          .setTitle("Resume at " + Ui.time(state.positionMs) + "?")
          .setView(remember)
          .setItems(new String[] {"Resume", "Start over"},
              (d, w) -> {
                if (remember.isChecked())
                  store.preferences()
                      .edit()
                      .putString("resume_last", w == 0 ? "resume" : "startover")
                      .apply();
                if (w == 0)
                  session.seekExact(resumePosition);
                else {
                  state.positionMs = 0;
                  state.repeatA = -1;
                  state.repeatB = -1;
                }
                session.beginPlayback();
                if (session.playWhenReady())
                  engine.play();
                else
                  engine.pause();
              })
          .setOnCancelListener(d -> {
            stopPlaybackService();
            PlaybackSession.stop();
            if (uri != null && "127.0.0.1".equals(uri.getHost())) SmbStreamProxy.stopIfMatches(uri.toString());
            finish();
          })
          .create();
      resumeDialog.setOnShowListener(d -> {
        ListView lv = resumeDialog.getListView();
        if (lv != null) {
          lv.setItemsCanFocus(false);
          lv.setSelection(0);
          lv.requestFocus();
          lv.post(() -> {
            remember.clearFocus();
            lv.setSelection(0);
            lv.requestFocus();
          });
        }
      });
      resumeDialog.show();
    } else {
      boolean usedStart = startPositionApplied;
      startPositionApplied = false;
      if (explicitPosition || (state.positionMs > 0 && "resume".equals(store.resumePolicy()))) {
        if (!usedStart || Math.abs(engine.position() - state.positionMs) > 250L)
          session.seekExact(state.positionMs);
      }
      session.beginPlayback();
      if (session.playWhenReady())
        engine.play();
      else
        engine.pause();
    }
  }
  private MediaItem mediaItem() {
    File file = "file".equals(uri.getScheme()) ? new File(uri.getPath()) : null;
    if (file == null && "content".equals(uri.getScheme()))
      try (android.database.Cursor c = getContentResolver().query(uri,
               new String[] {android.provider.MediaStore.Video.Media.DATA}, null, null, null)) {
        if (c != null && c.moveToFirst() && c.getString(0) != null)
          file = new File(c.getString(0));
      } catch (Exception ignored) {
      }
    String fileName = file != null ? file.getName() : new SubtitleRepository(this).displayName(uri);
    String parent=file == null ? "Media" : file.getParent();
    if(file==null)parent=session.playbackContext.verifiedParent(this,uri);
    return new MediaItem(uri, fileName, "video/*", parent,
        file == null ? 0 : file.length(), file == null ? 0 : file.lastModified(), engine.duration(),
        engine.width(), engine.height(), file);
  }
  private static final class PreparedSubtitle {
    final Uri candidate, prepared, suppliedCompanion;
    final SubtitleRepository.Track track;
    final boolean emptyText;
    boolean engineAdded;
    PreparedSubtitle(Uri candidate, Uri prepared, Uri suppliedCompanion, SubtitleRepository.Track track) {
      this.candidate = candidate;
      this.prepared = prepared;
      this.suppliedCompanion = suppliedCompanion;
      this.track = track;
      emptyText = !track.engineRequired && track.cues.isEmpty();
    }
  }
  private double videoFps() {
    if (engine instanceof MpvEngine) {
      double fps = ((MpvEngine) engine).videoFrameRate();
      if (fps > 0 && !Double.isNaN(fps) && !Double.isInfinite(fps)) return fps;
    }
    return 25.0;
  }
  private PreparedSubtitle prepareSubtitle(Uri candidate, Uri suppliedCompanion) throws Exception {
    MpvEngine nativeEngine = engine instanceof MpvEngine ? (MpvEngine) engine : null;
    Cancellation cancellation = nativeEngine != null ? nativeEngine.subtitleCancellation() : new Cancellation();
    SubtitleRepository repository = new SubtitleRepository(this, cancellation);
    Uri input = nativeEngine == null ? candidate : nativeEngine.materializeSubtitle(candidate);
    SubtitleRepository.Track track = repository.readPrepared(
        candidate, input, store.preferences().getString("subtitle_encoding", ""), videoFps(), cancellation);
    String rememberedCompanion = state.subtitleCompanions.get(candidate.toString());
    Uri companion = suppliedCompanion != null ? suppliedCompanion
        : rememberedCompanion == null ? null : Uri.parse(rememberedCompanion);
    if (!track.engineRequired && track.cues.isEmpty())
      return new PreparedSubtitle(candidate, candidate, suppliedCompanion, track);
    Uri prepared = nativeEngine == null ? input : nativeEngine.prepareSubtitle(
        input, track, store.preferences().getString("subtitle_encoding", ""), companion);
    return new PreparedSubtitle(candidate, prepared, suppliedCompanion, track);
  }
  private void registerSubtitle(PreparedSubtitle item, boolean enable) throws Exception {
    if (item.emptyText) return;
    if (engine instanceof MpvEngine) {
      if (!item.engineAdded) {
        MpvEngine nativeEngine = (MpvEngine) engine;
        nativeEngine.addSubtitle(item.candidate, item.prepared, item.track.name, false);
        item.engineAdded = true;
      }
    } else if (item.track.engineRequired) {
      Ui.message(this, "This subtitle format requires the software playback engine");
      return;
    } else
      subtitleSelection.registerText(item.candidate.toString(), item.track.name);
    if (item.suppliedCompanion != null)
      state.subtitleCompanions.put(item.candidate.toString(), item.suppliedCompanion.toString());
    String key = "external:" + item.candidate;
    if (!subtitleDocuments.containsKey(key) && !item.track.cues.isEmpty())
      cueTracks.add(item.track);
    subtitleDocuments.put(key, item.track);
    if (!state.loadedSubtitleUris.contains(item.candidate.toString()))
      state.loadedSubtitleUris.add(item.candidate.toString());
    if (enable) {
      List<MediaEngine.Track> proposed = subtitleSelection.resolve();
      boolean alreadySelected = false;
      for (MediaEngine.Track selected : proposed)
        alreadySelected |= key.equals(subtitleSelection.key(selected));
      if (!alreadySelected)
        for (MediaEngine.Track available : subtitleSelection.tracks())
          if (key.equals(subtitleSelection.key(available))) {
            proposed.add(available);
            break;
          }
      if (canRenderSubtitles(proposed))
        subtitleSelection.selectExternal(item.candidate.toString(), false);
      else
        Ui.message(this, "Subtitle loaded; displaying another styled or embedded track "
            + "requires additional renderer support");
    }
  }
  private void autoSubtitles() {
    final List<String> loadedUris = new ArrayList<>(state.loadedSubtitleUris);
    final boolean autoSelect = !state.subtitleSelectionSet;
    workers.execute(() -> {
      try {
        List<Uri> list = new ArrayList<>();
        for (String s : loadedUris) list.add(Uri.parse(s));
        for (Uri suppliedSub : intentSubtitleUris)
          if (!list.contains(suppliedSub)) list.add(suppliedSub);
        String extra = store.preferences().getString("subtitle_folder", "");
        File extraFolder = extra.isEmpty() ? null : new File(extra);
        SubtitleRepository repository = engine instanceof MpvEngine
            ? new SubtitleRepository(this, ((MpvEngine) engine).subtitleCancellation())
            : new SubtitleRepository(this);
        final MediaItem media = mediaItem();
        Map<Uri, Uri> pairs = repository.vobSubPairs(media, extraFolder);
        for (Uri found : repository.discover(media, extraFolder))
          if (!list.contains(found))
            list.add(found);
        // Prefer a remembered root; otherwise present one index track for a proven binary pair.
        Set<Uri> omitted = new HashSet<>();
        for (Map.Entry<Uri, Uri> pair : pairs.entrySet()) {
          if (!"idx".equals(SubtitleRepository.extension(repository.displayName(pair.getKey())))) continue;
          Uri indexUri = pair.getKey(), dataUri = pair.getValue();
          String indexBinding = state.subtitleCompanions.get(indexUri.toString()),
              dataBinding = state.subtitleCompanions.get(dataUri.toString());
          if ((indexBinding != null && !indexBinding.equals(dataUri.toString()))
              || (dataBinding != null && !dataBinding.equals(indexUri.toString()))) continue;
          boolean indexSelected = state.selectedSubtitleKeys.contains("external:" + indexUri)
              || state.enabledSubtitleUris.contains(indexUri.toString());
          boolean dataSelected = state.selectedSubtitleKeys.contains("external:" + dataUri)
              || state.enabledSubtitleUris.contains(dataUri.toString());
          if (indexSelected && dataSelected) continue;
          boolean dataRemembered = loadedUris.contains(dataUri.toString())
              && !loadedUris.contains(indexUri.toString());
          omitted.add(dataSelected || dataRemembered ? indexUri : dataUri);
        }
        final List<PreparedSubtitle> prepared = new ArrayList<>();
        for (Uri candidate : list) {
          if (destroyed) return;
          if (omitted.contains(candidate)) continue;
          String remembered = state.subtitleCompanions.get(candidate.toString());
          Uri companion = remembered == null ? pairs.get(candidate) : null;
          try {
            PreparedSubtitle item = prepareSubtitle(candidate, companion);
            if (!item.emptyText && engine instanceof MpvEngine) {
              if (destroyed || PlaybackSession.current() != session) return;
              ((MpvEngine) engine).addSubtitle(item.candidate, item.prepared, item.track.name, false);
              item.engineAdded = true;
            }
            prepared.add(item);
          } catch (Exception ex) {
            showSubtitleLoadError(ex);
          }
        }
        runOnUiThread(() -> {
          if (destroyed || PlaybackSession.current() != session) return;
          for (PreparedSubtitle item : prepared) {
            try {
              registerSubtitle(item, intentEnabledSubtitles.contains(item.candidate));
            } catch (Exception ex) {
              Ui.message(this, ex.getMessage());
            }
          }
          // A persisted empty choice means "none", rather than another auto-selection.
          if (autoSelect && !state.subtitleSelectionSet) {
            List<SubtitleLanguage.Candidate> candidates = new ArrayList<>();
            List<MediaEngine.Track> allTracks = subtitleSelection.tracks();
            for (MediaEngine.Track t : allTracks) {
              if (!"sub".equals(t.type)) continue;
              String key = subtitleSelection.key(t);
              if (key == null) continue;
              if (key.startsWith("external:")) {
                candidates.add(new SubtitleLanguage.Candidate(
                    key, true,
                    SubtitleLanguage.fromSidecarName(media.name, t.name),
                    SubtitleLanguage.externalFormatPriority(t.name)));
              } else {
                candidates.add(new SubtitleLanguage.Candidate(
                    key, false,
                    SubtitleLanguage.fromTrackLanguage(t.language),
                    SubtitleLanguage.embeddedTrackPriority(t.forced, t.codec)));
              }
            }
            List<Locale> preferred = SubtitleLanguage.parsePreferred(
                store.preferences().getString("subtitle_language", ""), Locale.getDefault());
            String winnerKey = SubtitleLanguage.selectDefaultKey(candidates, preferred);
            if (winnerKey != null) {
              for (MediaEngine.Track t : allTracks) {
                if (winnerKey.equals(subtitleSelection.key(t))) {
                  subtitleSelection.choose(Collections.singletonList(t));
                  showHud(t.name);
                  break;
                }
              }
            }
          }
          applySubtitleSelection();
          session.save();
          if (engine instanceof MpvEngine
              && (getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)
                  != 0)
            handler.postDelayed(()
                                    -> android.util.Log.i("mpvTVDiagnostics",
                                        ((MpvEngine) engine).diagnostics()),
                1000);
        });
      } catch (Exception ex) {
        showSubtitleLoadError(ex);
      }
    });
  }
  private void showSubtitleLoadError(Exception error) {
    runOnUiThread(() -> {
      if (!destroyed && PlaybackSession.current() == session)
        Ui.message(this, error.getMessage());
    });
  }
  private void loadSubtitle(Uri candidate) {
    loadSubtitle(candidate, true);
  }
  private void loadSubtitle(Uri candidate, boolean enable) { loadSubtitle(candidate, enable, null); }
  private void loadSubtitle(Uri candidate, boolean enable, Uri suppliedCompanion) {
    try {
      DiagnosticLog.event(this, "Player", "loadSubtitle start uri=" + candidate);
      final PreparedSubtitle item = prepareSubtitle(candidate, suppliedCompanion);
      if (!item.emptyText && engine instanceof MpvEngine) {
        if (destroyed || PlaybackSession.current() != session) return;
        ((MpvEngine) engine).addSubtitle(item.candidate, item.prepared, item.track.name, false);
        item.engineAdded = true;
      }
      DiagnosticLog.event(this, "Player", "loadSubtitle prepared format=" + item.track.format
          + " cues=" + item.track.cues.size() + " engineAdded=" + item.engineAdded);
      runOnUiThread(() -> {
        if (destroyed || PlaybackSession.current() != session)
          return;
        try {
          registerSubtitle(item, enable);
          applySubtitleSelection();
          session.save();
          if (engine instanceof MpvEngine
              && (getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)
                  != 0)
            handler.postDelayed(()
                                    -> android.util.Log.i("mpvTVDiagnostics",
                                        ((MpvEngine) engine).diagnostics()),
                1000);
          if (enable)
            showHud(item.track.name);
        } catch (Exception ex) {
          Ui.message(this, ex.getMessage());
        }
      });
    } catch (Exception ex) {
      DiagnosticLog.event(this, "Player", "loadSubtitle error=" + ex.getMessage());
      showSubtitleLoadError(ex);
    }
  }
  private boolean canRenderSubtitles(List<MediaEngine.Track> choices) {
    int nativeTracks = 0;
    for (MediaEngine.Track choice : choices) {
      SubtitleRepository.Track document = subtitleDocuments.get(subtitleSelection.key(choice));
      if (document == null || document.engineRequired)
        nativeTracks++;
    }
    return nativeTracks <= (engine instanceof MpvEngine ? 2 : 1);
  }
  private List<SubtitleRepository.Track> selectedPlainSubtitles(List<MediaEngine.Track> choices) {
    List<SubtitleRepository.Track> plain = new ArrayList<>(choices.size());
    for (MediaEngine.Track choice : choices) {
      SubtitleRepository.Track document = subtitleDocuments.get(subtitleSelection.key(choice));
      if (document != null && document.plainComposition)
        plain.add(document);
    }
    return inSubtitleLoadOrder(plain);
  }
  private List<SubtitleRepository.Track> inSubtitleLoadOrder(List<SubtitleRepository.Track> selected) {
    if (selected.size() < 2)
      return selected;
    List<SubtitleRepository.Track> ordered = new ArrayList<>(selected.size());
    for (SubtitleRepository.Track document : subtitleDocuments.values())
      if (selected.contains(document))
        ordered.add(document);
    return ordered;
  }
  private void applySubtitleSelection() {
    if (subtitleSelection == null)
      return;
    List<MediaEngine.Track> choices = subtitleSelection.resolve();
    SubtitleRepository.Track single = choices.size() == 1
        ? subtitleDocuments.get(subtitleSelection.key(choices.get(0))) : null;
    List<SubtitleRepository.Track> plain = selectedPlainSubtitles(choices);
    boolean composeNonPlain = !(engine instanceof MpvEngine) || choices.size() > 2;
    boolean wasComposing = composingSubtitles;
    composingSubtitles = !plain.isEmpty() || composeNonPlain;
    nativeCueSwipeTrack = !composingSubtitles && single != null
        && ("srt".equals(single.format) || "vtt".equals(single.format)) ? single : null;
    List<SubtitleRepository.Track> composedText = new ArrayList<>();
    List<Integer> nativeIds = new ArrayList<>();
    for (MediaEngine.Track choice : choices) {
      SubtitleRepository.Track document = subtitleDocuments.get(subtitleSelection.key(choice));
      if (document != null && (document.plainComposition || (composeNonPlain && !document.engineRequired)))
        composedText.add(document);
      else if (nativeIds.size() < 2)
        nativeIds.add(choice.id);
    }
    List<SubtitleRepository.Track> orderedComposed = inSubtitleLoadOrder(composedText);
    List<SubtitleRepository.Track> fastPlain = orderedComposed.equals(plain) ? plain : Collections.emptyList();
    if (!plainSubtitleTracks.equals(fastPlain)) {
      plainSubtitleTracks = fastPlain;
      plainCaptionStart = plainCaptionEnd = 0;
    }
    textTracks.clear();
    textTracks.addAll(orderedComposed);
    if (engine instanceof MpvEngine)
      ((MpvEngine) engine).selectSubtitles(nativeIds);
    else
      engine.selectTrack("sub", nativeIds.isEmpty() ? -1 : nativeIds.get(0));
    engine.setSubtitleVisible(state.subtitlesVisible && !nativeIds.isEmpty());
    styledSubtitleSelection = false;
    for (MediaEngine.Track choice : choices) {
      SubtitleRepository.Track document = subtitleDocuments.get(subtitleSelection.key(choice));
      if ((document != null && document.engineRequired)
          || MpvEngine.isGraphicalSubtitleCodec(choice.codec))
        styledSubtitleSelection = true;
    }
    subtitleScale = Math.max(.5, Math.min(4, store.floatPreference("subtitle_scale", 1)));
    applySubtitleScaling();
    // With vo_mediacodec_embed's transparent subtitle overlay SurfaceView,
    // native SRT, styled ASS/SSA, and PGS/VobSub bitmaps render directly on top
    // of zero-copy hardware video with no fallback to mediacodec-copy needed.
    // CaptionTextView only renders composed multi-track plain text (or fallback if no overlay).
    boolean hwOverlayText = engine instanceof MpvEngine
        && ((MpvEngine) engine).isUsingMediaCodecEmbed()
        && subOverlay == null
        && state.subtitlesVisible && !nativeIds.isEmpty();
    boolean showJavaCaption = composingSubtitles || hwOverlayText;
    subtitle.setAlpha(showJavaCaption ? 1 : 0);
    subtitle.setVisibility(showJavaCaption && state.subtitlesVisible && !choices.isEmpty() ? View.VISIBLE : View.GONE);
    if (wasComposing != composingSubtitles)
      applySubtitlePlacement();
    updateSubtitles(engine.position());
  }
  /** Returns true when setFixedSize was requested and caller should wait for surfaceChanged. */
  private static boolean updateSubOverlayFixedSize(SurfaceHolder holder, int w, int h) {
    if (w <= 0 || h <= 0) return false;
    // Cap subtitle bitmap buffer at 1080p so 4K TV hardware SurfaceFlinger scales it cheaply.
    int maxW = 1920, maxH = 1080;
    if (w > maxW || h > maxH) {
      float scale = Math.min((float) maxW / w, (float) maxH / h);
      int tw = Math.max(2, Math.round(w * scale) & ~1);
      int th = Math.max(2, Math.round(h * scale) & ~1);
      holder.setFixedSize(tw, th);
      return true;
    }
    return false;
  }
  private void updateSubtitles(long playerMs) {
    if (!plainSubtitleTracks.isEmpty()) {
      updatePlainSubtitle(playerMs);
      return;
    }
    if (!composingSubtitles && engine instanceof MpvEngine) {
      if (subtitle.getAlpha() == 0f || subtitle.getVisibility() != View.VISIBLE) return;
      String plain = ((MpvEngine) engine).currentSubtitleText();
      if (!("plain:" + plain).equals(captionPayload)) {
        captionPayload = "plain:" + plain;
        subtitle.setText(plain);
      }
      return;
    }
    long subMs = SubtitleParser.subtitleTime(playerMs, state.subtitleSyncMs, state.subtitleSpeed);
    StringBuilder text = new StringBuilder();
    for (SubtitleRepository.Track track : textTracks)
      for (SubtitleCue cue : track.cues)
        if (cue.contains(subMs)) {
          if (text.length() > 0)
            text.append("<br>");
          text.append(cue.text.replace("\n", "<br>"));
        }
    String html = text.toString();
    if (!("html:" + html).equals(captionPayload)) {
      captionPayload = "html:" + html;
      subtitle.setText(Html.fromHtml(html));
    }
  }
  private void updatePlainSubtitle(long playerMs) {
    long clock = SubtitleParser.subtitleTime(playerMs, state.subtitleSyncMs, state.subtitleSpeed);
    if (plainCaptionStart <= clock && clock < plainCaptionEnd) return;
    long start = Long.MIN_VALUE, end = Long.MAX_VALUE;
    StringBuilder text = new StringBuilder();
    for (SubtitleRepository.Track track : plainSubtitleTracks) {
      for (SubtitleCue cue : track.cues) {
        if (cue.startMs > clock) {
          end = Math.min(end, cue.startMs);
          break;
        }
        if (cue.endMs <= clock) {
          start = Math.max(start, cue.endMs);
          continue;
        }
        start = Math.max(start, cue.startMs);
        end = Math.min(end, cue.endMs);
        if (text.length() != 0) text.append('\n');
        text.append(cue.text);
      }
    }
    plainCaptionStart = start;
    plainCaptionEnd = end;
    String caption = text.toString();
    if (!("plain:" + caption).equals(captionPayload)) {
      captionPayload = "plain:" + caption;
      subtitle.setText(caption);
    }
  }
  private void updatePlayButton(boolean playing) {
    if (lastPlayButtonPlaying != null && lastPlayButtonPlaying.booleanValue() == playing) return;
    lastPlayButtonPlaying = playing;
    String action = playing ? "Pause" : "Play";
    play.setKind(action);
    play.setContentDescription(action);
  }
  private void togglePause() {
    if (reopening || destroyed || session == null || engine == null) return;
    if(session.hasEnded()) {
      Intent replay = new Intent(this, PlayerActivity.class)
          .setData(uri)
          .putExtra("title", mediaTitle)
          .putExtra("decoder", decoder)
          .putExtra("position", 0L)
          .setFlags(getIntent().getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION));
      session.playbackContext.apply(replay, uri);
      forwardSessionExtras(replay, false, true);
      reopening = true;
      PlaybackSession.stopAsync();
      session = null;
      engine = null;
      relaunchSelf(replay);
      return;
    }
    boolean wasPlaying = engine.isReady() ? engine.isPlaying() : session.playWhenReady();
    if (wasPlaying) {
      session.requestPause();
      resetDisplayFrameRate(activeSurface());
    } else {
      session.requestPlay();
      applyDisplayFrameRate();
    }
    if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0)
      android.util.Log.i("mpvTVControls", "togglePause: ready=" + engine.isReady()
          + ", before=" + wasPlaying + ", after=" + engine.isPlaying());
    updatePlayButton(engine.isReady() ? engine.isPlaying() : session.playWhenReady());
    updatePipActions();
    wakeTickSoon();
  }
  private void toggleControls() {
    if (locked) {
      exitLockMode();
    }
    setControlsVisible(!controls);
  }
  private boolean shouldSuppressControlAutoHide() {
    if (hasAccessibilityFocus(top) || hasAccessibilityFocus(bottom))
      return true;
    android.view.accessibility.AccessibilityManager accessibility =
        (android.view.accessibility.AccessibilityManager) getSystemService(ACCESSIBILITY_SERVICE);
    return accessibility != null && accessibility.isTouchExplorationEnabled();
  }
  private static boolean hasAccessibilityFocus(View view) {
    if (view.isAccessibilityFocused()) return true;
    if (view instanceof ViewGroup) {
      ViewGroup group = (ViewGroup) view;
      for (int i = 0; i < group.getChildCount(); i++)
        if (hasAccessibilityFocus(group.getChildAt(i))) return true;
    }
    return false;
  }
  private void setControlsVisible(boolean visible) {
    controls = visible;
    controlAutoHide.reset();
    top.setVisibility(controls ? View.VISIBLE : View.GONE);
    bottom.setVisibility(controls ? View.VISIBLE : View.GONE);
    if (controls) {
      updateVolumeButton(true);
      refreshVisibleControls();
      if ("Auto".equals(decoder) && engine != null && engine.isReady()) updateDecoderButton();
      wakeTickSoon();
    }
    applySubtitleGeometry();
    getWindow().getDecorView().setSystemUiVisibility(controls ? View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                                              : View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
  }
  private int controlHideDelay() {
    int def = Ui.isTelevision(this) ? 4000 : 2000;
    return Math.max(1000, Math.min(60000, store.integerPreference("interface_auto_hide_delay", def)));
  }
  private final Runnable beginTemporarySpeed = () -> {
    if (playerAvailable() && !locked && hasWindowFocus() && engine.isReady() && engine.isPlaying()
        && store.preferences().getBoolean("gesture_long_press_speed", true)) {
      speedBeforeHold = state.playbackSpeed;
      double value = store.floatPreference("player_fast_speed", 2);
      if (Double.isNaN(value) || Double.isInfinite(value)) value = 2;
      value = Math.max(.25, Math.min(4, value));
      temporarySpeed = true;
      holdConsumed = true;
      session.temporaryPlaybackSpeed = value;
      engine.setSpeed(value);
      session.notifyPlaybackTransition();
      showHud("Hold: " + Math.round(value * 100) + "%");
      handler.removeCallbacks(PlayerActivity.this.hideHud);
    }
  };
  private void endTemporarySpeed() {
    handler.removeCallbacks(beginTemporarySpeed);
    if (!temporarySpeed) return;
    temporarySpeed = false;
    if (session == null || engine == null) return;
    session.temporaryPlaybackSpeed = 0;
    engine.setSpeed(speedBeforeHold);
    session.notifyPlaybackTransition();
    hud.setVisibility(View.GONE);
  }
  @Override public boolean dispatchTouchEvent(MotionEvent event) {
    long now = android.os.SystemClock.uptimeMillis();
    idleDimmer.activity(now);
    if (store != null) controlAutoHide.interaction(now, controlHideDelay());
    if (idleDimOverlay != null && idleDimOverlay.getVisibility() == View.VISIBLE) {
      if (event.getAction() == MotionEvent.ACTION_DOWN) {
        wokeFromIdleDim = true;
        setIdleDimmed(false);
        if (!locked) revealControlsForRemote();
        return true;
      }
      if (wokeFromIdleDim) {
        if (event.getAction() == MotionEvent.ACTION_UP
            || event.getAction() == MotionEvent.ACTION_CANCEL)
          wokeFromIdleDim = false;
        return true;
      }
    } else if (wokeFromIdleDim) {
      if (event.getAction() == MotionEvent.ACTION_UP
          || event.getAction() == MotionEvent.ACTION_CANCEL)
        wokeFromIdleDim = false;
      return true;
    }
    return super.dispatchTouchEvent(event);
  }
  @Override public void onWindowFocusChanged(boolean focused) {
    super.onWindowFocusChanged(focused);
    controlAutoHide.reset();
    if (!focused) endTemporarySpeed();
  }
  private void showHud(String value) {
    hud.setText(value);
    hud.setVisibility(View.VISIBLE);
    handler.removeCallbacks(hideHud);
    handler.postDelayed(hideHud, 900);
  }
  private final Runnable hideHud = () -> hud.setVisibility(View.GONE);
  private boolean usesSubtitlePadding() {
    return composingSubtitles && (subtitlePadding != null || subtitlePosition == null);
  }
  private int subtitlePositionPercent(Integer value) {
    return value == null ? 95 : value;
  }
  private int clampedSubtitlePadding(Integer value) {
    android.util.DisplayMetrics metrics = getApplicationContext().getResources().getDisplayMetrics();
    int max = SubtitlePadding.maximumDp(metrics.widthPixels, metrics.heightPixels, metrics.density);
    return Math.max(0, Math.min(max, value == null ? SubtitlePadding.DEFAULT_DP : value));
  }
  private float subtitlePaddingPixelsPerDp() {
    android.util.DisplayMetrics metrics = getApplicationContext().getResources().getDisplayMetrics();
    boolean portrait = getResources().getConfiguration().orientation
        == android.content.res.Configuration.ORIENTATION_PORTRAIT;
    return SubtitlePadding.pixelsPerDp(metrics.widthPixels, metrics.heightPixels, metrics.density, portrait);
  }
  private void applySubtitleGeometry() {
    if (root == null || root.getHeight() <= 0 || engine == null)
      return;
    int userMargin = root.getHeight() * (100 - subtitlePositionPercent(subtitlePosition)) / 100;
    int rawPanelHeight = controls && bottom.getVisibility() == View.VISIBLE ? bottom.getHeight() : 0;
    lastAppliedPanelHeight = rawPanelHeight;
    int panelMargin = rawPanelHeight > 0 ? rawPanelHeight + Ui.dp(this, 12) : 0;
    boolean usePadding = usesSubtitlePadding();
    int captionMargin = usePadding
        ? Math.round(clampedSubtitlePadding(subtitlePadding) * subtitlePaddingPixelsPerDp()) : userMargin;
    int totalBottom = usePadding ? Math.max(captionMargin, panelMargin)
        : Math.max(userMargin, panelMargin) + Ui.dp(this, 24);
    int alignment = store.integerPreference("subtitle_alignment", Gravity.CENTER_HORIZONTAL);
    if (alignment != Gravity.LEFT && alignment != Gravity.RIGHT)
      alignment = Gravity.CENTER_HORIZONTAL;
    float density = getResources().getDisplayMetrics().density;
    int leftPad = SubtitlePadding.leftPaddingPx(alignment, density);
    int rightPad = SubtitlePadding.rightPaddingPx(alignment, density);
    int bottomPad = SubtitlePadding.bottomPaddingPx(totalBottom, panelMargin);
    if (subtitle.getPaddingLeft() != leftPad || subtitle.getPaddingRight() != rightPad
        || subtitle.getPaddingBottom() != bottomPad)
      subtitle.setPadding(leftPad, 0, rightPad, bottomPad);
    FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) subtitle.getLayoutParams();
    if (params.leftMargin != subtitleSafeInsetLeft || params.rightMargin != subtitleSafeInsetRight
        || params.bottomMargin != panelMargin) {
      params.leftMargin = subtitleSafeInsetLeft;
      params.rightMargin = subtitleSafeInsetRight;
      params.bottomMargin = panelMargin;
      subtitle.setLayoutParams(params);
    }
    int tvMarginH = Ui.tvOverscanH(this), tvMarginV = Ui.tvOverscanV(this);
    int engineMargin = Math.max(tvMarginV, usePadding ? Math.max(captionMargin, panelMargin)
        : Math.max(userMargin, panelMargin) + Ui.dp(this, 24));
    engine.setSubtitlePosition(Math.max(0, 100 - engineMargin * 100 / root.getHeight()));
    if (engine instanceof MpvEngine) {
      int safeInset = Math.max(tvMarginH, Math.max(subtitleSafeInsetLeft, subtitleSafeInsetRight));
      // Keep mpv's normal 25px margin unless a larger TV overscan or system-bar/cutout inset requires more.
      ((MpvEngine) engine).setSubtitleOption("sub-margin-x", Integer.toString(Math.max(25, safeInset)));
    }
  }
  private void applySubtitlePlacement() {
    if (root == null || root.getHeight() <= 0 || engine == null)
      return;
    applySubtitleGeometry();
    if (engine instanceof MpvEngine) {
      MpvEngine nativeEngine = (MpvEngine) engine;
      boolean fitOverlay = store.preferences().getBoolean("subtitle_fit_overlay_to_video", true);
      nativeEngine.setSubtitleOption("sub-use-margins", fitOverlay ? "no" : "yes");
      nativeEngine.setSubtitleOption("sub-ass-force-margins", fitOverlay ? "no" : "yes");
    }
    SubtitleAppearance.apply(this, store.preferences(), subtitle, engine, root.getHeight(), null);
    applySubtitleScaling();
  }
  private void applySubtitleScaling() {
    if (engine == null)
      return;
    boolean applyScale = styledSubtitleSelection || (subtitleScale != 1.0);
    engine.setSubtitleScale(applyScale ? subtitleScale : 1);
    if (engine instanceof MpvEngine) {
      boolean ignoreAss = store.preferences().getBoolean("ass_ignore_embedded_fonts", false);
      boolean customPosOrScale = subtitleScale != 1.0 || subtitlePositionPercent(subtitlePosition) != 100;
      String override = ignoreAss ? "strip" : (customPosOrScale ? "scale" : "no");
      MpvEngine nativeEngine = (MpvEngine) engine;
      nativeEngine.setSubtitleOption("embeddedfonts", ignoreAss ? "no" : "yes");
      nativeEngine.setSubtitleOption("sub-ass-override", override);
      nativeEngine.setSubtitleOption("secondary-sub-ass-override", override);
    }
  }
  private float[] displayPixelScale(float uiW, float uiH) {
    if (Build.VERSION.SDK_INT >= 23 && uiW > 0 && uiH > 0) {
      int[] phys = Api23Display.physicalSize(this);
      if (phys != null && phys[0] > 0 && phys[1] > 0) {
        // Match physical orientation to UI orientation before computing scale.
        boolean uiLandscape = uiW >= uiH;
        boolean physLandscape = phys[0] >= phys[1];
        float pw = uiLandscape == physLandscape ? phys[0] : phys[1];
        float ph = uiLandscape == physLandscape ? phys[1] : phys[0];
        return new float[] {Math.max(1f, pw / uiW), Math.max(1f, ph / uiH)};
      }
    }
    return new float[] {1f, 1f};
  }
  private void transform() {
    if (video == null || root == null || root.getWidth() == 0 || engine == null)
      return;
    float vw = engine.width(), vh = engine.height();
    if (vw <= 0 || vh <= 0)
      return;
    float[] dispScale = displayPixelScale(root.getWidth(), root.getHeight());
    if (engine instanceof MpvEngine) {
      MpvEngine nativeEngine = (MpvEngine) engine;
      boolean software = nativeEngine.usesSoftwareRenderer();
      boolean hwSurface = nativeEngine.isUsingMediaCodecEmbed();
      if (hwSurface && video instanceof SurfaceView && root.getHeight() > 0) {
        float rw = root.getWidth(), rh = root.getHeight();
        float ratio = state.aspectH > 0 && state.aspectV > 0 ? state.aspectH / state.aspectV : vw / vh;
        float tw = rw, th = rw / ratio;
        if (state.zoomMode == 0 && th > rh || state.zoomMode == 2 && th < rh) {
          th = rh; tw = rh * ratio;
        } else if (state.zoomMode == 1) {
          tw = rw; th = rh;
        } else if (state.zoomMode == 3) {
          // 100% = 1:1 native video pixels on the physical display (not inflated 2x on 4K TV 1080p UI).
          tw = vw / dispScale[0];
          th = vh / dispScale[1];
        }
        int nw = Math.max(1, Math.round(tw * zoom)), nh = Math.max(1, Math.round(th * zoom));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) video.getLayoutParams();
        if (lp.width != nw || lp.height != nh) {
          lp.width = nw; lp.height = nh;
          video.setLayoutParams(lp);
        }
        video.setTranslationX(panX);
        video.setTranslationY(panY);
        int vidLeft = Math.round((rw - nw) / 2f + panX);
        int vidTop = Math.round((rh - nh) / 2f + panY);
        nativeEngine.setSubtitleVideoRect(vidLeft, vidTop, vidLeft + nw, vidTop + nh, Math.round(rw), Math.round(rh));
        return;
      }
      if (!hwSurface && !software && video instanceof SurfaceView) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) video.getLayoutParams();
        if (lp.width != -1 || lp.height != -1) {
          lp.width = -1; lp.height = -1;
          video.setLayoutParams(lp);
        }
        video.setTranslationX(0);
        video.setTranslationY(0);
      }
      if (video.getWidth() == 0 || video.getHeight() == 0)
        return;
      boolean scaledDisplayUnscaled = state.zoomMode == 3 && (dispScale[0] > 1.01f || dispScale[1] > 1.01f);
      nativeEngine.setOption("keepaspect", state.zoomMode == 1 && !software ? "no" : "yes");
      nativeEngine.setOption("panscan", state.zoomMode == 2 ? "1" : "0");
      nativeEngine.setOption("video-unscaled", state.zoomMode == 3 && !scaledDisplayUnscaled ? "yes" : "no");
      nativeEngine.setOption("video-aspect-override",
          software && state.zoomMode == 1 ? Float.toString(video.getWidth() / (float) video.getHeight())
          : state.aspectH > 0 && state.aspectV > 0 ? Float.toString(state.aspectH / state.aspectV)
                                                 : "-1");
      float width = video.getWidth(), height = video.getHeight();
      float ratio = state.aspectH > 0 && state.aspectV > 0
          ? state.aspectH / state.aspectV : vw / vh;
      float fitW = width, fitH = width / ratio;
      if (fitH > height) { fitH = height; fitW = height * ratio; }
      float targetW = width, targetH = width / ratio;
      if (state.zoomMode == 0 && targetH > height || state.zoomMode == 2 && targetH < height) {
        targetH = height;
        targetW = height * ratio;
      } else if (state.zoomMode == 1) {
        targetW = width;
        targetH = height;
      } else if (state.zoomMode == 3) {
        targetW = vw / dispScale[0];
        targetH = vh / dispScale[1];
      }
      double extraZoom = scaledDisplayUnscaled && fitW > 0 ? (targetW / fitW) : 1.0;
      if (software || !(video instanceof TextureView)) {
        nativeEngine.setOption("video-zoom", Double.toString(Math.log(zoom * extraZoom) / Math.log(2)));
        nativeEngine.setOption("video-pan-x", Float.toString(panX / (targetW * zoom)));
        nativeEngine.setOption("video-pan-y", Float.toString(panY / (targetH * zoom)));
        return;
      }
      if (scaledDisplayUnscaled) {
        nativeEngine.setOption("video-zoom", Double.toString(Math.log(extraZoom) / Math.log(2)));
      } else {
        nativeEngine.setOption("video-zoom", "0");
      }
      // mpv already fits its video into the Android surface. Apply only user zoom/pan here.
      Matrix nativeTransform = new Matrix();
      nativeTransform.setScale(zoom, zoom, video.getWidth() / 2f, video.getHeight() / 2f);
      nativeTransform.postTranslate(panX, panY);
      ((TextureView) video).setTransform(nativeTransform);
      return;
    }
    if (!(video instanceof TextureView) || video.getWidth() == 0 || video.getHeight() == 0)
      return;
    float width = video.getWidth(), height = video.getHeight(),
          ratio = state.aspectH > 0 && state.aspectV > 0 ? state.aspectH / state.aspectV : vw / vh;
    float targetW = width, targetH = width / ratio;
    if (state.zoomMode == 0 && targetH > height) {
      targetH = height;
      targetW = height * ratio;
    } else if (state.zoomMode == 2 && targetH < height) {
      targetH = height;
      targetW = height * ratio;
    } else if (state.zoomMode == 1) {
      targetW = width;
      targetH = height;
    } else if (state.zoomMode == 3) {
      targetW = vw / dispScale[0];
      targetH = vh / dispScale[1];
    }
    Matrix matrix = new Matrix();
    matrix.setScale(targetW / width * zoom, targetH / height * zoom, width / 2, height / 2);
    matrix.postTranslate(panX, panY);
    ((TextureView) video).setTransform(matrix);
  }
  private boolean ownsSession() {
    return session != null && PlaybackSession.current() == session;
  }
  private boolean playerAvailable() {
    return !destroyed && !reopening && ownsSession() && engine != null && session.engine == engine;
  }

  private boolean videoTouch(MotionEvent event) {
    if (!playerAvailable()) return true;
    int action = event.getActionMasked();
    if (action == MotionEvent.ACTION_DOWN)
      videoCaptionSwipe = isRaisedNativeCueSwipeOrigin(event.getY());
    else if (action == MotionEvent.ACTION_POINTER_DOWN && captionGesture == 0)
      videoCaptionSwipe = false;
    if (!videoCaptionSwipe)
      return touch(event);
    MotionEvent captionEvent = MotionEvent.obtain(event);
    captionEvent.offsetLocation(-subtitle.getLeft(), -subtitle.getTop());
    try {
      return subtitleTouch(captionEvent, false);
    } finally {
      captionEvent.recycle();
      if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)
        videoCaptionSwipe = false;
    }
  }

  private boolean isRaisedNativeCueSwipeOrigin(float y) {
    if (locked || nativeCueSwipeTrack == null || subtitle.getVisibility() != View.VISIBLE
        || subtitle.length() == 0 || !store.preferences().getBoolean("gesture_subtitle_seek", true))
      return false;
    // Native text can stay above another cue's occupied lines after that cue ends.
    float above = subtitle.getTop() - y;
    if (above <= 0 || above > 2 * subtitle.getLineHeight())
      return false;
    long clock = SubtitleParser.subtitleTime(engine.position(), state.subtitleSyncMs, state.subtitleSpeed);
    return SubtitleParser.hasActiveCueWithEarlierOverlap(nativeCueSwipeTrack.cues, clock);
  }

  private boolean touch(MotionEvent e) {
    return touch(e, true);
  }
  private boolean touch(MotionEvent e, boolean allowLongPress) {
    if (!playerAvailable() || locked)
      return true;
    int action = e.getActionMasked();
    if (action == MotionEvent.ACTION_DOWN) {
      endTemporarySpeed(); holdConsumed = false;
      holdStartedAt = android.os.SystemClock.uptimeMillis();
      if (allowLongPress && engine.isReady() && engine.isPlaying()
          && store.preferences().getBoolean("gesture_long_press_speed", true))
        handler.postDelayed(beginTemporarySpeed, ViewConfiguration.getLongPressTimeout());
    } else if (action == MotionEvent.ACTION_MOVE) {
      float xdpi = getResources().getDisplayMetrics().xdpi;
      float ydpi = getResources().getDisplayMetrics().ydpi;
      if (xdpi <= 0) xdpi = getResources().getDisplayMetrics().density * 160;
      if (ydpi <= 0) ydpi = getResources().getDisplayMetrics().density * 160;
      boolean moved = Math.hypot((e.getX() - downX) * 25.4 / xdpi,
          (e.getY() - downY) * 25.4 / ydpi) >= 3;
      if (moved) {
        handler.removeCallbacks(beginTemporarySpeed);
        // Input can arrive late behind window/renderer work. Its timestamp still
        // identifies movement that happened before the scheduled hold deadline.
        if (temporarySpeed && e.getEventTime() < holdStartedAt + ViewConfiguration.getLongPressTimeout())
          endTemporarySpeed();
      }
    } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
        || action == MotionEvent.ACTION_POINTER_DOWN) {
      endTemporarySpeed();
      if (holdConsumed) {
        MotionEvent cancel = MotionEvent.obtain(e);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        scale.onTouchEvent(cancel); gestures.onTouchEvent(cancel); cancel.recycle();
        holdConsumed = false;
        return true;
      }
    }
    if (action == MotionEvent.ACTION_POINTER_DOWN && e.getPointerCount() == 2) {
      transformSpan = Math.hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0));
      transformGesture.begin(zoom, panX, panY, (e.getX(0) + e.getX(1)) / 2,
          (e.getY(0) + e.getY(1)) / 2,
          !locked && store.preferences().getBoolean("gesture_zoom", true));
    } else if (action == MotionEvent.ACTION_MOVE && e.getPointerCount() == 2) {
      double span = Math.hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0));
      float factor = transformSpan > 0 && span > 0 ? (float) (span / transformSpan) : 1;
      transformSpan = span;
      if (transformGesture.update((e.getX(0) + e.getX(1)) / 2,
          (e.getY(0) + e.getY(1)) / 2, factor)) {
        zoom = transformGesture.zoom();
        panX = transformGesture.panX();
        panY = transformGesture.panY();
        transform();
        showHud(Math.round(zoom * 100) + "%");
      }
    } else if (action == MotionEvent.ACTION_POINTER_UP && e.getPointerCount() <= 2) {
      transformGesture.finish();
      transformSpan = 0;
      state.panX = Math.round(panX);
      state.panY = Math.round(panY);
      state.zoomWidth = Math.round(zoom * 1000);
    }
    scale.onTouchEvent(e);
    gestures.onTouchEvent(e);
    // A replay double-tap can detach the session synchronously on ACTION_DOWN.
    if (!playerAvailable() || temporarySpeed) return true;
    switch (e.getActionMasked()) {
      case MotionEvent.ACTION_DOWN:
        downX = e.getX();
        downY = e.getY();
        gestureStart = engine.position();
        gestureVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        break;
      case MotionEvent.ACTION_MOVE:
        if (e.getPointerCount() > 1)
          break;
        float dx = e.getX() - downX, dy = e.getY() - downY;
        int touchW = root != null && root.getWidth() > 0 ? root.getWidth() : Math.max(1, video.getWidth());
        int touchH = root != null && root.getHeight() > 0 ? root.getHeight() : Math.max(1, video.getHeight());
        if (Math.abs(dx) > Math.abs(dy) && Math.abs(dx) > Ui.dp(this, 18)
            && store.preferences().getBoolean("gesture_seek", true)) {
          long target = Math.max(0,
              Math.min(engine.duration(),
                  gestureStart
                      + Math.round(dx / touchW * Math.min(180000, engine.duration()))));
          showHud(Ui.time(target));
          time.setText(Ui.time(target));
          dragging = true;
        } else if (Math.abs(dy) > Ui.dp(this, 18)) {
          if (downX < touchW / 2f
              && store.preferences().getBoolean("gesture_brightness", true)) {
            manualBrightnessAdjusted = true;
            WindowManager.LayoutParams params = getWindow().getAttributes();
            params.screenBrightness =
                Math.max(.02f, Math.min(1, brightness - dy / touchH));
            getWindow().setAttributes(params);
            showHud("Brightness " + Math.round(params.screenBrightness * 100) + "%");
          } else if (store.preferences().getBoolean("gesture_volume", true)) {
            int max = Math.max(1, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            boolean boostAllowed = store.preferences().getBoolean("volume_boost", false);
            if (!boostAllowed) {
              int value = Math.max(
                  0, Math.min(max, gestureVolume - Math.round(dy / touchH * max)));
              audio.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0);
              softwareVolumeBoost = 1.0;
              if (!store.preferences().getBoolean("player_mute", false)) engine.setVolume(1.0);
              showHud("Volume " + Math.round(value * 100f / max) + "%");
            } else {
              float startPct = gestureVolume * 100f / max + (float) ((softwareVolumeBoost - 1.0) * 100.0);
              float pct = Math.max(0f, Math.min(200f, startPct - dy / touchH * 200f));
              if (pct <= 100f) {
                int value = Math.max(0, Math.min(max, Math.round(pct / 100f * max)));
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0);
                softwareVolumeBoost = 1.0;
                if (!store.preferences().getBoolean("player_mute", false)) engine.setVolume(1.0);
                showHud("Volume " + Math.round(pct) + "%");
              } else {
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0);
                softwareVolumeBoost = pct / 100.0;
                if (!store.preferences().getBoolean("player_mute", false)) engine.setVolume(softwareVolumeBoost);
                showHud("Volume " + Math.round(pct) + "% (Boost)");
              }
            }
            updateVolumeButton(true);
          }
        }
        break;
      case MotionEvent.ACTION_UP:
        state.panX = Math.round(panX);
        state.panY = Math.round(panY);
        if (dragging) {
          int upW = root != null && root.getWidth() > 0 ? root.getWidth() : Math.max(1, video.getWidth());
          long target = Math.max(0,
              Math.min(engine.duration(),
                  gestureStart
                      + Math.round((e.getX() - downX) / upW
                          * Math.min(180000, engine.duration()))));
          seekPlayback(target);
          dragging = false;
        }
        float b = getWindow().getAttributes().screenBrightness;
        if (b > 0)
          brightness = b;
        state.zoomWidth = Math.round(zoom * 1000);
        break;
      case MotionEvent.ACTION_CANCEL:
        state.panX = Math.round(panX);
        state.panY = Math.round(panY);
        dragging = false;
        break;
    }
    return true;
  }
  private boolean captionTextHit(float x, float y) {
    android.text.Layout layout = subtitle.getLayout();
    if (layout == null || subtitle.getText().length() == 0)
      return false;
    float localY = y - subtitle.getTotalPaddingTop();
    if (localY < 0 || localY >= layout.getHeight())
      return false;
    int line = layout.getLineForVertical((int) localY);
    float localX = x - subtitle.getTotalPaddingLeft();
    return localX >= layout.getLineLeft(line) && localX <= layout.getLineRight(line);
  }
  private void forwardCaptionTouch(MotionEvent e, boolean cancel, boolean allowLongPress) {
    MotionEvent forwarded = MotionEvent.obtain(e);
    forwarded.offsetLocation(subtitle.getLeft(), subtitle.getTop());
    if (cancel)
      forwarded.setAction(MotionEvent.ACTION_CANCEL);
    touch(forwarded, allowLongPress);
    forwarded.recycle();
  }
  private boolean subtitleTouch(MotionEvent e, boolean allowAppearance) {
    if (!playerAvailable() || locked)
      return true;
    int action = e.getActionMasked();
    float onset = SubtitlePadding.gestureOnsetPx(getResources().getDisplayMetrics().densityDpi);
    if (action == MotionEvent.ACTION_DOWN) {
      captionDownX = e.getRawX();
      captionDownY = e.getRawY();
      captionStartPosition = subtitlePosition;
      captionStartPadding = subtitlePadding;
      captionUsesPadding = usesSubtitlePadding();
      captionGesture = 0;
      captionHit = allowAppearance && captionTextHit(e.getX(), e.getY());
      boolean suppressHold = captionHit && store.preferences().getBoolean("gesture_subtitles", true);
      forwardCaptionTouch(e, false, !suppressHold);
    } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
      if (captionGesture == -1) {
        forwardCaptionTouch(e, false, false);
        return true;
      }
      if (captionGesture == 0 && e.getPointerCount() == 2) {
        boolean bothInCaption = allowAppearance && e.getY(0) >= 0 && e.getY(1) >= 0;
        boolean hasSubtitles = subtitle.getText().length() > 0 || styledSubtitleSelection;
        if (bothInCaption && hasSubtitles
            && store.preferences().getBoolean("gesture_subtitle_zoom", true)) {
          captionSpanX = Math.abs(e.getX(1) - e.getX(0));
          captionSpanY = Math.abs(e.getY(1) - e.getY(0));
          captionStartSize = subtitle.getTextSize() / getResources().getDisplayMetrics().scaledDensity;
          captionStartScale = store.preferences().getFloat("subtitle_scale", 1);
          captionAlternate = !composingSubtitles && styledSubtitleSelection;
          captionGesture = 3;
          forwardCaptionTouch(e, true, false);
        } else {
          captionGesture = -1;
          forwardCaptionTouch(e, false, false);
        }
      }
    } else if (action == MotionEvent.ACTION_MOVE) {
      if (captionGesture == -1) {
        forwardCaptionTouch(e, false, false);
        return true;
      }
      if (captionGesture == 3) {
        if (e.getPointerCount() == 2 && (captionSpanX > 0 || captionSpanY > 0)) {
          float x = Math.abs(e.getX(1) - e.getX(0)), y = Math.abs(e.getY(1) - e.getY(0));
          float factor = x > y && captionSpanX > 0 ? x / captionSpanX
              : captionSpanY > 0 ? y / captionSpanY
              : x / captionSpanX;
          if (captionAlternate) {
            subtitleScale = Math.max(.5, Math.min(4, captionStartScale * factor));
            if (subtitleScale >= .995 && subtitleScale < 1.005)
              subtitleScale = 1;
            applySubtitleScaling();
            showHud("Subtitle scale " + Math.round(subtitleScale * 100) + "%");
          } else {
            float size = Math.max(16, Math.min(60, captionStartSize * factor));
            subtitle.setTextSize(size);
            applySubtitleFontSize(size);
            showHud("Subtitle size " + Math.round(size) + " sp");
          }
        }
        return true;
      }
      float dx = e.getRawX() - captionDownX, dy = e.getRawY() - captionDownY;
      if (captionGesture == 0 && e.getPointerCount() == 1 && Math.max(Math.abs(dx), Math.abs(dy)) > onset) {
        if (Math.abs(dx) > Math.abs(dy)
            && store.preferences().getBoolean("gesture_subtitle_seek", true)) {
          captionGesture = 1;
          captionOriginX = e.getRawX();
          forwardCaptionTouch(e, true, false);
        } else if (Math.abs(dy) >= Math.abs(dx) && captionHit
            && store.preferences().getBoolean("gesture_subtitles", true)) {
          captionGesture = 2;
          forwardCaptionTouch(e, true, false);
        } else {
          captionGesture = -1;
          forwardCaptionTouch(e, false, false);
        }
      }
      if (captionGesture == 1)
        showHud(e.getRawX() > captionOriginX ? "Previous subtitle cue" : "Next subtitle cue");
      else if (captionGesture == 2) {
        if (captionUsesPadding) {
          subtitlePadding = clampedSubtitlePadding(clampedSubtitlePadding(captionStartPadding)
              - Math.round(dy / subtitlePaddingPixelsPerDp()));
        } else {
          subtitlePosition = Math.max(0, Math.min(100, subtitlePositionPercent(captionStartPosition)
              + Math.round(dy * 100 / Math.max(1, root.getHeight()))));
        }
        applySubtitleGeometry();
        if (!captionUsesPadding) applySubtitleScaling();
      }
    } else if (action == MotionEvent.ACTION_POINTER_UP) {
      if (captionGesture == -1)
        forwardCaptionTouch(e, false, false);
    } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
      if (captionGesture == -1 || captionGesture == 0) {
        forwardCaptionTouch(e, false, false);
      } else if (action == MotionEvent.ACTION_UP) {
        if (captionGesture == 1 && Math.abs(e.getRawX() - captionOriginX)
            >= .2362206f * getResources().getDisplayMetrics().densityDpi)
          seekSubtitleCue(e.getRawX() > captionOriginX ? -1 : 1);
        else if (captionGesture == 2) {
          if (captionUsesPadding)
            store.preferences().edit().putInt("subtitle_bottom_padding", subtitlePadding).apply();
          else
            store.preferences().edit().putInt("subtitle_position", subtitlePosition).apply();
        } else if (captionGesture == 3) {
          if (captionAlternate)
            store.preferences().edit().putFloat("subtitle_scale", (float) subtitleScale).apply();
          else
            store.preferences().edit().putFloat("subtitle_font_size",
                subtitle.getTextSize() / getResources().getDisplayMetrics().scaledDensity).apply();
        }
      } else {
        subtitlePosition = captionStartPosition;
        subtitlePadding = captionStartPadding;
        applySubtitleGeometry();
        if (captionGesture == 3) {
          subtitleScale = captionStartScale;
          applySubtitleScaling();
          subtitle.setTextSize(captionStartSize);
          applySubtitleFontSize(captionStartSize);
        } else {
          applySubtitleScaling();
        }
      }
      captionGesture = 0;
    }
    return true;
  }
  private void applySubtitleFontSize(float sizeSp) {
    if (engine instanceof MpvEngine && root.getHeight() > 0)
      ((MpvEngine) engine).setSubtitleOption("sub-font-size", Float.toString(
          sizeSp * getResources().getDisplayMetrics().scaledDensity * 720 / root.getHeight()));
  }
  private void seekSubtitleCue(int direction) {
    long position = engine.position();
    boolean next = direction > 0;
    long target = next ? Long.MAX_VALUE : -1;
    List<MediaEngine.Track> choices = subtitleSelection.resolve();
    MpvEngine nativeEngine = choices.size() > 1 && engine instanceof MpvEngine
        ? (MpvEngine) engine : null;
    for (MediaEngine.Track choice : choices) {
      SubtitleRepository.Track document = subtitleDocuments.get(subtitleSelection.key(choice));
      long cue = -1;
      if (document != null && !document.cues.isEmpty())
        cue = SubtitleParser.adjacentCue(document.cues, position,
            state.subtitleSyncMs, state.subtitleSpeed, next);
      else if (nativeEngine != null)
        cue = nativeEngine.adjacentSubtitleCue(choice.id, position, next);
      if (cue >= 0)
        target = next ? Math.min(target, cue) : Math.max(target, cue);
    }
    if (target >= 0 && target != Long.MAX_VALUE) {
      seekPlayback(target);
      showHud(Ui.time(target));
    } else if (engine instanceof MpvEngine && plainSubtitleTracks.isEmpty() && choices.size() == 1)
      ((MpvEngine) engine).seekSubtitleCue(direction);
    else
      showHud("No subtitle cue available in that direction");
  }
  private MenuItem addAction(Menu menu, Map<Integer, String> actions, String label,
      String action, boolean enabled) {
    int id = 100 + actions.size();
    actions.put(id, action);
    return menu.add(Menu.NONE, id, Menu.NONE, label).setEnabled(enabled);
  }
  private void menu(View anchor) {
    if (locked || !playerAvailable() || subtitleSelection == null) return;
    endTemporarySpeed();
    if (!controls) setControlsVisible(true);
    PopupMenu p = new PopupMenu(this, moreButton == null ? anchor : moreButton);
    playerPopup = p;
    Map<Integer, String> actions = new HashMap<>();
    boolean ready = engine.isReady(), audioTrack = false, subtitlesLoaded = false;
    if (ready) for (MediaEngine.Track track : subtitleSelection.tracks()) {
      audioTrack |= "audio".equals(track.type);
      subtitlesLoaded |= "sub".equals(track.type);
    }
    boolean audioReady = ready && audioTrack;
    addAction(p.getMenu(), actions, "Select subtitle", "Subtitle track", subtitlesLoaded);
    Menu playback = p.getMenu().addSubMenu("Play");
    addAction(playback, actions, "Speed", "Speed", ready);
    addAction(playback, actions, "Queue", "Queue", !session.playbackContext.items().isEmpty());
    addAction(playback, actions, "Background play", "Background play", ready);
    addAction(playback, actions, "Repeat", "Repeat", ready);
    addAction(playback, actions, "A–B repeat", "A–B repeat", ready);
    addAction(playback, actions, "Network stream", "Network stream", true);
    Menu display = p.getMenu().addSubMenu("Display");
    Menu picture = display.addSubMenu("Video");
    addAction(picture, actions, "Video track", "Video track", ready);
    addAction(picture, actions, "Zoom", "Zoom", ready);
    addAction(picture, actions, "Aspect ratio", "Aspect ratio", ready);
    if (ready && engine instanceof MpvEngine && !((MpvEngine) engine).chapters().isEmpty())
      addAction(display, actions, "Chapter", "Chapter", true);
    if (engine instanceof MpvEngine && ((MpvEngine) engine).canDeinterlace()) {
      Menu processing = display.addSubMenu("Deinterlace");
      addAction(processing, actions, "yadif", "Yadif", true).setCheckable(true)
          .setChecked((state.videoProcessing & 1) != 0);
      addAction(processing, actions, "w3fdif", "W3fdif", true).setCheckable(true)
          .setChecked((state.videoProcessing & 2) != 0);
    }
    if (!Ui.isTelevision(this))
      addAction(display, actions, "Screen rotation", "Rotation", true);
    addAction(display, actions, "Settings", "Settings", true);
    Menu audioMenu = p.getMenu().addSubMenu("Audio");
    addAction(audioMenu, actions, "Mute", "Mute", audioReady).setCheckable(true)
        .setChecked(store.preferences().getBoolean("player_mute", false));
    addAction(audioMenu, actions, "Volume boost (200%)", "Volume boost", audioReady).setCheckable(true)
        .setChecked(store.preferences().getBoolean("volume_boost", false));
    addAction(audioMenu, actions, "Night mode (dialogue boost)", "Night mode", audioReady && engine instanceof MpvEngine)
        .setCheckable(true).setChecked(session != null && session.audioEffects.nightMode);
    addAction(audioMenu, actions, "Equalizer", "Equalizer", audioReady && engine instanceof MpvEngine);
    addAction(audioMenu, actions, "Open", "External audio", ready && engine instanceof MpvEngine);
    addAction(audioMenu, actions, "Audio track", "Audio track", audioReady);
    addAction(audioMenu, actions, "Stereo mode", "Stereo mode", audioReady && engine instanceof MpvEngine
        && ((MpvEngine) engine).audioChannelCount() >= 2);
    addAction(audioMenu, actions, "Synchronization", "Audio sync", audioReady);
    Menu captions = p.getMenu().addSubMenu("Subtitle");
    addAction(captions, actions, "Open", "Open subtitle", ready);
    addAction(captions, actions, "Online search", "Online subtitles", true);
    addAction(captions, actions, "Synchronization", "Subtitle sync", subtitlesLoaded);
    addAction(captions, actions, "Sync to heard line", "Sync to heard line", subtitlesLoaded);
    addAction(captions, actions, "Auto-sync to track", "Auto-sync to track", subtitlesLoaded);
    addAction(captions, actions, "Speed", "Subtitle speed", subtitlesLoaded);
    addAction(captions, actions, "Cues", "Subtitle cues", subtitlesLoaded);
    addAction(captions, actions, "Panel", "Subtitle panel", true);
    addAction(captions, actions, "Settings", "Subtitle settings", true);
    Menu tools = p.getMenu().addSubMenu("Tools");
    if (!Ui.isTelevision(this)) {
      addAction(tools, actions, "Lock", "Lock", true);
      addAction(tools, actions, "Lock mode", "Lock mode", true);
    }
    addAction(tools, actions, "Screenshot", "Screenshot", ready);
    addAction(tools, actions, "Sleep timer", "Sleep timer", ready);
    if (networkSource && engine instanceof MpvEngine)
      addAction(tools, actions, "Stream buffer", "Stream buffer", ready);
    addAction(tools, actions, "Picture in picture", "Picture in picture", Build.VERSION.SDK_INT >= 26);
    addAction(tools, actions, "Properties", "Properties", ready);
    addAction(tools, actions, "Settings", "Settings", true);
    Menu help = p.getMenu().addSubMenu("Help");
    addAction(help, actions, "Controls", "Controls help", true);
    addAction(help, actions, "About", "About", true);
    p.setOnMenuItemClickListener(item -> {
      String action = actions.get(item.getItemId());
      if (action == null) return false;
      action(action);
      return true;
    });
    p.setOnDismissListener(ignored -> {
      if (playerPopup == p) playerPopup = null;
      popupOpen = false;
      controlAutoHide.interaction(android.os.SystemClock.uptimeMillis(), controlHideDelay());
    });
    popupOpen = true;
    p.show();
  }
  private void action(String value) {
    switch (value) {
      case "Subtitle panel": subtitleMenu(); break;
      case "Online subtitles": onlineSubtitles(); break;
      case "Subtitle settings":
        openSettings("Subtitles");
        break;
      case "Network stream":
        Ui.input(this, "Network stream", store.preferences().getString("last_url", ""),
            android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI, input -> {
              String address = input.trim();
              if (address.isEmpty()) { Ui.message(this, "Enter a URL"); return; }
              if (!address.contains("://")) address = "http://" + address;
              Uri destination = Uri.parse(address);
              if(!store.rememberUrl(address)){Ui.message(this,"Unable to save this location; finish folder recovery if pending");return;}
              if (session != null) session.save();
              PlaybackSession.stop();
              session = null;
              engine = null;
              relaunchSelf(new Intent(this, PlayerActivity.class).setAction(Intent.ACTION_VIEW)
                  .setData(destination).putExtra("title", address));
            });
        break;
      case "Controls help":
        new AlertDialog.Builder(this).setTitle("Playback controls")
            .setMessage("Tap video to show or hide controls. Double tap to play or pause. "
                + "Swipe horizontally to seek; swipe the left or right side for brightness or volume. "
                + "Hold video for temporary speed. Swipe or pinch captions to adjust subtitles. "
                + "Use Back to unlock the screen.")
            .setPositiveButton("OK", null).show();
        break;
      case "About": {
        String appVersion = "1.0.4";
        try {
          android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
          if (pi != null && pi.versionName != null && !pi.versionName.isEmpty()) appVersion = pi.versionName;
        } catch (Exception ignored) { }
        new AlertDialog.Builder(this).setTitle("mpvTV " + appVersion)
            .setMessage("Copyright (C) 2026 kvelzer and contributors.\n\n"
                + "Unofficial Android & Android TV video player powered by libmpv.\n"
                + "Licensed under GNU GPL-3.0-or-later; you may redistribute and/or modify it under those terms. "
                + "This program comes with ABSOLUTELY NO WARRANTY.")
            .setNeutralButton("Open source licenses",
                (d, w) -> startActivity(new Intent(this, LicenseActivity.class)))
            .setPositiveButton("OK", null).show();
        break;
      }
      case "Speed":
        speedDialog();
        break;
      case "Audio track":
        tracks("audio");
        break;
      case "Video track":
        tracks("video");
        break;
      case "Yadif":
        selectDeinterlacer(1);
        break;
      case "W3fdif":
        selectDeinterlacer(2);
        break;
      case "Chapter":
        chapters();
        break;
      case "Subtitle track":
        tracks("sub");
        break;
      case "Subtitle cues":
        subtitleCues();
        break;
      case "Open subtitle":
        openSubtitleBrowser();
        break;
      case "Subtitle sync":
        offsetDialog(true);
        break;
      case "Sync to heard line":
        syncToHeardLine();
        break;
      case "Auto-sync to track":
        autoSyncToTrack();
        break;
      case "Audio sync":
        offsetDialog(false);
        break;
      case "Subtitle speed":
        subtitleSpeedDialog();
        break;
      case "Zoom":
        new AlertDialog.Builder(this)
            .setTitle("Zoom")
            .setItems(new String[] {"Fit to screen", "Stretch", "Crop", "100%"},
                (d, w) -> {
                  state.zoomMode = w;
                  zoom = 1;
                  panX = panY = 0;
                  state.panX = state.panY = 0;
                  state.zoomWidth = 1000;
                  transform();
                  if (session != null) session.notifySettingsChanged();
                })
            .show();
        break;
      case "Aspect ratio":
        new AlertDialog.Builder(this)
            .setTitle("Aspect ratio")
            .setItems(new String[] {"Default", "16:9", "4:3", "1:1", "21:9"},
                (d, w) -> {
                  float[][] r = {{0, 0}, {16, 9}, {4, 3}, {1, 1}, {21, 9}};
                  state.aspectH = r[w][0];
                  state.aspectV = r[w][1];
                  panX = panY = 0;
                  state.panX = state.panY = 0;
                  transform();
                  if (session != null) session.notifySettingsChanged();
                })
            .show();
        break;
      case "Rotation":
        rotate();
        break;
      case "Repeat":
        new AlertDialog.Builder(this)
            .setTitle("Repeat")
            .setItems(new String[] {"Off", "One", "All", "Shuffle"},
                (d, w) -> {
                  store.preferences()
                      .edit()
                      .putString("repeat", new String[] {"none", "one", "all", "shuffle"}[w])
                      .apply();
                  if (session != null) session.notifyPlaybackTransition();
                })
            .show();
        break;
      case "A–B repeat":
        if (state.repeatA < 0) {
          state.repeatA = engine.position();
          showHud("A: " + Ui.time(state.repeatA));
          if (session != null) session.notifySettingsChanged();
        } else if (state.repeatB < 0) {
          long candidateB = engine.position();
          if (candidateB <= state.repeatA) {
            showHud("B must be after A (" + Ui.time(state.repeatA) + ")");
          } else {
            state.repeatB = candidateB;
            showHud("B: " + Ui.time(state.repeatB));
            if (session != null) session.notifySettingsChanged();
          }
        } else {
          state.repeatA = -1;
          state.repeatB = -1;
          showHud("A–B repeat off");
          if (session != null) session.notifySettingsChanged();
        }
        break;
      case "Sleep timer":
        Ui.input(
            this, "Stop after minutes", "30", android.text.InputType.TYPE_CLASS_NUMBER, input -> {
              try {
                int minutes = Integer.parseInt(input);
                if (minutes < 0 || minutes > 1440)
                  throw new NumberFormatException();
                session.setSleepTimer(minutes);
                showHud(minutes == 0 ? "Sleep timer off" : "Sleep timer: " + minutes + " minutes");
              } catch (Exception ex) {
                Ui.message(this, "Enter 0 to 1440 minutes (0 turns the timer off)");
              }
            });
        break;
      case "Equalizer":
        equalizer();
        break;
      case "Stereo mode":
        stereo();
        break;
      case "External audio":
        pick(PICK_AUDIO);
        break;
      case "Queue":
        queueDialog();
        break;
      case "Mute": {
        boolean nextMute = !store.preferences().getBoolean("player_mute", false);
        store.preferences().edit().putBoolean("player_mute", nextMute).apply();
        engine.setVolume(nextMute ? 0 : softwareVolumeBoost);
        showHud(nextMute ? "Muted" : "Unmuted");
        break;
      }
      case "Volume boost": {
        boolean nextBoost = !store.preferences().getBoolean("volume_boost", false);
        store.preferences().edit().putBoolean("volume_boost", nextBoost).apply();
        if (!nextBoost) {
          softwareVolumeBoost = 1.0;
          if (!store.preferences().getBoolean("player_mute", false)) engine.setVolume(1.0);
        }
        showHud(nextBoost ? "Volume boost 200% on" : "Volume boost off");
        break;
      }
      case "Night mode": {
        if (session == null || !(engine instanceof MpvEngine)) break;
        AudioEffects.State nextFx = session.audioEffects.copy();
        nextFx.nightMode = !nextFx.nightMode;
        if (session.updateAudioEffects(nextFx))
          showHud(nextFx.nightMode ? "Night mode on" : "Night mode off");
        else
          Ui.message(this, "Night mode could not be applied");
        break;
      }
      case "Lock":
        enterLockMode();
        break;
      case "Lock mode":
        Ui.showListDialog(new AlertDialog.Builder(this)
            .setTitle("Lock mode")
            .setSingleChoiceItems(new String[] {"Lock", "Touch lock", "Touch lock + visual effects"},
                Math.max(0, Math.min(2, lockMode)),
                (d, w) -> {
                  lockMode = w;
                  store.preferences().edit().putInt("lock_mode", w).apply();
                  d.dismiss();
                  showHud("Lock mode: " + new String[] {"Lock", "Touch lock", "Touch lock + effects"}[w]);
                })
            .setNegativeButton("Cancel", null));
        break;
      case "Stream buffer":
        streamBufferDialog();
        break;
      case "Screenshot":
        captureScreenshot();
        break;
      case "Background play":
        backgrounding = true;
        if (engine instanceof MpvEngine) {
      try { ((MpvEngine) engine).setSubtitleOverlaySurface(null); } catch (Exception ignored) {}
    }
    if (session != null) session.setActivityAttached(false);
        engine.setSurface(null);
        finish();
        break;
      case "Picture in picture":
        pip();
        break;
      case "Settings":
        openSettings(null);
        break;
      case "Properties":
        showPropertiesDialog();
        break;
    }
  }
  private void subtitleMenu() {
    List<String> options = new ArrayList<>(Arrays.asList("Track", "Open", "Synchronization",
        "Sync to heard line", "Auto-sync to track", "Speed",
        "Text size", "Position", "Online search", state.subtitlesVisible ? "Hide" : "Show"));
    if (composingSubtitles) options.add("Bottom padding");
    new AlertDialog.Builder(this)
        .setTitle("Subtitles")
        .setItems(options.toArray(new String[0]),
            (d, w) -> {
              switch (w) {
                case 0:
                  tracks("sub");
                  break;
                case 1:
                  openSubtitleBrowser();
                  break;
                case 2:
                  offsetDialog(true);
                  break;
                case 3:
                  syncToHeardLine();
                  break;
                case 4:
                  autoSyncToTrack();
                  break;
                case 5:
                  subtitleSpeedDialog();
                  break;
                case 6:
                  Ui.input(this, "Subtitle text size",
                      Float.toString(SubtitleAppearance.textSizeSp(this, store.preferences())),
                      android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL, v -> {
                    try {
                      float size = Float.parseFloat(v);
                      if (Float.isNaN(size) || Float.isInfinite(size) || size < 16 || size > 60)
                        throw new IllegalArgumentException();
                      store.preferences().edit().putFloat("subtitle_font_size", size).apply();
                      applySubtitlePlacement();
                    } catch (Exception ex) {
                      Ui.message(this, "Enter a text size");
                    }
                  });
                  break;
                case 7:
                  Ui.input(this, "Subtitle position (%)", Integer.toString(subtitlePositionPercent(subtitlePosition)), 2, v -> {
                    try {
                      subtitlePosition = Math.max(0, Math.min(100, Integer.parseInt(v)));
                      SharedPreferences.Editor edit = store.preferences().edit().putInt("subtitle_position", subtitlePosition);
                      if (composingSubtitles) {
                        subtitlePadding = null;
                        edit.remove("subtitle_bottom_padding");
                      }
                      edit.apply();
                      applySubtitlePlacement();
                    } catch (Exception ex) {
                      Ui.message(this, "Enter a position");
                    }
                  });
                  break;
                case 8:
                  onlineSubtitles();
                  break;
                case 9:
                  state.subtitlesVisible = !state.subtitlesVisible;
                  applySubtitleSelection();
                  session.save();
                  break;
                case 10:
                  Ui.input(this, "Subtitle bottom padding (dp)",
                      Integer.toString(clampedSubtitlePadding(subtitlePadding)), 2, v -> {
                        try {
                          subtitlePadding = clampedSubtitlePadding(Integer.parseInt(v));
                          store.preferences().edit().putInt("subtitle_bottom_padding", subtitlePadding).apply();
                          applySubtitleGeometry();
                        } catch (NumberFormatException ex) {
                          Ui.message(this, "Enter a bottom padding");
                        }
                      });
                  break;
              }
            })
        .show();
  }
  private String decoderDisplayLabel() {
    if (!"Auto".equals(decoder) || engine == null || !engine.isReady())
      return decoder;
    String active = engine instanceof MpvEngine ? ((MpvEngine) engine).activeDecoderMode() : "HW";
    return active == null ? decoder : "Auto (" + active + ")";
  }
  private void updateDecoderButton() {
    if (decoderButton == null) return;
    String label = decoderDisplayLabel();
    if (label.equals(lastDecoderLabel)) return;
    lastDecoderLabel = label;
    decoderButton.setText(label);
    decoderButton.setContentDescription("Decoder " + label);
  }
  private void updateSpeedButton() {
    if (speedButton == null) return;
    int percentage = (int) Math.round(state.playbackSpeed * 100);
    speedButton.setText(percentage + "%");
    speedButton.setContentDescription("Playback speed, " + percentage + "%");
  }
  private void updateSpeedSeekBar(SeekBar bar) {
    int percentage = (int) Math.round(state.playbackSpeed * 100);
    bar.setContentDescription("Playback speed, " + percentage + "%");
    if (Build.VERSION.SDK_INT >= 30) Api30.setStateDescription(bar, percentage + "%");
  }
  private void updateVolumeButton() {
    updateVolumeButton(true);
  }
  private void updateVolumeButton(boolean force) {
    if (volumeButton == null || audio == null) return;
    long now = android.os.SystemClock.uptimeMillis();
    if (!force && lastVolumeQueryMs > 0L && (now - lastVolumeQueryMs) < 1000L) return;
    lastVolumeQueryMs = now;
    if (force || cachedMaxStreamVolume <= 0) {
      cachedMaxStreamVolume = Math.max(1, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
    }
    int cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
    int max = cachedMaxStreamVolume;
    boolean muted = cur <= 0;
    volumeButton.setKind(muted ? "VolumeMute" : "Volume");
    int pct = muted ? 0 : (cur >= max && softwareVolumeBoost > 1.01
        ? (int) Math.round(softwareVolumeBoost * 100)
        : (int) Math.round(cur * 100.0 / max));
    String desc = "Volume, " + (muted ? "Muted" : pct + "%");
    if (!desc.equals(lastVolumeContentDesc)) {
      lastVolumeContentDesc = desc;
      volumeButton.setContentDescription(desc);
    }
  }
  private void volumeDialog() {
    if (audio == null) return;
    final int maxSys = Math.max(1, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
    final boolean boostAllowed = store != null && store.preferences().getBoolean("volume_boost", false);
    final int maxBar = boostAllowed ? maxSys + 10 : maxSys;
    int curSys = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
    int initialProgress = (boostAllowed && curSys >= maxSys && softwareVolumeBoost > 1.01)
        ? Math.min(maxBar, maxSys + (int) Math.round((softwareVolumeBoost - 1.0) * 10.0))
        : Math.max(0, Math.min(maxSys, curSys));
    LinearLayout content = new LinearLayout(this);
    content.setOrientation(LinearLayout.VERTICAL);
    content.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 12));
    TextView value = Ui.text(this, "", 20, Ui.dialogTextColor(this));
    value.setGravity(Gravity.CENTER);
    content.addView(value);
    SeekBar bar = new SeekBar(this);
    bar.setMax(maxBar);
    bar.setKeyProgressIncrement(1);
    bar.setProgress(initialProgress);
    content.addView(bar);
    Runnable renderLabel = () -> {
      int p = bar.getProgress();
      String text;
      if (p <= 0) {
        text = "Muted (0%)";
      } else if (p <= maxSys) {
        text = Math.round(p * 100.0 / maxSys) + "%";
      } else {
        text = (100 + (p - maxSys) * 10) + "% (Boost)";
      }
      value.setText(text);
      bar.setContentDescription("Volume, " + text);
      if (Build.VERSION.SDK_INT >= 30) Api30.setStateDescription(bar, text);
    };
    renderLabel.run();
    final int[] lastNonZero = {initialProgress > 0 ? initialProgress : Math.max(1, maxSys / 2)};
    bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      public void onProgressChanged(SeekBar s, int p, boolean user) {
        if (!user) return;
        systemVolumeUntil = android.os.SystemClock.uptimeMillis() + 3750;
        if (p > 0) lastNonZero[0] = p;
        if (p <= maxSys) {
          audio.setStreamVolume(AudioManager.STREAM_MUSIC, p, 0);
          if (softwareVolumeBoost > 1.0) {
            softwareVolumeBoost = 1.0;
            if (engine != null) engine.setVolume(1.0);
          }
        } else {
          audio.setStreamVolume(AudioManager.STREAM_MUSIC, maxSys, 0);
          softwareVolumeBoost = Math.min(2.0, 1.0 + (p - maxSys) * 0.1);
          if (engine != null) engine.setVolume(softwareVolumeBoost);
        }
        renderLabel.run();
        updateVolumeButton();
      }
      public void onStartTrackingTouch(SeekBar s) {}
      public void onStopTrackingTouch(SeekBar s) {}
    });
    new AlertDialog.Builder(this)
        .setTitle("Volume")
        .setView(content)
        .setPositiveButton("OK", null)
        .setNeutralButton(initialProgress <= 0 ? "Unmute" : "Mute", (d, w) -> {
          int next = bar.getProgress() > 0 ? 0 : lastNonZero[0];
          if (next <= maxSys) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0);
            softwareVolumeBoost = 1.0;
            if (engine != null) engine.setVolume(1.0);
          } else {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, maxSys, 0);
            softwareVolumeBoost = Math.min(2.0, 1.0 + (next - maxSys) * 0.1);
            if (engine != null) engine.setVolume(softwareVolumeBoost);
          }
          updateVolumeButton();
        })
        .show();
  }
  private void speedDialog() {
    LinearLayout content = new LinearLayout(this);
    content.setOrientation(1);
    content.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 12));
    TextView value = Ui.text(this, Math.round(state.playbackSpeed * 100) + "%", 20, Ui.dialogTextColor(this));
    value.setGravity(Gravity.CENTER);
    content.addView(value);
    SeekBar bar = new SeekBar(this);
    bar.setMax(75);
    bar.setKeyProgressIncrement(1);
    bar.setProgress((int) Math.round((state.playbackSpeed - .25) / .05));
    updateSpeedSeekBar(bar);
    content.addView(bar);
    bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      public void onProgressChanged(SeekBar s, int p, boolean user) {
        if (user) {
          state.playbackSpeed = Math.round((.25 + p * .05) * 100) / 100.0;
          engine.setSpeed(state.playbackSpeed);
          String label = Math.round(state.playbackSpeed * 100) + "%";
          value.setText(label);
          updateSpeedButton();
          updateSpeedSeekBar(s);
          if (Math.abs(state.playbackSpeed - 1.0) > 0.01) resetDisplayFrameRate(activeSurface());
          else applyDisplayFrameRate();
          if (session != null) session.notifySettingsChanged();
        }
      }
      public void onStartTrackingTouch(SeekBar s) {}
      public void onStopTrackingTouch(SeekBar s) {
        if (session != null) session.notifySettingsChanged();
      }
    });
    new AlertDialog.Builder(this)
        .setTitle("Playback speed")
        .setView(content)
        .setPositiveButton("OK", null)
        .setNeutralButton("Reset",
            (d, w) -> {
              state.playbackSpeed = 1;
              engine.setSpeed(1);
              value.setText("100%");
              bar.setProgress(15);
              updateSpeedButton();
              updateSpeedSeekBar(bar);
              applyDisplayFrameRate();
              if (session != null) session.notifySettingsChanged();
            })
        .show();
  }
  private void offsetDialog(boolean sub) {
    LinearLayout row = new LinearLayout(this);
    row.setGravity(Gravity.CENTER);
    row.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
    TextView value = Ui.text(this, "", 18, Ui.dialogTextColor(this));
    Button minus = new Button(this), plus = new Button(this);
    minus.setText("−");
    plus.setText("+");
    Runnable render =
        () -> value.setText((sub ? state.subtitleSyncMs : state.audioOffsetMs) + " ms");
    render.run();
    bindTimingStep(minus, sub, () -> {
      if (sub)
        state.subtitleSyncMs -= 100;
      else
        state.audioOffsetMs -= 100;
      applyOffsets();
      render.run();
    });
    bindTimingStep(plus, sub, () -> {
      if (sub)
        state.subtitleSyncMs += 100;
      else
        state.audioOffsetMs += 100;
      applyOffsets();
      render.run();
    });
    row.addView(minus);
    row.addView(value);
    row.addView(plus);
    View dialogView = row;
    Button heardBtn = null, autoBtn = null;
    if (sub) {
      LinearLayout container = new LinearLayout(this);
      container.setOrientation(LinearLayout.VERTICAL);
      container.addView(row);
      LinearLayout tools = new LinearLayout(this);
      boolean narrow = getResources().getConfiguration().screenWidthDp < 420;
      tools.setOrientation(narrow ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
      tools.setGravity(Gravity.CENTER);
      tools.setPadding(Ui.dp(this, 12), Ui.dp(this, 4), Ui.dp(this, 12), Ui.dp(this, 8));
      heardBtn = new Button(this);
      heardBtn.setText("Sync to heard line");
      autoBtn = new Button(this);
      autoBtn.setText("Auto-sync to track");
      tools.addView(heardBtn);
      tools.addView(autoBtn);
      container.addView(tools);
      dialogView = container;
    }
    AlertDialog.Builder builder = new AlertDialog.Builder(this)
        .setTitle(sub ? "Subtitle synchronization" : "Audio synchronization")
        .setView(dialogView)
        .setPositiveButton("OK", null)
        .setNeutralButton("Reset",
            (d, w) -> {
              if (sub)
                state.subtitleSyncMs = 0;
              else
                state.audioOffsetMs = 0;
              applyOffsets();
            });
    if (sub)
      builder.setNegativeButton("Enter offset", (d, w) -> subtitleOffsetEntry());
    AlertDialog dialog = builder.create();
    if (heardBtn != null) {
      heardBtn.setOnClickListener(v -> {
        dialog.dismiss();
        syncToHeardLine();
      });
    }
    if (autoBtn != null) {
      autoBtn.setOnClickListener(v -> {
        dialog.dismiss();
        autoSyncToTrack();
      });
    }
    dialog.show();
  }
  private void subtitleOffsetEntry() {
    String seconds = BigDecimal.valueOf(state.subtitleSyncMs, 3).stripTrailingZeros().toPlainString();
    Ui.input(this, "Subtitle offset (seconds)", seconds,
        android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            | android.text.InputType.TYPE_NUMBER_FLAG_SIGNED,
        value -> {
          try {
            state.subtitleSyncMs = new BigDecimal(value).movePointRight(3)
                .add(BigDecimal.valueOf(0.5)).setScale(0, RoundingMode.FLOOR).longValueExact();
            applyOffsets();
          } catch (NumberFormatException | ArithmeticException ex) {
            Ui.message(this, "Enter an offset in seconds");
          }
        });
  }
  private static void bindTimingStep(Button button, boolean repeatable, Runnable step) {
    button.setOnClickListener(view -> step.run());
    if (!repeatable)
      return;
    Runnable repeat = new Runnable() {
      @Override
      public void run() {
        if (!button.isPressed() || !button.isAttachedToWindow() || !button.hasWindowFocus())
          return;
        step.run();
        button.postDelayed(this, 20);
      }
    };
    button.setOnLongClickListener(view -> {
      if (!view.isPressed())
        return false;
      repeat.run();
      return true;
    });
    button.setOnTouchListener((view, event) -> {
      int action = event.getActionMasked();
      if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)
        button.removeCallbacks(repeat);
      return false;
    });
  }
  private void applyOffsets() {
    engine.setAudioDelay(state.audioOffsetMs / 1000.0);
    engine.setSubtitleDelay(state.subtitleSyncMs / 1000.0);
    if (composingSubtitles) updateSubtitles(engine.position());
    if (session != null) session.notifySettingsChanged();
  }
  private void subtitleSpeedDialog() {
    double pct = state.subtitleSpeed * 100.0;
    String fmt = Math.abs(pct - Math.round(pct * 10.0) / 10.0) > 0.005 ? "%.2f" : "%.1f";
    EditText field = Ui.inputField(this,
        String.format(Locale.US, fmt, pct),
        android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
    LinearLayout row = new LinearLayout(this);
    row.setGravity(Gravity.CENTER_VERTICAL);
    int padding = Ui.dp(this, 20);
    row.setPadding(padding, 0, padding, 0);
    Button minus = new Button(this), plus = new Button(this);
    minus.setText("−");
    minus.setContentDescription("Decrease subtitle speed");
    plus.setText("+");
    plus.setContentDescription("Increase subtitle speed");
    bindTimingStep(minus, true, () -> stepSubtitleSpeed(field, -.001));
    bindTimingStep(plus, true, () -> stepSubtitleSpeed(field, .001));
    row.addView(minus);
    row.addView(field, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
    row.addView(plus);
    new AlertDialog.Builder(this)
        .setTitle("Subtitle speed (%)")
        .setView(row)
        .setPositiveButton("OK", (dialog, which) -> {
          try {
            applySubtitleSpeed(readSubtitleSpeed(field));
          } catch (IllegalArgumentException ex) {
            Ui.message(this, "Enter a percentage");
          }
        })
        .setNeutralButton("FPS presets", (dialog, which) -> subtitleSpeedPresetsDialog())
        .setNegativeButton("Cancel", null)
        .show();
  }
  private void subtitleSpeedPresetsDialog() {
    SubtitleAutoSync.SpeedPreset[] presets = SubtitleAutoSync.SPEED_PRESETS;
    String[] labels = new String[presets.length];
    int checked = -1;
    for (int i = 0; i < presets.length; i++) {
      labels[i] = presets[i].label;
      if (Math.abs(state.subtitleSpeed - presets[i].speed) < 0.0005) checked = i;
    }
    Ui.showListDialog(new AlertDialog.Builder(this)
        .setTitle("FPS drift presets")
        .setSingleChoiceItems(labels, checked, (d, which) -> {
          SubtitleAutoSync.SpeedPreset preset = presets[which];
          applySubtitleSpeed(preset.speed);
          if (session != null) session.save();
          d.dismiss();
          showHud("Subtitle speed: " + preset.label);
        })
        .setNegativeButton("Cancel", null));
  }
  private List<SubtitleRepository.Track> activeTextCueTracks() {
    List<SubtitleRepository.Track> result = new ArrayList<>();
    if (subtitleSelection != null) {
      for (MediaEngine.Track choice : subtitleSelection.resolve()) {
        SubtitleRepository.Track doc = subtitleDocuments.get(subtitleSelection.key(choice));
        if (doc != null && doc.cues != null && !doc.cues.isEmpty() && !result.contains(doc))
          result.add(doc);
      }
    }
    if (!result.isEmpty()) return result;
    for (SubtitleRepository.Track doc : cueTracks) {
      if (doc != null && doc.cues != null && !doc.cues.isEmpty() && !result.contains(doc))
        result.add(doc);
    }
    return result;
  }
  private static String formatSyncOffset(long offsetMs) {
    return String.format(Locale.US, "%+.2f s", offsetMs / 1000.0);
  }
  private void syncToHeardLine() {
    if (!playerAvailable() || engine == null || !engine.isReady()) return;
    final long heardAtMs = Math.max(0L, session.position());
    List<SubtitleRepository.Track> candidates = activeTextCueTracks();
    if (candidates.isEmpty()) {
      Ui.message(this, "Load a text subtitle (.srt/.vtt) to sync to a heard line");
      return;
    }
    if (candidates.size() == 1) {
      showSyncToHeardCuePicker(candidates.get(0), heardAtMs);
      return;
    }
    String[] names = new String[candidates.size()];
    for (int i = 0; i < candidates.size(); i++) names[i] = candidates.get(i).name;
    Ui.showListDialog(new AlertDialog.Builder(this)
        .setTitle("Choose subtitle track to sync")
        .setItems(names, (d, which) -> showSyncToHeardCuePicker(candidates.get(which), heardAtMs))
        .setNegativeButton("Cancel", null));
  }
  private void showSyncToHeardCuePicker(SubtitleRepository.Track track, long heardAtMs) {
    List<SubtitleCue> cues = track.cues;
    if (cues == null || cues.isEmpty()) {
      Ui.message(this, "Subtitle track has no readable cues");
      return;
    }
    long approxSubMs = SubtitleParser.subtitleTime(heardAtMs, state.subtitleSyncMs, state.subtitleSpeed);
    int nearestIdx = 0;
    long nearestDist = Long.MAX_VALUE;
    for (int i = 0; i < cues.size(); i++) {
      long dist = Math.abs(cues.get(i).startMs - approxSubMs);
      if (dist < nearestDist) {
        nearestDist = dist;
        nearestIdx = i;
      }
    }
    ArrayAdapter<SubtitleCue> adapter = new ArrayAdapter<SubtitleCue>(
        this, android.R.layout.simple_list_item_1, cues) {
      @Override
      public View getView(int position, View old, ViewGroup parent) {
        TextView row = old instanceof TextView
            ? (TextView) old
            : Ui.text(PlayerActivity.this, "", 16, Ui.dialogTextColor(PlayerActivity.this));
        SubtitleCue cue = getItem(position);
        row.setText(Ui.time(cue.startMs) + "  " + Html.fromHtml(cue.text).toString());
        row.setPadding(Ui.dp(PlayerActivity.this, 16), Ui.dp(PlayerActivity.this, 12),
            Ui.dp(PlayerActivity.this, 16), Ui.dp(PlayerActivity.this, 12));
        return row;
      }
    };
    AlertDialog dialog = new AlertDialog.Builder(this)
        .setTitle("Tap line heard at " + Ui.time(heardAtMs))
        .setAdapter(adapter, (d, which) -> {
          if (!playerAvailable()) return;
          SubtitleCue cue = cues.get(which);
          long nextSync = SubtitleAutoSync.offsetForHeardCue(heardAtMs, cue.startMs, state.subtitleSpeed);
          state.subtitleSyncMs = nextSync;
          applyOffsets();
          if (session != null) session.save();
          showHud("Subtitle sync: " + formatSyncOffset(nextSync));
        })
        .setNegativeButton("Cancel", null)
        .create();
    Ui.enableDialogButtonShortcut(dialog);
    dialog.show();
    ListView list = dialog.getListView();
    if (list != null) {
      final int scrollTarget = Math.max(0, nearestIdx - 2);
      list.post(() -> list.setSelection(scrollTarget));
    }
  }
  private void autoSyncToTrack() {
    if (!playerAvailable() || engine == null || !engine.isReady() || subtitleSelection == null) return;
    List<SubtitleRepository.Track> targets = activeTextCueTracks();
    if (targets.isEmpty()) {
      Ui.message(this, "Load a text subtitle (.srt/.vtt) to auto-sync");
      return;
    }
    if (targets.size() == 1) {
      chooseAutoSyncReference(targets.get(0));
      return;
    }
    String[] names = new String[targets.size()];
    for (int i = 0; i < targets.size(); i++) names[i] = targets.get(i).name;
    Ui.showListDialog(new AlertDialog.Builder(this)
        .setTitle("Choose subtitle track to sync")
        .setItems(names, (d, which) -> chooseAutoSyncReference(targets.get(which)))
        .setNegativeButton("Cancel", null));
  }
  private void chooseAutoSyncReference(SubtitleRepository.Track targetTrack) {
    List<MediaEngine.Track> allTracks = subtitleSelection.tracks();
    List<MediaEngine.Track> refs = new ArrayList<>();
    List<String> labels = new ArrayList<>();
    for (MediaEngine.Track t : allTracks) {
      if (!"sub".equals(t.type)) continue;
      String key = subtitleSelection.key(t);
      SubtitleRepository.Track doc = key == null ? null : subtitleDocuments.get(key);
      if (doc == targetTrack) continue;
      boolean hasParsed = doc != null && doc.cues != null && !doc.cues.isEmpty();
      boolean isEmbedded = (doc == null || doc.engineRequired) && engine instanceof MpvEngine && t.id > 0;
      if (!hasParsed && !isEmbedded) continue;
      refs.add(t);
      labels.add(t.name + (t.language == null || t.language.isEmpty() ? "" : " · " + t.language));
    }
    if (refs.isEmpty()) {
      Ui.message(this, "Auto-sync needs another embedded or loaded subtitle track as reference");
      return;
    }
    Ui.showListDialog(new AlertDialog.Builder(this)
        .setTitle("Choose reference subtitle track")
        .setItems(labels.toArray(new String[0]), (d, which) ->
            runAutoSyncAgainstTrack(targetTrack, refs.get(which)))
        .setNegativeButton("Cancel", null));
  }
  private void dismissAutoSyncProgress() {
    if (autoSyncProgressDialog != null) {
      try { autoSyncProgressDialog.dismiss(); } catch (Exception ignored) {}
      autoSyncProgressDialog = null;
    }
  }
  private void cancelAutoSync() {
    if (autoSyncCancellation != null) {
      autoSyncCancellation.cancel();
      autoSyncCancellation = null;
    }
    dismissAutoSyncProgress();
  }
  private void runAutoSyncAgainstTrack(SubtitleRepository.Track targetTrack, MediaEngine.Track refTrack) {
    if (!playerAvailable() || isFinishing() || engine == null || !engine.isReady()) return;
    cancelAutoSync();
    final long[] targetStarts = SubtitleAutoSync.cueStarts(targetTrack.cues);
    String refKey = subtitleSelection == null ? null : subtitleSelection.key(refTrack);
    final SubtitleRepository.Track refDoc = refKey == null ? null : subtitleDocuments.get(refKey);
    final MediaEngine activeEngine = engine;
    final Cancellation token = new Cancellation();
    autoSyncCancellation = token;
    final AlertDialog progress = new AlertDialog.Builder(this)
        .setTitle("Auto-sync")
        .setMessage("Analyzing subtitle timing…")
        .setNegativeButton("Cancel", (d, w) -> token.cancel())
        .setOnCancelListener(d -> token.cancel())
        .create();
    autoSyncProgressDialog = progress;
    progress.show();
    workers.execute(() -> {
      long[] refStarts = null;
      boolean usedEngine = false;
      try {
        if (refDoc != null && refDoc.cues != null && !refDoc.cues.isEmpty()) {
          refStarts = SubtitleAutoSync.cueStarts(refDoc.cues);
        } else if (activeEngine instanceof MpvEngine && activeEngine.isReady()) {
          usedEngine = true;
          refStarts = ((MpvEngine) activeEngine).collectSubtitleCueStarts(
              refTrack.id, 0L, Long.MAX_VALUE, 500, token);
        }
      } catch (Exception ignored) {
        refStarts = null;
      }
      final SubtitleAutoSync.Alignment alignment =
          (token.isCancelled() || refStarts == null || refStarts.length < 3)
              ? null
              : SubtitleAutoSync.align(targetStarts, refStarts, token);
      final int sampledRefCount = refStarts == null ? 0 : refStarts.length;
      final boolean restoreSelection = usedEngine;
      runOnUiThread(() -> {
        if (autoSyncProgressDialog == progress) autoSyncProgressDialog = null;
        try { progress.dismiss(); } catch (Exception ignored) {}
        if (autoSyncCancellation == token) autoSyncCancellation = null;
        if (destroyed || isFinishing() || !playerAvailable()) return;
        if (restoreSelection) applySubtitleSelection();
        if (token.isCancelled()) return;
        if (alignment == null) {
          String detail = sampledRefCount < 3
              ? "Reference track has too few cached cues yet (" + sampledRefCount
                  + "). Try playing a bit further or use Sync to heard line."
              : "Could not find a reliable unambiguous alignment. Try Sync to heard line instead.";
          Ui.message(this, detail);
          return;
        }
        int pct = (int) Math.round(alignment.confidence * 100.0);
        boolean multiSelected = subtitleSelection != null && subtitleSelection.resolve().size() > 1;
        String summary = "Matched " + alignment.matchedCues + " / " + alignment.referenceCues
            + " reference cues (" + pct + "%)\n"
            + "Offset: " + formatSyncOffset(alignment.offsetMs) + "\n"
            + "Speed: " + alignment.speedLabel
            + (multiSelected ? "\n\nApplies to active subtitles for this video." : "");
        new AlertDialog.Builder(this)
            .setTitle("Auto-sync result")
            .setMessage(summary)
            .setPositiveButton("Apply", (d, w) -> {
              if (!playerAvailable() || isFinishing()) return;
              state.subtitleSyncMs = alignment.offsetMs;
              applySubtitleSpeed(alignment.speed);
              applyOffsets();
              if (session != null) session.save();
              showHud("Auto-synced (" + formatSyncOffset(alignment.offsetMs) + ")");
            })
            .setNegativeButton("Cancel", null)
            .show();
      });
    });
  }
  private static double readSubtitleSpeed(EditText field) {
    double factor = Double.parseDouble(field.getText().toString().trim()) / 100;
    if (Double.isNaN(factor) || Double.isInfinite(factor) || factor < 0)
      throw new IllegalArgumentException();
    return factor;
  }
  private void stepSubtitleSpeed(EditText field, double amount) {
    double speed = state.subtitleSpeed;
    try {
      speed = readSubtitleSpeed(field);
    } catch (IllegalArgumentException ignored) {
      // A step still works when the input is empty or midway through an edit.
    }
    applySubtitleSpeed(speed + amount);
    field.setText(String.format(Locale.US, "%.1f", state.subtitleSpeed * 100));
  }
  private void applySubtitleSpeed(double factor) {
    state.subtitleSpeed = Math.max(.001, factor);
    engine.setSubtitleSpeed(state.subtitleSpeed);
    if (composingSubtitles)
      updateSubtitles(engine.position());
    if (session != null) session.notifySettingsChanged();
  }
  private void selectDeinterlacer(int choice) {
    if (!(engine instanceof MpvEngine) || !((MpvEngine) engine).canDeinterlace()) return;
    int next = io.github.kvelzer.mpvtv.core.VideoProcessing.toggle(state.videoProcessing, choice);
    if (((MpvEngine) engine).setVideoProcessing(next)) {
      state.videoProcessing = next;
      session.saveAsync();
    } else Ui.message(this, "Deinterlacing could not be applied");
  }
  private void chapters() {
    if (!(engine instanceof MpvEngine) || !engine.isReady()) return;
    List<MpvEngine.Chapter> choices = ((MpvEngine) engine).chapters();
    if (choices.isEmpty()) return;
    displayedChapters = choices;
    String[] labels = new String[choices.size()];
    for (int i = 0; i < choices.size(); i++) {
      MpvEngine.Chapter chapter = choices.get(i);
      labels[i] = chapter.title + " · " + android.text.format.DateUtils.formatElapsedTime(chapter.startMs / 1000);
    }
    currentChapter = -1;
    chapterDialog = new AlertDialog.Builder(this).setTitle("Chapter")
        .setSingleChoiceItems(labels, -1, (dialog, index) -> {
          long start = choices.get(index).startMs;
          if (engine.isReady() && start >= 0 && start < engine.duration()) {
            seekPlayback(start); showHud(Ui.time(start));
          }
          dialog.dismiss();
        }).setNegativeButton("Close", null).create();
    chapterDialog.setOnDismissListener(dialog -> {
      chapterDialog = null; displayedChapters = null; currentChapter = -1;
      controlAutoHide.interaction(android.os.SystemClock.uptimeMillis(), controlHideDelay());
    });
    Ui.enableDialogButtonShortcut(chapterDialog);
    chapterDialog.show();
    updateChapterSelection(engine.position());
    if (currentChapter > 0) chapterDialog.getListView().setSelection(currentChapter);
  }
  private void updateChapterSelection(long position) {
    if (chapterDialog == null || displayedChapters == null) return;
    int selected = -1;
    for (int i = 0; i < displayedChapters.size(); i++) {
      MpvEngine.Chapter chapter = displayedChapters.get(i);
      if (position >= chapter.startMs && position < chapter.endMs) { selected = i; break; }
    }
    if (selected != currentChapter) {
      currentChapter = selected;
      ListView list = chapterDialog.getListView();
      list.clearChoices();
      if (selected >= 0) list.setItemChecked(selected, true);
      list.invalidateViews();
    }
  }
  private void tracks(String type) {
    if (!playerAvailable() || ("sub".equals(type) && subtitleSelection == null)) return;
    List<MediaEngine.Track> all =
                                "sub".equals(type) ? subtitleSelection.tracks() : engine.tracks(),
                            chosen = new ArrayList<>();
    List<String> labels = new ArrayList<>();
    // Android MediaPlayer cannot disable an audio/video track by ID.
    final int offset = engine instanceof PlatformEngine ? 0 : 1;
    if (offset > 0) labels.add("None");
    for (MediaEngine.Track t : all)
      if (type.equals(t.type)) {
        chosen.add(t);
        labels.add(t.name + (t.language == null ? "" : " · " + t.language));
      }
    if ("sub".equals(type)) {
      subtitleTracks(chosen);
      return;
    }
    int checked = offset == 0 ? -1 : 0;
    for (int i = 0; i < chosen.size(); i++) {
      if (chosen.get(i).selected) {
        checked = i + offset;
        break;
      }
    }
    AlertDialog picker = new AlertDialog.Builder(this)
        .setTitle("audio".equals(type) ? "Audio track" : "Video track")
        .setSingleChoiceItems(labels.toArray(new String[0]), checked,
            (d, w) -> {
              if (!playerAvailable()) { d.dismiss(); return; }
              int id = w < offset ? -1 : chosen.get(w - offset).id;
              engine.selectTrack(type, id);
              if ("audio".equals(type))
                state.audioTrack = id;
              else {
                state.videoTrack = id;
                updateDecoderButton();
              }
              if (session != null) session.notifySettingsChanged();
              d.dismiss();
            })
        .show();
    if (Ui.isTelevision(this)) {
      // Initial dialog focus can reset the selection to the first row.
      ListView choices = picker.getListView();
      choices.post(() -> choices.setSelection(Math.max(0, choices.getCheckedItemPosition())));
    }
  }
  private void subtitleTracks(List<MediaEngine.Track> tracks) {
    List<String> baseNames = new ArrayList<>(tracks.size());
    List<String> paths = new ArrayList<>(tracks.size());
    boolean[] selected = new boolean[tracks.size()];
    for (int i = 0; i < tracks.size(); i++) {
      MediaEngine.Track track = tracks.get(i);
      baseNames.add(track.name + (track.language == null ? "" : " · " + track.language));
      String key = subtitleSelection.key(track);
      String path = null;
      if (key != null && key.startsWith("external:")) {
        Uri source = Uri.parse(key.substring(9));
        path = "file".equals(source.getScheme()) && source.getPath() != null
            ? source.getPath() : source.toString();
      }
      paths.add(path);
      selected[i] = subtitleSelection.selected(track);
    }
    String[] names = SubtitleLanguage.disambiguateLabels(baseNames, paths).toArray(new String[0]);
    final PlaybackSession openSession = session;
    final MediaEngine openEngine = engine;
    final long openLoadGen = openEngine instanceof MpvEngine ? ((MpvEngine) openEngine).loadGeneration() : -1L;
    AlertDialog.Builder builder = new AlertDialog.Builder(this)
        .setTitle("Subtitle tracks")
        .setNeutralButton("Options", (d, w) -> subtitleMenu())
        .setPositiveButton("Close", null);
    if (tracks.isEmpty()) {
      builder.setMessage("No subtitle tracks available");
    } else {
      builder.setMultiChoiceItems(names, selected, (d, which, checked) -> {
        if (destroyed || reopening || !playerAvailable()
            || session != openSession || engine != openEngine || subtitleSelection == null
            || (openEngine instanceof MpvEngine && ((MpvEngine) openEngine).loadGeneration() != openLoadGen)) {
          return;
        }
        selected[which] = checked;
        List<MediaEngine.Track> liveTracks = subtitleSelection.tracks();
        Set<String> liveKeys = new HashSet<>(liveTracks.size());
        for (MediaEngine.Track lt : liveTracks) {
          String k = subtitleSelection.key(lt);
          if (k != null) liveKeys.add(k);
        }
        List<MediaEngine.Track> choices = new ArrayList<>();
        for (int i = 0; i < tracks.size(); i++) {
          if (selected[i]) {
            MediaEngine.Track candidate = tracks.get(i);
            String k = subtitleSelection.key(candidate);
            if (k != null && liveKeys.contains(k)) choices.add(candidate);
          }
        }
        if (checked && !canRenderSubtitles(choices)) {
          selected[which] = false;
          if (d instanceof AlertDialog) {
            ListView lv = ((AlertDialog) d).getListView();
            if (lv != null) lv.setItemChecked(which, false);
          }
          Ui.message(this,
              "More than two embedded, styled or bitmap tracks require "
                  + "additional renderer support");
          return;
        }
        manualSubtitleSelection = true;
        intentEnabledSubtitles.clear();
        subtitleSelection.choose(choices);
        applySubtitleSelection();
        session.saveAsync();
      });
    }
    AlertDialog dialog = builder.create();
    Ui.enableDialogButtonShortcut(dialog);
    dialog.show();
    if (Ui.isTelevision(this) && !tracks.isEmpty()) {
      int firstSelected = -1;
      for (int i = 0; i < selected.length; i++) {
        if (selected[i]) { firstSelected = i; break; }
      }
      ListView choices = dialog.getListView();
      if (choices != null && firstSelected >= 0) {
        final int targetIndex = firstSelected;
        choices.post(() -> choices.setSelection(targetIndex));
      }
    }
  }
  private void restart(long position) {
    try {
      state.positionMs = position;
      startPositionApplied = false;
      lastCacheSpeedBps = 0L;
      lastCacheBufferedBytes = 0L;
      lastBufferText = "";
      lastPlayButtonPlaying = null;
      if (engine instanceof MpvEngine) ((MpvEngine) engine).setOption("start", "none");
      session.beginLoading();
      networkEnded = false;
      networkPlayback.begin(android.os.SystemClock.elapsedRealtime());
      applied = false;
      reattaching = false;
      lastDecoderLabel = "";
      engine.open(Uri.parse(session.networkRequest.url), session.networkRequest.headers);
      engine.pause();
      explicitPosition = true;
      textTracks.clear();
      plainSubtitleTracks = Collections.emptyList();
      captionPayload = null;
      subtitle.setText("");
      cueTracks.clear();
      subtitleDocuments.clear();
      subtitleSelection.clearTransient();
    } catch (Exception ex) {
      if (networkSource) failNetworkPlayback(ex.getMessage());
      else failLocalPlayback();
    }
  }
  private void flushPendingSeek() {
    handler.removeCallbacks(commitPendingSeek);
    if (!playerAvailable()) return;
    session.commitSeek();
    if (session.takePausedEnd()) completePlaybackEnd();
  }
  private void seekPlayback(long position) {
    handler.removeCallbacks(commitPendingSeek);
    if (!playerAvailable() || !engine.isReady()) return;
    session.cancelSeek();
    long duration=engine.duration();boolean paused=!engine.isPlaying();
    engine.seek(position);
    session.notifyPlaybackTransition();
    wakeTickSoon();
    // A paused terminal seek need not produce a native end-file event.
    if(paused && duration>0 && position>=duration-1)completePlaybackEnd();
  }
  private void completePlaybackEnd() {
    if(session.hasEnded())return;
    if (engine != null && engine.isReady()) {
      long pos = engine.position(), dur = engine.duration();
      if (pos > 0) lastPlaybackPosition = pos;
      if (dur > 0) lastPlaybackDuration = dur;
    }
    if (lastPlaybackDuration > 0 && lastPlaybackPosition <= 0)
      lastPlaybackPosition = lastPlaybackDuration;
    networkEnded=true;long loopA=state.repeatA,loopB=state.repeatB;
    boolean repeatOne="one".equals(store.preferences().getString("repeat","none"));
    boolean continuing = (loopA >= 0 && loopB > loopA) || repeatOne;
    session.completed(continuing);
    if (!continuing && engine instanceof MpvEngine) ((MpvEngine) engine).onPlaybackEnded();
    if(loopA>=0 && loopB>loopA)restart(loopA);
    else if(repeatOne)restart(0);
    else if(!next(1) && !stickyPlayback
        && (getIntent().getBooleanExtra("return_result", false)
            || store.preferences().getBoolean("back_to_list", false))) {
      deliverPlaybackResult("playback_completion");
      stopPlaybackService();
      PlaybackSession.stopAsync();
      if (uri != null && "127.0.0.1".equals(uri.getHost())) SmbStreamProxy.stopIfMatches(uri.toString());
      finish();
    }
  }
  private void deliverPlaybackResult(String endBy) {
    if (!getIntent().getBooleanExtra("return_result", false)) return;
    long pos = (engine != null && engine.isReady() && session != null && !session.hasEnded())
        ? Math.max(0, session.position()) : Math.max(0, lastPlaybackPosition);
    long dur = (engine != null && engine.isReady() && session != null && !session.hasEnded())
        ? Math.max(0, engine.duration()) : Math.max(0, lastPlaybackDuration);
    if ("playback_completion".equals(endBy) && dur > 0 && pos < dur) pos = dur;
    Uri resultUri = uri;
    Intent result = new Intent("io.github.kvelzer.mpvtv.intent.result.VIEW");
    if (resultUri != null && "file".equalsIgnoreCase(resultUri.getScheme()) && Build.VERSION.SDK_INT >= 24) {
      String path = resultUri.getPath();
      if (path != null) {
        try {
          Uri shared = io.github.kvelzer.mpvtv.core.SharedMediaProvider.register(this, new File(path));
          if (shared != null) {
            resultUri = shared;
            result.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
          } else {
            resultUri = null;
          }
        } catch (Exception ignored) {
          resultUri = null;
        }
      } else {
        resultUri = null;
      }
    }
    if (resultUri != null) result.setData(resultUri);
    result.putExtra("end_by", endBy)
        .putExtra("position", (int) Math.min(Integer.MAX_VALUE, pos))
        .putExtra("duration", (int) Math.min(Integer.MAX_VALUE, dur));
    setResult(RESULT_OK, result);
  }
  private void forwardSessionExtras(Intent target) {
    forwardSessionExtras(target, true, true);
  }
  private void forwardSessionExtras(Intent target, boolean forwardResultFlag) {
    forwardSessionExtras(target, forwardResultFlag, true);
  }
  private void forwardSessionExtras(Intent target, boolean forwardResultFlag, boolean sameMedia) {
    if (getIntent().getBooleanExtra("return_result", false)) {
      target.putExtra("return_result", true);
      if (forwardResultFlag) target.addFlags(Intent.FLAG_ACTIVITY_FORWARD_RESULT);
    }
    String[] headers = session == null ? null : session.headersFor(target.getData());
    if (headers != null) target.putExtra("headers", headers);
    if (secureUri) target.putExtra("secure_uri", true);
    if (stickyPlayback) target.putExtra("sticky", true);
    Bundle srcExtras = getIntent().getExtras();
    if (sameMedia && srcExtras != null) {
      if (srcExtras.containsKey("subs")) {
        Object s = srcExtras.get("subs");
        if (s instanceof android.os.Parcelable[]) target.putExtra("subs", (android.os.Parcelable[]) s);
        else if (s instanceof String[]) target.putExtra("subs", (String[]) s);
      }
      if (!manualSubtitleSelection && srcExtras.containsKey("subs.enable")) {
        Object se = srcExtras.get("subs.enable");
        if (se instanceof android.os.Parcelable[]) target.putExtra("subs.enable", (android.os.Parcelable[]) se);
        else if (se instanceof String[]) target.putExtra("subs.enable", (String[]) se);
      }
    }
  }
  private void relaunchSelf(Intent next) {
    if (destroyed) return;
    reopening = true;
    handler.removeCallbacks(beginTemporarySpeed);
    next.putExtra("mpvtv_relaunch", true);
    pendingRelaunchIntent = next;
    handler.removeCallbacks(tick);
    handler.removeCallbacks(commitPendingSeek);
    setIntent(next);
    handler.post(this::recreate);
  }
  private boolean isUnsupportedUhdHwPlus(int width, int height) {
    return !BufferPolicy.is64BitProcess() && Ui.isTelevision(this)
        && (width > 1920 || height > 1080);
  }
  private void reopenWithDecoder(String mode) {
    if (reopening || destroyed) return;
    if ("HW (GPU)".equals(mode) && isUnsupportedUhdHwPlus(knownVideoWidth, knownVideoHeight)) {
      DiagnosticLog.event(this, "Player", "hwplus_uhd_tv_fallback from=" + decoder
          + " dims=" + knownVideoWidth + "x" + knownVideoHeight);
      Ui.message(this, "HW (GPU) is not supported for 4K video on this TV; using HW");
      if ("HW".equals(decoder) || "Auto".equals(decoder)) return;
      mode = "HW";
    }
    DiagnosticLog.event(this, "Player", "reopenWithDecoder from=" + decoder + " to=" + mode
        + " pos=" + (engine != null && engine.isReady() ? session.position() : state.positionMs));
    reopening = true;
    long resumePos = (engine != null && engine.isReady()) ? Math.max(0, session.position()) : state.positionMs;
    state.positionMs = resumePos;
    state.decodeMode = "HW".equals(mode) ? 1 : "HW (GPU)".equals(mode) ? 2 : "SW".equals(mode) ? 3 : 0;
    if (session != null) session.save();
    Intent reopen = new Intent(this, PlayerActivity.class)
        .setData(uri)
        .putExtra("title", mediaTitle)
        .putExtra("decoder", mode)
        .putExtra("position", resumePos)
        .putStringArrayListExtra("queue", queue)
        .setFlags(getIntent().getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION));
    if (session != null) session.playbackContext.apply(reopen, uri);
    forwardSessionExtras(reopen, false, true);
    if (engine instanceof MpvEngine) {
      try { ((MpvEngine) engine).setSubtitleOverlaySurface(null); } catch (Exception ignored) {}
      try { ((MpvEngine) engine).stopPlayback(); } catch (Exception ignored) {}
    }
    if (engine != null) {
      try { engine.setSurface(null); } catch (Exception ignored) {}
    }
    stopPlaybackService();
    PlaybackSession.stop();
    session = null;
    engine = null;
    subtitleSelection = null;
    relaunchSelf(reopen);
  }
  private void decoderDialog() {
    String[] modes = new String[] {"Auto", "HW", "HW (GPU)", "SW"};
    new AlertDialog.Builder(this)
        .setTitle("Decoder")
        .setItems(modes, (d, w) -> reopenWithDecoder(modes[w]))
        .show();
  }
  @Override protected void onSaveInstanceState(Bundle out) {
    super.onSaveInstanceState(out);
    if (pickerRequest != 0 || pickedAudio != null || pickedSubtitles != null) {
      out.putParcelable("picker_media", uri);
      out.putInt("picker_request", pickerRequest);
      out.putParcelable("picked_audio", pickedAudio);
      out.putParcelableArrayList("picked_subtitles", pickedSubtitles);
    }
  }
  private static final class SubtitleLocation {
    final String label;
    final File directory;
    final Uri treeUri;
    SubtitleLocation(String label, File directory, Uri treeUri) {
      this.label = label;
      this.directory = directory;
      this.treeUri = treeUri;
    }
  }
  private static boolean canReadDirectory(File dir) {
    return dir != null && dir.isDirectory() && dir.listFiles() != null;
  }
  private void openSubtitleBrowser() {
    if (destroyed || reopening) return;
    DiagnosticLog.event(this, "Player", "openSubtitleBrowser");
    workers.execute(() -> {
      List<SubtitleLocation> locations = new ArrayList<>();
      Set<String> seenPaths = new HashSet<>();
      if (uri != null && "file".equalsIgnoreCase(uri.getScheme()) && uri.getPath() != null) {
        File parent = new File(uri.getPath()).getParentFile();
        addSubtitleLocation(locations, seenPaths, "Video folder", parent);
      }
      String extra = store.preferences().getString("subtitle_folder", "");
      if (extra != null && !extra.trim().isEmpty()) {
        addSubtitleLocation(locations, seenPaths, "Subtitle folder", new File(extra.trim()));
      }
      addSubtitleLocation(locations, seenPaths, "Downloads",
          Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS));
      addSubtitleLocation(locations, seenPaths, "Internal storage",
          Environment.getExternalStorageDirectory());
      File storageRoot = new File("/storage");
      File[] mounts = storageRoot.listFiles();
      if (mounts != null) {
        Arrays.sort(mounts, new Comparator<File>() {
          @Override public int compare(File a, File b) {
            return a.getName().compareToIgnoreCase(b.getName());
          }
        });
        for (File mount : mounts) {
          String name = mount.getName();
          if ("self".equals(name) || "emulated".equals(name)
              || "knox-emulated".equals(name) || "enc_emulated".equals(name)) continue;
          addSubtitleLocation(locations, seenPaths, "USB: " + name, mount);
        }
      }
      Set<String> trees = store.preferences().getStringSet("document_trees", Collections.<String>emptySet());
      for (String raw : trees) {
        if (raw == null || raw.isEmpty()) continue;
        try {
          Uri treeUri = Uri.parse(raw);
          String docId = android.provider.DocumentsContract.getTreeDocumentId(treeUri);
          String name = docId == null ? raw : docId;
          int colon = name.indexOf(':');
          if (colon >= 0 && colon + 1 < name.length()) name = name.substring(colon + 1);
          int slash = name.lastIndexOf('/');
          if (slash >= 0 && slash + 1 < name.length()) name = name.substring(slash + 1);
          if (name.isEmpty()) name = "Granted folder";
          locations.add(new SubtitleLocation("Folder: " + name, null, treeUri));
        } catch (Exception ignored) { }
      }
      runOnUiThread(() -> {
        if (destroyed || reopening) return;
        if (locations.isEmpty()) {
          pick(PICK_SUBTITLE);
          return;
        }
        SubtitleLocation first = locations.get(0);
        if (first.directory != null) {
          browseSubtitleFolder(first.directory, locations);
        } else if (first.treeUri != null) {
          browseSubtitleDocumentTree(first.treeUri,
              android.provider.DocumentsContract.getTreeDocumentId(first.treeUri),
              first.label, new ArrayDeque<String>(), locations);
        } else {
          pick(PICK_SUBTITLE);
        }
      });
    });
  }
  private static void addSubtitleLocation(List<SubtitleLocation> locations, Set<String> seenPaths,
      String label, File dir) {
    if (!canReadDirectory(dir)) return;
    String key;
    try { key = dir.getCanonicalPath(); }
    catch (Exception ex) { key = dir.getAbsolutePath(); }
    if (seenPaths.add(key)) locations.add(new SubtitleLocation(label, dir, null));
  }
  private void showSubtitleLocations(final List<SubtitleLocation> locations) {
    if (destroyed || reopening) return;
    String[] labels = new String[locations.size()];
    for (int i = 0; i < locations.size(); i++) labels[i] = locations.get(i).label;
    Ui.showListDialog(new AlertDialog.Builder(this)
        .setTitle("Subtitle locations")
        .setItems(labels, (d, which) -> {
          SubtitleLocation chosen = locations.get(which);
          if (chosen.directory != null) {
            browseSubtitleFolder(chosen.directory, locations);
          } else if (chosen.treeUri != null) {
            browseSubtitleDocumentTree(chosen.treeUri,
                android.provider.DocumentsContract.getTreeDocumentId(chosen.treeUri),
                chosen.label, new ArrayDeque<String>(), locations);
          }
        })
        .setNeutralButton("System picker", (d, w) -> pick(PICK_SUBTITLE))
        .setNegativeButton("Cancel", null));
  }
  private void browseSubtitleFolder(final File directory, final List<SubtitleLocation> locations) {
    if (destroyed || reopening) return;
    workers.execute(() -> {
      File[] listed = directory.listFiles();
      final List<File> folders = new ArrayList<>();
      final List<File> subtitles = new ArrayList<>();
      if (listed != null) {
        for (File entry : listed) {
          String name = entry.getName();
          if (name.startsWith(".")) continue;
          if (entry.isDirectory()) folders.add(entry);
          else if (entry.isFile() && SubtitleRepository.isSubtitle(name)) subtitles.add(entry);
        }
      }
      Comparator<File> byName = new Comparator<File>() {
        @Override public int compare(File a, File b) {
          return a.getName().compareToIgnoreCase(b.getName());
        }
      };
      Collections.sort(folders, byName);
      Collections.sort(subtitles, byName);
      final File parent = directory.getParentFile();
      final boolean hasParent = canReadDirectory(parent);
      final boolean restrictedScopedStorage = Build.VERSION.SDK_INT >= 30
          && !Api30Storage.isExternalStorageManager();
      runOnUiThread(() -> {
        if (destroyed || reopening) return;
        final List<String> labels = new ArrayList<>();
        final List<File> targets = new ArrayList<>();
        final boolean upToLocations = !hasParent && locations.size() > 1;
        if (hasParent || upToLocations) {
          labels.add("⬆ ..");
          targets.add(hasParent ? parent : null);
        }
        for (File folder : folders) {
          labels.add("📁 " + folder.getName());
          targets.add(folder);
        }
        for (File file : subtitles) {
          labels.add(file.getName());
          targets.add(file);
        }
        String titleText = directory.getName();
        if (titleText == null || titleText.isEmpty()) titleText = directory.getPath();
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
            .setTitle("Open subtitle · " + titleText)
            .setNeutralButton("System picker", (d, w) -> pick(PICK_SUBTITLE))
            .setNegativeButton("Cancel", null);
        if (locations.size() > 1) {
          builder.setPositiveButton("Locations", (d, w) -> showSubtitleLocations(locations));
        }
        if (folders.isEmpty() && subtitles.isEmpty()) {
          String emptyMsg = restrictedScopedStorage
              ? "No subtitle files visible here (Android scoped storage hides .srt files without All files access). Use System picker or grant a folder."
              : "No subtitle files in this folder.";
          if (hasParent || upToLocations) {
            labels.add(emptyMsg);
            targets.add(null);
            builder.setItems(labels.toArray(new String[0]), (d, which) -> {
              if (which == 0) {
                if (hasParent) browseSubtitleFolder(parent, locations);
                else showSubtitleLocations(locations);
              }
            });
          } else {
            builder.setMessage(emptyMsg);
          }
        } else {
          builder.setItems(labels.toArray(new String[0]), (d, which) -> {
            File target = targets.get(which);
            if (target == null) {
              if (which == 0 && upToLocations) showSubtitleLocations(locations);
              return;
            }
            if (target.isDirectory()) {
              browseSubtitleFolder(target, locations);
            } else {
              final Uri picked = Uri.fromFile(target);
              DiagnosticLog.event(PlayerActivity.this, "Player", "inAppSubtitlePicked uri=" + picked);
              workers.execute(() -> loadSubtitle(picked, true));
            }
          });
        }
        Ui.showListDialog(builder);
      });
    });
  }
  private static final class SafSubEntry {
    final String docId, name;
    final boolean isDir;
    SafSubEntry(String docId, String name, boolean isDir) {
      this.docId = docId;
      this.name = name;
      this.isDir = isDir;
    }
  }
  private void browseSubtitleDocumentTree(final Uri treeUri, final String docId, final String title,
      final ArrayDeque<String> parentStack, final List<SubtitleLocation> locations) {
    if (destroyed || reopening) return;
    workers.execute(() -> {
      final List<SafSubEntry> folders = new ArrayList<>();
      final List<SafSubEntry> subtitles = new ArrayList<>();
      try {
        Uri children = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId);
        try (android.database.Cursor c = getContentResolver().query(children, new String[] {
            android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE
        }, null, null, null)) {
          if (c != null) {
            while (c.moveToNext()) {
              String childId = c.getString(0);
              String name = c.getString(1);
              String mime = c.getString(2);
              if (childId == null || name == null || name.startsWith(".")) continue;
              if (android.provider.DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                folders.add(new SafSubEntry(childId, name, true));
              } else if (SubtitleRepository.isSubtitle(name)) {
                subtitles.add(new SafSubEntry(childId, name, false));
              }
            }
          }
        }
      } catch (Exception ignored) { }
      Comparator<SafSubEntry> byName = new Comparator<SafSubEntry>() {
        @Override public int compare(SafSubEntry a, SafSubEntry b) {
          return a.name.compareToIgnoreCase(b.name);
        }
      };
      Collections.sort(folders, byName);
      Collections.sort(subtitles, byName);
      runOnUiThread(() -> {
        if (destroyed || reopening) return;
        final List<String> labels = new ArrayList<>();
        final List<SafSubEntry> entries = new ArrayList<>();
        final boolean hasParent = !parentStack.isEmpty();
        final boolean upToLocations = !hasParent && locations.size() > 1;
        if (hasParent || upToLocations) {
          labels.add("⬆ ..");
          entries.add(null);
        }
        for (SafSubEntry f : folders) {
          labels.add("📁 " + f.name);
          entries.add(f);
        }
        for (SafSubEntry s : subtitles) {
          labels.add(s.name);
          entries.add(s);
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
            .setTitle("Open subtitle · " + title)
            .setNeutralButton("System picker", (d, w) -> pick(PICK_SUBTITLE))
            .setNegativeButton("Cancel", null);
        if (locations.size() > 1) {
          builder.setPositiveButton("Locations", (d, w) -> showSubtitleLocations(locations));
        }
        if (folders.isEmpty() && subtitles.isEmpty()) {
          if (hasParent || upToLocations) {
            labels.add("No subtitle files in this folder.");
            entries.add(null);
            builder.setItems(labels.toArray(new String[0]), (d, which) -> {
              if (which == 0) {
                if (hasParent) {
                  ArrayDeque<String> nextStack = new ArrayDeque<>(parentStack);
                  String prevId = nextStack.pop();
                  browseSubtitleDocumentTree(treeUri, prevId, title, nextStack, locations);
                } else {
                  showSubtitleLocations(locations);
                }
              }
            });
          } else {
            builder.setMessage("No subtitle files in this folder.");
          }
        } else {
          builder.setItems(labels.toArray(new String[0]), (d, which) -> {
            SafSubEntry entry = entries.get(which);
            if (entry == null) {
              if (hasParent) {
                ArrayDeque<String> nextStack = new ArrayDeque<>(parentStack);
                String prevId = nextStack.pop();
                browseSubtitleDocumentTree(treeUri, prevId, title, nextStack, locations);
              } else if (upToLocations) {
                showSubtitleLocations(locations);
              }
              return;
            }
            if (entry.isDir) {
              ArrayDeque<String> nextStack = new ArrayDeque<>(parentStack);
              nextStack.push(docId);
              browseSubtitleDocumentTree(treeUri, entry.docId, entry.name, nextStack, locations);
            } else {
              final Uri picked = android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, entry.docId);
              Uri companion = null;
              String ext = SubtitleRepository.extension(entry.name);
              if ("idx".equals(ext) || "sub".equals(ext)) {
                String wanted = entry.name.substring(0, entry.name.length() - ext.length())
                    + ("idx".equals(ext) ? "sub" : "idx");
                for (SafSubEntry other : subtitles) {
                  if (wanted.equalsIgnoreCase(other.name)) {
                    companion = android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, other.docId);
                    break;
                  }
                }
              }
              final Uri finalCompanion = companion;
              DiagnosticLog.event(PlayerActivity.this, "Player", "inAppSafSubtitlePicked uri=" + picked);
              workers.execute(() -> loadSubtitle(picked, true, finalCompanion));
            }
          });
        }
        Ui.showListDialog(builder);
      });
    });
  }
  private void pick(int request) {
    if (pickerRequest != 0) return;
    pickerRequest = request;
    try {
      startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
          .setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
          .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, request == PICK_SUBTITLE), request);
    } catch (ActivityNotFoundException | SecurityException unavailable) {
      pickerRequest = 0;
      Ui.message(this, "No document picker available");
    }
  }
  @Override
  public void onActivityResult(int request, int result, Intent intent) {
    super.onActivityResult(request, result, intent);
    if (request != pickerRequest || pickerRequest == 0) return;
    pickerRequest = 0;
    if (result != RESULT_OK || intent == null || reopening || destroyed) return;
    if (request == PICK_SUBTITLE) {
      ArrayList<Uri> selected = new ArrayList<>();
      if (intent.getData() != null) selected.add(intent.getData());
      if (intent.getClipData() != null) for (int i = 0; i < intent.getClipData().getItemCount(); i++) {
        Uri source = intent.getClipData().getItemAt(i).getUri();
        if (source != null && !selected.contains(source)) selected.add(source);
      }
      for (Uri source : selected) retainSubtitleGrant(source, intent.getFlags());
      pickedSubtitles = selected;
      DiagnosticLog.event(this, "Player", "onActivityResult subtitle count=" + selected.size());
    } else if (request == PICK_AUDIO && intent.getData() != null) {
      pickedAudio = intent.getData();
      retainSubtitleGrant(pickedAudio, intent.getFlags());
      DiagnosticLog.event(this, "Player", "onActivityResult audio uri=" + pickedAudio);
    }
  }
  private void applyPickedTracks() {
    if (pickedSubtitles == null && pickedAudio == null) return;
    if (session == null || session != PlaybackSession.current() || !session.activityAttached || !surfaceAttached) return;
    if (pickedSubtitles != null) {
      List<Uri> selected = pickedSubtitles;
      pickedSubtitles = null;
      workers.execute(() -> openSubtitleFiles(selected));
    }
    if (pickedAudio != null) {
      Uri picked = pickedAudio;
      pickedAudio = null;
      try {
        engine.addAudio(picked);
        state.externalAudioUri = picked.toString();
        session.save();
      } catch (Exception ex) { Ui.message(this, ex.getMessage()); }
    }
  }
  private void retainSubtitleGrant(Uri source, int flags) {
    try { getContentResolver().takePersistableUriPermission(source, flags & Intent.FLAG_GRANT_READ_URI_PERMISSION); }
    catch (Exception ignored) { }
  }
  private void openSubtitleFiles(List<Uri> selected) {
    SubtitleRepository repository = new SubtitleRepository(this);
    Map<Uri, Uri> pairs = new HashMap<>(); java.util.Set<Uri> companions = new java.util.HashSet<>();
    for (Uri source : selected) {
      String name = repository.displayName(source);
      if (!"idx".equals(SubtitleRepository.extension(name))) continue;
      String wanted = name.substring(0, name.length() - 4) + ".sub";
      for (Uri candidate : selected) if (wanted.equalsIgnoreCase(repository.displayName(candidate))) {
        pairs.put(source, candidate); companions.add(candidate); break;
      }
    }
    for (Uri source : selected) if (!companions.contains(source)) loadSubtitle(source, true, pairs.get(source));
  }
  private boolean next(int direction) {
    if (session == null) return false;
    Uri next = session.playbackContext.adjacent(
        uri, direction, store.preferences().getString("repeat", "none"));
    if (next == null) return false;
    return openQueueItem(next);
  }
  private boolean openQueueItem(Uri target) {
    if (target == null || session == null) return false;
    session.save();
    Intent open = new Intent(this, PlayerActivity.class)
        .setData(target)
        .putExtra("title", new SubtitleRepository(this).displayName(target))
        .putExtra("decoder", decoder)
        .putStringArrayListExtra("queue", new ArrayList<>(session.playbackContext.items()))
        .setFlags(getIntent().getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION));
    session.playbackContext.apply(open, target);
    forwardSessionExtras(open, false, false);
    relaunchSelf(open);
    return true;
  }
  private void applySavedOrientation() {
    if (Ui.isTelevision(this)) {
      setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
      return;
    }
    String mode = store.preferences().getString("screen_orientation", "auto");
    if ("landscape".equals(mode))
      setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
    else if ("portrait".equals(mode))
      setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
    else
      setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR);
  }
  private void rotate() {
    String current = store.preferences().getString("screen_orientation", "auto");
    String nextMode;
    int orientation;
    String label;
    if ("auto".equals(current)) {
      if (getResources().getConfiguration().orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
        nextMode = "portrait";
        orientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
        label = "Rotation: Portrait";
      } else {
        nextMode = "landscape";
        orientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
        label = "Rotation: Landscape";
      }
    } else if ("landscape".equals(current)) {
      nextMode = "portrait";
      orientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
      label = "Rotation: Portrait";
    } else {
      nextMode = "auto";
      orientation = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR;
      label = "Rotation: Auto";
    }
    store.preferences().edit().putString("screen_orientation", nextMode).apply();
    setRequestedOrientation(orientation);
    showHud(label);
  }
  private void subtitleCues() {
    if (cueTracks.isEmpty()) {
      Ui.message(this, "No readable text subtitle cues are loaded");
      return;
    }
    String[] names = new String[cueTracks.size()];
    for (int i = 0; i < names.length; i++) names[i] = cueTracks.get(i).name;
    Ui.showListDialog(new AlertDialog.Builder(this)
        .setTitle("Subtitle cues")
        .setItems(names,
            (d, trackIndex) -> {
              SubtitleRepository.Track track = cueTracks.get(trackIndex);
              ArrayAdapter<SubtitleCue> adapter = new ArrayAdapter<SubtitleCue>(
                  this, android.R.layout.simple_list_item_1, track.cues) {
                @Override
                public View getView(int position, View old, ViewGroup parent) {
                  TextView row = old instanceof TextView
                      ? (TextView) old
                      : Ui.text(PlayerActivity.this, "", 16, Ui.dialogTextColor(PlayerActivity.this));
                  SubtitleCue cue = getItem(position);
                  row.setText(Ui.time(cue.startMs) + "  " + Html.fromHtml(cue.text).toString());
                  row.setPadding(Ui.dp(PlayerActivity.this, 16), Ui.dp(PlayerActivity.this, 12),
                      Ui.dp(PlayerActivity.this, 16), Ui.dp(PlayerActivity.this, 12));
                  return row;
                }
              };
              Ui.showListDialog(new AlertDialog.Builder(this)
                  .setTitle(track.name)
                  .setAdapter(adapter,
                      (dialog, which) -> {
                        long position =
                            Math.round(track.cues.get(which).startMs / state.subtitleSpeed
                                + state.subtitleSyncMs);
                        seekPlayback(Math.max(0, position));
                      })
                  .setNegativeButton("Close", null));
            })
        .setNegativeButton("Close", null));
  }
  private PendingIntent pipTransport(String transport) {
    int flags = PendingIntent.FLAG_UPDATE_CURRENT
        | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
    return PendingIntent.getService(this, transport.hashCode(),
        new Intent(this, PlaybackService.class).setAction(transport),
        flags);
  }
  private Object pipParams() {
    if (Build.VERSION.SDK_INT < 26 || engine == null) return null;
    boolean playing = engine.isPlaying();
    return Api26.params(this, engine.width(), engine.height(), playing,
        pipTransport(playing ? "pause" : "play"));
  }
  private void updatePipActions() {
    if (Build.VERSION.SDK_INT < 26 || engine == null || !Api26.isInPip(this)) return;
    boolean playing = engine.isPlaying();
    if (pipActionInitialized && pipActionPlaying == playing) return;
    try {
      Api26.updatePip(this, engine.width(), engine.height(), playing,
          pipTransport(playing ? "pause" : "play"));
      pipActionPlaying = playing;
      pipActionInitialized = true;
    } catch (IllegalStateException | SecurityException unavailable) {
      pipActionInitialized = false;
    }
  }
  private void pip() {
    if (Build.VERSION.SDK_INT >= 26) {
      top.setVisibility(View.GONE);
      bottom.setVisibility(View.GONE);
      try {
        enteringPip = true;
        boolean playing = engine.isPlaying();
        pipActionPlaying = playing;
        pipActionInitialized = true;
        boolean entered = Api26.enterPip(this, engine.width(), engine.height(), playing,
            pipTransport(playing ? "pause" : "play"));
        if (!entered) {
          enteringPip = false;
          pipActionInitialized = false;
          top.setVisibility(controls ? View.VISIBLE : View.GONE);
          bottom.setVisibility(controls ? View.VISIBLE : View.GONE);
          Ui.message(this, "Picture in picture is unavailable");
        }
      } catch (Exception ex) {
        enteringPip = false;
        pipActionInitialized = false;
        top.setVisibility(controls ? View.VISIBLE : View.GONE);
        bottom.setVisibility(controls ? View.VISIBLE : View.GONE);
        Ui.message(this, "Picture in picture is unavailable");
      }
    } else
      Ui.message(this, "Picture in picture requires Android 8 or later");
  }
  private void equalizer() {
    if (!(engine instanceof MpvEngine)) {
      Ui.message(this, "Equalizer requires the software playback engine");
      return;
    }
    AudioEffectsUi.show(this, session);
  }
  private void stereo() {
    if (!(engine instanceof MpvEngine)) {
      Ui.message(this, "Stereo controls require the software playback engine");
      return;
    }
    if (((MpvEngine) engine).audioChannelCount() < 2) {
      Ui.message(this, "Stereo controls require two or more audio channels");
      return;
    }
    String[] names = {"Stereo", "Mono", "Reverse stereo", "Auto reverse stereo"};
    int selected = Math.max(0, Math.min(3, session.audioEffects.stereo));
    Ui.showListDialog(new AlertDialog.Builder(this).setTitle("Stereo mode")
        .setSingleChoiceItems(names, selected, (d, w) -> {
          AudioEffects.State next = session.audioEffects.copy();
          next.stereo = w;
          if (session.updateAudioEffects(next)) d.dismiss();
          else Ui.message(this, "Stereo mode could not be applied");
        }).setNegativeButton("Cancel", null));
  }
  private void onlineSubtitles() {
    if (subtitleSearchSession != null)
      subtitleSearchSession.cancel();
    subtitleSearchSession = SubtitlesUi.show(this, uri, mediaTitle, picked -> {
      subtitle.setVisibility(View.VISIBLE);
      engine.setSubtitleVisible(true);
      workers.execute(() -> loadSubtitle(picked));
    });
  }
  @Override
  public void onConfigurationChanged(android.content.res.Configuration config) {
    super.onConfigurationChanged(config);
    if (!playerAvailable() || root == null) return;
    session.refreshAudioEffects();
    root.post(this::applySubtitlePlacement);
    handler.postDelayed(this::transform, 100);
  }
  @Override
  public void onPictureInPictureModeChanged(
      boolean inPip, android.content.res.Configuration config) {
    super.onPictureInPictureModeChanged(inPip, config);
    enteringPip = false;
    pipActionInitialized = false;
    top.setVisibility(!inPip && controls ? View.VISIBLE : View.GONE);
    bottom.setVisibility(!inPip && controls ? View.VISIBLE : View.GONE);
    root.post(() -> {
      transform();
      applySubtitlePlacement();
    });
    if (inPip) updatePipActions();
    else wakeTickSoon();
  }
  @Override
  public void onUserLeaveHint() {
    super.onUserLeaveHint();
    if (Build.VERSION.SDK_INT >= 26 && pickerRequest == 0 && !destroyed && !backgrounding && !enteringPip
        && store != null && store.preferences().getBoolean("pip", false)
        && session != null && !session.hasEnded() && engine != null
        && engine.isReady() && engine.isPlaying() && !Api26.isInPip(this))
      pip();
  }
  private Surface activeSurface() {
    return softwareHolder != null ? softwareHolder.getSurface() : surface;
  }
  private static final class ChapterSeekBar extends SeekBar {
    private float[] markers;
    private final Paint markerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float halfHeight;
    private final float thumbClearance;
    ChapterSeekBar(Context context) {
      super(context);
      markerPaint.setColor(0x66ffffff);
      markerPaint.setStrokeWidth(Math.max(1f, Ui.dp(context, 1.25f)));
      markerPaint.setStrokeCap(Paint.Cap.ROUND);
      halfHeight = Math.max(2f, Ui.dp(context, 2f));
      thumbClearance = Math.max(8f, Ui.dp(context, 11f));
    }
    void setChapterMarkers(float[] fractions) {
      markers = fractions;
      invalidate();
    }
    @Override
    protected synchronized void onDraw(Canvas canvas) {
      super.onDraw(canvas);
      if (markers == null || markers.length == 0) return;
      int left = getPaddingLeft();
      int right = getWidth() - getPaddingRight();
      int usable = right - left;
      if (usable <= 0) return;
      float cy = getHeight() * 0.5f;
      int max = getMax();
      float thumbX = max > 0 ? left + usable * ((float) getProgress() / (float) max) : -100f;
      for (float frac : markers) {
        if (frac <= 0.002f || frac >= 0.998f) continue;
        float x = left + usable * frac;
        if (Math.abs(x - thumbX) < thumbClearance) continue;
        canvas.drawLine(x, cy - halfHeight, x, cy + halfHeight, markerPaint);
      }
    }
  }
  private void loadChapterMarkers() {
    if (!(engine instanceof MpvEngine) || !engine.isReady()) {
      cachedChapters = Collections.emptyList();
      if (seek != null) seek.setChapterMarkers(null);
      return;
    }
    List<MpvEngine.Chapter> list = ((MpvEngine) engine).chapters();
    cachedChapters = list == null ? Collections.<MpvEngine.Chapter>emptyList() : list;
    boolean showMarkers = store.preferences().getBoolean("show_chapter_markers", true);
    long dur = engine.duration();
    if (!showMarkers || cachedChapters.size() < 2 || dur <= 0) {
      if (seek != null) seek.setChapterMarkers(null);
      return;
    }
    float[] fracs = new float[cachedChapters.size()];
    int count = 0;
    for (MpvEngine.Chapter ch : cachedChapters) {
      if (ch.startMs > 0 && ch.startMs < dur) fracs[count++] = (float) ch.startMs / (float) dur;
    }
    if (seek != null) seek.setChapterMarkers(count == 0 ? null : Arrays.copyOf(fracs, count));
  }
  private static boolean isIntroChapterTitle(String title) {
    if (title == null) return false;
    String low = title.trim().toLowerCase(Locale.US);
    return low.contains("intro") || low.contains("opening") || low.contains("recap")
        || low.equals("op") || low.startsWith("op ") || low.endsWith(" op")
        || low.contains("previously");
  }
  private int activeChapterIndex(long pos) {
    if (cachedChapters == null || cachedChapters.isEmpty()) return -1;
    for (int i = 0; i < cachedChapters.size(); i++) {
      MpvEngine.Chapter ch = cachedChapters.get(i);
      if (pos >= ch.startMs && pos < ch.endMs) return i;
    }
    return -1;
  }
  private void updateChapterOverlay(long pos, long duration) {
    boolean showName = store.preferences().getBoolean("show_chapter_name", false);
    boolean showSkip = store.preferences().getBoolean("show_skip_intro", false);
    int idx = (showName || showSkip) ? activeChapterIndex(pos) : -1;
    if (chapterLabel != null) {
      if (showName && idx >= 0) {
        String name = cachedChapters.get(idx).title;
        if (!name.equals(lastChapterLabelText)) {
          lastChapterLabelText = name;
          chapterLabel.setText(name);
        }
        if (chapterLabel.getVisibility() != View.VISIBLE) chapterLabel.setVisibility(View.VISIBLE);
      } else if (chapterLabel.getVisibility() != View.GONE) {
        chapterLabel.setVisibility(View.GONE);
      }
    }
    if (skipIntroButton != null) {
      if (!showSkip || duration <= 0) {
        if (skipIntroButton.getVisibility() != View.GONE) skipIntroButton.setVisibility(View.GONE);
        if (skipRow != null && skipRow.getVisibility() != View.GONE) skipRow.setVisibility(View.GONE);
      } else {
        boolean hasNextChapter = idx >= 0 && idx + 1 < cachedChapters.size();
        String label;
        if (hasNextChapter) {
          label = isIntroChapterTitle(cachedChapters.get(idx).title) ? "Skip Intro ⏭" : "Next Chapter ⏭";
        } else {
          int secs = Math.max(5, Math.min(300, store.integerPreference("skip_intro_seconds", 85)));
          label = "Skip +" + secs + "s";
        }
        if (!label.equals(skipIntroButton.getText().toString())) skipIntroButton.setText(label);
        if (skipRow != null && skipRow.getVisibility() != View.VISIBLE) skipRow.setVisibility(View.VISIBLE);
        if (skipIntroButton.getVisibility() != View.VISIBLE) skipIntroButton.setVisibility(View.VISIBLE);
      }
    }
  }
  private void skipIntroOrChapter() {
    if (!playerAvailable()) return;
    long pos = session.position(), dur = engine.duration();
    int idx = activeChapterIndex(pos);
    if (idx >= 0 && idx + 1 < cachedChapters.size()) {
      MpvEngine.Chapter next = cachedChapters.get(idx + 1);
      seekPlayback(next.startMs);
      showHud(next.title + " · " + Ui.time(next.startMs));
      return;
    }
    int secs = Math.max(5, Math.min(300, store.integerPreference("skip_intro_seconds", 85)));
    long target = dur > 0 ? Math.min(Math.max(0, dur - 1000), pos + secs * 1000L) : pos + secs * 1000L;
    seekPlayback(target);
    showHud("+" + secs + "s · " + Ui.time(target));
  }
  private void showPropertiesDialog() {
    if (engine == null || destroyed) return;
    final TextView body = Ui.text(this, "Loading stream properties…", 13, Ui.dialogTextColor(this));
    body.setTypeface(android.graphics.Typeface.MONOSPACE);
    int pad = Ui.dp(this, 20);
    body.setPadding(pad, Ui.dp(this, 12), pad, Ui.dp(this, 8));
    body.setTextIsSelectable(!Ui.isTelevision(this));
    ScrollView scroll = new ScrollView(this);
    scroll.addView(body);
    AlertDialog.Builder propsBuilder = new AlertDialog.Builder(this)
        .setTitle(mediaTitle)
        .setView(scroll)
        .setPositiveButton("OK", null)
        .setNeutralButton("Refresh", null);
    if (networkSource && engine instanceof MpvEngine && engine.isReady()) {
      propsBuilder.setNegativeButton("Buffer", (d, w) -> streamBufferDialog());
    }
    final AlertDialog dialog = propsBuilder.create();
    final java.util.concurrent.atomic.AtomicInteger propGen = new java.util.concurrent.atomic.AtomicInteger(0);
    final java.util.concurrent.atomic.AtomicBoolean dismissed = new java.util.concurrent.atomic.AtomicBoolean(false);
    final Runnable loadProps = new Runnable() {
      @Override public void run() {
        if (destroyed || dismissed.get() || engine == null) return;
        final int gen = propGen.incrementAndGet();
        final MediaEngine activeEngine = engine;
        final long expectedLoadGen = (activeEngine instanceof MpvEngine)
            ? ((MpvEngine) activeEngine).loadGeneration() : -1L;
        final boolean isNet = networkSource;
        final String displayUri = secureUri ? "(Protected URI)" : NetworkRequest.scrubForStorage(uri.toString());
        final String activeDecoder = decoder;
        try {
          workers.execute(() -> {
            if (destroyed || dismissed.get() || propGen.get() != gen) return;
            String text;
            try {
              String decLabel = activeDecoder;
              if ("Auto".equals(activeDecoder) && activeEngine.isReady()) {
                String active = activeEngine instanceof MpvEngine ? ((MpvEngine) activeEngine).activeDecoderMode() : "HW";
                if (active != null) decLabel = "Auto (" + active + ")";
              }
              StringBuilder sb = new StringBuilder();
              sb.append(displayUri);
              sb.append("\nDuration: ").append(Ui.time(activeEngine.duration()));
              sb.append("\nDecoder: ").append(decLabel);
              if (activeEngine instanceof MpvEngine && activeEngine.isReady()) {
                sb.append("\n\n").append(((MpvEngine) activeEngine).streamInfo(isNet));
              } else if (activeEngine.width() > 0 && activeEngine.height() > 0) {
                sb.append("\nResolution: ").append(activeEngine.width()).append(" × ").append(activeEngine.height());
              }
              text = sb.toString();
            } catch (Throwable ex) {
              text = "Stream properties unavailable.";
            }
            final String resolved = text;
            runOnUiThread(() -> {
              if (!destroyed && !dismissed.get() && dialog.isShowing()
                  && propGen.get() == gen && engine == activeEngine
                  && (expectedLoadGen < 0L
                      || (engine instanceof MpvEngine && ((MpvEngine) engine).loadGeneration() == expectedLoadGen))) {
                body.setText(resolved);
              }
            });
          });
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
          if (!destroyed && !dismissed.get() && dialog.isShowing() && propGen.get() == gen) {
            body.setText("Stream properties unavailable.");
          }
        }
      }
    };
    dialog.setOnDismissListener(d -> {
      dismissed.set(true);
      propGen.incrementAndGet();
    });
    dialog.setOnShowListener(d -> {
      Button refresh = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
      if (refresh != null) {
        refresh.setOnClickListener(v -> loadProps.run());
      }
      loadProps.run();
    });
    dialog.show();
  }
  private static String formatBufferPresetLabel(int mb) {
    return mb >= 1024 ? (mb / 1024) + " GB" : mb + " MB";
  }
  private void streamBufferDialog() {
    if (!networkSource || !(engine instanceof MpvEngine) || !engine.isReady() || destroyed || reopening)
      return;
    final MpvEngine mpv = (MpvEngine) engine;
    final long openLoadGen = mpv.loadGeneration();
    final int configuredMb = mpv.configuredNetworkBufferMb();
    final int tempMb = mpv.temporaryNetworkBufferMb();
    final int[] values = {0, 32, 64, 128, 256, 512, 1024, 2048};
    final String[] labels = {
        "Default (" + formatBufferPresetLabel(configuredMb) + ")",
        "32 MB",
        "64 MB",
        "128 MB",
        "256 MB",
        "512 MB",
        "1 GB (disk)",
        "2 GB (disk)"
    };
    int checked = 0;
    if (tempMb > 0) {
      for (int i = 1; i < values.length; i++) {
        if (values[i] == tempMb) { checked = i; break; }
      }
    }
    Ui.showListDialog(new AlertDialog.Builder(this)
        .setTitle("Stream buffer (this video)")
        .setSingleChoiceItems(labels, checked, (d, which) -> {
          final int chosenMb = values[which];
          d.dismiss();
          workers.execute(() -> {
            MpvEngine.BufferApplyResult res = mpv.applyTemporaryNetworkBufferMb(chosenMb, openLoadGen);
            runOnUiThread(() -> {
              if (destroyed || reopening || res.stale) return;
              if (!res.applied) {
                Ui.message(this, "Could not update stream buffer");
                return;
              }
              String msg = "Buffer: " + res.summary;
              if (res.diskToRamRetained) {
                msg += " · existing disk cache kept until replay";
              }
              showHud(msg);
            });
          });
        })
        .setNegativeButton("Cancel", null));
  }
  private void applyDisplayFrameRate() {
    if (!(engine instanceof MpvEngine)) return;
    String mode = store.preferences().getString("display_frame_rate", "seamless");
    if ("off".equals(mode)) return;
    if (state != null && Math.abs(state.playbackSpeed - 1.0) > 0.01) return;
    float fps = ((MpvEngine) engine).videoFrameRate();
    if (fps <= 0f) return;
    boolean always = "always".equals(mode);
    if (always && Build.VERSION.SDK_INT >= 23) {
      if (Api23Display.applyBestRefreshMode(this, fps)) displayModeOverridden = true;
    }
    if (Build.VERSION.SDK_INT < 30) return;
    Surface active = activeSurface();
    if (active == null || !active.isValid()) return;
    try {
      if (Build.VERSION.SDK_INT >= 31) {
        Api31.setFrameRate(active, fps, always);
        frameRateAlwaysApplied = always;
      } else {
        Api30.setFrameRate(active, fps);
      }
    } catch (RuntimeException ignored) {
    }
  }
  private void resetDisplayFrameRate(Surface target) {
    if (displayModeOverridden && Build.VERSION.SDK_INT >= 23) {
      displayModeOverridden = false;
      Api23Display.resetRefreshMode(this);
    }
    boolean wasAlways = frameRateAlwaysApplied;
    frameRateAlwaysApplied = false;
    if (Build.VERSION.SDK_INT < 30 || target == null || !target.isValid()) return;
    try {
      if (Build.VERSION.SDK_INT >= 31)
        Api31.resetFrameRate(target, wasAlways);
      else
        Api30.resetFrameRate(target);
    } catch (RuntimeException ignored) {
    }
  }
  private boolean deviceSupportsDolbyVision() {
    return Build.VERSION.SDK_INT >= 24 && Api24.supportsDolbyVision(this);
  }
  private void applyHdrDisplayMode() {
    boolean embed = false;
    if (engine instanceof MpvEngine) {
      MpvEngine nativeEngine = (MpvEngine) engine;
      embed = nativeEngine.isUsingMediaCodecEmbed();
      if (embed && nativeEngine.isDolbyVisionProfile5()
          && !deviceSupportsDolbyVision() && !dvFallbackApplied && "Auto".equals(decoder)) {
        dvFallbackApplied = true;
        if (isUnsupportedUhdHwPlus(engine.width(), engine.height())) {
          DiagnosticLog.event(this, "Player", "dv5_uhd_32bit_tv_stay_hw dims="
              + engine.width() + "x" + engine.height());
          Ui.message(this, "HDR dynamic-metadata Profile 5 requires a compatible display on 32-bit TV; staying on HW");
        } else {
          Ui.message(this, "HDR dynamic-metadata Profile 5 on HDR10 display: switching to HW (GPU)");
          reopenWithDecoder("HW (GPU)");
          return;
        }
      }
    }
    boolean hdr = embed && ((MpvEngine) engine).isHdrVideo();
    if (Build.VERSION.SDK_INT >= 26)
      Api26.setHdrColorMode(this, hdr);
  }
  private interface PixelCopyCallback {
    void onDone(boolean ok);
  }
  private static final class Api23Display {
    static int[] physicalSize(Activity activity) {
      android.view.Display display = activity.getWindowManager().getDefaultDisplay();
      if (display == null) return null;
      android.view.Display.Mode mode = display.getMode();
      if (mode == null) return null;
      return new int[] {mode.getPhysicalWidth(), mode.getPhysicalHeight()};
    }
    static boolean applyBestRefreshMode(Activity activity, float fps) {
      try {
        android.view.Display display = activity.getWindowManager().getDefaultDisplay();
        if (display == null) return false;
        android.view.Display.Mode current = display.getMode();
        android.view.Display.Mode[] modes = display.getSupportedModes();
        if (current == null || modes == null || modes.length < 2) return false;
        int curW = current.getPhysicalWidth(), curH = current.getPhysicalHeight();
        android.view.Display.Mode best = null;
        float bestScore = Float.MAX_VALUE;
        for (android.view.Display.Mode m : modes) {
          if (m.getPhysicalWidth() != curW || m.getPhysicalHeight() != curH) continue;
          float r = m.getRefreshRate();
          if (r < fps - 0.5f) continue;
          int mult = Math.max(1, Math.round(r / fps));
          float err = Math.abs(r - fps * mult);
          if (err > 0.25f) continue;
          // Prefer exact match (mult==1) over 2x/3x/5x integer multiples.
          float score = err * 100f + (mult - 1) * 0.5f;
          if (score < bestScore) {
            bestScore = score;
            best = m;
          }
        }
        if (best == null || best.getModeId() == current.getModeId()) return false;
        WindowManager.LayoutParams lp = activity.getWindow().getAttributes();
        if (lp.preferredDisplayModeId == best.getModeId()) return true;
        lp.preferredDisplayModeId = best.getModeId();
        activity.getWindow().setAttributes(lp);
        return true;
      } catch (RuntimeException ignored) {
        return false;
      }
    }
    static void resetRefreshMode(Activity activity) {
      try {
        WindowManager.LayoutParams lp = activity.getWindow().getAttributes();
        if (lp.preferredDisplayModeId != 0) {
          lp.preferredDisplayModeId = 0;
          activity.getWindow().setAttributes(lp);
        }
      } catch (RuntimeException ignored) {
      }
    }
  }
  private static final class Api24 {
    static boolean supportsDolbyVision(Activity activity) {
      android.view.Display display = activity.getWindowManager().getDefaultDisplay();
      if (display == null) return false;
      android.view.Display.HdrCapabilities caps = display.getHdrCapabilities();
      if (caps == null) return false;
      for (int type : caps.getSupportedHdrTypes()) {
        if (type == android.view.Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION) return true;
      }
      return false;
    }
    static void pixelCopy(SurfaceView view, Bitmap dest, Handler handler, PixelCopyCallback done) {
      PixelCopy.request(view, dest, result -> done.onDone(result == PixelCopy.SUCCESS), handler);
    }
  }
  private static final class Api29 {
    static boolean saveScreenshot(Context context, Bitmap bitmap, String name) {
      ContentValues values = new ContentValues();
      values.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name);
      values.put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png");
      values.put(android.provider.MediaStore.Images.Media.RELATIVE_PATH,
          android.os.Environment.DIRECTORY_PICTURES + "/mpvTV");
      Uri out = context.getContentResolver().insert(
          android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
      if (out == null) return false;
      try (java.io.OutputStream os = context.getContentResolver().openOutputStream(out)) {
        return os != null && bitmap.compress(Bitmap.CompressFormat.PNG, 100, os);
      } catch (Exception e) {
        return false;
      }
    }
  }
  private static final class Api26 {
    private static PictureInPictureParams params(
        Context context, int videoW, int videoH, boolean playing, PendingIntent pending) {
      int w = Math.max(1, videoW), h = Math.max(1, videoH);
      float ratio = (float) w / h;
      if (ratio < .42 || ratio > 2.39) {
        w = 16;
        h = 9;
      }
      String label = playing ? "Pause" : "Play";
      RemoteAction action = new RemoteAction(
          android.graphics.drawable.Icon.createWithResource(context,
              playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play),
          label, label, pending);
      return new PictureInPictureParams.Builder().setAspectRatio(new android.util.Rational(w, h))
          .setActions(Collections.singletonList(action)).build();
    }
    static boolean isInPip(Activity activity) {
      return activity.isInPictureInPictureMode();
    }
    static void updatePip(
        Activity activity, int w, int h, boolean playing, PendingIntent pending) {
      activity.setPictureInPictureParams(params(activity, w, h, playing, pending));
    }
    static boolean enterPip(
        Activity activity, int w, int h, boolean playing, PendingIntent pending) {
      return activity.enterPictureInPictureMode(params(activity, w, h, playing, pending));
    }
    static void setHdrColorMode(Activity activity, boolean hdr) {
      activity.getWindow().setColorMode(hdr
          ? android.content.pm.ActivityInfo.COLOR_MODE_HDR
          : android.content.pm.ActivityInfo.COLOR_MODE_DEFAULT);
    }
  }
  private static final class Api30 {
    static void setStateDescription(View view, String state) {
      view.setStateDescription(state);
    }
    static void setFrameRate(Surface surface, float fps) {
      surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
    }
    static void resetFrameRate(Surface surface) {
      surface.setFrameRate(0f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
    }
  }
  private static final class Api31 {
    static void setFrameRate(Surface surface, float fps, boolean always) {
      surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
          always ? Surface.CHANGE_FRAME_RATE_ALWAYS : Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS);
    }
    static void resetFrameRate(Surface surface, boolean always) {
      surface.setFrameRate(0f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
          always ? Surface.CHANGE_FRAME_RATE_ALWAYS : Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS);
    }
  }
  private long seekStepMs() {
    return PlaybackStateStore.seekStepMs(store.preferences());
  }
  private void remoteSeekByDelta(KeyEvent event, long deltaMs) {
    long now = SystemClock.uptimeMillis();
    boolean repeating = event.getRepeatCount() > 0;
    if (repeating && now - lastRemoteSeekMs < 125) return;
    int dir = deltaMs >= 0 ? 1 : -1;
    if (!repeating || dir != remoteSeekDirection || remoteSeekHoldStartMs == 0L) {
      long downTime = event.getDownTime();
      remoteSeekHoldStartMs = (repeating && downTime > 0 && downTime <= now) ? downTime : now;
      remoteSeekDirection = dir;
      remoteSeekHeld = repeating;
    } else {
      remoteSeekHeld = true;
    }
    lastRemoteSeekMs = now;
    long holdMs = repeating ? Math.max(0L, now - remoteSeekHoldStartMs) : 0L;
    long duration = engine != null && engine.isReady() ? engine.duration() : 0L;
    long step = SeekTarget.acceleratedStep(Math.abs(deltaMs), holdMs, duration);
    seekByDelta(dir > 0 ? step : -step, repeating);
  }
  private void finishRemoteSeekHold() {
    boolean wasHeld = remoteSeekHeld;
    remoteSeekHoldStartMs = 0L;
    remoteSeekDirection = 0;
    remoteSeekHeld = false;
    if (wasHeld && session != null && session.hasPendingSeek()) {
      handler.removeCallbacks(commitPendingSeek);
      handler.postDelayed(commitPendingSeek, 30);
    }
  }
  private void seekByDelta(long deltaMs) {
    seekByDelta(deltaMs, false);
  }
  private boolean isTargetBuffered(long targetMs) {
    if (!networkSource) return true;
    if (engine instanceof MpvEngine) return ((MpvEngine) engine).isPositionBuffered(targetMs);
    long pos = engine.position();
    long buffered = engine.bufferedPosition();
    return buffered > pos && targetMs >= pos - 500L && targetMs <= buffered + 500L;
  }
  private void seekByDelta(long deltaMs, boolean repeating) {
    if (!playerAvailable() || !engine.isReady() || session.hasEnded()) return;
    long target = session.queueStep(deltaMs, repeating);
    if (controls) refreshControlsState(target, engine.duration());
    String prefix = SeekTarget.formatStepDelta(deltaMs) + "  ";
    showHud(prefix + Ui.time(target));
    handler.removeCallbacks(commitPendingSeek);
    // Single taps within local/buffered data commit quickly (60 ms) for snappy skips;
    // held keys coalesce past the 125 ms repeat interval and commit 30 ms after release.
    long delayMs = repeating ? 200 : isTargetBuffered(target) ? 60 : 200;
    handler.postDelayed(commitPendingSeek, delayMs);
    wakeTickSoon();
  }
  private void revealControlsForRemote() {
    setControlsVisible(true);
    controlAutoHide.interaction(android.os.SystemClock.uptimeMillis(), controlHideDelay());
    if (play != null) play.requestFocus();
  }
  private long idleDimTimeoutMs() {
    if (store == null) return IdleDimmer.DEFAULT_TIMEOUT_MS;
    int minutes = store.integerPreference("idle_dim_minutes", 5);
    return minutes <= 0 ? 0L : minutes * 60_000L;
  }
  private void setIdleDimmed(boolean dim) {
    if (idleDimOverlay == null) return;
    boolean visible = idleDimOverlay.getVisibility() == View.VISIBLE;
    if (dim == visible) return;
    idleDimOverlay.animate().cancel();
    if (dim) {
      if (controls) setControlsVisible(false);
      if (hud != null) hud.setVisibility(View.GONE);
      idleDimOverlay.setAlpha(0f);
      idleDimOverlay.setVisibility(View.VISIBLE);
      idleDimOverlay.animate().alpha(1f).setDuration(500).start();
    } else {
      idleDimOverlay.setVisibility(View.GONE);
      idleDimOverlay.setAlpha(1f);
    }
  }
  @Override
  public boolean dispatchKeyEvent(KeyEvent event) {
    if (reopening || destroyed) return true;
    int code = event.getKeyCode();
    boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
    boolean first = down && event.getRepeatCount() == 0;
    long now = android.os.SystemClock.uptimeMillis();
    if (down) {
      idleDimmer.activity(now);
      controlAutoHide.interaction(now, controlHideDelay());
    }
    if (idleDimOverlay != null && idleDimOverlay.getVisibility() == View.VISIBLE) {
      if (down) {
        wokeFromIdleDim = true;
        setIdleDimmed(false);
        if (first && !locked && (code == KeyEvent.KEYCODE_MEDIA_PLAY
            || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            || code == KeyEvent.KEYCODE_SPACE)
            && engine != null && !engine.isPlaying()) {
          togglePause();
        } else if (!locked) {
          revealControlsForRemote();
        }
      }
      return true;
    }
    if (wokeFromIdleDim) {
      if (event.getAction() == KeyEvent.ACTION_UP) wokeFromIdleDim = false;
      return true;
    }
    if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
        || code == KeyEvent.KEYCODE_VOLUME_MUTE) {
      lastVolumeQueryMs = 0L;
      systemVolumeUntil = android.os.SystemClock.uptimeMillis() + 3750;
      if (down && Ui.isTelevision(this) && store != null
          && store.preferences().getBoolean("volume_boost", false)
          && audio != null && engine != null) {
        int cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if (code == KeyEvent.KEYCODE_VOLUME_UP && cur >= max) {
          softwareVolumeBoost = Math.min(2.0, Math.round((softwareVolumeBoost + 0.1) * 10.0) / 10.0);
          engine.setVolume(softwareVolumeBoost);
          updateVolumeButton(true);
          showHud("Volume " + Math.round(softwareVolumeBoost * 100) + "% (Boost)");
          return true;
        }
        if (code == KeyEvent.KEYCODE_VOLUME_DOWN && softwareVolumeBoost > 1.0) {
          softwareVolumeBoost = Math.max(1.0, Math.round((softwareVolumeBoost - 0.1) * 10.0) / 10.0);
          engine.setVolume(softwareVolumeBoost);
          updateVolumeButton(true);
          showHud("Volume " + Math.round(softwareVolumeBoost * 100) + "%");
          return true;
        }
      }
    }
    if (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || code == KeyEvent.KEYCODE_SPACE) {
      if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        android.util.Log.i("mpvTVControls", "key=" + code + ", action=" + event.getAction()
            + ", repeat=" + event.getRepeatCount() + ", focus=" + hasWindowFocus());
      if (first && !locked) {
        togglePause();
        if (engine != null && !controls) showHud(engine.isPlaying() ? "Playing" : "Paused");
      }
      return true;
    }
    if (code == KeyEvent.KEYCODE_MEDIA_PLAY) {
      if (first && !locked && engine != null && session != null
          && !(engine.isReady() ? engine.isPlaying() : session.playWhenReady())) {
        togglePause();
        if (!controls) showHud("Playing");
      }
      return true;
    }
    if (code == KeyEvent.KEYCODE_MEDIA_PAUSE) {
      if (first && !locked && engine != null && session != null
          && (engine.isReady() ? engine.isPlaying() : session.playWhenReady())) {
        togglePause();
        if (!controls) showHud("Paused");
      }
      return true;
    }
    if (code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) {
      if (down && !locked) remoteSeekByDelta(event, seekStepMs());
      else if (event.getAction() == KeyEvent.ACTION_UP) finishRemoteSeekHold();
      return true;
    }
    if (code == KeyEvent.KEYCODE_MEDIA_REWIND) {
      if (down && !locked) remoteSeekByDelta(event, -seekStepMs());
      else if (event.getAction() == KeyEvent.ACTION_UP) finishRemoteSeekHold();
      return true;
    }
    if (code == KeyEvent.KEYCODE_MEDIA_NEXT || code == KeyEvent.KEYCODE_CHANNEL_UP) {
      if (first && !locked && !next(1)) showHud("No next video");
      return true;
    }
    if (code == KeyEvent.KEYCODE_MEDIA_PREVIOUS || code == KeyEvent.KEYCODE_CHANNEL_DOWN) {
      if (first && !locked && !next(-1)) showHud("No previous video");
      return true;
    }
    if (code == KeyEvent.KEYCODE_MEDIA_STOP) {
      if (first) {
        if (locked) exitLockMode();
        exitPlayer();
      }
      return true;
    }
    if (code == KeyEvent.KEYCODE_CAPTIONS) {
      if (first && !locked) tracks("sub");
      return true;
    }
    if (code == KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK) {
      if (first && !locked) tracks("audio");
      return true;
    }
    if (code == KeyEvent.KEYCODE_INFO) {
      if (first && !locked) revealControlsForRemote();
      return true;
    }
    if (locked && (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER)) {
      if (first) {
        exitLockMode();
      }
      return true;
    }
    if (!locked && controls && seek != null && seek.hasFocus()) {
      if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
        if (down) remoteSeekByDelta(event, -seekStepMs());
        else if (event.getAction() == KeyEvent.ACTION_UP) finishRemoteSeekHold();
        return true;
      }
      if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
        if (down) remoteSeekByDelta(event, seekStepMs());
        else if (event.getAction() == KeyEvent.ACTION_UP) finishRemoteSeekHold();
        return true;
      }
    }
    boolean recoveryInteractive = recoveryPanel != null
        && recoveryPanel.getVisibility() == View.VISIBLE
        && (networkStopped || localOpenFailed
            || (retryButton != null && retryButton.getVisibility() == View.VISIBLE));
    if (!locked && !controls && !recoveryInteractive) {
      if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
        if (first) {
          revealControlsForRemote();
          if (!Ui.isTelevision(this)) togglePause();
        }
        return true;
      }
      if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
        if (down) remoteSeekByDelta(event, -seekStepMs());
        else if (event.getAction() == KeyEvent.ACTION_UP) finishRemoteSeekHold();
        return true;
      }
      if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
        if (down) remoteSeekByDelta(event, seekStepMs());
        else if (event.getAction() == KeyEvent.ACTION_UP) finishRemoteSeekHold();
        return true;
      }
      if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
        if (first) revealControlsForRemote();
        return true;
      }
    }
    return super.dispatchKeyEvent(event);
  }
  @Override
  public boolean onKeyDown(int code, KeyEvent event) {
    if (code == KeyEvent.KEYCODE_MENU) {
      if (!locked && !reopening && playerAvailable())
        menu(top);
      return true;
    }
    return super.onKeyDown(code, event);
  }
  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    if (intent == null || intent.getData() == null) return;
    pendingRelaunchIntent = null;
    Uri incoming = intent.getData();
    boolean sessionAlive = session != null && PlaybackSession.current() == session
        && !session.hasEnded() && !networkStopped && !localOpenFailed;
    if (sessionAlive && session.isNotificationReattach(intent)) {
      // Retain original launch options, URI grants, credentials and result routing.
      // Background queue advancement can change the live item under this activity.
      if (!session.uri.equals(uri) || session.state != state) relaunchSelf(intent);
      return;
    }
    boolean hasOverrides = intent.hasExtra("position") || intent.hasExtra("decoder")
        || intent.hasExtra("decode_mode") || intent.hasExtra("headers")
        || intent.hasExtra("subs") || intent.hasExtra("subs.enable")
        || intent.hasExtra("title") || intent.hasExtra("video_list");
    if (sessionAlive && incoming.equals(uri) && !hasOverrides) {
      setIntent(intent);
      return;
    }
    deliverPlaybackResult("user");
    if (session != null) session.save();
    if (engine instanceof MpvEngine) {
      try { ((MpvEngine) engine).setSubtitleOverlaySurface(null); } catch (Exception ignored) {}
      try { ((MpvEngine) engine).stopPlayback(); } catch (Exception ignored) {}
    }
    if (engine != null) {
      try { engine.setSurface(null); } catch (Exception ignored) {}
    }
    reopening = true;
    restoreGeneration++;
    restoringSession = false;
    stopPlaybackService();
    PlaybackSession.stop();
    session = null;
    engine = null;
    subtitleSelection = null;
    relaunchSelf(intent);
  }
  private boolean validateLaunchUri(Uri candidate) {
    if (candidate == null) return false;
    String scheme = candidate.getScheme();
    if (!NetworkRequest.isAllowedScheme(scheme)) {
      Ui.message(this, "Unsupported URI scheme: " + scheme);
      return false;
    }
    if ("file".equalsIgnoreCase(scheme)) {
      String path = candidate.getPath();
      if (path == null || path.isEmpty()) return false;
      try {
        String canonical = new File(path).getCanonicalPath();
        if (canonical.startsWith("/proc/") || canonical.equals("/proc")
            || canonical.startsWith("/sys/") || canonical.equals("/sys")
            || canonical.startsWith("/dev/") || canonical.equals("/dev")) {
          Ui.message(this, "Restricted system path");
          return false;
        }
        String dataDir = getApplicationInfo().dataDir;
        boolean externalCaller = getCallingPackage() != null && !getPackageName().equals(getCallingPackage());
        if (dataDir != null && !dataDir.isEmpty()) {
          String canonicalData = new File(dataDir).getCanonicalPath();
          if (canonical.startsWith(canonicalData + "/shared_prefs")
              || canonical.startsWith(canonicalData + "/databases")
              || (externalCaller && (canonical.equals(canonicalData) || canonical.startsWith(canonicalData + "/")))) {
            Ui.message(this, "Restricted application path");
            return false;
          }
        }
      } catch (java.io.IOException e) {
        return false;
      }
    }
    return true;
  }
  private ArrayList<String> parseVideoListExtra(Intent intent) {
    ArrayList<String> list = new ArrayList<>();
    if (intent == null) return list;
    Parcelable[] parcelables = intent.getParcelableArrayExtra("video_list");
    if (parcelables != null) {
      for (int i = 0; i < parcelables.length && list.size() < PlaybackContext.MAX_QUEUE_SIZE; i++) {
        if (parcelables[i] instanceof Uri) list.add(parcelables[i].toString());
      }
      return list;
    }
    String[] strings = intent.getStringArrayExtra("video_list");
    if (strings != null) {
      for (int i = 0; i < strings.length && list.size() < PlaybackContext.MAX_QUEUE_SIZE; i++) {
        if (strings[i] != null && !strings[i].isEmpty()) list.add(strings[i]);
      }
    }
    return list;
  }
  private void parseSubtitleExtras(Intent intent) {
    intentSubtitleUris.clear();
    intentEnabledSubtitles.clear();
    explicitSubtitleSelection = false;
    if (intent == null) return;
    final int MAX_INTENT_SUBS = 32;
    Parcelable[] subs = intent.getParcelableArrayExtra("subs");
    if (subs != null) {
      for (int i = 0; i < subs.length && intentSubtitleUris.size() < MAX_INTENT_SUBS; i++) {
        if (subs[i] instanceof Uri && NetworkRequest.isAllowedScheme(((Uri) subs[i]).getScheme()))
          intentSubtitleUris.add((Uri) subs[i]);
      }
    } else {
      String[] subStrs = intent.getStringArrayExtra("subs");
      if (subStrs != null) {
        for (int i = 0; i < subStrs.length && intentSubtitleUris.size() < MAX_INTENT_SUBS; i++) {
          if (subStrs[i] != null && !subStrs[i].isEmpty()) {
            Uri u = Uri.parse(subStrs[i]);
            if (NetworkRequest.isAllowedScheme(u.getScheme())) intentSubtitleUris.add(u);
          }
        }
      }
    }
    Parcelable[] enabled = intent.getParcelableArrayExtra("subs.enable");
    if (enabled != null) {
      explicitSubtitleSelection = true;
      for (int i = 0; i < enabled.length && intentEnabledSubtitles.size() < MAX_INTENT_SUBS; i++) {
        if (enabled[i] instanceof Uri) intentEnabledSubtitles.add((Uri) enabled[i]);
      }
    } else {
      String[] enabledStrs = intent.getStringArrayExtra("subs.enable");
      if (enabledStrs != null) {
        explicitSubtitleSelection = true;
        for (int i = 0; i < enabledStrs.length && intentEnabledSubtitles.size() < MAX_INTENT_SUBS; i++) {
          if (enabledStrs[i] != null && !enabledStrs[i].isEmpty())
            intentEnabledSubtitles.add(Uri.parse(enabledStrs[i]));
        }
      }
    }
  }
  private void enterLockMode() {
    endTemporarySpeed();
    setControlsVisible(false);
    locked = true;
    kidsCornerStage = 0;
    if (lockOverlay != null) root.removeView(lockOverlay);
    lockOverlay = new FrameLayout(this);
    lockOverlay.setClickable(true);
    if (lockMode == 0) {
      TextView unlockBtn = Ui.text(this, "🔒", 22, Color.WHITE);
      unlockBtn.setGravity(Gravity.CENTER);
      unlockBtn.setBackgroundColor(0x88000000);
      unlockBtn.setContentDescription("Unlock screen");
      unlockBtn.setOnClickListener(v -> exitLockMode());
      FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48), Gravity.TOP | Gravity.START);
      lp.setMargins(Ui.dp(this, 16), Ui.dp(this, 16), 0, 0);
      lockOverlay.addView(unlockBtn, lp);
      showHud("Locked. Tap 🔒 or Back to unlock.");
    } else {
      final int[] palette = {0xffff5252, 0xff40c4ff, 0xff69f0ae, 0xffffd740, 0xffe040fb};
      final Random rng = new Random();
      lockOverlay.setOnTouchListener((v, ev) -> {
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
          int w = Math.max(1, v.getWidth()), h = Math.max(1, v.getHeight());
          boolean left = ev.getX() < w * 0.25f, right = ev.getX() > w * 0.75f;
          boolean topCorner = ev.getY() < h * 0.25f, bottomCorner = ev.getY() > h * 0.75f;
          int corner = (topCorner && left) ? 0 : (topCorner && right) ? 1
              : (bottomCorner && right) ? 2 : (bottomCorner && left) ? 3 : -1;
          if (corner == kidsCornerStage) {
            kidsCornerStage++;
            if (kidsCornerStage >= 4) {
              exitLockMode();
              return true;
            }
          } else {
            kidsCornerStage = (corner == 0) ? 1 : 0;
          }
          if (lockMode == 2) {
            final TextView shape = Ui.text(this, new String[]{"★", "●", "▲", "◆", "♥"}[rng.nextInt(5)],
                36, palette[rng.nextInt(palette.length)]);
            int sz = Ui.dp(this, 56);
            FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(sz, sz);
            slp.leftMargin = Math.max(0, (int) ev.getX() - sz / 2);
            slp.topMargin = Math.max(0, (int) ev.getY() - sz / 2);
            shape.setGravity(Gravity.CENTER);
            lockOverlay.addView(shape, slp);
            handler.postDelayed(() -> { if (lockOverlay != null) lockOverlay.removeView(shape); }, 700);
          }
        }
        return true;
      });
      showHud("Touch lock active. Tap 4 corners clockwise or Back to unlock.");
    }
    root.addView(lockOverlay, new FrameLayout.LayoutParams(-1, -1));
  }
  private void exitLockMode() {
    locked = false;
    kidsCornerStage = 0;
    if (lockOverlay != null) {
      root.removeView(lockOverlay);
      lockOverlay = null;
    }
    showHud("Unlocked");
  }
  private void captureScreenshot() {
    if (video == null || video.getWidth() <= 0 || video.getHeight() <= 0) {
      Ui.message(this, "Video frame unavailable");
      return;
    }
    final String name = "mpvTV_" + System.currentTimeMillis() + ".png";
    if (video instanceof TextureView) {
      Bitmap bmp = ((TextureView) video).getBitmap();
      if (bmp == null) { Ui.message(this, "Screenshot unavailable"); return; }
      saveScreenshotBitmap(bmp, name);
    } else if (video instanceof SurfaceView && Build.VERSION.SDK_INT >= 24) {
      int sw = video.getWidth(), sh = video.getHeight();
      if (!BufferPolicy.is64BitProcess() && (sw > 1920 || sh > 1080)) {
        float sc = Math.min(1920f / sw, 1080f / sh);
        sw = Math.max(2, Math.round(sw * sc));
        sh = Math.max(2, Math.round(sh * sc));
      }
      try {
        Bitmap bmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888);
        Api24.pixelCopy((SurfaceView) video, bmp, handler, ok -> {
          if (ok) saveScreenshotBitmap(bmp, name);
          else { bmp.recycle(); Ui.message(this, "Screenshot failed"); }
        });
      } catch (OutOfMemoryError oom) {
        Ui.message(this, "Not enough memory for screenshot");
      }
    } else {
      Ui.message(this, "Screenshot requires Android 7.0+ for SurfaceView");
    }
  }
  private void saveScreenshotBitmap(Bitmap bmp, String name) {
    workers.execute(() -> {
      boolean saved = false;
      try {
        if (Build.VERSION.SDK_INT >= 29) {
          saved = Api29.saveScreenshot(this, bmp, name);
        } else {
          File dir = new File(android.os.Environment.getExternalStoragePublicDirectory(
              android.os.Environment.DIRECTORY_PICTURES), "mpvTV");
          if (!dir.exists()) dir.mkdirs();
          File out = new File(dir, name);
          try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
            saved = bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
          }
          if (saved) android.media.MediaScannerConnection.scanFile(this, new String[]{out.getAbsolutePath()}, new String[]{"image/png"}, null);
        }
      } catch (Exception ignored) { }
      finally { bmp.recycle(); }
      final boolean ok = saved;
      runOnUiThread(() -> { if (!destroyed) showHud(ok ? "Screenshot saved" : "Screenshot failed"); });
    });
  }
  private void queueDialog() {
    List<String> items = session.playbackContext.items();
    if (items.isEmpty()) { Ui.message(this, "Queue is empty"); return; }
    SubtitleRepository repo = new SubtitleRepository(this);
    String[] labels = new String[items.size()];
    String cur = uri.toString();
    for (int i = 0; i < items.size(); i++) {
      String u = items.get(i);
      String label = repo.displayName(Uri.parse(u));
      labels[i] = (cur.equals(u) ? "▶ " : (i + 1) + ". ") + label;
    }
    Ui.showListDialog(new AlertDialog.Builder(this)
        .setTitle("Now playing queue (" + items.size() + ")")
        .setItems(labels, (d, which) -> {
          Uri target = Uri.parse(items.get(which));
          if (!target.equals(uri)) openQueueItem(target);
        })
        .setNeutralButton("Edit", (d, w) -> queueEditDialog())
        .setNegativeButton("Close", null));
  }
  private void queueEditDialog() {
    List<String> items = session.playbackContext.items();
    if (items.isEmpty()) return;
    SubtitleRepository repo = new SubtitleRepository(this);
    String[] labels = new String[items.size()];
    for (int i = 0; i < items.size(); i++) labels[i] = (i + 1) + ". " + repo.displayName(Uri.parse(items.get(i)));
    Ui.showListDialog(new AlertDialog.Builder(this)
        .setTitle("Edit queue item")
        .setItems(labels, (d, idx) -> new AlertDialog.Builder(this)
            .setTitle(labels[idx])
            .setItems(new String[] {"Move up", "Move down", "Remove"}, (d2, act) -> {
              if (act == 0) session.playbackContext.moveItem(idx, idx - 1);
              else if (act == 1) session.playbackContext.moveItem(idx, idx + 1);
              else if (act == 2) session.playbackContext.removeItem(idx);
              queue = new ArrayList<>(session.playbackContext.items());
              session.notifyPlaybackTransition();
              queueDialog();
            })
            .show())
        .setNegativeButton("Close", null));
  }
  private void exitPlayer() {
    handler.removeCallbacks(commitPendingSeek);
    if (playerAvailable()) {
      session.commitSeek();
      // Back must never start the next queue item.
      if (session.takePausedEnd()) session.completed();
    }
    if (session != null) session.save();
    deliverPlaybackResult("user");
    if (!backgrounding) {
      stopPlaybackService();
      PlaybackSession.stopAsync();
      if (uri != null && "127.0.0.1".equals(uri.getHost())) SmbStreamProxy.stopIfMatches(uri.toString());
    }
    finish();
  }
  @Override
  public void onBackPressed() {
    if (locked) {
      exitLockMode();
      return;
    }
    if (networkStopped || localOpenFailed || (networkSource && (!loaded || engine == null || !engine.isReady()))) {
      cancelNetworkPlayback();
      return;
    }
    if (Ui.isTelevision(this) && controls) {
      setControlsVisible(false);
      return;
    }
    if (store.preferences().getBoolean("double_tap_back_key", false)
        && engine != null && engine.isReady() && session != null && !session.hasEnded()) {
      long now = android.os.SystemClock.uptimeMillis();
      if (now - lastBackPressMs > 2000) {
        lastBackPressMs = now;
        showHud("Press Back again to exit");
        return;
      }
    }
    exitPlayer();
  }
  @Override
  protected void onStart() {
    super.onStart();
    activityStarted = true;
    wakeTickSoon();
  }
  private void restoreSessionInPlace() {
    if (restoringSession || destroyed || isFinishing() || reopening || uri == null) return;
    final long myRestoreGen = ++restoreGeneration;
    restoringSession = true;
    loaded = false;
    applied = false;
    surfaceAttached = false;
    surfacePreDetached = false;
    startPositionApplied = false;
    reattaching = false;
    reusedSession = false;
    networkStopped = false;
    localOpenFailed = false;
    networkEnded = false;
    networkPlayback.begin(android.os.SystemClock.elapsedRealtime());
    knownVideoWidth = knownVideoHeight = 0;
    lastDecoderLabel = "";
    lastCacheSpeedBps = 0L;
    lastCacheBufferedBytes = 0L;
    lastBufferText = "";
    lastPlayButtonPlaying = null;
    lastKeepScreenOn = null;
    lastVolumeQueryMs = 0L;
    dvFallbackApplied = false;
    subFallbackApplied = false;
    textTracks.clear();
    cueTracks.clear();
    subtitleDocuments.clear();
    plainSubtitleTracks = Collections.emptyList();
    captionPayload = null;
    if (subtitle != null) subtitle.setText("");
    cachedChapters = Collections.emptyList();
    if (recoveryPanel != null) recoveryPanel.setVisibility(View.VISIBLE);
    if (loadingIndicator != null) loadingIndicator.setVisibility(View.VISIBLE);
    if (retryButton != null) retryButton.setVisibility(View.GONE);
    if (cancelButton != null) cancelButton.setVisibility(networkSource ? View.VISIBLE : View.GONE);
    if (status != null) {
      status.setText("Opening…");
      status.setVisibility(View.VISIBLE);
    }
    final long resumePos = Math.max(0L, state != null ? state.positionMs : lastPlaybackPosition);
    final String activeDecoder = decoder;
    final Uri targetUri = uri;
    final String targetTitle = mediaTitle;
    final String[] headers = lastRequestHeaders != null ? lastRequestHeaders
        : getIntent().getStringArrayExtra("headers");
    final String ua = store.preferences().getString("http_user_agent", "");
    final Context appContext = getApplicationContext();
    new Thread(() -> {
      PlaybackSession obtained = null;
      Throwable error = null;
      try {
        NetworkRequest request = NetworkRequest.create(targetUri.toString(), headers, ua);
        obtained = PlaybackSession.obtain(appContext, targetUri, targetTitle, activeDecoder, request);
        if (headers != null) obtained.setQueueHeaders(headers);
      } catch (Throwable ex) {
        error = ex;
      }
      final PlaybackSession fresh = obtained;
      final Throwable failure = error;
      runOnUiThread(() -> {
        if (myRestoreGen != restoreGeneration || destroyed || isFinishing() || reopening || !activityStarted) {
          if (myRestoreGen == restoreGeneration) restoringSession = false;
          if (fresh != null && PlaybackSession.current() == fresh) PlaybackSession.stopAsync();
          return;
        }
        restoringSession = false;
        if (failure != null || fresh == null) {
          Intent fallback = new Intent(this, PlayerActivity.class)
              .setData(targetUri)
              .putExtra("title", targetTitle)
              .putExtra("decoder", activeDecoder)
              .putExtra("position", resumePos)
              .putStringArrayListExtra("queue", queue)
              .setFlags(getIntent().getFlags()
                  & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION));
          forwardSessionExtras(fallback, false, true);
          relaunchSelf(fallback);
          return;
        }
        boolean wantSurfaceView = fresh.engine instanceof MpvEngine
            && (((MpvEngine) fresh.engine).usesSoftwareRenderer()
                || ((MpvEngine) fresh.engine).usesNativeHardwareSurface());
        boolean haveSurfaceView = video instanceof SurfaceView;
        boolean wantOverlay = fresh.engine instanceof MpvEngine
            && ((MpvEngine) fresh.engine).usesNativeHardwareSurface();
        boolean haveOverlay = subOverlay != null;
        if (wantSurfaceView != haveSurfaceView || wantOverlay != haveOverlay) {
          Intent fallback = new Intent(this, PlayerActivity.class)
              .setData(targetUri)
              .putExtra("title", targetTitle)
              .putExtra("decoder", activeDecoder)
              .putExtra("position", resumePos)
              .putStringArrayListExtra("queue", queue)
              .setFlags(getIntent().getFlags()
                  & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION));
          fresh.playbackContext.apply(fallback, targetUri);
          forwardSessionExtras(fallback, false, true);
          relaunchSelf(fallback);
          return;
        }
        session = fresh;
        session.setActivityAttached(true);
        if (queue != null && !queue.isEmpty()) session.playbackContext.setQueue(queue);
        engine = session.engine;
        state = session.state;
        reattaching = session.canReattach();
        loaded = reattaching;
        if (!reattaching) {
          state.positionMs = resumePos;
          explicitPosition = true;
        }
        lastPlaybackPosition = state.positionMs;
        subtitleSelection = new SubtitleSelection(engine, state);
        controlAutoHide.reset();
        idleDimmer.activity(android.os.SystemClock.uptimeMillis());
        wokeFromIdleDim = false;
        setIdleDimmed(false);
        if (subOverlay != null && subOverlayHolder != null && engine instanceof MpvEngine) {
          Surface overlaySurf = subOverlayHolder.getSurface();
          if (overlaySurf != null && overlaySurf.isValid()) {
            if (!updateSubOverlayFixedSize(subOverlayHolder, subOverlay.getWidth(), subOverlay.getHeight()))
              ((MpvEngine) engine).setSubtitleOverlaySurface(overlaySurf);
          }
        }
        if (softwareHolder != null) {
          if (surfaceValid) {
            Surface live = softwareHolder.getSurface();
            if (live != null && live.isValid()) {
              Rect bounds = softwareHolder.getSurfaceFrame();
              attachSurface(live, bounds.width(), bounds.height());
            }
          }
        } else if (surface != null && surface.isValid() && video != null) {
          attachSurface(surface, video.getWidth(), video.getHeight());
        }
        handler.removeCallbacks(tick);
        handler.post(tick);
      });
    }, "mpvtv-session-restore").start();
  }
  @Override
  public void onResume() {
    super.onResume();
    openingSettings = false;
    lastKeepScreenOn = null;
    lastVolumeQueryMs = 0L;
    if (!reopening && !destroyed && (session == null || PlaybackSession.current() != session) && uri != null) {
      restoreSessionInPlace();
      return;
    }
    if (surfacePreDetached && softwareHolder != null) {
      surfacePreDetached = false;
      Surface live = softwareHolder.getSurface();
      if (live != null && live.isValid()) {
        Rect bounds = softwareHolder.getSurfaceFrame();
        attachSurface(live, bounds.width(), bounds.height());
      }
    }
    activityStarted = true;
    if (session != null) session.setActivityAttached(true);
    controlAutoHide.reset();
    handler.removeCallbacks(tick);
    idleDimmer.activity(android.os.SystemClock.uptimeMillis());
    wokeFromIdleDim = false;
    setIdleDimmed(false);
    if (!destroyed && !reopening && !networkStopped && !localOpenFailed) handler.post(tick);
    if (root != null && engine != null && engine.isReady()) {
      if (session != null) {
        session.audioEffects = AudioEffects.read(store.preferences());
        session.refreshAudioEffects();
      }
      loadChapterMarkers();
      if ("off".equals(store.preferences().getString("display_frame_rate", "seamless")))
        resetDisplayFrameRate(activeSurface());
      else
        applyDisplayFrameRate();
      applySubtitlePlacement();
      applySubtitleSelection();
    }
  }
  @Override
  public void onPause() {
    endTemporarySpeed();
    flushPendingSeek();
    controlAutoHide.reset();
    if (!reopening && ownsSession()) session.save();
    boolean allowBg = allowsBackgroundPlayback();
    if (!reopening && ownsSession() && engine != null && !isChangingConfigurations() && !allowBg) {
      resetDisplayFrameRate(activeSurface());
      session.requestPause();
    }
    super.onPause();
  }
  @Override
  public void onStop() {
    activityStarted = false;
    tickWakeRequested = false;
    restoreGeneration++;
    restoringSession = false;
    handler.removeCallbacks(tick);
    // Android can stop a finishing activity after its replacement has started.
    // Never pause or tear down the new player's service or engine.
    if (!ownsSession()) {
      super.onStop();
      return;
    }
    session.setActivityAttached(false);
    boolean allowBg = allowsBackgroundPlayback();
    if (!reopening && !isChangingConfigurations() && !allowBg) {
      session.save();
      if (state != null && state.positionMs > 0L) lastPlaybackPosition = state.positionMs;
      lastRequestHeaders = session.headersFor(uri);
      session.requestPause();
      stopPlaybackService();
      // A full-screen picker stops the activity before delivering its result.
      // Keep only the paused session for that round trip, never the foreground service.
      if (Ui.isTelevision(this) && pickerRequest == 0) {
        if (engine instanceof MpvEngine) {
          try { ((MpvEngine) engine).setSubtitleOverlaySurface(null); } catch (Exception ignored) {}
        }
        if (engine != null && surfaceAttached && !surfacePreDetached) {
          try { engine.setSurface(null); } catch (Exception ignored) {}
        }
        PlaybackSession.stopAsync();
        session = null;
        engine = null;
        subtitleSelection = null;
        loaded = false;
        applied = false;
        surfaceAttached = false;
      }
    }
    super.onStop();
  }
  @Override
  public void onDestroy() {
    activityStarted = false;
    tickWakeRequested = false;
    destroyed = true;
    restoreGeneration++;
    restoringSession = false;
    if (!reopening) pendingRelaunchIntent = null;
    if (ownsSession() && engine instanceof MpvEngine) {
      try { ((MpvEngine) engine).setSubtitleOverlaySurface(null); } catch (Exception ignored) {}
    }
    if (ownsSession()) session.setActivityAttached(false);
    if (chapterDialog != null) chapterDialog.dismiss();
    if (playerPopup != null) playerPopup.dismiss();
    cancelAutoSync();
    if (subtitleSearchSession != null)
      subtitleSearchSession.cancel();
    handler.removeCallbacksAndMessages(null);
    workers.shutdownNow();
    if (ownsSession()) session.save();
    boolean keepForBg = backgrounding
        || (store.preferences().getBoolean("background_play", false) && ownsSession());
    if (ownsSession() && isFinishing() && !reopening && !keepForBg) {
      stopPlaybackService();
      PlaybackSession.stopAsync();
    }
    if (isFinishing() && !reopening && !backgrounding && !isChangingConfigurations()
        && uri != null && "127.0.0.1".equals(uri.getHost())) {
      PlaybackSession live = PlaybackSession.current();
      boolean ownedByLiveBgSession = live != null && live.matchesUri(uri);
      if (!ownedByLiveBgSession) {
        SmbStreamProxy.stopIfMatches(uri.toString());
      }
    }
    super.onDestroy();
  }
}
