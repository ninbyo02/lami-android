package io.github.ninbyo02.lami.ui.screens.settings

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.infrared.NatureCloudAcStopStore
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NatureCloudAcStopStoreInstrumentedTest {
    @Test fun compatibleOperationChoiceRetainsTheEncryptedLinkAndCanBeReversed() {
        val context = IsolatedBindingPreferences(InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            val store = NatureCloudAcStopStore(context)
            store.save("half-degree-ac", "46aa444d-610e-44b5-8d0d-e1fbdc1bdc51", "nature-fake-half-degree-fixture-token")
            val before = context.rawPreferences.all.toMap()
            val revision = store.load("half-degree-ac")!!.revision
            assertFalse(store.prefersCompatibleIr("half-degree-ac"))
            store.preferCompatibleIr("half-degree-ac", true)
            assertTrue(NatureCloudAcStopStore(context).prefersCompatibleIr("half-degree-ac"))
            assertEquals(revision, store.load("half-degree-ac")!!.revision)
            assertFalse(store.prefersCompatibleIr("different-ac"))
            for ((key, value) in before) assertEquals(value, context.rawPreferences.all[key])
            store.preferCompatibleIr("half-degree-ac", false)
            assertEquals(before, context.rawPreferences.all)
        } finally { context.deleteTestPreferences() }
    }

    @Test
    fun encryptsDeviceBindingsAndKeepsTheirRevisionsIndependent() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val context = IsolatedBindingPreferences(target)
        val firstDevice = "nature_ac_first_test_device"
        val secondDevice = "nature_ac_second_test_device"
        val firstToken = "nature-fake-first-token-only-for-instrumentation"
        val secondToken = "nature-fake-second-token-only-for-instrumentation"
        val replacementToken = "nature-fake-replacement-token-only-for-instrumentation"
        val firstAppliance = "46aa444d-610e-44b5-8d0d-e1fbdc1bdc51"
        val secondAppliance = "5442a282-8dba-41b6-b980-9d08321b981e"
        val replacementAppliance = "996773c6-9648-41d9-81a7-498f3b5784d1"
        try {
            val store = NatureCloudAcStopStore(context)
            assertNull(store.load(firstDevice))
            assertNull(store.load(secondDevice))
            store.save(firstDevice, firstAppliance, firstToken)
            store.save(secondDevice, secondAppliance, secondToken)

            val reopened = NatureCloudAcStopStore(context)
            val first = requireNotNull(reopened.load(firstDevice))
            val second = requireNotNull(reopened.load(secondDevice))
            assertEquals(firstAppliance, first.applianceId)
            assertEquals(secondAppliance, second.applianceId)
            assertTrue("The saved first token must decrypt for the first device.", first.token == firstToken)
            assertTrue("The saved second token must decrypt for the second device.", second.token == secondToken)
            assertNotEquals(first.revision, second.revision)

            val originalPreferences = context.preferenceFile.readText()
            assertFalse(originalPreferences.contains(firstToken))
            assertFalse(originalPreferences.contains(secondToken))
            assertFalse(originalPreferences.contains(firstAppliance))
            assertFalse(originalPreferences.contains(secondAppliance))
            assertEquals(2, context.rawPreferences.all.size)

            store.save(firstDevice, replacementAppliance, replacementToken)
            val replacement = requireNotNull(reopened.load(firstDevice))
            assertEquals(replacementAppliance, replacement.applianceId)
            assertTrue("The replacement token must decrypt for its device.", replacement.token == replacementToken)
            assertFalse(context.preferenceFile.readText().contains(replacementToken))
            assertNotEquals(first.revision, replacement.revision)
            assertEquals(second.revision, reopened.load(secondDevice)?.revision)

            store.remove(firstDevice)
            assertNull(reopened.load(firstDevice))
            assertEquals(second.revision, reopened.load(secondDevice)?.revision)
            assertEquals(1, context.rawPreferences.all.size)
            store.remove(secondDevice)
            assertNull(reopened.load(secondDevice))
            assertTrue(context.rawPreferences.all.isEmpty())
        } finally {
            context.deleteTestPreferences()
        }
    }

    private class IsolatedBindingPreferences(base: Context) : ContextWrapper(base) {
        private val name = "nature_cloud_stop_fixture_${UUID.randomUUID()}"
        val preferenceFile = File(base.dataDir, "shared_prefs/$name.xml")
        val rawPreferences: SharedPreferences
            get() = baseContext.getSharedPreferences(name, Context.MODE_PRIVATE)

        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            check(name == NatureCloudAcStopStore.PREFERENCES_NAME)
            return rawPreferences
        }

        fun deleteTestPreferences() {
            baseContext.deleteSharedPreferences(name)
        }
    }
}
