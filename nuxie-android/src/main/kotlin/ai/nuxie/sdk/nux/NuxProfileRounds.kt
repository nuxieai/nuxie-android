package ai.nuxie.sdk.nux

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * In-memory coordinator for per-person profile `nuxAnswers` rounds, enforcing
 * all four round rules from iOS `NuxProfileRounds`:
 *
 * 1. At most one live round per person; newer rounds, leaving, person changes,
 *    or clearing retire the previous live round so late settlements hold nothing.
 * 2. Only the live round's settlement replaces held answers for that person.
 * 3. Asks wait only while their person has a live round and the ask remains the
 *    newest uncanceled ask for its session.
 * 4. Only the newest uncanceled ask may take the held answer, at most once.
 */
internal class NuxProfileRounds {
    /** One held answer for a session: plan SHA-256, answer bytes, and the ask bytes sent (if any). */
    class Held(
        val planSha256: String,
        body: ByteArray,
        sent: ByteArray?,
    ) {
        val body: ByteArray = body.copyOf()
        val sent: ByteArray? = sent?.copyOf()

        override fun equals(other: Any?): Boolean =
            this === other || (other is Held &&
                planSha256 == other.planSha256 &&
                body.contentEquals(other.body) &&
                ((sent == null && other.sent == null) || (sent != null && other.sent != null && sent.contentEquals(other.sent))))

        override fun hashCode(): Int {
            var result = planSha256.hashCode()
            result = 31 * result + body.contentHashCode()
            result = 31 * result + (sent?.contentHashCode() ?: 0)
            return result
        }
    }

    /** Numbered ask ticket for one session (`NuxDisk.Kept`). */
    @ConsistentCopyVisibility
    data class Ask internal constructor(
        val kept: NuxDisk.Kept,
        internal val id: Long,
    )

    private class Waiter(
        val kept: NuxDisk.Kept,
        val askId: Long,
        val signal: CompletableDeferred<Unit>,
    )

    private val lock = Any()
    private var madeRounds = 0L
    private var madeAsks = 0L
    private val live = mutableMapOf<Long, Long>()
    private val held = mutableMapOf<NuxDisk.Kept, Held>()
    private val newestAsk = mutableMapOf<NuxDisk.Kept, Long>()
    private val waiting = mutableMapOf<Long, Waiter>()
    private var nextWaiterId = 0L

    /** Begins a new live round for [person], retiring any prior live round and clearing held answers for them. */
    fun begin(person: Long): Long = synchronized(lock) {
        madeRounds += 1L
        live[person] = madeRounds
        held.keys.removeAll { it.person == person }
        madeRounds
    }

    /**
     * Settles [asks] with [answers] iff [asks] is still [asks.person]'s live round.
     * Drops answers whose `planSha256` disagrees with a named copy for that Experience.
     */
    fun answered(answers: List<NuxProfileAnswer>, to: NuxProfileAsks) {
        val toWake: List<CompletableDeferred<Unit>>
        synchronized(lock) {
            if (live[to.person] != to.round) return
            live.remove(to.person)
            held.keys.removeAll { it.person == to.person }
            val named = HashMap<String, NuxProfileCopy>(to.copies.size)
            for (copy in to.copies) {
                if (copy.experienceId !in named) named[copy.experienceId] = copy
            }
            for (answer in answers) {
                val copy = named[answer.experienceId]
                if (copy != null && copy.planSha256 != answer.planSha256) continue
                held[NuxDisk.Kept(person = to.person, experience = answer.experienceId, plan = answer.planSha256)] =
                    Held(planSha256 = answer.planSha256, body = answer.body, sent = copy?.body)
            }
            toWake = drainWaitersLocked { it.kept.person == to.person }
        }
        toWake.forEach { it.complete(Unit) }
    }

    /** Starts a new ask for [kept], superseding and waking any earlier waiting asks for [kept]. */
    fun ask(kept: NuxDisk.Kept): Ask {
        val ask: Ask
        val toWake: List<CompletableDeferred<Unit>>
        synchronized(lock) {
            madeAsks += 1L
            val id = madeAsks
            newestAsk[kept] = id
            ask = Ask(kept = kept, id = id)
            toWake = drainWaitersLocked { it.kept == kept && it.askId != id }
        }
        toWake.forEach { it.complete(Unit) }
        return ask
    }

    /**
     * Waits until [ask]'s person has no live round (or [ask] is superseded/retired),
     * then removes and returns the held answer iff [ask] is still the newest ask.
     */
    suspend fun take(ask: Ask): Held? {
        currentCoroutineContext().ensureActive()
        while (true) {
            val registration: Pair<Long, CompletableDeferred<Unit>>? = synchronized(lock) {
                if (live[ask.kept.person] == null || newestAsk[ask.kept] != ask.id) {
                    null
                } else {
                    nextWaiterId += 1L
                    val id = nextWaiterId
                    val signal = CompletableDeferred<Unit>()
                    waiting[id] = Waiter(ask.kept, ask.id, signal)
                    id to signal
                }
            }
            if (registration == null) break
            val (waiterId, signal) = registration
            try {
                signal.await()
            } finally {
                synchronized(lock) {
                    waiting.remove(waiterId)
                }
            }
        }
        currentCoroutineContext().ensureActive()
        return synchronized(lock) {
            if (newestAsk[ask.kept] != ask.id) null else held.remove(ask.kept)
        }
    }

    /** Person left the app: retire every live round, drop held answers and asks, wake all waiters. */
    fun leave() = clearAll()

    /** Keep only [person]'s live round, held answers, and asks; wake all others. */
    fun keepOnly(person: Long) {
        val toWake = synchronized(lock) {
            live.keys.removeAll { it != person }
            held.keys.removeAll { it.person != person }
            newestAsk.keys.removeAll { it.person != person }
            drainWaitersLocked { it.kept.person != person }
        }
        toWake.forEach { it.complete(Unit) }
    }

    /** Profiles cleared or host ended: retire and drop everything, waking all waiters. */
    fun dropAll() = clearAll()

    private fun clearAll() {
        val toWake = synchronized(lock) {
            live.clear()
            held.clear()
            newestAsk.clear()
            drainWaitersLocked { true }
        }
        toWake.forEach { it.complete(Unit) }
    }

    private fun drainWaitersLocked(predicate: (Waiter) -> Boolean): List<CompletableDeferred<Unit>> {
        val signals = mutableListOf<CompletableDeferred<Unit>>()
        val iterator = waiting.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (predicate(entry.value)) {
                signals.add(entry.value.signal)
                iterator.remove()
            }
        }
        return signals
    }

    companion object {
        /**
         * Inspects `"NUXC"` conversation header (`"NUXC"`, kind `6`, 2-byte version,
         * optional-copy presence byte `0` with exact length 8 or `1` with length > 8).
         * Returns `null` on malformed input so callers fail closed.
         */
        fun askCarriesCopy(ask: ByteArray): Boolean? {
            if (ask.size < 8) return null
            if (ask[0] != 0x4E.toByte() ||
                ask[1] != 0x55.toByte() ||
                ask[2] != 0x58.toByte() ||
                ask[3] != 0x43.toByte() ||
                ask[4] != 0x06.toByte()
            ) {
                return null
            }
            return when (ask[7].toInt() and 0xFF) {
                0 -> if (ask.size == 8) false else null
                1 -> if (ask.size > 8) true else null
                else -> null
            }
        }

        /**
         * Hand-in rule: [held] answers [asksNow] for [plan] iff the plan matches,
         * [asksNow] is non-null, and either the request sent a copy whose bytes
         * equal [asksNow] or it sent no copy and [asksNow] carries no copy.
         */
        fun answers(held: Held, plan: String, asksNow: ByteArray?): Boolean {
            if (held.planSha256 != plan || asksNow == null) return false
            val sent = held.sent
            if (sent != null) return asksNow.contentEquals(sent)
            return askCarriesCopy(asksNow) == false
        }
    }
}
