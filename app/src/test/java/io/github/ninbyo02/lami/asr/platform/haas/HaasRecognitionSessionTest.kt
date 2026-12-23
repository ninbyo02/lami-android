package io.github.ninbyo02.lami.asr.platform.haas

import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HaasRecognitionSessionTest {
    @Test fun reconnectsOnceAndDecodesTheSamePcmAfterProcessDeath() = runBlocking {
        val audio = byteArrayOf(0x34, 0x12, 0xfe.toByte(), 0xff.toByte())
        val context = TestBindingContext { binding ->
            object : IHaasRecognitionService.Stub() {
                override fun prepare() = Unit
                override fun transcribe(pcm: ByteArray): String {
                    assertArrayEquals(audio, pcm)
                    if (binding == 1) throw DeadObjectException()
                    return "現在の画面"
                }
            }
        }
        HaasRecognitionSession(context).use { session ->
            assertEquals("現在の画面", session.transcribe(shortArrayOf(0x1234, -2)))
            assertEquals(2, context.bindings)
            assertEquals(1, context.unbindings)
        }
        assertEquals(2, context.unbindings)
    }

    @Test fun repeatedProcessDeathStopsAfterOneReconnect() = runBlocking {
        val context = TestBindingContext {
            object : IHaasRecognitionService.Stub() {
                override fun prepare() { throw DeadObjectException() }
                override fun transcribe(pcm: ByteArray): String = error("not called")
            }
        }
        HaasRecognitionSession(context).use { session ->
            val failure = runCatching { session.prepare() }.exceptionOrNull()
            check(failure is java.io.IOException)
            assertEquals(2, context.bindings)
            assertEquals(2, context.unbindings)
        }
    }

    private class TestBindingContext(
        private val serviceForBinding: (Int) -> IHaasRecognitionService.Stub,
    ) : ContextWrapper(ApplicationProvider.getApplicationContext<Application>()) {
        var bindings = 0
            private set
        var unbindings = 0
            private set

        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            val binder = serviceForBinding(++bindings)
            conn.onServiceConnected(ComponentName(this, HaasRecognitionService::class.java), binder)
            return true
        }

        override fun unbindService(conn: ServiceConnection) {
            unbindings++
        }
    }
}
