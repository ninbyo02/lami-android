package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.camera.core.ImageProxy
import androidx.camera.core.ImmutableImageInfo
import androidx.camera.core.impl.TagBundle
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DrinkMenuInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var session: DrinkMenuSession

    @Test fun readsJapaneseMenuAndDiscardsTheSession() {
        val context = compose.activity.applicationContext
        val attachmentDirectory = context.filesDir.resolve("chat_attachments")
        val original = attachmentDirectory.list().orEmpty().toSet()
        val capture = MenuImage(sampleMenu())
        openMenu()

        compose.runOnIdle { session.readCapture(capture) }
        compose.waitUntil(20_000) { session.review != null }
        compose.runOnIdle {
            assertTrue(capture.closed)
            assertEquals(850, session.review?.items?.firstOrNull { it.name == "八海山" }?.priceYen)
        }
        compose.onNodeWithTag("drink-menu-use").performClick()
        compose.onNodeWithText("ラミィのおすすめ").assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(session.items.any { it.brandName == "黒霧島" })
            assertNull(session.review)
        }

        compose.activityRule.scenario.recreate()
        compose.activityRule.scenario.onActivity { activity -> activity.setContent { MenuHost() } }
        compose.onNodeWithText("ラミィのおすすめ").assertIsDisplayed()
        compose.onNodeWithTag("drink-menu-finish").performClick()
        compose.runOnIdle {
            assertFalse(session.active)
            assertTrue(session.items.isEmpty())
            assertNull(session.review)
            assertNull(session.lookup)
            assertEquals(original, attachmentDirectory.list().orEmpty().toSet())
        }

        compose.onNodeWithText("メニューを開く").performClick()
        compose.onNodeWithTag("drink-menu-start-camera").assertIsDisplayed()
    }

    @Test fun opensCameraAndPassesACaptureToReview() {
        val context = compose.activity
        assumeTrue(context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA))
        assumeTrue(
            "Run the camera check with camera permission granted on the test device",
            context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
        openMenu()
        compose.onNodeWithTag("drink-menu-start-camera").performClick()
        val shutter = compose.onNodeWithTag("drink-menu-shutter")
        compose.waitUntil(20_000) { runCatching { shutter.assertIsEnabled() }.isSuccess }
        compose.onNodeWithContentDescription("メニューに戻る").assertIsDisplayed()
        val shutterBounds = shutter.assertIsDisplayed().getUnclippedBoundsInRoot()
        val previewBounds = compose.onNodeWithTag("drink-menu-preview").getUnclippedBoundsInRoot()
        val dialogBounds = compose.onNodeWithTag("drink-menu-session").getUnclippedBoundsInRoot()
        assertTrue("Keep the shutter below the preview", shutterBounds.top >= previewBounds.bottom)
        assertTrue("Reserve space below the shutter", dialogBounds.bottom - shutterBounds.bottom >= 14.dp)
        assertTrue("Keep the shutter easy to tap", shutterBounds.bottom - shutterBounds.top >= 54.dp)
        shutter.performTouchInput { click() }
        compose.waitUntil(20_000) { session.review != null }
        compose.onNodeWithText("読み取った候補を確認").assertIsDisplayed()
        compose.onNodeWithTag("drink-menu-finish").performClick()
        compose.runOnIdle { assertNull(session.review) }
    }

    private fun openMenu() {
        compose.setContent { MenuHost() }
        compose.onNodeWithText("メニューを開く").performClick()
    }

    @Composable
    private fun MenuHost() {
        session = viewModel()
        MaterialTheme {
            Button(onClick = session::open) { Text("メニューを開く") }
            if (session.active) DrinkMenuDialog(session)
        }
    }

    private fun sampleMenu(): Bitmap {
        val image = Bitmap.createBitmap(1280, 820, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 72f
            textLocale = Locale.JAPAN
        }
        listOf("日本酒", "八海山 850円", "焼酎", "黒霧島 550円", "ビール", "生ビール 580円").forEachIndexed { index, line ->
            canvas.drawText(line, 70f, 100f + 125f * index, paint)
        }
        return image
    }

    @SuppressLint("RestrictedApi")
    private class MenuImage(private val bitmap: Bitmap) : ImageProxy {
        var closed = false
            private set

        override fun getImageInfo() = ImmutableImageInfo.create(TagBundle.emptyBundle(), 0, 0, Matrix(), 0)
        override fun getCropRect() = Rect(0, 0, bitmap.width, bitmap.height)
        override fun setCropRect(rect: Rect?) = Unit
        override fun getFormat() = ImageFormat.JPEG
        override fun getHeight() = bitmap.height
        override fun getWidth() = bitmap.width
        override fun getPlanes() = emptyArray<ImageProxy.PlaneProxy>()
        override fun getImage() = null
        override fun toBitmap() = bitmap
        override fun close() { closed = true }
    }
}
