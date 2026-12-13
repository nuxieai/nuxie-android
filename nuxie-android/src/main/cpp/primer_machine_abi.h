#ifndef PRIMER_MACHINE_ABI_H
#define PRIMER_MACHINE_ABI_H

// Exact C ABI declarations matching `tools/nuxie-editor/crates/primer-machine-capi/include/primer_machine.h`
// and the Stage 8 `nux_capi` extensions (`nux_player_driver_set`, `nux_scene_writer_*`,
// `nux_player_step_result_press`, `nux_player_step_result_swipe`, `nux_file_new_empty*`).
//
// Resolved dynamically via `dlsym` / `dlopen` inside `primer_machine_jni.c` and
// `nuxie_runtime_android.c` so `libnuxie_runtime_android.so` builds and links cleanly
// against both the pinned `android-runtime-v1.2.0` prebuilt and newer Stage 8 runtimes.

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct PrimerMachineSession PrimerMachineSession;

typedef struct PrimerMachineStr {
  const uint8_t *ptr;
  size_t len;
} PrimerMachineStr;

typedef struct PrimerMachineCallId {
  uint64_t record;
  uint32_t generation;
  uint64_t counter;
} PrimerMachineCallId;

typedef struct PrimerMachineValue {
  uint32_t kind;
  bool boolean;
  double number;
  PrimerMachineStr text;
} PrimerMachineValue;

typedef struct PrimerMachineArgument {
  PrimerMachineStr name;
  uint32_t kind;
  bool boolean;
  double number;
  int64_t milliseconds;
  PrimerMachineStr text;
  size_t children;
} PrimerMachineArgument;

typedef struct PrimerMachineNamedValue {
  PrimerMachineStr name;
  PrimerMachineValue value;
} PrimerMachineNamedValue;

typedef struct PrimerMachineFailure {
  uint32_t code;
  PrimerMachineStr reason;
  PrimerMachineStr message;
} PrimerMachineFailure;

typedef struct PrimerMachineBytes {
  const uint8_t *data;
  size_t len;
} PrimerMachineBytes;

typedef struct PrimerMachineScenePathSegment {
  uint32_t artboard_global_id;
  size_t local_id;
} PrimerMachineScenePathSegment;

typedef struct PrimerMachineSceneRowKey {
  uint32_t artboard_global_id;
  size_t host_local_id;
  PrimerMachineBytes key;
} PrimerMachineSceneRowKey;

typedef struct PrimerMachineSceneObject {
  uint32_t struct_size;
  size_t local_id;
  const PrimerMachineScenePathSegment *path;
  size_t path_len;
  const PrimerMachineSceneRowKey *row_keys;
  size_t row_key_count;
  uint64_t created_id;
  uint32_t object_kind;
} PrimerMachineSceneObject;

typedef struct PrimerMachineSceneCommandObject {
  uint32_t kind;
  uint32_t reserved;
  uint64_t value;
} PrimerMachineSceneCommandObject;

typedef struct PrimerMachineSceneCommandOutcome {
  uint32_t struct_size;
  uint32_t refusal;
  uint32_t problem;
  bool has_command_index;
  size_t command_index;
  bool has_byte_offset;
  size_t byte_offset;
  PrimerMachineStr reason;
  uint64_t revision;
  bool rebuilt;
  const uint64_t *created;
  size_t created_count;
  const PrimerMachineSceneCommandObject *dropped;
  size_t dropped_count;
  const PrimerMachineSceneCommandObject *moved;
  size_t moved_count;
  const uint64_t *played;
  size_t played_count;
  const uint64_t *ended;
  size_t ended_count;
} PrimerMachineSceneCommandOutcome;

typedef struct PrimerMachineSceneWriterCalls {
  uint32_t (*set_number)(void *writer, const PrimerMachineSceneObject *object, uint16_t property_key,
                         float value, bool *out_changed);
  uint32_t (*set_unsigned)(void *writer, const PrimerMachineSceneObject *object,
                           uint16_t property_key, uint32_t value, bool *out_changed);
  uint32_t (*set_bool)(void *writer, const PrimerMachineSceneObject *object, uint16_t property_key,
                       bool value, bool *out_changed);
  uint32_t (*set_color)(void *writer, const PrimerMachineSceneObject *object, uint16_t property_key,
                        uint32_t value, bool *out_changed);
  uint32_t (*set_text)(void *writer, const PrimerMachineSceneObject *object, uint16_t property_key,
                       PrimerMachineStr value, bool *out_changed);
  uint32_t (*reset)(void *writer, const PrimerMachineSceneObject *object, bool *out_changed);
  uint32_t (*mount_row)(void *writer, const PrimerMachineSceneObject *list, PrimerMachineBytes key,
                        bool *out_changed);
  uint32_t (*remove_row)(void *writer, const PrimerMachineSceneObject *list, PrimerMachineBytes key,
                         bool *out_changed);
  uint32_t (*move_row)(void *writer, const PrimerMachineSceneObject *list, PrimerMachineBytes key,
                       size_t place, bool *out_changed);
  uint32_t (*mount_row_from)(void *writer, const PrimerMachineSceneObject *list, PrimerMachineBytes key,
                             uint32_t artboard, bool *out_changed);
  uint32_t (*set_row_input_number)(void *writer, const PrimerMachineSceneObject *list,
                                   PrimerMachineBytes key, PrimerMachineStr input, float value,
                                   bool *out_changed);
  uint32_t (*apply_commands)(void *writer, const PrimerMachineSceneObject *target,
                             const uint8_t *commands, size_t commands_len,
                             PrimerMachineSceneCommandOutcome *out_outcome);
} PrimerMachineSceneWriterCalls;

typedef struct PrimerMachinePlayerDriver {
  uint32_t struct_size;
  void *context;
  uint32_t (*drive)(void *context, const void *round, void *writer);
  void (*release)(void *context);
} PrimerMachinePlayerDriver;

enum {
  PRIMER_MACHINE_TEXT_STYLE_LARGE_TITLE = 0,
  PRIMER_MACHINE_TEXT_STYLE_TITLE1 = 1,
  PRIMER_MACHINE_TEXT_STYLE_TITLE2 = 2,
  PRIMER_MACHINE_TEXT_STYLE_TITLE3 = 3,
  PRIMER_MACHINE_TEXT_STYLE_HEADLINE = 4,
  PRIMER_MACHINE_TEXT_STYLE_BODY = 5,
  PRIMER_MACHINE_TEXT_STYLE_CALLOUT = 6,
  PRIMER_MACHINE_TEXT_STYLE_SUBHEADLINE = 7,
  PRIMER_MACHINE_TEXT_STYLE_FOOTNOTE = 8,
  PRIMER_MACHINE_TEXT_STYLE_CAPTION1 = 9,
  PRIMER_MACHINE_TEXT_STYLE_CAPTION2 = 10,
  PRIMER_MACHINE_TEXT_STYLE_COUNT = 11,
};

typedef struct PrimerMachineEnvironment {
  uint32_t struct_size;
  bool dark;
  bool platform_controls;
  double text_size;
  double style_sizes[PRIMER_MACHINE_TEXT_STYLE_COUNT];
  double style_weights[PRIMER_MACHINE_TEXT_STYLE_COUNT];
  bool reduce_motion;
  PrimerMachineStr locale;
  PrimerMachineStr platform;
} PrimerMachineEnvironment;

typedef struct PrimerMachinePlace {
  uint32_t struct_size;
  double inset_top;
  double inset_right;
  double inset_bottom;
  double inset_left;
  double width;
  double height;
} PrimerMachinePlace;

typedef struct PrimerMachineClock {
  uint32_t struct_size;
  void *context;
  bool (*next_time_of_day)(void *context, int64_t after, uint32_t hour, uint32_t minute,
                           int64_t *out_at);
} PrimerMachineClock;

typedef struct PrimerMachineRowStep {
  uint32_t struct_size;
  uint32_t style;
  uint64_t other;
  PrimerMachineStr name;
  uint32_t length_ms;
  uint32_t entering_ms;
  uint32_t exiting_ms;
} PrimerMachineRowStep;

typedef struct PrimerMachineIsland {
  uint32_t struct_size;
  PrimerMachineSceneObject box;
  uint32_t field;
  uint32_t has_placeholder;
  uint32_t placeholder;
  uint32_t kind;
  uint64_t field_created_id;
  uint64_t placeholder_created_id;
  uint8_t control_kind;
} PrimerMachineIsland;

typedef struct PrimerMachineDrawnField {
  uint32_t struct_size;
  PrimerMachineSceneObject box;
  uint32_t field;
  uint32_t has_placeholder;
  uint32_t placeholder;
  uint32_t kind;
  uint64_t field_created_id;
  uint64_t placeholder_created_id;
} PrimerMachineDrawnField;

typedef struct PrimerMachineIslandState {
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
} PrimerMachineIslandState;

typedef struct PrimerMachineIslandOption {
  uint32_t struct_size;
  const uint8_t *value;
  size_t value_len;
  const uint8_t *label;
  size_t label_len;
  bool disabled;
} PrimerMachineIslandOption;

// Statuses.
enum {
  PRIMER_MACHINE_OK = 0,
  PRIMER_MACHINE_NULL_ARGUMENT = 1,
  PRIMER_MACHINE_NOT_A_SESSION = 2,
  PRIMER_MACHINE_BUSY = 3,
  PRIMER_MACHINE_PANICKED = 4,
  PRIMER_MACHINE_NOT_UTF8 = 5,
  PRIMER_MACHINE_REFUSED = 6,
  PRIMER_MACHINE_DECLINED = 7,
  PRIMER_MACHINE_ENDED = 8,
  PRIMER_MACHINE_FAULTED = 9,
  PRIMER_MACHINE_NO_RECORD = 10,
  PRIMER_MACHINE_UNKNOWN_EVENT = 11,
  PRIMER_MACHINE_UNKNOWN_INSTANCE = 12,
  PRIMER_MACHINE_UNKNOWN_CALL = 15,
  PRIMER_MACHINE_UNKNOWN_SLOT = 18,
  PRIMER_MACHINE_VALUE_NOT_CARRIED = 19,
  PRIMER_MACHINE_OUT_OF_RANGE = 20,
  PRIMER_MACHINE_WRONG_KIND = 21,
  PRIMER_MACHINE_NO_ARTBOARD = 24,
  PRIMER_MACHINE_REPLY_DOES_NOT_FIT = 25,
  PRIMER_MACHINE_ENVIRONMENT_DOES_NOT_FIT = 26,
  PRIMER_MACHINE_PLACE_DOES_NOT_FIT = 27,
  PRIMER_MACHINE_HOST_FAULT_DOES_NOT_FIT = 29,
  PRIMER_MACHINE_CONTROL_DOES_NOT_FIT = 30,
  PRIMER_MACHINE_NOT_AN_ISLAND = 31,
  PRIMER_MACHINE_ISLAND_DOES_NOT_FIT = 32,
  PRIMER_MACHINE_IN_A_PAGE = 33,
  PRIMER_MACHINE_ROW_STEP_DOES_NOT_FIT = 34,
  PRIMER_MACHINE_CLOCK_DOES_NOT_FIT = 35,
  PRIMER_MACHINE_BYTES_REFUSED = 36,
  PRIMER_MACHINE_TOO_MUCH_UNSAID = 37,
  PRIMER_MACHINE_NOT_NEW = 38,
  PRIMER_MACHINE_DISK_REFUSED = 39,
  // Local JNI bridge status when libprimer_machine_capi or a required symbol is unavailable.
  PRIMER_MACHINE_JNI_UNAVAILABLE = 1000,
};

// Row kinds.
enum {
  PRIMER_MACHINE_ROW_PRESENT = 1,
  PRIMER_MACHINE_ROW_POP = 2,
  PRIMER_MACHINE_ROW_DISMISS = 3,
  PRIMER_MACHINE_ROW_CALL = 5,
  PRIMER_MACHINE_ROW_WAKE_AT = 6,
  PRIMER_MACHINE_ROW_END = 7,
  PRIMER_MACHINE_ROW_NOTE = 8,
  PRIMER_MACHINE_ROW_HAND_OVER = 9,
  PRIMER_MACHINE_ROW_SAVE = 10,
};

// Presentations.
enum {
  PRIMER_MACHINE_PRESENTATION_PUSH = 0,
  PRIMER_MACHINE_PRESENTATION_SHEET = 1,
  PRIMER_MACHINE_PRESENTATION_COVER = 2,
  PRIMER_MACHINE_PRESENTATION_FADE = 3,
  PRIMER_MACHINE_PRESENTATION_NONE = 4,
  PRIMER_MACHINE_PRESENTATION_MOVE = 5,
};

// Detents.
enum {
  PRIMER_MACHINE_DETENT_MEDIUM = 0,
  PRIMER_MACHINE_DETENT_LARGE = 1,
  PRIMER_MACHINE_DETENT_POINTS = 2,
  PRIMER_MACHINE_DETENT_PERCENT = 3,
  PRIMER_MACHINE_DETENT_FIT_CONTENT = 4,
};

// Swipe down policies.
enum {
  PRIMER_MACHINE_SWIPE_UNSAID = 0,
  PRIMER_MACHINE_SWIPE_NONE = 1,
  PRIMER_MACHINE_SWIPE_CONTROL = 2,
};

// Extern placement.
enum {
  PRIMER_MACHINE_PLACE_CLIENT = 0,
  PRIMER_MACHINE_PLACE_SERVER = 1,
};

// End reasons.
enum {
  PRIMER_MACHINE_END_FINISHED = 0,
  PRIMER_MACHINE_END_EXITED = 1,
  PRIMER_MACHINE_END_FAULT = 2,
};

// Note kinds.
enum {
  PRIMER_MACHINE_NOTE_STARTED = 0,
  PRIMER_MACHINE_NOTE_SHOWN = 1,
  PRIMER_MACHINE_NOTE_ENDED = 2,
};

// Value kinds.
enum {
  PRIMER_MACHINE_VALUE_BOOLEAN = 1,
  PRIMER_MACHINE_VALUE_NUMBER = 2,
  PRIMER_MACHINE_VALUE_TEXT = 3,
  PRIMER_MACHINE_VALUE_ENUM = 4,
  PRIMER_MACHINE_VALUE_NONE = 5,
  PRIMER_MACHINE_VALUE_DURATION = 6,
  PRIMER_MACHINE_VALUE_MOMENT = 7,
  PRIMER_MACHINE_VALUE_SHAPE = 8,
  PRIMER_MACHINE_VALUE_LIST = 9,
};

// Asset kinds.
enum {
  PRIMER_MACHINE_ASSET_PICTURE = 1,
  PRIMER_MACHINE_ASSET_FONT = 2,
  PRIMER_MACHINE_ASSET_PLATFORM_FONT = 4,
  PRIMER_MACHINE_ASSET_PLATFORM_FONT_ITALIC = 5,
  PRIMER_MACHINE_ASSET_VIDEO = 6,
  PRIMER_MACHINE_ASSET_SCRIPT = 7,
  PRIMER_MACHINE_ASSET_SHADER = 8,
  PRIMER_MACHINE_ASSET_MODEL3D = 9,
};

// Failure codes.
enum {
  PRIMER_MACHINE_FAILURE_OFFLINE = 0,
  PRIMER_MACHINE_FAILURE_TIMEOUT = 1,
  PRIMER_MACHINE_FAILURE_REFUSED = 2,
  PRIMER_MACHINE_FAILURE_SHAPE = 3,
  PRIMER_MACHINE_FAILURE_ERROR = 4,
};

// Host faults.
enum {
  PRIMER_MACHINE_HOST_FAULT_FIRST_FRAME_DEADLINE = 0,
  PRIMER_MACHINE_HOST_FAULT_ENGINE_DEADLINE = 1,
};

// Gestures.
enum {
  PRIMER_MACHINE_GESTURE_DOWN = 0,
  PRIMER_MACHINE_GESTURE_BACK = 1,
};

// Swipe results.
enum {
  PRIMER_MACHINE_SWIPE_STAYS = 0,
  PRIMER_MACHINE_SWIPE_PRESSES = 1,
  PRIMER_MACHINE_SWIPE_CLOSES = 2,
};

// Asked answers.
enum {
  PRIMER_MACHINE_ASKED_REPLIED = 0,
  PRIMER_MACHINE_ASKED_WAITS = 1,
  PRIMER_MACHINE_ASKED_OFFLINE = 2,
};

// Standalone `Said` item kinds returned by `nux_machine_report_said`.
enum {
  PRIMER_MACHINE_SAID_WORD = 1,
  PRIMER_MACHINE_SAID_TOLD = 2,
  PRIMER_MACHINE_SAID_START = 3,
  PRIMER_MACHINE_SAID_OPENED = 4,
  PRIMER_MACHINE_SAID_SAVED = 5,
  PRIMER_MACHINE_SAID_NOTE = 6,
  PRIMER_MACHINE_SAID_SEND = 7,
  PRIMER_MACHINE_SAID_ENDING = 8,
};

// Row phases & halves & step styles.
enum {
  PRIMER_MACHINE_PHASE_IDLE = 0,
  PRIMER_MACHINE_PHASE_ENTERING = 1,
  PRIMER_MACHINE_PHASE_EXITING = 2,
};

enum {
  PRIMER_MACHINE_HALF_ENTERED = 1,
  PRIMER_MACHINE_HALF_EXITED = 2,
};

enum {
  PRIMER_MACHINE_ROW_STEP_CUT = 0,
  PRIMER_MACHINE_ROW_STEP_FADE = 1,
  PRIMER_MACHINE_ROW_STEP_MOVE = 2,
};

// Platform island control kinds.
enum {
  PRIMER_MACHINE_ISLAND_CONTROL_INPUT = 0,
  PRIMER_MACHINE_ISLAND_CONTROL_BUTTON = 1,
  PRIMER_MACHINE_ISLAND_CONTROL_TOGGLE = 2,
  PRIMER_MACHINE_ISLAND_CONTROL_SLIDER = 3,
  PRIMER_MACHINE_ISLAND_CONTROL_SELECT = 4,
};

// Island control events.
enum {
  PRIMER_MACHINE_CONTROL_CHANGE = 1,
  PRIMER_MACHINE_CONTROL_SUBMIT = 2,
  PRIMER_MACHINE_CONTROL_PRESS = 3,
  PRIMER_MACHINE_CONTROL_TOGGLE = 4,
  PRIMER_MACHINE_CONTROL_SLIDE = 5,
  PRIMER_MACHINE_CONTROL_SELECT = 6,
};

// Scene swipe directions.
enum {
  PRIMER_MACHINE_SCENE_SWIPE_RIGHT = 0,
  PRIMER_MACHINE_SCENE_SWIPE_LEFT = 1,
  PRIMER_MACHINE_SCENE_SWIPE_DOWN = 2,
  PRIMER_MACHINE_SCENE_SWIPE_UP = 3,
};

// Stage 8 nux_capi press/swipe/command-object extensions (layout-identical to nux_capi.generated.h).
enum {
  NUX_EXT_PLAYER_PRESS_TAP = 0,
  NUX_EXT_PLAYER_PRESS_CHANGE = 1,
  NUX_EXT_PLAYER_PRESS_SUBMIT = 2,
  NUX_EXT_PLAYER_PRESS_SLIDE = 4,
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
  PrimerMachineSceneCommandObject object;
  bool has_text;
  PrimerMachineStr text;
  const PrimerMachineScenePathSegment *path;
  size_t path_len;
  const PrimerMachineSceneRowKey *row_keys;
  size_t row_key_count;
  float value;
} NuxExtPlayerPress;

typedef struct NuxExtPlayerTextEdit {
  uint32_t struct_size;
  PrimerMachineSceneObject target;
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
  PrimerMachineSceneCommandObject object;
  const PrimerMachineScenePathSegment *path;
  size_t path_len;
  const PrimerMachineSceneRowKey *row_keys;
  size_t row_key_count;
} NuxExtPlayerSwipe;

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
  PrimerMachineSceneObject field;
  uint32_t has_placeholder;
  PrimerMachineSceneObject placeholder;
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
