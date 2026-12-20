package ai.nuxie.sdk.nux

import ai.nuxie.sdk.sync.SyncNuxSaidKind

/**
 * Pure-Kotlin seam representing one Nux machine session (`nux_machine.h`) so
 * host-side device/session orchestration (`NuxDevice`, `NuxHost`) can be
 * unit-tested on the JVM independently of the native `libnux_machine_capi.so`
 * JNI bridge.
 */
internal interface NuxMachineSession : AutoCloseable {
    /** Last presence and world facts told to this session. */
    val told: NuxMachineTold

    /** Events this plan's client starts on (`nux_machine_start_event`). */
    fun startEvents(): Set<String>

    /**
     * Whether this plan declares server-placed starts or server dependencies requiring
     * launch-time server currency before starting on a client event.
     */
    fun requiresServerGateOnStart(): Boolean = false

    /**
     * Per-event compiler-derived server-dependency classification
     * (`nux_machine_start_entry_requires_server_answers`). Defaults to
     * [requiresServerGateOnStart] for pure-JVM test fakes.
     */
    fun requiresServerGateOnStart(event: String): Boolean = requiresServerGateOnStart()

    /**
     * Single-pass map from each client-surface start event name to whether starting
     * on that event requires live server answers.
     */
    fun startEventServerGates(): Map<String, Boolean> {
        val events = startEvents()
        val result = LinkedHashMap<String, Boolean>(events.size)
        for (event in events) {
            result[event] = requiresServerGateOnStart(event)
        }
        return result
    }

    /** Client ReadIds that start entry [startIndex] waits on (`nux_machine_start_entry_client_reads`). */
    fun startEntryClientReads(startIndex: Int): IntArray = IntArray(0)

    /**
     * Whether this session supports per-screen asset scoping via `nux_machine_scene_screen_assets`
     * (true for PRMP empty-surface plans when the runtime exports `scene_screen_assets`, false
     * for legacy `.riv` plans or runtimes lacking the symbol).
     */
    fun supportsScreenAssetScoping(): Boolean = false

    /**
     * Whether every server answer / server read required to start the [startIndex]-th event
     * start entry is currently satisfied by this session's loaded server answer and `Held`
     * read answers (`nux_machine_start_entry_server_reads_ready`).
     *
     * Returns `null` when the loaded runtime does not export the symbol (for example,
     * `nux-android-v0.14.0` or default pure-JVM test fakes).
     */
    fun startEntryServerReadsReady(startIndex: Int): Boolean? = null

    /**
     * Whether every server answer / server read required to start [event] is currently
     * satisfied by this session's loaded server answer and `Held` read answers, or `null`
     * when dynamic held-read readiness probing is unavailable.
     */
    fun startEventServerReadsReady(event: String): Boolean? = null

    /**
     * Single-pass map from each client-surface start event name to whether its required
     * server answers / reads are currently satisfied, or `null` when dynamic held-read
     * readiness probing is unavailable on the loaded runtime.
     */
    fun startEventServerReadsReadyMap(): Map<String, Boolean>? {
        val events = startEvents()
        if (events.isEmpty()) return null
        val result = LinkedHashMap<String, Boolean>(events.size)
        for (event in events) {
            val ready = startEventServerReadsReady(event) ?: return null
            result[event] = ready
        }
        return result
    }

    /** Whether a record is currently open on this session (`nux_machine_record_open`). */
    fun recordOpen(): Boolean

    /** Restores persisted device bytes before any delivery (`nux_machine_restore`). */
    fun restore(bytes: ByteArray)

    /** Returns the current durable device bytes (`nux_machine_disk`). */
    fun disk(): ByteArray

    /** Hands the person's local wall clock (`nux_machine_clock`). */
    fun setClock(clock: NuxClock, nowMillis: Long)

    /** Updates device connectivity (`nux_machine_online`). */
    fun setOnline(online: Boolean, nowMillis: Long)

    /** Updates whether no other Experience page blocks the screen (`nux_machine_clear`). */
    fun setClear(clear: Boolean, nowMillis: Long)

    /** Updates whether the person is in the app (`nux_machine_presence`). */
    fun setPresence(here: Boolean, nowMillis: Long)

    /** Updates client display and accessibility environment (`nux_machine_environment`). */
    fun setEnvironment(environment: NuxMachineEnvironment, nowMillis: Long) {}

    /** Returns the `ask_if_current` payload to send, or `null` if none is needed. */
    fun askIfCurrent(): ByteArray?

    /** Delivers the server's answer to `ask_if_current` (`nux_machine_answer`). */
    fun answer(bytes: ByteArray)

    /** Records that the device reached the server (`nux_machine_reached`). */
    fun reached()

    /** Flushes unsaid device state into queued reports (`nux_machine_say`). */
    fun say()

    /**
     * Queued standalone `Said` reports oldest-first (`nux_machine_report_count` /
     * `nux_machine_report_said`) for `apps/nuxie-device` `POST /v1/sync`.
     */
    fun reportSaids(): List<NuxMachineReportSaid>

    /**
     * Live copy currently held by this session (`nux_machine_held_copy`),
     * for `POST /v1/sync`'s `have` list, or `null` when no live copy is held.
     */
    fun heldCopy(): NuxMachineHeldCopy?

    /**
     * Retires every report at or below [through] and lets go of any `Said::Ending`
     * copy among them (`nux_machine_taken_number`).
     */
    fun taken(through: ULong)

    /** Outgoing server-placed mutation call asks (`nux_machine_call_ask_count` / `nux_machine_call_ask`). */
    fun callAsks(): List<NuxMachineCallAsk>

    /**
     * Extern name and JSON arguments object for one pending server-placed call
     * (`nux_machine_call_arrival_json`) for `POST /v1/call`.
     * Throws [NuxMachineError.UnknownCall] or [NuxMachineError.NoRecord] if the call is no longer open.
     */
    fun callArrivalJson(call: NuxMachineCallID): NuxMachineCallArrivalJson

    /**
     * Delivers a server answer to one outgoing call ask (`nux_machine_asked`).
     * Throws [NuxMachineError.UnknownCall], [NuxMachineError.NoRecord], or [NuxMachineError.BytesRefused].
     */
    fun asked(call: NuxMachineCallID, answer: ByteArray, nowMillis: Long): NuxMachineAskedResult

    /**
     * Delivers a local offline reply for an outgoing call that never reached the server
     * (`nux_machine_reply` with offline failure).
     */
    fun replyOffline(call: NuxMachineCallID, nowMillis: Long)

    /** Ends the session with a host fault (`nux_machine_host_fault`). */
    fun hostFault(nowMillis: Long)

    /** Ends the session with a specific [NuxMachineHostFault] (`nux_machine_host_fault`). */
    fun hostFault(fault: NuxMachineHostFault, nowMillis: Long) {
        hostFault(nowMillis)
    }

    /** Tracks currently persisted in the session's disk (`nux_machine_track_*`). */
    fun tracks(): List<NuxMachineTrack>

    override fun close()
}

/** Standalone `Said` item kinds returned by `nux_machine_report_said` (`NUX_MACHINE_SAID_*`). */
internal enum class NuxMachineSaidKind(val cKind: Int) {
    WORD(1),
    TOLD(2),
    START(3),
    OPENED(4),
    SAVED(5),
    NOTE(6),
    SEND(7),
    ENDING(8),
    ;

    /** Maps to `POST /v1/sync`'s [SyncNuxSaidKind]. */
    val deviceSyncKind: SyncNuxSaidKind
        get() = when (this) {
            WORD -> SyncNuxSaidKind.WORD
            TOLD -> SyncNuxSaidKind.TOLD
            START -> SyncNuxSaidKind.START
            OPENED -> SyncNuxSaidKind.OPENED
            SAVED -> SyncNuxSaidKind.SAVED
            NOTE -> SyncNuxSaidKind.NOTE
            SEND -> SyncNuxSaidKind.SEND
            ENDING -> SyncNuxSaidKind.ENDING
        }

    companion object {
        fun fromCKind(raw: Int): NuxMachineSaidKind? = entries.firstOrNull { it.cKind == raw }
    }
}

/** One standalone `Said` report (`nux_machine_report_said`) for `POST /v1/sync`. */
internal class NuxMachineReportSaid(
    val number: ULong,
    val kind: NuxMachineSaidKind,
    bytes: ByteArray,
) {
    val bytes: ByteArray = bytes.copyOf()

    override fun equals(other: Any?): Boolean =
        this === other || (other is NuxMachineReportSaid &&
            number == other.number &&
            kind == other.kind &&
            bytes.contentEquals(other.bytes))

    override fun hashCode(): Int {
        var result = number.hashCode()
        result = 31 * result + kind.hashCode()
        result = 31 * result + bytes.contentHashCode()
        return result
    }
}

/** Identity of the live copy currently held by a session (`nux_machine_held_copy`). */
internal data class NuxMachineHeldCopy(
    val id: ULong,
    val generation: UInt,
    val entry: UInt? = null,
)

/** Extern name and JSON arguments object for a pending server call (`nux_machine_call_arrival_json`). */
internal data class NuxMachineCallArrivalJson(
    val send: String,
    val argumentsJson: String,
)

/** One event start entry enumerated from a shared decoded [NuxMachinePlan]. */
internal data class NuxMachinePlanStart(
    val event: String,
    val isServer: Boolean,
    val requiresServerAnswers: Boolean,
)

/**
 * Shared immutable decoded `plan.bin` handle (`NuxMachinePlan`) that can inspect
 * start metadata and spawn multiple [NuxMachineSession]s without re-decoding
 * raw plan bytes.
 */
internal interface NuxMachinePlan : AutoCloseable {
    val planName: Long

    fun startEvents(): List<NuxMachinePlanStart>

    fun startEntryRequiresServerAnswers(startIndex: Int): Boolean

    fun openSession(): NuxMachineSession

    fun openStandaloneSession(): NuxMachineSession

    override fun close()
}

/** Opens a [NuxMachineSession] for a verified plan blob. */
internal fun interface NuxMachineSessionFactory {
    fun open(plan: ByteArray): NuxMachineSession

    /**
     * Optional shared-plan decode path (`nux_machine_plan_open`): decodes and validates
     * [plan] once so entry probing and subsequent [NuxMachineSession] opens reuse the
     * immutable parsed plan without re-decoding `plan.bin`. Returns `null` when the
     * factory does not expose a separate plan handle.
     */
    fun openPlan(plan: ByteArray): NuxMachinePlan? = null

    /**
     * Whether the backing runtime exports `nux_machine_scene_screen_assets`. Defaults to `true`
     * so pure-JVM lambda factories defer scoping detection until the plan opens; native factories
     * override this from the live ABI capability so cold-start legacy runtimes immediately warm
     * structural assets at `CRITICAL` priority concurrently with `plan.bin`.
     */
    val supportsScreenAssetScopingRuntime: Boolean
        get() = true
}

/** Identifier of one outgoing mutation call on a Nux machine session (`NuxMachineCallId`). */
internal data class NuxMachineCallID(
    val record: Long,
    val generation: Int = 0,
    val counter: Long = 0L,
) {
    constructor(value: Long) : this(record = 0L, generation = 0, counter = value)

    val value: Long
        get() = counter
}

/** One outgoing mutation call ask queued by a Nux machine session. */
internal class NuxMachineCallAsk(
    val call: NuxMachineCallID,
    bytes: ByteArray,
) {
    val bytes: ByteArray = bytes.copyOf()

    override fun equals(other: Any?): Boolean =
        this === other || (other is NuxMachineCallAsk && call == other.call && bytes.contentEquals(other.bytes))

    override fun hashCode(): Int = 31 * call.hashCode() + bytes.contentHashCode()
}

/** Outcome returned by [NuxMachineSession.asked]. */
internal enum class NuxMachineAskedResult {
    REPLIED,
    WAITS,
    OFFLINE,
    UNKNOWN,
}

/** Last presence and world state told to a [NuxMachineSession]. */
internal data class NuxMachineTold(
    val here: Boolean? = null,
    val online: Boolean? = null,
    val clear: Boolean? = null,
)

/** World-state change delivered to devices and active presenters. */
internal sealed class NuxMachineWorldWord {
    data class Clock(val clock: NuxClock) : NuxMachineWorldWord()
    data class Online(val online: Boolean) : NuxMachineWorldWord()
    data class Clear(val clear: Boolean) : NuxMachineWorldWord()
}

/** What starts a record in a Nux Experience: a committed client event, a server copy, or standalone resume-or-event. */
internal sealed class NuxRecordStart {
    data class Event(
        val name: String,
        val values: Map<String, NuxEventValue>,
    ) : NuxRecordStart()

    class Copy(bytes: ByteArray) : NuxRecordStart() {
        val bytes: ByteArray = bytes.copyOf()

        override fun equals(other: Any?): Boolean =
            this === other || (other is Copy && bytes.contentEquals(other.bytes))

        override fun hashCode(): Int = bytes.contentHashCode()
    }

    /**
     * Standalone checkpoint-first startup: attempts `resume()` before falling
     * back to starting a fresh record with [name] / [values] (or emitting
     * `NotStarted` when [name] is `null` and no checkpoint was open).
     */
    data class ResumeOrEvent(
        val name: String?,
        val values: Map<String, NuxEventValue> = emptyMap(),
        val fallbackError: Throwable? = null,
    ) : NuxRecordStart()
}

/** Structured errors raised by [NuxMachineSession] matching iOS `NuxieMachineError`. */
internal sealed class NuxMachineError(message: String) : Exception(message) {
    class Ended(message: String = "Nux machine session ended") : NuxMachineError(message)
    class UnknownCall(message: String = "Unknown Nux machine call") : NuxMachineError(message)
    class NoRecord(message: String = "No Nux machine record open") : NuxMachineError(message)
    class BytesRefused(message: String = "Nux machine refused answer bytes") : NuxMachineError(message)
    class ServerUnavailable(message: String = "Standalone Nux machine has no cloud server") : NuxMachineError(message)
    class UnknownResource(message: String = "Unknown Nux machine resource") : NuxMachineError(message)
    class ResourceDoesNotFit(message: String = "Nux machine resource value does not fit") : NuxMachineError(message)
    class Fault(
        message: String,
        val rows: List<ai.nuxie.sdk.runtime.NuxieMachineEffectRow> = emptyList(),
    ) : NuxMachineError(message)
}
