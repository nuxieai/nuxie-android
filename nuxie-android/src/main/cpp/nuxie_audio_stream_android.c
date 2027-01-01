// Real-time Android AAudio output stream for Luau audio processors
// (`NuxAudioMixer`).
//
// Design:
// - Dynamically loads `libaaudio.so` via `dlopen`/`dlsym` at runtime so the
//   SDK remains link-compatible with `minSdk = 23` (AAudio arrived in API 26;
//   usage/content-type setters arrived in API 28 and are resolved optionally).
// - Pulls interleaved Float32 PCM directly from retained `NuxAudioMixer` handles
//   inside AAudio's real-time data callback with zero JNI calls, zero heap
//   allocations, and zero blocking locks (`pthread_mutex_trylock` emits silence
//   if a control-thread slot update is briefly in progress).
// - Retains a dedicated `NuxAudioMixer` reference on attach and always invokes
//   `nux_audio_mixer_release` on the control thread outside `slots_lock` (or
//   after `AAudioStream_close` joins the callback thread).

#include <jni.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#if defined(__ANDROID__)

#include <aaudio/AAudio.h>
#include <dlfcn.h>
#include <math.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>

#include "nux_capi.generated.h"

#define NUXIE_AUDIO_MAX_SLOTS 16
#define NUXIE_AUDIO_CHUNK_FRAMES 1024
#define NUXIE_AUDIO_MAX_CHANNELS 8
#define NUXIE_AUDIO_SCRATCH_SAMPLES (NUXIE_AUDIO_CHUNK_FRAMES * NUXIE_AUDIO_MAX_CHANNELS)

typedef aaudio_result_t (*AAudioCreateStreamBuilderFn)(AAudioStreamBuilder **builder);
typedef void (*AAudioBuilderSetDirectionFn)(AAudioStreamBuilder *builder,
                                            aaudio_direction_t direction);
typedef void (*AAudioBuilderSetSharingModeFn)(AAudioStreamBuilder *builder,
                                              aaudio_sharing_mode_t sharing_mode);
typedef void (*AAudioBuilderSetPerformanceModeFn)(AAudioStreamBuilder *builder,
                                                  aaudio_performance_mode_t mode);
typedef void (*AAudioBuilderSetSampleRateFn)(AAudioStreamBuilder *builder, int32_t sample_rate);
typedef void (*AAudioBuilderSetChannelCountFn)(AAudioStreamBuilder *builder, int32_t channel_count);
typedef void (*AAudioBuilderSetFormatFn)(AAudioStreamBuilder *builder, aaudio_format_t format);
typedef void (*AAudioBuilderSetUsageFn)(AAudioStreamBuilder *builder, aaudio_usage_t usage);
typedef void (*AAudioBuilderSetContentTypeFn)(AAudioStreamBuilder *builder,
                                              aaudio_content_type_t content_type);
typedef void (*AAudioBuilderSetDataCallbackFn)(AAudioStreamBuilder *builder,
                                               AAudioStream_dataCallback callback,
                                               void *user_data);
typedef void (*AAudioBuilderSetErrorCallbackFn)(AAudioStreamBuilder *builder,
                                                AAudioStream_errorCallback callback,
                                                void *user_data);
typedef aaudio_result_t (*AAudioBuilderOpenStreamFn)(AAudioStreamBuilder *builder,
                                                     AAudioStream **stream);
typedef aaudio_result_t (*AAudioBuilderDeleteFn)(AAudioStreamBuilder *builder);
typedef aaudio_result_t (*AAudioStreamRequestStartFn)(AAudioStream *stream);
typedef aaudio_result_t (*AAudioStreamRequestPauseFn)(AAudioStream *stream);
typedef aaudio_result_t (*AAudioStreamRequestStopFn)(AAudioStream *stream);
typedef aaudio_result_t (*AAudioStreamCloseFn)(AAudioStream *stream);
typedef int32_t (*AAudioStreamGetSampleRateFn)(AAudioStream *stream);
typedef int32_t (*AAudioStreamGetChannelCountFn)(AAudioStream *stream);
typedef aaudio_format_t (*AAudioStreamGetFormatFn)(AAudioStream *stream);

typedef NuxStatus (*NuxAudioMixerRetainFn)(const struct NuxAudioMixer *mixer);
typedef NuxStatus (*NuxAudioMixerReleaseFn)(const struct NuxAudioMixer *mixer);
typedef uint32_t (*NuxAudioMixerRenderInterleavedFn)(const struct NuxAudioMixer *mixer,
                                                     float *out,
                                                     uint32_t frames,
                                                     uint32_t channels,
                                                     uint32_t sample_rate);

typedef struct NuxieAAudioApi {
  bool available;
  AAudioCreateStreamBuilderFn create_builder;
  AAudioBuilderSetDirectionFn set_direction;
  AAudioBuilderSetSharingModeFn set_sharing_mode;
  AAudioBuilderSetPerformanceModeFn set_performance_mode;
  AAudioBuilderSetSampleRateFn set_sample_rate;
  AAudioBuilderSetChannelCountFn set_channel_count;
  AAudioBuilderSetFormatFn set_format;
  AAudioBuilderSetUsageFn set_usage;               // API 28+, optional
  AAudioBuilderSetContentTypeFn set_content_type;  // API 28+, optional
  AAudioBuilderSetDataCallbackFn set_data_callback;
  AAudioBuilderSetErrorCallbackFn set_error_callback;
  AAudioBuilderOpenStreamFn open_stream;
  AAudioBuilderDeleteFn delete_builder;
  AAudioStreamRequestStartFn request_start;
  AAudioStreamRequestPauseFn request_pause;
  AAudioStreamRequestStopFn request_stop;
  AAudioStreamCloseFn close_stream;
  AAudioStreamGetSampleRateFn get_sample_rate;
  AAudioStreamGetChannelCountFn get_channel_count;
  AAudioStreamGetFormatFn get_format;
  NuxAudioMixerRetainFn mixer_retain;
  NuxAudioMixerReleaseFn mixer_release;
  NuxAudioMixerRenderInterleavedFn mixer_render_interleaved;
} NuxieAAudioApi;

static pthread_once_t g_aaudio_once = PTHREAD_ONCE_INIT;
static NuxieAAudioApi g_aaudio;

static void *resolve_capi_audio_symbol(const char *name) {
  void *sym = dlsym(RTLD_DEFAULT, name);
  if (sym != NULL) return sym;
  void *capi = dlopen("libnux_capi.so", RTLD_NOLOAD | RTLD_LAZY);
  if (capi != NULL) sym = dlsym(capi, name);
  return sym;
}

#define LOAD_SYM(handle, field, name) \
  do { \
    void *sym_ = dlsym((handle), (name)); \
    if (sym_ != NULL) memcpy(&g_aaudio.field, &sym_, sizeof(sym_)); \
  } while (0)

#define LOAD_CAPI_SYM(field, name) \
  do { \
    void *sym_ = resolve_capi_audio_symbol((name)); \
    if (sym_ != NULL) memcpy(&g_aaudio.field, &sym_, sizeof(sym_)); \
  } while (0)

static void init_aaudio_api(void) {
  memset(&g_aaudio, 0, sizeof(g_aaudio));
  void *lib = dlopen("libaaudio.so", RTLD_NOW);
  if (lib == NULL) return;

  LOAD_SYM(lib, create_builder, "AAudio_createStreamBuilder");
  LOAD_SYM(lib, set_direction, "AAudioStreamBuilder_setDirection");
  LOAD_SYM(lib, set_sharing_mode, "AAudioStreamBuilder_setSharingMode");
  LOAD_SYM(lib, set_performance_mode, "AAudioStreamBuilder_setPerformanceMode");
  LOAD_SYM(lib, set_sample_rate, "AAudioStreamBuilder_setSampleRate");
  LOAD_SYM(lib, set_channel_count, "AAudioStreamBuilder_setChannelCount");
  LOAD_SYM(lib, set_format, "AAudioStreamBuilder_setFormat");
  LOAD_SYM(lib, set_usage, "AAudioStreamBuilder_setUsage");
  LOAD_SYM(lib, set_content_type, "AAudioStreamBuilder_setContentType");
  LOAD_SYM(lib, set_data_callback, "AAudioStreamBuilder_setDataCallback");
  LOAD_SYM(lib, set_error_callback, "AAudioStreamBuilder_setErrorCallback");
  LOAD_SYM(lib, open_stream, "AAudioStreamBuilder_openStream");
  LOAD_SYM(lib, delete_builder, "AAudioStreamBuilder_delete");
  LOAD_SYM(lib, request_start, "AAudioStream_requestStart");
  LOAD_SYM(lib, request_pause, "AAudioStream_requestPause");
  LOAD_SYM(lib, request_stop, "AAudioStream_requestStop");
  LOAD_SYM(lib, close_stream, "AAudioStream_close");
  LOAD_SYM(lib, get_sample_rate, "AAudioStream_getSampleRate");
  LOAD_SYM(lib, get_channel_count, "AAudioStream_getChannelCount");
  LOAD_SYM(lib, get_format, "AAudioStream_getFormat");

  LOAD_CAPI_SYM(mixer_retain, "nux_audio_mixer_retain");
  LOAD_CAPI_SYM(mixer_release, "nux_audio_mixer_release");
  LOAD_CAPI_SYM(mixer_render_interleaved, "nux_audio_mixer_render_interleaved");

  g_aaudio.available =
      g_aaudio.create_builder != NULL &&
      g_aaudio.set_direction != NULL &&
      g_aaudio.set_sharing_mode != NULL &&
      g_aaudio.set_performance_mode != NULL &&
      g_aaudio.set_sample_rate != NULL &&
      g_aaudio.set_channel_count != NULL &&
      g_aaudio.set_format != NULL &&
      g_aaudio.set_data_callback != NULL &&
      g_aaudio.set_error_callback != NULL &&
      g_aaudio.open_stream != NULL &&
      g_aaudio.delete_builder != NULL &&
      g_aaudio.request_start != NULL &&
      g_aaudio.request_pause != NULL &&
      g_aaudio.request_stop != NULL &&
      g_aaudio.close_stream != NULL &&
      g_aaudio.get_sample_rate != NULL &&
      g_aaudio.get_channel_count != NULL &&
      g_aaudio.get_format != NULL &&
      g_aaudio.mixer_retain != NULL &&
      g_aaudio.mixer_release != NULL &&
      g_aaudio.mixer_render_interleaved != NULL;
}

#undef LOAD_SYM
#undef LOAD_CAPI_SYM

typedef struct NuxieAudioMixerSlot {
  int64_t id;
  const struct NuxAudioMixer *mixer;
} NuxieAudioMixerSlot;

typedef struct NuxieAndroidAudioStream {
  AAudioStream *stream;
  uint32_t actual_sample_rate;
  uint32_t actual_channels;
  aaudio_format_t actual_format;
  bool started;
  atomic_bool muted;
  atomic_bool needs_restart;
  pthread_mutex_t slots_lock;
  NuxieAudioMixerSlot slots[NUXIE_AUDIO_MAX_SLOTS];
  // Preallocated render buffers used exclusively inside `slots_lock` by the
  // AAudio real-time data callback (zero heap allocations on the audio thread).
  float scratch_buf[NUXIE_AUDIO_SCRATCH_SAMPLES];
  float mix_buf[NUXIE_AUDIO_SCRATCH_SAMPLES];
} NuxieAndroidAudioStream;

static inline float clamp_unit(float v) {
  if (!isfinite(v)) return 0.0f;
  if (v < -1.0f) return -1.0f;
  if (v > 1.0f) return 1.0f;
  return v;
}

static aaudio_data_callback_result_t nuxie_aaudio_data_callback(
    AAudioStream *stream,
    void *user_data,
    void *audio_data,
    int32_t num_frames) {
  (void)stream;
  NuxieAndroidAudioStream *ctx = (NuxieAndroidAudioStream *)user_data;
  if (ctx == NULL || audio_data == NULL || num_frames <= 0) {
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
  }

  const uint32_t channels = ctx->actual_channels;
  const uint32_t sample_rate = ctx->actual_sample_rate;
  const size_t bytes_per_sample =
      ctx->actual_format == AAUDIO_FORMAT_PCM_I16 ? sizeof(int16_t) : sizeof(float);
  const size_t total_samples = (size_t)(uint32_t)num_frames * (size_t)channels;
  memset(audio_data, 0, total_samples * bytes_per_sample);

  // Never block the real-time audio thread; emit silence if a control-thread
  // slot mutation is briefly in progress.
  if (pthread_mutex_trylock(&ctx->slots_lock) != 0) {
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
  }

  bool any_slot = false;
  for (int i = 0; i < NUXIE_AUDIO_MAX_SLOTS; i++) {
    if (ctx->slots[i].mixer != NULL) {
      any_slot = true;
      break;
    }
  }
  if (!any_slot) {
    pthread_mutex_unlock(&ctx->slots_lock);
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
  }

  const bool muted = atomic_load_explicit(&ctx->muted, memory_order_relaxed);
  uint32_t remaining = (uint32_t)num_frames;
  uint32_t frame_offset = 0;

  while (remaining > 0) {
    const uint32_t chunk =
        remaining > NUXIE_AUDIO_CHUNK_FRAMES ? NUXIE_AUDIO_CHUNK_FRAMES : remaining;
    const uint32_t chunk_samples = chunk * channels;
    memset(ctx->mix_buf, 0, (size_t)chunk_samples * sizeof(float));

    for (int i = 0; i < NUXIE_AUDIO_MAX_SLOTS; i++) {
      const struct NuxAudioMixer *mixer = ctx->slots[i].mixer;
      if (mixer == NULL) continue;
      uint32_t rendered = g_aaudio.mixer_render_interleaved(
          mixer, ctx->scratch_buf, chunk, channels, sample_rate);
      if (rendered > chunk) rendered = chunk;
      const uint32_t rendered_samples = rendered * channels;
      for (uint32_t s = 0; s < rendered_samples; s++) {
        float v = ctx->scratch_buf[s];
        if (isfinite(v)) {
          ctx->mix_buf[s] += v;
        }
      }
    }

    // When muted we still pull from mixers so Luau `Audio.time()` and envelopes
    // advance in lockstep, while leaving the output buffer zeroed.
    if (!muted) {
      const size_t out_offset = (size_t)frame_offset * (size_t)channels;
      if (ctx->actual_format == AAUDIO_FORMAT_PCM_FLOAT) {
        float *dst = ((float *)audio_data) + out_offset;
        for (uint32_t s = 0; s < chunk_samples; s++) {
          dst[s] = clamp_unit(ctx->mix_buf[s]);
        }
      } else {
        int16_t *dst = ((int16_t *)audio_data) + out_offset;
        for (uint32_t s = 0; s < chunk_samples; s++) {
          float clamped = clamp_unit(ctx->mix_buf[s]);
          float scaled = clamped * 32767.0f;
          dst[s] = (int16_t)(scaled >= 0.0f ? (scaled + 0.5f) : (scaled - 0.5f));
        }
      }
    }

    frame_offset += chunk;
    remaining -= chunk;
  }

  pthread_mutex_unlock(&ctx->slots_lock);
  return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void nuxie_aaudio_error_callback(
    AAudioStream *stream,
    void *user_data,
    aaudio_result_t error) {
  (void)stream;
  (void)error;
  NuxieAndroidAudioStream *ctx = (NuxieAndroidAudioStream *)user_data;
  if (ctx != NULL) {
    // Never call AAudioStream_close from inside AAudio's error callback; signal
    // the Kotlin host to recreate the stream on a control thread.
    atomic_store_explicit(&ctx->needs_restart, true, memory_order_release);
  }
}

static bool try_open_aaudio_stream(
    NuxieAndroidAudioStream *ctx,
    int32_t sample_rate,
    int32_t channels,
    aaudio_performance_mode_t perf_mode,
    aaudio_format_t format,
    bool start_paused) {
  AAudioStreamBuilder *builder = NULL;
  if (g_aaudio.create_builder(&builder) != AAUDIO_OK || builder == NULL) {
    return false;
  }

  g_aaudio.set_direction(builder, AAUDIO_DIRECTION_OUTPUT);
  g_aaudio.set_sharing_mode(builder, AAUDIO_SHARING_MODE_SHARED);
  g_aaudio.set_performance_mode(builder, perf_mode);
  if (sample_rate > 0) {
    g_aaudio.set_sample_rate(builder, sample_rate);
  }
  g_aaudio.set_channel_count(builder, channels);
  g_aaudio.set_format(builder, format);
  if (g_aaudio.set_usage != NULL) {
    g_aaudio.set_usage(builder, AAUDIO_USAGE_GAME);
  }
  if (g_aaudio.set_content_type != NULL) {
    g_aaudio.set_content_type(builder, AAUDIO_CONTENT_TYPE_SONIFICATION);
  }
  g_aaudio.set_data_callback(builder, nuxie_aaudio_data_callback, ctx);
  g_aaudio.set_error_callback(builder, nuxie_aaudio_error_callback, ctx);

  AAudioStream *stream = NULL;
  aaudio_result_t open_res = g_aaudio.open_stream(builder, &stream);
  g_aaudio.delete_builder(builder);
  if (open_res != AAUDIO_OK || stream == NULL) {
    return false;
  }

  int32_t actual_sr = g_aaudio.get_sample_rate(stream);
  int32_t actual_ch = g_aaudio.get_channel_count(stream);
  aaudio_format_t actual_fmt = g_aaudio.get_format(stream);
  if (actual_sr <= 0 || actual_ch <= 0 || actual_ch > NUXIE_AUDIO_MAX_CHANNELS ||
      (actual_fmt != AAUDIO_FORMAT_PCM_FLOAT && actual_fmt != AAUDIO_FORMAT_PCM_I16)) {
    g_aaudio.close_stream(stream);
    return false;
  }

  ctx->stream = stream;
  ctx->actual_sample_rate = (uint32_t)actual_sr;
  ctx->actual_channels = (uint32_t)actual_ch;
  ctx->actual_format = actual_fmt;
  ctx->started = false;
  atomic_store_explicit(&ctx->needs_restart, false, memory_order_release);

  if (!start_paused) {
    if (g_aaudio.request_start(stream) != AAUDIO_OK) {
      g_aaudio.close_stream(stream);
      ctx->stream = NULL;
      return false;
    }
    ctx->started = true;
  }
  return true;
}

static NuxieAndroidAudioStream *stream_from_handle(jlong handle) {
  return (NuxieAndroidAudioStream *)(intptr_t)handle;
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeAudioStreamOpen(
    JNIEnv *env, jobject self, jint sample_rate, jint channels, jboolean start_paused) {
  (void)env;
  (void)self;
  pthread_once(&g_aaudio_once, init_aaudio_api);
  if (!g_aaudio.available) return 0;

  if (channels <= 0 || channels > NUXIE_AUDIO_MAX_CHANNELS) return 0;
  if (sample_rate < 0) return 0;

  NuxieAndroidAudioStream *ctx =
      (NuxieAndroidAudioStream *)calloc(1, sizeof(NuxieAndroidAudioStream));
  if (ctx == NULL) return 0;

  if (pthread_mutex_init(&ctx->slots_lock, NULL) != 0) {
    free(ctx);
    return 0;
  }
  atomic_init(&ctx->muted, false);
  atomic_init(&ctx->needs_restart, false);

  const bool paused = start_paused == JNI_TRUE;
  bool opened =
      try_open_aaudio_stream(ctx, (int32_t)sample_rate, (int32_t)channels,
                             AAUDIO_PERFORMANCE_MODE_LOW_LATENCY, AAUDIO_FORMAT_PCM_FLOAT, paused) ||
      try_open_aaudio_stream(ctx, (int32_t)sample_rate, (int32_t)channels,
                             AAUDIO_PERFORMANCE_MODE_NONE, AAUDIO_FORMAT_PCM_FLOAT, paused) ||
      try_open_aaudio_stream(ctx, (int32_t)sample_rate, (int32_t)channels,
                             AAUDIO_PERFORMANCE_MODE_NONE, AAUDIO_FORMAT_PCM_I16, paused);
  if (!opened) {
    pthread_mutex_destroy(&ctx->slots_lock);
    free(ctx);
    return 0;
  }
  return (jlong)(intptr_t)ctx;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeAudioStreamAttachMixer(
    JNIEnv *env, jobject self, jlong stream_handle, jlong id, jlong mixer_handle) {
  (void)env;
  (void)self;
  NuxieAndroidAudioStream *ctx = stream_from_handle(stream_handle);
  const struct NuxAudioMixer *mixer = (const struct NuxAudioMixer *)(intptr_t)mixer_handle;
  if (ctx == NULL || mixer == NULL || id == 0 || !g_aaudio.available) return JNI_FALSE;

  // Retain a stream-owned reference before entering `slots_lock`.
  if (g_aaudio.mixer_retain(mixer) != NUX_STATUS_OK) {
    return JNI_FALSE;
  }

  const struct NuxAudioMixer *to_release = NULL;
  bool attached = false;

  pthread_mutex_lock(&ctx->slots_lock);
  int empty_index = -1;
  for (int i = 0; i < NUXIE_AUDIO_MAX_SLOTS; i++) {
    if (ctx->slots[i].mixer != NULL && ctx->slots[i].id == (int64_t)id) {
      if (ctx->slots[i].mixer == mixer) {
        to_release = mixer;  // Duplicate attach: drop the extra reference outside lock.
      } else {
        to_release = ctx->slots[i].mixer;
        ctx->slots[i].mixer = mixer;
      }
      attached = true;
      break;
    }
    if (ctx->slots[i].mixer == NULL && empty_index < 0) {
      empty_index = i;
    }
  }
  if (!attached && empty_index >= 0) {
    ctx->slots[empty_index].id = (int64_t)id;
    ctx->slots[empty_index].mixer = mixer;
    attached = true;
  }
  pthread_mutex_unlock(&ctx->slots_lock);

  if (to_release != NULL) {
    g_aaudio.mixer_release(to_release);
  } else if (!attached) {
    g_aaudio.mixer_release(mixer);
  }
  return attached ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeAudioStreamDetachMixer(
    JNIEnv *env, jobject self, jlong stream_handle, jlong id) {
  (void)env;
  (void)self;
  NuxieAndroidAudioStream *ctx = stream_from_handle(stream_handle);
  if (ctx == NULL || id == 0 || !g_aaudio.available) return JNI_FALSE;

  const struct NuxAudioMixer *removed = NULL;
  pthread_mutex_lock(&ctx->slots_lock);
  for (int i = 0; i < NUXIE_AUDIO_MAX_SLOTS; i++) {
    if (ctx->slots[i].mixer != NULL && ctx->slots[i].id == (int64_t)id) {
      removed = ctx->slots[i].mixer;
      ctx->slots[i].mixer = NULL;
      ctx->slots[i].id = 0;
      break;
    }
  }
  pthread_mutex_unlock(&ctx->slots_lock);

  if (removed != NULL) {
    // Safe to release now: `data_callback` only touches `slots[i].mixer` while
    // holding `slots_lock` via `trylock`.
    g_aaudio.mixer_release(removed);
    return JNI_TRUE;
  }
  return JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeAudioStreamSetMuted(
    JNIEnv *env, jobject self, jlong stream_handle, jboolean muted) {
  (void)env;
  (void)self;
  NuxieAndroidAudioStream *ctx = stream_from_handle(stream_handle);
  if (ctx == NULL) return;
  atomic_store_explicit(&ctx->muted, muted == JNI_TRUE, memory_order_relaxed);
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeAudioStreamSetPaused(
    JNIEnv *env, jobject self, jlong stream_handle, jboolean paused) {
  (void)env;
  (void)self;
  NuxieAndroidAudioStream *ctx = stream_from_handle(stream_handle);
  if (ctx == NULL || ctx->stream == NULL || !g_aaudio.available) return JNI_FALSE;

  if (paused == JNI_TRUE) {
    if (!ctx->started) return JNI_TRUE;
    aaudio_result_t res = g_aaudio.request_pause(ctx->stream);
    if (res == AAUDIO_OK) {
      ctx->started = false;
      return JNI_TRUE;
    }
    atomic_store_explicit(&ctx->needs_restart, true, memory_order_release);
    return JNI_FALSE;
  }

  if (atomic_load_explicit(&ctx->needs_restart, memory_order_acquire)) {
    return JNI_FALSE;
  }
  if (ctx->started) return JNI_TRUE;
  aaudio_result_t res = g_aaudio.request_start(ctx->stream);
  if (res == AAUDIO_OK) {
    ctx->started = true;
    return JNI_TRUE;
  }
  atomic_store_explicit(&ctx->needs_restart, true, memory_order_release);
  return JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeAudioStreamNeedsRestart(
    JNIEnv *env, jobject self, jlong stream_handle) {
  (void)env;
  (void)self;
  NuxieAndroidAudioStream *ctx = stream_from_handle(stream_handle);
  if (ctx == NULL) return JNI_FALSE;
  return atomic_load_explicit(&ctx->needs_restart, memory_order_acquire) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeAudioStreamActualSampleRate(
    JNIEnv *env, jobject self, jlong stream_handle) {
  (void)env;
  (void)self;
  NuxieAndroidAudioStream *ctx = stream_from_handle(stream_handle);
  if (ctx == NULL) return 0;
  return (jint)ctx->actual_sample_rate;
}

JNIEXPORT void JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeAudioStreamClose(
    JNIEnv *env, jobject self, jlong stream_handle) {
  (void)env;
  (void)self;
  NuxieAndroidAudioStream *ctx = stream_from_handle(stream_handle);
  if (ctx == NULL) return;

  if (ctx->stream != NULL && g_aaudio.available) {
    if (ctx->started) {
      g_aaudio.request_stop(ctx->stream);
      ctx->started = false;
    }
    // `AAudioStream_close` stops and joins both data and error callbacks before
    // returning, so no callback can access `ctx` or its slots afterwards.
    g_aaudio.close_stream(ctx->stream);
    ctx->stream = NULL;
  }

  for (int i = 0; i < NUXIE_AUDIO_MAX_SLOTS; i++) {
    if (ctx->slots[i].mixer != NULL && g_aaudio.mixer_release != NULL) {
      g_aaudio.mixer_release(ctx->slots[i].mixer);
      ctx->slots[i].mixer = NULL;
      ctx->slots[i].id = 0;
    }
  }

  pthread_mutex_destroy(&ctx->slots_lock);
  free(ctx);
}

#else

// Non-Android host JVM stub: audio stream output is Android-only; offline
// `nux_audio_mixer_render_interleaved` remains available via nuxie_runtime_android.c.

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeAudioStreamOpen(
    JNIEnv *env, jobject self, jint sample_rate, jint channels, jboolean start_paused) {
  (void)env;
  (void)self;
  (void)sample_rate;
  (void)channels;
  (void)start_paused;
  return 0;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeAudioStreamAttachMixer(
    JNIEnv *env, jobject self, jlong stream_handle, jlong id, jlong mixer_handle) {
  (void)env;
  (void)self;
  (void)stream_handle;
  (void)id;
  (void)mixer_handle;
  return JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeAudioStreamDetachMixer(
    JNIEnv *env, jobject self, jlong stream_handle, jlong id) {
  (void)env;
  (void)self;
  (void)stream_handle;
  (void)id;
  return JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeAudioStreamSetMuted(
    JNIEnv *env, jobject self, jlong stream_handle, jboolean muted) {
  (void)env;
  (void)self;
  (void)stream_handle;
  (void)muted;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeAudioStreamSetPaused(
    JNIEnv *env, jobject self, jlong stream_handle, jboolean paused) {
  (void)env;
  (void)self;
  (void)stream_handle;
  (void)paused;
  return JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeAudioStreamNeedsRestart(
    JNIEnv *env, jobject self, jlong stream_handle) {
  (void)env;
  (void)self;
  (void)stream_handle;
  return JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeAudioStreamActualSampleRate(
    JNIEnv *env, jobject self, jlong stream_handle) {
  (void)env;
  (void)self;
  (void)stream_handle;
  return 0;
}

JNIEXPORT void JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeAudioStreamClose(
    JNIEnv *env, jobject self, jlong stream_handle) {
  (void)env;
  (void)self;
  (void)stream_handle;
}

#endif
