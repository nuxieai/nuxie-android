package ai.nuxie.sdk.nux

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

    /** Returns the `ask_if_current` payload to send, or `null` if none is needed. */
    fun askIfCurrent(): ByteArray?

    /** Delivers the server's answer to `ask_if_current` (`nux_machine_answer`). */
    fun answer(bytes: ByteArray)

    /** Records that the device reached the server (`nux_machine_reached`). */
    fun reached()

    /** Flushes unsaid device state into queued reports (`nux_machine_say`). */
    fun say()

    /** Queued reports oldest-first (`nux_machine_report_count` / `nux_machine_report`). */
    fun reports(): List<ByteArray>

    /** Delivers the server's answer to the oldest report (`nux_machine_taken`). */
    fun taken(bytes: ByteArray)

    /** Outgoing server-placed mutation call asks (`nux_machine_call_ask_count` / `nux_machine_call_ask`). */
    fun callAsks(): List<NuxMachineCallAsk>

    /**
     * Arrival bytes for one outgoing server-placed call (`nux_machine_call_arrival`).
     * Throws [NuxMachineError.UnknownCall] or [NuxMachineError.NoRecord] if the call is no longer open.
     */
    fun callArrival(call: NuxMachineCallID): ByteArray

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

    /** Tracks currently persisted in the session's disk (`nux_machine_track_*`). */
    fun tracks(): List<NuxMachineTrack>

    override fun close()
}

/** Opens a [NuxMachineSession] for a verified plan and views pair. */
internal fun interface NuxMachineSessionFactory {
    fun open(plan: ByteArray, views: ByteArray): NuxMachineSession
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

/** What starts a record in a Nux Experience: a committed client event or a server copy. */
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
}

/** Structured errors raised by [NuxMachineSession] matching iOS `NuxieMachineError`. */
internal sealed class NuxMachineError(message: String) : Exception(message) {
    class Ended(message: String = "Nux machine session ended") : NuxMachineError(message)
    class UnknownCall(message: String = "Unknown Nux machine call") : NuxMachineError(message)
    class NoRecord(message: String = "No Nux machine record open") : NuxMachineError(message)
    class BytesRefused(message: String = "Nux machine refused answer bytes") : NuxMachineError(message)
    class Fault(
        message: String,
        val rows: List<ai.nuxie.sdk.runtime.NuxieMachineEffectRow> = emptyList(),
    ) : NuxMachineError(message)
}
