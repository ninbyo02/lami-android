package io.github.ninbyo02.lami.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QnnDelegateProbeTest {
    @Test
    fun `collectSocHints includes available build fields`() {
        val hints = QnnDelegateProbe.collectSocHints(
            QnnDeviceBuildInfo(
                hardware = "qcom",
                board = "board-x",
                device = "device-x",
                product = "product-x",
                model = "Nubia Z70S Ultra",
                socModel = "SM8750",
                socManufacturer = "Qualcomm",
            ),
        )

        assertEquals(
            listOf(
                "HARDWARE=qcom",
                "BOARD=board-x",
                "DEVICE=device-x",
                "PRODUCT=product-x",
                "MODEL=Nubia Z70S Ultra",
                "SOC_MODEL=SM8750",
                "SOC_MANUFACTURER=Qualcomm",
            ),
            hints,
        )
    }

    @Test
    fun `sm8750 model is treated as likely`() {
        assertTrue(QnnDelegateProbe.isSm8750LikelyFromHints(listOf("SOC_MODEL=SM8750")))
    }

    @Test
    fun `snapdragon 8 elite string is treated as likely`() {
        assertTrue(QnnDelegateProbe.isSm8750LikelyFromHints(listOf("MODEL=Snapdragon 8 Elite reference device")))
    }

    @Test
    fun `kalama alone is not treated as sm8750 likely`() {
        assertFalse(QnnDelegateProbe.isSm8750LikelyFromHints(listOf("BOARD=kalama")))
    }

    @Test
    fun missingDelegateKeepsClassificationAndDirectoryFlag() {
        val privatePath = "/data/app/private-2949/lib/arm64"
        val result = QnnDelegateProbe.probe(privatePath, sm8750) {
            throw ClassNotFoundException("PRIVATE_2949: failed to load $privatePath")
        }

        assertTrue(result.nativeLibraryDirConfigured)
        assertTrue(result.isSm8750Likely)
        assertFalse(result.qnnClassFound)
        assertEquals(QnnDelegateCreationPath.NOT_ATTEMPTED, result.creationPath)
        assertEquals(QnnDelegateCloseStatus.NOT_ATTEMPTED, result.closeStatus)
        assertEquals("ClassNotFoundException", result.errorClass)
        val log = result.logLines().joinToString("\n")
        assertTrue(log.contains("nativeLibraryDirConfigured=true"))
        assertTrue(log.contains("error=ClassNotFoundException"))
        assertFalse((log + result).contains("PRIVATE_2949"))
        assertFalse((log + result).contains(privatePath))
    }

    @Test
    fun delegateUsesTheDirectoryButReportsOnlyTheFailureClass() {
        val privatePath = "/data/app/private-2949/lib/arm64"
        val result = QnnDelegateProbe.probe(privatePath, sm8750) { FailingDelegate::class.java }

        assertTrue(result.qnnClassFound)
        assertTrue(result.htpBackendRequested)
        assertFalse(result.qnnDelegateCreated)
        assertEquals(QnnDelegateCreationPath.OPTIONS, result.creationPath)
        assertEquals(QnnDelegateCloseStatus.NOT_ATTEMPTED, result.closeStatus)
        assertEquals("UnsatisfiedLinkError", result.errorClass)
        assertFalse((result.logLines().joinToString("\n") + result).contains(privatePath))
    }

    @Test
    fun noArgumentConstructorDoesNotRequestHtp() {
        val result = QnnDelegateProbe.probe(null, sm8750) { NoArgDelegate::class.java }

        assertTrue(result.qnnDelegateCreated)
        assertFalse(result.htpBackendRequested)
        assertEquals(QnnDelegateCreationPath.NO_ARG, result.creationPath)
        assertEquals(QnnDelegateCloseStatus.SUCCEEDED, result.closeStatus)
        assertNull(result.errorClass)
    }

    @Test
    fun missingCloseIsReportedAsUnsupported() {
        val result = QnnDelegateProbe.probe(null, sm8750) { NoCloseDelegate::class.java }

        assertTrue(result.qnnDelegateCreated)
        assertTrue(result.htpBackendRequested)
        assertEquals(QnnDelegateCreationPath.OPTIONS, result.creationPath)
        assertEquals(QnnDelegateCloseStatus.UNSUPPORTED, result.closeStatus)
        assertNull(result.errorClass)
    }

    @Test
    fun closeExceptionPreservesCreationAndReportsOnlyFailureClass() {
        val result = QnnDelegateProbe.probe(null, sm8750) { ThrowingCloseDelegate::class.java }

        assertTrue(result.qnnDelegateCreated)
        assertTrue(result.htpBackendRequested)
        assertEquals(QnnDelegateCreationPath.OPTIONS, result.creationPath)
        assertEquals(QnnDelegateCloseStatus.FAILED, result.closeStatus)
        assertEquals("IllegalStateException", result.errorClass)
        assertTrue(result.logLines().contains("QNN probe: closeStatus=FAILED"))
        assertFalse((result.logLines().joinToString("\n") + result).contains("PRIVATE_CLOSE_DETAILS"))
    }

    private val sm8750 = QnnDeviceBuildInfo(
        hardware = null, board = null, device = null, product = null, model = "/data/private",
        socModel = "SM8750", socManufacturer = "Qualcomm",
    )

    private class FailingDelegate(options: Options) {
        class Options {
            enum class Backend { HTP }
            var backend: Backend? = null
            var skelLibraryDir: String? = null
        }

        init {
            check(options.backend == Options.Backend.HTP)
            check(options.skelLibraryDir == "/data/app/private-2949/lib/arm64")
            throw UnsatisfiedLinkError("Private delegate details at ${options.skelLibraryDir}")
        }
    }

    private class NoArgDelegate : AutoCloseable {
        class Options {
            enum class Backend { HTP }
            var backend: Backend? = null
        }

        override fun close() = Unit
    }

    private class NoCloseDelegate(options: Options) {
        class Options {
            enum class Backend { HTP }
            var backend: Backend? = null
        }

        init {
            check(options.backend == Options.Backend.HTP)
        }
    }

    private class ThrowingCloseDelegate(options: Options) {
        class Options {
            enum class Backend { HTP }
            var backend: Backend? = null
        }

        init {
            check(options.backend == Options.Backend.HTP)
        }

        fun close() {
            error("PRIVATE_CLOSE_DETAILS")
        }
    }
}
