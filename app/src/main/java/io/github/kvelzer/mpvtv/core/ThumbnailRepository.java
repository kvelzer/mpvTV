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
    private final FrameDecoder decoder;
    private volatile FallbackDecoder fallback;
    private static final class Batch { final List<Listener> listeners=new ArrayList<>(); }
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
        this.fallback=fallback;
        this.context = context;this.decoder=decoder;
        int max = (int) Math.min(24 * 1024 * 1024, Math.max(2 * 1024 * 1024, Runtime.getRuntime().maxMemory() / 16));
        cache = new LruCache<String, Bitmap>(max) { @Override protected int sizeOf(String key, Bitmap bitmap) { return bitmap.getByteCount(); } };
        executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<Runnable>(32),
                new ThreadFactory() { @Override public Thread newThread(Runnable task) { return new Thread(task, "media-thumbnails"); } });
        context.registerComponentCallbacks(this);
    }
    public void request(MediaItem item, int requestedWidth, int requestedHeight, Cancellation token, Callback callback) {
        int width = Math.max(1, Math.min(384, requestedWidth)), height = Math.max(1, Math.min(216, requestedHeight));
        final String key = item.uri + "|" + item.modifiedMs + "|" + item.size + "|" + width + "x" + height;
        final Listener listener = new Listener(item.uri,token, callback);
        final Batch batch;
        synchronized (pending) {
            Bitmap image = cache.get(key);
            if (image != null || failures.get(key) != null) { deliver(listener, image); return; }
            Batch current=pending.get(key);
            if(current!=null){current.listeners.add(listener);bindRemoval(key,current,listener);return;}
            batch=new Batch();batch.listeners.add(listener);pending.put(key,batch);bindRemoval(key,batch,listener);
        }
        try { executor.execute(new Decode(item, width, height, key,batch)); }
        catch (java.util.concurrent.RejectedExecutionException busy) { finish(key,batch, null, false); }
    }
    private void bindRemoval(final String key,final Batch batch, final Listener listener) {
        listener.token.onCancel(new Runnable() { @Override public void run() {
            synchronized (pending) {
                if(pending.get(key)==batch){batch.listeners.remove(listener);if(batch.listeners.isEmpty())pending.remove(key);}
            }
        }});
    }
    private void deliver(final Listener listener, final Bitmap image) {
        if (listener.token.isCancelled()) return;
        synchronized(pending){deliveries.add(listener);}
        main.post(new Runnable() { @Override public void run() {
            synchronized(pending) {
                deliveries.remove(listener);
                if(!listener.invalidated && !listener.token.isCancelled())listener.callback.loaded(image);
            }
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
            Bitmap frame = null;FallbackDecoder usedFallback=null;
            try {
              try {
                if(decoder!=null)frame=decoder.decode(item,width,height);
                if (decoder==null && Build.VERSION.SDK_INT >= 29 && "content".equals(item.uri.getScheme())) {
                    try { frame = context.getContentResolver().loadThumbnail(item.uri, new Size(width, height), new CancellationSignal()); }
                    catch (Exception ignored) { }
                }
                if (decoder==null && frame == null) {
                    MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                    try {
                        retriever.setDataSource(context, item.uri);
                        if (Build.VERSION.SDK_INT >= 27) frame = retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, width, height);
                        else frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                    } finally { try { retriever.release(); } catch (Exception ignored) { } }
                }
              }catch(Exception ignored) { }
                usedFallback=fallback;
                if(frame==null&&usedFallback!=null&&!cancelled())frame=usedFallback.decode(item,width,height,this::cancelled);
                if (frame != null && (frame.getWidth() > width || frame.getHeight() > height)) {
                    float scale = Math.min(width / (float) frame.getWidth(), height / (float) frame.getHeight());
                    Bitmap smaller = Bitmap.createScaledBitmap(frame, Math.max(1, Math.round(frame.getWidth() * scale)), Math.max(1, Math.round(frame.getHeight() * scale)), true);
                    if (smaller != frame) frame.recycle(); frame = smaller;
                }
            } catch (Exception ignored) { }
            catch (OutOfMemoryError memory) { cache.evictAll(); if(frame!=null)frame.recycle(); frame=null; }
            finish(key,batch, frame, frame == null&&!cancelled(),usedFallback);
        }
    }
    public void invalidate(android.net.Uri uri) {
        String prefix = uri + "|";
        synchronized(pending) {
            for (String key : cache.snapshot().keySet()) if (key.startsWith(prefix)) cache.remove(key);
            for (String key : failures.snapshot().keySet()) if (key.startsWith(prefix)) failures.remove(key);
            for(String key:new ArrayList<>(pending.keySet()))if(key.startsWith(prefix))pending.remove(key);
            for(Listener listener:deliveries)if(uri.equals(listener.uri))listener.invalidated=true;
        }
    }
    public void clear() {
        synchronized (pending) {
            cache.evictAll();
            failures.evictAll();
        }
    }
    @Override public void onTrimMemory(int level) { if (level >= TRIM_MEMORY_RUNNING_LOW) cache.evictAll(); }
    @Override public void onLowMemory() { cache.evictAll(); }
    @Override public void onConfigurationChanged(Configuration configuration) { }
}
