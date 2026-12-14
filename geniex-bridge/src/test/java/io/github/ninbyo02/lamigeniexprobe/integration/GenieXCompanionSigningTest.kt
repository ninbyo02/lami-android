package io.github.ninbyo02.lamigeniexprobe.integration

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Binder
import io.github.ninbyo02.lamigeniexprobe.ipc.IGenieXCallback
import io.github.ninbyo02.lamigeniexprobe.ipc.IGenieXEngine
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSigningInfo

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class GenieXCompanionSigningTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val originalKey = Signature(byteArrayOf(1))
    private val lamiKey = Signature(byteArrayOf(2))
    private val otherKey = Signature(byteArrayOf(3))
    private val target = ComponentName(
        "io.github.ninbyo02.lamigeniexprobe",
        "io.github.ninbyo02.lamigeniexprobe.ipc.GenieXEngineService",
    )

    @Before
    fun setUp() {
        installSigningInfo(app.packageName, lamiKey, history = arrayOf(originalKey, lamiKey))
    }

    @Test
    fun missingCompanionFailsWithoutBinding() = runBlocking {
        val context = RecordingContext(app)
        GenieXBridgeClient(context).use { client ->
            val failure = client.stream(request(1)).single() as LamiEngineEvent.Failure
            assertEquals("BIND_FAILED", failure.code)
            assertEquals(0, context.bindCount)
        }
    }

    @Test
    fun differentSignerFailsWithoutBinding() = runBlocking {
        installSigningInfo(target.packageName, otherKey)
        assertRejectedWithoutBinding()
    }

    @Test
    fun olderOrDivergentSignersFailEvenWithASharedAncestor() = runBlocking {
        installSigningInfo(target.packageName, originalKey)
        assertRejectedWithoutBinding()
        installSigningInfo(target.packageName, otherKey, history = arrayOf(originalKey, otherKey))
        assertRejectedWithoutBinding()
    }

    @Test
    fun multipleSignersMustAllMatch() = runBlocking {
        installSigningInfo(target.packageName, lamiKey, otherKey)
        assertRejectedWithoutBinding()
    }

    @Test
    fun aTrustedRotationCanReuseTheVerifiedConnection() = runBlocking {
        installSigningInfo(target.packageName, otherKey, history = arrayOf(originalKey, lamiKey, otherKey))
        val engine = ReportingEngine()
        val context = RecordingContext(app) { connection ->
            connection.onServiceConnected(target, engine)
        }

        GenieXBridgeClient(context).use { client ->
            assertEquals(LamiEngineEvent.Complete("{}"), client.stream(request(1)).single())
            assertEquals(LamiEngineEvent.Complete("{}"), client.stream(request(2)).single())
            assertEquals(2, engine.requestCount)
            assertEquals(1, context.bindCount)

            installSigningInfo(target.packageName, originalKey)
            assertSigningFailure(client.stream(request(3)).single())
            assertEquals(2, engine.requestCount)
            assertEquals(1, context.bindCount)
        }
    }

    @Test
    fun signerChangeDuringBindingRejectsTheConnectionBeforeUsingIt() = runBlocking {
        installSigningInfo(target.packageName, lamiKey)
        val context = RecordingContext(app) { connection ->
            installSigningInfo(target.packageName, otherKey)
            connection.onServiceConnected(target, Binder())
        }

        GenieXBridgeClient(context).use { client ->
            assertSigningFailure(client.stream(request(1)).single())
            assertEquals(1, context.bindCount)
            assertEquals(1, context.unbindCount)
        }
    }

    private suspend fun assertRejectedWithoutBinding() {
        val context = RecordingContext(app)
        GenieXBridgeClient(context).use { client ->
            assertSigningFailure(client.stream(request(1)).single())
            assertEquals(0, context.bindCount)
        }
    }

    private fun assertSigningFailure(event: LamiEngineEvent) {
        val failure = event as LamiEngineEvent.Failure
        assertEquals("BIND_FAILED", failure.code)
        assertEquals("GenieX Engine must be signed by a signer trusted by LAMI", failure.message)
    }

    private fun installSigningInfo(packageName: String, vararg current: Signature, history: Array<Signature>? = null) {
        val info = SigningInfo()
        Shadow.extract<ShadowSigningInfo>(info).apply {
            setSignatures(arrayOf(*current))
            setPastSigningCertificates(history)
        }
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            this.packageName = packageName
            signingInfo = info
        })
    }

    private fun request(id: Int) =
        LamiInferenceRequest(id, LamiComputeChoice.CPU, listOf(LamiChatTurn("user", "Test message")))

    private class RecordingContext(
        base: Context,
        private val onBind: ((ServiceConnection) -> Unit)? = null,
    ) : ContextWrapper(base) {
        var bindCount = 0
        var unbindCount = 0

        override fun getApplicationContext(): Context = this

        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            bindCount++
            val callback = onBind ?: throw AssertionError("Android must not be asked to bind")
            callback(conn)
            return true
        }

        override fun unbindService(conn: ServiceConnection) {
            unbindCount++
        }
    }

    private class ReportingEngine : IGenieXEngine.Stub() {
        var requestCount = 0

        override fun getProtocolVersion() = LamiInferenceRequest.PROTOCOL_VERSION
        override fun isModelReady() = true
        override fun releaseEngine() = Unit
        override fun stop(requestId: Int) = Unit

        override fun startGeneration(
            requestId: Int,
            compute: String?,
            turnsJson: String?,
            maxTokens: Int,
            callback: IGenieXCallback?,
        ) {
            requestCount++
            checkNotNull(callback).onComplete(requestId, "{}")
        }
    }
}
