package io.github.ninbyo02.lami.assistant

import android.util.AtomicFile
import java.io.Closeable
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow

@Implements(AtomicFile::class)
class BlockingButtonDiagnosticWriteShadow {
    @RealObject
    private lateinit var file: AtomicFile

    @Implementation
    protected fun startWrite(): FileOutputStream {
        activeWrite?.takeIf { it.fileName == file.baseFile.name }?.blockFirstWrite()
        return Shadow.directlyOn(file, AtomicFile::class.java, "startWrite")
    }

    class BlockedWrite(internal val fileName: String) : Closeable {
        private val first = AtomicBoolean(true)
        private val started = CountDownLatch(1)
        private val resume = CountDownLatch(1)
        private val finished = CountDownLatch(1)

        internal fun blockFirstWrite() {
            if (!first.getAndSet(false)) return
            started.countDown()
            try {
                check(resume.await(15, TimeUnit.SECONDS)) { "Test did not release the writer" }
            } finally {
                finished.countDown()
            }
            throw IOException("Injected diagnostic write failure")
        }

        fun awaitStart() {
            assertTrue("Diagnostic write did not start", started.await(5, TimeUnit.SECONDS))
            assertBlocked()
        }

        fun assertBlocked() {
            assertEquals("Diagnostic write finished before the input operation", 1L, finished.count)
        }

        override fun close() {
            activeWrite = null
            resume.countDown()
        }
    }

    companion object {
        @Volatile
        private var activeWrite: BlockedWrite? = null

        fun block(fileName: String): BlockedWrite = BlockedWrite(fileName).also { activeWrite = it }
    }
}
