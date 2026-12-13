package ai.nuxie.sdk.primer

/** Why the store could not answer a product request. Mirrors iOS `PrimerStoreFailure`. */
internal sealed class PrimerStoreFailure(message: String) : Exception(message) {
    data object Offline : PrimerStoreFailure("offline")
    data object Timeout : PrimerStoreFailure("timeout")
    data class Other(val described: String) : PrimerStoreFailure(described)
}

/** An introductory offer on a subscription product, matching `nuxie/store`'s `Product` shape. */
internal data class PrimerStoreOffer(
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

/** A product as `nuxie/store`'s `Product` holds it. Mirrors iOS `PrimerStoreProduct`. */
internal data class PrimerStoreProduct(
    val id: String,
    val title: String,
    val price: String,
    val period: String,
    val perMonth: String?,
    val owned: Boolean,
    val offer: PrimerStoreOffer? = null,
)

/** `nuxie/store`'s `PurchaseStatus`. */
internal enum class PrimerPurchaseStatus(val wireValue: String) {
    COMPLETED("completed"),
    CANCELLED("cancelled"),
    FAILED("failed"),
    PENDING("pending"),
}

/**
 * The app's store as a Nux Experience's `nuxie/store` calls reach it.
 * Mirrors iOS `PrimerStoreService`.
 */
internal interface PrimerStoreService {
    /** The store product [id], or `null` when unavailable. Throws [PrimerStoreFailure] on store errors. */
    suspend fun product(id: String): PrimerStoreProduct?

    /** Buy product [id] for [person], attributed to [publication]. */
    suspend fun purchase(id: String, person: Long, publication: PrimerPublication): PrimerPurchaseStatus

    /** Restore purchases for [person]. */
    suspend fun restore(person: Long): PrimerPurchaseStatus

    /** Returns a disk-cached product fallback for [id], if available (`UNIV-6488`). */
    fun cachedProduct(id: String): PrimerStoreProduct? = null

    /** Warms active ownership and store reads before entry evaluation (`UNIV-6488`). */
    suspend fun warmForStart() {}

    /** Clears cached ownership / entitlement snapshots on sign-out or reset (`UNIV-6488`). */
    fun clearOwnershipCache() {}
}

/** Stand-in store when none is wired (tests or headless runners). */
internal object PrimerNoStore : PrimerStoreService {
    override suspend fun product(id: String): PrimerStoreProduct? = null
    override suspend fun purchase(id: String, person: Long, publication: PrimerPublication): PrimerPurchaseStatus =
        PrimerPurchaseStatus.FAILED
    override suspend fun restore(person: Long): PrimerPurchaseStatus = PrimerPurchaseStatus.FAILED
}
