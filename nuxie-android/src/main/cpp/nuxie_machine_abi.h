#ifndef NUXIE_MACHINE_ABI_H
#define NUXIE_MACHINE_ABI_H

// Exact C ABI declarations matching `tools/nuxie-editor/crates/nux-machine-capi/include/nux_machine.h`
// and the Stage 8 `nux_capi` extensions (`nux_player_driver_set`, `nux_scene_writer_*`,
// `nux_player_step_result_press`, `nux_player_step_result_swipe`, `nux_file_new_empty*`).
//
// Resolved dynamically via `dlsym` / `dlopen` inside `nuxie_machine_jni.c` and
// `nuxie_runtime_android.c` so `libnuxie_runtime_android.so` builds and links cleanly
// against both the pinned `android-runtime-v1.2.0` prebuilt and newer Stage 8 runtimes.

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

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
} NuxMachineEnvironment;

typedef struct NuxMachinePlace {
  uint32_t struct_size;
  double inset_top;
  double inset_right;
  double inset_bottom;
  double inset_left;
  double width;
  double height;
} NuxMachinePlace;

typedef struct NuxMachineClock {
  uint32_t struct_size;
  void *context;
  bool (*next_time_of_day)(void *context, int64_t after, uint32_t hour, uint32_t minute,
                           int64_t *out_at);
} NuxMachineClock;

typedef struct NuxMachineRowStep {
  uint32_t struct_size;
  uint32_t style;
  uint64_t other;
  NuxMachineStr name;
  uint32_t length_ms;
  uint32_t entering_ms;
  uint32_t exiting_ms;
} NuxMachineRowStep;

typedef struct NuxMachineIsland {
  uint32_t struct_size;
  NuxMachineSceneObject box;
  uint32_t field;
  uint32_t has_placeholder;
  uint32_t placeholder;
  uint32_t kind;
  uint64_t field_created_id;
  uint64_t placeholder_created_id;
} NuxMachineIsland;

// Statuses.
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
  NUX_MACHINE_TOO_MUCH_UNSAID = 37,
  NUX_MACHINE_NOT_NEW = 38,
  NUX_MACHINE_DISK_REFUSED = 39,
  // Local JNI bridge status when libnux_machine_capi or a required symbol is unavailable.
  NUX_MACHINE_JNI_UNAVAILABLE = 1000,
};

// Row kinds.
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
};

// Presentations.
enum {
  NUX_MACHINE_PRESENTATION_PUSH = 0,
  NUX_MACHINE_PRESENTATION_SHEET = 1,
  NUX_MACHINE_PRESENTATION_COVER = 2,
  NUX_MACHINE_PRESENTATION_FADE = 3,
  NUX_MACHINE_PRESENTATION_NONE = 4,
  NUX_MACHINE_PRESENTATION_MOVE = 5,
};

// Detents.
enum {
  NUX_MACHINE_DETENT_MEDIUM = 0,
  NUX_MACHINE_DETENT_LARGE = 1,
  NUX_MACHINE_DETENT_POINTS = 2,
  NUX_MACHINE_DETENT_PERCENT = 3,
  NUX_MACHINE_DETENT_FIT_CONTENT = 4,
};

// Swipe down policies.
enum {
  NUX_MACHINE_SWIPE_UNSAID = 0,
  NUX_MACHINE_SWIPE_NONE = 1,
  NUX_MACHINE_SWIPE_CONTROL = 2,
};

// Extern placement.
enum {
  NUX_MACHINE_PLACE_CLIENT = 0,
  NUX_MACHINE_PLACE_SERVER = 1,
};

// End reasons.
enum {
  NUX_MACHINE_END_FINISHED = 0,
  NUX_MACHINE_END_EXITED = 1,
  NUX_MACHINE_END_FAULT = 2,
};

// Note kinds.
enum {
  NUX_MACHINE_NOTE_STARTED = 0,
  NUX_MACHINE_NOTE_SHOWN = 1,
  NUX_MACHINE_NOTE_ENDED = 2,
};

// Value kinds.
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

// Asset kinds.
enum {
  NUX_MACHINE_ASSET_PICTURE = 1,
  NUX_MACHINE_ASSET_FONT = 2,
  NUX_MACHINE_ASSET_PLATFORM_FONT = 4,
  NUX_MACHINE_ASSET_PLATFORM_FONT_ITALIC = 5,
  NUX_MACHINE_ASSET_VIDEO = 6,
  NUX_MACHINE_ASSET_SCRIPT = 7,
  NUX_MACHINE_ASSET_SHADER = 8,
};

// Failure codes.
enum {
  NUX_MACHINE_FAILURE_OFFLINE = 0,
  NUX_MACHINE_FAILURE_TIMEOUT = 1,
  NUX_MACHINE_FAILURE_REFUSED = 2,
  NUX_MACHINE_FAILURE_SHAPE = 3,
  NUX_MACHINE_FAILURE_ERROR = 4,
};

// Host faults.
enum {
  NUX_MACHINE_HOST_FAULT_FIRST_FRAME_DEADLINE = 0,
};

// Gestures.
enum {
  NUX_MACHINE_GESTURE_DOWN = 0,
  NUX_MACHINE_GESTURE_BACK = 1,
};

// Swipe results.
enum {
  NUX_MACHINE_SWIPE_STAYS = 0,
  NUX_MACHINE_SWIPE_PRESSES = 1,
  NUX_MACHINE_SWIPE_CLOSES = 2,
};

// Asked answers.
enum {
  NUX_MACHINE_ASKED_REPLIED = 0,
  NUX_MACHINE_ASKED_WAITS = 1,
  NUX_MACHINE_ASKED_OFFLINE = 2,
};

// Standalone `Said` item kinds returned by `nux_machine_report_said`.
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

// Row phases & halves & step styles.
enum {
  NUX_MACHINE_PHASE_IDLE = 0,
  NUX_MACHINE_PHASE_ENTERING = 1,
  NUX_MACHINE_PHASE_EXITING = 2,
};

enum {
  NUX_MACHINE_HALF_ENTERED = 1,
  NUX_MACHINE_HALF_EXITED = 2,
};

enum {
  NUX_MACHINE_ROW_STEP_CUT = 0,
  NUX_MACHINE_ROW_STEP_FADE = 1,
  NUX_MACHINE_ROW_STEP_MOVE = 2,
};

// Island control events.
enum {
  NUX_MACHINE_CONTROL_CHANGE = 1,
  NUX_MACHINE_CONTROL_SUBMIT = 2,
};

// Scene swipe directions.
enum {
  NUX_MACHINE_SCENE_SWIPE_RIGHT = 0,
  NUX_MACHINE_SCENE_SWIPE_LEFT = 1,
  NUX_MACHINE_SCENE_SWIPE_DOWN = 2,
  NUX_MACHINE_SCENE_SWIPE_UP = 3,
};

// Stage 8 nux_capi press/swipe/command-object extensions (layout-identical to nux_capi.generated.h).
enum {
  NUX_EXT_PLAYER_PRESS_TAP = 0,
  NUX_EXT_PLAYER_PRESS_CHANGE = 1,
  NUX_EXT_PLAYER_PRESS_SUBMIT = 2,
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
} NuxExtPlayerPress;

typedef struct NuxExtPlayerSwipe {
  uint32_t struct_size;
  uint32_t direction;
  NuxMachineSceneCommandObject object;
  const NuxMachineScenePathSegment *path;
  size_t path_len;
  const NuxMachineSceneRowKey *row_keys;
  size_t row_key_count;
} NuxExtPlayerSwipe;

#ifdef __cplusplus
}
#endif

#endif
