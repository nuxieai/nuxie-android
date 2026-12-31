package ai.nuxie.example.adapty

import ai.nuxie.sdk.NuxieConfiguration
import ai.nuxie.sdk.billing.PurchaseHandlingMode
import ai.nuxie.sdk.billing.PurchaseResult
import ai.nuxie.sdk.billing.RestoreResult
import ai.nuxie.sdk.billing.StoreProduct
import android.app.Activity
import com.adapty.errors.AdaptyError
import com.adapty.models.AdaptyPaywallProduct
import com.adapty.models.AdaptyProductSubscriptionDetails
import com.adapty.models.AdaptyProfile
import com.adapty.models.AdaptyPurchaseResult
import com.adapty.utils.AdaptyResult
import com.adapty.utils.ImmutableMap
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.ProductDetails
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class AdaptyCheckoutTest {
  @Test
  fun configureInstallsAppManagedModeAndPassiveStoreSyncDefaultWithOptOut() {
    val delegate = NuxieAdaptyPurchaseDelegate(
      currentActivity = { null },
      resolveProduct = { error("unused") },
    )
    val defaultConfig = NuxieConfiguration("pk_test_adapty")
    delegate.configure(defaultConfig)
    assertEquals(PurchaseHandlingMode.APP_MANAGED, defaultConfig.purchaseHandlingMode)
    assertTrue(defaultConfig.passiveStoreSync)
    assertSame(delegate, defaultConfig.purchaseDelegate)

    val optOutConfig = NuxieConfiguration("pk_test_adapty_optout")
    delegate.configure(optOutConfig, passiveStoreSync = false)
    assertEquals(PurchaseHandlingMode.APP_MANAGED, optOutConfig.purchaseHandlingMode)
    assertFalse(optOutConfig.passiveStoreSync)
    assertSame(delegate, optOutConfig.purchaseDelegate)
  }

  @Test
  fun selectsExactSubscriptionOfferAndRejectsAmbiguousOrMissingMatches() {
    val expected = mockAdaptyProduct(vendorId = "play-pro", basePlanId = "annual", offerId = "launch")
    val candidates = listOf(
      mockAdaptyProduct(vendorId = "other", basePlanId = "annual", offerId = "launch"),
      mockAdaptyProduct(vendorId = "play-pro", basePlanId = "monthly", offerId = "launch"),
      mockAdaptyProduct(vendorId = "play-pro", basePlanId = "annual", offerId = null),
      expected,
    )
    assertSame(expected, selectAdaptyPaywallProduct("play-pro", "annual", "launch", candidates))

    assertThrows(IllegalStateException::class.java) {
      selectAdaptyPaywallProduct("play-pro", "annual", "missing", candidates)
    }
    assertThrows(IllegalStateException::class.java) {
      selectAdaptyPaywallProduct("play-pro", "annual", "launch", listOf(expected, expected))
    }
    assertThrows(IllegalStateException::class.java) {
      selectAdaptyPaywallProduct("play-rental", null, null, emptyList(), purchaseOptionId = "rent-7d")
    }
  }

  @Test
  fun purchaseAndRestoreOutcomesMapCleanly() = runTest {
    val activity = Robolectric.buildActivity(Activity::class.java).create().resume().get()
    val rawDetails = rawSubDetails(priceAmountMicros = 9_990_000L, offerId = null, offerToken = "tok-annual")
    val adaptyProduct = mockAdaptyProduct(
      vendorId = "play-pro",
      basePlanId = "annual",
      offerId = null,
      rawSubDetails = rawDetails,
    )
    val storeProduct = mock(StoreProduct::class.java)
    `when`(storeProduct.productId).thenReturn("nuxie-pro")
    `when`(storeProduct.storeProductId).thenReturn("play-pro")
    `when`(storeProduct.basePlanId).thenReturn("annual")
    `when`(storeProduct.offerId).thenReturn(null)
    `when`(storeProduct.isOfferPersonalized).thenReturn(false)
    `when`(storeProduct.rawProduct).thenReturn(rawDetails)

    val profileActive = mock(AdaptyProfile::class.java)
    val activeLevel = mock(AdaptyProfile.AccessLevel::class.java)
    `when`(activeLevel.isActive).thenReturn(true)
    `when`(profileActive.accessLevels).thenReturn(immutableMap(mapOf("pro" to activeLevel)))

    val profileEmpty = mock(AdaptyProfile::class.java)
    `when`(profileEmpty.accessLevels).thenReturn(immutableMap(emptyMap()))

    val delegateSuccess = NuxieAdaptyPurchaseDelegate(
      currentActivity = { activity },
      resolveProduct = { adaptyProduct },
      makePurchase = { _, _, _ -> adaptySuccess(AdaptyPurchaseResult.Success(profileActive, null)) },
      restorePurchases = { adaptySuccess(profileActive) },
    )
    assertEquals(PurchaseResult.Purchased, delegateSuccess.purchase(storeProduct))
    assertEquals(RestoreResult.Restored, delegateSuccess.restorePurchases())

    val delegateCanceled = NuxieAdaptyPurchaseDelegate(
      currentActivity = { activity },
      resolveProduct = { adaptyProduct },
      makePurchase = { _, _, _ -> adaptySuccess(AdaptyPurchaseResult.UserCanceled) },
      restorePurchases = { adaptySuccess(profileEmpty) },
    )
    assertEquals(PurchaseResult.Cancelled, delegateCanceled.purchase(storeProduct))
    assertEquals(RestoreResult.NoPurchases, delegateCanceled.restorePurchases())

    val adaptyError = mock(AdaptyError::class.java)
    val delegatePendingAndError = NuxieAdaptyPurchaseDelegate(
      currentActivity = { activity },
      resolveProduct = { adaptyProduct },
      makePurchase = { _, _, _ -> adaptySuccess(AdaptyPurchaseResult.Pending) },
      restorePurchases = { adaptyError(adaptyError) },
    )
    assertEquals(PurchaseResult.Pending, delegatePendingAndError.purchase(storeProduct))
    val failedRestore = delegatePendingAndError.restorePurchases()
    assertTrue(failedRestore is RestoreResult.Failed)
    assertSame(adaptyError, (failedRestore as RestoreResult.Failed).cause)
  }

  @Suppress("UNCHECKED_CAST")
  private fun <T> adaptySuccess(value: T): AdaptyResult<T> {
    val ctor = AdaptyResult.Success::class.java.declaredConstructors.first()
    ctor.isAccessible = true
    return ctor.newInstance(value) as AdaptyResult<T>
  }

  @Suppress("UNCHECKED_CAST")
  private fun <T> adaptyError(error: AdaptyError): AdaptyResult<T> {
    val ctor = AdaptyResult.Error::class.java.declaredConstructors.first()
    ctor.isAccessible = true
    return ctor.newInstance(error) as AdaptyResult<T>
  }

  @Suppress("UNCHECKED_CAST")
  private fun <K, V> immutableMap(map: Map<K, V>): ImmutableMap<K, V> {
    val ctor = ImmutableMap::class.java.declaredConstructors.first { it.parameterCount == 1 }
    ctor.isAccessible = true
    return ctor.newInstance(map) as ImmutableMap<K, V>
  }

  private fun mockAdaptyProduct(
    vendorId: String,
    basePlanId: String?,
    offerId: String?,
    rawSubDetails: ProductDetails? = null,
  ): AdaptyPaywallProduct {
    val product = mock(AdaptyPaywallProduct::class.java)
    `when`(product.vendorProductId).thenReturn(vendorId)
    if (rawSubDetails != null) {
      `when`(product.productDetails).thenReturn(rawSubDetails)
    }
    if (basePlanId != null) {
      val sub = mock(AdaptyProductSubscriptionDetails::class.java)
      `when`(sub.basePlanId).thenReturn(basePlanId)
      `when`(sub.offerId).thenReturn(offerId)
      `when`(product.subscriptionDetails).thenReturn(sub)
    } else {
      `when`(product.subscriptionDetails).thenReturn(null)
    }
    return product
  }

  private fun rawSubDetails(
    priceAmountMicros: Long = 9_990_000L,
    offerId: String? = "launch",
    offerToken: String = "token",
  ): ProductDetails {
    val constructor = ProductDetails::class.java.getDeclaredConstructor(String::class.java)
    constructor.isAccessible = true
    val offerIdJson = if (offerId != null) "\"offerId\":\"$offerId\"," else ""
    return constructor.newInstance(
      """{"productId":"play-pro","type":"subs","title":"Pro","name":"Pro","description":"Pro","subscriptionOfferDetails":[{"basePlanId":"annual",${offerIdJson}"offerIdToken":"$offerToken","pricingPhases":[{"billingPeriod":"P1Y","priceCurrencyCode":"EUR","formattedPrice":"€9.99","priceAmountMicros":$priceAmountMicros,"recurrenceMode":1,"billingCycleCount":0}]}]}""",
    )
  }
}
