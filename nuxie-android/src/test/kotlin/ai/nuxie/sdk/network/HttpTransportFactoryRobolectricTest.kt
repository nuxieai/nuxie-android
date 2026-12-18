package ai.nuxie.sdk.network

import android.Manifest
import android.content.Context
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class HttpTransportFactoryRobolectricTest {

    @Test
    @Config(sdk = [28])
    fun api28FallsBackToHttpUrlConnectionWithoutTouchingHttpEngine() {
        val context: Context = RuntimeEnvironment.getApplication()
        var backendProviderCalled = false

        val transport = HttpTransportFactory.create(
            context = context,
            sdkInt = 28,
            backendProvider = {
                backendProviderCalled = true
                HttpEngineBackend { _, _ -> error("must not be called") }
            },
        )

        assertTrue(transport is HttpUrlConnectionTransport)
        assertTrue(!backendProviderCalled)
    }

    @Test
    @Config(sdk = [34])
    fun api34WithoutNetworkStatePermissionFallsBackWithoutInitializingHttpEngine() {
        val app = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(app).denyPermissions(Manifest.permission.ACCESS_NETWORK_STATE)
        val initCalls = AtomicInteger(0)

        val transport = HttpTransportFactory.create(
            context = app,
            sdkInt = 34,
            backendProvider = {
                initCalls.incrementAndGet()
                HttpEngineBackend { _, _ -> error("must not initialize without ACCESS_NETWORK_STATE") }
            },
        )
        assertTrue(transport is LazyHttpTransport)
        assertTrue((transport as LazyHttpTransport).resolve() is HttpUrlConnectionTransport)
        assertEquals(0, initCalls.get())
    }

    @Test
    @Config(sdk = [34])
    fun api34DefersNativeInitOffSetupThreadAndResolvesOrFallsBackLazily() {
        val app = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.ACCESS_NETWORK_STATE)
        val context: Context = app
        val fakeBackend = HttpEngineBackend { _, _ -> error("unused") }
        val initCalls = AtomicInteger(0)

        val modern = HttpTransportFactory.create(
            context = context,
            sdkInt = 34,
            backendProvider = {
                initCalls.incrementAndGet()
                fakeBackend
            },
        )
        assertTrue(modern is LazyHttpTransport)
        // Must NOT initialize native HttpEngine synchronously during create() / Nuxie.setup()!
        assertEquals(0, initCalls.get())
        assertNull((modern as LazyHttpTransport).peekResolvedForTesting())

        // Exact-wire requests (stateful Sync 421/301 routes) and explicit Accept-Encoding: identity
        // must route to HttpUrlConnectionTransport up front without even initializing HttpEngine.
        val exactWireReq = HttpTransport.Request(
            url = URL("https://sdk.nuxie.ai/v1/sync"),
            headers = mapOf("Accept-Encoding" to "gzip"),
            body = "{}".encodeToByteArray(),
            method = "POST",
            followRedirects = false,
            exactWireResponse = true,
        )
        assertTrue(modern.selectFor(exactWireReq) is HttpUrlConnectionTransport)
        assertEquals(0, initCalls.get())

        val identityReq = HttpTransport.Request(
            url = URL("https://cdn.nuxie.ai/raw.bin"),
            headers = mapOf("Accept-Encoding" to "identity"),
            body = ByteArray(0),
            method = "GET",
        )
        assertTrue(modern.selectFor(identityReq) is HttpUrlConnectionTransport)
        assertEquals(0, initCalls.get())

        val cdnReq = HttpTransport.Request(
            url = URL("https://cdn.nuxie.ai/asset.bin"),
            headers = emptyMap(),
            body = ByteArray(0),
            method = "GET",
        )
        assertTrue(modern.selectFor(cdnReq) is HttpEngineTransport)
        assertEquals(1, initCalls.get())
        // Subsequent resolve() reuses cached delegate.
        assertTrue(modern.resolve() is HttpEngineTransport)
        assertEquals(1, initCalls.get())

        val sExt7 = HttpTransportFactory.create(
            context = context,
            sdkInt = 31,
            sExtensionVersion = { 7 },
            backendProvider = { fakeBackend },
        )
        assertTrue(sExt7 is LazyHttpTransport)
        assertTrue((sExt7 as LazyHttpTransport).resolve() is HttpEngineTransport)

        val sExt6 = HttpTransportFactory.create(
            context = context,
            sdkInt = 31,
            sExtensionVersion = { 6 },
            backendProvider = { fakeBackend },
        )
        assertTrue(sExt6 is HttpUrlConnectionTransport)

        val linkageFallback = HttpTransportFactory.create(
            context = context,
            sdkInt = 34,
            backendProvider = { throw UnsatisfiedLinkError("libcronet missing") },
        )
        assertTrue(linkageFallback is LazyHttpTransport)
        assertTrue((linkageFallback as LazyHttpTransport).resolve() is HttpUrlConnectionTransport)

        val nullFallback = HttpTransportFactory.create(
            context = context,
            sdkInt = 34,
            backendProvider = { null },
        )
        assertTrue(nullFallback is LazyHttpTransport)
        assertTrue((nullFallback as LazyHttpTransport).resolve() is HttpUrlConnectionTransport)

        // Real Robolectric platform path (no custom backendProvider) must never throw
        // even when android.net.http.HttpEngine is an unbacked JVM stub.
        AndroidHttpEngineBackend.resetForTesting()
        val robolectricDefault = HttpTransportFactory.create(context = context)
        assertTrue(robolectricDefault is LazyHttpTransport)
        assertTrue((robolectricDefault as LazyHttpTransport).resolve() is HttpUrlConnectionTransport)
    }
}
