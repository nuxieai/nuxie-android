package ai.nuxie.sdk.nux

import ai.nuxie.sdk.sync.SyncJsonCodec
import java.io.File
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests (no Robolectric) verifying [ExperienceAddresses.addressOf]
 * against the shared `sdk/experience-addresses` contract fixture and matching iOS
 * `ExperienceAddresses.address(of:)` verbatim.
 */
class ExperienceAddressesTest {

    private fun repoRoot(): File {
        val configured = System.getProperty("nuxie.repo.root")
        if (!configured.isNullOrBlank()) return File(configured)
        val cwd = File(".").canonicalFile
        return if (File(cwd, "fixtures").isDirectory) cwd else (cwd.parentFile ?: cwd)
    }

    @Test
    fun sharedExperienceAddressesFixtureVectorsMatch() {
        val fixtureFile = File(repoRoot(), "fixtures/sdk/experience-addresses.json")
        assertTrue("Expected shared fixture at ${fixtureFile.path}", fixtureFile.isFile)
        val root = SyncJsonCodec.parseObject(fixtureFile.readText(Charsets.UTF_8))
        assertEquals("sdk/experience-addresses", root["suite"]?.jsonPrimitive?.content)

        val cases = root["cases"]!!.jsonArray
        assertTrue(cases.isNotEmpty())
        for (element in cases) {
            val vector = element.jsonObject
            val name = vector["name"]!!.jsonPrimitive.content
            val url = vector["url"]!!.jsonPrimitive.content
            val expectedElement = vector["expected"]!!
            val expected = if (expectedElement is JsonNull) null else expectedElement.jsonPrimitive.content
            assertEquals("Fixture vector '$name' failed for url='$url'", expected, ExperienceAddresses.addressOf(url))
        }
    }

    @Test
    fun httpAndHttpsUrlsExtractPathAndQueryAndDropOriginAndFragment() {
        val cases = listOf(
            "https://example.com/plans/annual?x=1" to "/plans/annual?x=1",
            "http://example.com/plans" to "/plans",
            "HTTPS://example.com/plans" to "/plans",
            "HTTP://EXAMPLE.COM/Plans" to "/Plans",
            "https://example.com" to "/",
            "https://example.com/" to "/",
            "https://example.com?code=FRIEND" to "/?code=FRIEND",
            "https://calm.example/plans?code=FRIEND" to "/plans?code=FRIEND",
            "https://example.com/plans#annual" to "/plans",
            "https://example.com/plans?x=1#annual" to "/plans?x=1",
            "https://example.com/plans#a?b=1" to "/plans",
            "https://example.com/plans?x=1#a?b=2" to "/plans?x=1",
            "https://example.com:8443/plans" to "/plans",
            "https://example.com:8443" to "/",
            "https://example.com:/plans" to "/plans",
            "https://ann:secret@example.com/plans" to "/plans",
            "https://[::1]:8443/plans" to "/plans",
            "https://example.com/plans?" to "/plans?",
            "https://example.com/plans//sub" to "/plans//sub",
            "https://" to "/",
            "http://" to "/",
            "https://?a=1" to "/?a=1",
            "http:plans/annual" to "/plans/annual",
            "https:///plans/annual" to "/plans/annual",
        )

        for ((url, expected) in cases) {
            assertEquals("Unexpected address for $url", expected, ExperienceAddresses.addressOf(url))
        }
    }

    @Test
    fun customSchemesNormalizeHostsAndDropUserPortAndFragment() {
        val cases = listOf(
            "myapp://plans/annual?x=1" to "/plans/annual?x=1",
            "myapp://plans" to "/plans",
            "myapp://" to "/",
            "myapp://?a=1" to "/?a=1",
            "myapp://#frag" to "/",
            "myapp://plans/caf%C3%A9" to "/plans/caf%C3%A9",
            "myapp://plans/annual#top" to "/plans/annual",
            "myapp://ann@plans:9/annual" to "/plans/annual",
            "myapp://user@offer:8080/vip%20pass?k=v%201#frag" to "/offer/vip%20pass?k=v%201",
            "myapp://user:secret@offer:8080" to "/offer",
            "myapp://offer:/plans" to "/offer/plans",
            "myapp://user@:8080/plans" to "/plans",
            "myapp://@offer/plans" to "/offer/plans",
            "myapp:///plans" to "/plans",
            "myapp:plans/annual" to "/plans/annual",
            "myapp:plans/annual?x=1#frag" to "/plans/annual?x=1",
            "myapp:" to "/",
            "my+app-1.0://plans/annual" to "/plans/annual",
            "myapp://[::1]:8080/plans" to "/[::1]/plans",
            "myapp://user@[::1]:8080/plans" to "/[::1]/plans",
            "myapp://host//sub" to "/host//sub",
            "myapp://offer_1/vip" to "/offer_1/vip",
            "myapp://MY-HOST/plans" to "/MY-HOST/plans",
            "myapp://xn--caf-dma/plans" to "/caf%C3%A9/plans",
            "myapp://XN--CAF-DMA/plans" to "/caf%C3%A9/plans",
            "myapp://xn--fa-hia/plans" to "/fa%C3%9F/plans",
            "myapp://faß/plans" to "/fa%C3%9F/plans",
            "myapp://FAß/plans" to "/fa%C3%9F/plans",
            "myapp://xn--vi8h/plans" to "/%F0%9F%8D%95/plans",
            "myapp://xn--nxasmq6b/plans" to "/%CE%B2%CF%8C%CE%BB%CE%BF%CF%83/plans",
            "myapp://SUB.xn--caf-dma/plans" to "/sub.caf%C3%A9/plans",
            "myapp://xn--bcher-kva.example/plans" to "/b%C3%BCcher.example/plans",
            "myapp://xn--invalid---/plans" to "/plans",
            "myapp://xn--/plans" to "/plans",
            "myapp://xn--a/plans" to "/plans",
            "myapp://café/plans" to "/caf%C3%A9/plans",
            "myapp://café\u3002plans/annual" to "/caf%C3%A9.plans/annual",
            "myapp://café\uFF0Eplans/annual" to "/caf%C3%A9.plans/annual",
            "myapp://café\uFF61plans/annual" to "/caf%C3%A9.plans/annual",
            "myapp://\uFF21\uFF22\uFF23/plans" to "/abc/plans",
            "myapp://\uFB01/plans" to "/fi/plans",
            "myapp://\u1E9E/plans" to "/%C3%9F/plans",
            "myapp://caf\u00ADé/plans" to "/caf%C3%A9/plans",
            "myapp://\uFF21\u3002xn--fa-hia/plans" to "/a.fa%C3%9F/plans",
            "myapp://\uFF38\uFF2E--caf-dma/plans" to "/caf%C3%A9/plans",
            "myapp://\u039F\u03A3/plans" to "/%CE%BF%CF%83/plans",
            "myapp://\u03BF\u03C2/plans" to "/%CE%BF%CF%82/plans",
            "myapp://\u03C0\u0345/plans" to "/%CF%80%CE%B9/plans",
            "myapp://\u1FB3/plans" to "/%CE%B1%CE%B9/plans",
            "myapp://\u03F2/plans" to "/%CF%83/plans",
            "myapp://\uAB70/plans" to "/%E1%8E%A0/plans",
            "myapp://\u1C90/plans" to "/%E1%83%90/plans",
            "myapp://\uD83A\uDD00/plans" to "/%F0%9E%A4%A2/plans",
            "myapp://\uD803\uDD50/plans" to "/%F0%90%B5%B0/plans",
            "myapp://\uD81B\uDEA0/plans" to "/%F0%96%BA%BB/plans",
            "myapp://\u0628\u200C\u0628/plans" to "/%D8%A8%E2%80%8C%D8%A8/plans",
            "myapp://\uD83A\uDD22\u200C\uD83A\uDD22/plans" to "/%F0%9E%A4%A2%E2%80%8C%F0%9E%A4%A2/plans",
            "myapp://\u0915\u094D\u200D\u0937/plans" to "/%E0%A4%95%E0%A5%8D%E2%80%8D%E0%A4%B7/plans",
            "myapp://\u05E9\u05DC\u05D5\u05DD/plans" to "/%D7%A9%D7%9C%D7%95%D7%9D/plans",
            "myapp://\u05E9\u05DC\u05D5\u05DD.com/plans" to "/%D7%A9%D7%9C%D7%95%D7%9D.com/plans",
            "myapp://\u0628\u0870/offer" to "/%D8%A8%E0%A1%B0/offer",
            "myapp://\u0C15\u0C4D\u0C3C/offer" to "/%E0%B0%95%E0%B0%BC%E0%B1%8D/offer",
            "myapp://\u0C15\u0C3C\u0C4D/offer" to "/%E0%B0%95%E0%B0%BC%E0%B1%8D/offer",
            "myapp://\u1820\u1AC1\u200C\u1820/offer" to "/%E1%A0%A0%E1%AB%81%E2%80%8C%E1%A0%A0/offer",
            "myapp://xn--a-ccb/plans" to "/plans",
            "myapp://xn--a-1hc/plans" to "/plans",
            "myapp://xn--dca/plans" to "/plans",
            "myapp://xn--j4f/plans" to "/plans",
            "myapp://xn--lod/plans" to "/%E1%83%90/plans",
            "myapp://xn--a-q10i/offer" to "/offer",
            "myapp://xn--a-93t/offer" to "/offer",
            "https://café.example./offer" to "/offer",
            "myapp://café.example./offer" to "/caf%C3%A9.example./offer",
            "myapp://café\u3002/offer" to "/caf%C3%A9./offer",
            "https://é." + "a".repeat(63) + "/offer" to "/offer",
            "myapp://CAFÉ.%65xample/plans" to "/xn--caf-dma.%65xample/plans",
            "myapp://SUB.CAFÉ.%65xample/plans" to "/sub.xn--caf-dma.%65xample/plans",
            "myapp://café%20BAR/plans" to "/xn--caf%20bar-d4a/plans",
            "myapp://CAFÉ.%2Fbar/plans" to "/xn--caf-dma.%2fbar/plans",
            "myapp://SUB.xn--caf-dma.%65xample/plans" to "/SUB.xn--caf-dma.%65xample/plans",
            "myapp://user@xn--caf-dma:8080/plans?q=1#frag" to "/caf%C3%A9/plans?q=1",
        )

        for ((url, expected) in cases) {
            assertEquals("Unexpected address for $url", expected, ExperienceAddresses.addressOf(url))
        }
    }

    @Test
    fun percentEncodingIsPreservedVerbatimWithoutDecoding() {
        assertEquals(
            "/caf%C3%A9/a%2Fb?q=a%20b",
            ExperienceAddresses.addressOf("https://example.com/caf%C3%A9/a%2Fb?q=a%20b"),
        )
        assertEquals(
            "/my%20host/vip%20pass?k=v%201&next=%2fhome",
            ExperienceAddresses.addressOf("myapp://my%20host/vip%20pass?k=v%201&next=%2fhome#frag"),
        )
        assertEquals(
            "/plans/annual?utm%5Bsource%5D=paywall",
            ExperienceAddresses.addressOf("https://example.com/plans/annual?utm[source]=paywall"),
        )
        assertEquals(
            "/plans?tag%5B%5D=a&next=%252Faccount",
            ExperienceAddresses.addressOf("https://example.com/plans?tag[]=a&next=%2Faccount"),
        )
        assertEquals(
            "/plans?tag%5B%5D=a&next=%2Faccount",
            ExperienceAddresses.addressOf("https://example.com/plans?tag%5B%5D=a&next=%2Faccount"),
        )
        assertEquals(
            "/plans/a%2Fb?tag%5B%5D=1",
            ExperienceAddresses.addressOf("https://example.com/plans/a%2Fb?tag[]=1"),
        )
        assertEquals(
            "/caf%C3%A9?q=caf%C3%A9",
            ExperienceAddresses.addressOf("https://example.com/café?q=café"),
        )
    }

    @Test
    fun relativePathsNormalizeLeadingSlashAndDropFragment() {
        assertEquals("/plans/annual?x=1", ExperienceAddresses.addressOf("/plans/annual?x=1#frag"))
        assertEquals("/plans/annual", ExperienceAddresses.addressOf("plans/annual"))
        assertEquals("/", ExperienceAddresses.addressOf("#frag"))
        assertEquals("/?a=1", ExperienceAddresses.addressOf("?a=1"))
    }

    @Test
    fun blankWhitespaceAndMalformedInputsReturnNull() {
        val invalid = listOf(
            "",
            "   ",
            "\t\n",
            "not a url",
            "  https://example.com/plans  ",
            "https://example.com/a b",
            "https://example.com/a\nb",
            "https://example.com/a\u0000b",
            "https://example.com/plans\u0085",
            "https://example.com/plans\u009F",
            "myapp://a\u200Cb/plans",
            "myapp://a\u200Db/plans",
            "myapp://\u0627\u200C\u0628/plans",
            "myapp://\u0640\u200C\u0628/plans",
            "https://\u05D1a/plans",
            "myapp://\u05E9\u05DC\u05D5\u05DD.123/plans",
            "myapp://\u05D11\u0661/plans",
            "https://café-.example/plans",
            "https://-café.example/plans",
            "https://ab--cd.café/plans",
            "https://café.example-/plans",
            "myapp://café-.%65xample/plans",
            "https://a\uFFFDb.example/offer",
            "myapp://a\uFFFDb/offer",
            "https://a\uE000b.example/offer",
            "https://a\u0378b.example/offer",
            "https://a\u200Eb.example/offer",
            "https://a\u2FF0b.example/offer",
            "https://café..example/offer",
            "https://.café.example/offer",
            "https://café.example../offer",
            "myapp://café..example/offer",
            "https://\u3002/offer",
            "https://\u200B/offer",
            "https://café.\u00AD.example/offer",
            "https://é." + "a".repeat(64) + "/offer",
            "myapp://\u0301abc/plans",
            "myapp://\u0C3Cabc/offer",
            "https://a\u200Cb/plans",
            "myapp://\u2100/plans",
            "myapp://\uFF1F/plans",
            "myapp://\u2488com/plans",
            "://missing-scheme",
            ":foo",
            "123://bad-scheme",
            "123:foo",
            "my_app://plans",
            "https://bad%ZZ.example/plans",
            "https://bad%2.example/plans",
            "https://bad%.example/plans",
            "myapp://bad%ZZ/plans",
            "https://ex<ample.com/plans",
            "https://ex>ample.com/plans",
            "https://ex\"ample.com/plans",
            "https://ex\\ample.com/plans",
            "https://ex{ample.com/plans",
            "https://ex}ample.com/plans",
            "https://ex|ample.com/plans",
            "https://ex^ample.com/plans",
            "https://ex`ample.com/plans",
            "https://example.com:abc/plans",
            "myapp://user@offer:notaport/a",
            "https://host:1:2/plans",
            "https://[::1/plans",
            "https://[]/plans",
            "https://[::1]extra/plans",
            "https://[[::1]/plans",
            "https://[::1]:bad/plans",
            "https://[::1%ZZ]/plans",
            "https://ex[ample.com/plans",
            "https://ex]ample.com/plans",
        )

        for (raw in invalid) {
            assertNull("Expected null for invalid input: '$raw'", ExperienceAddresses.addressOf(raw))
        }
    }
}
