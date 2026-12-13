package ai.nuxie.sdk.primer

import ai.nuxie.sdk.sync.SyncNuxSaidKind

/**
 * Pure-Kotlin seam representing one Nux machine session (`nux_machine.h`) so
 * host-side device/session orchestration (`PrimerDevice`, `PrimerHost`) can be
 * unit-tested on the JVM independently of the native `libnux_machine_capi.so`
 * JNI bridge.
 */
internal interface PrimerMachineSession : AutoCloseable {
    /** Last presence and world facts told to this session. */
    val told: PrimerMachineTold

    /** Events this plan's client starts on (`nux_machine_start_event`). */
    fun startEvents(): Set<String>

    /** Client ReadIds that start entry [startIndex] waits on (`primer_machine_start_entry_client_reads`). */
    fun startEntryClientReads(startIndex: Int): IntArray = IntArray(0)

    /** Whether a record is currently open on this session (`nux_machine_record_open`). */
    fun recordOpen(): Boolean

    /** Restores persisted device bytes before any delivery (`nux_machine_restore`). */
    fun restore(bytes: ByteArray)

    /** Returns the current durable device bytes (`nux_machine_disk`). */
    fun disk(): ByteArray

    /** Hands the person's local wall clock (`nux_machine_clock`). */
    fun setClock(clock: PrimerClock, nowMillis: Long)

    /** Updates device connectivity (`nux_machine_online`). */
    fun setOnline(online: Boolean, nowMillis: Long)

    /** Updates whether no other Experience page blocks the screen (`nux_machine_clear`). */
    fun setClear(clear: Boolean, nowMillis: Long)

    /** Updates whether the person is in the app (`nux_machine_presence`). */
    fun setPresence(here: Boolean, nowMillis: Long)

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
    fun reportSaids(): List<PrimerMachineReportSaid>

    /**
     * Live copy currently held by this session (`nux_machine_held_copy`),
     * for `POST /v1/sync`'s `have` list, or `null` when no live copy is held.
     */
    fun heldCopy(): PrimerMachineHeldCopy?

    /**
     * Retires every report at or below [through] and lets go of any `Said::Ending`
     * copy among them (`nux_machine_taken_number`).
     */
    fun taken(through: ULong)

    /** Outgoing server-placed mutation call asks (`nux_machine_call_ask_count` / `nux_machine_call_ask`). */
    fun callAsks(): List<PrimerMachineCallAsk>

    /**
     * Extern name and JSON arguments object for one pending server-placed call
     * (`nux_machine_call_arrival_json`) for `POST /v1/call`.
     * Throws [PrimerMachineError.UnknownCall] or [PrimerMachineError.NoRecord] if the call is no longer open.
     */
    fun callArrivalJson(call: PrimerMachineCallID): PrimerMachineCallArrivalJson

    /**
     * Delivers a server answer to one outgoing call ask (`nux_machine_asked`).
     * Throws [PrimerMachineError.UnknownCall], [PrimerMachineError.NoRecord], or [PrimerMachineError.BytesRefused].
     */
    fun asked(call: PrimerMachineCallID, answer: ByteArray, nowMillis: Long): PrimerMachineAskedResult

    /**
     * Delivers a local offline reply for an outgoing call that never reached the server
     * (`nux_machine_reply` with offline failure).
     */
    fun replyOffline(call: PrimerMachineCallID, nowMillis: Long)

    /** Ends the session with a host fault (`primer_machine_host_fault`). */
    fun hostFault(nowMillis: Long)

    /** Ends the session with a specific [PrimerMachineHostFault] (`primer_machine_host_fault`). */
    fun hostFault(fault: PrimerMachineHostFault, nowMillis: Long) {
        hostFault(nowMillis)
    }

    /** Tracks currently persisted in the session's disk (`nux_machine_track_*`). */
    fun tracks(): List<PrimerMachineTrack>

    override fun close()
}

/** Standalone `Said` item kinds returned by `nux_machine_report_said` (`PRIMER_MACHINE_SAID_*`). */
internal enum class PrimerMachineSaidKind(val cKind: Int) {
    WORD(1),
    TOLD(2),
    START(3),
    OPENED(4),
    SAVED(5),
    NOTE(6),
    SEND(7),
    ENDING(8),
    ;

    /** Maps to `POST /v1/sync`'s [SyncNuxSaidKind], or `null` for [TOLD]. */
    val deviceSyncKind: SyncNuxSaidKind?
        get() = when (this) {
            WORD -> SyncNuxSaidKind.WORD
            TOLD -> null
            START -> SyncNuxSaidKind.START
            OPENED -> SyncNuxSaidKind.OPENED
            SAVED -> SyncNuxSaidKind.SAVED
            NOTE -> SyncNuxSaidKind.NOTE
            SEND -> SyncNuxSaidKind.SEND
            ENDING -> SyncNuxSaidKind.ENDING
        }

    companion object {
        fun fromCKind(raw: Int): PrimerMachineSaidKind? = entries.firstOrNull { it.cKind == raw }
    }
}

/** One standalone `Said` report (`nux_machine_report_said`) for `POST /v1/sync`. */
internal class PrimerMachineReportSaid(
    val number: ULong,
    val kind: PrimerMachineSaidKind,
    bytes: ByteArray,
) {
    val bytes: ByteArray = bytes.copyOf()

    override fun equals(other: Any?): Boolean =
        this === other || (other is PrimerMachineReportSaid &&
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
internal data class PrimerMachineHeldCopy(
    val id: ULong,
    val generation: UInt,
    val entry: UInt? = null,
)

/** Extern name and JSON arguments object for a pending server call (`nux_machine_call_arrival_json`). */
internal data class PrimerMachineCallArrivalJson(
    val send: String,
    val argumentsJson: String,
)

/** Opens a [PrimerMachineSession] for a verified plan and views pair. */
internal fun interface PrimerMachineSessionFactory {
    fun open(plan: ByteArray, views: ByteArray): PrimerMachineSession
}

/** Identifier of one outgoing mutation call on a Nux machine session (`NuxMachineCallId`). */
internal data class PrimerMachineCallID(
    val record: Long,
    val generation: Int = 0,
    val counter: Long = 0L,
) {
    constructor(value: Long) : this(record = 0L, generation = 0, counter = value)

    val value: Long
        get() = counter
}

/** One outgoing mutation call ask queued by a Nux machine session. */
internal class PrimerMachineCallAsk(
    val call: PrimerMachineCallID,
    bytes: ByteArray,
) {
    val bytes: ByteArray = bytes.copyOf()

    override fun equals(other: Any?): Boolean =
        this === other || (other is PrimerMachineCallAsk && call == other.call && bytes.contentEquals(other.bytes))

    override fun hashCode(): Int = 31 * call.hashCode() + bytes.contentHashCode()
}

/** Outcome returned by [PrimerMachineSession.asked]. */
internal enum class PrimerMachineAskedResult {
    REPLIED,
    WAITS,
    OFFLINE,
    UNKNOWN,
}

/** Last presence and world state told to a [PrimerMachineSession]. */
internal data class PrimerMachineTold(
    val here: Boolean? = null,
    val online: Boolean? = null,
    val clear: Boolean? = null,
)

/** World-state change delivered to devices and active presenters. */
internal sealed class PrimerMachineWorldWord {
    data class Clock(val clock: PrimerClock) : PrimerMachineWorldWord()
    data class Online(val online: Boolean) : PrimerMachineWorldWord()
    data class Clear(val clear: Boolean) : PrimerMachineWorldWord()
}

/** What starts a record in a Nux Experience: a committed client event or a server copy. */
internal sealed class PrimerRecordStart {
    data class Event(
        val name: String,
        val values: Map<String, PrimerEventValue>,
    ) : PrimerRecordStart()

    class Copy(bytes: ByteArray) : PrimerRecordStart() {
        val bytes: ByteArray = bytes.copyOf()

        override fun equals(other: Any?): Boolean =
            this === other || (other is Copy && bytes.contentEquals(other.bytes))

        override fun hashCode(): Int = bytes.contentHashCode()
    }
}

/** Structured errors raised by [PrimerMachineSession] matching iOS `NuxieMachineError`. */
internal sealed class PrimerMachineError(message: String) : Exception(message) {
    class Ended(message: String = "Nux machine session ended") : PrimerMachineError(message)
    class UnknownCall(message: String = "Unknown Nux machine call") : PrimerMachineError(message)
    class NoRecord(message: String = "No Nux machine record open") : PrimerMachineError(message)
    class BytesRefused(message: String = "Nux machine refused answer bytes") : PrimerMachineError(message)
    class Fault(
        message: String,
        val rows: List<ai.nuxie.sdk.runtime.NuxieMachineEffectRow> = emptyList(),
    ) : PrimerMachineError(message)
}
