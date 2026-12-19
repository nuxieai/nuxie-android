package ai.nuxie.sdk.nux

import ai.nuxie.sdk.sync.EnqueuedNuxReport
import ai.nuxie.sdk.sync.NuxieSyncApiError
import ai.nuxie.sdk.sync.ScopedHaveProvider
import ai.nuxie.sdk.sync.SyncCallId
import ai.nuxie.sdk.sync.SyncCallResponse
import ai.nuxie.sdk.sync.SyncCoordinator
import ai.nuxie.sdk.sync.SyncInstallState
import ai.nuxie.sdk.sync.SyncJsonCodec
import ai.nuxie.sdk.sync.SyncNuxSaidKind
import ai.nuxie.sdk.sync.SyncStateSnapshot
import java.net.URL
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonObject

/**
 * Bridge between [SyncCoordinator] and [NuxHost] / [NuxDevice].
 */
internal interface NuxSyncChannel {
    val defaultPublicationEnvironment: String
    val fallbackAssetBaseUrl: URL?
        get() = null
    val publicationTrustRoots: List<NuxPinnedPublicKey>
        get() = emptyList()
    val state: StateFlow<SyncStateSnapshot>

    fun hasPendingReconciledSync(): Boolean = false

    suspend fun currentState(): SyncStateSnapshot
    suspend fun installState(): SyncInstallState
    fun stateUpdates(replayCurrent: Boolean = true): Flow<SyncStateSnapshot>
    fun setHaveProvider(provider: ScopedHaveProvider?, owner: UUID?)

    suspend fun enqueueNuxReport(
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
    ): EnqueuedNuxReport

    suspend fun areNuxReportsTaken(
        sessionId: String,
        experience: String,
        plan: String,
        through: ULong,
        expectAnySyncItem: Boolean,
        ifInstallId: UUID,
    ): Boolean

    suspend fun pruneNuxReportDedup(
        sessionId: String,
        experience: String,
        plan: String,
        through: ULong,
        ifInstallId: UUID,
    )

    suspend fun sync(open: Boolean? = null, forceFullSync: Boolean = false): SyncStateSnapshot

    suspend fun callServer(
        experience: String,
        callId: SyncCallId,
        send: String,
        argumentsJson: String,
        ifInstallId: UUID,
        ifDistinctIds: List<String>,
    ): SyncCallResponse
}

/**
 * Default [NuxSyncChannel] backed directly by [SyncCoordinator].
 */
internal class DefaultNuxSyncChannel(
    private val coordinator: SyncCoordinator,
    override val fallbackAssetBaseUrl: URL? = null,
    override val publicationTrustRoots: List<NuxPinnedPublicKey> = emptyList(),
) : NuxSyncChannel {
    override val defaultPublicationEnvironment: String
        get() = coordinator.defaultPublicationEnvironment

    override val state: StateFlow<SyncStateSnapshot>
        get() = coordinator.state

    override fun hasPendingReconciledSync(): Boolean = coordinator.hasPendingReconciledSync()

    override suspend fun currentState(): SyncStateSnapshot = coordinator.currentState()

    override suspend fun installState(): SyncInstallState = coordinator.installState()

    override fun stateUpdates(replayCurrent: Boolean): Flow<SyncStateSnapshot> =
        coordinator.stateUpdates(replayCurrent = replayCurrent)

    override fun setHaveProvider(provider: ScopedHaveProvider?, owner: UUID?) {
        coordinator.setScopedHaveProvider(provider, owner = owner)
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
    ): EnqueuedNuxReport = coordinator.enqueueNuxReport(
        sessionId = sessionId,
        experience = experience,
        plan = plan,
        reportNumber = reportNumber,
        kind = kind,
        saidExperience = saidExperience,
        saidPlan = saidPlan,
        said = said,
        expectedInstallId = ifInstallId,
        expectedDistinctIds = ifDistinctIds,
    )

    override suspend fun areNuxReportsTaken(
        sessionId: String,
        experience: String,
        plan: String,
        through: ULong,
        expectAnySyncItem: Boolean,
        ifInstallId: UUID,
    ): Boolean = coordinator.areNuxReportsTaken(
        sessionId = sessionId,
        experience = experience,
        plan = plan,
        through = through,
        expectAnySyncItem = expectAnySyncItem,
        expectedInstallId = ifInstallId,
    )

    override suspend fun pruneNuxReportDedup(
        sessionId: String,
        experience: String,
        plan: String,
        through: ULong,
        ifInstallId: UUID,
    ) {
        coordinator.pruneNuxReportDedup(
            sessionId = sessionId,
            experience = experience,
            plan = plan,
            through = through,
            expectedInstallId = ifInstallId,
        )
    }

    override suspend fun sync(open: Boolean?, forceFullSync: Boolean): SyncStateSnapshot =
        coordinator.sync(open = open, haveProvider = null, forceFullSync = forceFullSync)

    override suspend fun callServer(
        experience: String,
        callId: SyncCallId,
        send: String,
        argumentsJson: String,
        ifInstallId: UUID,
        ifDistinctIds: List<String>,
    ): SyncCallResponse {
        val trimmed = argumentsJson.trim()
        val arguments = if (trimmed.isEmpty()) {
            JsonObject(emptyMap())
        } else {
            runCatching { SyncJsonCodec.parseObject(trimmed) }.getOrElse {
                throw NuxieSyncApiError.BadRequest("Server call arguments must be a valid JSON object")
            }
        }
        return coordinator.call(
            experience = experience,
            callId = callId,
            send = send,
            arguments = arguments,
            expectedInstallId = ifInstallId,
            expectedDistinctIds = ifDistinctIds,
        )
    }
}
