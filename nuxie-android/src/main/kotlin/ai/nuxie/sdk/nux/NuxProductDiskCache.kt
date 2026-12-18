package ai.nuxie.sdk.nux

import ai.nuxie.sdk.logging.NuxieLog
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Persistent disk cache for Google Play [NuxStoreProduct] metadata and active
 * ownership / entitlement (`has`) snapshots (`UNIV-6488`).
 *
 * When a pre-start client read or `product(...)` lookup times out or runs offline,
 * [NuxieStoreService] and [NuxStore] fall back to snapshots stored here.
 * Active ownership snapshots carry a monotonic [ownershipEpoch] that increments on
 * [clearOwnership] (`Nuxie.reset()` / person sign-out) so late responses from a
 * departing person can never overwrite the new person's entitlement state.
 */
internal class NuxProductDiskCache(
    private val file: File,
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) {
    private data class OfferSnapshot(
        val kind: String,
        val price: String? = null,
        val period: String? = null,
        val units: Double? = null,
        val periods: Double? = null,
        val eligible: Boolean = false,
    )

    private data class ProductSnapshot(
        val id: String,
        val title: String,
        val price: String,
        val period: String,
        val perMonth: String? = null,
        val offer: OfferSnapshot? = null,
        val updatedAtMillis: Long = 0L,
        val offerEligibilityStale: Boolean = false,
    )

    private val lock = Any()
    private val products = LinkedHashMap<String, ProductSnapshot>()
    private val ownedIds = LinkedHashSet<String>()
    private val ownedById = LinkedHashMap<String, Boolean>()
    private var ownershipKnown: Boolean = false
    private var ownershipUpdatedAtMillis: Long = 0L
    private var ownershipEpoch: Long = 0L
    private var ownershipWriteSeq: Long = 0L
    private val skuOwnershipSeq = HashMap<String, Long>()
    private val productWriteGen = HashMap<String, Long>()

    init {
        loadFromDiskLocked()
    }

    /** Returns the current monotonic ownership epoch for race-safe async write-back. */
    fun currentOwnershipEpoch(): Long = synchronized(lock) { ownershipEpoch }

    /** Returns the global ownership mutation counter used to guard full-sweep [setOwnedIds] writes. */
    fun currentOwnershipWriteSeq(): Long = synchronized(lock) { ownershipWriteSeq }

    /** Returns the per-SKU ownership mutation counter for [id] (canonical base SKU). */
    fun currentSkuOwnershipSeq(id: String): Long = synchronized(lock) {
        skuOwnershipSeq[canonicalSku(id)] ?: 0L
    }

    /** Returns the per-product write generation for [id] to fence stale removals. */
    fun currentProductWriteGen(id: String): Long = synchronized(lock) {
        productWriteGen[id] ?: 0L
    }

    /** Returns the cached product for [id] with ownership projected from the current snapshot. */
    fun getProduct(id: String): NuxStoreProduct? = synchronized(lock) {
        val snap = products[id] ?: return null
        val owned = hasEntitlementLocked(id) ?: false
        snap.toModel(owned = owned)
    }

    /**
     * Returns `true` ONLY when this cache holds a complete persisted active-purchases
     * ownership snapshot (`ownershipKnown == true`) for the active user (not cleared by
     * sign-out/reset and not a partial single-SKU lookup), ensuring every pre-start
     * product/entitlement read has ownership coverage before skipping store warming.
     */
    fun hasWarmOwnershipSnapshot(): Boolean = synchronized(lock) {
        ownershipKnown
    }

    /**
     * Returns a warm cached product for immediate non-blocking presentation only when
     * both product catalog metadata and ownership state for [id] are present on disk
     * AND any cached introductory offer eligibility has not been invalidated by an
     * ownership change or sign-out/account switch.
     */
    fun getWarmProduct(id: String): NuxStoreProduct? = synchronized(lock) {
        val snap = products[id] ?: return null
        if (snap.offerEligibilityStale) return null
        val owned = hasEntitlementLocked(id) ?: return null
        snap.toModel(owned = owned)
    }

    /**
     * Persists a live [product] catalog snapshot. Updates per-product ownership and
     * retains live introductory offer eligibility only when [expectedEpoch] and per-SKU
     * [expectedSkuOwnershipSeq] still match current ownership state and [updateOwnership]
     * is `true` (so an in-flight background refresh can never undo a newer purchase or
     * restore a consumed trial offer, while concurrent refreshes of unrelated SKUs never
     * conflict with each other). If live ownership changed for this SKU, sibling base plans
     * sharing the same SKU have their cached introductory offers invalidated.
     */
    fun putProduct(
        product: NuxStoreProduct,
        expectedEpoch: Long? = null,
        expectedSkuOwnershipSeq: Long? = null,
        updateOwnership: Boolean = true,
    ) = synchronized(lock) {
        val now = clockMillis()
        val skuKey = canonicalSku(product.id)
        val epochMatches = expectedEpoch == null || expectedEpoch == ownershipEpoch
        val skuSeqMatches = expectedSkuOwnershipSeq == null ||
            expectedSkuOwnershipSeq == (skuOwnershipSeq[skuKey] ?: 0L)
        val freshOwnership = epochMatches && skuSeqMatches && updateOwnership
        val prevOwned = hasEntitlementLocked(product.id)
        val baseSnapshot = product.toSnapshot(
            updatedAtMillis = now,
            offerEligibilityStale = !freshOwnership,
        )
        products[product.id] = if (freshOwnership) baseSnapshot else baseSnapshot.copy(offer = null)
        productWriteGen[product.id] = (productWriteGen[product.id] ?: 0L) + 1L
        if (freshOwnership) {
            val ownershipChanged = prevOwned != null && prevOwned != product.owned
            recordOwnedLocked(
                id = product.id,
                owned = product.owned,
                now = now,
                invalidateOffersOnChange = ownershipChanged,
                excludeOfferInvalidationId = product.id,
                bumpSkuSeqOnlyOnChange = true,
            )
        }
        persistLocked()
    }

    /**
     * Removes a previously cached product entry (e.g. when Google Play authoritatively
     * reports that the SKU or base plan is no longer offered) while leaving ownership intact.
     * Ignored when [expectedEpoch] or [expectedProductGen] is stale so an old background
     * refresh cannot delete a newer account's or newer fetch's product snapshot.
     */
    fun removeProduct(
        id: String,
        expectedEpoch: Long? = null,
        expectedProductGen: Long? = null,
    ): Boolean = synchronized(lock) {
        if (expectedEpoch != null && expectedEpoch != ownershipEpoch) return false
        if (expectedProductGen != null && expectedProductGen != (productWriteGen[id] ?: 0L)) return false
        val removed = products.remove(id) != null
        if (removed) {
            productWriteGen[id] = (productWriteGen[id] ?: 0L) + 1L
            persistLocked()
        }
        removed
    }

    /**
     * Returns whether [id] (product ID, SKU, or entitlement key) is active in the
     * cached ownership snapshot, or `null` when ownership has not been loaded or was cleared.
     */
    fun hasEntitlement(id: String): Boolean? = synchronized(lock) {
        hasEntitlementLocked(id)
    }

    /**
     * Replaces the full active ownership / entitlement snapshot (from a complete Play Billing
     * active-purchases sweep) and persists to disk. Ignored if [expectedEpoch] or
     * [expectedWriteSeq] is stale (protecting newer purchases completed during a background sweep).
     */
    fun setOwnedIds(
        activeOwnedIds: Set<String>,
        expectedEpoch: Long? = null,
        expectedWriteSeq: Long? = null,
    ): Boolean = synchronized(lock) {
        if (expectedEpoch != null && expectedEpoch != ownershipEpoch) return false
        if (expectedWriteSeq != null && expectedWriteSeq != ownershipWriteSeq) return false
        val previousOwnedByProduct = products.keys.associateWith { hasEntitlementLocked(it) }
        val previousOwnedBySku = LinkedHashMap<String, Boolean?>()
        for (id in ownedIds) previousOwnedBySku[canonicalSku(id)] = hasEntitlementLocked(id)
        for (id in ownedById.keys) previousOwnedBySku[canonicalSku(id)] = hasEntitlementLocked(id)
        for (id in activeOwnedIds) {
            val sku = canonicalSku(id)
            if (sku !in previousOwnedBySku) {
                previousOwnedBySku[sku] = hasEntitlementLocked(id)
            }
        }
        for (id in products.keys) {
            val sku = canonicalSku(id)
            if (sku !in previousOwnedBySku) {
                previousOwnedBySku[sku] = hasEntitlementLocked(id)
            }
        }

        ownedIds.clear()
        ownedIds.addAll(activeOwnedIds)
        ownedById.clear()
        ownershipKnown = true
        ownershipWriteSeq += 1L
        ownershipUpdatedAtMillis = clockMillis()
        for ((skuKey, prevOwned) in previousOwnedBySku) {
            val nextOwned = hasEntitlementLocked(skuKey)
            if (prevOwned != nextOwned) {
                skuOwnershipSeq[skuKey] = (skuOwnershipSeq[skuKey] ?: 0L) + 1L
            }
        }
        for ((key, snap) in products.entries.toList()) {
            val prevOwned = previousOwnedByProduct[key]
            val nextOwned = hasEntitlementLocked(key)
            if (prevOwned != nextOwned && (snap.offer != null || !snap.offerEligibilityStale)) {
                products[key] = snap.copy(offer = null, offerEligibilityStale = true)
            }
        }
        persistLocked()
        true
    }

    /**
     * Updates one product / entitlement ownership flag without falsely marking unrelated
     * SKUs as known. Ignored if [expectedEpoch] or [expectedWriteSeq] is stale.
     */
    fun recordOwned(
        id: String,
        owned: Boolean,
        expectedEpoch: Long? = null,
        expectedWriteSeq: Long? = null,
    ): Boolean = synchronized(lock) {
        if (expectedEpoch != null && expectedEpoch != ownershipEpoch) return false
        if (expectedWriteSeq != null && expectedWriteSeq != ownershipWriteSeq) return false
        recordOwnedLocked(id, owned, clockMillis(), invalidateOffersOnChange = true)
        persistLocked()
        true
    }

    /**
     * Clears active ownership / entitlement snapshots (called on `reset()` / sign-out)
     * and advances [ownershipEpoch] while retaining non-user-specific catalog price metadata
     * with `owned = false` and stripping user/account-specific introductory offer eligibility.
     */
    fun clearOwnership() = synchronized(lock) {
        ownershipEpoch += 1L
        ownershipWriteSeq += 1L
        skuOwnershipSeq.clear()
        ownedIds.clear()
        ownedById.clear()
        ownershipKnown = false
        ownershipUpdatedAtMillis = 0L
        for ((key, snap) in products.entries.toList()) {
            if (snap.offer != null || !snap.offerEligibilityStale) {
                products[key] = snap.copy(
                    offer = null,
                    offerEligibilityStale = true,
                )
            }
        }
        persistLocked()
    }

    /** Removes all cached products and ownership snapshots from memory and disk. */
    fun clearAll() = synchronized(lock) {
        ownershipEpoch += 1L
        ownershipWriteSeq += 1L
        skuOwnershipSeq.clear()
        productWriteGen.clear()
        products.clear()
        ownedIds.clear()
        ownedById.clear()
        ownershipKnown = false
        ownershipUpdatedAtMillis = 0L
        runCatching {
            if (file.exists()) {
                file.delete()
            }
        }
    }

    private fun recordOwnedLocked(
        id: String,
        owned: Boolean,
        now: Long,
        invalidateOffersOnChange: Boolean,
        excludeOfferInvalidationId: String? = null,
        bumpSkuSeqOnlyOnChange: Boolean = false,
    ) {
        val prevForId = hasEntitlementLocked(id)
        val changed = prevForId != owned
        ownedById[id] = owned
        val sku = baseSku(id)
        if (sku != null) {
            ownedById[sku] = owned
        }
        if (ownershipKnown) {
            if (owned) {
                ownedIds.add(id)
                if (sku != null) ownedIds.add(sku)
            } else {
                ownedIds.remove(id)
                if (sku != null) ownedIds.remove(sku)
            }
        }
        if (!bumpSkuSeqOnlyOnChange || changed) {
            ownershipWriteSeq += 1L
            val skuKey = sku ?: id
            skuOwnershipSeq[skuKey] = (skuOwnershipSeq[skuKey] ?: 0L) + 1L
        }
        ownershipUpdatedAtMillis = now
        if (invalidateOffersOnChange && changed) {
            val targetSku = sku ?: id
            for ((key, snap) in products.entries.toList()) {
                if (key == excludeOfferInvalidationId) continue
                if ((snap.offer != null || !snap.offerEligibilityStale) &&
                    (key == id || key == targetSku || baseSku(key) == targetSku)
                ) {
                    products[key] = snap.copy(offer = null, offerEligibilityStale = true)
                }
            }
        }
    }

    private fun canonicalSku(id: String): String = baseSku(id) ?: id

    private fun hasEntitlementLocked(id: String): Boolean? {
        ownedById[id]?.let { return it }
        val sku = baseSku(id)
        if (sku != null) {
            ownedById[sku]?.let { return it }
        }
        if (!ownershipKnown) return null
        if (id in ownedIds) return true
        return sku != null && sku in ownedIds
    }

    private fun baseSku(id: String): String? {
        val idx = id.indexOf(':')
        if (idx <= 0) return null
        return id.substring(0, idx).trim().takeIf { it.isNotEmpty() }
    }

    private fun loadFromDiskLocked() {
        if (!file.isFile) return
        val text = runCatching { file.readText() }.getOrNull() ?: return
        val root = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        val version = root["version"]?.jsonPrimitive?.intOrNull ?: return
        if (version != LEGACY_SCHEMA_VERSION && version != SCHEMA_VERSION) return
        val isLegacyV1 = version == LEGACY_SCHEMA_VERSION

        val decodedProducts = LinkedHashMap<String, ProductSnapshot>()
        val productsObj = root["products"] as? JsonObject
        if (productsObj != null) {
            for ((key, value) in productsObj) {
                val obj = value as? JsonObject ?: continue
                val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: key
                val title = obj["title"]?.jsonPrimitive?.contentOrNull ?: continue
                val price = obj["price"]?.jsonPrimitive?.contentOrNull ?: continue
                val period = obj["period"]?.jsonPrimitive?.contentOrNull ?: continue
                val perMonth = obj["perMonth"]?.jsonPrimitive?.contentOrNull
                val updatedAtMillis = obj["updatedAtMillis"]?.jsonPrimitive?.longOrNull ?: 0L
                val offerEligibilityStale = if (isLegacyV1) {
                    true
                } else {
                    obj["offerEligibilityStale"]?.jsonPrimitive?.booleanOrNull ?: false
                }
                val offerObj = if (offerEligibilityStale) null else obj["offer"] as? JsonObject
                val offer = offerObj?.let { o ->
                    val kind = o["kind"]?.jsonPrimitive?.contentOrNull ?: return@let null
                    OfferSnapshot(
                        kind = kind,
                        price = o["price"]?.jsonPrimitive?.contentOrNull,
                        period = o["period"]?.jsonPrimitive?.contentOrNull,
                        units = o["units"]?.jsonPrimitive?.doubleOrNull,
                        periods = o["periods"]?.jsonPrimitive?.doubleOrNull,
                        eligible = o["eligible"]?.jsonPrimitive?.booleanOrNull ?: false,
                    )
                }
                decodedProducts[key] = ProductSnapshot(
                    id = id,
                    title = title,
                    price = price,
                    period = period,
                    perMonth = perMonth,
                    offer = offer,
                    updatedAtMillis = updatedAtMillis,
                    offerEligibilityStale = offerEligibilityStale,
                )
            }
        }

        val decodedOwned = LinkedHashSet<String>()
        val ownedArr = root["ownedIds"] as? JsonArray
        if (ownedArr != null) {
            for (elem in ownedArr) {
                val id = (elem as? JsonPrimitive)?.contentOrNull
                if (!id.isNullOrEmpty()) {
                    decodedOwned.add(id)
                }
            }
        }

        val decodedOwnedById = LinkedHashMap<String, Boolean>()
        val ownedMap = root["ownedById"] as? JsonObject
        if (ownedMap != null) {
            for ((key, value) in ownedMap) {
                val flag = (value as? JsonPrimitive)?.booleanOrNull ?: continue
                decodedOwnedById[key] = flag
            }
        }

        products.clear()
        products.putAll(decodedProducts)
        ownedIds.clear()
        ownedIds.addAll(decodedOwned)
        ownedById.clear()
        ownedById.putAll(decodedOwnedById)
        ownershipKnown = root["ownershipKnown"]?.jsonPrimitive?.booleanOrNull ?: false
        ownershipUpdatedAtMillis = root["ownershipUpdatedAtMillis"]?.jsonPrimitive?.longOrNull ?: 0L
    }

    private fun persistLocked() {
        val root = buildJsonObject {
            put("version", SCHEMA_VERSION)
            put(
                "products",
                buildJsonObject {
                    for ((key, snap) in products) {
                        put(
                            key,
                            buildJsonObject {
                                put("id", snap.id)
                                put("title", snap.title)
                                put("price", snap.price)
                                put("period", snap.period)
                                snap.perMonth?.let { put("perMonth", it) }
                                put("updatedAtMillis", snap.updatedAtMillis)
                                if (snap.offerEligibilityStale) {
                                    put("offerEligibilityStale", true)
                                }
                                snap.offer?.let { offer ->
                                    put(
                                        "offer",
                                        buildJsonObject {
                                            put("kind", offer.kind)
                                            offer.price?.let { put("price", it) }
                                            offer.period?.let { put("period", it) }
                                            offer.units?.let { put("units", it) }
                                            offer.periods?.let { put("periods", it) }
                                            put("eligible", offer.eligible)
                                        },
                                    )
                                }
                            },
                        )
                    }
                },
            )
            put(
                "ownedIds",
                buildJsonArray {
                    for (id in ownedIds) {
                        add(JsonPrimitive(id))
                    }
                },
            )
            put(
                "ownedById",
                buildJsonObject {
                    for ((id, flag) in ownedById) {
                        put(id, flag)
                    }
                },
            )
            put("ownershipKnown", ownershipKnown)
            put("ownershipUpdatedAtMillis", ownershipUpdatedAtMillis)
        }
        runCatching {
            file.parentFile?.mkdirs()
            val encoded = root.toString()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(encoded)
            if (!tmp.renameTo(file)) {
                file.writeText(encoded)
                tmp.delete()
            }
        }.onFailure { error ->
            NuxieLog.w(LOG_TAG, "Failed to persist Nux product disk cache", error)
        }
    }

    private fun NuxStoreProduct.toSnapshot(
        updatedAtMillis: Long,
        offerEligibilityStale: Boolean = false,
    ): ProductSnapshot = ProductSnapshot(
        id = id,
        title = title,
        price = price,
        period = period,
        perMonth = perMonth,
        offer = offer?.let {
            OfferSnapshot(
                kind = it.kind.wireValue,
                price = it.price,
                period = it.period,
                units = it.units,
                periods = it.periods,
                eligible = it.eligible,
            )
        },
        updatedAtMillis = updatedAtMillis,
        offerEligibilityStale = offerEligibilityStale,
    )

    private fun ProductSnapshot.toModel(owned: Boolean): NuxStoreProduct = NuxStoreProduct(
        id = id,
        title = title,
        price = price,
        period = period,
        perMonth = perMonth,
        owned = owned,
        offer = if (offerEligibilityStale) {
            null
        } else {
            offer?.let { snap ->
                val kind = NuxStoreOffer.Kind.entries.firstOrNull { it.wireValue == snap.kind }
                    ?: return@let null
                NuxStoreOffer(
                    kind = kind,
                    price = snap.price,
                    period = snap.period,
                    units = snap.units,
                    periods = snap.periods,
                    eligible = snap.eligible,
                )
            }
        },
    )

    companion object {
        private const val LOG_TAG = "Nuxie"
        private const val LEGACY_SCHEMA_VERSION = 1
        private const val SCHEMA_VERSION = 2
    }
}
