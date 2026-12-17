package io.github.ninbyo02.lami.ui.screens.settings

import android.graphics.Bitmap
import android.view.Choreographer
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Renders only the credential-free shared control choice; never opens a network or IR port. */
@RunWith(AndroidJUnit4::class)
class AcControlRouteOptionsInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun halfDegreeChoiceIsVisibleAndReversible() {
        val selected = mutableStateOf(false)
        compose.setContent {
            MaterialTheme { Surface { Column(Modifier.padding(20.dp)) {
                AcControlRouteOptions(selected.value, true) { selected.value = it }
            } } }
        }
        compose.onNodeWithText("Nature Homeに登録した操作").assertIsDisplayed()
        capture("ac-control-route-cloud.png")
        compose.onNodeWithTag("nature-ac-control-route-change").performClick()
        compose.onNodeWithText("0.5℃刻み（互換操作）").assertIsDisplayed()
        compose.onNodeWithText("温度と風量をまとめて変えるときに、連携したNature Homeの操作を使えます。", substring = true).assertIsDisplayed()
        compose.onNodeWithText("0.5℃刻みの設定は互換操作で送り", substring = true).assertIsDisplayed()
        assertTrue(selected.value)
        capture("ac-control-route-half-degree.png")
        compose.onNodeWithTag("nature-ac-control-route-change").performClick()
        assertFalse(selected.value)
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val frames = CountDownLatch(1)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            Choreographer.getInstance().postFrameCallback {
                Choreographer.getInstance().postFrameCallback { frames.countDown() }
            }
        }
        assertTrue(frames.await(3, TimeUnit.SECONDS))
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, name).outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
