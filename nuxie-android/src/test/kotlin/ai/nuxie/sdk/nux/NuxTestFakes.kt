package ai.nuxie.sdk.nux

import ai.nuxie.sdk.network.HttpTransport
import java.io.ByteArrayInputStream
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun nuxAskBytes(hasCopy: Boolean, payload: ByteArray = ByteArray(0)): ByteArray {
    val header = byteArrayOf(
        0x4E, 0x55, 0x58, 0x43, // "NUXC"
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
): NuxPublication = NuxPublication(
    schema = NuxPublication.SUPPORTED_SCHEMA,
    experienceId = experienceId,
    experienceVersionId = "${experienceId}_v$versionNumber",
    versionNumber = versionNumber,
    environment = "live",
    appPlatformId = "plat_android",
    buildId = "build_$versionNumber",
    plan = NuxPublication.File(
        key = "$experienceId/plan-$versionNumber.bin",
        sha256 = sha256Hex(planBytes),
        sizeBytes = planBytes.size.toLong(),
    ),
    views = NuxPublication.File(
        key = "$experienceId/views-$versionNumber.bin",
        sha256 = sha256Hex(viewsBytes),
        sizeBytes = viewsBytes.size.toLong(),
    ),
    assets = assets.mapIndexed { idx, (path, bytes) ->
        NuxPublication.Asset(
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

    fun register(publication: NuxPublication, planBytes: ByteArray, viewsBytes: ByteArray, assets: Map<String, ByteArray> = emptyMap()) {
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

internal class FakeNuxMachineSession(
    private val starts: Set<String> = setOf("app_opened"),
    initialDisk: ByteArray = "initial".encodeToByteArray(),
) : NuxMachineSession {
    var endedByFault: Boolean = false
    var closed: Boolean = false
    var openRecord: Boolean = false
    var currentDisk: ByteArray = initialDisk.copyOf()
    var restoredBytes: ByteArray? = null
    var askPayload: ByteArray? = nuxAskBytes(hasCopy = false)
    val queuedReports = ArrayDeque<ByteArray>()
    val pendingCalls = LinkedHashMap<NuxMachineCallID, Pair<ByteArray, ByteArray>>() // call -> (askBytes, arrivalBytes)
    val pendingTracks = mutableListOf<NuxMachineTrack>()

    val presenceLog = mutableListOf<Pair<Boolean, Long>>()
    val onlineLog = mutableListOf<Boolean>()
    val clearLog = mutableListOf<Boolean>()
    val clockLog = mutableListOf<NuxClock>()
    val answersReceived = mutableListOf<ByteArray>()
    val takenReceived = mutableListOf<ByteArray>()
    val askedReceived = mutableListOf<Pair<NuxMachineCallID, ByteArray>>()
    val offlineReplies = mutableListOf<NuxMachineCallID>()
    var reachedCount = 0
    var sayCount = 0

    var onAnswer: ((FakeNuxMachineSession, ByteArray) -> Unit)? = null
    var onTaken: ((FakeNuxMachineSession, ByteArray) -> Unit)? = null
    var onAsked: ((FakeNuxMachineSession, NuxMachineCallID, ByteArray) -> NuxMachineAskedResult)? = null
    var onRestore: ((FakeNuxMachineSession, ByteArray) -> Unit)? = null

    private var _told = NuxMachineTold()
    override val told: NuxMachineTold
        get() = _told

    private fun checkNotEnded() {
        if (endedByFault) throw NuxMachineError.Ended()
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

    override fun setClock(clock: NuxClock, nowMillis: Long) {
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

    override fun reports(): List<ByteArray> {
        checkNotEnded()
        return queuedReports.map { it.copyOf() }
    }

    override fun taken(bytes: ByteArray) {
        checkNotEnded()
        takenReceived.add(bytes.copyOf())
        if (queuedReports.isNotEmpty()) queuedReports.removeFirst()
        onTaken?.invoke(this, bytes)
    }

    override fun callAsks(): List<NuxMachineCallAsk> {
        checkNotEnded()
        return pendingCalls.entries.map { (id, pair) -> NuxMachineCallAsk(id, pair.first) }
    }

    override fun callArrival(call: NuxMachineCallID): ByteArray {
        checkNotEnded()
        return pendingCalls[call]?.second?.copyOf() ?: throw NuxMachineError.UnknownCall()
    }

    override fun asked(call: NuxMachineCallID, answer: ByteArray, nowMillis: Long): NuxMachineAskedResult {
        checkNotEnded()
        if (call !in pendingCalls) throw NuxMachineError.UnknownCall()
        askedReceived.add(call to answer.copyOf())
        val result = onAsked?.invoke(this, call, answer) ?: NuxMachineAskedResult.REPLIED
        if (result == NuxMachineAskedResult.REPLIED) {
            pendingCalls.remove(call)
        }
        return result
    }

    override fun replyOffline(call: NuxMachineCallID, nowMillis: Long) {
        checkNotEnded()
        if (call !in pendingCalls) throw NuxMachineError.UnknownCall()
        offlineReplies.add(call)
        pendingCalls.remove(call)
    }

    override fun hostFault(nowMillis: Long) {
        endedByFault = true
        openRecord = false
    }

    override fun tracks(): List<NuxMachineTrack> = pendingTracks.toList()

    override fun close() {
        closed = true
    }
}

internal class FakeNuxTransport(
    private val handler: suspend (NuxRequest, Long) -> NuxReply = { request, _ ->
        when (request.kind) {
            NuxRequest.Kind.ASK_IF_CURRENT -> NuxReply.Answer("current".encodeToByteArray())
            NuxRequest.Kind.REPORT -> NuxReply.Answer("taken".encodeToByteArray())
            NuxRequest.Kind.TAKE_COPY -> NuxReply.Later("none")
            NuxRequest.Kind.CALL_ARRIVAL -> NuxReply.Answer("arrived".encodeToByteArray())
            NuxRequest.Kind.ASK_ABOUT_CALL -> NuxReply.Answer("replied".encodeToByteArray())
        }
    },
) : NuxTransport {
    val requests = CopyOnWriteArrayList<Pair<NuxRequest, Long>>()

    override suspend fun post(request: NuxRequest, person: Long): NuxReply {
        requests.add(request to person)
        return handler(request, person)
    }
}

internal class FakeNuxTrackService(
    private val handler: suspend (NuxTrack) -> Boolean = { true },
) : NuxTrackService {
    val captured = CopyOnWriteArrayList<NuxTrack>()

    override suspend fun capture(track: NuxTrack): Boolean {
        val ok = handler(track)
        if (ok) captured.add(track)
        return ok
    }
}

internal class FakeNuxRecordEdge(
    val session: NuxMachineSession,
    private val keepDisk: ((ByteArray) -> Boolean)? = null,
) : NuxRecordEdge {
    var closed: Boolean = false
        private set

    override suspend fun <T> server(
        nowMillis: Long,
        admitted: () -> Boolean,
        block: (NuxMachineSession) -> T,
    ): NuxEdgeDelivery<T> {
        if (!admitted()) return NuxEdgeDelivery.Dropped
        val result = block(session)
        keepDisk?.invoke(session.disk())
        return NuxEdgeDelivery.Delivered(result)
    }

    override suspend fun close() {
        closed = true
    }
}

internal class FakeNuxRecordPresenter(
    private val request: NuxRecordPresenterRequest? = null,
    private val startBehavior: suspend (FakeNuxRecordPresenter, NuxRecordStart, FakeNuxRecordEdge) -> Unit = { presenter, _, edge ->
        (edge.session as? FakeNuxMachineSession)?.openRecord = true
        presenter.updateStatus(NuxRecordStatus.OPEN)
    },
) : NuxRecordPresenter {
    private var _status: NuxRecordStatus = NuxRecordStatus.NOT_STARTED
    override val status: NuxRecordStatus
        get() = _status

    private var _screenClaim: NuxScreenClaim = NuxScreenClaim()
    override val screenClaim: NuxScreenClaim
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
    val worldWords = mutableListOf<NuxMachineWorldWord>()
    val receivedPresences = mutableListOf<NuxPresenceNotice>()
    val toldPresenceTimestamps = mutableListOf<Long>()
    var startedWith: NuxRecordStart? = null
    var endedCount: Int = 0
    var edge: FakeNuxRecordEdge? = null

    override val lastWaitingPresenceHere: Boolean?
        get() = receivedPresences.lastOrNull()?.here

    fun updateStatus(next: NuxRecordStatus) {
        _status = next
        onStatusChanged?.invoke()
    }

    fun updateScreenClaim(wants: Boolean, showing: Boolean) {
        _screenClaim = NuxScreenClaim(wants = wants, showing = showing)
        onScreenClaimChanged?.invoke()
    }

    override fun receivePresence(here: Boolean, atMillis: Long): Long? {
        if (receivedPresences.lastOrNull()?.here == here) return null
        receivedPresences.add(NuxPresenceNotice(here = here, atMillis = atMillis))
        return atMillis
    }

    override suspend fun tellPresences(receivedAtMillis: Long) {
        toldPresenceTimestamps.add(receivedAtMillis)
    }

    override fun world(word: NuxMachineWorldWord) {
        worldWords.add(word)
    }

    override suspend fun <T> server(
        admitted: () -> Boolean,
        block: (NuxMachineSession, Long) -> T,
    ): NuxPresenterDelivery<T> {
        val currentEdge = edge ?: return NuxPresenterDelivery.Unavailable
        if (!admitted()) return NuxPresenterDelivery.Dropped
        val result = block(currentEdge.session, 1_000L)
        request?.keepDisk?.invoke(currentEdge.session.disk())
        return NuxPresenterDelivery.Delivered(result)
    }

    override suspend fun start(
        beginning: NuxRecordStart,
        lend: ((NuxMachineSession) -> NuxRecordEdge) -> NuxRecordEdge,
    ) {
        startedWith = beginning
        val created = lend { session -> FakeNuxRecordEdge(session, request?.keepDisk) } as FakeNuxRecordEdge
        edge = created
        startBehavior(this, beginning, created)
    }

    override fun end() {
        endedCount += 1
        if (_screenClaim.showing) {
            _screenClaim = NuxScreenClaim(wants = false, showing = false)
            onScreenClaimChanged?.invoke()
        }
        if (!_status.isFinal) {
            _status = NuxRecordStatus.ENDED
            onStatusChanged?.invoke()
        }
    }
}

internal fun testServices(
    directory: java.io.File,
    httpTransport: FakeHttpAssetTransport = FakeHttpAssetTransport(),
    nuxTransport: NuxTransport = FakeNuxTransport(),
    trackService: NuxTrackService? = null,
    storeService: NuxStoreService = NuxNoStore,
    install: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111"),
    ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO,
): NuxExperienceServices = NuxExperienceServices(
    directory = directory,
    files = NuxFiles(
        directory = java.io.File(directory, "files"),
        transport = httpTransport,
        ioDispatcher = ioDispatcher,
    ),
    install = install,
    store = storeService,
    tracks = trackService,
    transport = nuxTransport,
)

internal val TEST_ASSET_BASE: URI = URI("https://cdn.nuxie.test/nux/")
