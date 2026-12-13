package ai.nuxie.sdk.primer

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
 * Persistent disk cache for Google Play [PrimerStoreProduct] metadata and active
 * ownership / entitlement (`has`) snapshots (`UNIV-6488`).
 *
 * When a pre-start client read or `product(...)` lookup times out or runs offline,
 * [NuxieStoreService] and [PrimerStore] fall back to snapshots stored here.
 * Active ownership snapshots carry a monotonic [ownershipEpoch] that increments on
 * [clearOwnership] (`Nuxie.reset()` / person sign-out) so late responses from a
 * departing person can never overwrite the new person's entitlement state.
 */
internal class PrimerProductDiskCache(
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
    )

    private val lock = Any()
    private val products = LinkedHashMap<String, ProductSnapshot>()
    private val ownedIds = LinkedHashSet<String>()
    private val ownedById = LinkedHashMap<String, Boolean>()
    private var ownershipKnown: Boolean = false
    private var ownershipUpdatedAtMillis: Long = 0L
    private var ownershipEpoch: Long = 0L

    init {
        loadFromDiskLocked()
    }

    /** Returns the current monotonic ownership epoch for race-safe async write-back. */
    fun currentOwnershipEpoch(): Long = synchronized(lock) { ownershipEpoch }

    /** Returns the cached product for [id] with ownership projected from the current snapshot. */
    fun getProduct(id: String): PrimerStoreProduct? = synchronized(lock) {
        val snap = products[id] ?: return null
        val owned = hasEntitlementLocked(id) ?: false
        snap.toModel(owned = owned)
    }

    /**
     * Persists a live [product] catalog snapshot. Updates per-product ownership only when
     * [expectedEpoch] is null or still matches [ownershipEpoch].
     */
    fun putProduct(product: PrimerStoreProduct, expectedEpoch: Long? = null) = synchronized(lock) {
        val now = clockMillis()
        products[product.id] = product.toSnapshot(updatedAtMillis = now)
        if (expectedEpoch == null || expectedEpoch == ownershipEpoch) {
            recordOwnedLocked(product.id, product.owned, now)
        }
        persistLocked()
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
     * active-purchases sweep) and persists to disk. Ignored if [expectedEpoch] is stale.
     */
    fun setOwnedIds(activeOwnedIds: Set<String>, expectedEpoch: Long? = null): Boolean = synchronized(lock) {
        if (expectedEpoch != null && expectedEpoch != ownershipEpoch) return false
        ownedIds.clear()
        ownedIds.addAll(activeOwnedIds)
        ownedById.clear()
        ownershipKnown = true
        ownershipUpdatedAtMillis = clockMillis()
        persistLocked()
        true
    }

    /**
     * Updates one product / entitlement ownership flag without falsely marking unrelated
     * SKUs as known. Ignored if [expectedEpoch] is stale.
     */
    fun recordOwned(id: String, owned: Boolean, expectedEpoch: Long? = null): Boolean = synchronized(lock) {
        if (expectedEpoch != null && expectedEpoch != ownershipEpoch) return false
        recordOwnedLocked(id, owned, clockMillis())
        persistLocked()
        true
    }

    /**
     * Clears active ownership / entitlement snapshots (called on `reset()` / sign-out)
     * and advances [ownershipEpoch] while retaining non-user-specific catalog price metadata
     * with `owned = false`.
     */
    fun clearOwnership() = synchronized(lock) {
        ownershipEpoch += 1L
        ownedIds.clear()
        ownedById.clear()
        ownershipKnown = false
        ownershipUpdatedAtMillis = 0L
        persistLocked()
    }

    /** Removes all cached products and ownership snapshots from memory and disk. */
    fun clearAll() = synchronized(lock) {
        ownershipEpoch += 1L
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

    private fun recordOwnedLocked(id: String, owned: Boolean, now: Long) {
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
        ownershipUpdatedAtMillis = now
    }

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
        if (version != SCHEMA_VERSION) return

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
                val offerObj = obj["offer"] as? JsonObject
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
            NuxieLog.w(LOG_TAG, "Failed to persist Primer product disk cache", error)
        }
    }

    private fun PrimerStoreProduct.toSnapshot(updatedAtMillis: Long): ProductSnapshot = ProductSnapshot(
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
    )

    private fun ProductSnapshot.toModel(owned: Boolean): PrimerStoreProduct = PrimerStoreProduct(
        id = id,
        title = title,
        price = price,
        period = period,
        perMonth = perMonth,
        owned = owned,
        offer = offer?.let { snap ->
            val kind = PrimerStoreOffer.Kind.entries.firstOrNull { it.wireValue == snap.kind }
                ?: return@let null
            PrimerStoreOffer(
                kind = kind,
                price = snap.price,
                period = snap.period,
                units = snap.units,
                periods = snap.periods,
                eligible = snap.eligible,
            )
        },
    )

    companion object {
        private const val LOG_TAG = "Nuxie"
        private const val SCHEMA_VERSION = 1
    }
}
