package ai.nuxie.sdk.billing

import ai.nuxie.sdk.sync.NuxieSyncApiError
import ai.nuxie.sdk.sync.SyncCoordinator
import ai.nuxie.sdk.sync.SyncCoordinatorError
import ai.nuxie.sdk.sync.SyncPurchaseResponse
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class TestStorePurchaseChoice { PURCHASED, PENDING, CANCELLED, FAILED }
internal enum class TestStoreRestoreChoice { RESTORED, NO_PURCHASES, FAILED }

/** Android checkout UI supplies choices; the store never receives a billing gateway or delegate. */
internal interface TestStoreChoices {
    suspend fun purchase(product: StoreProduct): TestStorePurchaseChoice
    suspend fun purchase(product: StoreProduct, activity: android.app.Activity): TestStorePurchaseChoice = purchase(product)
    suspend fun restore(): TestStoreRestoreChoice
}

/**
 * Asks `POST /v1/purchase` (`type = "test_store"`) to grant a Test Store purchase,
 * pinned to the initiating `installId` and `distinctId`.
 */
internal fun interface TestStoreGranting {
    suspend fun grant(
        productId: String,
        transactionId: String,
        expectedInstallId: UUID?,
        expectedDistinctId: String,
    ): SyncPurchaseResponse
}

internal data class TestStorePurchaseResponse(
    val result: PurchaseResult,
    val transactionId: String? = null,
    val syncResponse: SyncPurchaseResponse? = null,
)

internal data class TestStoreRestoreResponse(
    val result: RestoreResult,
    val products: List<StoreProduct> = emptyList(),
)

/**
 * Customer-scoped purchases with no Play transaction or verification evidence.
 * A purchase posts `POST /v1/purchase` (`type = "test_store"`) via [SyncCoordinator],
 * which commits the returned authoritative `facts` directly into `sync-*.db`.
 */
internal class NuxieTestStore(
    private val choices: TestStoreChoices,
    private val granting: TestStoreGranting,
) {
    constructor(
        choices: TestStoreChoices,
        syncCoordinator: SyncCoordinator,
    ) : this(
        choices = choices,
        granting = TestStoreGranting { productId, transactionId, expectedInstallId, expectedDistinctId ->
            syncCoordinator.submitTestStorePurchase(
                productId = productId,
                transactionId = transactionId,
                expectedInstallId = expectedInstallId,
                expectedDistinctId = expectedDistinctId,
            )
        },
    )

    private val mutex = Mutex()
    private val purchases = mutableMapOf<String, MutableMap<String, StoreProduct>>()

    /**
     * Grants whose outcome is unknown (the server may have committed them) keep
     * their transaction IDs, oldest first, so the customer's next Purchased of
     * the same Product replays one instead of granting again.
     */
    private val unsettledTransactionIds = mutableMapOf<Pair<String, String>, ArrayDeque<String>>()

    suspend fun purchase(
        product: StoreProduct,
        distinctId: String,
        installId: UUID? = null,
        activity: android.app.Activity? = null,
    ): TestStorePurchaseResponse {
        // Do not hold storage ownership while waiting for a human choice. The
        // initiating customer and install are pinned even if identity changes while choosing.
        return when (if (activity == null) choices.purchase(product) else choices.purchase(product, activity)) {
            TestStorePurchaseChoice.PURCHASED -> {
                val attempt = distinctId to product.productId
                val transactionId = mutex.withLock {
                    unsettledTransactionIds[attempt]?.let { unsettled ->
                        unsettled.removeFirst().also { if (unsettled.isEmpty()) unsettledTransactionIds.remove(attempt) }
                    }
                } ?: "nuxie-test-${UUID.randomUUID()}"
                val response = try {
                    granting.grant(
                        productId = product.productId,
                        transactionId = transactionId,
                        expectedInstallId = installId,
                        expectedDistinctId = distinctId,
                    )
                } catch (cancellation: CancellationException) {
                    withContext(NonCancellable) {
                        mutex.withLock {
                            unsettledTransactionIds.getOrPut(attempt) { ArrayDeque() }.addLast(transactionId)
                        }
                    }
                    throw cancellation
                } catch (failure: Exception) {
                    val definitivelyRefused = failure is NuxieSyncApiError.BadRequest ||
                        failure is NuxieSyncApiError.Unauthorized ||
                        failure is NuxieSyncApiError.NotFound ||
                        failure is NuxieSyncApiError.Conflict ||
                        failure is NuxieSyncApiError.Gone ||
                        failure is SyncCoordinatorError.InstallResetInFlight ||
                        failure is SyncCoordinatorError.IdentityChangedInFlight ||
                        failure is SyncCoordinatorError.Tombstoned
                    if (!definitivelyRefused) {
                        mutex.withLock {
                            unsettledTransactionIds.getOrPut(attempt) { ArrayDeque() }.addLast(transactionId)
                        }
                    }
                    return TestStorePurchaseResponse(PurchaseResult.Failed(failure))
                }
                mutex.withLock {
                    purchases.getOrPut(distinctId) { linkedMapOf() }[product.productId] = product
                }
                TestStorePurchaseResponse(PurchaseResult.Purchased, transactionId, response)
            }
            TestStorePurchaseChoice.PENDING -> TestStorePurchaseResponse(PurchaseResult.Pending)
            TestStorePurchaseChoice.CANCELLED -> TestStorePurchaseResponse(PurchaseResult.Cancelled)
            TestStorePurchaseChoice.FAILED -> TestStorePurchaseResponse(
                PurchaseResult.Failed(IllegalStateException("Simulated Test Store purchase failure.")),
            )
        }
    }

    suspend fun isOwned(distinctId: String, productId: String): Boolean = mutex.withLock {
        purchases[distinctId]?.containsKey(productId) == true
    }

    suspend fun restorePurchases(distinctId: String): TestStoreRestoreResponse = when (choices.restore()) {
        // Like iOS, choosing Restored is explicit success even without history.
        TestStoreRestoreChoice.RESTORED -> TestStoreRestoreResponse(
            RestoreResult.Restored,
            mutex.withLock { purchases[distinctId]?.values?.toList().orEmpty() },
        )
        TestStoreRestoreChoice.NO_PURCHASES -> TestStoreRestoreResponse(RestoreResult.NoPurchases)
        TestStoreRestoreChoice.FAILED -> TestStoreRestoreResponse(
            RestoreResult.Failed(IllegalStateException("Simulated Test Store restore failure.")),
        )
    }
}
