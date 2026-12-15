package io.github.ninbyo02.lami.ui.screens.settings

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.ninbyo02.lami.models.PublicModelBundle
import io.github.ninbyo02.lami.models.PublicModelImportProgress
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class PublicModelImportSettingsSectionInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun selectedBundleIsUsedForBothFolderAndZipActions() {
        var state by mutableStateOf(readyState())
        val choices = mutableListOf<Pair<String, PublicModelBundle>>()
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    PublicModelImportSettingsContent(
                        state, { state = state.copy(selected = it) },
                        onChooseFolder = { choices += "folder" to state.selected },
                        onChooseZip = { choices += "zip" to state.selected },
                        onCancel = {}, onRefresh = {},
                    )
                }
            }
        }
        compose.onNodeWithTag("public-model-import-option-${PublicModelBundle.LIGHT5.id}")
            .performScrollTo().assertIsSelected()
        compose.onNodeWithTag("public-model-import-folder").performScrollTo().performClick()
        compose.onNodeWithTag("public-model-import-option-${PublicModelBundle.LIGHT5_NPU.id}")
            .performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithTag("public-model-import-zip").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf("folder" to PublicModelBundle.LIGHT5, "zip" to PublicModelBundle.LIGHT5_NPU), choices)
        }
    }

    @Test
    fun savedStateAndDeviceAvailabilityAreSeparateAndSavingRemainsPossible() {
        val reason = "この端末ではGPU版を利用できません。"
        var folderChoices = 0
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    PublicModelImportSettingsContent(
                        PublicModelImportUiState(
                            options = listOf(PublicModelImportOption(PublicModelBundle.LIGHT5_GPU, installed = true, blockedReason = reason)),
                            selected = PublicModelBundle.LIGHT5_GPU,
                            checking = false,
                        ), {}, { folderChoices++ }, {}, {}, {},
                    )
                }
            }
        }
        compose.onNodeWithTag("public-model-import-status-${PublicModelBundle.LIGHT5_GPU.id}", useUnmergedTree = true)
            .assertTextEquals("取り込み済み")
        compose.onNodeWithTag("public-model-import-unavailable-${PublicModelBundle.LIGHT5_GPU.id}", useUnmergedTree = true)
            .assertTextEquals(reason)
        compose.onNodeWithTag("public-model-import-folder").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithTag("public-model-import-zip").assertIsEnabled()
        compose.runOnIdle { assertEquals(1, folderChoices) }
    }

    @Test
    fun importPreventsNewOperationsAndAllowsOneCancellation() {
        var state by mutableStateOf(readyState().copy(
            importing = true,
            progress = PublicModelImportProgress("検証中", 40, 100, "model.onnx"),
        ))
        var cancellations = 0
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    PublicModelImportSettingsContent(
                        state, {}, {}, {},
                        onCancel = { cancellations++; state = state.copy(cancelling = true) },
                        onRefresh = {},
                    )
                }
            }
        }
        compose.onNodeWithTag("public-model-import-option-${PublicModelBundle.LIGHT5.id}")
            .performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("public-model-import-refresh").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("public-model-import-folder").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("public-model-import-zip").assertIsNotEnabled()
        compose.onNodeWithTag("public-model-import-progress").performScrollTo().assertTextEquals("検証中")
        compose.onNodeWithTag("public-model-import-cancel").performScrollTo().assertIsEnabled().performClick()
            .assertIsNotEnabled()
        compose.onNodeWithTag("public-model-import-progress").assertTextEquals("取り込みを中止しています…")
        compose.runOnIdle { assertEquals(1, cancellations) }
    }

    private fun readyState() = PublicModelImportUiState(
        options = listOf(PublicModelBundle.LIGHT5, PublicModelBundle.LIGHT5_GPU, PublicModelBundle.LIGHT5_NPU)
            .map { PublicModelImportOption(it, installed = false) },
        checking = false,
    )
}
