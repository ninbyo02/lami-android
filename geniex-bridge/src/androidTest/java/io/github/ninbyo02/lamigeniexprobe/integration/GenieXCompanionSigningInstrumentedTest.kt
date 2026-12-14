package io.github.ninbyo02.lamigeniexprobe.integration

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Install the same-signed GenieX Engine debug APK before running these tests. */
@RunWith(AndroidJUnit4::class)
class GenieXCompanionSigningInstrumentedTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val companion = "io.github.ninbyo02.lamigeniexprobe"

    @Test
    fun sameSignedCompanionAnswersTheReadinessCheck() = runBlocking {
        assumeTrue(app.packageManager.checkSignatures(app.packageName, companion) == PackageManager.SIGNATURE_MATCH)
        GenieXBridgeClient(app).use { client ->
            // Readiness can be false if no model is installed. The verified RPC must complete.
            val ready = client.checkModelReady()
            assertEquals(ready, client.checkModelReady())
        }
    }

    @Test
    fun aDifferentSigningIdentityPreventsTheRequestFromReachingBinder() = runBlocking {
        assumeTrue(app.packageManager.checkSignatures(app.packageName, companion) == PackageManager.SIGNATURE_MATCH)
        assertNotEquals(PackageManager.SIGNATURE_MATCH, app.packageManager.checkSignatures("android", companion))
        var bindCount = 0
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this

            // Use the installed platform signing identity for the negative check.
            // The installed GenieX Engine APK is the same in both tests.
            override fun getPackageName() = "android"

            override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
                bindCount++
                return false
            }
        }
        val request = LamiInferenceRequest(1, LamiComputeChoice.CPU, listOf(LamiChatTurn("user", "Test message")))
        GenieXBridgeClient(context).use { client ->
            val failure = client.stream(request).single() as LamiEngineEvent.Failure
            assertEquals("BIND_FAILED", failure.code)
            assertEquals("GenieX Engine must be signed by a signer trusted by LAMI", failure.message)
            assertEquals(0, bindCount)
        }
    }
}
