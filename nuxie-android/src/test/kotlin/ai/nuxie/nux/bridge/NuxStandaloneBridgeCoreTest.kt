package ai.nuxie.nux.bridge

import ai.nuxie.nux.NuxCachePolicy
import ai.nuxie.nux.NuxColorSchemeMode
import ai.nuxie.nux.NuxConfiguration
import ai.nuxie.nux.NuxDefaultAppAdapter
import ai.nuxie.nux.NuxError
import ai.nuxie.nux.NuxExternHandler
import ai.nuxie.nux.NuxExternKey
import ai.nuxie.nux.NuxExternResult
import ai.nuxie.nux.NuxFailureCode
import ai.nuxie.nux.NuxLoader
import ai.nuxie.nux.NuxOutcome
import ai.nuxie.nux.NuxPlayBillingAdapter
import ai.nuxie.nux.NuxPresentationMode
import ai.nuxie.nux.NuxPublicKey
import ai.nuxie.nux.NuxSource
import ai.nuxie.nux.NuxStoreError
import ai.nuxie.nux.NuxStoreOffer
import ai.nuxie.nux.NuxStoreOfferKind
import ai.nuxie.nux.NuxStoreProduct
import ai.nuxie.nux.NuxStorePurchaseStatus
import ai.nuxie.nux.NuxSurfaceView
import ai.nuxie.nux.NuxTrustPolicy
import ai.nuxie.nux.NuxValue
import android.app.Activity
import android.content.Context
import android.widget.FrameLayout
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class NuxStandaloneBridgeCoreTest {

    private companion object {
        const val TEST_PUBKEY = "nuxpub1:11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo="
    }

    private class FakeModalHandle(
        val config: NuxConfiguration,
    ) : NuxBridgeModalHandle {
        val resourceUpdates = CopyOnWriteArrayList<Map<String, NuxValue>>()
        val colorSchemeUpdates = CopyOnWriteArrayList<NuxColorSchemeMode>()
        var latestSendHandlers: Map<NuxExternKey, NuxExternHandler> = config.sendHandlers
        var latestSourceHandlers: Map<NuxExternKey, NuxExternHandler> = config.sourceHandlers
        val dismissReasons = CopyOnWriteArrayList<String?>()
        val teardownCount = AtomicInteger(0)

        override fun updateResources(resources: Map<String, NuxValue>) {
            resourceUpdates.add(resources)
        }

        override fun setColorScheme(mode: NuxColorSchemeMode) {
            colorSchemeUpdates.add(mode)
        }

        override fun updateHandlers(
            sendHandlers: Map<NuxExternKey, NuxExternHandler>,
            sourceHandlers: Map<NuxExternKey, NuxExternHandler>,
        ) {
            latestSendHandlers = sendHandlers
            latestSourceHandlers = sourceHandlers
        }

        override suspend fun dismiss(reason: String?) {
            dismissReasons.add(reason)
        }

        override fun teardown() {
            teardownCount.incrementAndGet()
        }
    }

    private fun newCore(
        activity: Activity? = Robolectric.buildActivity(Activity::class.java).create().get(),
        context: Context = RuntimeEnvironment.getApplication(),
        eventSink: ((NuxBridgeEvent) -> Boolean)? = { true },
        assetPathResolver: ((String, String?) -> String)? = null,
        trackHandlerGeneration: Boolean = false,
        externTimeoutMillis: Long = 5_000L,
        storeQueryTimeoutMillis: Long = 5_000L,
        storePurchaseTimeoutMillis: Long = 5_000L,
        clockMillis: () -> Long = { 1_700_000_000_000L },
        onModalPresent: ((Activity, NuxSource, NuxConfiguration) -> FakeModalHandle)? = null,
    ): Pair<NuxStandaloneBridgeCore, CopyOnWriteArrayList<FakeModalHandle>> {
        val handles = CopyOnWriteArrayList<FakeModalHandle>()
        val core = NuxStandaloneBridgeCore(
            contextProvider = { context },
            activityProvider = { activity },
            initialEventSink = eventSink,
            assetPathResolver = assetPathResolver,
            trackHandlerGeneration = trackHandlerGeneration,
            loaderFactory = { ctx -> NuxLoader(ctx) },
            modalPresenter = { host, source, config ->
                val fake = onModalPresent?.invoke(host, source, config) ?: FakeModalHandle(config)
                handles.add(fake)
                fake
            },
            surfaceViewFactory = { ctx -> NuxSurfaceView(ctx) },
            clockMillis = clockMillis,
            externTimeoutMillis = externTimeoutMillis,
            storeQueryTimeoutMillis = storeQueryTimeoutMillis,
            storePurchaseTimeoutMillis = storePurchaseTimeoutMillis,
            mainThreadRunner = { block -> block() },
            asyncScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
        return core to handles
    }

    // MARK: - NuxSource, NuxTrustPolicy, Cache/Presentation/ColorScheme Wire Decoding

    @Test
    fun parsesAllSourceVariantsAndRejectsInvalidSources() {
        val asset = NuxBridgeWire.parseSourceJson("""{"kind":"app_bundle","name":"welcome.nux"}""")
        assertEquals(NuxSource.Asset("welcome.nux", NuxTrustPolicy.AppBundle), asset)

        val flutterAsset = NuxBridgeWire.parseSourceJson(
            """{"kind":"flutter_asset","assetKey":"assets/welcome.nux","package":"acme_pkg"}""",
            assetPathResolver = { key, pkg -> "flutter_assets/$pkg/$key" },
        )
        assertEquals(
            NuxSource.Asset("flutter_assets/acme_pkg/assets/welcome.nux", NuxTrustPolicy.AppBundle),
            flutterAsset,
        )
        val noResolverErr = assertThrows(NuxBridgeFailure::class.java) {
            NuxBridgeWire.parseSourceJson("""{"kind":"flutter_asset","assetKey":"assets/welcome.nux"}""")
        }
        assertEquals("invalidArgument", noResolverErr.code)

        val dir = NuxBridgeWire.parseSourceJson(
            """{"kind":"directory","path":"/tmp/welcome","trust":{"kind":"development","allowLoopbackHttp":false}}""",
        )
        assertEquals(
            NuxSource.Directory(File("/tmp/welcome"), NuxTrustPolicy.Development(allowLoopbackHttp = false)),
            dir,
        )

        val archive = NuxBridgeWire.parseSourceJson(
            """{"kind":"archive","path":"/tmp/welcome.nux","trust":{"kind":"unsigned_remote_unsafe"}}""",
        )
        assertEquals(
            NuxSource.Archive(File("/tmp/welcome.nux"), NuxTrustPolicy.UnsignedRemoteUnsafe),
            archive,
        )

        val remoteDefault = NuxBridgeWire.parseSourceJson(
            """{"kind":"remote","url":"https://cdn.example.com/welcome","trust":{"kind":"app_bundle"}}""",
        )
        assertEquals(
            NuxSource.Remote(
                url = "https://cdn.example.com/welcome",
                trust = NuxTrustPolicy.AppBundle,
                cachePolicy = NuxCachePolicy.CACHE_FIRST_THEN_REFRESH,
            ),
            remoteDefault,
        )

        val remoteNetFirst = NuxBridgeWire.parseSourceJson(
            """{"kind":"remote","url":"https://cdn.example.com/a","trust":{"kind":"unsigned_remote_unsafe"},"cachePolicy":"network_first_with_fallback"}""",
        ) as NuxSource.Remote
        assertEquals(NuxCachePolicy.NETWORK_FIRST_WITH_FALLBACK, remoteNetFirst.cachePolicy)

        val remoteCacheOnly = NuxBridgeWire.parseSourceJson(
            """{"kind":"remote","url":"https://cdn.example.com/b","trust":{"kind":"unsigned_remote_unsafe"},"cachePolicy":"cache_only"}""",
        ) as NuxSource.Remote
        assertEquals(NuxCachePolicy.CACHE_ONLY, remoteCacheOnly.cachePolicy)

        assertEquals(
            "invalidURL",
            assertThrows(NuxBridgeFailure::class.java) {
                NuxBridgeWire.parseSourceJson("""{"kind":"remote","url":"","trust":{"kind":"app_bundle"}}""")
            }.code,
        )
        assertEquals(
            "invalidArgument",
            assertThrows(NuxBridgeFailure::class.java) {
                NuxBridgeWire.parseSourceJson("""{"kind":"app_bundle","name":""}""")
            }.code,
        )
        assertEquals(
            "invalidArgument",
            assertThrows(NuxBridgeFailure::class.java) {
                NuxBridgeWire.parseSourceJson("""{"kind":"unknown"}""")
            }.code,
        )
        assertEquals(
            "invalidArgument",
            assertThrows(NuxBridgeFailure::class.java) {
                NuxBridgeWire.parseCachePolicy("stale_while_revalidate")
            }.code,
        )
    }

    @Test
    fun parsesSignedTrustPolicyIncludingAntiRollbackTrustDomainAndStrictValidation() {
        val signedJson = """
            {
              "kind": "signed",
              "publicKeys": [{"id": "k-2026", "key": "$TEST_PUBKEY"}],
              "bundleId": "com.example.welcome",
              "minimumVersion": 7,
              "enforceExpiration": false,
              "clockSkewToleranceMs": 60000,
              "enforceMonotonicVersion": true,
              "watermarkStoragePath": "/tmp/wm.json",
              "antiRollbackTrustDomain": "cdn.example.com"
            }
        """.trimIndent()
        val parsed = NuxBridgeWire.parseTrustPolicyJson(signedJson) as NuxTrustPolicy.Signed
        assertEquals(listOf(NuxPublicKey.parse(TEST_PUBKEY, id = "k-2026")), parsed.publicKeys)
        assertEquals("com.example.welcome", parsed.bundleId)
        assertEquals(7L, parsed.minimumVersion)
        assertFalse(parsed.enforceExpiration)
        assertEquals(60_000L, parsed.clockSkewToleranceMillis)
        assertTrue(parsed.enforceMonotonicVersion)
        assertEquals(File("/tmp/wm.json"), parsed.watermarkStoreFile)
        assertEquals("cdn.example.com", parsed.antiRollbackTrustDomain)

        val omittedDomain = NuxBridgeWire.parseTrustPolicyJson(
            """{"kind":"signed","publicKeys":[{"key":"$TEST_PUBKEY"}],"bundleId":"com.example.welcome"}""",
        ) as NuxTrustPolicy.Signed
        assertNull(omittedDomain.antiRollbackTrustDomain)
        assertEquals(NuxTrustPolicy.Signed.DEFAULT_CLOCK_SKEW_MILLIS, omittedDomain.clockSkewToleranceMillis)
        assertTrue(omittedDomain.enforceExpiration)

        // Blank antiRollbackTrustDomain must fail closed via NuxTrustPolicy.Signed validation.
        assertThrows(NuxError.InvalidTrustPolicy::class.java) {
            NuxBridgeWire.parseTrustPolicyJson(
                """{"kind":"signed","publicKeys":[{"key":"$TEST_PUBKEY"}],"bundleId":"com.example.welcome","antiRollbackTrustDomain":"   "}""",
            )
        }

        // Non-string antiRollbackTrustDomain fails with invalidTrustPolicy.
        assertEquals(
            "invalidTrustPolicy",
            assertThrows(NuxBridgeFailure::class.java) {
                NuxBridgeWire.parseTrustPolicyJson(
                    """{"kind":"signed","publicKeys":[{"key":"$TEST_PUBKEY"}],"bundleId":"com.example.welcome","antiRollbackTrustDomain":123}""",
                )
            }.code,
        )

        // Strict bool/int validation on minimumVersion and allowLoopbackHttp.
        for (badMinVer in listOf("true", "\"7\"", "1.5", "9223372036854775808")) {
            val err = assertThrows(NuxBridgeFailure::class.java) {
                NuxBridgeWire.parseTrustPolicyJson(
                    """{"kind":"signed","publicKeys":[{"key":"$TEST_PUBKEY"}],"bundleId":"com.example.welcome","minimumVersion":$badMinVer}""",
                )
            }
            assertEquals("invalidTrustPolicy", err.code)
        }
        assertEquals(
            "invalidTrustPolicy",
            assertThrows(NuxBridgeFailure::class.java) {
                NuxBridgeWire.parseTrustPolicyJson("""{"kind":"development","allowLoopbackHttp":"true"}""")
            }.code,
        )
        assertEquals(
            "invalidTrustPolicy",
            assertThrows(NuxBridgeFailure::class.java) {
                NuxBridgeWire.parseTrustPolicyJson("""{"kind":"unknown_trust"}""")
            }.code,
        )
    }

    @Test
    fun parsesPresentationColorSchemeSessionStartAndHandlers() {
        assertEquals(NuxPresentationMode.AUTOMATIC, NuxBridgeWire.parsePresentationMode("automatic"))
        assertEquals(NuxPresentationMode.INLINE_ONLY, NuxBridgeWire.parsePresentationMode("inline_only"))
        assertEquals(NuxPresentationMode.NATIVE_MODALS, NuxBridgeWire.parsePresentationMode("native_modals"))
        assertEquals(
            "unsupportedOperation",
            assertThrows(NuxBridgeFailure::class.java) {
                NuxBridgeWire.parsePresentationMode("inline_only", allowInlineOnly = false)
            }.code,
        )
        assertEquals(
            "invalidArgument",
            assertThrows(NuxBridgeFailure::class.java) {
                NuxBridgeWire.parsePresentationMode("fullscreen")
            }.code,
        )

        assertEquals(NuxColorSchemeMode.SYSTEM, NuxBridgeWire.parseColorScheme("system"))
        assertEquals(NuxColorSchemeMode.LIGHT, NuxBridgeWire.parseColorScheme("light"))
        assertEquals(NuxColorSchemeMode.DARK, NuxBridgeWire.parseColorScheme("dark"))
        assertEquals(
            "invalidArgument",
            assertThrows(NuxBridgeFailure::class.java) {
                NuxBridgeWire.parseColorScheme("sepia")
            }.code,
        )

        val startJson = """
            {
              "sessionId": "sess-1",
              "source": {
                "kind": "remote",
                "url": "https://cdn.example.com/exp",
                "cachePolicy": "network_first_with_fallback",
                "trust": {
                  "kind": "signed",
                  "publicKeys": [{"key": "$TEST_PUBKEY"}],
                  "bundleId": "com.acme.exp",
                  "enforceMonotonicVersion": true,
                  "antiRollbackTrustDomain": "acme.cdn"
                }
              },
              "resources": {"name": {"t": "string", "v": "Ada"}, "count": {"t": "number", "v": 3}},
              "startEvent": "onboarding_started",
              "startArguments": {"trial": {"t": "bool", "v": true}},
              "presentationMode": "native_modals",
              "colorScheme": "dark",
              "persistencePath": "/tmp/checkpoint.bin",
              "useDefaultAppAdapter": false,
              "storeMode": "custom",
              "sendKeys": [{"name": "track"}, {"library": "acme/auth", "name": "logout"}, {"name": "track"}],
              "sourceKeys": [{"library": "acme/auth", "name": "logout"}, {"name": "profile"}],
              "handlerGeneration": 2
            }
        """.trimIndent()
        val start = NuxBridgeWire.parseSessionStart(startJson)
        assertEquals("sess-1", start.sessionId)
        assertEquals(NuxCachePolicy.NETWORK_FIRST_WITH_FALLBACK, start.cachePolicy)
        assertEquals("acme.cdn", start.antiRollbackTrustDomain)
        assertEquals(NuxPresentationMode.NATIVE_MODALS, start.presentationMode)
        assertEquals(NuxColorSchemeMode.DARK, start.colorScheme)
        assertEquals("onboarding_started", start.startEvent)
        assertEquals(mapOf("trial" to NuxValue.Bool(true)), start.startArguments)
        assertEquals(
            mapOf("name" to NuxValue.StringValue("Ada"), "count" to NuxValue.Number(3.0)),
            start.resources,
        )
        assertEquals(File("/tmp/checkpoint.bin"), start.persistenceFile)
        assertFalse(start.useDefaultAppAdapter)
        assertEquals("custom", start.storeMode)
        assertEquals(
            listOf(NuxExternKey(null, "track"), NuxExternKey("acme/auth", "logout")),
            start.sendKeys,
        )
        assertEquals(
            listOf(NuxExternKey("acme/auth", "logout"), NuxExternKey(null, "profile")),
            start.sourceKeys,
        )
        assertEquals(
            listOf(
                NuxExternKey(null, "track"),
                NuxExternKey("acme/auth", "logout"),
                NuxExternKey(null, "profile"),
            ),
            start.orderedExternKeys,
        )
        assertEquals(2, start.handlerGeneration)

        val (calls, reads) = NuxBridgeWire.parseHandlersJson(
            """{"sendKeys":[{"name":"a"},{"name":"b"},{"name":"a"}],"sourceKeys":[{"library":"lib","name":"c"}]}""",
        )
        assertEquals(listOf(NuxExternKey(null, "a"), NuxExternKey(null, "b")), calls)
        assertEquals(listOf(NuxExternKey("lib", "c")), reads)
    }

    // MARK: - NuxValue Round-Trip & Strict Validation

    @Test
    fun roundTripsAllNuxValuesIncluding64BitTemporalValues() {
        val values = linkedMapOf<String, NuxValue>(
            "nil" to NuxValue.Null,
            "flag" to NuxValue.Bool(true),
            "pi" to NuxValue.Number(3.14159),
            "greeting" to NuxValue.StringValue("hello"),
            "timeout" to NuxValue.DurationMillis(9_007_199_254_740_993L),
            "minLong" to NuxValue.DurationMillis(Long.MIN_VALUE),
            "maxLong" to NuxValue.MomentMillis(Long.MAX_VALUE),
            "list" to NuxValue.ListValue(listOf(NuxValue.Number(1.0), NuxValue.Bool(false))),
            "record" to NuxValue.Record(mapOf("nested" to NuxValue.StringValue("ok"))),
        )
        val encodedNumbers = NuxBridgeWire.encodeValueMapJson(values, encodeTemporalAsString = false)
        assertEquals(values, NuxBridgeWire.parseResourcesJson(encodedNumbers))

        val encodedStrings = NuxBridgeWire.encodeValueMapJson(values, encodeTemporalAsString = true)
        val parsedJson = Json.parseToJsonElement(encodedStrings).jsonObject
        assertTrue(parsedJson["timeout"]!!.jsonObject["v"]!!.jsonPrimitive.isString)
        assertEquals("9007199254740993", parsedJson["timeout"]!!.jsonObject["v"]!!.jsonPrimitive.content)
        assertEquals(values, NuxBridgeWire.parseResourcesJson(encodedStrings))
    }

    @Test
    fun enforcesStrictNuxValueTypesFiniteNumbersAndMaxDepth32() {
        val invalidPayloads = listOf(
            """{"t":"bool","v":"true"}""",
            """{"t":"bool","v":1}""",
            """{"t":"number","v":true}""",
            """{"t":"number","v":"42"}""",
            """{"t":"number","v":1e400}""",
            """{"t":"string","v":123}""",
            """{"t":"string","v":true}""",
            """{"t":"duration_ms","v":1.5}""",
            """{"t":"duration_ms","v":1.0000001}""",
            """{"t":"duration_ms","v":true}""",
            """{"t":"duration_ms","v":"9223372036854775808"}""",
            """{"t":"duration_ms","v":"1.5"}""",
            """{"t":"moment_ms","v":false}""",
            """{"t":"moment_ms","v":1e30}""",
            """{"t":"unknown","v":1}""",
        )
        for (raw in invalidPayloads) {
            val err = assertThrows("Expected invalidValue for $raw", NuxBridgeFailure::class.java) {
                NuxBridgeWire.parseValueJson(raw)
            }
            assertEquals("invalidValue", err.code)
        }

        // Non-finite numbers rejected on encode.
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertEquals(
                "invalidValue",
                assertThrows(NuxBridgeFailure::class.java) {
                    NuxBridgeWire.encodeValueJson(NuxValue.Number(bad))
                }.code,
            )
        }

        // Nesting depth 32 passes; depth 33 fails on both encode and decode.
        fun nestedList(depth: Int): NuxValue {
            var current: NuxValue = NuxValue.Null
            repeat(depth) { current = NuxValue.ListValue(listOf(current)) }
            return current
        }

        val depth32 = nestedList(NuxBridgeWire.MAX_VALUE_DEPTH)
        val depth32Json = NuxBridgeWire.encodeValueJson(depth32)
        assertEquals(depth32, NuxBridgeWire.parseValueJson(depth32Json))

        val depth33 = nestedList(NuxBridgeWire.MAX_VALUE_DEPTH + 1)
        assertEquals(
            "invalidValue",
            assertThrows(NuxBridgeFailure::class.java) {
                NuxBridgeWire.encodeValueJson(depth33)
            }.code,
        )
        val depth33Json = buildString {
            repeat(NuxBridgeWire.MAX_VALUE_DEPTH + 1) { append("""{"t":"list","v":[""") }
            append("""{"t":"null"}""")
            repeat(NuxBridgeWire.MAX_VALUE_DEPTH + 1) { append("]}") }
        }
        assertEquals(
            "invalidValue",
            assertThrows(NuxBridgeFailure::class.java) {
                NuxBridgeWire.parseValueJson(depth33Json)
            }.code,
        )
    }

    // MARK: - Extern Results, Store Responses, Events, & Error Codes

    @Test
    fun parsesExternResultsAndStoreResponsesWithWireParity() {
        assertEquals(NuxExternResult.Ok(null), NuxBridgeWire.parseExternResultJson("""{"kind":"ok"}"""))
        assertEquals(NuxExternResult.Ok(null), NuxBridgeWire.parseExternResultJson("""{"kind":"ok","value":null}"""))
        assertEquals(
            NuxExternResult.Ok(NuxValue.DurationMillis(9_007_199_254_740_993L)),
            NuxBridgeWire.parseExternResultJson("""{"kind":"ok","value":{"t":"duration_ms","v":"9007199254740993"}}"""),
        )
        val badOk = NuxBridgeWire.parseExternResultJson("""{"kind":"ok","value":42}""") as NuxExternResult.Failure
        assertEquals(NuxFailureCode.SHAPE, badOk.code)

        assertEquals(
            NuxExternResult.Fields(listOf(NuxValue.StringValue("a"), NuxValue.Number(2.0))),
            NuxBridgeWire.parseExternResultJson("""{"kind":"fields","fields":[{"t":"string","v":"a"},{"t":"number","v":2}]}"""),
        )
        assertEquals(
            NuxFailureCode.SHAPE,
            (NuxBridgeWire.parseExternResultJson("""{"kind":"fields"}""") as NuxExternResult.Failure).code,
        )
        assertEquals(
            NuxExternResult.Failure(NuxFailureCode.OFFLINE, "no_net", "Offline"),
            NuxBridgeWire.parseExternResultJson("""{"kind":"failure","code":"offline","reason":"no_net","message":"Offline"}"""),
        )
        assertEquals(
            NuxFailureCode.SHAPE,
            (NuxBridgeWire.parseExternResultJson("{not json") as NuxExternResult.Failure).code,
        )

        val product = NuxBridgeWire.parseStoreProductResponseJson(
            """
            {
              "found": true,
              "product": {
                "id": "pro_annual",
                "title": "Pro Annual",
                "price": "${'$'}49.99",
                "period": "year",
                "perMonth": "${'$'}4.16",
                "owned": true,
                "offer": {
                  "kind": "free_trial",
                  "price": "${'$'}0.00",
                  "period": "week",
                  "units": 7,
                  "periods": 1,
                  "eligible": true
                }
              }
            }
            """.trimIndent(),
        ).getOrThrow()
        assertEquals(
            NuxStoreProduct(
                id = "pro_annual",
                title = "Pro Annual",
                price = "\$49.99",
                period = "year",
                perMonth = "\$4.16",
                owned = true,
                offer = NuxStoreOffer(
                    kind = NuxStoreOfferKind.FREE_TRIAL,
                    price = "\$0.00",
                    period = "week",
                    units = 7.0,
                    periods = 1.0,
                    eligible = true,
                ),
            ),
            product,
        )
        assertNull(NuxBridgeWire.parseStoreProductResponseJson("""{"found":false}""").getOrThrow())
        assertTrue(
            NuxBridgeWire.parseStoreProductResponseJson("""{"errorCode":"offline","errorMessage":"No internet"}""")
                .exceptionOrNull() is NuxStoreError.Offline,
        )
        assertTrue(
            NuxBridgeWire.parseStoreProductResponseJson("""{"errorCode":"timeout"}""")
                .exceptionOrNull() is NuxStoreError.Timeout,
        )

        assertEquals(true, NuxBridgeWire.parseStoreHasResponseJson("""{"owned":true}""").getOrThrow())
        assertEquals(false, NuxBridgeWire.parseStoreHasResponseJson("""{"owned":false}""").getOrThrow())
        assertTrue(
            NuxBridgeWire.parseStoreHasResponseJson("""{"errorCode":"timeout"}""")
                .exceptionOrNull() is NuxStoreError.Timeout,
        )

        assertEquals(NuxStorePurchaseStatus.COMPLETED, NuxBridgeWire.parseStorePurchaseStatus("completed"))
        assertEquals(NuxStorePurchaseStatus.CANCELED, NuxBridgeWire.parseStorePurchaseStatus("canceled"))
        assertEquals(NuxStorePurchaseStatus.FAILED, NuxBridgeWire.parseStorePurchaseStatus("failed"))
        assertEquals(NuxStorePurchaseStatus.PENDING, NuxBridgeWire.parseStorePurchaseStatus("pending"))
        assertEquals(NuxStorePurchaseStatus.FAILED, NuxBridgeWire.parseStorePurchaseStatus("unknown"))
    }

    @Test
    fun encodesAllBridgeEventsWithExactCrossWrapperJsonParity() {
        val extern = NuxBridgeEvent.ExternCall(
            sessionId = "s1",
            requestId = "r1",
            kind = "source",
            name = "get_user",
            args = mapOf("id" to NuxValue.StringValue("u1")),
            library = "acme/account",
            awaited = true,
            expiresAtMs = 123456L,
            handlerGeneration = 3,
        )
        assertEquals("nuxExternCall", extern.eventName)
        val externEnv = Json.parseToJsonElement(extern.toEnvelopeJson()).jsonObject
        assertEquals(true, externEnv["standalone"]!!.jsonPrimitive.boolean)
        assertEquals("nuxExternCall", externEnv["name"]!!.jsonPrimitive.content)
        val externPayload = externEnv["payload"]!!.jsonObject
        assertEquals("r1", externPayload["requestId"]!!.jsonPrimitive.content)
        assertEquals("s1", externPayload["sessionId"]!!.jsonPrimitive.content)
        assertEquals("source", externPayload["kind"]!!.jsonPrimitive.content)
        assertEquals("get_user", externPayload["name"]!!.jsonPrimitive.content)
        assertEquals("acme/account", externPayload["library"]!!.jsonPrimitive.content)
        assertEquals(true, externPayload["awaited"]!!.jsonPrimitive.boolean)
        assertEquals(123456L, externPayload["expiresAtMs"]!!.jsonPrimitive.long)
        assertEquals(3, externPayload["handlerGeneration"]!!.jsonPrimitive.int)
        assertEquals("u1", externPayload["arguments"]!!.jsonObject["id"]!!.jsonObject["v"]!!.jsonPrimitive.content)

        val storeProduct = NuxBridgeEvent.StoreProduct("s1", "r2", "pro", expiresAtMs = 99L)
        assertEquals("nuxStoreRequest", storeProduct.eventName)
        val prodJson = Json.parseToJsonElement(storeProduct.toPayloadJson()).jsonObject
        assertEquals("product", prodJson["operation"]!!.jsonPrimitive.content)
        assertEquals("pro", prodJson["productId"]!!.jsonPrimitive.content)
        assertNull(prodJson["handlerGeneration"])

        val storeHas = NuxBridgeEvent.StoreHas("s1", "r3", "pro")
        assertEquals("has", Json.parseToJsonElement(storeHas.toPayloadJson()).jsonObject["operation"]!!.jsonPrimitive.content)

        val storePurchase = NuxBridgeEvent.StorePurchase("s1", "r4", "pro")
        assertEquals("purchase", Json.parseToJsonElement(storePurchase.toPayloadJson()).jsonObject["operation"]!!.jsonPrimitive.content)

        val storeRestore = NuxBridgeEvent.StoreRestore("s1", "r5")
        val restoreJson = Json.parseToJsonElement(storeRestore.toPayloadJson()).jsonObject
        assertEquals("restore", restoreJson["operation"]!!.jsonPrimitive.content)
        assertFalse(restoreJson.containsKey("productId"))

        val exited = NuxBridgeEvent.Outcome("s1", NuxOutcome.Exited)
        assertEquals("nuxOutcome", exited.eventName)
        assertEquals("""{"sessionId":"s1","kind":"exited"}""", exited.toPayloadJson())

        val dismissed = NuxBridgeEvent.Outcome("s1", NuxOutcome.Dismissed("user_tap"))
        assertEquals("""{"sessionId":"s1","kind":"dismissed","reason":"user_tap"}""", dismissed.toPayloadJson())

        val dismissedNoReason = NuxBridgeEvent.Outcome("s1", NuxOutcome.Dismissed(null))
        assertEquals("""{"sessionId":"s1","kind":"dismissed"}""", dismissedNoReason.toPayloadJson())

        val failed = NuxBridgeEvent.Outcome("s1", NuxOutcome.Failed(NuxError.VersionRollback(5L, 3L)))
        val failedObj = Json.parseToJsonElement(failed.toPayloadJson()).jsonObject
        assertEquals("failed", failedObj["kind"]!!.jsonPrimitive.content)
        assertEquals("rollbackRejected", failedObj["errorCode"]!!.jsonPrimitive.content)
        assertTrue(failedObj["errorMessage"]!!.jsonPrimitive.content.isNotEmpty())

        val size = NuxBridgeEvent.IntrinsicSize("s1", 375.0, 640.0)
        assertEquals("nuxIntrinsicSize", size.eventName)
        val sizeObj = Json.parseToJsonElement(size.toPayloadJson()).jsonObject
        assertEquals(375.0, sizeObj["width"]!!.jsonPrimitive.double, 0.0001)
        assertEquals(640.0, sizeObj["height"]!!.jsonPrimitive.double, 0.0001)
        assertEquals(
            "invalidValue",
            assertThrows(NuxBridgeFailure::class.java) {
                NuxBridgeEvent.IntrinsicSize("s1", Double.NaN, 100.0).toPayloadJson()
            }.code,
        )
    }

    @Test
    fun mapsAllNuxErrorVariantsAndBridgeFailureToStableWireCodes() {
        val cases = listOf<Pair<Throwable, String>>(
            NuxBridgeFailure("customCode", "custom msg") to "customCode",
            NuxError.BundleNotFound("x") to "bundleNotFound",
            NuxError.BoundaryEscape("x") to "outsideAppBundle",
            NuxError.InvalidManifest("x") to "invalidManifest",
            NuxError.InvalidTrustPolicy("x") to "invalidTrustPolicy",
            NuxError.UnsupportedPlanFormat(2, 1) to "unsupportedPlanFormat",
            NuxError.UnsupportedEngineApi(2, 1) to "unsupportedEngineApi",
            NuxError.SignatureRequired() to "missingSignature",
            NuxError.SignatureInvalid("x") to "invalidSignature",
            NuxError.PublicKeyInvalid("x") to "invalidPublicKey",
            NuxError.BundleIdMismatch("a", "b") to "bundleIdMismatch",
            NuxError.VersionRollback(2L, 1L) to "rollbackRejected",
            NuxError.ManifestExpired("2025-01-01T00:00:00Z") to "expired",
            NuxError.IntegrityMismatch("x") to "integrityMismatch",
            NuxError.AssetNotFound("x") to "assetNotFound",
            NuxError.UnsupportedMediaType("x", "y") to "unsupportedMediaType",
            NuxError.LimitExceeded("x", 1, 2) to "limitExceeded",
            NuxError.InvalidArchive("x") to "invalidArchive",
            NuxError.UntrustedFeature("x") to "untrustedFeature",
            NuxError.NetworkError("x") to "networkError",
            NuxError.Offline() to "offline",
            NuxError.InvalidValue("x") to "invalidValue",
            NuxError.StartFailed("x") to "startFailed",
            NuxError.MachineFault("edge.fault", "boom") to "edge.fault",
            NuxError.UnsupportedPlatform("x") to "unsupportedPlatform",
            NuxError.IoError("x") to "ioError",
            IllegalStateException("generic") to "nuxError",
        )
        for ((err, expectedCode) in cases) {
            val (code, message) = NuxBridgeWire.errorCodeAndMessage(err)
            assertEquals("Wrong code for ${err::class.simpleName}", expectedCode, code)
            assertTrue(message.isNotEmpty())
        }
    }

    // MARK: - NuxStandaloneBridgeCore Lifecycle, Pending Continuations, & Fail-Fast

    @Test
    fun presentValidatesHostActivityPresentationModeAndPendingRequests() = runBlocking {
        val (noActCore, _) = newCore(activity = null)
        assertEquals(
            "noHostActivity",
            assertThrows(NuxBridgeFailure::class.java) {
                noActCore.present("""{"sessionId":"s1","source":{"kind":"app_bundle","name":"demo"}}""")
            }.code,
        )

        val events = CopyOnWriteArrayList<NuxBridgeEvent>()
        lateinit var core: NuxStandaloneBridgeCore
        val pair = newCore(
            eventSink = { event ->
                events.add(event)
                when (event) {
                    is NuxBridgeEvent.ExternCall -> core.completeExternCall(
                        event.requestId,
                        """{"kind":"ok","value":{"t":"string","v":"pong"}}""",
                    )
                    is NuxBridgeEvent.StoreProduct -> core.completeStoreProduct(
                        event.requestId,
                        """{"found":true,"product":{"id":"pro","title":"Pro","price":"${'$'}9.99","period":"month"}}""",
                    )
                    is NuxBridgeEvent.StoreHas -> core.completeStoreHas(event.requestId, """{"owned":true}""")
                    is NuxBridgeEvent.StorePurchase -> core.completeStoreStatus(event.requestId, "completed")
                    is NuxBridgeEvent.StoreRestore -> core.completeStoreStatus(event.requestId, NuxStorePurchaseStatus.CANCELED)
                    else -> Unit
                }
                true
            },
            trackHandlerGeneration = true,
        )
        core = pair.first
        val handles = pair.second

        // Reject inline_only for modal present.
        assertEquals(
            "unsupportedOperation",
            assertThrows(NuxBridgeFailure::class.java) {
                core.present(
                    """{"sessionId":"s-inline","source":{"kind":"app_bundle","name":"demo"},"presentationMode":"inline_only"}""",
                )
            }.code,
        )

        core.present(
            """
            {
              "sessionId": "s1",
              "source": {"kind": "app_bundle", "name": "demo"},
              "storeMode": "custom",
              "sendKeys": [{"name": "ping"}],
              "sourceKeys": [{"library": "acme", "name": "fetch"}]
            }
            """.trimIndent(),
        )
        assertEquals(1, handles.size)
        val handle = handles[0]
        assertTrue(handle.config.app is NuxDefaultAppAdapter)
        assertNotNull(handle.config.store)
        // Both sendHandlers and sourceHandlers register the union of keys.
        assertEquals(
            setOf(NuxExternKey(null, "ping"), NuxExternKey("acme", "fetch")),
            handle.config.sendHandlers.keys,
        )
        assertEquals(handle.config.sendHandlers.keys, handle.config.sourceHandlers.keys)

        val externReply = handle.config.sourceHandlers.getValue(NuxExternKey("acme", "fetch"))
            .handle(mapOf("q" to NuxValue.Number(1.0)))
        assertEquals(NuxExternResult.Ok(NuxValue.StringValue("pong")), externReply)

        val store = handle.config.store!!
        assertEquals("pro", store.product("pro")?.id)
        assertTrue(store.has("pro"))
        assertEquals(NuxStorePurchaseStatus.COMPLETED, store.purchase("pro"))
        assertEquals(NuxStorePurchaseStatus.CANCELED, store.restore())
        assertEquals(0, core.pendingRequestCountForTesting())

        // Verify handlerGeneration=0 stamped on outbound events when trackHandlerGeneration=true.
        val firstExtern = events.filterIsInstance<NuxBridgeEvent.ExternCall>().first()
        assertEquals(0, firstExtern.handlerGeneration)
        assertEquals("acme", firstExtern.library)
        assertTrue(firstExtern.awaited)

        // Updating handlers on modal rejects changing storeMode / app adapter, accepts new keys + generation.
        assertEquals(
            "unsupportedOperation",
            assertThrows(NuxBridgeFailure::class.java) {
                core.updateHandlers("s1", """{"sendKeys":[],"sourceKeys":[],"storeMode":"disabled"}""")
            }.code,
        )
        core.updateHandlers("s1", """{"sendKeys":[{"name":"next"}],"sourceKeys":[],"handlerGeneration":4}""")
        handle.latestSendHandlers.getValue(NuxExternKey(null, "next")).handle(emptyMap())
        val secondExtern = events.filterIsInstance<NuxBridgeEvent.ExternCall>().last()
        assertEquals(4, secondExtern.handlerGeneration)
        assertEquals("next", secondExtern.name)

        // Reactive resource & color scheme updates forward to modal handle.
        core.updateResources("s1", """{"step":{"t":"number","v":2}}""")
        core.setColorScheme("s1", "dark")
        assertEquals(listOf(mapOf("step" to NuxValue.Number(2.0))), handle.resourceUpdates)
        assertEquals(listOf(NuxColorSchemeMode.DARK), handle.colorSchemeUpdates)

        // Dismiss clears session and invokes handle.dismiss (not teardown).
        core.dismiss("s1", "user_done")
        assertEquals(listOf("user_done"), handle.dismissReasons)
        assertEquals(0, handle.teardownCount.get())
        assertEquals(0, core.activeSessionCountForTesting())
    }

    @Test
    fun detachedEventSinkReturningFalseFailsPendingRequestsImmediately() = runBlocking {
        val (core, handles) = newCore(
            eventSink = { false },
            externTimeoutMillis = 30_000L,
            storeQueryTimeoutMillis = 30_000L,
            storePurchaseTimeoutMillis = 120_000L,
        )
        core.present(
            """
            {
              "sessionId": "s-failfast",
              "source": {"kind": "app_bundle", "name": "demo"},
              "storeMode": "custom",
              "sendKeys": [{"name": "track"}],
              "sourceKeys": [{"name": "load"}]
            }
            """.trimIndent(),
        )
        val config = handles.single().config

        val externRes = config.sourceHandlers.getValue(NuxExternKey(null, "load")).handle(emptyMap())
        assertTrue(externRes is NuxExternResult.Failure)
        assertEquals(NuxFailureCode.REFUSED, (externRes as NuxExternResult.Failure).code)
        assertEquals("bridge_unavailable", externRes.reason)

        val store = config.store!!
        assertThrows(NuxStoreError.Other::class.java) {
            runBlocking { store.product("pro") }
        }
        assertThrows(NuxStoreError.Other::class.java) {
            runBlocking { store.has("pro") }
        }
        assertEquals(NuxStorePurchaseStatus.FAILED, store.purchase("pro"))
        assertEquals(NuxStorePurchaseStatus.FAILED, store.restore())
        assertEquals(0, core.pendingRequestCountForTesting())
    }

    @Test
    fun cancelAllTearsDownModalWithoutDismissAndFailsInFlightAndLateCallbacks() = runBlocking {
        val dispatched = CompletableDeferred<Unit>()
        val (core, handles) = newCore(
            eventSink = { event ->
                if (event is NuxBridgeEvent.ExternCall) dispatched.complete(Unit)
                true
            },
        )
        core.present(
            """
            {
              "sessionId": "s-cancel",
              "source": {"kind": "app_bundle", "name": "demo"},
              "storeMode": "custom",
              "sendKeys": [],
              "sourceKeys": [{"name": "slow"}]
            }
            """.trimIndent(),
        )
        val handle = handles.single()
        val inFlightExtern = async {
            handle.config.sourceHandlers.getValue(NuxExternKey(null, "slow")).handle(emptyMap())
        }
        val inFlightPurchase = async {
            handle.config.store!!.purchase("pro")
        }
        dispatched.await()
        // Wait until both pending requests are registered.
        val deadline = System.currentTimeMillis() + 2_000L
        while (core.pendingRequestCountForTesting() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(5)
        }
        assertEquals(2, core.pendingRequestCountForTesting())

        core.cancelAll("bridge_detached")

        val externResult = inFlightExtern.await() as NuxExternResult.Failure
        assertEquals(NuxFailureCode.REFUSED, externResult.code)
        assertEquals("bridge_detached", externResult.reason)
        assertEquals(NuxStorePurchaseStatus.FAILED, inFlightPurchase.await())

        // Modal teardown was invoked (NOT dismiss) so checkpoints remain intact.
        assertEquals(1, handle.teardownCount.get())
        assertTrue(handle.dismissReasons.isEmpty())
        assertEquals(0, core.activeSessionCountForTesting())
        assertEquals(0, core.pendingRequestCountForTesting())

        // Racing callback after cancelAll is immediately rejected as runtime_invalidated.
        val lateExtern = handle.config.sourceHandlers.getValue(NuxExternKey(null, "slow")).handle(emptyMap())
        assertEquals(NuxFailureCode.REFUSED, (lateExtern as NuxExternResult.Failure).code)
        assertEquals("runtime_invalidated", lateExtern.reason)
    }

    @Test
    fun presentTimeoutBeforePresentAndOutcomeTeardownAndMultiEmitterIsolation() = runBlocking {
        val emitter1Events = CopyOnWriteArrayList<NuxBridgeEvent>()
        val emitter2Events = CopyOnWriteArrayList<NuxBridgeEvent>()
        val (core, handles) = newCore(eventSink = null)

        val token1 = core.registerEmitter { emitter1Events.add(it); true }
        val token2 = core.registerEmitter { emitter2Events.add(it); true }

        // Dismiss with present_timeout before present() blocks racing present().
        core.dismiss("s-raced", "present_timeout")
        assertEquals(
            "operationTimeout",
            assertThrows(NuxBridgeFailure::class.java) {
                core.present("""{"sessionId":"s-raced","source":{"kind":"app_bundle","name":"demo"}}""", token1)
            }.code,
        )

        core.present("""{"sessionId":"s-e1","source":{"kind":"app_bundle","name":"demo"}}""", token1)
        core.present("""{"sessionId":"s-e2","source":{"kind":"app_bundle","name":"demo"}}""", token2)
        assertEquals(2, core.activeSessionCountForTesting())

        // Unregistering token1 tears down s-e1 without touching s-e2.
        core.unregisterEmitter(token1)
        assertEquals(1, handles[0].teardownCount.get())
        assertEquals(0, handles[1].teardownCount.get())
        assertEquals(1, core.activeSessionCountForTesting())

        // Triggering onOutcome for s-e2 delivers Outcome solely to token2 and clears session.
        handles[1].config.onOutcome!!.invoke(NuxOutcome.Exited)
        assertTrue(emitter1Events.isEmpty())
        assertEquals(listOf<NuxBridgeEvent>(NuxBridgeEvent.Outcome("s-e2", NuxOutcome.Exited)), emitter2Events)
        assertEquals(0, core.activeSessionCountForTesting())

        core.unregisterEmitter(token2)
    }

    @Test
    fun inlineViewRegistrationMountLayoutSizeAndUnmount() {
        val events = CopyOnWriteArrayList<NuxBridgeEvent>()
        val sizeUpdates = CopyOnWriteArrayList<Pair<Int, Int>>()
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        val (core, _) = newCore(activity = activity, eventSink = { events.add(it); true })
        val container = FrameLayout(activity)

        // Queue reactive ops before mount via registerInlineSession.
        core.registerInlineSession("inline-1")
        core.updateResources("inline-1", """{"tier":{"t":"string","v":"pro"}}""")
        core.setColorScheme("inline-1", "light")
        core.updateHandlers("inline-1", """{"sendKeys":[{"name":"ping"}],"sourceKeys":[],"storeMode":"disabled"}""")

        val mountedId = core.mountInlineView(
            payloadJson = """
                {
                  "sessionId": "inline-1",
                  "source": {"kind": "app_bundle", "name": "nonexistent_demo"},
                  "presentationMode": "inline_only",
                  "storeMode": "default"
                }
            """.trimIndent(),
            container = container,
            onSizeChange = { w, h -> sizeUpdates.add(w to h) },
        )
        assertEquals("inline-1", mountedId)
        assertEquals(1, container.childCount)
        val mountedView = core.inlineSurfaceView("inline-1")
        assertNotNull(mountedView)
        assertSame(container.getChildAt(0), mountedView)

        // Trigger layout to verify onSizeChange + IntrinsicSize event emission.
        mountedView!!.layout(0, 0, 320, 480)
        assertEquals(listOf(320 to 480), sizeUpdates)
        val sizeEvent = events.filterIsInstance<NuxBridgeEvent.IntrinsicSize>().single()
        assertEquals("inline-1", sizeEvent.sessionId)
        assertTrue(sizeEvent.width > 0.0 && sizeEvent.height > 0.0)

        // Unmount detaches view and clears session.
        core.unmountInlineView(container)
        assertEquals(0, container.childCount)
        assertNull(core.inlineSurfaceView("inline-1"))
        assertEquals(0, core.activeSessionCountForTesting())
    }

    @Test
    fun inlineViewUpdateHostActivityRebuildsSurfaceAndReplaysReactiveResources() {
        val activity1 = Robolectric.buildActivity(Activity::class.java).create().get()
        val activity2 = Robolectric.buildActivity(Activity::class.java).create().get()
        val (core, _) = newCore(activity = activity1, eventSink = { true })
        val container = FrameLayout(activity1)

        core.mountInlineView(
            payloadJson = """{"sessionId":"inline-rebind","source":{"kind":"app_bundle","name":"nonexistent"}}""",
            container = container,
        )
        val firstView = core.inlineSurfaceView("inline-rebind")
        assertNotNull(firstView)
        core.updateResources("inline-rebind", mapOf("plan" to NuxValue.StringValue("annual")))
        core.setColorScheme("inline-rebind", NuxColorSchemeMode.DARK)

        core.updateHostActivity(null)
        core.updateHostActivity(activity2)
        val secondView = core.inlineSurfaceView("inline-rebind")
        assertNotNull(secondView)
        assertTrue("Expected rebuilt NuxSurfaceView on new host Activity", secondView !== firstView)
        assertEquals(1, container.childCount)
        assertSame(container.getChildAt(0), secondView)

        core.disposeView("inline-rebind")
        assertEquals(0, container.childCount)
        assertEquals(0, core.activeSessionCountForTesting())
    }

    @Test
    fun typedCompletionAndHandlerOverloadsWorkEndToEnd() = runBlocking {
        lateinit var core: NuxStandaloneBridgeCore
        val expectedProduct = NuxStoreProduct(
            id = "typed_pro",
            title = "Typed Pro",
            price = "\$19.99",
            period = "year",
            owned = true,
        )
        val pair = newCore(
            eventSink = { event ->
                when (event) {
                    is NuxBridgeEvent.ExternCall -> core.completeExternCall(
                        event.requestId,
                        NuxExternResult.Fields(listOf(NuxValue.Bool(true), NuxValue.Number(7.0))),
                    )
                    is NuxBridgeEvent.StoreProduct -> {
                        if (event.productId == "offline_sku") {
                            core.completeStoreProduct(event.requestId, Result.failure(NuxStoreError.Offline("down")))
                        } else {
                            core.completeStoreProduct(event.requestId, Result.success(expectedProduct))
                        }
                    }
                    is NuxBridgeEvent.StoreHas -> {
                        if (event.productId == "timeout_sku") {
                            core.completeStoreHas(event.requestId, Result.failure(NuxStoreError.Timeout("slow")))
                        } else {
                            core.completeStoreHas(event.requestId, Result.success(true))
                        }
                    }
                    is NuxBridgeEvent.StorePurchase -> core.completeStoreStatus(event.requestId, NuxStorePurchaseStatus.PENDING)
                    is NuxBridgeEvent.StoreRestore -> core.completeStoreStatus(event.requestId, NuxStorePurchaseStatus.COMPLETED)
                    else -> Unit
                }
                true
            },
        )
        core = pair.first
        val handles = pair.second

        core.present(
            """
            {
              "sessionId": "s-typed",
              "source": {"kind": "app_bundle", "name": "demo"},
              "storeMode": "custom"
            }
            """.trimIndent(),
        )
        val handle = handles.single()
        core.updateHandlers("s-typed", listOf(NuxExternKey(null, "call_one")), listOf(NuxExternKey("lib", "read_one")))
        val fieldsReply = handle.latestSourceHandlers.getValue(NuxExternKey("lib", "read_one")).handle(emptyMap())
        assertEquals(NuxExternResult.Fields(listOf(NuxValue.Bool(true), NuxValue.Number(7.0))), fieldsReply)

        val store = handle.config.store!!
        assertEquals(expectedProduct, store.product("typed_pro"))
        assertThrows(NuxStoreError.Offline::class.java) {
            runBlocking { store.product("offline_sku") }
        }
        assertTrue(store.has("typed_pro"))
        assertThrows(NuxStoreError.Timeout::class.java) {
            runBlocking { store.has("timeout_sku") }
        }
        assertEquals(NuxStorePurchaseStatus.PENDING, store.purchase("typed_pro"))
        assertEquals(NuxStorePurchaseStatus.COMPLETED, store.restore())

        core.dismiss("s-typed")
        assertEquals(0, core.activeSessionCountForTesting())
    }

    @Test
    fun preloadAsyncSurfacesBundleNotFoundErrorCleanly() {
        val (core, _) = newCore()
        val resultRef = AtomicReference<Result<Unit>>()
        val latch = CountDownLatch(1)
        core.preloadAsync("""{"kind":"app_bundle","name":"does_not_exist_bundle"}""") { result ->
            resultRef.set(result)
            latch.countDown()
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        val error = resultRef.get().exceptionOrNull()
        assertTrue("Expected BundleNotFound, got $error", error is NuxError.BundleNotFound)
        assertEquals("bundleNotFound", NuxBridgeWire.errorCodeAndMessage(error!!).first)
    }

    @Test
    fun pendingRequestsTimeOutCleanlyWhenHostNeverReplies() = runBlocking {
        val (core, handles) = newCore(
            eventSink = { true },
            externTimeoutMillis = 40L,
            storeQueryTimeoutMillis = 40L,
            storePurchaseTimeoutMillis = 40L,
        )
        core.present(
            """
            {
              "sessionId": "s-timeout",
              "source": {"kind": "app_bundle", "name": "demo"},
              "storeMode": "custom",
              "sendKeys": [],
              "sourceKeys": [{"name": "hang"}]
            }
            """.trimIndent(),
        )
        val config = handles.single().config
        val ext = config.sourceHandlers.getValue(NuxExternKey(null, "hang")).handle(emptyMap()) as NuxExternResult.Failure
        assertEquals(NuxFailureCode.TIMEOUT, ext.code)
        assertEquals("extern_timeout", ext.reason)

        assertThrows(NuxStoreError.Timeout::class.java) {
            runBlocking { config.store!!.product("pro") }
        }
        assertThrows(NuxStoreError.Timeout::class.java) {
            runBlocking { config.store!!.has("pro") }
        }
        assertEquals(NuxStorePurchaseStatus.FAILED, config.store!!.purchase("pro"))
        assertEquals(0, core.pendingRequestCountForTesting())
    }
}
