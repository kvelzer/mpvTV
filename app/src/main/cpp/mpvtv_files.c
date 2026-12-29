// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors
#define _GNU_SOURCE
#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/fs.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

/* Byte arrays are explicit UTF-8, never JNI's modified-UTF8 string encoding. */
static char *path_bytes(JNIEnv *env,jbyteArray input,int limit,int leaf,int *error) {
    if(!input){*error=EINVAL;return NULL;}
    jsize length=(*env)->GetArrayLength(env,input);
    if(length<1){*error=EINVAL;return NULL;}
    if(length>limit){*error=ENAMETOOLONG;return NULL;}
    char *text=malloc((size_t)length+1);
    if(!text){*error=ENOMEM;return NULL;}
    (*env)->GetByteArrayRegion(env,input,0,length,(jbyte *)text);
    if((*env)->ExceptionCheck(env)){free(text);return NULL;}
    text[length]=0;
    if(memchr(text,0,(size_t)length) || (leaf &&
       (strchr(text,'/') || strchr(text,'\\') || !strcmp(text,".") || !strcmp(text,"..")))) {
        free(text);*error=EINVAL;return NULL;
    }
    return text;
}

JNIEXPORT jint JNICALL
Java_io_github_kvelzer_mpvtv_core_NativeFileOps_nativeApiVersion(JNIEnv *env,jclass type) {
    (void)env;(void)type;return 2;
}

JNIEXPORT jlongArray JNICALL
Java_io_github_kvelzer_mpvtv_core_NativeFileOps_nativeRenameDirectory(JNIEnv *env,jclass type,
    jbyteArray parent_bytes,jbyteArray source_bytes,jbyteArray target_bytes,
    jlong parent_device,jlong parent_inode,jlong source_device,jlong source_inode) {
    (void)type;
    /* Allocate every Java/native buffer before any filesystem mutation. */
    jlongArray reply=(*env)->NewLongArray(env,8);
    if(!reply)return NULL;
    jlong values[8]={0};
    int error=0,fd=-1;
    char *parent=NULL,*source=NULL,*target=NULL;
    parent=path_bytes(env,parent_bytes,PATH_MAX-1,0,&error);
    if(!parent)goto done;
    source=path_bytes(env,source_bytes,NAME_MAX,1,&error);
    if(!source)goto done;
    target=path_bytes(env,target_bytes,NAME_MAX,1,&error);
    if(!target)goto done;
    if(parent[0]!='/' || !strcmp(source,target)){error=EINVAL;goto done;}
    fd=open(parent,O_RDONLY|O_DIRECTORY|O_CLOEXEC|O_NOFOLLOW);
    if(fd<0){error=errno;goto done;}
    struct stat directory,before,after;
    if(fstat(fd,&directory)<0){error=errno;goto done;}
    values[2]=(jlong)directory.st_dev;values[3]=(jlong)directory.st_ino;
    if((uint64_t)directory.st_dev!=(uint64_t)parent_device ||
       (uint64_t)directory.st_ino!=(uint64_t)parent_inode){error=ESTALE;goto done;}
    if(fstatat(fd,source,&before,AT_SYMLINK_NOFOLLOW)<0){error=errno;goto done;}
    values[4]=(jlong)before.st_dev;values[5]=(jlong)before.st_ino;
    if(!S_ISDIR(before.st_mode)){error=ENOTDIR;goto done;}
    if((uint64_t)before.st_dev!=(uint64_t)source_device ||
       (uint64_t)before.st_ino!=(uint64_t)source_inode){error=ESTALE;goto done;}
    /* API21 has syscall(); the newer libc renameat2 symbol is deliberately absent. */
    if(syscall(__NR_renameat2,fd,source,fd,target,RENAME_NOREPLACE)<0){error=errno;goto done;}
    values[0]=2; /* Physical success is never relabelled as an unmodified refusal. */
    if(fstatat(fd,target,&after,AT_SYMLINK_NOFOLLOW)<0){error=errno;goto done;}
    values[6]=(jlong)after.st_dev;values[7]=(jlong)after.st_ino;
    if(!S_ISDIR(after.st_mode) || after.st_dev!=before.st_dev || after.st_ino!=before.st_ino){error=ESTALE;goto done;}
    values[0]=1;
done:
    if(fd>=0)close(fd);
    free(parent);free(source);free(target);
    if((*env)->ExceptionCheck(env))return NULL;
    values[1]=error;
    (*env)->SetLongArrayRegion(env,reply,0,8,values);
    return reply;
}

/* Checked regular-file unlink; durable intent/metadata recovery belongs to the caller. */
JNIEXPORT jlongArray JNICALL
Java_io_github_kvelzer_mpvtv_core_NativeFileOps_nativeUnlinkFile(JNIEnv *env,jclass type,
    jbyteArray parent_bytes,jbyteArray name_bytes,
    jlong parent_device,jlong parent_inode,jlong source_device,jlong source_inode,
    jlong source_size,jlong source_mtime) {
    (void)type;
    jlongArray reply=(*env)->NewLongArray(env,9);
    if(!reply)return NULL;
    jlong values[9]={0};values[8]=-1;
    int error=0,parent_fd=-1,file_fd=-1;
    char *parent=NULL,*name=NULL;
    parent=path_bytes(env,parent_bytes,PATH_MAX-1,0,&error);if(!parent)goto done;
    name=path_bytes(env,name_bytes,NAME_MAX,1,&error);if(!name)goto done;
    if(parent[0]!='/'||source_size<0){error=EINVAL;goto done;}
    parent_fd=open(parent,O_RDONLY|O_DIRECTORY|O_CLOEXEC|O_NOFOLLOW);
    if(parent_fd<0){error=errno;goto done;}
    struct stat directory,before,pinned,current,after;
    if(fstat(parent_fd,&directory)<0){error=errno;goto done;}
    values[2]=(jlong)directory.st_dev;values[3]=(jlong)directory.st_ino;
    if((uint64_t)directory.st_dev!=(uint64_t)parent_device||(uint64_t)directory.st_ino!=(uint64_t)parent_inode){error=ESTALE;goto done;}
    if(fstatat(parent_fd,name,&before,AT_SYMLINK_NOFOLLOW)<0){error=errno;goto done;}
    values[4]=(jlong)before.st_dev;values[5]=(jlong)before.st_ino;values[6]=(jlong)before.st_size;values[7]=(jlong)before.st_mtime;
    if(!S_ISREG(before.st_mode)){error=EINVAL;goto done;}
    if(before.st_nlink!=1){error=EMLINK;goto done;}
    if((uint64_t)before.st_dev!=(uint64_t)source_device||(uint64_t)before.st_ino!=(uint64_t)source_inode||before.st_size!=source_size||before.st_mtime!=source_mtime){error=ESTALE;goto done;}
    /* Retain the exact file to distinguish verified unlink from a raced name substitution. */
    file_fd=openat(parent_fd,name,O_RDONLY|O_NONBLOCK|O_CLOEXEC|O_NOFOLLOW);
    if(file_fd<0){error=errno;goto done;}
    if(fstat(file_fd,&pinned)<0||fstatat(parent_fd,name,&current,AT_SYMLINK_NOFOLLOW)<0){error=errno;goto done;}
    if(!S_ISREG(pinned.st_mode)||!S_ISREG(current.st_mode)||pinned.st_dev!=before.st_dev||pinned.st_ino!=before.st_ino||pinned.st_size!=before.st_size||pinned.st_mtime!=before.st_mtime||pinned.st_nlink!=1||current.st_dev!=pinned.st_dev||current.st_ino!=pinned.st_ino||current.st_size!=pinned.st_size||current.st_mtime!=pinned.st_mtime||current.st_nlink!=1){error=ESTALE;goto done;}
    /* Linux has no conditional compare-and-unlink. A final-check/name race remains
       explicitly unverified; callers must retain their durable operation record. */
    if(unlinkat(parent_fd,name,0)<0){error=errno;goto done;}
    values[0]=2;
    if(fstat(file_fd,&after)<0){error=errno;goto done;}
    values[8]=(jlong)after.st_nlink;
    if(after.st_dev!=pinned.st_dev||after.st_ino!=pinned.st_ino||after.st_nlink!=0||after.st_size!=pinned.st_size||after.st_mtime!=pinned.st_mtime){error=ESTALE;goto done;}
    /* The retained object is gone; refuse verified completion if another name
       now occupies the target. This is an observation, not an atomic race barrier. */
    if(fstatat(parent_fd,name,&current,AT_SYMLINK_NOFOLLOW)==0){error=ESTALE;goto done;}
    if(errno!=ENOENT){error=errno;goto done;}
    values[0]=1;
done:
    if(file_fd>=0)close(file_fd);if(parent_fd>=0)close(parent_fd);
    free(parent);free(name);
    if((*env)->ExceptionCheck(env))return NULL;
    values[1]=error;(*env)->SetLongArrayRegion(env,reply,0,9,values);return reply;
}
