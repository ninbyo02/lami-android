package io.github.ninbyo02.lami.asr.platform.sva

import android.app.UiAutomation
import android.content.ComponentName
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.asr.foundation.wake.DEFAULT_WAKE_WORD
import io.github.ninbyo02.lami.asr.foundation.wake.JapaneseWakeWord
import io.github.ninbyo02.lami.assistant.LamiVoiceInteractionService
import io.github.ninbyo02.lami.assistant.SvaWakeDiagnostics
import io.github.ninbyo02.lami.assistant.WakeWordBackend
import io.github.ninbyo02.lami.assistant.WakeWordStandby
import io.github.ninbyo02.lami.assistant.WakeWordStandbyStatus
import io.github.ninbyo02.lami.sva.adb.LocalAdb
import io.github.ninbyo02.lami.sva.adb.LocalAdbDiscovery
import io.github.ninbyo02.lami.ui.screens.settings.LiveConversationMicPreference
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the regular assistant, local TLS ADB and shell Binder on a dedicated AVD. */
@RunWith(AndroidJUnit4::class)
class SvaEmulatorStandbyTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val packageName = context.packageName
    private val preferences = SettingsPreferences(context)
    private val phrase = JapaneseWakeWord.compile(DEFAULT_WAKE_WORD)
    private lateinit var baseline: SvaWakeDiagnostics

    @Test(timeout = 240_000)
    fun connectsAutomaticallyWhenWirelessDebuggingBecomesAvailable() = runBlocking {
        withSimulation(captures = 0, wirelessInitiallyEnabled = false) {
            awaitCpu()
            assertEquals("A disabled wireless debugger must not start a new shell", null, shellPid())
            Log.i(TAG, "CPU standby while wireless debugging is disabled")
            setWirelessDebugging(true)
            awaitDsp()
            Log.i(TAG, "Automatic connection reached simulated DSP on shell PID ${shellPid()}")
        }
    }

    @Test(timeout = 300_000)
    fun reconnectsAfterShellDeathAndWirelessPortChanges() = runBlocking {
        withSimulation(captures = 0) {
            val originalPid = awaitDsp()
            val originalPort = discoveredPort()
            // Kill the actual UID 2000 process, not an in-process mock Binder.
            shell("kill $originalPid")
            await("Old shell process exits") { shellPid() != originalPid }
            val restartedPid = awaitDsp()
            assertNotEquals(originalPid, restartedPid)
            Log.i(TAG, "Recovered from Binder death: $originalPid -> $restartedPid")

            setWirelessDebugging(false)
            await("The old wireless debugging TCP listener is closed") { !portAcceptsConnections(originalPort) }
            shell("kill $restartedPid")
            awaitCpu()
            assertTrue(LocalAdb.paired(context))
            setWirelessDebugging(true)
            val newPort = discoveredPort()
            assertNotEquals("The AVD must exercise a changed TLS connection port", originalPort, newPort)
            val recoveredPid = awaitDsp()
            assertNotEquals(restartedPid, recoveredPid)
            Log.i(TAG, "Recovered after wireless restart: port $originalPort -> $newPort, shell PID $recoveredPid")
        }
    }

    @Test(timeout = 300_000)
    fun stopsAutomaticAttemptsWithoutWifiAndRestartsOnReconnect() = runBlocking {
        withSimulation(captures = 0) {
            val originalPid = awaitDsp()
            val attempts = automaticStartAttempts()
            try {
                shell("svc wifi disable")
                await("Wi-Fi is off") {
                    shell("cmd wifi status").lineSequence().firstOrNull() == "Wifi is disabled"
                }
                if (shellPid() == originalPid) shell("kill $originalPid")
                awaitCpu()
                // Cover a complete retry interval with no Wi-Fi network.
                delay(32_000)
                assertEquals("There must be no local ADB attempts without Wi-Fi", attempts, automaticStartAttempts())
                assertTrue(isCpuListening())

                restoreWifi()
                await("Wi-Fi recovery starts local ADB", 10_000) { automaticStartAttempts() > attempts }
                setWirelessDebugging(true)
                assertNotEquals(originalPid, awaitDsp())
                Log.i(TAG, "Wi-Fi loss suspended local ADB retries, and reconnect restored DSP standby")
            } finally {
                withContext(NonCancellable) { restoreWifi() }
            }
        }
    }

    @Test(timeout = 210_000)
    fun reusesModelAfterRejectedCaptureAndResumesAfterPause() = runBlocking {
        withSimulation(captures = 1) {
            val pid = awaitDsp()
            await("Silent DSP capture is rejected and the loaded model is rearmed") {
                val now = WakeWordStandby.svaDiagnostics
                now.captures > baseline.captures && now.modelReuses > baseline.modelReuses && isDspListening()
            }
            assertEquals(pid, shellPid())
            assertEquals(baseline.confirmations, WakeWordStandby.svaDiagnostics.confirmations)

            val power = context.getSystemService(PowerManager::class.java)
            shell("input keyevent 223")
            await("Screen turns off") { !power.isInteractive }
            awaitDsp()
            assertWakeLockReleased()
            shell("input keyevent 224")

            val loads = WakeWordStandby.svaDiagnostics.modelLoads
            WakeWordStandby.withInteractiveMicrophone {
                await("Assistant pauses DSP for an interactive microphone owner") {
                    WakeWordStandby.status.value == WakeWordStandbyStatus.PAUSED &&
                        WakeWordStandby.backend.value.backend == WakeWordBackend.INACTIVE
                }
            }
            await("DSP standby reloads after the microphone is released") {
                WakeWordStandby.svaDiagnostics.modelLoads > loads && isDspListening()
            }
            assertEquals(pid, shellPid())
            preferences.disableWakeWord()
            await("Disabling wake standby releases the model") {
                WakeWordStandby.status.value == WakeWordStandbyStatus.OFF &&
                    WakeWordStandby.backend.value.backend == WakeWordBackend.INACTIVE
            }
            preferences.setWakeWordConfiguration(phrase.phrase, phrase.reading, true)
            assertEquals(pid, awaitDsp())
            Log.i(TAG, "Simulated capture, model reuse, screen-off standby, pause/resume and off/on passed")
        }
    }

    @Test(timeout = 360_000)
    fun repeatedRejectedCandidatesFallBackToCpuAndRecoverWhenQuiet() = runBlocking {
        withSimulation(captures = 5) {
            await("Repeated simulated DSP candidates cause fallback", 90_000) {
                WakeWordStandby.svaDiagnostics.fallbacks > baseline.fallbacks
            }
            val fallbackObserved = SystemClock.elapsedRealtime()
            val before = WakeWordStandby.svaDiagnostics
            assertTrue("Five simulated captures must reach the verifier", before.captures - baseline.captures >= 5)
            assertEquals(baseline.confirmations, before.confirmations)
            awaitCpu()
            await("The recovery cooldown expires and quiet CPU audio allows DSP again", 150_000) {
                isDspListening() && WakeWordStandby.svaDiagnostics.modelLoads > before.modelLoads
            }
            val elapsed = SystemClock.elapsedRealtime() - fallbackObserved
            assertTrue("Recovery happened before the cooldown: $elapsed ms", elapsed >= 119_000)
            assertTrue(WakeWordStandby.svaDiagnostics.fallbacks > baseline.fallbacks)
            Log.i(TAG, "CPU fallback and DSP recovery passed in $elapsed ms")
        }
    }

    private suspend fun withSimulation(
        captures: Int,
        wirelessInitiallyEnabled: Boolean = true,
        block: suspend () -> Unit,
    ) {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("svaEmulatorAudit") == "true")
        assertTrue("Use the dedicated -Plami.emulatorDspTest=true APK", SvaDspSimulation.enabled())
        assertEquals("1", shell("getprop ro.kernel.qemu"))
        assertTrue("Shizuku must be absent", shell("pm list packages --user 0 moe.shizuku.privileged.api").isBlank())
        val oldWireless = shell("settings get global adb_wifi_enabled") == "1"
        val oldAssistant = shell("settings get secure assistant")
        val oldService = shell("settings get secure voice_interaction_service")
        val oldRole = shell("cmd role get-role-holders --user 0 android.app.role.ASSISTANT")
        val power = context.getSystemService(PowerManager::class.java)
        val wasInteractive = power.isInteractive
        try {
            preferences.disableWakeWord()
            setWirelessDebugging(true)
            if (!LocalAdb.paired(context)) {
                val port = requireNotNull(arguments.getString("svaPairingPort")?.toIntOrNull()) {
                    "Open the AVD's wireless debugging pairing dialog and supply svaPairingPort and svaPairingCode"
                }
                val code = requireNotNull(arguments.getString("svaPairingCode"))
                LocalAdb.pair(context, port, code)
            }
            assertTrue(LocalAdb.paired(context))
            SvaLocalShell.binder()?.let(SvaLocalShell::discard)
            await("No residual local shell") { shellPid() == null }
            setWirelessDebugging(wirelessInitiallyEnabled)

            // AVD only: seed an explicitly simulated model and use the actual
            // assistant service, microphone arbiter and standby listener.
            SvaWakeWordStore.clearEnrollment(context)
            SvaWakeModel(SvaDspSimulation.modelForTest(captures), 100, SvaLanguageSource.LAMI).use {
                SvaWakeWordStore.save(context, phrase, it)
            }
            SvaWakeWordStore.setReuseLoadedModel(context, true)
            SvaWakeWordStore.setEnabled(context, true)
            preferences.setLiveConversationMicPreference(LiveConversationMicPreference.PHONE)
            shell("pm grant $packageName android.permission.RECORD_AUDIO")
            val component = ComponentName(context, LamiVoiceInteractionService::class.java).flattenToShortString()
            // Instrumentation may terminate the prior process while Android
            // retains its service binding. Reselect the same test assistant.
            shell("cmd role remove-role-holder --user 0 android.app.role.ASSISTANT $packageName")
            shell("settings delete secure voice_interaction_service")
            await("Previous voice interaction service disconnects") {
                !shell("dumpsys voiceinteraction").contains("mComponent=$component")
            }
            shell("cmd role add-role-holder --user 0 android.app.role.ASSISTANT $packageName")
            shell("settings put secure assistant $component")
            shell("settings put secure voice_interaction_service $component")
            await("LAMI becomes the selected voice interaction service") {
                val dump = shell("dumpsys voiceinteraction")
                LamiVoiceInteractionService.isSelected(context) && dump.contains("mComponent=$component") &&
                    Regex("mBound=true mService=(?!null)\\S+").containsMatchIn(dump)
            }
            baseline = WakeWordStandby.svaDiagnostics
            preferences.setWakeWordConfiguration(phrase.phrase, phrase.reading, true)
            block()
        } finally {
            withContext(NonCancellable) {
                preferences.disableWakeWord()
                withTimeoutOrNull(10_000) {
                    while (WakeWordStandby.status.value != WakeWordStandbyStatus.OFF) delay(100)
                }
                SvaLocalShell.binder()?.let(SvaLocalShell::discard)
                SvaWakeWordStore.clearEnrollment(context)
                if (oldRole.isBlank()) {
                    shell("cmd role remove-role-holder --user 0 android.app.role.ASSISTANT $packageName")
                } else if (oldRole != packageName) {
                    shell("cmd role add-role-holder --user 0 android.app.role.ASSISTANT $oldRole")
                }
                restoreSecure("assistant", oldAssistant)
                restoreSecure("voice_interaction_service", oldService)
                setWirelessDebugging(oldWireless)
                shell("input keyevent ${if (wasInteractive) 224 else 223}")
            }
        }
    }

    private suspend fun setWirelessDebugging(enabled: Boolean) {
        val expected = if (enabled) "1" else "0"
        if (shell("settings get global adb_wifi_enabled") != expected) {
            shell("settings put global adb_wifi_enabled $expected")
        }
        await("Wireless debugging becomes ${if (enabled) "enabled" else "disabled"}", 15_000) {
            shell("settings get global adb_wifi_enabled") == expected
        }
        delay(1000) // The TLS listener and mDNS announcement change asynchronously.
    }

    private fun automaticStartAttempts(): Int =
        shell("logcat -d --pid=${Process.myPid()} -s LamiSva:D").lineSequence()
            .count { it.endsWith("local_shell_auto_start") }

    private suspend fun restoreWifi() {
        shell("svc wifi enable")
        await("Wi-Fi has an IPv4 address") { shell("ip -o -4 addr show wlan0").contains(" inet ") }
    }

    private suspend fun discoveredPort(): Int = requireNotNull(withTimeoutOrNull(15_000) {
        LocalAdbDiscovery.ports(context, LocalAdbDiscovery.Service.CONNECTION).first { it > 0 }
    }) { "The AVD did not advertise its own wireless debugging connection port" }

    private fun portAcceptsConnections(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 300) }
        true
    } catch (_: IOException) { false }

    private suspend fun awaitCpu() = await("CPU listens while DSP is unavailable", 90_000) { isCpuListening() }

    private fun isCpuListening(): Boolean = WakeWordStandby.status.value == WakeWordStandbyStatus.LISTENING &&
        WakeWordStandby.backend.value.backend == WakeWordBackend.CPU && WakeWordStandby.backend.value.fallback

    private fun isDspListening(): Boolean = WakeWordStandby.status.value == WakeWordStandbyStatus.LISTENING &&
        WakeWordStandby.backend.value.backend == WakeWordBackend.SIMULATED_DSP

    private suspend fun awaitDsp(): Int {
        await("The real local Binder arms the simulated DSP", 100_000) {
            isDspListening() && SvaLocalShell.binder() != null && shellPid() != null
        }
        assertWakeLockReleased()
        return requireNotNull(shellPid())
    }

    private suspend fun assertWakeLockReleased() {
        await("DSP standby releases the application's partial WakeLock", 5_000) {
            val dump = shell("dumpsys power")
            check("Wake Locks:" in dump && "Suspend Blockers:" in dump)
            val activeLocks = dump.substringAfter("Wake Locks:").substringBefore("Suspend Blockers:")
            !activeLocks.contains("$packageName:WakeWord")
        }
    }

    private fun shellPid(): Int? = shell("ps -A -o UID,PID,NAME").lineSequence().mapNotNull { line ->
        val columns = line.trim().split(Regex("\\s+"))
        if (columns.size == 3 && columns[0] == "2000" && columns[2] == "$packageName:sva_local_shell") {
            columns[1].toIntOrNull()
        } else null
    }.singleOrNull()

    private suspend fun await(description: String, timeout: Long = 30_000, condition: () -> Boolean) {
        val success = withTimeoutOrNull(timeout) {
            while (!condition()) delay(150)
            true
        }
        assertNotNull("$description; status=${WakeWordStandby.status.value}, backend=${WakeWordStandby.backend.value}, " +
            "shell=${shellPid()}, binder=${SvaLocalShell.binder() != null}, diagnostics=${WakeWordStandby.svaDiagnostics}", success)
    }

    private fun restoreSecure(key: String, value: String) {
        if (value == "null" || value.isBlank()) shell("settings delete secure $key")
        else shell("settings put secure $key $value")
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_USE_ACCESSIBILITY).executeShellCommand(command),
    ).bufferedReader().use { it.readText().trim() }

    private companion object {
        const val TAG = "LamiDspEmulatorTest"
    }
}
