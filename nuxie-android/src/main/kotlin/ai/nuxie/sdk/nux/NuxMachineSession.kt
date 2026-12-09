package ai.nuxie.sdk.nux

/**
 * Pure-Kotlin seam representing one Nux machine session (`nux_machine.h`) so
 * host-side device/session logic can be unit-tested on the JVM independently of
 * the native `libnux_machine_capi.so` JNI bridge.
 */
internal interface NuxMachineSession : AutoCloseable {
    /** Events this plan's client starts on (`nux_machine_start_event`). */
    fun startEvents(): Set<String>

    /** Restores persisted device bytes before any delivery (`nux_machine_restore`). */
    fun restore(bytes: ByteArray)

    /** Returns the current durable device bytes (`nux_machine_disk`). */
    fun disk(): ByteArray

    /** Hands the person's local wall clock (`nux_machine_clock`). */
    fun setClock(clock: NuxClock)

    /** Updates device connectivity (`nux_machine_online`). */
    fun setOnline(online: Boolean, nowMillis: Long)

    /** Updates whether no other Experience page blocks the screen (`nux_machine_clear`). */
    fun setClear(clear: Boolean, nowMillis: Long)

    /** Updates whether the person is in the app (`nux_machine_presence`). */
    fun setPresence(here: Boolean, nowMillis: Long)

    /** Returns the `ask_if_current` payload to send, or `null` if none is needed. */
    fun askIfCurrent(): ByteArray?

    /** Delivers the server's answer to `ask_if_current` (`nux_machine_answer`). */
    fun answer(bytes: ByteArray, nowMillis: Long)

    /** Records that the device reached the server (`nux_machine_reached`). */
    fun reached(nowMillis: Long)

    /** Flushes unsaid device state into queued reports (`nux_machine_say`). */
    fun say(nowMillis: Long)

    /** Queued reports oldest-first (`nux_machine_report_count` / `nux_machine_report`). */
    fun reports(): List<ByteArray>

    /** Delivers the server's answer to the oldest report (`nux_machine_taken`). */
    fun taken(bytes: ByteArray, nowMillis: Long)

    /** Delivers a server copy when the device held none (`nux_machine_copy`). */
    fun copy(bytes: ByteArray, nowMillis: Long)

    /** Outgoing mutation call asks (`nux_machine_call_ask_count` / `nux_machine_call_ask`). */
    fun callAsks(): List<ByteArray>

    /** Delivers a server answer to one outgoing call ask (`nux_machine_asked`). */
    fun asked(bytes: ByteArray, nowMillis: Long)

    /** Tracks currently persisted in the session's disk (`nux_machine_track_*`). */
    fun tracks(): List<NuxMachineTrack>

    override fun close()
}
