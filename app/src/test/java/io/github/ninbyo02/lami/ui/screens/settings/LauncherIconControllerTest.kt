package io.github.ninbyo02.lami.ui.screens.settings

import android.content.pm.PackageManager
import io.github.ninbyo02.lami.branding.LauncherIcon
import io.github.ninbyo02.lami.branding.LauncherIconBackend
import io.github.ninbyo02.lami.branding.LauncherIconController
import io.github.ninbyo02.lami.branding.LauncherIconState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherIconControllerTest {
    private class Backend(var value: LauncherIconState) : LauncherIconBackend {
        var updates = 0
        override fun state() = value
        override fun setExclusive(icon: LauncherIcon) {
            updates++
            value = LauncherIconState(icon == LauncherIcon.OFFICIAL, icon == LauncherIcon.ORIGIN)
        }
    }

    @Test fun defaultsAreOfficialOnly() {
        assertTrue(LauncherIcon.OFFICIAL.isEnabled(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT))
        assertFalse(LauncherIcon.ORIGIN.isEnabled(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT))
        for (icon in LauncherIcon.entries) {
            assertTrue(icon.isEnabled(PackageManager.COMPONENT_ENABLED_STATE_ENABLED))
            assertFalse(icon.isEnabled(PackageManager.COMPONENT_ENABLED_STATE_DISABLED))
            assertFalse(icon.isEnabled(PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER))
            assertFalse(icon.isEnabled(PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED))
        }
    }

    @Test fun switchesBothDirectionsAndReadsPersistentState() {
        val backend = Backend(LauncherIconState(true, false))
        val controller = LauncherIconController(backend)
        assertEquals(LauncherIcon.OFFICIAL, controller.selected())
        assertEquals(LauncherIcon.ORIGIN, controller.select(LauncherIcon.ORIGIN))
        assertEquals(LauncherIconState(false, true), backend.state())
        assertEquals(LauncherIcon.ORIGIN, LauncherIconController(backend).selected())
        assertEquals(LauncherIcon.OFFICIAL, controller.select(LauncherIcon.OFFICIAL))
        assertEquals(LauncherIconState(true, false), backend.state())
        assertEquals(2, backend.updates)
    }

    @Test fun syncsNotificationsOnlyAfterSelectionIsVerified() {
        val backend = Backend(LauncherIconState(true, false))
        val applied = mutableListOf<LauncherIcon>()
        val controller = LauncherIconController(backend) { icon ->
            assertEquals(icon, backend.state().selected)
            applied.add(icon)
        }
        controller.select(LauncherIcon.ORIGIN)
        controller.select(LauncherIcon.ORIGIN) // a retry can refresh notifications without changing aliases
        controller.select(LauncherIcon.OFFICIAL)
        assertEquals(listOf(LauncherIcon.ORIGIN, LauncherIcon.ORIGIN, LauncherIcon.OFFICIAL), applied)
        assertEquals(2, backend.updates)
    }

    @Test fun noOpDoesNotTouchLauncherState() {
        val backend = Backend(LauncherIconState(true, false))
        assertEquals(LauncherIcon.OFFICIAL, LauncherIconController(backend).select(LauncherIcon.OFFICIAL))
        assertEquals(0, backend.updates)
    }

    @Test fun recoversAnomalousComponentStates() {
        for (state in listOf(LauncherIconState(false, false), LauncherIconState(true, true))) {
            for (icon in LauncherIcon.entries) {
                val backend = Backend(state)
                val controller = LauncherIconController(backend)
                assertNull(controller.selected())
                assertEquals(icon, controller.select(icon))
                assertEquals(1, backend.updates)
            }
        }
    }

    @Test(expected = IllegalStateException::class)
    fun refusesToReportSuccessIfSystemDidNotApplyChange() {
        val controller = LauncherIconController(object : LauncherIconBackend {
            override fun state() = LauncherIconState(true, false)
            override fun setExclusive(icon: LauncherIcon) = Unit
        })
        controller.select(LauncherIcon.ORIGIN)
    }
}
