package ai.nuxie.example.adapty

import ai.nuxie.sdk.NuxieConfiguration
import ai.nuxie.sdk.billing.NuxiePurchaseDelegate
import ai.nuxie.sdk.billing.PurchaseHandlingMode
import ai.nuxie.sdk.billing.PurchaseResult
import ai.nuxie.sdk.billing.RestoreResult
import ai.nuxie.sdk.billing.StoreProduct
import android.app.Activity
import com.adapty.Adapty
import com.adapty.models.AdaptyPaywallProduct
import com.adapty.models.AdaptyProfile
import com.adapty.models.AdaptyPurchaseParameters
import com.adapty.models.AdaptyPurchaseResult
import com.adapty.utils.AdaptyResult
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Example source, not part of the Nuxie SDK artifact. Configure Adapty before use.
 *
 * Adapty owns Google Play purchase acknowledgment and consumption. Calling [configure]
 * installs [PurchaseHandlingMode.APP_MANAGED] with [NuxieConfiguration.passiveStoreSync]
 * enabled by default (opt-out available) so Nuxie stays read-only on Play Billing.
 */
class NuxieAdaptyPurchaseDelegate(
  private val currentActivity: () -> Activity?,
  private val resolveProduct: suspend (StoreProduct) -> AdaptyPaywallProduct,
  private val configureParameters: (StoreProduct, AdaptyPurchaseParameters.Builder) -> Unit = { _, _ -> },
) : NuxiePurchaseDelegate {
  private var makePurchaseFn: suspend (Activity, AdaptyPaywallProduct, AdaptyPurchaseParameters) -> AdaptyResult<AdaptyPurchaseResult> =
    ::defaultMakePurchase
  private var restorePurchasesFn: suspend () -> AdaptyResult<AdaptyProfile> =
    ::defaultRestorePurchases

  internal constructor(
    currentActivity: () -> Activity?,
    resolveProduct: suspend (StoreProduct) -> AdaptyPaywallProduct,
    configureParameters: (StoreProduct, AdaptyPurchaseParameters.Builder) -> Unit = { _, _ -> },
    makePurchase: suspend (Activity, AdaptyPaywallProduct, AdaptyPurchaseParameters) -> AdaptyResult<AdaptyPurchaseResult>,
    restorePurchases: suspend () -> AdaptyResult<AdaptyProfile>,
  ) : this(currentActivity, resolveProduct, configureParameters) {
    this.makePurchaseFn = makePurchase
    this.restorePurchasesFn = restorePurchases
  }

  /**
   * Configures [configuration] for Adapty coexistence:
   * [PurchaseHandlingMode.APP_MANAGED] completion ownership, [passiveStoreSync] (default `true`,
   * opt-out available), and `this` as [NuxieConfiguration.purchaseDelegate].
   */
  fun configure(
    configuration: NuxieConfiguration,
    passiveStoreSync: Boolean = true,
  ) {
    configuration.purchaseHandlingMode = PurchaseHandlingMode.APP_MANAGED
    configuration.passiveStoreSync = passiveStoreSync
    configuration.purchaseDelegate = this
  }

  override suspend fun purchase(product: StoreProduct): PurchaseResult = withContext(Dispatchers.Main.immediate) {
    try {
      val activity = requireNotNull(currentActivity()) { "A resumed host Activity is required." }
      check(!activity.isFinishing && !activity.isDestroyed) { "Host Activity is closing." }
      val adaptyProduct = resolveProduct(product)
      check(adaptyProduct.vendorProductId == product.storeProductId) {
        "Adapty product mismatch: expected ${product.storeProductId}, got ${adaptyProduct.vendorProductId}."
      }
      val paramsBuilder = AdaptyPurchaseParameters.Builder()
        .withOfferPersonalized(product.isOfferPersonalized)
      configureParameters(product, paramsBuilder)
      val result = makePurchaseFn(activity, adaptyProduct, paramsBuilder.build())
      mapAdaptyPurchaseResult(result)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      PurchaseResult.Failed(failure)
    }
  }

  override suspend fun restorePurchases(): RestoreResult = try {
    mapAdaptyRestoreResult(restorePurchasesFn())
  } catch (cancelled: CancellationException) {
    throw cancelled
  } catch (failure: Exception) {
    RestoreResult.Failed(failure)
  }

  private companion object {
    suspend fun defaultMakePurchase(
      activity: Activity,
      product: AdaptyPaywallProduct,
      params: AdaptyPurchaseParameters,
    ): AdaptyResult<AdaptyPurchaseResult> = suspendCancellableCoroutine { cont ->
      Adapty.makePurchase(activity, product, params) { result ->
        if (cont.isActive) cont.resume(result)
      }
    }

    suspend fun defaultRestorePurchases(): AdaptyResult<AdaptyProfile> =
      suspendCancellableCoroutine { cont ->
        Adapty.restorePurchases { result ->
          if (cont.isActive) cont.resume(result)
        }
      }
  }
}

internal fun selectAdaptyPaywallProduct(
  storeProductId: String,
  basePlanId: String?,
  offerId: String?,
  products: List<AdaptyPaywallProduct>,
): AdaptyPaywallProduct = products.singleOrNull { candidate ->
  if (candidate.vendorProductId != storeProductId) return@singleOrNull false
  val sub = candidate.subscriptionDetails
  if (sub == null) {
    basePlanId == null && offerId == null
  } else {
    sub.basePlanId == basePlanId && sub.offerId == offerId
  }
} ?: error("Adapty cannot resolve the exact displayed Google Play product or offer.")

internal fun mapAdaptyPurchaseResult(result: AdaptyResult<AdaptyPurchaseResult>): PurchaseResult =
  when (result) {
    is AdaptyResult.Success -> when (result.value) {
      is AdaptyPurchaseResult.Success -> PurchaseResult.Purchased
      is AdaptyPurchaseResult.UserCanceled -> PurchaseResult.Cancelled
      is AdaptyPurchaseResult.Pending -> PurchaseResult.Pending
    }
    is AdaptyResult.Error -> PurchaseResult.Failed(result.error)
  }

internal fun mapAdaptyRestoreResult(result: AdaptyResult<AdaptyProfile>): RestoreResult =
  when (result) {
    is AdaptyResult.Success -> {
      val hasActiveAccess = result.value.accessLevels.values.any { it.isActive }
      if (hasActiveAccess) RestoreResult.Restored else RestoreResult.NoPurchases
    }
    is AdaptyResult.Error -> RestoreResult.Failed(result.error)
  }
