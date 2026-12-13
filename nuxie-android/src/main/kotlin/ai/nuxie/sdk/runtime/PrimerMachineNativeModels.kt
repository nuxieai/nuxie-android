package ai.nuxie.sdk.runtime

import ai.nuxie.sdk.primer.PrimerMachineCallID
import ai.nuxie.sdk.primer.PrimerMachineDetent
import ai.nuxie.sdk.primer.PrimerMachineEnding
import ai.nuxie.sdk.primer.PrimerMachineError
import ai.nuxie.sdk.primer.PrimerMachineFieldKind
import ai.nuxie.sdk.primer.PrimerMachinePresentation
import ai.nuxie.sdk.primer.PrimerMachinePresented
import ai.nuxie.sdk.primer.PrimerMachineShown
import ai.nuxie.sdk.primer.PrimerMachineSwipeWould
import ai.nuxie.sdk.primer.PrimerMachineValue

// Status codes matching `nuxie_machine_abi.h` / `nux_machine.h`.
internal const val PRIMER_MACHINE_OK = 0
internal const val PRIMER_MACHINE_NULL_ARGUMENT = 1
internal const val PRIMER_MACHINE_NOT_A_SESSION = 2
internal const val PRIMER_MACHINE_BUSY = 3
internal const val PRIMER_MACHINE_PANICKED = 4
internal const val PRIMER_MACHINE_NOT_UTF8 = 5
internal const val PRIMER_MACHINE_REFUSED = 6
internal const val PRIMER_MACHINE_DECLINED = 7
internal const val PRIMER_MACHINE_ENDED = 8
internal const val PRIMER_MACHINE_FAULTED = 9
internal const val PRIMER_MACHINE_NO_RECORD = 10
internal const val PRIMER_MACHINE_UNKNOWN_EVENT = 11
internal const val PRIMER_MACHINE_UNKNOWN_INSTANCE = 12
internal const val PRIMER_MACHINE_UNKNOWN_CALL = 15
internal const val PRIMER_MACHINE_UNKNOWN_SLOT = 18
internal const val PRIMER_MACHINE_VALUE_NOT_CARRIED = 19
internal const val PRIMER_MACHINE_OUT_OF_RANGE = 20
internal const val PRIMER_MACHINE_WRONG_KIND = 21
internal const val PRIMER_MACHINE_NO_ARTBOARD = 24
internal const val PRIMER_MACHINE_REPLY_DOES_NOT_FIT = 25
internal const val PRIMER_MACHINE_ENVIRONMENT_DOES_NOT_FIT = 26
internal const val PRIMER_MACHINE_PLACE_DOES_NOT_FIT = 27
internal const val PRIMER_MACHINE_HOST_FAULT_DOES_NOT_FIT = 29
internal const val PRIMER_MACHINE_CONTROL_DOES_NOT_FIT = 30
internal const val PRIMER_MACHINE_NOT_AN_ISLAND = 31
internal const val PRIMER_MACHINE_ISLAND_DOES_NOT_FIT = 32
internal const val PRIMER_MACHINE_IN_A_PAGE = 33
internal const val PRIMER_MACHINE_ROW_STEP_DOES_NOT_FIT = 34
internal const val PRIMER_MACHINE_CLOCK_DOES_NOT_FIT = 35
internal const val PRIMER_MACHINE_BYTES_REFUSED = 36
internal const val PRIMER_MACHINE_TOO_MUCH_UNSAID = 37
internal const val PRIMER_MACHINE_NOT_NEW = 38
internal const val PRIMER_MACHINE_DISK_REFUSED = 39
internal const val PRIMER_MACHINE_JNI_UNAVAILABLE = 1000

// Row kinds.
internal const val PRIMER_MACHINE_ROW_PRESENT = 1
internal const val PRIMER_MACHINE_ROW_POP = 2
internal const val PRIMER_MACHINE_ROW_DISMISS = 3
internal const val PRIMER_MACHINE_ROW_CALL = 5
internal const val PRIMER_MACHINE_ROW_WAKE_AT = 6
internal const val PRIMER_MACHINE_ROW_END = 7
internal const val PRIMER_MACHINE_ROW_NOTE = 8
internal const val PRIMER_MACHINE_ROW_HAND_OVER = 9
internal const val PRIMER_MACHINE_ROW_SAVE = 10

// Value kinds.
internal const val PRIMER_MACHINE_VALUE_BOOLEAN = 1
internal const val PRIMER_MACHINE_VALUE_NUMBER = 2
internal const val PRIMER_MACHINE_VALUE_TEXT = 3
internal const val PRIMER_MACHINE_VALUE_ENUM = 4
internal const val PRIMER_MACHINE_VALUE_NONE = 5
internal const val PRIMER_MACHINE_VALUE_DURATION = 6
internal const val PRIMER_MACHINE_VALUE_MOMENT = 7
internal const val PRIMER_MACHINE_VALUE_SHAPE = 8
internal const val PRIMER_MACHINE_VALUE_LIST = 9

// Asset kinds.
internal const val PRIMER_MACHINE_ASSET_PICTURE = 1
internal const val PRIMER_MACHINE_ASSET_FONT = 2
internal const val PRIMER_MACHINE_ASSET_PLATFORM_FONT = 4
internal const val PRIMER_MACHINE_ASSET_PLATFORM_FONT_ITALIC = 5
internal const val PRIMER_MACHINE_ASSET_VIDEO = 6
internal const val PRIMER_MACHINE_ASSET_SCRIPT = 7
internal const val PRIMER_MACHINE_ASSET_SHADER = 8
internal const val PRIMER_MACHINE_ASSET_MODEL3D = 9

// Failure codes.
internal const val PRIMER_MACHINE_FAILURE_OFFLINE = 0
internal const val PRIMER_MACHINE_FAILURE_TIMEOUT = 1
internal const val PRIMER_MACHINE_FAILURE_REFUSED = 2
internal const val PRIMER_MACHINE_FAILURE_SHAPE = 3
internal const val PRIMER_MACHINE_FAILURE_ERROR = 4

// Host fault codes.
internal const val PRIMER_MACHINE_HOST_FAULT_FIRST_FRAME_DEADLINE = 0
internal const val PRIMER_MACHINE_HOST_FAULT_ENGINE_DEADLINE = 1

// Place constants.
internal const val PRIMER_MACHINE_PLACE_CLIENT = 0
internal const val PRIMER_MACHINE_PLACE_SERVER = 1

// Asked outcomes.
internal const val PRIMER_MACHINE_ASKED_REPLIED = 0
internal const val PRIMER_MACHINE_ASKED_WAITS = 1
internal const val PRIMER_MACHINE_ASKED_OFFLINE = 2

// Press kinds matching NUX_PLAYER_PRESS_*.
internal const val NUX_PLAYER_PRESS_TAP = 0
internal const val NUX_PLAYER_PRESS_CHANGE = 1
internal const val NUX_PLAYER_PRESS_SUBMIT = 2
internal const val NUX_PLAYER_PRESS_SLIDE = 4

// Island control kinds matching PRIMER_MACHINE_ISLAND_CONTROL_*.
internal const val PRIMER_MACHINE_ISLAND_CONTROL_INPUT = 0
internal const val PRIMER_MACHINE_ISLAND_CONTROL_BUTTON = 1
internal const val PRIMER_MACHINE_ISLAND_CONTROL_TOGGLE = 2
internal const val PRIMER_MACHINE_ISLAND_CONTROL_SLIDER = 3
internal const val PRIMER_MACHINE_ISLAND_CONTROL_SELECT = 4

// Island control event kinds matching PRIMER_MACHINE_CONTROL_*.
internal const val PRIMER_MACHINE_CONTROL_CHANGE = 1
internal const val PRIMER_MACHINE_CONTROL_SUBMIT = 2
internal const val PRIMER_MACHINE_CONTROL_PRESS = 3
internal const val PRIMER_MACHINE_CONTROL_TOGGLE = 4
internal const val PRIMER_MACHINE_CONTROL_SLIDE = 5
internal const val PRIMER_MACHINE_CONTROL_SELECT = 6

// Scene command object kinds matching NUX_SCENE_COMMAND_OBJECT_*.
internal const val NUX_SCENE_COMMAND_OBJECT_NONE = 0
internal const val NUX_SCENE_COMMAND_OBJECT_LOADED = 1
internal const val NUX_SCENE_COMMAND_OBJECT_ID = 2

// Declined threshold separating quiet declines (< 64) from fault declines (>= 64).
internal const val PRIMER_MACHINE_DECLINED_WRONG = 64

// ============================================================================
// JNI construction shapes (exact descriptors referenced by nuxie_machine_jni.c
// and nuxie_runtime_android.c).
// ============================================================================

internal interface NativeMachineClockCallback {
    fun nextTimeOfDay(afterMillis: Long, hour: Int, minute: Int): Long
}

internal data class NativeMachineStartEvent(
    val event: String,
    val place: Int,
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
)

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
    val controlKind: Int = PRIMER_MACHINE_ISLAND_CONTROL_INPUT,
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
// Typed Kotlin models used by PrimerMachineEdge and NuxieRuntimePlayer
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

/** Which platform control kind a [PrimerMachineIsland] describes (`control_kind`). */
internal enum class PrimerMachineIslandControlKind(val nativeValue: Int) {
    INPUT(PRIMER_MACHINE_ISLAND_CONTROL_INPUT),
    BUTTON(PRIMER_MACHINE_ISLAND_CONTROL_BUTTON),
    TOGGLE(PRIMER_MACHINE_ISLAND_CONTROL_TOGGLE),
    SLIDER(PRIMER_MACHINE_ISLAND_CONTROL_SLIDER),
    SELECT(PRIMER_MACHINE_ISLAND_CONTROL_SELECT),
    ;

    companion object {
        fun fromNativeValue(value: Int): PrimerMachineIslandControlKind? =
            entries.firstOrNull { it.nativeValue == value }
    }
}

/** One live `option` of a platform `select` island. */
internal data class PrimerMachineIslandOption(
    val value: String,
    val label: String,
    val disabled: Boolean = false,
)

/** Live evaluated state of a platform control island (`primer_machine_scene_island_state`). */
internal data class PrimerMachineIslandState(
    val controlKind: PrimerMachineIslandControlKind,
    val disabled: Boolean = false,
    val checked: Boolean = false,
    val sliderValue: Double = 0.0,
    val sliderMin: Double = 0.0,
    val sliderMax: Double = 1.0,
    val sliderStep: Double? = null,
    val label: String = "",
    val placeholder: String? = null,
    val selectValue: String? = null,
    val options: List<PrimerMachineIslandOption> = emptyList(),
)

/** Decoded platform island returned by [PrimerMachineNativeSession.sceneIslands]. */
internal data class PrimerMachineIsland(
    val box: NuxieSceneObject,
    val field: NuxieSceneObject,
    val placeholder: NuxieSceneObject?,
    val kind: PrimerMachineFieldKind,
    val controlKind: PrimerMachineIslandControlKind = PrimerMachineIslandControlKind.INPUT,
)

/** Decoded engine-drawn `input` (`appearance="custom"`) returned by [PrimerMachineNativeSession.sceneDrawnFields]. */
internal data class PrimerMachineDrawnField(
    val box: NuxieSceneObject,
    val field: NuxieSceneObject,
    val placeholder: NuxieSceneObject?,
    val kind: PrimerMachineFieldKind,
)

internal fun NativeMachineIslandOption.toMachineIslandOption(): PrimerMachineIslandOption =
    PrimerMachineIslandOption(
        value = value,
        label = label,
        disabled = disabled,
    )

internal fun NativeMachineIslandState.toMachineIslandState(): PrimerMachineIslandState {
    val decodedKind = PrimerMachineIslandControlKind.fromNativeValue(controlKind)
        ?: throw PrimerMachineError.Fault("Unknown Nux machine island state control kind: $controlKind")
    return PrimerMachineIslandState(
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
    )
}

private fun decodeFieldKind(kind: Int): PrimerMachineFieldKind = when (kind) {
    0 -> PrimerMachineFieldKind.TEXT
    1 -> PrimerMachineFieldKind.EMAIL
    2 -> PrimerMachineFieldKind.PASSWORD
    3 -> PrimerMachineFieldKind.SEARCH
    4 -> PrimerMachineFieldKind.TEL
    5 -> PrimerMachineFieldKind.URL
    6 -> PrimerMachineFieldKind.NUMBER
    else -> throw PrimerMachineError.Fault("Unknown Nux machine island field kind: $kind")
}

internal fun NativeMachineIsland.toMachineIsland(): PrimerMachineIsland {
    val decodedBox = box.toSceneObject()
    val decodedControlKind = PrimerMachineIslandControlKind.fromNativeValue(controlKind)
        ?: throw PrimerMachineError.Fault("Unknown Nux machine island control kind: $controlKind")
    val decodedKind = if (decodedControlKind == PrimerMachineIslandControlKind.INPUT) {
        decodeFieldKind(kind)
    } else {
        PrimerMachineFieldKind.TEXT
    }
    if (decodedControlKind != PrimerMachineIslandControlKind.INPUT) {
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
        return PrimerMachineIsland(
            box = decodedBox,
            field = targetObj,
            placeholder = null,
            kind = decodedKind,
            controlKind = decodedControlKind,
        )
    }
    if (decodedBox.objectKind == NUX_SCENE_COMMAND_OBJECT_ID) {
        if (fieldCreatedId == 0L) {
            throw PrimerMachineError.Fault("Nux machine island missing fieldCreatedId")
        }
        if (hasPlaceholder && placeholderCreatedId == 0L) {
            throw PrimerMachineError.Fault("Nux machine island missing placeholderCreatedId")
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
        return PrimerMachineIsland(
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
    return PrimerMachineIsland(
        box = decodedBox,
        field = fieldObj,
        placeholder = placeholderObj,
        kind = decodedKind,
        controlKind = decodedControlKind,
    )
}

internal fun NativeMachineDrawnField.toMachineDrawnField(): PrimerMachineDrawnField {
    val decodedBox = box.toSceneObject()
    val decodedKind = decodeFieldKind(kind)
    if (decodedBox.objectKind == NUX_SCENE_COMMAND_OBJECT_ID) {
        if (fieldCreatedId == 0L) {
            throw PrimerMachineError.Fault("Nux machine drawn field missing fieldCreatedId")
        }
        if (hasPlaceholder && placeholderCreatedId == 0L) {
            throw PrimerMachineError.Fault("Nux machine drawn field missing placeholderCreatedId")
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
        return PrimerMachineDrawnField(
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
    return PrimerMachineDrawnField(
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
    SLIDE(NUX_PLAYER_PRESS_SLIDE);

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

    data class Picture(override val ordinal: Int, val path: String) : NuxieMachineSceneAsset()
    data class Font(override val ordinal: Int, val path: String) : NuxieMachineSceneAsset()
    data class PlatformFont(override val ordinal: Int, val italic: Boolean) : NuxieMachineSceneAsset()
    data class Video(override val ordinal: Int, val path: String) : NuxieMachineSceneAsset()
    data class Script(override val ordinal: Int, val path: String) : NuxieMachineSceneAsset()
    data class Shader(override val ordinal: Int, val path: String) : NuxieMachineSceneAsset()
    data class Model3d(override val ordinal: Int, val path: String) : NuxieMachineSceneAsset()
}

internal sealed class NuxieMachineEffectRow {
    data class Present(
        val route: String,
        val instance: Long,
        val presentation: PrimerMachinePresentation,
    ) : NuxieMachineEffectRow()

    data class Pop(val instance: Long) : NuxieMachineEffectRow()

    data class Dismiss(val reason: String?) : NuxieMachineEffectRow()

    data class Call(
        val id: PrimerMachineCallID,
        val externName: String,
        val awaited: Boolean,
        val isServer: Boolean,
        val arguments: List<PrimerMachineValue.NamedField>,
    ) : NuxieMachineEffectRow()

    data class WakeAt(val momentMillis: Long?) : NuxieMachineEffectRow()

    data class End(
        val ending: PrimerMachineEnding?,
        val faultCode: String?,
    ) : NuxieMachineEffectRow()

    data class Note(val kind: Int) : NuxieMachineEffectRow()

    data object HandOver : NuxieMachineEffectRow()

    data class Save(val values: List<PrimerMachineValue.NamedField>) : NuxieMachineEffectRow()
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

internal fun NativeMachinePresented.toPresented(): PrimerMachinePresented = PrimerMachinePresented(
    shown = PrimerMachineShown(journey = journey, instance = instance),
    route = route,
    presentation = presentation.toMachinePresentation(),
    detents = detents.mapNotNull { detent ->
        when (detent.kind) {
            0 -> PrimerMachineDetent.Medium
            1 -> PrimerMachineDetent.Large
            2 -> PrimerMachineDetent.Points(detent.value)
            3 -> PrimerMachineDetent.Fraction(detent.value / 100.0)
            4 -> PrimerMachineDetent.FitContent
            else -> null
        }
    },
    swipeDown = swipeDownWould.toSwipeWouldOrNull(),
    swipeBack = swipeBackWould.toSwipeWouldOrNull(),
    page = PrimerMachineShown(journey = pageJourney, instance = pageInstance),
)

internal fun Int.toMachinePresentation(): PrimerMachinePresentation = when (this) {
    0 -> PrimerMachinePresentation.PUSH
    1 -> PrimerMachinePresentation.SHEET
    2 -> PrimerMachinePresentation.COVER
    3 -> PrimerMachinePresentation.FADE
    4 -> PrimerMachinePresentation.NONE
    5 -> PrimerMachinePresentation.MOVE
    else -> PrimerMachinePresentation.UNKNOWN
}

internal fun Int.toSwipeWouldOrNull(): PrimerMachineSwipeWould? = when (this) {
    0 -> PrimerMachineSwipeWould.STAYS
    1 -> PrimerMachineSwipeWould.PRESSES
    2 -> PrimerMachineSwipeWould.CLOSES
    else -> null
}

/** Decodes pre-order [NativeMachineArgument] nodes into nested [PrimerMachineValue.NamedField] entries. */
internal fun decodeMachineArguments(nodes: Array<NativeMachineArgument>): List<PrimerMachineValue.NamedField> {
    val result = mutableListOf<PrimerMachineValue.NamedField>()
    var cursor = 0

    fun readNode(): Pair<String, PrimerMachineValue> {
        val node = nodes[cursor++]
        val value: PrimerMachineValue = when (node.kind) {
            PRIMER_MACHINE_VALUE_BOOLEAN -> PrimerMachineValue.BoolValue(node.booleanValue)
            PRIMER_MACHINE_VALUE_NUMBER -> PrimerMachineValue.NumberValue(node.numberValue)
            PRIMER_MACHINE_VALUE_TEXT -> PrimerMachineValue.TextValue(node.textValue)
            PRIMER_MACHINE_VALUE_ENUM -> PrimerMachineValue.EnumValue(node.textValue)
            PRIMER_MACHINE_VALUE_NONE -> PrimerMachineValue.NothingValue
            PRIMER_MACHINE_VALUE_DURATION, PRIMER_MACHINE_VALUE_MOMENT ->
                PrimerMachineValue.NumberValue(node.milliseconds.toDouble())
            PRIMER_MACHINE_VALUE_SHAPE, PRIMER_MACHINE_VALUE_LIST -> {
                val fields = ArrayList<PrimerMachineValue.NamedField>(node.childrenCount)
                repeat(node.childrenCount) {
                    if (cursor < nodes.size) {
                        val (childName, childValue) = readNode()
                        fields.add(PrimerMachineValue.NamedField(childName, childValue))
                    }
                }
                PrimerMachineValue.ShapeValue(fields)
            }
            else -> PrimerMachineValue.NothingValue
        }
        return node.name to value
    }

    while (cursor < nodes.size) {
        val (name, value) = readNode()
        result.add(PrimerMachineValue.NamedField(name, value))
    }
    return result
}

internal fun NativeMachineEffect.toEffectRow(): NuxieMachineEffectRow? = when (kind) {
    PRIMER_MACHINE_ROW_PRESENT -> NuxieMachineEffectRow.Present(
        route = route.orEmpty(),
        instance = instance,
        presentation = presentation.toMachinePresentation(),
    )
    PRIMER_MACHINE_ROW_POP -> NuxieMachineEffectRow.Pop(instance = instance)
    PRIMER_MACHINE_ROW_DISMISS -> NuxieMachineEffectRow.Dismiss(reason = reason.takeIf { hasReason })
    PRIMER_MACHINE_ROW_CALL -> NuxieMachineEffectRow.Call(
        id = PrimerMachineCallID(record = callRecord, generation = callGeneration, counter = callCounter),
        externName = externName.orEmpty(),
        awaited = awaited,
        isServer = place == PRIMER_MACHINE_PLACE_SERVER,
        arguments = decodeMachineArguments(arguments),
    )
    PRIMER_MACHINE_ROW_WAKE_AT -> NuxieMachineEffectRow.WakeAt(
        momentMillis = momentMillis.takeIf { hasMoment },
    )
    PRIMER_MACHINE_ROW_END -> NuxieMachineEffectRow.End(
        ending = when (endOrNoteCode) {
            0 -> PrimerMachineEnding.FINISHED
            1 -> PrimerMachineEnding.EXITED
            else -> null
        },
        faultCode = reason.takeIf { hasReason },
    )
    PRIMER_MACHINE_ROW_NOTE -> NuxieMachineEffectRow.Note(kind = endOrNoteCode)
    PRIMER_MACHINE_ROW_HAND_OVER -> NuxieMachineEffectRow.HandOver
    PRIMER_MACHINE_ROW_SAVE -> NuxieMachineEffectRow.Save(values = decodeMachineArguments(arguments))
    else -> null
}
