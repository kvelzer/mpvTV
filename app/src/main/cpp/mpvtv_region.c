// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors
/* Bounded read-only file-region stream for libmpv. */
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#define _FILE_OFFSET_BITS 64
#define _LARGEFILE64_SOURCE
#include "mpvtv_region.h"
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <sys/stat.h>
#include <unistd.h>

struct MpvTvRegion {
    pthread_mutex_t lock;
    int fd;
    int64_t token;
    MpvTvRegionStats stats;
};
struct MpvTvRegionStream {
    MpvTvRegion *owner;
    int fd;
    int64_t start, length, position;
    atomic_int cancelled;
};
MpvTvRegion *mpvtv_region_new(void) {
    MpvTvRegion *region=calloc(1,sizeof(*region));
    if(!region)return NULL;
    if(pthread_mutex_init(&region->lock,NULL)!=0){free(region);return NULL;}
    region->fd=-1;
    region->stats.min_read_offset=region->stats.max_read_end=-1;
    return region;
}
int64_t mpvtv_region_set(MpvTvRegion *region,int fd,int64_t start,int64_t length) {
    if(!region){errno=EINVAL;return -1;}
    int duplicate=-1;
    if(fd!=-1 || start!=0 || length!=0) {
        struct stat st;
        if(fd<0 || start<0 || length<0 || start>INT64_MAX-length){errno=EINVAL;return -1;}
        duplicate=fcntl(fd,F_DUPFD_CLOEXEC,0);
        if(duplicate<0)return -1;
        int flags=fcntl(duplicate,F_GETFL);
        if(flags<0 || (flags&O_ACCMODE)==O_WRONLY || fstat(duplicate,&st)<0
            || !S_ISREG(st.st_mode) || st.st_size<0 || start+length>st.st_size) {
            close(duplicate);errno=EINVAL;return -1;
        }
    }
    pthread_mutex_lock(&region->lock);
    if(duplicate>=0 && region->token==INT64_MAX) {
        pthread_mutex_unlock(&region->lock);close(duplicate);errno=EOVERFLOW;return -1;
    }
    if(region->fd>=0)close(region->fd);
    region->fd=duplicate;
    region->stats.configured=duplicate>=0;
    if(duplicate>=0) {
        region->stats.start=start;region->stats.length=length;
        region->token++;
    }
    int64_t token=duplicate>=0?region->token:0;
    pthread_mutex_unlock(&region->lock);
    return token;
}
MpvTvRegionStream *mpvtv_region_open(MpvTvRegion *region,int64_t token) {
    if(!region || token<=0){errno=EINVAL;return NULL;}
    MpvTvRegionStream *stream=calloc(1,sizeof(*stream));
    if(!stream)return NULL;
    pthread_mutex_lock(&region->lock);
    int fd=region->fd>=0 && token==region->token?fcntl(region->fd,F_DUPFD_CLOEXEC,0):-1;
    if(fd>=0) {
        stream->owner=region;stream->fd=fd;stream->start=region->stats.start;
        stream->length=region->stats.length;atomic_init(&stream->cancelled,0);
        region->stats.active++;region->stats.opens++;
    }
    pthread_mutex_unlock(&region->lock);
    if(fd<0){free(stream);errno=EINVAL;return NULL;}
    return stream;
}
int64_t mpvtv_region_read(MpvTvRegionStream *stream,char *bytes,uint64_t size) {
    if(!stream || (!bytes&&size)){errno=EINVAL;return -1;}
    if(atomic_load(&stream->cancelled)){errno=ECANCELED;return -1;}
    uint64_t remaining=(uint64_t)(stream->length-stream->position);
    uint64_t count=size<remaining?size:remaining;
    if(count>(uint64_t)SSIZE_MAX)count=SSIZE_MAX;
    if(!count)return 0;
    int64_t offset=stream->start+stream->position;
    ssize_t n;
    do {
        if(atomic_load(&stream->cancelled)){errno=ECANCELED;return -1;}
        n=pread64(stream->fd,bytes,(size_t)count,(off64_t)offset);
    } while(n<0 && errno==EINTR);
    if(n>0) {
        if((uint64_t)n>count){errno=EIO;return -1;}
        stream->position+=n;
        MpvTvRegion *region=stream->owner;
        pthread_mutex_lock(&region->lock);
        region->stats.reads++;
        /* Saturation keeps long-running diagnostics from signed overflow. */
        region->stats.bytes_read=n>INT64_MAX-region->stats.bytes_read?INT64_MAX:region->stats.bytes_read+n;
        if(region->stats.min_read_offset<0 || offset<region->stats.min_read_offset)region->stats.min_read_offset=offset;
        if(offset+n>region->stats.max_read_end)region->stats.max_read_end=offset+n;
        if(count<size)region->stats.clamped_reads++;
        pthread_mutex_unlock(&region->lock);
    }
    return n;
}
int64_t mpvtv_region_seek(MpvTvRegionStream *stream,int64_t offset) {
    if(!stream || offset<0 || offset>stream->length){errno=EINVAL;return -1;}
    if(atomic_load(&stream->cancelled)){errno=ECANCELED;return -1;}
    stream->position=offset;
    pthread_mutex_lock(&stream->owner->lock);stream->owner->stats.seeks++;pthread_mutex_unlock(&stream->owner->lock);
    return offset;
}
int64_t mpvtv_region_size(MpvTvRegionStream *stream){return stream?stream->length:-1;}
void mpvtv_region_cancel(MpvTvRegionStream *stream){if(stream)atomic_store(&stream->cancelled,1);}
void mpvtv_region_close(MpvTvRegionStream *stream) {
    if(!stream)return;
    close(stream->fd);
    pthread_mutex_lock(&stream->owner->lock);
    stream->owner->stats.active--;stream->owner->stats.closes++;
    pthread_mutex_unlock(&stream->owner->lock);
    free(stream);
}
void mpvtv_region_stats(MpvTvRegion *region,MpvTvRegionStats *stats) {
    pthread_mutex_lock(&region->lock);*stats=region->stats;pthread_mutex_unlock(&region->lock);
}
void mpvtv_region_free(MpvTvRegion *region) {
    if(!region)return;
    if(region->fd>=0)close(region->fd);
    pthread_mutex_destroy(&region->lock);free(region);
}
