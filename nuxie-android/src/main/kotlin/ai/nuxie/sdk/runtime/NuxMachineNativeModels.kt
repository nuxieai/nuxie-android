package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.nux.NuxMachineCallID
import ai.nuxie.sdk.nux.NuxMachineDetent
import ai.nuxie.sdk.nux.NuxMachineEnding
import ai.nuxie.sdk.nux.NuxMachineError
import ai.nuxie.sdk.nux.NuxMachineFieldKind
import ai.nuxie.sdk.nux.NuxMachinePresentation
import ai.nuxie.sdk.nux.NuxMachinePresented
import ai.nuxie.sdk.nux.NuxMachineShown
import ai.nuxie.sdk.nux.NuxMachineSwipeWould
import ai.nuxie.sdk.nux.NuxMachineValue

// Status codes matching `nux_machine_abi.h` / `nux_machine.h`.
internal const val NUX_MACHINE_OK = 0
internal const val NUX_MACHINE_NULL_ARGUMENT = 1
internal const val NUX_MACHINE_NOT_A_SESSION = 2
internal const val NUX_MACHINE_BUSY = 3
internal const val NUX_MACHINE_PANICKED = 4
internal const val NUX_MACHINE_NOT_UTF8 = 5
internal const val NUX_MACHINE_REFUSED = 6
internal const val NUX_MACHINE_DECLINED = 7
internal const val NUX_MACHINE_ENDED = 8
internal const val NUX_MACHINE_FAULTED = 9
internal const val NUX_MACHINE_NO_RECORD = 10
internal const val NUX_MACHINE_UNKNOWN_EVENT = 11
internal const val NUX_MACHINE_UNKNOWN_INSTANCE = 12
internal const val NUX_MACHINE_UNKNOWN_CALL = 15
internal const val NUX_MACHINE_UNKNOWN_SLOT = 18
internal const val NUX_MACHINE_VALUE_NOT_CARRIED = 19
internal const val NUX_MACHINE_OUT_OF_RANGE = 20
internal const val NUX_MACHINE_WRONG_KIND = 21
internal const val NUX_MACHINE_NO_ARTBOARD = 24
internal const val NUX_MACHINE_REPLY_DOES_NOT_FIT = 25
internal const val NUX_MACHINE_ENVIRONMENT_DOES_NOT_FIT = 26
internal const val NUX_MACHINE_PLACE_DOES_NOT_FIT = 27
internal const val NUX_MACHINE_HOST_FAULT_DOES_NOT_FIT = 29
internal const val NUX_MACHINE_CONTROL_DOES_NOT_FIT = 30
internal const val NUX_MACHINE_NOT_AN_ISLAND = 31
internal const val NUX_MACHINE_ISLAND_DOES_NOT_FIT = 32
internal const val NUX_MACHINE_IN_A_PAGE = 33
internal const val NUX_MACHINE_ROW_STEP_DOES_NOT_FIT = 34
internal const val NUX_MACHINE_CLOCK_DOES_NOT_FIT = 35
internal const val NUX_MACHINE_BYTES_REFUSED = 36
internal const val NUX_MACHINE_NOT_NEW = 38
internal const val NUX_MACHINE_DISK_REFUSED = 39
internal const val NUX_MACHINE_SIGNATURE_INVALID = 40
internal const val NUX_MACHINE_KEY_INVALID = 41
internal const val NUX_MACHINE_SERVER_UNAVAILABLE = 42
internal const val NUX_MACHINE_UNKNOWN_RESOURCE = 43
internal const val NUX_MACHINE_RESOURCE_DOES_NOT_FIT = 44
internal const val NUX_MACHINE_NOT_A_PLAN = 45
internal const val NUX_MACHINE_JNI_UNAVAILABLE = 1000

// Row kinds.
internal const val NUX_MACHINE_ROW_PRESENT = 1
internal const val NUX_MACHINE_ROW_POP = 2
internal const val NUX_MACHINE_ROW_DISMISS = 3
internal const val NUX_MACHINE_ROW_CALL = 5
internal const val NUX_MACHINE_ROW_WAKE_AT = 6
internal const val NUX_MACHINE_ROW_END = 7
internal const val NUX_MACHINE_ROW_NOTE = 8
internal const val NUX_MACHINE_ROW_HAND_OVER = 9
internal const val NUX_MACHINE_ROW_SAVE = 10
internal const val NUX_MACHINE_ROW_OPEN_WEB_SURFACE = 11
internal const val NUX_MACHINE_ROW_HAPTIC = 12

// Entry surfaces matching NUX_MACHINE_ENTRY_SURFACE_*.
internal const val NUX_MACHINE_ENTRY_SURFACE_CLIENT = 0
internal const val NUX_MACHINE_ENTRY_SURFACE_SERVER = 1
internal const val NUX_MACHINE_ENTRY_SURFACE_WEB = 2

// Web surface return modes matching NUX_MACHINE_WEB_RETURN_*.
internal const val NUX_MACHINE_WEB_RETURN_PUSH = 0
internal const val NUX_MACHINE_WEB_RETURN_REPLACE = 1
internal const val NUX_MACHINE_WEB_RETURN_GO = 2

// Value kinds.
internal const val NUX_MACHINE_VALUE_BOOLEAN = 1
internal const val NUX_MACHINE_VALUE_NUMBER = 2
internal const val NUX_MACHINE_VALUE_TEXT = 3
internal const val NUX_MACHINE_VALUE_ENUM = 4
internal const val NUX_MACHINE_VALUE_NONE = 5
internal const val NUX_MACHINE_VALUE_DURATION = 6
internal const val NUX_MACHINE_VALUE_MOMENT = 7
internal const val NUX_MACHINE_VALUE_SHAPE = 8
internal const val NUX_MACHINE_VALUE_LIST = 9

// Asset kinds.
internal const val NUX_MACHINE_ASSET_PICTURE = 1
internal const val NUX_MACHINE_ASSET_FONT = 2
internal const val NUX_MACHINE_ASSET_PLATFORM_FONT = 4
internal const val NUX_MACHINE_ASSET_PLATFORM_FONT_ITALIC = 5
internal const val NUX_MACHINE_ASSET_VIDEO = 6
internal const val NUX_MACHINE_ASSET_SCRIPT = 7
internal const val NUX_MACHINE_ASSET_SHADER = 8
internal const val NUX_MACHINE_ASSET_MODEL3D = 9
internal const val NUX_MACHINE_ASSET_AUDIO = 10

// Failure codes.
internal const val NUX_MACHINE_FAILURE_OFFLINE = 0
internal const val NUX_MACHINE_FAILURE_TIMEOUT = 1
internal const val NUX_MACHINE_FAILURE_REFUSED = 2
internal const val NUX_MACHINE_FAILURE_SHAPE = 3
internal const val NUX_MACHINE_FAILURE_ERROR = 4

// Host fault codes.
internal const val NUX_MACHINE_HOST_FAULT_FIRST_FRAME_DEADLINE = 0
internal const val NUX_MACHINE_HOST_FAULT_ENGINE_DEADLINE = 1

// Place constants.
internal const val NUX_MACHINE_PLACE_CLIENT = 0
internal const val NUX_MACHINE_PLACE_SERVER = 1

// Asked outcomes.
internal const val NUX_MACHINE_ASKED_REPLIED = 0
internal const val NUX_MACHINE_ASKED_WAITS = 1
internal const val NUX_MACHINE_ASKED_OFFLINE = 2

// Press kinds matching NUX_PLAYER_PRESS_*.
internal const val NUX_PLAYER_PRESS_TAP = 0
internal const val NUX_PLAYER_PRESS_CHANGE = 1
internal const val NUX_PLAYER_PRESS_SUBMIT = 2
internal const val NUX_PLAYER_PRESS_SLIDE = 4
internal const val NUX_PLAYER_PRESS_BLUR = 5
internal const val NUX_PLAYER_PRESS_DISMISS = 6

// Island control kinds matching NUX_MACHINE_ISLAND_CONTROL_*.
internal const val NUX_MACHINE_ISLAND_CONTROL_INPUT = 0
internal const val NUX_MACHINE_ISLAND_CONTROL_BUTTON = 1
internal const val NUX_MACHINE_ISLAND_CONTROL_TOGGLE = 2
internal const val NUX_MACHINE_ISLAND_CONTROL_SLIDER = 3
internal const val NUX_MACHINE_ISLAND_CONTROL_SELECT = 4

// Island control event kinds matching NUX_MACHINE_CONTROL_*.
internal const val NUX_MACHINE_CONTROL_CHANGE = 1
internal const val NUX_MACHINE_CONTROL_SUBMIT = 2
internal const val NUX_MACHINE_CONTROL_PRESS = 3
internal const val NUX_MACHINE_CONTROL_TOGGLE = 4
internal const val NUX_MACHINE_CONTROL_SLIDE = 5
internal const val NUX_MACHINE_CONTROL_SELECT = 6
internal const val NUX_MACHINE_CONTROL_BLUR = 7

// Scene command object kinds matching NUX_SCENE_COMMAND_OBJECT_*.
internal const val NUX_SCENE_COMMAND_OBJECT_NONE = 0
internal const val NUX_SCENE_COMMAND_OBJECT_LOADED = 1
internal const val NUX_SCENE_COMMAND_OBJECT_ID = 2

// Declined threshold separating quiet declines (< 64) from fault declines (>= 64).
internal const val NUX_MACHINE_DECLINED_WRONG = 64

// ============================================================================
// JNI construction shapes (descriptors referenced by nux_machine_jni.c
// and nuxie_runtime_android.c).
// ============================================================================

internal interface NativeMachineClockCallback {
    fun nextTimeOfDay(afterMillis: Long, hour: Int, minute: Int): Long
}

internal data class NativeMachineStartEvent(
    val event: String,
    val place: Int,
    val entrySurface: Int = if (place == NUX_MACHINE_PLACE_SERVER) {
        NUX_MACHINE_ENTRY_SURFACE_SERVER
    } else {
        NUX_MACHINE_ENTRY_SURFACE_CLIENT
    },
)

internal data class NativeMachinePlanStartEvent(
    val event: String,
    val place: Int,
    val requiresServerAnswers: Boolean,
)

internal data class NativeMachineResourceInfo(
    val name: String,
    val valueKind: Int,
    val optional: Boolean,
    val place: Int,
    val hostSettable: Boolean,
)

internal data class NuxMachineResourceInfo(
    val name: String,
    val valueKind: Int,
    val optional: Boolean,
    val isServer: Boolean,
    val hostSettable: Boolean,
)

internal data class NativeMachineTrack(
    val record: Long,
    val generation: Int,
    val counter: Long,
    val atMillis: Long,
    val name: String,
    val properties: String,
)

internal data class NativeMachineArgument(
    val name: String,
    val kind: Int,
    val booleanValue: Boolean,
    val numberValue: Double,
    val milliseconds: Long,
    val textValue: String,
    val childrenCount: Int,
)

internal data class NativeMachineSlotValue(
    val kind: Int,
    val booleanValue: Boolean,
    val numberValue: Double,
    val textValue: String?,
)

internal class NativeMachineEffect(
    val kind: Int,
    val route: String?,
    val instance: Long,
    val presentation: Int,
    val hasReason: Boolean,
    val reason: String?,
    val callRecord: Long,
    val callGeneration: Int,
    val callCounter: Long,
    val externName: String?,
    val awaited: Boolean,
    val place: Int,
    val hasMoment: Boolean,
    val momentMillis: Long,
    val endOrNoteCode: Int,
    val arguments: Array<NativeMachineArgument>,
    val library: String? = null,
    val webQuery: String? = null,
    val webParamNames: Array<String> = emptyArray(),
    val webParamValues: Array<String> = emptyArray(),
    val hapticPreset: String? = null,
    val hapticIntensity: Float = 0f,
)

internal data class NativeMachineDetent(
    val kind: Int,
    val value: Double,
)

internal class NativeMachinePresented(
    val journey: Long,
    val instance: Long,
    val route: String,
    val presentation: Int,
    val detents: Array<NativeMachineDetent>,
    val swipePolicyKind: Int,
    val swipeControl: String?,
    val swipeDownWould: Int,
    val swipeBackWould: Int,
    val pageJourney: Long,
    val pageInstance: Long,
)

internal data class NativeMachineSceneAsset(
    val kind: Int,
    val path: String?,
    val width: Int = 0,
    val height: Int = 0,
) {
    constructor(kind: Int, path: String?) : this(kind = kind, path = path, width = 0, height = 0)
}

internal data class NativeMachineRowStep(
    val style: Int,
    val other: Long,
    val name: String?,
    val lengthMs: Int,
    val enteringMs: Int,
    val exitingMs: Int,
)

internal class NativeMachineSceneObject(
    val objectKind: Int,
    val localId: Long,
    val createdId: Long,
    val pathArtboards: IntArray,
    val pathLocals: LongArray,
    val rowKeyArtboards: IntArray,
    val rowKeyHosts: LongArray,
    val rowKeyBytes: Array<ByteArray>,
)

internal data class NativeMachineIsland(
    val box: NativeMachineSceneObject,
    val field: Int,
    val hasPlaceholder: Boolean,
    val placeholder: Int,
    val kind: Int,
    val fieldCreatedId: Long = 0L,
    val placeholderCreatedId: Long = 0L,
    val controlKind: Int = NUX_MACHINE_ISLAND_CONTROL_INPUT,
)

internal data class NativeMachineDrawnField(
    val box: NativeMachineSceneObject,
    val field: Int,
    val hasPlaceholder: Boolean,
    val placeholder: Int,
    val kind: Int,
    val fieldCreatedId: Long = 0L,
    val placeholderCreatedId: Long = 0L,
)

internal data class NativeMachineIslandOption(
    val value: String,
    val label: String,
    val disabled: Boolean,
)

internal class NativeMachineIslandState(
    val controlKind: Int,
    val disabled: Boolean,
    val checked: Boolean,
    val hasSliderStep: Boolean,
    val sliderValue: Double,
    val sliderMin: Double,
    val sliderMax: Double,
    val sliderStep: Double,
    val label: String,
    val placeholder: String?,
    val selectValue: String?,
    val options: Array<NativeMachineIslandOption>,
    val focusDesired: Int = 0,
)

internal data class NativePlayerPress(
    val kind: Int,
    val sceneObject: NativeMachineSceneObject,
    val hasText: Boolean,
    val text: String?,
    val value: Float = 0f,
)

internal data class NativePlayerSwipe(
    val direction: Int,
    val sceneObject: NativeMachineSceneObject,
)

// ============================================================================
// Typed Kotlin models used by NuxMachineEdge and NuxieRuntimePlayer
// ============================================================================

internal data class NuxieScenePathSegment(
    val artboardGlobalId: Int,
    val localId: Long,
)

internal class NuxieSceneRowKey(
    val artboardGlobalId: Int,
    val hostLocalId: Long,
    key: ByteArray,
) {
    val key: ByteArray = key.copyOf()

    override fun equals(other: Any?): Boolean =
        this === other || (other is NuxieSceneRowKey &&
            artboardGlobalId == other.artboardGlobalId &&
            hostLocalId == other.hostLocalId &&
            key.contentEquals(other.key))

    override fun hashCode(): Int {
        var result = artboardGlobalId
        result = 31 * result + hostLocalId.hashCode()
        result = 31 * result + key.contentHashCode()
        return result
    }
}

internal data class NuxieSceneObject(
    val objectKind: Int,
    val localId: Long,
    val createdId: Long,
    val path: List<NuxieScenePathSegment> = emptyList(),
    val rowKeys: List<NuxieSceneRowKey> = emptyList(),
) {
    /**
     * Stable object path key matching iOS `unplaced(_:of:)`:
     * `<artboardGlobalId>:<localId>/.../<localId|c<createdId>>`, disambiguated
     * with row keys when hosted inside a dynamic list row.
     */
    fun islandObjectKey(): String {
        val leaf = if (objectKind == NUX_SCENE_COMMAND_OBJECT_ID) "c$createdId" else "$localId"
        if (path.isEmpty() && rowKeys.isEmpty()) return leaf
        return buildString {
            for (segment in path) {
                append(segment.artboardGlobalId)
                append(':')
                append(segment.localId)
                append('/')
            }
            if (rowKeys.isNotEmpty()) {
                for (row in rowKeys) {
                    append(row.artboardGlobalId)
                    append('@')
                    append(row.hostLocalId)
                    append('[')
                    for (b in row.key) {
                        val v = b.toInt() and 0xFF
                        append(HEX_CHARS[v ushr 4])
                        append(HEX_CHARS[v and 0x0F])
                    }
                    append("]/")
                }
            }
            append(leaf)
        }
    }

    private companion object {
        const val HEX_CHARS = "0123456789abcdef"
    }
}

/** Which platform control kind a [NuxMachineIsland] describes (`control_kind`). */
internal enum class NuxMachineIslandControlKind(val nativeValue: Int) {
    INPUT(NUX_MACHINE_ISLAND_CONTROL_INPUT),
    BUTTON(NUX_MACHINE_ISLAND_CONTROL_BUTTON),
    TOGGLE(NUX_MACHINE_ISLAND_CONTROL_TOGGLE),
    SLIDER(NUX_MACHINE_ISLAND_CONTROL_SLIDER),
    SELECT(NUX_MACHINE_ISLAND_CONTROL_SELECT),
    ;

    companion object {
        fun fromNativeValue(value: Int): NuxMachineIslandControlKind? =
            entries.firstOrNull { it.nativeValue == value }
    }
}

/** One live `option` of a platform `select` island. */
internal data class NuxMachineIslandOption(
    val value: String,
    val label: String,
    val disabled: Boolean = false,
)

/** Live evaluated state of a platform control island (`nux_machine_scene_island_state`). */
internal data class NuxMachineIslandState(
    val controlKind: NuxMachineIslandControlKind,
    val disabled: Boolean = false,
    val checked: Boolean = false,
    val sliderValue: Double = 0.0,
    val sliderMin: Double = 0.0,
    val sliderMax: Double = 1.0,
    val sliderStep: Double? = null,
    val label: String = "",
    val placeholder: String? = null,
    val selectValue: String? = null,
    val options: List<NuxMachineIslandOption> = emptyList(),
    val focusDesired: Boolean? = null,
)

/** Decoded platform island returned by [NuxMachineNativeSession.sceneIslands]. */
internal data class NuxMachineIsland(
    val box: NuxieSceneObject,
    val field: NuxieSceneObject,
    val placeholder: NuxieSceneObject?,
    val kind: NuxMachineFieldKind,
    val controlKind: NuxMachineIslandControlKind = NuxMachineIslandControlKind.INPUT,
)

/** Decoded engine-drawn `input` (`appearance="custom"`) returned by [NuxMachineNativeSession.sceneDrawnFields]. */
internal data class NuxMachineDrawnField(
    val box: NuxieSceneObject,
    val field: NuxieSceneObject,
    val placeholder: NuxieSceneObject?,
    val kind: NuxMachineFieldKind,
)

internal fun NativeMachineIslandOption.toMachineIslandOption(): NuxMachineIslandOption =
    NuxMachineIslandOption(
        value = value,
        label = label,
        disabled = disabled,
    )

internal fun NativeMachineIslandState.toMachineIslandState(): NuxMachineIslandState {
    val decodedKind = NuxMachineIslandControlKind.fromNativeValue(controlKind)
        ?: throw NuxMachineError.Fault("Unknown Nux machine island state control kind: $controlKind")
    val decodedFocusDesired: Boolean? = when (focusDesired) {
        1 -> false
        2 -> true
        else -> null
    }
    return NuxMachineIslandState(
        controlKind = decodedKind,
        disabled = disabled,
        checked = checked,
        sliderValue = if (sliderValue.isFinite()) sliderValue else 0.0,
        sliderMin = if (sliderMin.isFinite()) sliderMin else 0.0,
        sliderMax = if (sliderMax.isFinite()) sliderMax else 1.0,
        sliderStep = if (hasSliderStep && sliderStep.isFinite() && sliderStep > 0.0) sliderStep else null,
        label = label,
        placeholder = placeholder,
        selectValue = selectValue,
        options = options.map(NativeMachineIslandOption::toMachineIslandOption),
        focusDesired = decodedFocusDesired,
    )
}

private fun decodeFieldKind(kind: Int): NuxMachineFieldKind = when (kind) {
    0 -> NuxMachineFieldKind.TEXT
    1 -> NuxMachineFieldKind.EMAIL
    2 -> NuxMachineFieldKind.PASSWORD
    3 -> NuxMachineFieldKind.SEARCH
    4 -> NuxMachineFieldKind.TEL
    5 -> NuxMachineFieldKind.URL
    6 -> NuxMachineFieldKind.NUMBER
    else -> throw NuxMachineError.Fault("Unknown Nux machine island field kind: $kind")
}

internal fun NativeMachineIsland.toMachineIsland(): NuxMachineIsland {
    val decodedBox = box.toSceneObject()
    val decodedControlKind = NuxMachineIslandControlKind.fromNativeValue(controlKind)
        ?: throw NuxMachineError.Fault("Unknown Nux machine island control kind: $controlKind")
    val decodedKind = if (decodedControlKind == NuxMachineIslandControlKind.INPUT) {
        decodeFieldKind(kind)
    } else {
        NuxMachineFieldKind.TEXT
    }
    if (decodedControlKind != NuxMachineIslandControlKind.INPUT) {
        val targetObj = if (decodedBox.objectKind == NUX_SCENE_COMMAND_OBJECT_ID) {
            if (fieldCreatedId != 0L) {
                NuxieSceneObject(
                    objectKind = NUX_SCENE_COMMAND_OBJECT_ID,
                    localId = 0L,
                    createdId = fieldCreatedId,
                    path = decodedBox.path,
                    rowKeys = decodedBox.rowKeys,
                )
            } else {
                decodedBox
            }
        } else {
            val localField = field.toLong() and 0xFFFF_FFFFL
            if (localField != 0L || decodedBox.localId == 0L) {
                NuxieSceneObject(
                    objectKind = decodedBox.objectKind,
                    localId = localField,
                    createdId = 0L,
                    path = decodedBox.path,
                    rowKeys = decodedBox.rowKeys,
                )
            } else {
                decodedBox
            }
        }
        return NuxMachineIsland(
            box = decodedBox,
            field = targetObj,
            placeholder = null,
            kind = decodedKind,
            controlKind = decodedControlKind,
        )
    }
    if (decodedBox.objectKind == NUX_SCENE_COMMAND_OBJECT_ID) {
        if (fieldCreatedId == 0L) {
            throw NuxMachineError.Fault("Nux machine island missing fieldCreatedId")
        }
        if (hasPlaceholder && placeholderCreatedId == 0L) {
            throw NuxMachineError.Fault("Nux machine island missing placeholderCreatedId")
        }
        val fieldObj = NuxieSceneObject(
            objectKind = NUX_SCENE_COMMAND_OBJECT_ID,
            localId = 0L,
            createdId = fieldCreatedId,
            path = decodedBox.path,
            rowKeys = decodedBox.rowKeys,
        )
        val placeholderObj = if (hasPlaceholder) {
            NuxieSceneObject(
                objectKind = NUX_SCENE_COMMAND_OBJECT_ID,
                localId = 0L,
                createdId = placeholderCreatedId,
                path = decodedBox.path,
                rowKeys = decodedBox.rowKeys,
            )
        } else {
            null
        }
        return NuxMachineIsland(
            box = decodedBox,
            field = fieldObj,
            placeholder = placeholderObj,
            kind = decodedKind,
            controlKind = decodedControlKind,
        )
    }
    val fieldObj = NuxieSceneObject(
        objectKind = decodedBox.objectKind,
        localId = field.toLong() and 0xFFFF_FFFFL,
        createdId = 0L,
        path = decodedBox.path,
        rowKeys = decodedBox.rowKeys,
    )
    val placeholderObj = if (hasPlaceholder) {
        NuxieSceneObject(
            objectKind = decodedBox.objectKind,
            localId = placeholder.toLong() and 0xFFFF_FFFFL,
            createdId = 0L,
            path = decodedBox.path,
            rowKeys = decodedBox.rowKeys,
        )
    } else {
        null
    }
    return NuxMachineIsland(
        box = decodedBox,
        field = fieldObj,
        placeholder = placeholderObj,
        kind = decodedKind,
        controlKind = decodedControlKind,
    )
}

internal fun NativeMachineDrawnField.toMachineDrawnField(): NuxMachineDrawnField {
    val decodedBox = box.toSceneObject()
    val decodedKind = decodeFieldKind(kind)
    if (decodedBox.objectKind == NUX_SCENE_COMMAND_OBJECT_ID) {
        if (fieldCreatedId == 0L) {
            throw NuxMachineError.Fault("Nux machine drawn field missing fieldCreatedId")
        }
        if (hasPlaceholder && placeholderCreatedId == 0L) {
            throw NuxMachineError.Fault("Nux machine drawn field missing placeholderCreatedId")
        }
        val fieldObj = NuxieSceneObject(
            objectKind = NUX_SCENE_COMMAND_OBJECT_ID,
            localId = 0L,
            createdId = fieldCreatedId,
            path = decodedBox.path,
            rowKeys = decodedBox.rowKeys,
        )
        val placeholderObj = if (hasPlaceholder) {
            NuxieSceneObject(
                objectKind = NUX_SCENE_COMMAND_OBJECT_ID,
                localId = 0L,
                createdId = placeholderCreatedId,
                path = decodedBox.path,
                rowKeys = decodedBox.rowKeys,
            )
        } else {
            null
        }
        return NuxMachineDrawnField(
            box = decodedBox,
            field = fieldObj,
            placeholder = placeholderObj,
            kind = decodedKind,
        )
    }
    val fieldObj = NuxieSceneObject(
        objectKind = decodedBox.objectKind,
        localId = field.toLong() and 0xFFFF_FFFFL,
        createdId = 0L,
        path = decodedBox.path,
        rowKeys = decodedBox.rowKeys,
    )
    val placeholderObj = if (hasPlaceholder) {
        NuxieSceneObject(
            objectKind = decodedBox.objectKind,
            localId = placeholder.toLong() and 0xFFFF_FFFFL,
            createdId = 0L,
            path = decodedBox.path,
            rowKeys = decodedBox.rowKeys,
        )
    } else {
        null
    }
    return NuxMachineDrawnField(
        box = decodedBox,
        field = fieldObj,
        placeholder = placeholderObj,
        kind = decodedKind,
    )
}

internal enum class NuxiePlayerPressKind(val nativeValue: Int) {
    TAP(NUX_PLAYER_PRESS_TAP),
    CHANGE(NUX_PLAYER_PRESS_CHANGE),
    SUBMIT(NUX_PLAYER_PRESS_SUBMIT),
    SLIDE(NUX_PLAYER_PRESS_SLIDE),
    BLUR(NUX_PLAYER_PRESS_BLUR),
    DISMISS(NUX_PLAYER_PRESS_DISMISS);

    companion object {
        fun fromNativeValue(value: Int): NuxiePlayerPressKind? =
            entries.firstOrNull { it.nativeValue == value }
    }
}

internal data class NuxiePlayerPress(
    val kind: NuxiePlayerPressKind,
    val sceneObject: NuxieSceneObject,
    val text: String? = null,
    val value: Float = 0f,
)

internal enum class NuxiePlayerSwipeDirection(val nativeValue: Int) {
    RIGHT(0),
    LEFT(1),
    DOWN(2),
    UP(3);

    companion object {
        fun fromNativeValue(value: Int): NuxiePlayerSwipeDirection? =
            entries.firstOrNull { it.nativeValue == value }
    }
}

internal data class NuxiePlayerSwipe(
    val direction: NuxiePlayerSwipeDirection,
    val sceneObject: NuxieSceneObject,
)

internal sealed class NuxieMachineSceneAsset {
    abstract val ordinal: Int

    data class Picture(
        override val ordinal: Int,
        val path: String,
        val width: Int = 0,
        val height: Int = 0,
    ) : NuxieMachineSceneAsset()
    data class Font(override val ordinal: Int, val path: String) : NuxieMachineSceneAsset()
    data class PlatformFont(override val ordinal: Int, val italic: Boolean) : NuxieMachineSceneAsset()
    data class Video(override val ordinal: Int, val path: String) : NuxieMachineSceneAsset()
    data class Script(override val ordinal: Int, val path: String) : NuxieMachineSceneAsset()
    data class Shader(override val ordinal: Int, val path: String) : NuxieMachineSceneAsset()
    data class Model3d(override val ordinal: Int, val path: String) : NuxieMachineSceneAsset()
    data class Audio(override val ordinal: Int, val path: String) : NuxieMachineSceneAsset()
}

internal sealed class NuxieMachineEffectRow {
    data class Present(
        val route: String,
        val instance: Long,
        val presentation: NuxMachinePresentation,
    ) : NuxieMachineEffectRow()

    data class Pop(val instance: Long) : NuxieMachineEffectRow()

    data class Dismiss(val reason: String?) : NuxieMachineEffectRow()

    data class Call(
        val id: NuxMachineCallID,
        val externName: String,
        val awaited: Boolean,
        val isServer: Boolean,
        val arguments: List<NuxMachineValue.NamedField>,
        val library: String? = null,
    ) : NuxieMachineEffectRow()

    data class WakeAt(val momentMillis: Long?) : NuxieMachineEffectRow()

    data class End(
        val ending: NuxMachineEnding?,
        val faultCode: String?,
    ) : NuxieMachineEffectRow()

    data class Note(val kind: Int) : NuxieMachineEffectRow()

    data object HandOver : NuxieMachineEffectRow()

    data class Save(val values: List<NuxMachineValue.NamedField>) : NuxieMachineEffectRow()

    data class OpenWebSurface(
        val route: String,
        val query: String,
        val params: Map<String, String>,
        val persistedState: List<NuxMachineValue.NamedField>,
    ) : NuxieMachineEffectRow()

    data class Haptic(
        val preset: String,
        val intensity: Float,
    ) : NuxieMachineEffectRow()
}

internal fun NativeMachineSceneObject.toSceneObject(): NuxieSceneObject = NuxieSceneObject(
    objectKind = objectKind,
    localId = localId,
    createdId = createdId,
    path = List(pathArtboards.size) { i ->
        NuxieScenePathSegment(artboardGlobalId = pathArtboards[i], localId = pathLocals[i])
    },
    rowKeys = List(rowKeyArtboards.size) { i ->
        NuxieSceneRowKey(
            artboardGlobalId = rowKeyArtboards[i],
            hostLocalId = rowKeyHosts[i],
            key = rowKeyBytes[i],
        )
    },
)

internal fun NativePlayerPress.toPlayerPress(): NuxiePlayerPress = NuxiePlayerPress(
    kind = checkNotNull(NuxiePlayerPressKind.fromNativeValue(kind)) {
        "Unknown native player press kind $kind"
    },
    sceneObject = sceneObject.toSceneObject(),
    text = text.takeIf { hasText },
    value = value,
)

internal fun NativePlayerSwipe.toPlayerSwipe(): NuxiePlayerSwipe = NuxiePlayerSwipe(
    direction = checkNotNull(NuxiePlayerSwipeDirection.fromNativeValue(direction)) {
        "Unknown native player swipe direction $direction"
    },
    sceneObject = sceneObject.toSceneObject(),
)

internal fun NativeMachinePresented.toPresented(): NuxMachinePresented = NuxMachinePresented(
    shown = NuxMachineShown(journey = journey, instance = instance),
    route = route,
    presentation = presentation.toMachinePresentation(),
    detents = detents.mapNotNull { detent ->
        when (detent.kind) {
            0 -> NuxMachineDetent.Medium
            1 -> NuxMachineDetent.Large
            2 -> NuxMachineDetent.Points(detent.value)
            3 -> NuxMachineDetent.Fraction(detent.value / 100.0)
            4 -> NuxMachineDetent.FitContent
            else -> null
        }
    },
    swipeDown = swipeDownWould.toSwipeWouldOrNull(),
    swipeBack = swipeBackWould.toSwipeWouldOrNull(),
    page = NuxMachineShown(journey = pageJourney, instance = pageInstance),
)

internal fun Int.toMachinePresentation(): NuxMachinePresentation = when (this) {
    0 -> NuxMachinePresentation.PUSH
    1 -> NuxMachinePresentation.SHEET
    2 -> NuxMachinePresentation.COVER
    3 -> NuxMachinePresentation.FADE
    4 -> NuxMachinePresentation.NONE
    5 -> NuxMachinePresentation.CUSTOM
    else -> NuxMachinePresentation.UNKNOWN
}

internal fun Int.toSwipeWouldOrNull(): NuxMachineSwipeWould? = when (this) {
    0 -> NuxMachineSwipeWould.STAYS
    1 -> NuxMachineSwipeWould.PRESSES
    2 -> NuxMachineSwipeWould.CLOSES
    else -> null
}

/** Decodes pre-order [NativeMachineArgument] nodes into nested [NuxMachineValue.NamedField] entries. */
internal fun decodeMachineArguments(nodes: Array<NativeMachineArgument>): List<NuxMachineValue.NamedField> {
    val result = mutableListOf<NuxMachineValue.NamedField>()
    var cursor = 0

    fun readNode(): Pair<String, NuxMachineValue> {
        val node = nodes[cursor++]
        val value: NuxMachineValue = when (node.kind) {
            NUX_MACHINE_VALUE_BOOLEAN -> NuxMachineValue.BoolValue(node.booleanValue)
            NUX_MACHINE_VALUE_NUMBER -> NuxMachineValue.NumberValue(node.numberValue)
            NUX_MACHINE_VALUE_TEXT -> NuxMachineValue.TextValue(node.textValue)
            NUX_MACHINE_VALUE_ENUM -> NuxMachineValue.EnumValue(node.textValue)
            NUX_MACHINE_VALUE_NONE -> NuxMachineValue.NothingValue
            NUX_MACHINE_VALUE_DURATION -> NuxMachineValue.DurationValue(node.milliseconds)
            NUX_MACHINE_VALUE_MOMENT -> NuxMachineValue.MomentValue(node.milliseconds)
            NUX_MACHINE_VALUE_SHAPE -> {
                val fields = ArrayList<NuxMachineValue.NamedField>(node.childrenCount)
                repeat(node.childrenCount) {
                    if (cursor < nodes.size) {
                        val (childName, childValue) = readNode()
                        fields.add(NuxMachineValue.NamedField(childName, childValue))
                    }
                }
                NuxMachineValue.ShapeValue(fields)
            }
            NUX_MACHINE_VALUE_LIST -> {
                val items = ArrayList<NuxMachineValue>(node.childrenCount)
                repeat(node.childrenCount) {
                    if (cursor < nodes.size) {
                        val (_, childValue) = readNode()
                        items.add(childValue)
                    }
                }
                NuxMachineValue.ListValue(items)
            }
            else -> NuxMachineValue.NothingValue
        }
        return node.name to value
    }

    while (cursor < nodes.size) {
        val (name, value) = readNode()
        result.add(NuxMachineValue.NamedField(name, value))
    }
    return result
}

internal fun NativeMachineEffect.toEffectRow(): NuxieMachineEffectRow? = when (kind) {
    NUX_MACHINE_ROW_PRESENT -> NuxieMachineEffectRow.Present(
        route = route.orEmpty(),
        instance = instance,
        presentation = presentation.toMachinePresentation(),
    )
    NUX_MACHINE_ROW_POP -> NuxieMachineEffectRow.Pop(instance = instance)
    NUX_MACHINE_ROW_DISMISS -> NuxieMachineEffectRow.Dismiss(reason = reason.takeIf { hasReason })
    NUX_MACHINE_ROW_CALL -> NuxieMachineEffectRow.Call(
        id = NuxMachineCallID(record = callRecord, generation = callGeneration, counter = callCounter),
        externName = externName.orEmpty(),
        awaited = awaited,
        isServer = place == NUX_MACHINE_PLACE_SERVER,
        arguments = decodeMachineArguments(arguments),
        library = library?.takeIf { it.isNotEmpty() },
    )
    NUX_MACHINE_ROW_WAKE_AT -> NuxieMachineEffectRow.WakeAt(
        momentMillis = momentMillis.takeIf { hasMoment },
    )
    NUX_MACHINE_ROW_END -> NuxieMachineEffectRow.End(
        ending = when (endOrNoteCode) {
            0 -> NuxMachineEnding.FINISHED
            1 -> NuxMachineEnding.EXITED
            else -> null
        },
        faultCode = reason.takeIf { hasReason },
    )
    NUX_MACHINE_ROW_NOTE -> NuxieMachineEffectRow.Note(kind = endOrNoteCode)
    NUX_MACHINE_ROW_HAND_OVER -> NuxieMachineEffectRow.HandOver
    NUX_MACHINE_ROW_SAVE -> NuxieMachineEffectRow.Save(values = decodeMachineArguments(arguments))
    NUX_MACHINE_ROW_OPEN_WEB_SURFACE -> {
        val paramCount = minOf(webParamNames.size, webParamValues.size)
        val params = LinkedHashMap<String, String>(paramCount)
        for (idx in 0 until paramCount) {
            params[webParamNames[idx]] = webParamValues[idx]
        }
        NuxieMachineEffectRow.OpenWebSurface(
            route = route.orEmpty(),
            query = webQuery.orEmpty(),
            params = params,
            persistedState = decodeMachineArguments(arguments),
        )
    }
    NUX_MACHINE_ROW_HAPTIC -> NuxieMachineEffectRow.Haptic(
        preset = hapticPreset.orEmpty(),
        intensity = hapticIntensity,
    )
    else -> null
}
