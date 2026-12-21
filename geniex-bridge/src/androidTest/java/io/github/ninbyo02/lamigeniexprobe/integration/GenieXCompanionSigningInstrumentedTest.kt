package io.github.ninbyo02.lamigeniexprobe.integration

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lamigeniexprobe.ipc.IGenieXCallback
import io.github.ninbyo02.lamigeniexprobe.ipc.IGenieXEngine
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
            client.close()
            val request = LamiInferenceRequest(1, LamiComputeChoice.CPU, listOf(LamiChatTurn("user", "Test")))
            val failure = client.stream(request).single() as LamiEngineEvent.Failure
            assertEquals("CLIENT_CLOSED", failure.code)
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

    @Test
    fun closeDuringBinderStartStopsBeforeUnbinding() = runBlocking {
        assumeTrue(app.packageManager.checkSignatures(app.packageName, companion) == PackageManager.SIGNATURE_MATCH)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val calls = CopyOnWriteArrayList<String>()
        val engine = object : IGenieXEngine.Stub() {
            override fun getProtocolVersion() = LamiInferenceRequest.PROTOCOL_VERSION
            override fun isModelReady() = true
            override fun releaseEngine() = Unit

            override fun startGeneration(
                requestId: Int,
                compute: String?,
                turnsJson: String?,
                maxTokens: Int,
                callback: IGenieXCallback?,
            ) {
                entered.complete(Unit)
                check(release.await(10, TimeUnit.SECONDS))
                calls += "start:$requestId"
            }

            override fun stop(requestId: Int) {
                calls += "stop:$requestId"
            }
        }
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this

            override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
                conn.onServiceConnected(service.component, engine)
                return true
            }

            override fun unbindService(conn: ServiceConnection) {
                calls += "unbind"
            }
        }
        val request = LamiInferenceRequest(1, LamiComputeChoice.CPU, listOf(LamiChatTurn("user", "Test")))
        GenieXBridgeClient(context).use { client ->
            val result = async { withTimeout(10_000) { client.stream(request).toList() } }
            try {
                withTimeout(5_000) { entered.await() }
                client.close()
                assertEquals(emptyList<String>(), calls.toList())
            } finally {
                release.countDown()
            }

            val failure = result.await().single() as LamiEngineEvent.Failure
            assertEquals("CLIENT_CLOSED", failure.code)
            assertEquals(listOf("start:1", "stop:1", "unbind"), calls.toList())
        }
    }
}
