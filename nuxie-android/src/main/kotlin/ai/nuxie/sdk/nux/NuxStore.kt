package ai.nuxie.sdk.nux

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Scalar/structured values exchanged across Nux machine extern calls and replies. */
internal sealed class NuxMachineValue {
    data object NothingValue : NuxMachineValue()
    data class BoolValue(val value: Boolean) : NuxMachineValue()
    data class NumberValue(val value: Double) : NuxMachineValue()
    data class TextValue(val value: String) : NuxMachineValue()
    data class EnumValue(val name: String) : NuxMachineValue()
    data class DurationValue(val milliseconds: Long) : NuxMachineValue()
    data class MomentValue(val milliseconds: Long) : NuxMachineValue()
    data class ListValue(val items: List<NuxMachineValue>) : NuxMachineValue()
    data class ShapeValue(val fields: List<NamedField>) : NuxMachineValue()

    data class NamedField(val name: String, val value: NuxMachineValue)
}

/** One extern call emitted by a Nux machine (`nuxie/store`, `nux/app`, etc.). */
internal data class NuxMachineCall(
    val externName: String,
    val arguments: List<NuxMachineValue.NamedField>,
    val library: String? = null,
    val awaited: Boolean = true,
)

/** Machine-level failure reported back to a Nux session for an extern call. */
internal data class NuxMachineFailure(
    val code: Code,
    val reason: String,
    val message: String,
) {
    enum class Code {
        OFFLINE,
        TIMEOUT,
        REFUSED,
        SHAPE,
        ERROR,
    }
}

/** Reply handed back to a Nux session for a completed extern call. */
internal sealed class NuxMachineReply {
    data class Answer(val fields: List<NuxMachineValue>) : NuxMachineReply()
    data class Purchase(val status: NuxPurchaseStatus) : NuxMachineReply()
    data class Failure(val failure: NuxMachineFailure) : NuxMachineReply()
}

/** Fault thrown when an extern call targets an unknown `nuxie/store` extern. */
internal sealed class NuxMachineStoreFault(message: String) : IllegalArgumentException(message) {
    class UnknownExtern(val externName: String) : NuxMachineStoreFault("Unknown store extern: $externName")
}

/** Seam for performing `nuxie/store` extern calls asynchronously. */
internal interface NuxMachineStore {
    fun perform(call: NuxMachineCall): Deferred<NuxMachineReply>
    suspend fun warmForStart() {}
}

/**
 * Answers `nuxie/store` extern calls (`product`, `purchase`, `restore`) through
 * [NuxStoreService]. Mirrors iOS `NuxStore`:
 *
 * - `product(ios:, android:)` reads the **`android`** argument (falling back to
 *   `refused` / `"no-product"` when absent or missing from Play) and races the
 *   store fetch against [productReadTimeoutMillis] using detached child jobs so
 *   a hung store call cannot stall the screen.
 * - `purchase(product:)` extracts `product.id` and buys for [person] under [publication].
 * - `restore()` restores purchases for [person].
 * - Any other extern fails with [NuxMachineStoreFault.UnknownExtern].
 */
internal class NuxStore(
    private val service: NuxStoreService,
    private val person: Long,
    private val publication: NuxPublication,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val productReadTimeoutMillis: Long = PRODUCT_READ_TIMEOUT_MILLIS,
    private val purchaseTimeoutMillis: Long = PURCHASE_TIMEOUT_MILLIS,
    private val delayMillis: suspend (Long) -> Unit = { ms -> delay(ms) },
) : NuxMachineStore {

    /**
     * The twelve fields of `nuxie/store`'s `Product` shape, in the exact order
     * `library/nuxie/store.nux` declares them.
     */
    enum class ProductField(val wireName: String) {
        ID("id"),
        TITLE("title"),
        PRICE("price"),
        PERIOD("period"),
        PER_MONTH("per_month"),
        OWNED("owned"),
        OFFER("offer"),
        OFFER_PRICE("offer_price"),
        OFFER_PERIOD("offer_period"),
        OFFER_UNITS("offer_units"),
        OFFER_PERIODS("offer_periods"),
        OFFER_ELIGIBLE("offer_eligible");

        fun value(from: NuxStoreProduct): NuxMachineValue = when (this) {
            ID -> NuxMachineValue.TextValue(from.id)
            TITLE -> NuxMachineValue.TextValue(from.title)
            PRICE -> NuxMachineValue.TextValue(from.price)
            PERIOD -> NuxMachineValue.TextValue(from.period)
            PER_MONTH -> from.perMonth?.let(NuxMachineValue::TextValue) ?: NuxMachineValue.NothingValue
            OWNED -> NuxMachineValue.BoolValue(from.owned)
            OFFER -> from.offer?.let { NuxMachineValue.EnumValue(it.kind.wireValue) } ?: NuxMachineValue.NothingValue
            OFFER_PRICE -> from.offer?.price?.let(NuxMachineValue::TextValue) ?: NuxMachineValue.NothingValue
            OFFER_PERIOD -> from.offer?.period?.let(NuxMachineValue::TextValue) ?: NuxMachineValue.NothingValue
            OFFER_UNITS -> from.offer?.units?.let(NuxMachineValue::NumberValue) ?: NuxMachineValue.NothingValue
            OFFER_PERIODS -> from.offer?.periods?.let(NuxMachineValue::NumberValue) ?: NuxMachineValue.NothingValue
            OFFER_ELIGIBLE -> from.offer?.let { NuxMachineValue.BoolValue(it.eligible) } ?: NuxMachineValue.NothingValue
        }
    }

    private val webProductIds = ConcurrentHashMap<String, String>()

    override suspend fun warmForStart() {
        service.warmForStart()
    }

    override fun perform(call: NuxMachineCall): Deferred<NuxMachineReply> = when (call.externName) {
        "product" -> {
            val id = (call.arguments.firstOrNull { it.name == "android" }?.value as? NuxMachineValue.TextValue)?.value
            if (id.isNullOrEmpty()) {
                CompletableDeferred(NuxMachineReply.Failure(noProduct("no Google Play product is named")))
            } else {
                val webId = (call.arguments.firstOrNull { it.name == "web" }?.value as? NuxMachineValue.TextValue)
                    ?.value
                    ?.trim()
                if (!webId.isNullOrEmpty()) {
                    webProductIds[id] = webId
                } else {
                    webProductIds.remove(id)
                }
                scope.async { fetchProductWithTimeout(id) }
            }
        }
        "purchase" -> {
            val fields = (call.arguments.firstOrNull { it.name == "product" }?.value as? NuxMachineValue.ShapeValue)?.fields
            val id = (fields?.firstOrNull { it.name == "id" }?.value as? NuxMachineValue.TextValue)?.value
            if (id.isNullOrEmpty()) {
                CompletableDeferred(NuxMachineReply.Failure(noProduct("the purchase names no product")))
            } else {
                val explicitCheckout = extractCheckoutMode(call.arguments)
                val mappedWebId = webProductIds[id]
                val breakoutProductId = when (explicitCheckout) {
                    "web_breakout" -> mappedWebId ?: id
                    "native" -> null
                    else -> if (service.prefersWebBreakout) mappedWebId else null
                }
                if (breakoutProductId != null) {
                    scope.async { purchaseViaWebBreakout(nativeProductId = id, webProductId = breakoutProductId) }
                } else {
                    scope.async { purchaseWithTimeout(id) }
                }
            }
        }
        "restore" -> scope.async {
            NuxMachineReply.Purchase(service.restore(person = person))
        }
        else -> CompletableDeferred<NuxMachineReply>().apply {
            completeExceptionally(NuxMachineStoreFault.UnknownExtern(call.externName))
        }
    }

    private fun extractCheckoutMode(arguments: List<NuxMachineValue.NamedField>): String? {
        val value = arguments.firstOrNull { it.name == "checkout" }?.value ?: return null
        val raw = when (value) {
            is NuxMachineValue.EnumValue -> value.name
            is NuxMachineValue.TextValue -> value.value
            else -> return null
        }.trim()
        return raw.ifEmpty { null }
    }

    private suspend fun purchaseViaWebBreakout(
        nativeProductId: String,
        webProductId: String,
    ): NuxMachineReply {
        return try {
            val status = service.purchaseViaWebBreakout(
                nativeProductId = nativeProductId,
                webProductId = webProductId,
                person = person,
                publication = publication,
            )
            NuxMachineReply.Purchase(status)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            NuxMachineReply.Failure(failure(error))
        }
    }

    private suspend fun fetchProductWithTimeout(id: String): NuxMachineReply {
        val result = CompletableDeferred<NuxMachineReply>()
        val lock = Any()
        var settled = false
        var fetchJob: Job? = null
        var timerJob: Job? = null

        fun settle(reply: NuxMachineReply) {
            val toCancel: Pair<Job?, Job?>
            synchronized(lock) {
                if (settled) return
                settled = true
                toCancel = fetchJob to timerJob
                fetchJob = null
                timerJob = null
            }
            toCancel.first?.cancel()
            toCancel.second?.cancel()
            result.complete(reply)
        }

        val launchedFetch = scope.launch {
            val reply = try {
                val product = service.product(id)
                if (product != null) {
                    reply(product)
                } else {
                    NuxMachineReply.Failure(noProduct("Google Play has no product $id"))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                NuxMachineReply.Failure(failure(error))
            }
            settle(reply)
        }

        val launchedTimer = scope.launch {
            delayMillis(productReadTimeoutMillis)
            val fallback = service.cachedProduct(id)
            if (fallback != null) {
                settle(reply(fallback))
            } else {
                settle(NuxMachineReply.Failure(failure(NuxStoreFailure.Timeout)))
            }
        }

        val cancelImmediately = synchronized(lock) {
            if (settled) {
                true
            } else {
                fetchJob = launchedFetch
                timerJob = launchedTimer
                false
            }
        }
        if (cancelImmediately) {
            launchedFetch.cancel()
            launchedTimer.cancel()
        }

        return try {
            result.await()
        } catch (cancelled: CancellationException) {
            settle(NuxMachineReply.Failure(failure(NuxStoreFailure.Timeout)))
            throw cancelled
        }
    }

    private suspend fun purchaseWithTimeout(id: String): NuxMachineReply {
        val result = CompletableDeferred<NuxMachineReply>()
        val lock = Any()
        var settled = false
        var timerJob: Job? = null

        fun settle(reply: NuxMachineReply) {
            val timerToCancel: Job?
            synchronized(lock) {
                if (settled) return
                settled = true
                timerToCancel = timerJob
                timerJob = null
            }
            // Never cancel the in-flight Play Billing purchase job on timeout so checkout
            // acknowledgement, sync, event emission, and activeCheckoutId cleanup finish intact.
            timerToCancel?.cancel()
            result.complete(reply)
        }

        scope.launch {
            val reply = try {
                NuxMachineReply.Purchase(service.purchase(id = id, person = person, publication = publication))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                NuxMachineReply.Failure(failure(error))
            }
            settle(reply)
        }

        val launchedTimer = scope.launch {
            delayMillis(purchaseTimeoutMillis)
            settle(NuxMachineReply.Failure(failure(NuxStoreFailure.Timeout)))
        }

        val cancelTimerImmediately = synchronized(lock) {
            if (settled) {
                true
            } else {
                timerJob = launchedTimer
                false
            }
        }
        if (cancelTimerImmediately) {
            launchedTimer.cancel()
        }

        return try {
            result.await()
        } catch (cancelled: CancellationException) {
            settle(NuxMachineReply.Failure(failure(NuxStoreFailure.Timeout)))
            throw cancelled
        }
    }

    companion object {
        const val PRODUCT_READ_TIMEOUT_MILLIS: Long = 5_000L
        const val PURCHASE_TIMEOUT_MILLIS: Long = 120_000L

        fun reply(product: NuxStoreProduct): NuxMachineReply =
            NuxMachineReply.Answer(ProductField.entries.map { it.value(product) })

        private fun noProduct(message: String): NuxMachineFailure =
            NuxMachineFailure(code = NuxMachineFailure.Code.REFUSED, reason = "no-product", message = message)

        internal fun failure(error: Throwable): NuxMachineFailure = when (error) {
            is NuxStoreFailure.Offline -> NuxMachineFailure(
                code = NuxMachineFailure.Code.OFFLINE,
                reason = "offline",
                message = "You're offline.",
            )
            is NuxStoreFailure.Timeout -> NuxMachineFailure(
                code = NuxMachineFailure.Code.TIMEOUT,
                reason = "timeout",
                message = "The store did not answer in time.",
            )
            is NuxStoreFailure.Other -> NuxMachineFailure(
                code = NuxMachineFailure.Code.ERROR,
                reason = "store",
                message = error.described,
            )
            else -> NuxMachineFailure(
                code = NuxMachineFailure.Code.ERROR,
                reason = "store",
                message = error.message ?: error.toString(),
            )
        }
    }
}
