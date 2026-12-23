package io.github.ninbyo02.lami.asr.platform.sva

import org.junit.Assert.assertEquals
import org.junit.Test

class SvaShellBackendTest {
    @Test
    fun runningLocalServiceWinsEvenWithAuthorizedShizuku() {
        assertEquals(SvaShellBackend.LOCAL_ADB, selectSvaShellBackend(
            localRunning = true, localPaired = true, shizukuAuthorized = true,
        ))
    }

    @Test
    fun pairedLocalServiceNeverFallsBackToShizukuWhileItRestarts() {
        assertEquals(SvaShellBackend.UNAVAILABLE, selectSvaShellBackend(
            localRunning = false, localPaired = true, shizukuAuthorized = true,
        ))
    }

    @Test
    fun unpairedExistingShizukuUserCanStillUseDsp() {
        assertEquals(SvaShellBackend.LEGACY_SHIZUKU, selectSvaShellBackend(
            localRunning = false, localPaired = false, shizukuAuthorized = true,
        ))
    }

    @Test
    fun missingAuthorizationUsesCpuStandby() {
        assertEquals(SvaShellBackend.UNAVAILABLE, selectSvaShellBackend(
            localRunning = false, localPaired = false, shizukuAuthorized = false,
        ))
    }
}
