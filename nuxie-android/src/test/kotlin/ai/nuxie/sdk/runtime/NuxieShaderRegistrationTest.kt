package ai.nuxie.sdk.runtime

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NuxieShaderRegistrationTest {

    private class RecordingShaderNative : NuxieTypedRuntimeNative {
        override val isAvailable: Boolean = true
        val untrustedCalls = mutableListOf<Triple<Long, String, ByteArray>>()
        val trustedCalls = mutableListOf<Triple<Long, String, ByteArray>>()
        var untrustedStatus: Int = 0
        var trustedStatus: Int = 0

        override fun newEmptyFile(rendererHandle: Long, width: Float, height: Float): Long = 77L

        override fun registerFileShader(fileHandle: Long, name: String, bytes: ByteArray): Int {
            untrustedCalls.add(Triple(fileHandle, name, bytes))
            return untrustedStatus
        }

        override fun registerFileShaderWithTrustedWgsl(
            fileHandle: Long,
            name: String,
            bytes: ByteArray,
        ): Int {
            trustedCalls.add(Triple(fileHandle, name, bytes))
            return trustedStatus
        }

        override fun freeFile(handle: Long) = Unit
    }

    @Test
    fun `NuxieRuntimeFile registerShader defaults to untrusted and routes trusted flag explicitly`() {
        val native = RecordingShaderNative()
        val runtime = NuxieRuntime(native)
        val file = checkNotNull(runtime.newEmptyFile(renderer = null))
        val untrustedBytes = "portable-shader".encodeToByteArray()
        val trustedBytes = "verified-wgsl-shader".encodeToByteArray()

        file.registerShader("assets/default.shader", untrustedBytes)
        file.registerShader("assets/explicit-false.shader", untrustedBytes, trustedNativeShader = false)
        file.registerShader("assets/trusted.shader", trustedBytes, trustedNativeShader = true)

        assertEquals(2, native.untrustedCalls.size)
        assertEquals(77L, native.untrustedCalls[0].first)
        assertEquals("assets/default.shader", native.untrustedCalls[0].second)
        assertArrayEquals(untrustedBytes, native.untrustedCalls[0].third)
        assertEquals("assets/explicit-false.shader", native.untrustedCalls[1].second)

        assertEquals(1, native.trustedCalls.size)
        assertEquals(77L, native.trustedCalls[0].first)
        assertEquals("assets/trusted.shader", native.trustedCalls[0].second)
        assertArrayEquals(trustedBytes, native.trustedCalls[0].third)

        native.trustedStatus = 4
        val error = assertThrows(NuxieRuntimeCallException::class.java) {
            file.registerShader("assets/failing.shader", trustedBytes, trustedNativeShader = true)
        }
        assertTrue(error.message.orEmpty().contains("register file shader 'assets/failing.shader'"))

        file.close()
    }

    @Test
    fun `JNI bridge and C shim bind untrusted and trusted shader registration symbols distinctly`() {
        val bridgeClass = NuxieRuntimeBridge::class.java
        val untrustedMethod = bridgeClass.getDeclaredMethod(
            "nativeFileRegisterShader",
            Long::class.javaPrimitiveType,
            ByteArray::class.java,
            ByteArray::class.java,
        )
        val trustedMethod = bridgeClass.getDeclaredMethod(
            "nativeFileRegisterShaderWithTrustedWgsl",
            Long::class.javaPrimitiveType,
            ByteArray::class.java,
            ByteArray::class.java,
        )
        assertNotNull(untrustedMethod)
        assertNotNull(trustedMethod)
        assertEquals(Int::class.javaPrimitiveType, untrustedMethod.returnType)
        assertEquals(Int::class.javaPrimitiveType, trustedMethod.returnType)

        val shimFile = locateJniShimFile()
        val source = shimFile.readText()

        val untrustedBlock = Regex(
            """Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeFileRegisterShader\s*\([^)]*\)\s*\{[^}]*\}""",
            setOf(RegexOption.DOT_MATCHES_ALL),
        ).find(source)?.value
        assertNotNull("Expected untrusted JNI export in nuxie_runtime_android.c", untrustedBlock)
        assertTrue(untrustedBlock!!.contains("\"nux_file_register_shader\""))

        val trustedBlock = Regex(
            """Java_ai_nuxie_sdk_runtime_NuxieRuntimeBridge_nativeFileRegisterShaderWithTrustedWgsl\s*\([^)]*\)\s*\{[^}]*\}""",
            setOf(RegexOption.DOT_MATCHES_ALL),
        ).find(source)?.value
        assertNotNull("Expected trusted JNI export in nuxie_runtime_android.c", trustedBlock)
        assertTrue(trustedBlock!!.contains("\"nux_file_register_shader_with_trusted_wgsl\""))
    }

    private fun locateJniShimFile(): File {
        var directory: Path? = Path.of("").toAbsolutePath().normalize()
        while (directory != null) {
            val direct = directory.resolve("nuxie-android/src/main/cpp/nuxie_runtime_android.c")
            if (Files.isRegularFile(direct)) return direct.toFile()
            val moduleRelative = directory.resolve("src/main/cpp/nuxie_runtime_android.c")
            if (Files.isRegularFile(moduleRelative)) return moduleRelative.toFile()
            directory = directory.parent
        }
        error("Could not locate nuxie_runtime_android.c from ${Path.of("").toAbsolutePath()}")
    }
}
