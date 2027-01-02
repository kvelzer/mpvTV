// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.player;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.SystemClock;
import java.nio.ByteBuffer;
import io.github.kvelzer.mpvtv.core.MediaItem;
import io.github.kvelzer.mpvtv.core.ThumbnailRepository;

/** Local/provider thumbnail fallback using the same source-built software renderer as playback. */
public final class SourceThumbnailDecoder implements ThumbnailRepository.FallbackDecoder {
    private final Context context;
    public SourceThumbnailDecoder(Context context){this.context=context.getApplicationContext();}
    @Override public Bitmap decode(MediaItem item,int width,int height,ThumbnailRepository.CancelCheck cancel)throws Exception {
        // The existing engine owns read-only provider FDs through release; network input URIs stay out.
        if(!("file".equals(item.uri.getScheme())||"content".equals(item.uri.getScheme()))||cancel.cancelled()||!MpvEngine.available())return null;
        // Defer fallback software decoding for >4 GiB files while 32-bit playback is active without poisoning the failure cache.
        if(!io.github.kvelzer.mpvtv.core.BufferPolicy.is64BitProcess() && item.size > 4L * 1024 * 1024 * 1024 && PlaybackSession.current() != null)
            throw new ThumbnailRepository.DeferredDecodeException();
        width=Math.max(1,Math.min(384,width));height=Math.max(1,Math.min(216,height));
        ImageReader reader=null;MpvEngine engine=null;
        try {
            reader=ImageReader.newInstance(width,height,PixelFormat.RGBX_8888,2);
            if(cancel.cancelled())return null;
            engine=new MpvEngine(context,"SW");engine.enableSoftwareRenderer();engine.disableNetworkCache();
            engine.setOption("audio","no");engine.setOption("sid","no");
            engine.setOption("vd-lavc-threads","1");
            engine.setOption("vd-lavc-skiploopfilter","all");
            engine.setOption("vd-lavc-fast","yes");
            engine.setOption("vd-lavc-skipframe","nonkey");
            engine.setSurface(reader.getSurface());
            if(cancel.cancelled())return null;
            engine.open(item.uri);engine.play();
            long end=SystemClock.elapsedRealtime()+3000;boolean loaded=false;
            while(!cancel.cancelled()&&SystemClock.elapsedRealtime()<end){
                for(int i=0;i<8;i++){
                    String event=engine.pollEvent();if(event==null)break;
                    if("file-loaded".equals(event))loaded=true;
                    if(event.startsWith("error:"))return null;
                }
                Image image=reader.acquireLatestImage();
                if(image!=null)try {
                    if(!loaded||engine.position()<=0)continue;
                    if(image.getFormat()!=PixelFormat.RGBX_8888||image.getWidth()!=width||image.getHeight()!=height||image.getPlanes().length!=1)return null;
                    Image.Plane plane=image.getPlanes()[0];ByteBuffer data=plane.getBuffer();int stride=plane.getRowStride(),pixel=plane.getPixelStride();
                    if(pixel!=4||stride<width*pixel||data.limit()<(height-1)*stride+width*pixel)return null;
                    int[] colors=new int[width*height];
                    for(int y=0;y<height;y++){
                        if(cancel.cancelled())return null;
                        for(int x=0;x<width;x++){
                            int offset=y*stride+x*pixel;
                            colors[y*width+x]=0xff000000|((data.get(offset)&255)<<16)|((data.get(offset+1)&255)<<8)|(data.get(offset+2)&255);
                        }
                    }
                    if(cancel.cancelled())return null;
                    return Bitmap.createBitmap(colors,width,height,Bitmap.Config.ARGB_8888);
                }finally{image.close();}
                SystemClock.sleep(15);
            }
            return null;
        }finally{
            try{if(engine!=null)engine.release();}finally{if(reader!=null)reader.close();}
        }
    }
}
