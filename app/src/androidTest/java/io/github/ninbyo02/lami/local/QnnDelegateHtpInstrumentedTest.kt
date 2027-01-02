package io.github.ninbyo02.lami.local

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class QnnDelegateHtpInstrumentedTest {
    @Test
    fun htpOptionsDelegateIsCreatedAndClosed() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("qnnHtpProbe") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val result = QnnDelegateProbe.probe(context)

        assertTrue(result.toString(), result.isSm8750Likely)
        assertTrue(result.toString(), result.qnnClassFound)
        assertTrue(result.toString(), result.htpBackendRequested)
        assertEquals(result.toString(), QnnDelegateCreationPath.OPTIONS, result.creationPath)
        assertTrue(result.toString(), result.qnnDelegateCreated)
        assertEquals(result.toString(), QnnDelegateCloseStatus.SUCCEEDED, result.closeStatus)
        assertNull(result.toString(), result.errorClass)
    }
}
