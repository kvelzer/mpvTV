// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.player;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.view.Surface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.json.JSONObject;
import io.github.kvelzer.mpvtv.core.VideoProcessing;

/** Source-built libmpv adapter. Bundled engine provenance is verified at build time. */
public final class MpvEngine implements MediaEngine {
  private static final boolean AVAILABLE;
  static {
    boolean loaded;
    try {
      System.loadLibrary("mpvtv");
      loaded = true;
    } catch (UnsatisfiedLinkError ex) {
      loaded = false;
    }
    AVAILABLE = loaded;
  }
  public static boolean available() {
    return AVAILABLE;
  }
  private final Context context;
  private final SubtitleInput subtitleInput;
  private final io.github.kvelzer.mpvtv.core.BorrowedDescriptorRegistry<ParcelFileDescriptor> descriptors =
      new io.github.kvelzer.mpvtv.core.BorrowedDescriptorRegistry<>();
  private final Map<String, Integer> externalSubtitles = new LinkedHashMap<>();
  private final Map<Integer, String> subtitleNames = new LinkedHashMap<>();
  private final Map<String, String> appliedSubtitleOptions = new java.util.HashMap<>();
  private final ReentrantReadWriteLock lifetime = new ReentrantReadWriteLock(true);
  private volatile long handle;
  private boolean cacheProperties, softwareRendering, nativeHardwareSurface, disableCache;
  private volatile boolean diskCacheActive, diskCacheCapped, isNetworkSession;
  private volatile long diskCacheLimitBytes;
  private volatile int temporaryNetworkBufferMb;
  private volatile int activeRequestedBufferMb = io.github.kvelzer.mpvtv.core.BufferPolicy.DEFAULT_BUFFER_MB;
  private volatile int activeBackBufferPercent = io.github.kvelzer.mpvtv.core.BufferPolicy.DEFAULT_BACK_BUFFER_PERCENT;
  private volatile io.github.kvelzer.mpvtv.core.BufferPolicy.Plan activeBufferPlan;
  private volatile long loadGeneration;
  private volatile long bufferUpdateGeneration;
  private volatile long appliedPlanVersion;
  private final Object cacheControlLock = new Object();
  private final Object pollLock = new Object();
  private final Object observedSyncLock = new Object();
  private final io.github.kvelzer.mpvtv.core.CacheStateTracker cacheTracker =
      new io.github.kvelzer.mpvtv.core.CacheStateTracker();
  private final io.github.kvelzer.mpvtv.core.PlaybackEventState<Track, Chapter> eventState =
      new io.github.kvelzer.mpvtv.core.PlaybackEventState<>();
  private final double[] observedNumsBuf =
      new double[io.github.kvelzer.mpvtv.core.ObservedPlaybackState.NUM_COUNT];
  private final String[] observedStrsBuf =
      new String[io.github.kvelzer.mpvtv.core.ObservedPlaybackState.STR_COUNT];
  private long observedSeq;
  private boolean inspectionDescriptor, inspectionSubrange;
  private volatile PlaybackGate playbackGate;
  public static final class Chapter {
    public final String title;
    public final long startMs, endMs;
    public Chapter(String title, long startMs, long endMs) {
      this.title = title; this.startMs = startMs; this.endMs = endMs;
    }
  }
  private int appliedDeinterlacer;
  private boolean initialized;
  private final String decodeMode;
  public MpvEngine(Context context, String mode) {
    if (!AVAILABLE)
      throw new IllegalStateException("Source-built software decoder unavailable in this build");
    this.context = context.getApplicationContext();
    subtitleInput = new SubtitleInput(this.context);
    decodeMode = mode;
    handle = nativeCreate();
    if (handle == 0)
      throw new IllegalStateException("Could not create playback engine");
  }
  /** Read local/container hints with a private paused client; no Surface, audio or MediaSession. */
  public static io.github.kvelzer.mpvtv.core.MediaItem readMetadata(Context context,io.github.kvelzer.mpvtv.core.MediaItem item,
      io.github.kvelzer.mpvtv.core.MetadataRepository.CancelCheck cancel)throws Exception {
    String scheme=item.uri.getScheme();
    if(!AVAILABLE||cancel.cancelled()||!("file".equals(scheme)||"content".equals(scheme)))return null;
    MpvEngine engine=new MpvEngine(context,"SW");
    try{
      engine.disableNetworkCache();
      String[][] options={{"vo","null"},{"ao","null"},{"vid","no"},{"audio","no"},{"sid","no"},
          {"sub-auto","no"},{"hwdec","no"},{"pause","yes"},{"cache","no"},
          {"access-references","no"},{"network-timeout","2"},
          {"demuxer-lavf-o","protocol_whitelist=file"}};
      for(String[] option:options)if(engine.nativeSet(engine.handle,option[0],option[1])<0)return null;
      int initialized=engine.nativeInitialize(engine.handle,null,false,false);
      if(initialized<0)return null;engine.initialized=true;
      if(cancel.cancelled())return null;engine.open(item.uri);
      long end=android.os.SystemClock.elapsedRealtime()+3000;
      while(!cancel.cancelled()&&android.os.SystemClock.elapsedRealtime()<end){
        String event=engine.pollEvent();
        if(event!=null&&event.startsWith("error:"))return null;
        if(engine.isReady()){
          int count=(int)Math.min(1024,Math.max(0,engine.number("track-list/count"))),chosen=-1;
          for(int i=0;i<count&&!cancel.cancelled();i++){
            String prefix="track-list/"+i+"/";
            if(!"video".equals(engine.get(prefix+"type"))||"yes".equals(engine.get(prefix+"albumart"))||"yes".equals(engine.get(prefix+"image")))continue;
            if(chosen<0)chosen=i;
            if("yes".equals(engine.get(prefix+"selected"))){chosen=i;break;}
          }
          String prefix="track-list/"+chosen+"/";
          int width=chosen<0?0:(int)Math.min(Integer.MAX_VALUE,Math.max(0,engine.number(prefix+"demux-w")));
          int height=chosen<0?0:(int)Math.min(Integer.MAX_VALUE,Math.max(0,engine.number(prefix+"demux-h")));
          float rate=chosen<0?0:(float)Math.max(0,engine.number(prefix+"demux-fps"));
          long duration=(long)Math.min(Long.MAX_VALUE,Math.max(0,engine.number("duration")*1000));
          if(cancel.cancelled())return null;
          return new io.github.kvelzer.mpvtv.core.MediaItem(item.uri,item.name,item.mimeType,item.parent,item.size,item.modifiedMs,duration,width,height,rate,item.file);
        }
        android.os.SystemClock.sleep(10);
      }
      return null;
    }finally{engine.release();}
  }
  /** Isolated local inspection: null outputs/no focus; fence survives uncertain teardown. */
  public static io.github.kvelzer.mpvtv.core.MediaDetails readDetails(Context context, Uri uri,
      io.github.kvelzer.mpvtv.core.MediaDetails.CancelCheck cancel) throws Exception {
    java.io.File file="file".equals(uri.getScheme()) && uri.getPath()!=null ? new java.io.File(uri.getPath()) : null;
    return readDetails(context,uri,file,cancel);
  }
  /** A supplied scan path is only a candidate alias; the opened descriptor must prove it. */
  public static io.github.kvelzer.mpvtv.core.MediaDetails readDetails(Context context, Uri uri, java.io.File suppliedFile,
      io.github.kvelzer.mpvtv.core.MediaDetails.CancelCheck cancel) throws Exception {
    if (!AVAILABLE || cancel.cancelled() || !("file".equals(uri.getScheme()) || "content".equals(uri.getScheme())))
      return io.github.kvelzer.mpvtv.core.MediaDetails.unavailable();
    io.github.kvelzer.mpvtv.core.DirectoryMutationGuard.SessionLease lease =
        io.github.kvelzer.mpvtv.core.DirectoryMutationGuard.acquireSession(context);
    MpvEngine engine = null;
    java.io.FileDescriptor upper = null;
    try {
      engine = new MpvEngine(context, "SW");
      engine.disableNetworkCache();
      engine.inspectionDescriptor = true;
      // Select audio before demuxing: a pipe cannot rewind to a track enabled later.
      // Disable video decoding so inspecting large 4K HEVC files never decodes frames on CPU.
      String[][] options = {{"vo", "null"}, {"ao", "null"}, {"vid", "no"}, {"audio", "auto"}, {"sid", "no"},
          {"sub-auto", "no"}, {"hwdec", "no"}, {"pause", "yes"}, {"keep-open", "yes"}, {"cache", "no"}, {"access-references", "no"},
          {"network-timeout", "2"}, {"demuxer-lavf-o", "protocol_whitelist=file"}};
      for (String[] option : options)
        if (engine.nativeSet(engine.handle, option[0], option[1]) < 0) throw new java.io.IOException("Cannot initialize metadata inspection");
      if (cancel.cancelled()) return io.github.kvelzer.mpvtv.core.MediaDetails.unavailable();
      if (engine.nativeInitialize(engine.handle, null, false, false) < 0) throw new java.io.IOException("Metadata inspection unavailable");
      engine.initialized = true;
      if("content".equals(uri.getScheme())) upper=inspectionAnchor(suppliedFile);
      engine.open(uri);
      io.github.kvelzer.mpvtv.core.MediaDetails.FileInfo before=engine.inspectionFile(suppliedFile);
      long end = android.os.SystemClock.elapsedRealtime() + 3000;
      while (!cancel.cancelled() && android.os.SystemClock.elapsedRealtime() < end) {
        String event = engine.pollEvent();
        if (event != null && event.startsWith("error:")) return engine.inspectionResult(io.github.kvelzer.mpvtv.core.MediaDetails.unavailable(),suppliedFile,before);
        if (engine.isReady()) {
          engine.inspectAudioTracks(cancel);
          return engine.inspectionResult(io.github.kvelzer.mpvtv.core.MediaDetails.read(engine::get, cancel),suppliedFile,before);
        }
        android.os.SystemClock.sleep(10);
      }
      return engine.inspectionResult(io.github.kvelzer.mpvtv.core.MediaDetails.unavailable(),suppliedFile,before);
    } finally {
      // Deliberately sequential: a failed native close must not release its fence.
      if (engine != null) engine.release();
      if (upper != null) android.system.Os.close(upper);
      lease.close();
    }
  }
  /** Hold the upper view while the provider opens its alias; never translate identity. */
  private static java.io.FileDescriptor inspectionAnchor(java.io.File supplied) throws android.system.ErrnoException {
    if(supplied==null)return null;
    java.io.FileDescriptor fd=null;boolean retained=false;
    try {
      java.io.File file=supplied.getCanonicalFile();
      fd=android.system.Os.open(file.getPath(),android.system.OsConstants.O_RDONLY|android.system.OsConstants.O_NOFOLLOW
          |android.system.OsConstants.O_NONBLOCK|oCloexec(),0);
      if(!android.system.OsConstants.S_ISREG(android.system.Os.fstat(fd).st_mode))return null;
      retained=true;return fd;
    } catch(java.io.IOException|android.system.ErrnoException unavailable) { return null; }
    finally { if(!retained && fd!=null)android.system.Os.close(fd); }
  }
  private io.github.kvelzer.mpvtv.core.MediaDetails inspectionResult(io.github.kvelzer.mpvtv.core.MediaDetails details,java.io.File supplied,
      io.github.kvelzer.mpvtv.core.MediaDetails.FileInfo before) {
    io.github.kvelzer.mpvtv.core.MediaDetails.FileInfo after=inspectionFile(supplied);
    return details.withFileInfo(before!=null && before.sameObservation(after) ? after : null);
  }
  private io.github.kvelzer.mpvtv.core.MediaDetails.FileInfo inspectionFile(java.io.File supplied) {
    ParcelFileDescriptor sole = descriptors.soleActive();
    if(supplied==null || inspectionSubrange || sole==null)return null;
    try {
      java.io.File file=supplied.getCanonicalFile();
      android.system.StructStat path=android.system.Os.stat(file.getPath());
      android.system.StructStat fd=android.system.Os.fstat(sole.getFileDescriptor());
      if(!android.system.OsConstants.S_ISREG(path.st_mode) || !android.system.OsConstants.S_ISREG(fd.st_mode)
          || path.st_dev!=fd.st_dev || path.st_ino!=fd.st_ino || path.st_size!=fd.st_size || path.st_mtime!=fd.st_mtime)return null;
      long modified=fd.st_mtime>0 ? Math.min(Long.MAX_VALUE/1000,fd.st_mtime)*1000 : 0;
      return new io.github.kvelzer.mpvtv.core.MediaDetails.FileInfo(file.getPath(),fd.st_size,modified,fd.st_dev,fd.st_ino);
    } catch(Exception unavailable) { return null; }
  }
  /** Demux hints omit AAC profiles/layouts until its actual decoder reads a frame. */
  private void inspectAudioTracks(io.github.kvelzer.mpvtv.core.MediaDetails.CancelCheck cancel) {
    int count = (int)Math.min(io.github.kvelzer.mpvtv.core.MediaDetails.MAX_STREAMS, Math.max(0,number("track-list/count")));
    long end = android.os.SystemClock.elapsedRealtime() + 1500;
    boolean seekable = "yes".equals(get("seekable"));
    boolean inspectedAudio = false;
    for (int i=0; i<count && !cancel.cancelled() && android.os.SystemClock.elapsedRealtime()<end; i++) {
      String prefix = "track-list/" + i + "/";
      if (!"audio".equals(get(prefix + "type"))) continue;
      // Skip decoding when the demuxer already supplied codec description and channel layout.
      String existingDesc = get(prefix + "codec-desc");
      String existingChannels = get(prefix + "demux-channels");
      if (existingDesc != null && existingChannels != null && !existingChannels.startsWith("unknown"))
        continue;
      String id = get(prefix + "id");
      if (id == null || nativeSet(handle,"aid",id)<0) continue;
      if (inspectedAudio && seekable && get(prefix + "codec-profile") == null)
        nativeCommand(handle,new String[] {"seek","0","absolute+keyframes"});
      inspectedAudio = true;
      // This private client has ao=null, vo=null, vid=no; no video decode, AudioTrack, or Surface is created.
      set("pause","no");
      long trackEnd = Math.min(end,android.os.SystemClock.elapsedRealtime()+300);
      while (!cancel.cancelled() && android.os.SystemClock.elapsedRealtime()<trackEnd) {
        String event = pollEvent();
        if (event != null && event.startsWith("error:")) break;
        if (get(prefix+"codec-desc")!=null && get(prefix+"codec-profile")!=null
            && !String.valueOf(get(prefix+"demux-channels")).startsWith("unknown")) break;
        android.os.SystemClock.sleep(10);
      }
      set("pause","yes");
    }
    set("aid","no");
    set("pause","yes");
  }
  private native long nativeCreate();
  private native long nativeSetRegion(long handle,int fd,long start,long length);
  private native int nativeInitialize(long handle, Surface surface, boolean notifications, boolean software);
  private native int nativeCommand(long handle, String[] command);
  private native int nativeSet(long handle, String name, String value);
  private native String nativeGet(long handle, String name);
  private native String nativeGetCached(long handle, String name);
  private native int nativeSurface(long handle, Surface surface);
  private native void nativeSubtitleSurface(Surface surface);
  private native void nativeSubtitleVideoRect(int left, int top, int right, int bottom, int rootW, int rootH);
  private native long nativeGetCacheForwardBytes(long handle);
  private native long nativeSyncObserved(long handle, long lastSeq, double[] outNums, String[] outStrings);
  private native double[] nativeReadCacheState(long handle);
  private native String nativePoll(long handle);
  private native void nativeDestroy(long handle);
  private static int oCloexec() {
    return android.os.Build.VERSION.SDK_INT >= 27 ? Api27.oCloexec() : 0;
  }
  private static final class Api27 {
    static int oCloexec() { return android.system.OsConstants.O_CLOEXEC; }
  }
  private static final class Api23Audio {
    static String supportedSpdifCodecs(Context context) {
      android.media.AudioManager am =
          (android.media.AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
      if (am == null) return "";
      android.media.AudioDeviceInfo[] devices =
          am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS);
      if (devices == null) return "";
      java.util.LinkedHashSet<String> codecs = new java.util.LinkedHashSet<>();
      for (android.media.AudioDeviceInfo dev : devices) {
        int type = dev.getType();
        if (type != android.media.AudioDeviceInfo.TYPE_HDMI
            && type != android.media.AudioDeviceInfo.TYPE_HDMI_ARC
            && type != android.media.AudioDeviceInfo.TYPE_LINE_DIGITAL
            && type != 29) // TYPE_HDMI_EARC (API 31)
          continue;
        int[] encs = dev.getEncodings();
        if (encs == null) continue;
        for (int enc : encs) {
          if (enc == android.media.AudioFormat.ENCODING_AC3) codecs.add("ac3");
          else if (enc == android.media.AudioFormat.ENCODING_E_AC3 || enc == 18) codecs.add("eac3");
          else if (enc == android.media.AudioFormat.ENCODING_DTS) codecs.add("dts");
          else if (enc == android.media.AudioFormat.ENCODING_DTS_HD) codecs.add("dts-hd");
          else if (enc == android.media.AudioFormat.ENCODING_DOLBY_TRUEHD) codecs.add("truehd");
        }
      }
      if (codecs.isEmpty()) return "";
      StringBuilder sb = new StringBuilder();
      for (String c : codecs) {
        if (sb.length() > 0) sb.append(',');
        sb.append(c);
      }
      return sb.toString();
    }
  }
  private static String probeSpdifCodecs(Context context) {
    if (android.os.Build.VERSION.SDK_INT < 23) return "";
    return Api23Audio.supportedSpdifCodecs(context);
  }
  private static boolean isObservedWriteKey(String name) {
    return "pause".equals(name) || "aid".equals(name) || "vid".equals(name)
        || "sid".equals(name) || "secondary-sid".equals(name)
        || "sub-text".equals(name) || "secondary-sub-text".equals(name);
  }
  private void syncObserved() {
    synchronized (observedSyncLock) {
      if (eventState.isReleased()) return;
      long epochBefore = eventState.epoch();
      long newSeq;
      lifetime.readLock().lock();
      try {
        if (handle == 0) return;
        newSeq = nativeSyncObserved(handle, observedSeq, observedNumsBuf, observedStrsBuf);
      } finally {
        lifetime.readLock().unlock();
      }
      if (newSeq != observedSeq) {
        io.github.kvelzer.mpvtv.core.ObservedPlaybackState next =
            io.github.kvelzer.mpvtv.core.ObservedPlaybackState.fromBuffers(observedNumsBuf, observedStrsBuf);
        if (eventState.publishObserved(epochBefore, next)) {
          observedSeq = newSeq;
        }
      }
    }
  }
  /** Drain bounded stale events from libmpv after stop() while caller holds pollLock. */
  private void drainStaleEventsLocked() {
    if (!initialized) return;
    lifetime.readLock().lock();
    try {
      if (handle == 0) return;
      for (int i = 0; i < 16; i++) {
        if (nativePoll(handle) == null) break;
      }
    } finally {
      lifetime.readLock().unlock();
    }
  }
  private synchronized void set(String name, String value) {
    if (handle != 0) {
      if (nativeSet(handle, name, value) >= 0) {
        if (appliedSubtitleOptions.containsKey(name))
          appliedSubtitleOptions.put(name, value);
        if (cacheProperties && isObservedWriteKey(name))
          syncObserved();
      }
    }
  }
  private synchronized boolean setChecked(String name, String value) {
    if (handle == 0 || name == null || value == null) return false;
    if (nativeSet(handle, name, value) >= 0) {
      if (appliedSubtitleOptions.containsKey(name))
        appliedSubtitleOptions.put(name, value);
      if (cacheProperties && isObservedWriteKey(name))
        syncObserved();
      return true;
    }
    return false;
  }
  /** Apply a subtitle option only when its value changes on this engine instance. */
  public synchronized void setSubtitleOption(String name, String value) {
    if (handle == 0 || name == null || value == null)
      return;
    if (value.equals(appliedSubtitleOptions.get(name)))
      return;
    if (nativeSet(handle, name, value) >= 0)
      appliedSubtitleOptions.put(name, value);
  }
  /** UI reads notification snapshots; diagnostics and component probes retain direct reads. */
  public synchronized void enablePropertyCache() {
    if (initialized && !cacheProperties) throw new IllegalStateException("Enable notifications before initialization");
    cacheProperties = true;
  }
  /** CPU output; caller supplies an independently composited SurfaceView window. */
  public synchronized void enableSoftwareRenderer() {
    if (initialized) throw new IllegalStateException("Choose renderer before initialization");
    softwareRendering = true;
  }
  public String softwareRendererStats() { return get("mpvtv-render-stats"); }
  /** Decoded input channels, before effect graphs or output downmixing. */
  public int audioChannelCount() {
    try { return Math.max(0, Integer.parseInt(get("audio-params/channel-count"))); }
    catch (Exception ignored) { return 0; }
  }
  public synchronized boolean usesSoftwareRenderer() { return softwareRendering; }
  /** Skip demuxer cache/disk-cache allocation for short-lived thumbnail extraction. */
  public synchronized void disableNetworkCache() {
    if (initialized) throw new IllegalStateException("Choose cache mode before initialization");
    disableCache = true;
  }
  /** Zero-copy MediaCodec -> SurfaceView HDR passthrough for HW mode on physical phones. */
  public synchronized void enableNativeHardwareSurface() {
    if (initialized) throw new IllegalStateException("Choose renderer before initialization");
    nativeHardwareSurface = true;
  }
  public synchronized boolean usesNativeHardwareSurface() { return nativeHardwareSurface; }
  public synchronized boolean isUsingMediaCodecEmbed() {
    return nativeHardwareSurface && initialized && "mediacodec_embed".equals(get("current-vo"));
  }
  /** Resolve the active decoder mode ("HW", "HW (GPU)", or "SW") for Auto display, or null before video starts. */
  public static String resolveActiveDecoderMode(String hwdecCurrent, String currentVo, boolean hasVideo) {
    if (!hasVideo) return null;
    if (hwdecCurrent != null && !hwdecCurrent.isEmpty() && !"no".equals(hwdecCurrent)) {
      if ("mediacodec".equals(hwdecCurrent) || "mediacodec_embed".equals(currentVo))
        return "HW";
      return "HW (GPU)";
    }
    return "SW";
  }
  public String activeDecoderMode() {
    if (!isReady()) return null;
    return resolveActiveDecoderMode(get("hwdec-current"), get("current-vo"), width() > 0 && height() > 0);
  }
  public boolean isHdrVideo() {
    String trc = get("video-params/gamma");
    return "pq".equals(trc) || "hlg".equals(trc);
  }
  public void setSubtitleOverlaySurface(Surface surface) {
    if (AVAILABLE) nativeSubtitleSurface(surface);
  }
  public void setSubtitleVideoRect(int left, int top, int right, int bottom, int rootW, int rootH) {
    if (AVAILABLE) nativeSubtitleVideoRect(left, top, right, bottom, rootW, rootH);
  }
  public boolean isDolbyVisionStream() {
    if ("dolbyvision".equals(get("video-params/colormatrix"))) return true;
    return dolbyVisionProfile() > 0;
  }
  private int dolbyVisionProfile() {
    int profile = (int) Math.round(directNumber("current-tracks/video/dolby-vision-profile"));
    if (profile > 0) return profile;
    int count = (int) Math.min(64, Math.max(0, directNumber("track-list/count")));
    for (int i = 0; i < count; i++) {
      String p = "track-list/" + i + "/";
      if ("video".equals(get(p + "type")) && "yes".equals(get(p + "selected"))) {
        profile = (int) Math.round(directNumber(p + "dolby-vision-profile"));
        if (profile > 0) return profile;
      }
    }
    return 0;
  }
  /** True only for Dolby Vision Profile 5 (IPTPQc2 without HDR10 base layer). */
  public boolean isDolbyVisionProfile5() {
    return dolbyVisionProfile() == 5;
  }
  public float videoFrameRate() {
    double fps = directNumber("container-fps");
    if (fps <= 0 || fps > 240) fps = directNumber("estimated-vf-fps");
    return (fps > 1 && fps <= 240) ? (float) fps : 0f;
  }
  public static boolean isGraphicalSubtitleCodec(String codec) {
    if (codec == null) return false;
    String low = codec.toLowerCase(java.util.Locale.US);
    return low.contains("ass") || low.contains("ssa") || low.contains("pgs")
        || low.contains("dvd_subtitle") || low.contains("vobsub")
        || low.contains("dvb_subtitle") || low.contains("dvbsub") || low.contains("xsub");
  }
  public boolean hasGraphicalSubtitleSelected() {
    int count = (int) Math.min(256, Math.max(0, directNumber("track-list/count")));
    for (int i = 0; i < count; i++) {
      String p = "track-list/" + i + "/";
      if (!"sub".equals(get(p + "type")) || !"yes".equals(get(p + "selected"))) continue;
      if (isGraphicalSubtitleCodec(get(p + "codec")))
        return true;
    }
    return false;
  }
  private String cached(String name) {
    lifetime.readLock().lock();
    try { return handle == 0 ? null : nativeGetCached(handle, name); }
    finally { lifetime.readLock().unlock(); }
  }
  private String displayProperty(String name) { return cacheProperties ? cached(name) : get(name); }
  public void setOption(String name, String value) {
    set(name, value);
  }
  /** Update the whole chain atomically; restore the accepted chain on rejection. */
  public synchronized boolean setAudioFilters(String filters) {
    if (handle == 0 || !initialized) return false;
    String previous = get("af");
    int result = nativeCommand(handle, new String[] {"af", "set", filters});
    if (result >= 0) return true;
    if (previous != null) nativeCommand(handle, new String[] {"af", "set", previous});
    return false;
  }
  public boolean canDeinterlace() {
    if (!eventState.isReady() || !"SW".equals(decodeMode)) return false;
    for (Track track : tracks()) if ("video".equals(track.type)) return true;
    return false;
  }
  /** Own only a labelled filter; mpv restores the old chain on configured-video rejection. */
  public synchronized boolean setVideoProcessing(int processing) {
    int algorithm = VideoProcessing.algorithm(processing);
    if (!canDeinterlace()) return algorithm == VideoProcessing.NONE;
    if (algorithm == appliedDeinterlacer) return true;
    int result = nativeCommand(handle, algorithm == VideoProcessing.NONE
        ? new String[]{"vf", "remove", "@mpvtv_deinterlace"}
        : new String[]{"vf", "add", VideoProcessing.filter(processing)});
    if (result < 0) return false;
    appliedDeinterlacer = algorithm;
    return true;
  }
  public void resizeSurface(int width, int height) {
    if (!softwareRendering && width > 0 && height > 0)
      set("android-surface-size", width + "x" + height);
  }
  /** On-demand detailed stream & decoder stats for Properties / Stats for Nerds (never called on tick). */
  public String streamInfo(boolean isNetwork) {
    if (!isReady()) return "Stream not ready";
    StringBuilder sb = new StringBuilder();
    String vCodec = get("video-codec");
    int vw = width(), vh = height();
    float fps = videoFrameRate();
    String pixfmt = get("video-params/pixelformat");
    String gamma = get("video-params/gamma");
    int dvProf = dolbyVisionProfile();
    String hdrTag = dvProf > 0 ? ("Dolby Vision Profile " + dvProf)
        : "pq".equals(gamma) ? "HDR10 (PQ)"
        : "hlg".equals(gamma) ? "HLG"
        : "SDR";
    double vBitrate = directNumber("video-bitrate");
    long dropDec = directLong("decoder-frame-drop-count");
    long dropVo = directLong("frame-drop-count");
    String hwdec = get("hwdec-current");
    String vo = get("current-vo");
    sb.append("Video: ");
    if (vCodec != null && !vCodec.isEmpty()) sb.append(vCodec);
    else sb.append("unknown");
    if (vw > 0 && vh > 0) sb.append(" · ").append(vw).append("×").append(vh);
    if (fps > 0f) sb.append(String.format(java.util.Locale.US, " · %.3f fps", fps));
    sb.append("\nDynamic range: ").append(hdrTag);
    if (pixfmt != null && !pixfmt.isEmpty()) sb.append(" (").append(pixfmt).append(")");
    if (vBitrate > 0) sb.append(String.format(java.util.Locale.US, "\nVideo bitrate: %.2f Mbps", vBitrate / 1_000_000.0));
    sb.append("\nVideo output: ").append(vo == null || vo.isEmpty() ? "-" : vo)
        .append(" · hwdec: ").append(hwdec == null || hwdec.isEmpty() ? "no" : hwdec);
    sb.append("\nDropped frames: ").append(dropVo).append(" (vo) / ").append(dropDec).append(" (decoder)");

    String aCodec = get("audio-codec-name");
    String aCh = get("audio-params/hr-channels");
    if (aCh == null || aCh.isEmpty()) aCh = get("audio-params/channel-count");
    String aRate = get("audio-params/samplerate");
    String aOutFmt = get("audio-out-params/format");
    double aBitrate = directNumber("audio-bitrate");
    sb.append("\nAudio: ").append(aCodec == null || aCodec.isEmpty() ? "none" : aCodec);
    if (aCh != null && !aCh.isEmpty()) sb.append(" · ").append(aCh);
    if (aRate != null && !aRate.isEmpty()) sb.append(" · ").append(aRate).append(" Hz");
    if (aBitrate > 0) sb.append(String.format(java.util.Locale.US, " · %.0f kbps", aBitrate / 1000.0));
    if (aOutFmt != null && !aOutFmt.isEmpty()) {
      boolean spdif = aOutFmt.toLowerCase(java.util.Locale.US).startsWith("spdif");
      sb.append("\nAudio output: ").append(spdif ? "HDMI Passthrough (" + aOutFmt + ")" : "PCM (" + aOutFmt + ")");
    }
    if (isNetwork) {
      sb.append("\nBuffer policy: ").append(activeBufferSummary());
      long bytes = refreshCacheState();
      long aheadMs = cacheDurationMs();
      long speed = cacheSpeedBytesPerSec();
      sb.append("\nCache: +").append(aheadMs / 1000L).append("s");
      if (bytes > 0) {
        sb.append(String.format(java.util.Locale.US, " · %.1f MB", bytes / (1024.0 * 1024.0)));
        if (hasDiskCacheBytes()) sb.append(" (disk)");
      }
      if (speed > 0) {
        sb.append(String.format(java.util.Locale.US, " · %.2f MB/s", speed / (1024.0 * 1024.0)));
      }
    }
    return sb.toString();
  }
  public String diagnostics() {
    JSONObject result = new JSONObject();
    String[] properties = {"mpv-version", "hwdec-current", "video-codec", "audio-codec-name",
        "audio-params/samplerate", "audio-out-params/samplerate", "audio-pts", "aid", "vid",
        "vf", "estimated-vf-fps", "video-frame-info/interlaced", "speed", "audio-delay", "secondary-sub-text", "time-pos", "video-pts", "duration", "pause",
        "sid", "secondary-sid", "sub-text", "sub-start", "sub-end", "sub-visibility", "sub-pos",
        "secondary-sub-pos",
        "sub-delay", "sub-speed", "sub-font", "track-list/count", "eof-reached", "mpvtv-clock-stats",
        "demuxer-max-bytes", "demuxer-max-back-bytes", "cache-on-disk"};
    for (String name : properties) try {
        result.put(name, get(name));
      } catch (Exception ignored) {
      }
    return result.toString();
  }
  public String currentSubtitleText() {
    if (cacheProperties) return eventState.observed().currentSubtitleText();
    String primary = get("sub-text"), secondary = get("secondary-sub-text");
    if (primary == null)
      primary = "";
    return secondary == null || secondary.isEmpty() ? primary
        : primary.isEmpty()                         ? secondary
                                                    : primary + "\n" + secondary;
  }
  private String get(String name) {
    lifetime.readLock().lock();
    try { return handle == 0 ? null : nativeGet(handle, name); }
    finally { lifetime.readLock().unlock(); }
  }
  private synchronized int command(String... args) {
    if (handle != 0) {
      int result = nativeCommand(handle, args);
      if (result < 0)
        eventState.setStatus("Playback command failed (" + result + ")");
      return result;
    }
    return -1;
  }
  private static int readIntPref(android.content.SharedPreferences prefs, String key, int fallback) {
    Object raw = prefs.getAll().get(key);
    if (raw instanceof Number) return ((Number) raw).intValue();
    if (raw instanceof String) {
      try { return Integer.parseInt(((String) raw).trim()); } catch (NumberFormatException ignored) {}
    }
    return fallback;
  }
  private static int configuredNetworkBufferMb(Context context) {
    android.content.SharedPreferences prefs =
        context.getSharedPreferences("player-preferences", Context.MODE_PRIVATE);
    int mb = readIntPref(prefs, "network_buffer_mb", io.github.kvelzer.mpvtv.core.BufferPolicy.DEFAULT_BUFFER_MB);
    return Math.max(io.github.kvelzer.mpvtv.core.BufferPolicy.MIN_BUFFER_MB,
        Math.min(io.github.kvelzer.mpvtv.core.BufferPolicy.MAX_BUFFER_MB, mb));
  }
  private static int configuredBackBufferPercent(Context context) {
    android.content.SharedPreferences prefs =
        context.getSharedPreferences("player-preferences", Context.MODE_PRIVATE);
    int pct = readIntPref(prefs, "network_back_buffer_percent",
        io.github.kvelzer.mpvtv.core.BufferPolicy.DEFAULT_BACK_BUFFER_PERCENT);
    return io.github.kvelzer.mpvtv.core.BufferPolicy.clampBackPercent(pct);
  }
  public int configuredNetworkBufferMb() { return configuredNetworkBufferMb(context); }
  public int temporaryNetworkBufferMb() { return temporaryNetworkBufferMb; }
  public int activeNetworkBufferMb() {
    int temp = temporaryNetworkBufferMb;
    return temp > 0 ? temp : configuredNetworkBufferMb(context);
  }
  public int activeBackBufferPercent() { return activeBackBufferPercent; }
  public long loadGeneration() { return loadGeneration; }
  public void clearTemporaryNetworkBuffer() {
    synchronized (cacheControlLock) {
      temporaryNetworkBufferMb = 0;
      bufferUpdateGeneration++;
    }
  }
  public String activeBufferSummary() {
    io.github.kvelzer.mpvtv.core.BufferPolicy.Plan plan = activeBufferPlan;
    int req = activeRequestedBufferMb > 0 ? activeRequestedBufferMb : activeNetworkBufferMb();
    int pct = activeBackBufferPercent;
    String tag = temporaryNetworkBufferMb > 0 ? "temp" : "default";
    String reqLabel = req >= 1024 ? String.format(java.util.Locale.US, "%.0f GB", req / 1024.0) : (req + " MB");
    if (plan == null) return reqLabel + " (" + tag + " · " + pct + "% back)";
    if (plan.cacheOnDisk) {
      long limMb = Math.max(1L, diskCacheLimitBytes / (1024L * 1024L));
      String limLabel = limMb >= 1024 ? String.format(java.util.Locale.US, "%.1f GB", limMb / 1024.0) : (limMb + " MB");
      String capSuffix = diskCacheCapped ? ", cap reached" : "";
      return limLabel + " disk (" + tag + " · " + plan.forwardMb + "+" + plan.backMb + " MB RAM" + capSuffix + ")";
    }
    int totalRam = plan.totalRamMb();
    String clamped = totalRam < req ? " (clamped from " + reqLabel + ")" : "";
    return totalRam + " MB RAM (" + tag + " · " + plan.forwardMb + " ahead / " + plan.backMb + " back" + clamped + ")";
  }
  public static final class BufferApplyResult {
    public final boolean applied;
    public final boolean stale;
    public final boolean diskToRamRetained;
    public final String summary;
    BufferApplyResult(boolean applied, boolean stale, boolean diskToRamRetained, String summary) {
      this.applied = applied;
      this.stale = stale;
      this.diskToRamRetained = diskToRamRetained;
      this.summary = summary;
    }
  }
  private static final class ResourceProbe {
    final long totalRamMb, availRamMb, usableDiskBytes;
    final boolean lowRam;
    ResourceProbe(long totalRamMb, long availRamMb, long usableDiskBytes, boolean lowRam) {
      this.totalRamMb = totalRamMb;
      this.availRamMb = availRamMb;
      this.usableDiskBytes = usableDiskBytes;
      this.lowRam = lowRam;
    }
    long usableDiskMb() { return usableDiskBytes / (1024L * 1024L); }
  }
  private ResourceProbe probeResources() {
    android.app.ActivityManager am =
        (android.app.ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
    long totalRamMb = 0L, availRamMb = 0L;
    boolean lowRam = false;
    if (am != null) {
      android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
      am.getMemoryInfo(mi);
      totalRamMb = Math.max(0L, mi.totalMem / (1024L * 1024L));
      availRamMb = Math.max(0L, mi.availMem / (1024L * 1024L));
      lowRam = am.isLowRamDevice();
    }
    java.io.File cacheDir = new java.io.File(context.getCacheDir(), "mpv-cache");
    long usableBytes = cacheDir.getParentFile() != null
        ? Math.max(0L, cacheDir.getParentFile().getUsableSpace())
        : Math.max(0L, context.getCacheDir().getUsableSpace());
    return new ResourceProbe(totalRamMb, availRamMb, usableBytes, lowRam);
  }
  private void startDiskMonitor() {
    synchronized (cacheControlLock) {
      if (!diskCacheActive || diskCacheCapped || handle == 0) return;
      final long monitorLoadGen = loadGeneration;
      final long monitorPlanVer = appliedPlanVersion;
      cacheTracker.startPeriodic(4000L, new io.github.kvelzer.mpvtv.core.CacheStateTracker.PeriodicCallback() {
        @Override public boolean onTick() {
          synchronized (cacheControlLock) {
            if (handle == 0 || !diskCacheActive || diskCacheCapped
                || monitorLoadGen != loadGeneration || monitorPlanVer != appliedPlanVersion) {
              return false;
            }
          }
          if (isReady()) refreshCacheState();
          synchronized (cacheControlLock) {
            return handle != 0 && diskCacheActive && !diskCacheCapped
                && monitorLoadGen == loadGeneration && monitorPlanVer == appliedPlanVersion;
          }
        }
      });
    }
  }
  private void stopDiskMonitor() {
    cacheTracker.stopPeriodic();
  }
  /** Stop background disk-cache monitoring when playback reaches terminal EOF. */
  public void onPlaybackEnded() {
    stopDiskMonitor();
  }
  private long directLongOrDefault(String name, long fallback) {
    try {
      String value = get(name);
      return value == null ? fallback : Long.parseLong(value.trim());
    } catch (Exception ex) {
      return fallback;
    }
  }
  private static void closeDescriptorQuietly(ParcelFileDescriptor fd) {
    if (fd != null) {
      try { fd.close(); } catch (Exception ignored) { }
    }
  }
  /**
   * Non-blocking teardown-barrier reclamation for retired fd:// descriptors.
   * Never closes descriptors while libmpv's core thread may still hold the old stream;
   * fails closed (closes nothing) whenever mpctx->filename is still non-null on an old entry.
   */
  private void reclaimRetiredDescriptorsIfSafe() {
    if (!descriptors.hasRetired() || handle == 0 || !initialized) return;
    String currentPath = get("path");
    long playingPos = directLongOrDefault("playlist-playing-pos", -1L);
    long playingId = playingPos >= 0L ? directLongOrDefault("playlist/" + playingPos + "/id", 0L) : 0L;
    long playlistCount = directLongOrDefault("playlist/count", -1L);
    long firstQueuedId = playlistCount > 0L ? directLongOrDefault("playlist/0/id", 0L) : 0L;
    long safeBefore = io.github.kvelzer.mpvtv.core.BorrowedDescriptorRegistry
        .computeSafeReclaimBeforeEntryId(currentPath, playingId, playlistCount, firstQueuedId);
    descriptors.reclaimSafe(safeBefore);
  }
  /**
   * Apply a temporary per-stream network buffer size live without reloading the stream or
   * mutating SharedPreferences. Pass requestedMb <= 0 to reset to the global default.
   * Call on a background worker thread.
   */
  public BufferApplyResult applyTemporaryNetworkBufferMb(int requestedMb, long expectedLoadGen) {
    final long myGen;
    synchronized (cacheControlLock) {
      if (expectedLoadGen != loadGeneration || handle == 0 || !isNetworkSession || disableCache) {
        return new BufferApplyResult(false, true, false, activeBufferSummary());
      }
      myGen = ++bufferUpdateGeneration;
    }
    boolean isReset = requestedMb <= 0;
    int effectiveReq = isReset ? configuredNetworkBufferMb(context)
        : Math.max(io.github.kvelzer.mpvtv.core.BufferPolicy.MIN_BUFFER_MB,
            Math.min(io.github.kvelzer.mpvtv.core.BufferPolicy.MAX_BUFFER_MB, requestedMb));
    int backPct = configuredBackBufferPercent(context);
    ResourceProbe probe = probeResources();
    boolean is64 = io.github.kvelzer.mpvtv.core.BufferPolicy.is64BitProcess();
    long existingFileBytes = Math.max(0L, cacheTracker.snapshot().fileBytes);
    io.github.kvelzer.mpvtv.core.BufferPolicy.Plan plan = io.github.kvelzer.mpvtv.core.BufferPolicy.forNetwork(
        effectiveReq, backPct, is64, probe.lowRam, probe.totalRamMb, probe.availRamMb, probe.usableDiskMb());
    long liveDiskLimitBytes = 0L;
    boolean wantDisk = plan.cacheOnDisk;
    if (wantDisk) {
      int ramCap = probe.lowRam ? io.github.kvelzer.mpvtv.core.BufferPolicy.LOW_RAM_MAX_MB
          : (int) Math.max(32L, Math.min(
              io.github.kvelzer.mpvtv.core.BufferPolicy.supports512MbRam(probe.lowRam, probe.totalRamMb)
                  ? io.github.kvelzer.mpvtv.core.BufferPolicy.RAM_MAX_MB_HIGH_MEM
                  : (is64 ? io.github.kvelzer.mpvtv.core.BufferPolicy.RAM_MAX_MB_64BIT
                          : io.github.kvelzer.mpvtv.core.BufferPolicy.RAM_MAX_MB_32BIT),
              probe.availRamMb > 0
                  ? probe.availRamMb / (io.github.kvelzer.mpvtv.core.BufferPolicy.supports512MbRam(probe.lowRam, probe.totalRamMb) ? 2L : 4L)
                  : 128L));
      liveDiskLimitBytes = io.github.kvelzer.mpvtv.core.BufferPolicy.computeLiveDiskLimitBytes(
          effectiveReq, existingFileBytes, probe.usableDiskBytes, ramCap);
      if (liveDiskLimitBytes <= 0L) {
        wantDisk = false;
        plan = io.github.kvelzer.mpvtv.core.BufferPolicy.forNetwork(
            effectiveReq, backPct, is64, probe.lowRam, probe.totalRamMb, probe.availRamMb, 0L);
      }
    }
    java.io.File cacheDir = new java.io.File(context.getCacheDir(), "mpv-cache");
    if (wantDisk) cacheDir.mkdirs();
    // Enforce strict lock order: MpvEngine.this -> cacheControlLock (matching open/stopPlayback/release).
    synchronized (this) {
      synchronized (cacheControlLock) {
        if (expectedLoadGen != loadGeneration || myGen != bufferUpdateGeneration
            || handle == 0 || !isNetworkSession || disableCache) {
          return new BufferApplyResult(false, true, false, activeBufferSummary());
        }
        boolean wasDisk = diskCacheActive;
        long currentFileBytes = Math.max(existingFileBytes, cacheTracker.snapshot().fileBytes);
        boolean ok = true;
        if (wantDisk) {
          boolean alreadyAtCap = currentFileBytes >= liveDiskLimitBytes;
          ok &= setChecked("demuxer-cache-dir", cacheDir.getAbsolutePath());
          ok &= setChecked("demuxer-max-bytes", plan.forwardMb + "MiB");
          ok &= setChecked("demuxer-max-back-bytes", plan.backMb + "MiB");
          if (alreadyAtCap) {
            ok &= setChecked("cache-on-disk", "no");
            ok &= setChecked("cache-secs", "120");
            ok &= setChecked("demuxer-readahead-secs", "120");
          } else {
            ok &= setChecked("cache-secs", Integer.toString(plan.readaheadSecs));
            ok &= setChecked("demuxer-readahead-secs", Integer.toString(plan.readaheadSecs));
            ok &= setChecked("cache-on-disk", "yes");
          }
          if (ok) {
            diskCacheActive = true;
            diskCacheLimitBytes = liveDiskLimitBytes;
            diskCacheCapped = alreadyAtCap;
            appliedPlanVersion++;
            cacheTracker.updatePlanVersion(appliedPlanVersion, true, alreadyAtCap);
            if (alreadyAtCap) stopDiskMonitor();
            else startDiskMonitor();
          }
        } else {
          // Switching to RAM mode (or resizing RAM): stop new disk writes and ALWAYS restore
          // RAM readahead durations so a prior capped disk session is not stuck at 120s.
          ok &= setChecked("cache-on-disk", "no");
          ok &= setChecked("demuxer-max-bytes", plan.forwardMb + "MiB");
          ok &= setChecked("demuxer-max-back-bytes", plan.backMb + "MiB");
          ok &= setChecked("cache-secs", Integer.toString(plan.readaheadSecs));
          ok &= setChecked("demuxer-readahead-secs", Integer.toString(plan.readaheadSecs));
          if (ok) {
            diskCacheActive = false;
            diskCacheCapped = false;
            diskCacheLimitBytes = 0L;
            appliedPlanVersion++;
            cacheTracker.updatePlanVersion(appliedPlanVersion, false, false);
            stopDiskMonitor();
          }
        }
        if (!ok) {
          return new BufferApplyResult(false, false, false, activeBufferSummary());
        }
        temporaryNetworkBufferMb = isReset ? 0 : effectiveReq;
        activeRequestedBufferMb = effectiveReq;
        activeBackBufferPercent = backPct;
        activeBufferPlan = plan;
        String summary = activeBufferSummary();
        io.github.kvelzer.mpvtv.core.DiagnosticLog.event(context, "MpvEngine",
            "cache_policy_temp req=" + effectiveReq + "MB reset=" + isReset
                + " backPct=" + backPct + "% disk=" + diskCacheActive
                + " diskLimit=" + (diskCacheLimitBytes / (1024L * 1024L))
                + "MB capped=" + diskCacheCapped + " ramFw=" + plan.forwardMb
                + "MB ramBack=" + plan.backMb + "MB");
        return new BufferApplyResult(true, false, wasDisk && !wantDisk && currentFileBytes > 0L, summary);
      }
    }
  }
  private long directLong(String name) {
    try {
      String value = get(name);
      return value == null ? 0L : Long.parseLong(value.trim());
    } catch (Exception ex) {
      return 0L;
    }
  }
  private static void clearStaleDiskCache(java.io.File dir) {
    if (dir == null || !dir.isDirectory()) return;
    java.io.File[] files = dir.listFiles();
    if (files == null) return;
    for (java.io.File f : files) {
      if (f.isFile()) f.delete();
    }
  }
  private double number(String name) {
    try {
      return Double.parseDouble(displayProperty(name));
    } catch (Exception ex) {
      return 0;
    }
  }
  private double directNumber(String name) {
    try {
      String value = get(name);
      return value == null ? 0 : Double.parseDouble(value);
    } catch (Exception ex) {
      return 0;
    }
  }
  @Override
  public synchronized void setSurface(Surface surface) {
    if (handle == 0)
      return;
    if (!initialized && surface != null) {
      set("profile", "fast");
      set("sub-auto", "no");
      boolean is32BitTv = !io.github.kvelzer.mpvtv.core.BufferPolicy.is64BitProcess()
          && io.github.kvelzer.mpvtv.Ui.isTelevision(context);
      set("hwdec", "SW".equals(decodeMode) ? "no"
          : nativeHardwareSurface ? (is32BitTv ? "mediacodec" : "mediacodec,mediacodec-copy")
          : "mediacodec-copy");
      if (!nativeHardwareSurface && !softwareRendering && is32BitTv) {
        // 32-bit Android TV HEVC Main10 decoders (e.g. Realtek Codec2) deadlock in ByteBuffer
        // mediacodec-copy mode on 4K streams and wedge the vendor media.codec HAL.
        set("hwdec-codecs", "h264,vc1,wmv3,vp8,vp9,mpeg2video,mpeg4,av1");
      }
      set("demuxer-lavf-buffersize", "131072");
      set("keep-open", "no");
      set("network-timeout", "15");
      set("tls-verify", "yes");
      set("volume-max", "200");
      set("save-position-on-quit", "no");
      set("audio-stream-silence", "no");
      android.content.SharedPreferences prefs =
          context.getSharedPreferences("player-preferences", Context.MODE_PRIVATE);
      String aoChoice = prefs.getString("audio_device", "auto");
      if ("audiotrack".equals(aoChoice)) set("ao", "audiotrack");
      else if ("opensles".equals(aoChoice)) set("ao", "opensles");
      int cores = readIntPref(prefs, "core_limit", 0);
      if (cores > 0) set("vd-lavc-threads", Integer.toString(Math.min(16, cores)));
      String alang = prefs.getString("audio_language", "");
      if (alang != null && !alang.trim().isEmpty()) set("alang", alang.trim());
      android.app.ActivityManager am =
          (android.app.ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
      if (disableCache) {
        set("cache", "no");
        set("cache-on-disk", "no");
      } else {
        java.io.File mpvLog = io.github.kvelzer.mpvtv.core.DiagnosticLog.prepareMpvLogFile(context);
        if (mpvLog != null) {
          set("log-file", mpvLog.getAbsolutePath());
          set("msg-level", "all=v,vo=debug,vd=debug,hwdec=debug,ao=debug,ffmpeg=v");
        }
        java.io.File bundledFonts = SubtitleAppearance.bundledFonts(context);
        if (bundledFonts != null)
          setSubtitleOption("sub-fonts-dir", bundledFonts.getAbsolutePath());
        int bufferMb = activeNetworkBufferMb();
        int backPct = configuredBackBufferPercent(context);
        ResourceProbe probe = probeResources();
        java.io.File cacheDir = new java.io.File(context.getCacheDir(), "mpv-cache");
        io.github.kvelzer.mpvtv.core.BufferPolicy.Plan plan = io.github.kvelzer.mpvtv.core.BufferPolicy.forNetwork(
            bufferMb, backPct, io.github.kvelzer.mpvtv.core.BufferPolicy.is64BitProcess(),
            probe.lowRam, probe.totalRamMb, probe.availRamMb, probe.usableDiskMb());
        activeRequestedBufferMb = bufferMb;
        activeBackBufferPercent = backPct;
        activeBufferPlan = plan;
        set("cache", "auto");
        if (plan.cacheOnDisk) {
          clearStaleDiskCache(cacheDir);
          cacheDir.mkdirs();
          set("demuxer-cache-dir", cacheDir.getAbsolutePath());
          set("demuxer-max-bytes", plan.forwardMb + "MiB");
          set("demuxer-max-back-bytes", plan.backMb + "MiB");
          set("cache-secs", Integer.toString(plan.readaheadSecs));
          set("demuxer-readahead-secs", Integer.toString(plan.readaheadSecs));
          set("cache-on-disk", "yes");
        } else {
          set("cache-on-disk", "no");
          set("demuxer-max-bytes", plan.forwardMb + "MiB");
          set("demuxer-max-back-bytes", plan.backMb + "MiB");
          set("cache-secs", Integer.toString(plan.readaheadSecs));
          set("demuxer-readahead-secs", Integer.toString(plan.readaheadSecs));
        }
      }
      if (prefs.getBoolean("audio_passthrough", false)) {
        String spdif = probeSpdifCodecs(context);
        if (!spdif.isEmpty()) set("audio-spdif", spdif);
      }
      if (!softwareRendering) {
        android.content.pm.ConfigurationInfo gl = am == null ? null : am.getDeviceConfigurationInfo();
        boolean gles3 = gl != null && gl.reqGlEsVersion >= 0x30000;
        set("vo", nativeHardwareSurface ? (gles3 ? "mediacodec_embed,gpu-next" : "mediacodec_embed,gpu")
            : (gles3 ? "gpu-next" : "gpu"));
        set("gpu-context", "android");
        // Fast scalers for 4K HDR/DV playback without artifacts.
        set("scale", "bilinear");
        set("cscale", "bilinear");
        set("dscale", "bilinear");
        set("correct-downscaling", "no");
        set("linear-downscaling", "no");
        set("sigmoid-upscaling", "no");
        set("deband", "no");
        // Fallback options when gpu-next/gpu is used (SDR TextureView compositing).
        set("target-colorspace-hint", "no");
        boolean lowPowerGpu = !io.github.kvelzer.mpvtv.core.BufferPolicy.is64BitProcess()
            || io.github.kvelzer.mpvtv.Ui.isTelevision(context);
        set("tone-mapping", gles3 && !lowPowerGpu ? "spline" : "bt.2446a");
        set("gamut-mapping-mode", lowPowerGpu ? "desaturate" : "perceptual");
        set("hdr-compute-peak", lowPowerGpu ? "no" : "auto");
        set("target-peak", "auto");
        set("dither", lowPowerGpu ? "no" : "fruit");
      }
      if (playbackGate != null) set("pause", "yes");
      int result;
      lifetime.writeLock().lock();
      try { result = nativeInitialize(handle, surface, cacheProperties, softwareRendering); }
      finally { lifetime.writeLock().unlock(); }
      if (result < 0) {
        io.github.kvelzer.mpvtv.core.DiagnosticLog.event(context, "MpvEngine",
            "nativeInitialize failed=" + result + " mode=" + decodeMode
                + " hwSurface=" + nativeHardwareSurface + " sw=" + softwareRendering);
        throw new IllegalStateException("Engine initialization failed (" + result + ")");
      }
      initialized = true;
      io.github.kvelzer.mpvtv.core.DiagnosticLog.event(context, "MpvEngine",
          "initialized mode=" + decodeMode + " hwSurface=" + nativeHardwareSurface
              + " sw=" + softwareRendering + " vo=" + get("current-vo"));
    } else if (initialized)
      attachSurface(surface);
  }
  private void attachSurface(Surface surface) {
    String mode = softwareRendering ? "SW" : nativeHardwareSurface ? "HW" : "GPU";
    io.github.kvelzer.mpvtv.core.DiagnosticLog.event(context, "MpvEngine",
        "attachSurface mode=" + mode + " hasSurface=" + (surface != null));
    int first = nativeSurface(handle, surface);
    if (first == 0) return;
    android.util.Log.w("mpvTV", "event=surface_attach attempt=1 status=failed error=" + first
        + " mode=" + mode + " has_surface=" + (surface != null));
    int retry = nativeSurface(handle, surface);
    if (retry == 0) {
      android.util.Log.i("mpvTV", "event=surface_attach attempt=2 status=recovered first_error="
          + first + " mode=" + mode + " has_surface=" + (surface != null));
      return;
    }
    String failure = "Surface attachment failed (" + retry + ")";
    eventState.setStatus(failure);
    android.util.Log.e("mpvTV", "event=surface_attach attempt=2 status=failed error=" + retry
        + " first_error=" + first + " mode=" + mode + " has_surface=" + (surface != null));
    throw new IllegalStateException(failure);
  }
  private static final class PreparedInput {
    final String path;
    final ParcelFileDescriptor borrowedFd;
    PreparedInput(String path, ParcelFileDescriptor borrowedFd) {
      this.path = path;
      this.borrowedFd = borrowedFd;
    }
  }
  private PreparedInput prepareInput(Uri uri) throws Exception {
    inspectionSubrange=false;
    if ("content".equals(uri.getScheme())) {
      try (android.content.res.AssetFileDescriptor asset=context.getContentResolver().openAssetFileDescriptor(uri,"r")) {
        if(asset==null)throw new java.io.IOException("Cannot open media URI");
        long start=asset.getStartOffset(),length=asset.getDeclaredLength();
        if(start<0 || length<android.content.res.AssetFileDescriptor.UNKNOWN_LENGTH
            || length<0 && start!=0 || length>=0 && start>Long.MAX_VALUE-length)
          throw new java.io.IOException("Invalid media region");
        ParcelFileDescriptor fd=ParcelFileDescriptor.dup(asset.getFileDescriptor());
        boolean transferred = false;
        try {
          boolean regularFile;
          try {
            regularFile = android.system.OsConstants.S_ISREG(
                android.system.Os.fstat(fd.getFileDescriptor()).st_mode);
          } catch (android.system.ErrnoException e) {
            regularFile = false;
          }
          if(length>=0) {
            if (regularFile) {
              // nativeSetRegion() dups fd via F_DUPFD_CLOEXEC; close Java PFD immediately.
              long token=nativeSetRegion(handle,fd.getFd(),start,length);
              if(token<=0)throw new java.io.IOException("Cannot open bounded media region");
              inspectionSubrange=true;
              return new PreparedInput("mpvtv-region://"+token, null);
            }
            if (start != 0)
              throw new java.io.IOException("Cannot seek non-regular media stream");
          }
          transferred = true;
          return new PreparedInput("fd://"+fd.getFd(), fd);
        } finally {
          if (!transferred) closeDescriptorQuietly(fd);
        }
      }
    }
    if(inspectionDescriptor && "file".equals(uri.getScheme())) {
      ParcelFileDescriptor fd=context.getContentResolver().openFileDescriptor(uri,"r");
      if(fd==null)throw new java.io.IOException("Cannot open media URI");
      return new PreparedInput("fd://"+fd.getFd(), fd);
    }
    if ("mpvtv-region".equalsIgnoreCase(uri.getScheme())) throw new java.io.IOException("Reserved media scheme");
    if (!io.github.kvelzer.mpvtv.core.NetworkRequest.isAllowedScheme(uri.getScheme()))
      throw new java.io.IOException("Unsupported media scheme: " + uri.getScheme());
    if ("file".equalsIgnoreCase(uri.getScheme())) {
      String path = uri.getPath();
      if (path == null || path.isEmpty()) throw new java.io.IOException("Empty file path");
      String canonical = new java.io.File(path).getCanonicalPath();
      if (canonical.startsWith("/proc/") || canonical.equals("/proc")
          || canonical.startsWith("/sys/") || canonical.equals("/sys")
          || canonical.startsWith("/dev/") || canonical.equals("/dev"))
        throw new java.io.IOException("Restricted system path");
      String dataDir = context.getApplicationInfo().dataDir;
      if (dataDir != null && !dataDir.isEmpty()) {
        String canonicalData = new java.io.File(dataDir).getCanonicalPath();
        if (canonical.startsWith(canonicalData + "/shared_prefs")
            || canonical.startsWith(canonicalData + "/databases"))
          throw new java.io.IOException("Restricted application path");
      }
      return new PreparedInput(canonical, null);
    }
    return new PreparedInput(uri.toString(), null);
  }
  @Override public synchronized void setPlaybackGate(PlaybackGate gate) {
    if (initialized) throw new IllegalStateException("Set playback admission before initialization");
    playbackGate = gate;
  }
  @Override
  public synchronized void open(Uri uri) throws Exception {
    open(uri, Collections.emptyMap());
  }
  @Override
  public synchronized void open(Uri uri, Map<String, String> headers) throws Exception {
    if (!initialized)
      throw new IllegalStateException("Video surface is not ready");
    String scheme = uri.getScheme();
    boolean isHttp = "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    boolean isNet = scheme != null && !"file".equalsIgnoreCase(scheme)
        && !"content".equalsIgnoreCase(scheme) && !"android.resource".equalsIgnoreCase(scheme);
    boolean needsTlsBundle = "https".equalsIgnoreCase(scheme)
        || "rtmps".equalsIgnoreCase(scheme)
        || ("http".equalsIgnoreCase(scheme) && !SmbStreamProxy.hasActiveProxyForUrl(uri.toString()));
    if (needsTlsBundle) {
      try {
        set("tls-ca-file", CertificateBundle.system(context).getAbsolutePath());
      } catch (java.io.IOException ex) {
        if ("https".equalsIgnoreCase(scheme))
          throw ex;
      }
    }
    command("stop");
    stopDiskMonitor();
    final long newEpoch;
    synchronized (pollLock) {
      eventState.beginTransition("Opening");
      newEpoch = eventState.epoch();
      drainStaleEventsLocked();
    }
    // Never close borrowed fd:// descriptors eagerly after cmd_stop (PT_STOP is async).
    // Retire prior active descriptors and reclaim only those provably finished by mpv's core.
    descriptors.retireActive();
    reclaimRetiredDescriptorsIfSafe();
    synchronized (cacheControlLock) {
      loadGeneration++;
      bufferUpdateGeneration++;
      appliedPlanVersion++;
      isNetworkSession = isNet;
      cacheTracker.reset(loadGeneration, appliedPlanVersion);
    }
    String origin = headers.isEmpty() ? "" : io.github.kvelzer.mpvtv.core.NetworkRequest.httpOrigin(uri.toString());
    set("access-references", isHttp ? "yes" : "no");
    String headerFields = origin.isEmpty() ? "" : io.github.kvelzer.mpvtv.core.NetworkRequest.mpvHeaders(headers);
    if (nativeSet(handle, "http-header-fields", headerFields) < 0)
      throw new java.io.IOException("Cannot apply HTTP headers");
    String resolvedAgent = io.github.kvelzer.mpvtv.core.NetworkRequest.DEFAULT_AGENT;
    for (Map.Entry<String, String> entry : headers.entrySet()) {
      if ("user-agent".equalsIgnoreCase(entry.getKey()) && entry.getValue() != null && !entry.getValue().trim().isEmpty()) {
        resolvedAgent = entry.getValue().trim();
        break;
      }
    }
    set("user-agent", resolvedAgent);
    String lavfOpts = io.github.kvelzer.mpvtv.core.NetworkRequest.streamOptions(isHttp, origin);
    if (nativeSet(handle, "stream-lavf-o", lavfOpts) < 0)
      throw new java.io.IOException("Cannot scope HTTP headers");
    if(nativeSetRegion(handle,-1,0,0)<0)throw new java.io.IOException("Cannot clear prior media region");
    externalSubtitles.clear();
    subtitleNames.clear();
    android.content.SharedPreferences prefs =
        context.getSharedPreferences("player-preferences", Context.MODE_PRIVATE);
    if (!disableCache) {
      applyDemuxerCachePolicy(isNet);
    }
    String audioDec = prefs.getString(
        isNet ? "default_audio_decoder_net" : "default_audio_decoder_local", "auto");
    boolean passthrough = prefs.getBoolean("audio_passthrough", false) || "passthrough".equals(audioDec);
    String spdifCodecs = passthrough ? probeSpdifCodecs(context) : "";
    set("audio-spdif", spdifCodecs);
    if ("stereo".equals(audioDec) && spdifCodecs.isEmpty()) {
      set("audio-channels", "stereo");
    } else {
      set("audio-channels", "auto-safe");
    }
    PreparedInput resolved;
    try {
      resolved = prepareInput(uri);
    } catch (Exception ex) {
      stopDiskMonitor();
      if (handle != 0) nativeSetRegion(handle, -1, 0, 0);
      throw ex;
    }
    if (command("loadfile", resolved.path, "replace") < 0) {
      stopDiskMonitor();
      closeDescriptorQuietly(resolved.borrowedFd);
      if (handle != 0) nativeSetRegion(handle, -1, 0, 0);
      throw new java.io.IOException(eventState.status());
    }
    long entryId = directLongOrDefault("playlist/0/id", 0L);
    descriptors.beginActiveEntry(newEpoch, entryId, resolved.borrowedFd);
  }
  private void applyDemuxerCachePolicy(boolean isNet) {
    boolean is64 = io.github.kvelzer.mpvtv.core.BufferPolicy.is64BitProcess();
    if (!isNet) {
      synchronized (cacheControlLock) {
        diskCacheActive = false;
        diskCacheCapped = false;
        diskCacheLimitBytes = 0L;
        activeBufferPlan = null;
        appliedPlanVersion++;
        cacheTracker.reset(loadGeneration, appliedPlanVersion);
        stopDiskMonitor();
      }
      set("cache", "auto");
      set("cache-on-disk", "no");
      set("demuxer-lavf-buffersize", "131072");
      set("demuxer-max-bytes", is64 ? "48MiB" : "24MiB");
      set("demuxer-max-back-bytes", "8MiB");
      set("cache-secs", "3");
      set("demuxer-readahead-secs", "3");
      return;
    }
    int bufferMb = activeNetworkBufferMb();
    int backPct = configuredBackBufferPercent(context);
    ResourceProbe probe = probeResources();
    java.io.File cacheDir = new java.io.File(context.getCacheDir(), "mpv-cache");
    io.github.kvelzer.mpvtv.core.BufferPolicy.Plan plan = io.github.kvelzer.mpvtv.core.BufferPolicy.forNetwork(
        bufferMb, backPct, is64, probe.lowRam, probe.totalRamMb, probe.availRamMb, probe.usableDiskMb());
    int forwardMb = plan.forwardMb;
    int backMb = plan.backMb;
    synchronized (cacheControlLock) {
      diskCacheActive = plan.cacheOnDisk;
      diskCacheCapped = false;
      diskCacheLimitBytes = plan.cacheOnDisk ? plan.diskLimitMb * 1024L * 1024L : 0L;
      activeRequestedBufferMb = bufferMb;
      activeBackBufferPercent = backPct;
      activeBufferPlan = plan;
      appliedPlanVersion++;
      cacheTracker.reset(loadGeneration, appliedPlanVersion);
    }
    set("cache", "yes");
    set("demuxer-seekable-cache", "yes");
    set("demuxer-lavf-buffersize", "524288");
    set("stream-buffer-size", probe.lowRam ? "256KiB" : "512KiB");
    set("cache-pause-wait", "1");
    set("demuxer-max-bytes", forwardMb + "MiB");
    set("demuxer-max-back-bytes", backMb + "MiB");
    set("cache-secs", Integer.toString(plan.readaheadSecs));
    set("demuxer-readahead-secs", Integer.toString(plan.readaheadSecs));
    if (plan.cacheOnDisk) {
      clearStaleDiskCache(cacheDir);
      cacheDir.mkdirs();
      set("demuxer-cache-dir", cacheDir.getAbsolutePath());
      set("cache-on-disk", "yes");
      startDiskMonitor();
    } else {
      set("cache-on-disk", "no");
      stopDiskMonitor();
    }
    io.github.kvelzer.mpvtv.core.DiagnosticLog.event(context, "MpvEngine",
        "cache_policy req=" + bufferMb + "MB temp=" + (temporaryNetworkBufferMb > 0)
            + " backPct=" + backPct + "% disk=" + plan.cacheOnDisk
            + " diskLimit=" + plan.diskLimitMb + "MB ramFw=" + forwardMb
            + "MB ramBack=" + backMb + "MB usableDisk=" + probe.usableDiskMb()
            + "MB totalRam=" + probe.totalRamMb + "MB availRam=" + probe.availRamMb + "MB");
  }
  /** Flush and stop active decoders before detaching a MediaCodec surface or destroying the engine. */
  public synchronized void stopPlayback() {
    stopDiskMonitor();
    eventState.beginTransition(null);
    if (handle != 0 && initialized) {
      set("mute", "yes");
      set("pause", "yes");
      command("stop");
      nativeSetRegion(handle, -1, 0, 0);
    }
    // cmd_stop() is asynchronous (PT_STOP only); never close borrowed fd:// descriptors eagerly.
    // Retire active descriptors and reclaim only if mpv's core has already finished teardown;
    // any remaining descriptors are closed strictly after nativeDestroy() in release().
    descriptors.retireActive();
    reclaimRetiredDescriptorsIfSafe();
    synchronized (pollLock) {
      eventState.beginTransition(null);
      drainStaleEventsLocked();
    }
    synchronized (cacheControlLock) {
      loadGeneration++;
      bufferUpdateGeneration++;
      appliedPlanVersion++;
      cacheTracker.reset(loadGeneration, appliedPlanVersion);
    }
  }
  @Override
  public void play() {
    PlaybackGate gate = playbackGate;
    boolean allow = gate == null || gate.playRequested();
    set("pause", allow ? "no" : "yes");
  }
  @Override
  public void pause() {
    set("pause", "yes");
    PlaybackGate gate = playbackGate;
    if (gate != null) gate.pauseRequested();
  }
  @Override
  public boolean isPlaying() {
    if (!isReady()) return false;
    return cacheProperties ? eventState.observed().isPauseNo() : "no".equals(get("pause"));
  }
  @Override
  public boolean isReady() {
    return eventState.isReady() && handle != 0;
  }
  @Override
  public boolean isBuffering() {
    if (!isReady()) return false;
    return cacheProperties ? eventState.observed().isBufferingYes() : "yes".equals(get("paused-for-cache"));
  }
  @Override
  public int bufferPercentage() {
    if (cacheProperties) return eventState.observed().bufferPercentage();
    return Math.max(0, Math.min(100, (int) directNumber("cache-buffering-state")));
  }
  @Override
  public long bufferedPosition() {
    if (cacheProperties) return eventState.observed().bufferedPositionMs();
    double dur = directNumber("demuxer-cache-duration");
    if (dur > 0 && !Double.isInfinite(dur) && !Double.isNaN(dur))
      return position() + Math.round(dur * 1000.0);
    double seconds = directNumber("demuxer-cache-time");
    return seconds >= 0 && !Double.isInfinite(seconds) ? (long) (seconds * 1000) : 0;
  }
  /** Forward buffered duration in milliseconds (safe even on non-zero-PTS HLS/MPEG-TS streams). */
  public long cacheDurationMs() {
    if (!isReady()) return 0;
    if (cacheProperties) return eventState.observed().cacheDurationMs();
    double dur = directNumber("demuxer-cache-duration");
    if (dur > 0 && !Double.isInfinite(dur) && !Double.isNaN(dur))
      return Math.round(dur * 1000.0);
    long buffered = bufferedPosition();
    long pos = position();
    return Math.max(0L, buffered - pos);
  }
  /** Current network cache download speed in bytes/sec (0 when unavailable or idle). */
  public long cacheSpeedBytesPerSec() {
    if (!isReady()) return 0;
    if (cacheProperties) return eventState.observed().cacheSpeedBytesPerSec();
    double speed = directNumber("cache-speed");
    return speed > 0 && !Double.isInfinite(speed) && !Double.isNaN(speed) ? Math.round(speed) : 0;
  }
  /** Non-blocking lock-free snapshot of the most recent demuxer-cache-state sample. */
  public io.github.kvelzer.mpvtv.core.CacheStateTracker.Snapshot cacheSnapshot() {
    return cacheTracker.snapshot();
  }
  /**
   * Request a coalesced single-flight background refresh of demuxer-cache-state and disk limits.
   * Safe to call from the Android UI thread: never blocks on libmpv IPC or storage statvfs().
   */
  public void requestCacheStateRefreshAsync(long minIntervalMs) {
    if (!isReady() || handle == 0) return;
    cacheTracker.requestRefreshAsync(android.os.SystemClock.uptimeMillis(), minIntervalMs,
        new Runnable() {
          @Override public void run() {
            if (isReady() && handle != 0) refreshCacheState();
          }
        });
  }
  /**
   * Read mpv's demuxer-cache-state directly via MPV_FORMAT_NODE (zero JSON serialization)
   * to obtain accurate RAM forward bytes, disk cache file bytes, and seekable buffered ranges,
   * while enforcing any configured disk-cache ceiling against a coherent plan version.
   * Call on a background thread (UI ticks use requestCacheStateRefreshAsync + cacheSnapshot).
   */
  public long refreshCacheState() {
    if (!isReady() || handle == 0) return 0L;
    final io.github.kvelzer.mpvtv.core.CacheStateTracker.SampleToken token;
    final boolean diskActiveBefore;
    final boolean diskCappedBefore;
    final long limitBytesBefore;
    synchronized (cacheControlLock) {
      if (!isReady() || handle == 0) return 0L;
      token = cacheTracker.beginSample();
      if (token == null) return 0L;
      diskActiveBefore = diskCacheActive;
      diskCappedBefore = diskCacheCapped;
      limitBytesBefore = diskCacheLimitBytes;
    }
    double[] raw;
    lifetime.readLock().lock();
    try {
      raw = handle == 0 ? null : nativeReadCacheState(handle);
    } finally {
      lifetime.readLock().unlock();
    }
    if (!cacheTracker.isTokenCurrent(token)) return cacheTracker.snapshot().displayBytes();
    io.github.kvelzer.mpvtv.core.CacheStateTracker.ParsedNativeState parsed =
        io.github.kvelzer.mpvtv.core.CacheStateTracker.parseNativeState(raw);
    long fw;
    long fileBytes;
    double[] ranges = null;
    if (parsed != null) {
      fw = parsed.fwBytes;
      fileBytes = parsed.fileBytes;
      ranges = parsed.seekableRanges;
    } else {
      // Preserve last valid telemetry if native read failed temporarily; fallback to native forward bytes.
      lifetime.readLock().lock();
      try {
        fw = handle == 0 ? cacheTracker.snapshot().fwBytes : Math.max(0L, nativeGetCacheForwardBytes(handle));
      } finally {
        lifetime.readLock().unlock();
      }
      fileBytes = cacheTracker.snapshot().fileBytes;
    }
    if (!cacheTracker.isTokenCurrent(token)) return cacheTracker.snapshot().displayBytes();

    if (diskActiveBefore && !diskCappedBefore && limitBytesBefore > 0L) {
      // Run statvfs() completely outside all locks.
      long usableBytes = context.getCacheDir().getUsableSpace();
      if (io.github.kvelzer.mpvtv.core.CacheStateTracker.shouldCapDiskCache(
          diskActiveBefore, diskCappedBefore, limitBytesBefore, fileBytes, usableBytes)) {
        // Strict lock order: MpvEngine.this -> cacheControlLock. Revalidate coherent planVersion
        // and current diskCacheLimitBytes before acting so a live resize can never be capped
        // by a stale limit read before statvfs().
        synchronized (this) {
          synchronized (cacheControlLock) {
            if (handle != 0
                && cacheTracker.isTokenCurrent(token)
                && token.loadGeneration == loadGeneration
                && token.planVersion == appliedPlanVersion
                && diskCacheActive && !diskCacheCapped && diskCacheLimitBytes > 0L
                && io.github.kvelzer.mpvtv.core.CacheStateTracker.shouldCapDiskCache(
                    true, false, diskCacheLimitBytes, fileBytes, usableBytes)) {
              diskCacheCapped = true;
              set("cache-on-disk", "no");
              set("cache-secs", "120");
              set("demuxer-readahead-secs", "120");
              stopDiskMonitor();
              appliedPlanVersion++;
              io.github.kvelzer.mpvtv.core.CacheStateTracker.Snapshot cappedSnap =
                  cacheTracker.publishWithPlanTransition(
                      token, appliedPlanVersion, parsed != null, fw, fileBytes, ranges,
                      true, true, android.os.SystemClock.uptimeMillis());
              io.github.kvelzer.mpvtv.core.DiagnosticLog.event(context, "MpvEngine",
                  "disk_cache_limit_reached bytes=" + fileBytes + " limit=" + diskCacheLimitBytes
                      + " usableMB=" + (usableBytes / (1024L * 1024L)));
              return cappedSnap.displayBytes();
            }
          }
        }
        // Plan changed (e.g., live resize or reset) or already capped while statvfs ran;
        // do not publish stale uncapped state under the superseded token.
        if (!cacheTracker.isTokenCurrent(token)) return cacheTracker.snapshot().displayBytes();
      }
    }
    // A Properties refresh can finish while the disk monitor probes free space.
    // Serialize publication with the final token check and native cap changes above.
    synchronized (cacheControlLock) {
      return cacheTracker.publish(token, parsed != null, fw, fileBytes, ranges,
          diskActiveBefore, diskCappedBefore, android.os.SystemClock.uptimeMillis()).displayBytes();
    }
  }
  public long enforceDiskCacheLimit() {
    return refreshCacheState();
  }
  public boolean isDiskCacheActive() {
    return diskCacheActive;
  }
  public boolean hasDiskCacheBytes() {
    return cacheTracker.snapshot().hasDiskBytes();
  }
  /** True when targetMs falls inside a locally cached seekable range (no network round-trip). */
  public boolean isPositionBuffered(long targetMs) {
    if (!isReady() || targetMs < 0L) return false;
    return cacheTracker.snapshot().isPositionBuffered(targetMs, position(), bufferedPosition());
  }
  /** Forward buffered bytes currently held in mpv's demuxer cache (or disk cache file). */
  public long cacheForwardBytes() {
    return refreshCacheState();
  }
  @Override
  public void seek(long millis) {
    boolean fastSeek = context.getSharedPreferences("player-preferences", Context.MODE_PRIVATE)
        .getBoolean("fast_seek", true);
    seek(millis, fastSeek);
  }
  @Override
  public boolean seekKeyframe(long millis) {
    return seek(millis, true);
  }
  @Override
  public boolean seekExact(long millis) {
    return seek(millis, false);
  }
  private boolean seek(long millis, boolean fastSeek) {
    return command("seek", Double.toString(Math.max(0, millis) / 1000.0),
        fastSeek ? "absolute+keyframes" : "absolute+exact") >= 0;
  }
  @Override
  public long position() {
    return cacheProperties ? eventState.observed().positionMs() : Math.round(directNumber("time-pos") * 1000);
  }
  @Override
  public long duration() {
    return cacheProperties ? eventState.observed().durationMs() : Math.round(directNumber("duration") * 1000);
  }
  @Override
  public int width() {
    return cacheProperties ? eventState.observed().width() : (int) directNumber("dwidth");
  }
  @Override
  public int height() {
    return cacheProperties ? eventState.observed().height() : (int) directNumber("dheight");
  }
  @Override
  public void setSpeed(double value) {
    set("speed", Double.toString(value));
  }
  @Override
  public void setVolume(double value) {
    PlaybackGate gate = playbackGate;
    if (gate != null) value = gate.volume(value);
    set("volume", Double.toString(Math.max(0, Math.min(200, value * 100))));
  }
  @Override
  public void setAudioDelay(double value) {
    set("audio-delay", Double.toString(value));
  }
  @Override
  public void setSubtitleDelay(double value) {
    String seconds = Double.toString(value);
    set("sub-delay", seconds);
    set("secondary-sub-delay", seconds);
  }
  // mpv divides the subtitle clock by sub-speed; our subtitle speed setting multiplies it.
  @Override
  public void setSubtitleSpeed(double value) {
    set("sub-speed", Double.toString(1.0 / Math.max(.001, value)));
  }
  @Override
  public void setSubtitleScale(double value) {
    setSubtitleOption("sub-scale", Double.toString(value));
  }
  @Override
  public void setSubtitlePosition(int value) {
    // mpv defaults secondary-sub-pos to 0 (top of screen); keep both slots at the configured position.
    String pos = Integer.toString(value);
    setSubtitleOption("sub-pos", pos);
    setSubtitleOption("secondary-sub-pos", pos);
  }
  @Override
  public void setSubtitleVisible(boolean value) {
    String v = value ? "yes" : "no";
    set("sub-visibility", v);
    set("secondary-sub-visibility", v);
  }
  @Override
  public synchronized void addSubtitle(Uri uri) throws Exception {
    addSubtitle(uri, uri, "Subtitle", true);
  }
  public synchronized void addSubtitle(Uri uri, String title, String charset, boolean select)
      throws Exception {
    addSubtitle(uri, uri, title, select);
  }
  public Uri materializeSubtitle(Uri original) throws java.io.IOException {
    return subtitleInput.materialize(original);
  }
  public io.github.kvelzer.mpvtv.core.Cancellation subtitleCancellation() {
    return subtitleInput.cancellation();
  }
  public Uri prepareSubtitle(Uri uri, io.github.kvelzer.mpvtv.core.SubtitleRepository.Track track,
      String requestedCharset) throws java.io.IOException {
    return subtitleInput.prepare(uri, track, requestedCharset);
  }
  public Uri prepareSubtitle(Uri uri, io.github.kvelzer.mpvtv.core.SubtitleRepository.Track track,
      String requestedCharset, Uri companion) throws java.io.IOException {
    return subtitleInput.prepare(uri, track, requestedCharset, companion);
  }
  public synchronized void addSubtitle(Uri uri, Uri prepared, String title, boolean select)
      throws Exception {
    Integer existing = externalSubtitles.get(uri.toString());
    if (existing != null) {
      if (select)
        selectTrack("sub", existing);
      return;
    }
    // Legacy text is converted on the worker before entering the native engine.
    PreparedInput resolved = prepareInput(prepared);
    if (command("sub-add", resolved.path, select ? "select" : "auto",
            title == null ? "Subtitle" : title) < 0) {
      closeDescriptorQuietly(resolved.borrowedFd);
      throw new java.io.IOException("Could not load subtitle: " + title);
    }
    descriptors.attachToActive(resolved.borrowedFd);
    int count;
    try { count = Math.min(1024, Math.max(0, Integer.parseInt(get("track-list/count")))); }
    catch (Exception ex) { count = 0; }
    if (count > 0) {
      String prefix = "track-list/" + (count - 1) + "/";
      if ("sub".equals(get(prefix + "type"))) {
        int id;
        try { id = Integer.parseInt(get(prefix + "id")); }
        catch (Exception ex) { throw new java.io.IOException("Subtitle track metadata unavailable", ex); }
        externalSubtitles.put(uri.toString(), id);
        subtitleNames.put(id, title == null ? "Subtitle" : title);
        eventState.invalidateTracks();
      }
    }
  }
  public synchronized String subtitleUri(int id) {
    for (Map.Entry<String, Integer> item : externalSubtitles.entrySet())
      if (item.getValue() == id)
        return item.getKey();
    return null;
  }
  /**
   * Select up to two native subtitle tracks cleanly, clearing any conflicting slot before
   * promoting or swapping so mpv does not reject a track already bound to the other slot.
   */
  public synchronized boolean selectSubtitles(List<Integer> ids) {
    if (handle == 0) return false;
    String wantPrimary = ids.isEmpty() ? "no" : Integer.toString(ids.get(0));
    String wantSecondary = ids.size() < 2 ? "no" : Integer.toString(ids.get(1));
    String curPrimary = get("sid");
    String curSecondary = get("secondary-sid");
    if (curPrimary == null || curPrimary.isEmpty()) curPrimary = "no";
    if (curSecondary == null || curSecondary.isEmpty()) curSecondary = "no";
    boolean ok = true;
    // Clear conflicting slot before promotion or swap.
    if (!"no".equals(wantPrimary) && wantPrimary.equals(curSecondary) && !wantPrimary.equals(curPrimary)) {
      ok &= setChecked("secondary-sid", "no");
      curSecondary = "no";
    }
    if (!"no".equals(wantSecondary) && wantSecondary.equals(curPrimary) && !wantSecondary.equals(curSecondary)) {
      ok &= setChecked("sid", "no");
      curPrimary = "no";
    }
    if (!wantPrimary.equals(curPrimary)) {
      ok &= setChecked("sid", wantPrimary);
    }
    if (!wantSecondary.equals(curSecondary)) {
      ok &= setChecked("secondary-sid", wantSecondary);
    }
    return ok;
  }
  /** Read a cue start in video milliseconds from the active decoded track. */
  public long adjacentSubtitleCue(int trackId, long positionMs, boolean next) {
    if (trackId <= 0 || positionMs < 0) return -1;
    String value = get("mpvtv-sub-cue/" + (next ? "next/" : "previous/") + trackId
        + "/" + positionMs);
    if (value == null) return -1;
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException ignored) {
      return -1;
    }
  }
  /**
   * Sample cached cue start timestamps in unshifted raw track milliseconds from an embedded
   * subtitle track using mpv's read-only mpvtv-sub-cue hook. Never mutates live sub-speed
   * or sub-delay; instead converts mpv's pts_from_subtitle (raw * sub_speed + delay) back to
   * raw track milliseconds arithmetically, and supports cooperative cancellation.
   */
  public long[] collectSubtitleCueStarts(int trackId, long startMs, long endMs, int maxCues,
                                         io.github.kvelzer.mpvtv.core.Cancellation cancellation) {
    if (trackId <= 0 || !isReady()) return new long[0];
    if (cancellation != null && cancellation.isCancelled()) return new long[0];
    String trackStr = Integer.toString(trackId);
    String primarySid = get("sid");
    String prevSec = get("secondary-sid");
    String prevSecVis = get("secondary-sub-visibility");
    boolean onPrimary = trackStr.equals(primarySid);
    boolean onSecondary = trackStr.equals(prevSec);
    boolean needTempAttach = !onPrimary && !onSecondary;
    try {
      if (needTempAttach) {
        set("secondary-sub-visibility", "no");
        set("secondary-sid", trackStr);
        // Wait briefly in cancellable slices until mpv feeds cached cues for this track.
        for (int i = 0; i < 10; i++) {
          if (cancellation != null && cancellation.isCancelled()) return new long[0];
          if (adjacentSubtitleCue(trackId, 0L, true) >= 0) break;
          try { Thread.sleep(25); } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new long[0];
          }
        }
      }
      double mpvSubSpeed = directNumber("sub-speed");
      if (Double.isNaN(mpvSubSpeed) || Double.isInfinite(mpvSubSpeed) || mpvSubSpeed <= 0.001)
        mpvSubSpeed = 1.0;
      double delaySec = directNumber(onPrimary ? "sub-delay" : "secondary-sub-delay");
      if (Double.isNaN(delaySec) || Double.isInfinite(delaySec)) delaySec = 0.0;
      double delayMs = delaySec * 1000.0;

      long[] out = new long[Math.max(16, maxCues)];
      int count = 0;
      long cursor = Math.max(0L, startMs);
      long limit = endMs > cursor ? endMs : Long.MAX_VALUE;
      while (count < out.length && cursor < limit) {
        if (cancellation != null && cancellation.isCancelled()) return new long[0];
        long next = adjacentSubtitleCue(trackId, cursor, true);
        if (next < 0 || next <= cursor || next > limit) break;
        // Invert dec_sub.c pts_from_subtitle: video_pts = raw_pts * sub_speed + delay.
        long rawMs = Math.round((next - delayMs) / mpvSubSpeed);
        if (rawMs >= 0) out[count++] = rawMs;
        cursor = next;
      }
      return java.util.Arrays.copyOf(out, count);
    } finally {
      // Only restore secondary-sid if we attached it and the user has not since changed it.
      if (needTempAttach && trackStr.equals(get("secondary-sid"))) {
        set("secondary-sid", prevSec == null || prevSec.isEmpty() ? "no" : prevSec);
        if (prevSecVis != null && !prevSecVis.isEmpty()) set("secondary-sub-visibility", prevSecVis);
      }
    }
  }
  /** Native single-track fallback, limited to events cached by mpv for embedded tracks. */
  public void seekSubtitleCue(int direction) {
    command("sub-seek", direction < 0 ? "-1" : "1", "primary");
  }
  @Override
  public synchronized void addAudio(Uri uri) throws Exception {
    PreparedInput resolved = prepareInput(uri);
    if (command("audio-add", resolved.path, "select") < 0) {
      closeDescriptorQuietly(resolved.borrowedFd);
      throw new java.io.IOException("External audio could not be loaded");
    }
    descriptors.attachToActive(resolved.borrowedFd);
    eventState.invalidateTracks();
  }
  @Override
  public synchronized List<Track> tracks() {
    if (!cacheProperties) return readTracks();
    List<Track> base = eventState.tracksIfValid();
    if (base == null) {
      long ver = eventState.trackVersion();
      base = readTracks();
      eventState.cacheTracks(ver, base);
    }
    io.github.kvelzer.mpvtv.core.ObservedPlaybackState snap = eventState.observed();
    List<Track> result = new ArrayList<>();
    for (Track track : base) {
      String selected = snap.selectedTrackId(track.type);
      String secondary = "sub".equals(track.type) ? snap.secondarySid : null;
      boolean active = selected == null ? track.selected : Integer.toString(track.id).equals(selected)
          || Integer.toString(track.id).equals(secondary);
      String name = "sub".equals(track.type) && subtitleNames.containsKey(track.id)
          ? subtitleNames.get(track.id) : track.name;
      result.add(new Track(track.id, track.type, name, track.language, active,
          track.codec, track.forced));
    }
    return result;
  }
  private List<Track> readTracks() {
    List<Track> result = new ArrayList<>();
    int count;
    try { count = Math.min(1024, Math.max(0, Integer.parseInt(get("track-list/count")))); }
    catch (Exception ex) { count = 0; }
    for (int i = 0; i < count; i++) {
      String prefix = "track-list/" + i + "/";
      String name = get(prefix + "title"), lang = get(prefix + "lang");
      String codec = get(prefix + "codec");
      boolean forced = "yes".equals(get(prefix + "forced"));
      int id;
      try { id = Integer.parseInt(get(prefix + "id")); } catch (Exception ex) { continue; }
      if ("sub".equals(get(prefix + "type")) && subtitleNames.containsKey(id))
        name = subtitleNames.get(id);
      result.add(new Track(id, get(prefix + "type"), name == null ? "Track " + (i + 1) : name, lang,
          "yes".equals(get(prefix + "selected")), codec, forced));
    }
    return result;
  }
  /** MPV exposes chapter markers in seconds; intervals end at the next marker. */
  public synchronized List<Chapter> chapters() {
    if (!isReady()) return Collections.emptyList();
    List<Chapter> cached = eventState.chaptersIfValid();
    if (cached != null) return cached;
    long ver = eventState.chapterVersion();
    List<Chapter> markers = new ArrayList<>();
    int count;
    try { count = Math.min(1024, Math.max(0, Integer.parseInt(get("chapter-list/count")))); }
    catch (Exception error) { count = 0; }
    for (int i = 0; i < count; i++) {
      String prefix = "chapter-list/" + i + "/";
      try {
        double seconds = Double.parseDouble(get(prefix + "time"));
        if (Double.isNaN(seconds) || Double.isInfinite(seconds) || seconds < 0
            || seconds > Long.MAX_VALUE / 1000.0) continue;
        String title = get(prefix + "title");
        if (title == null || title.isEmpty()) title = "Chapter " + (i + 1);
        markers.add(new Chapter(title, Math.round(seconds * 1000), 0));
      } catch (Exception ignored) { }
    }
    Collections.sort(markers, (left, right) -> Long.compare(left.startMs, right.startMs));
    List<Chapter> intervals = new ArrayList<>();
    long duration = duration();
    for (int i = 0; i < markers.size(); i++) {
      Chapter marker = markers.get(i);
      long end = i + 1 < markers.size() ? markers.get(i + 1).startMs : duration;
      intervals.add(new Chapter(marker.title, marker.startMs, Math.max(marker.startMs, end)));
    }
    List<Chapter> result = Collections.unmodifiableList(intervals);
    eventState.cacheChapters(ver, result);
    return result;
  }
  @Override
  public void selectTrack(String type, int id) {
    set("sub".equals(type)         ? "sid"
            : "video".equals(type) ? "vid"
                                     : "aid",
        id < 0 ? "no" : Integer.toString(id));
  }
  @Override
  public String status() {
    return eventState.status();
  }
  @Override
  public String pollEvent() {
    synchronized (pollLock) {
      if (eventState.isReleased()) return null;
      long epochBefore = eventState.epoch();
      String event;
      lifetime.readLock().lock();
      try {
        event = handle == 0 ? null : nativePoll(handle);
      } finally {
        lifetime.readLock().unlock();
      }
      if (cacheProperties) syncObserved();
      String accepted = eventState.applyPolledEvent(epochBefore, event);
      if ("file-loaded".equals(accepted)) {
        reclaimRetiredDescriptorsIfSafe();
      } else if ("end-file".equals(accepted)) {
        stopDiskMonitor();
        descriptors.retireActiveIfEpoch(epochBefore);
        reclaimRetiredDescriptorsIfSafe();
      } else if (accepted != null && accepted.startsWith("error:")) {
        stopDiskMonitor();
        descriptors.retireActiveIfEpoch(epochBefore);
        reclaimRetiredDescriptorsIfSafe();
        io.github.kvelzer.mpvtv.core.DiagnosticLog.event(context, "MpvEngine", "event=" + accepted);
      }
      return accepted;
    }
  }
  @Override
  public synchronized void release() {
    eventState.markReleased();
    synchronized (cacheControlLock) {
      loadGeneration++;
      bufferUpdateGeneration++;
      appliedPlanVersion++;
      cacheTracker.close();
    }
    subtitleInput.close();
    lifetime.writeLock().lock();
    try {
      if (handle != 0) { nativeDestroy(handle); handle = 0; }
    } finally { lifetime.writeLock().unlock(); }
    descriptors.closeAllAfterDestroy();
  }
}
