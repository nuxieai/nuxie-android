package ai.nuxie.sdk.sync

import ai.nuxie.sdk.network.StrictJsonValidator
import ai.nuxie.sdk.nux.NuxPinnedPublicKey
import ai.nuxie.sdk.nux.NuxPublication
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteException
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.AndroidSQLiteDriver
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

// MARK: - Store Errors & Batch Types

internal sealed class SyncStoreError(
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    data object Tombstoned : SyncStoreError(
        "Sync install is tombstoned (410 Gone); call resetInstall(newDistinctId) to resume",
    )

    data object InstallMismatch : SyncStoreError(
        "Sync install changed before store mutation could commit",
    )

    data object IdentityMismatch : SyncStoreError(
        "Sync identity changed before store mutation could commit",
    )

    data class PayloadTooLarge(val bytes: Int, val limit: Int) : SyncStoreError(
        "Sync item payload too large ($bytes bytes exceeds $limit byte limit)",
    )

    data class SqliteError(val detail: String, val underlying: Throwable? = null) :
        SyncStoreError("Sync store SQLite error: $detail", underlying)

    data class EncodingError(val detail: String) : SyncStoreError("Sync store encoding error: $detail")
    data class DecodingError(val detail: String) : SyncStoreError("Sync store decoding error: $detail")
    data class InvalidState(val detail: String) : SyncStoreError("Sync store invalid state: $detail")
}

internal data class PendingEdgeEvent(
    val sequence: Long,
    val event: SyncEdgeEvent,
)

internal data class SyncBatchPeek(
    val isEmpty: Boolean,
    val containsNux: Boolean,
    val containsIdentityChange: Boolean,
    val needsPreSyncEdgeDrain: Boolean,
    val targetDistinctId: String,
    val hasIdentityChangeAfterBatch: Boolean,
)

internal data class PreparedSyncBatch(
    val install: SyncInstallState,
    val state: SyncStateSnapshot,
    val items: List<SyncItem>,
    val targetDistinctId: String,
    val containsIdentityChange: Boolean,
    val containsNux: Boolean,
    val hasIdentityChangeAfterBatch: Boolean,
)

internal sealed class PrepareSyncBatchResult {
    data class Ready(val batch: PreparedSyncBatch) : PrepareSyncBatchResult()
    data object DeferredOutOfScopeNux : PrepareSyncBatchResult()
    data object NeedsPreSyncEdgeDrain : PrepareSyncBatchResult()

    val batchOrNull: PreparedSyncBatch?
        get() = (this as? Ready)?.batch
}

internal data class SyncApplyResult(
    val snapshot: SyncStateSnapshot,
    val acknowledgedEventCount: Int,
    val promotedEventCount: Int = 0,
)

internal data class GapAckResult(
    val isContiguous: Boolean,
    val updatedSnapshot: SyncStateSnapshot?,
)

internal data class FactsApplyResult(
    val snapshot: SyncStateSnapshot,
    val didUpdate: Boolean,
)

internal data class HomeUpdateResult(
    val snapshot: SyncStateSnapshot,
    val didChange: Boolean,
)

internal data class InstallResetResult(
    val install: SyncInstallState,
    val state: SyncStateSnapshot,
)

// MARK: - Unified SQLite SyncStore

/**
 * Single unified SQLite-backed store holding both the durable outbox log and cached sync state.
 *
 * Key invariants:
 * - **Single database, single transaction**: [applySyncResponseAndAcknowledge], [markTombstoned],
 *   and [resetInstall] commit outbox and cached state atomically inside `BEGIN IMMEDIATE`.
 * - **Lazy, immutable wire `n`**: Enqueued items sit in `outbox_log` ordered by `seq AUTOINCREMENT`
 *   with `wire_n = NULL`. Wire `n` is assigned monotonically only when items are first claimed for
 *   a `POST /v1/sync` batch, and once assigned is never shifted, renumbered, or rolled back.
 * - **Dual-lane without splicing**: Events carry independent `needs_edge` and `needs_sync` flags
 *   on the same chronological `outbox_log` row, so classifying `counted_events` or falling back
 *   from `/v1/events` `404` updates flags in place while preserving capture order.
 * - **Synchronous frame-0 reads**: [snapshotSync] and [installStateSync] read `@Volatile` snapshots
 *   hydrated at construction and updated atomically after every committed transaction.
 */
internal class SyncStore(
    private val databaseFile: File? = null,
    initialDistinctId: String? = null,
    installId: UUID? = null,
    maxItemBytes: Int = DEFAULT_MAX_ITEM_BYTES,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val publicationTrustRoots: List<NuxPinnedPublicKey> = emptyList(),
    private val defaultPublicationEnvironment: String = "live",
) {
    val maxItemBytes: Int = maxOf(1, maxItemBytes)

    private val trustRootFingerprint: String = computeTrustRootFingerprint(publicationTrustRoots)

    private val writerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "nuxie-sync-store").apply { isDaemon = true }
    }
    private val writerDispatcher = writerExecutor.asCoroutineDispatcher()

    private var connection: SQLiteConnection? = null
    private var closed: Boolean = false

    @Volatile
    private var cachedInstall: SyncInstallState

    @Volatile
    private var cachedState: SyncStateSnapshot

    private data class PendingHydrationReverify(
        val initialInstallId: UUID,
        val rawState: SyncStateSnapshot,
        val preverifiedHeadEntries: List<SyncPublishedExperience> = emptyList(),
        val preverifiedHeadPublications: List<NuxPublication> = emptyList(),
        val verifiedPrefixCount: Int = 0,
        val headHadDroppedEntries: Boolean = false,
    )

    private val hydrationListenerLock = Any()
    private var hydrationReverifyListener: ((SyncStateSnapshot) -> Unit)? = null
    private var completedReverifySnapshot: SyncStateSnapshot? = null
    private val reverifyCompletion = CompletableDeferred<Unit>()
    private val reverifyWasFullWithheld: Boolean
    @Volatile
    private var reverifyThread: Thread? = null

    internal val hasCachedPublishedOnHydration: Boolean

    @Volatile
    internal var hasPendingHydrationReverify: Boolean = false
        private set

    private var storeCommitVersion: ULong = 0uL
    private var catalogCommitVersion: ULong = 0uL
    private var nextAnswersSyncSequence: ULong = 0uL
    private var answersResetEpoch: ULong = 0uL
    private var answersUpdatedAtTaken: Long = 0L

    /**
     * Session-scoped sticky fallback flag switched atomically inside [promoteAllEdgeEventsToSync]
     * so concurrent [enqueueTrackedEvent] calls can never slip an Edge-only row in after promotion.
     */
    private var singleLaneFallbackActive: Boolean = false

    /**
     * In-memory-only map of `outbox_log.seq -> (distinctId, proof)` for pending `identify` items.
     * Proofs are NEVER persisted to SQLite (`outbox_log.sync_payload_json` strips `proof` before writing).
     * Confined to [writerExecutor].
     */
    private val pendingIdentifyProofs = HashMap<Long, Pair<String, String>>()

    init {
        val hydrated = try {
            writerExecutor.submit<Triple<SyncInstallState, SyncStateSnapshot, PendingHydrationReverify?>> {
                openAndHydrateLocked(initialDistinctId = initialDistinctId, installId = installId)
            }.get()
        } catch (error: ExecutionException) {
            writerExecutor.shutdownNow()
            throw unwrapError(error.cause ?: error)
        } catch (error: Throwable) {
            writerExecutor.shutdownNow()
            throw unwrapError(error)
        }
        cachedInstall = hydrated.first
        cachedState = hydrated.second.apply {
            recordsFromDiskHydration = true
        }
        hasCachedPublishedOnHydration = hydrated.second.published?.hasUsableCatalog == true
        val pendingReverify = hydrated.third
        hasPendingHydrationReverify = pendingReverify != null
        reverifyWasFullWithheld = pendingReverify != null && pendingReverify.verifiedPrefixCount == 0
        if (pendingReverify == null) {
            reverifyCompletion.complete(Unit)
        } else {
            // Run CPU-bound Ed25519 signature verification OFF the single FIFO SQLite writer
            // so startup event persistence (`enqueueTrackedEvent` / `Nuxie.trigger()`) never
            // blocks behind catalog tail verification, then commit only the tiny guarded merge
            // back onto `writerExecutor`.
            val worker = Thread(
                {
                    try {
                        val verified = verifyHydratedPublishedOffWriter(pendingReverify)
                        if (closed || writerExecutor.isShutdown) {
                            hasPendingHydrationReverify = false
                            reverifyCompletion.complete(Unit)
                            return@Thread
                        }
                        runCatching {
                            writerExecutor.submit {
                                try {
                                    if (!closed) {
                                        commitHydratedPublishedLocked(pendingReverify, verified)
                                    }
                                } finally {
                                    hasPendingHydrationReverify = false
                                    reverifyCompletion.complete(Unit)
                                }
                            }
                        }.onFailure {
                            hasPendingHydrationReverify = false
                            reverifyCompletion.complete(Unit)
                        }
                    } catch (_: Throwable) {
                        hasPendingHydrationReverify = false
                        reverifyCompletion.complete(Unit)
                    }
                },
                "nuxie-sync-reverify",
            )
            worker.isDaemon = true
            reverifyThread = worker
            worker.start()
        }
    }

    internal fun setHydrationReverifyListener(listener: ((SyncStateSnapshot) -> Unit)?) {
        val alreadyCompleted: SyncStateSnapshot? = synchronized(hydrationListenerLock) {
            hydrationReverifyListener = listener
            if (listener != null) {
                completedReverifySnapshot.also { completedReverifySnapshot = null }
            } else {
                null
            }
        }
        if (listener != null && alreadyCompleted != null) {
            listener(alreadyCompleted)
        }
    }

    // MARK: - Synchronous Frame-0 Reads

    /** Lock-free read of the latest committed [SyncStateSnapshot] for frame-0 hydration. */
    fun snapshotSync(): SyncStateSnapshot = cachedState

    /** Lock-free read of the latest committed [SyncInstallState] for frame-0 hydration. */
    fun installStateSync(): SyncInstallState = cachedInstall

    /** Lock-free read of the durable `410 Gone` tombstone latch. */
    fun isGoneSync(): Boolean = cachedInstall.isTombstoned

    // MARK: - Lifecycle

    suspend fun close() {
        try {
            withContext(NonCancellable + writerDispatcher) {
                closeLocked()
            }
        } finally {
            writerDispatcher.close()
            writerExecutor.shutdown()
        }
    }

    fun closeSync() {
        try {
            if (!writerExecutor.isShutdown) {
                runCatching { writerExecutor.submit { closeLocked() }.get() }
            }
        } finally {
            runCatching { writerDispatcher.close() }
            writerExecutor.shutdown()
        }
    }

    private fun closeLocked() {
        if (closed) return
        closed = true
        pendingIdentifyProofs.clear()
        hasPendingHydrationReverify = false
        reverifyCompletion.complete(Unit)
        runCatching { reverifyThread?.interrupt() }
        reverifyThread = null
        runCatching { connection?.close() }
        connection = null
    }

    // MARK: - Queries

    suspend fun installState(): SyncInstallState = onWriter { cachedInstall }

    suspend fun snapshot(): SyncStateSnapshot {
        if (reverifyWasFullWithheld && !reverifyCompletion.isCompleted) {
            reverifyCompletion.await()
        }
        return onWriter { cachedState }
    }

    suspend fun isTombstoned(): Boolean = onWriter { cachedInstall.isTombstoned }

    suspend fun isGone(): Boolean = isTombstoned()

    suspend fun isSingleLaneFallbackActive(): Boolean = onWriter { singleLaneFallbackActive }

    suspend fun pendingSyncItemCount(): Int = onWriter { db ->
        db.queryLong("SELECT COUNT(*) FROM outbox_log WHERE needs_sync = 1;").toInt()
    }

    suspend fun pendingEdgeEventCount(): Int = onWriter { db ->
        db.queryLong("SELECT COUNT(*) FROM outbox_log WHERE needs_edge = 1;").toInt()
    }

    suspend fun hasUnclassifiedEdgeEvents(): Boolean = onWriter { db ->
        db.queryExists("SELECT 1 FROM outbox_log WHERE needs_edge = 1 AND classified = 0 LIMIT 1;")
    }

    suspend fun hasPendingIdentityMutation(): Boolean = onWriter { db ->
        db.queryExists(
            "SELECT 1 FROM outbox_log WHERE needs_sync = 1 AND kind IN ('identify', 'reset') LIMIT 1;",
        )
    }

    suspend fun pendingEdgeEvents(
        limit: Int = 500,
        maxBytes: Int = 1_900_000,
    ): List<PendingEdgeEvent> = onWriter { db ->
        val rawRows = db.prepare(
            """
            SELECT seq,
                   COALESCE(length(edge_payload_json), 0),
                   CASE WHEN length(edge_payload_json) <= $BLOB_INLINE_THRESHOLD_BYTES THEN edge_payload_json ELSE NULL END
            FROM outbox_log
            WHERE needs_edge = 1
            ORDER BY seq ASC
            LIMIT ?;
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindLong(1, maxOf(1, limit).toLong())
            val list = ArrayList<Triple<Long, Int, ByteArray?>>()
            while (stmt.step()) {
                val seq = stmt.getLong(0)
                val length = stmt.getLong(1).toInt()
                val inlineBlob = if (stmt.isNull(2)) null else stmt.getBlob(2)
                list.add(Triple(seq, length, inlineBlob))
            }
            list
        }

        val events = ArrayList<PendingEdgeEvent>(rawRows.size)
        var totalBytes = 0
        for ((seq, length, inlineBlob) in rawRows) {
            if (events.isNotEmpty() && maxBytes > 0 && totalBytes + length + 2 > maxBytes) {
                break
            }
            val blob = inlineBlob
                ?: readBlobChunked(db, table = "outbox_log", column = "edge_payload_json", keyColumn = "seq", keyValue = seq)
                ?: ByteArray(0)
            val event = decodeJson(blob, SyncEdgeEvent::fromJson)
            events.add(PendingEdgeEvent(sequence = seq, event = event))
            totalBytes += blob.size + 2
        }
        events
    }

    // MARK: - Enqueueing

    suspend fun enqueueSyncItem(
        payload: SyncItemPayload,
        expectedInstallId: UUID? = null,
        expectedDistinctIds: List<String>? = null,
        maxBytes: Int? = null,
    ): Long {
        validateSyncPayloadInput(payload)
        val inMemoryIdentifyProof: Pair<String, String>? = if (payload is SyncItemPayload.Identify) {
            payload.proof?.trim()?.takeIf { it.isNotEmpty() }?.let { payload.id to it }
        } else {
            null
        }
        val persistedPayload = stripInMemoryProof(payload)
        return onWriter { db ->
            val (seq, updatedInstall) = db.immediateTransaction {
                assertActiveLocked(expectedInstallId = expectedInstallId, expectedDistinctIds = expectedDistinctIds)
                // Validate size with wire payload (including any in-memory proof) while writing only the proof-free payload to SQLite.
                encodeCheckedSyncPayload(payload, maxBytes = maxBytes)
                val data = encodeCheckedSyncPayload(persistedPayload, maxBytes = maxBytes)
                val insertedSeq = insertOutboxRowLocked(
                    db = db,
                    kind = persistedPayload.kindName,
                    needsSync = true,
                    needsEdge = false,
                    eventId = null,
                    eventName = null,
                    distinctId = null,
                    atEpoch = null,
                    syncPayloadJson = data,
                    edgePayloadJson = null,
                    edgeSent = false,
                    propertiesAlreadySynced = false,
                    classified = true,
                )
                val nextInstall = persistedPayload.identityTarget?.let { target ->
                    updateCurrentDistinctIdLocked(db = db, distinctId = target)
                }
                insertedSeq to nextInstall
            }
            if (inMemoryIdentifyProof != null) {
                pendingIdentifyProofs[seq] = inMemoryIdentifyProof
            }
            if (updatedInstall != null) {
                cachedInstall = updatedInstall
            }
            seq
        }
    }

    /**
     * Updates or clears the in-memory-only proof attached to any pending `identify` outbox rows
     * targeting [distinctId], without persisting proof material to SQLite.
     */
    suspend fun updatePendingIdentifyProof(distinctId: String, proof: String?) {
        val normalized = proof?.trim()?.takeIf { it.isNotEmpty() }
        onWriter { db ->
            if (cachedInstall.isTombstoned) {
                pendingIdentifyProofs.clear()
                return@onWriter
            }
            if (normalized == null) {
                pendingIdentifyProofs.entries.removeAll { (_, pair) -> pair.first == distinctId }
                return@onWriter
            }
            val matchingSeqs = db.prepare(
                "SELECT seq, sync_payload_json FROM outbox_log WHERE needs_sync = 1 AND kind = 'identify';",
            ).use { stmt ->
                val list = ArrayList<Long>()
                while (stmt.step()) {
                    val seq = stmt.getLong(0)
                    val blob = if (stmt.isNull(1)) null else stmt.getBlob(1)
                    val target = blob?.let {
                        runCatching { decodeJson(it, SyncItemPayload::fromJson).identityTarget }.getOrNull()
                    }
                    if (target == distinctId) {
                        list.add(seq)
                    }
                }
                list
            }
            for (seq in matchingSeqs) {
                pendingIdentifyProofs[seq] = distinctId to normalized
            }
        }
    }

    /**
     * Atomically deduplicates and enqueues a Nux report (`word`, `start`, `opened`, `saved`,
     * `note`, `send`, `ending`) keyed by `(sessionId, experience, plan, reportNumber)`.
     */
    suspend fun enqueueNuxReport(
        sessionId: String,
        experience: String,
        plan: String,
        reportNumber: ULong,
        kind: SyncNuxSaidKind,
        saidExperience: String?,
        saidPlan: String?,
        said: ByteArray,
        expectedInstallId: UUID? = null,
        expectedDistinctIds: List<String>? = null,
        maxBytes: Int? = null,
    ): EnqueuedNuxReport {
        validateNuxReportInput(
            sessionId = sessionId,
            experience = experience,
            plan = plan,
            kind = kind,
            saidExperience = saidExperience,
            saidPlan = saidPlan,
            said = said,
        )
        return onWriter { db ->
            db.immediateTransaction {
                assertActiveLocked(expectedInstallId = expectedInstallId, expectedDistinctIds = expectedDistinctIds)
                val reportNumBits = reportNumber.toLong()

                val existingSeq: Long? = db.prepare(
                    """
                    SELECT outbox_seq FROM nux_report_dedup
                    WHERE session_id = ? AND experience = ? AND plan = ? AND report_number = ?;
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.bindText(1, sessionId)
                    stmt.bindText(2, experience)
                    stmt.bindText(3, plan)
                    stmt.bindLong(4, reportNumBits)
                    if (stmt.step()) stmt.getLong(0) else null
                }
                if (existingSeq != null) {
                    val stillPending = isOutboxRowPendingSyncLocked(db, existingSeq)
                    return@immediateTransaction EnqueuedNuxReport(
                        outboxSequence = existingSeq,
                        didInsert = false,
                        isPending = stillPending,
                    )
                }

                val payload = SyncItemPayload.Nux(
                    kind = kind,
                    experience = saidExperience,
                    plan = saidPlan,
                    said = said.copyOf(),
                )
                val data = encodeCheckedSyncPayload(payload, maxBytes = maxBytes)
                val seq = insertOutboxRowLocked(
                    db = db,
                    kind = payload.kindName,
                    needsSync = true,
                    needsEdge = false,
                    eventId = null,
                    eventName = null,
                    distinctId = null,
                    atEpoch = null,
                    syncPayloadJson = data,
                    edgePayloadJson = null,
                    edgeSent = false,
                    propertiesAlreadySynced = false,
                    classified = true,
                )

                db.prepare(
                    """
                    INSERT INTO nux_report_dedup (session_id, experience, plan, report_number, outbox_seq)
                    VALUES (?, ?, ?, ?, ?);
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.bindText(1, sessionId)
                    stmt.bindText(2, experience)
                    stmt.bindText(3, plan)
                    stmt.bindLong(4, reportNumBits)
                    stmt.bindLong(5, seq)
                    stmt.step()
                }
                EnqueuedNuxReport(outboxSequence = seq, didInsert = true, isPending = true)
            }
        }
    }

    suspend fun areNuxReportsTaken(
        sessionId: String,
        experience: String,
        plan: String,
        through: ULong,
        expectAnySyncItem: Boolean,
        expectedInstallId: UUID,
    ): Boolean = onWriter { db ->
        if (cachedInstall.isTombstoned || cachedInstall.installId != expectedInstallId) {
            return@onWriter false
        }
        val matchedSeqs = db.prepare(
            """
            SELECT outbox_seq, report_number
            FROM nux_report_dedup
            WHERE session_id = ? AND experience = ? AND plan = ?;
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, sessionId)
            stmt.bindText(2, experience)
            stmt.bindText(3, plan)
            val seqs = ArrayList<Long>()
            while (stmt.step()) {
                val seq = stmt.getLong(0)
                val num = stmt.getLong(1).toULong()
                if (num <= through) {
                    seqs.add(seq)
                }
            }
            seqs
        }
        if (expectAnySyncItem && matchedSeqs.isEmpty()) {
            return@onWriter false
        }
        for (seq in matchedSeqs) {
            if (isOutboxRowPendingSyncLocked(db, seq)) {
                return@onWriter false
            }
        }
        true
    }

    suspend fun pruneNuxReportDedup(
        sessionId: String,
        experience: String,
        plan: String,
        through: ULong,
        expectedInstallId: UUID,
    ) = onWriter { db ->
        if (cachedInstall.isTombstoned || cachedInstall.installId != expectedInstallId) {
            return@onWriter
        }
        db.immediateTransaction {
            val toDelete = db.prepare(
                """
                SELECT report_number FROM nux_report_dedup
                WHERE session_id = ? AND experience = ? AND plan = ?;
                """.trimIndent(),
            ).use { stmt ->
                stmt.bindText(1, sessionId)
                stmt.bindText(2, experience)
                stmt.bindText(3, plan)
                val list = ArrayList<Long>()
                while (stmt.step()) {
                    val raw = stmt.getLong(0)
                    if (raw.toULong() <= through) {
                        list.add(raw)
                    }
                }
                list
            }
            if (toDelete.isEmpty()) return@immediateTransaction

            db.prepare(
                """
                DELETE FROM nux_report_dedup
                WHERE session_id = ? AND experience = ? AND plan = ? AND report_number = ?;
                """.trimIndent(),
            ).use { stmt ->
                for (raw in toDelete) {
                    stmt.reset()
                    stmt.clearBindings()
                    stmt.bindText(1, sessionId)
                    stmt.bindText(2, experience)
                    stmt.bindText(3, plan)
                    stmt.bindLong(4, raw)
                    stmt.step()
                }
            }
        }
    }

    /**
     * Enqueues a tracked event using either dual-lane routing (`/v1/events` + `counted_events`
     * & `$set`/`$set_once` on `/v1/sync`) or single-lane fallback (`/v1/sync` with `edge_sent: false`).
     */
    suspend fun enqueueTrackedEvent(
        id: String,
        name: String,
        atMillis: Long,
        properties: JsonObject = JsonObject(emptyMap()),
        value: Double? = null,
        entityId: String? = null,
        expectedInstallId: UUID? = null,
        expectedDistinctIds: List<String>? = null,
        singleLaneFallback: Boolean = false,
        maxBytes: Int? = null,
    ): Long {
        validateEdgeEventId(id)
        validateWireText(name, "event name")
        if (value != null && !value.isFinite()) {
            throw SyncStoreError.InvalidState("Event value must be finite")
        }
        if (entityId != null) {
            validateEdgeEntityId(entityId)
        }
        validateEventPropertiesStrict(properties)
        return onWriter { db ->
            val useSingleLane = singleLaneFallback || singleLaneFallbackActive
            db.immediateTransaction {
                assertActiveLocked(expectedInstallId = expectedInstallId, expectedDistinctIds = expectedDistinctIds)
                enqueueTrackedEventLocked(
                    db = db,
                    id = id,
                    name = name,
                    atMillis = atMillis,
                    properties = properties,
                    value = value,
                    entityId = entityId,
                    useSingleLane = useSingleLane,
                    maxBytes = maxBytes,
                )
            }
        }
    }

    /**
     * Atomically deduplicates a Nux track by [trackId] across outbox drains and single-lane fallback,
     * enqueuing it on first capture only. Returns `true` when first captured, `false` when already seen.
     */
    suspend fun enqueueNuxTrackedEvent(
        trackId: String,
        name: String,
        atMillis: Long,
        properties: JsonObject = JsonObject(emptyMap()),
        expectedInstallId: UUID? = null,
        expectedDistinctIds: List<String>? = null,
        singleLaneFallback: Boolean = false,
        maxBytes: Int? = null,
    ): Boolean {
        validateEdgeEventId(trackId)
        validateWireText(name, "event name")
        validateEventPropertiesStrict(properties)
        return onWriter { db ->
            val useSingleLane = singleLaneFallback || singleLaneFallbackActive
            db.immediateTransaction {
                assertActiveLocked(expectedInstallId = expectedInstallId, expectedDistinctIds = expectedDistinctIds)
                db.prepare("INSERT OR IGNORE INTO nux_captured_tracks (track_id) VALUES (?);").use { stmt ->
                    stmt.bindText(1, trackId)
                    stmt.step()
                }
                if (db.queryLong("SELECT changes();") <= 0L) {
                    return@immediateTransaction false
                }
                enqueueTrackedEventLocked(
                    db = db,
                    id = trackId,
                    name = name,
                    atMillis = atMillis,
                    properties = properties,
                    value = null,
                    entityId = null,
                    useSingleLane = useSingleLane,
                    maxBytes = maxBytes,
                )
                true
            }
        }
    }

    private fun enqueueTrackedEventLocked(
        db: SQLiteConnection,
        id: String,
        name: String,
        atMillis: Long,
        properties: JsonObject,
        value: Double?,
        entityId: String?,
        useSingleLane: Boolean,
        maxBytes: Int?,
    ): Long {
        if (useSingleLane) {
            val mergedProps = mergeFallbackMetadata(properties, value = value, entityId = entityId)
            val payload = SyncItemPayload.Event(
                name = name,
                atMillis = atMillis,
                properties = mergedProps,
                edgeSent = false,
            )
            val data = encodeCheckedSyncPayload(payload, maxBytes = maxBytes)
            return insertOutboxRowLocked(
                db = db,
                kind = payload.kindName,
                needsSync = true,
                needsEdge = false,
                eventId = null,
                eventName = name,
                distinctId = cachedInstall.currentDistinctId,
                atEpoch = atMillis.toDouble() / 1_000.0,
                syncPayloadJson = data,
                edgePayloadJson = null,
                edgeSent = false,
                propertiesAlreadySynced = false,
                classified = true,
            )
        }

        val (setProps, setOnceProps) = extractPropertyMutations(properties)
        val hasPropertyMutations = setProps.isNotEmpty() || setOnceProps.isNotEmpty()
        val edgeEvent = SyncEdgeEvent(
            id = id,
            event = name,
            distinctId = cachedInstall.currentDistinctId,
            atMillis = atMillis,
            properties = properties,
            value = value,
            entityId = entityId,
        )
        val edgeData = encodeCheckedEdgeEvent(edgeEvent, maxBytes = maxBytes)

        // Emit `$set`/`$set_once` as a sync item first so property mutations reach `/v1/sync`
        // even for plain events that only go to `/v1/events`.
        if (hasPropertyMutations) {
            val setPayload = SyncItemPayload.SetProperties(set = setProps, setOnce = setOnceProps)
            val setData = encodeCheckedSyncPayload(setPayload, maxBytes = maxBytes)
            insertOutboxRowLocked(
                db = db,
                kind = setPayload.kindName,
                needsSync = true,
                needsEdge = false,
                eventId = null,
                eventName = null,
                distinctId = null,
                atEpoch = null,
                syncPayloadJson = setData,
                edgePayloadJson = null,
                edgeSent = false,
                propertiesAlreadySynced = false,
                classified = true,
            )
        }

        val hasPublished = cachedState.published != null
        val isCounted = hasPublished && name in cachedState.countedEvents
        return insertOutboxRowLocked(
            db = db,
            kind = "event",
            needsSync = isCounted,
            needsEdge = true,
            eventId = id,
            eventName = name,
            distinctId = cachedInstall.currentDistinctId,
            atEpoch = atMillis.toDouble() / 1_000.0,
            syncPayloadJson = null,
            edgePayloadJson = edgeData,
            edgeSent = isCounted,
            propertiesAlreadySynced = hasPropertyMutations,
            classified = hasPublished,
        )
    }

    // MARK: - Sync Batch Inspection & Preparation (Lazy Immutable `wire_n`)

    /**
     * Inspects the next sync batch WITHOUT assigning `wire_n`, allowing the coordinator to
     * drain Edge events or defer an out-of-scope foreground Nux report cleanly before committing.
     */
    suspend fun peekNextSyncBatch(
        limit: Int,
        requireEmptyEdgeBeforeDrainSensitive: Boolean,
    ): SyncBatchPeek = onWriter { db ->
        val rows = selectCandidateSyncRowsLocked(db, limit = maxOf(1, limit))
        val batchRows = sliceAtIdentityBoundary(rows)
        val baseDistinctId = cachedState.distinctId ?: cachedInstall.initialDistinctId

        val first = batchRows.firstOrNull()
            ?: return@onWriter SyncBatchPeek(
                isEmpty = true,
                containsNux = false,
                containsIdentityChange = false,
                needsPreSyncEdgeDrain = false,
                targetDistinctId = baseDistinctId,
                hasIdentityChangeAfterBatch = false,
            )

        val containsIdentity = first.kind == "identify" || first.kind == "reset"
        val targetDistinctId = if (containsIdentity && first.hasSyncPayload) {
            val bytes = readRowPayloadLocked(db, first)
            bytes?.let { decodeJson(it, SyncItemPayload::fromJson).identityTarget } ?: baseDistinctId
        } else {
            baseDistinctId
        }

        val containsNux = batchRows.any { SyncNuxSaidKind.fromWireName(it.kind) != null }
        val needsEdgeDrain = if (requireEmptyEdgeBeforeDrainSensitive) {
            val hasDrainSensitive = containsIdentity || batchRows.any { it.kind == "event" && it.edgeSent }
            if (hasDrainSensitive) {
                db.queryExists("SELECT 1 FROM outbox_log WHERE needs_edge = 1 LIMIT 1;")
            } else {
                false
            }
        } else {
            false
        }

        val hasIdentityAfter = hasPendingIdentityMutationOutsideLocked(
            db = db,
            excludingSeqs = batchRows.mapTo(HashSet()) { it.seq },
        )

        SyncBatchPeek(
            isEmpty = false,
            containsNux = containsNux,
            containsIdentityChange = containsIdentity,
            needsPreSyncEdgeDrain = needsEdgeDrain,
            targetDistinctId = targetDistinctId,
            hasIdentityChangeAfterBatch = hasIdentityAfter,
        )
    }

    /**
     * Atomically selects the next single-identity batch of `needs_sync = 1` items (stopping at
     * any identity boundary and honoring [limit] and [maxBytes]).
     *
     * Checks both pre-sync Edge drain sensitivity and foreground Nux out-of-scope deferral
     * inside the same transaction BEFORE assigning any `wire_n`.
     */
    suspend fun prepareSyncBatch(
        limit: Int,
        maxBytes: Int,
        scopedHave: HeldCopies? = null,
        deferForegroundNuxIfOutOfScope: Boolean = false,
        requireEmptyEdgeBeforeDrainSensitive: Boolean = false,
    ): PrepareSyncBatchResult = onWriter { db ->
        val (result, updatedInstall) = db.immediateTransaction {
            assertActiveLocked(expectedInstallId = null, expectedDistinctIds = null)

            val rows = selectCandidateSyncRowsLocked(db, limit = maxOf(1, limit))
            val boundaryRows = sliceAtIdentityBoundary(rows)

            var selectedRows = ArrayList<RawOutboxRow>(boundaryRows.size)
            var payloads = ArrayList<SyncItemPayload>(boundaryRows.size)
            var totalBytes = 0

            for (row in boundaryRows) {
                // Check byte budget using SQLite length metadata BEFORE loading large BLOBs into heap.
                if (selectedRows.isNotEmpty() && maxBytes > 0 && totalBytes + row.payloadBytes + 2 > maxBytes) {
                    break
                }
                val payload = attachInMemoryProofLocked(row.seq, resolveSyncPayloadLocked(db, row))
                val probeN = row.wireN ?: cachedInstall.nextSequenceNumber
                val encodedSize = SyncJsonCodec.encodeToBytes(SyncItem(n = probeN, payload = payload).toJsonObject()).size
                if (selectedRows.isNotEmpty() && maxBytes > 0 && totalBytes + encodedSize + 2 > maxBytes) {
                    break
                }
                selectedRows.add(row)
                payloads.add(payload)
                totalBytes += encodedSize + 2
            }

            val baseDistinctId = cachedState.distinctId ?: cachedInstall.initialDistinctId
            val containsIdentity = payloads.firstOrNull()?.isIdentityMutation == true
            val targetDistinctId = payloads.firstOrNull()?.identityTarget ?: baseDistinctId
            var containsNux = payloads.any { it.isNuxReport }
            val hasIdentityAfter = hasPendingIdentityMutationOutsideLocked(
                db = db,
                excludingSeqs = selectedRows.mapTo(HashSet()) { it.seq },
            )

            // 1. Atomically check Edge drain requirement BEFORE assigning any `wire_n`, so a
            //    counted event or identity mutation enqueued while `haveProvider()` was awaited
            //    never freezes `edge_sent: true` without first draining Edge.
            if (requireEmptyEdgeBeforeDrainSensitive && !singleLaneFallbackActive) {
                val hasDrainSensitive = containsIdentity || selectedRows.any { it.kind == "event" && it.edgeSent }
                if (hasDrainSensitive && db.queryExists("SELECT 1 FROM outbox_log WHERE needs_edge = 1 LIMIT 1;")) {
                    return@immediateTransaction PrepareSyncBatchResult.NeedsPreSyncEdgeDrain to cachedInstall
                }
            }

            // 2. Atomically check foreground Nux deferral BEFORE assigning any `wire_n`, so a Nux
            //    report enqueued while `haveProvider()` was awaited can never slip past deferral.
            //    If the batch begins with an identity mutation (e.g. `identify(B)` + B-scoped Nux
            //    report), send the leading non-Nux prefix (including `identify(B)`) so identity
            //    switches and stateful actions never stall waiting on held copies to catch up.
            if (deferForegroundNuxIfOutOfScope && containsNux && !hasIdentityAfter) {
                val inScope = scopedHave?.matches(
                    installId = cachedInstall.installId,
                    distinctId = targetDistinctId,
                ) ?: true
                if (!inScope) {
                    val firstNuxIndex = payloads.indexOfFirst { it.isNuxReport }
                    if (firstNuxIndex > 0 && containsIdentity) {
                        selectedRows = ArrayList(selectedRows.subList(0, firstNuxIndex))
                        payloads = ArrayList(payloads.subList(0, firstNuxIndex))
                        containsNux = false
                    } else {
                        return@immediateTransaction PrepareSyncBatchResult.DeferredOutOfScopeNux to cachedInstall
                    }
                }
            }

            var nextN = cachedInstall.nextSequenceNumber
            val items = ArrayList<SyncItem>(selectedRows.size)

            db.prepare("UPDATE outbox_log SET wire_n = ?, sync_payload_json = ? WHERE seq = ?;").use { assignStmt ->
                for (i in selectedRows.indices) {
                    val row = selectedRows[i]
                    val payload = payloads[i]
                    val n = if (row.wireN != null) {
                        row.wireN
                    } else {
                        val assigned = nextN
                        nextN += 1L
                        val frozenData = SyncJsonCodec.encodeToBytes(stripInMemoryProof(payload).toJsonObject())
                        assignStmt.reset()
                        assignStmt.clearBindings()
                        assignStmt.bindLong(1, assigned)
                        assignStmt.bindBlob(2, frozenData)
                        assignStmt.bindLong(3, row.seq)
                        assignStmt.step()
                        assigned
                    }
                    items.add(SyncItem(n = n, payload = payload))
                }
            }

            val nextInstall = if (nextN != cachedInstall.nextSequenceNumber) {
                db.prepare("UPDATE install_meta SET next_n = ? WHERE id = 1;").use { stmt ->
                    stmt.bindLong(1, nextN)
                    stmt.step()
                }
                cachedInstall.copy(nextSequenceNumber = nextN)
            } else {
                cachedInstall
            }

            val batch = PreparedSyncBatch(
                install = nextInstall,
                state = cachedState,
                items = items,
                targetDistinctId = targetDistinctId,
                containsIdentityChange = containsIdentity,
                containsNux = containsNux,
                hasIdentityChangeAfterBatch = hasIdentityAfter,
            )
            PrepareSyncBatchResult.Ready(batch) to nextInstall
        }
        cachedInstall = updatedInstall
        result
    }

    // MARK: - Atomic Response Commit, Acknowledgement, & Fallback Promotion

    /**
     * Atomically commits a `POST /v1/sync` response to cached state AND acknowledges all
     * `outbox_log` rows with `wire_n <= response.taken` in a single SQLite transaction.
     */
    suspend fun applySyncResponseAndAcknowledge(
        response: SyncResponse,
        installId: UUID,
        sentHave: List<HeldCopy>,
        omittedHave: Boolean,
        sentPublishedTag: String?,
        wasOpen: Boolean,
        isEmptyBootstrapOnly: Boolean = false,
    ): SyncApplyResult = onWriter { db ->
        assertActiveLocked(expectedInstallId = installId, expectedDistinctIds = null)
        val verifiedPublished = response.published?.let {
            filterVerifiedPublished(it, defaultPublicationEnvironment, publicationTrustRoots)
        }
        val committed = db.immediateTransaction {
            assertActiveLocked(expectedInstallId = installId, expectedDistinctIds = null)

            // 1. Count and acknowledge sync items <= response.taken and delete rows needing neither lane.
            val ackedEventCount = db.prepare(
                "SELECT COUNT(*) FROM outbox_log WHERE needs_sync = 1 AND kind = 'event' AND wire_n IS NOT NULL AND wire_n <= ?;",
            ).use { stmt ->
                stmt.bindLong(1, response.taken)
                check(stmt.step())
                stmt.getLong(0).toInt()
            }

            db.prepare("UPDATE outbox_log SET needs_sync = 0 WHERE wire_n IS NOT NULL AND wire_n <= ?;").use { stmt ->
                stmt.bindLong(1, response.taken)
                stmt.step()
            }
            db.execute("DELETE FROM outbox_log WHERE needs_sync = 0 AND needs_edge = 0;")

            val updatedLastTaken = maxOf(cachedInstall.lastTaken, response.taken)
            val updatedNextN = maxOf(cachedInstall.nextSequenceNumber, updatedLastTaken + 1L)
            val hasPendingIdentity = db.queryExists(
                "SELECT 1 FROM outbox_log WHERE needs_sync = 1 AND kind IN ('identify', 'reset') LIMIT 1;",
            )
            val updatedCurrentDistinctId = if (!hasPendingIdentity && response.id.isNotEmpty()) {
                response.id
            } else {
                cachedInstall.currentDistinctId
            }

            // 2. Build next SyncStateSnapshot.
            val previousDistinct = cachedState.distinctId ?: cachedInstall.initialDistinctId
            val identityChanged = previousDistinct != response.id

            val nextServerNow: Long
            val nextServerNowLocalAt: Long?
            val existingServerNow = cachedState.lastServerNowMillis
            if (existingServerNow == null || response.nowMillis >= existingServerNow) {
                nextServerNow = response.nowMillis
                nextServerNowLocalAt = nowMillis()
            } else {
                nextServerNow = existingServerNow
                nextServerNowLocalAt = cachedState.lastServerNowLocalAtMillis
            }

            val nextRecords = when {
                response.records != null -> response.records
                identityChanged -> emptyList()
                else -> cachedState.records
            }

            var updatedAnswersSeq = nextAnswersSyncSequence
            var nextAnswers = cachedState.answers
            var nextAnswersHave = cachedState.answersHave
            var nextAnswersOmittedHave = cachedState.answersOmittedHave
            var nextAnswersPublishedTag = cachedState.answersPublishedTag
            var nextAnswersWereOpen = cachedState.answersWereOpen
            var nextAnswersSyncSeq = cachedState.answersSyncSequence

            if (response.answers != null) {
                nextAnswers = response.answers
                nextAnswersOmittedHave = omittedHave
                if (omittedHave) {
                    nextAnswersHave = emptyMap()
                    nextAnswersPublishedTag = null
                    nextAnswersWereOpen = false
                    nextAnswersSyncSeq = 0uL
                } else {
                    val haveMap = LinkedHashMap<String, HeldCopy>(sentHave.size)
                    for (copy in sentHave) {
                        if (copy.experience !in haveMap) {
                            haveMap[copy.experience] = copy
                        }
                    }
                    nextAnswersHave = haveMap
                    nextAnswersPublishedTag = if (verifiedPublished != null) {
                        if (verifiedPublished.hasDroppedEntries) null else verifiedPublished.tag
                    } else {
                        sentPublishedTag
                    }
                    nextAnswersWereOpen = wasOpen
                    updatedAnswersSeq += 1uL
                    nextAnswersSyncSeq = updatedAnswersSeq
                }
            } else if (identityChanged) {
                nextAnswers = emptyMap()
                nextAnswersHave = emptyMap()
                nextAnswersOmittedHave = false
                nextAnswersPublishedTag = null
                nextAnswersWereOpen = false
                nextAnswersSyncSeq = 0uL
            } else if (omittedHave) {
                // An omitted-have round that returns a newer revision without `answers` still
                // advances `revision`; mark cached answers stale so the next open round refreshes.
                nextAnswersOmittedHave = true
                nextAnswersWereOpen = false
            }

            if (verifiedPublished != null &&
                verifiedPublished.hasDroppedEntries &&
                nextAnswersPublishedTag == verifiedPublished.tag
            ) {
                nextAnswersPublishedTag = null
            }

            val existingPublished = cachedState.published
            val mergedSyncPublished = if (verifiedPublished != null &&
                verifiedPublished.hasDroppedEntries &&
                existingPublished != null &&
                existingPublished.tag == verifiedPublished.tag &&
                existingPublished.experiences.isNotEmpty()
            ) {
                val incomingEntriesById = HashMap<String, SyncPublishedExperience>()
                for (entry in verifiedPublished.experiences) {
                    incomingEntriesById.getOrPut(entry.experience) { entry }
                }
                val incomingPubsById = HashMap<String, NuxPublication>()
                for (pub in verifiedPublished.verifiedCatalog?.publications.orEmpty()) {
                    incomingPubsById.getOrPut(pub.experienceId) { pub }
                }
                val existingPubsById = HashMap<String, NuxPublication>()
                for (pub in existingPublished.verifiedCatalog?.publications.orEmpty()) {
                    existingPubsById.getOrPut(pub.experienceId) { pub }
                }
                val emittedIds = HashSet<String>()
                val mergedEntries = ArrayList<SyncPublishedExperience>()
                val baseCatalog = verifiedPublished.verifiedCatalog
                val mergedPubs = if (baseCatalog != null) ArrayList<NuxPublication>() else null
                var carriedOverFromExisting = false

                for (existingEntry in existingPublished.experiences) {
                    if (!emittedIds.add(existingEntry.experience)) continue
                    val incomingEntry = incomingEntriesById[existingEntry.experience]
                    if (incomingEntry != null) {
                        mergedEntries.add(incomingEntry)
                        val pub = incomingPubsById[incomingEntry.experience]
                        if (mergedPubs != null && pub != null) mergedPubs.add(pub)
                    } else {
                        mergedEntries.add(existingEntry)
                        carriedOverFromExisting = true
                        val pub = existingPubsById[existingEntry.experience]
                        if (mergedPubs != null && pub != null) mergedPubs.add(pub)
                    }
                }
                for (incomingEntry in verifiedPublished.experiences) {
                    if (emittedIds.add(incomingEntry.experience)) {
                        mergedEntries.add(incomingEntry)
                        val pub = incomingPubsById[incomingEntry.experience]
                        if (mergedPubs != null && pub != null) mergedPubs.add(pub)
                    }
                }
                verifiedPublished.copy(
                    experiences = mergedEntries,
                    hasDroppedEntries = true,
                    isProvisional = existingPublished.isProvisional && carriedOverFromExisting,
                    isFromOrigin = true,
                ).apply {
                    verifiedCatalog = if (baseCatalog != null &&
                        mergedPubs != null &&
                        mergedPubs.size == mergedEntries.size
                    ) {
                        VerifiedPublishedCatalog(
                            publications = mergedPubs,
                            defaultEnvironment = baseCatalog.defaultEnvironment,
                            trustRoots = baseCatalog.trustRoots,
                        )
                    } else {
                        null
                    }
                }
            } else {
                verifiedPublished?.copy(isProvisional = false, isFromOrigin = true)?.apply {
                    verifiedCatalog = verifiedPublished.verifiedCatalog
                }
            }

            val nextPublished = mergedSyncPublished ?: run {
                if (existingPublished != null &&
                    !existingPublished.isFromOrigin &&
                    sentPublishedTag != null &&
                    existingPublished.tag == sentPublishedTag
                ) {
                    existingPublished.copy(isProvisional = false, isFromOrigin = true).apply {
                        verifiedCatalog = existingPublished.verifiedCatalog
                    }
                } else {
                    existingPublished
                }
            }
            val nextPreserveCachedDisks = if (mergedSyncPublished != null ||
                (existingPublished != null && sentPublishedTag != null && existingPublished.tag == sentPublishedTag)
            ) {
                false
            } else {
                cachedState.preserveCachedDisksUntilSync
            }
            val nextPublishedETag = if (mergedSyncPublished != null &&
                (mergedSyncPublished.hasDroppedEntries || existingPublished?.tag != mergedSyncPublished.tag)
            ) {
                null
            } else {
                cachedState.publishedETag
            }

            var nextFacts = cachedState.facts
            var nextPendingRegionFactsReset = cachedState.pendingRegionFactsReset
            if (response.facts != null) {
                val existingFacts = nextFacts
                if (identityChanged || nextPendingRegionFactsReset || existingFacts == null ||
                    response.facts.revision >= existingFacts.revision
                ) {
                    nextFacts = response.facts
                    nextPendingRegionFactsReset = false
                }
            } else if (identityChanged) {
                nextFacts = null
            }

            val nextHome = response.homeUrl ?: cachedState.home
            val nextAssetBaseUrl = response.assetBaseURL
                ?: response.published?.assetBaseUrl?.let(SyncEndpoints::validatedOrigin)
                ?: cachedState.assetBaseUrl
            val nextPlatformRuntimeIdentifier = response.platformRuntimeIdentifier
                ?.trim()
                ?.takeIf { it.isNotEmpty() }

            val nextState = cachedState.copy(
                installId = installId,
                distinctId = response.id,
                revision = response.revision,
                heardMillis = response.heardMillis,
                lastServerNowMillis = nextServerNow,
                lastServerNowLocalAtMillis = nextServerNowLocalAt,
                records = nextRecords,
                answers = nextAnswers,
                answersHave = nextAnswersHave,
                answersOmittedHave = nextAnswersOmittedHave,
                answersPublishedTag = nextAnswersPublishedTag,
                answersWereOpen = nextAnswersWereOpen,
                answersSyncSequence = nextAnswersSyncSeq,
                published = nextPublished,
                publishedETag = nextPublishedETag,
                preserveCachedDisksUntilSync = nextPreserveCachedDisks,
                verifiedTrustRootFingerprint = if (nextPublished != null) trustRootFingerprint else cachedState.verifiedTrustRootFingerprint,
                facts = nextFacts,
                pendingRegionFactsReset = nextPendingRegionFactsReset,
                home = nextHome,
                assetBaseUrl = nextAssetBaseUrl,
                platformRuntimeIdentifier = nextPlatformRuntimeIdentifier,
                migration = response.migration,
                migrationDistinctId = if (response.migration == null) null else response.id,
            )

            val promotedInTxn = nextPublished?.let { pub ->
                reconcileEdgeEventsLocked(db, pub.countedEvents.toSet(), baseDistinctId = response.id)
            } ?: (0 to 0L)
            val candidateMaxSeq = maxOf(cachedState.promotedReconciliationMaxSeq, promotedInTxn.second)
            val hasUnackedPromoted = hasUnackedPromotedEventsLocked(db, candidateMaxSeq)
            val (nextPendingReconciled, nextPromotedMaxSeq) = when {
                promotedInTxn.second > 0L -> true to candidateMaxSeq
                cachedState.pendingReconciledSync -> {
                    if (!hasUnackedPromoted && !isEmptyBootstrapOnly && response.answers != null && !omittedHave) {
                        false to 0L
                    } else {
                        true to candidateMaxSeq
                    }
                }
                else -> false to 0L
            }
            nextState.pendingReconciledSync = nextPendingReconciled
            nextState.promotedReconciliationMaxSeq = nextPromotedMaxSeq

            // 3. Persist install_meta + state_json in the same transaction.
            val stateData = SyncJsonCodec.encodeToBytes(nextState.toJsonObject())
            db.prepare(
                """
                UPDATE install_meta
                SET last_taken = ?, next_n = ?, current_distinct_id = ?, state_json = ?
                WHERE id = 1;
                """.trimIndent(),
            ).use { stmt ->
                stmt.bindLong(1, updatedLastTaken)
                stmt.bindLong(2, updatedNextN)
                stmt.bindText(3, updatedCurrentDistinctId)
                stmt.bindBlob(4, stateData)
                stmt.step()
            }

            val installAfter = cachedInstall.copy(
                nextSequenceNumber = updatedNextN,
                lastTaken = updatedLastTaken,
                currentDistinctId = updatedCurrentDistinctId,
                isTombstoned = false,
            )
            val committedAnswersUpdatedAtTaken: Long? = when {
                response.answers != null && !omittedHave -> updatedLastTaken
                identityChanged || (response.answers != null && omittedHave) -> 0L
                else -> null
            }
            CommittedSyncResponse(
                install = installAfter,
                state = nextState,
                answersSeq = updatedAnswersSeq,
                ackedEvents = ackedEventCount,
                promotedEvents = promotedInTxn.first,
                recordsConfirmed = response.records != null || identityChanged,
                catalogReplaced = verifiedPublished != null,
                identityChanged = identityChanged,
                answersUpdatedAtTaken = committedAnswersUpdatedAtTaken,
            )
        }
        prunePendingIdentifyProofsLocked(db)
        cachedInstall = committed.install
        val committedState = commitCachedStateLocked(
            committed.state,
            recordsConfirmedByLiveSync = committed.recordsConfirmed,
            catalogReplaced = committed.catalogReplaced,
            preserveReconciliation = false,
            bumpAnswersResetEpoch = committed.identityChanged,
            answersUpdatedAtTakenOverride = committed.answersUpdatedAtTaken,
        )
        nextAnswersSyncSequence = committed.answersSeq
        SyncApplyResult(
            snapshot = committedState,
            acknowledgedEventCount = committed.ackedEvents,
            promotedEventCount = committed.promotedEvents,
        )
    }

    /**
     * Acknowledges items up to [through] after a `409` gap error without overwriting cached state.
     * If the acknowledged range retires an `identify`/`reset` mutation, advances cached server
     * identity to that mutation's target and invalidates revision/facts/records/answers so the
     * retry targets the correct person.
     * Returns contiguity and any invalidated snapshot that callers should publish before retrying.
     */
    suspend fun acknowledgeGap(through: Long, installId: UUID): GapAckResult = onWriter { db ->
        val committed = db.immediateTransaction {
            assertActiveLocked(expectedInstallId = installId, expectedDistinctIds = null)

            // Inspect the last acknowledged identity mutation (if any) before deleting rows <= through.
            val retiredIdentityTarget: String? = db.prepare(
                """
                SELECT sync_payload_json
                FROM outbox_log
                WHERE needs_sync = 1 AND kind IN ('identify', 'reset')
                  AND wire_n IS NOT NULL AND wire_n <= ?
                ORDER BY wire_n DESC
                LIMIT 1;
                """.trimIndent(),
            ).use { stmt ->
                stmt.bindLong(1, through)
                if (stmt.step() && !stmt.isNull(0)) {
                    runCatching { decodeJson(stmt.getBlob(0), SyncItemPayload::fromJson).identityTarget }.getOrNull()
                } else {
                    null
                }
            }

            db.prepare("UPDATE outbox_log SET needs_sync = 0 WHERE wire_n IS NOT NULL AND wire_n <= ?;").use { stmt ->
                stmt.bindLong(1, through)
                stmt.step()
            }
            db.execute("DELETE FROM outbox_log WHERE needs_sync = 0 AND needs_edge = 0;")

            val updatedLastTaken = maxOf(cachedInstall.lastTaken, through)
            val updatedNextN = maxOf(cachedInstall.nextSequenceNumber, updatedLastTaken + 1L)

            val updatedState: SyncStateSnapshot? =
                if (retiredIdentityTarget != null && retiredIdentityTarget != cachedState.distinctId) {
                    val next = cachedState.copy(
                        distinctId = retiredIdentityTarget,
                        revision = null,
                        records = emptyList(),
                        answers = emptyMap(),
                        answersHave = emptyMap(),
                        answersOmittedHave = false,
                        answersPublishedTag = null,
                        answersWereOpen = false,
                        answersSyncSequence = 0uL,
                        facts = null,
                    ).withReconciliationFrom(cachedState)
                    val stateData = SyncJsonCodec.encodeToBytes(next.toJsonObject())
                    db.prepare("UPDATE install_meta SET last_taken = ?, next_n = ?, state_json = ? WHERE id = 1;")
                        .use { stmt ->
                            stmt.bindLong(1, updatedLastTaken)
                            stmt.bindLong(2, updatedNextN)
                            stmt.bindBlob(3, stateData)
                            stmt.step()
                        }
                    next
                } else {
                    db.prepare("UPDATE install_meta SET last_taken = ?, next_n = ? WHERE id = 1;").use { stmt ->
                        stmt.bindLong(1, updatedLastTaken)
                        stmt.bindLong(2, updatedNextN)
                        stmt.step()
                    }
                    null
                }

            val installAfter = cachedInstall.copy(
                nextSequenceNumber = updatedNextN,
                lastTaken = updatedLastTaken,
                isTombstoned = false,
            )

            // Check contiguity of the lowest remaining already-assigned wire_n (if any).
            val isContiguous = db.prepare(
                "SELECT MIN(wire_n) FROM outbox_log WHERE needs_sync = 1 AND wire_n IS NOT NULL;",
            ).use { stmt ->
                check(stmt.step())
                if (stmt.isNull(0)) {
                    true
                } else {
                    stmt.getLong(0) == updatedLastTaken + 1L
                }
            }
            CommittedGap(isContiguous = isContiguous, install = installAfter, state = updatedState)
        }
        prunePendingIdentifyProofsLocked(db)
        cachedInstall = committed.install
        val committedState = committed.state?.let {
            commitCachedStateLocked(
                it,
                recordsConfirmedByLiveSync = true,
                bumpAnswersResetEpoch = true,
            )
        }
        GapAckResult(isContiguous = committed.isContiguous, updatedSnapshot = committedState)
    }

    suspend fun acknowledgeEdgeEvents(sequences: List<Long>, installId: UUID) {
        if (sequences.isEmpty()) return
        onWriter { db ->
            db.immediateTransaction {
                if (cachedInstall.installId != installId) return@immediateTransaction
                db.prepare("UPDATE outbox_log SET needs_edge = 0 WHERE seq = ?;").use { stmt ->
                    for (seq in sequences) {
                        stmt.reset()
                        stmt.clearBindings()
                        stmt.bindLong(1, seq)
                        stmt.step()
                    }
                }
                db.execute("DELETE FROM outbox_log WHERE needs_sync = 0 AND needs_edge = 0;")
            }
        }
    }

    /**
     * Reconciles unclassified or newly-counted pending Edge events against `cachedState.published`.
     * Only promotes events whose capture `distinct_id` still matches the install's sync timeline
     * at their position (never promoting an old person's event into a new person's sync stream).
     */
    suspend fun reconcileEdgeEventsWithPublished(): Int = onWriter { db ->
        val published = cachedState.published ?: return@onWriter 0
        val counted = published.countedEvents.toSet()
        val (count, updatedSnapshot) = db.immediateTransaction {
            val (promotedCount, maxPromotedSeq) = reconcileEdgeEventsLocked(db, counted)
            if (maxPromotedSeq > 0L) {
                val updated = cachedState.copy().apply {
                    pendingReconciledSync = true
                    promotedReconciliationMaxSeq = maxOf(cachedState.promotedReconciliationMaxSeq, maxPromotedSeq)
                }
                persistStateLocked(db, updated)
                promotedCount to updated
            } else {
                promotedCount to null
            }
        }
        if (updatedSnapshot != null) {
            commitCachedStateLocked(updatedSnapshot, preserveReconciliation = false)
        }
        count
    }

    private fun hasUnackedPromotedEventsLocked(db: SQLiteConnection, maxSeq: Long): Boolean {
        if (maxSeq <= 0L) return false
        return db.prepare("SELECT 1 FROM outbox_log WHERE needs_sync = 1 AND seq <= ? LIMIT 1;").use { stmt ->
            stmt.bindLong(1, maxSeq)
            stmt.step()
        }
    }

    private fun reconcileEdgeEventsLocked(
        db: SQLiteConnection,
        counted: Set<String>,
        baseDistinctId: String = cachedState.distinctId ?: cachedInstall.initialDistinctId,
    ): Pair<Int, Long> {
        val identityTimeline = loadPendingIdentityTimelineLocked(db)
        val promoteSeqs = ArrayList<Long>()
        val markClassifiedSeqs = ArrayList<Long>()

        db.prepare(
            """
            SELECT seq, event_name, distinct_id, classified
            FROM outbox_log
            WHERE needs_edge = 1 AND needs_sync = 0 AND wire_n IS NULL
            ORDER BY seq ASC;
            """.trimIndent(),
        ).use { stmt ->
            while (stmt.step()) {
                val seq = stmt.getLong(0)
                val eventName = if (stmt.isNull(1)) "" else stmt.getText(1)
                val captureDistinctId = if (stmt.isNull(2)) "" else stmt.getText(2)
                val classified = stmt.getLong(3) != 0L
                val expectedAtSeq = distinctIdAtSyncPosition(
                    seq = seq,
                    timeline = identityTimeline,
                    baseDistinctId = baseDistinctId,
                )
                if (eventName in counted && captureDistinctId == expectedAtSeq) {
                    promoteSeqs.add(seq)
                } else if (!classified) {
                    markClassifiedSeqs.add(seq)
                }
            }
        }

        if (promoteSeqs.isNotEmpty()) {
            db.prepare("UPDATE outbox_log SET needs_sync = 1, edge_sent = 1, classified = 1 WHERE seq = ?;")
                .use { stmt ->
                    for (seq in promoteSeqs) {
                        stmt.reset()
                        stmt.clearBindings()
                        stmt.bindLong(1, seq)
                        stmt.step()
                    }
                }
        }
        if (markClassifiedSeqs.isNotEmpty()) {
            db.prepare("UPDATE outbox_log SET classified = 1 WHERE seq = ?;").use { stmt ->
                for (seq in markClassifiedSeqs) {
                    stmt.reset()
                    stmt.clearBindings()
                    stmt.bindLong(1, seq)
                    stmt.step()
                }
            }
        }
        return promoteSeqs.size to (promoteSeqs.maxOrNull() ?: 0L)
    }

    /**
     * Promotes pending `needs_edge = 1` events into `/v1/sync` (`edge_sent = 0`) when
     * `POST /v1/events` returns `404` and atomically switches the store into single-lane mode.
     *
     * - Preserves capture identity: stale Edge events from a prior person whose identity has
     *   already moved on in `/v1/sync` are retired rather than attributed to the new person.
     * - Never double-counts rows that already received a `wire_n` (`edge_sent = 1`): retires their
     *   Edge copy without inserting a duplicate sync item.
     */
    suspend fun promoteAllEdgeEventsToSync(installId: UUID): Int = onWriter { db ->
        val promoted = db.immediateTransaction {
            assertActiveLocked(expectedInstallId = installId, expectedDistinctIds = null)
            val identityTimeline = loadPendingIdentityTimelineLocked(db)

            val promoteSeqs = ArrayList<Long>()
            val dropEdgeSeqs = ArrayList<Long>()
            db.prepare(
                "SELECT seq, distinct_id FROM outbox_log WHERE needs_edge = 1 AND wire_n IS NULL ORDER BY seq ASC;",
            ).use { stmt ->
                while (stmt.step()) {
                    val seq = stmt.getLong(0)
                    val captureDistinctId = if (stmt.isNull(1)) "" else stmt.getText(1)
                    val expectedAtSeq = distinctIdAtSyncPosition(seq = seq, timeline = identityTimeline)
                    if (captureDistinctId == expectedAtSeq) {
                        promoteSeqs.add(seq)
                    } else {
                        dropEdgeSeqs.add(seq)
                    }
                }
            }

            if (promoteSeqs.isNotEmpty()) {
                db.prepare(
                    "UPDATE outbox_log SET needs_sync = 1, needs_edge = 0, edge_sent = 0, classified = 1 WHERE seq = ?;",
                ).use { stmt ->
                    for (seq in promoteSeqs) {
                        stmt.reset()
                        stmt.clearBindings()
                        stmt.bindLong(1, seq)
                        stmt.step()
                    }
                }
            }
            if (dropEdgeSeqs.isNotEmpty()) {
                db.prepare("UPDATE outbox_log SET needs_edge = 0, classified = 1 WHERE seq = ?;").use { stmt ->
                    for (seq in dropEdgeSeqs) {
                        stmt.reset()
                        stmt.clearBindings()
                        stmt.bindLong(1, seq)
                        stmt.step()
                    }
                }
            }

            // Retire Edge copies of already-numbered (`wire_n IS NOT NULL`) rows without duplicates.
            db.execute("UPDATE outbox_log SET needs_edge = 0 WHERE needs_edge = 1 AND wire_n IS NOT NULL;")
            db.execute("DELETE FROM outbox_log WHERE needs_sync = 0 AND needs_edge = 0;")
            promoteSeqs.size
        }
        singleLaneFallbackActive = true
        promoted
    }

    // MARK: - Facts, Published, & Home Updates

    suspend fun applyFacts(
        facts: SyncFacts?,
        serverNowMillis: Long,
        installId: UUID,
    ): FactsApplyResult = onWriter { db ->
        val result = db.immediateTransaction {
            assertActiveLocked(expectedInstallId = installId, expectedDistinctIds = null)
            val existingServerNow = cachedState.lastServerNowMillis
            val clockUpdated = existingServerNow == null || serverNowMillis >= existingServerNow
            val nextServerNow: Long
            val nextServerNowLocalAt: Long?
            if (clockUpdated) {
                nextServerNow = serverNowMillis
                nextServerNowLocalAt = nowMillis()
            } else {
                nextServerNow = existingServerNow!!
                nextServerNowLocalAt = cachedState.lastServerNowLocalAtMillis
            }

            var factsUpdated = false
            var nextFacts = cachedState.facts
            var nextPendingReset = cachedState.pendingRegionFactsReset
            if (facts != null) {
                if (nextPendingReset || nextFacts == null || facts.revision >= nextFacts.revision) {
                    nextFacts = facts
                    nextPendingReset = false
                    factsUpdated = true
                }
            }
            val next = cachedState.copy(
                installId = installId,
                lastServerNowMillis = nextServerNow,
                lastServerNowLocalAtMillis = nextServerNowLocalAt,
                facts = nextFacts,
                pendingRegionFactsReset = nextPendingReset,
            ).apply {
                pendingReconciledSync = cachedState.pendingReconciledSync
                promotedReconciliationMaxSeq = cachedState.promotedReconciliationMaxSeq
            }
            persistStateLocked(db, next)
            FactsApplyResult(snapshot = next, didUpdate = factsUpdated || clockUpdated)
        }
        val committedState = commitCachedStateLocked(result.snapshot)
        FactsApplyResult(snapshot = committedState, didUpdate = result.didUpdate)
    }

    private fun mergeEdgeCountedEventsLocked(
        existing: SyncPublished,
        incomingCounted: List<String>,
        installId: UUID,
        db: SQLiteConnection,
    ): Pair<SyncStateSnapshot, Boolean> {
        if (incomingCounted.isEmpty()) {
            return cachedState to false
        }
        val mergedCounted = LinkedHashSet<String>(existing.countedEvents)
        if (!mergedCounted.addAll(incomingCounted)) {
            return cachedState to false
        }
        val updatedPublished = existing.copy(
            countedEvents = mergedCounted.toList(),
            hasDroppedEntries = true,
            isProvisional = true,
        ).apply {
            verifiedCatalog = existing.verifiedCatalog
        }
        val next = db.immediateTransaction {
            assertActiveLocked(expectedInstallId = installId, expectedDistinctIds = null)
            val (_, maxPromotedSeq) = reconcileEdgeEventsLocked(db, mergedCounted)
            val updated = cachedState.copy(published = updatedPublished, publishedETag = null).apply {
                promotedReconciliationMaxSeq = maxOf(cachedState.promotedReconciliationMaxSeq, maxPromotedSeq)
                pendingReconciledSync = cachedState.pendingReconciledSync || maxPromotedSeq > 0L
            }
            persistStateLocked(db, updated)
            updated
        }
        return commitCachedStateLocked(next, catalogReplaced = true, preserveReconciliation = false) to true
    }

    /**
     * Atomically installs [published] only if the store does not yet hold a usable
     * catalog (`published?.hasUsableCatalog != true`), verifying signatures before
     * acquiring the SQLite write lock. Allows startup Edge warming to commit without
     * waiting behind a slow origin `/v1/sync`.
     */
    suspend fun applyPublishedIfEmpty(
        published: SyncPublished,
        etag: String?,
        installId: UUID,
    ): Pair<SyncStateSnapshot, Boolean> = onWriter { db ->
        assertActiveLocked(expectedInstallId = installId, expectedDistinctIds = null)
        val existingUnconfirmedEmptyEdge = (cachedState.published?.isFromOrigin == false) &&
            cachedState.published?.experiences?.isEmpty() == true &&
            cachedState.published?.countedEvents?.isEmpty() == true &&
            cachedState.published?.sdkCustomData == null
        if (cachedState.published?.hasUsableCatalog == true && !existingUnconfirmedEmptyEdge) {
            // Startup overwrite protection: keep the installed catalog, but when both
            // responses came from Edge (`!existing.isFromOrigin`), atomically union any
            // newly counted event names AND promote pending Edge events in the same
            // SQLite transaction so an in-flight `/v1/events` ack never deletes them.
            val existing = cachedState.published
            if (existing != null && !existing.isFromOrigin) {
                return@onWriter mergeEdgeCountedEventsLocked(
                    existing = existing,
                    incomingCounted = published.countedEvents,
                    installId = installId,
                    db = db,
                )
            }
            return@onWriter cachedState to false
        }
        val preserveIncompleteIfEmpty = (cachedState.published?.hasDroppedEntries == true) ||
            cachedState.preserveCachedDisksUntilSync
        val verifiedPublished = filterVerifiedPublished(
            published,
            defaultPublicationEnvironment,
            publicationTrustRoots,
        )
        if (existingUnconfirmedEmptyEdge &&
            verifiedPublished.experiences.isEmpty() &&
            verifiedPublished.countedEvents.isEmpty() &&
            verifiedPublished.sdkCustomData == null
        ) {
            return@onWriter cachedState to false
        }
        val finalPublished = if (preserveIncompleteIfEmpty) {
            val existing = cachedState.published
            if (verifiedPublished.experiences.isEmpty() && existing != null) {
                if (!existing.isFromOrigin || existing.hasDroppedEntries) {
                    return@onWriter mergeEdgeCountedEventsLocked(
                        existing = existing,
                        incomingCounted = verifiedPublished.countedEvents,
                        installId = installId,
                        db = db,
                    )
                }
                return@onWriter cachedState to false
            }
            val mergedCounted = LinkedHashSet<String>(cachedState.published?.countedEvents.orEmpty())
            mergedCounted.addAll(verifiedPublished.countedEvents)
            verifiedPublished.copy(
                countedEvents = mergedCounted.toList(),
                hasDroppedEntries = true,
                isProvisional = true,
            ).apply {
                verifiedCatalog = verifiedPublished.verifiedCatalog
            }
        } else {
            verifiedPublished
        }
        val next = db.immediateTransaction {
            assertActiveLocked(expectedInstallId = installId, expectedDistinctIds = null)
            val assetBase = finalPublished.assetBaseUrl?.let(SyncEndpoints::validatedOrigin) ?: cachedState.assetBaseUrl
            val nextAnswersPublishedTag = if (finalPublished.hasDroppedEntries &&
                cachedState.answersPublishedTag == finalPublished.tag
            ) {
                null
            } else {
                cachedState.answersPublishedTag
            }
            val updated = cachedState.copy(
                installId = installId,
                published = finalPublished,
                publishedETag = if (finalPublished.hasDroppedEntries) null else (etag ?: finalPublished.tag),
                answersPublishedTag = nextAnswersPublishedTag,
                assetBaseUrl = assetBase,
                verifiedTrustRootFingerprint = trustRootFingerprint,
            )
            val (_, maxPromotedSeq) = reconcileEdgeEventsLocked(db, finalPublished.countedEvents.toSet())
            updated.promotedReconciliationMaxSeq = maxOf(cachedState.promotedReconciliationMaxSeq, maxPromotedSeq)
            updated.pendingReconciledSync = cachedState.pendingReconciledSync || maxPromotedSeq > 0L
            persistStateLocked(db, updated)
            updated
        }
        commitCachedStateLocked(next, catalogReplaced = true, preserveReconciliation = false) to true
    }

    suspend fun applyPublished(
        published: SyncPublished,
        etag: String?,
        installId: UUID,
        preserveIncompleteIfEmpty: Boolean = false,
    ): SyncStateSnapshot = onWriter { db ->
        assertActiveLocked(expectedInstallId = installId, expectedDistinctIds = null)
        val verifiedPublished = filterVerifiedPublished(
            published,
            defaultPublicationEnvironment,
            publicationTrustRoots,
        )
        val finalPublished = if (preserveIncompleteIfEmpty) {
            if (verifiedPublished.experiences.isEmpty()) {
                return@onWriter cachedState
            }
            // Keep an unconfirmed Edge fallback provisional (`hasDroppedEntries = true`,
            // `isProvisional = true`, no cached ETag) and preserve any existing sync
            // `countedEvents` so Edge recovery never misroutes sync-counted events or
            // authorizes pruning newer on-disk sessions until `/v1/sync` confirms.
            val mergedCounted = LinkedHashSet<String>(cachedState.published?.countedEvents.orEmpty())
            mergedCounted.addAll(verifiedPublished.countedEvents)
            verifiedPublished.copy(
                countedEvents = mergedCounted.toList(),
                hasDroppedEntries = true,
                isProvisional = true,
            ).apply {
                verifiedCatalog = verifiedPublished.verifiedCatalog
            }
        } else {
            verifiedPublished
        }
        val next = db.immediateTransaction {
            assertActiveLocked(expectedInstallId = installId, expectedDistinctIds = null)
            val assetBase = finalPublished.assetBaseUrl?.let(SyncEndpoints::validatedOrigin) ?: cachedState.assetBaseUrl
            val nextAnswersPublishedTag = if (finalPublished.hasDroppedEntries &&
                cachedState.answersPublishedTag == finalPublished.tag
            ) {
                null
            } else {
                cachedState.answersPublishedTag
            }
            val updated = cachedState.copy(
                installId = installId,
                published = finalPublished,
                publishedETag = if (finalPublished.hasDroppedEntries) null else (etag ?: finalPublished.tag),
                answersPublishedTag = nextAnswersPublishedTag,
                assetBaseUrl = assetBase,
                verifiedTrustRootFingerprint = trustRootFingerprint,
            )
            val (_, maxPromotedSeq) = reconcileEdgeEventsLocked(db, finalPublished.countedEvents.toSet())
            updated.promotedReconciliationMaxSeq = maxOf(cachedState.promotedReconciliationMaxSeq, maxPromotedSeq)
            updated.pendingReconciledSync = cachedState.pendingReconciledSync || maxPromotedSeq > 0L
            persistStateLocked(db, updated)
            updated
        }
        commitCachedStateLocked(next, catalogReplaced = true, preserveReconciliation = false)
    }

    suspend fun setHome(
        home: URL,
        installId: UUID,
        expectedDistinctId: String? = null,
        requireNoPendingIdentityMutation: Boolean = false,
        beforeCommitCheck: (() -> Boolean)? = null,
    ): HomeUpdateResult = onWriter { db ->
        val result = db.immediateTransaction {
            assertActiveLocked(
                expectedInstallId = installId,
                expectedDistinctIds = expectedDistinctId?.let(::listOf),
            )
            if (requireNoPendingIdentityMutation &&
                db.queryExists(
                    "SELECT 1 FROM outbox_log WHERE needs_sync = 1 AND kind IN ('identify', 'reset') LIMIT 1;",
                )
            ) {
                throw SyncStoreError.IdentityMismatch
            }
            if (beforeCommitCheck != null && !beforeCommitCheck()) {
                throw SyncStoreError.IdentityMismatch
            }
            val changed = cachedState.home?.toExternalForm() != home.toExternalForm()
            val next = if (changed) {
                val updated = cachedState.copy(
                    installId = installId,
                    home = home,
                    pendingRegionFactsReset = true,
                    revision = null,
                    records = emptyList(),
                    answers = emptyMap(),
                    answersHave = emptyMap(),
                    answersOmittedHave = false,
                    answersPublishedTag = null,
                    answersWereOpen = false,
                    answersSyncSequence = 0uL,
                ).withReconciliationFrom(cachedState)
                persistStateLocked(db, updated)
                updated
            } else {
                cachedState.copy(installId = installId).apply {
                    storeCommitVersion = cachedState.storeCommitVersion
                    recordsFromDiskHydration = cachedState.recordsFromDiskHydration
                    answersResetEpoch = cachedState.answersResetEpoch
                    lastTaken = cachedState.lastTaken
                    answersUpdatedAtTaken = cachedState.answersUpdatedAtTaken
                }.withReconciliationFrom(cachedState)
            }
            HomeUpdateResult(snapshot = next, didChange = changed)
        }
        if (result.didChange) {
            HomeUpdateResult(
                snapshot = commitCachedStateLocked(
                    result.snapshot,
                    recordsConfirmedByLiveSync = true,
                    bumpAnswersResetEpoch = true,
                ),
                didChange = true,
            )
        } else {
            result
        }
    }

    // MARK: - Atomic 410 Gone & Install Reset

    suspend fun markTombstoned(
        expectedInstallId: UUID? = null,
        expectedDistinctId: String? = null,
        requireNoPendingIdentityMutation: Boolean = false,
        beforeCommitCheck: (() -> Boolean)? = null,
    ): SyncStateSnapshot? = onWriter { db ->
        val committed = db.immediateTransaction {
            if (expectedInstallId != null && cachedInstall.installId != expectedInstallId) {
                return@immediateTransaction null
            }
            if (expectedDistinctId != null && cachedInstall.currentDistinctId != expectedDistinctId) {
                throw SyncStoreError.IdentityMismatch
            }
            if (requireNoPendingIdentityMutation &&
                db.queryExists(
                    "SELECT 1 FROM outbox_log WHERE needs_sync = 1 AND kind IN ('identify', 'reset') LIMIT 1;",
                )
            ) {
                throw SyncStoreError.IdentityMismatch
            }
            if (beforeCommitCheck != null && !beforeCommitCheck()) {
                throw SyncStoreError.IdentityMismatch
            }
            db.execute("DELETE FROM outbox_log;")
            db.execute("DELETE FROM nux_report_dedup;")
            db.execute("DELETE FROM nux_captured_tracks;")
            val wiped = SyncStateSnapshot(installId = cachedInstall.installId, isTombstoned = true)
            val stateData = SyncJsonCodec.encodeToBytes(wiped.toJsonObject())
            db.prepare("UPDATE install_meta SET tombstoned = 1, state_json = ? WHERE id = 1;").use { stmt ->
                stmt.bindBlob(1, stateData)
                stmt.step()
            }
            val nextInstall = cachedInstall.copy(isTombstoned = true)
            nextInstall to wiped
        }
        if (committed != null) {
            pendingIdentifyProofs.clear()
            cachedInstall = committed.first
            commitCachedStateLocked(committed.second, catalogReplaced = true, preserveReconciliation = false)
        } else {
            null
        }
    }

    suspend fun resetInstall(
        newDistinctId: String,
        newInstallId: UUID = SyncUuid.v7(),
    ): InstallResetResult {
        validateWireText(newDistinctId, "distinct id")
        return onWriter { db ->
            val result = db.immediateTransaction {
            db.execute("DELETE FROM outbox_log;")
            db.execute("DELETE FROM nux_report_dedup;")
            db.execute("DELETE FROM nux_captured_tracks;")

            val nextGeneration = cachedInstall.personGeneration + 1uL
            val freshInstall = SyncInstallState(
                installId = newInstallId,
                nextSequenceNumber = 1L,
                lastTaken = 0L,
                initialDistinctId = newDistinctId,
                currentDistinctId = newDistinctId,
                isTombstoned = false,
                personGeneration = nextGeneration,
            )
            val freshState = SyncStateSnapshot(installId = newInstallId, isTombstoned = false)
            val stateData = SyncJsonCodec.encodeToBytes(freshState.toJsonObject())

            db.prepare(
                """
                UPDATE install_meta
                SET install_id = ?,
                    next_n = 1,
                    last_taken = 0,
                    initial_distinct_id = ?,
                    current_distinct_id = ?,
                    tombstoned = 0,
                    person_generation = ?,
                    state_json = ?
                WHERE id = 1;
                """.trimIndent(),
            ).use { stmt ->
                stmt.bindText(1, SyncUuid.wire(newInstallId))
                stmt.bindText(2, newDistinctId)
                stmt.bindText(3, newDistinctId)
                stmt.bindLong(4, nextGeneration.toLong())
                stmt.bindBlob(5, stateData)
                stmt.step()
            }
            InstallResetResult(install = freshInstall, state = freshState)
        }
        pendingIdentifyProofs.clear()
        cachedInstall = result.install
        val committedState = commitCachedStateLocked(
            result.state,
            catalogReplaced = true,
            preserveReconciliation = false,
            bumpAnswersResetEpoch = true,
        )
        InstallResetResult(install = result.install, state = committedState)
    }
    }

    // MARK: - Private Helpers

    private data class RawOutboxRow(
        val seq: Long,
        val kind: String,
        val hasSyncPayload: Boolean,
        val payloadBytes: Int,
        val wireN: Long?,
        val edgeSent: Boolean,
        val propertiesAlreadySynced: Boolean,
    )

    private data class IdentityTimelineEntry(
        val seq: Long,
        val hasWireN: Boolean,
        val distinctId: String,
    )

    private data class CommittedSyncResponse(
        val install: SyncInstallState,
        val state: SyncStateSnapshot,
        val answersSeq: ULong,
        val ackedEvents: Int,
        val promotedEvents: Int,
        val recordsConfirmed: Boolean,
        val catalogReplaced: Boolean,
        val identityChanged: Boolean = false,
        val answersUpdatedAtTaken: Long? = null,
    )

    private data class CommittedGap(
        val isContiguous: Boolean,
        val install: SyncInstallState,
        val state: SyncStateSnapshot?,
    )

    private suspend fun <T> onWriter(block: (SQLiteConnection) -> T): T = withContext(writerDispatcher) {
        try {
            block(requireDbLocked())
        } catch (error: SyncStoreError) {
            throw error
        } catch (error: SQLiteException) {
            throw SyncStoreError.SqliteError(error.message ?: error.javaClass.simpleName, error)
        }
    }

    private fun requireDbLocked(): SQLiteConnection {
        if (closed) throw SyncStoreError.InvalidState("SyncStore is closed")
        return connection ?: throw SyncStoreError.InvalidState("SyncStore is closed")
    }

    private fun openAndHydrateLocked(
        initialDistinctId: String?,
        installId: UUID?,
    ): Triple<SyncInstallState, SyncStateSnapshot, PendingHydrationReverify?> {
        val path = if (databaseFile == null || databaseFile.path == ":memory:") {
            ":memory:"
        } else {
            databaseFile.parentFile?.mkdirs()
            databaseFile.absolutePath
        }
        val db = try {
            AndroidSQLiteDriver().open(path)
        } catch (error: SQLiteException) {
            throw SyncStoreError.SqliteError(error.message ?: "Unable to open sync database", error)
        }
        try {
            db.execute("PRAGMA journal_mode=WAL;")
            db.execute("PRAGMA busy_timeout=5000;")
            db.execute("PRAGMA synchronous=NORMAL;")

            val hydrated = db.immediateTransaction {
                val version = db.queryLong("PRAGMA user_version;").toInt()
                when (version) {
                    0 -> {
                        db.execute(CREATE_INSTALL_META_TABLE)
                        db.execute(CREATE_OUTBOX_LOG_TABLE)
                        db.execute(CREATE_OUTBOX_SYNC_INDEX)
                        db.execute(CREATE_OUTBOX_EDGE_INDEX)
                        db.execute(CREATE_NUX_REPORT_DEDUP_TABLE)
                        db.execute(CREATE_NUX_CAPTURED_TRACKS_TABLE)
                        db.execute("PRAGMA user_version = $SCHEMA_VERSION;")
                    }
                    1 -> {
                        db.execute(
                            "ALTER TABLE install_meta ADD COLUMN person_generation INTEGER NOT NULL DEFAULT 1;",
                        )
                        db.execute(CREATE_NUX_CAPTURED_TRACKS_TABLE)
                        db.execute("PRAGMA user_version = $SCHEMA_VERSION;")
                    }
                    SCHEMA_VERSION -> Unit
                    else -> throw SyncStoreError.InvalidState("Unsupported sync store schema version: $version")
                }

                val metaExists = db.queryLong("SELECT COUNT(*) FROM install_meta WHERE id = 1;") > 0L
                if (!metaExists) {
                    val newInstall = SyncUuid.wire(installId ?: SyncUuid.v7())
                    val distinct = initialDistinctId ?: "\$anon_${SyncUuid.wire(SyncUuid.v7())}"
                    db.prepare(
                        """
                        INSERT INTO install_meta (
                            id, install_id, next_n, last_taken, initial_distinct_id, current_distinct_id, tombstoned, state_json
                        ) VALUES (1, ?, 1, 0, ?, ?, 0, NULL);
                        """.trimIndent(),
                    ).use { stmt ->
                        stmt.bindText(1, newInstall)
                        stmt.bindText(2, distinct)
                        stmt.bindText(3, distinct)
                        stmt.step()
                    }
                }

                val (install, rawState) = hydrateRowLocked(db)
                val cachedPublished = rawState.published
                if (cachedPublished == null ||
                    (cachedPublished.experiences.isEmpty() && !cachedPublished.droppedDuringDecode)
                ) {
                    val readyState = if (cachedPublished != null && cachedPublished.hasDroppedEntries) {
                        rawState.copy(
                            publishedETag = null,
                            verifiedTrustRootFingerprint = trustRootFingerprint,
                        ).withReconciliationFrom(rawState)
                    } else if (cachedPublished != null && rawState.verifiedTrustRootFingerprint != trustRootFingerprint) {
                        rawState.copy(verifiedTrustRootFingerprint = trustRootFingerprint)
                            .withReconciliationFrom(rawState)
                    } else {
                        rawState
                    }
                    Triple(install, readyState, null)
                } else if (rawState.verifiedTrustRootFingerprint != null &&
                    rawState.verifiedTrustRootFingerprint != trustRootFingerprint
                ) {
                    // Trust roots rotated since this catalog was cached: fail closed immediately
                    // on Frame 0 (withhold unverified entries and ETag) and reverify against the
                    // active roots on the FIFO writer queue.
                    val withheld = rawState.copy(
                        published = null,
                        publishedETag = null,
                        preserveCachedDisksUntilSync = true,
                    ).withReconciliationFrom(rawState)
                    Triple(
                        install,
                        withheld,
                        PendingHydrationReverify(
                            initialInstallId = install.installId,
                            rawState = rawState,
                        ),
                    )
                } else if (cachedPublished.experiences.size <= SYNC_HYDRATION_VERIFY_LIMIT) {
                    // Synchronous Frame-0 Ed25519 verification of cached publications so NuxHost
                    // receives verified catalog + verifiedCatalog immediately without an async hop,
                    // failing closed on any tampered or untrusted entry.
                    val verified = filterVerifiedPublished(
                        cachedPublished,
                        defaultPublicationEnvironment,
                        publicationTrustRoots,
                    )
                    val dropped = verified.hasDroppedEntries || cachedPublished.droppedDuringDecode
                    val nextETag = if (dropped) null else rawState.publishedETag
                    val nextAnswersTag = if (dropped && rawState.answersPublishedTag == cachedPublished.tag) {
                        null
                    } else {
                        rawState.answersPublishedTag
                    }
                    val sanitized = rawState.copy(
                        published = verified,
                        publishedETag = nextETag,
                        answersPublishedTag = nextAnswersTag,
                        preserveCachedDisksUntilSync = rawState.preserveCachedDisksUntilSync || dropped,
                        verifiedTrustRootFingerprint = trustRootFingerprint,
                    ).withReconciliationFrom(rawState)
                    if (cachedPublished.droppedDuringDecode || sanitized != rawState) {
                        persistStateLocked(db, sanitized)
                    }
                    Triple(install, sanitized, null)
                } else {
                    // Large catalog (>8 experiences): fast-verify launch-eligible head synchronously
                    // as provisional so Frame 0 can render immediately, and pass the preverified head
                    // to the background tail verifier so those signatures are never verified twice.
                    val headRaw = cachedPublished.experiences.take(SYNC_HYDRATION_VERIFY_LIMIT)
                    val headEntries = ArrayList<SyncPublishedExperience>(headRaw.size)
                    val headPublications = ArrayList<NuxPublication>(headRaw.size)
                    var headDropped = false
                    for (entry in headRaw) {
                        val pub = NuxPublication.fromSyncEntry(
                            entry = entry,
                            defaultEnvironment = defaultPublicationEnvironment,
                            trustedKeys = publicationTrustRoots,
                        )
                        if (pub != null) {
                            headEntries.add(entry)
                            headPublications.add(pub)
                        } else {
                            headDropped = true
                        }
                    }
                    val verifiedHead = cachedPublished.copy(
                        experiences = headEntries,
                        hasDroppedEntries = true,
                        isProvisional = true,
                    ).apply {
                        verifiedCatalog = VerifiedPublishedCatalog(
                            publications = headPublications,
                            defaultEnvironment = defaultPublicationEnvironment,
                            trustRoots = publicationTrustRoots,
                        )
                    }
                    val provisional = rawState.copy(
                        published = verifiedHead,
                        publishedETag = null,
                        preserveCachedDisksUntilSync = true,
                    ).withReconciliationFrom(rawState)
                    Triple(
                        install,
                        provisional,
                        PendingHydrationReverify(
                            initialInstallId = install.installId,
                            rawState = rawState,
                            preverifiedHeadEntries = headEntries,
                            preverifiedHeadPublications = headPublications,
                            verifiedPrefixCount = headRaw.size,
                            headHadDroppedEntries = headDropped,
                        ),
                    )
                }
            }
            connection = db
            return hydrated
        } catch (error: Throwable) {
            runCatching { db.close() }
            throw unwrapError(error)
        }
    }

    private fun verifyHydratedPublishedOffWriter(pending: PendingHydrationReverify): SyncPublished? {
        val cachedPublished = pending.rawState.published ?: return null
        return if (pending.verifiedPrefixCount > 0 &&
            pending.verifiedPrefixCount <= cachedPublished.experiences.size
        ) {
            val verifiedEntries = ArrayList<SyncPublishedExperience>(cachedPublished.experiences.size)
            val verifiedPublications = ArrayList<NuxPublication>(cachedPublished.experiences.size)
            verifiedEntries.addAll(pending.preverifiedHeadEntries)
            verifiedPublications.addAll(pending.preverifiedHeadPublications)
            var dropped = cachedPublished.hasDroppedEntries || pending.headHadDroppedEntries
            for (index in pending.verifiedPrefixCount until cachedPublished.experiences.size) {
                if (closed) return null
                val entry = cachedPublished.experiences[index]
                val publication = NuxPublication.fromSyncEntry(
                    entry = entry,
                    defaultEnvironment = defaultPublicationEnvironment,
                    trustedKeys = publicationTrustRoots,
                )
                if (publication != null) {
                    verifiedEntries.add(entry)
                    verifiedPublications.add(publication)
                } else {
                    dropped = true
                }
            }
            cachedPublished.copy(
                experiences = verifiedEntries,
                hasDroppedEntries = dropped || cachedPublished.isProvisional,
                isProvisional = cachedPublished.isProvisional,
                isFromOrigin = cachedPublished.isFromOrigin,
            ).apply {
                verifiedCatalog = VerifiedPublishedCatalog(
                    publications = verifiedPublications,
                    defaultEnvironment = defaultPublicationEnvironment,
                    trustRoots = publicationTrustRoots,
                )
            }
        } else {
            filterVerifiedPublished(
                cachedPublished,
                defaultPublicationEnvironment,
                publicationTrustRoots,
            )
        }
    }

    private fun commitHydratedPublishedLocked(
        pending: PendingHydrationReverify,
        verified: SyncPublished?,
    ) {
        val db = connection ?: return
        if (closed || verified == null) return
        // Guarded merge: only discard when a live `/v1/sync` catalog, `applyPublished`,
        // `markTombstoned`, or `resetInstall` already replaced the catalog. Unrelated state
        // mutations (`applyFacts`, `setHome`) preserve their updates and merge in the verified tail!
        if (catalogCommitVersion != 0uL || cachedInstall.installId != pending.initialInstallId) return
        val rawState = pending.rawState
        val cachedPublished = rawState.published ?: return
        val base = cachedState
        val nextETag = if (verified.hasDroppedEntries) null else rawState.publishedETag
        val nextAnswersTag = if (verified.hasDroppedEntries && base.answersPublishedTag == cachedPublished.tag) {
            null
        } else {
            base.answersPublishedTag
        }
        val sanitized = base.copy(
            published = verified,
            publishedETag = nextETag,
            answersPublishedTag = nextAnswersTag,
            preserveCachedDisksUntilSync = rawState.preserveCachedDisksUntilSync || verified.hasDroppedEntries,
            verifiedTrustRootFingerprint = trustRootFingerprint,
        ).withReconciliationFrom(base)
        if (cachedPublished.droppedDuringDecode || sanitized != base || sanitized != rawState) {
            runCatching {
                db.immediateTransaction {
                    persistStateLocked(db, sanitized)
                }
            }
        }
        val committed = commitCachedStateLocked(sanitized, catalogReplaced = true)
        val listener = synchronized(hydrationListenerLock) {
            val active = hydrationReverifyListener
            if (active == null) {
                completedReverifySnapshot = committed
            }
            active
        }
        listener?.invoke(committed)
    }

    private fun commitCachedStateLocked(
        state: SyncStateSnapshot,
        recordsConfirmedByLiveSync: Boolean = false,
        catalogReplaced: Boolean = false,
        preserveReconciliation: Boolean = true,
        bumpAnswersResetEpoch: Boolean = false,
        answersUpdatedAtTakenOverride: Long? = null,
    ): SyncStateSnapshot {
        storeCommitVersion += 1uL
        if (catalogReplaced) {
            catalogCommitVersion += 1uL
        }
        if (bumpAnswersResetEpoch || state.isTombstoned) {
            answersResetEpoch += 1uL
            answersUpdatedAtTaken = answersUpdatedAtTakenOverride ?: 0L
        } else if (answersUpdatedAtTakenOverride != null) {
            answersUpdatedAtTaken = answersUpdatedAtTakenOverride
        }
        state.storeCommitVersion = storeCommitVersion
        state.answersResetEpoch = answersResetEpoch
        state.lastTaken = cachedInstall.lastTaken
        state.answersUpdatedAtTaken = answersUpdatedAtTaken
        state.recordsFromDiskHydration = if (recordsConfirmedByLiveSync || state.isTombstoned) {
            false
        } else {
            cachedState.recordsFromDiskHydration
        }
        if (preserveReconciliation && !state.isTombstoned) {
            state.pendingReconciledSync = cachedState.pendingReconciledSync
            state.promotedReconciliationMaxSeq = cachedState.promotedReconciliationMaxSeq
        }
        cachedState = state
        return state
    }

    private fun assertActiveLocked(
        expectedInstallId: UUID?,
        expectedDistinctIds: List<String>?,
    ) {
        if (expectedInstallId != null && cachedInstall.installId != expectedInstallId) {
            throw SyncStoreError.InstallMismatch
        }
        if (cachedInstall.isTombstoned) {
            throw SyncStoreError.Tombstoned
        }
        if (expectedDistinctIds != null && cachedInstall.currentDistinctId !in expectedDistinctIds) {
            throw SyncStoreError.IdentityMismatch
        }
    }

    private fun selectCandidateSyncRowsLocked(db: SQLiteConnection, limit: Int): List<RawOutboxRow> =
        db.prepare(
            """
            SELECT seq,
                   kind,
                   CASE WHEN sync_payload_json IS NOT NULL THEN 1 ELSE 0 END,
                   COALESCE(length(sync_payload_json), length(edge_payload_json), 0),
                   wire_n,
                   edge_sent,
                   properties_already_synced
            FROM outbox_log
            WHERE needs_sync = 1
            ORDER BY CASE WHEN wire_n IS NOT NULL THEN 0 ELSE 1 END, wire_n ASC, seq ASC
            LIMIT ?;
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindLong(1, maxOf(1, limit).toLong())
            val rows = ArrayList<RawOutboxRow>()
            while (stmt.step()) {
                rows.add(
                    RawOutboxRow(
                        seq = stmt.getLong(0),
                        kind = stmt.getText(1),
                        hasSyncPayload = stmt.getLong(2) != 0L,
                        payloadBytes = stmt.getLong(3).toInt(),
                        wireN = if (stmt.isNull(4)) null else stmt.getLong(4),
                        edgeSent = stmt.getLong(5) != 0L,
                        propertiesAlreadySynced = stmt.getLong(6) != 0L,
                    ),
                )
            }
            rows
        }

    private fun readRowPayloadLocked(db: SQLiteConnection, row: RawOutboxRow): ByteArray? {
        val column = if (row.hasSyncPayload) "sync_payload_json" else "edge_payload_json"
        return readBlobChunked(
            db = db,
            table = "outbox_log",
            column = column,
            keyColumn = "seq",
            keyValue = row.seq,
        )
    }

    /**
     * Ensures a single `/v1/sync` batch never crosses an identity boundary:
     * - If the first row is `identify`/`reset`, stops before any second `identify`/`reset`.
     * - Otherwise, stops before the first `identify`/`reset`.
     */
    private fun sliceAtIdentityBoundary(rows: List<RawOutboxRow>): List<RawOutboxRow> {
        val first = rows.firstOrNull() ?: return emptyList()
        val result = ArrayList<RawOutboxRow>(rows.size)
        result.add(first)
        for (i in 1 until rows.size) {
            val row = rows[i]
            if (row.kind == "identify" || row.kind == "reset") {
                break
            }
            result.add(row)
        }
        return result
    }

    private fun stripInMemoryProof(payload: SyncItemPayload): SyncItemPayload =
        if (payload is SyncItemPayload.Identify && payload.proof != null) {
            payload.copy(proof = null)
        } else {
            payload
        }

    private fun attachInMemoryProofLocked(seq: Long, payload: SyncItemPayload): SyncItemPayload {
        if (payload !is SyncItemPayload.Identify) return payload
        val entry = pendingIdentifyProofs[seq] ?: return payload
        return if (entry.first == payload.id) payload.copy(proof = entry.second) else payload
    }

    private fun prunePendingIdentifyProofsLocked(db: SQLiteConnection) {
        if (pendingIdentifyProofs.isEmpty()) return
        val activeSeqs = db.prepare(
            "SELECT seq FROM outbox_log WHERE needs_sync = 1 AND kind = 'identify';",
        ).use { stmt ->
            val set = HashSet<Long>()
            while (stmt.step()) {
                set.add(stmt.getLong(0))
            }
            set
        }
        pendingIdentifyProofs.keys.retainAll(activeSeqs)
    }

    private fun resolveSyncPayloadLocked(db: SQLiteConnection, row: RawOutboxRow): SyncItemPayload {
        val payloadBytes = readRowPayloadLocked(db, row)
            ?: throw SyncStoreError.InvalidState("Outbox row ${row.seq} has neither sync nor edge payload")
        if (row.hasSyncPayload) {
            return decodeJson(payloadBytes, SyncItemPayload::fromJson)
        }
        val event = decodeJson(payloadBytes, SyncEdgeEvent::fromJson)
        return buildSyncEventPayload(
            event = event,
            edgeSent = row.edgeSent,
            propertiesAlreadySynced = row.propertiesAlreadySynced,
        )
    }

    private fun hasPendingIdentityMutationOutsideLocked(
        db: SQLiteConnection,
        excludingSeqs: Set<Long>,
    ): Boolean = db.prepare(
        "SELECT seq FROM outbox_log WHERE needs_sync = 1 AND kind IN ('identify', 'reset');",
    ).use { stmt ->
        while (stmt.step()) {
            if (stmt.getLong(0) !in excludingSeqs) {
                return@use true
            }
        }
        false
    }

    private fun isOutboxRowPendingSyncLocked(db: SQLiteConnection, seq: Long): Boolean =
        db.prepare("SELECT 1 FROM outbox_log WHERE seq = ? AND needs_sync = 1 LIMIT 1;").use { stmt ->
            stmt.bindLong(1, seq)
            stmt.step()
        }

    private fun insertOutboxRowLocked(
        db: SQLiteConnection,
        kind: String,
        needsSync: Boolean,
        needsEdge: Boolean,
        eventId: String?,
        eventName: String?,
        distinctId: String?,
        atEpoch: Double?,
        syncPayloadJson: ByteArray?,
        edgePayloadJson: ByteArray?,
        edgeSent: Boolean,
        propertiesAlreadySynced: Boolean,
        classified: Boolean,
    ): Long {
        db.prepare(
            """
            INSERT INTO outbox_log (
                kind, needs_sync, needs_edge, event_id, event_name, distinct_id,
                at_epoch, sync_payload_json, edge_payload_json, wire_n,
                edge_sent, properties_already_synced, classified
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?);
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, kind)
            stmt.bindLong(2, if (needsSync) 1L else 0L)
            stmt.bindLong(3, if (needsEdge) 1L else 0L)
            stmt.bindOptionalText(4, eventId)
            stmt.bindOptionalText(5, eventName)
            stmt.bindOptionalText(6, distinctId)
            if (atEpoch != null) stmt.bindDouble(7, atEpoch) else stmt.bindNull(7)
            stmt.bindOptionalBlob(8, syncPayloadJson)
            stmt.bindOptionalBlob(9, edgePayloadJson)
            stmt.bindLong(10, if (edgeSent) 1L else 0L)
            stmt.bindLong(11, if (propertiesAlreadySynced) 1L else 0L)
            stmt.bindLong(12, if (classified) 1L else 0L)
            stmt.step()
        }
        return db.queryLong("SELECT last_insert_rowid();")
    }

    private fun updateCurrentDistinctIdLocked(
        db: SQLiteConnection,
        distinctId: String,
    ): SyncInstallState {
        // Preserve personGeneration through an anonymous user's first sign-in (matching NuxExperienceRunner behavior);
        // only advance when switching from one already-identified person to a different distinct ID.
        val wasAlreadyIdentified = cachedInstall.currentDistinctId != cachedInstall.initialDistinctId &&
            !cachedInstall.currentDistinctId.startsWith("\$anon_")
        val nextGeneration = if (wasAlreadyIdentified && cachedInstall.currentDistinctId != distinctId) {
            cachedInstall.personGeneration + 1uL
        } else {
            cachedInstall.personGeneration
        }
        db.prepare("UPDATE install_meta SET current_distinct_id = ?, person_generation = ? WHERE id = 1;")
            .use { stmt ->
                stmt.bindText(1, distinctId)
                stmt.bindLong(2, nextGeneration.toLong())
                stmt.step()
            }
        return cachedInstall.copy(
            currentDistinctId = distinctId,
            personGeneration = nextGeneration,
        )
    }

    private fun loadPendingIdentityTimelineLocked(db: SQLiteConnection): List<IdentityTimelineEntry> =
        db.prepare(
            """
            SELECT seq, wire_n IS NOT NULL, sync_payload_json
            FROM outbox_log
            WHERE needs_sync = 1 AND kind IN ('identify', 'reset')
            ORDER BY CASE WHEN wire_n IS NOT NULL THEN 0 ELSE 1 END, wire_n ASC, seq ASC;
            """.trimIndent(),
        ).use { stmt ->
            val timeline = ArrayList<IdentityTimelineEntry>()
            while (stmt.step()) {
                val seq = stmt.getLong(0)
                val hasWireN = stmt.getLong(1) != 0L
                val blob = if (stmt.isNull(2)) null else stmt.getBlob(2)
                val target = blob?.let {
                    runCatching { decodeJson(it, SyncItemPayload::fromJson).identityTarget }.getOrNull()
                }
                if (target != null) {
                    timeline.add(IdentityTimelineEntry(seq = seq, hasWireN = hasWireN, distinctId = target))
                }
            }
            timeline
        }

    /**
     * Computes the server's active distinct ID at the point where a newly-promoted (`wire_n IS NULL`)
     * row at [seq] will execute on `/v1/sync`. Every already-numbered identity mutation (`hasWireN`)
     * executes before all un-numbered rows, followed by un-numbered identity mutations with `< seq`.
     */
    private fun distinctIdAtSyncPosition(
        seq: Long,
        timeline: List<IdentityTimelineEntry>,
        baseDistinctId: String = cachedState.distinctId ?: cachedInstall.initialDistinctId,
    ): String {
        var active = baseDistinctId
        for (entry in timeline) {
            if (entry.hasWireN || entry.seq < seq) {
                active = entry.distinctId
            } else {
                break
            }
        }
        return active
    }

    private fun persistStateLocked(db: SQLiteConnection, state: SyncStateSnapshot) {
        val data = SyncJsonCodec.encodeToBytes(state.toJsonObject())
        db.prepare("UPDATE install_meta SET state_json = ? WHERE id = 1;").use { stmt ->
            stmt.bindBlob(1, data)
            stmt.step()
        }
    }

    private fun encodeCheckedSyncPayload(payload: SyncItemPayload, maxBytes: Int?): ByteArray {
        val data = SyncJsonCodec.encodeToBytes(payload.toJsonObject())
        val effectiveLimit = maxBytes?.let { if (it > 0) minOf(maxItemBytes, it) else maxItemBytes } ?: maxItemBytes
        if (data.size > effectiveLimit) {
            throw SyncStoreError.PayloadTooLarge(bytes = data.size, limit = effectiveLimit)
        }
        return data
    }

    private fun encodeCheckedEdgeEvent(event: SyncEdgeEvent, maxBytes: Int?): ByteArray {
        val data = SyncJsonCodec.encodeToBytes(event.toJsonObject())
        val effectiveLimit = maxBytes?.let { if (it > 0) minOf(maxItemBytes, it) else maxItemBytes } ?: maxItemBytes
        if (data.size > effectiveLimit) {
            throw SyncStoreError.PayloadTooLarge(bytes = data.size, limit = effectiveLimit)
        }
        return data
    }

    private fun <T> decodeJson(bytes: ByteArray, parser: (JsonElement) -> T): T = try {
        parser(SyncJsonCodec.parseObject(bytes))
    } catch (error: Exception) {
        throw SyncStoreError.DecodingError(error.message ?: error.javaClass.simpleName)
    }

    private fun unwrapError(error: Throwable): Throwable = when (error) {
        is SyncStoreError -> error
        is SQLiteException -> SyncStoreError.SqliteError(error.message ?: error.javaClass.simpleName, error)
        else -> error
    }

    companion object {
        private const val SCHEMA_VERSION: Int = 2
        const val SERVER_MAX_REQUEST_BODY_BYTES: Int = 2 * 1024 * 1024
        const val DEFAULT_MAX_ITEM_BYTES: Int = 2_000_000
        private const val MAX_WIRE_TEXT_BYTES: Int = 2_048
        private const val MAX_EDGE_EVENT_ID_CHARS: Int = 256
        private const val MAX_EDGE_ENTITY_ID_CHARS: Int = 512
        private const val MAX_PROPERTY_DEPTH: Int = 32
        private const val BLOB_INLINE_THRESHOLD_BYTES: Int = 512 * 1024
        private const val BLOB_CHUNK_BYTES: Long = 512L * 1024L
        private const val SCOPE_DOMAIN: String = "nuxie.sync-store.v1\u0000"

        private val CREATE_INSTALL_META_TABLE = """
            CREATE TABLE IF NOT EXISTS install_meta (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                install_id TEXT NOT NULL,
                next_n INTEGER NOT NULL,
                last_taken INTEGER NOT NULL,
                initial_distinct_id TEXT NOT NULL,
                current_distinct_id TEXT NOT NULL,
                tombstoned INTEGER NOT NULL DEFAULT 0,
                person_generation INTEGER NOT NULL DEFAULT 1,
                state_json BLOB
            );
        """.trimIndent()

        private val CREATE_OUTBOX_LOG_TABLE = """
            CREATE TABLE IF NOT EXISTS outbox_log (
                seq INTEGER PRIMARY KEY AUTOINCREMENT,
                kind TEXT NOT NULL,
                needs_sync INTEGER NOT NULL DEFAULT 0,
                needs_edge INTEGER NOT NULL DEFAULT 0,
                event_id TEXT UNIQUE,
                event_name TEXT,
                distinct_id TEXT,
                at_epoch REAL,
                sync_payload_json BLOB,
                edge_payload_json BLOB,
                wire_n INTEGER UNIQUE,
                edge_sent INTEGER NOT NULL DEFAULT 0,
                properties_already_synced INTEGER NOT NULL DEFAULT 0,
                classified INTEGER NOT NULL DEFAULT 1
            );
        """.trimIndent()

        private val CREATE_OUTBOX_SYNC_INDEX = """
            CREATE INDEX IF NOT EXISTS idx_outbox_sync
                ON outbox_log (wire_n, seq)
                WHERE needs_sync = 1;
        """.trimIndent()

        private val CREATE_OUTBOX_EDGE_INDEX = """
            CREATE INDEX IF NOT EXISTS idx_outbox_edge
                ON outbox_log (seq)
                WHERE needs_edge = 1;
        """.trimIndent()

        private val CREATE_NUX_REPORT_DEDUP_TABLE = """
            CREATE TABLE IF NOT EXISTS nux_report_dedup (
                session_id TEXT NOT NULL,
                experience TEXT NOT NULL,
                plan TEXT NOT NULL,
                report_number INTEGER NOT NULL,
                outbox_seq INTEGER NOT NULL,
                PRIMARY KEY (session_id, experience, plan, report_number)
            );
        """.trimIndent()

        private val CREATE_NUX_CAPTURED_TRACKS_TABLE = """
            CREATE TABLE IF NOT EXISTS nux_captured_tracks (
                track_id TEXT PRIMARY KEY
            );
        """.trimIndent()

        /**
         * Resolves the credential- and origin-scoped SQLite database file (`sync-<scopeHash>.db`).
         */
        fun databaseFile(directory: File, apiKey: String, baseUrl: URL): File {
            val normalizedOrigin = baseUrl.toExternalForm().trimEnd('/')
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$SCOPE_DOMAIN$normalizedOrigin\u0000$apiKey".encodeToByteArray())
            val hash = SyncHex.encode(digest)
            return File(directory, "sync-$hash.db")
        }

        private const val SYNC_HYDRATION_VERIFY_LIMIT = 8
        private const val TRUST_ROOT_FINGERPRINT_DOMAIN = "nuxie.trust-roots.v1\u0000"

        internal fun computeTrustRootFingerprint(keys: List<NuxPinnedPublicKey>): String {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(TRUST_ROOT_FINGERPRINT_DOMAIN.encodeToByteArray())
            for (key in keys) {
                digest.update((key.keyId ?: "").encodeToByteArray())
                digest.update(0)
                digest.update(key.publicKeyBytes)
                digest.update(0)
            }
            return SyncHex.encode(digest.digest())
        }

        private fun filterVerifiedPublished(
            published: SyncPublished,
            defaultEnvironment: String,
            trustRoots: List<NuxPinnedPublicKey>,
        ): SyncPublished {
            val verifiedEntries = ArrayList<SyncPublishedExperience>(published.experiences.size)
            val verifiedPublications = ArrayList<NuxPublication>(published.experiences.size)
            var dropped = published.hasDroppedEntries
            for (entry in published.experiences) {
                val publication = NuxPublication.fromSyncEntry(
                    entry = entry,
                    defaultEnvironment = defaultEnvironment,
                    trustedKeys = trustRoots,
                )
                if (publication != null) {
                    verifiedEntries.add(entry)
                    verifiedPublications.add(publication)
                } else {
                    dropped = true
                }
            }
            return published.copy(
                experiences = verifiedEntries,
                hasDroppedEntries = dropped || published.isProvisional,
                isProvisional = published.isProvisional,
                isFromOrigin = published.isFromOrigin,
            ).apply {
                verifiedCatalog = VerifiedPublishedCatalog(
                    publications = verifiedPublications,
                    defaultEnvironment = defaultEnvironment,
                    trustRoots = trustRoots,
                )
            }
        }

        private fun hydrateRowLocked(db: SQLiteConnection): Pair<SyncInstallState, SyncStateSnapshot> {
            val install = db.prepare(
                """
                SELECT install_id, next_n, last_taken, initial_distinct_id, current_distinct_id, tombstoned, person_generation
                FROM install_meta WHERE id = 1;
                """.trimIndent(),
            ).use { stmt ->
                if (!stmt.step()) {
                    throw SyncStoreError.InvalidState("Missing install_meta row")
                }
                val rawInstallId = stmt.getText(0)
                val installId = SyncUuid.parseOrNull(rawInstallId)
                    ?: throw SyncStoreError.InvalidState("Stored install_id is not a valid UUID")
                SyncInstallState(
                    installId = installId,
                    nextSequenceNumber = stmt.getLong(1),
                    lastTaken = stmt.getLong(2),
                    initialDistinctId = stmt.getText(3),
                    currentDistinctId = stmt.getText(4),
                    isTombstoned = stmt.getLong(5) != 0L,
                    personGeneration = maxOf(1uL, stmt.getLong(6).toULong()),
                )
            }

            // Read `state_json` in bounded chunks so large snapshots (> Android's 2 MiB CursorWindow)
            // always hydrate cleanly on restart.
            val stateBlob = readBlobChunked(
                db = db,
                table = "install_meta",
                column = "state_json",
                keyColumn = "id",
                keyValue = 1L,
            )
            val decodedState = if (stateBlob != null && stateBlob.isNotEmpty()) {
                val sanitized = runCatching {
                    val rawText = Charsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(stateBlob))
                        .toString()
                    StrictJsonValidator.sanitizeCatalogJson(rawText, insidePublishedObject = true)
                }.getOrNull()
                if (sanitized != null) {
                    runCatching { SyncStateSnapshot.fromJson(SyncJsonCodec.parseObject(sanitized)) }.getOrNull()
                        ?: SyncStateSnapshot(
                            installId = install.installId,
                            isTombstoned = install.isTombstoned,
                            preserveCachedDisksUntilSync = true,
                        )
                } else {
                    val fallback = runCatching { SyncStateSnapshot.fromJson(SyncJsonCodec.parseObject(stateBlob)) }.getOrNull()
                        ?: SyncStateSnapshot(installId = install.installId, isTombstoned = install.isTombstoned)
                    fallback.copy(published = null, publishedETag = null, preserveCachedDisksUntilSync = true)
                        .withReconciliationFrom(fallback)
                }
            } else {
                null
            } ?: SyncStateSnapshot(installId = install.installId, isTombstoned = install.isTombstoned)

            val state = decodedState.copy(
                installId = install.installId,
                isTombstoned = install.isTombstoned,
            ).withReconciliationFrom(decodedState)
            return install to state
        }

        private fun readBlobChunked(
            db: SQLiteConnection,
            table: String,
            column: String,
            keyColumn: String,
            keyValue: Long,
        ): ByteArray? {
            val totalLength: Long? = db.prepare(
                "SELECT length($column) FROM $table WHERE $keyColumn = ?;",
            ).use { stmt ->
                stmt.bindLong(1, keyValue)
                if (!stmt.step() || stmt.isNull(0)) null else stmt.getLong(0)
            }
            if (totalLength == null) return null
            if (totalLength == 0L) return ByteArray(0)
            if (totalLength <= BLOB_CHUNK_BYTES) {
                return db.prepare("SELECT $column FROM $table WHERE $keyColumn = ?;").use { stmt ->
                    stmt.bindLong(1, keyValue)
                    if (!stmt.step() || stmt.isNull(0)) null else stmt.getBlob(0)
                }
            }
            val output = ByteArrayOutputStream(totalLength.toInt())
            db.prepare("SELECT substr($column, ?, ?) FROM $table WHERE $keyColumn = ?;").use { stmt ->
                var offset = 1L
                while (offset <= totalLength) {
                    val remaining = totalLength - offset + 1L
                    val chunkLen = minOf(BLOB_CHUNK_BYTES, remaining)
                    stmt.reset()
                    stmt.clearBindings()
                    stmt.bindLong(1, offset)
                    stmt.bindLong(2, chunkLen)
                    stmt.bindLong(3, keyValue)
                    if (!stmt.step() || stmt.isNull(0)) break
                    val chunk = stmt.getBlob(0)
                    if (chunk.isEmpty()) break
                    output.write(chunk)
                    offset += chunk.size.toLong()
                }
            }
            return output.toByteArray()
        }

        private fun validateWireText(value: String, fieldName: String) {
            if (value.isEmpty() || '\u0000' in value || value.encodeToByteArray().size > MAX_WIRE_TEXT_BYTES) {
                throw SyncStoreError.InvalidState(
                    "Invalid $fieldName: must be non-empty, contain no NUL, and be at most $MAX_WIRE_TEXT_BYTES UTF-8 bytes",
                )
            }
        }

        private fun validateEdgeEventId(value: String) {
            if (value.isEmpty() || '\u0000' in value || value.length > MAX_EDGE_EVENT_ID_CHARS) {
                throw SyncStoreError.InvalidState(
                    "Invalid event id: must be non-empty, contain no NUL, and be at most $MAX_EDGE_EVENT_ID_CHARS characters",
                )
            }
        }

        private fun validateEdgeEntityId(value: String) {
            if ('\u0000' in value || value.length > MAX_EDGE_ENTITY_ID_CHARS) {
                throw SyncStoreError.InvalidState(
                    "Invalid entity_id: must contain no NUL and be at most $MAX_EDGE_ENTITY_ID_CHARS characters",
                )
            }
        }

        private fun validateJsonElementStrict(element: JsonElement, fieldName: String, depth: Int = 0) {
            when (element) {
                JsonNull -> Unit
                is JsonObject -> {
                    if (depth >= MAX_PROPERTY_DEPTH) {
                        throw SyncStoreError.InvalidState(
                            "Invalid $fieldName: exceeds maximum nesting depth of $MAX_PROPERTY_DEPTH",
                        )
                    }
                    for ((key, value) in element) {
                        if ('\u0000' in key) {
                            throw SyncStoreError.InvalidState("Invalid $fieldName: key contains NUL character")
                        }
                        validateJsonElementStrict(value, fieldName, depth + 1)
                    }
                }
                is JsonArray -> {
                    if (depth >= MAX_PROPERTY_DEPTH) {
                        throw SyncStoreError.InvalidState(
                            "Invalid $fieldName: exceeds maximum nesting depth of $MAX_PROPERTY_DEPTH",
                        )
                    }
                    element.forEach { validateJsonElementStrict(it, fieldName, depth + 1) }
                }
                is JsonPrimitive -> {
                    if (element.isString) {
                        if ('\u0000' in element.content) {
                            throw SyncStoreError.InvalidState("Invalid $fieldName: string value contains NUL character")
                        }
                    } else if (element.content != "true" && element.content != "false") {
                        val numeric = element.doubleOrNull
                        if (numeric == null || !numeric.isFinite()) {
                            throw SyncStoreError.InvalidState(
                                "Invalid $fieldName: numeric value must be finite (${element.content})",
                            )
                        }
                    }
                }
            }
        }

        private fun validatePropertyMutationMap(obj: JsonObject, fieldName: String) {
            for (key in obj.keys) {
                validateWireText(key, "$fieldName key")
            }
            validateJsonElementStrict(obj, fieldName, depth = 0)
        }

        private fun validateEventPropertiesStrict(properties: JsonObject) {
            validateJsonElementStrict(properties, "event properties", depth = 0)
            for (specialKey in listOf("\$set", "\$set_once")) {
                val special = properties[specialKey]
                if (special != null && special !is JsonNull) {
                    val map = special as? JsonObject
                        ?: throw SyncStoreError.InvalidState("Invalid event $specialKey: must be a JSON object")
                    for (key in map.keys) {
                        validateWireText(key, "$specialKey key")
                    }
                }
            }
        }

        private fun validateSyncPayloadInput(payload: SyncItemPayload) {
            when (payload) {
                is SyncItemPayload.Identify -> validateWireText(payload.id, "identify id")
                is SyncItemPayload.Reset -> validateWireText(payload.id, "reset id")
                is SyncItemPayload.Event -> {
                    validateWireText(payload.name, "event name")
                    validateEventPropertiesStrict(payload.properties)
                }
                is SyncItemPayload.SetProperties -> {
                    validatePropertyMutationMap(payload.set, "set properties")
                    validatePropertyMutationMap(payload.setOnce, "set_once properties")
                }
                is SyncItemPayload.Nux -> Unit
            }
        }

        private fun buildSyncEventPayload(
            event: SyncEdgeEvent,
            edgeSent: Boolean,
            propertiesAlreadySynced: Boolean,
        ): SyncItemPayload.Event {
            var props = if (propertiesAlreadySynced && ("\$set" in event.properties || "\$set_once" in event.properties)) {
                JsonObject(event.properties.filterKeys { it != "\$set" && it != "\$set_once" })
            } else {
                event.properties
            }
            if (!edgeSent) {
                props = mergeFallbackMetadata(props, value = event.value, entityId = event.entityId)
            }
            return SyncItemPayload.Event(
                name = event.event,
                atMillis = event.atMillis,
                properties = props,
                edgeSent = edgeSent,
            )
        }

        private fun mergeFallbackMetadata(
            properties: JsonObject,
            value: Double?,
            entityId: String?,
        ): JsonObject {
            if (value == null && entityId == null) return properties
            val merged = LinkedHashMap<String, JsonElement>(properties.size + 2)
            merged.putAll(properties)
            if (value != null && "value" !in merged) {
                merged["value"] = JsonPrimitive(value)
            }
            if (entityId != null && "entity_id" !in merged) {
                merged["entity_id"] = JsonPrimitive(entityId)
            }
            return JsonObject(merged)
        }

        private fun extractPropertyMutations(properties: JsonObject): Pair<JsonObject, JsonObject> {
            val setObj = (properties["\$set"] as? JsonObject) ?: JsonObject(emptyMap())
            val setOnceObj = (properties["\$set_once"] as? JsonObject) ?: JsonObject(emptyMap())
            return setObj to setOnceObj
        }

        internal fun validateNuxReportInput(
            sessionId: String,
            experience: String,
            plan: String,
            kind: SyncNuxSaidKind,
            saidExperience: String?,
            saidPlan: String?,
            said: ByteArray,
        ) {
            fun isValidKey(value: String): Boolean = value.isNotEmpty() && '\u0000' !in value
            fun isValidWireText(value: String): Boolean =
                isValidKey(value) && value.encodeToByteArray().size <= MAX_WIRE_TEXT_BYTES

            if (!isValidKey(sessionId) || !isValidKey(experience) || !isValidKey(plan)) {
                throw SyncStoreError.InvalidState("Nux report dedup key fields must be non-empty without NUL")
            }
            val headerLen = SyncNuxSaidKind.CONVERSATION_HEADER_LENGTH
            if (said.size <= headerLen) {
                throw SyncStoreError.InvalidState("Nux report said payload is truncated")
            }
            val version = (said[5].toInt() and 0xFF) or ((said[6].toInt() and 0xFF) shl 8)
            val magicMatches = said[0] == SyncNuxSaidKind.CONVERSATION_MAGIC[0] &&
                said[1] == SyncNuxSaidKind.CONVERSATION_MAGIC[1] &&
                said[2] == SyncNuxSaidKind.CONVERSATION_MAGIC[2] &&
                said[3] == SyncNuxSaidKind.CONVERSATION_MAGIC[3]
            if (!magicMatches ||
                said[4] != SyncNuxSaidKind.CONVERSATION_SAID_KIND_BYTE ||
                version != SyncNuxSaidKind.CONVERSATION_VERSION
            ) {
                throw SyncStoreError.InvalidState("Nux report said payload has invalid conversation header or version")
            }
            if (said[headerLen] != kind.wireTag) {
                throw SyncStoreError.InvalidState(
                    "Nux report said payload tag (${said[headerLen].toInt() and 0xFF}) does not match kind ${kind.wireName}",
                )
            }
            when (kind) {
                SyncNuxSaidKind.WORD -> {
                    if (saidExperience != null || saidPlan != null) {
                        throw SyncStoreError.InvalidState("Nux word report must not include experience or plan")
                    }
                }
                SyncNuxSaidKind.START,
                SyncNuxSaidKind.TOLD,
                -> {
                    if (saidExperience == null || !isValidWireText(saidExperience) || saidExperience != experience ||
                        saidPlan == null || !isValidWireText(saidPlan) || saidPlan != plan
                    ) {
                        throw SyncStoreError.InvalidState(
                            "Nux ${kind.wireName} report requires matching valid experience and plan",
                        )
                    }
                }
                SyncNuxSaidKind.OPENED -> {
                    if (saidExperience == null || !isValidWireText(saidExperience) || saidExperience != experience ||
                        saidPlan != null
                    ) {
                        throw SyncStoreError.InvalidState(
                            "Nux opened report requires matching valid experience and no plan",
                        )
                    }
                }
                SyncNuxSaidKind.SAVED,
                SyncNuxSaidKind.NOTE,
                SyncNuxSaidKind.SEND,
                SyncNuxSaidKind.ENDING,
                -> {
                    if (saidExperience == null || !isValidWireText(saidExperience) || saidExperience != experience) {
                        throw SyncStoreError.InvalidState(
                            "Nux ${kind.wireName} report requires matching valid experience",
                        )
                    }
                    if (saidPlan != null && (!isValidWireText(saidPlan) || saidPlan != plan)) {
                        throw SyncStoreError.InvalidState(
                            "Nux ${kind.wireName} report plan must match originating plan",
                        )
                    }
                }
            }
        }
    }
}

// MARK: - SQLiteConnection Extension Helpers

private fun SQLiteConnection.execute(sql: String) {
    prepare(sql).use { it.step() }
}

private fun SQLiteConnection.queryLong(sql: String): Long = prepare(sql).use { stmt ->
    check(stmt.step()) { "Expected a row from: $sql" }
    stmt.getLong(0)
}

private fun SQLiteConnection.queryExists(sql: String): Boolean = prepare(sql).use { stmt ->
    stmt.step()
}

private inline fun <T> SQLiteConnection.immediateTransaction(block: () -> T): T {
    execute("BEGIN IMMEDIATE;")
    return try {
        block().also { execute("COMMIT;") }
    } catch (failure: Throwable) {
        runCatching { execute("ROLLBACK;") }
        throw failure
    }
}

private fun SQLiteStatement.bindOptionalText(index: Int, value: String?) {
    if (value != null) bindText(index, value) else bindNull(index)
}

private fun SQLiteStatement.bindOptionalBlob(index: Int, value: ByteArray?) {
    if (value != null) bindBlob(index, value) else bindNull(index)
}
