// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.util.Size;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Shared bounded thumbnail worker. Image requests never retain an Activity after cancellation. */
public final class ThumbnailRepository implements ComponentCallbacks2 {
    public interface Callback { void loaded(Bitmap bitmap); }
    public interface CancelCheck { boolean cancelled(); }
    /** Thrown by a FallbackDecoder when decode is temporarily deferred and must NOT enter the failure cache. */
    public static final class DeferredDecodeException extends Exception {
        public DeferredDecodeException() { super("Thumbnail decode temporarily deferred"); }
    }
    public interface FallbackDecoder { Bitmap decode(MediaItem item,int width,int height,CancelCheck cancel)throws Exception; }
    interface FrameDecoder { Bitmap decode(MediaItem item,int width,int height)throws Exception; }
    private static ThumbnailRepository shared;
    public static synchronized ThumbnailRepository get(Context context) {
        if (shared == null) shared = new ThumbnailRepository(context.getApplicationContext());
        return shared;
    }
    /** The application installs its source decoder once; platform-only consumers need no engine dependency. */
    public static synchronized ThumbnailRepository get(Context context,FallbackDecoder fallback) {
        ThumbnailRepository repository=get(context);
        synchronized(repository.pending){
            if(repository.fallback==null&&fallback!=null){repository.fallback=fallback;repository.failures.evictAll();}
        }
        return repository;
    }
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LruCache<String, Bitmap> cache;
    private final LruCache<String, Boolean> failures = new LruCache<>(128);
    private final Map<String, Batch> pending = new HashMap<>();
    private final List<Listener> deliveries = new ArrayList<>();
    private final ThreadPoolExecutor executor;
    private volatile ThreadPoolExecutor cancelExecutor;
    private final FrameDecoder decoder;
    private volatile FallbackDecoder fallback;
    private final long cancelIdleKeepAliveMs;
    private static final class Batch {
        final List<Listener> listeners=new ArrayList<>();
        Runnable task;
        CancellationSignal signal;
        boolean cancelled;
        CancellationSignal attachSignal() {
            if (cancelled) return null;
            signal = new CancellationSignal();
            return signal;
        }
        CancellationSignal detachSignalForCancel() {
            cancelled = true;
            CancellationSignal s = signal;
            signal = null;
            return s;
        }
    }
    private static final class Listener {
        final Cancellation token; final Callback callback;
        final android.net.Uri uri; boolean invalidated;
        Listener(android.net.Uri uri,Cancellation token, Callback callback) { this.uri=uri;this.token = token; this.callback = callback; }
    }
    private ThumbnailRepository(Context context) {
        this(context,null);
    }
    ThumbnailRepository(Context context,FrameDecoder decoder) { this(context,decoder,null); }
    ThumbnailRepository(Context context,FrameDecoder decoder,FallbackDecoder fallback) {
        this(context, decoder, fallback, 15_000L);
    }
    ThumbnailRepository(Context context,FrameDecoder decoder,FallbackDecoder fallback,long cancelIdleKeepAliveMs) {
        this.fallback=fallback;
        this.context = context;this.decoder=decoder;
        this.cancelIdleKeepAliveMs = Math.max(1L, cancelIdleKeepAliveMs);
        boolean lowRam = false;
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            lowRam = am != null && am.isLowRamDevice();
        } catch (RuntimeException ignored) { }
        int ceiling = lowRam ? (8 * 1024 * 1024) : (24 * 1024 * 1024);
        int max = (int) Math.min(ceiling, Math.max(2 * 1024 * 1024, Runtime.getRuntime().maxMemory() / 16));
        cache = new LruCache<String, Bitmap>(max) { @Override protected int sizeOf(String key, Bitmap bitmap) { return bitmap.getByteCount(); } };
        executor = new ThreadPoolExecutor(1, 1, 15L, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(32),
                new ThreadFactory() { @Override public Thread newThread(Runnable task) { Thread t = new Thread(task, "media-thumbnails"); t.setDaemon(true); return t; } });
        executor.allowCoreThreadTimeOut(true);
        context.registerComponentCallbacks(this);
    }
    private ThreadPoolExecutor ensureCancelExecutor() {
        ThreadPoolExecutor exec = cancelExecutor;
        if (exec != null) return exec;
        synchronized (this) {
            if (cancelExecutor == null) {
                ThreadPoolExecutor created = new ThreadPoolExecutor(1, 1, cancelIdleKeepAliveMs, TimeUnit.MILLISECONDS,
                        new ArrayBlockingQueue<Runnable>(32),
                        new ThreadFactory() { @Override public Thread newThread(Runnable task) { Thread t = new Thread(task, "media-thumb-cancel"); t.setDaemon(true); return t; } });
                created.allowCoreThreadTimeOut(true);
                cancelExecutor = created;
            }
            return cancelExecutor;
        }
    }
    private void cancelSignalAsync(final CancellationSignal signal) {
        if (signal == null) return;
        try {
            ensureCancelExecutor().execute(new Runnable() {
                @Override public void run() { cancelSignalQuietly(signal); }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // Queue saturated with stalled provider cancels; never block caller/UI thread.
        }
    }
    /** Package-private diagnostic for host tests verifying lazy creation and idle expiry. */
    int cancelWorkerPoolSize() {
        ThreadPoolExecutor exec = cancelExecutor;
        return exec == null ? 0 : exec.getPoolSize();
    }
    private static String cacheKey(MediaItem item, int requestedWidth, int requestedHeight) {
        int width = Math.max(1, Math.min(384, requestedWidth)), height = Math.max(1, Math.min(216, requestedHeight));
        return item.uri + "|" + item.modifiedMs + "|" + item.size + "|" + width + "x" + height;
    }
    /** Synchronous in-memory cache lookup for flicker-free row binding without Looper/Runnable churn. */
    public Bitmap getCached(MediaItem item, int requestedWidth, int requestedHeight) {
        String key = cacheKey(item, requestedWidth, requestedHeight);
        synchronized (pending) {
            Bitmap image = cache.get(key);
            return (image != null && !image.isRecycled()) ? image : null;
        }
    }
    public void request(MediaItem item, int requestedWidth, int requestedHeight, Cancellation token, Callback callback) {
        int width = Math.max(1, Math.min(384, requestedWidth)), height = Math.max(1, Math.min(216, requestedHeight));
        final String key = item.uri + "|" + item.modifiedMs + "|" + item.size + "|" + width + "x" + height;
        final Listener listener = new Listener(item.uri,token, callback);
        final Batch batch;
        final Decode decode;
        synchronized (pending) {
            if (token.isCancelled()) return;
            Bitmap image = cache.get(key);
            if (image != null || failures.get(key) != null) { deliver(listener, image); return; }
            Batch current=pending.get(key);
            if(current!=null){current.listeners.add(listener);bindRemoval(key,current,listener);return;}
            batch=new Batch();decode=new Decode(item, width, height, key,batch);batch.task=decode;
            batch.listeners.add(listener);pending.put(key,batch);bindRemoval(key,batch,listener);
        }
        try { executor.execute(decode); }
        catch (java.util.concurrent.RejectedExecutionException busy) { finish(key,batch, null, false); }
    }
    private static void cancelSignalQuietly(CancellationSignal signal) {
        if (signal != null) {
            try { signal.cancel(); } catch (RuntimeException ignored) { }
        }
    }
    private void bindRemoval(final String key,final Batch batch, final Listener listener) {
        listener.token.onCancel(new Runnable() { @Override public void run() {
            Runnable toRemove = null;
            CancellationSignal signalToCancel = null;
            synchronized (pending) {
                if(pending.get(key)==batch){
                    batch.listeners.remove(listener);
                    if(batch.listeners.isEmpty()){
                        pending.remove(key);
                        signalToCancel = batch.detachSignalForCancel();
                        toRemove = batch.task;
                    }
                }
            }
            cancelSignalAsync(signalToCancel);
            if (toRemove != null) executor.remove(toRemove);
        }});
    }
    private void deliver(final Listener listener, final Bitmap image) {
        if (listener.token.isCancelled()) return;
        synchronized(pending){deliveries.add(listener);}
        main.post(new Runnable() { @Override public void run() {
            boolean active;
            synchronized(pending) {
                deliveries.remove(listener);
                active = !listener.invalidated && !listener.token.isCancelled();
            }
            if (active) listener.callback.loaded(image);
        } });
    }
    private void finish(String key,Batch batch, Bitmap image, boolean failed) {finish(key,batch,image,failed,fallback);}
    private void finish(String key,Batch batch, Bitmap image, boolean failed,FallbackDecoder expectedFallback) {
        synchronized (pending) {
            if(pending.get(key)!=batch){if(image!=null)image.recycle();return;}
            pending.remove(key);
            if (image != null) cache.put(key, image); else if (failed&&fallback==expectedFallback) failures.put(key, true);
            for (Listener listener : batch.listeners) deliver(listener, image);
        }
    }
    private final class Decode implements Runnable {
        final MediaItem item; final int width, height; final String key;final Batch batch;
        Decode(MediaItem item, int width, int height, String key,Batch batch) { this.item = item; this.width = width; this.height = height; this.key = key;this.batch=batch; }
        private boolean cancelled(){synchronized(pending){return pending.get(key)!=batch||batch.listeners.isEmpty();}}
        @Override public void run() {
            synchronized (pending) { if(pending.get(key)!=batch)return;if(batch.listeners.isEmpty()){pending.remove(key);return;} }
            Bitmap frame = null;FallbackDecoder usedFallback=null;boolean deferred=false;
            try {
              try {
                if(decoder!=null)frame=decoder.decode(item,width,height);
                if (decoder==null && Build.VERSION.SDK_INT >= 29 && "content".equals(item.uri.getScheme())) {
                    CancellationSignal signal;
                    synchronized (pending) { signal = pending.get(key) == batch ? batch.attachSignal() : null; }
                    if (signal != null) {
                        try { frame = context.getContentResolver().loadThumbnail(item.uri, new Size(width, height), signal); }
                        catch (Exception ignored) { }
                        finally { synchronized (pending) { if (batch.signal == signal) batch.signal = null; } }
                    }
                }
                if (decoder==null && frame == null && !cancelled()) {
                    MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                    try {
                        retriever.setDataSource(context, item.uri);
                        if (Build.VERSION.SDK_INT >= 27) frame = retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, width, height);
                        else frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                    } finally { try { retriever.release(); } catch (Exception ignored) { } }
                }
              }catch(Exception ignored) { }
                usedFallback=fallback;
                if(frame==null&&usedFallback!=null&&!cancelled()) {
                    try { frame=usedFallback.decode(item,width,height,this::cancelled); }
                    catch (DeferredDecodeException skip) { deferred = true; }
                }
                if (frame != null && (frame.getWidth() > width || frame.getHeight() > height)) {
                    float scale = Math.min(width / (float) frame.getWidth(), height / (float) frame.getHeight());
                    Bitmap smaller = Bitmap.createScaledBitmap(frame, Math.max(1, Math.round(frame.getWidth() * scale)), Math.max(1, Math.round(frame.getHeight() * scale)), true);
                    if (smaller != frame) frame.recycle(); frame = smaller;
                }
            } catch (Exception ignored) { }
            catch (OutOfMemoryError memory) { cache.evictAll(); if(frame!=null)frame.recycle(); frame=null; }
            finish(key,batch, frame, frame == null&&!cancelled()&&!deferred,usedFallback);
        }
    }
    public void invalidate(android.net.Uri uri) {
        String prefix = uri + "|";
        List<Runnable> queued = new ArrayList<>();
        List<CancellationSignal> signals = new ArrayList<>();
        synchronized(pending) {
            for (String key : cache.snapshot().keySet()) if (key.startsWith(prefix)) cache.remove(key);
            for (String key : failures.snapshot().keySet()) if (key.startsWith(prefix)) failures.remove(key);
            for(String key:new ArrayList<>(pending.keySet()))if(key.startsWith(prefix)){
                Batch b = pending.remove(key);
                if (b != null) {
                    CancellationSignal s = b.detachSignalForCancel();
                    if (s != null) signals.add(s);
                    if (b.task != null) queued.add(b.task);
                }
            }
            for(Listener listener:deliveries)if(uri.equals(listener.uri))listener.invalidated=true;
        }
        for (CancellationSignal s : signals) cancelSignalAsync(s);
        for (Runnable task : queued) executor.remove(task);
    }
    public void clear() {
        synchronized (pending) {
            cache.evictAll();
            failures.evictAll();
        }
    }
    @Override public void onTrimMemory(int level) {
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            clear();
        } else if (level >= TRIM_MEMORY_RUNNING_MODERATE) {
            synchronized (pending) {
                cache.trimToSize(cache.maxSize() / 2);
            }
        }
    }
    @Override public void onLowMemory() { clear(); }
    @Override public void onConfigurationChanged(Configuration configuration) { }
}
