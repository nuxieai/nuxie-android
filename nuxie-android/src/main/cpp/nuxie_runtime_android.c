// JNI shim: adapts the engine's portable C ABI (nux_capi) plus the Android
// Vulkan presentation extension to ai.nuxie.sdk.runtime.NuxieRuntimeBridge.
//
// Rules (iOS adapter parity):
// - Handles cross as jlong; 0 means failure. The Kotlin lane owns lifetime.
// - Panics never cross: the Rust side already firewalls them into statuses.
// - This shim performs no allocation-free trickery: owned results are freed
//   before returning.

#if defined(__ANDROID__)
#include <android/bitmap.h>
#include <android/native_window_jni.h>
#endif
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <limits.h>
#include <math.h>
#include <stddef.h>
#include <stdint.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "nux_capi.generated.h"
#include "nuxie_logging_policy.h"
#include "nuxie_host_installs.h"
#include "nuxie_jni_attachment.h"
#include "nux_machine_abi.h"

static void *resolve_nux_capi_ext_symbol(const char *name) {
  void *sym = dlsym(RTLD_DEFAULT, name);
  if (sym != NULL) return sym;
#if defined(__ANDROID__)
  void *capi = dlopen("libnux_capi.so", RTLD_NOLOAD | RTLD_LAZY);
  if (capi != NULL) sym = dlsym(capi, name);
#endif
  return sym;
}

#if defined(NUX_PLAYER_PRESENTATION_DRAG_BEGIN)
typedef struct NuxPlayerStepInfo NuxPlayerStepInfoExt;
#define NUX_STEP_INFO_BASE_PTR(ext) (&(ext))
#define NUX_STEP_INFO_BASE(ext) (ext)
#define NUX_STEP_INFO_TAKEN_POINTER_COUNT(ext) ((ext).taken_pointer_count)
#define NUX_STEP_INFO_SWIPE_COUNT(ext) ((ext).swipe_count)
#define NUX_STEP_INFO_PRESS_COUNT(ext) ((ext).press_count)
#define NUX_STEP_INFO_PRESENTATION_DRAG_COUNT(ext) ((ext).presentation_drag_count)
_Static_assert(sizeof(NuxExtPlayerPresentationDrag) == sizeof(struct NuxPlayerPresentationDrag),
               "NuxExtPlayerPresentationDrag size must match NuxPlayerPresentationDrag");
#elif defined(NUX_PLAYER_PRESS_TAP) && defined(NUX_PLAYER_SWIPE_DIRECTION_RIGHT)
typedef struct NuxPlayerStepInfoExt {
  struct NuxPlayerStepInfo base;
  size_t presentation_drag_count;
} NuxPlayerStepInfoExt;
#define NUX_STEP_INFO_BASE_PTR(ext) (&(ext).base)
#define NUX_STEP_INFO_BASE(ext) ((ext).base)
#define NUX_STEP_INFO_TAKEN_POINTER_COUNT(ext) ((ext).base.taken_pointer_count)
#define NUX_STEP_INFO_SWIPE_COUNT(ext) ((ext).base.swipe_count)
#define NUX_STEP_INFO_PRESS_COUNT(ext) ((ext).base.press_count)
#define NUX_STEP_INFO_PRESENTATION_DRAG_COUNT(ext) ((ext).presentation_drag_count)

_Static_assert(offsetof(struct NuxPlayerStepInfo, swipe_count) ==
                   offsetof(struct NuxPlayerStepInfo, taken_pointer_count) + sizeof(size_t),
               "Stage 8 NuxPlayerStepInfo::swipe_count layout mismatch");
_Static_assert(offsetof(struct NuxPlayerStepInfo, press_count) ==
                   offsetof(struct NuxPlayerStepInfo, swipe_count) + sizeof(size_t),
               "Stage 8 NuxPlayerStepInfo::press_count layout mismatch");
_Static_assert(offsetof(NuxPlayerStepInfoExt, presentation_drag_count) ==
                   sizeof(struct NuxPlayerStepInfo),
               "NuxPlayerStepInfoExt::presentation_drag_count must append directly to Stage 8 NuxPlayerStepInfo");
#if defined(NUX_PLAYER_PRESS_SLIDE)
_Static_assert(sizeof(NuxExtPlayerPress) == sizeof(struct NuxPlayerPress),
               "NuxExtPlayerPress size must match NuxPlayerPress");
#else
_Static_assert(offsetof(NuxExtPlayerPress, value) == sizeof(struct NuxPlayerPress),
               "NuxExtPlayerPress prefix must match pre-slide NuxPlayerPress");
#endif
_Static_assert(sizeof(NuxExtPlayerSwipe) == sizeof(struct NuxPlayerSwipe),
               "NuxExtPlayerSwipe size must match Stage 8 NuxPlayerSwipe");
#else
typedef struct NuxPlayerStepInfoExt {
  struct NuxPlayerStepInfo base;
  size_t taken_pointer_count;
  size_t swipe_count;
  size_t press_count;
  size_t presentation_drag_count;
} NuxPlayerStepInfoExt;
#define NUX_STEP_INFO_BASE_PTR(ext) (&(ext).base)
#define NUX_STEP_INFO_BASE(ext) ((ext).base)
#define NUX_STEP_INFO_TAKEN_POINTER_COUNT(ext) ((ext).taken_pointer_count)
#define NUX_STEP_INFO_SWIPE_COUNT(ext) ((ext).swipe_count)
#define NUX_STEP_INFO_PRESS_COUNT(ext) ((ext).press_count)
#define NUX_STEP_INFO_PRESENTATION_DRAG_COUNT(ext) ((ext).presentation_drag_count)

_Static_assert(offsetof(NuxPlayerStepInfoExt, taken_pointer_count) ==
                   sizeof(struct NuxPlayerStepInfo),
               "NuxPlayerStepInfoExt must append directly to pre-Stage-8 NuxPlayerStepInfo");
_Static_assert(offsetof(NuxPlayerStepInfoExt, swipe_count) ==
                   offsetof(NuxPlayerStepInfoExt, taken_pointer_count) + sizeof(size_t),
               "NuxPlayerStepInfoExt::swipe_count layout mismatch");
_Static_assert(offsetof(NuxPlayerStepInfoExt, press_count) ==
                   offsetof(NuxPlayerStepInfoExt, swipe_count) + sizeof(size_t),
               "NuxPlayerStepInfoExt::press_count layout mismatch");
_Static_assert(offsetof(NuxPlayerStepInfoExt, presentation_drag_count) ==
                   offsetof(NuxPlayerStepInfoExt, press_count) + sizeof(size_t),
               "NuxPlayerStepInfoExt::presentation_drag_count layout mismatch");
#endif

#if defined(NUX_PLAYER_TEXT_EDIT_FOCUS)
typedef struct NuxPlayerStep NuxPlayerStepExt;
#define NUX_STEP_BASE_PTR(ext) (&(ext))
#define NUX_STEP_SET_TEXT_EDITS(ext, ptr, cnt) \
  do { \
    (ext).text_edits = (const struct NuxPlayerTextEdit *)(ptr); \
    (ext).text_edit_count = (cnt); \
  } while (0)
_Static_assert(sizeof(NuxExtPlayerTextEdit) == sizeof(struct NuxPlayerTextEdit),
               "NuxExtPlayerTextEdit size must match NuxPlayerTextEdit");
_Static_assert(sizeof(NuxExtTextInputState) == sizeof(struct NuxTextInputState),
               "NuxExtTextInputState size must match NuxTextInputState");
_Static_assert(sizeof(NuxExtTextInputRect) == sizeof(struct NuxTextInputRect),
               "NuxExtTextInputRect size must match NuxTextInputRect");
#else
typedef struct NuxPlayerStepExt {
  struct NuxPlayerStep base;
  const NuxExtPlayerTextEdit *text_edits;
  size_t text_edit_count;
} NuxPlayerStepExt;
#define NUX_STEP_BASE_PTR(ext) (&(ext).base)
#define NUX_STEP_SET_TEXT_EDITS(ext, ptr, cnt) \
  do { \
    (ext).text_edits = (ptr); \
    (ext).text_edit_count = (cnt); \
  } while (0)
_Static_assert(offsetof(NuxPlayerStepExt, text_edits) == sizeof(struct NuxPlayerStep),
               "NuxPlayerStepExt must append directly to NuxPlayerStep");
#endif

// Native diagnostics use the same Kotlin policy as every other SDK log.
#if defined(__ANDROID__)
static JavaVM *logging_vm;
static jclass logging_class;
static jmethodID logging_method;
static jmethodID font_exception_method;
static void log_native_warning(const char *, int, const char *, uint64_t, const char *, uint64_t);

// Resolve application classes on load, never through a foreign thread's loader.
static JavaVM *font_vm;
static jclass font_class;
static jmethodID font_request;
static bool font_hook_installed;
static _Thread_local uint16_t original_font_weight = 400;
#if defined(NUXIE_FONT_TESTING)
static atomic_bool font_suppressed;
static _Thread_local uint16_t forwarded_font_weight;
static _Thread_local int font_attach_count;
#endif

static void log_font_exception(JNIEnv *env) {
  // JNI forbids Java calls with a pending exception. Retain the original until
  // the policy logger has recorded it (once per exception kind), then discard it.
  jthrowable error = (*env)->ExceptionOccurred(env);
  (*env)->ExceptionClear(env);
  if (error != NULL && font_exception_method != NULL)
    (*env)->CallStaticVoidMethod(env, logging_class, font_exception_method, error);
  if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
  if (error != NULL) (*env)->DeleteLocalRef(env, error);
}

static const struct NuxFont *system_font_fallback(void *context, uint32_t missing,
                                                 uint32_t index, uint16_t weight) {
  (void)context;
  if (index == 0) original_font_weight = weight;
#if defined(NUXIE_FONT_TESTING)
  if (atomic_load(&font_suppressed)) return NULL;
  forwarded_font_weight = original_font_weight;
#endif
  if (font_vm == NULL || font_class == NULL) return NULL;
  bool attached = false;
  JNIEnv *env = nuxie_jni_env(font_vm, NUXIE_JNI_ATTACH_NORMAL, &attached);
  if (env == NULL) return NULL;
#if defined(NUXIE_FONT_TESTING)
  if (attached) font_attach_count++;
#endif
  // Never consume an exception that belongs to a Java caller.
  if ((*env)->ExceptionCheck(env)) return NULL;
  jlong handle = (*env)->CallStaticLongMethod(env, font_class, font_request,
      (jint)missing, (jint)index, (jint)original_font_weight);
  if ((*env)->ExceptionCheck(env)) { log_font_exception(env); handle = 0; }
  return (const struct NuxFont *)(intptr_t)handle;
}

// Hook installation is optional. The renderer remains usable with authored
// fonts if class resolution, VM allocation, or runtime registration fails.
static void install_font_fallback(JNIEnv *env, JavaVM *vm) {
  jclass local = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/SystemFontFallback");
  if (local != NULL) {
    font_class = (*env)->NewGlobalRef(env, local);
    (*env)->DeleteLocalRef(env, local);
  }
  if (font_class != NULL && !(*env)->ExceptionCheck(env))
    font_request = (*env)->GetStaticMethodID(env, font_class, "request", "(III)J");
  if ((*env)->ExceptionCheck(env)) log_font_exception(env);
  if (font_request != NULL && font_class != NULL && nuxie_jni_attachment_init()) {
    font_vm = vm;
    NuxStatus status = nux_font_set_fallback_proc(system_font_fallback, NULL);
    if (status == NUX_STATUS_OK) {
      font_hook_installed = true;
      jmethodID warm = (*env)->GetStaticMethodID(env, font_class, "warm", "()V");
      if (warm != NULL) (*env)->CallStaticVoidMethod(env, font_class, warm);
      if ((*env)->ExceptionCheck(env)) log_font_exception(env);
      return;
    }
  }
  log_native_warning("install_system_font_fallback", -1, NULL, 0, NULL, 0);
  if (font_class != NULL) (*env)->DeleteGlobalRef(env, font_class);
  font_class = NULL;
  font_request = NULL;
  font_vm = NULL;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
  (void)reserved;
  JNIEnv *env = NULL;
  if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
  jclass local = (*env)->FindClass(env, "ai/nuxie/sdk/logging/NuxieLog");
  if (local == NULL) return JNI_ERR;
  jclass global = (*env)->NewGlobalRef(env, local);
  (*env)->DeleteLocalRef(env, local);
  if (global == NULL) return JNI_ERR;
  jmethodID method = (*env)->GetStaticMethodID(env, global, "nativeWarning", "(Ljava/lang/String;I[B[B)V");
  if (method == NULL) { (*env)->DeleteGlobalRef(env, global); return JNI_ERR; }
  logging_class = global;
  logging_method = method;
  logging_vm = vm;
  font_exception_method = (*env)->GetStaticMethodID(env, global, "nativeFontException", "(Ljava/lang/Throwable;)V");
  // An unavailable optional diagnostic must not disable the SDK either.
  if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
  install_font_fallback(env, vm);
  return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM *vm, void *reserved) {
  (void)reserved;
  JNIEnv *env = NULL;
  // Replacement waits for any active font callback before class references die.
  if (font_hook_installed) nux_font_set_fallback_proc(NULL, NULL);
  font_hook_installed = false;
  if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK) {
    if (font_class != NULL) (*env)->DeleteGlobalRef(env, font_class);
    if (logging_class != NULL) (*env)->DeleteGlobalRef(env, logging_class);
  }
  font_class = NULL;
  font_request = NULL;
  font_vm = NULL;
  logging_class = NULL;
  logging_method = NULL;
  font_exception_method = NULL;
  logging_vm = NULL;
}

static jbyteArray diagnostic_bytes(JNIEnv *env, const char *data, uint64_t length) {
  if (data == NULL) return NULL;
  // Diagnostics are bounded independently of renderer-owned allocations.
  jsize count = (jsize)(length > 4096 ? 4096 : length);
  jbyteArray bytes = (*env)->NewByteArray(env, count);
  if (bytes != NULL && count != 0)
    (*env)->SetByteArrayRegion(env, bytes, 0, count, (const jbyte *)data);
  return bytes;
}
#endif

static void log_native_warning(const char *operation, int status,
                               const char *code, uint64_t code_length,
                               const char *message, uint64_t message_length) {
#if defined(__ANDROID__)
  JNIEnv *env = NULL;
  // All shim calls originate on JVM-owned threads. Logging must not attach
  // workers or consume an exception already pending on the caller's thread.
  if (logging_vm == NULL || logging_class == NULL ||
      (*logging_vm)->GetEnv(logging_vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK ||
      (*env)->ExceptionCheck(env)) return;
  jstring name = (*env)->NewStringUTF(env, operation); // Call-site ASCII constant.
  jbyteArray code_bytes = NULL;
  jbyteArray message_bytes = NULL;
  if (!(*env)->ExceptionCheck(env)) code_bytes = diagnostic_bytes(env, code, code_length);
  if (!(*env)->ExceptionCheck(env)) message_bytes = diagnostic_bytes(env, message, message_length);
  if (!(*env)->ExceptionCheck(env))
    (*env)->CallStaticVoidMethod(env, logging_class, logging_method, name, (jint)status, code_bytes, message_bytes);
  // A diagnostic allocation/callback failure must not replace the native result.
  if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
  if (name != NULL) (*env)->DeleteLocalRef(env, name);
  if (code_bytes != NULL) (*env)->DeleteLocalRef(env, code_bytes);
  if (message_bytes != NULL) (*env)->DeleteLocalRef(env, message_bytes);
#else
  fprintf(stderr, "Nuxie: %s status=%d code=%.*s message=%.*s\n", operation, status,
          (int)(code_length > 4096 ? 4096 : code_length), code != NULL ? code : "",
          (int)(message_length > 4096 ? 4096 : message_length), message != NULL ? message : "");
#endif
}

static jlong as_handle(void *pointer) { return (jlong)(intptr_t)pointer; }
static void *from_handle(jlong handle) { return (void *)(intptr_t)handle; }

JNIEXPORT jlongArray JNICALL
Java_ai_nuxie_sdk_runtime_SystemFontFallback_nativeProbe(JNIEnv *env, jobject self, jstring path, jint index) {
  (void)self;
  jlongArray result = (*env)->NewLongArray(env, 2);
  if (result == NULL) return NULL;
  const char *name = (*env)->GetStringUTFChars(env, path, NULL);
  if (name == NULL) return NULL;
  struct NuxFontFileProbe *probe = NULL;
  struct NuxStringView view = { .data = name, .len = strlen(name) };
  NuxStatus status = nux_font_probe_file(view, (uint32_t)index, &probe);
  (*env)->ReleaseStringUTFChars(env, path, name);
  jlong values[] = { (jlong)status, as_handle(probe) };
  (*env)->SetLongArrayRegion(env, result, 0, 2, values);
  return result;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_SystemFontFallback_nativeCovers(JNIEnv *env, jobject self, jlong probe, jint character) {
  (void)env; (void)self;
  bool covered = false;
  return nux_font_probe_has_glyph(from_handle(probe), (uint32_t)character, &covered) == NUX_STATUS_OK && covered;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_SystemFontFallback_nativeFontCovers(JNIEnv *env, jobject self, jlong font, jint character) {
  (void)env; (void)self;
  bool covered = false;
  return nux_font_has_glyph(from_handle(font), (uint32_t)character, &covered) == NUX_STATUS_OK && covered;
}

JNIEXPORT jlongArray JNICALL
Java_ai_nuxie_sdk_runtime_SystemFontFallback_nativeMakeFont(JNIEnv *env, jobject self, jlong probe) {
  (void)self;
  jlongArray result = (*env)->NewLongArray(env, 2);
  if (result == NULL) return NULL;
  struct NuxFont *font = NULL;
  NuxStatus status = nux_font_probe_make_font(from_handle(probe), &font);
  if (status == NUX_STATUS_OK) nux_font_probe_free(from_handle(probe));
  jlong values[] = { (jlong)status, as_handle(font) };
  (*env)->SetLongArrayRegion(env, result, 0, 2, values);
  return result;
}

JNIEXPORT jlongArray JNICALL
Java_ai_nuxie_sdk_runtime_SystemFontFallback_nativeWithWeight(JNIEnv *env, jobject self, jlong font, jint weight) {
  (void)self;
  jlongArray result = (*env)->NewLongArray(env, 2);
  if (result == NULL) return NULL;
  struct NuxFont *weighted = NULL;
  NuxStatus status = nux_font_with_weight(from_handle(font), (uint16_t)weight, &weighted);
  jlong values[] = { (jlong)status, as_handle(weighted) };
  (*env)->SetLongArrayRegion(env, result, 0, 2, values);
  return result;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_SystemFontFallback_nativeTestingEnabled(JNIEnv *env, jobject self) {
  (void)env; (void)self;
#if defined(NUXIE_FONT_TESTING)
  return JNI_TRUE;
#else
  return JNI_FALSE;
#endif
}

#if defined(__ANDROID__) && defined(NUXIE_FONT_TESTING)
// These exports and switches do not exist in release native libraries.
struct FontWorkerRequest {
  uint32_t character, index;
  uint16_t weight;
  const struct NuxFont *font;
  bool sequence;
  jlong results[7];
};
static void *font_worker_request(void *context) {
  struct FontWorkerRequest *r = context;
  if (!r->sequence) {
    r->font = system_font_fallback(NULL, r->character, r->index, r->weight);
  } else {
    const uint32_t characters[] = { 0x1f525, 0x928, 0x928 };
    for (int i = 0; i < 3; i++) {
      r->results[i * 2] = as_handle((void *)system_font_fallback(NULL, characters[i], i, i == 0 ? 700 : 400));
      r->results[i * 2 + 1] = forwarded_font_weight;
    }
    r->results[6] = font_attach_count;
  }
  return NULL;
}
JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_SystemFontFallback_nativeRequestFromThread(
    JNIEnv *env, jobject self, jint character, jint index, jint weight) {
  (void)env; (void)self;
  struct FontWorkerRequest request = { .character = character, .index = index, .weight = weight };
  pthread_t worker;
  if (pthread_create(&worker, NULL, font_worker_request, &request) != 0) return 0;
  if (pthread_join(worker, NULL) != 0) return 0;
  return as_handle((void *)request.font);
}
JNIEXPORT jlongArray JNICALL
Java_ai_nuxie_sdk_runtime_SystemFontFallback_nativeSequenceFromThread(JNIEnv *env, jobject self) {
  (void)self;
  struct FontWorkerRequest request = { .sequence = true };
  pthread_t worker;
  if (pthread_create(&worker, NULL, font_worker_request, &request) != 0) return NULL;
  if (pthread_join(worker, NULL) != 0) return NULL;
  jlongArray result = (*env)->NewLongArray(env, 7);
  if (result != NULL) (*env)->SetLongArrayRegion(env, result, 0, 7, request.results);
  return result;
}
JNIEXPORT void JNICALL
Java_ai_nuxie_sdk_runtime_SystemFontFallback_nativeSuppress(JNIEnv *env, jobject self, jboolean suppress) {
  (void)env; (void)self;
  atomic_store(&font_suppressed, suppress);
}
#endif

static void free_result(struct NuxCapiResult *result) {
  if (result != NULL) {
    nux_capi_result_free(result);
  }
}

// Log the engine's diagnostic (code + message) for a failed call, then free
// the owned result. Statuses alone are not actionable from logcat.
static void log_and_free_result(const char *operation, NuxStatus status,
                                struct NuxCapiResult *result) {
  if (status != NUX_STATUS_OK) {
    struct NuxCapiDiagnosticView view;
    memset(&view, 0, sizeof(view));
    view.struct_size = (uint32_t)sizeof(view);
    if (result != NULL &&
        nux_capi_result_diagnostic(result, &view) == NUX_STATUS_OK) {
      log_native_warning(operation, (int)status, view.code.data, view.code.len,
                         view.message.data, view.message.len);
    } else {
      log_native_warning(operation, (int)status, NULL, 0, NULL, 0);
    }
  }
  free_result(result);
}

static void log_cleanup_failure(const char *operation, NuxStatus status) {
  if (status != NUX_STATUS_OK) {
    log_native_warning(operation, (int)status, NULL, 0, NULL, 0);
  }
}

static void configure_host_commands(struct NuxHostCommandImportConfig *host) {
  static const char module_name[] = "nuxie";
  memset(host, 0, sizeof(*host));
  host->struct_size = (uint32_t)sizeof(*host);
  host->module_name.data = module_name;
  host->module_name.len = sizeof(module_name) - 1;
  host->max_script_memory_bytes = 64u * 1024u * 1024u;
  host->max_script_interrupts_per_callback = 50000u;
  host->max_commands_per_step = 256u;
  host->max_value_depth = 32u;
  host->max_value_nodes = 4096u;
  host->max_identifier_bytes = 4096u;
  host->max_string_bytes = 1024u * 1024u;
  host->max_value_bytes = 4u * 1024u * 1024u;
  host->max_command_bytes_per_step = 4u * 1024u * 1024u;
}

#if !defined(__ANDROID__)
// A valid, minimal Rive file. Importing it through the trusted host-command
// surface distinguishes a scripting-enabled nux_capi from one that exports
// the compatibility symbol but was compiled without the scripting feature.
static const uint8_t host_scripting_probe_file[] = {
    0x52, 0x49, 0x56, 0x45, 0x07, 0x02, 0x98, 0xcf, 0x01,
    0x00, 0x17, 0x00, 0x69, 0xcc, 0x01, 0x07, 0x00, 0x01,
    0x07, 0x00, 0x00, 0x80, 0x42, 0x08, 0x00, 0x00, 0x80,
    0x42, 0x00, 0x64, 0x05, 0x00, 0xce, 0x01, 0x00, 0x00,
};

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeHostScriptingProbe(
    JNIEnv *env, jobject self) {
  (void)env;
  (void)self;
  struct NuxHostCommandImportConfig host;
  configure_host_commands(&host);
  struct NuxFile *file = NULL;
  struct NuxCapiResult *result = NULL;
  struct NuxRenderCallbacks callbacks;
  memset(&callbacks, 0, sizeof(callbacks));
  callbacks.struct_size = (uint32_t)sizeof(callbacks);
  NuxStatus status = nux_file_import_trusted_with_host_commands(
      host_scripting_probe_file, sizeof(host_scripting_probe_file), &callbacks,
      &host, &file, &result);
  log_and_free_result("host_scripting_probe", status, result);
  if (file != NULL) {
    log_cleanup_failure("host_scripting_probe_file_free", nux_file_free(file));
  }
  return (jint)status;
}
#endif

struct asset_payload {
  uint8_t *data;
  size_t len;
  int present;
};

struct asset_import_context {
  JNIEnv *env;
  jobject decoder;
  struct asset_payload *payloads;
  size_t payload_count;
};

static void retain_malloc_bytes(void *owner) { (void)owner; }

static void release_malloc_bytes(void *owner) { free(owner); }

static int clear_jni_exception(JNIEnv *env) {
  if (!(*env)->ExceptionCheck(env)) return 0;
  (*env)->ExceptionClear(env);
  return 1;
}

static int set_status_out(JNIEnv *env, jintArray out_status, NuxStatus status) {
  if (out_status == NULL) return 0;
  jsize count = (*env)->GetArrayLength(env, out_status);
  if (clear_jni_exception(env) || count != 1) return 0;
  jint value = (jint)status;
  (*env)->SetIntArrayRegion(env, out_status, 0, 1, &value);
  return !clear_jni_exception(env);
}

static NuxAssetCallbackStatus lookup_external_asset(
    void *raw_context, const struct NuxExternalAssetRequest *request,
    struct NuxRetainedBytes *out_bytes) {
  if (raw_context == NULL || request == NULL || out_bytes == NULL) {
    return NUX_ASSET_CALLBACK_STATUS_FAILED;
  }
  struct asset_import_context *context = raw_context;
  if (request->asset_index >= context->payload_count ||
      !context->payloads[request->asset_index].present) {
    return NUX_ASSET_CALLBACK_STATUS_NOT_FOUND;
  }
  const struct asset_payload *payload = &context->payloads[request->asset_index];
  uint8_t *owned = malloc(payload->len == 0 ? 1 : payload->len);
  if (owned == NULL) return NUX_ASSET_CALLBACK_STATUS_FAILED;
  if (payload->len != 0) memcpy(owned, payload->data, payload->len);
  memset(out_bytes, 0, sizeof(*out_bytes));
  out_bytes->struct_size = (uint32_t)sizeof(*out_bytes);
  out_bytes->data = owned;
  out_bytes->len = payload->len;
  out_bytes->owner = owned;
  out_bytes->retain = retain_malloc_bytes;
  out_bytes->release = release_malloc_bytes;
  return NUX_ASSET_CALLBACK_STATUS_OK;
}

static NuxAssetCallbackStatus decode_image(
    void *raw_context, const struct NuxImageDecodeRequest *request,
    struct NuxDecodedImage *out_image) {
  if (raw_context == NULL || request == NULL || out_image == NULL ||
      (request->encoded.data == NULL && request->encoded.len != 0) ||
      request->encoded.len > INT32_MAX) {
    return NUX_ASSET_CALLBACK_STATUS_FAILED;
  }
  struct asset_import_context *context = raw_context;
  JNIEnv *env = context->env;
  jclass decoder_class = NULL;
  jobject decoded = NULL;
  jclass decoded_class = NULL;
  jbyteArray pixels = NULL;
  uint8_t *owned = NULL;
  jbyteArray encoded = (*env)->NewByteArray(env, (jsize)request->encoded.len);
  if (clear_jni_exception(env) || encoded == NULL) {
    goto decode_image_failed;
  }
  if (request->encoded.len != 0) {
    (*env)->SetByteArrayRegion(env, encoded, 0, (jsize)request->encoded.len,
                              (const jbyte *)request->encoded.data);
    if (clear_jni_exception(env)) goto decode_image_failed;
  }
  decoder_class = (*env)->GetObjectClass(env, context->decoder);
  if (clear_jni_exception(env) || decoder_class == NULL) {
    goto decode_image_failed;
  }
  jmethodID decode = (*env)->GetMethodID(
      env, decoder_class, "decode",
      "([BIJ)Lai/nuxie/sdk/runtime/DecodedImage;");
  if (clear_jni_exception(env) || decode == NULL) goto decode_image_failed;
  decoded = (*env)->CallObjectMethod(
      env, context->decoder, decode, encoded,
      (jint)request->maximum_dimension,
      (jlong)request->maximum_decoded_bytes);
  if (clear_jni_exception(env) || decoded == NULL) goto decode_image_failed;
  (*env)->DeleteLocalRef(env, encoded);
  encoded = NULL;
  (*env)->DeleteLocalRef(env, decoder_class);
  decoder_class = NULL;

  decoded_class = (*env)->GetObjectClass(env, decoded);
  if (clear_jni_exception(env) || decoded_class == NULL) {
    goto decode_image_failed;
  }
  jmethodID get_width =
      (*env)->GetMethodID(env, decoded_class, "getWidth", "()I");
  if (clear_jni_exception(env) || get_width == NULL) goto decode_image_failed;
  jmethodID get_height =
      (*env)->GetMethodID(env, decoded_class, "getHeight", "()I");
  if (clear_jni_exception(env) || get_height == NULL) goto decode_image_failed;
  jmethodID get_row_bytes =
      (*env)->GetMethodID(env, decoded_class, "getRowBytes", "()I");
  if (clear_jni_exception(env) || get_row_bytes == NULL) {
    goto decode_image_failed;
  }
  jmethodID get_pixels =
      (*env)->GetMethodID(env, decoded_class, "getPixels", "()[B");
  if (clear_jni_exception(env) || get_pixels == NULL) goto decode_image_failed;
  jint width = (*env)->CallIntMethod(env, decoded, get_width);
  if (clear_jni_exception(env)) goto decode_image_failed;
  jint height = (*env)->CallIntMethod(env, decoded, get_height);
  if (clear_jni_exception(env)) goto decode_image_failed;
  jint row_bytes = (*env)->CallIntMethod(env, decoded, get_row_bytes);
  if (clear_jni_exception(env)) goto decode_image_failed;
  pixels =
      (jbyteArray)(*env)->CallObjectMethod(env, decoded, get_pixels);
  if (clear_jni_exception(env) || pixels == NULL || width <= 0 || height <= 0 ||
      row_bytes <= 0) {
    goto decode_image_failed;
  }
  jsize pixel_len = (*env)->GetArrayLength(env, pixels);
  if (clear_jni_exception(env)) goto decode_image_failed;
  uint64_t tight_row_bytes = (uint64_t)(uint32_t)width * 4u;
  uint64_t tight_byte_count = tight_row_bytes * (uint64_t)(uint32_t)height;
  if ((uint32_t)width > request->maximum_dimension ||
      (uint32_t)height > request->maximum_dimension ||
      tight_row_bytes > UINT32_MAX || (uint64_t)(uint32_t)row_bytes != tight_row_bytes ||
      tight_byte_count != (uint64_t)(uint32_t)pixel_len ||
      tight_byte_count > request->maximum_decoded_bytes) {
    goto decode_image_failed;
  }
  owned = malloc(pixel_len == 0 ? 1 : (size_t)pixel_len);
  if (owned != NULL && pixel_len != 0) {
    (*env)->GetByteArrayRegion(env, pixels, 0, pixel_len, (jbyte *)owned);
    if (clear_jni_exception(env)) goto decode_image_failed;
  }
  if (owned == NULL) goto decode_image_failed;
  (*env)->DeleteLocalRef(env, pixels);
  pixels = NULL;
  (*env)->DeleteLocalRef(env, decoded_class);
  decoded_class = NULL;
  (*env)->DeleteLocalRef(env, decoded);
  decoded = NULL;

  memset(out_image, 0, sizeof(*out_image));
  out_image->struct_size = (uint32_t)sizeof(*out_image);
  out_image->width = (uint32_t)width;
  out_image->height = (uint32_t)height;
  out_image->row_bytes = (uint32_t)row_bytes;
  out_image->pixel_format = NUX_PIXEL_FORMAT_RGBA8_PREMULTIPLIED_SRGB;
  out_image->pixels.struct_size = (uint32_t)sizeof(out_image->pixels);
  out_image->pixels.data = owned;
  out_image->pixels.len = (size_t)pixel_len;
  out_image->pixels.owner = owned;
  out_image->pixels.retain = retain_malloc_bytes;
  out_image->pixels.release = release_malloc_bytes;
  return NUX_ASSET_CALLBACK_STATUS_OK;

decode_image_failed:
  free(owned);
  if (pixels != NULL) (*env)->DeleteLocalRef(env, pixels);
  if (decoded_class != NULL) (*env)->DeleteLocalRef(env, decoded_class);
  if (decoded != NULL) (*env)->DeleteLocalRef(env, decoded);
  if (decoder_class != NULL) (*env)->DeleteLocalRef(env, decoder_class);
  if (encoded != NULL) (*env)->DeleteLocalRef(env, encoded);
  return NUX_ASSET_CALLBACK_STATUS_FAILED;
}

static int is_valid_utf8(const char *data, size_t len) {
  if (data == NULL) return len == 0;
  const uint8_t *bytes = (const uint8_t *)data;
  size_t index = 0;
  while (index < len) {
    uint8_t first = bytes[index];
    if (first <= 0x7f) {
      index++;
      continue;
    }
    if (first >= 0xc2 && first <= 0xdf) {
      if (len - index < 2 || bytes[index + 1] < 0x80 ||
          bytes[index + 1] > 0xbf) {
        return 0;
      }
      index += 2;
      continue;
    }
    if (first == 0xe0) {
      if (len - index < 3 || bytes[index + 1] < 0xa0 ||
          bytes[index + 1] > 0xbf || bytes[index + 2] < 0x80 ||
          bytes[index + 2] > 0xbf) {
        return 0;
      }
      index += 3;
      continue;
    }
    if ((first >= 0xe1 && first <= 0xec) ||
        (first >= 0xee && first <= 0xef)) {
      if (len - index < 3 || bytes[index + 1] < 0x80 ||
          bytes[index + 1] > 0xbf || bytes[index + 2] < 0x80 ||
          bytes[index + 2] > 0xbf) {
        return 0;
      }
      index += 3;
      continue;
    }
    if (first == 0xed) {
      if (len - index < 3 || bytes[index + 1] < 0x80 ||
          bytes[index + 1] > 0x9f || bytes[index + 2] < 0x80 ||
          bytes[index + 2] > 0xbf) {
        return 0;
      }
      index += 3;
      continue;
    }
    if (first == 0xf0) {
      if (len - index < 4 || bytes[index + 1] < 0x90 ||
          bytes[index + 1] > 0xbf || bytes[index + 2] < 0x80 ||
          bytes[index + 2] > 0xbf || bytes[index + 3] < 0x80 ||
          bytes[index + 3] > 0xbf) {
        return 0;
      }
      index += 4;
      continue;
    }
    if (first >= 0xf1 && first <= 0xf3) {
      if (len - index < 4 || bytes[index + 1] < 0x80 ||
          bytes[index + 1] > 0xbf || bytes[index + 2] < 0x80 ||
          bytes[index + 2] > 0xbf || bytes[index + 3] < 0x80 ||
          bytes[index + 3] > 0xbf) {
        return 0;
      }
      index += 4;
      continue;
    }
    if (first == 0xf4) {
      if (len - index < 4 || bytes[index + 1] < 0x80 ||
          bytes[index + 1] > 0x8f || bytes[index + 2] < 0x80 ||
          bytes[index + 2] > 0xbf || bytes[index + 3] < 0x80 ||
          bytes[index + 3] > 0xbf) {
        return 0;
      }
      index += 4;
      continue;
    }
    return 0;
  }
  return 1;
}

static jstring new_string_view(JNIEnv *env, struct NuxStringView view) {
  if (view.len > INT32_MAX || !is_valid_utf8(view.data, view.len)) return NULL;
  jclass string_class = NULL;
  jstring charset = NULL;
  jstring value = NULL;
  jbyteArray bytes = (*env)->NewByteArray(env, (jsize)view.len);
  if (clear_jni_exception(env) || bytes == NULL) goto new_string_view_failed;
  if (view.len != 0) {
    (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)view.len,
                              (const jbyte *)view.data);
    if (clear_jni_exception(env)) goto new_string_view_failed;
  }
  string_class = (*env)->FindClass(env, "java/lang/String");
  if (clear_jni_exception(env) || string_class == NULL) {
    goto new_string_view_failed;
  }
  jmethodID constructor = (*env)->GetMethodID(
      env, string_class, "<init>", "([BLjava/lang/String;)V");
  if (clear_jni_exception(env) || constructor == NULL) {
    goto new_string_view_failed;
  }
  charset = (*env)->NewStringUTF(env, "UTF-8");
  if (clear_jni_exception(env) || charset == NULL) goto new_string_view_failed;
  value = (jstring)(*env)->NewObject(
      env, string_class, constructor, bytes, charset);
  if (clear_jni_exception(env) || value == NULL) goto new_string_view_failed;
  (*env)->DeleteLocalRef(env, charset);
  (*env)->DeleteLocalRef(env, string_class);
  (*env)->DeleteLocalRef(env, bytes);
  return value;

new_string_view_failed:
  if (value != NULL) (*env)->DeleteLocalRef(env, value);
  if (charset != NULL) (*env)->DeleteLocalRef(env, charset);
  if (string_class != NULL) (*env)->DeleteLocalRef(env, string_class);
  if (bytes != NULL) (*env)->DeleteLocalRef(env, bytes);
  return NULL;
}

static jbyteArray new_byte_view(JNIEnv *env, struct NuxByteView view) {
  if ((view.data == NULL && view.len != 0) || view.len > INT32_MAX) return NULL;
  jbyteArray value = (*env)->NewByteArray(env, (jsize)view.len);
  if (clear_jni_exception(env) || value == NULL) return NULL;
  if (view.len != 0) {
    (*env)->SetByteArrayRegion(env, value, 0, (jsize)view.len,
                              (const jbyte *)view.data);
    if (clear_jni_exception(env)) {
      (*env)->DeleteLocalRef(env, value);
      return NULL;
    }
  }
  return value;
}

struct host_value_jni_context {
  jclass value_class;
  jclass field_class;
  jmethodID value_constructor;
  jmethodID field_constructor;
};

static jobject copy_host_value(
    JNIEnv *env, const struct NuxPlayerStepResult *result, size_t value_index,
    size_t depth, const struct host_value_jni_context *context,
    NuxStatus *reported_status) {
  if (depth > 64u) return NULL;

  struct NuxHostValueView view;
  memset(&view, 0, sizeof(view));
  view.struct_size = (uint32_t)sizeof(view);
  NuxStatus status =
      nux_player_step_result_host_value(result, value_index, &view);
  if (status != NUX_STATUS_OK) {
    *reported_status = status;
    return NULL;
  }
  if (view.kind > NUX_HOST_VALUE_KIND_OBJECT ||
      view.child_count > INT32_MAX ||
      (view.kind != NUX_HOST_VALUE_KIND_LIST &&
       view.kind != NUX_HOST_VALUE_KIND_OBJECT && view.child_count != 0)) {
    return NULL;
  }

  struct NuxStringView empty_string;
  memset(&empty_string, 0, sizeof(empty_string));
  jstring string_value = new_string_view(
      env, view.kind == NUX_HOST_VALUE_KIND_STRING ? view.string_value
                                                   : empty_string);
  if (string_value == NULL) return NULL;

  jsize list_count = view.kind == NUX_HOST_VALUE_KIND_LIST
                         ? (jsize)view.child_count
                         : 0;
  jsize object_count = view.kind == NUX_HOST_VALUE_KIND_OBJECT
                           ? (jsize)view.child_count
                           : 0;
  jobjectArray list_values =
      (*env)->NewObjectArray(env, list_count, context->value_class, NULL);
  jobjectArray object_values =
      (*env)->NewObjectArray(env, object_count, context->field_class, NULL);
  if (clear_jni_exception(env) || list_values == NULL || object_values == NULL) {
    if (object_values != NULL) (*env)->DeleteLocalRef(env, object_values);
    if (list_values != NULL) (*env)->DeleteLocalRef(env, list_values);
    (*env)->DeleteLocalRef(env, string_value);
    return NULL;
  }

  int failed = 0;
  for (size_t child_index = 0; child_index < view.child_count; child_index++) {
    struct NuxHostValueChildView child;
    memset(&child, 0, sizeof(child));
    child.struct_size = (uint32_t)sizeof(child);
    status = nux_player_step_result_host_value_child(
        result, value_index, child_index, &child);
    if (status != NUX_STATUS_OK) {
      *reported_status = status;
      failed = 1;
      break;
    }
    if (view.kind == NUX_HOST_VALUE_KIND_LIST &&
        (child.key.data != NULL || child.key.len != 0)) {
      failed = 1;
      break;
    }
    jobject child_value = copy_host_value(
        env, result, child.value_index, depth + 1u, context, reported_status);
    if (child_value == NULL) {
      failed = 1;
      break;
    }
    if (view.kind == NUX_HOST_VALUE_KIND_LIST) {
      (*env)->SetObjectArrayElement(env, list_values, (jsize)child_index,
                                    child_value);
      if (clear_jni_exception(env)) failed = 1;
    } else {
      jstring key = new_string_view(env, child.key);
      jobject field = NULL;
      if (key == NULL) {
        failed = 1;
      } else {
        field = (*env)->NewObject(env, context->field_class,
                                  context->field_constructor, key, child_value);
        if (clear_jni_exception(env) || field == NULL) {
          failed = 1;
        } else {
          (*env)->SetObjectArrayElement(env, object_values,
                                        (jsize)child_index, field);
          if (clear_jni_exception(env)) failed = 1;
        }
      }
      if (field != NULL) (*env)->DeleteLocalRef(env, field);
      if (key != NULL) (*env)->DeleteLocalRef(env, key);
    }
    (*env)->DeleteLocalRef(env, child_value);
    if (failed) break;
  }

  jobject value = NULL;
  if (!failed) {
    value = (*env)->NewObject(
        env, context->value_class, context->value_constructor, (jint)view.kind,
        (jboolean)(view.bool_value ? JNI_TRUE : JNI_FALSE),
        (jdouble)view.number_value, string_value, list_values, object_values);
    if (clear_jni_exception(env) || value == NULL) failed = 1;
  }
  if (failed && value != NULL) {
    (*env)->DeleteLocalRef(env, value);
    value = NULL;
  }
  (*env)->DeleteLocalRef(env, object_values);
  (*env)->DeleteLocalRef(env, list_values);
  (*env)->DeleteLocalRef(env, string_value);
  return value;
}

JNIEXPORT jobjectArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeFileInspectAssets(
    JNIEnv *env, jobject self, jbyteArray bytes) {
  (void)self;
  if (bytes == NULL) return NULL;
  jsize length = (*env)->GetArrayLength(env, bytes);
  if (clear_jni_exception(env)) return NULL;
  jbyte *data = (*env)->GetByteArrayElements(env, bytes, NULL);
  if (clear_jni_exception(env)) {
    if (data != NULL) {
      (*env)->ReleaseByteArrayElements(env, bytes, data, JNI_ABORT);
    }
    return NULL;
  }
  if (data == NULL) return NULL;
  struct NuxFile *file = NULL;
  struct NuxRenderCallbacks callbacks;
  memset(&callbacks, 0, sizeof(callbacks));
  callbacks.struct_size = (uint32_t)sizeof(callbacks);
  /* Inspection is script-inert and never opens a decoder. Admit external
   * video definitions so the signed inventory can be checked before playback. */
  struct NuxVideoPlaybackCapabilities video;
  memset(&video, 0, sizeof(video));
  video.struct_size = (uint32_t)sizeof(video);
  video.playback_available = 1;
  struct NuxCapiResult *import_result = NULL;
  NuxStatus status = nux_file_import_with_video_capabilities(
      (const uint8_t *)data, (size_t)length, &callbacks, &video, &file, &import_result);
  log_and_free_result("inspect_file_assets", status, import_result);
  (*env)->ReleaseByteArrayElements(env, bytes, data, JNI_ABORT);
  if (status != NUX_STATUS_OK || file == NULL) return NULL;

  size_t count = 0;
  if (nux_file_asset_count(file, &count) != NUX_STATUS_OK || count > INT32_MAX) {
    nux_file_free(file);
    return NULL;
  }
  jclass item_class = (*env)->FindClass(
      env, "ai/nuxie/sdk/runtime/NativeExpectedFileAsset");
  if (clear_jni_exception(env)) {
    if (item_class != NULL) (*env)->DeleteLocalRef(env, item_class);
    nux_file_free(file);
    return NULL;
  }
  if (item_class == NULL) {
    nux_file_free(file);
    return NULL;
  }
  jmethodID constructor = (*env)->GetMethodID(
      env, item_class, "<init>",
      "(IIZJLjava/lang/String;Ljava/lang/String;ZZI)V");
  if (clear_jni_exception(env) || constructor == NULL) {
    (*env)->DeleteLocalRef(env, item_class);
    nux_file_free(file);
    return NULL;
  }
  jobjectArray result =
      (*env)->NewObjectArray(env, (jsize)count, item_class, NULL);
  if (clear_jni_exception(env)) {
    if (result != NULL) (*env)->DeleteLocalRef(env, result);
    (*env)->DeleteLocalRef(env, item_class);
    nux_file_free(file);
    return NULL;
  }
  if (result == NULL) {
    (*env)->DeleteLocalRef(env, item_class);
    nux_file_free(file);
    return NULL;
  }
  int failed = 0;
  for (size_t index = 0; index < count; index++) {
    struct NuxFileAssetDescriptorView view;
    memset(&view, 0, sizeof(view));
    view.struct_size = (uint32_t)sizeof(view);
    if (nux_file_asset_descriptor(file, index, &view) != NUX_STATUS_OK) {
      failed = 1;
      break;
    }
    jstring name = new_string_view(env, view.name);
    if (name == NULL) {
      failed = 1;
      break;
    }
    jstring extension = new_string_view(env, view.file_extension);
    if (extension == NULL) {
      (*env)->DeleteLocalRef(env, name);
      failed = 1;
      break;
    }
    jobject item = (*env)->NewObject(
        env, item_class, constructor, (jint)view.ordinal, (jint)view.kind,
        (jboolean)(view.has_authored_id != 0), (jlong)view.authored_id,
        name, extension, (jboolean)(view.is_embedded != 0),
        (jboolean)(view.has_contents_record != 0),
        (jint)view.required_provider_flags);
    if (clear_jni_exception(env) || item == NULL) {
      failed = 1;
    } else {
      (*env)->SetObjectArrayElement(env, result, (jsize)index, item);
      if (clear_jni_exception(env)) failed = 1;
    }
    if (item != NULL) (*env)->DeleteLocalRef(env, item);
    (*env)->DeleteLocalRef(env, name);
    (*env)->DeleteLocalRef(env, extension);
    if (failed) break;
  }
  nux_file_free(file);
  (*env)->DeleteLocalRef(env, item_class);
  if (failed) {
    (*env)->DeleteLocalRef(env, result);
    return NULL;
  }
  return result;
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeFileNewConfigured(
    JNIEnv *env, jobject self, jlong renderer, jbyteArray bytes, jintArray ordinal_array,
    jintArray kind_array, jbooleanArray has_id_array, jlongArray id_array,
    jobjectArray name_array, jobjectArray extension_array,
    jbooleanArray embedded_array, jbooleanArray contents_array,
    jintArray flags_array, jintArray external_ordinal_array,
    jobjectArray external_payload_array, jobject decoder, jboolean video_enabled) {
  (void)self;
  if (renderer == 0 || bytes == NULL || ordinal_array == NULL || kind_array == NULL ||
      has_id_array == NULL || id_array == NULL || name_array == NULL ||
      extension_array == NULL || embedded_array == NULL ||
      contents_array == NULL || flags_array == NULL ||
      external_ordinal_array == NULL || external_payload_array == NULL ||
      decoder == NULL) {
    return 0;
  }
  jsize count = (*env)->GetArrayLength(env, ordinal_array);
  if (clear_jni_exception(env)) return 0;
  jsize external_count = (*env)->GetArrayLength(env, external_ordinal_array);
  if (clear_jni_exception(env)) return 0;
  jsize kind_count = (*env)->GetArrayLength(env, kind_array);
  if (clear_jni_exception(env)) return 0;
  jsize has_id_count = (*env)->GetArrayLength(env, has_id_array);
  if (clear_jni_exception(env)) return 0;
  jsize id_count = (*env)->GetArrayLength(env, id_array);
  if (clear_jni_exception(env)) return 0;
  jsize name_count = (*env)->GetArrayLength(env, name_array);
  if (clear_jni_exception(env)) return 0;
  jsize extension_count = (*env)->GetArrayLength(env, extension_array);
  if (clear_jni_exception(env)) return 0;
  jsize embedded_count = (*env)->GetArrayLength(env, embedded_array);
  if (clear_jni_exception(env)) return 0;
  jsize contents_count = (*env)->GetArrayLength(env, contents_array);
  if (clear_jni_exception(env)) return 0;
  jsize flags_count = (*env)->GetArrayLength(env, flags_array);
  if (clear_jni_exception(env)) return 0;
  jsize external_payload_count =
      (*env)->GetArrayLength(env, external_payload_array);
  if (clear_jni_exception(env)) return 0;
  if (count <= 0 || count > NUX_FILE_ASSET_CATALOG_HARD_MAX ||
      kind_count != count || has_id_count != count || id_count != count ||
      name_count != count || extension_count != count ||
      embedded_count != count || contents_count != count ||
      flags_count != count || external_payload_count != external_count) {
    return 0;
  }

  jint *ordinals = calloc((size_t)count, sizeof(*ordinals));
  jint *kinds = calloc((size_t)count, sizeof(*kinds));
  jboolean *has_ids = calloc((size_t)count, sizeof(*has_ids));
  jlong *ids = calloc((size_t)count, sizeof(*ids));
  jboolean *embedded = calloc((size_t)count, sizeof(*embedded));
  jboolean *contents = calloc((size_t)count, sizeof(*contents));
  jint *flags = calloc((size_t)count, sizeof(*flags));
  jint *external_ordinals = calloc((size_t)(external_count == 0 ? 1 : external_count),
                                   sizeof(*external_ordinals));
  struct NuxExpectedFileAssetDescriptor *expected =
      calloc((size_t)count, sizeof(*expected));
  char **names = calloc((size_t)count, sizeof(*names));
  char **extensions = calloc((size_t)count, sizeof(*extensions));
  struct asset_payload *payloads = calloc((size_t)count, sizeof(*payloads));
  jbyte *file_bytes = NULL;
  struct NuxFile *file = NULL;
  struct NuxCapiResult *result = NULL;
  NuxStatus status = NUX_STATUS_INVALID_ARGUMENT;
  if (ordinals == NULL || kinds == NULL || has_ids == NULL || ids == NULL ||
      embedded == NULL || contents == NULL || flags == NULL ||
      external_ordinals == NULL || expected == NULL || names == NULL ||
      extensions == NULL || payloads == NULL) {
    goto cleanup_configured_import;
  }
  (*env)->GetIntArrayRegion(env, ordinal_array, 0, count, ordinals);
  if (clear_jni_exception(env)) goto cleanup_configured_import;
  (*env)->GetIntArrayRegion(env, kind_array, 0, count, kinds);
  if (clear_jni_exception(env)) goto cleanup_configured_import;
  (*env)->GetBooleanArrayRegion(env, has_id_array, 0, count, has_ids);
  if (clear_jni_exception(env)) goto cleanup_configured_import;
  (*env)->GetLongArrayRegion(env, id_array, 0, count, ids);
  if (clear_jni_exception(env)) goto cleanup_configured_import;
  (*env)->GetBooleanArrayRegion(env, embedded_array, 0, count, embedded);
  if (clear_jni_exception(env)) goto cleanup_configured_import;
  (*env)->GetBooleanArrayRegion(env, contents_array, 0, count, contents);
  if (clear_jni_exception(env)) goto cleanup_configured_import;
  (*env)->GetIntArrayRegion(env, flags_array, 0, count, flags);
  if (clear_jni_exception(env)) goto cleanup_configured_import;
  if (external_count != 0) {
    (*env)->GetIntArrayRegion(env, external_ordinal_array, 0, external_count,
                             external_ordinals);
    if (clear_jni_exception(env)) goto cleanup_configured_import;
  }

  for (jsize index = 0; index < count; index++) {
    if (ordinals[index] != index || ids[index] < 0 || ids[index] > UINT32_MAX) {
      goto cleanup_configured_import;
    }
    jbyteArray name_bytes = (jbyteArray)(*env)->GetObjectArrayElement(
        env, name_array, index);
    if (clear_jni_exception(env)) {
      if (name_bytes != NULL) (*env)->DeleteLocalRef(env, name_bytes);
      goto cleanup_configured_import;
    }
    jbyteArray extension_bytes = (jbyteArray)(*env)->GetObjectArrayElement(
        env, extension_array, index);
    if (clear_jni_exception(env)) {
      if (name_bytes != NULL) (*env)->DeleteLocalRef(env, name_bytes);
      if (extension_bytes != NULL) (*env)->DeleteLocalRef(env, extension_bytes);
      goto cleanup_configured_import;
    }
    if (name_bytes == NULL || extension_bytes == NULL) {
      if (name_bytes != NULL) (*env)->DeleteLocalRef(env, name_bytes);
      if (extension_bytes != NULL) (*env)->DeleteLocalRef(env, extension_bytes);
      goto cleanup_configured_import;
    }
    jsize name_len = (*env)->GetArrayLength(env, name_bytes);
    if (clear_jni_exception(env)) {
      (*env)->DeleteLocalRef(env, name_bytes);
      (*env)->DeleteLocalRef(env, extension_bytes);
      goto cleanup_configured_import;
    }
    jsize extension_len = (*env)->GetArrayLength(env, extension_bytes);
    if (clear_jni_exception(env)) {
      (*env)->DeleteLocalRef(env, name_bytes);
      (*env)->DeleteLocalRef(env, extension_bytes);
      goto cleanup_configured_import;
    }
    names[index] = malloc(name_len == 0 ? 1 : (size_t)name_len);
    extensions[index] = malloc(extension_len == 0 ? 1 : (size_t)extension_len);
    if (names[index] == NULL || extensions[index] == NULL) {
      (*env)->DeleteLocalRef(env, name_bytes);
      (*env)->DeleteLocalRef(env, extension_bytes);
      goto cleanup_configured_import;
    }
    if (name_len != 0) {
      (*env)->GetByteArrayRegion(env, name_bytes, 0, name_len,
                                 (jbyte *)names[index]);
      if (clear_jni_exception(env)) {
        (*env)->DeleteLocalRef(env, name_bytes);
        (*env)->DeleteLocalRef(env, extension_bytes);
        goto cleanup_configured_import;
      }
    }
    if (extension_len != 0) {
      (*env)->GetByteArrayRegion(env, extension_bytes, 0, extension_len,
                                 (jbyte *)extensions[index]);
      if (clear_jni_exception(env)) {
        (*env)->DeleteLocalRef(env, name_bytes);
        (*env)->DeleteLocalRef(env, extension_bytes);
        goto cleanup_configured_import;
      }
    }
    (*env)->DeleteLocalRef(env, name_bytes);
    (*env)->DeleteLocalRef(env, extension_bytes);
    expected[index].struct_size = (uint32_t)sizeof(expected[index]);
    expected[index].ordinal = (size_t)ordinals[index];
    expected[index].kind = (uint32_t)kinds[index];
    expected[index].has_authored_id = has_ids[index] ? 1u : 0u;
    expected[index].authored_id = (uint32_t)ids[index];
    expected[index].name.data = names[index];
    expected[index].name.len = (size_t)name_len;
    expected[index].file_extension.data = extensions[index];
    expected[index].file_extension.len = (size_t)extension_len;
    expected[index].is_embedded = embedded[index] ? 1u : 0u;
    expected[index].has_contents_record = contents[index] ? 1u : 0u;
    expected[index].required_provider_flags = (uint32_t)flags[index];
  }
  for (jsize index = 0; index < external_count; index++) {
    jint ordinal = external_ordinals[index];
    if (ordinal < 0 || ordinal >= count || payloads[ordinal].present) {
      goto cleanup_configured_import;
    }
    jbyteArray bytes_value = (jbyteArray)(*env)->GetObjectArrayElement(
        env, external_payload_array, index);
    if (clear_jni_exception(env)) {
      if (bytes_value != NULL) (*env)->DeleteLocalRef(env, bytes_value);
      goto cleanup_configured_import;
    }
    if (bytes_value == NULL) goto cleanup_configured_import;
    jsize payload_len = (*env)->GetArrayLength(env, bytes_value);
    if (clear_jni_exception(env)) {
      (*env)->DeleteLocalRef(env, bytes_value);
      goto cleanup_configured_import;
    }
    payloads[ordinal].data = malloc(payload_len == 0 ? 1 : (size_t)payload_len);
    if (payloads[ordinal].data == NULL) {
      (*env)->DeleteLocalRef(env, bytes_value);
      goto cleanup_configured_import;
    }
    if (payload_len != 0) {
      (*env)->GetByteArrayRegion(env, bytes_value, 0, payload_len,
                                 (jbyte *)payloads[ordinal].data);
      if (clear_jni_exception(env)) {
        (*env)->DeleteLocalRef(env, bytes_value);
        goto cleanup_configured_import;
      }
    }
    (*env)->DeleteLocalRef(env, bytes_value);
    payloads[ordinal].len = (size_t)payload_len;
    payloads[ordinal].present = 1;
  }

  struct asset_import_context context = {
      .env = env,
      .decoder = decoder,
      .payloads = payloads,
      .payload_count = (size_t)count,
  };
  struct NuxAssetHooks hooks;
  memset(&hooks, 0, sizeof(hooks));
  hooks.struct_size = (uint32_t)sizeof(hooks);
  hooks.context = &context;
  hooks.lookup_external_asset = lookup_external_asset;
  hooks.decode_image = decode_image;
  hooks.maximum_external_asset_bytes = 32u * 1024u * 1024u;
  hooks.maximum_total_external_asset_bytes = 128u * 1024u * 1024u;
  hooks.maximum_image_dimension = 8192u;
  hooks.maximum_decoded_image_bytes = 256u * 1024u * 1024u;
  hooks.maximum_total_decoded_image_bytes = 512u * 1024u * 1024u;

  struct NuxHostCommandImportConfig host;
  configure_host_commands(&host);

  struct NuxFileImportConfig config;
  memset(&config, 0, sizeof(config));
  config.struct_size = (uint32_t)sizeof(config);
  config.host_commands = &host;
  config.asset_hooks = &hooks;
  config.expected_assets = expected;
  config.expected_asset_count = (size_t)count;
  struct NuxVideoPlaybackCapabilities video;
  memset(&video, 0, sizeof(video));
  video.struct_size = (uint32_t)sizeof(video);
  video.playback_available = 1;
  if (video_enabled) config.video_playback = &video;

  jsize file_len = (*env)->GetArrayLength(env, bytes);
  if (clear_jni_exception(env)) goto cleanup_configured_import;
  file_bytes = (*env)->GetByteArrayElements(env, bytes, NULL);
  if (clear_jni_exception(env) || file_bytes == NULL) {
    goto cleanup_configured_import;
  }
  status = nux_file_import_android_vulkan_with_trusted_wgsl(
      (struct NuxAndroidVulkanRenderer *)from_handle(renderer),
      (const uint8_t *)file_bytes, (size_t)file_len, &config, &file, &result);
  log_and_free_result("file_import_android_vulkan_with_trusted_wgsl", status,
                      result);
  result = NULL;

cleanup_configured_import:
  if (file_bytes != NULL) {
    (*env)->ReleaseByteArrayElements(env, bytes, file_bytes, JNI_ABORT);
  }
  if (result != NULL) {
    log_and_free_result("file_import_android_vulkan_with_trusted_wgsl", status,
                        result);
  }
  if (status != NUX_STATUS_OK && file != NULL) {
    nux_file_free(file);
    file = NULL;
  }
  clear_jni_exception(env);
  if (payloads != NULL) {
    for (jsize index = 0; index < count; index++) free(payloads[index].data);
  }
  if (names != NULL) {
    for (jsize index = 0; index < count; index++) {
      free(names[index]);
    }
  }
  if (extensions != NULL) {
    for (jsize index = 0; index < count; index++) {
      free(extensions[index]);
    }
  }
  free(ordinals);
  free(kinds);
  free(has_ids);
  free(ids);
  free(embedded);
  free(contents);
  free(flags);
  free(external_ordinals);
  free(expected);
  free(names);
  free(extensions);
  free(payloads);
  return status == NUX_STATUS_OK ? as_handle(file) : 0;
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeFileNew(
    JNIEnv *env, jobject self, jlong renderer, jbyteArray bytes) {
  (void)self;
  if (renderer == 0 || bytes == NULL) return 0;
  jsize length = (*env)->GetArrayLength(env, bytes);
  jbyte *data = (*env)->GetByteArrayElements(env, bytes, NULL);
  if (data == NULL) return 0;
  struct NuxFile *file = NULL;
  struct NuxCapiResult *result = NULL;
  struct NuxFileImportConfig config;
  memset(&config, 0, sizeof(config));
  config.struct_size = (uint32_t)sizeof(config);
  NuxStatus status = nux_file_import_android_vulkan(
      (struct NuxAndroidVulkanRenderer *)from_handle(renderer),
      (const uint8_t *)data, (size_t)length, &config, &file, &result);
  (*env)->ReleaseByteArrayElements(env, bytes, data, JNI_ABORT);
  log_and_free_result("file_import_android_vulkan", status, result);
  return status == NUX_STATUS_OK ? as_handle(file) : 0;
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeFileNewEmpty(
    JNIEnv *env, jobject self, jlong renderer, jfloat width, jfloat height) {
  (void)env;
  (void)self;
  if (!isfinite(width) || !isfinite(height) || width <= 0.0f || height <= 0.0f) return 0;
  struct NuxFile *file = NULL;
  if (renderer != 0) {
    typedef NuxStatus (*EmptyVulkanFn)(struct NuxAndroidVulkanRenderer *, float, float,
                                       struct NuxFile **, struct NuxCapiResult **);
    EmptyVulkanFn fn = NULL;
    void *sym = resolve_nux_capi_ext_symbol("nux_file_new_empty_android_vulkan");
    if (sym == NULL) return 0;
    memcpy(&fn, &sym, sizeof(sym));
    struct NuxCapiResult *result = NULL;
    NuxStatus status = fn((struct NuxAndroidVulkanRenderer *)from_handle(renderer),
                          (float)width, (float)height, &file, &result);
    log_and_free_result("file_new_empty_android_vulkan", status, result);
    return status == NUX_STATUS_OK ? as_handle(file) : 0;
  }
  typedef NuxStatus (*EmptyFn)(float, float, const struct NuxRenderCallbacks *, struct NuxFile **);
  EmptyFn fn = NULL;
  void *sym = resolve_nux_capi_ext_symbol("nux_file_new_empty");
  if (sym == NULL) return 0;
  memcpy(&fn, &sym, sizeof(sym));
  NuxStatus status = fn((float)width, (float)height, NULL, &file);
  return status == NUX_STATUS_OK ? as_handle(file) : 0;
}

static jint call_file_register_bytes(
    JNIEnv *env,
    jlong file_handle,
    jbyteArray name_utf8,
    jbyteArray bytes,
    const char *symbol_name) {
  if (file_handle == 0 || name_utf8 == NULL || bytes == NULL) {
    return (jint)NUX_STATUS_NULL_ARGUMENT;
  }
  typedef NuxStatus (*RegisterBytesFn)(
      struct NuxFile *, struct NuxStringView, const uint8_t *, size_t);
  RegisterBytesFn fn = NULL;
  void *sym = resolve_nux_capi_ext_symbol(symbol_name);
  if (sym == NULL) return (jint)NUX_STATUS_RUNTIME_ERROR;
  memcpy(&fn, &sym, sizeof(sym));

  jsize name_len = (*env)->GetArrayLength(env, name_utf8);
  jbyte *name_data = (*env)->GetByteArrayElements(env, name_utf8, NULL);
  if (name_data == NULL) return (jint)NUX_STATUS_RUNTIME_ERROR;

  jsize data_len = (*env)->GetArrayLength(env, bytes);
  jbyte *data = (*env)->GetByteArrayElements(env, bytes, NULL);
  if (data == NULL) {
    (*env)->ReleaseByteArrayElements(env, name_utf8, name_data, JNI_ABORT);
    return (jint)NUX_STATUS_RUNTIME_ERROR;
  }

  struct NuxStringView name_view = { (const char *)name_data, (size_t)name_len };
  NuxStatus status = fn(
      (struct NuxFile *)from_handle(file_handle),
      name_view,
      (const uint8_t *)data,
      (size_t)data_len);

  (*env)->ReleaseByteArrayElements(env, bytes, data, JNI_ABORT);
  (*env)->ReleaseByteArrayElements(env, name_utf8, name_data, JNI_ABORT);
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeFileRegisterFont(
    JNIEnv *env, jobject self, jlong file, jbyteArray name_utf8, jbyteArray bytes) {
  (void)self;
  return call_file_register_bytes(env, file, name_utf8, bytes, "nux_file_register_font");
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeFileRegisterImage(
    JNIEnv *env,
    jobject self,
    jlong file,
    jbyteArray name_utf8,
    jbyteArray bytes,
    jfloat width,
    jfloat height) {
  (void)self;
  if (file == 0 || name_utf8 == NULL || bytes == NULL) {
    return (jint)NUX_STATUS_NULL_ARGUMENT;
  }
  typedef NuxStatus (*RegisterImageFn)(
      struct NuxFile *, struct NuxStringView, const uint8_t *, size_t, float, float);
  RegisterImageFn fn = NULL;
  void *sym = resolve_nux_capi_ext_symbol("nux_file_register_image");
  if (sym == NULL) return (jint)NUX_STATUS_RUNTIME_ERROR;
  memcpy(&fn, &sym, sizeof(sym));

  jsize name_len = (*env)->GetArrayLength(env, name_utf8);
  jbyte *name_data = (*env)->GetByteArrayElements(env, name_utf8, NULL);
  if (name_data == NULL) return (jint)NUX_STATUS_RUNTIME_ERROR;

  jsize data_len = (*env)->GetArrayLength(env, bytes);
  jbyte *data = (*env)->GetByteArrayElements(env, bytes, NULL);
  if (data == NULL) {
    (*env)->ReleaseByteArrayElements(env, name_utf8, name_data, JNI_ABORT);
    return (jint)NUX_STATUS_RUNTIME_ERROR;
  }

  struct NuxStringView name_view = { (const char *)name_data, (size_t)name_len };
  NuxStatus status = fn(
      (struct NuxFile *)from_handle(file),
      name_view,
      (const uint8_t *)data,
      (size_t)data_len,
      (float)width,
      (float)height);

  (*env)->ReleaseByteArrayElements(env, bytes, data, JNI_ABORT);
  (*env)->ReleaseByteArrayElements(env, name_utf8, name_data, JNI_ABORT);
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeFileRegisterVideo(
    JNIEnv *env,
    jobject self,
    jlong file,
    jbyteArray name_utf8,
    jbyteArray bytes_or_null,
    jbyteArray source_key_utf8,
    jbyteArray content_type_utf8,
    jfloat width,
    jfloat height) {
  (void)self;
  if (file == 0 || name_utf8 == NULL || source_key_utf8 == NULL || content_type_utf8 == NULL) {
    return (jint)NUX_STATUS_NULL_ARGUMENT;
  }
  typedef NuxStatus (*RegisterVideoFn)(
      struct NuxFile *,
      struct NuxStringView,
      const uint8_t *,
      size_t,
      struct NuxStringView,
      struct NuxStringView,
      float,
      float);
  RegisterVideoFn fn = NULL;
  void *sym = resolve_nux_capi_ext_symbol("nux_file_register_video");
  if (sym == NULL) return (jint)NUX_STATUS_RUNTIME_ERROR;
  memcpy(&fn, &sym, sizeof(sym));

  jsize name_len = (*env)->GetArrayLength(env, name_utf8);
  jbyte *name_data = (*env)->GetByteArrayElements(env, name_utf8, NULL);
  if (name_data == NULL) return (jint)NUX_STATUS_RUNTIME_ERROR;

  jsize key_len = (*env)->GetArrayLength(env, source_key_utf8);
  jbyte *key_data = (*env)->GetByteArrayElements(env, source_key_utf8, NULL);
  if (key_data == NULL) {
    (*env)->ReleaseByteArrayElements(env, name_utf8, name_data, JNI_ABORT);
    return (jint)NUX_STATUS_RUNTIME_ERROR;
  }

  jsize ct_len = (*env)->GetArrayLength(env, content_type_utf8);
  jbyte *ct_data = (*env)->GetByteArrayElements(env, content_type_utf8, NULL);
  if (ct_data == NULL) {
    (*env)->ReleaseByteArrayElements(env, source_key_utf8, key_data, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, name_utf8, name_data, JNI_ABORT);
    return (jint)NUX_STATUS_RUNTIME_ERROR;
  }

  jsize data_len = 0;
  jbyte *data = NULL;
  if (bytes_or_null != NULL) {
    data_len = (*env)->GetArrayLength(env, bytes_or_null);
    if (data_len > 0) {
      data = (*env)->GetByteArrayElements(env, bytes_or_null, NULL);
      if (data == NULL) {
        (*env)->ReleaseByteArrayElements(env, content_type_utf8, ct_data, JNI_ABORT);
        (*env)->ReleaseByteArrayElements(env, source_key_utf8, key_data, JNI_ABORT);
        (*env)->ReleaseByteArrayElements(env, name_utf8, name_data, JNI_ABORT);
        return (jint)NUX_STATUS_RUNTIME_ERROR;
      }
    }
  }

  struct NuxStringView name_view = { (const char *)name_data, (size_t)name_len };
  struct NuxStringView key_view = { (const char *)key_data, (size_t)key_len };
  struct NuxStringView ct_view = { (const char *)ct_data, (size_t)ct_len };
  NuxStatus status = fn(
      (struct NuxFile *)from_handle(file),
      name_view,
      (const uint8_t *)data,
      (size_t)data_len,
      key_view,
      ct_view,
      (float)width,
      (float)height);

  if (data != NULL) {
    (*env)->ReleaseByteArrayElements(env, bytes_or_null, data, JNI_ABORT);
  }
  (*env)->ReleaseByteArrayElements(env, content_type_utf8, ct_data, JNI_ABORT);
  (*env)->ReleaseByteArrayElements(env, source_key_utf8, key_data, JNI_ABORT);
  (*env)->ReleaseByteArrayElements(env, name_utf8, name_data, JNI_ABORT);
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeFileRegisterScript(
    JNIEnv *env, jobject self, jlong file, jbyteArray name_utf8, jbyteArray bytes) {
  (void)self;
  return call_file_register_bytes(env, file, name_utf8, bytes, "nux_file_register_script");
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeFileRegisterShader(
    JNIEnv *env, jobject self, jlong file, jbyteArray name_utf8, jbyteArray bytes) {
  (void)self;
  return call_file_register_bytes(env, file, name_utf8, bytes, "nux_file_register_shader");
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeFileRegisterShaderWithTrustedWgsl(
    JNIEnv *env, jobject self, jlong file, jbyteArray name_utf8, jbyteArray bytes) {
  (void)self;
  return call_file_register_bytes(
      env, file, name_utf8, bytes, "nux_file_register_shader_with_trusted_wgsl");
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeFileRegisterModel3d(
    JNIEnv *env, jobject self, jlong file, jbyteArray name_utf8, jbyteArray bytes) {
  (void)self;
  return call_file_register_bytes(env, file, name_utf8, bytes, "nux_file_register_model3d");
}

JNIEXPORT void JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeFileFree(
    JNIEnv *env, jobject self, jlong file) {
  (void)env;
  (void)self;
  if (file != 0) nux_file_free((struct NuxFile *)from_handle(file));
}

JNIEXPORT jobject JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeFileViewModelCatalog(
    JNIEnv *env, jobject self, jlong file, jintArray status_out) {
  (void)self;
  if (status_out == NULL) return NULL;
  if (file == 0) {
    set_status_out(env, status_out, NUX_STATUS_NULL_ARGUMENT);
    return NULL;
  }
  struct NuxViewModelCatalog *catalog = NULL;
  jclass schema_class = NULL;
  jclass property_class = NULL;
  jclass authored_class = NULL;
  jclass catalog_class = NULL;
  jclass string_class = NULL;
  jobjectArray schemas = NULL;
  jobjectArray properties = NULL;
  jobjectArray authored = NULL;
  jobject result = NULL;
  int failed = 0;

  NuxStatus status = nux_file_view_model_catalog(
      (const struct NuxFile *)from_handle(file), &catalog);
  if (status != NUX_STATUS_OK || catalog == NULL) {
    if (status == NUX_STATUS_OK) status = NUX_STATUS_RUNTIME_ERROR;
    set_status_out(env, status_out, status);
    return NULL;
  }

  struct NuxViewModelCatalogInfo info;
  memset(&info, 0, sizeof(info));
  info.struct_size = (uint32_t)sizeof(info);
  status = nux_view_model_catalog_info(catalog, &info);
  if (status != NUX_STATUS_OK || info.schema_count > INT32_MAX ||
      info.property_count > INT32_MAX || info.authored_instance_count > INT32_MAX ||
      info.enum_label_count > INT32_MAX) {
    failed = 1;
    goto view_model_catalog_cleanup;
  }

  schema_class = (*env)->FindClass(
      env, "ai/nuxie/sdk/runtime/NativeViewModelSchema");
  if (clear_jni_exception(env) || schema_class == NULL) {
    failed = 1;
    goto view_model_catalog_cleanup;
  }
  property_class = (*env)->FindClass(
      env, "ai/nuxie/sdk/runtime/NativeViewModelProperty");
  if (clear_jni_exception(env) || property_class == NULL) {
    failed = 1;
    goto view_model_catalog_cleanup;
  }
  authored_class = (*env)->FindClass(
      env, "ai/nuxie/sdk/runtime/NativeViewModelAuthoredInstance");
  if (clear_jni_exception(env) || authored_class == NULL) {
    failed = 1;
    goto view_model_catalog_cleanup;
  }
  catalog_class = (*env)->FindClass(
      env, "ai/nuxie/sdk/runtime/NativeViewModelCatalog");
  if (clear_jni_exception(env) || catalog_class == NULL) {
    failed = 1;
    goto view_model_catalog_cleanup;
  }
  string_class = (*env)->FindClass(env, "java/lang/String");
  if (clear_jni_exception(env) || string_class == NULL) {
    failed = 1;
    goto view_model_catalog_cleanup;
  }

  jmethodID schema_constructor = (*env)->GetMethodID(
      env, schema_class, "<init>", "(JLjava/lang/String;JJJJJZ)V");
  if (clear_jni_exception(env) || schema_constructor == NULL) {
    failed = 1;
    goto view_model_catalog_cleanup;
  }
  jmethodID property_constructor = (*env)->GetMethodID(
      env, property_class, "<init>",
      "(JJLjava/lang/String;IJ[Ljava/lang/String;)V");
  if (clear_jni_exception(env) || property_constructor == NULL) {
    failed = 1;
    goto view_model_catalog_cleanup;
  }
  jmethodID authored_constructor = (*env)->GetMethodID(
      env, authored_class, "<init>", "(JJLjava/lang/String;)V");
  if (clear_jni_exception(env) || authored_constructor == NULL) {
    failed = 1;
    goto view_model_catalog_cleanup;
  }
  jmethodID catalog_constructor = (*env)->GetMethodID(
      env, catalog_class, "<init>",
      "([Lai/nuxie/sdk/runtime/NativeViewModelSchema;"
      "[Lai/nuxie/sdk/runtime/NativeViewModelProperty;"
      "[Lai/nuxie/sdk/runtime/NativeViewModelAuthoredInstance;)V");
  if (clear_jni_exception(env) || catalog_constructor == NULL) {
    failed = 1;
    goto view_model_catalog_cleanup;
  }

  schemas = (*env)->NewObjectArray(env, (jsize)info.schema_count,
                                   schema_class, NULL);
  if (clear_jni_exception(env) || schemas == NULL) {
    failed = 1;
    goto view_model_catalog_cleanup;
  }
  properties = (*env)->NewObjectArray(env, (jsize)info.property_count,
                                      property_class, NULL);
  if (clear_jni_exception(env) || properties == NULL) {
    failed = 1;
    goto view_model_catalog_cleanup;
  }
  authored = (*env)->NewObjectArray(env, (jsize)info.authored_instance_count,
                                    authored_class, NULL);
  if (clear_jni_exception(env) || authored == NULL) {
    failed = 1;
    goto view_model_catalog_cleanup;
  }

  for (size_t index = 0; index < info.schema_count; index++) {
    struct NuxViewModelSchemaView view;
    memset(&view, 0, sizeof(view));
    view.struct_size = (uint32_t)sizeof(view);
    NuxStatus accessor_status =
        nux_view_model_catalog_schema(catalog, index, &view);
    if (accessor_status != NUX_STATUS_OK) {
      status = accessor_status;
      failed = 1;
      break;
    }
    if (view.schema_index > INT64_MAX || view.first_property > INT64_MAX ||
        view.property_count > INT64_MAX ||
        view.first_authored_instance > INT64_MAX ||
        view.authored_instance_count > INT64_MAX ||
        (view.default_authored_instance != SIZE_MAX &&
         view.default_authored_instance > INT64_MAX)) {
      failed = 1;
      break;
    }
    jstring name = new_string_view(env, view.name);
    if (name == NULL) {
      failed = 1;
      break;
    }
    jlong default_instance = view.default_authored_instance == SIZE_MAX
                                 ? (jlong)-1
                                 : (jlong)view.default_authored_instance;
    jobject item = (*env)->NewObject(
        env, schema_class, schema_constructor, (jlong)view.schema_index, name,
        (jlong)view.first_property, (jlong)view.property_count,
        (jlong)view.first_authored_instance, (jlong)view.authored_instance_count,
        default_instance, (jboolean)(view.is_global != 0));
    if (clear_jni_exception(env) || item == NULL) {
      failed = 1;
    } else {
      (*env)->SetObjectArrayElement(env, schemas, (jsize)index, item);
      if (clear_jni_exception(env)) failed = 1;
    }
    if (item != NULL) (*env)->DeleteLocalRef(env, item);
    (*env)->DeleteLocalRef(env, name);
    if (failed) break;
  }

  for (size_t index = 0; !failed && index < info.property_count; index++) {
    struct NuxViewModelPropertyView view;
    memset(&view, 0, sizeof(view));
    view.struct_size = (uint32_t)sizeof(view);
    NuxStatus accessor_status =
        nux_view_model_catalog_property(catalog, index, &view);
    if (accessor_status != NUX_STATUS_OK) {
      status = accessor_status;
      failed = 1;
      break;
    }
    if (view.schema_index > INT64_MAX || view.property_index > INT64_MAX ||
        (view.referenced_schema_index != SIZE_MAX &&
         view.referenced_schema_index > INT64_MAX) ||
        view.enum_label_count > INT32_MAX ||
        view.first_enum_label > SIZE_MAX - view.enum_label_count) {
      failed = 1;
      break;
    }
    jstring name = new_string_view(env, view.name);
    if (name == NULL) {
      failed = 1;
      break;
    }
    jobjectArray labels = (*env)->NewObjectArray(
        env, (jsize)view.enum_label_count, string_class, NULL);
    if (clear_jni_exception(env) || labels == NULL) {
      if (labels != NULL) (*env)->DeleteLocalRef(env, labels);
      (*env)->DeleteLocalRef(env, name);
      failed = 1;
      break;
    }
    for (size_t offset = 0; offset < view.enum_label_count; offset++) {
      struct NuxStringView label_view;
      memset(&label_view, 0, sizeof(label_view));
      accessor_status = nux_view_model_catalog_enum_label(
          catalog, view.first_enum_label + offset, &label_view);
      if (accessor_status != NUX_STATUS_OK) {
        status = accessor_status;
        failed = 1;
        break;
      }
      jstring label = new_string_view(env, label_view);
      if (label == NULL) {
        failed = 1;
        break;
      }
      (*env)->SetObjectArrayElement(env, labels, (jsize)offset, label);
      if (clear_jni_exception(env)) failed = 1;
      (*env)->DeleteLocalRef(env, label);
      if (failed) break;
    }
    jobject item = NULL;
    if (!failed) {
      jlong referenced = view.referenced_schema_index == SIZE_MAX
                             ? (jlong)-1
                             : (jlong)view.referenced_schema_index;
      item = (*env)->NewObject(
          env, property_class, property_constructor, (jlong)view.schema_index,
          (jlong)view.property_index, name, (jint)view.kind, referenced, labels);
      if (clear_jni_exception(env) || item == NULL) {
        failed = 1;
      } else {
        (*env)->SetObjectArrayElement(env, properties, (jsize)index, item);
        if (clear_jni_exception(env)) failed = 1;
      }
    }
    if (item != NULL) (*env)->DeleteLocalRef(env, item);
    (*env)->DeleteLocalRef(env, labels);
    (*env)->DeleteLocalRef(env, name);
  }

  for (size_t index = 0; !failed && index < info.authored_instance_count;
       index++) {
    struct NuxViewModelAuthoredInstanceView view;
    memset(&view, 0, sizeof(view));
    view.struct_size = (uint32_t)sizeof(view);
    NuxStatus accessor_status =
        nux_view_model_catalog_authored_instance(catalog, index, &view);
    if (accessor_status != NUX_STATUS_OK) {
      status = accessor_status;
      failed = 1;
      break;
    }
    if (view.schema_index > INT64_MAX || view.instance_index > INT64_MAX ||
        (view.name.data == NULL && view.name.len != 0)) {
      failed = 1;
      break;
    }
    jstring name = NULL;
    if (view.name.data != NULL || view.name.len != 0) {
      name = new_string_view(env, view.name);
      if (name == NULL) {
        failed = 1;
        break;
      }
    }
    jobject item = (*env)->NewObject(
        env, authored_class, authored_constructor, (jlong)view.schema_index,
        (jlong)view.instance_index, name);
    if (clear_jni_exception(env) || item == NULL) {
      failed = 1;
    } else {
      (*env)->SetObjectArrayElement(env, authored, (jsize)index, item);
      if (clear_jni_exception(env)) failed = 1;
    }
    if (item != NULL) (*env)->DeleteLocalRef(env, item);
    if (name != NULL) (*env)->DeleteLocalRef(env, name);
  }

  if (!failed) {
    result = (*env)->NewObject(env, catalog_class, catalog_constructor,
                               schemas, properties, authored);
    if (clear_jni_exception(env) || result == NULL) failed = 1;
  }

view_model_catalog_cleanup:
  if (catalog != NULL) {
    NuxStatus free_status = nux_view_model_catalog_free(catalog);
    log_cleanup_failure("view_model_catalog_free", free_status);
  }
  if (authored != NULL) (*env)->DeleteLocalRef(env, authored);
  if (properties != NULL) (*env)->DeleteLocalRef(env, properties);
  if (schemas != NULL) (*env)->DeleteLocalRef(env, schemas);
  if (string_class != NULL) (*env)->DeleteLocalRef(env, string_class);
  if (catalog_class != NULL) (*env)->DeleteLocalRef(env, catalog_class);
  if (authored_class != NULL) (*env)->DeleteLocalRef(env, authored_class);
  if (property_class != NULL) (*env)->DeleteLocalRef(env, property_class);
  if (schema_class != NULL) (*env)->DeleteLocalRef(env, schema_class);
  if (failed && result != NULL) {
    (*env)->DeleteLocalRef(env, result);
    result = NULL;
  }
  clear_jni_exception(env);
  if (failed && status == NUX_STATUS_OK) status = NUX_STATUS_RUNTIME_ERROR;
  if (!set_status_out(env, status_out, status)) {
    if (result != NULL) (*env)->DeleteLocalRef(env, result);
    return NULL;
  }
  return result;
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeArtboardInstanceNewNamed(
    JNIEnv *env, jobject self, jlong file, jstring artboard_name) {
  (void)self;
  if (file == 0 || artboard_name == NULL) return 0;
  const char *name = (*env)->GetStringUTFChars(env, artboard_name, NULL);
  if (name == NULL) return 0;
  struct NuxStringView view = {name, strlen(name)};
  struct NuxArtboardInstance *instance = NULL;
  NuxStatus status = nux_artboard_instance_new_named(
      (const struct NuxFile *)from_handle(file), view, &instance);
  (*env)->ReleaseStringUTFChars(env, artboard_name, name);
  return status == NUX_STATUS_OK ? as_handle(instance) : 0;
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeArtboardInstanceNewDefault(
    JNIEnv *env, jobject self, jlong file) {
  (void)env;
  (void)self;
  if (file == 0) return 0;
  struct NuxArtboardInstance *instance = NULL;
  NuxStatus status = nux_artboard_instance_new(
      (const struct NuxFile *)from_handle(file), 0, &instance);
  return status == NUX_STATUS_OK ? as_handle(instance) : 0;
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeArtboardInstanceNewAt(
    JNIEnv *env, jobject self, jlong file, jint index) {
  (void)env;
  (void)self;
  if (file == 0 || index < 0) return 0;
  struct NuxArtboardInstance *instance = NULL;
  NuxStatus status = nux_artboard_instance_new(
      (const struct NuxFile *)from_handle(file), (size_t)index, &instance);
  return status == NUX_STATUS_OK ? as_handle(instance) : 0;
}

JNIEXPORT void JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeArtboardInstanceFree(
    JNIEnv *env, jobject self, jlong artboard) {
  (void)env;
  (void)self;
  if (artboard != 0) {
    nux_artboard_instance_free((struct NuxArtboardInstance *)from_handle(artboard));
  }
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeViewModelInstanceNew(
    JNIEnv *env, jobject self, jlong file, jint schema_index,
    jint authored_instance_index, jintArray status_out) {
  (void)self;
  if (status_out == NULL) return 0;
  if (file == 0) {
    set_status_out(env, status_out, NUX_STATUS_NULL_ARGUMENT);
    return 0;
  }
  if (schema_index < 0 || authored_instance_index < -1) {
    set_status_out(env, status_out, NUX_STATUS_INVALID_ARGUMENT);
    return 0;
  }
  struct NuxViewModelInstance *instance = NULL;
  NuxStatus status = authored_instance_index < 0
      ? nux_view_model_instance_new_schema_default(
            (const struct NuxFile *)from_handle(file), (size_t)schema_index,
            &instance)
      : nux_view_model_instance_new_authored(
            (const struct NuxFile *)from_handle(file), (size_t)schema_index,
            (size_t)authored_instance_index, &instance);
  if (status == NUX_STATUS_OK && instance == NULL) status = NUX_STATUS_RUNTIME_ERROR;
  if (!set_status_out(env, status_out, status)) {
    if (instance != NULL) nux_view_model_instance_free(instance);
    return 0;
  }
  return status == NUX_STATUS_OK ? as_handle(instance) : 0;
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeViewModelListItemAcquire(
    JNIEnv *env, jobject self, jlong owner, jbyteArray path, jint index,
    jlong expected_identity, jintArray status_out) {
  (void)self;
  if (status_out == NULL) return 0;
  NuxStatus status = NUX_STATUS_NULL_ARGUMENT;
  struct NuxViewModelInstance *child = NULL;
  if (index < 0) {
    status = NUX_STATUS_INVALID_ARGUMENT;
  } else if (owner != 0 && path != NULL) {
    jsize length = (*env)->GetArrayLength(env, path);
    if (clear_jni_exception(env)) {
      status = NUX_STATUS_RUNTIME_ERROR;
    } else if (length > 4096) {
      status = NUX_STATUS_LIMIT_EXCEEDED;
    } else {
      jbyte *bytes = (*env)->GetByteArrayElements(env, path, NULL);
      if (clear_jni_exception(env) || bytes == NULL) {
        if (bytes != NULL) (*env)->ReleaseByteArrayElements(env, path, bytes, JNI_ABORT);
        status = NUX_STATUS_RUNTIME_ERROR;
      } else {
        struct NuxStringView key = {(const char *)bytes, (size_t)length};
        status = nux_view_model_instance_list_item_acquire(
            (const struct NuxViewModelInstance *)from_handle(owner), key, (size_t)index, &child);
        (*env)->ReleaseByteArrayElements(env, path, bytes, JNI_ABORT);
        if (status == NUX_STATUS_OK && child == NULL) status = NUX_STATUS_RUNTIME_ERROR;
        if (status == NUX_STATUS_OK) {
          uint64_t identity = 0;
          status = nux_view_model_instance_identity(child, &identity);
          if (status == NUX_STATUS_OK && identity != (uint64_t)expected_identity) {
            status = NUX_STATUS_INVALID_ARGUMENT;
          }
        }
      }
    }
  }
  int returned_status = set_status_out(env, status_out, status);
  if (status != NUX_STATUS_OK || !returned_status) {
    if (child != NULL) nux_view_model_instance_free(child);
    return 0;
  }
  return as_handle(child);
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeViewModelInstanceNewDefault(
    JNIEnv *env, jobject self, jlong artboard, jintArray status_out) {
  (void)self;
  if (status_out == NULL) return 0;
  if (artboard == 0) {
    set_status_out(env, status_out, NUX_STATUS_NULL_ARGUMENT);
    return 0;
  }
  struct NuxViewModelInstance *instance = NULL;
  NuxStatus status = nux_view_model_instance_new_default(
      (const struct NuxArtboardInstance *)from_handle(artboard), &instance);
  if (status == NUX_STATUS_OK && instance == NULL) status = NUX_STATUS_RUNTIME_ERROR;
  if (!set_status_out(env, status_out, status)) {
    if (instance != NULL) nux_view_model_instance_free(instance);
    return 0;
  }
  return status == NUX_STATUS_OK ? as_handle(instance) : 0;
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeViewModelRootSchemaIndex(
    JNIEnv *env, jobject self, jlong view_model, jintArray status_out) {
  (void)self;
  if (status_out == NULL) return 0;
  if (view_model == 0) {
    set_status_out(env, status_out, NUX_STATUS_NULL_ARGUMENT);
    return 0;
  }
  struct NuxViewModelSnapshot *snapshot = NULL;
  NuxStatus status = nux_view_model_instance_snapshot(
      (const struct NuxViewModelInstance *)from_handle(view_model), &snapshot);
  jlong schema_index = 0;
  if (status == NUX_STATUS_OK && snapshot == NULL) status = NUX_STATUS_RUNTIME_ERROR;
  if (status == NUX_STATUS_OK) {
    struct NuxViewModelSnapshotInfo info;
    memset(&info, 0, sizeof(info));
    info.struct_size = (uint32_t)sizeof(info);
    status = nux_view_model_snapshot_info(snapshot, &info);
    int found_root = 0;
    for (size_t index = 0; status == NUX_STATUS_OK && index < info.instance_count; ++index) {
      struct NuxViewModelSnapshotInstanceView instance;
      memset(&instance, 0, sizeof(instance));
      instance.struct_size = (uint32_t)sizeof(instance);
      status = nux_view_model_snapshot_instance(snapshot, index, &instance);
      if (status == NUX_STATUS_OK && instance.instance_id == info.root_instance_id) {
        if (instance.schema_index > INT64_MAX || found_root) {
          status = NUX_STATUS_RUNTIME_ERROR;
        } else {
          schema_index = (jlong)instance.schema_index;
          found_root = 1;
        }
      }
    }
    if (status == NUX_STATUS_OK && !found_root) status = NUX_STATUS_RUNTIME_ERROR;
  }
  if (snapshot != NULL) {
    NuxStatus free_status = nux_view_model_snapshot_free(snapshot);
    if (status == NUX_STATUS_OK) status = free_status;
  }
  if (!set_status_out(env, status_out, status)) return 0;
  return status == NUX_STATUS_OK ? schema_index : 0;
}

JNIEXPORT jobject JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeViewModelInstanceSnapshot(
    JNIEnv *env, jobject self, jlong view_model, jintArray status_out) {
  (void)self;
  if (status_out == NULL) return NULL;
  if (view_model == 0) {
    set_status_out(env, status_out, NUX_STATUS_NULL_ARGUMENT);
    return NULL;
  }

  struct NuxViewModelSnapshot *snapshot = NULL;
  jclass instance_class = NULL;
  jclass value_class = NULL;
  jclass snapshot_class = NULL;
  jobjectArray instances = NULL;
  jobjectArray values = NULL;
  jobject result = NULL;
  NuxStatus status = nux_view_model_instance_snapshot(
      (const struct NuxViewModelInstance *)from_handle(view_model), &snapshot);
  if (status == NUX_STATUS_OK && snapshot == NULL) status = NUX_STATUS_RUNTIME_ERROR;
  if (status != NUX_STATUS_OK) goto view_model_snapshot_cleanup;

  struct NuxViewModelSnapshotInfo info;
  memset(&info, 0, sizeof(info));
  info.struct_size = (uint32_t)sizeof(info);
  status = nux_view_model_snapshot_info(snapshot, &info);
  if (status != NUX_STATUS_OK || info.instance_count > INT32_MAX ||
      info.value_count > INT32_MAX || info.list_item_count > INT32_MAX) {
    if (status == NUX_STATUS_OK) status = NUX_STATUS_RUNTIME_ERROR;
    goto view_model_snapshot_cleanup;
  }

  instance_class = (*env)->FindClass(
      env, "ai/nuxie/sdk/runtime/NativeViewModelSnapshotInstance");
  if (clear_jni_exception(env) || instance_class == NULL) {
    status = NUX_STATUS_RUNTIME_ERROR;
    goto view_model_snapshot_cleanup;
  }
  value_class = (*env)->FindClass(
      env, "ai/nuxie/sdk/runtime/NativeViewModelSnapshotValue");
  if (clear_jni_exception(env) || value_class == NULL) {
    status = NUX_STATUS_RUNTIME_ERROR;
    goto view_model_snapshot_cleanup;
  }
  snapshot_class = (*env)->FindClass(
      env, "ai/nuxie/sdk/runtime/NativeViewModelSnapshot");
  if (clear_jni_exception(env) || snapshot_class == NULL) {
    status = NUX_STATUS_RUNTIME_ERROR;
    goto view_model_snapshot_cleanup;
  }

  jmethodID instance_constructor = (*env)->GetMethodID(
      env, instance_class, "<init>", "(JJ)V");
  if (clear_jni_exception(env) || instance_constructor == NULL) {
    status = NUX_STATUS_RUNTIME_ERROR;
    goto view_model_snapshot_cleanup;
  }
  jmethodID value_constructor = (*env)->GetMethodID(
      env, value_class, "<init>", "(JJLjava/lang/String;I[BJFZJ[J)V");
  if (clear_jni_exception(env) || value_constructor == NULL) {
    status = NUX_STATUS_RUNTIME_ERROR;
    goto view_model_snapshot_cleanup;
  }
  jmethodID snapshot_constructor = (*env)->GetMethodID(
      env, snapshot_class, "<init>",
      "(J[Lai/nuxie/sdk/runtime/NativeViewModelSnapshotInstance;"
      "[Lai/nuxie/sdk/runtime/NativeViewModelSnapshotValue;)V");
  if (clear_jni_exception(env) || snapshot_constructor == NULL) {
    status = NUX_STATUS_RUNTIME_ERROR;
    goto view_model_snapshot_cleanup;
  }

  instances = (*env)->NewObjectArray(
      env, (jsize)info.instance_count, instance_class, NULL);
  if (clear_jni_exception(env) || instances == NULL) {
    status = NUX_STATUS_RUNTIME_ERROR;
    goto view_model_snapshot_cleanup;
  }
  values = (*env)->NewObjectArray(
      env, (jsize)info.value_count, value_class, NULL);
  if (clear_jni_exception(env) || values == NULL) {
    status = NUX_STATUS_RUNTIME_ERROR;
    goto view_model_snapshot_cleanup;
  }

  for (size_t index = 0; index < info.instance_count; ++index) {
    struct NuxViewModelSnapshotInstanceView view;
    memset(&view, 0, sizeof(view));
    view.struct_size = (uint32_t)sizeof(view);
    status = nux_view_model_snapshot_instance(snapshot, index, &view);
    if (status != NUX_STATUS_OK || view.schema_index > INT64_MAX) {
      if (status == NUX_STATUS_OK) status = NUX_STATUS_RUNTIME_ERROR;
      goto view_model_snapshot_cleanup;
    }
    jobject instance = (*env)->NewObject(
        env, instance_class, instance_constructor, (jlong)view.instance_id,
        (jlong)view.schema_index);
    if (clear_jni_exception(env) || instance == NULL) {
      if (instance != NULL) (*env)->DeleteLocalRef(env, instance);
      status = NUX_STATUS_RUNTIME_ERROR;
      goto view_model_snapshot_cleanup;
    }
    (*env)->SetObjectArrayElement(env, instances, (jsize)index, instance);
    (*env)->DeleteLocalRef(env, instance);
    if (clear_jni_exception(env)) {
      status = NUX_STATUS_RUNTIME_ERROR;
      goto view_model_snapshot_cleanup;
    }
  }

  for (size_t index = 0; index < info.value_count; ++index) {
    struct NuxViewModelSnapshotValueView view;
    memset(&view, 0, sizeof(view));
    view.struct_size = (uint32_t)sizeof(view);
    status = nux_view_model_snapshot_value(snapshot, index, &view);
    if (status != NUX_STATUS_OK || view.property_index > INT64_MAX ||
        (view.kind == NUX_VIEW_MODEL_VALUE_KIND_BOOL && view.bool_value > 1u)) {
      if (status == NUX_STATUS_OK) status = NUX_STATUS_RUNTIME_ERROR;
      goto view_model_snapshot_cleanup;
    }
    jstring name = new_string_view(env, view.name);
    if (name == NULL) {
      status = NUX_STATUS_RUNTIME_ERROR;
      goto view_model_snapshot_cleanup;
    }
    jbyteArray bytes = new_byte_view(env, view.bytes_value);
    if (bytes == NULL) {
      (*env)->DeleteLocalRef(env, name);
      status = NUX_STATUS_RUNTIME_ERROR;
      goto view_model_snapshot_cleanup;
    }
    if (view.first_list_item > info.list_item_count ||
        view.list_item_count > info.list_item_count - view.first_list_item) {
      (*env)->DeleteLocalRef(env, bytes);
      (*env)->DeleteLocalRef(env, name);
      status = NUX_STATUS_RUNTIME_ERROR;
      goto view_model_snapshot_cleanup;
    }
    jlongArray list_items = (*env)->NewLongArray(env, (jsize)view.list_item_count);
    if (clear_jni_exception(env) || list_items == NULL) {
      (*env)->DeleteLocalRef(env, bytes);
      (*env)->DeleteLocalRef(env, name);
      status = NUX_STATUS_RUNTIME_ERROR;
      goto view_model_snapshot_cleanup;
    }
    for (size_t item = 0; item < view.list_item_count; ++item) {
      uint64_t identity = 0;
      status = nux_view_model_snapshot_list_item(snapshot, view.first_list_item + item, &identity);
      if (status != NUX_STATUS_OK) break;
      jlong copied = (jlong)identity;
      (*env)->SetLongArrayRegion(env, list_items, (jsize)item, 1, &copied);
      if (clear_jni_exception(env)) { status = NUX_STATUS_RUNTIME_ERROR; break; }
    }
    if (status != NUX_STATUS_OK) {
      (*env)->DeleteLocalRef(env, list_items);
      (*env)->DeleteLocalRef(env, bytes);
      (*env)->DeleteLocalRef(env, name);
      goto view_model_snapshot_cleanup;
    }
    jobject value = (*env)->NewObject(
        env, value_class, value_constructor, (jlong)view.owner_instance_id,
        (jlong)view.property_index, name, (jint)view.kind, bytes,
        (jlong)view.referenced_instance_id, (jfloat)view.number_value,
        (jboolean)(view.bool_value == 1u ? JNI_TRUE : JNI_FALSE),
        (jlong)view.integer_value, list_items);
    (*env)->DeleteLocalRef(env, list_items);
    if (clear_jni_exception(env) || value == NULL) {
      if (value != NULL) (*env)->DeleteLocalRef(env, value);
      (*env)->DeleteLocalRef(env, bytes);
      (*env)->DeleteLocalRef(env, name);
      status = NUX_STATUS_RUNTIME_ERROR;
      goto view_model_snapshot_cleanup;
    }
    (*env)->SetObjectArrayElement(env, values, (jsize)index, value);
    (*env)->DeleteLocalRef(env, value);
    (*env)->DeleteLocalRef(env, bytes);
    (*env)->DeleteLocalRef(env, name);
    if (clear_jni_exception(env)) {
      status = NUX_STATUS_RUNTIME_ERROR;
      goto view_model_snapshot_cleanup;
    }
  }

  result = (*env)->NewObject(
      env, snapshot_class, snapshot_constructor, (jlong)info.root_instance_id,
      instances, values);
  if (clear_jni_exception(env) || result == NULL) {
    if (result != NULL) (*env)->DeleteLocalRef(env, result);
    result = NULL;
    status = NUX_STATUS_RUNTIME_ERROR;
  }

view_model_snapshot_cleanup:
  if (values != NULL) (*env)->DeleteLocalRef(env, values);
  if (instances != NULL) (*env)->DeleteLocalRef(env, instances);
  if (snapshot_class != NULL) (*env)->DeleteLocalRef(env, snapshot_class);
  if (value_class != NULL) (*env)->DeleteLocalRef(env, value_class);
  if (instance_class != NULL) (*env)->DeleteLocalRef(env, instance_class);
  if (snapshot != NULL) {
    NuxStatus free_status = nux_view_model_snapshot_free(snapshot);
    if (status == NUX_STATUS_OK) status = free_status;
  }
  if (status != NUX_STATUS_OK && result != NULL) {
    (*env)->DeleteLocalRef(env, result);
    result = NULL;
  }
  if (!set_status_out(env, status_out, status)) {
    if (result != NULL) (*env)->DeleteLocalRef(env, result);
    return NULL;
  }
  return status == NUX_STATUS_OK ? result : NULL;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeArtboardInstanceBindViewModel(
    JNIEnv *env, jobject self, jlong artboard, jlong view_model) {
  (void)env;
  (void)self;
  if (artboard == 0 || view_model == 0) return (jint)NUX_STATUS_NULL_ARGUMENT;
  return (jint)nux_artboard_instance_bind_view_model(
      (struct NuxArtboardInstance *)from_handle(artboard),
      (const struct NuxViewModelInstance *)from_handle(view_model));
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeViewModelMutate(
    JNIEnv *env, jobject self, jlong view_model, jint kind, jbyteArray path,
    jbyteArray bytes_value, jfloat number_value, jlong integer_value,
    jboolean bool_value, jlong related_view_model, jlong index, jlong second_index) {
  (void)self;
  if (view_model == 0 || path == NULL || bytes_value == NULL) {
    return (jint)NUX_STATUS_NULL_ARGUMENT;
  }
  if (!((kind >= NUX_VIEW_MODEL_MUTATION_KIND_SET_STRING &&
         kind <= NUX_VIEW_MODEL_MUTATION_KIND_SET_IMAGE) ||
        kind == NUX_VIEW_MODEL_MUTATION_KIND_SET_VIEW_MODEL ||
        kind == NUX_VIEW_MODEL_MUTATION_KIND_LIST_INSERT ||
        kind == NUX_VIEW_MODEL_MUTATION_KIND_LIST_REMOVE ||
        kind == NUX_VIEW_MODEL_MUTATION_KIND_LIST_MOVE ||
        kind == NUX_VIEW_MODEL_MUTATION_KIND_LIST_CLEAR ||
        kind == NUX_VIEW_MODEL_MUTATION_KIND_LIST_SET)) {
    return (jint)NUX_STATUS_INVALID_ARGUMENT;
  }
  if ((kind == NUX_VIEW_MODEL_MUTATION_KIND_SET_VIEW_MODEL ||
       kind == NUX_VIEW_MODEL_MUTATION_KIND_LIST_INSERT ||
       kind == NUX_VIEW_MODEL_MUTATION_KIND_LIST_SET) &&
      related_view_model == 0) {
    return (jint)NUX_STATUS_NULL_ARGUMENT;
  }
  if (index < 0 || second_index < 0) return (jint)NUX_STATUS_INVALID_ARGUMENT;
  jsize path_len = (*env)->GetArrayLength(env, path);
  if (clear_jni_exception(env)) return (jint)NUX_STATUS_RUNTIME_ERROR;
  jsize bytes_len = (*env)->GetArrayLength(env, bytes_value);
  if (clear_jni_exception(env)) return (jint)NUX_STATUS_RUNTIME_ERROR;
  jbyte *path_data = (*env)->GetByteArrayElements(env, path, NULL);
  if (clear_jni_exception(env) || path_data == NULL) {
    if (path_data != NULL) {
      (*env)->ReleaseByteArrayElements(env, path, path_data, JNI_ABORT);
    }
    return (jint)NUX_STATUS_RUNTIME_ERROR;
  }
  jbyte *bytes_data = (*env)->GetByteArrayElements(env, bytes_value, NULL);
  if (clear_jni_exception(env) || bytes_data == NULL) {
    if (bytes_data != NULL) {
      (*env)->ReleaseByteArrayElements(env, bytes_value, bytes_data, JNI_ABORT);
    }
    (*env)->ReleaseByteArrayElements(env, path, path_data, JNI_ABORT);
    return (jint)NUX_STATUS_RUNTIME_ERROR;
  }

  struct NuxViewModelMutation mutation;
  memset(&mutation, 0, sizeof(mutation));
  mutation.kind = (uint32_t)kind;
  mutation.instance = (struct NuxViewModelInstance *)from_handle(view_model);
  mutation.path.data = (const char *)path_data;
  mutation.path.len = (size_t)path_len;
  mutation.bytes_value.data = (const uint8_t *)bytes_data;
  mutation.bytes_value.len = (size_t)bytes_len;
  mutation.number_value = number_value;
  mutation.integer_value = (uint64_t)integer_value;
  mutation.bool_value = bool_value == JNI_TRUE ? 1u : 0u;
  mutation.related_instance =
      (struct NuxViewModelInstance *)from_handle(related_view_model);
  mutation.index = (size_t)index;
  mutation.second_index = (size_t)second_index;
  struct NuxViewModelMutationBatch batch;
  memset(&batch, 0, sizeof(batch));
  batch.struct_size = (uint32_t)sizeof(batch);
  batch.mutations = &mutation;
  batch.mutation_count = 1;
  struct NuxViewModelMutationResult *result = NULL;
  NuxStatus status = nux_view_model_mutate(&batch, &result);
  (*env)->ReleaseByteArrayElements(env, bytes_value, bytes_data, JNI_ABORT);
  (*env)->ReleaseByteArrayElements(env, path, path_data, JNI_ABORT);

  if (result != NULL) {
    struct NuxViewModelMutationResultInfo info;
    memset(&info, 0, sizeof(info));
    info.struct_size = (uint32_t)sizeof(info);
    NuxStatus info_status = nux_view_model_mutation_result_info(result, &info);
    if (info_status != NUX_STATUS_OK || info.status != status) {
      status = info_status == NUX_STATUS_OK ? NUX_STATUS_RUNTIME_ERROR : info_status;
    } else if (status != NUX_STATUS_OK) {
      log_native_warning("view_model_mutate", (int)status, info.code.data, info.code.len,
                         info.message.data, info.message.len);
    }
    NuxStatus free_status = nux_view_model_mutation_result_free(result);
    log_cleanup_failure("view_model_mutation_result_free", free_status);
  } else if (status == NUX_STATUS_OK) {
    status = NUX_STATUS_RUNTIME_ERROR;
  }
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeViewModelInstanceFree(
    JNIEnv *env, jobject self, jlong view_model) {
  (void)env;
  (void)self;
  if (view_model == 0) return (jint)NUX_STATUS_NULL_ARGUMENT;
  return (jint)nux_view_model_instance_free(
      (struct NuxViewModelInstance *)from_handle(view_model));
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerNewDefault(
    JNIEnv *env, jobject self, jlong artboard) {
  (void)env;
  (void)self;
  if (artboard == 0) return 0;
  struct NuxPlayer *player = NULL;
  NuxStatus status = nux_player_new_default(
      (struct NuxArtboardInstance *)from_handle(artboard), &player);
  return status == NUX_STATUS_OK ? as_handle(player) : 0;
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerNewStateMachineNamed(
    JNIEnv *env, jobject self, jlong artboard, jstring machine_name) {
  (void)self;
  if (artboard == 0 || machine_name == NULL) return 0;
  const char *name = (*env)->GetStringUTFChars(env, machine_name, NULL);
  if (name == NULL) return 0;
  struct NuxStringView view = {name, strlen(name)};
  struct NuxPlayer *player = NULL;
  NuxStatus status = nux_player_new_state_machine_named(
      (struct NuxArtboardInstance *)from_handle(artboard), view, &player);
  (*env)->ReleaseStringUTFChars(env, machine_name, name);
  return status == NUX_STATUS_OK ? as_handle(player) : 0;
}

// Metadata is copied while its file/player owner is still live on the native lane.
JNIEXPORT jobjectArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeFileStateMachineNames(
    JNIEnv *env, jobject self, jlong file_handle, jbyteArray artboard_name,
    jintArray status_out) {
  (void)self;
  const struct NuxFile *file = (const struct NuxFile *)from_handle(file_handle);
  NuxStatus status = NUX_STATUS_NULL_ARGUMENT;
  jobjectArray result = NULL;
  jclass string_class = NULL;
  jbyte *name = NULL;
  size_t artboard_index = 0, count = 0;
  if (file == NULL) goto machine_names_done;
  if (artboard_name != NULL) {
    jsize length = (*env)->GetArrayLength(env, artboard_name);
    name = (*env)->GetByteArrayElements(env, artboard_name, NULL);
    if (clear_jni_exception(env) || name == NULL) {
      status = NUX_STATUS_RUNTIME_ERROR;
      goto machine_names_done;
    }
    status = nux_file_artboard_count(file, &count);
    if (status != NUX_STATUS_OK) goto machine_names_done;
    for (artboard_index = 0; artboard_index < count; artboard_index++) {
      struct NuxStringView candidate = {0};
      status = nux_file_artboard_name(file, artboard_index, &candidate);
      if (status != NUX_STATUS_OK) goto machine_names_done;
      if (candidate.len == (size_t)length &&
          (length == 0 || memcmp(candidate.data, name, (size_t)length) == 0)) break;
    }
    if (artboard_index == count) {
      status = NUX_STATUS_RUNTIME_ERROR;
      goto machine_names_done;
    }
  }
  status = nux_file_artboard_state_machine_count(file, artboard_index, &count);
  if (status != NUX_STATUS_OK) goto machine_names_done;
  if (count > INT32_MAX) { status = NUX_STATUS_RUNTIME_ERROR; goto machine_names_done; }
  string_class = (*env)->FindClass(env, "java/lang/String");
  if (clear_jni_exception(env) || string_class == NULL) {
    status = NUX_STATUS_RUNTIME_ERROR;
    goto machine_names_done;
  }
  result = (*env)->NewObjectArray(env, (jsize)count, string_class, NULL);
  if (clear_jni_exception(env) || result == NULL) {
    status = NUX_STATUS_RUNTIME_ERROR;
    goto machine_names_done;
  }
  for (size_t index = 0; index < count; index++) {
    struct NuxStringView value = {0};
    status = nux_file_artboard_state_machine_name(file, artboard_index, index, &value);
    if (status != NUX_STATUS_OK) goto machine_names_done;
    jstring copied = new_string_view(env, value);
    if (copied == NULL) { status = NUX_STATUS_RUNTIME_ERROR; goto machine_names_done; }
    (*env)->SetObjectArrayElement(env, result, (jsize)index, copied);
    (*env)->DeleteLocalRef(env, copied);
    if (clear_jni_exception(env)) { status = NUX_STATUS_RUNTIME_ERROR; goto machine_names_done; }
  }
machine_names_done:
  if (name != NULL) (*env)->ReleaseByteArrayElements(env, artboard_name, name, JNI_ABORT);
  if (string_class != NULL) (*env)->DeleteLocalRef(env, string_class);
  if (status != NUX_STATUS_OK && result != NULL) {
    (*env)->DeleteLocalRef(env, result);
    result = NULL;
  }
  if (!set_status_out(env, status_out, status)) {
    if (result != NULL) (*env)->DeleteLocalRef(env, result);
    return NULL;
  }
  return result;
}

JNIEXPORT jstring JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerStateMachineName(
    JNIEnv *env, jobject self, jlong player, jintArray status_out) {
  (void)self;
  struct NuxPlayerInfo info = {0};
  info.struct_size = sizeof(info);
  NuxStatus status = nux_player_info((const struct NuxPlayer *)from_handle(player), &info);
  jstring result = NULL;
  if (status == NUX_STATUS_OK) {
    struct NuxStringView name = info.kind == NUX_PLAYER_KIND_STATE_MACHINE
        ? info.name : (struct NuxStringView){"", 0};
    result = new_string_view(env, name);
    if (result == NULL) status = NUX_STATUS_RUNTIME_ERROR;
  }
  if (!set_status_out(env, status_out, status)) {
    if (result != NULL) (*env)->DeleteLocalRef(env, result);
    return NULL;
  }
  return result;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerEnableSemantics(
    JNIEnv *env, jobject self, jlong player) {
  (void)env; (void)self;
  return nux_player_enable_semantics((struct NuxPlayer *)from_handle(player));
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerSemanticSnapshot(
    JNIEnv *env, jobject self, jlong player, jintArray status_out) {
  (void)self;
  struct NuxSemanticSnapshot *snapshot = NULL;
  NuxStatus status = nux_player_semantic_snapshot(
      (const struct NuxPlayer *)from_handle(player), &snapshot);
  if (!set_status_out(env, status_out, status)) {
    if (snapshot != NULL) nux_semantic_snapshot_free(snapshot);
    return 0;
  }
  return (jlong)(intptr_t)snapshot;
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerSemanticNodeForTextRun(
    JNIEnv *env, jobject self, jlong player, jlong snapshot, jbyteArray name, jintArray status_out) {
  (void)self;
  uint32_t node_id = 0;
  NuxStatus status = NUX_STATUS_NULL_ARGUMENT;
  if (name != NULL) {
    jsize length = (*env)->GetArrayLength(env, name);
    if (length > 4096) {
      status = NUX_STATUS_LIMIT_EXCEEDED;
    } else {
      jbyte *bytes = (*env)->GetByteArrayElements(env, name, NULL);
      if (bytes == NULL) {
        status = NUX_STATUS_RUNTIME_ERROR;
      } else {
        struct NuxStringView view = {(const char *)bytes, (size_t)length};
        status = nux_player_semantic_node_for_text_run(
            (const struct NuxPlayer *)from_handle(player),
            (const struct NuxSemanticSnapshot *)from_handle(snapshot), view, &node_id);
        (*env)->ReleaseByteArrayElements(env, name, bytes, JNI_ABORT);
      }
    }
  }
  if (!set_status_out(env, status_out, status)) return 0;
  return (jlong)node_id;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeSemanticSnapshotFree(
    JNIEnv *env, jobject self, jlong snapshot) {
  (void)env; (void)self;
  return nux_semantic_snapshot_free((struct NuxSemanticSnapshot *)from_handle(snapshot));
}

JNIEXPORT jbyteArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerFieldStringCopy(
    JNIEnv *env, jobject self, jlong player, jlong snapshot, jlong node_id,
    jbyteArray name, jintArray status_out) {
  (void)self;
  NuxStatus status = NUX_STATUS_NULL_ARGUMENT;
  jbyteArray result = NULL;
  if (node_id < 0 || node_id > UINT32_MAX) {
    status = NUX_STATUS_INVALID_ARGUMENT;
  } else if (name != NULL) {
    jsize name_length = (*env)->GetArrayLength(env, name);
    if (name_length > 4096) {
      status = NUX_STATUS_LIMIT_EXCEEDED;
    } else {
      jbyte *name_bytes = (*env)->GetByteArrayElements(env, name, NULL);
      if (name_bytes == NULL) {
        status = NUX_STATUS_RUNTIME_ERROR;
      } else {
        struct NuxStringView key = {(const char *)name_bytes, (size_t)name_length};
        size_t length = 0;
        status = nux_player_field_string_copy(
            (const struct NuxPlayer *)from_handle(player),
            (const struct NuxSemanticSnapshot *)from_handle(snapshot),
            (uint32_t)node_id, key, NULL, 0, &length);
        if (status == NUX_STATUS_OK && length > 1048576) status = NUX_STATUS_LIMIT_EXCEEDED;
        if (status == NUX_STATUS_OK) {
          result = (*env)->NewByteArray(env, (jsize)length);
          if (result == NULL) {
            status = NUX_STATUS_RUNTIME_ERROR;
          } else if (length > 0) {
            jbyte *value = (*env)->GetByteArrayElements(env, result, NULL);
            if (value == NULL) {
              status = NUX_STATUS_RUNTIME_ERROR;
            } else {
              status = nux_player_field_string_copy(
                  (const struct NuxPlayer *)from_handle(player),
                  (const struct NuxSemanticSnapshot *)from_handle(snapshot),
                  (uint32_t)node_id, key, (uint8_t *)value, length, &length);
              (*env)->ReleaseByteArrayElements(env, result, value, status == NUX_STATUS_OK ? 0 : JNI_ABORT);
            }
          }
        }
        (*env)->ReleaseByteArrayElements(env, name, name_bytes, JNI_ABORT);
      }
    }
  }
  if (!set_status_out(env, status_out, status) || status != NUX_STATUS_OK) return NULL;
  return result;
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerFieldViewModel(
    JNIEnv *env, jobject self, jlong player, jlong snapshot, jlong node_id,
    jbyteArray name, jintArray status_out) {
  (void)self;
  struct NuxViewModelInstance *owner = NULL;
  NuxStatus status = NUX_STATUS_INVALID_ARGUMENT;
  if (node_id < 0 || (uint64_t)node_id > UINT32_MAX || name == NULL) {
    set_status_out(env, status_out, status);
    return 0;
  }
  jsize length = (*env)->GetArrayLength(env, name);
  if (length > 4096) {
    set_status_out(env, status_out, NUX_STATUS_LIMIT_EXCEEDED);
    return 0;
  }
  jbyte *bytes = (*env)->GetByteArrayElements(env, name, NULL);
  if (bytes == NULL) {
    clear_jni_exception(env);
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return 0;
  }
  struct NuxStringView key = {(const char *)bytes, (size_t)length};
  status = nux_player_field_view_model_instance(
      (const struct NuxPlayer *)from_handle(player),
      (const struct NuxSemanticSnapshot *)from_handle(snapshot), (uint32_t)node_id, key, &owner);
  (*env)->ReleaseByteArrayElements(env, name, bytes, JNI_ABORT);
  if (!set_status_out(env, status_out, status)) {
    if (owner != NULL) nux_view_model_instance_free(owner);
    return 0;
  }
  return (jlong)(intptr_t)owner;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerValidateSemanticSnapshot(
    JNIEnv *env, jobject self, jlong player, jlong snapshot) {
  (void)env; (void)self;
  return nux_player_validate_semantic_snapshot(
      (const struct NuxPlayer *)from_handle(player),
      (const struct NuxSemanticSnapshot *)from_handle(snapshot));
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerQueueSemanticAction(
    JNIEnv *env, jobject self, jlong player, jlong snapshot, jlong node_id, jint action) {
  (void)env; (void)self;
  if (node_id < 0 || node_id > UINT32_MAX || action < 0 || action > 2)
    return NUX_STATUS_INVALID_ARGUMENT;
  return nux_player_queue_semantic_action(
      (struct NuxPlayer *)from_handle(player),
      (const struct NuxSemanticSnapshot *)from_handle(snapshot), (uint32_t)node_id, (uint32_t)action);
}

JNIEXPORT jlongArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeSemanticSnapshotInfo(
    JNIEnv *env, jobject self, jlong snapshot, jintArray status_out) {
  (void)self;
  struct NuxSemanticSnapshotInfo info = {0};
  info.struct_size = sizeof(info);
  NuxStatus status = nux_semantic_snapshot_info(
      (const struct NuxSemanticSnapshot *)from_handle(snapshot), &info);
  jlongArray result = NULL;
  if (status == NUX_STATUS_OK) {
    result = (*env)->NewLongArray(env, 3);
    if (result != NULL) {
      jlong values[] = {(jlong)info.render_revision, (jlong)info.tree_version, (jlong)info.node_count};
      (*env)->SetLongArrayRegion(env, result, 0, 3, values);
    } else status = NUX_STATUS_RUNTIME_ERROR;
  }
  if (!set_status_out(env, status_out, status)) {
    if (result != NULL) (*env)->DeleteLocalRef(env, result);
    return NULL;
  }
  return result;
}

JNIEXPORT jobject JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeSemanticSnapshotNode(
    JNIEnv *env, jobject self, jlong snapshot, jint index, jintArray status_out) {
  (void)self;
  struct NuxSemanticNodeView node = {0};
  node.struct_size = sizeof(node);
  NuxStatus status = index < 0 ? NUX_STATUS_INVALID_ARGUMENT : nux_semantic_snapshot_node(
      (const struct NuxSemanticSnapshot *)from_handle(snapshot), (size_t)index, &node);
  jobject result = NULL;
  if (status == NUX_STATUS_OK && (*env)->PushLocalFrame(env, 5) == 0) {
    jclass cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeSemanticNode");
    jmethodID ctor = cls == NULL ? NULL : (*env)->GetMethodID(env, cls, "<init>",
        "(JIIIIIIIFFFFLjava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
    if (ctor != NULL) {
      jstring label = new_string_view(env, node.label);
      jstring value = label == NULL ? NULL : new_string_view(env, node.value);
      jstring hint = value == NULL ? NULL : new_string_view(env, node.hint);
      if (hint != NULL) result = (*env)->NewObject(env, cls, ctor,
          (jlong)node.id, (jint)node.parent_id, (jint)node.sibling_index, (jint)node.role,
          (jint)node.state_flags, (jint)node.trait_flags, (jint)node.heading_level, (jint)node.actions,
          (jfloat)node.min_x, (jfloat)node.min_y, (jfloat)node.max_x, (jfloat)node.max_y,
          label, value, hint);
    }
    result = (*env)->PopLocalFrame(env, result);
  }
  if (status == NUX_STATUS_OK && result == NULL) status = NUX_STATUS_RUNTIME_ERROR;
  if (!set_status_out(env, status_out, status)) {
    if (result != NULL) (*env)->DeleteLocalRef(env, result);
    return NULL;
  }
  return result;
}

typedef struct PlayerStepEntry {
  const struct NuxPlayer *player;
  struct NuxPlayerStepResult *last_step;
} PlayerStepEntry;

static pthread_mutex_t g_player_steps_mutex = PTHREAD_MUTEX_INITIALIZER;
static PlayerStepEntry *g_player_steps = NULL;
static size_t g_player_steps_count = 0;
static size_t g_player_steps_capacity = 0;

static void player_last_step_set(const struct NuxPlayer *player,
                                 struct NuxPlayerStepResult *next_step) {
  if (player == NULL) {
    if (next_step != NULL) {
      NuxStatus free_status = nux_player_step_result_free(next_step);
      log_cleanup_failure("player_step_result_free", free_status);
    }
    return;
  }
  struct NuxPlayerStepResult *previous = NULL;
  pthread_mutex_lock(&g_player_steps_mutex);
  size_t found = g_player_steps_count;
  for (size_t i = 0; i < g_player_steps_count; i++) {
    if (g_player_steps[i].player == player) {
      found = i;
      break;
    }
  }
  if (found < g_player_steps_count) {
    previous = g_player_steps[found].last_step;
    if (next_step != NULL) {
      g_player_steps[found].last_step = next_step;
    } else {
      g_player_steps[found] = g_player_steps[g_player_steps_count - 1];
      g_player_steps_count -= 1;
    }
  } else if (next_step != NULL) {
    if (g_player_steps_count == g_player_steps_capacity) {
      size_t new_cap = g_player_steps_capacity == 0 ? 8u : g_player_steps_capacity * 2u;
      PlayerStepEntry *grown = realloc(g_player_steps, new_cap * sizeof(*grown));
      if (grown != NULL) {
        g_player_steps = grown;
        g_player_steps_capacity = new_cap;
      } else {
        previous = next_step;
        next_step = NULL;
      }
    }
    if (next_step != NULL) {
      g_player_steps[g_player_steps_count].player = player;
      g_player_steps[g_player_steps_count].last_step = next_step;
      g_player_steps_count += 1;
    }
  }
  pthread_mutex_unlock(&g_player_steps_mutex);
  if (previous != NULL) {
    NuxStatus free_status = nux_player_step_result_free(previous);
    log_cleanup_failure("player_step_result_free", free_status);
  }
}

static const struct NuxPlayerStepResult *player_last_step_get(const struct NuxPlayer *player) {
  if (player == NULL) return NULL;
  const struct NuxPlayerStepResult *result = NULL;
  pthread_mutex_lock(&g_player_steps_mutex);
  for (size_t i = 0; i < g_player_steps_count; i++) {
    if (g_player_steps[i].player == player) {
      result = g_player_steps[i].last_step;
      break;
    }
  }
  pthread_mutex_unlock(&g_player_steps_mutex);
  return result;
}

JNIEXPORT void JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerFree(
    JNIEnv *env, jobject self, jlong player) {
  (void)env;
  (void)self;
  if (player != 0) {
    struct NuxPlayer *native_player = (struct NuxPlayer *)from_handle(player);
    player_last_step_set(native_player, NULL);
    nux_player_free(native_player);
  }
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerStep(
    JNIEnv *env, jobject self, jlong player, jdouble elapsed_seconds) {
  (void)env;
  (void)self;
  if (player == 0) return (jint)NUX_STATUS_NULL_ARGUMENT;
  struct NuxPlayer *native_player = (struct NuxPlayer *)from_handle(player);
  struct NuxPlayerStep step;
  memset(&step, 0, sizeof(step));
  step.struct_size = (uint32_t)sizeof(step);
  step.elapsed_seconds = (float)elapsed_seconds;
  struct NuxPlayerStepResult *result = NULL;
  NuxStatus status = nux_player_step(native_player, &step, &result);
  if (status == NUX_STATUS_OK && result != NULL) {
    player_last_step_set(native_player, result);
  } else if (result != NULL) {
    nux_player_step_result_free(result);
  }
  return (jint)status;
}

static jfloatArray new_float_values(JNIEnv *env, const float *values, jsize count) {
  jfloatArray result = (*env)->NewFloatArray(env, count);
  if (clear_jni_exception(env) || result == NULL) return NULL;
  (*env)->SetFloatArrayRegion(env, result, 0, count, values);
  if (clear_jni_exception(env)) {
    (*env)->DeleteLocalRef(env, result);
    return NULL;
  }
  return result;
}

/* A null Java step name is a null NuxStringView pointer, not an empty name. */
static jint player_live_step(JNIEnv *env, jlong player, jbyteArray incoming,
                             jbyteArray step, int ending) {
  if (incoming == NULL) return NUX_STATUS_NULL_ARGUMENT;
  jsize incoming_length = (*env)->GetArrayLength(env, incoming);
  jsize step_length = step == NULL ? 0 : (*env)->GetArrayLength(env, step);
  if (incoming_length > 4096 || step_length > 4096) return NUX_STATUS_LIMIT_EXCEEDED;
  jbyte *incoming_bytes = (*env)->GetByteArrayElements(env, incoming, NULL);
  if (incoming_bytes == NULL) return NUX_STATUS_RUNTIME_ERROR;
  jbyte *step_bytes = NULL;
  if (step != NULL) {
    step_bytes = (*env)->GetByteArrayElements(env, step, NULL);
    if (step_bytes == NULL) {
      (*env)->ReleaseByteArrayElements(env, incoming, incoming_bytes, JNI_ABORT);
      return NUX_STATUS_RUNTIME_ERROR;
    }
  }
  struct NuxStringView screen = {(const char *)incoming_bytes, (size_t)incoming_length};
  struct NuxStringView name = {(const char *)step_bytes, (size_t)step_length};
  const struct NuxStringView *optional_name = step == NULL ? NULL : &name;
  NuxStatus status = ending
      ? nux_player_step_end((struct NuxPlayer *)from_handle(player), screen, optional_name)
      : nux_player_step_begin((struct NuxPlayer *)from_handle(player), screen, optional_name);
  if (step_bytes != NULL) (*env)->ReleaseByteArrayElements(env, step, step_bytes, JNI_ABORT);
  (*env)->ReleaseByteArrayElements(env, incoming, incoming_bytes, JNI_ABORT);
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerStepBegin(
    JNIEnv *env, jobject self, jlong player, jbyteArray incoming, jbyteArray step) {
  (void)self;
  return player_live_step(env, player, incoming, step, 0);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerStepEnd(
    JNIEnv *env, jobject self, jlong player, jbyteArray incoming, jbyteArray step) {
  (void)self;
  return player_live_step(env, player, incoming, step, 1);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerSetRowCollapsed(
    JNIEnv *env, jobject self, jlong player, jbyteArray list, jint index, jboolean collapsed) {
  (void)self;
  if (list == NULL) return NUX_STATUS_NULL_ARGUMENT;
  if (index < 0) return NUX_STATUS_INVALID_ARGUMENT;
  jsize length = (*env)->GetArrayLength(env, list);
  if (length > 4096) return NUX_STATUS_LIMIT_EXCEEDED;
  jbyte *bytes = (*env)->GetByteArrayElements(env, list, NULL);
  if (bytes == NULL) return NUX_STATUS_RUNTIME_ERROR;
  struct NuxStringView name = {(const char *)bytes, (size_t)length};
  NuxStatus status = nux_player_set_row_collapsed((struct NuxPlayer *)from_handle(player),
      name, (uint32_t)index, collapsed ? 1 : 0);
  (*env)->ReleaseByteArrayElements(env, list, bytes, JNI_ABORT);
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerSetReduceMotion(
    JNIEnv *env, jobject self, jlong player, jboolean reduce_motion) {
  (void)env;
  (void)self;
  typedef NuxStatus (*SetReduceMotionFn)(struct NuxPlayer *, uint8_t);
  void *sym = resolve_nux_capi_ext_symbol("nux_player_set_reduce_motion");
  if (sym == NULL) return NUX_STATUS_OK;
  SetReduceMotionFn fn = NULL;
  memcpy(&fn, &sym, sizeof(sym));
  return (jint)fn((struct NuxPlayer *)from_handle(player),
                  reduce_motion == JNI_TRUE ? 1 : 0);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerSetReduceTransparency(
    JNIEnv *env, jobject self, jlong player, jboolean reduce_transparency) {
  (void)env;
  (void)self;
  typedef NuxStatus (*SetReduceTransparencyFn)(struct NuxPlayer *, uint8_t);
  void *sym = resolve_nux_capi_ext_symbol("nux_player_set_reduce_transparency");
  if (sym == NULL) return NUX_STATUS_OK;
  SetReduceTransparencyFn fn = NULL;
  memcpy(&fn, &sym, sizeof(sym));
  return (jint)fn((struct NuxPlayer *)from_handle(player),
                  reduce_transparency == JNI_TRUE ? 1 : 0);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerGlobalViewModelSet(
    JNIEnv *env, jobject self, jlong player, jbyteArray name, jlong view_model) {
  (void)self;
  if (name == NULL) return NUX_STATUS_NULL_ARGUMENT;
  jsize length = (*env)->GetArrayLength(env, name);
  if (length > 4096) return NUX_STATUS_LIMIT_EXCEEDED;
  jbyte *bytes = (*env)->GetByteArrayElements(env, name, NULL);
  if (bytes == NULL) return NUX_STATUS_RUNTIME_ERROR;
  struct NuxStringView key = {(const char *)bytes, (size_t)length};
  NuxStatus status = nux_player_set_global_view_model(
      (struct NuxPlayer *)from_handle(player), key,
      (struct NuxViewModelInstance *)from_handle(view_model));
  (*env)->ReleaseByteArrayElements(env, name, bytes, JNI_ABORT);
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerLayoutSizeSet(
    JNIEnv *env, jobject self, jlong player, jfloat width, jfloat height) {
  (void)env;
  (void)self;
  return (jint)nux_player_layout_size_set(
      (struct NuxPlayer *)from_handle(player), width, height);
}

JNIEXPORT jfloatArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerLayoutSize(
    JNIEnv *env, jobject self, jlong player, jintArray status_out) {
  (void)self;
  struct NuxPlayerLayoutSize size;
  memset(&size, 0, sizeof(size));
  size.struct_size = (uint32_t)sizeof(size);
  NuxStatus status = nux_player_layout_size(
      (const struct NuxPlayer *)from_handle(player), &size);
  jfloatArray output = NULL;
  if (status == NUX_STATUS_OK) {
    const float values[] = {size.width, size.height};
    output = new_float_values(env, values, 2);
    if (output == NULL) status = NUX_STATUS_RUNTIME_ERROR;
  }
  if (!set_status_out(env, status_out, status)) {
    if (output != NULL) (*env)->DeleteLocalRef(env, output);
    return NULL;
  }
  return output;
}

JNIEXPORT jfloat JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerContentHeight(
    JNIEnv *env, jobject self, jlong player) {
  (void)env;
  (void)self;
  if (player == 0) return NAN;
  typedef NuxStatus (*ContentHeightFn)(const struct NuxPlayer *, float *);
  ContentHeightFn fn = NULL;
  void *sym = resolve_nux_capi_ext_symbol("nux_player_content_height");
  if (sym == NULL) return NAN;
  memcpy(&fn, &sym, sizeof(sym));
  float height = 0.0f;
  NuxStatus status = fn((const struct NuxPlayer *)from_handle(player), &height);
  if (status != NUX_STATUS_OK || !isfinite(height) || height <= 0.0f) {
    return NAN;
  }
  return (jfloat)height;
}

JNIEXPORT jobject JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerTextInputGeometry(
    JNIEnv *env, jobject self, jlong player, jlong snapshot, jlong node_id,
    jbyteArray name, jintArray status_out) {
  (void)self;
  NuxStatus status = NUX_STATUS_INVALID_ARGUMENT;
  if (name == NULL || node_id < 0 || (uint64_t)node_id > UINT32_MAX) {
    set_status_out(env, status_out, status);
    return NULL;
  }
  jsize length = (*env)->GetArrayLength(env, name);
  if (length > 4096) {
    set_status_out(env, status_out, NUX_STATUS_LIMIT_EXCEEDED);
    return NULL;
  }
  jbyte *bytes = (*env)->GetByteArrayElements(env, name, NULL);
  if (bytes == NULL) {
    clear_jni_exception(env);
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return NULL;
  }
  struct NuxTextInputGeometry geometry = {0};
  geometry.struct_size = sizeof(geometry);
  struct NuxStringView view = {(const char *)bytes, (size_t)length};
  status = nux_player_text_input_geometry(
      (const struct NuxPlayer *)from_handle(player),
      (const struct NuxSemanticSnapshot *)from_handle(snapshot),
      (uint32_t)node_id, view, &geometry);
  (*env)->ReleaseByteArrayElements(env, name, bytes, JNI_ABORT);
  if (status != NUX_STATUS_OK) {
    set_status_out(env, status_out, status);
    return NULL;
  }
  if ((*env)->PushLocalFrame(env, 8) < 0) {
    clear_jni_exception(env);
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return NULL;
  }
  jobject result = NULL;
  jclass klass = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeTextInputGeometry");
  if (clear_jni_exception(env) || klass == NULL) goto input_geometry_done;
  jmethodID constructor = (*env)->GetMethodID(env, klass, "<init>", "(J[F[FZ[F[FZFZZ)V");
  if (clear_jni_exception(env) || constructor == NULL) goto input_geometry_done;
  float bounds[] = {geometry.min_x, geometry.min_y, geometry.max_x, geometry.max_y};
  float layout_bounds[] = {geometry.layout_ancestor_min_x, geometry.layout_ancestor_min_y,
      geometry.layout_ancestor_max_x, geometry.layout_ancestor_max_y};
  jfloatArray world = new_float_values(env, geometry.world_transform, 6);
  jfloatArray box = new_float_values(env, bounds, 4);
  jfloatArray layout = new_float_values(env, geometry.layout_ancestor_transform, 6);
  jfloatArray layout_box = new_float_values(env, layout_bounds, 4);
  if (world == NULL || box == NULL || layout == NULL || layout_box == NULL) goto input_geometry_done;
  result = (*env)->NewObject(env, klass, constructor,
      (jlong)geometry.render_revision, world, box,
      (jboolean)(geometry.has_layout_ancestor == 1), layout, layout_box,
      (jboolean)(geometry.has_first_baseline == 1), (jfloat)geometry.first_baseline,
      (jboolean)(geometry.obscured == 1), (jboolean)(geometry.multiline == 1));
  if (clear_jni_exception(env)) result = NULL;
input_geometry_done:
  status = result == NULL ? NUX_STATUS_RUNTIME_ERROR : NUX_STATUS_OK;
  result = (*env)->PopLocalFrame(env, result);
  if (!set_status_out(env, status_out, status)) return NULL;
  return result;
}

static jobject copy_text_geometry_field(
    JNIEnv *env, struct NuxPlayer *player, struct NuxPlayerStepResult *step,
    jbyteArray encoded_name, jclass field_class, jmethodID constructor,
    NuxStatus *status) {
  *status = NUX_STATUS_RUNTIME_ERROR;
  if ((*env)->PushLocalFrame(env, 12) < 0) {
    clear_jni_exception(env);
    return NULL;
  }
  jobject copied = NULL;
  jbyte *bytes = NULL;
  if (encoded_name == NULL) {
    *status = NUX_STATUS_NULL_ARGUMENT;
    goto geometry_field_done;
  }
  jsize length = (*env)->GetArrayLength(env, encoded_name);
  if (clear_jni_exception(env)) goto geometry_field_done;
  if (length == 0) {
    *status = NUX_STATUS_INVALID_ARGUMENT;
    goto geometry_field_done;
  }
  bytes = (*env)->GetByteArrayElements(env, encoded_name, NULL);
  if (clear_jni_exception(env) || bytes == NULL) goto geometry_field_done;
  struct NuxStringView name = {(const char *)bytes, (size_t)length};
  struct NuxTextRunGeometry raw;
  memset(&raw, 0, sizeof(raw));
  raw.struct_size = (uint32_t)sizeof(raw);
  *status = nux_player_text_run_geometry(player, step, name, &raw);
  if (*status != NUX_STATUS_OK) goto geometry_field_done;

  float bounds[] = {raw.min_x, raw.min_y, raw.max_x, raw.max_y};
  float layout_bounds[] = {raw.layout_ancestor_min_x, raw.layout_ancestor_min_y,
                          raw.layout_ancestor_max_x, raw.layout_ancestor_max_y};
  jstring copied_name = new_string_view(env, name);
  jfloatArray world = new_float_values(env, raw.world_transform, 6);
  jfloatArray content = new_float_values(env, raw.content_transform, 6);
  jfloatArray text_bounds = new_float_values(env, bounds, 4);
  jfloatArray layout = new_float_values(env, raw.layout_ancestor_transform, 6);
  jfloatArray layout_box = new_float_values(env, layout_bounds, 4);
  if (copied_name == NULL || world == NULL || content == NULL ||
      text_bounds == NULL || layout == NULL || layout_box == NULL) {
    *status = NUX_STATUS_RUNTIME_ERROR;
    goto geometry_field_done;
  }
  copied = (*env)->NewObject(
      env, field_class, constructor, copied_name, (jlong)raw.render_revision,
      world, content, text_bounds, (jboolean)(raw.has_layout_ancestor == 1),
      layout, layout_box, (jboolean)(raw.has_first_baseline == 1), raw.first_baseline);
  if (clear_jni_exception(env) || copied == NULL) {
    *status = NUX_STATUS_RUNTIME_ERROR;
    copied = NULL;
  }

geometry_field_done:
  if (bytes != NULL)
    (*env)->ReleaseByteArrayElements(env, encoded_name, bytes, JNI_ABORT);
  return (*env)->PopLocalFrame(env, copied);
}

/* Capture failures are data, not failures of the already-committed step. */
static jobject copy_text_geometry(
    JNIEnv *env, struct NuxPlayer *player, struct NuxPlayerStepResult *step,
    jobjectArray names, int *failed) {
  jsize count = (*env)->GetArrayLength(env, names);
  if (clear_jni_exception(env)) { *failed = 1; return NULL; }
  if (count == 0) return NULL;
  if ((*env)->PushLocalFrame(env, 8) < 0) {
    clear_jni_exception(env);
    *failed = 1;
    return NULL;
  }
  jobject capture = NULL;
  jclass field_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeTextRunGeometry");
  if (clear_jni_exception(env) || field_class == NULL) goto geometry_done;
  jclass capture_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeTextGeometryCapture");
  if (clear_jni_exception(env) || capture_class == NULL) goto geometry_done;
  jmethodID field_constructor = (*env)->GetMethodID(
      env, field_class, "<init>", "(Ljava/lang/String;J[F[F[FZ[F[FZF)V");
  if (clear_jni_exception(env) || field_constructor == NULL) goto geometry_done;
  jmethodID capture_constructor = (*env)->GetMethodID(
      env, capture_class, "<init>", "(I[Lai/nuxie/sdk/runtime/NativeTextRunGeometry;)V");
  if (clear_jni_exception(env) || capture_constructor == NULL) goto geometry_done;
  jobjectArray fields = (*env)->NewObjectArray(env, count, field_class, NULL);
  if (clear_jni_exception(env) || fields == NULL) goto geometry_done;
  NuxStatus status = NUX_STATUS_OK;
  for (jsize index = 0; index < count; index++) {
    jbyteArray name = (jbyteArray)(*env)->GetObjectArrayElement(env, names, index);
    if (clear_jni_exception(env)) goto geometry_done;
    jobject field = copy_text_geometry_field(
        env, player, step, name, field_class, field_constructor, &status);
    if (name != NULL) (*env)->DeleteLocalRef(env, name);
    if (status != NUX_STATUS_OK) {
      (*env)->DeleteLocalRef(env, fields);
      fields = (*env)->NewObjectArray(env, 0, field_class, NULL);
      if (clear_jni_exception(env) || fields == NULL) goto geometry_done;
      break;
    }
    if (field == NULL) goto geometry_done;
    (*env)->SetObjectArrayElement(env, fields, index, field);
    (*env)->DeleteLocalRef(env, field);
    if (clear_jni_exception(env)) goto geometry_done;
  }
  capture = (*env)->NewObject(env, capture_class, capture_constructor, (jint)status, fields);
  if (clear_jni_exception(env)) capture = NULL;

geometry_done:
  if (capture == NULL) *failed = 1;
  return (*env)->PopLocalFrame(env, capture);
}

struct owned_focus_inputs {
  struct NuxPlayerFocusInput *values;
  size_t count;
};

static void free_focus_inputs(struct owned_focus_inputs *inputs) {
  if (inputs->values != NULL) {
    for (size_t index = 0; index < inputs->count; index++) {
      free((void *)inputs->values[index].text.data);
    }
  }
  free(inputs->values);
  inputs->values = NULL;
  inputs->count = 0;
}

static NuxStatus copy_focus_inputs(JNIEnv *env, jobjectArray source,
                                   struct owned_focus_inputs *out) {
  if (source == NULL) return NUX_STATUS_NULL_ARGUMENT;
  jsize count = (*env)->GetArrayLength(env, source);
  if (clear_jni_exception(env)) return NUX_STATUS_RUNTIME_ERROR;
  if (count > NUX_PLAYER_STEP_MAX_FOCUS_INPUTS) return NUX_STATUS_INVALID_ARGUMENT;
  if (count == 0) return NUX_STATUS_OK;
  if ((*env)->PushLocalFrame(env, 4) < 0) {
    clear_jni_exception(env);
    return NUX_STATUS_RUNTIME_ERROR;
  }
  NuxStatus status = NUX_STATUS_RUNTIME_ERROR;
  jclass cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeFocusInput");
  if (clear_jni_exception(env) || cls == NULL) goto focus_done;
  jfieldID kind_field = (*env)->GetFieldID(env, cls, "kind", "I");
  if (clear_jni_exception(env) || kind_field == NULL) goto focus_done;
  jfieldID code_field = (*env)->GetFieldID(env, cls, "code", "I");
  if (clear_jni_exception(env) || code_field == NULL) goto focus_done;
  jfieldID modifiers_field = (*env)->GetFieldID(env, cls, "modifiers", "I");
  if (clear_jni_exception(env) || modifiers_field == NULL) goto focus_done;
  jfieldID pressed_field = (*env)->GetFieldID(env, cls, "pressed", "Z");
  if (clear_jni_exception(env) || pressed_field == NULL) goto focus_done;
  jfieldID repeated_field = (*env)->GetFieldID(env, cls, "repeated", "Z");
  if (clear_jni_exception(env) || repeated_field == NULL) goto focus_done;
  jfieldID text_field = (*env)->GetFieldID(env, cls, "text", "[B");
  if (clear_jni_exception(env) || text_field == NULL) goto focus_done;
  out->values = calloc((size_t)count, sizeof(*out->values));
  if (out->values == NULL) goto focus_done;
  out->count = (size_t)count;
  size_t total_bytes = 0;
  for (jsize index = 0; index < count; index++) {
    jobject item = (*env)->GetObjectArrayElement(env, source, index);
    if (clear_jni_exception(env) || item == NULL) goto focus_done;
    struct NuxPlayerFocusInput *value = &out->values[index];
    jint kind = (*env)->GetIntField(env, item, kind_field);
    if (clear_jni_exception(env)) goto focus_done;
    if (kind < NUX_PLAYER_FOCUS_KIND_NEXT || kind > NUX_PLAYER_FOCUS_KIND_TEXT) {
      status = NUX_STATUS_INVALID_ARGUMENT;
      goto focus_done;
    }
    value->kind = (uint32_t)kind;
    if (kind == NUX_PLAYER_FOCUS_KIND_KEY) {
      jint code = (*env)->GetIntField(env, item, code_field);
      jint modifiers = (*env)->GetIntField(env, item, modifiers_field);
      jboolean pressed = (*env)->GetBooleanField(env, item, pressed_field);
      jboolean repeated = (*env)->GetBooleanField(env, item, repeated_field);
      if (clear_jni_exception(env)) goto focus_done;
      if (code < 0 || code > UINT16_MAX || modifiers < 0 || modifiers > 15) {
        status = NUX_STATUS_INVALID_ARGUMENT;
        goto focus_done;
      }
      value->key_code = (uint32_t)code;
      value->modifiers = (uint32_t)modifiers;
      value->pressed = pressed == JNI_TRUE ? 1u : 0u;
      value->repeat = repeated == JNI_TRUE ? 1u : 0u;
    } else if (kind == NUX_PLAYER_FOCUS_KIND_TEXT) {
      jbyteArray text = (jbyteArray)(*env)->GetObjectField(env, item, text_field);
      if (clear_jni_exception(env) || text == NULL) goto focus_done;
      jsize length = (*env)->GetArrayLength(env, text);
      if (clear_jni_exception(env)) goto focus_done;
      if (length > NUX_PLAYER_STEP_MAX_TEXT_BYTES ||
          total_bytes > NUX_PLAYER_STEP_MAX_TEXT_BYTES_TOTAL - (size_t)length) {
        status = NUX_STATUS_INVALID_ARGUMENT;
        goto focus_done;
      }
      total_bytes += (size_t)length;
      char *bytes = malloc(length == 0 ? 1u : (size_t)length);
      if (bytes == NULL) goto focus_done;
      value->text.data = bytes;
      value->text.len = (size_t)length;
      if (length != 0) (*env)->GetByteArrayRegion(env, text, 0, length, (jbyte *)bytes);
      if (clear_jni_exception(env)) goto focus_done;
      (*env)->DeleteLocalRef(env, text);
    }
    (*env)->DeleteLocalRef(env, item);
  }
  status = NUX_STATUS_OK;
focus_done:
  (*env)->PopLocalFrame(env, NULL);
  if (status != NUX_STATUS_OK) free_focus_inputs(out);
  return status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerKind(
    JNIEnv *env, jobject self, jlong player, jintArray status_out) {
  (void)self;
  struct NuxPlayerInfo info = {0};
  info.struct_size = sizeof(info);
  NuxStatus status = nux_player_info((const struct NuxPlayer *)from_handle(player), &info);
  if (!set_status_out(env, status_out, status)) return -1;
  return status == NUX_STATUS_OK ? (jint)info.kind : -1;
}

JNIEXPORT jbooleanArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerFocusState(
    JNIEnv *env, jobject self, jlong player, jintArray status_out) {
  (void)self;
  struct NuxPlayerFocusState state = {0};
  state.struct_size = sizeof(state);
  NuxStatus status = nux_player_focus_state((const struct NuxPlayer *)from_handle(player), &state);
  jbooleanArray result = NULL;
  if (status == NUX_STATUS_OK) {
    result = (*env)->NewBooleanArray(env, 2);
    if (clear_jni_exception(env) || result == NULL) status = NUX_STATUS_RUNTIME_ERROR;
    if (status == NUX_STATUS_OK) {
      jboolean values[2] = {state.has_focus == 1u ? JNI_TRUE : JNI_FALSE,
                            state.expects_keyboard_input == 1u ? JNI_TRUE : JNI_FALSE};
      (*env)->SetBooleanArrayRegion(env, result, 0, 2, values);
      if (clear_jni_exception(env)) status = NUX_STATUS_RUNTIME_ERROR;
    }
  }
  if (!set_status_out(env, status_out, status) || status != NUX_STATUS_OK) {
    if (result != NULL) (*env)->DeleteLocalRef(env, result);
    return NULL;
  }
  return result;
}

typedef struct OwnedSceneObject {
  NuxMachineSceneObject scene;
  NuxMachineScenePathSegment *path;
  NuxMachineSceneRowKey *row_keys;
  uint8_t **row_key_buffers;
  size_t row_key_count;
} OwnedSceneObject;

typedef struct SceneObjectFields {
  jfieldID object_kind;
  jfieldID local_id;
  jfieldID created_id;
  jfieldID path_artboards;
  jfieldID path_locals;
  jfieldID row_key_artboards;
  jfieldID row_key_hosts;
  jfieldID row_key_bytes;
} SceneObjectFields;

static void free_owned_scene_object(OwnedSceneObject *obj);
static int resolve_scene_object_fields(JNIEnv *env, jclass cls, SceneObjectFields *out);
static NuxStatus unmarshal_java_scene_object(JNIEnv *env, jobject jobj,
                                             const SceneObjectFields *fields,
                                             OwnedSceneObject *out);

struct owned_text_edits {
  NuxExtPlayerTextEdit *values;
  OwnedSceneObject *targets;
  uint8_t **text_buffers;
  size_t *text_lengths;
  size_t count;
};

static void wipe_and_free_bytes(uint8_t *buf, size_t len) {
  if (buf == NULL) return;
  volatile uint8_t *wipe = (volatile uint8_t *)buf;
  for (size_t i = 0; i < len; ++i) {
    wipe[i] = 0;
  }
  free(buf);
}

static void free_text_edits(struct owned_text_edits *edits) {
  if (edits == NULL) return;
  if (edits->targets != NULL) {
    for (size_t i = 0; i < edits->count; i++) {
      free_owned_scene_object(&edits->targets[i]);
    }
    free(edits->targets);
  }
  if (edits->text_buffers != NULL) {
    for (size_t i = 0; i < edits->count; i++) {
      wipe_and_free_bytes(edits->text_buffers[i],
                          edits->text_lengths != NULL ? edits->text_lengths[i] : 0u);
    }
    free(edits->text_buffers);
  }
  free(edits->text_lengths);
  free(edits->values);
  memset(edits, 0, sizeof(*edits));
}

static NuxStatus copy_text_edits(JNIEnv *env, jobjectArray source,
                                 struct owned_text_edits *out) {
  memset(out, 0, sizeof(*out));
  if (source == NULL) return NUX_STATUS_OK;
  jsize count = (*env)->GetArrayLength(env, source);
  if (clear_jni_exception(env)) return NUX_STATUS_RUNTIME_ERROR;
  if (count < 0 || count > 4096) return NUX_STATUS_INVALID_ARGUMENT;
  if (count == 0) return NUX_STATUS_OK;
  if ((*env)->PushLocalFrame(env, 16) < 0) {
    clear_jni_exception(env);
    return NUX_STATUS_RUNTIME_ERROR;
  }
  NuxStatus status = NUX_STATUS_RUNTIME_ERROR;
  jclass cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativePlayerTextEdit");
  jclass obj_cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineSceneObject");
  if (clear_jni_exception(env) || cls == NULL || obj_cls == NULL) goto text_edits_done;

  SceneObjectFields obj_fields;
  if (!resolve_scene_object_fields(env, obj_cls, &obj_fields)) goto text_edits_done;

  jfieldID target_field = (*env)->GetFieldID(env, cls, "target",
                                             "Lai/nuxie/sdk/runtime/NativeMachineSceneObject;");
  jfieldID kind_field = (*env)->GetFieldID(env, cls, "kind", "I");
  jfieldID range_start_field = (*env)->GetFieldID(env, cls, "rangeStart", "I");
  jfieldID range_end_field = (*env)->GetFieldID(env, cls, "rangeEnd", "I");
  jfieldID sel_start_field = (*env)->GetFieldID(env, cls, "selStart", "I");
  jfieldID sel_end_field = (*env)->GetFieldID(env, cls, "selEnd", "I");
  jfieldID text_field = (*env)->GetFieldID(env, cls, "textUtf8", "[B");
  if (clear_jni_exception(env) || target_field == NULL || kind_field == NULL ||
      range_start_field == NULL || range_end_field == NULL || sel_start_field == NULL ||
      sel_end_field == NULL || text_field == NULL) {
    goto text_edits_done;
  }

  out->values = calloc((size_t)count, sizeof(*out->values));
  out->targets = calloc((size_t)count, sizeof(*out->targets));
  out->text_buffers = calloc((size_t)count, sizeof(*out->text_buffers));
  out->text_lengths = calloc((size_t)count, sizeof(*out->text_lengths));
  if (out->values == NULL || out->targets == NULL || out->text_buffers == NULL ||
      out->text_lengths == NULL) {
    goto text_edits_done;
  }
  out->count = (size_t)count;

  size_t total_bytes = 0;
  for (jsize index = 0; index < count; index++) {
    jobject item = (*env)->GetObjectArrayElement(env, source, index);
    if (clear_jni_exception(env) || item == NULL) {
      status = NUX_STATUS_NULL_ARGUMENT;
      goto text_edits_done;
    }
    jobject target_obj = (*env)->GetObjectField(env, item, target_field);
    if (clear_jni_exception(env) || target_obj == NULL) {
      if (target_obj != NULL) (*env)->DeleteLocalRef(env, target_obj);
      (*env)->DeleteLocalRef(env, item);
      status = NUX_STATUS_NULL_ARGUMENT;
      goto text_edits_done;
    }
    status = unmarshal_java_scene_object(env, target_obj, &obj_fields, &out->targets[index]);
    (*env)->DeleteLocalRef(env, target_obj);
    if (status != NUX_STATUS_OK) {
      (*env)->DeleteLocalRef(env, item);
      goto text_edits_done;
    }

    jint kind = (*env)->GetIntField(env, item, kind_field);
    jint range_start = (*env)->GetIntField(env, item, range_start_field);
    jint range_end = (*env)->GetIntField(env, item, range_end_field);
    jint sel_start = (*env)->GetIntField(env, item, sel_start_field);
    jint sel_end = (*env)->GetIntField(env, item, sel_end_field);
    jbyteArray text = (jbyteArray)(*env)->GetObjectField(env, item, text_field);
    (*env)->DeleteLocalRef(env, item);
    if (clear_jni_exception(env)) {
      if (text != NULL) (*env)->DeleteLocalRef(env, text);
      status = NUX_STATUS_RUNTIME_ERROR;
      goto text_edits_done;
    }
    if (kind < NUX_EXT_PLAYER_TEXT_EDIT_FOCUS || kind > NUX_EXT_PLAYER_TEXT_EDIT_CANCEL ||
        range_start < 0 || range_end < 0 || sel_start < 0 || sel_end < 0) {
      if (text != NULL) (*env)->DeleteLocalRef(env, text);
      status = NUX_STATUS_INVALID_ARGUMENT;
      goto text_edits_done;
    }

    NuxExtPlayerTextEdit *edit = &out->values[index];
    edit->struct_size = (uint32_t)sizeof(*edit);
    edit->target = out->targets[index].scene;
    edit->kind = (uint32_t)kind;
    edit->range_start = (uint32_t)range_start;
    edit->range_end = (uint32_t)range_end;
    edit->sel_start = (uint32_t)sel_start;
    edit->sel_end = (uint32_t)sel_end;
    if (text != NULL) {
      jsize length = (*env)->GetArrayLength(env, text);
      if (clear_jni_exception(env) || length < 0) {
        (*env)->DeleteLocalRef(env, text);
        status = NUX_STATUS_INVALID_ARGUMENT;
        goto text_edits_done;
      }
      if ((size_t)length > NUX_PLAYER_STEP_MAX_TEXT_BYTES ||
          total_bytes > NUX_PLAYER_STEP_MAX_TEXT_BYTES_TOTAL - (size_t)length) {
        (*env)->DeleteLocalRef(env, text);
        status = NUX_STATUS_INVALID_ARGUMENT;
        goto text_edits_done;
      }
      total_bytes += (size_t)length;
      if (length > 0) {
        uint8_t *bytes = malloc((size_t)length);
        if (bytes == NULL) {
          (*env)->DeleteLocalRef(env, text);
          status = NUX_STATUS_RUNTIME_ERROR;
          goto text_edits_done;
        }
        (*env)->GetByteArrayRegion(env, text, 0, length, (jbyte *)bytes);
        if (clear_jni_exception(env)) {
          wipe_and_free_bytes(bytes, (size_t)length);
          (*env)->DeleteLocalRef(env, text);
          status = NUX_STATUS_RUNTIME_ERROR;
          goto text_edits_done;
        }
        out->text_buffers[index] = bytes;
        out->text_lengths[index] = (size_t)length;
        edit->text_data = (const char *)bytes;
        edit->text_len = (size_t)length;
      }
      (*env)->DeleteLocalRef(env, text);
    }
  }
  status = NUX_STATUS_OK;
text_edits_done:
  (*env)->PopLocalFrame(env, NULL);
  if (status != NUX_STATUS_OK) free_text_edits(out);
  return status;
}

JNIEXPORT jobject JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerStepTyped(
    JNIEnv *env, jobject self, jlong player, jintArray input_kind_array,
    jobjectArray input_name_array, jbooleanArray input_bool_array,
    jfloatArray input_number_array, jintArray pointer_kind_array,
    jfloatArray pointer_x_array, jfloatArray pointer_y_array,
    jintArray pointer_id_array, jfloatArray pointer_timestamp_array,
    jfloat elapsed_seconds, jlong correlation_id, jobjectArray text_run_names,
    jobjectArray focus_input_array, jobjectArray text_edit_array,
    jintArray status_out) {
  (void)self;
  NuxStatus reported_status = NUX_STATUS_RUNTIME_ERROR;
  if (status_out == NULL) return NULL;
  if (player == 0 || input_kind_array == NULL || input_name_array == NULL ||
      input_bool_array == NULL || input_number_array == NULL ||
      pointer_kind_array == NULL || pointer_x_array == NULL ||
      pointer_y_array == NULL || pointer_id_array == NULL ||
      pointer_timestamp_array == NULL || text_run_names == NULL) {
    set_status_out(env, status_out, NUX_STATUS_NULL_ARGUMENT);
    return NULL;
  }

  struct owned_focus_inputs focus_inputs = {0};
  struct owned_text_edits text_edits = {0};
  jbooleanArray focus_results = NULL;
  jint *kinds = NULL;
  jboolean *bool_values = NULL;
  jfloat *number_values = NULL;
  jint *pointer_kinds = NULL;
  jfloat *pointer_xs = NULL;
  jfloat *pointer_ys = NULL;
  jint *pointer_ids = NULL;
  jfloat *pointer_timestamps = NULL;
  char **names = NULL;
  struct NuxPlayerInputChange *inputs = NULL;
  struct NuxPlayerPointerEvent *pointers = NULL;
  struct NuxPlayerStepResult *step_result = NULL;
  jclass property_class = NULL;
  jclass event_class = NULL;
  jclass host_command_class = NULL;
  jclass host_value_class = NULL;
  jclass host_field_class = NULL;
  jclass change_class = NULL;
  jclass press_class = NULL;
  jclass swipe_class = NULL;
  jclass presentation_drag_class = NULL;
  jclass scene_obj_class = NULL;
  jclass byte_array_class = NULL;
  jclass outcome_class = NULL;
  jintArray pointer_hits = NULL;
  jobjectArray events = NULL;
  jobjectArray host_commands = NULL;
  jobject text_geometry = NULL;
  jobjectArray changes = NULL;
  jobjectArray presses = NULL;
  jobjectArray swipes = NULL;
  jobjectArray presentation_drags = NULL;
  jintArray taken_pointers = NULL;
  jobject outcome = NULL;
  int failed = 0;

  jsize count = (*env)->GetArrayLength(env, input_kind_array);
  if (clear_jni_exception(env)) {
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return NULL;
  }
  jsize name_count = (*env)->GetArrayLength(env, input_name_array);
  if (clear_jni_exception(env)) {
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return NULL;
  }
  jsize bool_count = (*env)->GetArrayLength(env, input_bool_array);
  if (clear_jni_exception(env)) {
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return NULL;
  }
  jsize number_count = (*env)->GetArrayLength(env, input_number_array);
  if (clear_jni_exception(env)) {
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return NULL;
  }
  if (name_count != count || bool_count != count || number_count != count) {
    set_status_out(env, status_out, NUX_STATUS_INVALID_ARGUMENT);
    return NULL;
  }
  jsize pointer_count = (*env)->GetArrayLength(env, pointer_kind_array);
  if (clear_jni_exception(env)) {
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return NULL;
  }
  jsize pointer_x_count = (*env)->GetArrayLength(env, pointer_x_array);
  jsize pointer_y_count = (*env)->GetArrayLength(env, pointer_y_array);
  jsize pointer_id_count = (*env)->GetArrayLength(env, pointer_id_array);
  jsize pointer_timestamp_count =
      (*env)->GetArrayLength(env, pointer_timestamp_array);
  if (clear_jni_exception(env)) {
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return NULL;
  }
  if (pointer_x_count != pointer_count || pointer_y_count != pointer_count ||
      pointer_id_count != pointer_count ||
      pointer_timestamp_count != pointer_count) {
    set_status_out(env, status_out, NUX_STATUS_INVALID_ARGUMENT);
    return NULL;
  }

  size_t allocation_count = count == 0 ? 1u : (size_t)count;
  kinds = calloc(allocation_count, sizeof(*kinds));
  bool_values = calloc(allocation_count, sizeof(*bool_values));
  number_values = calloc(allocation_count, sizeof(*number_values));
  names = calloc(allocation_count, sizeof(*names));
  inputs = calloc(allocation_count, sizeof(*inputs));
  size_t pointer_allocation_count =
      pointer_count == 0 ? 1u : (size_t)pointer_count;
  pointer_kinds = calloc(pointer_allocation_count, sizeof(*pointer_kinds));
  pointer_xs = calloc(pointer_allocation_count, sizeof(*pointer_xs));
  pointer_ys = calloc(pointer_allocation_count, sizeof(*pointer_ys));
  pointer_ids = calloc(pointer_allocation_count, sizeof(*pointer_ids));
  pointer_timestamps =
      calloc(pointer_allocation_count, sizeof(*pointer_timestamps));
  pointers = calloc(pointer_allocation_count, sizeof(*pointers));
  if (kinds == NULL || bool_values == NULL || number_values == NULL ||
      names == NULL || inputs == NULL || pointer_kinds == NULL ||
      pointer_xs == NULL || pointer_ys == NULL || pointer_ids == NULL ||
      pointer_timestamps == NULL || pointers == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }

  if (count != 0) {
    (*env)->GetIntArrayRegion(env, input_kind_array, 0, count, kinds);
    if (clear_jni_exception(env)) {
      failed = 1;
      goto typed_step_cleanup;
    }
    (*env)->GetBooleanArrayRegion(env, input_bool_array, 0, count, bool_values);
    if (clear_jni_exception(env)) {
      failed = 1;
      goto typed_step_cleanup;
    }
    (*env)->GetFloatArrayRegion(env, input_number_array, 0, count, number_values);
    if (clear_jni_exception(env)) {
      failed = 1;
      goto typed_step_cleanup;
    }
  }
  if (pointer_count != 0) {
    (*env)->GetIntArrayRegion(env, pointer_kind_array, 0, pointer_count,
                              pointer_kinds);
    (*env)->GetFloatArrayRegion(env, pointer_x_array, 0, pointer_count,
                                pointer_xs);
    (*env)->GetFloatArrayRegion(env, pointer_y_array, 0, pointer_count,
                                pointer_ys);
    (*env)->GetIntArrayRegion(env, pointer_id_array, 0, pointer_count,
                              pointer_ids);
    (*env)->GetFloatArrayRegion(env, pointer_timestamp_array, 0,
                                pointer_count, pointer_timestamps);
    if (clear_jni_exception(env)) {
      failed = 1;
      goto typed_step_cleanup;
    }
  }
  for (jsize index = 0; index < pointer_count; index++) {
    if (pointer_kinds[index] < NUX_PLAYER_POINTER_KIND_DOWN ||
        pointer_kinds[index] > NUX_PLAYER_POINTER_KIND_EXIT) {
      reported_status = NUX_STATUS_INVALID_ARGUMENT;
      failed = 1;
      goto typed_step_cleanup;
    }
    pointers[index].kind = (uint32_t)pointer_kinds[index];
    pointers[index].x = pointer_xs[index];
    pointers[index].y = pointer_ys[index];
    pointers[index].pointer_id = pointer_ids[index];
    pointers[index].timestamp_seconds = pointer_timestamps[index];
  }
  for (jsize index = 0; index < count; index++) {
    if (kinds[index] < NUX_PLAYER_INPUT_KIND_BOOL ||
        kinds[index] > NUX_PLAYER_INPUT_KIND_TRIGGER) {
      failed = 1;
      goto typed_step_cleanup;
    }
    jbyteArray name_bytes = (jbyteArray)(*env)->GetObjectArrayElement(
        env, input_name_array, index);
    if (clear_jni_exception(env) || name_bytes == NULL) {
      if (name_bytes != NULL) (*env)->DeleteLocalRef(env, name_bytes);
      failed = 1;
      goto typed_step_cleanup;
    }
    jsize name_len = (*env)->GetArrayLength(env, name_bytes);
    if (clear_jni_exception(env)) {
      (*env)->DeleteLocalRef(env, name_bytes);
      failed = 1;
      goto typed_step_cleanup;
    }
    names[index] = malloc(name_len == 0 ? 1u : (size_t)name_len);
    if (names[index] == NULL) {
      (*env)->DeleteLocalRef(env, name_bytes);
      failed = 1;
      goto typed_step_cleanup;
    }
    if (name_len != 0) {
      (*env)->GetByteArrayRegion(env, name_bytes, 0, name_len,
                                 (jbyte *)names[index]);
      if (clear_jni_exception(env)) {
        (*env)->DeleteLocalRef(env, name_bytes);
        failed = 1;
        goto typed_step_cleanup;
      }
    }
    (*env)->DeleteLocalRef(env, name_bytes);
    inputs[index].kind = (uint32_t)kinds[index];
    inputs[index].name.data = names[index];
    inputs[index].name.len = (size_t)name_len;
    inputs[index].bool_value = bool_values[index] == JNI_TRUE ? 1u : 0u;
    inputs[index].number_value = number_values[index];
  }

  reported_status = copy_focus_inputs(env, focus_input_array, &focus_inputs);
  if (reported_status != NUX_STATUS_OK) {
    failed = 1;
    goto typed_step_cleanup;
  }
  reported_status = copy_text_edits(env, text_edit_array, &text_edits);
  if (reported_status != NUX_STATUS_OK) {
    failed = 1;
    goto typed_step_cleanup;
  }

  NuxPlayerStepExt step_ext;
  memset(&step_ext, 0, sizeof(step_ext));
  struct NuxPlayerStep *step = NUX_STEP_BASE_PTR(step_ext);
  step->struct_size = (uint32_t)(text_edits.count > 0 ? sizeof(step_ext) : sizeof(struct NuxPlayerStep));
  step->inputs = count == 0 ? NULL : inputs;
  step->input_count = (size_t)count;
  step->pointers = pointer_count == 0 ? NULL : pointers;
  step->pointer_count = (size_t)pointer_count;
  step->focus_inputs = focus_inputs.values;
  step->focus_input_count = focus_inputs.count;
  step->elapsed_seconds = elapsed_seconds;
  step->correlation_id = (uint64_t)correlation_id;
  NUX_STEP_SET_TEXT_EDITS(step_ext, text_edits.values, text_edits.count);
  NuxStatus call_status = nux_player_step(
      (struct NuxPlayer *)from_handle(player), step, &step_result);
  reported_status = call_status;
  if (step_result == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  NuxStatus result_status = NUX_STATUS_RUNTIME_ERROR;
  NuxStatus accessor_status =
      nux_player_step_result_status(step_result, &result_status);
  if (accessor_status != NUX_STATUS_OK) {
    reported_status = accessor_status;
    failed = 1;
    goto typed_step_cleanup;
  }
  if (result_status != call_status) {
    reported_status = NUX_STATUS_RUNTIME_ERROR;
    failed = 1;
    goto typed_step_cleanup;
  }
  if (result_status != NUX_STATUS_OK) {
    struct NuxCapiDiagnosticView diagnostic;
    memset(&diagnostic, 0, sizeof(diagnostic));
    diagnostic.struct_size = (uint32_t)sizeof(diagnostic);
    if (nux_player_step_result_diagnostic(step_result, &diagnostic) ==
        NUX_STATUS_OK) {
      log_native_warning("player_step", (int)result_status, diagnostic.code.data, diagnostic.code.len,
                         diagnostic.message.data, diagnostic.message.len);
    }
    failed = 1;
    goto typed_step_cleanup;
  }

  NuxPlayerStepInfoExt info_ext;
  memset(&info_ext, 0, sizeof(info_ext));
  NUX_STEP_INFO_BASE_PTR(info_ext)->struct_size = (uint32_t)sizeof(info_ext);
  accessor_status = nux_player_step_result_info(step_result, NUX_STEP_INFO_BASE_PTR(info_ext));
  struct NuxPlayerStepInfo info = NUX_STEP_INFO_BASE(info_ext);
  if (accessor_status != NUX_STATUS_OK) {
    reported_status = accessor_status;
    failed = 1;
    goto typed_step_cleanup;
  }
  if (info.focus_input_result_count > INT32_MAX ||
      info.pointer_result_count > INT32_MAX ||
      info.event_count > INT32_MAX || info.host_command_count > INT32_MAX ||
      info.view_model_change_count > INT32_MAX ||
      NUX_STEP_INFO_TAKEN_POINTER_COUNT(info_ext) > INT32_MAX ||
      NUX_STEP_INFO_PRESS_COUNT(info_ext) > INT32_MAX ||
      NUX_STEP_INFO_SWIPE_COUNT(info_ext) > INT32_MAX ||
      NUX_STEP_INFO_PRESENTATION_DRAG_COUNT(info_ext) > INT32_MAX) {
    failed = 1;
    goto typed_step_cleanup;
  }

  property_class = (*env)->FindClass(
      env, "ai/nuxie/sdk/runtime/NativeRuntimeEventProperty");
  if (clear_jni_exception(env) || property_class == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  event_class = (*env)->FindClass(
      env, "ai/nuxie/sdk/runtime/NativeRuntimeEvent");
  if (clear_jni_exception(env) || event_class == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  host_command_class = (*env)->FindClass(
      env, "ai/nuxie/sdk/runtime/NativeHostCommand");
  if (clear_jni_exception(env) || host_command_class == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  host_value_class = (*env)->FindClass(
      env, "ai/nuxie/sdk/runtime/NativeHostValue");
  if (clear_jni_exception(env) || host_value_class == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  host_field_class = (*env)->FindClass(
      env, "ai/nuxie/sdk/runtime/NativeHostField");
  if (clear_jni_exception(env) || host_field_class == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  change_class = (*env)->FindClass(
      env, "ai/nuxie/sdk/runtime/NativeViewModelChange");
  if (clear_jni_exception(env) || change_class == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  press_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativePlayerPress");
  if (clear_jni_exception(env) || press_class == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  swipe_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativePlayerSwipe");
  if (clear_jni_exception(env) || swipe_class == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  presentation_drag_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativePlayerPresentationDrag");
  if (clear_jni_exception(env) || presentation_drag_class == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  scene_obj_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineSceneObject");
  if (clear_jni_exception(env) || scene_obj_class == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  byte_array_class = (*env)->FindClass(env, "[B");
  if (clear_jni_exception(env) || byte_array_class == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  outcome_class = (*env)->FindClass(
      env, "ai/nuxie/sdk/runtime/NativePlayerStepOutcome");
  if (clear_jni_exception(env) || outcome_class == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  jmethodID property_constructor = (*env)->GetMethodID(
      env, property_class, "<init>", "(Ljava/lang/String;IFZ[BIJ)V");
  if (clear_jni_exception(env) || property_constructor == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  jmethodID event_constructor = (*env)->GetMethodID(
      env, event_class, "<init>",
      "(JILjava/lang/String;Ljava/lang/String;Ljava/lang/String;F"
      "[Lai/nuxie/sdk/runtime/NativeRuntimeEventProperty;J)V");
  if (clear_jni_exception(env) || event_constructor == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  jmethodID host_value_constructor = (*env)->GetMethodID(
      env, host_value_class, "<init>",
      "(IZDLjava/lang/String;[Lai/nuxie/sdk/runtime/NativeHostValue;"
      "[Lai/nuxie/sdk/runtime/NativeHostField;)V");
  if (clear_jni_exception(env) || host_value_constructor == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  jmethodID host_field_constructor = (*env)->GetMethodID(
      env, host_field_class, "<init>",
      "(Ljava/lang/String;Lai/nuxie/sdk/runtime/NativeHostValue;)V");
  if (clear_jni_exception(env) || host_field_constructor == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  jmethodID host_command_constructor = (*env)->GetMethodID(
      env, host_command_class, "<init>",
      "(Ljava/lang/String;Lai/nuxie/sdk/runtime/NativeHostValue;)V");
  if (clear_jni_exception(env) || host_command_constructor == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  jmethodID change_constructor = (*env)->GetMethodID(
      env, change_class, "<init>", "(IJJJI[BFJZJ[J)V");
  if (clear_jni_exception(env) || change_constructor == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  jmethodID press_constructor = (*env)->GetMethodID(
      env, press_class, "<init>",
      "(ILai/nuxie/sdk/runtime/NativeMachineSceneObject;ZLjava/lang/String;F)V");
  jmethodID swipe_constructor = (*env)->GetMethodID(
      env, swipe_class, "<init>",
      "(ILai/nuxie/sdk/runtime/NativeMachineSceneObject;)V");
  jmethodID presentation_drag_constructor = (*env)->GetMethodID(
      env, presentation_drag_class, "<init>", "(IFFZ)V");
  jmethodID scene_obj_constructor = (*env)->GetMethodID(
      env, scene_obj_class, "<init>", "(IJJ[I[J[I[J[[B)V");
  if (clear_jni_exception(env) || press_constructor == NULL ||
      swipe_constructor == NULL || presentation_drag_constructor == NULL ||
      scene_obj_constructor == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  jmethodID outcome_constructor = (*env)->GetMethodID(
      env, outcome_class, "<init>",
      "(Z[I[Lai/nuxie/sdk/runtime/NativeRuntimeEvent;"
      "[Lai/nuxie/sdk/runtime/NativeHostCommand;"
      "[Lai/nuxie/sdk/runtime/NativeViewModelChange;"
      "Lai/nuxie/sdk/runtime/NativeTextGeometryCapture;[Z"
      "[Lai/nuxie/sdk/runtime/NativePlayerPress;"
      "[Lai/nuxie/sdk/runtime/NativePlayerSwipe;[I"
      "[Lai/nuxie/sdk/runtime/NativePlayerPresentationDrag;)V");
  if (clear_jni_exception(env) || outcome_constructor == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }

  focus_results = (*env)->NewBooleanArray(env, (jsize)info.focus_input_result_count);
  if (clear_jni_exception(env) || focus_results == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  for (size_t index = 0; index < info.focus_input_result_count; index++) {
    uint32_t accepted = 0;
    accessor_status = nux_player_step_result_focus_input(step_result, index, &accepted);
    if (accessor_status != NUX_STATUS_OK) {
      reported_status = accessor_status;
      failed = 1;
      goto typed_step_cleanup;
    }
    jboolean value = accepted == 1u ? JNI_TRUE : JNI_FALSE;
    (*env)->SetBooleanArrayRegion(env, focus_results, (jsize)index, 1, &value);
    if (clear_jni_exception(env)) {
      failed = 1;
      goto typed_step_cleanup;
    }
  }

  pointer_hits = (*env)->NewIntArray(env, (jsize)info.pointer_result_count);
  if (clear_jni_exception(env) || pointer_hits == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  for (size_t pointer_index = 0;
       pointer_index < info.pointer_result_count; pointer_index++) {
    uint32_t raw_hit = UINT32_MAX;
    accessor_status =
        nux_player_step_result_pointer(step_result, pointer_index, &raw_hit);
    if (accessor_status != NUX_STATUS_OK) {
      reported_status = accessor_status;
      failed = 1;
      break;
    }
    if (raw_hit > NUX_PLAYER_POINTER_HIT_HIT_OPAQUE) {
      failed = 1;
      break;
    }
    jint hit = (jint)raw_hit;
    (*env)->SetIntArrayRegion(env, pointer_hits, (jsize)pointer_index, 1,
                              &hit);
    if (clear_jni_exception(env)) {
      failed = 1;
      break;
    }
  }
  if (failed) goto typed_step_cleanup;

  events = (*env)->NewObjectArray(env, (jsize)info.event_count,
                                  event_class, NULL);
  if (clear_jni_exception(env) || events == NULL) {
    failed = 1;
    goto typed_step_cleanup;
  }
  for (size_t event_index = 0; event_index < info.event_count; event_index++) {
    struct NuxPlayerEventView view;
    memset(&view, 0, sizeof(view));
    view.struct_size = (uint32_t)sizeof(view);
    accessor_status =
        nux_player_step_result_event(step_result, event_index, &view);
    if (accessor_status != NUX_STATUS_OK) {
      reported_status = accessor_status;
      failed = 1;
      break;
    }
    if (view.event_local_index > INT64_MAX ||
        view.property_count > INT32_MAX) {
      failed = 1;
      break;
    }
    jstring name = new_string_view(env, view.name);
    jstring url = new_string_view(env, view.url);
    jstring target = new_string_view(env, view.target);
    if (name == NULL || url == NULL || target == NULL) {
      if (target != NULL) (*env)->DeleteLocalRef(env, target);
      if (url != NULL) (*env)->DeleteLocalRef(env, url);
      if (name != NULL) (*env)->DeleteLocalRef(env, name);
      failed = 1;
      break;
    }
    jobjectArray event_properties = (*env)->NewObjectArray(
        env, (jsize)view.property_count, property_class, NULL);
    if (clear_jni_exception(env) || event_properties == NULL) {
      if (event_properties != NULL) (*env)->DeleteLocalRef(env, event_properties);
      (*env)->DeleteLocalRef(env, target);
      (*env)->DeleteLocalRef(env, url);
      (*env)->DeleteLocalRef(env, name);
      failed = 1;
      break;
    }
    for (size_t property_index = 0; property_index < view.property_count;
         property_index++) {
      struct NuxPlayerEventPropertyView property;
      memset(&property, 0, sizeof(property));
      property.struct_size = (uint32_t)sizeof(property);
      accessor_status = nux_player_step_result_event_property(
          step_result, event_index, property_index, &property);
      if (accessor_status != NUX_STATUS_OK) {
        reported_status = accessor_status;
        failed = 1;
        break;
      }
      if (property.kind > NUX_PLAYER_EVENT_PROPERTY_KIND_TRIGGER) {
        failed = 1;
        break;
      }
      jstring property_name = new_string_view(env, property.name);
      struct NuxByteView string_value;
      memset(&string_value, 0, sizeof(string_value));
      jfloat number_value = 0.0f;
      jboolean bool_value = JNI_FALSE;
      jint color_value = 0;
      jlong integer_value = 0;
      switch (property.kind) {
        case NUX_PLAYER_EVENT_PROPERTY_KIND_NUMBER:
          number_value = (jfloat)property.number_value;
          break;
        case NUX_PLAYER_EVENT_PROPERTY_KIND_BOOL:
          bool_value = property.bool_value ? JNI_TRUE : JNI_FALSE;
          break;
        case NUX_PLAYER_EVENT_PROPERTY_KIND_STRING:
          string_value = property.string_value;
          break;
        case NUX_PLAYER_EVENT_PROPERTY_KIND_COLOR:
          color_value = (jint)property.color_value;
          break;
        case NUX_PLAYER_EVENT_PROPERTY_KIND_ENUM:
          integer_value = (jlong)property.integer_value;
          break;
        case NUX_PLAYER_EVENT_PROPERTY_KIND_TRIGGER:
          break;
      }
      jbyteArray bytes = new_byte_view(env, string_value);
      if (property_name == NULL || bytes == NULL) {
        if (bytes != NULL) (*env)->DeleteLocalRef(env, bytes);
        if (property_name != NULL) (*env)->DeleteLocalRef(env, property_name);
        failed = 1;
        break;
      }
      jobject property_item = (*env)->NewObject(
          env, property_class, property_constructor, property_name,
          (jint)property.kind, number_value, bool_value, bytes, color_value,
          integer_value);
      if (clear_jni_exception(env) || property_item == NULL) {
        failed = 1;
      } else {
        (*env)->SetObjectArrayElement(env, event_properties,
                                     (jsize)property_index, property_item);
        if (clear_jni_exception(env)) failed = 1;
      }
      if (property_item != NULL) (*env)->DeleteLocalRef(env, property_item);
      (*env)->DeleteLocalRef(env, bytes);
      (*env)->DeleteLocalRef(env, property_name);
      if (failed) break;
    }
    uint64_t source_instance_id = 0;
    if (!failed) {
      NuxStatus source_status = nux_player_step_result_event_view_model_instance(
          step_result, event_index, &source_instance_id);
      if (source_status != NUX_STATUS_OK && source_status != NUX_STATUS_NOT_FOUND) {
        reported_status = source_status;
        failed = 1;
      }
    }
    jobject event_item = NULL;
    if (!failed) {
      event_item = (*env)->NewObject(
          env, event_class, event_constructor, (jlong)view.event_local_index,
          (jint)view.event_core_type, name, url, target,
          (jfloat)view.seconds_delay, event_properties, (jlong)source_instance_id);
      if (clear_jni_exception(env) || event_item == NULL) {
        failed = 1;
      } else {
        (*env)->SetObjectArrayElement(env, events, (jsize)event_index,
                                     event_item);
        if (clear_jni_exception(env)) failed = 1;
      }
    }
    if (event_item != NULL) (*env)->DeleteLocalRef(env, event_item);
    (*env)->DeleteLocalRef(env, event_properties);
    (*env)->DeleteLocalRef(env, target);
    (*env)->DeleteLocalRef(env, url);
    (*env)->DeleteLocalRef(env, name);
    if (failed) break;
  }

  if (!failed) {
    host_commands = (*env)->NewObjectArray(
        env, (jsize)info.host_command_count, host_command_class, NULL);
    if (clear_jni_exception(env) || host_commands == NULL) failed = 1;
  }
  struct host_value_jni_context host_context = {
      .value_class = host_value_class,
      .field_class = host_field_class,
      .value_constructor = host_value_constructor,
      .field_constructor = host_field_constructor,
  };
  for (size_t command_index = 0;
       !failed && command_index < info.host_command_count; command_index++) {
    struct NuxHostCommandView view;
    memset(&view, 0, sizeof(view));
    view.struct_size = (uint32_t)sizeof(view);
    accessor_status = nux_player_step_result_host_command(
        step_result, command_index, &view);
    if (accessor_status != NUX_STATUS_OK) {
      reported_status = accessor_status;
      failed = 1;
      break;
    }
    jstring name = new_string_view(env, view.name);
    jobject value = copy_host_value(
        env, step_result, view.root_value_index, 0u, &host_context,
        &reported_status);
    jobject command = NULL;
    if (name == NULL || value == NULL) {
      failed = 1;
    } else {
      command = (*env)->NewObject(env, host_command_class,
                                  host_command_constructor, name, value);
      if (clear_jni_exception(env) || command == NULL) {
        failed = 1;
      } else {
        (*env)->SetObjectArrayElement(env, host_commands,
                                      (jsize)command_index, command);
        if (clear_jni_exception(env)) failed = 1;
      }
    }
    if (command != NULL) (*env)->DeleteLocalRef(env, command);
    if (value != NULL) (*env)->DeleteLocalRef(env, value);
    if (name != NULL) (*env)->DeleteLocalRef(env, name);
  }

  if (!failed) {
    changes = (*env)->NewObjectArray(env, (jsize)info.view_model_change_count,
                                     change_class, NULL);
    if (clear_jni_exception(env) || changes == NULL) failed = 1;
  }
  for (size_t change_index = 0;
       !failed && change_index < info.view_model_change_count; change_index++) {
    struct NuxViewModelChangeView view;
    memset(&view, 0, sizeof(view));
    view.struct_size = (uint32_t)sizeof(view);
    accessor_status = nux_player_step_result_view_model_change(
        step_result, change_index, &view);
    if (accessor_status != NUX_STATUS_OK) {
      reported_status = accessor_status;
      failed = 1;
      break;
    }
    if (view.origin > NUX_VIEW_MODEL_CHANGE_ORIGIN_RUNTIME ||
        view.property_index > INT64_MAX || view.list_item_count > INT32_MAX ||
        (view.kind == NUX_VIEW_MODEL_VALUE_KIND_BOOL && view.bool_value > 1u)) {
      failed = 1;
      break;
    }
    jbyteArray bytes = new_byte_view(env, view.bytes_value);
    jlongArray list_items = (*env)->NewLongArray(
        env, (jsize)view.list_item_count);
    if (clear_jni_exception(env) || bytes == NULL || list_items == NULL) {
      if (list_items != NULL) (*env)->DeleteLocalRef(env, list_items);
      if (bytes != NULL) (*env)->DeleteLocalRef(env, bytes);
      failed = 1;
      break;
    }
    jlong *list_storage = calloc(
        view.list_item_count == 0 ? 1u : view.list_item_count,
        sizeof(*list_storage));
    if (list_storage == NULL) {
      (*env)->DeleteLocalRef(env, list_items);
      (*env)->DeleteLocalRef(env, bytes);
      failed = 1;
      break;
    }
    for (size_t item_index = 0; item_index < view.list_item_count;
         item_index++) {
      uint64_t identity = 0;
      accessor_status = nux_player_step_result_view_model_change_list_item(
          step_result, change_index, item_index, &identity);
      if (accessor_status != NUX_STATUS_OK) {
        reported_status = accessor_status;
        failed = 1;
        break;
      }
      list_storage[item_index] = (jlong)identity;
    }
    if (!failed && view.list_item_count != 0) {
      (*env)->SetLongArrayRegion(env, list_items, 0,
                                 (jsize)view.list_item_count, list_storage);
      if (clear_jni_exception(env)) failed = 1;
    }
    free(list_storage);
    jobject change_item = NULL;
    if (!failed) {
      change_item = (*env)->NewObject(
          env, change_class, change_constructor, (jint)view.origin,
          (jlong)view.correlation_id, (jlong)view.owner_instance_id,
          (jlong)view.property_index, (jint)view.kind, bytes,
          (jfloat)view.number_value, (jlong)view.integer_value,
          (jboolean)(view.bool_value == 1u ? JNI_TRUE : JNI_FALSE),
          (jlong)view.referenced_instance_id, list_items);
      if (clear_jni_exception(env) || change_item == NULL) {
        failed = 1;
      } else {
        (*env)->SetObjectArrayElement(env, changes, (jsize)change_index,
                                     change_item);
        if (clear_jni_exception(env)) failed = 1;
      }
    }
    if (change_item != NULL) (*env)->DeleteLocalRef(env, change_item);
    (*env)->DeleteLocalRef(env, list_items);
    (*env)->DeleteLocalRef(env, bytes);
  }

  if (!failed) {
    text_geometry = copy_text_geometry(env, (struct NuxPlayer *)from_handle(player),
                                       step_result, text_run_names, &failed);
  }
  if (!failed) {
    typedef NuxStatus (*StepPressFn)(const struct NuxPlayerStepResult *, size_t, NuxExtPlayerPress *);
    typedef NuxStatus (*StepSwipeFn)(const struct NuxPlayerStepResult *, size_t, NuxExtPlayerSwipe *);
    typedef NuxStatus (*StepPresentationDragFn)(
        const struct NuxPlayerStepResult *, size_t, NuxExtPlayerPresentationDrag *);
    typedef NuxStatus (*StepTakenPointerFn)(const struct NuxPlayerStepResult *, size_t, int32_t *);
    StepPressFn press_fn = NULL;
    StepSwipeFn swipe_fn = NULL;
    StepPresentationDragFn presentation_drag_fn = NULL;
    StepTakenPointerFn taken_pointer_fn = NULL;
    if (NUX_STEP_INFO_PRESS_COUNT(info_ext) > 0) {
      void *sym = resolve_nux_capi_ext_symbol("nux_player_step_result_press");
      if (sym != NULL) memcpy(&press_fn, &sym, sizeof(sym));
    }
    if (NUX_STEP_INFO_SWIPE_COUNT(info_ext) > 0) {
      void *sym = resolve_nux_capi_ext_symbol("nux_player_step_result_swipe");
      if (sym != NULL) memcpy(&swipe_fn, &sym, sizeof(sym));
    }
    if (NUX_STEP_INFO_PRESENTATION_DRAG_COUNT(info_ext) > 0) {
      void *sym = resolve_nux_capi_ext_symbol("nux_player_step_result_presentation_drag");
      if (sym != NULL) memcpy(&presentation_drag_fn, &sym, sizeof(sym));
    }
    if (NUX_STEP_INFO_TAKEN_POINTER_COUNT(info_ext) > 0) {
      void *sym = resolve_nux_capi_ext_symbol("nux_player_step_result_taken_pointer");
      if (sym != NULL) memcpy(&taken_pointer_fn, &sym, sizeof(sym));
    }
    jsize press_total = (press_fn != NULL) ? (jsize)NUX_STEP_INFO_PRESS_COUNT(info_ext) : 0;
    jsize swipe_total = (swipe_fn != NULL) ? (jsize)NUX_STEP_INFO_SWIPE_COUNT(info_ext) : 0;
    jsize presentation_drag_total =
        (presentation_drag_fn != NULL)
            ? (jsize)NUX_STEP_INFO_PRESENTATION_DRAG_COUNT(info_ext)
            : 0;
    jsize taken_total =
        (taken_pointer_fn != NULL) ? (jsize)NUX_STEP_INFO_TAKEN_POINTER_COUNT(info_ext) : 0;
    presses = (*env)->NewObjectArray(env, press_total, press_class, NULL);
    swipes = (*env)->NewObjectArray(env, swipe_total, swipe_class, NULL);
    presentation_drags =
        (*env)->NewObjectArray(env, presentation_drag_total, presentation_drag_class, NULL);
    taken_pointers = (*env)->NewIntArray(env, taken_total);
    if (clear_jni_exception(env) || presses == NULL || swipes == NULL ||
        presentation_drags == NULL || taken_pointers == NULL) {
      failed = 1;
    }
    for (jsize ti = 0; !failed && ti < taken_total; ti++) {
      int32_t pointer_id = 0;
      accessor_status = taken_pointer_fn(step_result, (size_t)ti, &pointer_id);
      if (accessor_status != NUX_STATUS_OK) {
        reported_status = accessor_status;
        failed = 1;
        break;
      }
      jint value = (jint)pointer_id;
      (*env)->SetIntArrayRegion(env, taken_pointers, ti, 1, &value);
      if (clear_jni_exception(env)) {
        failed = 1;
        break;
      }
    }
    for (jsize pi = 0; !failed && pi < press_total; pi++) {
      NuxExtPlayerPress p;
      memset(&p, 0, sizeof(p));
      p.struct_size = (uint32_t)sizeof(p);
      accessor_status = press_fn(step_result, (size_t)pi, &p);
      if (accessor_status == NUX_STATUS_INVALID_STRUCT_SIZE) {
        memset(&p, 0, sizeof(p));
        p.struct_size = (uint32_t)offsetof(NuxExtPlayerPress, value);
        accessor_status = press_fn(step_result, (size_t)pi, &p);
      }
      if (accessor_status != NUX_STATUS_OK || p.path_len > INT32_MAX || p.row_key_count > INT32_MAX) {
        reported_status = accessor_status != NUX_STATUS_OK ? accessor_status : NUX_STATUS_RUNTIME_ERROR;
        failed = 1;
        break;
      }
      jintArray pa = (*env)->NewIntArray(env, (jsize)p.path_len);
      jlongArray pl = (*env)->NewLongArray(env, (jsize)p.path_len);
      jintArray ra = (*env)->NewIntArray(env, (jsize)p.row_key_count);
      jlongArray rh = (*env)->NewLongArray(env, (jsize)p.row_key_count);
      jobjectArray rb = (*env)->NewObjectArray(env, (jsize)p.row_key_count, byte_array_class, NULL);
      if (clear_jni_exception(env) || pa == NULL || pl == NULL || ra == NULL || rh == NULL || rb == NULL) {
        failed = 1;
      }
      if (!failed && p.path_len > 0) {
        jint *tmp_a = calloc(p.path_len, sizeof(jint));
        jlong *tmp_l = calloc(p.path_len, sizeof(jlong));
        if (tmp_a == NULL || tmp_l == NULL) {
          failed = 1;
        } else {
          for (size_t k = 0; k < p.path_len; k++) {
            tmp_a[k] = (jint)p.path[k].artboard_global_id;
            tmp_l[k] = (jlong)p.path[k].local_id;
          }
          (*env)->SetIntArrayRegion(env, pa, 0, (jsize)p.path_len, tmp_a);
          (*env)->SetLongArrayRegion(env, pl, 0, (jsize)p.path_len, tmp_l);
          if (clear_jni_exception(env)) failed = 1;
        }
        free(tmp_a);
        free(tmp_l);
      }
      if (!failed && p.row_key_count > 0) {
        jint *tmp_a = calloc(p.row_key_count, sizeof(jint));
        jlong *tmp_h = calloc(p.row_key_count, sizeof(jlong));
        if (tmp_a == NULL || tmp_h == NULL) {
          failed = 1;
        } else {
          for (size_t k = 0; k < p.row_key_count; k++) {
            tmp_a[k] = (jint)p.row_keys[k].artboard_global_id;
            tmp_h[k] = (jlong)p.row_keys[k].host_local_id;
            struct NuxByteView bv = {p.row_keys[k].key.data, p.row_keys[k].key.len};
            jbyteArray kb = new_byte_view(env, bv);
            if (kb == NULL) { failed = 1; break; }
            (*env)->SetObjectArrayElement(env, rb, (jsize)k, kb);
            (*env)->DeleteLocalRef(env, kb);
            if (clear_jni_exception(env)) { failed = 1; break; }
          }
          if (!failed) {
            (*env)->SetIntArrayRegion(env, ra, 0, (jsize)p.row_key_count, tmp_a);
            (*env)->SetLongArrayRegion(env, rh, 0, (jsize)p.row_key_count, tmp_h);
            if (clear_jni_exception(env)) failed = 1;
          }
        }
        free(tmp_a);
        free(tmp_h);
      }
      jlong local_id = (p.object.kind == NUX_EXT_SCENE_COMMAND_OBJECT_ID) ? 0 : (jlong)p.object.value;
      jlong created_id = (p.object.kind == NUX_EXT_SCENE_COMMAND_OBJECT_ID) ? (jlong)p.object.value : 0;
      jobject sobj = (!failed)
          ? (*env)->NewObject(env, scene_obj_class, scene_obj_constructor,
                              (jint)p.object.kind, local_id, created_id, pa, pl, ra, rh, rb)
          : NULL;
      jstring ptext = NULL;
      if (!failed && p.has_text) {
        struct NuxStringView sv = {(const char *)p.text.ptr, p.text.len};
        ptext = new_string_view(env, sv);
        if (ptext == NULL) failed = 1;
      }
      jfloat pvalue = (p.kind == NUX_EXT_PLAYER_PRESS_SLIDE) ? (jfloat)p.value : 0.0f;
      jobject pobj = (!failed && sobj != NULL)
          ? (*env)->NewObject(env, press_class, press_constructor, (jint)p.kind, sobj,
                              p.has_text ? JNI_TRUE : JNI_FALSE, ptext, pvalue)
          : NULL;
      if (!failed && pobj != NULL) {
        (*env)->SetObjectArrayElement(env, presses, pi, pobj);
        if (clear_jni_exception(env)) failed = 1;
      } else {
        failed = 1;
      }
      if (pobj != NULL) (*env)->DeleteLocalRef(env, pobj);
      if (ptext != NULL) (*env)->DeleteLocalRef(env, ptext);
      if (sobj != NULL) (*env)->DeleteLocalRef(env, sobj);
      if (rb != NULL) (*env)->DeleteLocalRef(env, rb);
      if (rh != NULL) (*env)->DeleteLocalRef(env, rh);
      if (ra != NULL) (*env)->DeleteLocalRef(env, ra);
      if (pl != NULL) (*env)->DeleteLocalRef(env, pl);
      if (pa != NULL) (*env)->DeleteLocalRef(env, pa);
    }
    for (jsize si = 0; !failed && si < swipe_total; si++) {
      NuxExtPlayerSwipe s;
      memset(&s, 0, sizeof(s));
      s.struct_size = (uint32_t)sizeof(s);
      accessor_status = swipe_fn(step_result, (size_t)si, &s);
      if (accessor_status != NUX_STATUS_OK || s.path_len > INT32_MAX || s.row_key_count > INT32_MAX) {
        reported_status = accessor_status != NUX_STATUS_OK ? accessor_status : NUX_STATUS_RUNTIME_ERROR;
        failed = 1;
        break;
      }
      jintArray pa = (*env)->NewIntArray(env, (jsize)s.path_len);
      jlongArray pl = (*env)->NewLongArray(env, (jsize)s.path_len);
      jintArray ra = (*env)->NewIntArray(env, (jsize)s.row_key_count);
      jlongArray rh = (*env)->NewLongArray(env, (jsize)s.row_key_count);
      jobjectArray rb = (*env)->NewObjectArray(env, (jsize)s.row_key_count, byte_array_class, NULL);
      if (clear_jni_exception(env) || pa == NULL || pl == NULL || ra == NULL || rh == NULL || rb == NULL) {
        failed = 1;
      }
      if (!failed && s.path_len > 0) {
        jint *tmp_a = calloc(s.path_len, sizeof(jint));
        jlong *tmp_l = calloc(s.path_len, sizeof(jlong));
        if (tmp_a == NULL || tmp_l == NULL) {
          failed = 1;
        } else {
          for (size_t k = 0; k < s.path_len; k++) {
            tmp_a[k] = (jint)s.path[k].artboard_global_id;
            tmp_l[k] = (jlong)s.path[k].local_id;
          }
          (*env)->SetIntArrayRegion(env, pa, 0, (jsize)s.path_len, tmp_a);
          (*env)->SetLongArrayRegion(env, pl, 0, (jsize)s.path_len, tmp_l);
          if (clear_jni_exception(env)) failed = 1;
        }
        free(tmp_a);
        free(tmp_l);
      }
      if (!failed && s.row_key_count > 0) {
        jint *tmp_a = calloc(s.row_key_count, sizeof(jint));
        jlong *tmp_h = calloc(s.row_key_count, sizeof(jlong));
        if (tmp_a == NULL || tmp_h == NULL) {
          failed = 1;
        } else {
          for (size_t k = 0; k < s.row_key_count; k++) {
            tmp_a[k] = (jint)s.row_keys[k].artboard_global_id;
            tmp_h[k] = (jlong)s.row_keys[k].host_local_id;
            struct NuxByteView bv = {s.row_keys[k].key.data, s.row_keys[k].key.len};
            jbyteArray kb = new_byte_view(env, bv);
            if (kb == NULL) { failed = 1; break; }
            (*env)->SetObjectArrayElement(env, rb, (jsize)k, kb);
            (*env)->DeleteLocalRef(env, kb);
            if (clear_jni_exception(env)) { failed = 1; break; }
          }
          if (!failed) {
            (*env)->SetIntArrayRegion(env, ra, 0, (jsize)s.row_key_count, tmp_a);
            (*env)->SetLongArrayRegion(env, rh, 0, (jsize)s.row_key_count, tmp_h);
            if (clear_jni_exception(env)) failed = 1;
          }
        }
        free(tmp_a);
        free(tmp_h);
      }
      jlong local_id = (s.object.kind == NUX_EXT_SCENE_COMMAND_OBJECT_ID) ? 0 : (jlong)s.object.value;
      jlong created_id = (s.object.kind == NUX_EXT_SCENE_COMMAND_OBJECT_ID) ? (jlong)s.object.value : 0;
      jobject sobj = (!failed)
          ? (*env)->NewObject(env, scene_obj_class, scene_obj_constructor,
                              (jint)s.object.kind, local_id, created_id, pa, pl, ra, rh, rb)
          : NULL;
      jobject swobj = (!failed && sobj != NULL)
          ? (*env)->NewObject(env, swipe_class, swipe_constructor, (jint)s.direction, sobj)
          : NULL;
      if (!failed && swobj != NULL) {
        (*env)->SetObjectArrayElement(env, swipes, si, swobj);
        if (clear_jni_exception(env)) failed = 1;
      } else {
        failed = 1;
      }
      if (swobj != NULL) (*env)->DeleteLocalRef(env, swobj);
      if (sobj != NULL) (*env)->DeleteLocalRef(env, sobj);
      if (rb != NULL) (*env)->DeleteLocalRef(env, rb);
      if (rh != NULL) (*env)->DeleteLocalRef(env, rh);
      if (ra != NULL) (*env)->DeleteLocalRef(env, ra);
      if (pl != NULL) (*env)->DeleteLocalRef(env, pl);
      if (pa != NULL) (*env)->DeleteLocalRef(env, pa);
    }
    for (jsize di = 0; !failed && di < presentation_drag_total; di++) {
      NuxExtPlayerPresentationDrag d;
      memset(&d, 0, sizeof(d));
      d.struct_size = (uint32_t)sizeof(d);
      accessor_status = presentation_drag_fn(step_result, (size_t)di, &d);
      if (accessor_status != NUX_STATUS_OK) {
        reported_status = accessor_status;
        failed = 1;
        break;
      }
      jobject dobj = (*env)->NewObject(
          env, presentation_drag_class, presentation_drag_constructor,
          (jint)d.phase, (jfloat)d.progress, (jfloat)d.velocity,
          d.commit ? JNI_TRUE : JNI_FALSE);
      if (!clear_jni_exception(env) && dobj != NULL) {
        (*env)->SetObjectArrayElement(env, presentation_drags, di, dobj);
        if (clear_jni_exception(env)) failed = 1;
      } else {
        failed = 1;
      }
      if (dobj != NULL) (*env)->DeleteLocalRef(env, dobj);
    }
  }
  if (!failed) {
    outcome = (*env)->NewObject(
        env, outcome_class, outcome_constructor,
        (jboolean)(info.keep_going ? JNI_TRUE : JNI_FALSE), pointer_hits,
        events, host_commands, changes, text_geometry, focus_results, presses, swipes,
        taken_pointers, presentation_drags);
    if (clear_jni_exception(env) || outcome == NULL) failed = 1;
  }
  if (!failed && step_result != NULL) {
    player_last_step_set((const struct NuxPlayer *)from_handle(player), step_result);
    step_result = NULL;
  }

typed_step_cleanup:
  free_text_edits(&text_edits);
  free_focus_inputs(&focus_inputs);
  if (presentation_drags != NULL) (*env)->DeleteLocalRef(env, presentation_drags);
  if (taken_pointers != NULL) (*env)->DeleteLocalRef(env, taken_pointers);
  if (swipes != NULL) (*env)->DeleteLocalRef(env, swipes);
  if (presses != NULL) (*env)->DeleteLocalRef(env, presses);
  if (focus_results != NULL) (*env)->DeleteLocalRef(env, focus_results);
  if (step_result != NULL) {
    NuxStatus free_status = nux_player_step_result_free(step_result);
    log_cleanup_failure("player_step_result_free", free_status);
  }
  if (text_geometry != NULL) (*env)->DeleteLocalRef(env, text_geometry);
  if (changes != NULL) (*env)->DeleteLocalRef(env, changes);
  if (host_commands != NULL) (*env)->DeleteLocalRef(env, host_commands);
  if (events != NULL) (*env)->DeleteLocalRef(env, events);
  if (pointer_hits != NULL) (*env)->DeleteLocalRef(env, pointer_hits);
  if (outcome_class != NULL) (*env)->DeleteLocalRef(env, outcome_class);
  if (byte_array_class != NULL) (*env)->DeleteLocalRef(env, byte_array_class);
  if (scene_obj_class != NULL) (*env)->DeleteLocalRef(env, scene_obj_class);
  if (presentation_drag_class != NULL) (*env)->DeleteLocalRef(env, presentation_drag_class);
  if (swipe_class != NULL) (*env)->DeleteLocalRef(env, swipe_class);
  if (press_class != NULL) (*env)->DeleteLocalRef(env, press_class);
  if (change_class != NULL) (*env)->DeleteLocalRef(env, change_class);
  if (host_field_class != NULL) (*env)->DeleteLocalRef(env, host_field_class);
  if (host_value_class != NULL) (*env)->DeleteLocalRef(env, host_value_class);
  if (host_command_class != NULL) (*env)->DeleteLocalRef(env, host_command_class);
  if (event_class != NULL) (*env)->DeleteLocalRef(env, event_class);
  if (property_class != NULL) (*env)->DeleteLocalRef(env, property_class);
  if (names != NULL) {
    for (jsize index = 0; index < count; index++) free(names[index]);
  }
  free(inputs);
  free(pointers);
  free(pointer_timestamps);
  free(pointer_ids);
  free(pointer_ys);
  free(pointer_xs);
  free(pointer_kinds);
  free(names);
  free(number_values);
  free(bool_values);
  free(kinds);
  if (failed && outcome != NULL) {
    (*env)->DeleteLocalRef(env, outcome);
    outcome = NULL;
  }
  clear_jni_exception(env);
  if (failed && reported_status == NUX_STATUS_OK) {
    reported_status = NUX_STATUS_RUNTIME_ERROR;
  }
  if (!set_status_out(env, status_out, reported_status)) {
    if (outcome != NULL) (*env)->DeleteLocalRef(env, outcome);
    return NULL;
  }
  return outcome;
}

JNIEXPORT jbyteArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeBitmapToPremultipliedRgba(
    JNIEnv *env, jobject self, jobject bitmap, jint expected_width,
    jint expected_height, jboolean is_premultiplied) {
  (void)self;
#if defined(__ANDROID__)
  if (bitmap == NULL || expected_width <= 0 || expected_height <= 0) {
    return NULL;
  }
  AndroidBitmapInfo info;
  memset(&info, 0, sizeof(info));
  if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
    return NULL;
  }
  if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
      info.width != (uint32_t)expected_width ||
      info.height != (uint32_t)expected_height) {
    return NULL;
  }
  const size_t tight_row = (size_t)info.width * 4u;
  if (info.stride < tight_row ||
      info.height > SIZE_MAX / tight_row ||
      tight_row * (size_t)info.height > (size_t)INT32_MAX) {
    return NULL;
  }
  const jsize total_bytes = (jsize)(tight_row * (size_t)info.height);
  void *locked = NULL;
  if (AndroidBitmap_lockPixels(env, bitmap, &locked) != ANDROID_BITMAP_RESULT_SUCCESS ||
      locked == NULL) {
    return NULL;
  }
  jbyteArray out = (*env)->NewByteArray(env, total_bytes);
  if (clear_jni_exception(env) || out == NULL) {
    AndroidBitmap_unlockPixels(env, bitmap);
    return NULL;
  }
  const uint8_t *src = (const uint8_t *)locked;
  if (is_premultiplied) {
    if (info.stride == tight_row) {
      (*env)->SetByteArrayRegion(env, out, 0, total_bytes, (const jbyte *)src);
    } else {
      for (uint32_t y = 0; y < info.height; y++) {
        (*env)->SetByteArrayRegion(
            env, out, (jsize)((size_t)y * tight_row), (jsize)tight_row,
            (const jbyte *)(src + (size_t)y * (size_t)info.stride));
        if ((*env)->ExceptionCheck(env)) break;
      }
    }
  } else {
    uint8_t *row_buf = (uint8_t *)malloc(tight_row);
    if (row_buf == NULL) {
      AndroidBitmap_unlockPixels(env, bitmap);
      (*env)->DeleteLocalRef(env, out);
      return NULL;
    }
    for (uint32_t y = 0; y < info.height; y++) {
      const uint8_t *src_row = src + (size_t)y * (size_t)info.stride;
      for (uint32_t x = 0; x < info.width; x++) {
        const size_t idx = (size_t)x * 4u;
        const uint32_t a = src_row[idx + 3u];
        if (a == 255u) {
          row_buf[idx] = src_row[idx];
          row_buf[idx + 1u] = src_row[idx + 1u];
          row_buf[idx + 2u] = src_row[idx + 2u];
          row_buf[idx + 3u] = 255u;
        } else if (a == 0u) {
          row_buf[idx] = 0u;
          row_buf[idx + 1u] = 0u;
          row_buf[idx + 2u] = 0u;
          row_buf[idx + 3u] = 0u;
        } else {
          row_buf[idx] = (uint8_t)(((uint32_t)src_row[idx] * a + 127u) / 255u);
          row_buf[idx + 1u] = (uint8_t)(((uint32_t)src_row[idx + 1u] * a + 127u) / 255u);
          row_buf[idx + 2u] = (uint8_t)(((uint32_t)src_row[idx + 2u] * a + 127u) / 255u);
          row_buf[idx + 3u] = (uint8_t)a;
        }
      }
      (*env)->SetByteArrayRegion(
          env, out, (jsize)((size_t)y * tight_row), (jsize)tight_row,
          (const jbyte *)row_buf);
      if ((*env)->ExceptionCheck(env)) break;
    }
    free(row_buf);
  }
  AndroidBitmap_unlockPixels(env, bitmap);
  if (clear_jni_exception(env)) {
    (*env)->DeleteLocalRef(env, out);
    return NULL;
  }
  return out;
#else
  (void)env;
  (void)bitmap;
  (void)expected_width;
  (void)expected_height;
  (void)is_premultiplied;
  return NULL;
#endif
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeRendererNewAndroidVulkan(
    JNIEnv *env, jobject self, jint pixel_width, jint pixel_height) {
  (void)env;
  (void)self;
  if (pixel_width <= 0 || pixel_height <= 0) return 0;
  struct NuxAndroidVulkanRenderer *renderer = NULL;
  struct NuxCapiResult *result = NULL;
  NuxStatus status = nux_renderer_new_android_vulkan(
      (uint32_t)pixel_width, (uint32_t)pixel_height, &renderer, &result);
  log_and_free_result("renderer_new_android_vulkan", status, result);
  return status == NUX_STATUS_OK ? as_handle(renderer) : 0;
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeRendererNewAndroidVulkanWithCache(
    JNIEnv *env, jobject self, jint pixel_width, jint pixel_height,
    jbyteArray cache_bytes) {
  (void)self;
  if (pixel_width <= 0 || pixel_height <= 0) return 0;
  typedef NuxStatus (*NewAndroidVulkanWithCacheFn)(
      uint32_t, uint32_t, const uint8_t *, size_t,
      struct NuxAndroidVulkanRenderer **, struct NuxCapiResult **);
  NewAndroidVulkanWithCacheFn fn = NULL;
  void *sym = resolve_nux_capi_ext_symbol("nux_renderer_new_android_vulkan_with_cache");
  if (sym != NULL) {
    memcpy(&fn, &sym, sizeof(sym));
  }

  struct NuxAndroidVulkanRenderer *renderer = NULL;
  struct NuxCapiResult *result = NULL;
  NuxStatus status;
  if (fn != NULL) {
    jbyte *cache_data = NULL;
    jsize cache_len = 0;
    if (cache_bytes != NULL) {
      cache_len = (*env)->GetArrayLength(env, cache_bytes);
      if (clear_jni_exception(env) || cache_len < 0) {
        cache_len = 0;
      } else if (cache_len > 0) {
        cache_data = (*env)->GetByteArrayElements(env, cache_bytes, NULL);
        if (clear_jni_exception(env) || cache_data == NULL) {
          cache_data = NULL;
          cache_len = 0;
        }
      }
    }
    status = fn(
        (uint32_t)pixel_width, (uint32_t)pixel_height,
        (const uint8_t *)cache_data, (size_t)cache_len,
        &renderer, &result);
    if (cache_data != NULL) {
      (*env)->ReleaseByteArrayElements(env, cache_bytes, cache_data, JNI_ABORT);
    }
    log_and_free_result("renderer_new_android_vulkan_with_cache", status, result);
  } else {
    status = nux_renderer_new_android_vulkan(
        (uint32_t)pixel_width, (uint32_t)pixel_height, &renderer, &result);
    log_and_free_result("renderer_new_android_vulkan", status, result);
  }
  return status == NUX_STATUS_OK ? as_handle(renderer) : 0;
}

JNIEXPORT jbyteArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeRendererCopyPipelineCache(
    JNIEnv *env, jobject self, jlong renderer, jint max_bytes) {
  (void)self;
  if (renderer == 0 || max_bytes <= 0) return NULL;
  typedef NuxStatus (*PipelineCacheCopyFn)(
      const struct NuxAndroidVulkanRenderer *, uint8_t *, size_t, size_t *,
      struct NuxCapiResult **);
  PipelineCacheCopyFn fn = NULL;
  void *sym = resolve_nux_capi_ext_symbol("nux_renderer_android_vulkan_pipeline_cache_copy");
  if (sym == NULL) return NULL;
  memcpy(&fn, &sym, sizeof(sym));

  const struct NuxAndroidVulkanRenderer *renderer_ptr =
      (const struct NuxAndroidVulkanRenderer *)from_handle(renderer);
  const size_t limit = (size_t)max_bytes;

  size_t required_len = 0;
  struct NuxCapiResult *size_result = NULL;
  NuxStatus size_status = fn(renderer_ptr, NULL, 0, &required_len, &size_result);
  log_and_free_result("renderer_android_vulkan_pipeline_cache_size", size_status, size_result);
  if (size_status != NUX_STATUS_OK || required_len == 0 ||
      required_len > limit || required_len > (size_t)INT32_MAX) {
    return NULL;
  }

  size_t capacity = required_len;
  for (int attempt = 0; attempt < 3; attempt++) {
    uint8_t *buffer = malloc(capacity);
    if (buffer == NULL) return NULL;
    size_t copied_len = 0;
    struct NuxCapiResult *copy_result = NULL;
    NuxStatus copy_status = fn(renderer_ptr, buffer, capacity, &copied_len, &copy_result);
    if (copy_status == NUX_STATUS_LIMIT_EXCEEDED) {
      free_result(copy_result);
      free(buffer);
      if (copied_len == 0 || copied_len > limit || copied_len > (size_t)INT32_MAX) {
        return NULL;
      }
      capacity = copied_len;
      continue;
    }
    log_and_free_result("renderer_android_vulkan_pipeline_cache_copy", copy_status, copy_result);
    if (copy_status != NUX_STATUS_OK || copied_len == 0 ||
        copied_len > capacity || copied_len > (size_t)INT32_MAX) {
      free(buffer);
      return NULL;
    }
    jbyteArray out = (*env)->NewByteArray(env, (jsize)copied_len);
    if (clear_jni_exception(env) || out == NULL) {
      free(buffer);
      return NULL;
    }
    (*env)->SetByteArrayRegion(env, out, 0, (jsize)copied_len, (const jbyte *)buffer);
    free(buffer);
    if (clear_jni_exception(env)) {
      (*env)->DeleteLocalRef(env, out);
      return NULL;
    }
    return out;
  }
  return NULL;
}

#if defined(__ANDROID__)
JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeWindowAcquire(
    JNIEnv *env, jobject self, jobject surface) {
  (void)self;
  if (surface == NULL) return 0;
  return as_handle(ANativeWindow_fromSurface(env, surface));
}

JNIEXPORT void JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeWindowRelease(
    JNIEnv *env, jobject self, jlong window) {
  (void)env;
  (void)self;
  if (window != 0) ANativeWindow_release((ANativeWindow *)from_handle(window));
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeRendererResize(
    JNIEnv *env, jobject self, jlong renderer, jint pixel_width,
    jint pixel_height) {
  (void)env;
  (void)self;
  if (renderer == 0) return (jint)NUX_STATUS_NULL_ARGUMENT;
  if (pixel_width <= 0 || pixel_height <= 0) {
    return (jint)NUX_STATUS_INVALID_ARGUMENT;
  }
  struct NuxCapiResult *result = NULL;
  NuxStatus status = nux_renderer_android_vulkan_resize(
      (struct NuxAndroidVulkanRenderer *)from_handle(renderer),
      (uint32_t)pixel_width, (uint32_t)pixel_height, &result);
  log_and_free_result("renderer_android_vulkan_resize", status, result);
  return (jint)status;
}

/* Distinct from -NuxStatus (-1..-11) so Kotlin can separate window-local
 * ANativeWindow blit failures from Vulkan device loss in render_player,
 * and fatal headless resize failures on copy-path attachment from window-local
 * surface attach failures. */
#define NUX_ANDROID_COPY_WINDOW_ERROR (-100)
#define NUX_ANDROID_ATTACH_RESIZE_ERROR_BASE (-200)

static jint blit_android_vulkan_frame(
    ANativeWindow *window, const struct NuxAndroidVulkanFrame *frame) {
  const uint32_t width = nux_android_vulkan_frame_width(frame);
  const uint32_t height = nux_android_vulkan_frame_height(frame);
  const uint32_t source_stride =
      nux_android_vulkan_frame_row_stride_bytes(frame);
  const size_t source_len = nux_android_vulkan_frame_len(frame);
  const uint8_t *source = nux_android_vulkan_frame_data(frame);

  if (width == 0 || height == 0 || width > INT32_MAX || height > INT32_MAX) {
    return -((jint)NUX_STATUS_INVALID_ARGUMENT);
  }
  const size_t row_bytes = (size_t)width * 4u;
  if (source == NULL || source_stride < row_bytes ||
      height > SIZE_MAX / source_stride ||
      source_len < (size_t)height * source_stride ||
      nux_android_vulkan_frame_pixel_format(frame) !=
          NUX_ANDROID_VULKAN_PIXEL_FORMAT_RGBA8_PREMULTIPLIED) {
    return -((jint)NUX_STATUS_RUNTIME_ERROR);
  }

  // Native window buffers remain the destination on capability-limited devices.
  if (ANativeWindow_setBuffersGeometry(window, (int32_t)width,
                                       (int32_t)height,
                                       WINDOW_FORMAT_RGBA_8888) != 0) {
    return (jint)NUX_ANDROID_COPY_WINDOW_ERROR;
  }

  ANativeWindow_Buffer buffer;
  if (ANativeWindow_lock(window, &buffer, NULL) != 0) {
    return (jint)NUX_ANDROID_COPY_WINDOW_ERROR;
  }

  jint outcome = 1;
  if (buffer.bits == NULL || buffer.format != WINDOW_FORMAT_RGBA_8888 ||
      buffer.width < (int32_t)width ||
      buffer.height < (int32_t)height || buffer.stride < (int32_t)width) {
    outcome = (jint)NUX_ANDROID_COPY_WINDOW_ERROR;
  } else {
    const size_t destination_stride = (size_t)buffer.stride * 4u;
    uint8_t *destination = (uint8_t *)buffer.bits;
    for (uint32_t row = 0; row < height; row++) {
      memcpy(destination + (size_t)row * destination_stride,
             source + (size_t)row * source_stride, row_bytes);
    }
  }

  if (ANativeWindow_unlockAndPost(window) != 0) {
    outcome = (jint)NUX_ANDROID_COPY_WINDOW_ERROR;
  }
  return outcome;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeRendererCopyPlayerToWindow(
    JNIEnv *env, jobject self, jlong renderer, jlong player, jlong window,
    jint clear_color, jfloat layout_scale_factor) {
  (void)env;
  (void)self;
  if (renderer == 0 || player == 0 || window == 0) {
    return -((jint)NUX_STATUS_NULL_ARGUMENT);
  }
  struct NuxAndroidVulkanFrame *frame = NULL;
  struct NuxCapiResult *result = NULL;
  NuxStatus status = nux_renderer_android_vulkan_render_player(
      (struct NuxAndroidVulkanRenderer *)from_handle(renderer),
      (struct NuxPlayer *)from_handle(player), (uint32_t)clear_color,
      NUX_ANDROID_VULKAN_RENDERER_FIT_LAYOUT, layout_scale_factor,
      &frame, &result);
  log_and_free_result("renderer_android_vulkan_render_player", status, result);
  if (status != NUX_STATUS_OK || frame == NULL) {
    if (frame != NULL) nux_android_vulkan_frame_free(frame);
    return -((jint)(status == NUX_STATUS_OK ? NUX_STATUS_RUNTIME_ERROR : status));
  }

  jint outcome = blit_android_vulkan_frame(
      (ANativeWindow *)from_handle(window), frame);
  nux_android_vulkan_frame_free(frame);
  return outcome;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeRendererAttachSurface(
    JNIEnv *env, jobject self, jlong renderer, jlong window) {
  (void)env;
  (void)self;
  if (renderer == 0 || window == 0) return (jint)NUX_STATUS_NULL_ARGUMENT;
  ANativeWindow *native_window = (ANativeWindow *)from_handle(window);
  int32_t width = ANativeWindow_getWidth(native_window);
  int32_t height = ANativeWindow_getHeight(native_window);
  if (width <= 0 || height <= 0) return (jint)NUX_STATUS_INVALID_ARGUMENT;
  struct NuxCapiResult *result = NULL;
  bool attached = false;
  // The SDK's TextureView uses Android's premultiplied surface composition;
  // it never creates a NON_PREMULTIPLIED surface.
  NuxStatus status = nux_renderer_android_vulkan_attach_surface(
      (struct NuxAndroidVulkanRenderer *)from_handle(renderer), native_window,
      (uint32_t)width, (uint32_t)height, true, &attached, &result);
  log_and_free_result("renderer_android_vulkan_attach_surface", status, result);
  if (status != NUX_STATUS_OK || attached) return (jint)status;
  // Capability refusal leaves no GPU producer attached. Prepare the same
  // headless renderer for the native window-copy compatibility path.
  result = NULL;
  status = nux_renderer_android_vulkan_resize(
      (struct NuxAndroidVulkanRenderer *)from_handle(renderer),
      (uint32_t)width, (uint32_t)height, &result);
  log_and_free_result("renderer_android_vulkan_resize", status, result);
  return status == NUX_STATUS_OK
      ? -1
      : (jint)(NUX_ANDROID_ATTACH_RESIZE_ERROR_BASE - (jint)status);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeRendererDetachSurface(
    JNIEnv *env, jobject self, jlong renderer) {
  (void)env;
  (void)self;
  if (renderer == 0) return (jint)NUX_STATUS_NULL_ARGUMENT;
  struct NuxCapiResult *result = NULL;
  NuxStatus status = nux_renderer_android_vulkan_detach_surface(
      (struct NuxAndroidVulkanRenderer *)from_handle(renderer), &result);
  log_and_free_result("renderer_android_vulkan_detach_surface", status, result);
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeRendererRenderPlayer(
    JNIEnv *env, jobject self, jlong renderer, jlong player, jlong window,
    jint clear_color, jfloat layout_scale_factor) {
  (void)env;
  (void)self;
  if (renderer == 0 || player == 0 || window == 0) {
    return -((jint)NUX_STATUS_NULL_ARGUMENT);
  }
  NuxAndroidVulkanPresentation presentation = NUX_ANDROID_VULKAN_PRESENTATION_UNAVAILABLE;
  struct NuxCapiResult *result = NULL;
  NuxStatus status = nux_renderer_android_vulkan_present_player(
      (struct NuxAndroidVulkanRenderer *)from_handle(renderer),
      (struct NuxPlayer *)from_handle(player), (uint32_t)clear_color,
      NUX_ANDROID_VULKAN_RENDERER_FIT_LAYOUT, layout_scale_factor,
      &presentation, &result);
  log_and_free_result("renderer_android_vulkan_present_player", status, result);
  return status == NUX_STATUS_OK ? (jint)presentation : -((jint)status);
}

#endif

JNIEXPORT jobject JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeRendererRenderPlayerToCpuFrame(
    JNIEnv *env, jobject self, jlong renderer, jlong player, jint clear_color,
    jfloat layout_scale_factor) {
  (void)self;
  if (renderer == 0 || player == 0) return NULL;

  struct NuxAndroidVulkanFrame *frame = NULL;
  struct NuxCapiResult *result = NULL;
  NuxStatus status = nux_renderer_android_vulkan_render_player(
      (struct NuxAndroidVulkanRenderer *)from_handle(renderer),
      (struct NuxPlayer *)from_handle(player), (uint32_t)clear_color,
      NUX_ANDROID_VULKAN_RENDERER_FIT_LAYOUT, layout_scale_factor,
      &frame, &result);
  log_and_free_result("renderer_android_vulkan_render_player", status, result);
  if (status != NUX_STATUS_OK || frame == NULL) {
    if (frame != NULL) nux_android_vulkan_frame_free(frame);
    return NULL;
  }

  jobject output = NULL;
  const uint32_t width = nux_android_vulkan_frame_width(frame);
  const uint32_t height = nux_android_vulkan_frame_height(frame);
  const uint32_t stride = nux_android_vulkan_frame_row_stride_bytes(frame);
  const size_t source_len = nux_android_vulkan_frame_len(frame);
  const uint8_t *source = nux_android_vulkan_frame_data(frame);
  const size_t tight_stride = (size_t)width * 4u;
  if (width == 0 || height == 0 || width > INT32_MAX || height > INT32_MAX ||
      height > SIZE_MAX / tight_stride ||
      tight_stride * height > INT32_MAX || source == NULL ||
      stride < tight_stride || height > SIZE_MAX / stride ||
      source_len < (size_t)height * stride ||
      nux_android_vulkan_frame_pixel_format(frame) !=
          NUX_ANDROID_VULKAN_PIXEL_FORMAT_RGBA8_PREMULTIPLIED) {
    log_native_warning("renderer_invalid_cpu_frame", NUX_STATUS_RUNTIME_ERROR, NULL, 0, NULL, 0);
    goto cpu_frame_cleanup;
  }

  const jsize byte_count = (jsize)(tight_stride * height);
  jbyteArray pixels = (*env)->NewByteArray(env, byte_count);
  if (pixels == NULL) goto cpu_frame_cleanup;
  if (stride == tight_stride) {
    (*env)->SetByteArrayRegion(env, pixels, 0, byte_count,
                               (const jbyte *)source);
  } else {
    for (uint32_t row = 0; row < height; row++) {
      (*env)->SetByteArrayRegion(
          env, pixels, (jsize)((size_t)row * tight_stride),
          (jsize)tight_stride, (const jbyte *)(source + (size_t)row * stride));
      if ((*env)->ExceptionCheck(env)) break;
    }
  }
  if ((*env)->ExceptionCheck(env)) {
    (*env)->DeleteLocalRef(env, pixels);
    goto cpu_frame_cleanup;
  }

  jclass frame_class =
      (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NuxieCpuFrame");
  if (frame_class == NULL) {
    (*env)->DeleteLocalRef(env, pixels);
    goto cpu_frame_cleanup;
  }
  jmethodID constructor =
      (*env)->GetMethodID(env, frame_class, "<init>", "(II[B)V");
  if (constructor != NULL) {
    output = (*env)->NewObject(env, frame_class, constructor, (jint)width,
                               (jint)height, pixels);
  }
  (*env)->DeleteLocalRef(env, frame_class);
  (*env)->DeleteLocalRef(env, pixels);

cpu_frame_cleanup:
  nux_android_vulkan_frame_free(frame);
  return output;
}

JNIEXPORT void JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeRendererFree(
    JNIEnv *env, jobject self, jlong renderer) {
  (void)env;
  (void)self;
  if (renderer != 0) {
    nux_renderer_android_vulkan_free(
        (struct NuxAndroidVulkanRenderer *)from_handle(renderer));
  }
}

JNIEXPORT jstring JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeRuntimeInfo(
    JNIEnv *env, jobject self) {
  (void)self;
  struct NuxRuntimeInfo info;
  memset(&info, 0, sizeof(info));
  info.struct_size = (uint32_t)sizeof(info);
  if (nux_capi_runtime_info(&info) != NUX_STATUS_OK) {
    return (*env)->NewStringUTF(env, "{}");
  }
  char buffer[512];
  size_t version_len = info.runtime_version.len < 128 ? info.runtime_version.len : 128;
  size_t revision_len = info.source_revision.len < 128 ? info.source_revision.len : 128;
  snprintf(buffer, sizeof(buffer),
           "{\"abiVersion\":%u,\"runtimeVersion\":\"%.*s\",\"sourceRevision\":\"%.*s\"}",
           (unsigned)info.abi_version, (int)version_len,
           info.runtime_version.data != NULL ? info.runtime_version.data : "",
           (int)revision_len,
           info.source_revision.data != NULL ? info.source_revision.data : "");
  return (*env)->NewStringUTF(env, buffer);
}

/* Copy callback views into JVM-owned values before returning to the runtime.
 * No callback invokes another C API operation. */
struct video_jni_collector {
  JNIEnv *env;
  jclass item_class;
  jclass list_class;
  jmethodID constructor;
  jmethodID add;
  jobject list;
  size_t count;
  int failed;
};

static int video_collector_init(struct video_jni_collector *c, JNIEnv *env,
                                const char *name, const char *signature) {
  memset(c, 0, sizeof(*c));
  c->env = env;
  c->item_class = (*env)->FindClass(env, name);
  if (clear_jni_exception(env) || c->item_class == NULL) return 0;
  c->list_class = (*env)->FindClass(env, "java/util/ArrayList");
  if (clear_jni_exception(env) || c->list_class == NULL) return 0;
  c->constructor = (*env)->GetMethodID(env, c->item_class, "<init>", signature);
  if (clear_jni_exception(env) || c->constructor == NULL) return 0;
  jmethodID init = (*env)->GetMethodID(env, c->list_class, "<init>", "()V");
  if (clear_jni_exception(env) || init == NULL) return 0;
  c->add = (*env)->GetMethodID(env, c->list_class, "add", "(Ljava/lang/Object;)Z");
  if (clear_jni_exception(env) || c->add == NULL) return 0;
  c->list = (*env)->NewObject(env, c->list_class, init);
  return !clear_jni_exception(env) && c->list != NULL;
}

static void video_collector_add(struct video_jni_collector *c, jobject item) {
  JNIEnv *env = c->env;
  if (clear_jni_exception(env) || item == NULL) { c->failed = 1; return; }
  (*env)->CallBooleanMethod(env, c->list, c->add, item);
  if (clear_jni_exception(env)) c->failed = 1;
  (*env)->DeleteLocalRef(env, item);
  c->count++;
}

static jobjectArray video_collector_finish(struct video_jni_collector *c,
                                           NuxStatus status, jintArray status_out) {
  JNIEnv *env = c->env;
  jobjectArray output = NULL;
  if (c->failed) status = NUX_STATUS_RUNTIME_ERROR;
  if (status == NUX_STATUS_OK) {
    jobjectArray seed = (*env)->NewObjectArray(env, (jsize)c->count, c->item_class, NULL);
    if (clear_jni_exception(env) || seed == NULL) status = NUX_STATUS_RUNTIME_ERROR;
    else {
      jmethodID to_array = (*env)->GetMethodID(env, c->list_class, "toArray", "([Ljava/lang/Object;)[Ljava/lang/Object;");
      if (clear_jni_exception(env) || to_array == NULL) status = NUX_STATUS_RUNTIME_ERROR;
      else {
        output = (jobjectArray)(*env)->CallObjectMethod(env, c->list, to_array, seed);
        if (clear_jni_exception(env) || output == NULL) status = NUX_STATUS_RUNTIME_ERROR;
      }
      (*env)->DeleteLocalRef(env, seed);
    }
  }
  if (!set_status_out(env, status_out, status) || status != NUX_STATUS_OK) {
    if (output != NULL) (*env)->DeleteLocalRef(env, output);
    output = NULL;
  }
  if (c->list != NULL) (*env)->DeleteLocalRef(env, c->list);
  if (c->list_class != NULL) (*env)->DeleteLocalRef(env, c->list_class);
  if (c->item_class != NULL) (*env)->DeleteLocalRef(env, c->item_class);
  return output;
}

static void video_occurrence_callback(void *context, const struct NuxVideoInfo *video) {
  struct video_jni_collector *c = context;
  if (c->failed) return;
  /* Bound temporary JVM metadata independently from hardware decoder admission. */
  if (c->count >= 65536 || video->struct_size < sizeof(struct NuxVideoInfo) ||
      video->component_id > INT64_MAX || video->source_artboard_index > INT64_MAX ||
      video->source_component_id > INT64_MAX ||
      video->readiness > INT32_MAX) { c->failed = 1; return; }
  JNIEnv *env = c->env;
  /* Kotlin retains the u32 priority bit pattern in Int and widens it unsigned
     for allocation. A signed range check here would reject valid scenes. */
  jint priority;
  memcpy(&priority, &video->priority, sizeof(priority));
  jstring source = new_string_view(env, video->source_key);
  jstring mime = source == NULL ? NULL : new_string_view(env, video->content_type);
  jstring name = mime == NULL ? NULL : new_string_view(env, video->component_name);
  if (source == NULL || mime == NULL || name == NULL) c->failed = 1;
  else video_collector_add(c, (*env)->NewObject(env, c->item_class, c->constructor,
      (jlong)video->component_id, (jlong)video->asset_id, (jlong)video->generation,
      (jint)video->state, (jboolean)(video->wants_play != 0), (jint)video->audio_policy,
      source, mime, (jboolean)(video->embedded_bytes.len != 0), name,
      priority, (jint)video->readiness,
      (jlong)video->source_artboard_index, (jlong)video->source_component_id));
  if (source != NULL) (*env)->DeleteLocalRef(env, source);
  if (mime != NULL) (*env)->DeleteLocalRef(env, mime);
  if (name != NULL) (*env)->DeleteLocalRef(env, name);
}

JNIEXPORT jobjectArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeVideoOccurrences(
    JNIEnv *env, jobject self, jlong player, jintArray status_out) {
  (void)self;
  struct video_jni_collector c;
  if (!video_collector_init(&c, env, "ai/nuxie/sdk/runtime/NuxieVideoOccurrence",
      "(JJJIZILjava/lang/String;Ljava/lang/String;ZLjava/lang/String;IIJJ)V")) {
    c.failed = 1;
    return video_collector_finish(&c, NUX_STATUS_RUNTIME_ERROR, status_out);
  }
  NuxStatus status = nux_player_visit_videos(from_handle(player), video_occurrence_callback, &c);
  return video_collector_finish(&c, status, status_out);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeVideoCommand(
    JNIEnv *env, jobject self, jlong player, jlong component, jint kind, jdouble value, jint reason) {
  (void)env; (void)self;
  if (component < 0 || kind < 0 || reason < 0) return NUX_STATUS_INVALID_ARGUMENT;
  return nux_player_video_command(from_handle(player), (size_t)component, (uint32_t)kind, value, (uint32_t)reason);
}

JNIEXPORT jintArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeVideoAllocateDecoders(
    JNIEnv *env, jobject self, jlongArray requests, jlongArray budget_values, jintArray status_out) {
  (void)self;
  if (!set_status_out(env, status_out, NUX_STATUS_INVALID_ARGUMENT)) return NULL;
  if (requests == NULL || budget_values == NULL) return NULL;
  jsize length = (*env)->GetArrayLength(env, requests);
  if ((*env)->GetArrayLength(env, budget_values) != 5 || length % 4 != 0 || length > 65536 * 4) return NULL;
  jlong limits[5];
  (*env)->GetLongArrayRegion(env, budget_values, 0, 5, limits);
  if (clear_jni_exception(env)) return NULL;
  for (int i = 0; i < 5; i++) if (limits[i] < 0 || (i < 3 && (uint64_t)limits[i] > UINT32_MAX)) return NULL;
  struct NuxVideoDecoderBudget budget = {
      .struct_size = sizeof(struct NuxVideoDecoderBudget),
      .max_players = (uint32_t)limits[0], .managed_players = (uint32_t)limits[1],
      .hardware_players = (uint32_t)limits[2], .managed_pixels_per_second = (uint64_t)limits[3],
      .software_pixels_per_second = (uint64_t)limits[4] };
  size_t count = (size_t)length / 4;
  struct NuxVideoDecoderRequest *input = count ? calloc(count, sizeof(*input)) : NULL;
  uint32_t *output = count ? calloc(count, sizeof(*output)) : NULL;
  if (count && (!input || !output)) {
    free(input); free(output); set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR); return NULL;
  }
  NuxStatus status = NUX_STATUS_OK;
  for (size_t i = 0; i < count; i++) {
    jlong row[4];
    (*env)->GetLongArrayRegion(env, requests, (jsize)(i * 4), 4, row);
    if (clear_jni_exception(env) || row[0] < 0 || row[1] < 0 || row[2] < 0 ||
        (uint64_t)row[2] > UINT32_MAX || row[3] < 0 || row[3] > 15) {
      status = NUX_STATUS_INVALID_ARGUMENT; break;
    }
    input[i] = (struct NuxVideoDecoderRequest) {
        .struct_size = sizeof(struct NuxVideoDecoderRequest), .id = (uint64_t)row[0],
        .pixels_per_second = (uint64_t)row[1], .priority = (uint32_t)row[2], .flags = (uint32_t)row[3] };
  }
  if (status == NUX_STATUS_OK) status = nux_video_allocate_decoders(input, count, &budget, output);
  jintArray result = NULL;
  if (status == NUX_STATUS_OK) {
    result = (*env)->NewIntArray(env, (jsize)count);
    if (result != NULL && count) (*env)->SetIntArrayRegion(env, result, 0, (jsize)count, (const jint *)output);
    if (clear_jni_exception(env) || result == NULL) { result = NULL; status = NUX_STATUS_RUNTIME_ERROR; }
  }
  free(input); free(output);
  set_status_out(env, status_out, status);
  return result;
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeVideoReclaimDecoder(
    JNIEnv *env, jobject self, jlong player, jlong component, jboolean blocked, jintArray status_out) {
  (void)self;
  if (!set_status_out(env, status_out, NUX_STATUS_INVALID_ARGUMENT) || component < 0) return 0;
  uint64_t generation = 0;
  NuxStatus status = nux_player_video_reclaim_decoder(from_handle(player), (size_t)component,
      blocked ? 1u : 0u, &generation);
  set_status_out(env, status_out, status);
  return (jlong)generation;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeVideoIsVisible(
    JNIEnv *env, jobject self, jlong player, jlong component,
    jfloat min_x, jfloat min_y, jfloat max_x, jfloat max_y) {
  (void)env; (void)self;
  if (component < 0) return -NUX_STATUS_INVALID_ARGUMENT;
  uint32_t visible = 0;
  NuxStatus status = nux_player_video_is_visible(from_handle(player), (size_t)component,
      min_x, min_y, max_x, max_y, &visible);
  return status == NUX_STATUS_OK ? (jint)visible : -(jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeVideoReadiness(
    JNIEnv *env, jobject self, jlong player, jlong component, jdouble elapsed, jdouble timeout, jboolean optional) {
  (void)env; (void)self;
  if (component < 0) return -NUX_STATUS_INVALID_ARGUMENT;
  uint32_t readiness = 0;
  NuxStatus status = nux_player_video_readiness(from_handle(player), (size_t)component,
      elapsed, timeout, optional ? 1 : 0, &readiness);
  return status == NUX_STATUS_OK ? (jint)readiness : -(jint)status;
}

static void video_action_callback(void *context, const struct NuxVideoAction *action) {
  struct video_jni_collector *c = context;
  if (c->failed) return;
  if (c->count >= 65536) { c->failed = 1; return; }
  video_collector_add(c, (*c->env)->NewObject(c->env, c->item_class, c->constructor,
      (jint)action->kind, (jdouble)action->value, (jlong)action->generation));
}

JNIEXPORT jobjectArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeVideoStep(
    JNIEnv *env, jobject self, jlong player, jlong component, jint observation,
    jlong generation, jdouble value, jintArray status_out) {
  (void)self;
  struct video_jni_collector c;
  if (!video_collector_init(&c, env, "ai/nuxie/sdk/runtime/NuxieVideoAction", "(IDJ)V")) {
    c.failed = 1;
    return video_collector_finish(&c, NUX_STATUS_RUNTIME_ERROR, status_out);
  }
  NuxStatus status = component < 0 || observation < 0 ? NUX_STATUS_INVALID_ARGUMENT :
      nux_player_video_step(from_handle(player), (size_t)component, (uint32_t)observation,
          (uint64_t)generation, value, video_action_callback, &c);
  return video_collector_finish(&c, status, status_out);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeVideoClock(
    JNIEnv *env, jobject self, jlong player, jlong component, jdouble monotonic_seconds,
    jlong generation, jdouble seconds, jdouble rate, jboolean playing, jboolean available) {
  (void)env; (void)self;
  if (component < 0) return NUX_STATUS_INVALID_ARGUMENT;
  struct NuxVideoClockSample clock = {
      .generation = (uint64_t)generation, .seconds = seconds, .rate = rate,
      .playing = playing ? 1u : 0u, .available = available ? 1u : 0u};
  return nux_player_video_report_clock(from_handle(player), (size_t)component, monotonic_seconds, &clock);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeVideoPresent(
    JNIEnv *env, jobject self, jlong renderer, jlong player, jlong component,
    jlong generation, jdouble seconds, jint width, jint height, jbyteArray rgba) {
  (void)self;
  if (component < 0 || width <= 0 || height <= 0 || width > 8192 || height > 8192 ||
      !isfinite(seconds) || seconds < 0 || rgba == NULL) return NUX_STATUS_INVALID_ARGUMENT;
  uint64_t pixels = (uint64_t)width * (uint64_t)height;
  if (pixels > 16777216u) return NUX_STATUS_LIMIT_EXCEEDED;
  jsize count = (*env)->GetArrayLength(env, rgba);
  if (clear_jni_exception(env)) return NUX_STATUS_RUNTIME_ERROR;
  if ((uint64_t)count != pixels * 4u) return NUX_STATUS_INVALID_ARGUMENT;
  jbyte *bytes = (*env)->GetByteArrayElements(env, rgba, NULL);
  if (clear_jni_exception(env) || bytes == NULL) {
    if (bytes != NULL) (*env)->ReleaseByteArrayElements(env, rgba, bytes, JNI_ABORT);
    return NUX_STATUS_RUNTIME_ERROR;
  }
  struct NuxVideoFrame frame;
  memset(&frame, 0, sizeof(frame));
  frame.struct_size = (uint32_t)sizeof(frame);
  frame.generation = (uint64_t)generation;
  frame.presentation_seconds = seconds;
  frame.width = (uint32_t)width;
  frame.height = (uint32_t)height;
  frame.row_bytes = (uint32_t)width * 4u;
  frame.pixels.data = (const uint8_t *)bytes;
  frame.pixels.len = (size_t)count;
  NuxStatus status = nux_player_video_present_android_vulkan(
      from_handle(renderer), from_handle(player), (size_t)component, &frame);
  (*env)->ReleaseByteArrayElements(env, rgba, bytes, JNI_ABORT);
  return status;
}

#if defined(__ANDROID__)
// AHardwareBuffer_fromHardwareBuffer is API 26 and the library's floor is 23,
// so it is looked up at run time. It does not add a reference: the buffer
// stays valid while the Java HardwareBuffer does, which covers this call.
typedef void *(*hardware_buffer_from_java_fn)(JNIEnv *, jobject);
static hardware_buffer_from_java_fn hardware_buffer_from_java(void) {
  static hardware_buffer_from_java_fn resolved;
  hardware_buffer_from_java_fn from_java = __atomic_load_n(&resolved, __ATOMIC_ACQUIRE);
  if (from_java == NULL) {
    void *library = dlopen("libandroid.so", RTLD_NOW);
    if (library == NULL) return NULL;
    from_java = (hardware_buffer_from_java_fn)dlsym(library, "AHardwareBuffer_fromHardwareBuffer");
    __atomic_store_n(&resolved, from_java, __ATOMIC_RELEASE);
  }
  return from_java;
}
#endif

// Runs on the player's lane, like every other presentation call.
JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeVideoPresentHardwareBuffer(
    JNIEnv *env, jobject self, jlong renderer, jlong player, jlong component,
    jlong generation, jdouble seconds, jobject buffer, jint crop_left, jint crop_top,
    jint crop_right, jint crop_bottom, jint rotation_degrees, jint display_width,
    jint display_height, jint color_matrix, jint color_range) {
  (void)self;
  if (component < 0 || !isfinite(seconds) || seconds < 0 || buffer == NULL || crop_left < 0 ||
      crop_top < 0 || crop_right <= crop_left || crop_bottom <= crop_top ||
      rotation_degrees < 0 || display_width < 0 || display_height < 0 || color_matrix < 0 ||
      color_range < 0)
    return NUX_STATUS_INVALID_ARGUMENT;
#if defined(__ANDROID__)
  hardware_buffer_from_java_fn from_java = hardware_buffer_from_java();
  if (from_java == NULL) return NUX_STATUS_RUNTIME_ERROR;
  void *hardware_buffer = from_java(env, buffer);
  if (clear_jni_exception(env) || hardware_buffer == NULL) return NUX_STATUS_RUNTIME_ERROR;
  struct NuxVideoHardwareBufferFrame frame;
  memset(&frame, 0, sizeof(frame));
  frame.struct_size = (uint32_t)sizeof(frame);
  frame.generation = (uint64_t)generation;
  frame.presentation_seconds = seconds;
  frame.hardware_buffer = hardware_buffer;
  frame.crop_left = (uint32_t)crop_left;
  frame.crop_top = (uint32_t)crop_top;
  frame.crop_right = (uint32_t)crop_right;
  frame.crop_bottom = (uint32_t)crop_bottom;
  frame.rotation_degrees = (uint32_t)rotation_degrees;
  frame.display_width = (uint32_t)display_width;
  frame.display_height = (uint32_t)display_height;
  frame.color_matrix = (uint32_t)color_matrix;
  frame.color_range = (uint32_t)color_range;
  return nux_player_video_present_android_hardware_buffer(
      from_handle(renderer), from_handle(player), (size_t)component, &frame);
#else
  (void)env; (void)renderer; (void)player; (void)generation;
  return NUX_STATUS_RUNTIME_ERROR;
#endif
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeVideoSetCaptions(
    JNIEnv *env, jobject self, jlong player, jlong component, jbyteArray language,
    jdoubleArray times, jintArray lengths, jbyteArray text) {
  (void)self;
  if (component < 0 || !language || !times || !lengths || !text) return NUX_STATUS_INVALID_ARGUMENT;
  jsize count = (*env)->GetArrayLength(env, lengths);
  jsize language_len = (*env)->GetArrayLength(env, language);
  jsize text_len = (*env)->GetArrayLength(env, text);
  if (clear_jni_exception(env)) return NUX_STATUS_RUNTIME_ERROR;
  if (count > 100000 || language_len > 128 || text_len > 8388608) return NUX_STATUS_LIMIT_EXCEEDED;
  if ((*env)->GetArrayLength(env, times) != count * 2) return NUX_STATUS_INVALID_ARGUMENT;
  struct NuxVideoCaptionCue *cues = calloc(count ? (size_t)count : 1, sizeof(*cues));
  double *time_values = calloc(count ? (size_t)count * 2 : 1, sizeof(double));
  jint *sizes = calloc(count ? (size_t)count : 1, sizeof(jint));
  char *content = malloc(text_len ? (size_t)text_len : 1);
  char lang[128];
  NuxStatus status = NUX_STATUS_RUNTIME_ERROR;
  if (!cues || !time_values || !sizes || !content) goto captions_cleanup;
  if (language_len) (*env)->GetByteArrayRegion(env, language, 0, language_len, (jbyte *)lang);
  if (clear_jni_exception(env)) goto captions_cleanup;
  if (text_len) (*env)->GetByteArrayRegion(env, text, 0, text_len, (jbyte *)content);
  if (clear_jni_exception(env)) goto captions_cleanup;
  if (count) (*env)->GetDoubleArrayRegion(env, times, 0, count * 2, time_values);
  if (clear_jni_exception(env)) goto captions_cleanup;
  if (count) (*env)->GetIntArrayRegion(env, lengths, 0, count, sizes);
  if (clear_jni_exception(env)) goto captions_cleanup;
  status = NUX_STATUS_INVALID_ARGUMENT;
  if (!is_valid_utf8(lang, (size_t)language_len)) goto captions_cleanup;
  size_t offset = 0;
  for (jsize i = 0; i < count; i++) {
    if (sizes[i] < 0 || sizes[i] > 1048576 || (size_t)sizes[i] > (size_t)text_len - offset ||
        !is_valid_utf8(content + offset, (size_t)sizes[i])) goto captions_cleanup;
    cues[i].start_seconds = time_values[i * 2];
    cues[i].end_seconds = time_values[i * 2 + 1];
    cues[i].text = (struct NuxStringView){content + offset, (size_t)sizes[i]};
    offset += (size_t)sizes[i];
  }
  if (offset != (size_t)text_len) goto captions_cleanup;
  status = nux_player_video_set_captions(from_handle(player), (size_t)component,
      (struct NuxStringView){lang, (size_t)language_len}, cues, (size_t)count);
captions_cleanup:
  free(content); free(sizes); free(time_values); free(cues);
  return status;
}

static void video_caption_callback(void *context, struct NuxStringView language, struct NuxStringView text) {
  struct video_jni_collector *c = context;
  if (c->failed || language.len > 128 || text.len > 8388608) { c->failed = 1; return; }
  video_collector_add(c, new_string_view(c->env, language));
  if (!c->failed) video_collector_add(c, new_string_view(c->env, text));
}

JNIEXPORT jobjectArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeVideoCaption(
    JNIEnv *env, jobject self, jlong player, jlong component, jintArray status_out) {
  (void)self;
  struct video_jni_collector c;
  if (!video_collector_init(&c, env, "java/lang/String", "()V")) {
    c.failed = 1;
    return video_collector_finish(&c, NUX_STATUS_RUNTIME_ERROR, status_out);
  }
  NuxStatus status = component < 0 ? NUX_STATUS_INVALID_ARGUMENT :
      nux_player_video_caption(from_handle(player), (size_t)component, video_caption_callback, &c);
  if (status == NUX_STATUS_OK && c.count != 2) c.failed = 1;
  return video_collector_finish(&c, status, status_out);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeFileSetValueMarkers(
    JNIEnv *env, jobject self, jlong file, jobjectArray entries) {
  (void)self;
  struct InstallStorage storage = {0};
  size_t count = 0;
  struct NuxValueMarker *values = install_ValueMarker(env, &storage, entries, &count);
  NuxStatus status = storage.failed ? NUX_STATUS_INVALID_ARGUMENT :
      nux_file_set_value_markers(from_handle(file), values, count);
  install_storage_free(&storage);
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeFileSetRuleGroups(
    JNIEnv *env, jobject self, jlong file, jobjectArray entries) {
  (void)self;
  struct InstallStorage storage = {0};
  size_t count = 0;
  struct NuxRuleGroup *values = install_RuleGroup(env, &storage, entries, &count);
  NuxStatus status = storage.failed ? NUX_STATUS_INVALID_ARGUMENT :
      nux_file_set_rule_groups(from_handle(file), values, count);
  install_storage_free(&storage);
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeFileSetValueRules(
    JNIEnv *env, jobject self, jlong file, jobjectArray entries, jobjectArray diagnostic) {
  (void)self;
  struct InstallStorage storage = {0};
  size_t count = 0;
  struct NuxValueRule *values = install_ValueRule(env, &storage, entries, &count);
  struct NuxCapiResult *result = NULL;
  NuxStatus status = storage.failed ? NUX_STATUS_INVALID_ARGUMENT :
      nux_file_set_value_rules_with_result(from_handle(file), values, count, &result);
  if (result != NULL) {
    struct NuxCapiDiagnosticView view = {0};
    view.struct_size = sizeof(view);
    NuxStatus read_status = nux_capi_result_diagnostic(result, &view);
    if (read_status == NUX_STATUS_OK) {
      jstring code = new_string_view(env, view.code);
      jstring message = code == NULL ? NULL : new_string_view(env, view.message);
      if (code != NULL && message != NULL) {
        (*env)->SetObjectArrayElement(env, diagnostic, 0, code);
        if (!(*env)->ExceptionCheck(env)) (*env)->SetObjectArrayElement(env, diagnostic, 1, message);
      } else {
        status = NUX_STATUS_RUNTIME_ERROR;
      }
      if (code != NULL) (*env)->DeleteLocalRef(env, code);
      if (message != NULL) (*env)->DeleteLocalRef(env, message);
    } else {
      status = read_status;
    }
    NuxStatus free_status = nux_capi_result_free(result);
    if (free_status != NUX_STATUS_OK) status = free_status;
  }
  install_storage_free(&storage);
  return (jint)status;
}

// ============================================================================
// Stage 8 island, text-field look, scene text, semantic object, and pointer
// timing JNI bridges (resolved dynamically via resolve_nux_capi_ext_symbol).
// ============================================================================

static void free_owned_scene_object(OwnedSceneObject *obj) {
  if (obj == NULL) return;
  if (obj->row_key_buffers != NULL) {
    for (size_t i = 0; i < obj->row_key_count; i++) {
      free(obj->row_key_buffers[i]);
    }
    free(obj->row_key_buffers);
  }
  free(obj->row_keys);
  free(obj->path);
  memset(obj, 0, sizeof(*obj));
}

static int resolve_scene_object_fields(JNIEnv *env, jclass cls, SceneObjectFields *out) {
  out->object_kind = (*env)->GetFieldID(env, cls, "objectKind", "I");
  out->local_id = (*env)->GetFieldID(env, cls, "localId", "J");
  out->created_id = (*env)->GetFieldID(env, cls, "createdId", "J");
  out->path_artboards = (*env)->GetFieldID(env, cls, "pathArtboards", "[I");
  out->path_locals = (*env)->GetFieldID(env, cls, "pathLocals", "[J");
  out->row_key_artboards = (*env)->GetFieldID(env, cls, "rowKeyArtboards", "[I");
  out->row_key_hosts = (*env)->GetFieldID(env, cls, "rowKeyHosts", "[J");
  out->row_key_bytes = (*env)->GetFieldID(env, cls, "rowKeyBytes", "[[B");
  if (clear_jni_exception(env) || out->object_kind == NULL || out->local_id == NULL ||
      out->created_id == NULL || out->path_artboards == NULL || out->path_locals == NULL ||
      out->row_key_artboards == NULL || out->row_key_hosts == NULL || out->row_key_bytes == NULL) {
    return 0;
  }
  return 1;
}

static NuxStatus unmarshal_java_scene_object(JNIEnv *env, jobject jobj,
                                             const SceneObjectFields *fields,
                                             OwnedSceneObject *out) {
  memset(out, 0, sizeof(*out));
  out->scene.struct_size = (uint32_t)sizeof(out->scene);
  if (jobj == NULL) return NUX_STATUS_NULL_ARGUMENT;

  jint object_kind = (*env)->GetIntField(env, jobj, fields->object_kind);
  jlong local_id = (*env)->GetLongField(env, jobj, fields->local_id);
  jlong created_id = (*env)->GetLongField(env, jobj, fields->created_id);
  jintArray path_artboards = (jintArray)(*env)->GetObjectField(env, jobj, fields->path_artboards);
  jlongArray path_locals = (jlongArray)(*env)->GetObjectField(env, jobj, fields->path_locals);
  jintArray row_artboards = (jintArray)(*env)->GetObjectField(env, jobj, fields->row_key_artboards);
  jlongArray row_hosts = (jlongArray)(*env)->GetObjectField(env, jobj, fields->row_key_hosts);
  jobjectArray row_bytes = (jobjectArray)(*env)->GetObjectField(env, jobj, fields->row_key_bytes);
  NuxStatus status = NUX_STATUS_OK;
  if (clear_jni_exception(env) || path_artboards == NULL || path_locals == NULL ||
      row_artboards == NULL || row_hosts == NULL || row_bytes == NULL) {
    status = NUX_STATUS_INVALID_ARGUMENT;
    goto done;
  }

  jsize path_len = (*env)->GetArrayLength(env, path_artboards);
  jsize path_locals_len = (*env)->GetArrayLength(env, path_locals);
  jsize row_len = (*env)->GetArrayLength(env, row_artboards);
  jsize row_hosts_len = (*env)->GetArrayLength(env, row_hosts);
  jsize row_bytes_len = (*env)->GetArrayLength(env, row_bytes);
  if (clear_jni_exception(env) || path_len < 0 || path_len != path_locals_len ||
      row_len < 0 || row_len != row_hosts_len || row_len != row_bytes_len) {
    status = NUX_STATUS_INVALID_ARGUMENT;
    goto done;
  }

  out->scene.object_kind = (uint32_t)object_kind;
  out->scene.local_id = (size_t)local_id;
  out->scene.created_id = (uint64_t)created_id;

  if (path_len > 0) {
    out->path = calloc((size_t)path_len, sizeof(*out->path));
    jint *tmp_a = calloc((size_t)path_len, sizeof(jint));
    jlong *tmp_l = calloc((size_t)path_len, sizeof(jlong));
    if (out->path == NULL || tmp_a == NULL || tmp_l == NULL) {
      free(tmp_a);
      free(tmp_l);
      status = NUX_STATUS_RUNTIME_ERROR;
      goto done;
    }
    (*env)->GetIntArrayRegion(env, path_artboards, 0, path_len, tmp_a);
    (*env)->GetLongArrayRegion(env, path_locals, 0, path_len, tmp_l);
    if (clear_jni_exception(env)) {
      free(tmp_a);
      free(tmp_l);
      status = NUX_STATUS_RUNTIME_ERROR;
      goto done;
    }
    for (jsize i = 0; i < path_len; i++) {
      out->path[i].artboard_global_id = (uint32_t)tmp_a[i];
      out->path[i].local_id = (size_t)tmp_l[i];
    }
    free(tmp_a);
    free(tmp_l);
    out->scene.path = out->path;
    out->scene.path_len = (size_t)path_len;
  }

  if (row_len > 0) {
    out->row_keys = calloc((size_t)row_len, sizeof(*out->row_keys));
    out->row_key_buffers = calloc((size_t)row_len, sizeof(*out->row_key_buffers));
    jint *tmp_a = calloc((size_t)row_len, sizeof(jint));
    jlong *tmp_h = calloc((size_t)row_len, sizeof(jlong));
    if (out->row_keys == NULL || out->row_key_buffers == NULL || tmp_a == NULL || tmp_h == NULL) {
      free(tmp_a);
      free(tmp_h);
      status = NUX_STATUS_RUNTIME_ERROR;
      goto done;
    }
    out->row_key_count = (size_t)row_len;
    (*env)->GetIntArrayRegion(env, row_artboards, 0, row_len, tmp_a);
    (*env)->GetLongArrayRegion(env, row_hosts, 0, row_len, tmp_h);
    if (clear_jni_exception(env)) {
      free(tmp_a);
      free(tmp_h);
      status = NUX_STATUS_RUNTIME_ERROR;
      goto done;
    }
    for (jsize i = 0; i < row_len; i++) {
      out->row_keys[i].artboard_global_id = (uint32_t)tmp_a[i];
      out->row_keys[i].host_local_id = (size_t)tmp_h[i];
      jbyteArray kb = (jbyteArray)(*env)->GetObjectArrayElement(env, row_bytes, i);
      if (clear_jni_exception(env) || kb == NULL) {
        if (kb != NULL) (*env)->DeleteLocalRef(env, kb);
        free(tmp_a);
        free(tmp_h);
        status = NUX_STATUS_INVALID_ARGUMENT;
        goto done;
      }
      jsize klen = (*env)->GetArrayLength(env, kb);
      if (clear_jni_exception(env) || klen < 0) {
        (*env)->DeleteLocalRef(env, kb);
        free(tmp_a);
        free(tmp_h);
        status = NUX_STATUS_INVALID_ARGUMENT;
        goto done;
      }
      if (klen > 0) {
        uint8_t *buf = malloc((size_t)klen);
        if (buf == NULL) {
          (*env)->DeleteLocalRef(env, kb);
          free(tmp_a);
          free(tmp_h);
          status = NUX_STATUS_RUNTIME_ERROR;
          goto done;
        }
        (*env)->GetByteArrayRegion(env, kb, 0, klen, (jbyte *)buf);
        (*env)->DeleteLocalRef(env, kb);
        if (clear_jni_exception(env)) {
          free(buf);
          free(tmp_a);
          free(tmp_h);
          status = NUX_STATUS_RUNTIME_ERROR;
          goto done;
        }
        out->row_key_buffers[i] = buf;
        out->row_keys[i].key.data = buf;
        out->row_keys[i].key.len = (size_t)klen;
      } else {
        (*env)->DeleteLocalRef(env, kb);
        out->row_keys[i].key.data = NULL;
        out->row_keys[i].key.len = 0;
      }
    }
    free(tmp_a);
    free(tmp_h);
    out->scene.row_keys = out->row_keys;
    out->scene.row_key_count = (size_t)row_len;
  }

done:
  if (row_bytes != NULL) (*env)->DeleteLocalRef(env, row_bytes);
  if (row_hosts != NULL) (*env)->DeleteLocalRef(env, row_hosts);
  if (row_artboards != NULL) (*env)->DeleteLocalRef(env, row_artboards);
  if (path_locals != NULL) (*env)->DeleteLocalRef(env, path_locals);
  if (path_artboards != NULL) (*env)->DeleteLocalRef(env, path_artboards);
  if (status != NUX_STATUS_OK) free_owned_scene_object(out);
  return status;
}

JNIEXPORT jobjectArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerIslandFrames(
    JNIEnv *env, jobject self, jlong player, jobjectArray boxes, jintArray status_out) {
  (void)self;
  if (status_out == NULL) return NULL;
  if (player == 0 || boxes == NULL) {
    set_status_out(env, status_out, NUX_STATUS_NULL_ARGUMENT);
    return NULL;
  }
  jsize count = (*env)->GetArrayLength(env, boxes);
  if (clear_jni_exception(env) || count < 0) {
    set_status_out(env, status_out, NUX_STATUS_INVALID_ARGUMENT);
    return NULL;
  }

  jclass frame_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeIslandFrame");
  jclass clip_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeIslandClip");
  jclass obj_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineSceneObject");
  if (clear_jni_exception(env) || frame_class == NULL || clip_class == NULL || obj_class == NULL) {
    if (obj_class != NULL) (*env)->DeleteLocalRef(env, obj_class);
    if (clip_class != NULL) (*env)->DeleteLocalRef(env, clip_class);
    if (frame_class != NULL) (*env)->DeleteLocalRef(env, frame_class);
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return NULL;
  }
  if (count == 0) {
    jobjectArray empty = (*env)->NewObjectArray(env, 0, frame_class, NULL);
    (*env)->DeleteLocalRef(env, obj_class);
    (*env)->DeleteLocalRef(env, clip_class);
    (*env)->DeleteLocalRef(env, frame_class);
    if (clear_jni_exception(env) || empty == NULL) {
      set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
      return NULL;
    }
    set_status_out(env, status_out, NUX_STATUS_OK);
    return empty;
  }

  typedef NuxStatus (*IslandFramesFn)(const struct NuxPlayer *,
                                      const struct NuxPlayerStepResult *,
                                      const NuxMachineSceneObject *, size_t,
                                      NuxExtIslandFrame *, NuxExtIslandClip *, size_t, size_t *);
  IslandFramesFn frames_fn = NULL;
  void *sym = resolve_nux_capi_ext_symbol("nux_player_island_frames");
  if (sym != NULL) memcpy(&frames_fn, &sym, sizeof(sym));
  if (frames_fn == NULL) {
    (*env)->DeleteLocalRef(env, obj_class);
    (*env)->DeleteLocalRef(env, clip_class);
    (*env)->DeleteLocalRef(env, frame_class);
    set_status_out(env, status_out, NUX_STATUS_NOT_FOUND);
    return NULL;
  }

  const struct NuxPlayer *native_player = (const struct NuxPlayer *)from_handle(player);
  const struct NuxPlayerStepResult *last_step = player_last_step_get(native_player);
  if (last_step == NULL) {
    (*env)->DeleteLocalRef(env, obj_class);
    (*env)->DeleteLocalRef(env, clip_class);
    (*env)->DeleteLocalRef(env, frame_class);
    set_status_out(env, status_out, NUX_STATUS_HANDLE_MISMATCH);
    return NULL;
  }

  SceneObjectFields obj_fields;
  jmethodID clip_ctor = (*env)->GetMethodID(env, clip_class, "<init>", "([FZZFFFF[F)V");
  jmethodID frame_ctor = (*env)->GetMethodID(
      env, frame_class, "<init>",
      "(J[F" "FFFF" "FFFF" "ZFZ" "[Lai/nuxie/sdk/runtime/NativeIslandClip;)V");
  if (!resolve_scene_object_fields(env, obj_class, &obj_fields) ||
      clear_jni_exception(env) || clip_ctor == NULL || frame_ctor == NULL) {
    (*env)->DeleteLocalRef(env, obj_class);
    (*env)->DeleteLocalRef(env, clip_class);
    (*env)->DeleteLocalRef(env, frame_class);
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return NULL;
  }

  OwnedSceneObject *owned = calloc((size_t)count, sizeof(*owned));
  NuxMachineSceneObject *scene_boxes = calloc((size_t)count, sizeof(*scene_boxes));
  NuxExtIslandFrame *raw_frames = calloc((size_t)count, sizeof(*raw_frames));
  NuxExtIslandClip *raw_clips = NULL;
  jobjectArray out_frames = NULL;
  NuxStatus status = NUX_STATUS_OK;

  if (owned == NULL || scene_boxes == NULL || raw_frames == NULL) {
    status = NUX_STATUS_RUNTIME_ERROR;
    goto island_frames_cleanup;
  }
  for (jsize i = 0; i < count; i++) {
    jobject item = (*env)->GetObjectArrayElement(env, boxes, i);
    if (clear_jni_exception(env) || item == NULL) {
      if (item != NULL) (*env)->DeleteLocalRef(env, item);
      status = NUX_STATUS_NULL_ARGUMENT;
      goto island_frames_cleanup;
    }
    status = unmarshal_java_scene_object(env, item, &obj_fields, &owned[i]);
    (*env)->DeleteLocalRef(env, item);
    if (status != NUX_STATUS_OK) goto island_frames_cleanup;
    scene_boxes[i] = owned[i].scene;
    raw_frames[i].struct_size = (uint32_t)sizeof(raw_frames[i]);
  }

  size_t clip_total = 0;
  status = frames_fn(native_player, last_step, scene_boxes, (size_t)count,
                     raw_frames, NULL, 0, &clip_total);
  if (status != NUX_STATUS_OK) goto island_frames_cleanup;
  if (clip_total > 0) {
    if (clip_total > INT32_MAX) {
      status = NUX_STATUS_LIMIT_EXCEEDED;
      goto island_frames_cleanup;
    }
    raw_clips = calloc(clip_total, sizeof(*raw_clips));
    if (raw_clips == NULL) {
      status = NUX_STATUS_RUNTIME_ERROR;
      goto island_frames_cleanup;
    }
    for (size_t c = 0; c < clip_total; c++) {
      raw_clips[c].struct_size = (uint32_t)sizeof(raw_clips[c]);
    }
    for (jsize i = 0; i < count; i++) {
      memset(&raw_frames[i], 0, sizeof(raw_frames[i]));
      raw_frames[i].struct_size = (uint32_t)sizeof(raw_frames[i]);
    }
    size_t clip_total_second = 0;
    status = frames_fn(native_player, last_step, scene_boxes, (size_t)count,
                       raw_frames, raw_clips, clip_total, &clip_total_second);
    if (status != NUX_STATUS_OK) goto island_frames_cleanup;
    if (clip_total_second > clip_total) {
      status = NUX_STATUS_RUNTIME_ERROR;
      goto island_frames_cleanup;
    }
    clip_total = clip_total_second;
  }

  out_frames = (*env)->NewObjectArray(env, count, frame_class, NULL);
  if (clear_jni_exception(env) || out_frames == NULL) {
    status = NUX_STATUS_RUNTIME_ERROR;
    goto island_frames_cleanup;
  }
  for (jsize i = 0; i < count; i++) {
    const NuxExtIslandFrame *f = &raw_frames[i];
    size_t clip_first = (size_t)f->clip_first;
    size_t clip_count = (size_t)f->clip_count;
    if (clip_count > INT32_MAX || clip_first > clip_total || clip_count > clip_total - clip_first) {
      status = NUX_STATUS_RUNTIME_ERROR;
      goto island_frames_cleanup;
    }
    jobjectArray jclips = (*env)->NewObjectArray(env, (jsize)clip_count, clip_class, NULL);
    if (clear_jni_exception(env) || jclips == NULL) {
      status = NUX_STATUS_RUNTIME_ERROR;
      goto island_frames_cleanup;
    }
    for (size_t ci = 0; ci < clip_count; ci++) {
      const NuxExtIslandClip *c = &raw_clips[clip_first + ci];
      jfloatArray c_transform = new_float_values(env, c->transform, 6);
      jfloatArray c_radii = c_transform != NULL ? new_float_values(env, c->radii, 8) : NULL;
      jobject jclip = (c_transform != NULL && c_radii != NULL)
                          ? (*env)->NewObject(
                                env, clip_class, clip_ctor, c_transform,
                                c->bounded_x != 0 ? JNI_TRUE : JNI_FALSE,
                                c->bounded_y != 0 ? JNI_TRUE : JNI_FALSE,
                                (jfloat)c->min_x, (jfloat)c->min_y, (jfloat)c->max_x,
                                (jfloat)c->max_y, c_radii)
                          : NULL;
      if (c_radii != NULL) (*env)->DeleteLocalRef(env, c_radii);
      if (c_transform != NULL) (*env)->DeleteLocalRef(env, c_transform);
      if (clear_jni_exception(env) || jclip == NULL) {
        if (jclip != NULL) (*env)->DeleteLocalRef(env, jclip);
        (*env)->DeleteLocalRef(env, jclips);
        status = NUX_STATUS_RUNTIME_ERROR;
        goto island_frames_cleanup;
      }
      (*env)->SetObjectArrayElement(env, jclips, (jsize)ci, jclip);
      (*env)->DeleteLocalRef(env, jclip);
      if (clear_jni_exception(env)) {
        (*env)->DeleteLocalRef(env, jclips);
        status = NUX_STATUS_RUNTIME_ERROR;
        goto island_frames_cleanup;
      }
    }
    jfloatArray f_world = new_float_values(env, f->world_transform, 6);
    jobject jframe = f_world != NULL
                         ? (*env)->NewObject(
                               env, frame_class, frame_ctor, (jlong)f->render_revision, f_world,
                               (jfloat)f->frame_min_x, (jfloat)f->frame_min_y,
                               (jfloat)f->frame_max_x, (jfloat)f->frame_max_y,
                               (jfloat)f->content_min_x, (jfloat)f->content_min_y,
                               (jfloat)f->content_max_x, (jfloat)f->content_max_y,
                               f->visible != 0 ? JNI_TRUE : JNI_FALSE, (jfloat)f->opacity,
                               f->placeable != 0 ? JNI_TRUE : JNI_FALSE, jclips)
                         : NULL;
    if (f_world != NULL) (*env)->DeleteLocalRef(env, f_world);
    (*env)->DeleteLocalRef(env, jclips);
    if (clear_jni_exception(env) || jframe == NULL) {
      if (jframe != NULL) (*env)->DeleteLocalRef(env, jframe);
      status = NUX_STATUS_RUNTIME_ERROR;
      goto island_frames_cleanup;
    }
    (*env)->SetObjectArrayElement(env, out_frames, i, jframe);
    (*env)->DeleteLocalRef(env, jframe);
    if (clear_jni_exception(env)) {
      status = NUX_STATUS_RUNTIME_ERROR;
      goto island_frames_cleanup;
    }
  }

island_frames_cleanup:
  if (owned != NULL) {
    for (jsize i = 0; i < count; i++) free_owned_scene_object(&owned[i]);
    free(owned);
  }
  free(scene_boxes);
  free(raw_frames);
  free(raw_clips);
  (*env)->DeleteLocalRef(env, obj_class);
  (*env)->DeleteLocalRef(env, clip_class);
  (*env)->DeleteLocalRef(env, frame_class);
  if (status != NUX_STATUS_OK && out_frames != NULL) {
    (*env)->DeleteLocalRef(env, out_frames);
    out_frames = NULL;
  }
  if (!set_status_out(env, status_out, status)) {
    if (out_frames != NULL) (*env)->DeleteLocalRef(env, out_frames);
    return NULL;
  }
  return out_frames;
}

JNIEXPORT jobjectArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerTextFields(
    JNIEnv *env, jobject self, jlong player, jobjectArray field_objs,
    jobjectArray placeholder_objs, jintArray status_out) {
  (void)self;
  if (status_out == NULL) return NULL;
  if (player == 0 || field_objs == NULL || placeholder_objs == NULL) {
    set_status_out(env, status_out, NUX_STATUS_NULL_ARGUMENT);
    return NULL;
  }
  jsize count = (*env)->GetArrayLength(env, field_objs);
  jsize ph_count = (*env)->GetArrayLength(env, placeholder_objs);
  if (clear_jni_exception(env) || count < 0 || ph_count != count) {
    set_status_out(env, status_out, NUX_STATUS_INVALID_ARGUMENT);
    return NULL;
  }

  jclass look_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeTextFieldLook");
  jclass obj_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineSceneObject");
  if (clear_jni_exception(env) || look_class == NULL || obj_class == NULL) {
    if (obj_class != NULL) (*env)->DeleteLocalRef(env, obj_class);
    if (look_class != NULL) (*env)->DeleteLocalRef(env, look_class);
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return NULL;
  }
  if (count == 0) {
    jobjectArray empty = (*env)->NewObjectArray(env, 0, look_class, NULL);
    (*env)->DeleteLocalRef(env, obj_class);
    (*env)->DeleteLocalRef(env, look_class);
    if (clear_jni_exception(env) || empty == NULL) {
      set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
      return NULL;
    }
    set_status_out(env, status_out, NUX_STATUS_OK);
    return empty;
  }

  typedef NuxStatus (*TextFieldsFn)(const struct NuxPlayer *,
                                    const struct NuxPlayerStepResult *,
                                    const NuxExtTextFieldObjects *, size_t,
                                    NuxExtTextFieldLook *);
  TextFieldsFn fields_fn = NULL;
  void *sym = resolve_nux_capi_ext_symbol("nux_player_text_fields");
  if (sym != NULL) memcpy(&fields_fn, &sym, sizeof(sym));
  if (fields_fn == NULL) {
    (*env)->DeleteLocalRef(env, obj_class);
    (*env)->DeleteLocalRef(env, look_class);
    set_status_out(env, status_out, NUX_STATUS_NOT_FOUND);
    return NULL;
  }

  const struct NuxPlayer *native_player = (const struct NuxPlayer *)from_handle(player);
  const struct NuxPlayerStepResult *last_step = player_last_step_get(native_player);
  if (last_step == NULL) {
    (*env)->DeleteLocalRef(env, obj_class);
    (*env)->DeleteLocalRef(env, look_class);
    set_status_out(env, status_out, NUX_STATUS_HANDLE_MISMATCH);
    return NULL;
  }

  SceneObjectFields obj_fields;
  jmethodID look_ctor =
      (*env)->GetMethodID(env, look_class, "<init>", "(JIZFZFFIZIIZIZJJ)V");
  if (!resolve_scene_object_fields(env, obj_class, &obj_fields) ||
      clear_jni_exception(env) || look_ctor == NULL) {
    (*env)->DeleteLocalRef(env, obj_class);
    (*env)->DeleteLocalRef(env, look_class);
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return NULL;
  }

  OwnedSceneObject *owned_fields = calloc((size_t)count, sizeof(*owned_fields));
  OwnedSceneObject *owned_phs = calloc((size_t)count, sizeof(*owned_phs));
  NuxExtTextFieldObjects *native_objs = calloc((size_t)count, sizeof(*native_objs));
  NuxExtTextFieldLook *raw_looks = calloc((size_t)count, sizeof(*raw_looks));
  jobjectArray out_looks = NULL;
  NuxStatus status = NUX_STATUS_OK;

  if (owned_fields == NULL || owned_phs == NULL || native_objs == NULL || raw_looks == NULL) {
    status = NUX_STATUS_RUNTIME_ERROR;
    goto text_fields_cleanup;
  }

  for (jsize i = 0; i < count; i++) {
    jobject fitem = (*env)->GetObjectArrayElement(env, field_objs, i);
    if (clear_jni_exception(env) || fitem == NULL) {
      if (fitem != NULL) (*env)->DeleteLocalRef(env, fitem);
      status = NUX_STATUS_NULL_ARGUMENT;
      goto text_fields_cleanup;
    }
    status = unmarshal_java_scene_object(env, fitem, &obj_fields, &owned_fields[i]);
    (*env)->DeleteLocalRef(env, fitem);
    if (status != NUX_STATUS_OK) goto text_fields_cleanup;

    native_objs[i].struct_size = (uint32_t)sizeof(native_objs[i]);
    native_objs[i].field = owned_fields[i].scene;
    native_objs[i].placeholder.struct_size = (uint32_t)sizeof(NuxMachineSceneObject);

    jobject pitem = (*env)->GetObjectArrayElement(env, placeholder_objs, i);
    if (clear_jni_exception(env)) {
      if (pitem != NULL) (*env)->DeleteLocalRef(env, pitem);
      status = NUX_STATUS_RUNTIME_ERROR;
      goto text_fields_cleanup;
    }
    if (pitem != NULL) {
      status = unmarshal_java_scene_object(env, pitem, &obj_fields, &owned_phs[i]);
      (*env)->DeleteLocalRef(env, pitem);
      if (status != NUX_STATUS_OK) goto text_fields_cleanup;
      native_objs[i].has_placeholder = 1u;
      native_objs[i].placeholder = owned_phs[i].scene;
    } else {
      native_objs[i].has_placeholder = 0u;
    }
    raw_looks[i].struct_size = (uint32_t)sizeof(raw_looks[i]);
  }

  status = fields_fn(native_player, last_step, native_objs, (size_t)count, raw_looks);
  if (status != NUX_STATUS_OK) goto text_fields_cleanup;

  out_looks = (*env)->NewObjectArray(env, count, look_class, NULL);
  if (clear_jni_exception(env) || out_looks == NULL) {
    status = NUX_STATUS_RUNTIME_ERROR;
    goto text_fields_cleanup;
  }
  for (jsize i = 0; i < count; i++) {
    const NuxExtTextFieldLook *l = &raw_looks[i];
    jobject jlook = (*env)->NewObject(
        env, look_class, look_ctor, (jlong)l->render_revision, (jint)l->font_asset,
        l->font_from_host != 0 ? JNI_TRUE : JNI_FALSE, (jfloat)l->font_size,
        l->has_weight != 0 ? JNI_TRUE : JNI_FALSE, (jfloat)l->weight, (jfloat)l->letter_spacing,
        (jint)l->color, l->has_placeholder != 0 ? JNI_TRUE : JNI_FALSE, (jint)l->placeholder_color,
        (jint)l->align, l->obscured != 0 ? JNI_TRUE : JNI_FALSE, (jint)l->max_characters,
        l->disabled != 0 ? JNI_TRUE : JNI_FALSE, (jlong)l->value_length,
        (jlong)l->placeholder_length);
    if (clear_jni_exception(env) || jlook == NULL) {
      if (jlook != NULL) (*env)->DeleteLocalRef(env, jlook);
      status = NUX_STATUS_RUNTIME_ERROR;
      goto text_fields_cleanup;
    }
    (*env)->SetObjectArrayElement(env, out_looks, i, jlook);
    (*env)->DeleteLocalRef(env, jlook);
    if (clear_jni_exception(env)) {
      status = NUX_STATUS_RUNTIME_ERROR;
      goto text_fields_cleanup;
    }
  }

text_fields_cleanup:
  if (owned_fields != NULL) {
    for (jsize i = 0; i < count; i++) free_owned_scene_object(&owned_fields[i]);
    free(owned_fields);
  }
  if (owned_phs != NULL) {
    for (jsize i = 0; i < count; i++) free_owned_scene_object(&owned_phs[i]);
    free(owned_phs);
  }
  free(native_objs);
  free(raw_looks);
  (*env)->DeleteLocalRef(env, obj_class);
  (*env)->DeleteLocalRef(env, look_class);
  if (status != NUX_STATUS_OK && out_looks != NULL) {
    (*env)->DeleteLocalRef(env, out_looks);
    out_looks = NULL;
  }
  if (!set_status_out(env, status_out, status)) {
    if (out_looks != NULL) (*env)->DeleteLocalRef(env, out_looks);
    return NULL;
  }
  return out_looks;
}

JNIEXPORT jstring JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerSceneTextCopy(
    JNIEnv *env, jobject self, jlong player, jobject scene_object, jintArray status_out) {
  (void)self;
  if (status_out == NULL) return NULL;
  if (player == 0 || scene_object == NULL) {
    set_status_out(env, status_out, NUX_STATUS_NULL_ARGUMENT);
    return NULL;
  }
  typedef NuxStatus (*SceneTextCopyFn)(const struct NuxPlayer *,
                                       const struct NuxPlayerStepResult *,
                                       const NuxMachineSceneObject *, uint8_t *, size_t,
                                       size_t *);
  SceneTextCopyFn copy_fn = NULL;
  void *sym = resolve_nux_capi_ext_symbol("nux_player_scene_text_copy");
  if (sym != NULL) memcpy(&copy_fn, &sym, sizeof(sym));
  if (copy_fn == NULL) {
    set_status_out(env, status_out, NUX_STATUS_NOT_FOUND);
    return NULL;
  }
  const struct NuxPlayer *native_player = (const struct NuxPlayer *)from_handle(player);
  const struct NuxPlayerStepResult *last_step = player_last_step_get(native_player);
  if (last_step == NULL) {
    set_status_out(env, status_out, NUX_STATUS_HANDLE_MISMATCH);
    return NULL;
  }

  jclass obj_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineSceneObject");
  SceneObjectFields obj_fields;
  if (clear_jni_exception(env) || obj_class == NULL ||
      !resolve_scene_object_fields(env, obj_class, &obj_fields)) {
    if (obj_class != NULL) (*env)->DeleteLocalRef(env, obj_class);
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return NULL;
  }
  OwnedSceneObject owned;
  NuxStatus status = unmarshal_java_scene_object(env, scene_object, &obj_fields, &owned);
  (*env)->DeleteLocalRef(env, obj_class);
  if (status != NUX_STATUS_OK) {
    set_status_out(env, status_out, status);
    return NULL;
  }

  jstring out_text = NULL;
  size_t needed = 0;
  status = copy_fn(native_player, last_step, &owned.scene, NULL, 0, &needed);
  if (status == NUX_STATUS_OK) {
    if (needed == 0) {
      out_text = (*env)->NewStringUTF(env, "");
      if (clear_jni_exception(env) || out_text == NULL) status = NUX_STATUS_RUNTIME_ERROR;
    } else if (needed > INT32_MAX) {
      status = NUX_STATUS_LIMIT_EXCEEDED;
    } else {
      uint8_t *buf = malloc(needed);
      if (buf == NULL) {
        status = NUX_STATUS_RUNTIME_ERROR;
      } else {
        size_t written = 0;
        status = copy_fn(native_player, last_step, &owned.scene, buf, needed, &written);
        if (status == NUX_STATUS_OK) {
          if (written > needed) {
            status = NUX_STATUS_RUNTIME_ERROR;
          } else {
            struct NuxStringView view = {(const char *)buf, written};
            out_text = new_string_view(env, view);
            if (out_text == NULL) status = NUX_STATUS_RUNTIME_ERROR;
          }
        }
        // Scrub buffer through a volatile pointer so the compiler cannot elide
        // zeroing before free() when password text was copied.
        volatile uint8_t *wipe = (volatile uint8_t *)buf;
        for (size_t i = 0; i < needed; ++i) {
          wipe[i] = 0;
        }
        free(buf);
      }
    }
  }
  free_owned_scene_object(&owned);
  if (status != NUX_STATUS_OK && out_text != NULL) {
    (*env)->DeleteLocalRef(env, out_text);
    out_text = NULL;
  }
  if (!set_status_out(env, status_out, status)) {
    if (out_text != NULL) (*env)->DeleteLocalRef(env, out_text);
    return NULL;
  }
  return out_text;
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerSemanticNodeForObject(
    JNIEnv *env, jobject self, jlong player, jlong snapshot, jobject scene_object,
    jintArray status_out) {
  (void)self;
  if (status_out == NULL) return 0;
  if (player == 0 || snapshot == 0 || scene_object == NULL) {
    set_status_out(env, status_out, NUX_STATUS_NULL_ARGUMENT);
    return 0;
  }
  typedef NuxStatus (*SemanticNodeForObjectFn)(const struct NuxPlayer *,
                                               const struct NuxSemanticSnapshot *,
                                               const NuxMachineSceneObject *, uint32_t *);
  SemanticNodeForObjectFn fn = NULL;
  void *sym = resolve_nux_capi_ext_symbol("nux_player_semantic_node_for_object");
  if (sym != NULL) memcpy(&fn, &sym, sizeof(sym));
  if (fn == NULL) {
    set_status_out(env, status_out, NUX_STATUS_NOT_FOUND);
    return 0;
  }

  jclass obj_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineSceneObject");
  SceneObjectFields obj_fields;
  if (clear_jni_exception(env) || obj_class == NULL ||
      !resolve_scene_object_fields(env, obj_class, &obj_fields)) {
    if (obj_class != NULL) (*env)->DeleteLocalRef(env, obj_class);
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return 0;
  }
  OwnedSceneObject owned;
  NuxStatus status = unmarshal_java_scene_object(env, scene_object, &obj_fields, &owned);
  (*env)->DeleteLocalRef(env, obj_class);
  if (status != NUX_STATUS_OK) {
    set_status_out(env, status_out, status);
    return 0;
  }

  uint32_t node_id = 0;
  status = fn((const struct NuxPlayer *)from_handle(player),
              (const struct NuxSemanticSnapshot *)from_handle(snapshot), &owned.scene, &node_id);
  free_owned_scene_object(&owned);
  set_status_out(env, status_out, status);
  return status == NUX_STATUS_OK ? (jlong)node_id : 0;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerTrustPointerTimes(
    JNIEnv *env, jobject self, jlong player) {
  (void)env;
  (void)self;
  if (player == 0) return (jint)NUX_STATUS_NULL_ARGUMENT;
  typedef NuxStatus (*TrustPointerTimesFn)(struct NuxPlayer *);
  TrustPointerTimesFn fn = NULL;
  void *sym = resolve_nux_capi_ext_symbol("nux_player_trust_pointer_times");
  if (sym != NULL) memcpy(&fn, &sym, sizeof(sym));
  if (fn == NULL) return (jint)NUX_STATUS_NOT_FOUND;
  return (jint)fn((struct NuxPlayer *)from_handle(player));
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerIslandNaturalSizeSet(
    JNIEnv *env, jobject self, jlong player, jobject scene_object, jboolean has_size,
    jfloat width, jfloat height) {
  (void)self;
  if (player == 0 || scene_object == NULL) return (jint)NUX_STATUS_NULL_ARGUMENT;
  typedef NuxStatus (*IslandNaturalSizeSetFn)(struct NuxPlayer *,
                                              const NuxMachineSceneObject *, uint32_t, float,
                                              float);
  IslandNaturalSizeSetFn fn = NULL;
  void *sym = resolve_nux_capi_ext_symbol("nux_player_island_natural_size_set");
  if (sym != NULL) memcpy(&fn, &sym, sizeof(sym));
  if (fn == NULL) return (jint)NUX_STATUS_NOT_FOUND;

  jclass obj_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineSceneObject");
  SceneObjectFields obj_fields;
  if (clear_jni_exception(env) || obj_class == NULL ||
      !resolve_scene_object_fields(env, obj_class, &obj_fields)) {
    if (obj_class != NULL) (*env)->DeleteLocalRef(env, obj_class);
    return (jint)NUX_STATUS_RUNTIME_ERROR;
  }
  OwnedSceneObject owned;
  NuxStatus status = unmarshal_java_scene_object(env, scene_object, &obj_fields, &owned);
  (*env)->DeleteLocalRef(env, obj_class);
  if (status != NUX_STATUS_OK) return (jint)status;

  status = fn((struct NuxPlayer *)from_handle(player), &owned.scene,
              has_size == JNI_TRUE ? 1u : 0u, (float)width, (float)height);
  free_owned_scene_object(&owned);
  return (jint)status;
}

JNIEXPORT jobject JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerTextInputState(
    JNIEnv *env, jobject self, jlong player, jobject scene_object, jintArray status_out) {
  (void)self;
  if (status_out == NULL) return NULL;
  if (player == 0 || scene_object == NULL) {
    set_status_out(env, status_out, NUX_STATUS_NULL_ARGUMENT);
    return NULL;
  }
  typedef NuxStatus (*TextInputStateFn)(const struct NuxPlayer *,
                                        const struct NuxPlayerStepResult *,
                                        const NuxMachineSceneObject *, NuxExtTextInputState *);
  TextInputStateFn fn = NULL;
  void *sym = resolve_nux_capi_ext_symbol("nux_player_text_input_state");
  if (sym != NULL) memcpy(&fn, &sym, sizeof(sym));
  if (fn == NULL) {
    set_status_out(env, status_out, NUX_STATUS_NOT_FOUND);
    return NULL;
  }
  const struct NuxPlayer *native_player = (const struct NuxPlayer *)from_handle(player);
  const struct NuxPlayerStepResult *last_step = player_last_step_get(native_player);
  if (last_step == NULL) {
    set_status_out(env, status_out, NUX_STATUS_HANDLE_MISMATCH);
    return NULL;
  }

  jclass obj_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineSceneObject");
  jclass state_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeTextInputState");
  SceneObjectFields obj_fields;
  if (clear_jni_exception(env) || obj_class == NULL || state_class == NULL ||
      !resolve_scene_object_fields(env, obj_class, &obj_fields)) {
    if (state_class != NULL) (*env)->DeleteLocalRef(env, state_class);
    if (obj_class != NULL) (*env)->DeleteLocalRef(env, obj_class);
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return NULL;
  }
  jmethodID state_ctor = (*env)->GetMethodID(env, state_class, "<init>", "(JZZIIIZII)V");
  if (clear_jni_exception(env) || state_ctor == NULL) {
    (*env)->DeleteLocalRef(env, state_class);
    (*env)->DeleteLocalRef(env, obj_class);
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return NULL;
  }

  OwnedSceneObject owned;
  NuxStatus status = unmarshal_java_scene_object(env, scene_object, &obj_fields, &owned);
  (*env)->DeleteLocalRef(env, obj_class);
  if (status != NUX_STATUS_OK) {
    (*env)->DeleteLocalRef(env, state_class);
    set_status_out(env, status_out, status);
    return NULL;
  }

  NuxExtTextInputState state;
  memset(&state, 0, sizeof(state));
  state.struct_size = (uint32_t)sizeof(state);
  status = fn(native_player, last_step, &owned.scene, &state);
  free_owned_scene_object(&owned);

  jobject result = NULL;
  if (status == NUX_STATUS_OK) {
    result = (*env)->NewObject(
        env, state_class, state_ctor, (jlong)state.render_revision,
        state.focused != 0 ? JNI_TRUE : JNI_FALSE, state.obscured != 0 ? JNI_TRUE : JNI_FALSE,
        (jint)state.utf16_length, (jint)state.selection_start, (jint)state.selection_end,
        state.has_marked != 0 ? JNI_TRUE : JNI_FALSE, (jint)state.marked_start,
        (jint)state.marked_end);
    if (clear_jni_exception(env) || result == NULL) {
      if (result != NULL) (*env)->DeleteLocalRef(env, result);
      result = NULL;
      status = NUX_STATUS_RUNTIME_ERROR;
    }
  }
  (*env)->DeleteLocalRef(env, state_class);
  set_status_out(env, status_out, status);
  return result;
}

JNIEXPORT jobject JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerTextInputCaretRect(
    JNIEnv *env, jobject self, jlong player, jobject scene_object, jint utf16_offset,
    jintArray status_out) {
  (void)self;
  if (status_out == NULL) return NULL;
  if (player == 0 || scene_object == NULL) {
    set_status_out(env, status_out, NUX_STATUS_NULL_ARGUMENT);
    return NULL;
  }
  if (utf16_offset < 0) {
    set_status_out(env, status_out, NUX_STATUS_INVALID_ARGUMENT);
    return NULL;
  }
  typedef NuxStatus (*TextInputCaretRectFn)(const struct NuxPlayer *,
                                            const struct NuxPlayerStepResult *,
                                            const NuxMachineSceneObject *, uint32_t,
                                            NuxExtTextInputRect *);
  TextInputCaretRectFn fn = NULL;
  void *sym = resolve_nux_capi_ext_symbol("nux_player_text_input_caret_rect");
  if (sym != NULL) memcpy(&fn, &sym, sizeof(sym));
  if (fn == NULL) {
    set_status_out(env, status_out, NUX_STATUS_NOT_FOUND);
    return NULL;
  }
  const struct NuxPlayer *native_player = (const struct NuxPlayer *)from_handle(player);
  const struct NuxPlayerStepResult *last_step = player_last_step_get(native_player);
  if (last_step == NULL) {
    set_status_out(env, status_out, NUX_STATUS_HANDLE_MISMATCH);
    return NULL;
  }

  jclass obj_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineSceneObject");
  jclass rect_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeTextInputRect");
  SceneObjectFields obj_fields;
  if (clear_jni_exception(env) || obj_class == NULL || rect_class == NULL ||
      !resolve_scene_object_fields(env, obj_class, &obj_fields)) {
    if (rect_class != NULL) (*env)->DeleteLocalRef(env, rect_class);
    if (obj_class != NULL) (*env)->DeleteLocalRef(env, obj_class);
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return NULL;
  }
  jmethodID rect_ctor = (*env)->GetMethodID(env, rect_class, "<init>", "(FFFFIZZ)V");
  if (clear_jni_exception(env) || rect_ctor == NULL) {
    (*env)->DeleteLocalRef(env, rect_class);
    (*env)->DeleteLocalRef(env, obj_class);
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return NULL;
  }

  OwnedSceneObject owned;
  NuxStatus status = unmarshal_java_scene_object(env, scene_object, &obj_fields, &owned);
  (*env)->DeleteLocalRef(env, obj_class);
  if (status != NUX_STATUS_OK) {
    (*env)->DeleteLocalRef(env, rect_class);
    set_status_out(env, status_out, status);
    return NULL;
  }

  NuxExtTextInputRect rect;
  memset(&rect, 0, sizeof(rect));
  rect.struct_size = (uint32_t)sizeof(rect);
  status = fn(native_player, last_step, &owned.scene, (uint32_t)utf16_offset, &rect);
  free_owned_scene_object(&owned);

  jobject result = NULL;
  if (status == NUX_STATUS_OK) {
    result = (*env)->NewObject(
        env, rect_class, rect_ctor, (jfloat)rect.min_x, (jfloat)rect.min_y, (jfloat)rect.max_x,
        (jfloat)rect.max_y, (jint)rect.writing_direction,
        rect.contains_start != 0 ? JNI_TRUE : JNI_FALSE,
        rect.contains_end != 0 ? JNI_TRUE : JNI_FALSE);
    if (clear_jni_exception(env) || result == NULL) {
      if (result != NULL) (*env)->DeleteLocalRef(env, result);
      result = NULL;
      status = NUX_STATUS_RUNTIME_ERROR;
    }
  }
  (*env)->DeleteLocalRef(env, rect_class);
  set_status_out(env, status_out, status);
  return result;
}

JNIEXPORT jobjectArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerTextInputSelectionRects(
    JNIEnv *env, jobject self, jlong player, jobject scene_object, jint start_utf16,
    jint end_utf16, jintArray status_out) {
  (void)self;
  if (status_out == NULL) return NULL;
  if (player == 0 || scene_object == NULL) {
    set_status_out(env, status_out, NUX_STATUS_NULL_ARGUMENT);
    return NULL;
  }
  if (start_utf16 < 0 || end_utf16 < 0) {
    set_status_out(env, status_out, NUX_STATUS_INVALID_ARGUMENT);
    return NULL;
  }
  typedef NuxStatus (*TextInputSelectionRectsFn)(
      const struct NuxPlayer *, const struct NuxPlayerStepResult *,
      const NuxMachineSceneObject *, uint32_t, uint32_t, NuxExtTextInputRect *, size_t,
      size_t *);
  TextInputSelectionRectsFn fn = NULL;
  void *sym = resolve_nux_capi_ext_symbol("nux_player_text_input_selection_rects");
  if (sym != NULL) memcpy(&fn, &sym, sizeof(sym));
  if (fn == NULL) {
    set_status_out(env, status_out, NUX_STATUS_NOT_FOUND);
    return NULL;
  }
  const struct NuxPlayer *native_player = (const struct NuxPlayer *)from_handle(player);
  const struct NuxPlayerStepResult *last_step = player_last_step_get(native_player);
  if (last_step == NULL) {
    set_status_out(env, status_out, NUX_STATUS_HANDLE_MISMATCH);
    return NULL;
  }

  jclass obj_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineSceneObject");
  jclass rect_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeTextInputRect");
  SceneObjectFields obj_fields;
  if (clear_jni_exception(env) || obj_class == NULL || rect_class == NULL ||
      !resolve_scene_object_fields(env, obj_class, &obj_fields)) {
    if (rect_class != NULL) (*env)->DeleteLocalRef(env, rect_class);
    if (obj_class != NULL) (*env)->DeleteLocalRef(env, obj_class);
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return NULL;
  }
  jmethodID rect_ctor = (*env)->GetMethodID(env, rect_class, "<init>", "(FFFFIZZ)V");
  if (clear_jni_exception(env) || rect_ctor == NULL) {
    (*env)->DeleteLocalRef(env, rect_class);
    (*env)->DeleteLocalRef(env, obj_class);
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return NULL;
  }

  OwnedSceneObject owned;
  NuxStatus status = unmarshal_java_scene_object(env, scene_object, &obj_fields, &owned);
  (*env)->DeleteLocalRef(env, obj_class);
  if (status != NUX_STATUS_OK) {
    (*env)->DeleteLocalRef(env, rect_class);
    set_status_out(env, status_out, status);
    return NULL;
  }

  size_t total = 0;
  status = fn(native_player, last_step, &owned.scene, (uint32_t)start_utf16, (uint32_t)end_utf16,
              NULL, 0, &total);
  jobjectArray out_rects = NULL;
  NuxExtTextInputRect *raw = NULL;
  if (status == NUX_STATUS_OK) {
    if (total > INT32_MAX) {
      status = NUX_STATUS_LIMIT_EXCEEDED;
    } else if (total == 0) {
      out_rects = (*env)->NewObjectArray(env, 0, rect_class, NULL);
      if (clear_jni_exception(env) || out_rects == NULL) status = NUX_STATUS_RUNTIME_ERROR;
    } else {
      raw = calloc(total, sizeof(*raw));
      if (raw == NULL) {
        status = NUX_STATUS_RUNTIME_ERROR;
      } else {
        for (size_t i = 0; i < total; i++) raw[i].struct_size = (uint32_t)sizeof(raw[i]);
        size_t second_total = 0;
        status = fn(native_player, last_step, &owned.scene, (uint32_t)start_utf16,
                    (uint32_t)end_utf16, raw, total, &second_total);
        if (status == NUX_STATUS_OK) {
          if (second_total > total) {
            status = NUX_STATUS_RUNTIME_ERROR;
          } else {
            out_rects = (*env)->NewObjectArray(env, (jsize)second_total, rect_class, NULL);
            if (clear_jni_exception(env) || out_rects == NULL) {
              status = NUX_STATUS_RUNTIME_ERROR;
            } else {
              for (size_t i = 0; i < second_total; i++) {
                const NuxExtTextInputRect *r = &raw[i];
                jobject jrect = (*env)->NewObject(
                    env, rect_class, rect_ctor, (jfloat)r->min_x, (jfloat)r->min_y,
                    (jfloat)r->max_x, (jfloat)r->max_y, (jint)r->writing_direction,
                    r->contains_start != 0 ? JNI_TRUE : JNI_FALSE,
                    r->contains_end != 0 ? JNI_TRUE : JNI_FALSE);
                if (clear_jni_exception(env) || jrect == NULL) {
                  if (jrect != NULL) (*env)->DeleteLocalRef(env, jrect);
                  status = NUX_STATUS_RUNTIME_ERROR;
                  break;
                }
                (*env)->SetObjectArrayElement(env, out_rects, (jsize)i, jrect);
                (*env)->DeleteLocalRef(env, jrect);
                if (clear_jni_exception(env)) {
                  status = NUX_STATUS_RUNTIME_ERROR;
                  break;
                }
              }
            }
          }
        }
      }
    }
  }
  free(raw);
  free_owned_scene_object(&owned);
  (*env)->DeleteLocalRef(env, rect_class);
  if (status != NUX_STATUS_OK && out_rects != NULL) {
    (*env)->DeleteLocalRef(env, out_rects);
    out_rects = NULL;
  }
  set_status_out(env, status_out, status);
  return out_rects;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerTextInputOffsetAt(
    JNIEnv *env, jobject self, jlong player, jobject scene_object, jfloat x, jfloat y,
    jintArray status_out) {
  (void)self;
  if (status_out == NULL) return 0;
  if (player == 0 || scene_object == NULL) {
    set_status_out(env, status_out, NUX_STATUS_NULL_ARGUMENT);
    return 0;
  }
  typedef NuxStatus (*TextInputOffsetAtFn)(const struct NuxPlayer *,
                                           const struct NuxPlayerStepResult *,
                                           const NuxMachineSceneObject *, float, float,
                                           uint32_t *);
  TextInputOffsetAtFn fn = NULL;
  void *sym = resolve_nux_capi_ext_symbol("nux_player_text_input_offset_at");
  if (sym != NULL) memcpy(&fn, &sym, sizeof(sym));
  if (fn == NULL) {
    set_status_out(env, status_out, NUX_STATUS_NOT_FOUND);
    return 0;
  }
  const struct NuxPlayer *native_player = (const struct NuxPlayer *)from_handle(player);
  const struct NuxPlayerStepResult *last_step = player_last_step_get(native_player);
  if (last_step == NULL) {
    set_status_out(env, status_out, NUX_STATUS_HANDLE_MISMATCH);
    return 0;
  }

  jclass obj_class = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineSceneObject");
  SceneObjectFields obj_fields;
  if (clear_jni_exception(env) || obj_class == NULL ||
      !resolve_scene_object_fields(env, obj_class, &obj_fields)) {
    if (obj_class != NULL) (*env)->DeleteLocalRef(env, obj_class);
    set_status_out(env, status_out, NUX_STATUS_RUNTIME_ERROR);
    return 0;
  }
  OwnedSceneObject owned;
  NuxStatus status = unmarshal_java_scene_object(env, scene_object, &obj_fields, &owned);
  (*env)->DeleteLocalRef(env, obj_class);
  if (status != NUX_STATUS_OK) {
    set_status_out(env, status_out, status);
    return 0;
  }

  uint32_t offset = 0;
  status = fn(native_player, last_step, &owned.scene, (float)x, (float)y, &offset);
  free_owned_scene_object(&owned);
  set_status_out(env, status_out, status);
  return status == NUX_STATUS_OK ? (jint)offset : 0;
}

#if defined(NUX_SCENE_COMMAND_SCHEMA_DIGEST)
typedef struct OneShotSceneCommandsDriver {
  uint8_t *commands;
  size_t len;
  bool applied;
} OneShotSceneCommandsDriver;

static NuxStatus oneshot_scene_commands_drive(
    void *context,
    const struct NuxPlayerDriverRound *round,
    struct NuxSceneWriter *writer) {
  (void)round;
  OneShotSceneCommandsDriver *state = (OneShotSceneCommandsDriver *)context;
  if (state == NULL || writer == NULL) return NUX_STATUS_NULL_ARGUMENT;
  if (state->applied) return NUX_STATUS_OK;
  state->applied = true;

  struct NuxSceneObject target;
  memset(&target, 0, sizeof(target));
  target.struct_size = (uint32_t)sizeof(target);
  target.local_id = 0;
  target.object_kind = NUX_SCENE_COMMAND_OBJECT_LOADED;

  struct NuxSceneCommandOutcome outcome;
  memset(&outcome, 0, sizeof(outcome));
  outcome.struct_size = (uint32_t)sizeof(outcome);

  NuxStatus status = nux_scene_writer_apply_commands(
      writer, &target, state->commands, state->len, &outcome);
  if (status != NUX_STATUS_OK) return status;
  if (outcome.refusal != NUX_SCENE_COMMAND_REFUSAL_NONE) {
    return NUX_STATUS_INVALID_ARGUMENT;
  }
  return NUX_STATUS_OK;
}

static void oneshot_scene_commands_release(void *context) {
  OneShotSceneCommandsDriver *state = (OneShotSceneCommandsDriver *)context;
  if (state == NULL) return;
  free(state->commands);
  free(state);
}
#endif

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeSceneCommandSchemaDigest(
    JNIEnv *env, jobject self) {
  (void)env;
  (void)self;
#if defined(NUX_SCENE_COMMAND_SCHEMA_DIGEST)
  return (jlong)NUX_SCENE_COMMAND_SCHEMA_DIGEST;
#else
  return 0;
#endif
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativePlayerInstallOneShotSceneCommands(
    JNIEnv *env, jobject self, jlong player, jbyteArray commands) {
  (void)self;
#if defined(NUX_SCENE_COMMAND_SCHEMA_DIGEST)
  if (player == 0 || commands == NULL) return (jint)NUX_STATUS_NULL_ARGUMENT;
  jsize len = (*env)->GetArrayLength(env, commands);
  if (len <= 0) return (jint)NUX_STATUS_INVALID_ARGUMENT;

  OneShotSceneCommandsDriver *state =
      (OneShotSceneCommandsDriver *)calloc(1, sizeof(*state));
  if (state == NULL) return (jint)NUX_STATUS_RUNTIME_ERROR;
  state->commands = (uint8_t *)malloc((size_t)len);
  if (state->commands == NULL) {
    free(state);
    return (jint)NUX_STATUS_RUNTIME_ERROR;
  }
  (*env)->GetByteArrayRegion(env, commands, 0, len, (jbyte *)state->commands);
  if (clear_jni_exception(env)) {
    free(state->commands);
    free(state);
    return (jint)NUX_STATUS_RUNTIME_ERROR;
  }
  state->len = (size_t)len;
  state->applied = false;

  struct NuxPlayerDriver driver;
  memset(&driver, 0, sizeof(driver));
  driver.struct_size = (uint32_t)sizeof(driver);
  driver.context = state;
  driver.drive = oneshot_scene_commands_drive;
  driver.release = oneshot_scene_commands_release;

  NuxStatus status = nux_player_driver_set(
      (struct NuxPlayer *)from_handle(player), &driver);
  if (status != NUX_STATUS_OK) {
    oneshot_scene_commands_release(state);
  }
  return (jint)status;
#else
  (void)env;
  (void)player;
  (void)commands;
  return (jint)NUX_STATUS_NOT_FOUND;
#endif
}
