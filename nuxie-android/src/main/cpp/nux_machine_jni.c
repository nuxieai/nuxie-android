#include <dlfcn.h>
#include <jni.h>
#include <limits.h>
#include <pthread.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "nuxie_jni_attachment.h"
#include "nuxie_logging_policy.h"
#include "nux_machine_abi.h"

// Dynamically resolved function table for `libnux_machine_capi`.
typedef struct {
  uint32_t (*plan_open)(const uint8_t *plan, size_t plan_len, NuxMachinePlan **out_plan,
                        uint64_t *out_plan_name, uint8_t *refusals, size_t refusals_capacity,
                        size_t *out_refusals_len);
  uint32_t (*plan_free)(NuxMachinePlan *plan);
  uint32_t (*plan_start_count)(const NuxMachinePlan *plan, size_t *out_count);
  uint32_t (*plan_start_event)(const NuxMachinePlan *plan, size_t index, NuxMachineStr *out_event,
                               uint32_t *out_place);
  uint32_t (*plan_start_entry_requires_server_answers)(const NuxMachinePlan *plan,
                                                       size_t start_index, bool *out_requires);
  uint32_t (*session_open)(const uint8_t *plan, size_t plan_len, NuxMachineSession **out_session,
                           uint64_t *out_plan_name, uint8_t *refusals, size_t refusals_capacity,
                           size_t *out_refusals_len);
  uint32_t (*session_open_plan)(const NuxMachinePlan *plan, NuxMachineSession **out_session,
                                uint64_t *out_plan_name, uint8_t *refusals,
                                size_t refusals_capacity, size_t *out_refusals_len);
  uint32_t (*session_open_standalone)(const uint8_t *plan, size_t plan_len,
                                      NuxMachineSession **out_session, uint64_t *out_plan_name,
                                      uint8_t *refusals, size_t refusals_capacity,
                                      size_t *out_refusals_len);
  uint32_t (*session_open_plan_standalone)(const NuxMachinePlan *plan,
                                           NuxMachineSession **out_session, uint64_t *out_plan_name,
                                           uint8_t *refusals, size_t refusals_capacity,
                                           size_t *out_refusals_len);
  uint32_t (*take_round_refusal)(NuxMachineSession *session, uint32_t *out_status);
  uint32_t (*session_free)(NuxMachineSession *session);
  uint32_t (*start_count)(const NuxMachineSession *session, size_t *out_count);
  uint32_t (*start_event)(const NuxMachineSession *session, size_t index, NuxMachineStr *out_event,
                          uint32_t *out_place);
  uint32_t (*start_entry_client_reads)(const NuxMachineSession *session, size_t start_index,
                                       uint32_t *out_read_ids, size_t capacity, size_t *out_count);
  uint32_t (*start_entry_surface)(const NuxMachineSession *session, size_t start_index,
                                  uint32_t *out_surface);
  uint32_t (*start_entry_requires_server_answers)(const NuxMachineSession *session,
                                                  size_t start_index, bool *out_requires);
  uint32_t (*start_entry_server_reads_ready)(const NuxMachineSession *session,
                                             size_t start_index, bool *out_ready);
  uint32_t (*resume)(NuxMachineSession *session, int64_t now, bool *out_resumed);
  uint32_t (*start_with)(NuxMachineSession *session, NuxMachineStr event,
                         const NuxMachineNamedValue *values, size_t value_count, int64_t now,
                         NuxMachineStr *out_declined, NuxMachineStr *out_dropped);
  uint32_t (*declined_reason)(const NuxMachineSession *session, uint32_t *out_reason);
  uint32_t (*closed)(NuxMachineSession *session, uint64_t instance, int64_t now);
  uint32_t (*host_fault)(NuxMachineSession *session, uint32_t code);
  uint32_t (*reply)(NuxMachineSession *session, NuxMachineCallId call,
                    const NuxMachineValue *fields, size_t field_count,
                    const NuxMachineFailure *failure, int64_t now);
  uint32_t (*wake)(NuxMachineSession *session, int64_t now);
  uint32_t (*presence)(NuxMachineSession *session, bool here, int64_t now);
  uint32_t (*clear)(NuxMachineSession *session, bool clear, int64_t now);
  uint32_t (*online)(NuxMachineSession *session, bool online, int64_t now);
  uint32_t (*resource_count)(const NuxMachineSession *session, size_t *out_count);
  uint32_t (*resource_info)(const NuxMachineSession *session, size_t index,
                            NuxMachineStr *out_name, uint32_t *out_value_kind,
                            bool *out_optional, uint32_t *out_place, bool *out_host_settable);
  uint32_t (*set_resource)(NuxMachineSession *session, NuxMachineStr name,
                           NuxMachineValue value, int64_t now);
  uint32_t (*set_resource_json)(NuxMachineSession *session, NuxMachineStr name,
                                NuxMachineStr json, int64_t now);
  uint32_t (*clock)(NuxMachineSession *session, const NuxMachineClock *clock, int64_t now);
  uint32_t (*environment)(NuxMachineSession *session, const NuxMachineEnvironment *environment,
                          int64_t now);
  uint32_t (*place)(NuxMachineSession *session, uint64_t instance, const NuxMachinePlace *place,
                    int64_t now);
  uint32_t (*disk)(NuxMachineSession *session, const uint8_t **out_bytes, size_t *out_len);
  uint32_t (*restore)(NuxMachineSession *session, const uint8_t *bytes, size_t len);
  uint32_t (*reached)(NuxMachineSession *session);
  uint32_t (*say)(NuxMachineSession *session);
  uint32_t (*report_count)(const NuxMachineSession *session, size_t *out_count);
  uint32_t (*report_said)(NuxMachineSession *session, size_t index, uint64_t *out_number,
                          uint32_t *out_kind, const uint8_t **out_bytes, size_t *out_len);
  uint32_t (*held_copy)(const NuxMachineSession *session, bool *out_has_copy, uint64_t *out_record,
                        uint32_t *out_generation, bool *out_has_entry, uint32_t *out_entry);
  uint32_t (*taken_number)(NuxMachineSession *session, uint64_t taken_number);
  uint32_t (*track_count)(const NuxMachineSession *session, size_t *out_count);
  uint32_t (*track)(NuxMachineSession *session, size_t index, uint64_t *out_record,
                    uint32_t *out_generation, uint64_t *out_counter, int64_t *out_at,
                    NuxMachineStr *out_name, NuxMachineStr *out_props);
  uint32_t (*ask_if_current)(NuxMachineSession *session, bool *out_asks, const uint8_t **out_bytes,
                             size_t *out_len);
  uint32_t (*answer)(NuxMachineSession *session, const uint8_t *bytes, size_t len);
  uint32_t (*call_ask_count)(const NuxMachineSession *session, size_t *out_count);
  uint32_t (*call_ask)(NuxMachineSession *session, size_t index, NuxMachineCallId *out_call,
                       const uint8_t **out_bytes, size_t *out_len);
  uint32_t (*call_arrival_json)(NuxMachineSession *session, NuxMachineCallId call,
                                NuxMachineStr *out_send, NuxMachineStr *out_arguments);
  uint32_t (*asked)(NuxMachineSession *session, NuxMachineCallId call, const uint8_t *bytes,
                    size_t len, int64_t now, uint32_t *out_answered);
  uint32_t (*copy)(NuxMachineSession *session, const uint8_t *bytes, size_t len, int64_t now);
  uint32_t (*effect_count)(const NuxMachineSession *session, size_t *out_count);
  uint32_t (*effect_kind)(const NuxMachineSession *session, size_t index, uint32_t *out_kind);
  uint32_t (*effect_present)(const NuxMachineSession *session, size_t index,
                             NuxMachineStr *out_route, uint64_t *out_instance,
                             uint32_t *out_presentation);
  uint32_t (*effect_pop)(const NuxMachineSession *session, size_t index, uint64_t *out_instance);
  uint32_t (*effect_dismiss)(const NuxMachineSession *session, size_t index, bool *out_has_reason,
                             NuxMachineStr *out_reason);
  uint32_t (*effect_call)(const NuxMachineSession *session, size_t index, NuxMachineCallId *out_id,
                          NuxMachineStr *out_extern_name, bool *out_awaited, uint32_t *out_place);
  uint32_t (*row_call_library)(const NuxMachineSession *session, size_t index,
                               NuxMachineStr *out_library);
  uint32_t (*effect_call_argument_count)(const NuxMachineSession *session, size_t index,
                                         size_t *out_count);
  uint32_t (*effect_call_argument)(const NuxMachineSession *session, size_t index, size_t node,
                                   NuxMachineArgument *out_argument);
  uint32_t (*effect_save_value_count)(const NuxMachineSession *session, size_t index,
                                      size_t *out_count);
  uint32_t (*effect_save_value)(const NuxMachineSession *session, size_t index, size_t node,
                                NuxMachineArgument *out_value);
  uint32_t (*effect_open_web_surface_route)(const NuxMachineSession *session, size_t index,
                                            NuxMachineStr *out_route);
  uint32_t (*effect_open_web_surface_query)(const NuxMachineSession *session, size_t index,
                                            NuxMachineStr *out_query);
  uint32_t (*effect_open_web_surface_param_count)(const NuxMachineSession *session, size_t index,
                                                  size_t *out_count);
  uint32_t (*effect_open_web_surface_param)(const NuxMachineSession *session, size_t index,
                                            size_t param_index, NuxMachineStr *out_name,
                                            NuxMachineStr *out_value);
  uint32_t (*effect_open_web_surface_state_count)(const NuxMachineSession *session, size_t index,
                                                  size_t *out_count);
  uint32_t (*effect_open_web_surface_state_value)(const NuxMachineSession *session, size_t index,
                                                  size_t node, NuxMachineArgument *out_value);
  uint32_t (*web_surface_resume)(NuxMachineSession *session, NuxMachineStr route,
                                 const NuxMachineStr *params, size_t param_count,
                                 NuxMachineStr state_json, uint32_t mode, int64_t now);
  uint32_t (*web_surface_cancel)(NuxMachineSession *session, int64_t now);
  uint32_t (*effect_wake_at)(const NuxMachineSession *session, size_t index, bool *out_has_moment,
                             int64_t *out_moment);
  uint32_t (*effect_end)(const NuxMachineSession *session, size_t index, uint32_t *out_reason,
                         bool *out_has_fault, NuxMachineStr *out_fault);
  uint32_t (*effect_note)(const NuxMachineSession *session, size_t index, uint32_t *out_kind);
  uint32_t (*effect_haptic_preset)(const NuxMachineSession *session, size_t index,
                                   NuxMachineStr *out_preset);
  uint32_t (*effect_haptic_intensity)(const NuxMachineSession *session, size_t index,
                                      float *out_intensity);
  uint32_t (*record_open)(const NuxMachineSession *session, bool *out_open);
  uint32_t (*is_waiting_web_surface)(const NuxMachineSession *session, bool *out_waiting);
  uint32_t (*presented_count)(const NuxMachineSession *session, size_t *out_count);
  uint32_t (*presented)(const NuxMachineSession *session, size_t index, uint64_t *out_journey,
                        uint64_t *out_instance, NuxMachineStr *out_route,
                        uint32_t *out_presentation);
  uint32_t (*presented_detent_count)(const NuxMachineSession *session, size_t index,
                                     size_t *out_count);
  uint32_t (*presented_detent)(const NuxMachineSession *session, size_t index, size_t nth,
                               uint32_t *out_kind, double *out_value);
  uint32_t (*presented_swipe)(const NuxMachineSession *session, size_t index, uint32_t *out_kind,
                              NuxMachineStr *out_control);
  uint32_t (*swipe_would)(const NuxMachineSession *session, size_t index, uint32_t gesture,
                          uint32_t *out_does);
  uint32_t (*swipe)(NuxMachineSession *session, size_t index, uint32_t gesture, int64_t now,
                    uint32_t *out_did);
  uint32_t (*navigate_would)(const NuxMachineSession *session, const uint8_t *address,
                             size_t length, bool *out_takes);
  uint32_t (*navigate)(NuxMachineSession *session, const uint8_t *address, size_t length,
                       int64_t now, bool *out_taken);
  uint32_t (*slot)(const NuxMachineSession *session, NuxMachineStr name,
                   NuxMachineValue *out_value);
  uint32_t (*scene_records)(const NuxMachineSession *session, const uint8_t **out_bytes,
                            size_t *out_len);
  uint32_t (*scene_artboard)(const NuxMachineSession *session, uint64_t journey, uint64_t instance,
                             size_t *out_artboard);
  uint32_t (*scene_canvas)(const NuxMachineSession *session, uint64_t journey, uint64_t instance,
                           uint32_t *out_argb);
  uint32_t (*scene_system_bars)(const NuxMachineSession *session, uint64_t journey,
                                uint64_t instance, NuxMachineSystemBars *out_bars);
  uint32_t (*scene_asset_count)(const NuxMachineSession *session, size_t *out_count);
  uint32_t (*scene_asset)(const NuxMachineSession *session, size_t position, uint32_t *out_kind,
                          NuxMachineStr *out_path);
  uint32_t (*scene_asset_dimensions)(const NuxMachineSession *session, size_t position,
                                     uint32_t *out_width, uint32_t *out_height);
  uint32_t (*scene_screen_assets)(const NuxMachineSession *session, NuxMachineStr route,
                                  size_t *out_ordinals, size_t capacity, size_t *out_count);
  uint32_t (*set_now)(NuxMachineSession *session, int64_t now);
  uint32_t (*scene_holds_writes)(const NuxMachineSession *session, uint64_t journey,
                                 uint64_t instance, bool *out_holds);
  uint32_t (*scene_driver)(NuxMachineSession *session, uint64_t journey, uint64_t instance,
                           const NuxMachineSceneWriterCalls *calls,
                           NuxMachinePlayerDriver *out_driver);
  uint32_t (*scene_native_page)(const NuxMachineSession *session, uint64_t journey,
                                uint64_t instance, uint64_t *out_instance);
  uint32_t (*scene_row_key)(const NuxMachineSession *session, uint64_t journey, uint64_t instance,
                            uint8_t *out_key, size_t capacity, size_t *out_len);
  uint32_t (*scene_page_list)(const NuxMachineSession *session, NuxMachineStr *out_name);
  uint32_t (*scene_row_phase)(NuxMachineSession *session, uint64_t journey, uint64_t instance,
                              uint32_t phase, bool *out_held);
  uint32_t (*scene_row_half)(const NuxMachineSession *session, uint64_t journey, uint64_t instance,
                             bool *out_done, uint32_t *out_half);
  uint32_t (*scene_row_step)(const NuxMachineSession *session, uint64_t journey, uint64_t instance,
                             NuxMachineRowStep *out);
  uint32_t (*scene_row_begun)(NuxMachineSession *session, uint64_t journey, uint64_t instance,
                              int64_t now);
  uint32_t (*scene_row_left)(NuxMachineSession *session, uint64_t journey, uint64_t instance);
  uint32_t (*scene_island_count)(const NuxMachineSession *session, uint64_t journey,
                                 uint64_t instance, size_t *out_count);
  uint32_t (*scene_island)(const NuxMachineSession *session, uint64_t journey, uint64_t instance,
                           size_t index, NuxMachineIsland *out);
  uint32_t (*scene_island_state)(const NuxMachineSession *session, uint64_t journey,
                                 uint64_t instance, size_t index,
                                 NuxMachineIslandState *out_state);
  uint32_t (*scene_island_option)(const NuxMachineSession *session, uint64_t journey,
                                  uint64_t instance, size_t island_index, size_t option_index,
                                  NuxMachineIslandOption *out_option);
  uint32_t (*scene_drawn_field_count)(const NuxMachineSession *session, uint64_t journey,
                                      uint64_t instance, size_t *out_count);
  uint32_t (*scene_drawn_field)(const NuxMachineSession *session, uint64_t journey,
                                uint64_t instance, size_t index, NuxMachineDrawnField *out);
  uint32_t (*control)(NuxMachineSession *session, uint64_t journey, uint64_t instance,
                      const NuxMachineSceneObject *field, uint32_t event, const uint8_t *text,
                      size_t text_len, int64_t now);
  uint32_t (*scene_swipe)(NuxMachineSession *session, uint64_t journey, uint64_t instance,
                          const NuxMachineSceneObject *object, uint32_t direction, int64_t now);
  uint32_t (*scene_press)(NuxMachineSession *session, uint64_t journey, uint64_t instance,
                          const NuxMachineSceneObject *object, int64_t now);
  uint32_t (*scene_slide)(NuxMachineSession *session, uint64_t journey, uint64_t instance,
                          const NuxMachineSceneObject *object, double normalized, int64_t now);
  uint32_t (*presentation_begin_interactive)(NuxMachineSession *session, uint64_t journey,
                                             uint64_t instance, uint32_t gesture,
                                             bool *out_started);
  uint32_t (*presentation_scrub)(NuxMachineSession *session, uint64_t journey, uint64_t instance,
                                 float progress);
  uint32_t (*presentation_release)(NuxMachineSession *session, uint64_t journey, uint64_t instance,
                                   bool commit, float velocity);
  uint32_t (*presentation_force_settle_interactive)(NuxMachineSession *session);
  uint32_t (*presentation_begin_native_interactive)(NuxMachineSession *session, uint64_t journey,
                                                    uint64_t instance);
  uint32_t (*presentation_end_native_interactive)(NuxMachineSession *session, uint64_t journey,
                                                  uint64_t instance);
  uint32_t (*presentation_settled)(NuxMachineSession *session, uint64_t journey,
                                   uint64_t instance, int64_t now);
  uint32_t (*verify_ed25519_strict)(const uint8_t *message, size_t message_len,
                                    const uint8_t *signature, size_t signature_len,
                                    const uint8_t *public_key, size_t public_key_len);
  uint32_t (*verify_manifest_signature)(const uint8_t *manifest_bytes, size_t manifest_len,
                                        const uint8_t *signature_json_bytes,
                                        size_t signature_json_len,
                                        const NuxMachinePinnedKey *pinned_keys,
                                        size_t pinned_key_count, size_t *out_matched_key_index);
  bool ready;
} MachineApi;

typedef struct {
  NuxMachineSceneWriterCalls writers;
  uint32_t (*player_driver_set)(void *player, const NuxMachinePlayerDriver *driver);
  bool ready;
} RuntimeWriterApi;

static pthread_mutex_t g_api_mutex = PTHREAD_MUTEX_INITIALIZER;
static void *g_machine_handle = NULL;
static void *g_runtime_handle = NULL;
static MachineApi g_machine_api;
static RuntimeWriterApi g_runtime_writer_api;
static bool g_machine_probed = false;
static bool g_runtime_probed = false;

static void *lookup_symbol(void *handle, const char *name) {
  if (handle != NULL) {
    void *sym = dlsym(handle, name);
    if (sym != NULL) return sym;
  }
  return dlsym(RTLD_DEFAULT, name);
}

#define RESOLVE_REQ(handle, dst, sym)                          \
  do {                                                         \
    void *s_ = lookup_symbol((handle), (sym));                 \
    if (s_ == NULL) return false;                              \
    memcpy(&(dst), &s_, sizeof(s_));                           \
  } while (0)

#define RESOLVE_OPT(handle, dst, sym)                          \
  do {                                                         \
    void *s_ = lookup_symbol((handle), (sym));                 \
    if (s_ != NULL) memcpy(&(dst), &s_, sizeof(s_));           \
    else memset(&(dst), 0, sizeof(dst));                       \
  } while (0)

static bool populate_machine_api_locked(void *handle) {
  MachineApi api;
  memset(&api, 0, sizeof(api));
  RESOLVE_OPT(handle, api.plan_open, "nux_machine_plan_open");
  RESOLVE_OPT(handle, api.plan_free, "nux_machine_plan_free");
  RESOLVE_OPT(handle, api.plan_start_count, "nux_machine_plan_start_count");
  RESOLVE_OPT(handle, api.plan_start_event, "nux_machine_plan_start_event");
  RESOLVE_OPT(handle, api.plan_start_entry_requires_server_answers,
              "nux_machine_plan_start_entry_requires_server_answers");
  RESOLVE_REQ(handle, api.session_open, "nux_machine_session_open");
  RESOLVE_OPT(handle, api.session_open_plan, "nux_machine_session_open_plan");
  RESOLVE_OPT(handle, api.session_open_standalone, "nux_machine_session_open_standalone");
  RESOLVE_OPT(handle, api.session_open_plan_standalone, "nux_machine_session_open_plan_standalone");
  RESOLVE_OPT(handle, api.take_round_refusal, "nux_machine_take_round_refusal");
  RESOLVE_REQ(handle, api.session_free, "nux_machine_session_free");
  RESOLVE_REQ(handle, api.start_count, "nux_machine_start_count");
  RESOLVE_REQ(handle, api.start_event, "nux_machine_start_event");
  RESOLVE_OPT(handle, api.start_entry_client_reads, "nux_machine_start_entry_client_reads");
  RESOLVE_REQ(handle, api.start_entry_surface, "nux_machine_start_entry_surface");
  RESOLVE_OPT(handle, api.start_entry_requires_server_answers,
              "nux_machine_start_entry_requires_server_answers");
  RESOLVE_OPT(handle, api.start_entry_server_reads_ready,
              "nux_machine_start_entry_server_reads_ready");
  RESOLVE_OPT(handle, api.resume, "nux_machine_resume");
  RESOLVE_REQ(handle, api.start_with, "nux_machine_start_with");
  RESOLVE_REQ(handle, api.declined_reason, "nux_machine_declined_reason");
  RESOLVE_REQ(handle, api.closed, "nux_machine_closed");
  RESOLVE_REQ(handle, api.host_fault, "nux_machine_host_fault");
  RESOLVE_REQ(handle, api.reply, "nux_machine_reply");
  RESOLVE_REQ(handle, api.wake, "nux_machine_wake");
  RESOLVE_REQ(handle, api.presence, "nux_machine_presence");
  RESOLVE_REQ(handle, api.clear, "nux_machine_clear");
  RESOLVE_REQ(handle, api.online, "nux_machine_online");
  RESOLVE_OPT(handle, api.resource_count, "nux_machine_resource_count");
  RESOLVE_OPT(handle, api.resource_info, "nux_machine_resource_info");
  RESOLVE_OPT(handle, api.set_resource, "nux_machine_set_resource");
  RESOLVE_OPT(handle, api.set_resource_json, "nux_machine_set_resource_json");
  RESOLVE_REQ(handle, api.clock, "nux_machine_clock");
  RESOLVE_REQ(handle, api.environment, "nux_machine_environment");
  RESOLVE_REQ(handle, api.place, "nux_machine_place");
  RESOLVE_REQ(handle, api.disk, "nux_machine_disk");
  RESOLVE_REQ(handle, api.restore, "nux_machine_restore");
  RESOLVE_REQ(handle, api.reached, "nux_machine_reached");
  RESOLVE_REQ(handle, api.say, "nux_machine_say");
  RESOLVE_REQ(handle, api.report_count, "nux_machine_report_count");
  RESOLVE_REQ(handle, api.report_said, "nux_machine_report_said");
  RESOLVE_REQ(handle, api.held_copy, "nux_machine_held_copy");
  RESOLVE_REQ(handle, api.taken_number, "nux_machine_taken_number");
  RESOLVE_REQ(handle, api.track_count, "nux_machine_track_count");
  RESOLVE_REQ(handle, api.track, "nux_machine_track");
  RESOLVE_REQ(handle, api.ask_if_current, "nux_machine_ask_if_current");
  RESOLVE_REQ(handle, api.answer, "nux_machine_answer");
  RESOLVE_REQ(handle, api.call_ask_count, "nux_machine_call_ask_count");
  RESOLVE_REQ(handle, api.call_ask, "nux_machine_call_ask");
  RESOLVE_REQ(handle, api.call_arrival_json, "nux_machine_call_arrival_json");
  RESOLVE_REQ(handle, api.asked, "nux_machine_asked");
  RESOLVE_REQ(handle, api.copy, "nux_machine_copy");
  RESOLVE_REQ(handle, api.effect_count, "nux_machine_effect_count");
  RESOLVE_REQ(handle, api.effect_kind, "nux_machine_effect_kind");
  RESOLVE_REQ(handle, api.effect_present, "nux_machine_effect_present");
  RESOLVE_REQ(handle, api.effect_pop, "nux_machine_effect_pop");
  RESOLVE_REQ(handle, api.effect_dismiss, "nux_machine_effect_dismiss");
  RESOLVE_REQ(handle, api.effect_call, "nux_machine_effect_call");
  RESOLVE_OPT(handle, api.row_call_library, "nux_machine_row_call_library");
  RESOLVE_REQ(handle, api.effect_call_argument_count, "nux_machine_effect_call_argument_count");
  RESOLVE_REQ(handle, api.effect_call_argument, "nux_machine_effect_call_argument");
  RESOLVE_REQ(handle, api.effect_save_value_count, "nux_machine_effect_save_value_count");
  RESOLVE_REQ(handle, api.effect_save_value, "nux_machine_effect_save_value");
  RESOLVE_REQ(handle, api.effect_open_web_surface_route, "nux_machine_effect_open_web_surface_route");
  RESOLVE_REQ(handle, api.effect_open_web_surface_query, "nux_machine_effect_open_web_surface_query");
  RESOLVE_REQ(handle, api.effect_open_web_surface_param_count, "nux_machine_effect_open_web_surface_param_count");
  RESOLVE_REQ(handle, api.effect_open_web_surface_param, "nux_machine_effect_open_web_surface_param");
  RESOLVE_REQ(handle, api.effect_open_web_surface_state_count, "nux_machine_effect_open_web_surface_state_count");
  RESOLVE_REQ(handle, api.effect_open_web_surface_state_value, "nux_machine_effect_open_web_surface_state_value");
  RESOLVE_REQ(handle, api.web_surface_resume, "nux_machine_web_surface_resume");
  RESOLVE_REQ(handle, api.web_surface_cancel, "nux_machine_web_surface_cancel");
  RESOLVE_REQ(handle, api.effect_wake_at, "nux_machine_effect_wake_at");
  RESOLVE_REQ(handle, api.effect_end, "nux_machine_effect_end");
  RESOLVE_REQ(handle, api.effect_note, "nux_machine_effect_note");
  RESOLVE_OPT(handle, api.effect_haptic_preset, "nux_machine_effect_haptic_preset");
  RESOLVE_OPT(handle, api.effect_haptic_intensity, "nux_machine_effect_haptic_intensity");
  RESOLVE_REQ(handle, api.record_open, "nux_machine_record_open");
  RESOLVE_REQ(handle, api.is_waiting_web_surface, "nux_machine_is_waiting_web_surface");
  RESOLVE_REQ(handle, api.presented_count, "nux_machine_presented_count");
  RESOLVE_REQ(handle, api.presented, "nux_machine_presented");
  RESOLVE_REQ(handle, api.presented_detent_count, "nux_machine_presented_detent_count");
  RESOLVE_REQ(handle, api.presented_detent, "nux_machine_presented_detent");
  RESOLVE_REQ(handle, api.presented_swipe, "nux_machine_presented_swipe");
  RESOLVE_REQ(handle, api.swipe_would, "nux_machine_swipe_would");
  RESOLVE_REQ(handle, api.swipe, "nux_machine_swipe");
  RESOLVE_REQ(handle, api.navigate_would, "nux_machine_navigate_would");
  RESOLVE_REQ(handle, api.navigate, "nux_machine_navigate");
  RESOLVE_OPT(handle, api.slot, "nux_machine_slot");
  RESOLVE_REQ(handle, api.scene_records, "nux_machine_scene_records");
  RESOLVE_REQ(handle, api.scene_artboard, "nux_machine_scene_artboard");
  RESOLVE_REQ(handle, api.scene_canvas, "nux_machine_scene_canvas");
  RESOLVE_REQ(handle, api.scene_system_bars, "nux_machine_scene_system_bars");
  RESOLVE_REQ(handle, api.scene_asset_count, "nux_machine_scene_asset_count");
  RESOLVE_REQ(handle, api.scene_asset, "nux_machine_scene_asset");
  RESOLVE_OPT(handle, api.scene_asset_dimensions, "nux_machine_scene_asset_dimensions");
  RESOLVE_OPT(handle, api.scene_screen_assets, "nux_machine_scene_screen_assets");
  RESOLVE_REQ(handle, api.set_now, "nux_machine_set_now");
  RESOLVE_REQ(handle, api.scene_holds_writes, "nux_machine_scene_holds_writes");
  RESOLVE_REQ(handle, api.scene_driver, "nux_machine_scene_driver");
  RESOLVE_REQ(handle, api.scene_native_page, "nux_machine_scene_native_page");
  RESOLVE_REQ(handle, api.scene_row_key, "nux_machine_scene_row_key");
  RESOLVE_REQ(handle, api.scene_page_list, "nux_machine_scene_page_list");
  RESOLVE_REQ(handle, api.scene_row_phase, "nux_machine_scene_row_phase");
  RESOLVE_REQ(handle, api.scene_row_half, "nux_machine_scene_row_half");
  RESOLVE_REQ(handle, api.scene_row_step, "nux_machine_scene_row_step");
  RESOLVE_REQ(handle, api.scene_row_begun, "nux_machine_scene_row_begun");
  RESOLVE_REQ(handle, api.scene_row_left, "nux_machine_scene_row_left");
  RESOLVE_REQ(handle, api.scene_island_count, "nux_machine_scene_island_count");
  RESOLVE_REQ(handle, api.scene_island, "nux_machine_scene_island");
  RESOLVE_OPT(handle, api.scene_island_state, "nux_machine_scene_island_state");
  RESOLVE_OPT(handle, api.scene_island_option, "nux_machine_scene_island_option");
  RESOLVE_OPT(handle, api.scene_drawn_field_count, "nux_machine_scene_drawn_field_count");
  RESOLVE_OPT(handle, api.scene_drawn_field, "nux_machine_scene_drawn_field");
  RESOLVE_REQ(handle, api.control, "nux_machine_control");
  RESOLVE_OPT(handle, api.scene_swipe, "nux_machine_scene_swipe");
  RESOLVE_OPT(handle, api.scene_press, "nux_machine_scene_press");
  RESOLVE_OPT(handle, api.scene_slide, "nux_machine_scene_slide");
  RESOLVE_OPT(handle, api.presentation_begin_interactive, "nux_machine_presentation_begin_interactive");
  RESOLVE_OPT(handle, api.presentation_scrub, "nux_machine_presentation_scrub");
  RESOLVE_OPT(handle, api.presentation_release, "nux_machine_presentation_release");
  RESOLVE_OPT(handle, api.presentation_force_settle_interactive,
              "nux_machine_presentation_force_settle_interactive");
  RESOLVE_OPT(handle, api.presentation_begin_native_interactive,
              "nux_machine_presentation_begin_native_interactive");
  RESOLVE_OPT(handle, api.presentation_end_native_interactive,
              "nux_machine_presentation_end_native_interactive");
  RESOLVE_OPT(handle, api.presentation_settled, "nux_machine_presentation_settled");
  RESOLVE_OPT(handle, api.verify_ed25519_strict, "nux_machine_verify_ed25519_strict");
  RESOLVE_OPT(handle, api.verify_manifest_signature, "nux_machine_verify_manifest_signature");
  api.ready = true;
  g_machine_api = api;
  return true;
}

static bool populate_runtime_writer_api_locked(void *handle) {
  RuntimeWriterApi api;
  memset(&api, 0, sizeof(api));
  // All 12 engine scene writer functions + nux_player_driver_set must be present.
  RESOLVE_REQ(handle, api.writers.set_number, "nux_scene_writer_set_number");
  RESOLVE_REQ(handle, api.writers.set_unsigned, "nux_scene_writer_set_unsigned");
  RESOLVE_REQ(handle, api.writers.set_bool, "nux_scene_writer_set_bool");
  RESOLVE_REQ(handle, api.writers.set_color, "nux_scene_writer_set_color");
  RESOLVE_REQ(handle, api.writers.set_text, "nux_scene_writer_set_text");
  RESOLVE_REQ(handle, api.writers.reset, "nux_scene_writer_reset");
  RESOLVE_REQ(handle, api.writers.mount_row, "nux_scene_writer_mount_row");
  RESOLVE_REQ(handle, api.writers.remove_row, "nux_scene_writer_remove_row");
  RESOLVE_REQ(handle, api.writers.move_row, "nux_scene_writer_move_row");
  RESOLVE_REQ(handle, api.writers.mount_row_from, "nux_scene_writer_mount_row_from");
  RESOLVE_REQ(handle, api.writers.set_row_input_number, "nux_scene_writer_set_row_input_number");
  RESOLVE_REQ(handle, api.writers.apply_commands, "nux_scene_writer_apply_commands");
  RESOLVE_REQ(handle, api.player_driver_set, "nux_player_driver_set");
  api.ready = true;
  g_runtime_writer_api = api;
  return true;
}

#undef RESOLVE_REQ
#undef RESOLVE_OPT

static const MachineApi *ensure_machine_api(void) {
  pthread_mutex_lock(&g_api_mutex);
  if (!g_machine_api.ready && !g_machine_probed) {
    g_machine_probed = true;
    if (!populate_machine_api_locked(g_machine_handle)) {
#ifdef __ANDROID__
      // Android packages unified nux-capi + nux-machine-capi into libnux_capi.so.
      void *loaded = dlopen("libnux_capi.so", RTLD_NOLOAD | RTLD_LAZY);
      if (loaded == NULL) {
        loaded = dlopen("libnux_capi.so", RTLD_NOW | RTLD_LOCAL);
      }
      if (loaded != NULL) {
        if (populate_machine_api_locked(loaded)) {
          g_machine_handle = loaded;
        } else {
          dlclose(loaded);
        }
      }
#endif
    }
  }
  const MachineApi *result = g_machine_api.ready ? &g_machine_api : NULL;
  pthread_mutex_unlock(&g_api_mutex);
  return result;
}

static const RuntimeWriterApi *ensure_runtime_writer_api(void) {
  pthread_mutex_lock(&g_api_mutex);
  if (!g_runtime_writer_api.ready && !g_runtime_probed) {
    g_runtime_probed = true;
    if (!populate_runtime_writer_api_locked(g_runtime_handle)) {
      void *loaded = dlopen("libnux_capi.so", RTLD_NOLOAD | RTLD_LAZY);
      if (loaded != NULL) {
        if (populate_runtime_writer_api_locked(loaded)) {
          g_runtime_handle = loaded;
        }
      }
    }
  }
  const RuntimeWriterApi *result = g_runtime_writer_api.ready ? &g_runtime_writer_api : NULL;
  pthread_mutex_unlock(&g_api_mutex);
  return result;
}

// Per-session wrapper owning the optional NuxMachineClock callback GlobalRef.
typedef struct {
  JavaVM *vm;
  jobject callback;
  jmethodID next_time_of_day;
} ClockBox;

typedef struct {
  NuxMachineSession *session;
  ClockBox *clock_box;
} SessionBox;

static bool clear_jni_exception(JNIEnv *env) {
  if ((*env)->ExceptionCheck(env)) {
    (*env)->ExceptionClear(env);
    return true;
  }
  return false;
}

static void set_status_out(JNIEnv *env, jintArray status_out, uint32_t status) {
  if (status_out == NULL) return;
  if ((*env)->GetArrayLength(env, status_out) <= 0) return;
  jint value = (jint)status;
  (*env)->SetIntArrayRegion(env, status_out, 0, 1, &value);
  clear_jni_exception(env);
}

static jbyteArray copy_bytes(JNIEnv *env, const uint8_t *data, size_t len) {
  if (len > (size_t)INT32_MAX) return NULL;
  jbyteArray array = (*env)->NewByteArray(env, (jsize)len);
  if (clear_jni_exception(env) || array == NULL) return NULL;
  if (len > 0 && data != NULL) {
    (*env)->SetByteArrayRegion(env, array, 0, (jsize)len, (const jbyte *)data);
    if (clear_jni_exception(env)) {
      (*env)->DeleteLocalRef(env, array);
      return NULL;
    }
  }
  return array;
}

static jstring copy_utf8_string(JNIEnv *env, NuxMachineStr str) {
  if (str.ptr == NULL || str.len == 0) {
    jstring empty = (*env)->NewStringUTF(env, "");
    if (clear_jni_exception(env)) return NULL;
    return empty;
  }
  if (str.len > (size_t)INT32_MAX) return NULL;
  jbyteArray bytes = copy_bytes(env, str.ptr, str.len);
  if (bytes == NULL) return NULL;
  jclass string_class = (*env)->FindClass(env, "java/lang/String");
  jclass charset_class = (*env)->FindClass(env, "java/nio/charset/StandardCharsets");
  if (clear_jni_exception(env) || string_class == NULL || charset_class == NULL) {
    if (charset_class != NULL) (*env)->DeleteLocalRef(env, charset_class);
    if (string_class != NULL) (*env)->DeleteLocalRef(env, string_class);
    (*env)->DeleteLocalRef(env, bytes);
    return NULL;
  }
  jfieldID utf8_field = (*env)->GetStaticFieldID(env, charset_class, "UTF_8",
                                                 "Ljava/nio/charset/Charset;");
  jmethodID ctor = (*env)->GetMethodID(env, string_class, "<init>",
                                       "([BLjava/nio/charset/Charset;)V");
  jobject utf8 = (utf8_field != NULL) ? (*env)->GetStaticObjectField(env, charset_class, utf8_field)
                                      : NULL;
  jstring result = NULL;
  if (!clear_jni_exception(env) && ctor != NULL && utf8 != NULL) {
    result = (jstring)(*env)->NewObject(env, string_class, ctor, bytes, utf8);
    if (clear_jni_exception(env)) result = NULL;
  }
  if (utf8 != NULL) (*env)->DeleteLocalRef(env, utf8);
  (*env)->DeleteLocalRef(env, charset_class);
  (*env)->DeleteLocalRef(env, string_class);
  (*env)->DeleteLocalRef(env, bytes);
  return result;
}

static NuxMachinePlan *from_plan_handle(jlong handle) {
  return (NuxMachinePlan *)(uintptr_t)handle;
}

static jlong to_plan_handle(NuxMachinePlan *plan) {
  return (jlong)(uintptr_t)plan;
}

static SessionBox *from_box_handle(jlong handle) {
  return (SessionBox *)(uintptr_t)handle;
}

static jlong to_box_handle(SessionBox *box) {
  return (jlong)(uintptr_t)box;
}

static void free_clock_box(JNIEnv *env, ClockBox *box) {
  if (box == NULL) return;
  if (box->callback != NULL && env != NULL) {
    (*env)->DeleteGlobalRef(env, box->callback);
  }
  free(box);
}

static bool clock_next_time_of_day(void *context, int64_t after, uint32_t hour, uint32_t minute,
                                   int64_t *out_at) {
  ClockBox *box = (ClockBox *)context;
  if (box == NULL || box->callback == NULL || out_at == NULL) return false;
  JNIEnv *env = nuxie_jni_env(box->vm, NUXIE_JNI_ATTACH_DAEMON, NULL);
  if (env == NULL) return false;
  jlong answer = (*env)->CallLongMethod(env, box->callback, box->next_time_of_day, (jlong)after,
                                        (jint)hour, (jint)minute);
  if (clear_jni_exception(env)) return false;
  if (answer == INT64_MIN || answer <= after) return false;
  *out_at = (int64_t)answer;
  return true;
}

// Builds a temporary NuxMachineSceneObject from JVM primitive arrays.
typedef struct {
  NuxMachineSceneObject object;
  NuxMachineScenePathSegment *path_storage;
  NuxMachineSceneRowKey *row_keys_storage;
  jbyteArray *pinned_key_arrays;
  jbyte **pinned_key_ptrs;
  size_t pinned_count;
} MarshaledSceneObject;

static void release_marshaled_scene_object(JNIEnv *env, MarshaledSceneObject *m) {
  if (m == NULL) return;
  if (m->pinned_key_arrays != NULL && m->pinned_key_ptrs != NULL) {
    for (size_t i = 0; i < m->pinned_count; i++) {
      if (m->pinned_key_ptrs[i] != NULL) {
        (*env)->ReleaseByteArrayElements(env, m->pinned_key_arrays[i], m->pinned_key_ptrs[i],
                                         JNI_ABORT);
      }
      if (m->pinned_key_arrays[i] != NULL) {
        (*env)->DeleteLocalRef(env, m->pinned_key_arrays[i]);
      }
    }
  }
  free(m->pinned_key_arrays);
  free(m->pinned_key_ptrs);
  free(m->row_keys_storage);
  free(m->path_storage);
  memset(m, 0, sizeof(*m));
}

static bool marshal_scene_object(JNIEnv *env, jint object_kind, jlong local_id, jlong created_id,
                                 jintArray path_artboards, jlongArray path_locals,
                                 jintArray row_key_artboards, jlongArray row_key_hosts,
                                 jobjectArray row_key_bytes, MarshaledSceneObject *out) {
  memset(out, 0, sizeof(*out));
  out->object.struct_size = (uint32_t)sizeof(NuxMachineSceneObject);
  out->object.object_kind = (uint32_t)object_kind;
  out->object.local_id = (size_t)local_id;
  out->object.created_id = (uint64_t)created_id;

  jsize path_len = (path_artboards != NULL) ? (*env)->GetArrayLength(env, path_artboards) : 0;
  jsize path_locals_len = (path_locals != NULL) ? (*env)->GetArrayLength(env, path_locals) : 0;
  if (path_len != path_locals_len || path_len < 0) return false;

  if (path_len > 0) {
    out->path_storage = calloc((size_t)path_len, sizeof(NuxMachineScenePathSegment));
    if (out->path_storage == NULL) return false;
    jint *artboards = (*env)->GetIntArrayElements(env, path_artboards, NULL);
    jlong *locals = (*env)->GetLongArrayElements(env, path_locals, NULL);
    if (artboards == NULL || locals == NULL) {
      if (artboards != NULL) (*env)->ReleaseIntArrayElements(env, path_artboards, artboards, JNI_ABORT);
      if (locals != NULL) (*env)->ReleaseLongArrayElements(env, path_locals, locals, JNI_ABORT);
      release_marshaled_scene_object(env, out);
      return false;
    }
    for (jsize i = 0; i < path_len; i++) {
      out->path_storage[i].artboard_global_id = (uint32_t)artboards[i];
      out->path_storage[i].local_id = (size_t)locals[i];
    }
    (*env)->ReleaseIntArrayElements(env, path_artboards, artboards, JNI_ABORT);
    (*env)->ReleaseLongArrayElements(env, path_locals, locals, JNI_ABORT);
    out->object.path = out->path_storage;
    out->object.path_len = (size_t)path_len;
  }

  jsize rk_len = (row_key_artboards != NULL) ? (*env)->GetArrayLength(env, row_key_artboards) : 0;
  jsize rk_hosts_len = (row_key_hosts != NULL) ? (*env)->GetArrayLength(env, row_key_hosts) : 0;
  jsize rk_bytes_len = (row_key_bytes != NULL) ? (*env)->GetArrayLength(env, row_key_bytes) : 0;
  if (rk_len != rk_hosts_len || rk_len != rk_bytes_len || rk_len < 0) {
    release_marshaled_scene_object(env, out);
    return false;
  }

  if (rk_len > 0) {
    out->row_keys_storage = calloc((size_t)rk_len, sizeof(NuxMachineSceneRowKey));
    out->pinned_key_arrays = calloc((size_t)rk_len, sizeof(jbyteArray));
    out->pinned_key_ptrs = calloc((size_t)rk_len, sizeof(jbyte *));
    if (out->row_keys_storage == NULL || out->pinned_key_arrays == NULL ||
        out->pinned_key_ptrs == NULL) {
      release_marshaled_scene_object(env, out);
      return false;
    }
    out->pinned_count = (size_t)rk_len;
    jint *artboards = (*env)->GetIntArrayElements(env, row_key_artboards, NULL);
    jlong *hosts = (*env)->GetLongArrayElements(env, row_key_hosts, NULL);
    if (artboards == NULL || hosts == NULL) {
      if (artboards != NULL) {
        (*env)->ReleaseIntArrayElements(env, row_key_artboards, artboards, JNI_ABORT);
      }
      if (hosts != NULL) (*env)->ReleaseLongArrayElements(env, row_key_hosts, hosts, JNI_ABORT);
      release_marshaled_scene_object(env, out);
      return false;
    }
    bool ok = true;
    for (jsize i = 0; i < rk_len; i++) {
      out->row_keys_storage[i].artboard_global_id = (uint32_t)artboards[i];
      out->row_keys_storage[i].host_local_id = (size_t)hosts[i];
      jbyteArray elem = (jbyteArray)(*env)->GetObjectArrayElement(env, row_key_bytes, i);
      if (clear_jni_exception(env)) {
        ok = false;
        break;
      }
      out->pinned_key_arrays[i] = elem;
      if (elem != NULL) {
        jsize klen = (*env)->GetArrayLength(env, elem);
        if (klen > 0) {
          jbyte *kptr = (*env)->GetByteArrayElements(env, elem, NULL);
          if (kptr == NULL) {
            ok = false;
            break;
          }
          out->pinned_key_ptrs[i] = kptr;
          out->row_keys_storage[i].key.data = (const uint8_t *)kptr;
          out->row_keys_storage[i].key.len = (size_t)klen;
        }
      }
    }
    (*env)->ReleaseIntArrayElements(env, row_key_artboards, artboards, JNI_ABORT);
    (*env)->ReleaseLongArrayElements(env, row_key_hosts, hosts, JNI_ABORT);
    if (!ok) {
      release_marshaled_scene_object(env, out);
      return false;
    }
    out->object.row_keys = out->row_keys_storage;
    out->object.row_key_count = (size_t)rk_len;
  }

  return true;
}

static jobject build_java_scene_object(JNIEnv *env, const NuxMachineSceneObject *obj) {
  jclass cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineSceneObject");
  jclass byte_array_cls = (*env)->FindClass(env, "[B");
  if (clear_jni_exception(env) || cls == NULL || byte_array_cls == NULL) {
    if (byte_array_cls != NULL) (*env)->DeleteLocalRef(env, byte_array_cls);
    if (cls != NULL) (*env)->DeleteLocalRef(env, cls);
    return NULL;
  }
  jmethodID ctor = (*env)->GetMethodID(env, cls, "<init>", "(IJJ[I[J[I[J[[B)V");
  if (clear_jni_exception(env) || ctor == NULL) {
    (*env)->DeleteLocalRef(env, byte_array_cls);
    (*env)->DeleteLocalRef(env, cls);
    return NULL;
  }
  if (obj->path_len > (size_t)INT32_MAX || obj->row_key_count > (size_t)INT32_MAX) {
    (*env)->DeleteLocalRef(env, byte_array_cls);
    (*env)->DeleteLocalRef(env, cls);
    return NULL;
  }
  jsize plen = (jsize)obj->path_len;
  jsize rklen = (jsize)obj->row_key_count;
  jintArray p_artboards = (*env)->NewIntArray(env, plen);
  jlongArray p_locals = (*env)->NewLongArray(env, plen);
  jintArray rk_artboards = (*env)->NewIntArray(env, rklen);
  jlongArray rk_hosts = (*env)->NewLongArray(env, rklen);
  jobjectArray rk_bytes = (*env)->NewObjectArray(env, rklen, byte_array_cls, NULL);
  jobject result = NULL;
  bool ok = !clear_jni_exception(env) && p_artboards != NULL && p_locals != NULL &&
            rk_artboards != NULL && rk_hosts != NULL && rk_bytes != NULL;

  if (ok && plen > 0) {
    jint *pa = calloc((size_t)plen, sizeof(jint));
    jlong *pl = calloc((size_t)plen, sizeof(jlong));
    if (pa == NULL || pl == NULL) {
      ok = false;
    } else {
      for (jsize i = 0; i < plen; i++) {
        pa[i] = (jint)obj->path[i].artboard_global_id;
        pl[i] = (jlong)obj->path[i].local_id;
      }
      (*env)->SetIntArrayRegion(env, p_artboards, 0, plen, pa);
      (*env)->SetLongArrayRegion(env, p_locals, 0, plen, pl);
      if (clear_jni_exception(env)) ok = false;
    }
    free(pa);
    free(pl);
  }
  if (ok && rklen > 0) {
    jint *ra = calloc((size_t)rklen, sizeof(jint));
    jlong *rh = calloc((size_t)rklen, sizeof(jlong));
    if (ra == NULL || rh == NULL) {
      ok = false;
    } else {
      for (jsize i = 0; i < rklen; i++) {
        ra[i] = (jint)obj->row_keys[i].artboard_global_id;
        rh[i] = (jlong)obj->row_keys[i].host_local_id;
        jbyteArray kb = copy_bytes(env, obj->row_keys[i].key.data, obj->row_keys[i].key.len);
        if (kb == NULL) {
          ok = false;
          break;
        }
        (*env)->SetObjectArrayElement(env, rk_bytes, i, kb);
        (*env)->DeleteLocalRef(env, kb);
        if (clear_jni_exception(env)) {
          ok = false;
          break;
        }
      }
      if (ok) {
        (*env)->SetIntArrayRegion(env, rk_artboards, 0, rklen, ra);
        (*env)->SetLongArrayRegion(env, rk_hosts, 0, rklen, rh);
        if (clear_jni_exception(env)) ok = false;
      }
    }
    free(ra);
    free(rh);
  }
  if (ok) {
    result = (*env)->NewObject(env, cls, ctor, (jint)obj->object_kind, (jlong)obj->local_id,
                               (jlong)obj->created_id, p_artboards, p_locals, rk_artboards,
                               rk_hosts, rk_bytes);
    if (clear_jni_exception(env)) result = NULL;
  }
  if (rk_bytes != NULL) (*env)->DeleteLocalRef(env, rk_bytes);
  if (rk_hosts != NULL) (*env)->DeleteLocalRef(env, rk_hosts);
  if (rk_artboards != NULL) (*env)->DeleteLocalRef(env, rk_artboards);
  if (p_locals != NULL) (*env)->DeleteLocalRef(env, p_locals);
  if (p_artboards != NULL) (*env)->DeleteLocalRef(env, p_artboards);
  (*env)->DeleteLocalRef(env, byte_array_cls);
  (*env)->DeleteLocalRef(env, cls);
  return result;
}

// ============================================================================
// Library loading & capability probes
// ============================================================================

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeLoadMachineLibrary(
    JNIEnv *env, jobject self, jstring path) {
  (void)self;
  if (path == NULL) return JNI_FALSE;
  const char *cpath = (*env)->GetStringUTFChars(env, path, NULL);
  if (cpath == NULL) return JNI_FALSE;
  pthread_mutex_lock(&g_api_mutex);
  bool ok = false;
  void *loaded = dlopen(cpath, RTLD_NOW | RTLD_LOCAL);
  if (loaded != NULL) {
    if (populate_machine_api_locked(loaded)) {
      g_machine_handle = loaded;
      g_machine_probed = true;
      ok = true;
    } else {
      dlclose(loaded);
    }
  }
  pthread_mutex_unlock(&g_api_mutex);
  (*env)->ReleaseStringUTFChars(env, path, cpath);
  return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeLoadRuntimeLibrary(
    JNIEnv *env, jobject self, jstring path) {
  (void)self;
  if (path == NULL) return JNI_FALSE;
  const char *cpath = (*env)->GetStringUTFChars(env, path, NULL);
  if (cpath == NULL) return JNI_FALSE;
  pthread_mutex_lock(&g_api_mutex);
  bool ok = false;
  void *loaded = dlopen(cpath, RTLD_NOW | RTLD_LOCAL);
  if (loaded != NULL) {
    if (populate_runtime_writer_api_locked(loaded)) {
      g_runtime_handle = loaded;
      g_runtime_probed = true;
      ok = true;
    } else {
      dlclose(loaded);
    }
  }
  pthread_mutex_unlock(&g_api_mutex);
  (*env)->ReleaseStringUTFChars(env, path, cpath);
  return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeIsAvailable(JNIEnv *env, jobject self) {
  (void)env;
  (void)self;
  return ensure_machine_api() != NULL ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneWriterTableComplete(
    JNIEnv *env, jobject self) {
  (void)env;
  (void)self;
  return ensure_runtime_writer_api() != NULL ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSupportsScenePress(
    JNIEnv *env, jobject self) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  return (api != NULL && api->scene_press != NULL) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSupportsSceneScreenAssets(
    JNIEnv *env, jobject self) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  return (api != NULL && api->scene_screen_assets != NULL) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSupportsStartEntryServerReadsReady(
    JNIEnv *env, jobject self) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  return (api != NULL && api->start_entry_server_reads_ready != NULL) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSupportsPresentationSettled(
    JNIEnv *env, jobject self) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  return (api != NULL && api->presentation_settled != NULL) ? JNI_TRUE : JNI_FALSE;
}

// ============================================================================
// Shared plan & session lifecycle
// ============================================================================

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativePlanOpen(
    JNIEnv *env, jobject self, jbyteArray plan_bytes,
    jlongArray plan_name_out, jobjectArray refusals_out, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->plan_open == NULL || api->plan_free == NULL ||
      api->session_open_plan == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return 0;
  }
  if (plan_bytes == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return 0;
  }

  jsize plan_len = (*env)->GetArrayLength(env, plan_bytes);
  jbyte *plan_ptr = plan_len > 0 ? (*env)->GetByteArrayElements(env, plan_bytes, NULL) : NULL;
  if (plan_len > 0 && plan_ptr == NULL) {
    clear_jni_exception(env);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return 0;
  }

  const size_t refusal_cap = 64u * 1024u;
  uint8_t *refusal_buf = calloc(refusal_cap, 1);
  size_t refusal_len = 0;
  NuxMachinePlan *plan = NULL;
  uint64_t plan_name = 0;

  uint32_t status = api->plan_open(
      (const uint8_t *)plan_ptr, (size_t)plan_len,
      &plan, &plan_name, refusal_buf, refusal_buf != NULL ? refusal_cap : 0u, &refusal_len);

  if (plan_ptr != NULL) (*env)->ReleaseByteArrayElements(env, plan_bytes, plan_ptr, JNI_ABORT);

  if (status == NUX_MACHINE_REFUSED && refusals_out != NULL &&
      (*env)->GetArrayLength(env, refusals_out) > 0 && refusal_buf != NULL && refusal_len > 0) {
    size_t copy_len = refusal_len < refusal_cap ? refusal_len : refusal_cap;
    NuxMachineStr str = {refusal_buf, copy_len};
    jstring text = copy_utf8_string(env, str);
    if (text != NULL) {
      (*env)->SetObjectArrayElement(env, refusals_out, 0, text);
      (*env)->DeleteLocalRef(env, text);
      clear_jni_exception(env);
    }
  }
  free(refusal_buf);

  set_status_out(env, status_out, status);
  if (status != NUX_MACHINE_OK || plan == NULL) return 0;

  if (plan_name_out != NULL && (*env)->GetArrayLength(env, plan_name_out) > 0) {
    jlong jname = (jlong)plan_name;
    (*env)->SetLongArrayRegion(env, plan_name_out, 0, 1, &jname);
    clear_jni_exception(env);
  }
  return to_plan_handle(plan);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativePlanFree(
    JNIEnv *env, jobject self, jlong plan_handle) {
  (void)env;
  (void)self;
  if (plan_handle == 0) return NUX_MACHINE_OK;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->plan_free == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  return (jint)api->plan_free(from_plan_handle(plan_handle));
}

JNIEXPORT jobjectArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativePlanStartEvents(
    JNIEnv *env, jobject self, jlong plan_handle, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->plan_start_count == NULL || api->plan_start_event == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (plan_handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_PLAN);
    return NULL;
  }
  const NuxMachinePlan *plan = from_plan_handle(plan_handle);
  size_t count = 0;
  uint32_t status = api->plan_start_count(plan, &count);
  if (status != NUX_MACHINE_OK || count > (size_t)INT32_MAX) {
    set_status_out(env, status_out, status != NUX_MACHINE_OK ? status : NUX_MACHINE_OUT_OF_RANGE);
    return NULL;
  }
  jclass cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachinePlanStartEvent");
  if (clear_jni_exception(env) || cls == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  jmethodID ctor = (*env)->GetMethodID(env, cls, "<init>", "(Ljava/lang/String;IZ)V");
  jobjectArray out = (ctor != NULL) ? (*env)->NewObjectArray(env, (jsize)count, cls, NULL) : NULL;
  if (clear_jni_exception(env) || out == NULL) {
    (*env)->DeleteLocalRef(env, cls);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  for (size_t i = 0; i < count; i++) {
    NuxMachineStr ev = {NULL, 0};
    uint32_t place = 0;
    status = api->plan_start_event(plan, i, &ev, &place);
    if (status != NUX_MACHINE_OK) {
      (*env)->DeleteLocalRef(env, out);
      (*env)->DeleteLocalRef(env, cls);
      set_status_out(env, status_out, status);
      return NULL;
    }
    jstring jname = copy_utf8_string(env, ev);
    if (clear_jni_exception(env) || jname == NULL) {
      if (jname != NULL) (*env)->DeleteLocalRef(env, jname);
      (*env)->DeleteLocalRef(env, out);
      (*env)->DeleteLocalRef(env, cls);
      set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
      return NULL;
    }
    bool requires = true;
    if (api->plan_start_entry_requires_server_answers != NULL) {
      status = api->plan_start_entry_requires_server_answers(plan, i, &requires);
      if (status != NUX_MACHINE_OK) {
        (*env)->DeleteLocalRef(env, jname);
        (*env)->DeleteLocalRef(env, out);
        (*env)->DeleteLocalRef(env, cls);
        set_status_out(env, status_out, status);
        return NULL;
      }
    }
    jobject item = (*env)->NewObject(
        env, cls, ctor, jname, (jint)place, requires ? JNI_TRUE : JNI_FALSE);
    (*env)->DeleteLocalRef(env, jname);
    if (clear_jni_exception(env) || item == NULL) {
      if (item != NULL) (*env)->DeleteLocalRef(env, item);
      (*env)->DeleteLocalRef(env, out);
      (*env)->DeleteLocalRef(env, cls);
      set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
      return NULL;
    }
    (*env)->SetObjectArrayElement(env, out, (jsize)i, item);
    (*env)->DeleteLocalRef(env, item);
  }
  (*env)->DeleteLocalRef(env, cls);
  set_status_out(env, status_out, NUX_MACHINE_OK);
  return out;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativePlanStartEntryRequiresServerAnswers(
    JNIEnv *env, jobject self, jlong plan_handle, jint start_index, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->plan_start_entry_requires_server_answers == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return JNI_TRUE;
  }
  if (plan_handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_PLAN);
    return JNI_TRUE;
  }
  if (start_index < 0) {
    set_status_out(env, status_out, NUX_MACHINE_OUT_OF_RANGE);
    return JNI_TRUE;
  }
  bool requires = true;
  uint32_t status = api->plan_start_entry_requires_server_answers(
      from_plan_handle(plan_handle), (size_t)start_index, &requires);
  set_status_out(env, status_out, status);
  if (status != NUX_MACHINE_OK) return JNI_TRUE;
  return requires ? JNI_TRUE : JNI_FALSE;
}

static jlong session_open_plan_common(
    JNIEnv *env, bool standalone, jlong plan_handle,
    jlongArray plan_name_out, jobjectArray refusals_out, jintArray status_out) {
  const MachineApi *api = ensure_machine_api();
  if (api == NULL ||
      (standalone ? api->session_open_plan_standalone == NULL : api->session_open_plan == NULL)) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return 0;
  }
  if (plan_handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_PLAN);
    return 0;
  }

  const size_t refusal_cap = 64u * 1024u;
  uint8_t *refusal_buf = calloc(refusal_cap, 1);
  size_t refusal_len = 0;
  NuxMachineSession *session = NULL;
  uint64_t plan_name = 0;
  const NuxMachinePlan *plan = from_plan_handle(plan_handle);

  uint32_t status = standalone
      ? api->session_open_plan_standalone(
            plan, &session, &plan_name, refusal_buf, refusal_buf != NULL ? refusal_cap : 0u,
            &refusal_len)
      : api->session_open_plan(
            plan, &session, &plan_name, refusal_buf, refusal_buf != NULL ? refusal_cap : 0u,
            &refusal_len);

  if (status == NUX_MACHINE_REFUSED && refusals_out != NULL &&
      (*env)->GetArrayLength(env, refusals_out) > 0 && refusal_buf != NULL && refusal_len > 0) {
    size_t copy_len = refusal_len < refusal_cap ? refusal_len : refusal_cap;
    NuxMachineStr str = {refusal_buf, copy_len};
    jstring text = copy_utf8_string(env, str);
    if (text != NULL) {
      (*env)->SetObjectArrayElement(env, refusals_out, 0, text);
      (*env)->DeleteLocalRef(env, text);
      clear_jni_exception(env);
    }
  }
  free(refusal_buf);

  set_status_out(env, status_out, status);
  if (status != NUX_MACHINE_OK || session == NULL) return 0;

  SessionBox *box = calloc(1, sizeof(*box));
  if (box == NULL) {
    api->session_free(session);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return 0;
  }
  box->session = session;
  if (plan_name_out != NULL && (*env)->GetArrayLength(env, plan_name_out) > 0) {
    jlong jname = (jlong)plan_name;
    (*env)->SetLongArrayRegion(env, plan_name_out, 0, 1, &jname);
    clear_jni_exception(env);
  }
  return to_box_handle(box);
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSessionOpenPlan(
    JNIEnv *env, jobject self, jlong plan_handle,
    jlongArray plan_name_out, jobjectArray refusals_out, jintArray status_out) {
  (void)self;
  return session_open_plan_common(env, false, plan_handle, plan_name_out, refusals_out, status_out);
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSessionOpenPlanStandalone(
    JNIEnv *env, jobject self, jlong plan_handle,
    jlongArray plan_name_out, jobjectArray refusals_out, jintArray status_out) {
  (void)self;
  return session_open_plan_common(env, true, plan_handle, plan_name_out, refusals_out, status_out);
}

static jlong session_open_common(
    JNIEnv *env, bool standalone, jbyteArray plan_bytes,
    jlongArray plan_name_out, jobjectArray refusals_out, jintArray status_out) {
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || (standalone && api->session_open_standalone == NULL)) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return 0;
  }
  if (plan_bytes == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return 0;
  }

  jsize plan_len = (*env)->GetArrayLength(env, plan_bytes);
  jbyte *plan_ptr = plan_len > 0 ? (*env)->GetByteArrayElements(env, plan_bytes, NULL) : NULL;
  if (plan_len > 0 && plan_ptr == NULL) {
    clear_jni_exception(env);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return 0;
  }

  const size_t refusal_cap = 64u * 1024u;
  uint8_t *refusal_buf = calloc(refusal_cap, 1);
  size_t refusal_len = 0;
  NuxMachineSession *session = NULL;
  uint64_t plan_name = 0;

  uint32_t status = standalone
      ? api->session_open_standalone(
            (const uint8_t *)plan_ptr, (size_t)plan_len,
            &session, &plan_name, refusal_buf, refusal_buf != NULL ? refusal_cap : 0u, &refusal_len)
      : api->session_open(
            (const uint8_t *)plan_ptr, (size_t)plan_len,
            &session, &plan_name, refusal_buf, refusal_buf != NULL ? refusal_cap : 0u, &refusal_len);

  if (plan_ptr != NULL) (*env)->ReleaseByteArrayElements(env, plan_bytes, plan_ptr, JNI_ABORT);

  if (status == NUX_MACHINE_REFUSED && refusals_out != NULL &&
      (*env)->GetArrayLength(env, refusals_out) > 0 && refusal_buf != NULL && refusal_len > 0) {
    size_t copy_len = refusal_len < refusal_cap ? refusal_len : refusal_cap;
    NuxMachineStr str = {refusal_buf, copy_len};
    jstring text = copy_utf8_string(env, str);
    if (text != NULL) {
      (*env)->SetObjectArrayElement(env, refusals_out, 0, text);
      (*env)->DeleteLocalRef(env, text);
      clear_jni_exception(env);
    }
  }
  free(refusal_buf);

  set_status_out(env, status_out, status);
  if (status != NUX_MACHINE_OK || session == NULL) return 0;

  SessionBox *box = calloc(1, sizeof(*box));
  if (box == NULL) {
    api->session_free(session);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return 0;
  }
  box->session = session;
  if (plan_name_out != NULL && (*env)->GetArrayLength(env, plan_name_out) > 0) {
    jlong jname = (jlong)plan_name;
    (*env)->SetLongArrayRegion(env, plan_name_out, 0, 1, &jname);
    clear_jni_exception(env);
  }
  return to_box_handle(box);
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSessionOpen(
    JNIEnv *env, jobject self, jbyteArray plan_bytes,
    jlongArray plan_name_out, jobjectArray refusals_out, jintArray status_out) {
  (void)self;
  return session_open_common(env, false, plan_bytes, plan_name_out, refusals_out, status_out);
}

JNIEXPORT jlong JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSessionOpenStandalone(
    JNIEnv *env, jobject self, jbyteArray plan_bytes,
    jlongArray plan_name_out, jobjectArray refusals_out, jintArray status_out) {
  (void)self;
  return session_open_common(env, true, plan_bytes, plan_name_out, refusals_out, status_out);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeTakeRoundRefusal(
    JNIEnv *env, jobject self, jlong handle, jintArray refusal_status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->take_round_refusal == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  uint32_t refusal_status = NUX_MACHINE_OK;
  uint32_t status = api->take_round_refusal(from_box_handle(handle)->session, &refusal_status);
  if (status == NUX_MACHINE_OK && refusal_status_out != NULL &&
      (*env)->GetArrayLength(env, refusal_status_out) > 0) {
    jint out_val = (jint)refusal_status;
    (*env)->SetIntArrayRegion(env, refusal_status_out, 0, 1, &out_val);
    clear_jni_exception(env);
  }
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeResume(
    JNIEnv *env, jobject self, jlong handle, jlong now_millis, jbooleanArray resumed_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->resume == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  bool resumed = false;
  uint32_t status = api->resume(from_box_handle(handle)->session, (int64_t)now_millis, &resumed);
  if (status == NUX_MACHINE_OK && resumed_out != NULL &&
      (*env)->GetArrayLength(env, resumed_out) > 0) {
    jboolean out_val = resumed ? JNI_TRUE : JNI_FALSE;
    (*env)->SetBooleanArrayRegion(env, resumed_out, 0, 1, &out_val);
    clear_jni_exception(env);
  }
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSessionFree(
    JNIEnv *env, jobject self, jlong handle) {
  (void)self;
  if (handle == 0) return NUX_MACHINE_OK;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  SessionBox *box = from_box_handle(handle);
  uint32_t status = api->session_free(box->session);
  if (status != NUX_MACHINE_BUSY) {
    free_clock_box(env, box->clock_box);
    box->clock_box = NULL;
    box->session = NULL;
    free(box);
  }
  return (jint)status;
}

// ============================================================================
// Plan & World
// ============================================================================

JNIEXPORT jobjectArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeStartEvents(
    JNIEnv *env, jobject self, jlong handle, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return NULL;
  }
  SessionBox *box = from_box_handle(handle);
  size_t count = 0;
  uint32_t status = api->start_count(box->session, &count);
  if (status != NUX_MACHINE_OK || count > (size_t)INT32_MAX) {
    set_status_out(env, status_out, status != NUX_MACHINE_OK ? status : NUX_MACHINE_OUT_OF_RANGE);
    return NULL;
  }
  jclass cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineStartEvent");
  if (clear_jni_exception(env) || cls == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  jmethodID ctor = (*env)->GetMethodID(env, cls, "<init>", "(Ljava/lang/String;II)V");
  jobjectArray out = (ctor != NULL) ? (*env)->NewObjectArray(env, (jsize)count, cls, NULL) : NULL;
  if (clear_jni_exception(env) || out == NULL) {
    (*env)->DeleteLocalRef(env, cls);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  for (size_t i = 0; i < count; i++) {
    NuxMachineStr ev = {NULL, 0};
    uint32_t place = 0;
    status = api->start_event(box->session, i, &ev, &place);
    if (status != NUX_MACHINE_OK) {
      (*env)->DeleteLocalRef(env, out);
      (*env)->DeleteLocalRef(env, cls);
      set_status_out(env, status_out, status);
      return NULL;
    }
    uint32_t entry_surface = NUX_MACHINE_ENTRY_SURFACE_CLIENT;
    status = api->start_entry_surface(box->session, i, &entry_surface);
    if (status != NUX_MACHINE_OK) {
      (*env)->DeleteLocalRef(env, out);
      (*env)->DeleteLocalRef(env, cls);
      set_status_out(env, status_out, status);
      return NULL;
    }
    jstring jname = copy_utf8_string(env, ev);
    jobject item = (jname != NULL)
                       ? (*env)->NewObject(env, cls, ctor, jname, (jint)place, (jint)entry_surface)
                       : NULL;
    if (jname != NULL) (*env)->DeleteLocalRef(env, jname);
    if (clear_jni_exception(env) || item == NULL) {
      if (item != NULL) (*env)->DeleteLocalRef(env, item);
      (*env)->DeleteLocalRef(env, out);
      (*env)->DeleteLocalRef(env, cls);
      set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
      return NULL;
    }
    (*env)->SetObjectArrayElement(env, out, (jsize)i, item);
    (*env)->DeleteLocalRef(env, item);
  }
  (*env)->DeleteLocalRef(env, cls);
  set_status_out(env, status_out, NUX_MACHINE_OK);
  return out;
}

JNIEXPORT jintArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeStartEntryClientReads(
    JNIEnv *env, jobject self, jlong handle, jint start_index, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return NULL;
  }
  if (start_index < 0) {
    set_status_out(env, status_out, NUX_MACHINE_OUT_OF_RANGE);
    return NULL;
  }
  if (api->start_entry_client_reads == NULL) {
    jintArray empty = (*env)->NewIntArray(env, 0);
    if (clear_jni_exception(env) || empty == NULL) {
      set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
      return NULL;
    }
    set_status_out(env, status_out, NUX_MACHINE_OK);
    return empty;
  }
  SessionBox *box = from_box_handle(handle);
  size_t count = 0;
  uint32_t status =
      api->start_entry_client_reads(box->session, (size_t)start_index, NULL, 0, &count);
  if (status != NUX_MACHINE_OK || count > (size_t)INT32_MAX) {
    set_status_out(env, status_out,
                   status != NUX_MACHINE_OK ? status : NUX_MACHINE_OUT_OF_RANGE);
    return NULL;
  }
  jintArray out = (*env)->NewIntArray(env, (jsize)count);
  if (clear_jni_exception(env) || out == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  if (count == 0) {
    set_status_out(env, status_out, NUX_MACHINE_OK);
    return out;
  }
  uint32_t *raw_ids = (uint32_t *)calloc(count, sizeof(uint32_t));
  jint *j_ids = (jint *)calloc(count, sizeof(jint));
  if (raw_ids == NULL || j_ids == NULL) {
    free(raw_ids);
    free(j_ids);
    (*env)->DeleteLocalRef(env, out);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  size_t filled_count = 0;
  status = api->start_entry_client_reads(box->session, (size_t)start_index, raw_ids, count,
                                         &filled_count);
  if (status != NUX_MACHINE_OK) {
    free(raw_ids);
    free(j_ids);
    (*env)->DeleteLocalRef(env, out);
    set_status_out(env, status_out, status);
    return NULL;
  }
  size_t copy_len = filled_count < count ? filled_count : count;
  for (size_t i = 0; i < copy_len; i++) {
    j_ids[i] = (jint)raw_ids[i];
  }
  (*env)->SetIntArrayRegion(env, out, 0, (jsize)copy_len, j_ids);
  free(raw_ids);
  free(j_ids);
  if (clear_jni_exception(env)) {
    (*env)->DeleteLocalRef(env, out);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  set_status_out(env, status_out, NUX_MACHINE_OK);
  return out;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeStartEntryRequiresServerAnswers(
    JNIEnv *env, jobject self, jlong handle, jint start_index, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->start_entry_requires_server_answers == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return JNI_TRUE;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return JNI_TRUE;
  }
  if (start_index < 0) {
    set_status_out(env, status_out, NUX_MACHINE_OUT_OF_RANGE);
    return JNI_TRUE;
  }
  bool requires = true;
  uint32_t status = api->start_entry_requires_server_answers(
      from_box_handle(handle)->session, (size_t)start_index, &requires);
  set_status_out(env, status_out, status);
  if (status != NUX_MACHINE_OK) return JNI_TRUE;
  return requires ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeStartEntryServerReadsReady(
    JNIEnv *env, jobject self, jlong handle, jint start_index, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->start_entry_server_reads_ready == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return JNI_FALSE;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return JNI_FALSE;
  }
  if (start_index < 0) {
    set_status_out(env, status_out, NUX_MACHINE_OUT_OF_RANGE);
    return JNI_FALSE;
  }
  bool ready = false;
  uint32_t status = api->start_entry_server_reads_ready(
      from_box_handle(handle)->session, (size_t)start_index, &ready);
  set_status_out(env, status_out, status);
  if (status != NUX_MACHINE_OK) return JNI_FALSE;
  return ready ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeRecordOpen(
    JNIEnv *env, jobject self, jlong handle, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return JNI_FALSE;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return JNI_FALSE;
  }
  bool open = false;
  uint32_t status = api->record_open(from_box_handle(handle)->session, &open);
  set_status_out(env, status_out, status);
  return (status == NUX_MACHINE_OK && open) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSetClock(
    JNIEnv *env, jobject self, jlong handle, jobject callback, jlong now_millis) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0 || callback == NULL) return NUX_MACHINE_NULL_ARGUMENT;
  SessionBox *box = from_box_handle(handle);

  ClockBox *new_clock = calloc(1, sizeof(*new_clock));
  if (new_clock == NULL) return NUX_MACHINE_NULL_ARGUMENT;
  if ((*env)->GetJavaVM(env, &new_clock->vm) != JNI_OK) {
    free(new_clock);
    return NUX_MACHINE_NULL_ARGUMENT;
  }
  jclass cls = (*env)->GetObjectClass(env, callback);
  if (cls == NULL) {
    free(new_clock);
    return NUX_MACHINE_NULL_ARGUMENT;
  }
  new_clock->next_time_of_day = (*env)->GetMethodID(env, cls, "nextTimeOfDay", "(JII)J");
  (*env)->DeleteLocalRef(env, cls);
  if (clear_jni_exception(env) || new_clock->next_time_of_day == NULL) {
    free(new_clock);
    return NUX_MACHINE_NULL_ARGUMENT;
  }
  new_clock->callback = (*env)->NewGlobalRef(env, callback);
  if (new_clock->callback == NULL) {
    free(new_clock);
    return NUX_MACHINE_NULL_ARGUMENT;
  }

  NuxMachineClock c_clock;
  memset(&c_clock, 0, sizeof(c_clock));
  c_clock.struct_size = (uint32_t)sizeof(c_clock);
  c_clock.context = new_clock;
  c_clock.next_time_of_day = clock_next_time_of_day;

  uint32_t status = api->clock(box->session, &c_clock, (int64_t)now_millis);
  if (status == NUX_MACHINE_OK || status == NUX_MACHINE_FAULTED) {
    ClockBox *old = box->clock_box;
    box->clock_box = new_clock;
    free_clock_box(env, old);
  } else {
    free_clock_box(env, new_clock);
  }
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSetOnline(
    JNIEnv *env, jobject self, jlong handle, jboolean online, jlong now_millis) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  return (jint)api->online(from_box_handle(handle)->session, online == JNI_TRUE, (int64_t)now_millis);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSetClear(
    JNIEnv *env, jobject self, jlong handle, jboolean clear, jlong now_millis) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  return (jint)api->clear(from_box_handle(handle)->session, clear == JNI_TRUE, (int64_t)now_millis);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSetPresence(
    JNIEnv *env, jobject self, jlong handle, jboolean here, jlong now_millis) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  return (jint)api->presence(from_box_handle(handle)->session, here == JNI_TRUE, (int64_t)now_millis);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSetEnvironment(
    JNIEnv *env, jobject self, jlong handle, jboolean dark, jboolean platform_controls,
    jdouble text_size, jdoubleArray style_sizes, jdoubleArray style_weights,
    jboolean reduce_motion, jbyteArray locale_utf8, jbyteArray platform_utf8,
    jboolean supports_haptics, jlong now_millis) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  if (style_sizes == NULL || style_weights == NULL ||
      (*env)->GetArrayLength(env, style_sizes) != NUX_MACHINE_TEXT_STYLE_COUNT ||
      (*env)->GetArrayLength(env, style_weights) != NUX_MACHINE_TEXT_STYLE_COUNT) {
    return NUX_MACHINE_ENVIRONMENT_DOES_NOT_FIT;
  }

  NuxMachineEnvironment env_val;
  memset(&env_val, 0, sizeof(env_val));
  env_val.struct_size = (uint32_t)sizeof(env_val);
  env_val.dark = (dark == JNI_TRUE);
  env_val.platform_controls = (platform_controls == JNI_TRUE);
  env_val.text_size = (double)text_size;
  env_val.reduce_motion = (reduce_motion == JNI_TRUE);
  env_val.supports_haptics = (supports_haptics == JNI_TRUE);

  jdouble sizes[NUX_MACHINE_TEXT_STYLE_COUNT];
  jdouble weights[NUX_MACHINE_TEXT_STYLE_COUNT];
  (*env)->GetDoubleArrayRegion(env, style_sizes, 0, NUX_MACHINE_TEXT_STYLE_COUNT, sizes);
  (*env)->GetDoubleArrayRegion(env, style_weights, 0, NUX_MACHINE_TEXT_STYLE_COUNT, weights);
  if (clear_jni_exception(env)) return NUX_MACHINE_ENVIRONMENT_DOES_NOT_FIT;
  for (int i = 0; i < NUX_MACHINE_TEXT_STYLE_COUNT; i++) {
    env_val.style_sizes[i] = (double)sizes[i];
    env_val.style_weights[i] = (double)weights[i];
  }

  jsize locale_len = (locale_utf8 != NULL) ? (*env)->GetArrayLength(env, locale_utf8) : 0;
  jsize platform_len = (platform_utf8 != NULL) ? (*env)->GetArrayLength(env, platform_utf8) : 0;
  jbyte *locale_ptr =
      (locale_len > 0) ? (*env)->GetByteArrayElements(env, locale_utf8, NULL) : NULL;
  if (clear_jni_exception(env) || (locale_len > 0 && locale_ptr == NULL)) {
    if (locale_ptr != NULL) (*env)->ReleaseByteArrayElements(env, locale_utf8, locale_ptr, JNI_ABORT);
    return NUX_MACHINE_ENVIRONMENT_DOES_NOT_FIT;
  }
  jbyte *platform_ptr =
      (platform_len > 0) ? (*env)->GetByteArrayElements(env, platform_utf8, NULL) : NULL;
  if (clear_jni_exception(env) || (platform_len > 0 && platform_ptr == NULL)) {
    if (locale_ptr != NULL) (*env)->ReleaseByteArrayElements(env, locale_utf8, locale_ptr, JNI_ABORT);
    if (platform_ptr != NULL) {
      (*env)->ReleaseByteArrayElements(env, platform_utf8, platform_ptr, JNI_ABORT);
    }
    return NUX_MACHINE_ENVIRONMENT_DOES_NOT_FIT;
  }

  env_val.locale.ptr = (const uint8_t *)locale_ptr;
  env_val.locale.len = (size_t)locale_len;
  env_val.platform.ptr = (const uint8_t *)platform_ptr;
  env_val.platform.len = (size_t)platform_len;

  uint32_t status =
      api->environment(from_box_handle(handle)->session, &env_val, (int64_t)now_millis);
  if (locale_ptr != NULL) (*env)->ReleaseByteArrayElements(env, locale_utf8, locale_ptr, JNI_ABORT);
  if (platform_ptr != NULL) {
    (*env)->ReleaseByteArrayElements(env, platform_utf8, platform_ptr, JNI_ABORT);
  }
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSetPlace(
    JNIEnv *env, jobject self, jlong handle, jlong instance, jdouble inset_top,
    jdouble inset_right, jdouble inset_bottom, jdouble inset_left, jdouble width, jdouble height,
    jlong now_millis) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  NuxMachinePlace place;
  memset(&place, 0, sizeof(place));
  place.struct_size = (uint32_t)sizeof(place);
  place.inset_top = (double)inset_top;
  place.inset_right = (double)inset_right;
  place.inset_bottom = (double)inset_bottom;
  place.inset_left = (double)inset_left;
  place.width = (double)width;
  place.height = (double)height;
  return (jint)api->place(from_box_handle(handle)->session, (uint64_t)instance, &place,
                          (int64_t)now_millis);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSetNow(
    JNIEnv *env, jobject self, jlong handle, jlong now_millis) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  return (jint)api->set_now(from_box_handle(handle)->session, (int64_t)now_millis);
}

// ============================================================================
// Deliveries: start, closed, hostFault, reply, wake, copy, swipe, navigate
// ============================================================================

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeStartWith(
    JNIEnv *env, jobject self, jlong handle, jbyteArray event_utf8, jobjectArray names_utf8,
    jintArray kinds, jbooleanArray bools, jdoubleArray numbers, jobjectArray texts_utf8,
    jlong now_millis, jobjectArray declined_out, jobjectArray dropped_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0 || event_utf8 == NULL) return NUX_MACHINE_NULL_ARGUMENT;

  jsize ev_len = (*env)->GetArrayLength(env, event_utf8);
  jbyte *ev_ptr = ev_len > 0 ? (*env)->GetByteArrayElements(env, event_utf8, NULL) : NULL;
  if (ev_len > 0 && ev_ptr == NULL) return NUX_MACHINE_NULL_ARGUMENT;

  jsize count = (kinds != NULL) ? (*env)->GetArrayLength(env, kinds) : 0;
  NuxMachineNamedValue *values = NULL;
  jbyteArray *name_arrs = NULL;
  jbyte **name_ptrs = NULL;
  jbyteArray *text_arrs = NULL;
  jbyte **text_ptrs = NULL;
  jint *kind_elems = NULL;
  jboolean *bool_elems = NULL;
  jdouble *num_elems = NULL;
  bool ok = true;

  if (count > 0) {
    if (names_utf8 == NULL || bools == NULL || numbers == NULL || texts_utf8 == NULL ||
        (*env)->GetArrayLength(env, names_utf8) != count ||
        (*env)->GetArrayLength(env, bools) != count ||
        (*env)->GetArrayLength(env, numbers) != count ||
        (*env)->GetArrayLength(env, texts_utf8) != count) {
      ok = false;
    } else {
      values = calloc((size_t)count, sizeof(NuxMachineNamedValue));
      name_arrs = calloc((size_t)count, sizeof(jbyteArray));
      name_ptrs = calloc((size_t)count, sizeof(jbyte *));
      text_arrs = calloc((size_t)count, sizeof(jbyteArray));
      text_ptrs = calloc((size_t)count, sizeof(jbyte *));
      kind_elems = (*env)->GetIntArrayElements(env, kinds, NULL);
      bool_elems = (*env)->GetBooleanArrayElements(env, bools, NULL);
      num_elems = (*env)->GetDoubleArrayElements(env, numbers, NULL);
      if (values == NULL || name_arrs == NULL || name_ptrs == NULL || text_arrs == NULL ||
          text_ptrs == NULL || kind_elems == NULL || bool_elems == NULL || num_elems == NULL) {
        ok = false;
      } else {
        for (jsize i = 0; i < count; i++) {
          jbyteArray n_arr = (jbyteArray)(*env)->GetObjectArrayElement(env, names_utf8, i);
          jbyteArray t_arr = (jbyteArray)(*env)->GetObjectArrayElement(env, texts_utf8, i);
          if (clear_jni_exception(env)) {
            ok = false;
            break;
          }
          name_arrs[i] = n_arr;
          text_arrs[i] = t_arr;
          if (n_arr != NULL) {
            jsize nlen = (*env)->GetArrayLength(env, n_arr);
            if (nlen > 0) {
              name_ptrs[i] = (*env)->GetByteArrayElements(env, n_arr, NULL);
              if (name_ptrs[i] == NULL) {
                ok = false;
                break;
              }
              values[i].name.ptr = (const uint8_t *)name_ptrs[i];
              values[i].name.len = (size_t)nlen;
            }
          }
          values[i].value.kind = (uint32_t)kind_elems[i];
          values[i].value.boolean = (bool_elems[i] == JNI_TRUE);
          values[i].value.number = (double)num_elems[i];
          if (t_arr != NULL) {
            jsize tlen = (*env)->GetArrayLength(env, t_arr);
            if (tlen > 0) {
              text_ptrs[i] = (*env)->GetByteArrayElements(env, t_arr, NULL);
              if (text_ptrs[i] == NULL) {
                ok = false;
                break;
              }
              values[i].value.text.ptr = (const uint8_t *)text_ptrs[i];
              values[i].value.text.len = (size_t)tlen;
            }
          }
        }
      }
    }
  }

  uint32_t status = NUX_MACHINE_NULL_ARGUMENT;
  NuxMachineStr declined = {NULL, 0};
  NuxMachineStr dropped = {NULL, 0};
  if (ok) {
    NuxMachineStr event_str = {(const uint8_t *)ev_ptr, (size_t)ev_len};
    status = api->start_with(from_box_handle(handle)->session, event_str, values, (size_t)count,
                             (int64_t)now_millis, &declined, &dropped);
    if (declined_out != NULL && (*env)->GetArrayLength(env, declined_out) > 0 &&
        declined.ptr != NULL && declined.len > 0) {
      jstring jdec = copy_utf8_string(env, declined);
      if (jdec != NULL) {
        (*env)->SetObjectArrayElement(env, declined_out, 0, jdec);
        (*env)->DeleteLocalRef(env, jdec);
        clear_jni_exception(env);
      }
    }
    if (dropped_out != NULL && (*env)->GetArrayLength(env, dropped_out) > 0 &&
        dropped.ptr != NULL && dropped.len > 0) {
      jstring jdrop = copy_utf8_string(env, dropped);
      if (jdrop != NULL) {
        (*env)->SetObjectArrayElement(env, dropped_out, 0, jdrop);
        (*env)->DeleteLocalRef(env, jdrop);
        clear_jni_exception(env);
      }
    }
  }

  if (count > 0) {
    for (jsize i = 0; i < count; i++) {
      if (name_ptrs != NULL && name_ptrs[i] != NULL) {
        (*env)->ReleaseByteArrayElements(env, name_arrs[i], name_ptrs[i], JNI_ABORT);
      }
      if (name_arrs != NULL && name_arrs[i] != NULL) (*env)->DeleteLocalRef(env, name_arrs[i]);
      if (text_ptrs != NULL && text_ptrs[i] != NULL) {
        (*env)->ReleaseByteArrayElements(env, text_arrs[i], text_ptrs[i], JNI_ABORT);
      }
      if (text_arrs != NULL && text_arrs[i] != NULL) (*env)->DeleteLocalRef(env, text_arrs[i]);
    }
    if (kind_elems != NULL) (*env)->ReleaseIntArrayElements(env, kinds, kind_elems, JNI_ABORT);
    if (bool_elems != NULL) (*env)->ReleaseBooleanArrayElements(env, bools, bool_elems, JNI_ABORT);
    if (num_elems != NULL) (*env)->ReleaseDoubleArrayElements(env, numbers, num_elems, JNI_ABORT);
    free(text_ptrs);
    free(text_arrs);
    free(name_ptrs);
    free(name_arrs);
    free(values);
  }
  if (ev_ptr != NULL) (*env)->ReleaseByteArrayElements(env, event_utf8, ev_ptr, JNI_ABORT);
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeDeclinedReason(
    JNIEnv *env, jobject self, jlong handle, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return 0;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return 0;
  }
  uint32_t reason = 0;
  uint32_t status = api->declined_reason(from_box_handle(handle)->session, &reason);
  set_status_out(env, status_out, status);
  return (jint)reason;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeClosed(
    JNIEnv *env, jobject self, jlong handle, jlong instance, jlong now_millis) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  return (jint)api->closed(from_box_handle(handle)->session, (uint64_t)instance,
                           (int64_t)now_millis);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeHostFault(
    JNIEnv *env, jobject self, jlong handle, jint code) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  return (jint)api->host_fault(from_box_handle(handle)->session, (uint32_t)code);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeReply(
    JNIEnv *env, jobject self, jlong handle, jlong record, jint generation, jlong counter,
    jintArray kinds, jbooleanArray bools, jdoubleArray numbers, jobjectArray texts_utf8,
    jboolean has_failure, jint failure_code, jbyteArray failure_reason_utf8,
    jbyteArray failure_message_utf8, jlong now_millis) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;

  NuxMachineCallId call_id = {(uint64_t)record, (uint32_t)generation, (uint64_t)counter};
  if (has_failure == JNI_TRUE) {
    jsize rlen = (failure_reason_utf8 != NULL) ? (*env)->GetArrayLength(env, failure_reason_utf8) : 0;
    jsize mlen = (failure_message_utf8 != NULL) ? (*env)->GetArrayLength(env, failure_message_utf8) : 0;
    jbyte *rptr = rlen > 0 ? (*env)->GetByteArrayElements(env, failure_reason_utf8, NULL) : NULL;
    jbyte *mptr = mlen > 0 ? (*env)->GetByteArrayElements(env, failure_message_utf8, NULL) : NULL;
    NuxMachineFailure fail;
    memset(&fail, 0, sizeof(fail));
    fail.code = (uint32_t)failure_code;
    fail.reason.ptr = (const uint8_t *)rptr;
    fail.reason.len = (size_t)rlen;
    fail.message.ptr = (const uint8_t *)mptr;
    fail.message.len = (size_t)mlen;
    uint32_t status = api->reply(from_box_handle(handle)->session, call_id, NULL, 0, &fail,
                                 (int64_t)now_millis);
    if (rptr != NULL) (*env)->ReleaseByteArrayElements(env, failure_reason_utf8, rptr, JNI_ABORT);
    if (mptr != NULL) (*env)->ReleaseByteArrayElements(env, failure_message_utf8, mptr, JNI_ABORT);
    return (jint)status;
  }

  jsize count = (kinds != NULL) ? (*env)->GetArrayLength(env, kinds) : 0;
  NuxMachineValue *fields = NULL;
  jbyteArray *text_arrs = NULL;
  jbyte **text_ptrs = NULL;
  jint *kind_elems = NULL;
  jboolean *bool_elems = NULL;
  jdouble *num_elems = NULL;
  bool ok = true;

  if (count > 0) {
    if (bools == NULL || numbers == NULL || texts_utf8 == NULL ||
        (*env)->GetArrayLength(env, bools) != count ||
        (*env)->GetArrayLength(env, numbers) != count ||
        (*env)->GetArrayLength(env, texts_utf8) != count) {
      ok = false;
    } else {
      fields = calloc((size_t)count, sizeof(NuxMachineValue));
      text_arrs = calloc((size_t)count, sizeof(jbyteArray));
      text_ptrs = calloc((size_t)count, sizeof(jbyte *));
      kind_elems = (*env)->GetIntArrayElements(env, kinds, NULL);
      bool_elems = (*env)->GetBooleanArrayElements(env, bools, NULL);
      num_elems = (*env)->GetDoubleArrayElements(env, numbers, NULL);
      if (fields == NULL || text_arrs == NULL || text_ptrs == NULL || kind_elems == NULL ||
          bool_elems == NULL || num_elems == NULL) {
        ok = false;
      } else {
        for (jsize i = 0; i < count; i++) {
          fields[i].kind = (uint32_t)kind_elems[i];
          fields[i].boolean = (bool_elems[i] == JNI_TRUE);
          fields[i].number = (double)num_elems[i];
          jbyteArray t_arr = (jbyteArray)(*env)->GetObjectArrayElement(env, texts_utf8, i);
          if (clear_jni_exception(env)) {
            ok = false;
            break;
          }
          text_arrs[i] = t_arr;
          if (t_arr != NULL) {
            jsize tlen = (*env)->GetArrayLength(env, t_arr);
            if (tlen > 0) {
              text_ptrs[i] = (*env)->GetByteArrayElements(env, t_arr, NULL);
              if (text_ptrs[i] == NULL) {
                ok = false;
                break;
              }
              fields[i].text.ptr = (const uint8_t *)text_ptrs[i];
              fields[i].text.len = (size_t)tlen;
            }
          }
        }
      }
    }
  }

  uint32_t status = ok ? api->reply(from_box_handle(handle)->session, call_id, fields,
                                    (size_t)count, NULL, (int64_t)now_millis)
                       : NUX_MACHINE_REPLY_DOES_NOT_FIT;

  if (count > 0) {
    for (jsize i = 0; i < count; i++) {
      if (text_ptrs != NULL && text_ptrs[i] != NULL) {
        (*env)->ReleaseByteArrayElements(env, text_arrs[i], text_ptrs[i], JNI_ABORT);
      }
      if (text_arrs != NULL && text_arrs[i] != NULL) (*env)->DeleteLocalRef(env, text_arrs[i]);
    }
    if (kind_elems != NULL) (*env)->ReleaseIntArrayElements(env, kinds, kind_elems, JNI_ABORT);
    if (bool_elems != NULL) (*env)->ReleaseBooleanArrayElements(env, bools, bool_elems, JNI_ABORT);
    if (num_elems != NULL) (*env)->ReleaseDoubleArrayElements(env, numbers, num_elems, JNI_ABORT);
    free(text_ptrs);
    free(text_arrs);
    free(fields);
  }
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeWake(
    JNIEnv *env, jobject self, jlong handle, jlong now_millis) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  return (jint)api->wake(from_box_handle(handle)->session, (int64_t)now_millis);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeCopy(
    JNIEnv *env, jobject self, jlong handle, jbyteArray bytes, jlong now_millis) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  jsize len = (bytes != NULL) ? (*env)->GetArrayLength(env, bytes) : 0;
  jbyte *ptr = len > 0 ? (*env)->GetByteArrayElements(env, bytes, NULL) : NULL;
  if (len > 0 && ptr == NULL) return NUX_MACHINE_NULL_ARGUMENT;
  uint32_t status = api->copy(from_box_handle(handle)->session, (const uint8_t *)ptr, (size_t)len,
                              (int64_t)now_millis);
  if (ptr != NULL) (*env)->ReleaseByteArrayElements(env, bytes, ptr, JNI_ABORT);
  return (jint)status;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeNavigateWould(
    JNIEnv *env, jobject self, jlong handle, jbyteArray address_utf8, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return JNI_FALSE;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return JNI_FALSE;
  }
  jsize len = (address_utf8 != NULL) ? (*env)->GetArrayLength(env, address_utf8) : 0;
  jbyte *ptr = len > 0 ? (*env)->GetByteArrayElements(env, address_utf8, NULL) : NULL;
  bool takes = false;
  uint32_t status = api->navigate_would(from_box_handle(handle)->session, (const uint8_t *)ptr,
                                        (size_t)len, &takes);
  if (ptr != NULL) (*env)->ReleaseByteArrayElements(env, address_utf8, ptr, JNI_ABORT);
  set_status_out(env, status_out, status);
  return (status == NUX_MACHINE_OK && takes) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeNavigate(
    JNIEnv *env, jobject self, jlong handle, jbyteArray address_utf8, jlong now_millis,
    jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return JNI_FALSE;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return JNI_FALSE;
  }
  jsize len = (address_utf8 != NULL) ? (*env)->GetArrayLength(env, address_utf8) : 0;
  jbyte *ptr = len > 0 ? (*env)->GetByteArrayElements(env, address_utf8, NULL) : NULL;
  bool taken = false;
  uint32_t status = api->navigate(from_box_handle(handle)->session, (const uint8_t *)ptr,
                                  (size_t)len, (int64_t)now_millis, &taken);
  if (ptr != NULL) (*env)->ReleaseByteArrayElements(env, address_utf8, ptr, JNI_ABORT);
  set_status_out(env, status_out, status);
  return (status == NUX_MACHINE_OK && taken) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSwipeWould(
    JNIEnv *env, jobject self, jlong handle, jint index, jint gesture, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return 0;
  }
  if (handle == 0 || index < 0) {
    set_status_out(env, status_out, NUX_MACHINE_OUT_OF_RANGE);
    return 0;
  }
  uint32_t does = 0;
  uint32_t status = api->swipe_would(from_box_handle(handle)->session, (size_t)index,
                                     (uint32_t)gesture, &does);
  set_status_out(env, status_out, status);
  return (jint)does;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSwipe(
    JNIEnv *env, jobject self, jlong handle, jint index, jint gesture, jlong now_millis,
    jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return 0;
  }
  if (handle == 0 || index < 0) {
    set_status_out(env, status_out, NUX_MACHINE_OUT_OF_RANGE);
    return 0;
  }
  uint32_t did = 0;
  uint32_t status = api->swipe(from_box_handle(handle)->session, (size_t)index, (uint32_t)gesture,
                               (int64_t)now_millis, &did);
  set_status_out(env, status_out, status);
  return (jint)did;
}

// ============================================================================
// Device & Server persistence / sync
// ============================================================================

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeRestore(
    JNIEnv *env, jobject self, jlong handle, jbyteArray bytes) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  jsize len = (bytes != NULL) ? (*env)->GetArrayLength(env, bytes) : 0;
  jbyte *ptr = len > 0 ? (*env)->GetByteArrayElements(env, bytes, NULL) : NULL;
  uint32_t status = api->restore(from_box_handle(handle)->session, (const uint8_t *)ptr, (size_t)len);
  if (ptr != NULL) (*env)->ReleaseByteArrayElements(env, bytes, ptr, JNI_ABORT);
  return (jint)status;
}

JNIEXPORT jbyteArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeDisk(
    JNIEnv *env, jobject self, jlong handle, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return NULL;
  }
  const uint8_t *bytes = NULL;
  size_t len = 0;
  uint32_t status = api->disk(from_box_handle(handle)->session, &bytes, &len);
  set_status_out(env, status_out, status);
  if (status != NUX_MACHINE_OK) return NULL;
  return copy_bytes(env, bytes, len);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeReached(
    JNIEnv *env, jobject self, jlong handle) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  return (jint)api->reached(from_box_handle(handle)->session);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSay(
    JNIEnv *env, jobject self, jlong handle) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  return (jint)api->say(from_box_handle(handle)->session);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeReportCount(
    JNIEnv *env, jobject self, jlong handle, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return 0;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return 0;
  }
  size_t count = 0;
  uint32_t status = api->report_count(from_box_handle(handle)->session, &count);
  set_status_out(env, status_out, status);
  return (status == NUX_MACHINE_OK && count <= (size_t)INT32_MAX) ? (jint)count : 0;
}

JNIEXPORT jbyteArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeReportSaid(
    JNIEnv *env, jobject self, jlong handle, jint index, jlongArray number_out,
    jintArray kind_out, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->report_said == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0 || index < 0) {
    set_status_out(env, status_out, NUX_MACHINE_OUT_OF_RANGE);
    return NULL;
  }
  uint64_t number = 0;
  uint32_t kind = 0;
  const uint8_t *bytes = NULL;
  size_t len = 0;
  uint32_t status = api->report_said(from_box_handle(handle)->session, (size_t)index, &number,
                                     &kind, &bytes, &len);
  set_status_out(env, status_out, status);
  if (status != NUX_MACHINE_OK) return NULL;
  if (number_out != NULL && (*env)->GetArrayLength(env, number_out) > 0) {
    jlong jnum = (jlong)number;
    (*env)->SetLongArrayRegion(env, number_out, 0, 1, &jnum);
    clear_jni_exception(env);
  }
  if (kind_out != NULL && (*env)->GetArrayLength(env, kind_out) > 0) {
    jint jkind = (jint)kind;
    (*env)->SetIntArrayRegion(env, kind_out, 0, 1, &jkind);
    clear_jni_exception(env);
  }
  return copy_bytes(env, bytes, len);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeHeldCopy(
    JNIEnv *env, jobject self, jlong handle, jbooleanArray has_copy_out, jlongArray record_out,
    jintArray generation_out, jbooleanArray has_entry_out, jintArray entry_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->held_copy == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  bool has_copy = false;
  uint64_t record = 0;
  uint32_t generation = 0;
  bool has_entry = false;
  uint32_t entry = 0;
  uint32_t status = api->held_copy(from_box_handle(handle)->session, &has_copy, &record,
                                   &generation, &has_entry, &entry);
  if (status != NUX_MACHINE_OK) return (jint)status;
  if (has_copy_out != NULL && (*env)->GetArrayLength(env, has_copy_out) > 0) {
    jboolean jhas = has_copy ? JNI_TRUE : JNI_FALSE;
    (*env)->SetBooleanArrayRegion(env, has_copy_out, 0, 1, &jhas);
    clear_jni_exception(env);
  }
  if (record_out != NULL && (*env)->GetArrayLength(env, record_out) > 0) {
    jlong jrec = (jlong)record;
    (*env)->SetLongArrayRegion(env, record_out, 0, 1, &jrec);
    clear_jni_exception(env);
  }
  if (generation_out != NULL && (*env)->GetArrayLength(env, generation_out) > 0) {
    jint jgen = (jint)generation;
    (*env)->SetIntArrayRegion(env, generation_out, 0, 1, &jgen);
    clear_jni_exception(env);
  }
  if (has_entry_out != NULL && (*env)->GetArrayLength(env, has_entry_out) > 0) {
    jboolean jhas_entry = has_entry ? JNI_TRUE : JNI_FALSE;
    (*env)->SetBooleanArrayRegion(env, has_entry_out, 0, 1, &jhas_entry);
    clear_jni_exception(env);
  }
  if (entry_out != NULL && (*env)->GetArrayLength(env, entry_out) > 0) {
    jint jentry = (jint)entry;
    (*env)->SetIntArrayRegion(env, entry_out, 0, 1, &jentry);
    clear_jni_exception(env);
  }
  return NUX_MACHINE_OK;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeTakenNumber(
    JNIEnv *env, jobject self, jlong handle, jlong taken_number) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->taken_number == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  return (jint)api->taken_number(from_box_handle(handle)->session, (uint64_t)taken_number);
}

JNIEXPORT jbyteArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeAskIfCurrent(
    JNIEnv *env, jobject self, jlong handle, jbooleanArray asks_out, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return NULL;
  }
  bool asks = false;
  const uint8_t *bytes = NULL;
  size_t len = 0;
  uint32_t status = api->ask_if_current(from_box_handle(handle)->session, &asks, &bytes, &len);
  set_status_out(env, status_out, status);
  if (status != NUX_MACHINE_OK) return NULL;
  if (asks_out != NULL && (*env)->GetArrayLength(env, asks_out) > 0) {
    jboolean jasks = asks ? JNI_TRUE : JNI_FALSE;
    (*env)->SetBooleanArrayRegion(env, asks_out, 0, 1, &jasks);
    clear_jni_exception(env);
  }
  if (!asks) return NULL;
  return copy_bytes(env, bytes, len);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeAnswer(
    JNIEnv *env, jobject self, jlong handle, jbyteArray bytes) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  jsize len = (bytes != NULL) ? (*env)->GetArrayLength(env, bytes) : 0;
  jbyte *ptr = len > 0 ? (*env)->GetByteArrayElements(env, bytes, NULL) : NULL;
  uint32_t status = api->answer(from_box_handle(handle)->session, (const uint8_t *)ptr, (size_t)len);
  if (ptr != NULL) (*env)->ReleaseByteArrayElements(env, bytes, ptr, JNI_ABORT);
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeCallAskCount(
    JNIEnv *env, jobject self, jlong handle, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return 0;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return 0;
  }
  size_t count = 0;
  uint32_t status = api->call_ask_count(from_box_handle(handle)->session, &count);
  set_status_out(env, status_out, status);
  return (status == NUX_MACHINE_OK && count <= (size_t)INT32_MAX) ? (jint)count : 0;
}

JNIEXPORT jbyteArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeCallAsk(
    JNIEnv *env, jobject self, jlong handle, jint index, jlongArray id_out, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0 || index < 0) {
    set_status_out(env, status_out, NUX_MACHINE_OUT_OF_RANGE);
    return NULL;
  }
  NuxMachineCallId call_id = {0, 0, 0};
  const uint8_t *bytes = NULL;
  size_t len = 0;
  uint32_t status = api->call_ask(from_box_handle(handle)->session, (size_t)index, &call_id,
                                  &bytes, &len);
  set_status_out(env, status_out, status);
  if (status != NUX_MACHINE_OK) return NULL;
  if (id_out != NULL && (*env)->GetArrayLength(env, id_out) >= 3) {
    jlong tuple[3] = {(jlong)call_id.record, (jlong)call_id.generation, (jlong)call_id.counter};
    (*env)->SetLongArrayRegion(env, id_out, 0, 3, tuple);
    clear_jni_exception(env);
  }
  return copy_bytes(env, bytes, len);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeCallArrivalJson(
    JNIEnv *env, jobject self, jlong handle, jlong record, jint generation, jlong counter,
    jobjectArray out_pair) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->call_arrival_json == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  if (out_pair == NULL || (*env)->GetArrayLength(env, out_pair) < 2) {
    return NUX_MACHINE_NULL_ARGUMENT;
  }
  NuxMachineCallId call_id = {(uint64_t)record, (uint32_t)generation, (uint64_t)counter};
  NuxMachineStr send = {NULL, 0};
  NuxMachineStr arguments = {NULL, 0};
  uint32_t status = api->call_arrival_json(from_box_handle(handle)->session, call_id, &send,
                                           &arguments);
  if (status != NUX_MACHINE_OK) return (jint)status;
  jstring jsend = copy_utf8_string(env, send);
  jstring jargs = copy_utf8_string(env, arguments);
  if (jsend == NULL || jargs == NULL) {
    if (jargs != NULL) (*env)->DeleteLocalRef(env, jargs);
    if (jsend != NULL) (*env)->DeleteLocalRef(env, jsend);
    return NUX_MACHINE_NULL_ARGUMENT;
  }
  (*env)->SetObjectArrayElement(env, out_pair, 0, jsend);
  (*env)->SetObjectArrayElement(env, out_pair, 1, jargs);
  (*env)->DeleteLocalRef(env, jargs);
  (*env)->DeleteLocalRef(env, jsend);
  if (clear_jni_exception(env)) return NUX_MACHINE_NULL_ARGUMENT;
  return NUX_MACHINE_OK;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeAsked(
    JNIEnv *env, jobject self, jlong handle, jlong record, jint generation, jlong counter,
    jbyteArray bytes, jlong now_millis, jintArray answered_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  NuxMachineCallId call_id = {(uint64_t)record, (uint32_t)generation, (uint64_t)counter};
  jsize len = (bytes != NULL) ? (*env)->GetArrayLength(env, bytes) : 0;
  jbyte *ptr = len > 0 ? (*env)->GetByteArrayElements(env, bytes, NULL) : NULL;
  uint32_t answered = 0;
  uint32_t status = api->asked(from_box_handle(handle)->session, call_id, (const uint8_t *)ptr,
                               (size_t)len, (int64_t)now_millis, &answered);
  if (ptr != NULL) (*env)->ReleaseByteArrayElements(env, bytes, ptr, JNI_ABORT);
  if (answered_out != NULL && (*env)->GetArrayLength(env, answered_out) > 0) {
    jint jans = (jint)answered;
    (*env)->SetIntArrayRegion(env, answered_out, 0, 1, &jans);
    clear_jni_exception(env);
  }
  return (jint)status;
}

JNIEXPORT jobjectArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeTracks(
    JNIEnv *env, jobject self, jlong handle, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return NULL;
  }
  SessionBox *box = from_box_handle(handle);
  size_t count = 0;
  uint32_t status = api->track_count(box->session, &count);
  if (status != NUX_MACHINE_OK || count > (size_t)INT32_MAX) {
    set_status_out(env, status_out, status != NUX_MACHINE_OK ? status : NUX_MACHINE_OUT_OF_RANGE);
    return NULL;
  }
  jclass cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineTrack");
  if (clear_jni_exception(env) || cls == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  jmethodID ctor = (*env)->GetMethodID(env, cls, "<init>", "(JIJJLjava/lang/String;Ljava/lang/String;)V");
  jobjectArray out = (ctor != NULL) ? (*env)->NewObjectArray(env, (jsize)count, cls, NULL) : NULL;
  if (clear_jni_exception(env) || out == NULL) {
    (*env)->DeleteLocalRef(env, cls);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  for (size_t i = 0; i < count; i++) {
    uint64_t record = 0;
    uint32_t generation = 0;
    uint64_t counter = 0;
    int64_t at = 0;
    NuxMachineStr name = {NULL, 0};
    NuxMachineStr props = {NULL, 0};
    status = api->track(box->session, i, &record, &generation, &counter, &at, &name, &props);
    if (status != NUX_MACHINE_OK) {
      (*env)->DeleteLocalRef(env, out);
      (*env)->DeleteLocalRef(env, cls);
      set_status_out(env, status_out, status);
      return NULL;
    }
    jstring jname = copy_utf8_string(env, name);
    jstring jprops = copy_utf8_string(env, props);
    jobject item = (jname != NULL && jprops != NULL)
                       ? (*env)->NewObject(env, cls, ctor, (jlong)record, (jint)generation,
                                           (jlong)counter, (jlong)at, jname, jprops)
                       : NULL;
    if (jprops != NULL) (*env)->DeleteLocalRef(env, jprops);
    if (jname != NULL) (*env)->DeleteLocalRef(env, jname);
    if (clear_jni_exception(env) || item == NULL) {
      if (item != NULL) (*env)->DeleteLocalRef(env, item);
      (*env)->DeleteLocalRef(env, out);
      (*env)->DeleteLocalRef(env, cls);
      set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
      return NULL;
    }
    (*env)->SetObjectArrayElement(env, out, (jsize)i, item);
    (*env)->DeleteLocalRef(env, item);
  }
  (*env)->DeleteLocalRef(env, cls);
  set_status_out(env, status_out, NUX_MACHINE_OK);
  return out;
}

// ============================================================================
// Effects & Presented stack
// ============================================================================

typedef enum {
  ARG_SOURCE_CALL = 0,
  ARG_SOURCE_SAVE = 1,
  ARG_SOURCE_OPEN_WEB_SURFACE = 2,
} ArgNodeSource;

static jobjectArray read_argument_nodes(JNIEnv *env, const MachineApi *api,
                                        const NuxMachineSession *session, size_t row_index,
                                        ArgNodeSource source, jclass arg_cls, jmethodID arg_ctor,
                                        uint32_t *out_status) {
  size_t count = 0;
  uint32_t status = NUX_MACHINE_OK;
  if (source == ARG_SOURCE_SAVE) {
    status = api->effect_save_value_count(session, row_index, &count);
  } else if (source == ARG_SOURCE_OPEN_WEB_SURFACE) {
    status = api->effect_open_web_surface_state_count(session, row_index, &count);
  } else {
    status = api->effect_call_argument_count(session, row_index, &count);
  }
  if (status != NUX_MACHINE_OK || count > (size_t)INT32_MAX) {
    *out_status = status != NUX_MACHINE_OK ? status : NUX_MACHINE_OUT_OF_RANGE;
    return NULL;
  }
  jobjectArray out = (*env)->NewObjectArray(env, (jsize)count, arg_cls, NULL);
  if (clear_jni_exception(env) || out == NULL) {
    *out_status = NUX_MACHINE_NULL_ARGUMENT;
    return NULL;
  }
  for (size_t n = 0; n < count; n++) {
    NuxMachineArgument arg;
    memset(&arg, 0, sizeof(arg));
    if (source == ARG_SOURCE_SAVE) {
      status = api->effect_save_value(session, row_index, n, &arg);
    } else if (source == ARG_SOURCE_OPEN_WEB_SURFACE) {
      status = api->effect_open_web_surface_state_value(session, row_index, n, &arg);
    } else {
      status = api->effect_call_argument(session, row_index, n, &arg);
    }
    if (status != NUX_MACHINE_OK || arg.children > (size_t)INT32_MAX) {
      (*env)->DeleteLocalRef(env, out);
      *out_status = status != NUX_MACHINE_OK ? status : NUX_MACHINE_OUT_OF_RANGE;
      return NULL;
    }
    jstring jname = copy_utf8_string(env, arg.name);
    jstring jtext = copy_utf8_string(env, arg.text);
    jobject node = (jname != NULL && jtext != NULL)
                       ? (*env)->NewObject(env, arg_cls, arg_ctor, jname, (jint)arg.kind,
                                           arg.boolean ? JNI_TRUE : JNI_FALSE, (jdouble)arg.number,
                                           (jlong)arg.milliseconds, jtext, (jint)arg.children)
                       : NULL;
    if (jtext != NULL) (*env)->DeleteLocalRef(env, jtext);
    if (jname != NULL) (*env)->DeleteLocalRef(env, jname);
    if (clear_jni_exception(env) || node == NULL) {
      if (node != NULL) (*env)->DeleteLocalRef(env, node);
      (*env)->DeleteLocalRef(env, out);
      *out_status = NUX_MACHINE_NULL_ARGUMENT;
      return NULL;
    }
    (*env)->SetObjectArrayElement(env, out, (jsize)n, node);
    (*env)->DeleteLocalRef(env, node);
  }
  *out_status = NUX_MACHINE_OK;
  return out;
}

JNIEXPORT jobjectArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeReadEffects(
    JNIEnv *env, jobject self, jlong handle, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return NULL;
  }
  SessionBox *box = from_box_handle(handle);
  size_t count = 0;
  uint32_t status = api->effect_count(box->session, &count);
  if (status != NUX_MACHINE_OK || count > (size_t)INT32_MAX) {
    set_status_out(env, status_out, status != NUX_MACHINE_OK ? status : NUX_MACHINE_OUT_OF_RANGE);
    return NULL;
  }

  jclass effect_cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineEffect");
  jclass arg_cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineArgument");
  jclass str_cls = (*env)->FindClass(env, "java/lang/String");
  if (clear_jni_exception(env) || effect_cls == NULL || arg_cls == NULL || str_cls == NULL) {
    if (str_cls != NULL) (*env)->DeleteLocalRef(env, str_cls);
    if (arg_cls != NULL) (*env)->DeleteLocalRef(env, arg_cls);
    if (effect_cls != NULL) (*env)->DeleteLocalRef(env, effect_cls);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  jmethodID arg_ctor = (*env)->GetMethodID(env, arg_cls, "<init>",
                                           "(Ljava/lang/String;IZDJLjava/lang/String;I)V");
  jmethodID effect_ctor = (*env)->GetMethodID(
      env, effect_cls, "<init>",
      "(ILjava/lang/String;JIZLjava/lang/String;JIJLjava/lang/String;ZIZJI"
      "[Lai/nuxie/sdk/runtime/NativeMachineArgument;Ljava/lang/String;"
      "Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;"
      "Ljava/lang/String;F)V");
  jobjectArray out = (arg_ctor != NULL && effect_ctor != NULL)
                         ? (*env)->NewObjectArray(env, (jsize)count, effect_cls, NULL)
                         : NULL;
  if (clear_jni_exception(env) || out == NULL) {
    (*env)->DeleteLocalRef(env, str_cls);
    (*env)->DeleteLocalRef(env, arg_cls);
    (*env)->DeleteLocalRef(env, effect_cls);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }

  for (size_t i = 0; i < count; i++) {
    uint32_t kind = 0;
    status = api->effect_kind(box->session, i, &kind);
    if (status != NUX_MACHINE_OK) goto fail_effects;

    jstring route = NULL;
    jlong instance = 0;
    jint presentation = 0;
    jboolean has_reason = JNI_FALSE;
    jstring reason = NULL;
    jlong call_record = 0;
    jint call_gen = 0;
    jlong call_counter = 0;
    jstring extern_name = NULL;
    jboolean awaited = JNI_FALSE;
    jint place = 0;
    jboolean has_moment = JNI_FALSE;
    jlong moment_ms = 0;
    jint code = 0;
    jobjectArray args = NULL;
    jstring call_library = NULL;
    jstring web_query = NULL;
    jobjectArray web_param_names = NULL;
    jobjectArray web_param_values = NULL;
    jstring haptic_preset = NULL;
    jfloat haptic_intensity = 0.0f;

    switch (kind) {
      case NUX_MACHINE_ROW_PRESENT: {
        NuxMachineStr r = {NULL, 0};
        uint64_t inst = 0;
        uint32_t pres = 0;
        status = api->effect_present(box->session, i, &r, &inst, &pres);
        if (status != NUX_MACHINE_OK) goto fail_effects;
        route = copy_utf8_string(env, r);
        instance = (jlong)inst;
        presentation = (jint)pres;
        break;
      }
      case NUX_MACHINE_ROW_POP: {
        uint64_t inst = 0;
        status = api->effect_pop(box->session, i, &inst);
        if (status != NUX_MACHINE_OK) goto fail_effects;
        instance = (jlong)inst;
        break;
      }
      case NUX_MACHINE_ROW_DISMISS: {
        bool hr = false;
        NuxMachineStr rs = {NULL, 0};
        status = api->effect_dismiss(box->session, i, &hr, &rs);
        if (status != NUX_MACHINE_OK) goto fail_effects;
        has_reason = hr ? JNI_TRUE : JNI_FALSE;
        if (hr) reason = copy_utf8_string(env, rs);
        break;
      }
      case NUX_MACHINE_ROW_CALL: {
        NuxMachineCallId cid = {0, 0, 0};
        NuxMachineStr ename = {NULL, 0};
        bool aw = false;
        uint32_t pl = 0;
        status = api->effect_call(box->session, i, &cid, &ename, &aw, &pl);
        if (status != NUX_MACHINE_OK) goto fail_effects;
        call_record = (jlong)cid.record;
        call_gen = (jint)cid.generation;
        call_counter = (jlong)cid.counter;
        extern_name = copy_utf8_string(env, ename);
        awaited = aw ? JNI_TRUE : JNI_FALSE;
        place = (jint)pl;
        if (api->row_call_library != NULL) {
          NuxMachineStr lib = {NULL, 0};
          uint32_t lib_status = api->row_call_library(box->session, i, &lib);
          if (lib_status != NUX_MACHINE_OK) {
            if (extern_name != NULL) (*env)->DeleteLocalRef(env, extern_name);
            status = lib_status;
            goto fail_effects;
          }
          if (lib.ptr != NULL && lib.len > 0) {
            call_library = copy_utf8_string(env, lib);
          }
        }
        args = read_argument_nodes(env, api, box->session, i, ARG_SOURCE_CALL, arg_cls, arg_ctor,
                                   &status);
        if (status != NUX_MACHINE_OK) {
          if (call_library != NULL) (*env)->DeleteLocalRef(env, call_library);
          if (extern_name != NULL) (*env)->DeleteLocalRef(env, extern_name);
          goto fail_effects;
        }
        break;
      }
      case NUX_MACHINE_ROW_SAVE: {
        args = read_argument_nodes(env, api, box->session, i, ARG_SOURCE_SAVE, arg_cls, arg_ctor,
                                   &status);
        if (status != NUX_MACHINE_OK) goto fail_effects;
        break;
      }
      case NUX_MACHINE_ROW_OPEN_WEB_SURFACE: {
        NuxMachineStr r = {NULL, 0};
        status = api->effect_open_web_surface_route(box->session, i, &r);
        if (status != NUX_MACHINE_OK) goto fail_effects;
        route = copy_utf8_string(env, r);
        if (route == NULL) {
          status = NUX_MACHINE_NULL_ARGUMENT;
          goto fail_effects;
        }

        NuxMachineStr q = {NULL, 0};
        status = api->effect_open_web_surface_query(box->session, i, &q);
        if (status != NUX_MACHINE_OK) {
          (*env)->DeleteLocalRef(env, route);
          goto fail_effects;
        }
        web_query = copy_utf8_string(env, q);
        if (web_query == NULL) {
          (*env)->DeleteLocalRef(env, route);
          status = NUX_MACHINE_NULL_ARGUMENT;
          goto fail_effects;
        }

        size_t pcount = 0;
        status = api->effect_open_web_surface_param_count(box->session, i, &pcount);
        if (status != NUX_MACHINE_OK || pcount > (size_t)INT32_MAX) {
          if (web_query != NULL) (*env)->DeleteLocalRef(env, web_query);
          if (route != NULL) (*env)->DeleteLocalRef(env, route);
          status = status != NUX_MACHINE_OK ? status : NUX_MACHINE_OUT_OF_RANGE;
          goto fail_effects;
        }
        web_param_names = (*env)->NewObjectArray(env, (jsize)pcount, str_cls, NULL);
        web_param_values = (*env)->NewObjectArray(env, (jsize)pcount, str_cls, NULL);
        if (clear_jni_exception(env) || web_param_names == NULL || web_param_values == NULL) {
          if (web_param_values != NULL) (*env)->DeleteLocalRef(env, web_param_values);
          if (web_param_names != NULL) (*env)->DeleteLocalRef(env, web_param_names);
          if (web_query != NULL) (*env)->DeleteLocalRef(env, web_query);
          if (route != NULL) (*env)->DeleteLocalRef(env, route);
          status = NUX_MACHINE_NULL_ARGUMENT;
          goto fail_effects;
        }
        for (size_t p = 0; p < pcount; p++) {
          NuxMachineStr pname = {NULL, 0};
          NuxMachineStr pval = {NULL, 0};
          status = api->effect_open_web_surface_param(box->session, i, p, &pname, &pval);
          if (status != NUX_MACHINE_OK) {
            (*env)->DeleteLocalRef(env, web_param_values);
            (*env)->DeleteLocalRef(env, web_param_names);
            if (web_query != NULL) (*env)->DeleteLocalRef(env, web_query);
            if (route != NULL) (*env)->DeleteLocalRef(env, route);
            goto fail_effects;
          }
          jstring jpn = copy_utf8_string(env, pname);
          jstring jpv = copy_utf8_string(env, pval);
          if (jpn == NULL || jpv == NULL) {
            if (jpv != NULL) (*env)->DeleteLocalRef(env, jpv);
            if (jpn != NULL) (*env)->DeleteLocalRef(env, jpn);
            (*env)->DeleteLocalRef(env, web_param_values);
            (*env)->DeleteLocalRef(env, web_param_names);
            if (web_query != NULL) (*env)->DeleteLocalRef(env, web_query);
            if (route != NULL) (*env)->DeleteLocalRef(env, route);
            status = NUX_MACHINE_NULL_ARGUMENT;
            goto fail_effects;
          }
          (*env)->SetObjectArrayElement(env, web_param_names, (jsize)p, jpn);
          (*env)->SetObjectArrayElement(env, web_param_values, (jsize)p, jpv);
          (*env)->DeleteLocalRef(env, jpv);
          (*env)->DeleteLocalRef(env, jpn);
          if (clear_jni_exception(env)) {
            (*env)->DeleteLocalRef(env, web_param_values);
            (*env)->DeleteLocalRef(env, web_param_names);
            if (web_query != NULL) (*env)->DeleteLocalRef(env, web_query);
            if (route != NULL) (*env)->DeleteLocalRef(env, route);
            status = NUX_MACHINE_NULL_ARGUMENT;
            goto fail_effects;
          }
        }
        args = read_argument_nodes(env, api, box->session, i, ARG_SOURCE_OPEN_WEB_SURFACE, arg_cls,
                                   arg_ctor, &status);
        if (status != NUX_MACHINE_OK) {
          (*env)->DeleteLocalRef(env, web_param_values);
          (*env)->DeleteLocalRef(env, web_param_names);
          if (web_query != NULL) (*env)->DeleteLocalRef(env, web_query);
          if (route != NULL) (*env)->DeleteLocalRef(env, route);
          goto fail_effects;
        }
        break;
      }
      case NUX_MACHINE_ROW_WAKE_AT: {
        bool hm = false;
        int64_t mom = 0;
        status = api->effect_wake_at(box->session, i, &hm, &mom);
        if (status != NUX_MACHINE_OK) goto fail_effects;
        has_moment = hm ? JNI_TRUE : JNI_FALSE;
        moment_ms = (jlong)mom;
        break;
      }
      case NUX_MACHINE_ROW_END: {
        uint32_t end_reason = 0;
        bool hf = false;
        NuxMachineStr flt = {NULL, 0};
        status = api->effect_end(box->session, i, &end_reason, &hf, &flt);
        if (status != NUX_MACHINE_OK) goto fail_effects;
        code = (jint)end_reason;
        has_reason = hf ? JNI_TRUE : JNI_FALSE;
        if (hf) reason = copy_utf8_string(env, flt);
        break;
      }
      case NUX_MACHINE_ROW_NOTE: {
        uint32_t nk = 0;
        status = api->effect_note(box->session, i, &nk);
        if (status != NUX_MACHINE_OK) goto fail_effects;
        code = (jint)nk;
        break;
      }
      case NUX_MACHINE_ROW_HAPTIC: {
        if (api->effect_haptic_preset == NULL || api->effect_haptic_intensity == NULL) {
          status = NUX_MACHINE_JNI_UNAVAILABLE;
          goto fail_effects;
        }
        NuxMachineStr hp = {NULL, 0};
        status = api->effect_haptic_preset(box->session, i, &hp);
        if (status != NUX_MACHINE_OK) goto fail_effects;
        haptic_preset = copy_utf8_string(env, hp);
        if (haptic_preset == NULL) {
          status = NUX_MACHINE_NULL_ARGUMENT;
          goto fail_effects;
        }
        float hi = 0.0f;
        status = api->effect_haptic_intensity(box->session, i, &hi);
        if (status != NUX_MACHINE_OK) {
          (*env)->DeleteLocalRef(env, haptic_preset);
          goto fail_effects;
        }
        haptic_intensity = (jfloat)hi;
        break;
      }
      case NUX_MACHINE_ROW_HAND_OVER:
      default:
        break;
    }

    if (args == NULL) {
      args = (*env)->NewObjectArray(env, 0, arg_cls, NULL);
    }
    if (web_param_names == NULL) {
      web_param_names = (*env)->NewObjectArray(env, 0, str_cls, NULL);
    }
    if (web_param_values == NULL) {
      web_param_values = (*env)->NewObjectArray(env, 0, str_cls, NULL);
    }
    jobject row_obj = (args != NULL && web_param_names != NULL && web_param_values != NULL)
                          ? (*env)->NewObject(env, effect_cls, effect_ctor, (jint)kind, route,
                                              instance, presentation, has_reason, reason,
                                              call_record, call_gen, call_counter, extern_name,
                                              awaited, place, has_moment, moment_ms, code, args,
                                              call_library, web_query, web_param_names,
                                              web_param_values, haptic_preset, haptic_intensity)
                          : NULL;
    if (haptic_preset != NULL) (*env)->DeleteLocalRef(env, haptic_preset);
    if (web_param_values != NULL) (*env)->DeleteLocalRef(env, web_param_values);
    if (web_param_names != NULL) (*env)->DeleteLocalRef(env, web_param_names);
    if (web_query != NULL) (*env)->DeleteLocalRef(env, web_query);
    if (call_library != NULL) (*env)->DeleteLocalRef(env, call_library);
    if (args != NULL) (*env)->DeleteLocalRef(env, args);
    if (extern_name != NULL) (*env)->DeleteLocalRef(env, extern_name);
    if (reason != NULL) (*env)->DeleteLocalRef(env, reason);
    if (route != NULL) (*env)->DeleteLocalRef(env, route);
    if (clear_jni_exception(env) || row_obj == NULL) {
      if (row_obj != NULL) (*env)->DeleteLocalRef(env, row_obj);
      status = NUX_MACHINE_NULL_ARGUMENT;
      goto fail_effects;
    }
    (*env)->SetObjectArrayElement(env, out, (jsize)i, row_obj);
    (*env)->DeleteLocalRef(env, row_obj);
  }

  (*env)->DeleteLocalRef(env, str_cls);
  (*env)->DeleteLocalRef(env, arg_cls);
  (*env)->DeleteLocalRef(env, effect_cls);
  set_status_out(env, status_out, NUX_MACHINE_OK);
  return out;

fail_effects:
  (*env)->DeleteLocalRef(env, out);
  (*env)->DeleteLocalRef(env, str_cls);
  (*env)->DeleteLocalRef(env, arg_cls);
  (*env)->DeleteLocalRef(env, effect_cls);
  set_status_out(env, status_out, status);
  return NULL;
}

JNIEXPORT jobjectArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeReadPresented(
    JNIEnv *env, jobject self, jlong handle, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return NULL;
  }
  SessionBox *box = from_box_handle(handle);
  size_t count = 0;
  uint32_t status = api->presented_count(box->session, &count);
  if (status != NUX_MACHINE_OK || count > (size_t)INT32_MAX) {
    set_status_out(env, status_out, status != NUX_MACHINE_OK ? status : NUX_MACHINE_OUT_OF_RANGE);
    return NULL;
  }

  jclass pres_cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachinePresented");
  jclass detent_cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineDetent");
  if (clear_jni_exception(env) || pres_cls == NULL || detent_cls == NULL) {
    if (detent_cls != NULL) (*env)->DeleteLocalRef(env, detent_cls);
    if (pres_cls != NULL) (*env)->DeleteLocalRef(env, pres_cls);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  jmethodID detent_ctor = (*env)->GetMethodID(env, detent_cls, "<init>", "(ID)V");
  jmethodID pres_ctor = (*env)->GetMethodID(
      env, pres_cls, "<init>",
      "(JJLjava/lang/String;I[Lai/nuxie/sdk/runtime/NativeMachineDetent;ILjava/lang/String;IIJJ)V");
  jobjectArray out = (detent_ctor != NULL && pres_ctor != NULL)
                         ? (*env)->NewObjectArray(env, (jsize)count, pres_cls, NULL)
                         : NULL;
  if (clear_jni_exception(env) || out == NULL) {
    (*env)->DeleteLocalRef(env, detent_cls);
    (*env)->DeleteLocalRef(env, pres_cls);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }

  for (size_t i = 0; i < count; i++) {
    uint64_t journey = 0;
    uint64_t instance = 0;
    NuxMachineStr route = {NULL, 0};
    uint32_t presentation = 0;
    status = api->presented(box->session, i, &journey, &instance, &route, &presentation);
    if (status != NUX_MACHINE_OK) goto fail_pres;

    size_t dcount = 0;
    status = api->presented_detent_count(box->session, i, &dcount);
    if (status != NUX_MACHINE_OK || dcount > (size_t)INT32_MAX) goto fail_pres;

    jobjectArray detents = (*env)->NewObjectArray(env, (jsize)dcount, detent_cls, NULL);
    if (clear_jni_exception(env) || detents == NULL) {
      status = NUX_MACHINE_NULL_ARGUMENT;
      goto fail_pres;
    }
    for (size_t d = 0; d < dcount; d++) {
      uint32_t dkind = 0;
      double dval = 0.0;
      status = api->presented_detent(box->session, i, d, &dkind, &dval);
      if (status != NUX_MACHINE_OK) {
        (*env)->DeleteLocalRef(env, detents);
        goto fail_pres;
      }
      jobject dobj = (*env)->NewObject(env, detent_cls, detent_ctor, (jint)dkind, (jdouble)dval);
      if (clear_jni_exception(env) || dobj == NULL) {
        if (dobj != NULL) (*env)->DeleteLocalRef(env, dobj);
        (*env)->DeleteLocalRef(env, detents);
        status = NUX_MACHINE_NULL_ARGUMENT;
        goto fail_pres;
      }
      (*env)->SetObjectArrayElement(env, detents, (jsize)d, dobj);
      (*env)->DeleteLocalRef(env, dobj);
    }

    uint32_t swipe_kind = NUX_MACHINE_SWIPE_UNSAID;
    NuxMachineStr swipe_ctrl = {NULL, 0};
    (void)api->presented_swipe(box->session, i, &swipe_kind, &swipe_ctrl);

    uint32_t down_would = 0;
    jint jdown = (api->swipe_would(box->session, i, NUX_MACHINE_GESTURE_DOWN, &down_would) ==
                  NUX_MACHINE_OK)
                     ? (jint)down_would
                     : -1;
    uint32_t back_would = 0;
    jint jback = (api->swipe_would(box->session, i, NUX_MACHINE_GESTURE_BACK, &back_would) ==
                  NUX_MACHINE_OK)
                     ? (jint)back_would
                     : -1;

    uint64_t page_instance = instance;
    (void)api->scene_native_page(box->session, journey, instance, &page_instance);

    jstring jroute = copy_utf8_string(env, route);
    jstring jctrl = (swipe_ctrl.ptr != NULL && swipe_ctrl.len > 0)
                        ? copy_utf8_string(env, swipe_ctrl)
                        : NULL;
    jobject item = (jroute != NULL)
                       ? (*env)->NewObject(env, pres_cls, pres_ctor, (jlong)journey,
                                           (jlong)instance, jroute, (jint)presentation, detents,
                                           (jint)swipe_kind, jctrl, jdown, jback, (jlong)journey,
                                           (jlong)page_instance)
                       : NULL;
    if (jctrl != NULL) (*env)->DeleteLocalRef(env, jctrl);
    if (jroute != NULL) (*env)->DeleteLocalRef(env, jroute);
    (*env)->DeleteLocalRef(env, detents);
    if (clear_jni_exception(env) || item == NULL) {
      if (item != NULL) (*env)->DeleteLocalRef(env, item);
      status = NUX_MACHINE_NULL_ARGUMENT;
      goto fail_pres;
    }
    (*env)->SetObjectArrayElement(env, out, (jsize)i, item);
    (*env)->DeleteLocalRef(env, item);
  }

  (*env)->DeleteLocalRef(env, detent_cls);
  (*env)->DeleteLocalRef(env, pres_cls);
  set_status_out(env, status_out, NUX_MACHINE_OK);
  return out;

fail_pres:
  (*env)->DeleteLocalRef(env, out);
  (*env)->DeleteLocalRef(env, detent_cls);
  (*env)->DeleteLocalRef(env, pres_cls);
  set_status_out(env, status_out, status);
  return NULL;
}

// ============================================================================
// Scene records, assets, driver attachment, press, swipe, control, rows, islands
// ============================================================================

JNIEXPORT jbyteArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneRecords(
    JNIEnv *env, jobject self, jlong handle, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return NULL;
  }
  const uint8_t *bytes = NULL;
  size_t len = 0;
  uint32_t status = api->scene_records(from_box_handle(handle)->session, &bytes, &len);
  set_status_out(env, status_out, status);
  if (status != NUX_MACHINE_OK) return NULL;
  return copy_bytes(env, bytes, len);
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneRecordsEmpty(
    JNIEnv *env, jobject self, jlong handle, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return JNI_FALSE;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return JNI_FALSE;
  }
  const uint8_t *bytes = NULL;
  size_t len = 0;
  uint32_t status = api->scene_records(from_box_handle(handle)->session, &bytes, &len);
  set_status_out(env, status_out, status);
  if (status != NUX_MACHINE_OK) return JNI_FALSE;
  return (len == 0) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneArtboard(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return -1;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return -1;
  }
  size_t artboard = 0;
  uint32_t status = api->scene_artboard(from_box_handle(handle)->session, (uint64_t)journey,
                                        (uint64_t)instance, &artboard);
  set_status_out(env, status_out, status);
  return (status == NUX_MACHINE_OK && artboard <= (size_t)INT32_MAX) ? (jint)artboard : -1;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneCanvas(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return 0;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return 0;
  }
  uint32_t argb = 0;
  uint32_t status = api->scene_canvas(from_box_handle(handle)->session, (uint64_t)journey,
                                      (uint64_t)instance, &argb);
  set_status_out(env, status_out, status);
  return (jint)argb;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneSystemBars(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->scene_system_bars == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return -1;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return -1;
  }
  NuxMachineSystemBars bars = {false, true, false, false};
  uint32_t status = api->scene_system_bars(from_box_handle(handle)->session, (uint64_t)journey,
                                           (uint64_t)instance, &bars);
  set_status_out(env, status_out, status);
  if (status != NUX_MACHINE_OK) {
    return -1;
  }
  jint mask = 0;
  if (bars.status_light_ink) mask |= 1;
  if (bars.status_visible) mask |= 2;
  if (bars.home_light_ink) mask |= 4;
  if (bars.home_auto_hide) mask |= 8;
  return mask;
}

JNIEXPORT jobjectArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneAssets(
    JNIEnv *env, jobject self, jlong handle, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return NULL;
  }
  SessionBox *box = from_box_handle(handle);
  size_t count = 0;
  uint32_t status = api->scene_asset_count(box->session, &count);
  if (status != NUX_MACHINE_OK || count > (size_t)INT32_MAX) {
    set_status_out(env, status_out, status != NUX_MACHINE_OK ? status : NUX_MACHINE_OUT_OF_RANGE);
    return NULL;
  }
  jclass cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineSceneAsset");
  if (clear_jni_exception(env) || cls == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  jmethodID ctor = (*env)->GetMethodID(env, cls, "<init>", "(ILjava/lang/String;II)V");
  jobjectArray out = (ctor != NULL) ? (*env)->NewObjectArray(env, (jsize)count, cls, NULL) : NULL;
  if (clear_jni_exception(env) || out == NULL) {
    (*env)->DeleteLocalRef(env, cls);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  for (size_t i = 0; i < count; i++) {
    uint32_t kind = 0;
    NuxMachineStr path = {NULL, 0};
    status = api->scene_asset(box->session, i, &kind, &path);
    if (status != NUX_MACHINE_OK) {
      (*env)->DeleteLocalRef(env, out);
      (*env)->DeleteLocalRef(env, cls);
      set_status_out(env, status_out, status);
      return NULL;
    }
    // Copy borrowed NuxMachineStr immediately before making any further session calls
    // (ownership rule 3 in nux_machine.h: borrowed pointers are valid only until the next call).
    jstring jpath = (path.ptr != NULL && path.len > 0) ? copy_utf8_string(env, path) : NULL;
    if (clear_jni_exception(env)) {
      if (jpath != NULL) (*env)->DeleteLocalRef(env, jpath);
      (*env)->DeleteLocalRef(env, out);
      (*env)->DeleteLocalRef(env, cls);
      set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
      return NULL;
    }
    uint32_t width = 0;
    uint32_t height = 0;
    if (api->scene_asset_dimensions != NULL) {
      if (api->scene_asset_dimensions(box->session, i, &width, &height) != NUX_MACHINE_OK) {
        width = 0;
        height = 0;
      }
    }
    jint jwidth = width > (uint32_t)INT32_MAX ? (jint)INT32_MAX : (jint)width;
    jint jheight = height > (uint32_t)INT32_MAX ? (jint)INT32_MAX : (jint)height;
    jobject item = (*env)->NewObject(env, cls, ctor, (jint)kind, jpath, jwidth, jheight);
    if (jpath != NULL) (*env)->DeleteLocalRef(env, jpath);
    if (clear_jni_exception(env) || item == NULL) {
      if (item != NULL) (*env)->DeleteLocalRef(env, item);
      (*env)->DeleteLocalRef(env, out);
      (*env)->DeleteLocalRef(env, cls);
      set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
      return NULL;
    }
    (*env)->SetObjectArrayElement(env, out, (jsize)i, item);
    (*env)->DeleteLocalRef(env, item);
  }
  (*env)->DeleteLocalRef(env, cls);
  set_status_out(env, status_out, NUX_MACHINE_OK);
  return out;
}

JNIEXPORT jintArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneScreenAssets(
    JNIEnv *env, jobject self, jlong handle, jbyteArray route_utf8, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->scene_screen_assets == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return NULL;
  }
  if (route_utf8 == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  jsize route_len = (*env)->GetArrayLength(env, route_utf8);
  jbyte *route_ptr = route_len > 0 ? (*env)->GetByteArrayElements(env, route_utf8, NULL) : NULL;
  if (route_len > 0 && route_ptr == NULL) {
    clear_jni_exception(env);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  static const uint8_t empty_route = 0;
  NuxMachineStr route = {
      route_len > 0 ? (const uint8_t *)route_ptr : &empty_route,
      (size_t)route_len,
  };
  SessionBox *box = from_box_handle(handle);
  size_t count = 0;
  uint32_t status = api->scene_screen_assets(box->session, route, NULL, 0, &count);
  if (status != NUX_MACHINE_OK || count > (size_t)INT32_MAX) {
    if (route_ptr != NULL) (*env)->ReleaseByteArrayElements(env, route_utf8, route_ptr, JNI_ABORT);
    set_status_out(env, status_out, status != NUX_MACHINE_OK ? status : NUX_MACHINE_OUT_OF_RANGE);
    return NULL;
  }
  if (count == 0) {
    if (route_ptr != NULL) (*env)->ReleaseByteArrayElements(env, route_utf8, route_ptr, JNI_ABORT);
    jintArray empty = (*env)->NewIntArray(env, 0);
    if (clear_jni_exception(env) || empty == NULL) {
      set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
      return NULL;
    }
    set_status_out(env, status_out, NUX_MACHINE_OK);
    return empty;
  }
  size_t *raw_ordinals = (size_t *)calloc(count, sizeof(size_t));
  jint *j_ordinals = (jint *)calloc(count, sizeof(jint));
  if (raw_ordinals == NULL || j_ordinals == NULL) {
    free(raw_ordinals);
    free(j_ordinals);
    if (route_ptr != NULL) (*env)->ReleaseByteArrayElements(env, route_utf8, route_ptr, JNI_ABORT);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  size_t filled_count = 0;
  status = api->scene_screen_assets(box->session, route, raw_ordinals, count, &filled_count);
  if (route_ptr != NULL) (*env)->ReleaseByteArrayElements(env, route_utf8, route_ptr, JNI_ABORT);
  if (status != NUX_MACHINE_OK) {
    free(raw_ordinals);
    free(j_ordinals);
    set_status_out(env, status_out, status);
    return NULL;
  }
  size_t copy_len = filled_count < count ? filled_count : count;
  for (size_t i = 0; i < copy_len; i++) {
    if (raw_ordinals[i] > (size_t)INT32_MAX) {
      free(raw_ordinals);
      free(j_ordinals);
      set_status_out(env, status_out, NUX_MACHINE_OUT_OF_RANGE);
      return NULL;
    }
    j_ordinals[i] = (jint)raw_ordinals[i];
  }
  free(raw_ordinals);
  jintArray out = (*env)->NewIntArray(env, (jsize)copy_len);
  if (clear_jni_exception(env) || out == NULL) {
    free(j_ordinals);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  if (copy_len > 0) {
    (*env)->SetIntArrayRegion(env, out, 0, (jsize)copy_len, j_ordinals);
  }
  free(j_ordinals);
  if (clear_jni_exception(env)) {
    (*env)->DeleteLocalRef(env, out);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  set_status_out(env, status_out, NUX_MACHINE_OK);
  return out;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneHoldsWrites(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return JNI_FALSE;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return JNI_FALSE;
  }
  bool holds = false;
  uint32_t status = api->scene_holds_writes(from_box_handle(handle)->session, (uint64_t)journey,
                                            (uint64_t)instance, &holds);
  set_status_out(env, status_out, status);
  return (status == NUX_MACHINE_OK && holds) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneAttachDriver(
    JNIEnv *env, jobject self, jlong session_handle, jlong journey, jlong instance,
    jlong player_handle) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  const RuntimeWriterApi *writers = ensure_runtime_writer_api();
  if (api == NULL || writers == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (session_handle == 0 || player_handle == 0) return NUX_MACHINE_NULL_ARGUMENT;

  NuxMachinePlayerDriver driver;
  memset(&driver, 0, sizeof(driver));
  driver.struct_size = (uint32_t)sizeof(driver);
  uint32_t status = api->scene_driver(from_box_handle(session_handle)->session, (uint64_t)journey,
                                      (uint64_t)instance, &writers->writers, &driver);
  if (status != NUX_MACHINE_OK) return (jint)status;

  uint32_t engine_status = writers->player_driver_set((void *)(uintptr_t)player_handle, &driver);
  if (engine_status != 0) {
    if (driver.release != NULL) driver.release(driver.context);
    return NUX_MACHINE_FAULTED;
  }
  return NUX_MACHINE_OK;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeScenePress(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jint object_kind,
    jlong local_id, jlong created_id, jintArray path_artboards, jlongArray path_locals,
    jintArray row_key_artboards, jlongArray row_key_hosts, jobjectArray row_key_bytes,
    jlong now_millis) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->scene_press == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;

  MarshaledSceneObject obj;
  if (!marshal_scene_object(env, object_kind, local_id, created_id, path_artboards, path_locals,
                            row_key_artboards, row_key_hosts, row_key_bytes, &obj)) {
    return NUX_MACHINE_WRONG_KIND;
  }
  uint32_t status = api->scene_press(from_box_handle(handle)->session, (uint64_t)journey,
                                     (uint64_t)instance, &obj.object, (int64_t)now_millis);
  release_marshaled_scene_object(env, &obj);
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneSwipe(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jint object_kind,
    jlong local_id, jlong created_id, jintArray path_artboards, jlongArray path_locals,
    jintArray row_key_artboards, jlongArray row_key_hosts, jobjectArray row_key_bytes,
    jint direction, jlong now_millis) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->scene_swipe == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;

  MarshaledSceneObject obj;
  if (!marshal_scene_object(env, object_kind, local_id, created_id, path_artboards, path_locals,
                            row_key_artboards, row_key_hosts, row_key_bytes, &obj)) {
    return NUX_MACHINE_WRONG_KIND;
  }
  uint32_t status = api->scene_swipe(from_box_handle(handle)->session, (uint64_t)journey,
                                     (uint64_t)instance, &obj.object, (uint32_t)direction,
                                     (int64_t)now_millis);
  release_marshaled_scene_object(env, &obj);
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneControl(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jint object_kind,
    jlong local_id, jlong created_id, jintArray path_artboards, jlongArray path_locals,
    jintArray row_key_artboards, jlongArray row_key_hosts, jobjectArray row_key_bytes,
    jint event, jbyteArray text_utf8, jlong now_millis) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;

  MarshaledSceneObject obj;
  if (!marshal_scene_object(env, object_kind, local_id, created_id, path_artboards, path_locals,
                            row_key_artboards, row_key_hosts, row_key_bytes, &obj)) {
    return NUX_MACHINE_CONTROL_DOES_NOT_FIT;
  }
  jsize tlen = (text_utf8 != NULL) ? (*env)->GetArrayLength(env, text_utf8) : 0;
  jbyte *tptr = tlen > 0 ? (*env)->GetByteArrayElements(env, text_utf8, NULL) : NULL;
  uint32_t status = api->control(from_box_handle(handle)->session, (uint64_t)journey,
                                 (uint64_t)instance, &obj.object, (uint32_t)event,
                                 (const uint8_t *)tptr, (size_t)tlen, (int64_t)now_millis);
  if (tptr != NULL) (*env)->ReleaseByteArrayElements(env, text_utf8, tptr, JNI_ABORT);
  release_marshaled_scene_object(env, &obj);
  return (jint)status;
}

JNIEXPORT jstring JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeScenePageList(
    JNIEnv *env, jobject self, jlong handle, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return NULL;
  }
  NuxMachineStr name = {NULL, 0};
  uint32_t status = api->scene_page_list(from_box_handle(handle)->session, &name);
  set_status_out(env, status_out, status);
  if (status != NUX_MACHINE_OK) return NULL;
  return copy_utf8_string(env, name);
}

JNIEXPORT jbyteArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneRowKey(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return NULL;
  }
  uint8_t stack_buf[64];
  size_t len = 0;
  uint32_t status = api->scene_row_key(from_box_handle(handle)->session, (uint64_t)journey,
                                       (uint64_t)instance, stack_buf, sizeof(stack_buf), &len);
  if (status == NUX_MACHINE_OK) {
    set_status_out(env, status_out, NUX_MACHINE_OK);
    return copy_bytes(env, stack_buf, len);
  }
  if (status != NUX_MACHINE_OUT_OF_RANGE || len == 0 || len > (size_t)INT32_MAX) {
    set_status_out(env, status_out, status);
    return NULL;
  }
  uint8_t *heap_buf = calloc(len, 1);
  if (heap_buf == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  size_t actual_len = 0;
  status = api->scene_row_key(from_box_handle(handle)->session, (uint64_t)journey,
                              (uint64_t)instance, heap_buf, len, &actual_len);
  set_status_out(env, status_out, status);
  jbyteArray out = (status == NUX_MACHINE_OK) ? copy_bytes(env, heap_buf, actual_len) : NULL;
  free(heap_buf);
  return out;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneRowPhase(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jint phase,
    jbooleanArray held_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  bool held = false;
  uint32_t status = api->scene_row_phase(from_box_handle(handle)->session, (uint64_t)journey,
                                         (uint64_t)instance, (uint32_t)phase, &held);
  if (held_out != NULL && (*env)->GetArrayLength(env, held_out) > 0) {
    jboolean jheld = held ? JNI_TRUE : JNI_FALSE;
    (*env)->SetBooleanArrayRegion(env, held_out, 0, 1, &jheld);
    clear_jni_exception(env);
  }
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneRowHalf(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return 0;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return 0;
  }
  bool done = false;
  uint32_t half = 0;
  uint32_t status = api->scene_row_half(from_box_handle(handle)->session, (uint64_t)journey,
                                        (uint64_t)instance, &done, &half);
  set_status_out(env, status_out, status);
  return (status == NUX_MACHINE_OK && done) ? (jint)half : 0;
}

JNIEXPORT jobject JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneRowStep(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return NULL;
  }
  NuxMachineRowStep step;
  memset(&step, 0, sizeof(step));
  step.struct_size = (uint32_t)sizeof(step);
  uint32_t status = api->scene_row_step(from_box_handle(handle)->session, (uint64_t)journey,
                                        (uint64_t)instance, &step);
  set_status_out(env, status_out, status);
  if (status != NUX_MACHINE_OK) return NULL;

  jclass cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineRowStep");
  if (clear_jni_exception(env) || cls == NULL) return NULL;
  jmethodID ctor = (*env)->GetMethodID(env, cls, "<init>", "(IJLjava/lang/String;III)V");
  jstring jname = (step.name.ptr != NULL && step.name.len > 0) ? copy_utf8_string(env, step.name)
                                                               : NULL;
  jobject out = (ctor != NULL)
                    ? (*env)->NewObject(env, cls, ctor, (jint)step.style, (jlong)step.other, jname,
                                        (jint)step.length_ms, (jint)step.entering_ms,
                                        (jint)step.exiting_ms)
                    : NULL;
  if (jname != NULL) (*env)->DeleteLocalRef(env, jname);
  (*env)->DeleteLocalRef(env, cls);
  if (clear_jni_exception(env)) return NULL;
  return out;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneRowBegun(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jlong now_millis) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  return (jint)api->scene_row_begun(from_box_handle(handle)->session, (uint64_t)journey,
                                    (uint64_t)instance, (int64_t)now_millis);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneRowLeft(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  return (jint)api->scene_row_left(from_box_handle(handle)->session, (uint64_t)journey,
                                   (uint64_t)instance);
}

JNIEXPORT jobjectArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneIslands(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return NULL;
  }
  SessionBox *box = from_box_handle(handle);
  size_t count = 0;
  uint32_t status = api->scene_island_count(box->session, (uint64_t)journey, (uint64_t)instance,
                                            &count);
  if (status != NUX_MACHINE_OK || count > (size_t)INT32_MAX) {
    set_status_out(env, status_out, status != NUX_MACHINE_OK ? status : NUX_MACHINE_OUT_OF_RANGE);
    return NULL;
  }
  jclass cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineIsland");
  if (clear_jni_exception(env) || cls == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  jmethodID ctor = (*env)->GetMethodID(env, cls, "<init>",
                                       "(Lai/nuxie/sdk/runtime/NativeMachineSceneObject;IZIIJJI)V");
  jobjectArray out = (ctor != NULL) ? (*env)->NewObjectArray(env, (jsize)count, cls, NULL) : NULL;
  if (clear_jni_exception(env) || out == NULL) {
    (*env)->DeleteLocalRef(env, cls);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  for (size_t i = 0; i < count; i++) {
    NuxMachineIsland island;
    memset(&island, 0, sizeof(island));
    island.struct_size = (uint32_t)sizeof(island);
    status = api->scene_island(box->session, (uint64_t)journey, (uint64_t)instance, i, &island);
    if (status == NUX_MACHINE_ISLAND_DOES_NOT_FIT) {
      memset(&island, 0, sizeof(island));
      island.struct_size = (uint32_t)offsetof(NuxMachineIsland, control_kind);
      status = api->scene_island(box->session, (uint64_t)journey, (uint64_t)instance, i, &island);
    }
    if (status != NUX_MACHINE_OK) {
      (*env)->DeleteLocalRef(env, out);
      (*env)->DeleteLocalRef(env, cls);
      set_status_out(env, status_out, status);
      return NULL;
    }
    jobject box_obj = build_java_scene_object(env, &island.box);
    jobject item = (box_obj != NULL)
                       ? (*env)->NewObject(env, cls, ctor, box_obj, (jint)island.field,
                                           island.has_placeholder != 0 ? JNI_TRUE : JNI_FALSE,
                                           (jint)island.placeholder, (jint)island.kind,
                                           (jlong)island.field_created_id,
                                           (jlong)island.placeholder_created_id,
                                           (jint)island.control_kind)
                       : NULL;
    if (box_obj != NULL) (*env)->DeleteLocalRef(env, box_obj);
    if (clear_jni_exception(env) || item == NULL) {
      if (item != NULL) (*env)->DeleteLocalRef(env, item);
      (*env)->DeleteLocalRef(env, out);
      (*env)->DeleteLocalRef(env, cls);
      set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
      return NULL;
    }
    (*env)->SetObjectArrayElement(env, out, (jsize)i, item);
    (*env)->DeleteLocalRef(env, item);
  }
  (*env)->DeleteLocalRef(env, cls);
  set_status_out(env, status_out, NUX_MACHINE_OK);
  return out;
}

JNIEXPORT jobject JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneIslandState(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jint index,
    jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->scene_island_state == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return NULL;
  }
  if (index < 0) {
    set_status_out(env, status_out, NUX_MACHINE_OUT_OF_RANGE);
    return NULL;
  }
  SessionBox *box = from_box_handle(handle);
  NuxMachineIslandState state;
  memset(&state, 0, sizeof(state));
  state.struct_size = (uint32_t)sizeof(state);
  uint32_t status = api->scene_island_state(box->session, (uint64_t)journey, (uint64_t)instance,
                                            (size_t)index, &state);
  if (status != NUX_MACHINE_OK || state.option_count > (size_t)INT32_MAX) {
    set_status_out(env, status_out,
                   status != NUX_MACHINE_OK ? status : NUX_MACHINE_OUT_OF_RANGE);
    return NULL;
  }
  jclass state_cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineIslandState");
  jclass opt_cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineIslandOption");
  if (clear_jni_exception(env) || state_cls == NULL || opt_cls == NULL) {
    if (opt_cls != NULL) (*env)->DeleteLocalRef(env, opt_cls);
    if (state_cls != NULL) (*env)->DeleteLocalRef(env, state_cls);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  jmethodID state_ctor = (*env)->GetMethodID(
      env, state_cls, "<init>",
      "(IZZZDDDDLjava/lang/String;Ljava/lang/String;Ljava/lang/String;"
      "[Lai/nuxie/sdk/runtime/NativeMachineIslandOption;I)V");
  jmethodID opt_ctor =
      (*env)->GetMethodID(env, opt_cls, "<init>", "(Ljava/lang/String;Ljava/lang/String;Z)V");
  if (clear_jni_exception(env) || state_ctor == NULL || opt_ctor == NULL) {
    (*env)->DeleteLocalRef(env, opt_cls);
    (*env)->DeleteLocalRef(env, state_cls);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }

  bool has_ph = (state.placeholder != NULL && state.placeholder_len > 0);
  bool has_sel = (state.select_value != NULL && state.select_value_len > 0);
  NuxMachineStr label_str = {state.label, state.label_len};
  NuxMachineStr ph_str = {state.placeholder, state.placeholder_len};
  NuxMachineStr sel_str = {state.select_value, state.select_value_len};
  jstring jlabel = copy_utf8_string(env, label_str);
  jstring jph = has_ph ? copy_utf8_string(env, ph_str) : NULL;
  jstring jsel = has_sel ? copy_utf8_string(env, sel_str) : NULL;

  jsize opt_count = (api->scene_island_option != NULL) ? (jsize)state.option_count : 0;
  jobjectArray joptions = (*env)->NewObjectArray(env, opt_count, opt_cls, NULL);
  bool ok = !clear_jni_exception(env) && jlabel != NULL &&
            (!has_ph || jph != NULL) && (!has_sel || jsel != NULL) &&
            joptions != NULL;
  if (!ok) {
    status = NUX_MACHINE_NULL_ARGUMENT;
  }
  for (jsize oi = 0; ok && oi < opt_count; oi++) {
    NuxMachineIslandOption opt;
    memset(&opt, 0, sizeof(opt));
    opt.struct_size = (uint32_t)sizeof(opt);
    status = api->scene_island_option(box->session, (uint64_t)journey, (uint64_t)instance,
                                      (size_t)index, (size_t)oi, &opt);
    if (status != NUX_MACHINE_OK) {
      ok = false;
      break;
    }
    NuxMachineStr oval = {opt.value, opt.value_len};
    NuxMachineStr olbl = {opt.label, opt.label_len};
    jstring joval = copy_utf8_string(env, oval);
    jstring jolbl = copy_utf8_string(env, olbl);
    jobject jopt = (joval != NULL && jolbl != NULL)
                       ? (*env)->NewObject(env, opt_cls, opt_ctor, joval, jolbl,
                                           opt.disabled ? JNI_TRUE : JNI_FALSE)
                       : NULL;
    if (jolbl != NULL) (*env)->DeleteLocalRef(env, jolbl);
    if (joval != NULL) (*env)->DeleteLocalRef(env, joval);
    if (clear_jni_exception(env) || jopt == NULL) {
      if (jopt != NULL) (*env)->DeleteLocalRef(env, jopt);
      ok = false;
      status = NUX_MACHINE_NULL_ARGUMENT;
      break;
    }
    (*env)->SetObjectArrayElement(env, joptions, oi, jopt);
    (*env)->DeleteLocalRef(env, jopt);
    if (clear_jni_exception(env)) {
      ok = false;
      status = NUX_MACHINE_NULL_ARGUMENT;
      break;
    }
  }

  jobject out = NULL;
  if (ok) {
    const size_t focus_desired_end =
        offsetof(NuxMachineIslandState, focus_desired) + sizeof(state.focus_desired);
    const jint focus_desired =
        ((size_t)state.struct_size >= focus_desired_end) ? (jint)state.focus_desired : 0;
    out = (*env)->NewObject(
        env, state_cls, state_ctor, (jint)state.control_kind,
        state.disabled ? JNI_TRUE : JNI_FALSE, state.checked ? JNI_TRUE : JNI_FALSE,
        state.has_slider_step ? JNI_TRUE : JNI_FALSE, (jdouble)state.slider_value,
        (jdouble)state.slider_min, (jdouble)state.slider_max, (jdouble)state.slider_step, jlabel,
        jph, jsel, joptions, focus_desired);
    if (clear_jni_exception(env) || out == NULL) {
      if (out != NULL) (*env)->DeleteLocalRef(env, out);
      out = NULL;
      status = NUX_MACHINE_NULL_ARGUMENT;
    }
  }
  if (joptions != NULL) (*env)->DeleteLocalRef(env, joptions);
  if (jsel != NULL) (*env)->DeleteLocalRef(env, jsel);
  if (jph != NULL) (*env)->DeleteLocalRef(env, jph);
  if (jlabel != NULL) (*env)->DeleteLocalRef(env, jlabel);
  (*env)->DeleteLocalRef(env, opt_cls);
  (*env)->DeleteLocalRef(env, state_cls);
  set_status_out(env, status_out,
                 out != NULL ? NUX_MACHINE_OK
                             : (status != NUX_MACHINE_OK ? status : NUX_MACHINE_NULL_ARGUMENT));
  return out;
}

JNIEXPORT jobjectArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneDrawnFields(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return NULL;
  }
  jclass cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineDrawnField");
  if (clear_jni_exception(env) || cls == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  if (api->scene_drawn_field_count == NULL || api->scene_drawn_field == NULL) {
    jobjectArray empty = (*env)->NewObjectArray(env, 0, cls, NULL);
    bool failed = clear_jni_exception(env) || empty == NULL;
    if (failed && empty != NULL) {
      (*env)->DeleteLocalRef(env, empty);
      empty = NULL;
    }
    (*env)->DeleteLocalRef(env, cls);
    set_status_out(env, status_out, failed ? NUX_MACHINE_NULL_ARGUMENT : NUX_MACHINE_OK);
    return empty;
  }
  SessionBox *box = from_box_handle(handle);
  size_t count = 0;
  uint32_t status = api->scene_drawn_field_count(box->session, (uint64_t)journey,
                                                 (uint64_t)instance, &count);
  if (status != NUX_MACHINE_OK || count > (size_t)INT32_MAX) {
    (*env)->DeleteLocalRef(env, cls);
    set_status_out(env, status_out,
                   status != NUX_MACHINE_OK ? status : NUX_MACHINE_OUT_OF_RANGE);
    return NULL;
  }
  jmethodID ctor = (*env)->GetMethodID(env, cls, "<init>",
                                       "(Lai/nuxie/sdk/runtime/NativeMachineSceneObject;IZIIJJ)V");
  jobjectArray out = (ctor != NULL) ? (*env)->NewObjectArray(env, (jsize)count, cls, NULL) : NULL;
  if (clear_jni_exception(env) || out == NULL) {
    (*env)->DeleteLocalRef(env, cls);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  for (size_t i = 0; i < count; i++) {
    NuxMachineDrawnField drawn;
    memset(&drawn, 0, sizeof(drawn));
    drawn.struct_size = (uint32_t)sizeof(drawn);
    status =
        api->scene_drawn_field(box->session, (uint64_t)journey, (uint64_t)instance, i, &drawn);
    if (status != NUX_MACHINE_OK) {
      (*env)->DeleteLocalRef(env, out);
      (*env)->DeleteLocalRef(env, cls);
      set_status_out(env, status_out, status);
      return NULL;
    }
    jobject box_obj = build_java_scene_object(env, &drawn.box);
    jobject item = (box_obj != NULL)
                       ? (*env)->NewObject(env, cls, ctor, box_obj, (jint)drawn.field,
                                           drawn.has_placeholder != 0 ? JNI_TRUE : JNI_FALSE,
                                           (jint)drawn.placeholder, (jint)drawn.kind,
                                           (jlong)drawn.field_created_id,
                                           (jlong)drawn.placeholder_created_id)
                       : NULL;
    if (box_obj != NULL) (*env)->DeleteLocalRef(env, box_obj);
    if (clear_jni_exception(env) || item == NULL) {
      if (item != NULL) (*env)->DeleteLocalRef(env, item);
      (*env)->DeleteLocalRef(env, out);
      (*env)->DeleteLocalRef(env, cls);
      set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
      return NULL;
    }
    (*env)->SetObjectArrayElement(env, out, (jsize)i, item);
    (*env)->DeleteLocalRef(env, item);
  }
  (*env)->DeleteLocalRef(env, cls);
  set_status_out(env, status_out, NUX_MACHINE_OK);
  return out;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSceneSlide(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jint object_kind,
    jlong local_id, jlong created_id, jintArray path_artboards, jlongArray path_locals,
    jintArray row_key_artboards, jlongArray row_key_hosts, jobjectArray row_key_bytes,
    jdouble normalized, jlong now_millis) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->scene_slide == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;

  MarshaledSceneObject obj;
  if (!marshal_scene_object(env, object_kind, local_id, created_id, path_artboards, path_locals,
                            row_key_artboards, row_key_hosts, row_key_bytes, &obj)) {
    return NUX_MACHINE_WRONG_KIND;
  }
  uint32_t status = api->scene_slide(from_box_handle(handle)->session, (uint64_t)journey,
                                     (uint64_t)instance, &obj.object, (double)normalized,
                                     (int64_t)now_millis);
  release_marshaled_scene_object(env, &obj);
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativePresentationBeginInteractive(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jint gesture,
    jbooleanArray started_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->presentation_begin_interactive == NULL) {
    return NUX_MACHINE_JNI_UNAVAILABLE;
  }
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  bool started = false;
  uint32_t status = api->presentation_begin_interactive(
      from_box_handle(handle)->session, (uint64_t)journey, (uint64_t)instance, (uint32_t)gesture,
      &started);
  if (started_out != NULL && (*env)->GetArrayLength(env, started_out) > 0) {
    jboolean val = started ? JNI_TRUE : JNI_FALSE;
    (*env)->SetBooleanArrayRegion(env, started_out, 0, 1, &val);
  }
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativePresentationScrub(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jfloat progress) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->presentation_scrub == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  return (jint)api->presentation_scrub(from_box_handle(handle)->session, (uint64_t)journey,
                                       (uint64_t)instance, (float)progress);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativePresentationRelease(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jboolean commit,
    jfloat velocity) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->presentation_release == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  return (jint)api->presentation_release(from_box_handle(handle)->session, (uint64_t)journey,
                                         (uint64_t)instance, commit == JNI_TRUE, (float)velocity);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativePresentationForceSettleInteractive(
    JNIEnv *env, jobject self, jlong handle) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->presentation_force_settle_interactive == NULL) {
    return NUX_MACHINE_JNI_UNAVAILABLE;
  }
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  return (jint)api->presentation_force_settle_interactive(from_box_handle(handle)->session);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativePresentationBeginNativeInteractive(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->presentation_begin_native_interactive == NULL) {
    return NUX_MACHINE_JNI_UNAVAILABLE;
  }
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  return (jint)api->presentation_begin_native_interactive(
      from_box_handle(handle)->session, (uint64_t)journey, (uint64_t)instance);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativePresentationEndNativeInteractive(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->presentation_end_native_interactive == NULL) {
    return NUX_MACHINE_JNI_UNAVAILABLE;
  }
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  return (jint)api->presentation_end_native_interactive(
      from_box_handle(handle)->session, (uint64_t)journey, (uint64_t)instance);
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativePresentationSettled(
    JNIEnv *env, jobject self, jlong handle, jlong journey, jlong instance, jlong now_millis) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->presentation_settled == NULL) {
    return NUX_MACHINE_JNI_UNAVAILABLE;
  }
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  return (jint)api->presentation_settled(
      from_box_handle(handle)->session, (uint64_t)journey, (uint64_t)instance,
      (int64_t)now_millis);
}

JNIEXPORT jobject JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSlot(
    JNIEnv *env, jobject self, jlong handle, jbyteArray name_utf8, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->slot == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return NULL;
  }
  if (name_utf8 == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  jsize name_len = (*env)->GetArrayLength(env, name_utf8);
  jbyte *name_ptr = name_len > 0 ? (*env)->GetByteArrayElements(env, name_utf8, NULL) : NULL;
  if (name_len > 0 && name_ptr == NULL) {
    clear_jni_exception(env);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  NuxMachineStr cname = {(const uint8_t *)name_ptr, (size_t)name_len};
  NuxMachineValue cval;
  memset(&cval, 0, sizeof(cval));
  uint32_t status = api->slot(from_box_handle(handle)->session, cname, &cval);
  if (name_ptr != NULL) {
    (*env)->ReleaseByteArrayElements(env, name_utf8, name_ptr, JNI_ABORT);
  }
  if (status != NUX_MACHINE_OK) {
    set_status_out(env, status_out, status);
    return NULL;
  }
  jclass cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineSlotValue");
  if (clear_jni_exception(env) || cls == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  jmethodID ctor = (*env)->GetMethodID(env, cls, "<init>", "(IZDLjava/lang/String;)V");
  if (clear_jni_exception(env) || ctor == NULL) {
    (*env)->DeleteLocalRef(env, cls);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  jstring jtext = NULL;
  bool wants_text = (cval.kind == NUX_MACHINE_VALUE_TEXT || cval.kind == NUX_MACHINE_VALUE_ENUM);
  if (wants_text) {
    jtext = copy_utf8_string(env, cval.text);
    if (jtext == NULL) {
      (*env)->DeleteLocalRef(env, cls);
      set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
      return NULL;
    }
  }
  jobject out = (*env)->NewObject(
      env, cls, ctor, (jint)cval.kind, cval.boolean ? JNI_TRUE : JNI_FALSE,
      (jdouble)cval.number, jtext);
  if (jtext != NULL) (*env)->DeleteLocalRef(env, jtext);
  (*env)->DeleteLocalRef(env, cls);
  if (clear_jni_exception(env) || out == NULL) {
    if (out != NULL) (*env)->DeleteLocalRef(env, out);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  set_status_out(env, status_out, NUX_MACHINE_OK);
  return out;
}

// ============================================================================
// Standalone host-supplied resources & Ed25519 manifest verification (v0.12.0)
// ============================================================================

JNIEXPORT jobjectArray JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeResourceInfos(
    JNIEnv *env, jobject self, jlong handle, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->resource_count == NULL || api->resource_info == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NULL;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return NULL;
  }
  SessionBox *box = from_box_handle(handle);
  size_t count = 0;
  uint32_t status = api->resource_count(box->session, &count);
  if (status != NUX_MACHINE_OK || count > (size_t)INT32_MAX) {
    set_status_out(env, status_out, status != NUX_MACHINE_OK ? status : NUX_MACHINE_OUT_OF_RANGE);
    return NULL;
  }
  jclass cls = (*env)->FindClass(env, "ai/nuxie/sdk/runtime/NativeMachineResourceInfo");
  if (clear_jni_exception(env) || cls == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  jmethodID ctor = (*env)->GetMethodID(env, cls, "<init>", "(Ljava/lang/String;IZIZ)V");
  jobjectArray out = ctor != NULL ? (*env)->NewObjectArray(env, (jsize)count, cls, NULL) : NULL;
  if (clear_jni_exception(env) || out == NULL) {
    (*env)->DeleteLocalRef(env, cls);
    set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
    return NULL;
  }
  for (size_t i = 0; i < count; i++) {
    NuxMachineStr name = {NULL, 0};
    uint32_t value_kind = 0;
    bool optional = false;
    uint32_t place = 0;
    bool host_settable = false;
    status = api->resource_info(box->session, i, &name, &value_kind, &optional, &place,
                                &host_settable);
    if (status != NUX_MACHINE_OK) {
      (*env)->DeleteLocalRef(env, out);
      (*env)->DeleteLocalRef(env, cls);
      set_status_out(env, status_out, status);
      return NULL;
    }
    jstring jname = copy_utf8_string(env, name);
    jobject item = (jname != NULL)
                       ? (*env)->NewObject(env, cls, ctor, jname, (jint)value_kind,
                                           optional ? JNI_TRUE : JNI_FALSE, (jint)place,
                                           host_settable ? JNI_TRUE : JNI_FALSE)
                       : NULL;
    if (jname != NULL) (*env)->DeleteLocalRef(env, jname);
    if (clear_jni_exception(env) || item == NULL) {
      if (item != NULL) (*env)->DeleteLocalRef(env, item);
      (*env)->DeleteLocalRef(env, out);
      (*env)->DeleteLocalRef(env, cls);
      set_status_out(env, status_out, NUX_MACHINE_NULL_ARGUMENT);
      return NULL;
    }
    (*env)->SetObjectArrayElement(env, out, (jsize)i, item);
    (*env)->DeleteLocalRef(env, item);
  }
  (*env)->DeleteLocalRef(env, cls);
  set_status_out(env, status_out, NUX_MACHINE_OK);
  return out;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSetResource(
    JNIEnv *env, jobject self, jlong handle, jbyteArray name_utf8, jint value_kind,
    jboolean boolean_value, jdouble number_value, jbyteArray text_utf8, jlong now_millis) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->set_resource == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  if (name_utf8 == NULL) return NUX_MACHINE_NULL_ARGUMENT;

  jsize name_len = (*env)->GetArrayLength(env, name_utf8);
  jbyte *name_ptr = name_len > 0 ? (*env)->GetByteArrayElements(env, name_utf8, NULL) : NULL;
  if (name_len > 0 && name_ptr == NULL) return NUX_MACHINE_NULL_ARGUMENT;

  jsize text_len = text_utf8 != NULL ? (*env)->GetArrayLength(env, text_utf8) : 0;
  jbyte *text_ptr = text_len > 0 ? (*env)->GetByteArrayElements(env, text_utf8, NULL) : NULL;
  if (text_len > 0 && text_ptr == NULL) {
    if (name_ptr != NULL) (*env)->ReleaseByteArrayElements(env, name_utf8, name_ptr, JNI_ABORT);
    return NUX_MACHINE_NULL_ARGUMENT;
  }

  NuxMachineStr cname = {(const uint8_t *)name_ptr, (size_t)name_len};
  NuxMachineValue cval;
  memset(&cval, 0, sizeof(cval));
  cval.kind = (uint32_t)value_kind;
  cval.boolean = boolean_value == JNI_TRUE;
  cval.number = (double)number_value;
  cval.text.ptr = (const uint8_t *)text_ptr;
  cval.text.len = (size_t)text_len;

  uint32_t status =
      api->set_resource(from_box_handle(handle)->session, cname, cval, (int64_t)now_millis);

  if (text_ptr != NULL) (*env)->ReleaseByteArrayElements(env, text_utf8, text_ptr, JNI_ABORT);
  if (name_ptr != NULL) (*env)->ReleaseByteArrayElements(env, name_utf8, name_ptr, JNI_ABORT);
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeSetResourceJson(
    JNIEnv *env, jobject self, jlong handle, jbyteArray name_utf8, jbyteArray json_utf8,
    jlong now_millis) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->set_resource_json == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (handle == 0) return NUX_MACHINE_NOT_A_SESSION;
  if (name_utf8 == NULL || json_utf8 == NULL) return NUX_MACHINE_NULL_ARGUMENT;

  jsize name_len = (*env)->GetArrayLength(env, name_utf8);
  jbyte *name_ptr = name_len > 0 ? (*env)->GetByteArrayElements(env, name_utf8, NULL) : NULL;
  if (name_len > 0 && name_ptr == NULL) return NUX_MACHINE_NULL_ARGUMENT;

  jsize json_len = (*env)->GetArrayLength(env, json_utf8);
  jbyte *json_ptr = json_len > 0 ? (*env)->GetByteArrayElements(env, json_utf8, NULL) : NULL;
  if (json_len > 0 && json_ptr == NULL) {
    if (name_ptr != NULL) (*env)->ReleaseByteArrayElements(env, name_utf8, name_ptr, JNI_ABORT);
    return NUX_MACHINE_NULL_ARGUMENT;
  }

  NuxMachineStr cname = {(const uint8_t *)name_ptr, (size_t)name_len};
  NuxMachineStr cjson = {(const uint8_t *)json_ptr, (size_t)json_len};
  uint32_t status =
      api->set_resource_json(from_box_handle(handle)->session, cname, cjson, (int64_t)now_millis);

  if (json_ptr != NULL) (*env)->ReleaseByteArrayElements(env, json_utf8, json_ptr, JNI_ABORT);
  if (name_ptr != NULL) (*env)->ReleaseByteArrayElements(env, name_utf8, name_ptr, JNI_ABORT);
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeVerifyEd25519Strict(
    JNIEnv *env, jobject self, jbyteArray message, jbyteArray signature, jbyteArray public_key) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->verify_ed25519_strict == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (message == NULL || signature == NULL || public_key == NULL) return NUX_MACHINE_NULL_ARGUMENT;

  jsize msg_len = (*env)->GetArrayLength(env, message);
  jsize sig_len = (*env)->GetArrayLength(env, signature);
  jsize key_len = (*env)->GetArrayLength(env, public_key);

  jbyte *msg_ptr = msg_len > 0 ? (*env)->GetByteArrayElements(env, message, NULL) : NULL;
  if (msg_len > 0 && msg_ptr == NULL) return NUX_MACHINE_NULL_ARGUMENT;

  jbyte *sig_ptr = sig_len > 0 ? (*env)->GetByteArrayElements(env, signature, NULL) : NULL;
  if (sig_len > 0 && sig_ptr == NULL) {
    if (msg_ptr != NULL) (*env)->ReleaseByteArrayElements(env, message, msg_ptr, JNI_ABORT);
    return NUX_MACHINE_NULL_ARGUMENT;
  }

  jbyte *key_ptr = key_len > 0 ? (*env)->GetByteArrayElements(env, public_key, NULL) : NULL;
  if (key_len > 0 && key_ptr == NULL) {
    if (sig_ptr != NULL) (*env)->ReleaseByteArrayElements(env, signature, sig_ptr, JNI_ABORT);
    if (msg_ptr != NULL) (*env)->ReleaseByteArrayElements(env, message, msg_ptr, JNI_ABORT);
    return NUX_MACHINE_NULL_ARGUMENT;
  }

  uint32_t status = api->verify_ed25519_strict(
      (const uint8_t *)msg_ptr, (size_t)msg_len,
      (const uint8_t *)sig_ptr, (size_t)sig_len,
      (const uint8_t *)key_ptr, (size_t)key_len);

  if (key_ptr != NULL) (*env)->ReleaseByteArrayElements(env, public_key, key_ptr, JNI_ABORT);
  if (sig_ptr != NULL) (*env)->ReleaseByteArrayElements(env, signature, sig_ptr, JNI_ABORT);
  if (msg_ptr != NULL) (*env)->ReleaseByteArrayElements(env, message, msg_ptr, JNI_ABORT);
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeVerifyManifestSignature(
    JNIEnv *env, jobject self, jbyteArray manifest_bytes, jbyteArray signature_json_bytes,
    jobjectArray key_ids_utf8, jobjectArray public_keys_32, jintArray matched_index_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL || api->verify_manifest_signature == NULL) return NUX_MACHINE_JNI_UNAVAILABLE;
  if (manifest_bytes == NULL || signature_json_bytes == NULL || key_ids_utf8 == NULL ||
      public_keys_32 == NULL) {
    return NUX_MACHINE_NULL_ARGUMENT;
  }

  jsize pin_count = (*env)->GetArrayLength(env, public_keys_32);
  if (pin_count <= 0 || pin_count > 16 || (*env)->GetArrayLength(env, key_ids_utf8) != pin_count) {
    return NUX_MACHINE_KEY_INVALID;
  }

  jsize man_len = (*env)->GetArrayLength(env, manifest_bytes);
  jsize sig_len = (*env)->GetArrayLength(env, signature_json_bytes);
  jbyte *man_ptr = man_len > 0 ? (*env)->GetByteArrayElements(env, manifest_bytes, NULL) : NULL;
  if (man_len > 0 && man_ptr == NULL) return NUX_MACHINE_NULL_ARGUMENT;

  jbyte *sig_ptr =
      sig_len > 0 ? (*env)->GetByteArrayElements(env, signature_json_bytes, NULL) : NULL;
  if (sig_len > 0 && sig_ptr == NULL) {
    if (man_ptr != NULL) (*env)->ReleaseByteArrayElements(env, manifest_bytes, man_ptr, JNI_ABORT);
    return NUX_MACHINE_NULL_ARGUMENT;
  }

  NuxMachinePinnedKey pinned[16];
  jbyteArray key_id_refs[16];
  jbyte *key_id_ptrs[16];
  memset(pinned, 0, sizeof(pinned));
  memset(key_id_refs, 0, sizeof(key_id_refs));
  memset(key_id_ptrs, 0, sizeof(key_id_ptrs));

  uint32_t status = NUX_MACHINE_OK;
  for (jsize i = 0; i < pin_count; i++) {
    jbyteArray pk_arr = (jbyteArray)(*env)->GetObjectArrayElement(env, public_keys_32, i);
    if (clear_jni_exception(env) || pk_arr == NULL) {
      if (pk_arr != NULL) (*env)->DeleteLocalRef(env, pk_arr);
      status = NUX_MACHINE_KEY_INVALID;
      goto cleanup_manifest_sig;
    }
    jsize pk_len = (*env)->GetArrayLength(env, pk_arr);
    if (pk_len != 32) {
      (*env)->DeleteLocalRef(env, pk_arr);
      status = NUX_MACHINE_KEY_INVALID;
      goto cleanup_manifest_sig;
    }
    (*env)->GetByteArrayRegion(env, pk_arr, 0, 32, (jbyte *)pinned[i].public_key);
    (*env)->DeleteLocalRef(env, pk_arr);
    if (clear_jni_exception(env)) {
      status = NUX_MACHINE_KEY_INVALID;
      goto cleanup_manifest_sig;
    }

    jbyteArray kid_arr = (jbyteArray)(*env)->GetObjectArrayElement(env, key_ids_utf8, i);
    if (clear_jni_exception(env)) {
      if (kid_arr != NULL) (*env)->DeleteLocalRef(env, kid_arr);
      status = NUX_MACHINE_KEY_INVALID;
      goto cleanup_manifest_sig;
    }
    if (kid_arr != NULL) {
      jsize kid_len = (*env)->GetArrayLength(env, kid_arr);
      if (kid_len > 0) {
        jbyte *kid_ptr = (*env)->GetByteArrayElements(env, kid_arr, NULL);
        if (kid_ptr == NULL) {
          (*env)->DeleteLocalRef(env, kid_arr);
          status = NUX_MACHINE_NULL_ARGUMENT;
          goto cleanup_manifest_sig;
        }
        key_id_refs[i] = kid_arr;
        key_id_ptrs[i] = kid_ptr;
        pinned[i].key_id.ptr = (const uint8_t *)kid_ptr;
        pinned[i].key_id.len = (size_t)kid_len;
      } else {
        (*env)->DeleteLocalRef(env, kid_arr);
      }
    }
  }

  size_t matched_index = 0;
  status = api->verify_manifest_signature(
      (const uint8_t *)man_ptr, (size_t)man_len,
      (const uint8_t *)sig_ptr, (size_t)sig_len,
      pinned, (size_t)pin_count, &matched_index);
  if (status == NUX_MACHINE_OK && matched_index_out != NULL &&
      (*env)->GetArrayLength(env, matched_index_out) > 0) {
    jint out_idx = (jint)matched_index;
    (*env)->SetIntArrayRegion(env, matched_index_out, 0, 1, &out_idx);
    clear_jni_exception(env);
  }

cleanup_manifest_sig:
  for (jsize i = 0; i < pin_count; i++) {
    if (key_id_ptrs[i] != NULL) {
      (*env)->ReleaseByteArrayElements(env, key_id_refs[i], key_id_ptrs[i], JNI_ABORT);
    }
    if (key_id_refs[i] != NULL) {
      (*env)->DeleteLocalRef(env, key_id_refs[i]);
    }
  }
  if (sig_ptr != NULL) {
    (*env)->ReleaseByteArrayElements(env, signature_json_bytes, sig_ptr, JNI_ABORT);
  }
  if (man_ptr != NULL) {
    (*env)->ReleaseByteArrayElements(env, manifest_bytes, man_ptr, JNI_ABORT);
  }
  return (jint)status;
}

// ============================================================================
// Web surface cross-surface handoff
// ============================================================================

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeStartEntrySurface(
    JNIEnv *env, jobject self, jlong handle, jint start_index, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return NUX_MACHINE_ENTRY_SURFACE_CLIENT;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return NUX_MACHINE_ENTRY_SURFACE_CLIENT;
  }
  if (start_index < 0) {
    set_status_out(env, status_out, NUX_MACHINE_OUT_OF_RANGE);
    return NUX_MACHINE_ENTRY_SURFACE_CLIENT;
  }
  SessionBox *box = from_box_handle(handle);
  uint32_t surface = NUX_MACHINE_ENTRY_SURFACE_CLIENT;
  uint32_t status = api->start_entry_surface(box->session, (size_t)start_index, &surface);
  set_status_out(env, status_out, status);
  return (jint)surface;
}

JNIEXPORT jboolean JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeIsWaitingWebSurface(
    JNIEnv *env, jobject self, jlong handle, jintArray status_out) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    set_status_out(env, status_out, NUX_MACHINE_JNI_UNAVAILABLE);
    return JNI_FALSE;
  }
  if (handle == 0) {
    set_status_out(env, status_out, NUX_MACHINE_NOT_A_SESSION);
    return JNI_FALSE;
  }
  SessionBox *box = from_box_handle(handle);
  bool waiting = false;
  uint32_t status = api->is_waiting_web_surface(box->session, &waiting);
  set_status_out(env, status_out, status);
  return (status == NUX_MACHINE_OK && waiting) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeWebSurfaceResume(
    JNIEnv *env, jobject self, jlong handle, jbyteArray route_utf8, jobjectArray params_utf8,
    jbyteArray state_json_utf8, jint mode, jlong now_millis) {
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    return (jint)NUX_MACHINE_JNI_UNAVAILABLE;
  }
  if (handle == 0) return (jint)NUX_MACHINE_NOT_A_SESSION;
  if (route_utf8 == NULL || state_json_utf8 == NULL) return (jint)NUX_MACHINE_NULL_ARGUMENT;

  jsize route_len = (*env)->GetArrayLength(env, route_utf8);
  jbyte *route_ptr = route_len > 0 ? (*env)->GetByteArrayElements(env, route_utf8, NULL) : NULL;
  if (route_len > 0 && route_ptr == NULL) return (jint)NUX_MACHINE_NULL_ARGUMENT;

  jsize state_len = (*env)->GetArrayLength(env, state_json_utf8);
  jbyte *state_ptr =
      state_len > 0 ? (*env)->GetByteArrayElements(env, state_json_utf8, NULL) : NULL;
  if (state_len > 0 && state_ptr == NULL) {
    if (route_ptr != NULL) (*env)->ReleaseByteArrayElements(env, route_utf8, route_ptr, JNI_ABORT);
    return (jint)NUX_MACHINE_NULL_ARGUMENT;
  }

  jsize param_count = (params_utf8 != NULL) ? (*env)->GetArrayLength(env, params_utf8) : 0;
  NuxMachineStr *c_params = NULL;
  jbyteArray *param_arrs = NULL;
  jbyte **param_ptrs = NULL;
  bool ok = true;

  if (param_count > 0) {
    c_params = calloc((size_t)param_count, sizeof(NuxMachineStr));
    param_arrs = calloc((size_t)param_count, sizeof(jbyteArray));
    param_ptrs = calloc((size_t)param_count, sizeof(jbyte *));
    if (c_params == NULL || param_arrs == NULL || param_ptrs == NULL) {
      ok = false;
    } else {
      for (jsize i = 0; i < param_count; i++) {
        jbyteArray elem = (jbyteArray)(*env)->GetObjectArrayElement(env, params_utf8, i);
        if (clear_jni_exception(env) || elem == NULL) {
          if (elem != NULL) (*env)->DeleteLocalRef(env, elem);
          ok = false;
          break;
        }
        param_arrs[i] = elem;
        jsize plen = (*env)->GetArrayLength(env, elem);
        if (plen > 0) {
          jbyte *pptr = (*env)->GetByteArrayElements(env, elem, NULL);
          if (pptr == NULL) {
            ok = false;
            break;
          }
          param_ptrs[i] = pptr;
          c_params[i].ptr = (const uint8_t *)pptr;
          c_params[i].len = (size_t)plen;
        }
      }
    }
  }

  uint32_t status = NUX_MACHINE_NULL_ARGUMENT;
  if (ok) {
    SessionBox *box = from_box_handle(handle);
    NuxMachineStr c_route = {(const uint8_t *)route_ptr, (size_t)route_len};
    NuxMachineStr c_state = {(const uint8_t *)state_ptr, (size_t)state_len};
    status = api->web_surface_resume(box->session, c_route, c_params, (size_t)param_count, c_state,
                                     (uint32_t)mode, (int64_t)now_millis);
  }

  if (param_arrs != NULL && param_ptrs != NULL) {
    for (jsize i = 0; i < param_count; i++) {
      if (param_ptrs[i] != NULL) {
        (*env)->ReleaseByteArrayElements(env, param_arrs[i], param_ptrs[i], JNI_ABORT);
      }
      if (param_arrs[i] != NULL) {
        (*env)->DeleteLocalRef(env, param_arrs[i]);
      }
    }
  }
  free(param_ptrs);
  free(param_arrs);
  free(c_params);
  if (state_ptr != NULL) {
    (*env)->ReleaseByteArrayElements(env, state_json_utf8, state_ptr, JNI_ABORT);
  }
  if (route_ptr != NULL) {
    (*env)->ReleaseByteArrayElements(env, route_utf8, route_ptr, JNI_ABORT);
  }
  return (jint)status;
}

JNIEXPORT jint JNICALL
Java_ai_nuxie_sdk_runtime_NuxMachineNativeBridge_nativeWebSurfaceCancel(
    JNIEnv *env, jobject self, jlong handle, jlong now_millis) {
  (void)env;
  (void)self;
  const MachineApi *api = ensure_machine_api();
  if (api == NULL) {
    return (jint)NUX_MACHINE_JNI_UNAVAILABLE;
  }
  if (handle == 0) return (jint)NUX_MACHINE_NOT_A_SESSION;
  SessionBox *box = from_box_handle(handle);
  return (jint)api->web_surface_cancel(box->session, (int64_t)now_millis);
}
