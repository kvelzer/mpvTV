// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors
/* JNI bridge between mpvTV and source-built libmpv. */
#include <jni.h>
#include <mpv/client.h>
#include <mpv/stream_cb.h>
#include <mpv/render.h>
#include <android/native_window_jni.h>
#include <pthread.h>
#include <libavcodec/jni.h>
#include <android/log.h>
#include <stdint.h>
#include <stdlib.h>
#include <stdio.h>
#include <string.h>
#include "mpvtv_clock.h"
#include "mpvtv_region.h"
#include <errno.h>
#include <inttypes.h>
#include <math.h>

/* The rendering thread uses only render APIs. It never waits for a client API
   caller or holds our mutex while rendering; advanced-control forbids that cycle. */
typedef struct {
    mpv_render_context *context;
    pthread_t thread;
    pthread_mutex_t mutex;
    pthread_cond_t condition;
    ANativeWindow *window;
    int stop, wake, redraw;
    unsigned long long generation, posted_generation, posted, skipped, failures;
    int width, height, stride, format, last_error;
} SoftwareVideo;

static void software_wake(void *opaque) {
    SoftwareVideo *video = opaque;
    pthread_mutex_lock(&video->mutex);
    video->wake = 1;
    pthread_cond_signal(&video->condition);
    pthread_mutex_unlock(&video->mutex);
}

static int software_skip(SoftwareVideo *video) {
    int skip = 1, block = 0;
    mpv_render_param parameters[] = {
        {MPV_RENDER_PARAM_SKIP_RENDERING, &skip},
        {MPV_RENDER_PARAM_BLOCK_FOR_TARGET_TIME, &block}, {0}
    };
    int error = mpv_render_context_render(video->context, parameters);
    mpv_render_context_report_swap(video->context);
    return error;
}

static void *software_run(void *opaque) {
    SoftwareVideo *video = opaque;
    for (;;) {
        pthread_mutex_lock(&video->mutex);
        while (!video->wake && !video->stop)
            pthread_cond_wait(&video->condition, &video->mutex);
        if (video->stop) {
            pthread_mutex_unlock(&video->mutex);
            break;
        }
        video->wake = 0;
        int redraw = video->redraw;
        video->redraw = 0;
        ANativeWindow *window = video->window;
        unsigned long long generation = video->generation;
        if (window) ANativeWindow_acquire(window);
        pthread_mutex_unlock(&video->mutex);
        uint64_t update = mpv_render_context_update(video->context);
        if (!(update & MPV_RENDER_UPDATE_FRAME) && !redraw) {
            if (window) ANativeWindow_release(window);
            continue;
        }
        int error = 0, posted = 0;
        ANativeWindow_Buffer buffer = {0};
        if (!window) {
            error = software_skip(video);
        } else {
            error = ANativeWindow_lock(window, &buffer, NULL);
            if (error >= 0) {
                size_t stride = (size_t)buffer.stride * 4;
                int size[] = {buffer.width, buffer.height}, block = 0;
                if (buffer.width <= 0 || buffer.height <= 0 || !buffer.bits
                    || buffer.stride < buffer.width || buffer.format != WINDOW_FORMAT_RGBX_8888
                    || (uintptr_t)buffer.bits % 4) {
                    error = MPV_ERROR_INVALID_PARAMETER;
                    software_skip(video);
                } else {
                    mpv_render_param parameters[] = {
                        {MPV_RENDER_PARAM_SW_SIZE, size},
                        {MPV_RENDER_PARAM_SW_FORMAT, "rgb0"},
                        {MPV_RENDER_PARAM_SW_STRIDE, &stride},
                        {MPV_RENDER_PARAM_SW_POINTER, buffer.bits},
                        {MPV_RENDER_PARAM_BLOCK_FOR_TARGET_TIME, &block}, {0}
                    };
                    error = mpv_render_context_render(video->context, parameters);
                }
                int submitted = ANativeWindow_unlockAndPost(window);
                if (error >= 0) error = submitted;
                if (error >= 0) {
                    posted = 1;
                    mpv_render_context_report_swap(video->context);
                }
            } else {
                // A removed window can reject a lock. Consume the requested
                // frame so audio/client commands can continue until reattach.
                software_skip(video);
            }
        }
        pthread_mutex_lock(&video->mutex);
        if (posted) {
            video->posted++;
            video->posted_generation = generation;
            video->width = buffer.width;
            video->height = buffer.height;
            video->stride = buffer.stride;
            video->format = buffer.format;
        } else video->skipped++;
        if (error < 0) { video->failures++; video->last_error = error; }
        pthread_mutex_unlock(&video->mutex);
        if (window) ANativeWindow_release(window);
    }
    mpv_render_context_set_update_callback(video->context, NULL, NULL);
    mpv_render_context_free(video->context);
    return NULL;
}

static SoftwareVideo *software_create(mpv_handle *client) {
    SoftwareVideo *video = calloc(1, sizeof(*video));
    if (!video) return NULL;
    if (pthread_mutex_init(&video->mutex, NULL) != 0) { free(video); return NULL; }
    if (pthread_cond_init(&video->condition, NULL) != 0) {
        pthread_mutex_destroy(&video->mutex); free(video); return NULL;
    }
    int advanced = 1;
    mpv_render_param parameters[] = {
        {MPV_RENDER_PARAM_API_TYPE, MPV_RENDER_API_TYPE_SW},
        {MPV_RENDER_PARAM_ADVANCED_CONTROL, &advanced}, {0}
    };
    int error = mpv_render_context_create(&video->context, client, parameters);
    if (error < 0) goto fail;
    mpv_render_context_set_update_callback(video->context, software_wake, video);
    if (pthread_create(&video->thread, NULL, software_run, video) != 0) {
        mpv_render_context_set_update_callback(video->context, NULL, NULL);
        mpv_render_context_free(video->context);
        goto fail;
    }
    return video;
fail:
    pthread_cond_destroy(&video->condition);
    pthread_mutex_destroy(&video->mutex);
    free(video);
    return NULL;
}

/* Takes ownership of one acquired native-window reference. */
static void software_window(SoftwareVideo *video, ANativeWindow *window) {
    pthread_mutex_lock(&video->mutex);
    ANativeWindow *previous = video->window;
    video->window = window;
    video->generation++;
    video->redraw = video->wake = 1;
    pthread_cond_signal(&video->condition);
    pthread_mutex_unlock(&video->mutex);
    if (previous) ANativeWindow_release(previous);
}

static void software_close(SoftwareVideo *video) {
    pthread_mutex_lock(&video->mutex);
    video->stop = 1;
    pthread_cond_signal(&video->condition);
    pthread_mutex_unlock(&video->mutex);
    pthread_join(video->thread, NULL);
    if (video->window) ANativeWindow_release(video->window);
    pthread_cond_destroy(&video->condition);
    pthread_mutex_destroy(&video->mutex);
    free(video);
}

static const char *const observed_properties[] = {
    "time-pos", "duration", "pause", "dwidth", "dheight", "sub-text", "secondary-sub-text",
    "aid", "vid", "sid", "secondary-sid", "paused-for-cache", "cache-buffering-state",
    "demuxer-cache-time", "demuxer-cache-duration", "cache-speed"
};
#define OBSERVED_COUNT (sizeof(observed_properties) / sizeof(observed_properties[0]))
#define OBSERVED_BASE 0x1000
#define TRACKS_OBSERVER 0x2000

typedef struct {
    pthread_mutex_t cache_mutex;
    uint64_t cache_seq;
    uint64_t prop_seq[OBSERVED_COUNT];
    char *cached[OBSERVED_COUNT];
    char *configured_vo;
    char last_error_log[256];
    mpv_handle *mpv;
    MpvTvRegion *region;
    jobject surface;
    int initialized;
    int cache_mode;
    int software_mode;
    SoftwareVideo *software;
    ANativeWindow *pending_window;
} MpvTvPlayer;

static void update_cached_property(MpvTvPlayer *state, size_t index, const char *value) {
    char *copy = value ? strdup(value) : NULL;
    pthread_mutex_lock(&state->cache_mutex);
    free(state->cached[index]);
    state->cached[index] = copy;
    state->cache_seq++;
    state->prop_seq[index] = state->cache_seq;
    pthread_mutex_unlock(&state->cache_mutex);
}

static MpvTvPlayer *player(jlong handle) {
    return (MpvTvPlayer *)(intptr_t)handle;
}

static pthread_mutex_t g_jni_cache_mutex = PTHREAD_MUTEX_INITIALIZER;
static jclass g_string_cls = NULL;
static jmethodID g_string_get_bytes = NULL;
static jmethodID g_string_init_bytes = NULL;
static jstring g_utf8_name = NULL;

static int ensure_string_jni(JNIEnv *env) {
    if (g_string_cls && g_string_get_bytes && g_string_init_bytes && g_utf8_name)
        return 1;
    pthread_mutex_lock(&g_jni_cache_mutex);
    if (!g_string_cls) {
        jclass local = (*env)->FindClass(env, "java/lang/String");
        if (local) {
            g_string_cls = (*env)->NewGlobalRef(env, local);
            (*env)->DeleteLocalRef(env, local);
        }
    }
    if (g_string_cls && !g_string_get_bytes)
        g_string_get_bytes = (*env)->GetMethodID(env, g_string_cls, "getBytes", "(Ljava/lang/String;)[B");
    if (g_string_cls && !g_string_init_bytes)
        g_string_init_bytes = (*env)->GetMethodID(env, g_string_cls, "<init>", "([BLjava/lang/String;)V");
    if (!g_utf8_name) {
        jstring local = (*env)->NewStringUTF(env, "UTF-8");
        if (local) {
            g_utf8_name = (*env)->NewGlobalRef(env, local);
            (*env)->DeleteLocalRef(env, local);
        }
    }
    int ok = g_string_cls && g_string_get_bytes && g_string_init_bytes && g_utf8_name;
    pthread_mutex_unlock(&g_jni_cache_mutex);
    return ok;
}

/* JNI's GetStringUTFChars uses modified UTF-8, whereas media paths and libmpv
   use standard UTF-8. Java's charset conversion preserves supplementary names. */
static char *standard_utf8(JNIEnv *env, jstring text) {
    if (!ensure_string_jni(env))
        return NULL;
    jbyteArray bytes = (*env)->CallObjectMethod(env, text, g_string_get_bytes, g_utf8_name);
    char *result = NULL;
    if (bytes && !(*env)->ExceptionCheck(env)) {
        jsize length = (*env)->GetArrayLength(env, bytes);
        result = malloc((size_t)length + 1);
        if (result) {
            (*env)->GetByteArrayRegion(env, bytes, 0, length, (jbyte *)result);
            result[length] = 0;
        }
    }
    if (bytes)
        (*env)->DeleteLocalRef(env, bytes);
    return result;
}

static jstring standard_string(JNIEnv *env, const char *text) {
    size_t length = strlen(text);
    if (length > INT32_MAX || !ensure_string_jni(env))
        return NULL;
    jbyteArray bytes = (*env)->NewByteArray(env, (jsize)length);
    if (!bytes)
        return NULL;
    (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)length, (const jbyte *)text);
    jstring result = (*env)->NewObject(env, g_string_cls, g_string_init_bytes, bytes, g_utf8_name);
    (*env)->DeleteLocalRef(env, bytes);
    return result;
}

static void log_result(const char *operation, int error) {
    if (error < 0)
        __android_log_print(ANDROID_LOG_ERROR, "mpvTV", "%s: %s", operation, mpv_error_string(error));
}

/* Only a token for this client's already registered descriptor is accepted.
   No URI can select an arbitrary process fd or an ambient filesystem path. */
static int64_t region_read(void *cookie,char *buf,uint64_t size) {return mpvtv_region_read(cookie,buf,size);}
static int64_t region_seek(void *cookie,int64_t position) {
    int64_t result=mpvtv_region_seek(cookie,position);
    return result<0?MPV_ERROR_GENERIC:result;
}
static int64_t region_size(void *cookie) {return mpvtv_region_size(cookie);}
static void region_close(void *cookie) {mpvtv_region_close(cookie);}
static void region_cancel(void *cookie) {mpvtv_region_cancel(cookie);}
static int region_open(void *opaque,char *uri,mpv_stream_cb_info *info) {
    const char *prefix="mpvtv-region://";
    if(strncmp(uri,prefix,strlen(prefix))!=0)return MPV_ERROR_LOADING_FAILED;
    const char *number=uri+strlen(prefix);
    if(*number<'1'||*number>'9')return MPV_ERROR_LOADING_FAILED;
    char *end=NULL;errno=0;
    long long token=strtoll(number,&end,10);
    if(errno || *end || token<=0)return MPV_ERROR_LOADING_FAILED;
    MpvTvRegionStream *stream=mpvtv_region_open(opaque,token);
    if(!stream)return MPV_ERROR_LOADING_FAILED;
    *info=(mpv_stream_cb_info){.cookie=stream,.read_fn=region_read,.seek_fn=region_seek,
        .size_fn=region_size,.close_fn=region_close,.cancel_fn=region_cancel};
    return 0;
}
JNIEXPORT jlong JNICALL
Java_io_github_kvelzer_mpvtv_player_MpvEngine_nativeSetRegion(JNIEnv *env,jobject instance,jlong handle,jint fd,jlong start,jlong length) {
    (void)env;(void)instance;
    MpvTvPlayer *state=player(handle);
    return state?mpvtv_region_set(state->region,fd,start,length):-1;
}

JNIEXPORT jlong JNICALL
Java_io_github_kvelzer_mpvtv_player_MpvEngine_nativeCreate(JNIEnv *env, jobject instance) {
    (void)instance;
    JavaVM *vm = NULL;
    if ((*env)->GetJavaVM(env, &vm) != JNI_OK || av_jni_set_java_vm(vm, NULL) < 0)
        return 0;
    MpvTvPlayer *state = calloc(1, sizeof(*state));
    if (!state)
        return 0;
    if (pthread_mutex_init(&state->cache_mutex, NULL) != 0) {
        free(state);
        return 0;
    }
    state->configured_vo = strdup("gpu");
    if (!state->configured_vo) {
        pthread_mutex_destroy(&state->cache_mutex);
        free(state);
        return 0;
    }
    state->mpv = mpv_create();
    if (!state->mpv) {
        free(state->configured_vo);
        pthread_mutex_destroy(&state->cache_mutex);
        free(state);
        return 0;
    }
    state->region=mpvtv_region_new();
    if(!state->region || mpv_stream_cb_add_ro(state->mpv,"mpvtv-region",state->region,region_open)<0) {
        mpv_terminate_destroy(state->mpv);mpvtv_region_free(state->region);free(state->configured_vo);pthread_mutex_destroy(&state->cache_mutex);free(state);return 0;
    }
    mpv_request_log_messages(state->mpv, "info");
    mpv_set_option_string(state->mpv, "config", "no");
    mpv_set_option_string(state->mpv, "terminal", "no");
    mpv_set_option_string(state->mpv, "vo", "gpu");
    mpv_set_option_string(state->mpv, "gpu-context", "android");
    mpv_set_option_string(state->mpv, "ao", "audiotrack,opensles");
    mpv_set_option_string(state->mpv, "sub-fonts-dir", "/system/fonts");
    /* Without a system font provider, generic family aliases are unresolved.
       /system/fonts is indexed by libass's embedded provider; use its real
       Roboto family as the initial fallback. Full cross-script fallback is open. */
    mpv_set_option_string(state->mpv, "sub-font-provider", "none");
    mpv_set_option_string(state->mpv, "osd-font-provider", "none");
    mpv_set_option_string(state->mpv, "osd-fonts-dir", "/system/fonts");
    mpv_set_option_string(state->mpv, "sub-font", "Roboto");
    mpv_set_option_string(state->mpv, "osd-font", "Roboto");
    return (jlong)(intptr_t)state;
}

static int attach_surface(JNIEnv *env, MpvTvPlayer *state, jobject surface) {
    jobject replacement = surface ? (*env)->NewGlobalRef(env, surface) : NULL;
    if (surface && !replacement)
        return MPV_ERROR_NOMEM;
    int64_t window_id = (int64_t)(intptr_t)replacement;
    int error = 0;
    if (state->software_mode) {
        ANativeWindow *window = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
        if (surface && !window) error = MPV_ERROR_GENERIC;
        if (window && ANativeWindow_setBuffersGeometry(window, 0, 0, WINDOW_FORMAT_RGBX_8888) < 0) {
            ANativeWindow_release(window); window = NULL; error = MPV_ERROR_GENERIC;
        }
        if (error >= 0) {
            if (state->software) software_window(state->software, window);
            else { if (state->pending_window) ANativeWindow_release(state->pending_window); state->pending_window = window; }
        }
        if (error < 0) {
            if (replacement)
                (*env)->DeleteGlobalRef(env, replacement);
            return error;
        }
        if (state->surface)
            (*env)->DeleteGlobalRef(env, state->surface);
        state->surface = replacement;
        return 0;
    }
    const char *vo = (state->configured_vo && state->configured_vo[0]) ? state->configured_vo : "gpu";
    int64_t previous_id = (int64_t)(intptr_t)state->surface;
    if (!state->initialized) {
        if (replacement) {
            error = mpv_set_option(state->mpv, "wid", MPV_FORMAT_INT64, &window_id);
        } else {
            int64_t zero = 0;
            error = mpv_set_option_string(state->mpv, "vo", "null");
            if (error >= 0)
                error = mpv_set_option(state->mpv, "wid", MPV_FORMAT_INT64, &zero);
        }
        if (error < 0) {
            if (!replacement) {
                int rollback = mpv_set_option_string(state->mpv, "vo", state->surface ? vo : "null");
                if (rollback >= 0)
                    rollback = mpv_set_option(state->mpv, "wid", MPV_FORMAT_INT64, &previous_id);
                log_result("surface rollback", rollback);
            }
            if (replacement)
                (*env)->DeleteGlobalRef(env, replacement);
            return error;
        }
        if (state->surface)
            (*env)->DeleteGlobalRef(env, state->surface);
        state->surface = replacement;
        return 0;
    }
    /* Keep the old GlobalRef until wid and VO both accept the replacement. */
    error = mpv_set_property_string(state->mpv, "vo", "null");
    if (error >= 0)
        error = mpv_set_property(state->mpv, "wid", MPV_FORMAT_INT64, &window_id);
    if (error >= 0 && replacement)
        error = mpv_set_property_string(state->mpv, "vo", vo);
    if (error < 0) {
        int rollback = mpv_set_property_string(state->mpv, "vo", "null");
        if (rollback >= 0)
            rollback = mpv_set_property(state->mpv, "wid", MPV_FORMAT_INT64, &previous_id);
        if (rollback >= 0 && previous_id)
            rollback = mpv_set_property_string(state->mpv, "vo", vo);
        log_result("surface rollback", rollback);
        if (replacement)
            (*env)->DeleteGlobalRef(env, replacement);
        return error;
    }
    if (state->surface)
        (*env)->DeleteGlobalRef(env, state->surface);
    state->surface = replacement;
    return 0;
}

JNIEXPORT jint JNICALL
Java_io_github_kvelzer_mpvtv_player_MpvEngine_nativeInitialize(JNIEnv *env, jobject instance, jlong handle, jobject surface, jboolean notifications, jboolean software) {
    (void)instance;
    MpvTvPlayer *state = player(handle);
    if (!state || state->initialized)
        return MPV_ERROR_INVALID_PARAMETER;
    state->software_mode = software;
    if (software) {
        mpv_set_option_string(state->mpv, "vo", "libmpv");
        mpv_set_option_string(state->mpv, "sws-scaler", "fast-bilinear");
    }
    int error = attach_surface(env, state, surface);
    if (error >= 0) error = mpv_initialize(state->mpv);
    if (error >= 0 && software) {
        state->software = software_create(state->mpv);
        if (!state->software) error = MPV_ERROR_GENERIC;
        else { software_window(state->software, state->pending_window); state->pending_window = NULL; }
    }
    if (error >= 0) {
        state->initialized = 1;
        state->cache_mode = notifications;
        if (notifications) {
        for (size_t i = 0; i < OBSERVED_COUNT; i++)
            log_result("observe", mpv_observe_property(state->mpv, OBSERVED_BASE + i,
                                                       observed_properties[i], MPV_FORMAT_STRING));
        log_result("observe tracks", mpv_observe_property(state->mpv, TRACKS_OBSERVER,
                                                         "track-list", MPV_FORMAT_NONE));
        }
    }
    log_result("initialize", error);
    return error;
}

JNIEXPORT jint JNICALL
Java_io_github_kvelzer_mpvtv_player_MpvEngine_nativeSurface(JNIEnv *env, jobject instance, jlong handle, jobject surface) {
    (void)instance;
    MpvTvPlayer *state = player(handle);
    if (!state)
        return MPV_ERROR_INVALID_PARAMETER;
    int error = attach_surface(env, state, surface);
    log_result("surface", error);
    return error;
}

JNIEXPORT jint JNICALL
Java_io_github_kvelzer_mpvtv_player_MpvEngine_nativeSet(JNIEnv *env, jobject instance, jlong handle, jstring name, jstring value) {
    (void)instance;
    MpvTvPlayer *state = player(handle);
    if (!state || !name || !value)
        return MPV_ERROR_INVALID_PARAMETER;
    char *key = standard_utf8(env, name);
    if (!key)
        return MPV_ERROR_NOMEM;
    char *text = standard_utf8(env, value);
    if (!text) {
        free(key);
        return MPV_ERROR_NOMEM;
    }
    if (strcmp(key, "vo") == 0) {
        char *vo_copy = strdup(text);
        if (!vo_copy) {
            free(key);
            free(text);
            return MPV_ERROR_NOMEM;
        }
        free(state->configured_vo);
        state->configured_vo = vo_copy;
        if (state->initialized && !state->software_mode && !state->surface && strcmp(text, "null") != 0) {
            free(key);
            free(text);
            return 0;
        }
    }
    int error = state->initialized ? mpv_set_property_string(state->mpv, key, text)
                                   : mpv_set_option_string(state->mpv, key, text);
    log_result(key, error);
    if (error >= 0 && state->cache_mode) {
        for (size_t i = 0; i < OBSERVED_COUNT; i++) {
            if (strcmp(key, observed_properties[i]) == 0) {
                update_cached_property(state, i, text);
                break;
            }
        }
    }
    free(key);
    free(text);
    return error;
}

JNIEXPORT jstring JNICALL
Java_io_github_kvelzer_mpvtv_player_MpvEngine_nativeGet(JNIEnv *env, jobject instance, jlong handle, jstring name) {
    (void)instance;
    MpvTvPlayer *state = player(handle);
    if (!state || !state->initialized || !name)
        return NULL;
    char *key = standard_utf8(env, name);
    if (!key)
        return NULL;
    if(strcmp(key,"mpvtv-region-stats")==0) {
        free(key);MpvTvRegionStats stats;mpvtv_region_stats(state->region,&stats);char text[768];
        snprintf(text,sizeof(text),"{\"start\":%"PRId64",\"length\":%"PRId64",\"configured\":%"PRId64",\"active\":%"PRId64","
            "\"opens\":%"PRId64",\"closes\":%"PRId64",\"reads\":%"PRId64",\"seeks\":%"PRId64",\"bytes_read\":%"PRId64","
            "\"min_read_offset\":%"PRId64",\"max_read_end\":%"PRId64",\"clamped_reads\":%"PRId64"}",
            stats.start,stats.length,stats.configured,stats.active,stats.opens,stats.closes,stats.reads,stats.seeks,
            stats.bytes_read,stats.min_read_offset,stats.max_read_end,stats.clamped_reads);
        return (*env)->NewStringUTF(env,text);
    }
    if (strcmp(key, "mpvtv-clock-stats") == 0) {
        free(key);
        char stats[256];
        long long now = mpv_get_time_us(state->mpv);
        snprintf(stats, sizeof(stats),
            "{\"raw_retry_count\":%u,\"raw_retry_errors\":%u,\"mpv_time_us\":%lld,"
            "\"scope\":\"private_static_native_process\"}",
            mpvtv_clock_retry_count(), mpvtv_clock_retry_errors(), now);
        return (*env)->NewStringUTF(env, stats);
    }
    if (strcmp(key, "mpvtv-render-stats") == 0) {
        free(key);
        char stats[512];
        if (!state->software) return (*env)->NewStringUTF(env, "{\"enabled\":false}");
        SoftwareVideo *video = state->software;
        pthread_mutex_lock(&video->mutex);
        snprintf(stats, sizeof(stats),
            "{\"enabled\":true,\"posted\":%llu,\"skipped\":%llu,\"failures\":%llu,"
            "\"generation\":%llu,\"posted_generation\":%llu,\"width\":%d,\"height\":%d,"
            "\"stride\":%d,\"format\":%d,\"last_error\":%d}",
            video->posted, video->skipped, video->failures, video->generation,
            video->posted_generation, video->width, video->height, video->stride,
            video->format, video->last_error);
        pthread_mutex_unlock(&video->mutex);
        return (*env)->NewStringUTF(env, stats);
    }
    char *value = mpv_get_property_string(state->mpv, key);
    free(key);
    if (!value)
        return NULL;
    jstring result = standard_string(env, value);
    mpv_free(value);
    return result;
}

/* Values come only from accepted property changes and libmpv notifications.
   cache_mutex is a leaf lock (never held across libmpv or JNI calls). */
JNIEXPORT jstring JNICALL
Java_io_github_kvelzer_mpvtv_player_MpvEngine_nativeGetCached(JNIEnv *env, jobject instance, jlong handle, jstring name) {
    (void)instance;
    MpvTvPlayer *state = player(handle);
    if (!state || !name)
        return NULL;
    const char *key = (*env)->GetStringUTFChars(env, name, NULL);
    if (!key)
        return NULL;
    char *copy = NULL;
    for (size_t i = 0; i < OBSERVED_COUNT; i++) {
        if (strcmp(key, observed_properties[i]) == 0) {
            pthread_mutex_lock(&state->cache_mutex);
            if (state->cached[i]) copy = strdup(state->cached[i]);
            pthread_mutex_unlock(&state->cache_mutex);
            break;
        }
    }
    (*env)->ReleaseStringUTFChars(env, name, key);
    if (!copy)
        return NULL;
    jstring result = standard_string(env, copy);
    free(copy);
    return result;
}

static double parse_cached_double(const char *s) {
    if (!s || !s[0]) return (double)NAN;
    char *end = NULL;
    double v = strtod(s, &end);
    return (end && end != s) ? v : (double)NAN;
}

static double parse_cached_bool(const char *s) {
    if (!s) return (double)NAN;
    if (strcmp(s, "yes") == 0) return 1.0;
    if (strcmp(s, "no") == 0) return 0.0;
    return (double)NAN;
}

/* Batch-sync observed properties into reusable Java buffers only when cache_seq changed.
   Numeric/boolean properties are parsed in C; string properties are allocated only if dirty. */
JNIEXPORT jlong JNICALL
Java_io_github_kvelzer_mpvtv_player_MpvEngine_nativeSyncObserved(
        JNIEnv *env, jobject instance, jlong handle, jlong last_seq,
        jdoubleArray out_nums, jobjectArray out_strings) {
    (void)instance;
    MpvTvPlayer *state = player(handle);
    if (!state || !out_nums || !out_strings)
        return last_seq;
    static const size_t str_indices[6] = {5, 6, 7, 8, 9, 10};
    double nums[10];
    char *dirty_strs[6] = {NULL, NULL, NULL, NULL, NULL, NULL};
    uint8_t dirty_flags[6] = {0, 0, 0, 0, 0, 0};

    pthread_mutex_lock(&state->cache_mutex);
    uint64_t cur = state->cache_seq;
    if (cur == (uint64_t)last_seq) {
        pthread_mutex_unlock(&state->cache_mutex);
        return last_seq;
    }
    /* Indices match observed_properties[]:
       0:time-pos, 1:duration, 2:pause, 3:dwidth, 4:dheight,
       5:sub-text, 6:secondary-sub-text, 7:aid, 8:vid, 9:sid, 10:secondary-sid,
       11:paused-for-cache, 12:cache-buffering-state,
       13:demuxer-cache-time, 14:demuxer-cache-duration, 15:cache-speed */
    nums[0] = parse_cached_double(state->cached[0]);
    nums[1] = parse_cached_double(state->cached[1]);
    nums[2] = parse_cached_bool(state->cached[2]);
    nums[3] = parse_cached_double(state->cached[3]);
    nums[4] = parse_cached_double(state->cached[4]);
    nums[5] = parse_cached_bool(state->cached[11]);
    nums[6] = parse_cached_double(state->cached[12]);
    nums[7] = parse_cached_double(state->cached[13]);
    nums[8] = parse_cached_double(state->cached[14]);
    nums[9] = parse_cached_double(state->cached[15]);
    for (int k = 0; k < 6; k++) {
        size_t idx = str_indices[k];
        if (state->prop_seq[idx] > (uint64_t)last_seq) {
            dirty_flags[k] = 1;
            if (state->cached[idx]) dirty_strs[k] = strdup(state->cached[idx]);
        }
    }
    pthread_mutex_unlock(&state->cache_mutex);

    (*env)->SetDoubleArrayRegion(env, out_nums, 0, 10, nums);
    for (int k = 0; k < 6; k++) {
        if (!dirty_flags[k]) continue;
        jstring val = dirty_strs[k] ? standard_string(env, dirty_strs[k]) : NULL;
        (*env)->SetObjectArrayElement(env, out_strings, k, val);
        if (val) (*env)->DeleteLocalRef(env, val);
        free(dirty_strs[k]);
    }
    return (jlong)cur;
}

/* Read demuxer-cache-state directly via MPV_FORMAT_NODE (zero JSON serialization).
   Layout: [0]=fwBytes, [1]=fileCacheBytes, [2]=pairCount, [3..]=start0,end0,... */
JNIEXPORT jdoubleArray JNICALL
Java_io_github_kvelzer_mpvtv_player_MpvEngine_nativeReadCacheState(JNIEnv *env, jobject instance, jlong handle) {
    (void)instance;
    MpvTvPlayer *state = player(handle);
    if (!state || !state->initialized)
        return NULL;
    mpv_node node;
    if (mpv_get_property(state->mpv, "demuxer-cache-state", MPV_FORMAT_NODE, &node) < 0)
        return NULL;
    int64_t fw = 0, file_bytes = 0;
    double ranges[128]; /* up to 64 seekable-range pairs */
    int pairs = 0;
    if (node.format == MPV_FORMAT_NODE_MAP && node.u.list) {
        for (int i = 0; i < node.u.list->num; i++) {
            const char *k = node.u.list->keys[i];
            const mpv_node *v = &node.u.list->values[i];
            if (!k) continue;
            if (strcmp(k, "fw-bytes") == 0 && v->format == MPV_FORMAT_INT64) {
                if (v->u.int64 > 0) fw = v->u.int64;
            } else if (strcmp(k, "file-cache-bytes") == 0 && v->format == MPV_FORMAT_INT64) {
                if (v->u.int64 > 0) file_bytes = v->u.int64;
            } else if (strcmp(k, "seekable-ranges") == 0 && v->format == MPV_FORMAT_NODE_ARRAY && v->u.list) {
                for (int j = 0; j < v->u.list->num && pairs < 64; j++) {
                    const mpv_node *item = &v->u.list->values[j];
                    if (item->format != MPV_FORMAT_NODE_MAP || !item->u.list) continue;
                    double s = 0.0, e = 0.0;
                    int has_s = 0, has_e = 0;
                    for (int m = 0; m < item->u.list->num; m++) {
                        const char *rk = item->u.list->keys[m];
                        const mpv_node *rv = &item->u.list->values[m];
                        if (!rk) continue;
                        double val;
                        if (rv->format == MPV_FORMAT_DOUBLE) val = rv->u.double_;
                        else if (rv->format == MPV_FORMAT_INT64) val = (double)rv->u.int64;
                        else continue;
                        if (strcmp(rk, "start") == 0) { s = val; has_s = 1; }
                        else if (strcmp(rk, "end") == 0) { e = val; has_e = 1; }
                    }
                    if (has_s && has_e && !isnan(s) && !isnan(e) && e >= s) {
                        ranges[pairs * 2] = s;
                        ranges[pairs * 2 + 1] = e;
                        pairs++;
                    }
                }
            }
        }
    }
    mpv_free_node_contents(&node);
    jsize len = (jsize)(3 + pairs * 2);
    jdoubleArray out = (*env)->NewDoubleArray(env, len);
    if (!out)
        return NULL;
    double header[3] = {(double)fw, (double)file_bytes, (double)pairs};
    (*env)->SetDoubleArrayRegion(env, out, 0, 3, header);
    if (pairs > 0)
        (*env)->SetDoubleArrayRegion(env, out, 3, pairs * 2, ranges);
    return out;
}

JNIEXPORT jlong JNICALL
Java_io_github_kvelzer_mpvtv_player_MpvEngine_nativeGetCacheForwardBytes(JNIEnv *env, jobject instance, jlong handle) {
    (void)env;
    (void)instance;
    MpvTvPlayer *state = player(handle);
    if (!state || !state->initialized)
        return 0;
    mpv_node node;
    if (mpv_get_property(state->mpv, "demuxer-cache-state", MPV_FORMAT_NODE, &node) < 0)
        return 0;
    int64_t fw = 0;
    if (node.format == MPV_FORMAT_NODE_MAP && node.u.list) {
        for (int i = 0; i < node.u.list->num; i++) {
            const char *k = node.u.list->keys[i];
            const mpv_node *v = &node.u.list->values[i];
            if (k && strcmp(k, "fw-bytes") == 0 && v->format == MPV_FORMAT_INT64) {
                fw = v->u.int64;
                break;
            }
        }
    }
    mpv_free_node_contents(&node);
    return fw > 0 ? (jlong)fw : 0;
}

JNIEXPORT jint JNICALL
Java_io_github_kvelzer_mpvtv_player_MpvEngine_nativeCommand(JNIEnv *env, jobject instance, jlong handle, jobjectArray arguments) {
    (void)instance;
    MpvTvPlayer *state = player(handle);
    if (!state || !state->initialized || !arguments)
        return MPV_ERROR_INVALID_PARAMETER;
    jsize count = (*env)->GetArrayLength(env, arguments);
    const char **argv = calloc((size_t)count + 1, sizeof(*argv));
    jstring *refs = calloc((size_t)count, sizeof(*refs));
    if (!argv || (!refs && count)) {
        free(argv);
        free(refs);
        return MPV_ERROR_NOMEM;
    }
    int error = 0;
    for (jsize i = 0; i < count; i++) {
        refs[i] = (*env)->GetObjectArrayElement(env, arguments, i);
        if (!refs[i]) {
            error = MPV_ERROR_INVALID_PARAMETER;
            break;
        }
        argv[i] = standard_utf8(env, refs[i]);
        if (!argv[i]) {
            error = MPV_ERROR_NOMEM;
            break;
        }
    }
    if (error >= 0)
        error = mpv_command(state->mpv, argv);
    for (jsize i = 0; i < count; i++) {
        if (argv[i])
            free((void *)argv[i]);
        if (refs[i])
            (*env)->DeleteLocalRef(env, refs[i]);
    }
    free(argv);
    free(refs);
    log_result("command", error);
    return error;
}

JNIEXPORT jstring JNICALL
Java_io_github_kvelzer_mpvtv_player_MpvEngine_nativePoll(JNIEnv *env, jobject instance, jlong handle) {
    (void)instance;
    MpvTvPlayer *state = player(handle);
    if (!state || !state->initialized)
        return NULL;
    /* Bound a drain to keep the caller responsive if logs/events are continuous. */
    for (int i = 0; i < 32; i++) {
        mpv_event *event = mpv_wait_event(state->mpv, 0);
        if (event->event_id == MPV_EVENT_NONE)
            return NULL;
        if (event->event_id == MPV_EVENT_PROPERTY_CHANGE) {
            if (event->reply_userdata == TRACKS_OBSERVER)
                return (*env)->NewStringUTF(env, "track-list-changed");
            if (event->reply_userdata >= OBSERVED_BASE
                && event->reply_userdata < OBSERVED_BASE + OBSERVED_COUNT) {
                size_t index = event->reply_userdata - OBSERVED_BASE;
                mpv_event_property *property = event->data;
                const char *value = property->format == MPV_FORMAT_STRING && property->data
                    ? *(char **)property->data : NULL;
                update_cached_property(state, index, value);
            }
        } else if (event->event_id == MPV_EVENT_LOG_MESSAGE) {
            mpv_event_log_message *message = event->data;
            __android_log_print(ANDROID_LOG_WARN, "mpvTV", "%s: %s", message->prefix, message->text);
            if (message->log_level <= MPV_LOG_LEVEL_ERROR && message->text && message->text[0]) {
                snprintf(state->last_error_log, sizeof(state->last_error_log), "%s: %s",
                         message->prefix ? message->prefix : "mpv", message->text);
                size_t len = strlen(state->last_error_log);
                while (len > 0 && (state->last_error_log[len - 1] == '\n' || state->last_error_log[len - 1] == '\r'))
                    state->last_error_log[--len] = '\0';
            }
        } else if (event->event_id == MPV_EVENT_FILE_LOADED) {
            state->last_error_log[0] = '\0';
            return (*env)->NewStringUTF(env, "file-loaded");
        } else if (event->event_id == MPV_EVENT_END_FILE) {
            mpv_event_end_file *end = event->data;
            if (end->reason == MPV_END_FILE_REASON_ERROR) {
                char text[384];
                if (state->last_error_log[0]) {
                    snprintf(text, sizeof(text), "error:%s (%s)", mpv_error_string(end->error), state->last_error_log);
                    state->last_error_log[0] = '\0';
                } else {
                    snprintf(text, sizeof(text), "error:%s", mpv_error_string(end->error));
                }
                return standard_string(env, text);
            }
            if (end->reason == MPV_END_FILE_REASON_EOF)
                return (*env)->NewStringUTF(env, "end-file");
        } else if (event->event_id == MPV_EVENT_SHUTDOWN) {
            return (*env)->NewStringUTF(env, "end-file");
        }
    }
    return NULL;
}

extern void mpvtv_set_embed_sub_window(void *native_window);
extern void mpvtv_set_embed_sub_video_rect(int left, int top, int right, int bottom, int root_w, int root_h);

JNIEXPORT void JNICALL
Java_io_github_kvelzer_mpvtv_player_MpvEngine_nativeSubtitleSurface(JNIEnv *env, jobject instance, jobject surface) {
    (void)instance;
    ANativeWindow *window = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
    mpvtv_set_embed_sub_window(window);
    if (window)
        ANativeWindow_release(window);
}

JNIEXPORT void JNICALL
Java_io_github_kvelzer_mpvtv_player_MpvEngine_nativeSubtitleVideoRect(JNIEnv *env, jobject instance,
                                                             jint left, jint top, jint right, jint bottom,
                                                             jint root_w, jint root_h) {
    (void)env;
    (void)instance;
    mpvtv_set_embed_sub_video_rect((int)left, (int)top, (int)right, (int)bottom, (int)root_w, (int)root_h);
}

JNIEXPORT void JNICALL
Java_io_github_kvelzer_mpvtv_player_MpvEngine_nativeDestroy(JNIEnv *env, jobject instance, jlong handle) {
    (void)instance;
    MpvTvPlayer *state = player(handle);
    if (!state)
        return;
    if (state->software) software_close(state->software);
    if (state->pending_window) ANativeWindow_release(state->pending_window);
    mpv_terminate_destroy(state->mpv);
    mpvtv_region_free(state->region);
    for (size_t i = 0; i < OBSERVED_COUNT; i++) free(state->cached[i]);
    pthread_mutex_destroy(&state->cache_mutex);
    free(state->configured_vo);
    if (state->surface)
        (*env)->DeleteGlobalRef(env, state->surface);
    free(state);
}
