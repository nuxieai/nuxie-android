package ai.nuxie.sdk.runtime

/** Product-neutral named input changes accepted by one atomic player step. */
internal sealed interface NuxiePlayerInput {
    val name: String

    data class Boolean(override val name: String, val value: kotlin.Boolean) : NuxiePlayerInput

    data class Number(override val name: String, val value: Double) : NuxiePlayerInput

    data class Trigger(override val name: String) : NuxiePlayerInput
}

/** Exact pointer phases accepted by one atomic ProductHost player step. */
internal enum class NuxiePlayerPointerKind(val nativeValue: Int) {
    DOWN(0),
    MOVE(1),
    UP(2),
    EXIT(3),
}

/** One pointer sample already projected into authored artboard coordinates. */
internal data class NuxiePlayerPointerEvent(
    val kind: NuxiePlayerPointerKind,
    val x: Float,
    val y: Float,
    val pointerId: Int,
    val timestampSeconds: Float,
)

/** Compatibility name used by the typed renderer publication path. */
internal typealias NuxiePlayerPointer = NuxiePlayerPointerEvent

/** Fixed construction shape for `NuxPlayerInputChange`. */
internal data class NativePlayerInput(
    val kind: Int,
    val name: String,
    val boolValue: Boolean,
    val numberValue: Float,
)

/** Fixed construction shape for `NuxPlayerPointerEvent`. */
internal data class NativePlayerPointer(
    val kind: Int,
    val x: Float,
    val y: Float,
    val pointerId: Int,
    val timestampSeconds: Float,
)

internal fun encodePlayerInputs(inputs: List<NuxiePlayerInput>): List<NativePlayerInput> =
    inputs.map { input ->
        require(input.name.isNotEmpty()) { "Player input name must not be empty" }
        when (input) {
            is NuxiePlayerInput.Boolean -> NativePlayerInput(
                kind = NUX_PLAYER_INPUT_KIND_BOOLEAN,
                name = input.name,
                boolValue = input.value,
                numberValue = 0f,
            )

            is NuxiePlayerInput.Number -> {
                require(input.value.isFinite()) { "Player number input must be finite" }
                val nativeValue = input.value.toFloat()
                require(nativeValue.isFinite()) {
                    "Player number input is outside the native Float range"
                }
                NativePlayerInput(
                    kind = NUX_PLAYER_INPUT_KIND_NUMBER,
                    name = input.name,
                    boolValue = false,
                    numberValue = nativeValue,
                )
            }

            is NuxiePlayerInput.Trigger -> NativePlayerInput(
                kind = NUX_PLAYER_INPUT_KIND_TRIGGER,
                name = input.name,
                boolValue = false,
                numberValue = 0f,
            )
        }
    }

internal fun encodePlayerPointers(
    pointers: List<NuxiePlayerPointerEvent>,
): List<NativePlayerPointer> = pointers.map { pointer ->
    require(pointer.x.isFinite() && pointer.y.isFinite()) {
        "Player pointer coordinates must be finite"
    }
    require(pointer.timestampSeconds.isFinite() && pointer.timestampSeconds >= 0f) {
        "Player pointer timestamp must be finite and nonnegative"
    }
    NativePlayerPointer(
        kind = pointer.kind.nativeValue,
        x = pointer.x,
        y = pointer.y,
        pointerId = pointer.pointerId,
        timestampSeconds = pointer.timestampSeconds,
    )
}

internal sealed interface NuxieRuntimeEventPropertyValue {
    data class Number(val value: Float) : NuxieRuntimeEventPropertyValue

    data class Bool(val value: Boolean) : NuxieRuntimeEventPropertyValue

    class Bytes(val value: ByteArray) : NuxieRuntimeEventPropertyValue

    data class Color(val argb: Int) : NuxieRuntimeEventPropertyValue

    data class Enum(val ordinal: ULong) : NuxieRuntimeEventPropertyValue

    data object Trigger : NuxieRuntimeEventPropertyValue
}

internal data class NuxieRuntimeEventProperty(
    val name: String,
    val value: NuxieRuntimeEventPropertyValue,
)

internal data class NuxieRuntimeEvent(
    val localIndex: Int,
    val coreType: Int,
    val name: String,
    val url: String,
    val target: String,
    val delay: Float,
    val properties: List<NuxieRuntimeEventProperty>,
    val sourceViewModelInstanceId: Long = 0,
)

internal enum class NuxiePlayerPointerHit(val nativeValue: Int) {
    NONE(0),
    HIT(1),
    HIT_OPAQUE(2),
    ;

    companion object {
        fun fromNativeValue(value: Int): NuxiePlayerPointerHit? =
            entries.firstOrNull { it.nativeValue == value }
    }
}

internal sealed interface NuxieHostValue {
    data object Null : NuxieHostValue

    data class Bool(val value: Boolean) : NuxieHostValue

    data class Number(val value: Double) : NuxieHostValue

    data class String(val value: kotlin.String) : NuxieHostValue

    data class List(val values: kotlin.collections.List<NuxieHostValue>) : NuxieHostValue

    data class Object(val fields: kotlin.collections.List<Field>) : NuxieHostValue {
        data class Field(val key: kotlin.String, val value: NuxieHostValue)
    }
}

internal data class NuxieHostCommand(
    val name: String,
    val value: NuxieHostValue,
)

internal sealed interface NuxieViewModelValue {
    data object Unsupported : NuxieViewModelValue

    class Bytes(val value: ByteArray) : NuxieViewModelValue

    data class Number(val value: Float) : NuxieViewModelValue

    data class Bool(val value: Boolean) : NuxieViewModelValue

    data class Integer(val value: ULong) : NuxieViewModelValue

    data class ReferencedInstance(val id: ULong) : NuxieViewModelValue

    data class List(val values: kotlin.collections.List<ULong>) : NuxieViewModelValue
}

internal enum class NuxieViewModelChangeOrigin(val nativeValue: Int) {
    CALLER(0),
    RUNTIME(1),
    ;

    companion object {
        fun fromNativeValue(value: Int): NuxieViewModelChangeOrigin? =
            entries.firstOrNull { it.nativeValue == value }
    }
}

internal data class NuxieViewModelChange(
    val origin: NuxieViewModelChangeOrigin,
    val correlationId: ULong,
    val ownerInstanceId: ULong,
    val propertyIndex: Int,
    val value: NuxieViewModelValue,
)

internal data class NuxiePlayerStepOutcome(
    val keepGoing: Boolean,
    val pointerHits: List<NuxiePlayerPointerHit>,
    val events: List<NuxieRuntimeEvent>,
    val hostCommands: List<NuxieHostCommand>,
    val viewModelChanges: List<NuxieViewModelChange>,
    val textGeometry: NuxieTextGeometryCapture = NuxieTextGeometryCapture.NotRequested,
    val focusResults: List<Boolean> = emptyList(),
    val focusState: NuxieFocusState? = null,
    val presses: List<NuxiePlayerPress> = emptyList(),
    val swipes: List<NuxiePlayerSwipe> = emptyList(),
    val takenPointers: List<Int> = emptyList(),
    val presentationDrags: List<NuxiePlayerPresentationDrag> = emptyList(),
)

/** Interactive presentation drag phase emitted by `nux_player_step_result_presentation_drag`. */
internal enum class NuxiePlayerPresentationDragPhase(val nativeValue: Int) {
    BEGIN(0),
    SCRUB(1),
    RELEASE(2),
    CANCEL(3),
    ;

    companion object {
        fun fromNativeValue(value: Int): NuxiePlayerPresentationDragPhase =
            entries.firstOrNull { it.nativeValue == value } ?: CANCEL
    }
}

internal data class NuxiePlayerPresentationDrag(
    val phase: NuxiePlayerPresentationDragPhase,
    val progress: Float,
    val velocity: Float,
    val commit: Boolean,
)

internal class NativePlayerPresentationDrag(
    val phase: Int,
    val progress: Float,
    val velocity: Float,
    val commit: Boolean,
) {
    fun toPlayerPresentationDrag(): NuxiePlayerPresentationDrag = NuxiePlayerPresentationDrag(
        phase = NuxiePlayerPresentationDragPhase.fromNativeValue(phase),
        progress = progress,
        velocity = velocity,
        commit = commit,
    )
}

/** JNI construction shapes copied from one owned `NuxPlayerStepResult`. */
internal data class NativePlayerStepOutcome(
    val keepGoing: Boolean,
    val pointerHits: IntArray,
    val events: Array<NativeRuntimeEvent>,
    val hostCommands: Array<NativeHostCommand>,
    val viewModelChanges: Array<NativeViewModelChange>,
    val textGeometry: NativeTextGeometryCapture? = null,
    val focusResults: BooleanArray = booleanArrayOf(),
    val presses: Array<NativePlayerPress> = emptyArray(),
    val swipes: Array<NativePlayerSwipe> = emptyArray(),
    val takenPointers: IntArray = intArrayOf(),
    val presentationDrags: Array<NativePlayerPresentationDrag> = emptyArray(),
)

internal data class NativeHostCommand(
    val name: String,
    val value: NativeHostValue,
)

internal data class NativeHostValue(
    val kind: Int,
    val boolValue: Boolean,
    val numberValue: Double,
    val stringValue: String,
    val listValue: Array<NativeHostValue>,
    val objectValue: Array<NativeHostField>,
)

internal data class NativeHostField(
    val key: String,
    val value: NativeHostValue,
)

internal data class NativeRuntimeEvent(
    val localIndex: Long,
    val coreType: Int,
    val name: String,
    val url: String,
    val target: String,
    val delay: Float,
    val properties: Array<NativeRuntimeEventProperty>,
    val sourceViewModelInstanceId: Long = 0,
)

internal data class NativeRuntimeEventProperty(
    val name: String,
    val kind: Int,
    val numberValue: Float,
    val boolValue: Boolean,
    val bytesValue: ByteArray,
    val colorValue: Int,
    val integerValue: Long,
)

internal data class NativeViewModelChange(
    val origin: Int,
    val correlationId: Long,
    val ownerInstanceId: Long,
    val propertyIndex: Long,
    val kind: Int,
    val bytesValue: ByteArray,
    val numberValue: Float,
    val integerValue: Long,
    val boolValue: Boolean,
    val referencedInstanceId: Long,
    val listItems: LongArray,
)

internal fun NativePlayerStepOutcome.toPlayerStepOutcome(): NuxiePlayerStepOutcome =
    NuxiePlayerStepOutcome(
        keepGoing = keepGoing,
        pointerHits = pointerHits.map { value ->
            checkNotNull(NuxiePlayerPointerHit.fromNativeValue(value)) {
                "Unknown native pointer result $value"
            }
        },
        events = events.map { event ->
            NuxieRuntimeEvent(
                sourceViewModelInstanceId = event.sourceViewModelInstanceId,
                localIndex = event.localIndex.checkedNativeIndex("event local index"),
                coreType = event.coreType,
                name = event.name,
                url = event.url,
                target = event.target,
                delay = event.delay,
                properties = event.properties.map { property ->
                    NuxieRuntimeEventProperty(
                        name = property.name,
                        value = property.toEventPropertyValue(),
                    )
                },
            )
        },
        hostCommands = hostCommands.map { command ->
            NuxieHostCommand(
                name = command.name,
                value = command.value.toHostValue(),
            )
        },
        viewModelChanges = viewModelChanges.map { change ->
            NuxieViewModelChange(
                origin = checkNotNull(NuxieViewModelChangeOrigin.fromNativeValue(change.origin)) {
                    "Unknown native view-model change origin ${change.origin}"
                },
                correlationId = change.correlationId.toULong(),
                ownerInstanceId = change.ownerInstanceId.toULong(),
                propertyIndex = change.propertyIndex.checkedNativeIndex(
                    "view-model property index",
                ),
                value = change.toViewModelValue(),
            )
        },
        textGeometry = textGeometry.toTextGeometryCapture(),
        focusResults = focusResults.toList(),
        presses = presses.map(NativePlayerPress::toPlayerPress),
        swipes = swipes.map(NativePlayerSwipe::toPlayerSwipe),
        takenPointers = takenPointers.toList(),
        presentationDrags = presentationDrags.map(NativePlayerPresentationDrag::toPlayerPresentationDrag),
    )

private fun NativeHostValue.toHostValue(): NuxieHostValue = when (kind) {
    0 -> NuxieHostValue.Null
    1 -> NuxieHostValue.Bool(boolValue)
    2 -> {
        check(numberValue.isFinite()) { "Native host number must be finite" }
        NuxieHostValue.Number(numberValue)
    }
    3 -> NuxieHostValue.String(stringValue)
    4 -> NuxieHostValue.List(listValue.map(NativeHostValue::toHostValue))
    5 -> {
        val keys = objectValue.map(NativeHostField::key)
        check(keys.size == keys.toSet().size) { "Native host object contains duplicate keys" }
        NuxieHostValue.Object(
            objectValue.map { field ->
                NuxieHostValue.Object.Field(field.key, field.value.toHostValue())
            },
        )
    }
    else -> error("Unknown native host value kind $kind")
}

private fun NativeRuntimeEventProperty.toEventPropertyValue(): NuxieRuntimeEventPropertyValue =
    when (kind) {
        0 -> NuxieRuntimeEventPropertyValue.Number(numberValue)
        1 -> NuxieRuntimeEventPropertyValue.Bool(boolValue)
        2 -> NuxieRuntimeEventPropertyValue.Bytes(bytesValue.copyOf())
        3 -> NuxieRuntimeEventPropertyValue.Color(colorValue)
        4 -> NuxieRuntimeEventPropertyValue.Enum(integerValue.toULong())
        5 -> NuxieRuntimeEventPropertyValue.Trigger
        else -> error("Unknown native runtime event property kind $kind")
    }

private fun NativeViewModelChange.toViewModelValue(): NuxieViewModelValue = when (kind) {
    0 -> NuxieViewModelValue.Unsupported
    1, 12 -> NuxieViewModelValue.Bytes(bytesValue.copyOf())
    2 -> NuxieViewModelValue.Number(numberValue)
    3 -> NuxieViewModelValue.Bool(boolValue)
    9 -> NuxieViewModelValue.ReferencedInstance(referencedInstanceId.toULong())
    8 -> NuxieViewModelValue.List(listItems.map(Long::toULong))
    4, 5, 6, 7, 10, 11, 13 -> NuxieViewModelValue.Integer(integerValue.toULong())
    else -> error("Unknown native view-model value kind $kind")
}

private fun Long.checkedNativeIndex(label: String): Int {
    check(this in 0..Int.MAX_VALUE.toLong()) { "$label is out of Kotlin range: $this" }
    return toInt()
}

private const val NUX_PLAYER_INPUT_KIND_BOOLEAN = 0
private const val NUX_PLAYER_INPUT_KIND_NUMBER = 1
private const val NUX_PLAYER_INPUT_KIND_TRIGGER = 2

// ============================================================================
// Stage 8 island frames, clips, and text-field looks
// ============================================================================

internal class NativeIslandClip(
    val transform: FloatArray,
    val boundedX: Boolean,
    val boundedY: Boolean,
    val minX: Float,
    val minY: Float,
    val maxX: Float,
    val maxY: Float,
    val radii: FloatArray,
)

internal class NativeIslandFrame(
    val renderRevision: Long,
    val worldTransform: FloatArray,
    val frameMinX: Float,
    val frameMinY: Float,
    val frameMaxX: Float,
    val frameMaxY: Float,
    val contentMinX: Float,
    val contentMinY: Float,
    val contentMaxX: Float,
    val contentMaxY: Float,
    val visible: Boolean,
    val opacity: Float,
    val placeable: Boolean,
    val clips: Array<NativeIslandClip>,
)

internal class NativeTextFieldLook(
    val renderRevision: Long,
    val fontAsset: Int,
    val fontFromHost: Boolean,
    val fontSize: Float,
    val hasWeight: Boolean,
    val weight: Float,
    val letterSpacing: Float,
    val color: Int,
    val hasPlaceholder: Boolean,
    val placeholderColor: Int,
    val align: Int,
    val obscured: Boolean,
    val maxCharacters: Int,
    val disabled: Boolean,
    val valueLength: Long,
    val placeholderLength: Long,
)

internal class NuxieIslandClip(
    transform: FloatArray,
    val boundedX: Boolean,
    val boundedY: Boolean,
    val minX: Float,
    val minY: Float,
    val maxX: Float,
    val maxY: Float,
    radii: FloatArray,
) {
    val transform: FloatArray = FloatArray(6) { idx ->
        if (idx < transform.size) transform[idx] else if (idx == 0 || idx == 3) 1f else 0f
    }
    val radii: FloatArray = FloatArray(8) { idx ->
        if (idx < radii.size) radii[idx].coerceAtLeast(0f) else 0f
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is NuxieIslandClip &&
            transform.contentEquals(other.transform) &&
            boundedX == other.boundedX &&
            boundedY == other.boundedY &&
            minX == other.minX &&
            minY == other.minY &&
            maxX == other.maxX &&
            maxY == other.maxY &&
            radii.contentEquals(other.radii))

    override fun hashCode(): Int {
        var result = transform.contentHashCode()
        result = 31 * result + boundedX.hashCode()
        result = 31 * result + boundedY.hashCode()
        result = 31 * result + minX.hashCode()
        result = 31 * result + minY.hashCode()
        result = 31 * result + maxX.hashCode()
        result = 31 * result + maxY.hashCode()
        result = 31 * result + radii.contentHashCode()
        return result
    }
}

internal class NuxieIslandFrame(
    val renderRevision: Long,
    worldTransform: FloatArray,
    val frameMinX: Float,
    val frameMinY: Float,
    val frameMaxX: Float,
    val frameMaxY: Float,
    val contentMinX: Float,
    val contentMinY: Float,
    val contentMaxX: Float,
    val contentMaxY: Float,
    val visible: Boolean,
    val opacity: Float,
    val placeable: Boolean,
    val clips: List<NuxieIslandClip> = emptyList(),
) {
    val worldTransform: FloatArray = FloatArray(6) { idx ->
        if (idx < worldTransform.size) worldTransform[idx] else if (idx == 0 || idx == 3) 1f else 0f
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is NuxieIslandFrame &&
            renderRevision == other.renderRevision &&
            worldTransform.contentEquals(other.worldTransform) &&
            frameMinX == other.frameMinX &&
            frameMinY == other.frameMinY &&
            frameMaxX == other.frameMaxX &&
            frameMaxY == other.frameMaxY &&
            contentMinX == other.contentMinX &&
            contentMinY == other.contentMinY &&
            contentMaxX == other.contentMaxX &&
            contentMaxY == other.contentMaxY &&
            visible == other.visible &&
            opacity == other.opacity &&
            placeable == other.placeable &&
            clips == other.clips)

    override fun hashCode(): Int {
        var result = renderRevision.hashCode()
        result = 31 * result + worldTransform.contentHashCode()
        result = 31 * result + frameMinX.hashCode()
        result = 31 * result + frameMinY.hashCode()
        result = 31 * result + frameMaxX.hashCode()
        result = 31 * result + frameMaxY.hashCode()
        result = 31 * result + contentMinX.hashCode()
        result = 31 * result + contentMinY.hashCode()
        result = 31 * result + contentMaxX.hashCode()
        result = 31 * result + contentMaxY.hashCode()
        result = 31 * result + visible.hashCode()
        result = 31 * result + opacity.hashCode()
        result = 31 * result + placeable.hashCode()
        result = 31 * result + clips.hashCode()
        return result
    }
}

internal data class NuxieTextFieldObjects(
    val field: NuxieSceneObject,
    val placeholder: NuxieSceneObject?,
)

internal data class NuxieTextFieldLook(
    val renderRevision: Long,
    val fontAsset: Int?,
    val fontFromHost: Boolean,
    val fontSize: Float,
    val weight: Float?,
    val letterSpacing: Float,
    val color: Int,
    val placeholderColor: Int?,
    val align: Int,
    val obscured: Boolean,
    val maxCharacters: Int,
    val disabled: Boolean,
    val valueLength: Long,
    val placeholderLength: Long,
)

internal fun NativeIslandClip.toIslandClip(): NuxieIslandClip = NuxieIslandClip(
    transform = transform.copyOf(),
    boundedX = boundedX,
    boundedY = boundedY,
    minX = minX,
    minY = minY,
    maxX = maxX,
    maxY = maxY,
    radii = radii.copyOf(),
)

internal fun NativeIslandFrame.toIslandFrame(): NuxieIslandFrame = NuxieIslandFrame(
    renderRevision = renderRevision,
    worldTransform = worldTransform.copyOf(),
    frameMinX = frameMinX,
    frameMinY = frameMinY,
    frameMaxX = frameMaxX,
    frameMaxY = frameMaxY,
    contentMinX = contentMinX,
    contentMinY = contentMinY,
    contentMaxX = contentMaxX,
    contentMaxY = contentMaxY,
    visible = visible,
    opacity = opacity,
    placeable = placeable,
    clips = clips.map(NativeIslandClip::toIslandClip),
)

internal fun NativeTextFieldLook.toTextFieldLook(): NuxieTextFieldLook = NuxieTextFieldLook(
    renderRevision = renderRevision,
    fontAsset = if (fontAsset == -1 || fontFromHost) null else fontAsset,
    fontFromHost = fontFromHost,
    fontSize = fontSize,
    weight = if (hasWeight) weight else null,
    letterSpacing = letterSpacing,
    color = color,
    placeholderColor = if (hasPlaceholder) placeholderColor else null,
    align = align,
    obscured = obscured,
    maxCharacters = maxCharacters.coerceAtLeast(0),
    disabled = disabled,
    valueLength = valueLength.coerceAtLeast(0L),
    placeholderLength = placeholderLength.coerceAtLeast(0L),
)

internal fun NuxieSceneObject.toNativeSceneObject(): NativeMachineSceneObject =
    NativeMachineSceneObject(
        objectKind = objectKind,
        localId = localId,
        createdId = createdId,
        pathArtboards = IntArray(path.size) { path[it].artboardGlobalId },
        pathLocals = LongArray(path.size) { path[it].localId },
        rowKeyArtboards = IntArray(rowKeys.size) { rowKeys[it].artboardGlobalId },
        rowKeyHosts = LongArray(rowKeys.size) { rowKeys[it].hostLocalId },
        rowKeyBytes = Array(rowKeys.size) { rowKeys[it].key },
    )

// ============================================================================
// Targeted UTF-16 text-input edits and step-named text-input queries
// ============================================================================

internal const val NUX_PLAYER_TEXT_EDIT_FOCUS = 1
internal const val NUX_PLAYER_TEXT_EDIT_BLUR = 2
internal const val NUX_PLAYER_TEXT_EDIT_SELECT = 3
internal const val NUX_PLAYER_TEXT_EDIT_REPLACE = 4
internal const val NUX_PLAYER_TEXT_EDIT_MARK = 5
internal const val NUX_PLAYER_TEXT_EDIT_COMMIT = 6
internal const val NUX_PLAYER_TEXT_EDIT_CANCEL = 7

internal class NativePlayerTextEdit(
    val target: NativeMachineSceneObject,
    val kind: Int,
    val rangeStart: Int = 0,
    val rangeEnd: Int = 0,
    val selStart: Int = 0,
    val selEnd: Int = 0,
    val textUtf8: ByteArray? = null,
)

internal sealed class NuxiePlayerTextEdit {
    abstract val target: NuxieSceneObject

    data class Focus(override val target: NuxieSceneObject) : NuxiePlayerTextEdit()
    data class Blur(override val target: NuxieSceneObject) : NuxiePlayerTextEdit()
    data class Select(
        override val target: NuxieSceneObject,
        val selStart: Int,
        val selEnd: Int,
    ) : NuxiePlayerTextEdit()

    data class Replace(
        override val target: NuxieSceneObject,
        val rangeStart: Int,
        val rangeEnd: Int,
        val text: String,
    ) : NuxiePlayerTextEdit()

    data class Mark(
        override val target: NuxieSceneObject,
        val selStart: Int,
        val selEnd: Int,
        val text: String,
    ) : NuxiePlayerTextEdit()

    data class Commit(override val target: NuxieSceneObject) : NuxiePlayerTextEdit()
    data class Cancel(override val target: NuxieSceneObject) : NuxiePlayerTextEdit()

    fun toNative(): NativePlayerTextEdit = when (this) {
        is Focus -> NativePlayerTextEdit(
            target = target.toNativeSceneObject(),
            kind = NUX_PLAYER_TEXT_EDIT_FOCUS,
        )
        is Blur -> NativePlayerTextEdit(
            target = target.toNativeSceneObject(),
            kind = NUX_PLAYER_TEXT_EDIT_BLUR,
        )
        is Select -> NativePlayerTextEdit(
            target = target.toNativeSceneObject(),
            kind = NUX_PLAYER_TEXT_EDIT_SELECT,
            selStart = selStart.coerceAtLeast(0),
            selEnd = selEnd.coerceAtLeast(0),
        )
        is Replace -> NativePlayerTextEdit(
            target = target.toNativeSceneObject(),
            kind = NUX_PLAYER_TEXT_EDIT_REPLACE,
            rangeStart = rangeStart.coerceAtLeast(0),
            rangeEnd = rangeEnd.coerceAtLeast(0),
            textUtf8 = text.encodeToByteArray(),
        )
        is Mark -> NativePlayerTextEdit(
            target = target.toNativeSceneObject(),
            kind = NUX_PLAYER_TEXT_EDIT_MARK,
            selStart = selStart.coerceAtLeast(0),
            selEnd = selEnd.coerceAtLeast(0),
            textUtf8 = text.encodeToByteArray(),
        )
        is Commit -> NativePlayerTextEdit(
            target = target.toNativeSceneObject(),
            kind = NUX_PLAYER_TEXT_EDIT_COMMIT,
        )
        is Cancel -> NativePlayerTextEdit(
            target = target.toNativeSceneObject(),
            kind = NUX_PLAYER_TEXT_EDIT_CANCEL,
        )
    }
}

internal class NativeTextInputState(
    val renderRevision: Long,
    val focused: Boolean,
    val obscured: Boolean,
    val utf16Length: Int,
    val selectionStart: Int,
    val selectionEnd: Int,
    val hasMarked: Boolean,
    val markedStart: Int,
    val markedEnd: Int,
)

internal class NativeTextInputRect(
    val minX: Float,
    val minY: Float,
    val maxX: Float,
    val maxY: Float,
    val writingDirection: Int,
    val containsStart: Boolean,
    val containsEnd: Boolean,
)

internal data class NuxieTextInputState(
    val renderRevision: Long,
    val focused: Boolean,
    val obscured: Boolean,
    val utf16Length: Int,
    val selectionStart: Int,
    val selectionEnd: Int,
    val hasMarked: Boolean,
    val markedStart: Int,
    val markedEnd: Int,
)

internal data class NuxieTextInputRect(
    val minX: Float,
    val minY: Float,
    val maxX: Float,
    val maxY: Float,
    val writingDirection: Int,
    val containsStart: Boolean,
    val containsEnd: Boolean,
)

internal fun NativeTextInputState.toTextInputState(): NuxieTextInputState = NuxieTextInputState(
    renderRevision = renderRevision,
    focused = focused,
    obscured = obscured,
    utf16Length = utf16Length.coerceAtLeast(0),
    selectionStart = selectionStart.coerceAtLeast(0),
    selectionEnd = selectionEnd.coerceAtLeast(0),
    hasMarked = hasMarked,
    markedStart = markedStart.coerceAtLeast(0),
    markedEnd = markedEnd.coerceAtLeast(0),
)

internal fun NativeTextInputRect.toTextInputRect(): NuxieTextInputRect = NuxieTextInputRect(
    minX = minX,
    minY = minY,
    maxX = maxX,
    maxY = maxY,
    writingDirection = writingDirection,
    containsStart = containsStart,
    containsEnd = containsEnd,
)
