#ifndef NUX_MACHINE_ABI_H
#define NUX_MACHINE_ABI_H

// C ABI declarations synced 1-to-1 with `tools/nuxie-editor/crates/nux-machine-capi/include/nux_machine.h`
// and the Stage 8 `nux_capi` extensions (`nux_player_driver_set`, `nux_scene_writer_*`,
// `nux_player_step_result_press`, `nux_player_step_result_swipe`, `nux_file_new_empty*`).
//
// Resolved dynamically via `dlsym` / `dlopen` inside `nux_machine_jni.c` and
// `nuxie_runtime_android.c` so `libnuxie_runtime_android.so` builds and links cleanly.

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct NuxMachinePlan NuxMachinePlan;
typedef struct NuxMachineSession NuxMachineSession;
typedef struct NuxMachineStr {
  const uint8_t *ptr;
  size_t len;
} NuxMachineStr;
typedef struct NuxMachineCallId {
  uint64_t record;
  uint32_t generation;
  uint64_t counter;
} NuxMachineCallId;
typedef struct NuxMachineValue {
  uint32_t kind;
  bool boolean;
  double number;
  NuxMachineStr text;
} NuxMachineValue;
typedef struct NuxMachineArgument {
  NuxMachineStr name;
  uint32_t kind;
  bool boolean;
  double number;
  int64_t milliseconds;
  NuxMachineStr text;
  size_t children;
} NuxMachineArgument;
typedef struct NuxMachineNamedValue {
  NuxMachineStr name;
  NuxMachineValue value;
} NuxMachineNamedValue;
typedef struct NuxMachineFailure {
  uint32_t code;
  NuxMachineStr reason;
  NuxMachineStr message;
} NuxMachineFailure;
typedef struct NuxMachineBytes {
  const uint8_t *data;
  size_t len;
} NuxMachineBytes;
typedef struct NuxMachineScenePathSegment {
  uint32_t artboard_global_id;
  size_t local_id;
} NuxMachineScenePathSegment;
typedef struct NuxMachineSceneRowKey {
  uint32_t artboard_global_id;
  size_t host_local_id;
  NuxMachineBytes key;
} NuxMachineSceneRowKey;
typedef struct NuxMachineSceneObject {
  uint32_t struct_size;
  size_t local_id;
  const NuxMachineScenePathSegment *path;
  size_t path_len;
  const NuxMachineSceneRowKey *row_keys;
  size_t row_key_count;
  uint64_t created_id;
  uint32_t object_kind;
} NuxMachineSceneObject;
typedef struct NuxMachineSceneCommandObject {
  uint32_t kind;
  uint32_t reserved;
  uint64_t value;
} NuxMachineSceneCommandObject;
typedef struct NuxMachineSceneCommandOutcome {
  uint32_t struct_size;
  uint32_t refusal;
  uint32_t problem;
  bool has_command_index;
  size_t command_index;
  bool has_byte_offset;
  size_t byte_offset;
  NuxMachineStr reason;
  uint64_t revision;
  bool rebuilt;
  const uint64_t *created;
  size_t created_count;
  const NuxMachineSceneCommandObject *dropped;
  size_t dropped_count;
  const NuxMachineSceneCommandObject *moved;
  size_t moved_count;
  const uint64_t *played;
  size_t played_count;
  const uint64_t *ended;
  size_t ended_count;
} NuxMachineSceneCommandOutcome;
typedef struct NuxMachineSceneWriterCalls {
  uint32_t (*set_number)(void *writer, const NuxMachineSceneObject *object, uint16_t property_key,
                         float value, bool *out_changed);
  uint32_t (*set_unsigned)(void *writer, const NuxMachineSceneObject *object,
                           uint16_t property_key, uint32_t value, bool *out_changed);
  uint32_t (*set_bool)(void *writer, const NuxMachineSceneObject *object, uint16_t property_key,
                       bool value, bool *out_changed);
  uint32_t (*set_color)(void *writer, const NuxMachineSceneObject *object, uint16_t property_key,
                        uint32_t value, bool *out_changed);
  uint32_t (*set_text)(void *writer, const NuxMachineSceneObject *object, uint16_t property_key,
                       NuxMachineStr value, bool *out_changed);
  uint32_t (*reset)(void *writer, const NuxMachineSceneObject *object, bool *out_changed);
  uint32_t (*mount_row)(void *writer, const NuxMachineSceneObject *list, NuxMachineBytes key,
                        bool *out_changed);
  uint32_t (*remove_row)(void *writer, const NuxMachineSceneObject *list, NuxMachineBytes key,
                         bool *out_changed);
  uint32_t (*move_row)(void *writer, const NuxMachineSceneObject *list, NuxMachineBytes key,
                       size_t place, bool *out_changed);
  uint32_t (*mount_row_from)(void *writer, const NuxMachineSceneObject *list, NuxMachineBytes key,
                             uint32_t artboard, bool *out_changed);
  uint32_t (*set_row_input_number)(void *writer, const NuxMachineSceneObject *list,
                                   NuxMachineBytes key, NuxMachineStr input, float value,
                                   bool *out_changed);
  uint32_t (*apply_commands)(void *writer, const NuxMachineSceneObject *target,
                             const uint8_t *commands, size_t commands_len,
                             NuxMachineSceneCommandOutcome *out_outcome);
} NuxMachineSceneWriterCalls;
typedef struct NuxMachinePlayerDriver {
  uint32_t struct_size;
  void *context;
  uint32_t (*drive)(void *context, const void *round, void *writer);
  void (*release)(void *context);
} NuxMachinePlayerDriver;
enum {
  NUX_MACHINE_TEXT_STYLE_LARGE_TITLE = 0,
  NUX_MACHINE_TEXT_STYLE_TITLE1 = 1,
  NUX_MACHINE_TEXT_STYLE_TITLE2 = 2,
  NUX_MACHINE_TEXT_STYLE_TITLE3 = 3,
  NUX_MACHINE_TEXT_STYLE_HEADLINE = 4,
  NUX_MACHINE_TEXT_STYLE_BODY = 5,
  NUX_MACHINE_TEXT_STYLE_CALLOUT = 6,
  NUX_MACHINE_TEXT_STYLE_SUBHEADLINE = 7,
  NUX_MACHINE_TEXT_STYLE_FOOTNOTE = 8,
  NUX_MACHINE_TEXT_STYLE_CAPTION1 = 9,
  NUX_MACHINE_TEXT_STYLE_CAPTION2 = 10,
  NUX_MACHINE_TEXT_STYLE_COUNT = 11,
};
typedef struct NuxMachineEnvironment {
  uint32_t struct_size;
  bool dark;
  bool platform_controls;
  double text_size;
  double style_sizes[NUX_MACHINE_TEXT_STYLE_COUNT];
  double style_weights[NUX_MACHINE_TEXT_STYLE_COUNT];
  bool reduce_motion;
  NuxMachineStr locale;
  NuxMachineStr platform;
  bool supports_haptics;
} NuxMachineEnvironment;
typedef struct NuxMachinePlace {
  uint32_t struct_size;
  double inset_top;
  double inset_right;
  double inset_bottom;
  double inset_left;
  double width;
  double height;
  double keyboard_inset_height;
} NuxMachinePlace;
enum {
  NUX_MACHINE_OK = 0,
  NUX_MACHINE_NULL_ARGUMENT = 1,
  NUX_MACHINE_NOT_A_SESSION = 2,
  NUX_MACHINE_BUSY = 3,
  NUX_MACHINE_PANICKED = 4,
  NUX_MACHINE_NOT_UTF8 = 5,
  NUX_MACHINE_REFUSED = 6,
  NUX_MACHINE_DECLINED = 7,
  NUX_MACHINE_ENDED = 8,
  NUX_MACHINE_FAULTED = 9,
  NUX_MACHINE_NO_RECORD = 10,
  NUX_MACHINE_UNKNOWN_EVENT = 11,
  NUX_MACHINE_UNKNOWN_INSTANCE = 12,
  NUX_MACHINE_UNKNOWN_CALL = 15,
  NUX_MACHINE_UNKNOWN_SLOT = 18,
  NUX_MACHINE_VALUE_NOT_CARRIED = 19,
  NUX_MACHINE_OUT_OF_RANGE = 20,
  NUX_MACHINE_WRONG_KIND = 21,
  NUX_MACHINE_NO_ARTBOARD = 24,
  NUX_MACHINE_REPLY_DOES_NOT_FIT = 25,
  NUX_MACHINE_ENVIRONMENT_DOES_NOT_FIT = 26,
  NUX_MACHINE_PLACE_DOES_NOT_FIT = 27,
  NUX_MACHINE_HOST_FAULT_DOES_NOT_FIT = 29,
  NUX_MACHINE_CONTROL_DOES_NOT_FIT = 30,
  NUX_MACHINE_NOT_AN_ISLAND = 31,
  NUX_MACHINE_ISLAND_DOES_NOT_FIT = 32,
  NUX_MACHINE_IN_A_PAGE = 33,
  NUX_MACHINE_ROW_STEP_DOES_NOT_FIT = 34,
  NUX_MACHINE_CLOCK_DOES_NOT_FIT = 35,
  NUX_MACHINE_BYTES_REFUSED = 36,
  NUX_MACHINE_NOT_NEW = 38,
  NUX_MACHINE_DISK_REFUSED = 39,
  NUX_MACHINE_SIGNATURE_INVALID = 40,
  NUX_MACHINE_KEY_INVALID = 41,
  NUX_MACHINE_SERVER_UNAVAILABLE = 42,
  NUX_MACHINE_UNKNOWN_RESOURCE = 43,
  NUX_MACHINE_RESOURCE_DOES_NOT_FIT = 44,
  NUX_MACHINE_NOT_A_PLAN = 45,
};
enum {
  NUX_MACHINE_ROW_PRESENT = 1,
  NUX_MACHINE_ROW_POP = 2,
  NUX_MACHINE_ROW_DISMISS = 3,
  NUX_MACHINE_ROW_CALL = 5,
  NUX_MACHINE_ROW_WAKE_AT = 6,
  NUX_MACHINE_ROW_END = 7,
  NUX_MACHINE_ROW_NOTE = 8,
  NUX_MACHINE_ROW_HAND_OVER = 9,
  NUX_MACHINE_ROW_SAVE = 10,
  NUX_MACHINE_ROW_OPEN_WEB_SURFACE = 11,
  NUX_MACHINE_ROW_HAPTIC = 12,
};
enum {
  NUX_MACHINE_ENTRY_SURFACE_CLIENT = 0,
  NUX_MACHINE_ENTRY_SURFACE_SERVER = 1,
  NUX_MACHINE_ENTRY_SURFACE_WEB = 2,
};
enum {
  NUX_MACHINE_WEB_RETURN_PUSH = 0,
  NUX_MACHINE_WEB_RETURN_REPLACE = 1,
  NUX_MACHINE_WEB_RETURN_GO = 2,
};
enum {
  NUX_MACHINE_PRESENTATION_PUSH = 0,
  NUX_MACHINE_PRESENTATION_SHEET = 1,
  NUX_MACHINE_PRESENTATION_COVER = 2,
  NUX_MACHINE_PRESENTATION_FADE = 3,
  NUX_MACHINE_PRESENTATION_NONE = 4,
  NUX_MACHINE_PRESENTATION_CUSTOM = 5,
};
enum {
  NUX_MACHINE_DETENT_MEDIUM = 0,
  NUX_MACHINE_DETENT_LARGE = 1,
  NUX_MACHINE_DETENT_POINTS = 2,
  NUX_MACHINE_DETENT_PERCENT = 3,
  NUX_MACHINE_DETENT_FIT_CONTENT = 4,
};
enum {
  NUX_MACHINE_SWIPE_UNSAID = 0,
  NUX_MACHINE_SWIPE_NONE = 1,
  NUX_MACHINE_SWIPE_CONTROL = 2,
};
enum {
  NUX_MACHINE_PLACE_CLIENT = 0,
  NUX_MACHINE_PLACE_SERVER = 1,
};
enum {
  NUX_MACHINE_END_FINISHED = 0,
  NUX_MACHINE_END_EXITED = 1,
  NUX_MACHINE_END_FAULT = 2,
};
enum {
  NUX_MACHINE_NOTE_STARTED = 0,
  NUX_MACHINE_NOTE_SHOWN = 1,
  NUX_MACHINE_NOTE_ENDED = 2,
};
enum {
  NUX_MACHINE_VALUE_BOOLEAN = 1,
  NUX_MACHINE_VALUE_NUMBER = 2,
  NUX_MACHINE_VALUE_TEXT = 3,
  NUX_MACHINE_VALUE_ENUM = 4,
  NUX_MACHINE_VALUE_NONE = 5,
  NUX_MACHINE_VALUE_DURATION = 6,
  NUX_MACHINE_VALUE_MOMENT = 7,
  NUX_MACHINE_VALUE_SHAPE = 8,
  NUX_MACHINE_VALUE_LIST = 9,
};
enum {
  NUX_MACHINE_ASSET_PICTURE = 1,
  NUX_MACHINE_ASSET_FONT = 2,
  NUX_MACHINE_ASSET_PLATFORM_FONT = 4,
  NUX_MACHINE_ASSET_PLATFORM_FONT_ITALIC = 5,
  NUX_MACHINE_ASSET_VIDEO = 6,
  NUX_MACHINE_ASSET_SCRIPT = 7,
  NUX_MACHINE_ASSET_SHADER = 8,
  NUX_MACHINE_ASSET_MODEL3D = 9,
  NUX_MACHINE_ASSET_AUDIO = 10,
};
enum {
  NUX_MACHINE_FAILURE_OFFLINE = 0,
  NUX_MACHINE_FAILURE_TIMEOUT = 1,
  NUX_MACHINE_FAILURE_REFUSED = 2,
  NUX_MACHINE_FAILURE_SHAPE = 3,
  NUX_MACHINE_FAILURE_ERROR = 4,
};
enum {
  NUX_MACHINE_HOST_FAULT_FIRST_FRAME_DEADLINE = 0,
  NUX_MACHINE_HOST_FAULT_ENGINE_DEADLINE = 1,
};
uint32_t nux_machine_plan_open(const uint8_t *plan, size_t plan_len,
                               NuxMachinePlan **out_plan, uint64_t *out_plan_name,
                               uint8_t *refusals, size_t refusals_capacity,
                               size_t *out_refusals_len);
uint32_t nux_machine_plan_free(NuxMachinePlan *plan);
uint32_t nux_machine_plan_start_count(const NuxMachinePlan *plan, size_t *out_count);
uint32_t nux_machine_plan_start_event(const NuxMachinePlan *plan, size_t index,
                                      NuxMachineStr *out_event, uint32_t *out_place);
uint32_t nux_machine_plan_start_entry_requires_server_answers(const NuxMachinePlan *plan,
                                                              size_t start_index,
                                                              bool *out_requires);
uint32_t nux_machine_session_open(const uint8_t *plan, size_t plan_len,
                                  NuxMachineSession **out_session,
                                  uint64_t *out_plan_name, uint8_t *refusals,
                                  size_t refusals_capacity, size_t *out_refusals_len);
uint32_t nux_machine_session_open_plan(const NuxMachinePlan *plan,
                                       NuxMachineSession **out_session,
                                       uint64_t *out_plan_name, uint8_t *refusals,
                                       size_t refusals_capacity, size_t *out_refusals_len);
uint32_t nux_machine_session_open_standalone(const uint8_t *plan, size_t plan_len,
                                             NuxMachineSession **out_session,
                                             uint64_t *out_plan_name, uint8_t *refusals,
                                             size_t refusals_capacity, size_t *out_refusals_len);
uint32_t nux_machine_session_open_plan_standalone(const NuxMachinePlan *plan,
                                                  NuxMachineSession **out_session,
                                                  uint64_t *out_plan_name, uint8_t *refusals,
                                                  size_t refusals_capacity,
                                                  size_t *out_refusals_len);
uint32_t nux_machine_take_round_refusal(NuxMachineSession *session, uint32_t *out_status);
uint32_t nux_machine_session_free(NuxMachineSession *session);
uint32_t nux_machine_start_count(const NuxMachineSession *session, size_t *out_count);
uint32_t nux_machine_start_event(const NuxMachineSession *session, size_t index,
                                 NuxMachineStr *out_event, uint32_t *out_place);
uint32_t nux_machine_start_entry_client_reads(const NuxMachineSession *session, size_t start_index,
                                                 uint32_t *out_read_ids, size_t capacity, size_t *out_count);
uint32_t nux_machine_start_entry_surface(const NuxMachineSession *session, size_t start_index,
                                         uint32_t *out_surface);
uint32_t nux_machine_start_entry_requires_server_answers(const NuxMachineSession *session,
                                                         size_t start_index,
                                                         bool *out_requires);
uint32_t nux_machine_start_entry_server_reads_ready(const NuxMachineSession *session,
                                                    size_t start_index,
                                                    bool *out_ready);
uint32_t nux_machine_start(NuxMachineSession *session, NuxMachineStr event, int64_t now,
                           NuxMachineStr *out_declined);
uint32_t nux_machine_resume(NuxMachineSession *session, int64_t now, bool *out_resumed);
uint32_t nux_machine_start_with(NuxMachineSession *session, NuxMachineStr event,
                                const NuxMachineNamedValue *values, size_t value_count,
                                int64_t now, NuxMachineStr *out_declined,
                                NuxMachineStr *out_dropped);
enum {
  NUX_MACHINE_DECLINED_NOT_ITS_TRIGGER = 1,
  NUX_MACHINE_DECLINED_OTHER_SIDE = 2,
  NUX_MACHINE_DECLINED_IF = 3,
  NUX_MACHINE_DECLINED_ONCE = 4,
  NUX_MACHINE_DECLINED_TOO_SOON = 5,
  NUX_MACHINE_DECLINED_OPEN = 6,
  NUX_MACHINE_DECLINED_NOT_HERE = 7,
  NUX_MACHINE_DECLINED_NOT_CLEAR = 8,
  NUX_MACHINE_DECLINED_REST = 9,
  NUX_MACHINE_DECLINED_UNSTARTED = 10,
  NUX_MACHINE_DECLINED_WRONG = 64,
  NUX_MACHINE_DECLINED_FIELDS = 64,
  NUX_MACHINE_DECLINED_IF_TRIPS = 65,
  NUX_MACHINE_DECLINED_COUNTS = 66,
  NUX_MACHINE_DECLINED_UNMADE = 67,
  NUX_MACHINE_DECLINED_KNOWN = 68,
  NUX_MACHINE_DECLINED_FULL = 69,
};
uint32_t nux_machine_declined_reason(const NuxMachineSession *session, uint32_t *out_reason);
uint32_t nux_machine_closed(NuxMachineSession *session, uint64_t instance, int64_t now);
uint32_t nux_machine_host_fault(NuxMachineSession *session, uint32_t code);
uint32_t nux_machine_reply(NuxMachineSession *session, NuxMachineCallId call,
                           const NuxMachineValue *fields, size_t field_count,
                           const NuxMachineFailure *failure, int64_t now);
uint32_t nux_machine_wake(NuxMachineSession *session, int64_t now);
uint32_t nux_machine_presence(NuxMachineSession *session, bool here, int64_t now);
uint32_t nux_machine_clear(NuxMachineSession *session, bool clear, int64_t now);
uint32_t nux_machine_online(NuxMachineSession *session, bool online, int64_t now);
uint32_t nux_machine_resource_count(const NuxMachineSession *session, size_t *out_count);
uint32_t nux_machine_resource_info(const NuxMachineSession *session, size_t index,
                                   NuxMachineStr *out_name, uint32_t *out_value_kind,
                                   bool *out_optional, uint32_t *out_place,
                                   bool *out_host_settable);
uint32_t nux_machine_set_resource(NuxMachineSession *session, NuxMachineStr name,
                                  NuxMachineValue value, int64_t now);
uint32_t nux_machine_set_resource_json(NuxMachineSession *session, NuxMachineStr name,
                                       NuxMachineStr json, int64_t now);
typedef struct NuxMachineClock {
  uint32_t struct_size;
  void *context;
  bool (*next_time_of_day)(void *context, int64_t after, uint32_t hour, uint32_t minute,
                           int64_t *out_at);
} NuxMachineClock;
uint32_t nux_machine_clock(NuxMachineSession *session, const NuxMachineClock *clock, int64_t now);
uint32_t nux_machine_environment(NuxMachineSession *session,
                                 const NuxMachineEnvironment *environment, int64_t now);
uint32_t nux_machine_place(NuxMachineSession *session, uint64_t instance,
                           const NuxMachinePlace *place, int64_t now);
uint32_t nux_machine_disk(NuxMachineSession *session, const uint8_t **out_bytes, size_t *out_len);
uint32_t nux_machine_restore(NuxMachineSession *session, const uint8_t *bytes, size_t len);
uint32_t nux_machine_reached(NuxMachineSession *session);
uint32_t nux_machine_say(NuxMachineSession *session);
uint32_t nux_machine_report_count(const NuxMachineSession *session, size_t *out_count);
enum {
  NUX_MACHINE_SAID_WORD = 1,
  NUX_MACHINE_SAID_TOLD = 2,
  NUX_MACHINE_SAID_START = 3,
  NUX_MACHINE_SAID_OPENED = 4,
  NUX_MACHINE_SAID_SAVED = 5,
  NUX_MACHINE_SAID_NOTE = 6,
  NUX_MACHINE_SAID_SEND = 7,
  NUX_MACHINE_SAID_ENDING = 8,
};
uint32_t nux_machine_report(NuxMachineSession *session, size_t index, uint64_t *out_number,
                            const uint8_t **out_bytes, size_t *out_len);
uint32_t nux_machine_report_said(NuxMachineSession *session, size_t index, uint64_t *out_number,
                                 uint32_t *out_kind, const uint8_t **out_bytes, size_t *out_len);
uint32_t nux_machine_held_copy(const NuxMachineSession *session, bool *out_has_copy,
                               uint64_t *out_record, uint32_t *out_generation,
                               bool *out_has_entry, uint32_t *out_entry);
uint32_t nux_machine_taken(NuxMachineSession *session, const uint8_t *bytes, size_t len);
uint32_t nux_machine_taken_number(NuxMachineSession *session, uint64_t taken_number);
uint32_t nux_machine_track_count(const NuxMachineSession *session, size_t *out_count);
uint32_t nux_machine_track(NuxMachineSession *session, size_t index, uint64_t *out_record,
                           uint32_t *out_generation, uint64_t *out_counter, int64_t *out_at,
                           NuxMachineStr *out_name, NuxMachineStr *out_props);
uint32_t nux_machine_ask_if_current(NuxMachineSession *session, bool *out_asks,
                                    const uint8_t **out_bytes, size_t *out_len);
uint32_t nux_machine_answer(NuxMachineSession *session, const uint8_t *bytes, size_t len);
uint32_t nux_machine_call_ask_count(const NuxMachineSession *session, size_t *out_count);
uint32_t nux_machine_call_ask(NuxMachineSession *session, size_t index, NuxMachineCallId *out_call,
                              const uint8_t **out_bytes, size_t *out_len);
uint32_t nux_machine_call_arrival(NuxMachineSession *session, NuxMachineCallId call,
                                  const uint8_t **out_bytes, size_t *out_len);
uint32_t nux_machine_call_arrival_json(NuxMachineSession *session, NuxMachineCallId call,
                                       NuxMachineStr *out_send, NuxMachineStr *out_arguments);
enum {
  NUX_MACHINE_ASKED_REPLIED = 0,
  NUX_MACHINE_ASKED_WAITS = 1,
  NUX_MACHINE_ASKED_OFFLINE = 2,
};
uint32_t nux_machine_asked(NuxMachineSession *session, NuxMachineCallId call, const uint8_t *bytes,
                           size_t len, int64_t now, uint32_t *out_answered);
uint32_t nux_machine_copy(NuxMachineSession *session, const uint8_t *bytes, size_t len, int64_t now);
uint32_t nux_machine_effect_count(const NuxMachineSession *session, size_t *out_count);
uint32_t nux_machine_effect_kind(const NuxMachineSession *session, size_t index, uint32_t *out_kind);
uint32_t nux_machine_effect_present(const NuxMachineSession *session, size_t index,
                                    NuxMachineStr *out_route, uint64_t *out_instance,
                                    uint32_t *out_presentation);
uint32_t nux_machine_effect_pop(const NuxMachineSession *session, size_t index, uint64_t *out_instance);
uint32_t nux_machine_effect_dismiss(const NuxMachineSession *session, size_t index,
                                    bool *out_has_reason, NuxMachineStr *out_reason);
uint32_t nux_machine_effect_call(const NuxMachineSession *session, size_t index,
                                 NuxMachineCallId *out_id, NuxMachineStr *out_extern_name,
                                 bool *out_awaited, uint32_t *out_place);
uint32_t nux_machine_row_call_library(const NuxMachineSession *session, size_t index,
                                      NuxMachineStr *out_library);
uint32_t nux_machine_effect_call_argument_count(const NuxMachineSession *session, size_t index,
                                                size_t *out_count);
uint32_t nux_machine_effect_call_argument(const NuxMachineSession *session, size_t index,
                                          size_t node, NuxMachineArgument *out_argument);
uint32_t nux_machine_effect_save_value_count(const NuxMachineSession *session, size_t index,
                                             size_t *out_count);
uint32_t nux_machine_effect_save_value(const NuxMachineSession *session, size_t index, size_t node,
                                       NuxMachineArgument *out_value);
uint32_t nux_machine_effect_open_web_surface_route(const NuxMachineSession *session, size_t index,
                                                   NuxMachineStr *out_route);
uint32_t nux_machine_effect_open_web_surface_query(const NuxMachineSession *session, size_t index,
                                                   NuxMachineStr *out_query);
uint32_t nux_machine_effect_open_web_surface_param_count(const NuxMachineSession *session,
                                                         size_t index, size_t *out_count);
uint32_t nux_machine_effect_open_web_surface_param(const NuxMachineSession *session, size_t index,
                                                   size_t param_index, NuxMachineStr *out_name,
                                                   NuxMachineStr *out_value);
uint32_t nux_machine_effect_open_web_surface_state_count(const NuxMachineSession *session,
                                                         size_t index, size_t *out_count);
uint32_t nux_machine_effect_open_web_surface_state_value(const NuxMachineSession *session,
                                                         size_t index, size_t node,
                                                         NuxMachineArgument *out_value);
uint32_t nux_machine_web_surface_resume(NuxMachineSession *session, NuxMachineStr route,
                                        const NuxMachineStr *params, size_t param_count,
                                        NuxMachineStr state_json, uint32_t mode, int64_t now);
uint32_t nux_machine_web_surface_cancel(NuxMachineSession *session, int64_t now);
uint32_t nux_machine_effect_wake_at(const NuxMachineSession *session, size_t index,
                                    bool *out_has_moment, int64_t *out_moment);
uint32_t nux_machine_effect_end(const NuxMachineSession *session, size_t index, uint32_t *out_reason,
                                bool *out_has_fault, NuxMachineStr *out_fault);
uint32_t nux_machine_effect_note(const NuxMachineSession *session, size_t index, uint32_t *out_kind);
uint32_t nux_machine_effect_haptic_preset(const NuxMachineSession *session, size_t index,
                                          NuxMachineStr *out_preset);
uint32_t nux_machine_effect_haptic_intensity(const NuxMachineSession *session, size_t index,
                                             float *out_intensity);
uint32_t nux_machine_record_open(const NuxMachineSession *session, bool *out_open);
uint32_t nux_machine_is_waiting_web_surface(const NuxMachineSession *session, bool *out_waiting);
uint32_t nux_machine_top_route(const NuxMachineSession *session, bool *out_has_route,
                               NuxMachineStr *out_route, uint64_t *out_instance);
uint32_t nux_machine_presented_count(const NuxMachineSession *session, size_t *out_count);
uint32_t nux_machine_presented(const NuxMachineSession *session, size_t index, uint64_t *out_journey,
                               uint64_t *out_instance, NuxMachineStr *out_route,
                               uint32_t *out_presentation);
uint32_t nux_machine_presented_detent_count(const NuxMachineSession *session, size_t index,
                                            size_t *out_count);
uint32_t nux_machine_presented_detent(const NuxMachineSession *session, size_t index, size_t nth,
                                      uint32_t *out_kind, double *out_value);
uint32_t nux_machine_presented_swipe(const NuxMachineSession *session, size_t index, uint32_t *out_kind,
                                     NuxMachineStr *out_control);
typedef enum NuxMachineGesture {
  NUX_MACHINE_GESTURE_DOWN = 0,
  NUX_MACHINE_GESTURE_BACK = 1,
} NuxMachineGesture;
typedef enum NuxMachineSwipeDoes {
  NUX_MACHINE_SWIPE_STAYS = 0,
  NUX_MACHINE_SWIPE_PRESSES = 1,
  NUX_MACHINE_SWIPE_CLOSES = 2,
} NuxMachineSwipeDoes;
uint32_t nux_machine_swipe_would(const NuxMachineSession *session, size_t index, uint32_t gesture,
                                 uint32_t *out_does);
uint32_t nux_machine_swipe(NuxMachineSession *session, size_t index, uint32_t gesture, int64_t now,
                           uint32_t *out_did);
uint32_t nux_machine_navigate_would(const NuxMachineSession *session, const uint8_t *address, size_t length,
                                    bool *out_takes);
uint32_t nux_machine_navigate(NuxMachineSession *session, const uint8_t *address, size_t length, int64_t now,
                              bool *out_taken);
uint32_t nux_machine_slot(const NuxMachineSession *session, NuxMachineStr name,
                          NuxMachineValue *out_value);
uint32_t nux_machine_scene_records(const NuxMachineSession *session, const uint8_t **out_bytes,
                                   size_t *out_len);
uint32_t nux_machine_scene_artboard(const NuxMachineSession *session, uint64_t journey,
                                    uint64_t instance, size_t *out_artboard);
typedef struct NuxMachineSystemBars {
  bool status_light_ink;
  bool status_visible;
  bool home_light_ink;
  bool home_auto_hide;
} NuxMachineSystemBars;
uint32_t nux_machine_scene_canvas(const NuxMachineSession *session, uint64_t journey,
                                  uint64_t instance, uint32_t *out_argb);
uint32_t nux_machine_scene_system_bars(const NuxMachineSession *session, uint64_t journey,
                                       uint64_t instance, NuxMachineSystemBars *out_bars);
uint32_t nux_machine_scene_asset_count(const NuxMachineSession *session, size_t *out_count);
uint32_t nux_machine_scene_asset(const NuxMachineSession *session, size_t position,
                                 uint32_t *out_kind, NuxMachineStr *out_path);
uint32_t nux_machine_scene_asset_dimensions(const NuxMachineSession *session, size_t position,
                                            uint32_t *out_width, uint32_t *out_height);
uint32_t nux_machine_scene_screen_assets(const NuxMachineSession *session, NuxMachineStr route,
                                         size_t *out_ordinals, size_t capacity,
                                         size_t *out_count);
uint32_t nux_machine_set_now(NuxMachineSession *session, int64_t now);
uint32_t nux_machine_scene_holds_writes(const NuxMachineSession *session, uint64_t journey,
                                        uint64_t instance, bool *out_holds);
uint32_t nux_machine_scene_driver(NuxMachineSession *session, uint64_t journey, uint64_t instance,
                                  const NuxMachineSceneWriterCalls *calls,
                                  NuxMachinePlayerDriver *out_driver);
uint32_t nux_machine_scene_native_page(const NuxMachineSession *session, uint64_t journey,
                                       uint64_t instance, uint64_t *out_instance);
uint32_t nux_machine_scene_row_key(const NuxMachineSession *session, uint64_t journey,
                                   uint64_t instance, uint8_t *out_key, size_t capacity,
                                   size_t *out_len);
uint32_t nux_machine_scene_page_list(const NuxMachineSession *session, NuxMachineStr *out_name);
enum {
  NUX_MACHINE_PHASE_IDLE = 0,
  NUX_MACHINE_PHASE_ENTERING = 1,
  NUX_MACHINE_PHASE_EXITING = 2,
};
enum {
  NUX_MACHINE_HALF_ENTERED = 1,
  NUX_MACHINE_HALF_EXITED = 2,
};
uint32_t nux_machine_scene_row_phase(NuxMachineSession *session, uint64_t journey, uint64_t instance,
                                     uint32_t phase, bool *out_held);
uint32_t nux_machine_scene_row_half(const NuxMachineSession *session, uint64_t journey,
                                    uint64_t instance, bool *out_done, uint32_t *out_half);
enum {
  NUX_MACHINE_ROW_STEP_CUT = 0,
  NUX_MACHINE_ROW_STEP_FADE = 1,
  NUX_MACHINE_ROW_STEP_MOVE = 2,
};
typedef struct NuxMachineRowStep {
  uint32_t struct_size;
  uint32_t style;
  uint64_t other;
  NuxMachineStr name;
  uint32_t length_ms;
  uint32_t entering_ms;
  uint32_t exiting_ms;
} NuxMachineRowStep;
uint32_t nux_machine_scene_row_step(const NuxMachineSession *session, uint64_t journey,
                                    uint64_t instance, NuxMachineRowStep *out);
uint32_t nux_machine_scene_row_begun(NuxMachineSession *session, uint64_t journey, uint64_t instance,
                                     int64_t now);
uint32_t nux_machine_scene_row_left(NuxMachineSession *session, uint64_t journey, uint64_t instance);
enum {
  NUX_MACHINE_ISLAND_CONTROL_INPUT = 0,
  NUX_MACHINE_ISLAND_CONTROL_BUTTON = 1,
  NUX_MACHINE_ISLAND_CONTROL_TOGGLE = 2,
  NUX_MACHINE_ISLAND_CONTROL_SLIDER = 3,
  NUX_MACHINE_ISLAND_CONTROL_SELECT = 4,
};
enum {
  NUX_MACHINE_CONTROL_CHANGE = 1,
  NUX_MACHINE_CONTROL_SUBMIT = 2,
  NUX_MACHINE_CONTROL_PRESS = 3,
  NUX_MACHINE_CONTROL_TOGGLE = 4,
  NUX_MACHINE_CONTROL_SLIDE = 5,
  NUX_MACHINE_CONTROL_SELECT = 6,
  NUX_MACHINE_CONTROL_BLUR = 7,
};
typedef struct NuxMachineIsland {
  uint32_t struct_size;
  NuxMachineSceneObject box;
  uint32_t field;
  uint32_t has_placeholder;
  uint32_t placeholder;
  uint32_t kind;
  uint64_t field_created_id;
  uint64_t placeholder_created_id;
  uint8_t control_kind;
  uint8_t _reserved_control_pad[7];
  bool autofocus;
  uint8_t autocomplete;
  uint8_t return_key;
} NuxMachineIsland;
typedef struct NuxMachineDrawnField {
  uint32_t struct_size;
  NuxMachineSceneObject box;
  uint32_t field;
  uint32_t has_placeholder;
  uint32_t placeholder;
  uint32_t kind;
  uint64_t field_created_id;
  uint64_t placeholder_created_id;
  bool autofocus;
  uint8_t autocomplete;
  uint8_t return_key;
} NuxMachineDrawnField;
typedef struct NuxMachineIslandState {
  uint32_t struct_size;
  uint8_t control_kind;
  bool disabled;
  bool checked;
  bool has_slider_step;
  double slider_value;
  double slider_min;
  double slider_max;
  double slider_step;
  const uint8_t *label;
  size_t label_len;
  const uint8_t *placeholder;
  size_t placeholder_len;
  const uint8_t *select_value;
  size_t select_value_len;
  size_t option_count;
  uint8_t focus_desired;
} NuxMachineIslandState;
typedef struct NuxMachineIslandOption {
  uint32_t struct_size;
  const uint8_t *value;
  size_t value_len;
  const uint8_t *label;
  size_t label_len;
  bool disabled;
} NuxMachineIslandOption;
uint32_t nux_machine_scene_island_count(const NuxMachineSession *session, uint64_t journey,
                                        uint64_t instance, size_t *out_count);
uint32_t nux_machine_scene_island(const NuxMachineSession *session, uint64_t journey,
                                  uint64_t instance, size_t index, NuxMachineIsland *out);
uint32_t nux_machine_scene_island_state(const NuxMachineSession *session, uint64_t journey,
                                        uint64_t instance, size_t index,
                                        NuxMachineIslandState *out_state);
uint32_t nux_machine_scene_island_option(const NuxMachineSession *session, uint64_t journey,
                                         uint64_t instance, size_t island_index,
                                         size_t option_index,
                                         NuxMachineIslandOption *out_option);
uint32_t nux_machine_scene_drawn_field_count(const NuxMachineSession *session,
                                             uint64_t journey, uint64_t instance,
                                             size_t *out_count);
uint32_t nux_machine_scene_drawn_field(const NuxMachineSession *session, uint64_t journey,
                                       uint64_t instance, size_t index,
                                       NuxMachineDrawnField *out);
uint32_t nux_machine_control(NuxMachineSession *session, uint64_t journey, uint64_t instance,
                             const NuxMachineSceneObject *field, uint32_t event,
                             const uint8_t *text, size_t text_len, int64_t now);
enum {
  NUX_MACHINE_SCENE_SWIPE_RIGHT = 0,
  NUX_MACHINE_SCENE_SWIPE_LEFT = 1,
  NUX_MACHINE_SCENE_SWIPE_DOWN = 2,
  NUX_MACHINE_SCENE_SWIPE_UP = 3,
};
uint32_t nux_machine_scene_swipe(NuxMachineSession *session, uint64_t journey, uint64_t instance,
                                 const NuxMachineSceneObject *object, uint32_t direction,
                                 int64_t now);
uint32_t nux_machine_scene_press(NuxMachineSession *session, uint64_t journey, uint64_t instance,
                                 const NuxMachineSceneObject *object, int64_t now);
uint32_t nux_machine_scene_slide(NuxMachineSession *session, uint64_t journey, uint64_t instance,
                                 const NuxMachineSceneObject *object, double normalized, int64_t now);
enum {
  NUX_MACHINE_VIDEO_EVENT_ENDED = 0,
  NUX_MACHINE_VIDEO_EVENT_PAUSE = 1,
  NUX_MACHINE_VIDEO_EVENT_PLAYING = 2,
  NUX_MACHINE_VIDEO_EVENT_TIMEUPDATE = 3,
  NUX_MACHINE_VIDEO_EVENT_DURATIONCHANGE = 4,
};
enum {
  NUX_MACHINE_VIDEO_ARMED_ENDED = 1,
  NUX_MACHINE_VIDEO_ARMED_PAUSE = 2,
  NUX_MACHINE_VIDEO_ARMED_PLAYING = 4,
  NUX_MACHINE_VIDEO_ARMED_TIMEUPDATE = 8,
  NUX_MACHINE_VIDEO_ARMED_DURATIONCHANGE = 16,
};
uint32_t nux_machine_scene_video_event(NuxMachineSession *session, uint64_t journey,
                                       uint64_t instance, const NuxMachineSceneObject *object,
                                       uint32_t event, double seconds, int64_t now);
uint32_t nux_machine_video_events_armed(const NuxMachineSession *session, uint64_t journey,
                                        uint64_t instance, const NuxMachineSceneObject *object,
                                        uint32_t *out_flags);
uint32_t nux_machine_presentation_begin_interactive(NuxMachineSession *session, uint64_t journey,
                                                    uint64_t instance, uint32_t gesture,
                                                    bool *out_started);
uint32_t nux_machine_presentation_scrub(NuxMachineSession *session, uint64_t journey,
                                        uint64_t instance, float progress);
uint32_t nux_machine_presentation_release(NuxMachineSession *session, uint64_t journey,
                                          uint64_t instance, bool commit, float velocity);
uint32_t nux_machine_presentation_force_settle_interactive(NuxMachineSession *session);
uint32_t nux_machine_presentation_begin_native_interactive(NuxMachineSession *session,
                                                           uint64_t journey, uint64_t instance);
uint32_t nux_machine_presentation_end_native_interactive(NuxMachineSession *session,
                                                         uint64_t journey, uint64_t instance);
uint32_t nux_machine_presentation_settled(NuxMachineSession *session, uint64_t journey,
                                          uint64_t instance, int64_t now);
typedef struct NuxMachinePinnedKey {
  NuxMachineStr key_id;
  uint8_t public_key[32];
} NuxMachinePinnedKey;
uint32_t nux_machine_verify_ed25519_strict(const uint8_t *message, size_t message_len,
                                              const uint8_t *signature, size_t signature_len,
                                              const uint8_t *public_key, size_t public_key_len);
uint32_t nux_machine_verify_manifest_signature(const uint8_t *manifest_bytes, size_t manifest_len,
                                                  const uint8_t *signature_json_bytes,
                                                  size_t signature_json_len,
                                                  const NuxMachinePinnedKey *pinned_keys,
                                                  size_t pinned_key_count,
                                                  size_t *out_matched_key_index);

// Local JNI bridge status when libnux_machine_capi or a required symbol is unavailable.
enum {
  NUX_MACHINE_JNI_UNAVAILABLE = 1000,
};

// Stage 8 nux_capi press/swipe/command-object extensions (layout-identical to nux_capi.generated.h).
enum {
  NUX_EXT_PLAYER_PRESS_TAP = 0,
  NUX_EXT_PLAYER_PRESS_CHANGE = 1,
  NUX_EXT_PLAYER_PRESS_SUBMIT = 2,
  NUX_EXT_PLAYER_PRESS_SLIDE = 4,
  NUX_EXT_PLAYER_PRESS_BLUR = 5,
  NUX_EXT_PLAYER_PRESS_DISMISS = 6,
};

enum {
  NUX_EXT_PLAYER_TEXT_EDIT_FOCUS = 1,
  NUX_EXT_PLAYER_TEXT_EDIT_BLUR = 2,
  NUX_EXT_PLAYER_TEXT_EDIT_SELECT = 3,
  NUX_EXT_PLAYER_TEXT_EDIT_REPLACE = 4,
  NUX_EXT_PLAYER_TEXT_EDIT_MARK = 5,
  NUX_EXT_PLAYER_TEXT_EDIT_COMMIT = 6,
  NUX_EXT_PLAYER_TEXT_EDIT_CANCEL = 7,
};

enum {
  NUX_EXT_SCENE_COMMAND_OBJECT_NONE = 0,
  NUX_EXT_SCENE_COMMAND_OBJECT_LOADED = 1,
  NUX_EXT_SCENE_COMMAND_OBJECT_ID = 2,
};

typedef struct NuxExtPlayerPress {
  uint32_t struct_size;
  uint32_t kind;
  NuxMachineSceneCommandObject object;
  bool has_text;
  NuxMachineStr text;
  const NuxMachineScenePathSegment *path;
  size_t path_len;
  const NuxMachineSceneRowKey *row_keys;
  size_t row_key_count;
  float value;
} NuxExtPlayerPress;

typedef struct NuxExtPlayerTextEdit {
  uint32_t struct_size;
  NuxMachineSceneObject target;
  uint32_t kind;
  uint32_t range_start;
  uint32_t range_end;
  uint32_t sel_start;
  uint32_t sel_end;
  const char *text_data;
  size_t text_len;
} NuxExtPlayerTextEdit;

typedef struct NuxExtTextInputState {
  uint32_t struct_size;
  uint64_t render_revision;
  uint32_t focused;
  uint32_t obscured;
  uint32_t utf16_length;
  uint32_t selection_start;
  uint32_t selection_end;
  uint32_t has_marked;
  uint32_t marked_start;
  uint32_t marked_end;
} NuxExtTextInputState;

typedef struct NuxExtTextInputRect {
  uint32_t struct_size;
  float min_x;
  float min_y;
  float max_x;
  float max_y;
  uint32_t writing_direction;
  uint32_t contains_start;
  uint32_t contains_end;
} NuxExtTextInputRect;

typedef struct NuxExtPlayerSwipe {
  uint32_t struct_size;
  uint32_t direction;
  NuxMachineSceneCommandObject object;
  const NuxMachineScenePathSegment *path;
  size_t path_len;
  const NuxMachineSceneRowKey *row_keys;
  size_t row_key_count;
} NuxExtPlayerSwipe;

#define NUX_EXT_PLAYER_PRESENTATION_DRAG_BEGIN 0u
#define NUX_EXT_PLAYER_PRESENTATION_DRAG_SCRUB 1u
#define NUX_EXT_PLAYER_PRESENTATION_DRAG_RELEASE 2u
#define NUX_EXT_PLAYER_PRESENTATION_DRAG_CANCEL 3u

typedef struct NuxExtPlayerPresentationDrag {
  uint32_t struct_size;
  uint32_t phase;
  NuxMachineSceneCommandObject object;
  float progress;
  float velocity;
  bool commit;
} NuxExtPlayerPresentationDrag;

typedef struct NuxExtIslandFrame {
  uint32_t struct_size;
  uint64_t render_revision;
  float world_transform[6];
  float frame_min_x;
  float frame_min_y;
  float frame_max_x;
  float frame_max_y;
  float content_min_x;
  float content_min_y;
  float content_max_x;
  float content_max_y;
  uint32_t visible;
  float opacity;
  uint32_t clip_first;
  uint32_t clip_count;
  uint32_t placeable;
  uint32_t covered_by_overlay;
} NuxExtIslandFrame;

typedef struct NuxExtIslandClip {
  uint32_t struct_size;
  float transform[6];
  uint32_t bounded_x;
  uint32_t bounded_y;
  float min_x;
  float min_y;
  float max_x;
  float max_y;
  float radii[8];
} NuxExtIslandClip;

typedef struct NuxExtTextFieldObjects {
  uint32_t struct_size;
  NuxMachineSceneObject field;
  uint32_t has_placeholder;
  NuxMachineSceneObject placeholder;
} NuxExtTextFieldObjects;

typedef struct NuxExtTextFieldLook {
  uint32_t struct_size;
  uint64_t render_revision;
  uint32_t font_asset;
  uint32_t font_from_host;
  float font_size;
  uint32_t has_weight;
  float weight;
  float letter_spacing;
  uint32_t color;
  uint32_t has_placeholder;
  uint32_t placeholder_color;
  uint32_t align;
  uint32_t obscured;
  uint32_t max_characters;
  uint32_t disabled;
  size_t value_length;
  size_t placeholder_length;
} NuxExtTextFieldLook;

#ifdef __cplusplus
}
#endif

#endif
