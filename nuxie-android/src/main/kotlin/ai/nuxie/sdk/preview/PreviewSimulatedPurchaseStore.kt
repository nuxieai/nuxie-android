package ai.nuxie.sdk.preview

import ai.nuxie.sdk.billing.PurchaseResult
import ai.nuxie.sdk.billing.RestoreResult
import ai.nuxie.sdk.billing.StoreProduct
import ai.nuxie.sdk.sync.NuxieSyncApiError
import ai.nuxie.sdk.sync.SyncCoordinatorError
import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class PreviewPurchaseDecision {
    CONFIRM,
    CANCEL,
    FAIL,
}

/** UI confirmation seam for simulated purchases during an active `PreviewSession`. */
internal fun interface PreviewPurchaseConfirmer {
    suspend fun confirmPurchase(
        product: StoreProduct,
        session: PreviewSession,
        activity: Activity?,
    ): PreviewPurchaseDecision
}

/** Native Android confirmation dialog for simulated preview purchases; never touches Play Billing. */
internal class AndroidPreviewPurchaseConfirmer(
    private val activityProvider: () -> Activity?,
) : PreviewPurchaseConfirmer {
    override suspend fun confirmPurchase(
        product: StoreProduct,
        session: PreviewSession,
        activity: Activity?,
    ): PreviewPurchaseDecision = withContext(Dispatchers.Main.immediate) {
        val owner = (activity ?: activityProvider())?.takeUnless { it.isFinishing || it.isDestroyed }
            ?: return@withContext PreviewPurchaseDecision.FAIL

        suspendCancellableCoroutine { continuation ->
            val modeBadge = if (session.isDraftPreview) "Draft: ${session.displayLabel}" else "Production Preview"
            val message = "SIMULATED PURCHASE ($modeBadge)\n" +
                "No real charge and no Google Play Billing transaction will occur.\n\n" +
                "Product: ${product.productId}"

            val content = LinearLayout(owner).apply {
                orientation = LinearLayout.VERTICAL
                val inset = (24 * resources.displayMetrics.density).toInt()
                setPadding(inset, inset, inset, inset)
                addView(TextView(owner).apply { text = message })
            }
            val scroll = ScrollView(owner).apply { addView(content) }
            val dialog = AlertDialog.Builder(owner)
                .setTitle("Simulated Preview Purchase")
                .setView(scroll)
                .create()

            var settled = false
            lateinit var lifecycle: Application.ActivityLifecycleCallbacks
            fun dispose() {
                if (settled) return
                settled = true
                owner.application?.unregisterActivityLifecycleCallbacks(lifecycle)
                runCatching { dialog.dismiss() }
            }
            fun finish(decision: PreviewPurchaseDecision) {
                if (settled) return
                dispose()
                if (continuation.isActive) continuation.resume(decision)
            }
            lifecycle = object : Application.ActivityLifecycleCallbacks {
                override fun onActivityDestroyed(destroyed: Activity) {
                    if (destroyed === owner) finish(PreviewPurchaseDecision.CANCEL)
                }
                override fun onActivityCreated(a: Activity, s: Bundle?) = Unit
                override fun onActivityStarted(a: Activity) = Unit
                override fun onActivityResumed(a: Activity) = Unit
                override fun onActivityPaused(a: Activity) = Unit
                override fun onActivityStopped(a: Activity) = Unit
                override fun onActivitySaveInstanceState(a: Activity, s: Bundle) = Unit
            }

            val options = listOf(
                "Confirm Simulated Purchase" to PreviewPurchaseDecision.CONFIRM,
                "Simulate Failure" to PreviewPurchaseDecision.FAIL,
                "Cancel" to PreviewPurchaseDecision.CANCEL,
            )
            for ((label, decision) in options) {
                content.addView(Button(owner).apply {
                    text = label
                    tag = label
                    setOnClickListener { finish(decision) }
                })
            }
            dialog.setOnDismissListener { finish(PreviewPurchaseDecision.CANCEL) }
            owner.application?.registerActivityLifecycleCallbacks(lifecycle)
            continuation.invokeOnCancellation {
                Handler(Looper.getMainLooper()).post { dispose() }
            }
            if (!continuation.isActive) {
                dispose()
            } else {
                try {
                    dialog.show()
                } catch (_: WindowManager.BadTokenException) {
                    finish(PreviewPurchaseDecision.FAIL)
                }
            }
        }
    }
}

internal fun interface PreviewPurchaseSubmitter {
    suspend fun simulatePurchase(
        productId: String,
        transactionId: String,
        expectedInstallId: UUID?,
        expectedDistinctId: String,
    ): PreviewSimulatePurchaseResponse
}

internal data class PreviewSimulatedPurchaseOutcome(
    val result: PurchaseResult,
    val transactionId: String? = null,
    val response: PreviewSimulatePurchaseResponse? = null,
)

/**
 * Seam handed to [ai.nuxie.sdk.billing.PurchaseService] so active `PreviewSession`s route
 * checkouts strictly to `POST /v1/preview/simulate-purchase` and ended sessions fail closed
 * without ever touching Google Play Billing or `NuxiePurchaseDelegate`.
 */
internal interface PreviewPurchaseHandler {
    fun currentState(): PreviewSessionState
    fun isInPreviewMode(): Boolean = currentState() !is PreviewSessionState.Inactive
    suspend fun purchase(
        activity: Activity,
        product: StoreProduct,
        distinctId: String,
        installId: UUID?,
    ): PreviewSimulatedPurchaseOutcome
    suspend fun restorePurchases(distinctId: String): RestoreResult
}

/**
 * Isolated in-memory simulated purchase store active exclusively inside a `PreviewSession`
 * (`side_effects == "simulated"`). Never contacts Google Play Billing or writes to
 * `FilePurchaseEvidenceStore`.
 */
internal class PreviewSimulatedPurchaseStore(
    private val confirmer: PreviewPurchaseConfirmer,
    private val submitter: PreviewPurchaseSubmitter,
    private val onPreviewSessionEnded: (PreviewSessionEndedReason, String?) -> Unit = { _, _ -> },
) {
    private data class OwnershipKey(
        val sessionId: String,
        val stateGeneration: Int,
        val distinctId: String,
    )

    private val mutex = Mutex()
    private val ownedByKey = mutableMapOf<OwnershipKey, MutableSet<String>>()
    private val unsettledTxByAttempt = mutableMapOf<Pair<OwnershipKey, String>, ArrayDeque<String>>()

    suspend fun purchase(
        product: StoreProduct,
        session: PreviewSession,
        distinctId: String,
        installId: UUID?,
        activity: Activity?,
    ): PreviewSimulatedPurchaseOutcome {
        return when (confirmer.confirmPurchase(product, session, activity)) {
            PreviewPurchaseDecision.CONFIRM -> {
                val scopeKey = OwnershipKey(session.sessionId, session.stateGeneration, distinctId)
                val attemptKey = scopeKey to product.productId
                val transactionId = mutex.withLock {
                    unsettledTxByAttempt[attemptKey]?.let { queue ->
                        queue.removeFirst().also {
                            if (queue.isEmpty()) unsettledTxByAttempt.remove(attemptKey)
                        }
                    }
                } ?: "sim_${UUID.randomUUID().toString().replace("-", "")}"

                val response = try {
                    submitter.simulatePurchase(
                        productId = product.productId,
                        transactionId = transactionId,
                        expectedInstallId = installId,
                        expectedDistinctId = distinctId,
                    )
                } catch (cancelled: CancellationException) {
                    withContext(NonCancellable) {
                        mutex.withLock {
                            unsettledTxByAttempt.getOrPut(attemptKey) { ArrayDeque() }.addLast(transactionId)
                        }
                    }
                    throw cancelled
                } catch (ended: NuxieSyncApiError.PreviewSessionEnded) {
                    onPreviewSessionEnded(ended.reason, ended.rawReason)
                    return PreviewSimulatedPurchaseOutcome(
                        PurchaseResult.Failed(
                            PreviewSessionException.Ended(ended.reason, ended.rawReason, ended.detail),
                        ),
                    )
                } catch (failure: Exception) {
                    val definitive = failure is NuxieSyncApiError.BadRequest ||
                        failure is NuxieSyncApiError.Unauthorized ||
                        failure is NuxieSyncApiError.NotFound ||
                        failure is NuxieSyncApiError.Conflict ||
                        failure is NuxieSyncApiError.Gone ||
                        failure is NuxieSyncApiError.PreviewOverrideDisabled ||
                        failure is SyncCoordinatorError.InstallResetInFlight ||
                        failure is SyncCoordinatorError.IdentityChangedInFlight ||
                        failure is SyncCoordinatorError.Tombstoned
                    if (!definitive) {
                        mutex.withLock {
                            unsettledTxByAttempt.getOrPut(attemptKey) { ArrayDeque() }.addLast(transactionId)
                        }
                    }
                    return PreviewSimulatedPurchaseOutcome(PurchaseResult.Failed(failure))
                }

                mutex.withLock {
                    ownedByKey.getOrPut(scopeKey) { linkedSetOf() }.add(product.productId)
                    if (product.storeProductId.isNotEmpty()) {
                        ownedByKey.getOrPut(scopeKey) { linkedSetOf() }.add(product.storeProductId)
                    }
                }
                PreviewSimulatedPurchaseOutcome(
                    result = PurchaseResult.Purchased,
                    transactionId = response.transactionId,
                    response = response,
                )
            }
            PreviewPurchaseDecision.CANCEL -> PreviewSimulatedPurchaseOutcome(PurchaseResult.Cancelled)
            PreviewPurchaseDecision.FAIL -> PreviewSimulatedPurchaseOutcome(
                PurchaseResult.Failed(IllegalStateException("Simulated preview purchase failure.")),
            )
        }
    }

    suspend fun restorePurchases(session: PreviewSession, distinctId: String): RestoreResult {
        val hasOwned = mutex.withLock {
            val scopeKey = OwnershipKey(session.sessionId, session.stateGeneration, distinctId)
            ownedByKey[scopeKey]?.isNotEmpty() == true
        }
        return if (hasOwned) RestoreResult.Restored else RestoreResult.NoPurchases
    }

    suspend fun isOwned(
        sessionId: String,
        stateGeneration: Int,
        distinctId: String,
        productId: String,
    ): Boolean = mutex.withLock {
        ownedByKey[OwnershipKey(sessionId, stateGeneration, distinctId)]?.contains(productId) == true
    }

    suspend fun clear() = mutex.withLock {
        ownedByKey.clear()
        unsettledTxByAttempt.clear()
    }
}
