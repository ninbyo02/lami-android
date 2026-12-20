package io.github.ninbyo02.lami.ui.screens.settings

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettings
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettingsStore
import io.github.ninbyo02.lami.infrared.InfraredTransmitSource
import io.github.ninbyo02.lami.infrared.IrPlaybackMode
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.IrSignalSource
import io.github.ninbyo02.lami.infrared.NatureCloudAcStopStore
import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.SonyTvOperation
import io.github.ninbyo02.lami.infrared.panasonicLightingSignal
import io.github.ninbyo02.lami.infrared.sonyTvSignal
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NatureRemoSettingsInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun sharedEntryShowsSavedSourceAndPreservesPerDeviceConnections() {
        val context = IsolatedSettings(compose.activity)
        try {
            val savedLan = InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, "http://192.0.2.25:8080")
            val transmit = InfraredTransmitSettingsStore(context)
            transmit.save(savedLan)
            val preferences = context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
            val remotes = InfraredRemoteStore(preferences)
            val devices = registeredDevices()
            remotes.save(devices, expected = remotes.load())
            val bindings = NatureCloudAcStopStore(context)
            bindings.save("bound-ac", "46aa444d-610e-44b5-8d0d-e1fbdc1bdc51", "nature-test-credential-only")
            val bindingPreferences = context.getSharedPreferences(NatureCloudAcStopStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
            val savedBindingRecords = bindingPreferences.all.toMap()

            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalContext provides context) { NatureRemoSettingsSection() }
                }
            }
            assertFalse(exists(DASHBOARD))
            assertFalse(exists(TOKEN))
            assertSourceSummary("使用中：Nature Remo")
            compose.onNodeWithTag(ENTRY).assertTextContains("送信元・接続設定").assertIsDisplayed().performClick()
            awaitTag("infrared-remo-host")
            compose.onNodeWithTag("infrared-source-remo").performScrollTo().assertIsSelected()
            compose.onNodeWithTag("infrared-remo-host").performScrollTo()
                .assertTextContains(savedLan.remoHost, substring = true)
            assertRowStatus("nature-remo-local-device-light", "Nature Remo（LAN）")
            assertRowStatus("nature-remo-local-device-tv", "Nature Remo（LAN）")
            assertFalse(exists("nature-remo-local-device-empty"))
            assertRowStatus("nature-cloud-ac-device-bound-ac", "Nature Home・連携済み")
            assertRowStatus("nature-cloud-ac-device-new-ac", "Nature Homeに連携する")
            assertFalse(exists(TOKEN))

            compose.onNodeWithTag("nature-cloud-ac-device-bound-ac").performScrollTo().performClick()
            awaitTag(RELINK)
            assertFalse(exists(TOKEN))
            compose.onNodeWithTag(RELINK).performScrollTo().performClick()
            assertEmptyTokenPrompt()
            compose.onNodeWithTag(CLOSE_AC_EDITOR).performClick()

            compose.onNodeWithTag("nature-cloud-ac-device-new-ac").performScrollTo().performClick()
            assertEmptyTokenPrompt()
            compose.onNodeWithTag(CLOSE_AC_EDITOR).performClick()
            compose.onNodeWithTag("nature-remo-settings-close").performClick()
            assertFalse(exists(DASHBOARD))
            assertEquals(savedLan, transmit.load())
            assertEquals(savedBindingRecords, bindingPreferences.all)

            compose.onNodeWithTag(ENTRY).performClick()
            awaitEnabledTag("infrared-source-phone")
            compose.onNodeWithTag("infrared-source-phone").performScrollTo()
                .assertTextContains("スマホの赤外線").performClick()
            assertEquals(savedLan, transmit.load())
            compose.onNodeWithTag("infrared-source-save").performScrollTo().assertIsEnabled().performClick()
            compose.waitUntil(5_000) { transmit.load().source == InfraredTransmitSource.PHONE }
            compose.onNodeWithTag("nature-remo-settings-close").performClick()
            assertSourceSummary("使用中：スマホの赤外線")
            assertEquals(savedLan.copy(source = InfraredTransmitSource.PHONE), transmit.load())

            compose.onNodeWithTag(ENTRY).performClick()
            awaitEnabledTag("infrared-source-remo")
            compose.onNodeWithTag("infrared-source-remo").performScrollTo().performClick()
            awaitTag("infrared-remo-host")
            compose.onNodeWithTag("infrared-remo-host").performScrollTo()
                .assertTextContains(savedLan.remoHost, substring = true)
            compose.onNodeWithTag("infrared-source-save").performScrollTo().assertIsEnabled().performClick()
            compose.waitUntil(5_000) { transmit.load() == savedLan }
            compose.onNodeWithTag("nature-remo-settings-close").performClick()
            assertSourceSummary("使用中：Nature Remo")

            assertEquals(devices, remotes.load())
            assertEquals(savedBindingRecords, bindingPreferences.all)
        } finally {
            context.deleteOwnedSettings()
        }
    }

    private fun awaitTag(tag: String) = compose.waitUntil(5_000) { exists(tag) }

    private fun awaitEnabledTag(tag: String) = compose.waitUntil(5_000) {
        compose.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
    }

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun assertSourceSummary(summary: String) {
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag(ENTRY) and hasText(summary)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(ENTRY).assertTextContains(summary).assertIsDisplayed()
    }

    private fun assertRowStatus(rowTag: String, status: String) {
        awaitTag(rowTag)
        compose.onNodeWithTag(rowTag).performScrollTo().assertIsDisplayed()
        compose.onNode(hasText(status, substring = true) and hasAnyAncestor(hasTestTag(rowTag)), useUnmergedTree = true)
            .assertIsDisplayed()
    }

    private fun assertEmptyTokenPrompt() {
        awaitTag(TOKEN)
        val token = compose.onNodeWithTag(TOKEN).performScrollTo().assertIsDisplayed()
        assertTrue("The credential field must be blank before the user enters a token.",
            token.fetchSemanticsNode().config[SemanticsProperties.EditableText].text.isEmpty())
    }

    private fun registeredDevices(): List<IrRemoteDevice> = listOf(
        IrRemoteDevice("empty", "未分類", "その他"),
        IrRemoteDevice("light", "書斎の照明", "照明", listOf(IrRemoteAction(
            "light-off", "消灯", panasonicLightingSignal(PanasonicLightingOperation.OFF, 1, 38), IrPlaybackMode.ORIGINAL,
            signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE,
        )), RemoteModel.PANASONIC_HK9488.id),
        IrRemoteDevice("tv", "リビングのテレビ", "テレビ", listOf(IrRemoteAction(
            "volume-down", "音量ダウン", sonyTvSignal(SonyTvOperation.VOLUME_DOWN), IrPlaybackMode.ORIGINAL,
            signalSource = IrSignalSource.SONY_TV_COMPATIBLE,
        )), RemoteModel.SONY_RMF_TX400J.id),
        IrRemoteDevice("bound-ac", "リビングのエアコン", "エアコン", remoteModelId = RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id),
        IrRemoteDevice("new-ac", "寝室のエアコン", "エアコン", remoteModelId = RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id),
    )

    private class IsolatedSettings(base: Context) : ContextWrapper(base) {
        private val prefix = "nature-remo-settings-fixture-${UUID.randomUUID()}"
        private val preferenceNames = mutableSetOf<String>()

        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val isolatedName = "${prefix}_$name"
            synchronized(preferenceNames) { preferenceNames.add(isolatedName) }
            return baseContext.getSharedPreferences(isolatedName, mode)
        }

        fun deleteOwnedSettings() {
            synchronized(preferenceNames) { preferenceNames.toList() }.forEach { baseContext.deleteSharedPreferences(it) }
        }
    }

    private companion object {
        const val ENTRY = "nature-remo-settings-entry"
        const val DASHBOARD = "nature-remo-settings"
        const val TOKEN = "nature-cloud-stop-token"
        const val RELINK = "nature-cloud-ac-relink"
        const val CLOSE_AC_EDITOR = "nature-cloud-ac-close"
    }
}
