package io.github.ninbyo02.lamigeniexprobe.integration

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.RemoteException
import io.github.ninbyo02.lamigeniexprobe.ipc.IGenieXCallback
import io.github.ninbyo02.lamigeniexprobe.ipc.IGenieXEngine
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
class GenieXBridgeLifecycleTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val target = ComponentName(
        "io.github.ninbyo02.lamigeniexprobe",
        "io.github.ninbyo02.lamigeniexprobe.ipc.GenieXEngineService",
    )

    @Before
    fun installTrustedSigners() {
        val signer = Signature(byteArrayOf(1))
        for (packageName in listOf(app.packageName, target.packageName)) {
            val signing = SigningInfo()
            Shadow.extract<ShadowSigningInfo>(signing).apply {
                setSignatures(arrayOf(signer))
                setPastSigningCertificates(arrayOf(signer))
            }
            shadowOf(app.packageManager).installPackage(PackageInfo().apply {
                this.packageName = packageName
                signingInfo = signing
            })
        }
    }

    @Test
    fun closeAfterObtainingProxyPreventsGeneration() = runBlocking {
        val gate = Gate()
        val engine = RecordingEngine(aliveGate = gate, completeImmediately = true)
        val context = RecordingContext(app, listOf(engine))
        GenieXBridgeClient(context).use { client ->
            val result = collect(client)
            try {
                // The initial handshake has obtained the proxy and is checking its liveness.
                gate.awaitEntry()
                client.close()
            } finally {
                gate.open()
            }

            assertFailure("CLIENT_CLOSED", result.await())
            assertTrue(engine.calls.isEmpty())
            assertEquals(1, context.unbound.size)
        }
    }

    @Test
    fun closeWhileReusingResidentProxyPreventsGeneration() = runBlocking {
        val gate = Gate()
        val engine = RecordingEngine(completeImmediately = true)
        val context = RecordingContext(app, listOf(engine))
        GenieXBridgeClient(context).use { client ->
            assertTrue(client.checkModelReady())
            engine.aliveGate = gate
            val result = collect(client)
            try {
                gate.awaitEntry()
                client.close()
            } finally {
                gate.open()
            }

            assertFailure("CLIENT_CLOSED", result.await())
            assertTrue(engine.calls.isEmpty())
            assertEquals(1, context.connections.size)
            assertEquals(1, context.unbound.size)
        }
    }

    @Test
    fun closeAfterRegistrationBeforeSendingPreventsGeneration() = runBlocking {
        val gate = Gate()
        val turns = PausingTurns(listOf(LamiChatTurn("user", "Test message")))
        val request = request(turns = turns)
        val engine = RecordingEngine(completeImmediately = true)
        val context = RecordingContext(app, listOf(engine))
        // Arm after request validation. Serialization is the work between registration and sending.
        turns.gate = gate
        GenieXBridgeClient(context).use { client ->
            val result = collect(client, request)
            try {
                gate.awaitEntry()
                assertEquals(1, context.connections.size)
                client.close()
                assertTrue(engine.calls.isEmpty())
            } finally {
                gate.open()
            }

            assertFailure("CLIENT_CLOSED", result.await())
            assertTrue(engine.calls.isEmpty())
            assertEquals(1, context.unbound.size)
        }
    }

    @Test
    fun closeDuringSendingStopsAfterStartAndOnlyThenUnbinds() = runBlocking {
        val gate = Gate()
        val engine = RecordingEngine(startGate = gate)
        val context = RecordingContext(app, listOf(engine))
        GenieXBridgeClient(context).use { client ->
            val result = collect(client)
            try {
                // Binder has been entered, but the service has not registered the generation yet.
                gate.awaitEntry()
                client.close()
                assertTrue(engine.calls.isEmpty())
                assertTrue(context.unbound.isEmpty())
            } finally {
                gate.open()
            }

            assertFailure("CLIENT_CLOSED", result.await())
            assertEquals(listOf("start:1", "stop:1"), engine.calls)
            assertNull(engine.runningRequest)
            assertEquals(1, context.unbound.size)
        }
    }

    @Test
    fun closeDuringBindingReleasesTheBindingAndPreventsGeneration() = runBlocking {
        val gate = Gate()
        val engine = RecordingEngine(completeImmediately = true)
        val context = RecordingContext(app, listOf(engine), bindGate = gate)
        GenieXBridgeClient(context).use { client ->
            val result = collect(client)
            try {
                gate.awaitEntry()
                client.close()
            } finally {
                gate.open()
            }

            assertFailure("CLIENT_CLOSED", result.await())
            assertTrue(engine.calls.isEmpty())
            assertEquals(1, context.unbound.size)
        }
    }

    @Test
    fun staleDisconnectCannotCloseNewFlowWhileOldSendIsFinishing() = runBlocking {
        val gate = Gate()
        val oldEngine = RecordingEngine(startGate = gate)
        val newEngine = RecordingEngine()
        val context = RecordingContext(app, listOf(oldEngine, newEngine))
        GenieXBridgeClient(context).use { client ->
            val oldResult = collect(client)
            try {
                gate.awaitEntry()
                val oldConnection = context.connections.single()
                oldConnection.onServiceDisconnected(target)

                // Reuse the request ID on a different connection while the old RPC is in flight.
                val newResult = collect(client)
                newEngine.awaitStart()
                val newConnection = context.connections.last()
                oldConnection.onServiceDisconnected(target)
                oldConnection.onBindingDied(target)
                oldConnection.onNullBinding(target)

                gate.open()
                assertFailure("DISCONNECTED", oldResult.await())
                assertEquals(listOf("start:1", "stop:1"), oldEngine.calls)
                assertEquals(1, newEngine.runningRequest)
                assertEquals(listOf("start:1"), newEngine.calls)
                assertEquals(listOf(oldConnection), context.unbound)

                newEngine.complete(1)
                assertEquals(listOf(LamiEngineEvent.Complete("{}")), newResult.await())
                assertEquals(listOf("start:1"), newEngine.calls)
                assertNotSame(oldConnection, newConnection)
                assertFalse(context.unbound.contains(newConnection))
            } finally {
                gate.open()
            }
        }
    }

    @Test
    fun closingStartedFlowStopsOnceAndRejectsSubsequentRequests() = runBlocking {
        val engine = RecordingEngine()
        val context = RecordingContext(app, listOf(engine))
        GenieXBridgeClient(context).use { client ->
            val result = collect(client)
            engine.awaitStart()
            client.close()
            client.close()

            assertFailure("CLIENT_CLOSED", result.await())
            assertFailure("CLIENT_CLOSED", collect(client, request(id = 2)).await())
            assertEquals(listOf("start:1", "stop:1"), engine.calls)
            assertEquals(1, context.connections.size)
            assertEquals(1, context.unbound.size)
        }
    }

    @Test
    fun collectorCancellationStopsOnceAndKeepsConnectionResident() = runBlocking {
        val engine = RecordingEngine()
        val context = RecordingContext(app, listOf(engine))
        GenieXBridgeClient(context).use { client ->
            val result = collect(client)
            engine.awaitStart()
            result.cancelAndJoin()

            assertEquals(listOf("start:1", "stop:1"), engine.calls)
            assertNull(engine.runningRequest)
            assertTrue(context.unbound.isEmpty())
            assertTrue(client.checkModelReady())
            assertEquals(1, context.connections.size)
        }
    }

    @Test
    fun failedStartAfterServiceRegistrationStillStopsTheRequest() = runBlocking {
        val engine = RecordingEngine(failAfterStart = true)
        val context = RecordingContext(app, listOf(engine))
        GenieXBridgeClient(context).use { client ->
            assertFailure("IPC_START_FAILED", collect(client).await())
            assertEquals(listOf("start:1", "stop:1"), engine.calls)
            assertNull(engine.runningRequest)
        }
    }

    @Test
    fun streamLimitStopsTheRequestOnce() = runBlocking {
        val engine = RecordingEngine()
        val context = RecordingContext(app, listOf(engine))
        GenieXBridgeClient(context).use { client ->
            val result = collect(client)
            engine.awaitStart()
            engine.token(1, "x".repeat(2049))

            assertFailure("STREAM_LIMIT", result.await())
            assertEquals(listOf("start:1", "stop:1"), engine.calls)
            assertNull(engine.runningRequest)
            assertTrue(context.unbound.isEmpty())
        }
    }

    private fun CoroutineScope.collect(client: GenieXBridgeClient, request: LamiInferenceRequest = request()) =
        async { withTimeout(10_000) { client.stream(request).toList() } }

    private fun request(id: Int = 1, turns: List<LamiChatTurn> = listOf(LamiChatTurn("user", "Test message"))) =
        LamiInferenceRequest(id, LamiComputeChoice.CPU, turns)

    private fun assertFailure(code: String, events: List<LamiEngineEvent>) {
        val event = events.single()
        assertTrue("Expected $code failure, received $event", event is LamiEngineEvent.Failure)
        assertEquals(code, (event as LamiEngineEvent.Failure).code)
    }

    private class Gate {
        private val entered = CompletableDeferred<Unit>()
        private val released = CountDownLatch(1)

        fun pause() {
            entered.complete(Unit)
            check(released.await(10, TimeUnit.SECONDS)) { "Timed out waiting for race-test gate" }
        }

        suspend fun awaitEntry() = withTimeout(5_000) { entered.await() }

        fun open() = released.countDown()
    }

    private class PausingTurns(private val turns: List<LamiChatTurn>) : List<LamiChatTurn> by turns {
        @Volatile var gate: Gate? = null

        override fun iterator(): Iterator<LamiChatTurn> {
            gate?.pause()
            return turns.iterator()
        }
    }

    private class RecordingContext(
        base: Context,
        private val engines: List<RecordingEngine>,
        private val bindGate: Gate? = null,
    ) : ContextWrapper(base) {
        val connections = CopyOnWriteArrayList<ServiceConnection>()
        val unbound = CopyOnWriteArrayList<ServiceConnection>()

        override fun getApplicationContext(): Context = this

        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            val engine = engines[connections.size]
            connections += conn
            conn.onServiceConnected(service.component, engine)
            bindGate?.pause()
            return true
        }

        override fun unbindService(conn: ServiceConnection) {
            unbound += conn
        }
    }

    private class RecordingEngine(
        aliveGate: Gate? = null,
        private val startGate: Gate? = null,
        private val completeImmediately: Boolean = false,
        private val failAfterStart: Boolean = false,
    ) : IGenieXEngine.Stub() {
        val calls = CopyOnWriteArrayList<String>()
        private val started = CompletableDeferred<Unit>()
        @Volatile var aliveGate = aliveGate
        @Volatile var runningRequest: Int? = null
            private set
        @Volatile private var callback: IGenieXCallback? = null

        override fun getProtocolVersion() = LamiInferenceRequest.PROTOCOL_VERSION
        override fun isModelReady() = true
        override fun releaseEngine() = Unit
        override fun isBinderAlive(): Boolean {
            aliveGate?.pause()
            return true
        }

        override fun startGeneration(
            requestId: Int,
            compute: String?,
            turnsJson: String?,
            maxTokens: Int,
            callback: IGenieXCallback?,
        ) {
            startGate?.pause()
            calls += "start:$requestId"
            runningRequest = requestId
            this.callback = checkNotNull(callback)
            started.complete(Unit)
            if (completeImmediately) complete(requestId)
            if (failAfterStart) throw RemoteException("Reply lost after registration")
        }

        override fun stop(requestId: Int) {
            calls += "stop:$requestId"
            if (runningRequest == requestId) runningRequest = null
        }

        fun complete(requestId: Int) {
            runningRequest = null
            checkNotNull(callback).onComplete(requestId, "{}")
        }

        fun token(requestId: Int, text: String) = checkNotNull(callback).onToken(requestId, text)

        suspend fun awaitStart() = withTimeout(5_000) { started.await() }
    }
}
