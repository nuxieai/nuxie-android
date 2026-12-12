package ai.nuxie.sdk.primer

import ai.nuxie.sdk.billing.ActivePurchasesResult
import ai.nuxie.sdk.billing.BillingUnavailableException
import ai.nuxie.sdk.billing.PlayBillingGateway
import ai.nuxie.sdk.billing.PlayOneTimePurchaseOffer
import ai.nuxie.sdk.billing.PlayPricingPhase
import ai.nuxie.sdk.billing.PlayProductDetails
import ai.nuxie.sdk.billing.PlayPurchase
import ai.nuxie.sdk.billing.PlayRecurrenceMode
import ai.nuxie.sdk.billing.PlaySubscriptionOffer
import ai.nuxie.sdk.billing.ProductDetailsQuery
import ai.nuxie.sdk.billing.ProductDetailsQueryResult
import ai.nuxie.sdk.billing.StoredPurchaseState
import com.android.billingclient.api.BillingClient
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrimerStoreTest {

    private val publication = PrimerPublication(
        schema = PrimerPublication.SUPPORTED_SCHEMA,
        experienceId = "exp_store",
        experienceVersionId = "ver_store_1",
        versionNumber = 1,
        environment = "live",
        appPlatformId = "plat_android",
        buildId = "build_1",
        plan = PrimerPublication.File("plans/p.bin", "a".repeat(64), 10L),
        views = PrimerPublication.File("views/v.bin", "b".repeat(64), 20L),
        assets = emptyList(),
    )

    @Test
    fun parseProductIdAndIsoPeriodAndPerMonthFollowContract() {
        assertEquals(NuxieStoreService.ParsedProductId("pro_monthly", null), NuxieStoreService.parseProductId("pro_monthly"))
        assertEquals(NuxieStoreService.ParsedProductId("pro_sub", "yearly"), NuxieStoreService.parseProductId("pro_sub:yearly"))
        assertNull(NuxieStoreService.parseProductId(""))
        assertNull(NuxieStoreService.parseProductId("pro_sub:"))
        assertNull(NuxieStoreService.parseProductId(":yearly"))

        assertEquals(NuxieStoreService.ParsedIsoPeriod("day", 7), NuxieStoreService.parseIsoPeriod("P7D"))
        assertEquals(NuxieStoreService.ParsedIsoPeriod("week", 2), NuxieStoreService.parseIsoPeriod("P2W"))
        assertEquals(NuxieStoreService.ParsedIsoPeriod("month", 3), NuxieStoreService.parseIsoPeriod("P3M"))
        assertEquals(NuxieStoreService.ParsedIsoPeriod("year", 1), NuxieStoreService.parseIsoPeriod("P1Y"))
        assertNull(NuxieStoreService.parseIsoPeriod("P0M"))
        assertNull(NuxieStoreService.parseIsoPeriod("invalid"))

        assertEquals("$4.99", NuxieStoreService.perMonth(59_880_000L, "USD", "P1Y", Locale.US))
        assertEquals("$10.00", NuxieStoreService.perMonth(30_000_000L, "USD", "P3M", Locale.US))
        assertNull(NuxieStoreService.perMonth(2_990_000L, "USD", "P1W", Locale.US))
        assertNull(NuxieStoreService.perMonth(990_000L, "USD", "P1D", Locale.US))
    }

    @Test
    fun projectPlaySubscriptionProductExtractsRecurringPeriodAndIntroOffers() {
        val trialOffer = PlaySubscriptionOffer(
            basePlanId = "yearly",
            offerId = "free-7d",
            offerToken = "tok-trial",
            offerTags = emptyList(),
            pricingPhases = listOf(
                PlayPricingPhase(0L, "P7D", 1, PlayRecurrenceMode.FINITE),
                PlayPricingPhase(59_880_000L, "P1Y", 0, PlayRecurrenceMode.INFINITE),
            ),
        )
        val details = PlayProductDetails(
            productId = "pro_sub",
            productType = BillingClient.ProductType.SUBS,
            rawProduct = null,
            subscriptionOffers = listOf(trialOffer),
        )

        val projected = requireNotNull(
            NuxieStoreService.projectProduct(
                id = "pro_sub:yearly",
                parsed = NuxieStoreService.ParsedProductId("pro_sub", "yearly"),
                details = details,
                owned = true,
                locale = Locale.US,
            ),
        )
        assertEquals("pro_sub:yearly", projected.id)
        assertEquals("pro_sub", projected.title)
        assertEquals("year", projected.period)
        assertTrue(projected.owned)
        val offer = requireNotNull(projected.offer)
        assertEquals(PrimerStoreOffer.Kind.FREE_TRIAL, offer.kind)
        assertEquals("day", offer.period)
        assertEquals(7.0, offer.units)
        assertEquals(1.0, offer.periods)
        assertTrue(offer.eligible)

        // Pay-as-you-go (>1 cycles) vs pay-up-front (1 cycle) classification.
        val paygDetails = details.copy(
            subscriptionOffers = listOf(
                trialOffer.copy(
                    offerId = "intro-3m",
                    pricingPhases = listOf(
                        PlayPricingPhase(1_990_000L, "P1M", 3, PlayRecurrenceMode.FINITE),
                        PlayPricingPhase(9_990_000L, "P1M", 0, PlayRecurrenceMode.INFINITE),
                    ),
                ),
            ),
        )
        val payg = requireNotNull(
            NuxieStoreService.projectProduct("pro_sub:yearly", NuxieStoreService.ParsedProductId("pro_sub", "yearly"), paygDetails, false, Locale.US),
        )
        assertEquals(PrimerStoreOffer.Kind.PAY_AS_YOU_GO, payg.offer?.kind)
        assertEquals(3.0, payg.offer?.periods)

        val upfrontDetails = details.copy(
            subscriptionOffers = listOf(
                trialOffer.copy(
                    offerId = "intro-upfront",
                    pricingPhases = listOf(
                        PlayPricingPhase(9_990_000L, "P3M", 1, PlayRecurrenceMode.FINITE),
                        PlayPricingPhase(59_880_000L, "P1Y", 0, PlayRecurrenceMode.INFINITE),
                    ),
                ),
            ),
        )
        val upfront = requireNotNull(
            NuxieStoreService.projectProduct("pro_sub:yearly", NuxieStoreService.ParsedProductId("pro_sub", "yearly"), upfrontDetails, false, Locale.US),
        )
        assertEquals(PrimerStoreOffer.Kind.PAY_UP_FRONT, upfront.offer?.kind)
        assertEquals(3.0, upfront.offer?.units)
        assertEquals(1.0, upfront.offer?.periods)
    }

    @Suppress("DEPRECATION")
    @Test
    fun classifyBillingAndNetworkErrorsMapsOfflineTimeoutAndOther() {
        assertEquals(PrimerStoreFailure.Offline, NuxieStoreService.classifyBillingCode(BillingClient.BillingResponseCode.NETWORK_ERROR, ""))
        assertEquals(PrimerStoreFailure.Offline, NuxieStoreService.classifyBillingCode(BillingClient.BillingResponseCode.SERVICE_DISCONNECTED, ""))
        assertEquals(PrimerStoreFailure.Offline, NuxieStoreService.classifyBillingCode(BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, ""))
        assertEquals(PrimerStoreFailure.Timeout, NuxieStoreService.classifyBillingCode(BillingClient.BillingResponseCode.SERVICE_TIMEOUT, ""))
        assertEquals(
            PrimerStoreFailure.Other("developer error"),
            NuxieStoreService.classifyBillingCode(BillingClient.BillingResponseCode.DEVELOPER_ERROR, "developer error"),
        )
        assertEquals(PrimerStoreFailure.Timeout, NuxieStoreService.classifyStoreError(SocketTimeoutException("slow")))
        assertEquals(PrimerStoreFailure.Offline, NuxieStoreService.classifyStoreError(UnknownHostException("no dns")))
        assertEquals(
            PrimerStoreFailure.Offline,
            NuxieStoreService.classifyStoreError(
                RuntimeException("wrapped", BillingUnavailableException(BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, "down")),
            ),
        )
    }

    @Test
    fun nuxStoreReadsAndroidArgumentEncodesTwelveFieldsAndHandlesTimeoutAndExterns() = runBlocking {
        val sampleProduct = PrimerStoreProduct(
            id = "pro_yearly",
            title = "Pro Yearly",
            price = "$59.88",
            period = "year",
            perMonth = "$4.99",
            owned = false,
            offer = PrimerStoreOffer(
                kind = PrimerStoreOffer.Kind.FREE_TRIAL,
                price = "$0.00",
                period = "day",
                units = 7.0,
                periods = 1.0,
                eligible = true,
            ),
        )
        val purchaseArgs = mutableListOf<Triple<String, Long, String>>()
        val restorePersons = mutableListOf<Long>()

        val fakeService = object : PrimerStoreService {
            override suspend fun product(id: String): PrimerStoreProduct? = when (id) {
                "pro_yearly" -> sampleProduct
                "offline_sku" -> throw PrimerStoreFailure.Offline
                else -> null
            }

            override suspend fun purchase(id: String, person: Long, publication: PrimerPublication): PrimerPurchaseStatus {
                purchaseArgs.add(Triple(id, person, publication.experienceVersionId))
                return PrimerPurchaseStatus.COMPLETED
            }

            override suspend fun restore(person: Long): PrimerPurchaseStatus {
                restorePersons.add(person)
                return PrimerPurchaseStatus.CANCELLED
            }
        }

        val store = PrimerStore(
            service = fakeService,
            person = 42L,
            publication = publication,
            scope = this,
        )

        // product(ios:, android:) reads the android argument and encodes all 12 fields in order.
        val productReply = store.perform(
            PrimerMachineCall(
                externName = "product",
                arguments = listOf(
                    PrimerMachineValue.NamedField("ios", PrimerMachineValue.TextValue("ios_only_sku")),
                    PrimerMachineValue.NamedField("android", PrimerMachineValue.TextValue("pro_yearly")),
                ),
            ),
        ).await()
        assertEquals(
            PrimerMachineReply.Answer(
                listOf(
                    PrimerMachineValue.TextValue("pro_yearly"),
                    PrimerMachineValue.TextValue("Pro Yearly"),
                    PrimerMachineValue.TextValue("$59.88"),
                    PrimerMachineValue.TextValue("year"),
                    PrimerMachineValue.TextValue("$4.99"),
                    PrimerMachineValue.BoolValue(false),
                    PrimerMachineValue.EnumValue("free_trial"),
                    PrimerMachineValue.TextValue("$0.00"),
                    PrimerMachineValue.TextValue("day"),
                    PrimerMachineValue.NumberValue(7.0),
                    PrimerMachineValue.NumberValue(1.0),
                    PrimerMachineValue.BoolValue(true),
                ),
            ),
            productReply,
        )

        // Missing android argument fails with refused/no-product even when ios is present.
        val missingAndroid = store.perform(
            PrimerMachineCall(
                externName = "product",
                arguments = listOf(PrimerMachineValue.NamedField("ios", PrimerMachineValue.TextValue("ios_only"))),
            ),
        ).await()
        assertTrue(missingAndroid is PrimerMachineReply.Failure)
        assertEquals(PrimerMachineFailure.Code.REFUSED, (missingAndroid as PrimerMachineReply.Failure).failure.code)
        assertEquals("no-product", missingAndroid.failure.reason)

        // Offline store error maps to OFFLINE failure.
        val offlineReply = store.perform(
            PrimerMachineCall(
                externName = "product",
                arguments = listOf(PrimerMachineValue.NamedField("android", PrimerMachineValue.TextValue("offline_sku"))),
            ),
        ).await()
        assertEquals(
            PrimerMachineFailure.Code.OFFLINE,
            (offlineReply as PrimerMachineReply.Failure).failure.code,
        )

        // purchase(product:) extracts id from Product shape and forwards person + publication.
        val purchaseReply = store.perform(
            PrimerMachineCall(
                externName = "purchase",
                arguments = listOf(
                    PrimerMachineValue.NamedField(
                        "product",
                        PrimerMachineValue.ShapeValue(
                            listOf(PrimerMachineValue.NamedField("id", PrimerMachineValue.TextValue("pro_yearly"))),
                        ),
                    ),
                ),
            ),
        ).await()
        assertEquals(PrimerMachineReply.Purchase(PrimerPurchaseStatus.COMPLETED), purchaseReply)
        assertEquals(listOf(Triple("pro_yearly", 42L, "ver_store_1")), purchaseArgs)

        // restore() forwards person.
        val restoreReply = store.perform(PrimerMachineCall("restore", emptyList())).await()
        assertEquals(PrimerMachineReply.Purchase(PrimerPurchaseStatus.CANCELLED), restoreReply)
        assertEquals(listOf(42L), restorePersons)

        // Unknown extern fails exceptionally with PrimerMachineStoreFault.UnknownExtern.
        val unknown = runCatching {
            store.perform(PrimerMachineCall("manage", emptyList())).await()
        }.exceptionOrNull()
        assertTrue(unknown is PrimerMachineStoreFault.UnknownExtern)
        assertEquals("manage", (unknown as PrimerMachineStoreFault.UnknownExtern).externName)
    }

    @Test
    fun nuxStoreProductReadTimesOutWhenStoreHangs() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val timerReady = CompletableDeferred<Unit>()
        val fetchCount = AtomicInteger(0)
        val hungService = object : PrimerStoreService {
            override suspend fun product(id: String): PrimerStoreProduct? {
                fetchCount.incrementAndGet()
                gate.await()
                return null
            }

            override suspend fun purchase(id: String, person: Long, publication: PrimerPublication) = PrimerPurchaseStatus.FAILED
            override suspend fun restore(person: Long) = PrimerPurchaseStatus.FAILED
        }
        val store = PrimerStore(
            service = hungService,
            person = 1L,
            publication = publication,
            scope = this,
            productReadTimeoutMillis = 50L,
            delayMillis = { timerReady.await() },
        )

        val deferred = store.perform(
            PrimerMachineCall(
                externName = "product",
                arguments = listOf(PrimerMachineValue.NamedField("android", PrimerMachineValue.TextValue("slow_sku"))),
            ),
        )
        assertFalse(deferred.isCompleted)
        timerReady.complete(Unit)

        val reply = deferred.await()
        assertTrue(reply is PrimerMachineReply.Failure)
        assertEquals(PrimerMachineFailure.Code.TIMEOUT, (reply as PrimerMachineReply.Failure).failure.code)
        assertEquals("timeout", reply.failure.reason)
        assertEquals(1, fetchCount.get())
    }

    @Test
    fun selectSubscriptionOfferSkipsIgnoredOfferTagsAndSelectsBestEligibleOffer() {
        val ignoredOffer = PlaySubscriptionOffer(
            basePlanId = "annual",
            offerId = "summer-promo",
            offerToken = "ignored-token",
            offerTags = listOf("summer-ignore-offer"),
            pricingPhases = listOf(
                PlayPricingPhase(0L, "P30D", 1, PlayRecurrenceMode.FINITE),
                PlayPricingPhase(9_990_000L, "P1Y", 0, PlayRecurrenceMode.INFINITE),
            ),
        )
        val eligibleOffer = PlaySubscriptionOffer(
            basePlanId = "annual",
            offerId = "welcome",
            offerToken = "welcome-token",
            offerTags = listOf("welcome"),
            pricingPhases = listOf(
                PlayPricingPhase(0L, "P7D", 1, PlayRecurrenceMode.FINITE),
                PlayPricingPhase(9_990_000L, "P1Y", 0, PlayRecurrenceMode.INFINITE),
            ),
        )
        val basePlan = PlaySubscriptionOffer(
            basePlanId = "annual",
            offerId = null,
            offerToken = "base-token",
            offerTags = emptyList(),
            pricingPhases = listOf(
                PlayPricingPhase(9_990_000L, "P1Y", 0, PlayRecurrenceMode.INFINITE),
            ),
        )
        val details = PlayProductDetails(
            productId = "play-pro",
            productType = BillingClient.ProductType.SUBS,
            rawProduct = null,
            subscriptionOffers = listOf(ignoredOffer, eligibleOffer, basePlan),
        )

        val selected = requireNotNull(NuxieStoreService.selectSubscriptionOffer(details, "annual"))
        assertEquals("welcome", selected.offerId)
        assertEquals("welcome-token", selected.offerToken)

        // When only an ignored offer and the base plan exist, fall back to the base plan.
        val onlyIgnoredAndBase = details.copy(subscriptionOffers = listOf(ignoredOffer, basePlan))
        val fallback = requireNotNull(NuxieStoreService.selectSubscriptionOffer(onlyIgnoredAndBase, "annual"))
        assertNull(fallback.offerId)
        assertEquals("base-token", fallback.offerToken)
    }

    @Test
    fun selectOneTimeOfferPreservesDiscountedInAppOfferIdAndPurchaseOption() {
        val standardOffer = PlayOneTimePurchaseOffer(
            purchaseOptionId = "std-opt",
            offerId = null,
            offerToken = "std-token",
        )
        val discountedOffer = PlayOneTimePurchaseOffer(
            purchaseOptionId = "promo-opt",
            offerId = "spring_discount",
            offerToken = "discount-token",
        )
        val details = PlayProductDetails(
            productId = "lifetime_pro",
            productType = BillingClient.ProductType.INAPP,
            rawProduct = null,
            subscriptionOffers = emptyList(),
            oneTimePurchaseOfferToken = "discount-token",
            oneTimePurchaseOffers = listOf(standardOffer, discountedOffer),
        )

        val selected = requireNotNull(NuxieStoreService.selectOneTimeOffer(details))
        assertEquals("spring_discount", selected.offerId)
        assertEquals("promo-opt", selected.purchaseOptionId)
        assertEquals("discount-token", selected.offerToken)
    }
}
