// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#define _FILE_OFFSET_BITS 64
#define _LARGEFILE64_SOURCE
#include "mpvtv_region.h"
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <dirent.h>
#include <pthread.h>
static int checks;
#define CHECK(v) do {checks++;if(!(v)){fprintf(stderr,"FAIL line%d: %s errno%d\n",__LINE__,#v,errno);exit(1);}}while(0)
static int fd_count(void){DIR *d=opendir("/proc/self/fd");CHECK(d);int n=0;struct dirent *e;while((e=readdir(d)))if(e->d_name[0]!='.')n++;closedir(d);return n;}
static void *cancel(void *cookie){mpvtv_region_cancel(cookie);return NULL;}
int main(void){
 int initial=fd_count();char path[]="/tmp/mpvtv-region-host-XXXXXX";int source=mkstemp(path);CHECK(source>=0);
 unsigned char backing[1024];for(int i=0;i<1024;i++)backing[i]=(unsigned char)(i*31+17);CHECK(write(source,backing,1024)==1024);
 MpvTvRegion *r=mpvtv_region_new();CHECK(r);int64_t token=mpvtv_region_set(r,source,128,777);CHECK(token>0);CHECK(fd_count()==initial+2);
 CHECK(mpvtv_region_open(r,0)==NULL);CHECK(mpvtv_region_open(r,token+1)==NULL);
 MpvTvRegionStream *a=mpvtv_region_open(r,token),*b=mpvtv_region_open(r,token);CHECK(a&&b);CHECK(fd_count()==initial+4);
 CHECK(close(source)==0);CHECK(mpvtv_region_size(a)==777);char out[2048];memset(out,0xa5,sizeof(out));
 CHECK(mpvtv_region_read(a,out,sizeof(out))==777);CHECK(memcmp(out,backing+128,777)==0);CHECK((unsigned char)out[777]==0xa5);CHECK(mpvtv_region_read(a,out,1)==0);
 CHECK(mpvtv_region_read(b,out,13)==13);CHECK(memcmp(out,backing+128,13)==0);CHECK(mpvtv_region_seek(b,776)==776);CHECK(mpvtv_region_read(b,out,20)==1);CHECK((unsigned char)out[0]==backing[904]);
 CHECK(mpvtv_region_seek(b,-1)<0);CHECK(mpvtv_region_seek(b,778)<0);CHECK(mpvtv_region_seek(b,777)==777);CHECK(mpvtv_region_read(b,out,1)==0);CHECK(mpvtv_region_seek(b,0)==0);CHECK(mpvtv_region_read(b,NULL,1)<0);CHECK(mpvtv_region_read(b,NULL,0)==0);
 MpvTvRegionStats s;mpvtv_region_stats(r,&s);CHECK(s.start==128&&s.length==777&&s.configured==1&&s.active==2&&s.opens==2&&s.closes==0);CHECK(s.min_read_offset==128&&s.max_read_end==905&&s.clamped_reads==2);CHECK(s.bytes_read==791);
 CHECK(mpvtv_region_set(r,-1,0,0)==0);CHECK(mpvtv_region_open(r,token)==NULL);CHECK(mpvtv_region_seek(a,0)==0);CHECK(mpvtv_region_read(a,out,777)==777);CHECK(memcmp(out,backing+128,777)==0);
 mpvtv_region_close(a);mpvtv_region_close(b);mpvtv_region_stats(r,&s);CHECK(s.active==0&&s.opens==s.closes&&s.configured==0);CHECK(fd_count()==initial);
 source=open(path,O_RDONLY);CHECK(source>=0);int before=fd_count();
 CHECK(mpvtv_region_set(r,source,-1,1)<0);CHECK(mpvtv_region_set(r,source,0,-1)<0);CHECK(mpvtv_region_set(r,source,INT64_MAX,1)<0);CHECK(mpvtv_region_set(r,source,1024,1)<0);CHECK(mpvtv_region_set(r,source,1025,0)<0);CHECK(mpvtv_region_set(r,-2,0,0)<0);CHECK(fd_count()==before);
 int writeonly=open(path,O_WRONLY);CHECK(writeonly>=0);CHECK(mpvtv_region_set(r,writeonly,0,1)<0);close(writeonly);
 int directory=open("/tmp",O_RDONLY|O_DIRECTORY);CHECK(directory>=0);CHECK(mpvtv_region_set(r,directory,0,0)<0);close(directory);
 int pipefds[2];CHECK(pipe(pipefds)==0);CHECK(mpvtv_region_set(r,pipefds[0],0,1)<0);close(pipefds[0]);close(pipefds[1]);
 int64_t newer=mpvtv_region_set(r,source,0,1);CHECK(newer>token);CHECK(mpvtv_region_open(r,token)==NULL);a=mpvtv_region_open(r,newer);CHECK(a);pthread_t thread;CHECK(pthread_create(&thread,NULL,cancel,a)==0);CHECK(pthread_join(thread,NULL)==0);CHECK(mpvtv_region_read(a,out,1)<0&&errno==ECANCELED);CHECK(mpvtv_region_seek(a,0)<0&&errno==ECANCELED);mpvtv_region_close(a);
 token=mpvtv_region_set(r,source,1024,0);CHECK(token>newer);a=mpvtv_region_open(r,token);CHECK(a);CHECK(mpvtv_region_size(a)==0&&mpvtv_region_read(a,out,1)==0&&mpvtv_region_seek(a,0)==0&&mpvtv_region_seek(a,1)<0);mpvtv_region_close(a);close(source);
 source=open(path,O_RDWR);CHECK(source>=0);int64_t high=INT64_C(5)*1024*1024*1024+7;CHECK(ftruncate(source,(off_t)(high+1))==0);CHECK(pwrite64(source,"Z",1,(off64_t)high)==1);token=mpvtv_region_set(r,source,high,1);CHECK(token>0);a=mpvtv_region_open(r,token);CHECK(a);CHECK(mpvtv_region_read(a,out,2)==1&&out[0]=='Z'&&mpvtv_region_read(a,out,1)==0);mpvtv_region_close(a);close(source);
 CHECK(mpvtv_region_set(r,-1,0,0)==0);mpvtv_region_stats(r,&s);CHECK(s.active==0&&s.configured==0&&s.opens==s.closes);mpvtv_region_free(r);CHECK(unlink(path)==0);CHECK(fd_count()==initial);
 printf("Bounded region core: %d checks passed; actual canary bytes, fd ownership, token invalidation, cancellation and5GiB sparse offset\n",checks);return 0;
}
