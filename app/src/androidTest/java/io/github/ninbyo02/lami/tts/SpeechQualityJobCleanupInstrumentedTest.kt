package io.github.ninbyo02.lami.tts

import android.app.job.JobScheduler
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PersistableBundle
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.file.Files
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechQualityJobCleanupInstrumentedTest {
    @Test fun androidSchedulesTheNextAuditAfterAFailedCleanupWrite() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val diagnostics = context.filesDir.resolve("diagnostics").apply { mkdirs() }
        val directory = Files.createTempDirectory(diagnostics.toPath(), "speech-quality-test-cleanup-").toFile()
        val store = SpeechQualityStore(directory)
        val scheduler = context.getSystemService(JobScheduler::class.java).forNamespace(directory.name)
        val relativePath = directory.relativeTo(context.filesDir).path
        val updates = Channel<Unit>(Channel.CONFLATED)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                updates.trySend(Unit)
            }
        }
        context.registerReceiver(receiver, IntentFilter(SpeechQualityRuntime.ACTION_UPDATED), Context.RECEIVER_NOT_EXPORTED)

        fun schedule(token: String) {
            val extras = PersistableBundle().apply {
                putBoolean("manual", true)
                putBoolean("importUserReadings", true)
                putString("diagnostic", relativePath)
                putString("runToken", token)
            }
            SpeechQualityJobs.enqueueManual(context, extras, scheduler::schedule)
        }

        try {
            // An empty audit goes straight to the cleanup write.
            store.update { it.runningUntil = 100 }
            val stateFile = directory.resolve("state.json")
            val original = stateFile.readText()
            val writePath = directory.resolve("state.json.new")
            assertTrue(writePath.mkdir())

            schedule("write-failure")
            withTimeout(40_000) { updates.receive() }
            assertEquals(original, stateFile.readText())
            assertTrue(writePath.delete())

            schedule("recovery")
            withTimeout(40_000) {
                while (store.readRequired().runningUntil != 0L ||
                    scheduler.getPendingJob(SpeechQualityJobs.MANUAL) != null) {
                    delay(50)
                }
            }
        } finally {
            scheduler.cancel(SpeechQualityJobs.MANUAL)
            context.unregisterReceiver(receiver)
            updates.close()
            directory.deleteRecursively()
        }
    }
}
