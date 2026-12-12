package ai.nuxie.sdk.primer

import ai.nuxie.sdk.network.HttpTransport
import ai.nuxie.sdk.sync.EnqueuedNuxReport
import ai.nuxie.sdk.sync.HeldCopy
import ai.nuxie.sdk.sync.ScopedHaveProvider
import ai.nuxie.sdk.sync.SyncCallId
import ai.nuxie.sdk.sync.SyncCallResponse
import ai.nuxie.sdk.sync.SyncFacts
import ai.nuxie.sdk.sync.SyncHex
import ai.nuxie.sdk.sync.SyncInstallState
import ai.nuxie.sdk.sync.SyncNuxSaidKind
import ai.nuxie.sdk.sync.SyncPlanAnswer
import ai.nuxie.sdk.sync.SyncPublished
import ai.nuxie.sdk.sync.SyncPublishedAsset
import ai.nuxie.sdk.sync.SyncPublishedExperience
import ai.nuxie.sdk.sync.SyncPublishedFile
import ai.nuxie.sdk.sync.SyncPublishedManifest
import ai.nuxie.sdk.sync.SyncRecord
import ai.nuxie.sdk.sync.SyncStateSnapshot
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onSubscription

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun nuxAskBytes(hasCopy: Boolean, payload: ByteArray = ByteArray(0)): ByteArray {
    val header = byteArrayOf(
        0x50, 0x52, 0x4D, 0x43, // "PRMC"
        0x06,                   // ask_if_current
        0x00, 0x01,             // version
        if (hasCopy) 0x01 else 0x00,
    )
    return if (hasCopy) header + (if (payload.isEmpty()) byteArrayOf(0x01) else payload) else header
}

internal fun samplePublication(
    experienceId: String = "exp_1",
    planBytes: ByteArray = "plan-v1".encodeToByteArray(),
    viewsBytes: ByteArray = "views-v1".encodeToByteArray(),
    assets: List<Pair<String, ByteArray>> = emptyList(),
    versionNumber: Int = 1,
): PrimerPublication = PrimerPublication(
    schema = PrimerPublication.SUPPORTED_SCHEMA,
    experienceId = experienceId,
    experienceVersionId = "${experienceId}_v$versionNumber",
    versionNumber = versionNumber,
    environment = "live",
    appPlatformId = "plat_android",
    buildId = "build_$versionNumber",
    plan = PrimerPublication.File(
        key = "$experienceId/plan-$versionNumber.bin",
        sha256 = sha256Hex(planBytes),
        sizeBytes = planBytes.size.toLong(),
    ),
    views = PrimerPublication.File(
        key = "$experienceId/views-$versionNumber.bin",
        sha256 = sha256Hex(viewsBytes),
        sizeBytes = viewsBytes.size.toLong(),
    ),
    assets = assets.mapIndexed { idx, (path, bytes) ->
        PrimerPublication.Asset(
            path = path,
            kind = "image",
            key = "$experienceId/asset-$idx.bin",
            sha256 = sha256Hex(bytes),
            sizeBytes = bytes.size.toLong(),
            contentType = "image/png",
        )
    },
)

internal class FakeHttpAssetTransport(
    private val filesByPath: MutableMap<String, ByteArray> = linkedMapOf(),
    @Volatile var failAll: Boolean = false,
) : HttpTransport {
    val requestedPaths = CopyOnWriteArrayList<String>()

    fun register(publication: PrimerPublication, planBytes: ByteArray, viewsBytes: ByteArray, assets: Map<String, ByteArray> = emptyMap()) {
        filesByPath["/nux/${publication.plan.key}"] = planBytes
        filesByPath["/nux/${publication.views.key}"] = viewsBytes
        for (asset in publication.assets) {
            assets[asset.path]?.let { filesByPath["/nux/${asset.key}"] = it }
        }
    }

    override fun execute(request: HttpTransport.Request): HttpTransport.Response {
        val path = request.url.path
        requestedPaths.add(path)
        if (failAll) return HttpTransport.Response(statusCode = 503, body = ByteArray(0))
        val bytes = filesByPath[path] ?: return HttpTransport.Response(statusCode = 404, body = ByteArray(0))
        return HttpTransport.Response(statusCode = 200, body = bytes)
    }
}

internal class FakePrimerMachineSession(
    private val starts: Set<String> = setOf("app_opened"),
    initialDisk: ByteArray = "initial".encodeToByteArray(),
) : PrimerMachineSession {
    var endedByFault: Boolean = false
    var closed: Boolean = false
    var openRecord: Boolean = false
    var currentDisk: ByteArray = initialDisk.copyOf()
    var restoredBytes: ByteArray? = null
    var askPayload: ByteArray? = nuxAskBytes(hasCopy = false)
    var heldCopyValue: PrimerMachineHeldCopy? = null
    val queuedReports = mutableListOf<PrimerMachineReportSaid>()
    val pendingCalls = LinkedHashMap<PrimerMachineCallID, Pair<ByteArray, PrimerMachineCallArrivalJson>>()
    val pendingTracks = mutableListOf<PrimerMachineTrack>()

    val presenceLog = mutableListOf<Pair<Boolean, Long>>()
    val onlineLog = mutableListOf<Boolean>()
    val clearLog = mutableListOf<Boolean>()
    val clockLog = mutableListOf<PrimerClock>()
    val answersReceived = mutableListOf<ByteArray>()
    val takenThroughLog = mutableListOf<ULong>()
    val askedReceived = mutableListOf<Pair<PrimerMachineCallID, ByteArray>>()
    val offlineReplies = mutableListOf<PrimerMachineCallID>()
    var reachedCount = 0
    var sayCount = 0

    var onAnswer: ((FakePrimerMachineSession, ByteArray) -> Unit)? = null
    var onTaken: ((FakePrimerMachineSession, ULong) -> Unit)? = null
    var onAsked: ((FakePrimerMachineSession, PrimerMachineCallID, ByteArray) -> PrimerMachineAskedResult)? = null
    var onRestore: ((FakePrimerMachineSession, ByteArray) -> Unit)? = null

    private var _told = PrimerMachineTold()
    override val told: PrimerMachineTold
        get() = _told

    private fun checkNotEnded() {
        if (endedByFault) throw PrimerMachineError.Ended()
    }

    override fun startEvents(): Set<String> = starts

    override fun recordOpen(): Boolean {
        checkNotEnded()
        return openRecord
    }

    override fun restore(bytes: ByteArray) {
        restoredBytes = bytes.copyOf()
        currentDisk = bytes.copyOf()
        onRestore?.invoke(this, bytes)
    }

    override fun disk(): ByteArray = currentDisk.copyOf()

    override fun setClock(clock: PrimerClock, nowMillis: Long) {
        checkNotEnded()
        clockLog.add(clock)
    }

    override fun setOnline(online: Boolean, nowMillis: Long) {
        checkNotEnded()
        _told = _told.copy(online = online)
        onlineLog.add(online)
    }

    override fun setClear(clear: Boolean, nowMillis: Long) {
        checkNotEnded()
        _told = _told.copy(clear = clear)
        clearLog.add(clear)
    }

    override fun setPresence(here: Boolean, nowMillis: Long) {
        checkNotEnded()
        _told = _told.copy(here = here)
        presenceLog.add(here to nowMillis)
    }

    override fun askIfCurrent(): ByteArray? {
        checkNotEnded()
        return askPayload?.copyOf()
    }

    override fun answer(bytes: ByteArray) {
        checkNotEnded()
        answersReceived.add(bytes.copyOf())
        onAnswer?.invoke(this, bytes)
    }

    override fun reached() {
        checkNotEnded()
        reachedCount += 1
    }

    override fun say() {
        checkNotEnded()
        sayCount += 1
    }

    override fun reportSaids(): List<PrimerMachineReportSaid> {
        checkNotEnded()
        return queuedReports.map { PrimerMachineReportSaid(it.number, it.kind, it.bytes) }
    }

    override fun heldCopy(): PrimerMachineHeldCopy? {
        checkNotEnded()
        return heldCopyValue
    }

    override fun taken(through: ULong) {
        checkNotEnded()
        takenThroughLog.add(through)
        queuedReports.removeAll { it.number <= through }
        onTaken?.invoke(this, through)
    }

    override fun callAsks(): List<PrimerMachineCallAsk> {
        checkNotEnded()
        return pendingCalls.entries.map { (id, pair) -> PrimerMachineCallAsk(id, pair.first) }
    }

    override fun callArrivalJson(call: PrimerMachineCallID): PrimerMachineCallArrivalJson {
        checkNotEnded()
        return pendingCalls[call]?.second ?: throw PrimerMachineError.UnknownCall()
    }

    override fun asked(call: PrimerMachineCallID, answer: ByteArray, nowMillis: Long): PrimerMachineAskedResult {
        checkNotEnded()
        if (call !in pendingCalls) throw PrimerMachineError.UnknownCall()
        askedReceived.add(call to answer.copyOf())
        val result = onAsked?.invoke(this, call, answer) ?: PrimerMachineAskedResult.REPLIED
        if (result == PrimerMachineAskedResult.REPLIED) {
            pendingCalls.remove(call)
        }
        return result
    }

    override fun replyOffline(call: PrimerMachineCallID, nowMillis: Long) {
        checkNotEnded()
        if (call !in pendingCalls) throw PrimerMachineError.UnknownCall()
        offlineReplies.add(call)
        pendingCalls.remove(call)
    }

    override fun hostFault(nowMillis: Long) {
        endedByFault = true
        openRecord = false
    }

    override fun tracks(): List<PrimerMachineTrack> = pendingTracks.toList()

    override fun close() {
        closed = true
    }
}

internal fun syncPublishedOf(
    publications: List<PrimerPublication>,
    tag: String = "tag-1",
    assetBaseUrl: String? = TEST_ASSET_BASE.toString(),
): SyncPublished = SyncPublished(
    tag = tag,
    assetBaseUrl = assetBaseUrl,
    experiences = publications.map { pub ->
        SyncPublishedExperience(
            experience = pub.experienceId,
            version = pub.experienceVersionId,
            manifest = SyncPublishedManifest(
                schema = pub.schema,
                plan = SyncPublishedFile(pub.plan.key, pub.plan.sha256, pub.plan.sizeBytes),
                views = SyncPublishedFile(pub.views.key, pub.views.sha256, pub.views.sizeBytes),
                assets = pub.assets.map { asset ->
                    SyncPublishedAsset(
                        path = asset.path,
                        kind = asset.kind,
                        key = asset.key,
                        sha256 = asset.sha256,
                        sizeBytes = asset.sizeBytes,
                        contentType = asset.contentType,
                    )
                },
                experienceId = pub.experienceId,
                experienceVersionId = pub.experienceVersionId,
                versionNumber = pub.versionNumber,
                environment = pub.environment,
                appPlatformId = pub.appPlatformId,
                buildId = pub.buildId,
            ),
        )
    },
)

internal class FakePrimerSyncChannel(
    initialInstallId: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111"),
    initialDistinctId: String = "anon_test",
    override val defaultPublicationEnvironment: String = "live",
    override val fallbackAssetBaseUrl: URL? = URL("https://cdn.nuxie.test/nux/"),
) : PrimerSyncChannel {
    private var sequenceCounter: ULong = 0uL
    private var outboxSequence: Long = 0L
    private var install: SyncInstallState = SyncInstallState(
        installId = initialInstallId,
        nextSequenceNumber = 1L,
        lastTaken = 0L,
        initialDistinctId = initialDistinctId,
        currentDistinctId = initialDistinctId,
        isTombstoned = false,
        personGeneration = 1uL,
    )

    private val _state = MutableStateFlow(
        SyncStateSnapshot(
            installId = initialInstallId,
            distinctId = initialDistinctId,
            stateSequence = 0uL,
            facts = SyncFacts(revision = 0L),
            published = null,
            records = emptyList(),
            answers = emptyMap(),
        ),
    )
    override val state: StateFlow<SyncStateSnapshot> = _state

    private val updates = MutableSharedFlow<SyncStateSnapshot>(extraBufferCapacity = 64)

    var haveProvider: ScopedHaveProvider? = null
        private set
    var haveProviderOwner: UUID? = null
        private set

    data class EnqueuedCall(
        val sessionId: String,
        val experience: String,
        val plan: String,
        val reportNumber: ULong,
        val kind: SyncNuxSaidKind,
        val saidExperience: String?,
        val saidPlan: String?,
        val said: ByteArray,
        val ifInstallId: UUID,
        val ifDistinctIds: List<String>,
    )

    data class PrunedCall(
        val sessionId: String,
        val experience: String,
        val plan: String,
        val through: ULong,
        val ifInstallId: UUID,
    )

    data class ServerCallInvocation(
        val experience: String,
        val callId: SyncCallId,
        val send: String,
        val argumentsJson: String,
        val ifInstallId: UUID,
        val ifDistinctIds: List<String>,
    )

    data class SyncRequest(
        val open: Boolean?,
        val forceFullSync: Boolean,
        val have: Map<String, HeldCopy>?,
    )

    val enqueuedReports = CopyOnWriteArrayList<EnqueuedCall>()
    val takenReports = LinkedHashSet<String>()
    val prunedDedup = CopyOnWriteArrayList<PrunedCall>()
    val syncRequests = CopyOnWriteArrayList<SyncRequest>()
    val serverCalls = CopyOnWriteArrayList<ServerCallInvocation>()

    var enqueueHandler: (suspend (EnqueuedCall) -> EnqueuedNuxReport)? = null
    var areTakenHandler: (suspend (String, String, String, ULong, Boolean, UUID) -> Boolean)? = null
    var syncHandler: (suspend (open: Boolean?, forceFullSync: Boolean, have: Map<String, HeldCopy>?) -> SyncStateSnapshot)? = null
    var callServerHandler: (suspend (ServerCallInvocation) -> SyncCallResponse)? = null

    fun setInstallState(next: SyncInstallState) {
        install = next
        _state.value = _state.value.copy(
            installId = next.installId,
            distinctId = next.currentDistinctId,
            isTombstoned = next.isTombstoned,
        )
    }

    fun emitSnapshot(
        published: SyncPublished? = _state.value.published,
        assetBaseUrl: URL? = _state.value.assetBaseUrl,
        records: List<SyncRecord> = _state.value.records,
        answers: Map<String, SyncPlanAnswer> = _state.value.answers,
        answersSyncSequence: ULong = _state.value.answersSyncSequence,
        answersHave: Map<String, HeldCopy> = _state.value.answersHave,
        answersOmittedHave: Boolean = _state.value.answersOmittedHave,
        isTombstoned: Boolean = _state.value.isTombstoned,
        installOverride: SyncInstallState = install,
        stateSequenceOverride: ULong? = null,
    ): SyncStateSnapshot {
        install = installOverride
        val seq = stateSequenceOverride ?: (++sequenceCounter)
        val snap = SyncStateSnapshot(
            installId = installOverride.installId,
            distinctId = installOverride.currentDistinctId,
            stateSequence = seq,
            facts = _state.value.facts,
            published = published,
            assetBaseUrl = assetBaseUrl,
            records = records,
            answers = answers,
            answersSyncSequence = answersSyncSequence,
            answersHave = answersHave,
            answersOmittedHave = answersOmittedHave,
            isTombstoned = isTombstoned,
        )
        _state.value = snap
        updates.tryEmit(snap)
        return snap
    }

    override suspend fun currentState(): SyncStateSnapshot = _state.value

    override suspend fun installState(): SyncInstallState = install

    override fun stateUpdates(replayCurrent: Boolean): Flow<SyncStateSnapshot> =
        if (replayCurrent) {
            updates.onSubscription { emit(_state.value) }
        } else {
            updates
        }

    override fun setHaveProvider(provider: ScopedHaveProvider?, owner: UUID?) {
        if (provider == null) {
            if (owner == null || haveProviderOwner == owner) {
                haveProvider = null
                haveProviderOwner = null
            }
        } else {
            haveProvider = provider
            haveProviderOwner = owner
        }
    }

    override suspend fun enqueueNuxReport(
        sessionId: String,
        experience: String,
        plan: String,
        reportNumber: ULong,
        kind: SyncNuxSaidKind,
        saidExperience: String?,
        saidPlan: String?,
        said: ByteArray,
        ifInstallId: UUID,
        ifDistinctIds: List<String>,
    ): EnqueuedNuxReport {
        val call = EnqueuedCall(
            sessionId = sessionId,
            experience = experience,
            plan = plan,
            reportNumber = reportNumber,
            kind = kind,
            saidExperience = saidExperience,
            saidPlan = saidPlan,
            said = said.copyOf(),
            ifInstallId = ifInstallId,
            ifDistinctIds = ifDistinctIds,
        )
        enqueuedReports.add(call)
        enqueueHandler?.let { return it(call) }
        val key = "$sessionId:$experience:$plan:$reportNumber"
        val isNew = takenReports.add(key)
        val seq = if (isNew) ++outboxSequence else outboxSequence
        return EnqueuedNuxReport(
            outboxSequence = seq,
            didInsert = isNew,
            isPending = true,
        )
    }

    override suspend fun areNuxReportsTaken(
        sessionId: String,
        experience: String,
        plan: String,
        through: ULong,
        expectAnySyncItem: Boolean,
        ifInstallId: UUID,
    ): Boolean {
        areTakenHandler?.let {
            return it(sessionId, experience, plan, through, expectAnySyncItem, ifInstallId)
        }
        return ifInstallId == install.installId
    }

    override suspend fun pruneNuxReportDedup(
        sessionId: String,
        experience: String,
        plan: String,
        through: ULong,
        ifInstallId: UUID,
    ) {
        prunedDedup.add(PrunedCall(sessionId, experience, plan, through, ifInstallId))
    }

    override suspend fun sync(open: Boolean?, forceFullSync: Boolean): SyncStateSnapshot {
        val scoped = haveProvider?.invoke()
        val currentHave: Map<String, HeldCopy> = if (scoped != null && scoped.matches(install.installId, install.currentDistinctId)) {
            scoped.copies.associateBy { it.experience }
        } else {
            emptyMap()
        }
        syncRequests.add(SyncRequest(open = open, forceFullSync = forceFullSync, have = currentHave))
        syncHandler?.let { handler ->
            val next = handler(open, forceFullSync, currentHave)
            _state.value = next
            updates.tryEmit(next)
            return next
        }
        val seq = ++sequenceCounter
        val next = _state.value.copy(
            stateSequence = seq,
            answersSyncSequence = seq,
            answersHave = currentHave,
            answersOmittedHave = false,
        )
        _state.value = next
        updates.tryEmit(next)
        return next
    }

    override suspend fun callServer(
        experience: String,
        callId: SyncCallId,
        send: String,
        argumentsJson: String,
        ifInstallId: UUID,
        ifDistinctIds: List<String>,
    ): SyncCallResponse {
        val inv = ServerCallInvocation(
            experience = experience,
            callId = callId,
            send = send,
            argumentsJson = argumentsJson,
            ifInstallId = ifInstallId,
            ifDistinctIds = ifDistinctIds,
        )
        serverCalls.add(inv)
        callServerHandler?.let { return it(inv) }
        return SyncCallResponse(
            nowMillis = 10_000L,
            asked = SyncHex.encode("asked-ok".encodeToByteArray()),
            statusCode = 200,
            retryAfterMillis = null,
        )
    }
}

internal class FakePrimerTrackService(
    private val handler: suspend (PrimerTrack) -> Boolean = { true },
) : PrimerTrackService {
    val captured = CopyOnWriteArrayList<PrimerTrack>()

    override suspend fun capture(track: PrimerTrack): Boolean {
        val ok = handler(track)
        if (ok) captured.add(track)
        return ok
    }
}

internal class FakePrimerRecordEdge(
    val session: PrimerMachineSession,
    private val keepDisk: ((ByteArray) -> Boolean)? = null,
) : PrimerRecordEdge {
    var closed: Boolean = false
        private set

    override suspend fun <T> server(
        nowMillis: Long,
        admitted: () -> Boolean,
        block: (PrimerMachineSession) -> T,
    ): PrimerEdgeDelivery<T> {
        if (!admitted()) return PrimerEdgeDelivery.Dropped
        val result = block(session)
        keepDisk?.invoke(session.disk())
        return PrimerEdgeDelivery.Delivered(result)
    }

    override suspend fun close() {
        closed = true
    }
}

internal class FakePrimerRecordPresenter(
    private val request: PrimerRecordPresenterRequest? = null,
    private val startBehavior: suspend (FakePrimerRecordPresenter, PrimerRecordStart, FakePrimerRecordEdge) -> Unit = { presenter, _, edge ->
        (edge.session as? FakePrimerMachineSession)?.openRecord = true
        presenter.updateStatus(PrimerRecordStatus.OPEN)
    },
) : PrimerRecordPresenter {
    private var _status: PrimerRecordStatus = PrimerRecordStatus.NOT_STARTED
    override val status: PrimerRecordStatus
        get() = _status

    private var _screenClaim: PrimerScreenClaim = PrimerScreenClaim()
    override val screenClaim: PrimerScreenClaim
        get() = _screenClaim

    override var blocked: Boolean = true
        set(value) {
            field = value
            blockedLog.add(value)
        }

    override var hearsPresence: Boolean = true
    override var admitsWakes: () -> Boolean = { true }
    override var onStatusChanged: (() -> Unit)? = null
    override var onScreenClaimChanged: (() -> Unit)? = null

    val blockedLog = mutableListOf<Boolean>()
    val worldWords = mutableListOf<PrimerMachineWorldWord>()
    val receivedPresences = mutableListOf<PrimerPresenceNotice>()
    val toldPresenceTimestamps = mutableListOf<Long>()
    var startedWith: PrimerRecordStart? = null
    var endedCount: Int = 0
    var dismissPresentedCount: Int = 0
    var onDismissPresented: (suspend (FakePrimerRecordPresenter) -> Unit)? = null
    var edge: FakePrimerRecordEdge? = null

    override val lastWaitingPresenceHere: Boolean?
        get() = receivedPresences.lastOrNull()?.here

    fun updateStatus(next: PrimerRecordStatus) {
        _status = next
        onStatusChanged?.invoke()
    }

    fun updateScreenClaim(wants: Boolean, showing: Boolean) {
        _screenClaim = PrimerScreenClaim(wants = wants, showing = showing)
        onScreenClaimChanged?.invoke()
    }

    override fun receivePresence(here: Boolean, atMillis: Long): Long? {
        if (receivedPresences.lastOrNull()?.here == here) return null
        receivedPresences.add(PrimerPresenceNotice(here = here, atMillis = atMillis))
        return atMillis
    }

    override suspend fun tellPresences(receivedAtMillis: Long) {
        toldPresenceTimestamps.add(receivedAtMillis)
    }

    override fun world(word: PrimerMachineWorldWord) {
        worldWords.add(word)
    }

    override suspend fun <T> server(
        admitted: () -> Boolean,
        block: (PrimerMachineSession, Long) -> T,
    ): PrimerPresenterDelivery<T> {
        val currentEdge = edge ?: return PrimerPresenterDelivery.Unavailable
        if (!admitted()) return PrimerPresenterDelivery.Dropped
        val result = block(currentEdge.session, 1_000L)
        request?.keepDisk?.invoke(currentEdge.session.disk())
        return PrimerPresenterDelivery.Delivered(result)
    }

    override suspend fun start(
        beginning: PrimerRecordStart,
        lend: ((PrimerMachineSession) -> PrimerRecordEdge) -> PrimerRecordEdge,
    ) {
        startedWith = beginning
        val created = lend { session -> FakePrimerRecordEdge(session, request?.keepDisk) } as FakePrimerRecordEdge
        edge = created
        startBehavior(this, beginning, created)
    }

    override suspend fun dismissPresented() {
        dismissPresentedCount += 1
        onDismissPresented?.invoke(this) ?: end()
    }

    override fun end() {
        endedCount += 1
        if (_screenClaim.showing) {
            _screenClaim = PrimerScreenClaim(wants = false, showing = false)
            onScreenClaimChanged?.invoke()
        }
        if (!_status.isFinal) {
            _status = PrimerRecordStatus.ENDED
            onStatusChanged?.invoke()
        }
    }
}

internal fun testServices(
    directory: java.io.File,
    httpTransport: FakeHttpAssetTransport = FakeHttpAssetTransport(),
    syncChannel: PrimerSyncChannel? = null,
    trackService: PrimerTrackService? = null,
    storeService: PrimerStoreService = PrimerNoStore,
    install: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111"),
    ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO,
): PrimerExperienceServices = PrimerExperienceServices(
    directory = directory,
    files = PrimerFiles(
        directory = java.io.File(directory, "files"),
        transport = httpTransport,
        ioDispatcher = ioDispatcher,
    ),
    install = install,
    store = storeService,
    tracks = trackService,
    syncChannel = syncChannel,
)

internal val TEST_ASSET_BASE: URI = URI("https://cdn.nuxie.test/nux/")
