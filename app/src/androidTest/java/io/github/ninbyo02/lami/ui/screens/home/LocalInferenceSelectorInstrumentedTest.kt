package io.github.ninbyo02.lami.ui.screens.home

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.ninbyo02.lami.geniex.GenieXDeviceCapabilities
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.resolveGenieXRoute
import io.github.ninbyo02.lami.geniex.resolveLocalChatModelPath
import io.github.ninbyo02.lami.ui.components.HeaderAvatar
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.ui.components.ModelCheckState
import io.github.ninbyo02.lami.ui.components.ModelToolCheckUi
import io.github.ninbyo02.lami.ui.components.VideoCheckUi
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import io.github.ninbyo02.lami.viewmodels.LamiState
import io.github.ninbyo02.lami.viewmodels.LamiStatus
import io.github.ninbyo02.lami.viewmodels.ModelInputCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalInferenceSelectorInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun registeredNpuGgufCanBeSelectedFromServerMode() {
        val model = GenieXModel("Nemotron-Bolt-Q4_0.gguf", "/models/nemotron.gguf", canRequestNpu = true)
        val route = resolveGenieXRoute(
            preferredBackend = PreferredBackendDryRunSetting.DEFAULT,
            explicitNpu = false,
            automaticLiteRtNpu = false,
            npu = model,
            generic = null,
            capabilities = GenieXDeviceCapabilities(cpu = true, gpu = true, npu = true),
        )
        val localPath = resolveLocalChatModelPath(
            genieXRoute = route,
            liteRtNpuSelected = false,
            npuModelPath = model.path,
            selectedModelPath = model.path,
        )
        val selections = mutableListOf<InferenceTarget>()
        showControl(InferenceTarget.SERVER, !localPath.isNullOrBlank(), selections)

        compose.onNodeWithText("ローカル").assertIsEnabled().performClick().assertIsSelected()
        compose.runOnIdle { assertEquals(listOf(InferenceTarget.LOCAL), selections) }
    }

    @Test
    fun openingControlWithoutLocalRoutePreservesSelectedTarget() {
        val selections = mutableListOf<InferenceTarget>()
        showControl(InferenceTarget.LOCAL, localInferenceAvailable = false, selections = selections)

        compose.onNodeWithText("ローカル").assertIsNotEnabled().assertIsSelected()
        compose.runOnIdle { assertTrue(selections.isEmpty()) }
    }

    @Test
    fun localVideoCapabilityStaysSupportedWhileVideoAndToolCheckStatusesChange() {
        var check by mutableStateOf(
            VideoCheckUi(onCheck = {}, audioState = ModelCheckState.IDLE, audioAvailable = true),
        )
        var toolCheck by mutableStateOf(
            ModelToolCheckUi(status = "未確認", state = ModelCheckState.IDLE, reason = null, showBadge = false, onCheck = {}),
        )
        var toolCheckClicks = 0
        val previousFailure = "サンプル動画から映像の順序を確認できませんでした"
        val audioFailure = "サンプル動画の発話を確認できませんでした"
        compose.setContent {
            MaterialTheme {
                HeaderAvatar(
                    baseUrl = "",
                    selectedModel = null,
                    lastError = null,
                    lamiStatus = LamiStatus.READY,
                    lamiState = LamiState.Idle,
                    availableModels = emptyList(),
                    onSelectModel = {},
                    onNavigateSettings = {},
                    selectedInferenceTarget = InferenceTarget.LOCAL,
                    localInferenceAvailable = true,
                    localBaseModelDisplayName = "Test model",
                    modelInputCapabilities = ModelInputCapabilities(video = true, audio = true),
                    videoCheck = check,
                    modelToolCheck = toolCheck,
                    debugOverlayEnabled = false,
                )
            }
        }
        compose.onNodeWithContentDescription("Lami コントロールを開く").performClick()
        compose.onNodeWithText("詳細").performClick()
        compose.onAllNodesWithText("対応").assertCountEquals(3)
        assertCheckStatus("動画の映像", "未確認")
        assertCheckStatus("動画の音声トラック", "未確認")
        assertCheckStatus("関数呼び出し", "未確認")
        compose.onNodeWithText("動画を確認").assertIsEnabled()
        compose.onAllNodesWithText("動画を確認").assertCountEquals(1)
        compose.onNodeWithText("関数を確認").assertIsEnabled()
        compose.onNodeWithText("確認結果").assertExists()

        compose.runOnIdle {
            check = check.copy(
                state = ModelCheckState.FAILED,
                reason = previousFailure,
                onCheck = {
                    check = check.copy(
                        state = ModelCheckState.CHECKING,
                        reason = null,
                        onCheck = null,
                        audioState = ModelCheckState.CHECKING,
                    )
                },
            )
        }
        compose.onAllNodesWithText("対応").assertCountEquals(3)
        assertCheckStatus("動画の映像", "確認できず")
        compose.onNodeWithText(previousFailure).assertExists()
        compose.onNodeWithText("動画を確認").performScrollTo().performClick()

        compose.onAllNodesWithText("対応").assertCountEquals(3)
        assertCheckStatus("動画の映像", "確認中")
        assertCheckStatus("動画の音声トラック", "確認中")
        assertCheckStatus("関数呼び出し", "未確認")
        compose.onNodeWithText(previousFailure).assertDoesNotExist()
        compose.onNodeWithText("動画を確認").assertIsNotEnabled()

        compose.runOnIdle {
            check = check.copy(
                state = ModelCheckState.VERIFIED,
                audioState = ModelCheckState.FAILED,
                audioReason = audioFailure,
            )
            toolCheck = toolCheck.copy(onCheck = {
                toolCheckClicks++
                toolCheck = toolCheck.copy(status = "利用不可", state = ModelCheckState.UNSUPPORTED, onCheck = null)
            })
        }
        compose.onAllNodesWithText("対応").assertCountEquals(3)
        assertCheckStatus("動画の映像", "動作確認済み")
        assertCheckStatus("動画の音声トラック", "確認できず")
        compose.onNodeWithText(audioFailure).assertExists()
        compose.onNodeWithText(previousFailure).assertDoesNotExist()
        compose.onNodeWithText("関数を確認").performScrollTo().performClick()
        assertCheckStatus("関数呼び出し", "利用不可")
        assertCheckStatus("動画の映像", "動作確認済み")
        assertCheckStatus("動画の音声トラック", "確認できず")
        compose.runOnIdle { assertEquals(1, toolCheckClicks) }
    }

    @Test
    fun standaloneAudioCapabilityDoesNotImplyRemoteVideoAudioSupport() {
        var videoAvailable by mutableStateOf<Boolean?>(false)
        compose.setContent {
            MaterialTheme {
                HeaderAvatar(
                    baseUrl = "",
                    selectedModel = "Test server model",
                    lastError = null,
                    lamiStatus = LamiStatus.READY,
                    lamiState = LamiState.Idle,
                    availableModels = emptyList(),
                    onSelectModel = {},
                    onNavigateSettings = {},
                    selectedInferenceTarget = InferenceTarget.SERVER,
                    modelInputCapabilities = ModelInputCapabilities(video = videoAvailable, audio = true),
                    debugOverlayEnabled = false,
                )
            }
        }
        compose.onNodeWithContentDescription("Lami コントロールを開く").performClick()
        compose.onNodeWithText("詳細").performClick()
        compose.onNodeWithText("動画の音声トラック").assertExists()
        compose.onAllNodesWithText("対応").assertCountEquals(1)
        compose.onAllNodesWithText("利用不可").assertCountEquals(2)
        compose.onNodeWithText("動画を確認").assertDoesNotExist()

        compose.runOnIdle { videoAvailable = true }
        compose.onAllNodesWithText("対応").assertCountEquals(2)
        compose.onAllNodesWithText("利用不可").assertCountEquals(0)
    }

    private fun assertCheckStatus(label: String, status: String) {
        compose.onNode(hasText(label) and hasText(status)).assertExists()
    }

    private fun showControl(
        initialTarget: InferenceTarget,
        localInferenceAvailable: Boolean,
        selections: MutableList<InferenceTarget>,
    ) {
        compose.setContent {
            var target by remember { mutableStateOf(initialTarget) }
            MaterialTheme {
                HeaderAvatar(
                    baseUrl = "",
                    selectedModel = null,
                    lastError = null,
                    lamiStatus = LamiStatus.READY,
                    lamiState = LamiState.Idle,
                    availableModels = emptyList(),
                    onSelectModel = {},
                    onNavigateSettings = {},
                    selectedInferenceTarget = target,
                    onSelectInferenceTarget = {
                        selections.add(it)
                        target = it
                    },
                    localInferenceAvailable = localInferenceAvailable,
                    debugOverlayEnabled = false,
                )
            }
        }
        compose.onNodeWithContentDescription("Lami コントロールを開く").performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("ローカル"))
    }
}
