// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.res.Configuration;
import android.media.MediaMetadataRetriever;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import java.util.*;
import java.util.concurrent.*;

/** Visible-row metadata: one worker, bounded queue/cache, versioned identity and stale delivery rejection. */
public final class MetadataRepository implements ComponentCallbacks2 {
    public interface Callback { void loaded(MediaItem item); }
    interface Reader { MediaItem read(MediaItem item); }
    public interface CancelCheck { boolean cancelled(); }
    public interface SourceReader { MediaItem read(MediaItem item,CancelCheck cancel)throws Exception; }
    private static MetadataRepository shared;
    public static synchronized MetadataRepository get(Context context) {
        if(shared==null)shared=new MetadataRepository(context.getApplicationContext(),null);
        return shared;
    }
    public static synchronized MetadataRepository get(Context context,SourceReader reader){
        MetadataRepository value=get(context);if(reader!=null)value.sourceReader=reader;return value;
    }
    private volatile SourceReader sourceReader;
    private final Context context;
    private final Reader reader;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final LruCache<String,Details> cache=new LruCache<>(256);
    private final Map<String,Batch> pending=new HashMap<>();
    private final List<Listener> deliveries=new ArrayList<>();
    private final ThreadPoolExecutor executor;
    private static final class Details {
        final long duration;final int width,height;final float rate;
        Details(MediaItem item){duration=item.durationMs;width=item.width;height=item.height;rate=item.frameRate;}
        MediaItem apply(MediaItem item){return apply(item,false);}
        MediaItem apply(MediaItem item,boolean rateRequired){return new MediaItem(item.uri,item.name,item.mimeType,item.parent,item.size,item.modifiedMs,
            item.durationMs>0?item.durationMs:duration,item.width>0?item.width:width,item.height>0?item.height:height,
            rateRequired?rate:item.frameRate>0?item.frameRate:rate,item.file);}
    }
    private static final class Listener {
        final MediaItem item;final Cancellation token;final Callback callback;final boolean rateRequired;boolean invalidated;
        Listener(MediaItem item,Cancellation token,Callback callback,boolean rateRequired){this.item=item;this.token=token;this.callback=callback;this.rateRequired=rateRequired;}
    }
    private static final class Batch {final List<Listener> listeners=new ArrayList<>();Runnable task;}
    MetadataRepository(Context context,Reader reader){this(context,reader,null);}
    MetadataRepository(Context context,Reader reader,SourceReader source){
        this.context=context.getApplicationContext();this.reader=reader;this.sourceReader=source;
        this.executor=new ThreadPoolExecutor(1,1,15L,TimeUnit.SECONDS,
            new ArrayBlockingQueue<Runnable>(32),task->{Thread t=new Thread(task,"media-metadata");t.setDaemon(true);return t;});
        this.executor.allowCoreThreadTimeOut(true);
        this.context.registerComponentCallbacks(this);
    }
    private static String key(MediaItem item){return item.uri+"|"+item.modifiedMs+"|"+item.size;}
    public void request(MediaItem item,Cancellation token,Callback callback){request(item,token,callback,false);}
    public void requestWithFrameRate(MediaItem item,Cancellation token,Callback callback){request(item,token,callback,true);}
    private void request(MediaItem item,Cancellation token,Callback callback,boolean rateRequired){
        String key=key(item)+(rateRequired?"|rate":"");Listener listener=new Listener(item,token,callback,rateRequired);Batch batch;Runnable task;
        synchronized(pending){
            if(token.isCancelled())return;
            Details found=cache.get(key);if(found!=null){deliver(listener,found);return;}
            Batch old=pending.get(key);if(old!=null){old.listeners.add(listener);bindRemoval(key,old,listener);return;}
            batch=new Batch();task=()->decode(item,key,batch,rateRequired);batch.task=task;
            batch.listeners.add(listener);pending.put(key,batch);bindRemoval(key,batch,listener);
        }
        try{executor.execute(task);}
        catch(RejectedExecutionException busy){finish(key,batch,null);}
    }
    private void bindRemoval(String key,Batch batch,Listener listener){listener.token.onCancel(()->{
        Runnable toRemove=null;
        synchronized(pending){if(pending.get(key)==batch){batch.listeners.remove(listener);if(batch.listeners.isEmpty()){pending.remove(key);toRemove=batch.task;}}}
        if(toRemove!=null)executor.remove(toRemove);
    });}
    private void decode(MediaItem item,String key,Batch batch,boolean rateRequired){
        synchronized(pending){if(pending.get(key)!=batch)return;}
        Details details;
        try{
            Details base;synchronized(pending){base=cache.get(key(item));}
            MediaItem result;
            if(base!=null){
                result=base.apply(item);
                if(rateRequired&&reader==null&&result.frameRate<=0){
                    float fps=platformFrameRate(context,item);
                    if(fps>0)result=new MediaItem(result.uri,result.name,result.mimeType,result.parent,result.size,result.modifiedMs,result.durationMs,result.width,result.height,fps,result.file);
                }
            } else {
                result=reader==null?read(context,item,rateRequired):reader.read(item);
            }
            if(!sameVersion(result,item))result=item;
            SourceReader source=sourceReader;
            if(source!=null&&(rateRequired||result.durationMs==0||result.width==0||result.height==0)){
                synchronized(pending){if(pending.get(key)!=batch)return;}
                try{
                    MediaItem extra=source.read(item,()->{synchronized(pending){return pending.get(key)!=batch||Thread.currentThread().isInterrupted();}});
                    if(sameVersion(extra,item))result=merge(result,extra,rateRequired);
                }catch(Exception ignored){}
            }
            details=new Details(result);
        }catch(RuntimeException ignored){details=new Details(item);}
        finish(key,batch,details);
    }
    private void finish(String key,Batch batch,Details details){
        synchronized(pending){
            if(pending.get(key)!=batch)return;pending.remove(key);
            if(details!=null){cache.put(key,details);if(key.endsWith("|rate"))cache.put(key.substring(0,key.length()-5),details);}
            for(Listener listener:batch.listeners)deliver(listener,details);
        }
    }
    private void deliver(Listener listener,Details details){
        if(listener.token.isCancelled())return;
        synchronized(pending){deliveries.add(listener);}
        main.post(()->{
            boolean active;
            synchronized(pending){
                deliveries.remove(listener);
                active=!listener.invalidated&&!listener.token.isCancelled();
            }
            if(active)listener.callback.loaded(details==null?listener.item:details.apply(listener.item,listener.rateRequired));
        });
    }
    public void invalidate(android.net.Uri uri){String prefix=uri+"|";List<Runnable> queued=new ArrayList<>();synchronized(pending){
        for(String key:cache.snapshot().keySet())if(key.startsWith(prefix))cache.remove(key);
        for(String key:new ArrayList<>(pending.keySet()))if(key.startsWith(prefix)){Batch b=pending.remove(key);if(b!=null&&b.task!=null)queued.add(b.task);}
        for(Listener listener:deliveries)if(uri.equals(listener.item.uri))listener.invalidated=true;
    }for(Runnable task:queued)executor.remove(task);}
    private static boolean sameVersion(MediaItem value,MediaItem item){return value!=null&&value.uri.equals(item.uri)&&value.size==item.size&&value.modifiedMs==item.modifiedMs;}
    private static MediaItem merge(MediaItem base,MediaItem extra,boolean rateRequired){
        return new MediaItem(base.uri,base.name,base.mimeType,base.parent,base.size,base.modifiedMs,
            base.durationMs>0?base.durationMs:extra.durationMs,base.width>0?base.width:extra.width,
            base.height>0?base.height:extra.height,rateRequired&&extra.frameRate>0?extra.frameRate:base.frameRate>0?base.frameRate:extra.frameRate,base.file);
    }
    public MediaItem readBlocking(MediaItem item){
        MediaItem base=read(context,item,true);SourceReader source=sourceReader;
        if(source!=null)try{MediaItem extra=source.read(item,()->Thread.currentThread().isInterrupted());if(sameVersion(extra,item))return merge(base,extra,true);}catch(Exception ignored){}
        return base;
    }
    /** Blocking platform read shared with explicit MediaRepository metadata callers. Never invoke on the UI thread. */
    static MediaItem read(Context context,MediaItem item){return read(context,item,true);}
    static MediaItem read(Context context,MediaItem item,boolean readFrameRate){
        MediaMetadataRetriever retriever=new MediaMetadataRetriever();
        try{
            retriever.setDataSource(context,item.uri);float rate=0;
            if(Build.VERSION.SDK_INT>=23)try{String value=retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE);rate=value==null?0:Float.parseFloat(value);}catch(RuntimeException ignored){}
            if(Float.isNaN(rate)||Float.isInfinite(rate)||rate<0)rate=0;
            if(readFrameRate&&rate<=0)rate=platformFrameRate(context,item);
            return new Details(item).apply(new MediaItem(item.uri,item.name,item.mimeType,item.parent,item.size,item.modifiedMs,
                number(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)),
                (int)Math.min(Integer.MAX_VALUE,number(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH))),
                (int)Math.min(Integer.MAX_VALUE,number(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT))),rate,item.file));
        }catch(RuntimeException ignored){return item;}
        finally{try{retriever.release();}catch(Exception ignored){}}
    }
    private static float platformFrameRate(Context context,MediaItem item){
        MediaExtractor extractor=new MediaExtractor();
        try{
            extractor.setDataSource(context,item.uri,null);
            for(int i=0;i<extractor.getTrackCount();i++){
                MediaFormat format=extractor.getTrackFormat(i);
                if(format.getString(MediaFormat.KEY_MIME).startsWith("video/")&&format.containsKey(MediaFormat.KEY_FRAME_RATE)){
                    try{return Math.max(0,format.getInteger(MediaFormat.KEY_FRAME_RATE));}
                    catch(ClassCastException floating){float value=format.getFloat(MediaFormat.KEY_FRAME_RATE);return Float.isNaN(value)||Float.isInfinite(value)?0:Math.max(0,value);}
                }
            }
        }catch(Exception ignored){}finally{try{extractor.release();}catch(RuntimeException ignored){}}
        return 0;
    }
    private static long number(String value){try{return Math.max(0,Long.parseLong(value));}catch(RuntimeException ignored){return 0;}}
    @Override public void onTrimMemory(int level){
        if(level>=TRIM_MEMORY_RUNNING_LOW)synchronized(pending){cache.evictAll();}
        else if(level>=TRIM_MEMORY_RUNNING_MODERATE)synchronized(pending){cache.trimToSize(cache.maxSize()/2);}
    }
    @Override public void onLowMemory(){synchronized(pending){cache.evictAll();}}
    @Override public void onConfigurationChanged(Configuration config){}
}
