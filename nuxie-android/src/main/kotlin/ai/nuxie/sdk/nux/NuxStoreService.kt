package ai.nuxie.sdk.nux

/** Why the store could not answer a product request. Mirrors iOS `NuxStoreFailure`. */
internal sealed class NuxStoreFailure(message: String) : Exception(message) {
    data object Offline : NuxStoreFailure("offline")
    data object Timeout : NuxStoreFailure("timeout")
    data class Other(val described: String) : NuxStoreFailure(described)
}

/** An introductory offer on a subscription product, matching `nuxie/store`'s `Product` shape. */
internal data class NuxStoreOffer(
    val kind: Kind,
    val price: String?,
    val period: String?,
    val units: Double?,
    val periods: Double?,
    val eligible: Boolean,
) {
    enum class Kind(val wireValue: String) {
        FREE_TRIAL("free_trial"),
        PAY_AS_YOU_GO("pay_as_you_go"),
        PAY_UP_FRONT("pay_up_front"),
    }
}

/** A product as `nuxie/store`'s `Product` holds it. Mirrors iOS `NuxStoreProduct`. */
internal data class NuxStoreProduct(
    val id: String,
    val title: String,
    val price: String,
    val period: String,
    val perMonth: String?,
    val owned: Boolean,
    val offer: NuxStoreOffer? = null,
)

/** `nuxie/store`'s `PurchaseStatus`. */
internal enum class NuxPurchaseStatus(val wireValue: String) {
    COMPLETED("completed"),
    CANCELLED("canceled"),
    FAILED("failed"),
    PENDING("pending"),
}

/**
 * The app's store as a Nux Experience's `nuxie/store` calls reach it.
 * Mirrors iOS `NuxStoreService`.
 */
internal interface NuxStoreService {
    /** Whether native `purchase()` calls with a declared `web` product ID default to Web Breakout. */
    val prefersWebBreakout: Boolean get() = false

    /** The store product [id], or `null` when unavailable. Throws [NuxStoreFailure] on store errors. */
    suspend fun product(id: String): NuxStoreProduct?

    /** Buy product [id] for [person], attributed to [publication]. */
    suspend fun purchase(id: String, person: Long, publication: NuxPublication): NuxPurchaseStatus

    /** Buy [webProductId] via App2Web Breakout checkout in place for [person], attributed to [publication]. */
    suspend fun purchaseViaWebBreakout(
        nativeProductId: String,
        webProductId: String,
        person: Long,
        publication: NuxPublication,
    ): NuxPurchaseStatus = NuxPurchaseStatus.FAILED

    /** Restore purchases for [person]. */
    suspend fun restore(person: Long): NuxPurchaseStatus

    /** Returns a disk-cached product fallback for [id], if available (`UNIV-6488`). */
    fun cachedProduct(id: String): NuxStoreProduct? = null

    /** Warms active ownership and store reads before entry evaluation (`UNIV-6488`). */
    suspend fun warmForStart() {}

    /** Clears cached ownership / entitlement snapshots on sign-out or reset (`UNIV-6488`). */
    fun clearOwnershipCache() {}
}

/** Stand-in store when none is wired (tests or headless runners). */
internal object NuxNoStore : NuxStoreService {
    override suspend fun product(id: String): NuxStoreProduct? = null
    override suspend fun purchase(id: String, person: Long, publication: NuxPublication): NuxPurchaseStatus =
        NuxPurchaseStatus.FAILED
    override suspend fun restore(person: Long): NuxPurchaseStatus = NuxPurchaseStatus.FAILED
}
