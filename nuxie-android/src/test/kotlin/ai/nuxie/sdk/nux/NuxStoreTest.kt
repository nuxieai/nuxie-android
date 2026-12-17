package ai.nuxie.sdk.nux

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

class NuxStoreTest {

    private val publication = NuxPublication(
        schema = NuxPublication.SUPPORTED_SCHEMA,
        experienceId = "exp_store",
        experienceVersionId = "ver_store_1",
        versionNumber = 1,
        environment = "live",
        appPlatformId = "plat_android",
        buildId = "build_1",
        plan = NuxPublication.File("plans/p.bin", "a".repeat(64), 10L),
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
        assertEquals(NuxStoreOffer.Kind.FREE_TRIAL, offer.kind)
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
        assertEquals(NuxStoreOffer.Kind.PAY_AS_YOU_GO, payg.offer?.kind)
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
        assertEquals(NuxStoreOffer.Kind.PAY_UP_FRONT, upfront.offer?.kind)
        assertEquals(3.0, upfront.offer?.units)
        assertEquals(1.0, upfront.offer?.periods)
    }

    @Suppress("DEPRECATION")
    @Test
    fun classifyBillingAndNetworkErrorsMapsOfflineTimeoutAndOther() {
        assertEquals(NuxStoreFailure.Offline, NuxieStoreService.classifyBillingCode(BillingClient.BillingResponseCode.NETWORK_ERROR, ""))
        assertEquals(NuxStoreFailure.Offline, NuxieStoreService.classifyBillingCode(BillingClient.BillingResponseCode.SERVICE_DISCONNECTED, ""))
        assertEquals(NuxStoreFailure.Offline, NuxieStoreService.classifyBillingCode(BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, ""))
        assertEquals(NuxStoreFailure.Timeout, NuxieStoreService.classifyBillingCode(BillingClient.BillingResponseCode.SERVICE_TIMEOUT, ""))
        assertEquals(
            NuxStoreFailure.Other("developer error"),
            NuxieStoreService.classifyBillingCode(BillingClient.BillingResponseCode.DEVELOPER_ERROR, "developer error"),
        )
        assertEquals(NuxStoreFailure.Timeout, NuxieStoreService.classifyStoreError(SocketTimeoutException("slow")))
        assertEquals(NuxStoreFailure.Offline, NuxieStoreService.classifyStoreError(UnknownHostException("no dns")))
        assertEquals(
            NuxStoreFailure.Offline,
            NuxieStoreService.classifyStoreError(
                RuntimeException("wrapped", BillingUnavailableException(BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, "down")),
            ),
        )
    }

    @Test
    fun nuxStoreReadsAndroidArgumentEncodesTwelveFieldsAndHandlesTimeoutAndExterns() = runBlocking {
        val sampleProduct = NuxStoreProduct(
            id = "pro_yearly",
            title = "Pro Yearly",
            price = "$59.88",
            period = "year",
            perMonth = "$4.99",
            owned = false,
            offer = NuxStoreOffer(
                kind = NuxStoreOffer.Kind.FREE_TRIAL,
                price = "$0.00",
                period = "day",
                units = 7.0,
                periods = 1.0,
                eligible = true,
            ),
        )
        val purchaseArgs = mutableListOf<Triple<String, Long, String>>()
        val restorePersons = mutableListOf<Long>()

        val fakeService = object : NuxStoreService {
            override suspend fun product(id: String): NuxStoreProduct? = when (id) {
                "pro_yearly" -> sampleProduct
                "offline_sku" -> throw NuxStoreFailure.Offline
                else -> null
            }

            override suspend fun purchase(id: String, person: Long, publication: NuxPublication): NuxPurchaseStatus {
                purchaseArgs.add(Triple(id, person, publication.experienceVersionId))
                return NuxPurchaseStatus.COMPLETED
            }

            override suspend fun restore(person: Long): NuxPurchaseStatus {
                restorePersons.add(person)
                return NuxPurchaseStatus.CANCELLED
            }
        }

        val store = NuxStore(
            service = fakeService,
            person = 42L,
            publication = publication,
            scope = this,
        )

        // product(ios:, android:) reads the android argument and encodes all 12 fields in order.
        val productReply = store.perform(
            NuxMachineCall(
                externName = "product",
                arguments = listOf(
                    NuxMachineValue.NamedField("ios", NuxMachineValue.TextValue("ios_only_sku")),
                    NuxMachineValue.NamedField("android", NuxMachineValue.TextValue("pro_yearly")),
                ),
            ),
        ).await()
        assertEquals(
            NuxMachineReply.Answer(
                listOf(
                    NuxMachineValue.TextValue("pro_yearly"),
                    NuxMachineValue.TextValue("Pro Yearly"),
                    NuxMachineValue.TextValue("$59.88"),
                    NuxMachineValue.TextValue("year"),
                    NuxMachineValue.TextValue("$4.99"),
                    NuxMachineValue.BoolValue(false),
                    NuxMachineValue.EnumValue("free_trial"),
                    NuxMachineValue.TextValue("$0.00"),
                    NuxMachineValue.TextValue("day"),
                    NuxMachineValue.NumberValue(7.0),
                    NuxMachineValue.NumberValue(1.0),
                    NuxMachineValue.BoolValue(true),
                ),
            ),
            productReply,
        )

        // Missing android argument fails with refused/no-product even when ios is present.
        val missingAndroid = store.perform(
            NuxMachineCall(
                externName = "product",
                arguments = listOf(NuxMachineValue.NamedField("ios", NuxMachineValue.TextValue("ios_only"))),
            ),
        ).await()
        assertTrue(missingAndroid is NuxMachineReply.Failure)
        assertEquals(NuxMachineFailure.Code.REFUSED, (missingAndroid as NuxMachineReply.Failure).failure.code)
        assertEquals("no-product", missingAndroid.failure.reason)

        // Offline store error maps to OFFLINE failure.
        val offlineReply = store.perform(
            NuxMachineCall(
                externName = "product",
                arguments = listOf(NuxMachineValue.NamedField("android", NuxMachineValue.TextValue("offline_sku"))),
            ),
        ).await()
        assertEquals(
            NuxMachineFailure.Code.OFFLINE,
            (offlineReply as NuxMachineReply.Failure).failure.code,
        )

        // purchase(product:) extracts id from Product shape and forwards person + publication.
        val purchaseReply = store.perform(
            NuxMachineCall(
                externName = "purchase",
                arguments = listOf(
                    NuxMachineValue.NamedField(
                        "product",
                        NuxMachineValue.ShapeValue(
                            listOf(NuxMachineValue.NamedField("id", NuxMachineValue.TextValue("pro_yearly"))),
                        ),
                    ),
                ),
            ),
        ).await()
        assertEquals(NuxMachineReply.Purchase(NuxPurchaseStatus.COMPLETED), purchaseReply)
        assertEquals(listOf(Triple("pro_yearly", 42L, "ver_store_1")), purchaseArgs)

        // restore() forwards person.
        val restoreReply = store.perform(NuxMachineCall("restore", emptyList())).await()
        assertEquals(NuxMachineReply.Purchase(NuxPurchaseStatus.CANCELLED), restoreReply)
        assertEquals(listOf(42L), restorePersons)

        // Unknown extern fails exceptionally with NuxMachineStoreFault.UnknownExtern.
        val unknown = runCatching {
            store.perform(NuxMachineCall("manage", emptyList())).await()
        }.exceptionOrNull()
        assertTrue(unknown is NuxMachineStoreFault.UnknownExtern)
        assertEquals("manage", (unknown as NuxMachineStoreFault.UnknownExtern).externName)
    }

    @Test
    fun nuxStoreProductReadTimesOutWhenStoreHangs() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val timerReady = CompletableDeferred<Unit>()
        val fetchCount = AtomicInteger(0)
        val hungService = object : NuxStoreService {
            override suspend fun product(id: String): NuxStoreProduct? {
                fetchCount.incrementAndGet()
                gate.await()
                return null
            }

            override suspend fun purchase(id: String, person: Long, publication: NuxPublication) = NuxPurchaseStatus.FAILED
            override suspend fun restore(person: Long) = NuxPurchaseStatus.FAILED
        }
        val store = NuxStore(
            service = hungService,
            person = 1L,
            publication = publication,
            scope = this,
            productReadTimeoutMillis = 50L,
            delayMillis = { timerReady.await() },
        )

        val deferred = store.perform(
            NuxMachineCall(
                externName = "product",
                arguments = listOf(NuxMachineValue.NamedField("android", NuxMachineValue.TextValue("slow_sku"))),
            ),
        )
        assertFalse(deferred.isCompleted)
        timerReady.complete(Unit)

        val reply = deferred.await()
        assertTrue(reply is NuxMachineReply.Failure)
        assertEquals(NuxMachineFailure.Code.TIMEOUT, (reply as NuxMachineReply.Failure).failure.code)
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

    @Test
    fun cancelledPurchaseStatusUsesSingleLCanceledWireValue() {
        assertEquals("canceled", NuxPurchaseStatus.CANCELLED.wireValue)
    }

    @Test
    fun purchaseRoutesToWebBreakoutByExplicitCheckoutAndPrefersWebBreakout() = runBlocking {
        val productShape = NuxMachineValue.ShapeValue(
            listOf(NuxMachineValue.NamedField("id", NuxMachineValue.TextValue("pro_sub:yearly"))),
        )
        val playProduct = NuxStoreProduct(
            id = "pro_sub:yearly",
            title = "Pro Yearly",
            price = "$59.99",
            period = "year",
            perMonth = "$4.99",
            owned = false,
        )

        // 1. Default policy (prefersWebBreakout == false): explicit checkout="web_breakout" uses mapped web ID.
        val askedA = mutableListOf<String>()
        val serviceA = object : NuxStoreService {
            override val prefersWebBreakout: Boolean = false
            override suspend fun product(id: String): NuxStoreProduct {
                askedA.add("product $id")
                return playProduct
            }
            override suspend fun purchase(id: String, person: Long, publication: NuxPublication): NuxPurchaseStatus {
                askedA.add("purchase $id")
                return NuxPurchaseStatus.COMPLETED
            }
            override suspend fun purchaseViaWebBreakout(
                nativeProductId: String,
                webProductId: String,
                person: Long,
                publication: NuxPublication,
            ): NuxPurchaseStatus {
                askedA.add("breakout $nativeProductId->$webProductId")
                return NuxPurchaseStatus.CANCELLED
            }
            override suspend fun restore(person: Long): NuxPurchaseStatus = NuxPurchaseStatus.FAILED
        }
        val storeA = NuxStore(service = serviceA, person = 42L, publication = publication)
        storeA.perform(
            NuxMachineCall(
                externName = "product",
                arguments = listOf(
                    NuxMachineValue.NamedField("android", NuxMachineValue.TextValue("pro_sub:yearly")),
                    NuxMachineValue.NamedField("web", NuxMachineValue.TextValue("price_web_yearly")),
                ),
            ),
        ).await()

        val defaultReply = storeA.perform(
            NuxMachineCall(
                externName = "purchase",
                arguments = listOf(NuxMachineValue.NamedField("product", productShape)),
            ),
        ).await()
        assertEquals(NuxMachineReply.Purchase(NuxPurchaseStatus.COMPLETED), defaultReply)

        val explicitBreakoutReply = storeA.perform(
            NuxMachineCall(
                externName = "purchase",
                arguments = listOf(
                    NuxMachineValue.NamedField("product", productShape),
                    NuxMachineValue.NamedField("checkout", NuxMachineValue.EnumValue("web_breakout")),
                ),
            ),
        ).await()
        assertEquals(NuxMachineReply.Purchase(NuxPurchaseStatus.CANCELLED), explicitBreakoutReply)
        assertEquals(
            listOf("product pro_sub:yearly", "purchase pro_sub:yearly", "breakout pro_sub:yearly->price_web_yearly"),
            askedA,
        )

        // 2. prefersWebBreakout == true: omitted checkout uses mapped web ID, explicit "native" forces Play.
        val askedB = mutableListOf<String>()
        val serviceB = object : NuxStoreService {
            override val prefersWebBreakout: Boolean = true
            override suspend fun product(id: String): NuxStoreProduct {
                askedB.add("product $id")
                return playProduct
            }
            override suspend fun purchase(id: String, person: Long, publication: NuxPublication): NuxPurchaseStatus {
                askedB.add("purchase $id")
                return NuxPurchaseStatus.COMPLETED
            }
            override suspend fun purchaseViaWebBreakout(
                nativeProductId: String,
                webProductId: String,
                person: Long,
                publication: NuxPublication,
            ): NuxPurchaseStatus {
                askedB.add("breakout $nativeProductId->$webProductId")
                return NuxPurchaseStatus.COMPLETED
            }
            override suspend fun restore(person: Long): NuxPurchaseStatus = NuxPurchaseStatus.FAILED
        }
        val storeB = NuxStore(service = serviceB, person = 42L, publication = publication)
        storeB.perform(
            NuxMachineCall(
                externName = "product",
                arguments = listOf(
                    NuxMachineValue.NamedField("android", NuxMachineValue.TextValue("pro_sub:yearly")),
                    NuxMachineValue.NamedField("web", NuxMachineValue.TextValue("price_web_yearly")),
                ),
            ),
        ).await()

        storeB.perform(
            NuxMachineCall(
                externName = "purchase",
                arguments = listOf(NuxMachineValue.NamedField("product", productShape)),
            ),
        ).await()
        storeB.perform(
            NuxMachineCall(
                externName = "purchase",
                arguments = listOf(
                    NuxMachineValue.NamedField("product", productShape),
                    NuxMachineValue.NamedField("checkout", NuxMachineValue.EnumValue("native")),
                ),
            ),
        ).await()
        // 3. Re-declaring the same Android product without a `web` ID clears any prior web mapping.
        storeB.perform(
            NuxMachineCall(
                externName = "product",
                arguments = listOf(
                    NuxMachineValue.NamedField("android", NuxMachineValue.TextValue("pro_sub:yearly")),
                ),
            ),
        ).await()
        storeB.perform(
            NuxMachineCall(
                externName = "purchase",
                arguments = listOf(NuxMachineValue.NamedField("product", productShape)),
            ),
        ).await()
        assertEquals(
            listOf(
                "product pro_sub:yearly",
                "breakout pro_sub:yearly->price_web_yearly",
                "purchase pro_sub:yearly",
                "product pro_sub:yearly",
                "purchase pro_sub:yearly",
            ),
            askedB,
        )
    }
}
