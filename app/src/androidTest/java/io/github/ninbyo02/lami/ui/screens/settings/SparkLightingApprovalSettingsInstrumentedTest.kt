package io.github.ninbyo02.lami.ui.screens.settings

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettings
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettingsStore
import io.github.ninbyo02.lami.infrared.InfraredTransmitSource
import io.github.ninbyo02.lami.infrared.IrPlaybackMode
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.IrSignalSource
import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import io.github.ninbyo02.lami.infrared.RemoteChatPermissionMode
import io.github.ninbyo02.lami.infrared.RemoteChatPermissionStore
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.createAndroidRemoteControlApi
import io.github.ninbyo02.lami.infrared.panasonicLightingSignal
import io.github.ninbyo02.lami.ui.screens.home.SparkLightingApprovalStore
import io.github.ninbyo02.lami.ui.screens.home.SparkLightingApprovalTarget
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SparkLightingApprovalSettingsInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun approvalsAreGroupedAndADeviceCanOverrideThemWithOneSelection() {
        val context = IsolatedSettings(compose.activity)
        try {
            val light = registeredLight()
            val hall = light.copy(id = "hall", name = "廊下ライト", actions = emptyList())
            val airConditioner = IrRemoteDevice("air", "寝室のエアコン", "エアコン",
                remoteModelId = RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
            val remotes = InfraredRemoteStore(context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE))
            remotes.save(listOf(light, hall, airConditioner), expected = remotes.load())
            InfraredTransmitSettingsStore(context).save(InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, "192.0.2.1"))
            val catalog = createAndroidRemoteControlApi(context) { false }.catalog()
            assertTrue(catalog.ok)
            val device = catalog.devices.single { it.id == light.id }
            val legacy = SparkLightingApprovalStore(context)
            val targets = device.actions.map { action ->
                assertTrue(action.canSend)
                SparkLightingApprovalTarget(device.id, action.id, device.revision, device.name, checkNotNull(action.semantic.label))
            }
            targets.forEach { assertTrue(legacy.allow(it)) }
            val permissions = RemoteChatPermissionStore(context)
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalContext provides context) { SparkLightingApprovalSettingsSection() }
                }
            }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("2台の確認方法を設定").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("remote-chat-permission-light").assertDoesNotExist()
            compose.onNodeWithTag("remote-chat-permissions-entry").assertIsDisplayed().performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("3操作を許可済み").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("remote-chat-permission-light").assertIsDisplayed()
            compose.onNodeWithTag("remote-chat-permission-air").assertIsDisplayed()
            compose.onNodeWithTag("remote-chat-permission-hall").assertDoesNotExist()
            compose.onNodeWithText("消灯 / CH1・Nature Remo").assertDoesNotExist()
            assertNull(permissions.mode(device.id, device.revision))

            compose.onNodeWithTag("remote-chat-permission-light").performClick()
            compose.onNodeWithText("チャット操作オフ").performClick()
            compose.waitUntil(5_000) { permissions.mode(device.id, device.revision) == RemoteChatPermissionMode.OFF }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("チャット操作オフ").fetchSemanticsNodes().size == 1 &&
                    compose.onAllNodesWithText("3操作を許可済み").fetchSemanticsNodes().isEmpty()
            }
            assertTrue(targets.all(legacy::isAllowed))
            assertNull(permissions.mode("hall", catalog.devices.single { it.id == "hall" }.revision))

            compose.onNodeWithTag("remote-chat-permission-light").performClick()
            remotes.save(listOf(light.copy(name = "新しい書斎ライト"), hall, airConditioner),
                expected = listOf(light, hall, airConditioner))
            compose.onNodeWithText("そのまま操作").performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("機器の登録内容か送信先が変わりました。設定し直してください。").fetchSemanticsNodes().isNotEmpty()
            }
            val updated = createAndroidRemoteControlApi(context) { false }.catalog().devices.single { it.id == light.id }
            assertEquals(RemoteChatPermissionMode.OFF, permissions.mode(device.id, updated.revision))
        } finally {
            context.deleteOwnedSettings()
        }
    }

    private fun registeredLight(): IrRemoteDevice {
        val actions = listOf(PanasonicLightingOperation.FULL_ON, PanasonicLightingOperation.OFF, PanasonicLightingOperation.PREFERRED_ON)
            .map { operation ->
                IrRemoteAction(operation.name, operation.label, panasonicLightingSignal(operation, 1, 38),
                    IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
            }
        return IrRemoteDevice("light", "書斎ライト", "照明", actions, RemoteModel.PANASONIC_HK9488.id)
    }

    private class IsolatedSettings(base: Context) : ContextWrapper(base) {
        private val prefix = "remote-chat-permission-${UUID.randomUUID()}"
        private val preferenceNames = mutableSetOf<String>()
        private val directory = File(base.cacheDir, prefix).also { check(it.mkdir()) }

        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = directory
        override fun getNoBackupFilesDir(): File = directory

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val isolated = "${prefix}_$name"
            synchronized(preferenceNames) { preferenceNames.add(isolated) }
            return baseContext.getSharedPreferences(isolated, mode)
        }

        fun deleteOwnedSettings() {
            synchronized(preferenceNames) { preferenceNames.toList() }.forEach { baseContext.deleteSharedPreferences(it) }
            directory.deleteRecursively()
        }
    }
}
