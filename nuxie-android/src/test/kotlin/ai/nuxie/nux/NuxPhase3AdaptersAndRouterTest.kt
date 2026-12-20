package ai.nuxie.nux

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NuxPhase3AdaptersAndRouterTest {

    @Test
    fun healthDataTypeCoversAll30CanonicalWireValues() {
        val expected = listOf(
            "steps",
            "distance",
            "active_energy",
            "basal_energy",
            "flights_climbed",
            "workouts",
            "exercise_time",
            "vo2_max",
            "heart_rate",
            "resting_heart_rate",
            "heart_rate_variability",
            "blood_oxygen",
            "respiratory_rate",
            "blood_pressure",
            "blood_glucose",
            "body_temperature",
            "sleep",
            "mindfulness",
            "body_mass",
            "height",
            "body_fat",
            "bmi",
            "lean_body_mass",
            "water",
            "caffeine",
            "dietary_energy",
            "protein",
            "carbohydrates",
            "fat",
            "menstrual_flow",
        )
        assertEquals(30, NuxHealthDataType.entries.size)
        assertEquals(expected, NuxHealthDataType.entries.map { it.wireValue })
        for (wire in expected) {
            assertNotNull("Missing wire value $wire", NuxHealthDataType.fromWire(wire))
        }
        assertNull(NuxHealthDataType.fromWire("unknown_metric"))
    }

    @Test
    fun unavailableHealthAdapterReportsUnavailable() = runTest {
        val adapter = NuxUnavailableHealthAdapter()
        assertEquals(
            NuxHealthAvailability(
                state = NuxHealthAvailabilityState.UNAVAILABLE,
                platformProvider = NuxHealthPlatformProvider.NONE,
            ),
            adapter.healthAvailability(),
        )
        val access = adapter.requestHealthAccess(
            read = listOf(NuxHealthDataType.STEPS),
            write = listOf(NuxHealthDataType.WORKOUTS),
        )
        assertEquals(NuxHealthAccessStatus.UNAVAILABLE, access.status)
        assertNull(access.readGranted)
        assertTrue(access.writeGranted.isEmpty())
    }

    @Test
    fun routerRoutesHealthExterns() = runTest {
        var capturedRead: List<NuxHealthDataType> = emptyList()
        var capturedWrite: List<NuxHealthDataType> = emptyList()
        val fakeHealth = object : NuxHealthAdapter {
            override suspend fun healthAvailability() = NuxHealthAvailability(
                state = NuxHealthAvailabilityState.AVAILABLE,
                platformProvider = NuxHealthPlatformProvider.HEALTH_CONNECT,
            )

            override suspend fun requestHealthAccess(
                read: List<NuxHealthDataType>,
                write: List<NuxHealthDataType>,
            ): NuxHealthAccessResult {
                capturedRead = read
                capturedWrite = write
                return NuxHealthAccessResult(
                    status = NuxHealthAccessStatus.COMPLETED,
                    readGranted = read,
                    writeGranted = write,
                )
            }
        }
        val router = NuxExternRouter(health = fakeHealth)

        val avail = router.route(
            NuxExternCall(library = "nux/health", name = "healthAvailability", awaited = true),
            allowsHostExterns = true,
        )
        assertEquals(
            NuxExternResult.Fields(
                listOf(
                    NuxValue.StringValue("available"),
                    NuxValue.StringValue("health_connect"),
                ),
            ),
            avail,
        )

        val req = router.route(
            NuxExternCall(
                library = "nux/health",
                name = "requestHealthAccess",
                awaited = true,
                arguments = mapOf(
                    "read" to NuxValue.ListValue(listOf(NuxValue.StringValue("steps"), NuxValue.StringValue("sleep"), NuxValue.StringValue("bogus"))),
                    "write" to NuxValue.ListValue(listOf(NuxValue.StringValue("workouts"))),
                ),
            ),
            allowsHostExterns = true,
        )
        assertEquals(listOf(NuxHealthDataType.STEPS, NuxHealthDataType.SLEEP), capturedRead)
        assertEquals(listOf(NuxHealthDataType.WORKOUTS), capturedWrite)
        assertEquals(
            NuxExternResult.Fields(
                listOf(
                    NuxValue.StringValue("completed"),
                    NuxValue.ListValue(listOf(NuxValue.StringValue("steps"), NuxValue.StringValue("sleep"))),
                    NuxValue.ListValue(listOf(NuxValue.StringValue("workouts"))),
                ),
            ),
            req,
        )
    }

    @Test
    fun routerRoutesAuthExternsAndValidatesWebAuth() = runTest {
        var capturedWeb: Triple<String, String, Boolean>? = null
        var capturedScopes: List<NuxAuthScope> = emptyList()
        var capturedBiometric: Pair<String, Boolean>? = null
        val fakeAuth = object : NuxAuthAdapter {
            override suspend fun biometricCapability() = NuxBiometricCapability(
                kind = NuxBiometricKind.FINGERPRINT,
                available = true,
            )

            override suspend fun signInWithApple(scopes: List<NuxAuthScope>): NuxAuthCredential {
                capturedScopes = scopes
                return NuxAuthCredential(
                    status = NuxAuthStatus.COMPLETED,
                    provider = NuxAuthProvider.APPLE,
                    token = "tok_apple",
                    email = "alex@example.com",
                    displayName = "Alex",
                )
            }

            override suspend fun signInWithGoogle(autoSelect: Boolean) = NuxAuthCredential(
                status = if (autoSelect) NuxAuthStatus.COMPLETED else NuxAuthStatus.CANCELED,
                provider = NuxAuthProvider.GOOGLE,
            )

            override suspend fun authenticatePasskey(challenge: String?) = NuxAuthCredential(
                status = NuxAuthStatus.COMPLETED,
                provider = NuxAuthProvider.PASSKEY,
                token = challenge,
            )

            override suspend fun authenticateWeb(
                url: String,
                callbackScheme: String,
                ephemeral: Boolean,
            ): NuxWebAuthResult {
                capturedWeb = Triple(url, callbackScheme, ephemeral)
                return NuxWebAuthResult(
                    status = NuxWebAuthStatus.COMPLETED,
                    callbackUrl = "$callbackScheme://cb?code=123",
                )
            }

            override suspend fun authenticateBiometric(reason: String, allowPasscode: Boolean): NuxBiometricStatus {
                capturedBiometric = reason to allowPasscode
                return NuxBiometricStatus.AUTHENTICATED
            }
        }
        val router = NuxExternRouter(auth = fakeAuth)

        assertEquals(
            NuxExternResult.Fields(listOf(NuxValue.StringValue("fingerprint"), NuxValue.Bool(true))),
            router.route(NuxExternCall("nux/auth", "biometricCapability", true), true),
        )

        val apple = router.route(
            NuxExternCall(
                library = "nux/auth",
                name = "signInWithApple",
                awaited = true,
                arguments = mapOf(
                    "scopes" to NuxValue.ListValue(listOf(NuxValue.StringValue("email"), NuxValue.StringValue("full_name"))),
                ),
            ),
            true,
        )
        assertEquals(listOf(NuxAuthScope.EMAIL, NuxAuthScope.FULL_NAME), capturedScopes)
        assertEquals(
            NuxExternResult.Fields(
                listOf(
                    NuxValue.StringValue("completed"),
                    NuxValue.StringValue("apple"),
                    NuxValue.StringValue("tok_apple"),
                    NuxValue.StringValue("alex@example.com"),
                    NuxValue.StringValue("Alex"),
                ),
            ),
            apple,
        )

        assertEquals(
            NuxExternResult.Fields(
                listOf(
                    NuxValue.StringValue("completed"),
                    NuxValue.StringValue("google"),
                    NuxValue.Null,
                    NuxValue.Null,
                    NuxValue.Null,
                ),
            ),
            router.route(
                NuxExternCall("nux/auth", "signInWithGoogle", true, mapOf("auto_select" to NuxValue.Bool(true))),
                true,
            ),
        )

        assertEquals(
            NuxExternResult.Fields(
                listOf(
                    NuxValue.StringValue("completed"),
                    NuxValue.StringValue("passkey"),
                    NuxValue.StringValue("chal_1"),
                    NuxValue.Null,
                    NuxValue.Null,
                ),
            ),
            router.route(
                NuxExternCall("nux/auth", "authenticatePasskey", true, mapOf("challenge" to NuxValue.StringValue("chal_1"))),
                true,
            ),
        )

        val invalidWeb = router.route(
            NuxExternCall(
                "nux/auth",
                "authenticateWeb",
                true,
                mapOf(
                    "url" to NuxValue.StringValue("javascript:alert(1)"),
                    "callback_scheme" to NuxValue.StringValue("myapp"),
                ),
            ),
            true,
        )
        assertEquals(
            NuxExternResult.Fields(listOf(NuxValue.StringValue("failed"), NuxValue.Null)),
            invalidWeb,
        )
        assertNull(capturedWeb)

        val validWeb = router.route(
            NuxExternCall(
                "nux/auth",
                "authenticateWeb",
                true,
                mapOf(
                    "url" to NuxValue.StringValue("https://accounts.example.com/authorize"),
                    "callback_scheme" to NuxValue.StringValue("myapp"),
                    "ephemeral" to NuxValue.Bool(true),
                ),
            ),
            true,
        )
        assertEquals(Triple("https://accounts.example.com/authorize", "myapp", true), capturedWeb)
        assertEquals(
            NuxExternResult.Fields(listOf(NuxValue.StringValue("completed"), NuxValue.StringValue("myapp://cb?code=123"))),
            validWeb,
        )

        val bio = router.route(
            NuxExternCall(
                "nux/auth",
                "authenticateBiometric",
                true,
                mapOf(
                    "reason" to NuxValue.StringValue("Unlock vault"),
                    "allow_passcode" to NuxValue.Bool(false),
                ),
            ),
            true,
        )
        assertEquals("Unlock vault" to false, capturedBiometric)
        assertEquals(NuxExternResult.Fields(listOf(NuxValue.StringValue("authenticated"))), bio)
    }

    @Test
    fun routerRoutesSystemExternsAndValidatesShareUrl() = runTest {
        var capturedShare: Triple<String?, String?, String?>? = null
        var capturedPick: Pair<NuxMediaPickKind, Int>? = null
        val fakeSystem = object : NuxSystemAdapter {
            override suspend fun share(text: String?, url: String?, title: String?): NuxShareResult {
                capturedShare = Triple(text, url, title)
                return NuxShareResult(NuxShareStatus.SHARED, "com.example.share")
            }

            override suspend fun pickMedia(kind: NuxMediaPickKind, limit: Int): NuxMediaPickResult {
                capturedPick = kind to limit
                return NuxMediaPickResult(
                    status = NuxMediaPickStatus.SELECTED,
                    items = listOf(
                        NuxPickedMediaItem(
                            uri = "content://media/1",
                            kind = NuxPickedMediaKind.IMAGE,
                            width = 1200.0,
                            height = 900.0,
                        ),
                    ),
                )
            }

            override suspend fun pickContact() = NuxContactPickResult(
                status = NuxContactPickStatus.SELECTED,
                displayName = "Jordan Lee",
                email = "jordan@example.com",
                phone = "+15551234567",
            )
        }
        val router = NuxExternRouter(system = fakeSystem)

        val share = router.route(
            NuxExternCall(
                "nux/system",
                "share",
                true,
                mapOf(
                    "text" to NuxValue.StringValue("Try Nuxie"),
                    "url" to NuxValue.StringValue("javascript:bad()"),
                    "title" to NuxValue.StringValue("Share"),
                ),
            ),
            true,
        )
        assertEquals(Triple("Try Nuxie", null, "Share"), capturedShare)
        assertEquals(
            NuxExternResult.Fields(listOf(NuxValue.StringValue("shared"), NuxValue.StringValue("com.example.share"))),
            share,
        )

        val media = router.route(
            NuxExternCall(
                "nux/system",
                "pickMedia",
                true,
                mapOf(
                    "kind" to NuxValue.StringValue("videos"),
                    "limit" to NuxValue.Number(2.5),
                ),
            ),
            true,
        )
        assertEquals(NuxMediaPickKind.VIDEOS to 3, capturedPick)
        assertEquals(
            NuxExternResult.Fields(
                listOf(
                    NuxValue.StringValue("selected"),
                    NuxValue.ListValue(
                        listOf(
                            NuxValue.Record(
                                linkedMapOf(
                                    "uri" to NuxValue.StringValue("content://media/1"),
                                    "kind" to NuxValue.StringValue("image"),
                                    "width" to NuxValue.Number(1200.0),
                                    "height" to NuxValue.Number(900.0),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
            media,
        )

        // Huge finite limit clamps safely to 100.
        router.route(
            NuxExternCall(
                "nux/system",
                "pickMedia",
                true,
                mapOf("kind" to NuxValue.StringValue("images"), "limit" to NuxValue.Number(1e20)),
            ),
            true,
        )
        assertEquals(NuxMediaPickKind.IMAGES to 100, capturedPick)

        val contact = router.route(NuxExternCall("nux/system", "pickContact", true), true)
        assertEquals(
            NuxExternResult.Fields(
                listOf(
                    NuxValue.StringValue("selected"),
                    NuxValue.StringValue("Jordan Lee"),
                    NuxValue.StringValue("jordan@example.com"),
                    NuxValue.StringValue("+15551234567"),
                ),
            ),
            contact,
        )
    }

    @Test
    fun defaultAuthAdapterValidatesUrlsAndRejectsUnhandledCallback() {
        assertEquals("https://example.com/auth", NuxDefaultAuthAdapter.validatedAuthUrl("https://example.com/auth"))
        assertNull(NuxDefaultAuthAdapter.validatedAuthUrl("javascript:alert(1)"))
        assertNull(NuxDefaultAuthAdapter.validatedAuthUrl("   "))
        assertFalse(NuxDefaultAuthAdapter.deliverWebAuthCallback("myapp://cb?code=1"))
        assertFalse(NuxDefaultAuthAdapter.deliverWebAuthCallback(""))
    }

    @Test
    fun disabledAdaptersRefuseExternCalls() = runTest {
        val router = NuxExternRouter(health = null, auth = null, system = null)
        for ((lib, name) in listOf(
            "nux/health" to "healthAvailability",
            "nux/auth" to "biometricCapability",
            "nux/system" to "pickContact",
        )) {
            val res = router.route(NuxExternCall(lib, name, true), true)
            assertTrue(res is NuxExternResult.Failure)
            assertEquals("unhandled_extern", (res as NuxExternResult.Failure).reason)
        }
    }
}
