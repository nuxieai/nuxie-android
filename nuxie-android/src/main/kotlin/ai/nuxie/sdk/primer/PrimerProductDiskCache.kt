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
import kotlinx.serialization.json.jsonArray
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
 * Active ownership snapshots are cleared on `Nuxie.reset()` and person sign-out so
 * a subsequent person never inherits stale entitlement state.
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
    private var ownershipKnown: Boolean = false
    private var ownershipUpdatedAtMillis: Long = 0L

    init {
        loadFromDiskLocked()
    }

    /** Returns the cached product for [id] with ownership projected from the current snapshot. */
    fun getProduct(id: String): PrimerStoreProduct? = synchronized(lock) {
        val snap = products[id] ?: return null
        val owned = if (ownershipKnown) isOwnedLocked(id) else false
        snap.toModel(owned = owned)
    }

    /** Persists a live [product] snapshot and records its ownership state. */
    fun putProduct(product: PrimerStoreProduct) = synchronized(lock) {
        val now = clockMillis()
        products[product.id] = product.toSnapshot(updatedAtMillis = now)
        val sku = baseSku(product.id)
        if (product.owned) {
            ownedIds.add(product.id)
            if (sku != null) ownedIds.add(sku)
            ownershipKnown = true
            ownershipUpdatedAtMillis = now
        } else if (ownershipKnown) {
            ownedIds.remove(product.id)
            if (sku != null) ownedIds.remove(sku)
            ownershipUpdatedAtMillis = now
        }
        persistLocked()
    }

    /**
     * Returns whether [id] (product ID, SKU, or entitlement key) is active in the
     * cached ownership snapshot, or `null` when ownership has not been loaded or was cleared.
     */
    fun hasEntitlement(id: String): Boolean? = synchronized(lock) {
        if (!ownershipKnown) return null
        isOwnedLocked(id)
    }

    /** Replaces the active ownership / entitlement snapshot and persists to disk. */
    fun setOwnedIds(activeOwnedIds: Set<String>) = synchronized(lock) {
        ownedIds.clear()
        ownedIds.addAll(activeOwnedIds)
        ownershipKnown = true
        ownershipUpdatedAtMillis = clockMillis()
        persistLocked()
    }

    /** Updates one product / entitlement ownership flag in the cached snapshot. */
    fun recordOwned(id: String, owned: Boolean) = synchronized(lock) {
        if (owned) {
            ownedIds.add(id)
        } else {
            ownedIds.remove(id)
        }
        ownershipKnown = true
        ownershipUpdatedAtMillis = clockMillis()
        persistLocked()
    }

    /**
     * Clears active ownership / entitlement snapshots (called on `reset()` / sign-out)
     * while retaining non-user-specific catalog price metadata with `owned = false`.
     */
    fun clearOwnership() = synchronized(lock) {
        ownedIds.clear()
        ownershipKnown = false
        ownershipUpdatedAtMillis = 0L
        persistLocked()
    }

    /** Removes all cached products and ownership snapshots from memory and disk. */
    fun clearAll() = synchronized(lock) {
        products.clear()
        ownedIds.clear()
        ownershipKnown = false
        ownershipUpdatedAtMillis = 0L
        runCatching {
            if (file.exists()) {
                file.delete()
            }
        }
    }

    private fun isOwnedLocked(id: String): Boolean {
        if (id in ownedIds) return true
        val sku = baseSku(id)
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

        products.clear()
        products.putAll(decodedProducts)
        ownedIds.clear()
        ownedIds.addAll(decodedOwned)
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
