package io.github.ninbyo02.lami.ui.screens.home

import android.Manifest
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import java.io.File
import android.media.AudioManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.MessageStatus
import io.github.ninbyo02.lami.db.entity.ServerHost
import io.github.ninbyo02.lami.tts.LamiSupertonicNpuBundle
import io.github.ninbyo02.lami.ui.common.LocalAppSnackbarHostState
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.ui.theme.OllamaTheme
import io.github.ninbyo02.lami.viewmodels.OllamaViewModel
import io.github.ninbyo02.lami.viewmodels.RemoteChatAttachmentTransportInstrumentedTest.LoopbackBackend
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android projection and PiP, with deterministic speech boundaries and a loopback vision model. */
@RunWith(AndroidJUnit4::class)
class ScreenConversationInstrumentedTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val permission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)

    private class Capture(val callbacks: ChatLiveSpeechCallbacks) {
        val result = CompletableDeferred<ChatLiveSpeechResult>()
        @Volatile var closed = false
        fun say(text: String) = runBlocking {
            callbacks.onListening()
            callbacks.audioFeedback.onEchoCancellationReady(true)
            callbacks.onSpeechStart()
            callbacks.onPartialTranscript(text)
            callbacks.onSpeechEnd()
            result.complete(ChatLiveSpeechResult.Recognized(text))
        }
    }

    private inner class ScriptedRecognition : ChatLiveSpeechRecognition {
        val captures = Channel<Capture>(Channel.UNLIMITED)
        override suspend fun recognize(callbacks: ChatLiveSpeechCallbacks): ChatLiveSpeechResult {
            val capture = Capture(callbacks)
            captures.send(capture)
            return try { capture.result.await() } finally { capture.closed = true }
        }

        fun next(): Capture {
            var active: Capture? = null
            waitFor("The live microphone loop did not start") {
                captures.tryReceive().getOrNull()?.let { if (!it.closed && !it.result.isCompleted) active = it }
                active != null
            }
            return checkNotNull(active)
        }
    }

    @Test(timeout = 180_000)
    fun screenChangesReachSuccessiveVoiceTurnsInPictureInPicture() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("screenConversationAudit") == "true")
        val readAloudAudit = arguments.getString("screenConversationReadAloudAudit") == "true"
        val stopByLock = arguments.getString("screenConversationStopByLock") == "true"
        val textAudit = arguments.getString("screenConversationTextAudit") == "true"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue(context.supportsScreenConversation())
        val automation = if (textAudit) instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            else instrumentation.uiAutomation
        if (textAudit) restoreGrantedTextAccessAfterInstrumentationRestart(context, automation)
        val db = AppDatabase.getDatabase(context)
        val chats = ChatDatabase.getDatabase(context)
        val urls = db.baseUrlDao()
        val settings = SettingsPreferences(context)
        val previousEndpoint = runBlocking { urls.getActive() }
        val previousTarget = runBlocking { settings.inferenceTargetFlow.first() }
        val previousTts = runBlocking { settings.ttsEnabledFlow.first() }
        val previousCodex = runBlocking { settings.codexExecutionSettingsFlow.first().enabled }
        val previousReadAloud = runBlocking { settings.liveConversationReadAloudFlow.first() }
        val previousVoice = runBlocking { settings.ttsVoiceModelIdFlow.first() }
        val previousLatency = runBlocking { settings.liveConversationLatencyFlow.first() }
        val previousAddress = runBlocking { settings.liveConversationRequireAddressFlow.first() }
        val previousBackchannel = runBlocking { settings.liveConversationBackchannelFlow.first() }
        val host = UUID.randomUUID().toString()
        val answer = "設定画面を確認しました。"
        val recognition = ScriptedRecognition()
        LoopbackBackend(advertiseModel = true, streamingReply = { answer }).use { backend ->
            val chat = runBlocking {
                settings.saveInferenceTarget(InferenceTarget.SERVER)
                settings.setTtsEnabled(readAloudAudit)
                settings.saveCodexEnabled(false)
                settings.setLiveConversationReadAloud(readAloudAudit)
                if (readAloudAudit) {
                    settings.setTtsVoiceModelId(LamiSupertonicNpuBundle.CPU_MODEL_ID)
                    settings.setLiveConversationLatency(true)
                }
                settings.setLiveConversationRequireAddress(false)
                settings.setLiveConversationBackchannel(false)
                db.serverProfileDao().saveHost(ServerHost(host, "Live screen audit", "127.0.0.1", "off"))
                urls.setActive(urls.insert(BaseUrl(url = backend.origin, hostId = host,
                    provider = RemoteProvider.OPENAI_COMPATIBLE.storageValue)).toInt())
                Chat(title = "Live screen audit").let { it.copy(chatId = chats.chatDao().insertChat(it).toInt()) }
            }
            try {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    compose.waitUntil(30_000) { compose.onNodeWithContentDescription("Tools").isDisplayed() }
                    // Only recognition is scripted. Keep the real Home send path,
                    // MainActivity PiP callbacks, permission launcher and foreground service.
                    scenario.onActivity { activity ->
                        val model = ViewModelProvider(activity)[OllamaViewModel::class.java]
                        activity.setContent {
                            OllamaTheme(dynamicColor = false, darkTheme = false) {
                                val nav = rememberNavController()
                                CompositionLocalProvider(
                                    LocalAppSnackbarHostState provides remember { SnackbarHostState() },
                                    LocalLiveSpeechRecognition provides recognition,
                                ) {
                                    NavHost(nav, startDestination = "screen-audit") {
                                        composable("screen-audit") { Home(nav, model, chat.chatId) }
                                    }
                                }
                            }
                        }
                    }
                    compose.waitUntil(30_000) { compose.onNodeWithTag("chat-composer-input").isDisplayed() }
                    compose.waitUntil(30_000) {
                        runBlocking { db.modelPreferenceDao().getByBaseUrl(backend.origin)?.modelName } == "remote-attachment-model"
                    }
                    compose.onNodeWithContentDescription("Tools").performClick()
                    val start = compose.onNodeWithTag("chat-screen-conversation-open")
                    start.performScrollTo()
                    start.assertIsEnabled()
                    start.performClick()
                    if (!screenConversationTextAccessEnabled(context)) {
                        compose.waitUntil(10_000) { compose.onNodeWithTag("screen-access-image-only").isDisplayed() }
                        compose.onNodeWithTag("screen-access-image-only").performClick()
                    }
                    acceptProjection(automation)
                    waitFor("MainActivity did not enter PiP with a live screen projection") {
                        val state = ScreenConversationShare.state.value
                        check(state.error == null) { "Screen projection failed: ${state.error}" }
                        state.inPip && state.frameReady
                    }
                    val id = checkNotNull(ScreenConversationShare.state.value.sessionId)

                    fun verifyTurn(action: String, question: String, completedTurns: Int): Bitmap {
                        shell(automation, "am start -W -a $action")
                        waitFor("Settings did not become the foreground app") {
                            automation.rootInActiveWindow?.packageName?.toString() == "com.android.settings"
                        }
                        SystemClock.sleep(1_000)
                        val expectedLabels = if (action == Settings.ACTION_DISPLAY_SETTINGS)
                            listOf("Brightness level", "Adaptive brightness", "Display size", "明るさ", "ディスプレイ")
                        else listOf("Network & internet", "Connected devices", "Battery", "ネットワーク", "接続済みのデバイス")
                        if (textAudit) {
                            waitFor("The live text did not follow the foreground window") {
                                val text = ScreenConversationShare.textAt(id, SystemClock.elapsedRealtime()).orEmpty()
                                expectedLabels.any { text.contains(it, ignoreCase = true) }
                            }
                            waitFor("LAMI theme border is missing from the shared application") {
                                automation.takeScreenshot()?.let { image ->
                                    try { themeBorderVisible(image) } finally { image.recycle() }
                                } == true
                            }
                        }
                        val reference = checkNotNull(automation.takeScreenshot())
                        try {
                            if (textAudit) saveEvidence(context, reference, "0$completedTurns-live-border.png")
                            waitFor("The projection did not update to the foreground Settings screen") {
                                val now = SystemClock.elapsedRealtime()
                                val frame = ScreenConversationShare.framesAt(id, now, now, 1).lastOrNull()
                                frame != null && decode(frame.jpeg).let { actual ->
                                    try { screenDifference(reference, actual) < 25.0 } finally { actual.recycle() }
                                }
                            }
                            if (completedTurns == 1) verifyMicrophone(context)
                            val capture = recognition.next()
                            val began = SystemClock.elapsedRealtime()
                            instrumentation.runOnMainSync { capture.say(question) }
                            waitFor("No model request was sent in PiP") { backend.chatRequests.isNotEmpty() }
                            val request = checkNotNull(backend.chatRequests.poll())
                            val messages = request.body.getJSONArray("messages")
                            val parts = messages.getJSONObject(messages.length() - 1).getJSONArray("content")
                            val imageParts = (0 until parts.length()).map(parts::getJSONObject)
                                .filter { it.getString("type") == "image_url" }
                            val lastImage = imageParts.last().getJSONObject("image_url").getString("url")
                            val actual = decode(Base64.decode(lastImage.substringAfter(','), Base64.DEFAULT))
                            assertTrue("Latest model image must depict Settings", screenDifference(reference, actual) < 25.0)
                            val text = (0 until parts.length()).map(parts::getJSONObject)
                                .single { it.getString("type") == "text" }.getString("text")
                            assertTrue(text.contains(question))
                            assertTrue(text.contains("発話時の端末画面"))
                            if (textAudit) assertTrue("Structured text must reach the model together with the image",
                                expectedLabels.any { text.contains(it, ignoreCase = true) })
                            waitFor("The reply was not saved while another app was in the foreground") {
                                val rows = runBlocking { chats.messageDao().getAllMessages(chat.chatId).first() }
                                rows.size >= completedTurns * 2 && rows.last().status == MessageStatus.COMPLETED
                            }
                            val rows = runBlocking { chats.messageDao().getAllMessages(chat.chatId).first() }
                            assertEquals(question, rows[rows.lastIndex - 1].message)
                            assertEquals(answer, rows.last().message)
                            if (readAloudAudit) verifyReadAloud(automation, began)
                            assertTrue(ScreenConversationShare.state.value.inPip)
                            return actual
                        } finally {
                            reference.recycle()
                        }
                    }

                    val first = verifyTurn(Settings.ACTION_SETTINGS, "今の画面を説明して", 1)
                    try {
                        val second = verifyTurn(Settings.ACTION_DISPLAY_SETTINGS, "今表示されている項目は何ですか", 2)
                        try {
                            assertTrue("Model must receive the changed screen", screenDifference(first, second) > 1.5)
                        } finally {
                            second.recycle()
                        }
                    } finally {
                        first.recycle()
                    }
                    if (textAudit) {
                        val readingQuestion = "画面の文字を読んで"
                        val reading = recognition.next()
                        instrumentation.runOnMainSync { reading.say(readingQuestion) }
                        waitFor("No text-first model request was sent") { backend.chatRequests.isNotEmpty() }
                        val request = checkNotNull(backend.chatRequests.poll())
                        val messages = request.body.getJSONArray("messages")
                        val content = messages.getJSONObject(messages.length() - 1).get("content")
                        val prompt = if (content is org.json.JSONArray) {
                            val parts = (0 until content.length()).map(content::getJSONObject)
                            assertTrue("A reading question must omit image attachments", parts.all { it.getString("type") == "text" })
                            parts.joinToString("\n") { it.getString("text") }
                        } else content.toString()
                        assertTrue(prompt.contains(readingQuestion))
                        assertTrue(prompt.contains("画面から取得した文字情報"))
                        assertTrue(listOf("Brightness level", "Adaptive brightness", "Display size", "明るさ", "ディスプレイ")
                            .any { prompt.contains(it, ignoreCase = true) })
                        waitFor("The text-first reply was not saved") {
                            val rows = runBlocking { chats.messageDao().getAllMessages(chat.chatId).first() }
                            rows.size >= 6 && rows.last().status == MessageStatus.COMPLETED
                        }
                    }
                    val pending = recognition.next()
                    try {
                        if (stopByLock) shell(automation, "input keyevent KEYCODE_SLEEP")
                        else {
                            // Same explicit action used by the notification and PiP menu.
                            ScreenConversationService.stopAction(context, id).send()
                        }
                        waitFor("Stopping screen share did not stop the microphone loop") {
                            ScreenConversationShare.state.value.sessionId == null && pending.closed
                        }
                        val now = SystemClock.elapsedRealtime()
                        assertTrue(ScreenConversationShare.framesAt(id, now, now, 5).isEmpty())
                        assertNull(ScreenConversationShare.textAt(id, now))
                        if (textAudit && !stopByLock) {
                            waitFor("The purple border did not disappear when sharing stopped") {
                                automation.takeScreenshot()?.let { image ->
                                    try { !themeBorderVisible(image) } finally { image.recycle() }
                                } == true
                            }
                            checkNotNull(automation.takeScreenshot()).let { image ->
                                try { saveEvidence(context, image, "03-sharing-ended.png") } finally { image.recycle() }
                            }
                        }
                    } finally {
                        if (stopByLock) {
                            shell(automation, "input keyevent KEYCODE_WAKEUP")
                            shell(automation, "wm dismiss-keyguard")
                        }
                    }
                }
            } finally {
                ScreenConversationShare.state.value.sessionId?.let { ScreenConversationShare.stop(context, it) }
                runBlocking {
                    chats.chatDao().deleteChat(chat)
                    db.serverProfileDao().deleteHost(host)
                    previousEndpoint?.let { urls.setActive(it.id) }
                    settings.saveInferenceTarget(previousTarget)
                    settings.setTtsEnabled(previousTts)
                    settings.saveCodexEnabled(previousCodex)
                    settings.setLiveConversationReadAloud(previousReadAloud)
                    settings.setTtsVoiceModelId(previousVoice)
                    settings.setLiveConversationLatency(previousLatency)
                    settings.setLiveConversationRequireAddress(previousAddress)
                    settings.setLiveConversationBackchannel(previousBackchannel)
                }
            }
        }
    }

    private fun saveEvidence(context: Context, image: Bitmap, name: String) {
        val directory = checkNotNull(context.getExternalFilesDir("screen-context-audit"))
        directory.mkdirs()
        File(directory, name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun restoreGrantedTextAccessAfterInstrumentationRestart(context: Context, automation: UiAutomation) {
        val resolver = context.contentResolver
        val component = ComponentName(context, ScreenConversationAccessibilityService::class.java)
        val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val entries = enabled.split(':').filter(String::isNotBlank)
        assertTrue("Grant Lami screen access through Android Accessibility before this audit",
            entries.any { ComponentName.unflattenFromString(it) == component })
        if (screenConversationTextAccessEnabled(context)) return
        // Android instrumentation restarts the target process, which can mark its previously
        // granted accessibility service as crashed. Rebind that same service without changing
        // the user's other enabled services or granting a previously unapproved permission.
        automation.adoptShellPermissionIdentity(Manifest.permission.WRITE_SECURE_SETTINGS)
        try {
            Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                entries.filter { ComponentName.unflattenFromString(it) != component }.joinToString(":"))
            SystemClock.sleep(300)
            Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, enabled)
            Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        } finally {
            automation.dropShellPermissionIdentity()
        }
        waitFor("The granted screen accessibility service did not rebind", 10_000) {
            screenConversationTextAccessEnabled(context)
        }
    }

    private fun themeBorderVisible(image: Bitmap): Boolean {
        val primary = Color.rgb(102, 80, 164)
        fun matchingEdge(x: Int): Boolean {
            val ys = (image.height / 5 until image.height * 4 / 5 step 8)
            return ys.count { y ->
                val pixel = image.getPixel(x, y)
                abs(Color.red(pixel) - Color.red(primary)) <= 8 &&
                    abs(Color.green(pixel) - Color.green(primary)) <= 8 &&
                    abs(Color.blue(pixel) - Color.blue(primary)) <= 8
            }.toDouble() / ys.count().coerceAtLeast(1) > 0.7
        }
        val width = minOf(16, image.width / 4)
        return (0 until width).any(::matchingEdge) &&
            (image.width - width until image.width).any(::matchingEdge)
    }

    private fun verifyReadAloud(automation: UiAutomation, began: Long) {
        val eventPattern = Regex("""trace_id=(\d+) stage=(\S+) elapsed_ms=-?\d+ realtime_ms=(\d+)""")
        waitFor("The live reply did not play PCM in PiP", timeoutMs = 60_000) {
            val logs = String(shell(automation, "logcat -d -v brief -s LamiLiveTiming:D"), Charsets.UTF_8)
            val events = logs.lineSequence().mapNotNull { eventPattern.find(it) }.toList()
            val trace = events.firstOrNull {
                it.groupValues[2] == "question_accepted" && it.groupValues[3].toLong() >= began
            }?.groupValues?.get(1)
            trace != null && events.any { it.groupValues[1] == trace && it.groupValues[2] == "audio_presented" } &&
                logs.lineSequence().any { "trace_id=$trace stage=tts_finished " in it && "status=local_complete" in it }
        }
    }

    private fun verifyMicrophone(context: Context) {
        val audioManager = context.getSystemService(AudioManager::class.java)
        var received = false
        ChatLiveSpeechAudioSource.openLocal().use { source ->
            runBlocking {
                withTimeout(6_000) {
                    source.stream(
                        onPcm = { _, count ->
                            if (count > 0 && audioManager.activeRecordingConfigurations.any { !it.isClientSilenced }) {
                                received = true
                                source.endInput()
                            }
                        },
                        onStarted = {},
                    )
                }
            }
        }
        assertTrue("Real PCM recording must remain available while Settings is foreground", received)
    }

    private fun acceptProjection(automation: UiAutomation) {
        waitFor("Android screen-sharing consent was not displayed") {
            val root = automation.rootInActiveWindow ?: return@waitFor false
            if (root.packageName?.toString() != "com.android.systemui") return@waitFor false
            val button = findConsentButton(root) ?: return@waitFor false
            android.util.Log.i("ScreenConversationAudit", "Accepting projection with button: ${button.text}")
            button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }

    private fun findConsentButton(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val text = node.text?.toString()?.trim()?.lowercase(Locale.ROOT)
        if (node.isEnabled && node.isClickable &&
            text in setOf("start", "start now", "share", "start sharing", "share screen", "共有", "共有を開始", "今すぐ開始")
        ) return node
        for (index in 0 until node.childCount) {
            node.getChild(index)?.let { findConsentButton(it)?.let { button -> return button } }
        }
        return null
    }

    private fun shell(automation: UiAutomation, command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }

    private fun decode(bytes: ByteArray) = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))

    /** Compare the upper foreground content area, away from the movable PiP and navigation bar. */
    private fun screenDifference(first: Bitmap, second: Bitmap): Double {
        var sum = 0.0
        var count = 0
        for (y in 8..60) for (x in 5..95) {
            val a = first.getPixel(first.width * x / 100, first.height * y / 100)
            val b = second.getPixel(second.width * x / 100, second.height * y / 100)
            sum += (abs(Color.red(a) - Color.red(b)) + abs(Color.green(a) - Color.green(b)) +
                abs(Color.blue(a) - Color.blue(b))) / 3.0
            count++
        }
        return sum / count
    }

    private fun waitFor(message: String, timeoutMs: Long = 30_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { message }
            // The Compose test clock otherwise stops recompositions while a system
            // dialog or Settings is active, including result and model callbacks.
            compose.mainClock.advanceTimeByFrame()
            SystemClock.sleep(100)
        }
    }
}
