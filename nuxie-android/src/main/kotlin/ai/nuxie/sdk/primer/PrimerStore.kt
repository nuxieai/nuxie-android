package ai.nuxie.sdk.primer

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
internal sealed class PrimerMachineValue {
    data object NothingValue : PrimerMachineValue()
    data class BoolValue(val value: Boolean) : PrimerMachineValue()
    data class NumberValue(val value: Double) : PrimerMachineValue()
    data class TextValue(val value: String) : PrimerMachineValue()
    data class EnumValue(val name: String) : PrimerMachineValue()
    data class ShapeValue(val fields: List<NamedField>) : PrimerMachineValue()

    data class NamedField(val name: String, val value: PrimerMachineValue)
}

/** One extern call emitted by a Nux machine (`nuxie/store` etc.). */
internal data class PrimerMachineCall(
    val externName: String,
    val arguments: List<PrimerMachineValue.NamedField>,
)

/** Machine-level failure reported back to a Nux session for an extern call. */
internal data class PrimerMachineFailure(
    val code: Code,
    val reason: String,
    val message: String,
) {
    enum class Code {
        OFFLINE,
        TIMEOUT,
        REFUSED,
        ERROR,
    }
}

/** Reply handed back to a Nux session for a completed extern call. */
internal sealed class PrimerMachineReply {
    data class Answer(val fields: List<PrimerMachineValue>) : PrimerMachineReply()
    data class Purchase(val status: PrimerPurchaseStatus) : PrimerMachineReply()
    data class Failure(val failure: PrimerMachineFailure) : PrimerMachineReply()
}

/** Fault thrown when an extern call targets an unknown `nuxie/store` extern. */
internal sealed class PrimerMachineStoreFault(message: String) : IllegalArgumentException(message) {
    class UnknownExtern(val externName: String) : PrimerMachineStoreFault("Unknown store extern: $externName")
}

/** Seam for performing `nuxie/store` extern calls asynchronously. */
internal interface PrimerMachineStore {
    fun perform(call: PrimerMachineCall): Deferred<PrimerMachineReply>
    suspend fun warmForStart() {}
}

/**
 * Answers `nuxie/store` extern calls (`product`, `purchase`, `restore`) through
 * [PrimerStoreService]. Mirrors iOS `PrimerStore`:
 *
 * - `product(ios:, android:)` reads the **`android`** argument (falling back to
 *   `refused` / `"no-product"` when absent or missing from Play) and races the
 *   store fetch against [productReadTimeoutMillis] using detached child jobs so
 *   a hung store call cannot stall the screen.
 * - `purchase(product:)` extracts `product.id` and buys for [person] under [publication].
 * - `restore()` restores purchases for [person].
 * - Any other extern fails with [PrimerMachineStoreFault.UnknownExtern].
 */
internal class PrimerStore(
    private val service: PrimerStoreService,
    private val person: Long,
    private val publication: PrimerPublication,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val productReadTimeoutMillis: Long = PRODUCT_READ_TIMEOUT_MILLIS,
    private val purchaseTimeoutMillis: Long = PURCHASE_TIMEOUT_MILLIS,
    private val delayMillis: suspend (Long) -> Unit = { ms -> delay(ms) },
) : PrimerMachineStore {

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

        fun value(from: PrimerStoreProduct): PrimerMachineValue = when (this) {
            ID -> PrimerMachineValue.TextValue(from.id)
            TITLE -> PrimerMachineValue.TextValue(from.title)
            PRICE -> PrimerMachineValue.TextValue(from.price)
            PERIOD -> PrimerMachineValue.TextValue(from.period)
            PER_MONTH -> from.perMonth?.let(PrimerMachineValue::TextValue) ?: PrimerMachineValue.NothingValue
            OWNED -> PrimerMachineValue.BoolValue(from.owned)
            OFFER -> from.offer?.let { PrimerMachineValue.EnumValue(it.kind.wireValue) } ?: PrimerMachineValue.NothingValue
            OFFER_PRICE -> from.offer?.price?.let(PrimerMachineValue::TextValue) ?: PrimerMachineValue.NothingValue
            OFFER_PERIOD -> from.offer?.period?.let(PrimerMachineValue::TextValue) ?: PrimerMachineValue.NothingValue
            OFFER_UNITS -> from.offer?.units?.let(PrimerMachineValue::NumberValue) ?: PrimerMachineValue.NothingValue
            OFFER_PERIODS -> from.offer?.periods?.let(PrimerMachineValue::NumberValue) ?: PrimerMachineValue.NothingValue
            OFFER_ELIGIBLE -> from.offer?.let { PrimerMachineValue.BoolValue(it.eligible) } ?: PrimerMachineValue.NothingValue
        }
    }

    override suspend fun warmForStart() {
        service.warmForStart()
    }

    override fun perform(call: PrimerMachineCall): Deferred<PrimerMachineReply> = when (call.externName) {
        "product" -> {
            val id = (call.arguments.firstOrNull { it.name == "android" }?.value as? PrimerMachineValue.TextValue)?.value
            if (id.isNullOrEmpty()) {
                CompletableDeferred(PrimerMachineReply.Failure(noProduct("no Google Play product is named")))
            } else {
                scope.async { fetchProductWithTimeout(id) }
            }
        }
        "purchase" -> {
            val fields = (call.arguments.firstOrNull { it.name == "product" }?.value as? PrimerMachineValue.ShapeValue)?.fields
            val id = (fields?.firstOrNull { it.name == "id" }?.value as? PrimerMachineValue.TextValue)?.value
            if (id.isNullOrEmpty()) {
                CompletableDeferred(PrimerMachineReply.Failure(noProduct("the purchase names no product")))
            } else {
                scope.async { purchaseWithTimeout(id) }
            }
        }
        "restore" -> scope.async {
            PrimerMachineReply.Purchase(service.restore(person = person))
        }
        else -> CompletableDeferred<PrimerMachineReply>().apply {
            completeExceptionally(PrimerMachineStoreFault.UnknownExtern(call.externName))
        }
    }

    private suspend fun fetchProductWithTimeout(id: String): PrimerMachineReply {
        val result = CompletableDeferred<PrimerMachineReply>()
        val lock = Any()
        var settled = false
        var fetchJob: Job? = null
        var timerJob: Job? = null

        fun settle(reply: PrimerMachineReply) {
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
                    PrimerMachineReply.Failure(noProduct("Google Play has no product $id"))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                PrimerMachineReply.Failure(failure(error))
            }
            settle(reply)
        }

        val launchedTimer = scope.launch {
            delayMillis(productReadTimeoutMillis)
            val fallback = service.cachedProduct(id)
            if (fallback != null) {
                settle(reply(fallback))
            } else {
                settle(PrimerMachineReply.Failure(failure(PrimerStoreFailure.Timeout)))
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
            settle(PrimerMachineReply.Failure(failure(PrimerStoreFailure.Timeout)))
            throw cancelled
        }
    }

    private suspend fun purchaseWithTimeout(id: String): PrimerMachineReply {
        val result = CompletableDeferred<PrimerMachineReply>()
        val lock = Any()
        var settled = false
        var purchaseJob: Job? = null
        var timerJob: Job? = null

        fun settle(reply: PrimerMachineReply) {
            val toCancel: Pair<Job?, Job?>
            synchronized(lock) {
                if (settled) return
                settled = true
                toCancel = purchaseJob to timerJob
                purchaseJob = null
                timerJob = null
            }
            toCancel.first?.cancel()
            toCancel.second?.cancel()
            result.complete(reply)
        }

        val launchedPurchase = scope.launch {
            val reply = try {
                PrimerMachineReply.Purchase(service.purchase(id = id, person = person, publication = publication))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                PrimerMachineReply.Failure(failure(error))
            }
            settle(reply)
        }

        val launchedTimer = scope.launch {
            delayMillis(purchaseTimeoutMillis)
            settle(PrimerMachineReply.Failure(failure(PrimerStoreFailure.Timeout)))
        }

        val cancelImmediately = synchronized(lock) {
            if (settled) {
                true
            } else {
                purchaseJob = launchedPurchase
                timerJob = launchedTimer
                false
            }
        }
        if (cancelImmediately) {
            launchedPurchase.cancel()
            launchedTimer.cancel()
        }

        return try {
            result.await()
        } catch (cancelled: CancellationException) {
            settle(PrimerMachineReply.Failure(failure(PrimerStoreFailure.Timeout)))
            throw cancelled
        }
    }

    companion object {
        const val PRODUCT_READ_TIMEOUT_MILLIS: Long = 5_000L
        const val PURCHASE_TIMEOUT_MILLIS: Long = 120_000L

        fun reply(product: PrimerStoreProduct): PrimerMachineReply =
            PrimerMachineReply.Answer(ProductField.entries.map { it.value(product) })

        private fun noProduct(message: String): PrimerMachineFailure =
            PrimerMachineFailure(code = PrimerMachineFailure.Code.REFUSED, reason = "no-product", message = message)

        internal fun failure(error: Throwable): PrimerMachineFailure = when (error) {
            is PrimerStoreFailure.Offline -> PrimerMachineFailure(
                code = PrimerMachineFailure.Code.OFFLINE,
                reason = "offline",
                message = "You're offline.",
            )
            is PrimerStoreFailure.Timeout -> PrimerMachineFailure(
                code = PrimerMachineFailure.Code.TIMEOUT,
                reason = "timeout",
                message = "The store did not answer in time.",
            )
            is PrimerStoreFailure.Other -> PrimerMachineFailure(
                code = PrimerMachineFailure.Code.ERROR,
                reason = "store",
                message = error.described,
            )
            else -> PrimerMachineFailure(
                code = PrimerMachineFailure.Code.ERROR,
                reason = "store",
                message = error.message ?: error.toString(),
            )
        }
    }
}
