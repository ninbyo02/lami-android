package io.github.ninbyo02.lami.ui.screens.home

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalResearchDialogInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun researchRequiresAnExplicitStartAndDisclosesSearchDestinations() {
        val modelAvailable = mutableStateOf(false)
        val dismissed = mutableStateOf(false)
        val modelCreations = AtomicInteger()

        compose.setContent {
            MaterialTheme {
                if (!dismissed.value) {
                    LocalResearchDialog(
                        initialTopic = "検証用の調査",
                        modelAvailable = modelAvailable.value,
                        canStart = { true },
                        newModel = {
                            modelCreations.incrementAndGet()
                            error("Research must wait for the start action")
                        },
                        onDismiss = { dismissed.value = true },
                    )
                }
            }
        }

        compose.onNodeWithText("端末のモデルで調査します。検索語は DuckDuckGo と Crossref に送信されます。")
            .assertIsDisplayed()
        compose.onNodeWithTag("local-research-start").assertIsNotEnabled()
        compose.runOnIdle { modelAvailable.value = true }
        compose.onNodeWithTag("local-research-start").assertIsEnabled()
        assertEquals(0, modelCreations.get())

        compose.onNodeWithText("閉じる").performClick()
        compose.onNodeWithTag("local-research-start").assertDoesNotExist()
        assertEquals(0, modelCreations.get())
    }
}
