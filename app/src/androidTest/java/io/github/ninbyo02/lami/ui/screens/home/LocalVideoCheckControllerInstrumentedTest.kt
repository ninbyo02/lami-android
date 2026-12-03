package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.ninbyo02.lami.ui.components.ModelCheckState
import io.github.ninbyo02.lami.viewmodels.VideoProbeSample
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalVideoCheckControllerInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var context: VideoCheckTestContext
    private lateinit var configuration: LocalVideoCheckConfiguration
    private lateinit var configurationKey: String
    private val allowFailure = CompletableDeferred<Unit>()
    private val failure = "サンプル動画から映像の順序を確認できませんでした"

    @Before
    fun setUp() {
        context = VideoCheckTestContext(compose.activity)
        val model = File.createTempFile("local_video_controller_", ".litertlm", context.cacheDir)
        model.writeText("test model identity")
        configuration = LocalVideoCheckConfiguration(runtime = "test", backend = "CPU", model = model)
        configurationKey = requireNotNull(configuration.storageKey())
    }

    @After
    fun cleanUp() {
        allowFailure.complete(Unit)
        if (::configuration.isInitialized) configuration.model.delete()
        if (::context.isInitialized) context.deleteTestPreferences()
    }

    @Test
    fun failedRecheckLeavesSavedVerificationVisible() {
        val checker = LocalVideoCheck(context)
        val answers = VideoProbeSample.entries.iterator()
        assertEquals(LocalVideoCheckResult.Passed, runBlocking {
            checker.run(configurationKey) { _, _ -> answers.next().choice }
        })
        assertTrue(checker.hasPassed(configurationKey))

        showCheck()
        waitForText(ModelCheckState.VERIFIED.name)
        runFailedCheck()

        waitForText("今回の再確認はできませんでした。$failure")
        compose.onNodeWithText(ModelCheckState.VERIFIED.name).assertExists()
        compose.onNodeWithText(ModelCheckState.FAILED.name).assertDoesNotExist()
        waitForButton()
        assertTrue(checker.hasPassed(configurationKey))
    }

    @Test
    fun firstFailureRemainsUnverified() {
        showCheck()
        waitForText(ModelCheckState.IDLE.name)
        runFailedCheck()

        waitForText(failure)
        compose.onNodeWithText(ModelCheckState.FAILED.name).assertExists()
        compose.onNodeWithText(ModelCheckState.VERIFIED.name).assertDoesNotExist()
        waitForButton()
        assertFalse(LocalVideoCheck(context).hasPassed(configurationKey))
    }

    private fun showCheck() {
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                val check = requireNotNull(rememberLocalVideoCheckUi(configuration, canStart = true) { _, _, _ ->
                    allowFailure.await()
                    LocalVideoCheckResult.Failed(failure)
                })
                Column {
                    Text(check.state.name)
                    check.reason?.let { Text(it) }
                    Button(onClick = { check.onCheck?.invoke() }, enabled = check.onCheck != null) {
                        Text("動画を確認")
                    }
                }
            }
        }
    }

    private fun runFailedCheck() {
        waitForButton()
        compose.onNodeWithText("動画を確認").performClick()
        waitForText(ModelCheckState.CHECKING.name)
        compose.onNodeWithText("動画を確認").assertIsNotEnabled()
        allowFailure.complete(Unit)
    }

    private fun waitForButton() = compose.waitUntil(5_000) {
        compose.onAllNodes(hasText("動画を確認") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
    }

    private fun waitForText(text: String) = compose.waitUntil(5_000) {
        compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    }

    private class VideoCheckTestContext(base: Context) : ContextWrapper(base) {
        private val namespace = "local_video_controller_${UUID.randomUUID()}"
        private val preferences = mutableSetOf<String>()

        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val testName = "${namespace}_$name"
            preferences += testName
            return baseContext.getSharedPreferences(testName, mode)
        }

        fun deleteTestPreferences() {
            preferences.forEach { baseContext.deleteSharedPreferences(it) }
        }
    }
}
