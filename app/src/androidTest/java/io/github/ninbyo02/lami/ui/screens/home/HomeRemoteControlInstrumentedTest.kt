package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.api.RetrofitClient
import io.github.ninbyo02.lami.skills.web.WebSearchHit
import io.github.ninbyo02.lami.skills.web.WebSearchSnapshot
import io.github.ninbyo02.lami.skills.web.WebSearchPageReader
import io.github.ninbyo02.lami.skills.web.WebSearchSource
import io.github.ninbyo02.lami.skills.web.WebSearchBodyStatus
import io.github.ninbyo02.lami.skills.web.WebPageDates
import io.github.ninbyo02.lami.viewmodels.RemoteChatAttachmentTransportInstrumentedTest.LoopbackBackend
import io.github.ninbyo02.lami.viewmodels.RemoteChatAttachmentTransportInstrumentedTest.Companion.testBaseUrl
import io.github.ninbyo02.lami.viewmodels.RemoteProvider

import android.app.Activity
import android.app.AlarmManager
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import android.os.Build
import android.view.Choreographer
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.espresso.Espresso
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStore
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.NavType
import androidx.navigation.navArgument
import androidx.room.Room
import androidx.datastore.preferences.PreferencesProto
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.dao.ChatDao
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.MessageStatus
import io.github.ninbyo02.lami.db.entity.TitleSource
import io.github.ninbyo02.lami.db.entity.isCalendarReadHistory
import io.github.ninbyo02.lami.db.repository.ChatRepository
import io.github.ninbyo02.lami.db.repository.ModelPreferenceRepository
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.genieXNpuActivity
import io.github.ninbyo02.lami.sesame.SesameConversationResultCard
import io.github.ninbyo02.lami.sesame.SesameOperationOutcome
import io.github.ninbyo02.lami.sesame.SesameResultCardMetadata
import io.github.ninbyo02.lami.infrared.InfraredRemoteStore
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettings
import io.github.ninbyo02.lami.infrared.InfraredTransmitSettingsStore
import io.github.ninbyo02.lami.infrared.InfraredTransmitSnapshot
import io.github.ninbyo02.lami.infrared.InfraredTransmitSource
import io.github.ninbyo02.lami.infrared.createAndroidRemoteControlApi
import io.github.ninbyo02.lami.infrared.infraredTransmitSnapshot
import io.github.ninbyo02.lami.infrared.IrPlaybackMode
import io.github.ninbyo02.lami.infrared.IrRemoteAction
import io.github.ninbyo02.lami.infrared.IrRemoteDevice
import io.github.ninbyo02.lami.infrared.IrSignalSource
import io.github.ninbyo02.lami.infrared.PanasonicLightingOperation
import io.github.ninbyo02.lami.infrared.PhoneIrCapabilities
import io.github.ninbyo02.lami.infrared.RemoteControlApi
import io.github.ninbyo02.lami.infrared.RemoteControlCoordinator
import io.github.ninbyo02.lami.infrared.RemoteControlCloudAc
import io.github.ninbyo02.lami.infrared.RemoteControlPorts
import io.github.ninbyo02.lami.infrared.RemoteModel
import io.github.ninbyo02.lami.infrared.NatureCloudAcStopStore
import io.github.ninbyo02.lami.infrared.ToshibaAcState
import io.github.ninbyo02.lami.infrared.ToshibaAcMode
import io.github.ninbyo02.lami.infrared.ToshibaAcFan
import io.github.ninbyo02.lami.infrared.ToshibaAcSavedState
import io.github.ninbyo02.lami.infrared.ToshibaAcStateStore
import io.github.ninbyo02.lami.infrared.toshibaAcSignal
import io.github.ninbyo02.lami.infrared.SonyTvOperation
import io.github.ninbyo02.lami.infrared.panasonicLightingSignal
import io.github.ninbyo02.lami.infrared.sonyTvSignal
import io.github.ninbyo02.lami.infrared.correctLightingCommandHomophones
import io.github.ninbyo02.lami.laya.LayaDecision
import io.github.ninbyo02.lami.laya.LayaTrialMode
import io.github.ninbyo02.lami.navigation.Routes
import io.github.ninbyo02.lami.tts.LamiQwenGpuBundle
import io.github.ninbyo02.lami.tts.LamiQwenRealtimeAssets
import io.github.ninbyo02.lami.tts.QWEN_LAMI_REALTIME_VOICE_MODEL_ID
import io.github.ninbyo02.lami.ui.common.LocalAppSnackbarHostState
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.ui.screens.settings.InferenceBackendSelection
import io.github.ninbyo02.lami.ui.screens.settings.LocalModelEngine
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import io.github.ninbyo02.lami.ui.screens.settings.LOCAL_BASE_MODEL_FILE_PATH_DATASTORE_KEY
import io.github.ninbyo02.lami.ui.screens.settings.resolvedSettingsDataStoreNameForTesting
import io.github.ninbyo02.lami.viewmodels.OllamaViewModel
import io.github.ninbyo02.lami.viewmodels.buildRemoteChatMessages
import io.github.ninbyo02.remotest.RemoErrorKind
import io.github.ninbyo02.remotest.RemoException
import io.github.ninbyo02.remotest.RemoSignal
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.DayOfWeek
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import io.github.ninbyo02.lami.skills.calendar.CalendarAppointmentDraft
import io.github.ninbyo02.lami.skills.calendar.hasCalendarPermissions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith

/** Real Home/Room integration with only in-memory catalogs, fake plans and fake infrared ports. */
@RunWith(AndroidJUnit4::class)
class HomeRemoteControlInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val testName = TestName()
    private lateinit var fixture: Fixture
    private val visible = mutableStateOf(true)
    private val visitedRoutes = CopyOnWriteArrayList<String>()
    private var isolatedContext: IsolatedHomeContext? = null

    @Before fun prepare() {
        assertTrue("Never write the application's real settings store.",
            resolvedSettingsDataStoreNameForTesting().startsWith("ollama_settings_android_test_run_"))
        val optIn = when (testName.methodName) {
            REAL_NPU_TEST -> "realHomeNpu"
            REAL_NPU_TEXT_FIRST_TEST -> "realHomeTextFirst"
            else -> null
        }
        if (optIn != null && InstrumentationRegistry.getArguments().getString(optIn) != "true") return
        if (optIn != null || testName.methodName in LAYA_HOME_TESTS || testName.methodName == ROOT_INITIALIZATION_TEST ||
            testName.methodName == "missingChatRestoresAValidDestinationAndPreservesTheComposerDraft" ||
            testName.methodName == "strataSearchUsesTheSamePanelAndCancelsWithoutSubmittingToTheModel" ||
            testName.methodName == "travelTimeTextOpensRegistrationBeforeTheSelectedServerModel" ||
            testName.methodName == "calendarScheduleWordingWithAnImageOpensRegistrationInsteadOfTheNormalModel" ||
            testName.methodName == "weeklyCalendarQuestionsReadGoogleEventsBeforeTheSelectedServerModel" ||
            testName.methodName == "liveMicrophoneChecksReplyAndSaveHistoryWithoutAModel" ||
            testName.methodName == "liveTopicReviewRepliesLocallyAndSavesAnOrdinaryChatTurn" ||
            testName.methodName == "audioOnlyLiveConversationRefinesAnInferredWebQueryBeforeTheModelIsCalled" ||
            testName.methodName == "liveConversationAnswersAnotherQuestionBeforeDeliveringTheUpdatedSearch" ||
            testName.methodName == "composerWeatherRefreshAndWebFreshness" ||
            testName.methodName == "liveWeatherRefreshAndWebFreshness" ||
            testName.methodName == "liveCalendarQuestionsReadSyncedEventsWithoutSendingThemToTheServerModel" ||
            testName.methodName == "liveLightingTimeoutShowsTheResolvedRemoteInConversationAndHistory" ||
            testName.methodName == "calendarReadToolPreservesTheRequestedWeekAndLeavesSearchMode") {
            val isolated = IsolatedHomeContext(compose.activity)
            isolatedContext = isolated
            fixture = Fixture(isolated, seedHistory = testName.methodName != REAL_NPU_TEXT_FIRST_TEST,
                holdCreatedChats = testName.methodName == ROOT_INITIALIZATION_TEST)
            assertTrue("Run this method alone in a fresh instrumentation process so DataStore is isolated.",
                File(isolated.filesDir, "datastore/${resolvedSettingsDataStoreNameForTesting()}.preferences_pb").isFile)
        } else fixture = Fixture()
    }

    @Test
    fun newChatInitializationSurvivesCatalogUpdatesWithoutReplacingTheScreen() {
        show(startAtRoot = true)
        compose.waitUntil(5_000) { fixture.pendingCreatedChat.isCompleted }
        val createdId = runBlocking { fixture.pendingCreatedChat.await() }
        compose.waitUntil(5_000) { fixture.viewModel.chats.value.any { it.chatId == createdId } }
        // Room can publish its invalidation before insertChat returns to the caller.
        // This must neither cancel creation nor restore the unresolved/null chat ID.
        compose.waitForIdle()
        for (text in listOf("Creating new chat...", "Preparing chat...", "Loading messages...")) {
            assertTrue("Chat creation must not show a blocking placeholder",
                compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isEmpty())
        }
        fixture.finishChatCreation.complete(Unit)
        compose.onNodeWithTag(INPUT).performTextInput("チャットの作成を確認します")
        compose.waitUntil(5_000) { enabled(SEND) }
        assertFalse("Resolving the current chat must preserve Home and its coroutine scope",
            visitedRoutes.any { it != Routes.CHAT_ROOT })
        for (text in listOf("Creating new chat...", "Preparing chat...", "Loading messages...")) {
            assertTrue("A chat preparation placeholder must not replace the conversation",
                compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isEmpty())
        }
        assertEquals("Only one new chat may be created", 1, fixture.createdChats.get())
        runBlocking {
            fixture.renameChat(createdId, "作成済みの会話")
        }
        compose.waitUntil(5_000) { fixture.viewModel.chats.value.any { it.chatId == createdId && it.title == "作成済みの会話" } }
        compose.waitForIdle()
        compose.onNodeWithTag(SEND).assertIsEnabled()
        assertTrue(visitedRoutes.all { it == Routes.CHAT_ROOT })
    }

    @Test
    fun sesameResultsStayAsRepliesAndOnlyExplicitlyOpenedControlsAreShown() {
        val confirmed = "「玄関」の解錠状態を確認しました。"
        val alreadySatisfied = "「玄関」の鍵はすでに解錠されています。"
        val unconfirmed = "「玄関」の解錠結果は確認できていません。"
        fixture.appendCompletedTurn("玄関を開けて", confirmed,
            SesameResultCardMetadata(SesameOperationOutcome.CONFIRMED, "test-registration"))
        fixture.appendCompletedTurn("玄関を開けて", alreadySatisfied,
            SesameResultCardMetadata(SesameOperationOutcome.ALREADY_SATISFIED, "test-registration"))
        fixture.appendCompletedTurn("玄関を開けて", unconfirmed,
            SesameResultCardMetadata(SesameOperationOutcome.UNKNOWN, "test-registration"))
        show()

        val card = hasTestTag("sesame-conversation-result")
        val messageList = hasAnyAncestor(hasTestTag(LIST))
        val inThread = card and messageList
        val expand = hasTestTag("sesame-conversation-expand")
        val refresh = hasTestTag("sesame-conversation-refresh")
        val settings = hasTestTag("sesame-conversation-settings")
        val close = hasTestTag("sesame-conversation-close")
        fun scrollToReply(reply: SemanticsMatcher) {
            compose.waitUntil(5_000) {
                runCatching {
                    compose.onNodeWithTag(LIST).performScrollToNode(reply)
                    compose.onNode(reply).assertIsDisplayed()
                }.isSuccess
            }
        }
        fun assertSummaryInThread(reply: String) {
            val summary = hasTestTag("sesame-conversation-summary") and messageList and hasAnyDescendant(hasText(reply))
            scrollToReply(summary)
            compose.onNode(summary).assertIsDisplayed()
            compose.onNode(expand and hasAnyAncestor(summary)).assertIsDisplayed()
            compose.onAllNodes(card and hasAnyDescendant(hasText(reply))).assertCountEquals(0)
            compose.onAllNodes(hasText(reply) and messageList).assertCountEquals(1)
        }
        fun openUnconfirmed() {
            val summary = hasTestTag("sesame-conversation-summary") and messageList and
                hasAnyDescendant(hasText(unconfirmed))
            compose.onNode(expand and hasAnyAncestor(summary)).performClick()
            compose.onNode(inThread).assertIsDisplayed()
            compose.onNode(refresh and hasAnyAncestor(inThread)).assertIsDisplayed()
            compose.onNode(settings and hasAnyAncestor(inThread)).assertIsDisplayed()
            compose.onNode(hasText(unconfirmed) and hasAnyAncestor(inThread)).assertIsDisplayed()
            compose.onAllNodes(hasText(unconfirmed) and messageList).assertCountEquals(1)
        }
        assertSummaryInThread(confirmed)
        assertSummaryInThread(alreadySatisfied)
        assertSummaryInThread(unconfirmed)

        openUnconfirmed()
        compose.onNode(close and hasAnyAncestor(inThread)).performClick()
        assertSummaryInThread(unconfirmed)
        compose.onAllNodes(card).assertCountEquals(0)

        openUnconfirmed()
        val laterPrompt = "こんにちは"
        send(laterPrompt)
        compose.waitUntil(5_000) { fixture.normalMessages.contains(laterPrompt) }
        // The injected normal-chat handler keeps the input focused. Close the IME
        // before checking the earlier message in the history viewport.
        Espresso.closeSoftKeyboard()

        val laterReply = "こんにちは。次の話題です。"
        fixture.appendCompletedTurn(laterPrompt, laterReply)
        assertEquals(laterReply, fixture.messages().last().message)
        compose.waitForIdle()
        // Moving on to the next turn closes the old controls without erasing the warning.
        assertSummaryInThread(unconfirmed)
        compose.runOnUiThread { visible.value = false }
        compose.waitForIdle()
        compose.runOnUiThread { visible.value = true }
        compose.waitUntil(5_000) { compose.onNodeWithTag(LIST).fetchSemanticsNodesOrEmpty() }
        compose.waitForIdle()
        assertSummaryInThread(confirmed)
        assertSummaryInThread(alreadySatisfied)
        assertSummaryInThread(unconfirmed)
        compose.onAllNodes(card).assertCountEquals(0)
    }

    @Test
    fun sesameResultControlActionsCollapseWithoutChangingTheRecordedResult() {
        val reply = "「玄関」の現在の鍵の状態は確認できていません。"
        var refreshed = 0
        var settingsOpened = 0
        compose.setContent {
            MaterialTheme {
                SesameConversationResultCard(
                    message = reply,
                    metadata = SesameResultCardMetadata(SesameOperationOutcome.UNKNOWN, "test-registration"),
                    onRefresh = { refreshed++ },
                    onOpenSettings = { settingsOpened++ },
                )
            }
        }

        fun assertCollapsed() {
            compose.onNodeWithTag("sesame-conversation-summary").assertIsDisplayed()
            compose.onAllNodesWithTag("sesame-conversation-result").assertCountEquals(0)
            compose.onAllNodesWithText(reply).assertCountEquals(1)
        }
        assertCollapsed()
        compose.onNodeWithTag("sesame-conversation-expand").performClick()
        compose.onNodeWithTag("sesame-conversation-refresh").performClick()
        assertCollapsed()
        compose.onNodeWithTag("sesame-conversation-expand").performClick()
        compose.onNodeWithTag("sesame-conversation-settings").performClick()
        assertCollapsed()
        compose.runOnIdle {
            assertEquals(1, refreshed)
            assertEquals(1, settingsOpened)
        }
    }

    @Test
    fun missingChatRestoresAValidDestinationAndPreservesTheComposerDraft() {
        val expiredChatId = fixture.createExpiredPlaceholder()
        show(startChatId = expiredChatId)
        compose.waitUntil(10_000) {
            fixture.viewModel.chats.value.any { it.chatId > expiredChatId && it.titleSource == TitleSource.TEMP }
        }
        val recoveredChat = fixture.viewModel.chats.value.single { it.chatId > expiredChatId && it.titleSource == TitleSource.TEMP }
        val question = "ラミィ、書斎ライトを消灯にして"
        compose.onNodeWithTag(INPUT).performTextInput(question)
        compose.waitUntil(5_000) { enabled(SEND) }
        assertEquals(0, fixture.cleanupEmptyChats())

        // Simulate an explicit deletion of the displayed row with a draft still in the composer.
        fixture.deleteFixtureChat(recoveredChat)
        compose.waitUntil(10_000) {
            fixture.viewModel.chats.value.any { it.chatId > recoveredChat.chatId && it.titleSource == TitleSource.TEMP }
        }
        fixture.selectChat(fixture.viewModel.chats.value.single {
            it.chatId > recoveredChat.chatId && it.titleSource == TitleSource.TEMP
        }.chatId)
        compose.onNodeWithTag(INPUT).assertTextContains(question)
        compose.waitUntil(5_000) { enabled(SEND) }
        compose.onNodeWithTag(SEND).performClick()
        awaitPhase(InlineRemoteControlPhase.COMPLETED, timeoutMs = 10_000)
        assertEquals(question, fixture.messages().single { it.isSendbyMe }.message)
        assertEquals(1, fixture.cards().size)
        assertEquals(0, fixture.foreignKeyViolations())
    }

    @After fun cleanUp() {
        if (!::fixture.isInitialized) return
        fixture.releases.forEach { it.complete(Unit) }
        compose.runOnUiThread { visible.value = false }
        compose.waitForIdle()
        compose.waitUntil(5_000) { !RemoteControlChatModelLease.busy.value &&
            fixture.cards().none { it.remoteControlCardMetadata()?.phase == InlineRemoteControlPhase.WORKING } }
        compose.runOnUiThread { fixture.viewModels.clear() }
        fixture.close()
        if (testName.methodName in setOf(REAL_NPU_TEXT_FIRST_TEST, ROOT_INITIALIZATION_TEST,
                "calendarScheduleWordingWithAnImageOpensRegistrationInsteadOfTheNormalModel",
                "missingChatRestoresAValidDestinationAndPreservesTheComposerDraft")) {
            isolatedContext?.deleteOwnedState()
        } else {
            isolatedContext?.deleteOwnedPreferences()
        }
    }

    /** Real ordinary NPU chat; no planner callback, physical API, production DB or settings writer. */
    @Test(timeout = 180_000)
    fun automaticRealNpuConversationCompletesExactlyOneAssistantRowWithoutLateDuplication() {
        assumeTrue("Explicit real Home NPU opt-in is required.",
            InstrumentationRegistry.getArguments().getString("realHomeNpu") == "true")
        val isolated = requireNotNull(isolatedContext)
        val realContext = InstrumentationRegistry.getInstrumentation().targetContext
        val realSettings = File(realContext.filesDir, "datastore/ollama_settings.preferences_pb")
        val settingsDigest = digest(realSettings)
        // Only the allowlisted selected path is decoded. No real preference map is logged or edited.
        val selectedPath = realSettings.inputStream().use { input ->
            PreferencesProto.PreferenceMap.parseFrom(input).getPreferencesOrThrow(LOCAL_BASE_MODEL_FILE_PATH_DATASTORE_KEY).string
        }
        val selectedModel = File(selectedPath)
        assertTrue("The selected NPU model must be readable.", selectedModel.isFile && selectedModel.canRead() && selectedModel.length() > 0L)
        val modelSize = selectedModel.length()
        val modelModified = selectedModel.lastModified()
        val report = JSONObject().put("real_model", true).put("real_infrared", false)
            .put("in_memory_database", true).put("isolated_context", true).put("model_name", selectedModel.name)
            .put("backend_selection", "AUTOMATIC").put("passed", false)
        try {
            fixture.useProductionNormalNpu(selectedModel)
            show()
            compose.waitUntil(5_000) { fixture.viewModel.localBaseModelFilePath.value == selectedModel.absolutePath &&
                fixture.viewModel.localGenericModelFilePath.value == null &&
                fixture.viewModel.preferredBackendDryRunSetting.value == io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting.DEFAULT }
            send("空が青く見える理由を短い一文で説明してください。")
            compose.waitUntil(120_000) {
                fixture.newNormalAssistants().any { it.status == "COMPLETED" && (it.completionTokens ?: 0) > 0 } &&
                    ordinaryGenerationFinished()
            }
            val saved = fixture.newNormalAssistants().single()
            assertTrue(saved.message.isNotBlank())
            assertTrue((saved.completionTokens ?: 0) > 0)
            val history = isolated.getSharedPreferences("npu_s1_normal_chat_history", Context.MODE_PRIVATE)
            assertEquals("success", history.getString("last_npu_s1_status", null))
            assertEquals(0, fixture.models.get())
            assertEquals(0, fixture.modelCalls.get())
            assertEquals(0, fixture.replyCalls.get())
            assertTrue(fixture.signals.isEmpty())
            assertEquals(0, fixture.stateWrites.get())
            runBlocking {
                withContext(NonCancellable + Dispatchers.IO) {
                    NpuKotlinConversationProductRoute.reset("home-real-npu-normal-completed")
                    LocalInferenceEngineHolder.getInstance(isolated).clear(reason = "home-real-npu-normal-completed")
                }
            }
            compose.mainClock.advanceTimeBy(1_500)
            SystemClock.sleep(250)
            compose.waitForIdle()
            assertEquals(listOf(saved), fixture.newNormalAssistants())
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.mainClock.advanceTimeBy(1_000)
            compose.waitForIdle()
            assertEquals(listOf(saved), fixture.newNormalAssistants())
            assertEquals(fixture.originalMessages, fixture.messages().take(fixture.originalMessages.size))
            compose.onNodeWithTag(LIST).performScrollToIndex(fixture.messages().lastIndex)
            saveNativeScreenshot("home-real-npu-normal-result.png")
            report.put("assistant_count", 1).put("post_cleanup_assistant_count", fixture.newNormalAssistants().size)
                .put("completion_tokens", saved.completionTokens).put("generation_time_ms", saved.generationTimeMs)
                .put("assistant_message_id", saved.messageID).put("passed", true)
        } finally {
            // A timed-out native send must drain and release its engine before fixture teardown.
            compose.runOnUiThread { visible.value = false }
            runBlocking {
                withContext(NonCancellable + Dispatchers.IO) {
                    NpuKotlinConversationProductRoute.reset("home-real-npu-normal-finished")
                    LocalInferenceEngineHolder.getInstance(isolated).clear(reason = "home-real-npu-normal-finished")
                }
            }
            report.put("real_settings_unchanged", settingsDigest == digest(realSettings))
                .put("model_unchanged", modelSize == selectedModel.length() && modelModified == selectedModel.lastModified())
                .put("assistant_rows_after_cleanup", fixture.newNormalAssistants().size)
            File(realContext.getExternalFilesDir(null), "home-real-npu-normal-result.json").writeText(report.toString(2))
            assertEquals("The real settings were modified.", settingsDigest, digest(realSettings))
            assertEquals(modelSize, selectedModel.length())
            assertEquals(modelModified, selectedModel.lastModified())
        }
    }

    /** LLM text renders independently while the selected local voice follows on its own queue. */
    @Test(timeout = 240_000)
    fun realNpuTextStreamsImmediatelyWhileVoiceFollows() {
        assumeTrue("Explicit real Home streaming speech opt-in is required.",
            InstrumentationRegistry.getArguments().getString("realHomeTextFirst") == "true")
        val isolated = requireNotNull(isolatedContext)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val realContext = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        val voiceId = args.getString("realHomeVoice") ?: QWEN_LAMI_REALTIME_VOICE_MODEL_ID
        require(voiceId in setOf(QWEN_LAMI_REALTIME_VOICE_MODEL_ID, "supertonic3-light5", "supertonic3:light5-npu"))
        val realSettings = realContext.filesDir.resolve("datastore/ollama_settings.preferences_pb")
        val settingsDigest = digest(realSettings)
        val stored = realSettings.inputStream().use { PreferencesProto.PreferenceMap.parseFrom(it) }
        val genieX = if (args.getString("realHomeGenieX") == "true") {
            val path = stored.getPreferencesOrThrow("geniex_selected_model_path").string
            GenieXModel.fromJson(JSONObject(stored.getPreferencesOrThrow("geniex_models").string).getJSONObject(path))
        } else null
        val model = genieX?.modelFile ?: args.getString("realHomeNpuModel")?.let(::File)
            ?: File(stored.getPreferencesOrThrow(LOCAL_BASE_MODEL_FILE_PATH_DATASTORE_KEY).string)
        assertTrue("A selected NPU model is required.", model.isFile && model.canRead())
        val modelBytes = model.length()
        val modelModified = model.lastModified()
        val trace = isolated.filesDir.resolve("debug/local_reflection_trace.log")
        val audio = Regex("reply_audio message_id=([0-9]+) audible=true elapsed_ms=([0-9]+)")
        val display = Regex("reply_first_text message_id=([0-9]+) elapsed_ms=([0-9]+)")
        val assistantAction = hasContentDescription("全文をコピー") and hasAnyAncestor(hasTestTag("assistantPlainMessage"))
        fun readTrace(): String = if (trace.isFile) trace.readText() else ""
        try {
            compose.runOnUiThread { compose.activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            if (voiceId == QWEN_LAMI_REALTIME_VOICE_MODEL_ID) isolated.stageQwenModels(realContext.filesDir)
            else isolated.stageSupertonicModels(realContext.filesDir)
            if (genieX == null) fixture.useProductionNormalNpu(model) else fixture.useProductionNormalGenieX(genieX)
            fixture.enableQwenReplySpeech(voiceId)
            val shownAt = SystemClock.elapsedRealtime()
            val startAtRoot = args.getString("realHomeStartAtRoot") == "true"
            show(startAtRoot = startAtRoot)
            if (startAtRoot) {
                compose.waitUntil(5_000) { fixture.viewModel.chats.value.any { it.chatId != fixture.chatId } }
                fixture.selectCreatedChat()
            }
            if (genieX == null) compose.waitUntil(5_000) { fixture.viewModel.localBaseModelFilePath.value == model.absolutePath }
            compose.waitUntil(5_000) { enabled(INPUT) }
            val awaitWarmup = genieX != null && args.getString("realHomeWarmup") == "true"
            if (awaitWarmup) {
                val ready = Regex("geniex_text_session_prepared request_id=[0-9]+ elapsed_ms=([0-9]+)")
                compose.waitUntil(30_000) {
                    val fd = instrumentation.uiAutomation.executeShellCommand("logcat -d -t 200 -v brief -s LamiLiveTiming:D")
                    val log = ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText() }
                    ready.findAll(log).any { it.groupValues[1].toLong() >= shownAt }
                }
            }
            val warmupWaitMs = SystemClock.elapsedRealtime() - shownAt
            val rounds = org.json.JSONArray()
            val prompts = args.getString("realHomePrompt")?.let(::listOf) ?: listOf(
                "こんにちは", "休日の公園散歩の準備と楽しみ方を、日本語で三文、八十字から百二十字程度の本文だけで案内してください。")
            for ((index, prompt) in prompts.withIndex()) {
                compose.onNodeWithTag(INPUT).performSemanticsAction(SemanticsActions.SetText) { setText ->
                    assertTrue(setText(AnnotatedString(prompt)))
                }
                compose.waitUntil(5_000) { enabled(SEND) }
                val requestedAt = android.os.SystemClock.elapsedRealtime()
                compose.onNodeWithTag(SEND).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
                var checkedWhileAudioPending = false
                var displayedDuringInference = false
                var audioDuringInference = false
                var generationFinishedAt = 0L
                var observedNativeGeneration = false
                compose.waitUntil(150_000) {
                    val snapshot = readTrace()
                    val newText = display.findAll(snapshot).firstOrNull { it.groupValues[2].toLong() >= requestedAt }
                    val newAudio = audio.findAll(snapshot).firstOrNull { it.groupValues[2].toLong() >= requestedAt }
                    if (newText != null && newAudio == null && !checkedWhileAudioPending) {
                        val visibleActions = compose.onAllNodes(assistantAction, useUnmergedTree = true).fetchSemanticsNodes()
                        assertTrue("The new reply must be visible while audio is pending", visibleActions.size > index)
                        checkedWhileAudioPending = true
                    }
                    // The stop/send icon also reflects speech; it cannot prove native LLM overlap.
                    val generating = if (genieX != null) genieXNpuActivity.active else !ordinaryGenerationFinished()
                    if (generating) observedNativeGeneration = true
                    if (newText != null && generating) displayedDuringInference = true
                    if (newAudio != null && generating) audioDuringInference = true
                    if (newText != null && observedNativeGeneration && !generating && generationFinishedAt == 0L) {
                        generationFinishedAt = SystemClock.elapsedRealtime()
                    }
                    newText != null && newAudio != null && !generating &&
                        fixture.newNormalAssistants().lastOrNull()?.status == "COMPLETED"
                }
                assertTrue("Text must not wait for speech to become ready", checkedWhileAudioPending)
                if (index > 0) assertTrue("The reply must render before LLM generation ends", displayedDuringInference)
                if (genieX != null || args.getString("realHomeRequireSpeechOverlap") == "true") {
                    assertTrue("Speech must actually play while the LLM is still generating", audioDuringInference)
                }
                val saved = fixture.newNormalAssistants().last()
                assertEquals("COMPLETED", saved.status)
                assertTrue(saved.message.isNotBlank())
                if (args.getString("realHomeWebSearch") == "true") {
                    val speech = sanitizeAssistantTextForTts(saved.message)
                    File(realContext.getExternalFilesDir(null), "home-web-search-result.json").writeText(
                        JSONObject().put("question", prompt).put("answer", saved.message).put("speech", speech)
                            .put("finish_reason", saved.finishReason ?: JSONObject.NULL)
                            .put("output_tokens", saved.completionTokens ?: JSONObject.NULL)
                            .put("input_tokens", saved.inputTokens ?: JSONObject.NULL)
                            .put("displayed_during_inference", displayedDuringInference)
                            .put("audio_during_inference", audioDuringInference)
                            .put("physical_signals", fixture.signals.size).toString(2))
                    saveNativeScreenshot("home-web-search-complete.png")
                    assertTrue("The actual Home reply must persist its verified web sources", saved.message.contains(io.github.ninbyo02.lami.tts.WEB_SEARCH_SOURCE_DELIMITER))
                    assertTrue(saved.message.contains("DuckDuckGoで検索結果を見る"))
                    assertFalse("Citations must not enter TTS", speech.contains("ウェブ検索の出典"))
                }
                args.getString("realHomeRequiredText")?.let { required ->
                    assertTrue("The real reply must include the requested pronunciation case", saved.message.contains(required))
                }
                if (args.getString("realHomeRequireFullReply") == "true") {
                    assertEquals("The native model must finish naturally, rather than at a token limit", "stop", saved.finishReason)
                    assertTrue("Actual native token usage must reach persisted inference statistics", (saved.completionTokens ?: 0) > 0)
                    val prose = io.github.ninbyo02.lami.tts.withoutWebSearchSources(saved.message).trimEnd()
                    assertTrue("The real answer must finish its final sentence", prose.trimEnd('*', '_', '」', '）', ')').endsWith("。"))
                }
                if (startAtRoot) assertTrue("Catalog/title updates must preserve the active inference screen",
                    visitedRoutes.all { it == Routes.CHAT_ROOT })
                val logs = readTrace()
                val audioStart = audio.findAll(logs).first { it.groupValues[1].toInt() == saved.messageID }.groupValues[2].toLong()
                val firstText = display.findAll(logs).first { it.groupValues[1].toInt() == saved.messageID }.groupValues[2].toLong()
                assertTrue("LLM text must appear before audio confirmation", firstText < audioStart)
                if (awaitWarmup) {
                    assertTrue("Prepared GenieX must avoid reloading the model before text", firstText - requestedAt < 1_500)
                    assertTrue("Prepared chat must avoid the former model-loading delay", audioStart - requestedAt < 4_000)
                }
                rounds.put(org.json.JSONObject().put("round", index + 1).put("voice", voiceId)
                    .put("warmup_wait_ms", warmupWaitMs).put("warmup_waited", awaitWarmup)
                    .put("screen_open_to_audio_confirmation_ms", audioStart - shownAt)
                    .put("llm_route", if (genieX == null) "litert_npu" else "geniex_npu")
                    .put("request_to_first_text_ms", firstText - requestedAt)
                    .put("request_to_audio_confirmation_ms", audioStart - requestedAt)
                    .put("text_to_audio_confirmation_ms", audioStart - firstText)
                    .put("text_during_inference", displayedDuringInference)
                    .put("audio_during_inference", audioDuringInference)
                    .put("request_to_generation_end_ms", generationFinishedAt - requestedAt)
                    .put("audio_before_generation_end_ms", generationFinishedAt - audioStart)
                    .put("reply_code_points", saved.message.codePointCount(0, saved.message.length))
                    .put("reply", saved.messageID))
                compose.onNodeWithTag(LIST).performScrollToNode(assistantAction)
                val complete = "local_speech model=$voiceId result=complete"
                compose.waitUntil(150_000) { readTrace().split(complete).size - 1 >= index + 1 }
                compose.waitUntil(30_000) { ordinaryGenerationFinished() }
            }
            assertTrue(fixture.signals.isEmpty())
            instrumentation.sendStatus(0, android.os.Bundle().apply {
                putString("home_text_first", rounds.toString())
            })
        } finally {
            compose.runOnUiThread {
                visible.value = false
                compose.activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            runBlocking {
                withContext(NonCancellable + Dispatchers.IO) {
                    NpuKotlinConversationProductRoute.reset("home-real-npu-qwen-audio-first-finished")
                    LocalInferenceEngineHolder.getInstance(isolated).clear(reason = "home-real-npu-qwen-audio-first-finished")
                }
            }
            assertEquals("The real settings were modified.", settingsDigest, digest(realSettings))
            assertEquals(modelBytes, model.length())
            assertEquals(modelModified, model.lastModified())
        }
    }

    @Test
    fun layaLightingUsesHomeConfirmationAndTheAndroidRemoTransport() = verifyLayaLightingTransport(
        PanasonicLightingOperation.FULL_ON, "ラミィ、照明を全灯にして", "照明の使い方を教えて",
    )

    @Test
    fun layaLightingOffUsesHomeConfirmationAndTheAndroidRemoTransport() = verifyLayaLightingTransport(
        PanasonicLightingOperation.OFF, "ラミィ、照明を消灯にして", "照明を消さないで",
    )

    @Test
    fun layaLightingKesiteUsesTheRegisteredOffSignal() = verifyLayaLightingTransport(
        PanasonicLightingOperation.OFF, "照明を消して。", "照明を消さないで",
    )

    @Test
    fun layaLightingOffAliasUsesTheRegisteredOffSignal() = verifyLayaLightingTransport(
        PanasonicLightingOperation.OFF, "照明をオフにしてください。", "照明をオフにしないで",
    )

    @Test
    fun layaLightingHomophoneUsesTheRegisteredFullOnSignal() = verifyLayaLightingTransport(
        PanasonicLightingOperation.FULL_ON, "照明を全頭にしてください。", "照明を全頭にしないで",
    )

    @Test
    fun layaLightingOnWithoutParticleUsesTheRegisteredOnSignal() = verifyLayaLightingTransport(
        PanasonicLightingOperation.PREFERRED_ON, "照明オンにして。", "照明オンにしないで",
    )

    @Test
    fun layaLightingOnWithParticleUsesTheRegisteredOnSignal() = verifyLayaLightingTransport(
        PanasonicLightingOperation.PREFERRED_ON, "照明をオンにして。", "照明をオンにしないで",
    )

    @Test fun fiveBrightnessStepsPostExactlyFiveRegisteredSignalsWithoutInference() = verifyBrightnessSteps(PanasonicLightingOperation.BRIGHTER)
    @Test fun fiveDimmingStepsPostExactlyFiveRegisteredSignalsWithoutInference() = verifyBrightnessSteps(PanasonicLightingOperation.DIMMER)

    @Test fun automaticPercentSetupUsesMeasuredChangesAndRegistersWithoutManualDimmingMessages() = verifyAutomaticPercentSetup(19, 6)
    @Test fun automaticPercentSetupCompletesARealisticRangeBeyondFiftyThreePresses() = verifyAutomaticPercentSetup(64, 20)
    @Test fun automaticPercentSetupRereadsTheRecordedHighLuxTransientInsteadOfStoppingAtThreeSends() = verifyAutomaticPercentSetup(112, 35, recordedNoisyStart = true)

    private fun verifyAutomaticPercentSetup(measuredSteps: Int, seventyPercentDimming: Int, recordedNoisyStart: Boolean = false) {
        val operations = listOf(PanasonicLightingOperation.FULL_ON, PanasonicLightingOperation.DIMMER, PanasonicLightingOperation.BRIGHTER)
        RemoteControlRemoTransportInstrumentedTest.LoopbackRemo(panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38)).use { remo ->
            val context = checkNotNull(isolatedContext)
            val remotes = InfraredRemoteStore(context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE))
            remotes.save(listOf(
                IrRemoteDevice("auto-light", "照明", "照明", operations.map { operation ->
                    IrRemoteAction(operation.name, operation.label, panasonicLightingSignal(operation, 1, 38), IrPlaybackMode.ORIGINAL,
                        signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
                }, RemoteModel.PANASONIC_HK9488.id)), expected = remotes.load())
            val settings = InfraredTransmitSettingsStore(context)
            settings.save(InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, remo.origin))
            val store = AndroidLightingPercentStore(context)
            val closed = AtomicBoolean()
            fixture.configureLayaTest(apiFactory = { active -> createAndroidRemoteControlApi(context, active) },
                trial = LayaHomeTrialBindings(LayaTrialMode.LIGHTING, classify = { error("Automatic setup must not call Laya") },
                    transmitSnapshot = { infraredTransmitSnapshot(settings.load()) }),
                newModel = { error("Automatic setup must not load a model") }, percentStore = store,
                luxMeterFactory = { object : LightingLuxMeter {
                    private var noisyFullReturned = false
                    private var noisyDimReturned = false
                    override suspend fun readStable(): LightingLuxReading {
                        var level = if (recordedNoisyStart) measuredSteps else 0
                        var dimCalls = 0
                        remo.posts.forEach { post ->
                            level = when (RemoSignal.parse(post.body)) {
                                panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38) -> 0
                                panasonicLightingSignal(PanasonicLightingOperation.DIMMER, 1, 38) -> {
                                    dimCalls++
                                    if (recordedNoisyStart && dimCalls == 1) level else (level + 1).coerceAtMost(measuredSteps)
                                }
                                panasonicLightingSignal(PanasonicLightingOperation.BRIGHTER, 1, 38) -> (level - 1).coerceAtLeast(0)
                                else -> error("Unexpected IR command")
                            }
                        }
                        if (recordedNoisyStart) {
                            val last = remo.posts.lastOrNull()?.let { RemoSignal.parse(it.body) }
                            if (last == panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38) && !noisyFullReturned) {
                                noisyFullReturned = true
                                return LightingLuxReading(484.9875183105469, 4.589996337890625, 0.54)
                            }
                            if (last == panasonicLightingSignal(PanasonicLightingOperation.DIMMER, 1, 38) && level > 0 && !noisyDimReturned) {
                                noisyDimReturned = true
                                return LightingLuxReading(482.01751708984375, 2.868743896484375, 0.54)
                            }
                            return LightingLuxReading(486.0 - level * 461.0 / measuredSteps, 0.05, 0.54)
                        }
                        return LightingLuxReading(200.0 - level * 190.0 / measuredSteps)
                    }
                    override fun close() { closed.set(true) }
                } })
            show(); send("照明の％設定を自動で始めて")
            try { awaitPhase(InlineRemoteControlPhase.COMPLETED, timeoutMs = 90_000) }
            catch (error: Exception) { throw AssertionError("Auto setup posts=${remo.posts.size}, result=${fixture.cards().lastOrNull()?.message}, metadata=${fixture.cards().lastOrNull()?.remoteControlCardMetadata()}", error) }
            val calibrationPosts = measuredSteps + 7 + if (recordedNoisyStart) 1 else 0
            assertEquals(calibrationPosts, remo.posts.size)
            assertTrue(closed.get())
            assertEquals(measuredSteps, AndroidLightingPercentStore(context).read("auto-light")!!.calibratedSteps)
            assertTrue(fixture.cards().single().message.contains("自動登録が完了"))
            assertEquals(panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38), RemoSignal.parse(remo.posts.last().body))
            send("照明を70%にして"); awaitPhase(InlineRemoteControlPhase.COMPLETED, timeoutMs = 30_000)
            assertEquals(calibrationPosts + 1 + seventyPercentDimming, remo.posts.size)
            assertEquals(listOf(panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38)) +
                List(seventyPercentDimming) { panasonicLightingSignal(PanasonicLightingOperation.DIMMER, 1, 38) }, remo.posts.drop(calibrationPosts).map { RemoSignal.parse(it.body) })
            assertEquals(0, fixture.models.get()); assertEquals(0, fixture.modelCalls.get())
            assertTrue(fixture.normalMessages.isEmpty())
        }
    }

    @Test fun automaticPercentSetupCanStopDuringMeasurementAndRestoresTheScreenWithoutSending() {
        val operations = listOf(PanasonicLightingOperation.FULL_ON, PanasonicLightingOperation.DIMMER, PanasonicLightingOperation.BRIGHTER)
        fixture.devices = listOf(IrRemoteDevice("auto-light", "照明", "照明", operations.map { operation ->
            IrRemoteAction(operation.name, operation.label, panasonicLightingSignal(operation, 1, 38), IrPlaybackMode.ORIGINAL,
                signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
        }, RemoteModel.PANASONIC_HK9488.id))
        fixture.configurePercentCalibration(10)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val closed = AtomicBoolean()
        val previousBrightness = compose.activity.window.attributes.screenBrightness
        fixture.configureLuxMeter { object : LightingLuxMeter {
            override suspend fun readStable(): LightingLuxReading { entered.complete(Unit); release.await(); return LightingLuxReading(200.0) }
            override fun close() { closed.set(true) }
        } }
        try {
            show(); send("照明の％設定を自動で始めて")
            compose.waitUntil(5_000) { entered.isCompleted && compose.activity.window.attributes.screenBrightness == 0.12f }
            compose.onNodeWithTag(CANCEL).assertIsDisplayed().performClick()
            awaitPhase(InlineRemoteControlPhase.CANCELLED)
            compose.waitUntil(5_000) { closed.get() && compose.activity.window.attributes.screenBrightness == previousBrightness }
            assertTrue(fixture.signals.isEmpty())
            assertEquals(10, fixture.bindings.lightingPercentStore!!.read("auto-light")!!.calibratedSteps)
            assertEquals(0, fixture.models.get())
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitForIdle(); assertTrue(fixture.signals.isEmpty())
        } finally { release.complete(Unit) }
    }

    @Test fun percentCalibrationThenSeventyPercentUsesTheAndroidRemoTransportWithoutInference() {
        RemoteControlRemoTransportInstrumentedTest.LoopbackRemo(panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38)).use { remo ->
            val context = checkNotNull(isolatedContext)
            val operations = listOf(PanasonicLightingOperation.FULL_ON, PanasonicLightingOperation.DIMMER, PanasonicLightingOperation.OFF)
            val remotes = InfraredRemoteStore(context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE))
            remotes.save(listOf(
                IrRemoteDevice("percent-light", "照明", "照明", operations.map { operation ->
                    IrRemoteAction(operation.name, operation.label, panasonicLightingSignal(operation, 1, 38), IrPlaybackMode.ORIGINAL,
                        signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
                }, RemoteModel.PANASONIC_HK9488.id)), expected = remotes.load())
            val settings = InfraredTransmitSettingsStore(context)
            settings.save(InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, remo.origin))
            val store = AndroidLightingPercentStore(context)
            fixture.configureLayaTest(apiFactory = { active -> createAndroidRemoteControlApi(context, active) },
                trial = LayaHomeTrialBindings(LayaTrialMode.LIGHTING, classify = { error("Percent must not call Laya") },
                    transmitSnapshot = { infraredTransmitSnapshot(settings.load()) }),
                newModel = { error("Percent must not load a model") }, percentStore = store)
            show()
            send("照明の明るさを70％にして"); awaitPhase(InlineRemoteControlPhase.COMPLETED)
            assertEquals(0, remo.posts.size)
            assertTrue(fixture.cards().last().message.contains("％設定を始めて"))
            send("照明の％設定を始めて"); awaitPhase(InlineRemoteControlPhase.COMPLETED)
            assertEquals(1, remo.posts.size)
            assertEquals(panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38), RemoSignal.parse(remo.posts.first().body))
            repeat(2) { send("照明を10回暗くして"); awaitPhase(InlineRemoteControlPhase.COMPLETED) }
            assertEquals(21, remo.posts.size)
            send("照明の％設定を完了して"); awaitPhase(InlineRemoteControlPhase.COMPLETED)
            assertEquals(21, remo.posts.size)
            assertEquals(19, AndroidLightingPercentStore(context).read("percent-light")!!.calibratedSteps)
            send("照明の明るさを７０％にして"); awaitPhase(InlineRemoteControlPhase.COMPLETED)
            assertEquals(28, remo.posts.size)
            assertEquals(listOf(panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38)) +
                List(6) { panasonicLightingSignal(PanasonicLightingOperation.DIMMER, 1, 38) },
                remo.posts.drop(21).map { RemoSignal.parse(it.body) })
            assertTrue(fixture.cards().last().message.contains("70％目安"))
            assertTrue(fixture.cards().last().remoteControlCardMetadata()?.remoReceipt == InlineRemoteControlRemoReceipt.ACCEPTED)
            send("照明の明るさを最小にして"); awaitPhase(InlineRemoteControlPhase.COMPLETED, timeoutMs = 20_000)
            assertEquals(48, remo.posts.size)
            assertEquals(listOf(panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38)) +
                List(19) { panasonicLightingSignal(PanasonicLightingOperation.DIMMER, 1, 38) },
                remo.posts.drop(28).map { RemoSignal.parse(it.body) })
            assertTrue(fixture.cards().last().message.contains("5％目安"))
            assertEquals(19, AndroidLightingPercentStore(context).read("percent-light")!!.calibratedSteps)
            send("照明の明るさを0％にして"); awaitPhase(InlineRemoteControlPhase.COMPLETED)
            assertEquals(49, remo.posts.size)
            assertEquals(panasonicLightingSignal(PanasonicLightingOperation.OFF, 1, 38), RemoSignal.parse(remo.posts.last().body))
            assertTrue(fixture.cards().last().message.contains("0％（消灯）"))
            assertTrue(fixture.normalMessages.isEmpty())
            assertEquals(0, fixture.models.get()); assertEquals(0, fixture.modelCalls.get())
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitForIdle(); assertEquals(49, remo.posts.size)
        }
    }

    @Test fun compatibleAcHalfDegreesUseTheSelectedRemoWithoutCloudOrInference() {
        val initial = ToshibaAcState(true, ToshibaAcMode.HEAT, 27.0, ToshibaAcFan.QUIET)
        RemoteControlRemoTransportInstrumentedTest.LoopbackRemo(toshibaAcSignal(initial)).use { remo ->
            val context = checkNotNull(isolatedContext)
            val remotes = InfraredRemoteStore(context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE))
            remotes.save(listOf(IrRemoteDevice("half-degree-ac", "エアコン", "エアコン", emptyList(), RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)), expected = remotes.load())
            val settings = InfraredTransmitSettingsStore(context)
            settings.save(InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, remo.origin))
            val bindings = NatureCloudAcStopStore(context)
            bindings.save("half-degree-ac", "46aa444d-610e-44b5-8d0d-e1fbdc1bdc51", "nature-fake-half-degree-fixture-token")
            val bindingRevision = bindings.load("half-degree-ac")!!.revision
            bindings.preferCompatibleIr("half-degree-ac", true)
            val states = ToshibaAcStateStore(context)
            states.save("half-degree-ac", ToshibaAcSavedState(initial, initial))
            fixture.configureLayaTest(apiFactory = { active -> createAndroidRemoteControlApi(context, active) },
                trial = LayaHomeTrialBindings(LayaTrialMode.LIGHTING, classify = { error("Typed AC must not call Laya") },
                    transmitSnapshot = { infraredTransmitSnapshot(settings.load()) }),
                newModel = { error("Typed AC must not load a model") })
            show()
            for ((index, item) in listOf("エアコンを27.5℃にして" to 27.5,
                "エアコンの温度を0.5℃下げて" to 27.0, "エアコンの温度を1段上げて" to 27.5).withIndex()) {
                send(item.first); awaitPhase(InlineRemoteControlPhase.COMPLETED)
                assertEquals(index + 1, remo.posts.size)
                val canonical = toshibaAcSignal(initial.copy(temperatureC = item.second))
                assertEquals(canonical.copy(data = canonical.data.dropLast(1)), RemoSignal.parse(remo.posts.last().body))
                assertEquals(item.second, states.get("half-degree-ac").desired.temperatureC, 0.0)
            }
            assertTrue(fixture.normalMessages.isEmpty())
            assertEquals(0, fixture.models.get()); assertEquals(0, fixture.modelCalls.get())
            assertEquals(bindingRevision, bindings.load("half-degree-ac")!!.revision)
            assertEquals(InfraredTransmitSource.NATURE_REMO, settings.load().source)
        }
    }

    @Test fun heatingAndTemperatureCommandsSendOnceOnDeviceAndOnYasakaniWithCodexOnOrOff() {
        val context = checkNotNull(isolatedContext)
        val ac = IrRemoteDevice("lami-ac", "ラミエアコン", "エアコン", emptyList(), RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
        var heating = ToshibaAcState(true, ToshibaAcMode.HEAT, 26.5, ToshibaAcFan.QUIET)
        val settings = SettingsPreferences(context)
        val transmitSettings = InfraredTransmitSettingsStore(context)
        val classifierInputs = CopyOnWriteArrayList<String>()
        RemoteControlRemoTransportInstrumentedTest.LoopbackRemo(toshibaAcSignal(heating)).use { remo ->
            val devices = InfraredRemoteStore(context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE))
            devices.save(listOf(ac), expected = devices.load())
            ToshibaAcStateStore(context).save(ac.id, ToshibaAcSavedState(heating.copy(power = false, mode = ToshibaAcMode.COOL)))
            transmitSettings.save(InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, remo.origin))
            fixture.configureLayaTest(apiFactory = { active -> createAndroidRemoteControlApi(context, active) },
                trial = LayaHomeTrialBindings(LayaTrialMode.LIGHTING, classify = { command ->
                    classifierInputs += command
                    LayaDecision.DEVICE_ACTION
                }, transmitSnapshot = { infraredTransmitSnapshot(transmitSettings.load()) }),
                newModel = { error("A direct heating command must not load a generative model") })
            show()

            val phrases = listOf("エアコン暖房をオンにして。", "オッケー！ラミエアコン暖房をオンにして。")
            var expectedPosts = 0
            for (codex in listOf(null, false, true)) {
                if (codex != null) {
                    runBlocking {
                        settings.saveRemoteProvider(RemoteProvider.YASAKANI)
                        settings.saveInferenceTarget(InferenceTarget.SERVER)
                        settings.saveCodexEnabled(codex)
                    }
                    val header = "YASAKANI · Codex ${if (codex) "ON" else "OFF"}"
                    compose.waitUntil(5_000) { compose.onAllNodesWithText(header).fetchSemanticsNodes().isNotEmpty() }
                }
                for (phrase in phrases) {
                    send(phrase)
                    awaitPhase(InlineRemoteControlPhase.COMPLETED)
                    assertEquals(phrase, ++expectedPosts, remo.posts.size)
                    assertEquals(toshibaAcSignal(heating).data.dropLast(1), RemoSignal.parse(remo.posts.last().body).data)
                }
                send("エアコン暖房1度上げて。")
                awaitPhase(InlineRemoteControlPhase.COMPLETED)
                heating = heating.copy(temperatureC = heating.temperatureC + 1.0)
                assertEquals(++expectedPosts, remo.posts.size)
                assertEquals(toshibaAcSignal(heating).data.dropLast(1), RemoSignal.parse(remo.posts.last().body).data)
                assertTrue(fixture.cards().last().message.contains("${heating.temperatureC}℃"))
            }
            val expectedClassification = listOf("エアコンを暖房にして", "エアコンを暖房にして", "エアコンの温度を1度上げて")
            assertEquals(List(3) { expectedClassification }.flatten(), classifierInputs.toList())
            assertTrue(fixture.normalMessages.isEmpty())
        }
    }

    @Test fun roomTemperatureReturnsTheSensorReadingAndSpeaksWithoutInferenceOrIr() {
        val reads = AtomicInteger()
        fixture.configureLayaTest(apiFactory = fixture::api,
            trial = LayaHomeTrialBindings(LayaTrialMode.LIGHTING, classify = { error("Room query must not call Laya") },
                transmitSnapshot = { InfraredTransmitSnapshot() }), newModel = { error("Room query must not load a model") })
        fixture.configureRoomTemperature {
            reads.incrementAndGet()
            RoomTemperatureReply("Nature Remoの最新の記録では、室温は24.7℃です。\n取得時刻：2026年11月28日 21時42分0秒\nセンサー記録：2026年11月28日 21時40分0秒", true)
        }
        fixture.enableResultSpeech()
        show(); send("今の室温は何度ですか"); awaitPhase(InlineRemoteControlPhase.COMPLETED)
        val row = fixture.cards().single()
        assertTrue(row.message.contains("室温は24.7℃"))
        assertTrue(row.message.contains("取得時刻")); assertTrue(row.message.contains("センサー記録"))
        assertTrue(row.remoteControlCardMetadata()!!.roomTemperature)
        assertFalse(row.remoteControlCardMetadata()!!.writeAttempted || row.remoteControlCardMetadata()!!.emitted)
        compose.onNodeWithText("Nature Remoの室温").assertIsDisplayed()
        assertEquals(1, reads.get()); assertEquals(1, fixture.spokenResults.size)
        assertTrue(fixture.spokenResults.single().contains("24.7"))
        assertTrue(fixture.normalMessages.isEmpty()); assertTrue(fixture.signals.isEmpty())
        assertEquals(0, fixture.models.get()); assertEquals(0, fixture.modelCalls.get()); assertEquals(0, fixture.stateWrites.get())
        saveNativeScreenshot("home-room-temperature.png")
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle(); assertEquals(1, reads.get()); assertEquals(1, fixture.spokenResults.size)
    }

    @Test fun chatTimerStartsWithARealReceiptAndItsStopButtonCancelsTheCountdownWithoutInference() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val registered = CopyOnWriteArrayList<ChatTimerRecord>()
        val pending = java.util.concurrent.ConcurrentHashMap<String, ChatTimerRecord>()
        val alarms = object : ChatTimerAlarms {
            override fun allowed() = true
            override fun register(record: ChatTimerRecord) { registered += record; pending[record.id] = record }
            override fun cancel(id: String) { pending.remove(id) }
        }
        val alerts = object : ChatTimerNotifications {
            override fun allowed() = true
            override fun show(record: ChatTimerRecord, audible: Boolean) = error("Not due")
            override fun dismiss(id: String) = Unit
            override fun active(id: String) = false
        }
        val timers = ChatTimers(context, alarms, alerts, { 1000 }, { 1_800_000_000_000 }, { 1 },
            context.cacheDir.resolve("timer-home-${UUID.randomUUID()}"))
        fixture.configureLayaTest(apiFactory = fixture::api,
            trial = LayaHomeTrialBindings(LayaTrialMode.LIGHTING, classify = { error("Timer must not call Laya") },
                transmitSnapshot = { InfraredTransmitSnapshot() }), newModel = { error("Timer must not load a model") })
        fixture.configureChatTimers(timers)
        fixture.enableResultSpeech()
        show(); send("40分測って"); awaitPhase(InlineRemoteControlPhase.COMPLETED)
        val metadata = fixture.cards().single().remoteControlCardMetadata()!!
        assertTrue(metadata.timer); assertFalse(metadata.emitted || metadata.writeAttempted)
        assertEquals(1, registered.size); assertEquals(1, pending.size)
        compose.waitUntil(5000) { compose.onAllNodesWithTag("chat-timer-remaining").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("chat-timer-remaining").assertTextContains("40:00")
        compose.onNodeWithText("家電操作").assertDoesNotExist()
        compose.waitUntil(5000) { fixture.spokenResults.size == 1 }
        assertTrue(fixture.spokenResults.single().contains("40分のタイマーを開始しました"))
        assertEquals(0, fixture.models.get()); assertEquals(0, fixture.modelCalls.get()); assertTrue(fixture.signals.isEmpty())
        saveNativeScreenshot("home-chat-timer.png")
        compose.onNodeWithTag("chat-timer-stop").performClick()
        compose.waitUntil(5000) { timers.records().single().status == ChatTimerStatus.CANCELLED }
        compose.waitUntil(5000) { compose.onAllNodesWithText("停止済み").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("chat-timer-status").assertTextContains("停止済み")
        assertTrue(pending.isEmpty()); assertEquals(1, registered.size)
    }

    @Test fun currentLocationUsesAndroidReadoutWithoutInferenceAndSpeaksOnlyThePlaceAndAccuracy() {
        val reads = AtomicInteger()
        val release = fixture.release()
        fixture.configureLayaTest(apiFactory = fixture::api,
            trial = LayaHomeTrialBindings(LayaTrialMode.LIGHTING, classify = { error("Location must not call Laya") },
                transmitSnapshot = { InfraredTransmitSnapshot() }), newModel = { error("Location must not load a model") })
        fixture.configureCurrentLocation {
            reads.incrementAndGet(); release.await()
            currentLocationReply(CurrentLocationFix(12.345678, -45.678901, 18f, 1_795_921_200_000, 500, "gps", false), "検査県検査市")
        }
        fixture.enableResultSpeech()
        show(); send("ここどこ？")
        compose.waitUntil(5_000) { reads.get() == 1 && fixture.cards().lastOrNull()?.remoteControlCardMetadata()?.phase == InlineRemoteControlPhase.WORKING }
        compose.onNodeWithTag(STATUS).assertTextContains("現在地を取得中", substring = true)
        val openMap = compose.onNodeWithText("Google マップで開く")
        openMap.assertDoesNotExist()
        val launchedMap = AtomicReference<Intent>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_VIEW || intent.data?.host != "www.google.com") return null
                launchedMap.set(intent)
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            release.complete(Unit); awaitPhase(InlineRemoteControlPhase.COMPLETED)
            compose.onNodeWithText("開くと、この地点の座標をGoogle マップに渡します。").assertIsDisplayed()
            assertNull(launchedMap.get())
            openMap.assertIsDisplayed().performClick()
            compose.waitUntil(5_000) { launchedMap.get() != null }
            assertEquals("https://www.google.com/maps/search/?api=1&query=12.345678%2C-45.678901", launchedMap.get().data.toString())
        } finally {
            instrumentation.removeMonitor(monitor)
        }
        val row = fixture.cards().single()
        assertTrue(row.message.contains("検査県検査市")); assertTrue(row.message.contains("12.345678"))
        val metadata = row.remoteControlCardMetadata()!!
        assertTrue(metadata.currentLocation); assertFalse(metadata.emitted || metadata.writeAttempted)
        compose.onNodeWithText("Androidの現在地").assertIsDisplayed()
        assertEquals(1, reads.get()); assertEquals(1, fixture.spokenResults.size)
        assertTrue(fixture.spokenResults.single().contains("検査県検査市"))
        assertTrue(fixture.spokenResults.single().contains("半径およそ18メートルです。"))
        assertFalse(fixture.spokenResults.single().contains("12.345678"))
        assertTrue(fixture.normalMessages.isEmpty()); assertTrue(fixture.signals.isEmpty())
        assertEquals(0, fixture.models.get()); assertEquals(0, fixture.modelCalls.get()); assertEquals(0, fixture.stateWrites.get())
        saveNativeScreenshot("home-current-location.png")
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle(); assertEquals(1, reads.get()); assertEquals(1, fixture.spokenResults.size)
    }

    @Test fun currentLocationPermissionFailureShowsSettingsHelpWithoutGuessingAPlace() {
        fixture.configureCurrentLocation {
            CurrentLocationReply("現在地を取得するには、位置情報の利用を許可してください。", false, LOCATION_PERMISSION_NEEDED)
        }
        fixture.enableResultSpeech()
        show(); send("今どこ？"); awaitPhase(InlineRemoteControlPhase.FAILED)
        val row = fixture.cards().single()
        assertTrue(row.remoteControlCardMetadata()!!.currentLocation)
        compose.onNodeWithText("Androidの現在地").assertIsDisplayed()
        compose.onNodeWithText("アプリの権限を開く").assertIsDisplayed()
        compose.onNodeWithText("Google マップで開く").assertDoesNotExist()
        assertFalse(row.message.contains("緯度")); assertFalse(row.message.contains("Nature Remo"))
        assertEquals(1, fixture.spokenResults.size)
        assertTrue(fixture.normalMessages.isEmpty()); assertTrue(fixture.signals.isEmpty()); assertEquals(0, fixture.models.get())
        saveNativeScreenshot("home-current-location-permission.png")
    }

    @Test fun explicitGpsInformationWaitsForTheSatelliteReaderWithoutUsingTheNetworkReader() {
        val reads = AtomicInteger()
        val release = fixture.release()
        fixture.configureCurrentLocation { error("GPS must not be substituted with the automatic/network reader") }
        fixture.configureGpsLocation {
            reads.incrementAndGet(); release.await()
            currentLocationReply(CurrentLocationFix(12.345678, -45.678901, 8f, 1_795_921_200_000, 100, "gps", false), "検査県検査市")
        }
        fixture.enableResultSpeech()
        show(); send("GPS情報も取得出来ますか")
        compose.waitUntil(5_000) { reads.get() == 1 && fixture.cards().lastOrNull()?.remoteControlCardMetadata()?.phase == InlineRemoteControlPhase.WORKING }
        compose.onNodeWithTag("inline-remote-control-message").assertTextContains("GPS衛星", substring = true)
        compose.onNodeWithTag("inline-remote-control-message").assertTextContains("40秒", substring = true)
        compose.onNodeWithTag(STATUS).assertTextContains("現在地を取得中", substring = true)
        compose.onNodeWithText("家電を操作中").assertDoesNotExist()
        saveNativeScreenshot("home-gps-only-working.png")
        release.complete(Unit); awaitPhase(InlineRemoteControlPhase.COMPLETED)
        val row = fixture.cards().single()
        assertTrue(row.message.contains("測位：GPS")); assertTrue(row.remoteControlCardMetadata()!!.currentLocation)
        assertEquals(1, reads.get()); assertEquals(1, fixture.spokenResults.size)
        assertTrue(fixture.signals.isEmpty()); assertTrue(fixture.normalMessages.isEmpty()); assertEquals(0, fixture.models.get())
        saveNativeScreenshot("home-gps-only-location.png")
    }

    @Test fun roomHumidityReturnsTheCorrectSensorAndSpeaksWithoutInferenceOrIr() {
        val reads = AtomicInteger()
        val release = fixture.release()
        fixture.configureLayaTest(apiFactory = fixture::api,
            trial = LayaHomeTrialBindings(LayaTrialMode.LIGHTING, classify = { error("Humidity query must not call Laya") },
                transmitSnapshot = { InfraredTransmitSnapshot() }), newModel = { error("Humidity query must not load a model") })
        fixture.configureRoomHumidity {
            reads.incrementAndGet(); release.await()
            RoomSensorReply("Nature Remoの最新の記録では、湿度は54％です。\n取得時刻：2026年11月28日 22時30分0秒\nセンサー記録：2026年11月28日 22時25分0秒", true)
        }
        fixture.enableResultSpeech()
        show(); send("今の湿度は何パーセントですか")
        compose.waitUntil(5_000) { fixture.cards().lastOrNull()?.remoteControlCardMetadata()?.phase == InlineRemoteControlPhase.WORKING }
        compose.onNodeWithTag(STATUS).assertTextContains("湿度を取得中")
        release.complete(Unit); awaitPhase(InlineRemoteControlPhase.COMPLETED)
        compose.waitUntil(5_000) { fixture.spokenResults.size == 1 }
        val row = fixture.cards().single()
        assertTrue(row.message.contains("湿度は54％")); assertFalse(row.message.contains("室温"))
        assertTrue(row.message.contains("取得時刻")); assertTrue(row.message.contains("センサー記録"))
        val metadata = row.remoteControlCardMetadata()!!
        assertTrue(metadata.roomHumidity); assertFalse(metadata.roomTemperature || metadata.emitted || metadata.writeAttempted)
        compose.onNodeWithText("Nature Remoの湿度").assertIsDisplayed()
        assertEquals(1, reads.get()); assertTrue(fixture.spokenResults.single().contains("54"))
        assertTrue(fixture.normalMessages.isEmpty()); assertTrue(fixture.signals.isEmpty())
        assertEquals(0, fixture.models.get()); assertEquals(0, fixture.modelCalls.get()); assertEquals(0, fixture.stateWrites.get())
        saveNativeScreenshot("home-room-humidity.png")
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle(); assertEquals(1, reads.get()); assertEquals(1, fixture.spokenResults.size)
    }

    @Test fun compatibleAcUsesTheRetainedPresetForStopAndCombinedSettings() {
        val device = IrRemoteDevice("hybrid-ac", "エアコン", "エアコン", emptyList(), RemoteModel.TOSHIBA_RG10J5_B3H_BGJ.id)
        val running = ToshibaAcState(true, ToshibaAcMode.HEAT, 27.5, ToshibaAcFan.QUIET)
        val saved = AtomicReference(ToshibaAcSavedState(running, running))
        val sends = CopyOnWriteArrayList<ToshibaAcState>()
        val classified = CopyOnWriteArrayList<String>()
        val snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, "http://127.0.0.1:9/messages")
        val coordinator = RemoteControlCoordinator()
        val cloud = RemoteControlCloudAc("retained-link", prepareState = { state -> { sends += state } },
            prepareFixedButton = { error("Unexpected fixed button") }, compatibleStateIr = true)
        fixture.configureLayaTest(apiFactory = { active -> RemoteControlApi(RemoteControlPorts(
            loadDevices = { listOf(device) }, capabilities = { PhoneIrCapabilities(false, emptyList()) },
            transmit = { error("The preset must not use phone IR") },
            loadAcState = { saved.get() }, saveAcState = { _, state -> saved.set(state) },
            loadAcAuxState = { error("Unexpected auxiliary state read") },
            saveAcAuxState = { _, _ -> error("Unexpected auxiliary state write") },
            isRequestValid = active, transmitSnapshot = { snapshot },
            transmitRouted = { _, _ -> error("The preset must not post a raw signal") }, cloudAc = { cloud },
        ), coordinator) }, trial = LayaHomeTrialBindings(LayaTrialMode.LIGHTING,
            classify = { text ->
                classified += text
                LayaDecision.DEVICE_ACTION
            }, transmitSnapshot = { snapshot }),
            newModel = { error("A typed AC command must not load a model") })
        show(); send("エアコンを停止して"); awaitPhase(InlineRemoteControlPhase.COMPLETED)
        val stopped = running.copy(power = false)
        assertEquals(listOf(stopped), sends)
        assertEquals(ToshibaAcSavedState(stopped, stopped), saved.get())
        assertEquals(InlineRemoteControlRemoReceipt.CLOUD_ACCEPTED, fixture.cards().single().remoteControlCardMetadata()?.remoReceipt)

        send("エアコン暖房27°cにして、それから風量を弱にして。")
        compose.waitUntil(5_000) { fixture.cards().size == 2 }
        awaitPhase(InlineRemoteControlPhase.COMPLETED)
        val heated = running.copy(temperatureC = 27.0, fan = ToshibaAcFan.MEDIUM)
        assertEquals(listOf(stopped, heated), sends)
        assertEquals(ToshibaAcSavedState(heated, heated), saved.get())
        val reply = fixture.cards().last()
        assertEquals(InlineRemoteControlRemoReceipt.CLOUD_ACCEPTED, reply.remoteControlCardMetadata()?.remoReceipt)
        assertTrue(reply.message.contains("暖房・27.0℃・風量3段階目"))
        assertEquals(listOf("エアコンを停止して", "エアコン暖房27°cにして、それから風量を弱にして"), classified)
        assertTrue(fixture.normalMessages.isEmpty())
        assertEquals(0, fixture.models.get()); assertEquals(0, fixture.modelCalls.get())
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle(); assertEquals(2, sends.size)
    }

    @Test fun percentAdjustmentCanStopAfterTheAnchorAndOneDimWithoutSendingTheRest() {
        val operations = listOf(PanasonicLightingOperation.FULL_ON, PanasonicLightingOperation.DIMMER)
        fixture.devices = listOf(IrRemoteDevice("percent-light", "照明", "照明", operations.map { operation ->
            IrRemoteAction(operation.name, operation.label, panasonicLightingSignal(operation, 1, 38), IrPlaybackMode.ORIGINAL,
                signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
        }, RemoteModel.PANASONIC_HK9488.id))
        fixture.configurePercentCalibration(19)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        fixture.onTransmit = { if (fixture.signals.size == 2) { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) } }
        try {
            show(); send("照明を70%にして")
            compose.waitUntil(5_000) { entered.count == 0L }
            compose.onNodeWithTag(CANCEL).assertIsDisplayed().performClick()
            release.countDown()
            awaitPhase(InlineRemoteControlPhase.INTERRUPTED)
            assertEquals(2, fixture.signals.size)
            assertTrue(fixture.cards().single().message.contains("残り5回は送信していません"))
            assertTrue(fixture.cards().single().message.contains("指定した明るさになったことは確認できません"))
            assertEquals(0, fixture.models.get())
        } finally { release.countDown() }
    }

    private fun verifyBrightnessSteps(operation: PanasonicLightingOperation) {
        val signal = panasonicLightingSignal(operation, 1, 38)
        RemoteControlRemoTransportInstrumentedTest.LoopbackRemo(signal).use { remo ->
            val context = checkNotNull(isolatedContext)
            val remotes = InfraredRemoteStore(context.getSharedPreferences(InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE))
            remotes.save(listOf(
                IrRemoteDevice("brightness-light", "照明", "照明", listOf(
                    IrRemoteAction(operation.name, operation.label, signal, IrPlaybackMode.ORIGINAL,
                        signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)), RemoteModel.PANASONIC_HK9488.id)), expected = remotes.load())
            val settings = InfraredTransmitSettingsStore(context)
            settings.save(InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, remo.origin))
            fixture.configureLayaTest(apiFactory = { active -> createAndroidRemoteControlApi(context, active) },
                trial = LayaHomeTrialBindings(LayaTrialMode.LIGHTING, classify = { error("Brightness must not call Laya") },
                    transmitSnapshot = { infraredTransmitSnapshot(settings.load()) }),
                newModel = { error("Brightness must not load a model") })
            show()
            val command = if (operation == PanasonicLightingOperation.BRIGHTER) "照明を5つ明るくして" else "照明を五段階暗くして"
            send(command)
            awaitPhase(InlineRemoteControlPhase.COMPLETED)
            assertEquals(5, remo.posts.size)
            assertTrue(remo.posts.all { RemoSignal.parse(it.body) == signal })
            assertTrue(fixture.cards().single().message.contains("信号5回"))
            assertTrue(fixture.cards().single().remoteControlCardMetadata()?.emitted == true)
            assertEquals(0, fixture.models.get()); assertEquals(0, fixture.modelCalls.get())
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitForIdle()
            assertEquals(5, remo.posts.size)
        }
    }

    @Test fun countedBrightnessCanStopAfterTwoPressesWithoutSendingTheRemainingThree() {
        val operation = PanasonicLightingOperation.BRIGHTER
        fixture.devices = listOf(IrRemoteDevice("brightness-light", "照明", "照明", listOf(IrRemoteAction("bright", operation.label,
            panasonicLightingSignal(operation, 1, 38), IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)),
            RemoteModel.PANASONIC_HK9488.id))
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        fixture.onTransmit = { if (fixture.signals.size == 2) { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) } }
        try {
            show(); send("照明を5つ明るくして")
            compose.waitUntil(5_000) { entered.count == 0L }
            compose.onNodeWithTag(CANCEL).assertIsDisplayed().performClick()
            release.countDown()
            awaitPhase(InlineRemoteControlPhase.INTERRUPTED)
            assertEquals(2, fixture.signals.size)
            assertTrue(fixture.cards().single().message.contains("残り3回は送信していません"))
            assertEquals(0, fixture.models.get())
        } finally { release.countDown() }
    }

    @Test
    fun unsupportedLightingWithoutParticleCannotReachNormalChatOrClaimASend() {
        show()
        send("照明レインボーにして")
        awaitPhase(InlineRemoteControlPhase.COMPLETED)
        assertTrue(fixture.cards().single().message.contains("実行していません"))
        assertFalse(fixture.cards().single().remoteControlCardMetadata()?.writeAttempted == true)
        assertFalse(fixture.cards().single().remoteControlCardMetadata()?.emitted == true)
        assertTrue(fixture.normalMessages.isEmpty())
        assertTrue(fixture.signals.isEmpty())
        assertEquals(0, fixture.models.get())
        assertEquals(0, fixture.modelCalls.get())
    }

    @Test
    fun layaLightingPreferredOnUsesTheRegisteredOrdinaryLightSignal() = verifyLayaLightingTransport(
        PanasonicLightingOperation.PREFERRED_ON, "ラミィ、照明を点灯にして", "照明を点灯しないで",
    )

    @Test
    fun layaLightingSleepRequiresConfirmationForTheRegisteredToggle() = verifyLayaLightingTransport(
        PanasonicLightingOperation.SLEEP_30, "照明のおやすみ30分ボタンを押して", "照明は30分後に消せますか？",
    )

    @Test
    fun layaLightingChannelSetupRequiresConfirmationEvenWhenClassifierSaysChat() = verifyLayaLightingTransport(
        PanasonicLightingOperation.CHANNEL_CONFIRM, "照明のチャンネルをCH1に確定して", "照明のチャンネルは何ですか？",
        decision = LayaDecision.LOCAL_LLM,
    )

    @Test
    fun layaLightingRemembersOnlyOptedInOperationAndReturnsToConfirmationAfterRevoke() = verifyLayaLightingTransport(
        PanasonicLightingOperation.OFF, "ラミィ、照明を消灯にして", "照明を消さないで", rememberApproval = true,
    )

    private fun verifyLayaLightingTransport(
        operation: PanasonicLightingOperation,
        request: String,
        nonCommand: String,
        rememberApproval: Boolean = false,
        decision: LayaDecision = LayaDecision.DEVICE_ACTION,
    ) {
        val signal = panasonicLightingSignal(operation, 1, 38)
        RemoteControlRemoTransportInstrumentedTest.LoopbackRemo(signal).use { remo ->
            val context = checkNotNull(isolatedContext)
            val store = InfraredRemoteStore(context.getSharedPreferences(
                InfraredRemoteStore.PREFERENCES_NAME, Context.MODE_PRIVATE,
            ))
            val actions = PanasonicLightingOperation.entries.map { saved ->
                IrRemoteAction(
                    "test-${saved.name}", saved.label, panasonicLightingSignal(saved, 1, 38), IrPlaybackMode.ORIGINAL,
                    signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE,
                )
            }
            store.save(listOf(IrRemoteDevice("test-light", "照明", "照明", actions, RemoteModel.PANASONIC_HK9488.id)), expected = store.load())
            val settings = InfraredTransmitSettingsStore(context)
            settings.save(InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, remo.origin))
            val events = CopyOnWriteArrayList<String>()
            val finishClassification = fixture.release()
            fixture.configureLayaTest(
                apiFactory = { active -> createAndroidRemoteControlApi(context, active) },
                trial = LayaHomeTrialBindings(LayaTrialMode.LIGHTING, classify = { text ->
                    events += "classified"
                    if (text != nonCommand) {
                        assertEquals(correctLightingCommandHomophones(request), text)
                        finishClassification.await()
                    }
                    decision
                }, transmitSnapshot = { infraredTransmitSnapshot(settings.load()) }),
                newModel = {
                    object : RemoteControlChatModel {
                        override suspend fun generate(prompt: String): String = error("Unexpected tool planning")

                        override suspend fun generateReply(prompt: String): String {
                            if (prompt.contains("送信はまだ")) {
                                events += "acknowledgment"
                            } else {
                                assertTrue(remo.posts.isNotEmpty())
                                assertTrue(prompt.contains("remo_http_accepted"))
                                events += "result"
                            }
                            return "{\"reply_index\":1}"
                        }
                    }
                },
            )
            show()
            send(nonCommand)
            compose.waitUntil(10_000) { fixture.normalMessages.size == 1 && events.size == 1 }
            assertEquals(listOf(nonCommand), fixture.normalMessages.toList())
            assertEquals(0, remo.posts.size)
            assertTrue(fixture.cards().isEmpty())
            events.clear()

            send(request)
            val confirm = compose.onNodeWithTag("laya-lighting-confirm")
            // The message uses a native markdown TextView nested in Compose.
            val accessibility = InstrumentationRegistry.getInstrumentation().uiAutomation
            compose.waitUntil(5_000) {
                fixture.cards().size == 1 && events.size == 1 &&
                    accessibility.rootInActiveWindow?.findAccessibilityNodeInfosByText(request)?.any {
                        it.isVisibleToUser && it.className == "android.widget.TextView" && it.text?.toString() == request
                    } == true
            }
            val id = fixture.cards().single().messageID
            assertEquals("", compose.onNodeWithTag(INPUT).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            assertEquals(1, fixture.messages().count { it.isSendbyMe && it.message == request })
            assertEquals(InlineRemoteControlPhase.WORKING, fixture.cards().single().remoteControlCardMetadata()?.phase)
            assertEquals(0, remo.posts.size)
            confirm.assertDoesNotExist()

            finishClassification.complete(Unit)
            compose.waitUntil(10_000) { confirm.fetchSemanticsNodesOrEmpty() }
            compose.onNodeWithText("操作：${operation.label} / CH1").assertIsDisplayed()
            val setup = operation == PanasonicLightingOperation.CHANNEL_CONFIRM
            val timer = operation == PanasonicLightingOperation.SLEEP_30
            val button = if (setup) "CH1の設定信号を送る" else "${operation.label}信号を送る"
            compose.onNodeWithText(button).assertIsDisplayed()
            assertEquals(listOf("classified", "acknowledgment"), events.toList())
            assertEquals(0, remo.posts.size)
            assertEquals(1, fixture.cards().size)
            assertEquals(id, fixture.cards().single().messageID)
            val remember = compose.onNodeWithTag("laya-lighting-remember-approval")
            if (setup || timer) remember.assertDoesNotExist() else remember.assertIsOff()
            if (rememberApproval) remember.performClick()
            confirm.assertIsDisplayed().performClick()
            compose.waitUntil(10_000) {
                fixture.cards().singleOrNull()?.remoteControlCardMetadata()?.phase == InlineRemoteControlPhase.COMPLETED
            }
            val row = fixture.cards().single()
            assertEquals(id, row.messageID)
            assertEquals(INLINE_REMO_ACCEPTED_STATUS, row.remoteControlCardMetadata()?.status)
            assertTrue(row.message.contains("Nature Remo") && row.message.contains("受け付けました"))
            assertFalse(row.message.contains("未確認"))
            assertTrue(row.message.contains(if (setup) "CH1のチャンネル設定" else operation.label))
            assertEquals(signal, RemoSignal.parse(remo.posts.single().body))
            assertEquals(listOf("classified", "acknowledgment", "result"), events.toList())

            val openDetails = "inline-remote-control-details"
            val detailsText = "inline-remote-control-detail-text"
            val expectedDetail = when {
                setup -> InlineRemoteControlRemoReceipt.CHANNEL_SETUP.applianceDetail
                timer -> InlineRemoteControlRemoReceipt.TIMER_TOGGLE.applianceDetail
                else -> InlineRemoteControlRemoReceipt.ACCEPTED.applianceDetail
            }
            compose.onNodeWithTag(LIST).performScrollToNode(hasTestTag(openDetails))
            compose.onNodeWithTag(detailsText).assertDoesNotExist()
            compose.onNodeWithTag(openDetails).performClick()
            compose.onNodeWithTag(LIST).performScrollToNode(hasTestTag(detailsText))
            compose.onNodeWithTag(detailsText).assertIsDisplayed().assertTextContains(expectedDetail, substring = true)
            compose.onNodeWithTag(LIST).performScrollToNode(hasTestTag(openDetails))
            compose.onNodeWithTag(openDetails).performClick()
            compose.onNodeWithTag(detailsText).assertDoesNotExist()

            val approvals = SparkLightingApprovalStore(context)
            if (!rememberApproval) {
                assertTrue(approvals.approvals().isEmpty())
                return@use
            }
            val saved = approvals.approvals().single()
            assertEquals("test-light", saved.deviceId)
            assertEquals("test-${operation.name}", saved.actionId)
            assertEquals("${operation.label} / CH1", saved.operationLabel)

            events.clear()
            send(request)
            compose.waitUntil(10_000) {
                fixture.cards().size == 2 && fixture.cards().last().remoteControlCardMetadata()?.phase == InlineRemoteControlPhase.COMPLETED
            }
            confirm.assertDoesNotExist()
            assertEquals(listOf("classified", "result"), events.toList())
            assertEquals(listOf(signal, signal), remo.posts.map { RemoSignal.parse(it.body) })

            assertTrue(approvals.revoke(saved))
            send(request)
            compose.waitUntil(10_000) { confirm.fetchSemanticsNodesOrEmpty() }
            assertEquals(2, remo.posts.size)
            compose.onNodeWithTag("laya-lighting-remember-approval").assertIsOff()
            compose.onNodeWithText("取り消す").performClick()
            awaitPhase(InlineRemoteControlPhase.CANCELLED)
        }
    }

    @Test fun directCommandUpdatesOnePersistedCardAndRecompositionOrResumeNeverResends() {
        val entered = CountDownLatch(1)
        val release = fixture.release()
        val first = AtomicBoolean(true)
        fixture.respond = { _, prompt ->
            if (first.compareAndSet(true, false)) {
                entered.countDown()
                withContext(NonCancellable) { release.await() }
            }
            fixture.plan(prompt, "書斎ライト")
        }
        show()
        send("ラミィ、書斎ライトを消灯にして")
        compose.waitUntil(5_000) { entered.count == 0L && fixture.cards().size == 1 }
        val workingId = fixture.cards().single().messageID
        assertEquals(InlineRemoteControlPhase.WORKING, fixture.cards().single().remoteControlCardMetadata()?.phase)
        revealStatus("確認中")
        release.complete(Unit)
        awaitPhase(InlineRemoteControlPhase.COMPLETED)
        revealStatus("送信処理済み")
        assertEquals(workingId, fixture.cards().single().messageID)
        val messages = fixture.messages()
        assertEquals(fixture.originalMessages, messages.take(fixture.originalMessages.size))
        assertEquals("ラミィ、書斎ライトを消灯にして", messages[messages.lastIndex - 1].message)
        assertTrue(messages[messages.lastIndex - 1].isSendbyMe)
        assertEquals(listOf(fixture.devices.first().actions.single().signal), fixture.signals.toList())
        assertEquals(1, fixture.models.get())
        assertEquals(3, fixture.modelCalls.get())
        assertEquals(1, fixture.finishedModels.get())
        assertEquals(1, fixture.replyCalls.get())
        assertTrue(fixture.cards().single().message.contains("消灯の信号を"))
        assertFalse(fixture.cards().single().message.contains("消灯しました"))
        compose.onNodeWithTag("inline-remote-control-reply").assertIsDisplayed()
        screenshotCompletedHome()
        compose.onNodeWithTag(INPUT).performTextInput("下書き") // Force an ordinary Home recomposition.
        compose.mainClock.advanceTimeBy(1_000)
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        assertEquals(1, fixture.signals.size)
        assertEquals(3, fixture.modelCalls.get())
        assertEquals(workingId, fixture.cards().single().messageID)
        assertEquals(1, fixture.replyCalls.get())
        assertEquals(0, fixture.stateWrites.get())
    }

    @Test fun explanationQuotationHypothesisAndNegationOnlyReachTheNormalChatBoundary() {
        show()
        val texts = listOf("照明を消す方法を教えて", "「照明を消して」を英語に翻訳して",
            "もし照明を消したらどうなる？", "照明を消さないで")
        texts.forEachIndexed { index, text ->
            send(text)
            compose.waitUntil(3_000) { fixture.normalMessages.size == index + 1 }
        }
        assertEquals(texts, fixture.normalMessages.toList())
        assertTrue(fixture.cards().isEmpty())
        assertTrue(fixture.signals.isEmpty())
        assertEquals(0, fixture.models.get())
        assertEquals(0, fixture.modelCalls.get())
        assertEquals(0, fixture.stateWrites.get())
    }

    @Test fun knownSonyVolumeDownSendsOnceFromTheComposerWithoutAnyModelCalls() {
        fixture.registerSonyTv(SonyTvOperation.VOLUME_UP, SonyTvOperation.VOLUME_DOWN)
        val classifications = AtomicInteger()
        fixture.configureLayaTest(
            apiFactory = fixture::api,
            trial = LayaHomeTrialBindings(LayaTrialMode.LIGHTING, classify = {
                classifications.incrementAndGet()
                LayaDecision.DEVICE_ACTION
            }, transmitSnapshot = { InfraredTransmitSnapshot() }),
            newModel = fixture.bindings.newModel,
        )
        fixture.enableResultSpeech()
        show()
        val request = "テレビの音量を下げて"
        send(request)
        awaitPhase(InlineRemoteControlPhase.COMPLETED)
        revealStatus("送信処理済み")
        compose.waitUntil(5_000) { fixture.spokenResults.size == 1 }

        assertEquals(listOf(sonyTvSignal(SonyTvOperation.VOLUME_DOWN)), fixture.signals.toList())
        assertEquals(1, fixture.messages().count { it.isSendbyMe && it.message == request })
        assertTrue(fixture.cards().single().message.contains("音量ダウン"))
        assertTrue(fixture.normalMessages.isEmpty())
        assertEquals(0, classifications.get())
        assertEquals(0, fixture.models.get())
        assertEquals(0, fixture.modelCalls.get())
        assertEquals(0, fixture.replyCalls.get())
        assertEquals(0, fixture.finishedModels.get())
        assertTrue(fixture.spokenResults.single().contains("音量ダウン"))
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        assertEquals(1, fixture.spokenResults.size)
    }

    @Test fun naturalTvPowerOffRequiresConfirmationAndCancellationNeverSends() {
        fixture.registerSonyTv(SonyTvOperation.POWER)
        show()

        val confirm = compose.onNodeWithText("電源を切り替える")
        val warning = compose.onNode(hasAnyAncestor(isDialog()) and hasText("テレビがついている場合だけ", substring = true))
        send("TVをオフにして")
        compose.waitUntil(5_000) { confirm.fetchSemanticsNodesOrEmpty() }
        warning.assertIsDisplayed()
        assertTrue(fixture.signals.isEmpty())
        assertEquals(0, fixture.models.get())
        compose.onNodeWithText("取り消す").assertIsDisplayed().performClick()
        awaitPhase(InlineRemoteControlPhase.CANCELLED)
        confirm.assertDoesNotExist()
        assertTrue(fixture.signals.isEmpty())

        send("テレビをオフにして")
        compose.waitUntil(5_000) { confirm.fetchSemanticsNodesOrEmpty() }
        warning.assertIsDisplayed()
        assertTrue(fixture.signals.isEmpty())
        assertEquals(0, fixture.models.get())
        confirm.assertIsDisplayed().performClick()
        awaitPhase(InlineRemoteControlPhase.COMPLETED)
        revealStatus("送信処理済み")

        assertEquals(listOf(sonyTvSignal(SonyTvOperation.POWER)), fixture.signals.toList())
        assertEquals(2, fixture.cards().size)
        val result = fixture.cards().last().message
        assertTrue(result.contains("電源"))
        assertFalse(result.contains("オフにしました"))
        assertTrue(fixture.normalMessages.isEmpty())
        assertEquals(0, fixture.models.get())
        assertEquals(0, fixture.modelCalls.get())
        assertEquals(0, fixture.replyCalls.get())
    }

    @Test fun naturalTvGuideCommandSendsTheGuideButtonWithoutCreatingAModel() {
        fixture.registerSonyTv(SonyTvOperation.GUIDE)
        show()
        send("テレビの番組表を開いて")
        awaitPhase(InlineRemoteControlPhase.COMPLETED)
        revealStatus("送信処理済み")

        assertEquals(listOf(sonyTvSignal(SonyTvOperation.GUIDE)), fixture.signals.toList())
        assertTrue(fixture.cards().single().message.contains("番組表"))
        assertTrue(fixture.normalMessages.isEmpty())
        assertEquals(0, fixture.models.get())
        assertEquals(0, fixture.replyCalls.get())
    }

    @Test fun unsupportedApplianceImperativeExplainsNoSendWithoutAClaimFromNormalChat() {
        show()
        send("書斎ライトを虹色にして")
        awaitPhase(InlineRemoteControlPhase.COMPLETED)
        revealStatus("送信なし")
        assertTrue(fixture.cards().single().message.contains("実行していません"))
        assertTrue(fixture.signals.isEmpty())
        assertTrue(fixture.normalMessages.isEmpty())
        assertEquals(0, fixture.models.get())
        assertEquals(0, fixture.replyCalls.get())
    }

    @Test fun timedLightingRequestReportsTheUnavailableSchedulerWithoutAnySendOrModel() {
        show()
        send("30分後に書斎ライトをオフにして")
        awaitPhase(InlineRemoteControlPhase.FAILED)
        revealStatus("予約なし")
        assertTrue(fixture.cards().single().message.contains("予約していません"))
        assertTrue(fixture.signals.isEmpty())
        assertTrue(fixture.normalMessages.isEmpty())
        assertEquals(0, fixture.models.get())
    }

    @Test fun lightingCountdownAndPoliteRemainingQueryUseTheSameDeadlineAfterBackgrounding() {
        val alarmManager = checkNotNull(compose.activity.getSystemService(AlarmManager::class.java))
        assumeTrue(alarmManager.canScheduleExactAlarms())
        val context = IsolatedHomeContext(compose.activity)
        val elapsed = java.util.concurrent.atomic.AtomicLong(SystemClock.elapsedRealtime())
        val epoch = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        val scheduler = fixture.configureScheduledLightingTest(context, elapsed::get, epoch::get)
        fixture.enableResultSpeech()
        try {
            show(); send("30分後に書斎ライトを消して")
            val confirm = compose.onNodeWithTag("remote-chat-permission-confirm")
            compose.waitUntil(5000) { confirm.fetchSemanticsNodesOrEmpty() }
            confirm.performClick()
            awaitPhase(InlineRemoteControlPhase.COMPLETED)
            val original = scheduler.records().single()
            compose.waitUntil(5000) { compose.onAllNodesWithTag("scheduled-lighting-off-remaining").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("scheduled-lighting-off-remaining").assertTextContains("残り 30:00")
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            elapsed.addAndGet(20 * 60_000L + 15_000)
            epoch.addAndGet(20 * 60_000L + 15_000)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(5000) {
                compose.onAllNodesWithText("残り 09:45").fetchSemanticsNodes().isNotEmpty()
            }
            send("あと何分ですか")
            compose.waitUntil(5000) { fixture.cards().size == 2 && fixture.cards().last().message.contains("残り9分45秒") }
            assertEquals(original.id, fixture.cards().last().remoteControlCardMetadata()?.scheduledLightingOffId)
            assertEquals(original, scheduler.records().single())
            assertTrue(fixture.cards().last().message.contains("確認時刻"))
            compose.waitUntil(5000) { fixture.spokenResults.size == 2 }
            assertTrue(fixture.spokenResults.last().contains("残り9分45秒"))
            assertFalse(fixture.spokenResults.last().contains("30分"))
            compose.onNodeWithTag(LIST).performScrollToNode(hasText("残り 09:45"))
            saveNativeScreenshot("home-lighting-remaining.png")
            assertTrue(fixture.signals.isEmpty()); assertTrue(fixture.normalMessages.isEmpty())
            assertEquals(0, fixture.models.get()); assertEquals(0, fixture.modelCalls.get()); assertEquals(0, fixture.replyCalls.get())
        } finally {
            compose.runOnUiThread { visible.value = false }
            compose.waitForIdle()
            scheduler.records().filter { it.status == ScheduledLightingOffStatus.SCHEDULED }.forEach { check(scheduler.cancel(it.id)) }
            context.deleteOwnedState()
        }
    }

    @Test fun oneRecognizedTimedZentoUtteranceRegistersExactlyOneFullOnReservationWithoutInferenceOrSending() {
        assumeTrue(checkNotNull(compose.activity.getSystemService(AlarmManager::class.java)).canScheduleExactAlarms())
        val context = IsolatedHomeContext(compose.activity)
        val elapsed = java.util.concurrent.atomic.AtomicLong(SystemClock.elapsedRealtime())
        val epoch = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        fixture.devices = listOf(fixture.devices.first().copy(name = "照明", actions = ScheduledLightingOperation.entries.map { op ->
            IrRemoteAction("schedule-${op.name}", op.label, panasonicLightingSignal(op.signalOperation, 1, 38),
                IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
        }))
        val scheduler = fixture.configureScheduledLightingTest(context, elapsed::get, epoch::get)
        fixture.enableResultSpeech()
        val recognized = ChatLiveSpeechTranscript().finish(listOf("2分後に照明を全頭にして。"))!!
        try {
            show(); send(recognized)
            val confirm = compose.onNodeWithTag("remote-chat-permission-confirm")
            compose.waitUntil(5000) { confirm.fetchSemanticsNodesOrEmpty() }; confirm.performClick()
            awaitPhase(InlineRemoteControlPhase.COMPLETED)
            val record = scheduler.records().single()
            assertEquals(ScheduledLightingOperation.FULL_ON, record.operation)
            val saved = org.json.JSONObject(context.noBackupFilesDir.resolve("scheduled-lighting-off.json").readText())
                .getJSONArray("records").getJSONObject(0)
            assertEquals("schedule-FULL_ON", saved.getString("actionId"))
            assertEquals(epoch.get() + 120_000L, record.triggerAtEpochMs)
            assertEquals(120_000L, scheduler.remaining(record))
            assertEquals(1, fixture.messages().count { it.isSendbyMe && it.message == recognized })
            assertEquals(1, fixture.cards().size)
            assertEquals(record.id, fixture.cards().single().remoteControlCardMetadata()?.scheduledLightingOffId)
            compose.waitUntil(5000) { fixture.spokenResults.size == 1 }
            assertTrue(fixture.spokenResults.single().contains("全灯"))
            compose.onNodeWithTag(LIST).performScrollToNode(hasText("照明の全灯予約"))
            compose.onNodeWithText("照明の全灯予約").assertIsDisplayed()
            compose.onNodeWithText("残り 02:00").assertIsDisplayed()
            saveNativeScreenshot("home-single-timed-zento-full-on.png")
            compose.onNodeWithTag(LIST).performScrollToNode(hasTestTag("scheduled-lighting-off-cancel"))
            compose.onNodeWithTag("scheduled-lighting-off-cancel").performClick()
            compose.waitUntil(5000) { scheduler.records().single().status == ScheduledLightingOffStatus.CANCELLED }
            assertTrue(fixture.signals.isEmpty()); assertTrue(fixture.normalMessages.isEmpty())
            assertEquals(0, fixture.models.get()); assertEquals(0, fixture.modelCalls.get()); assertEquals(0, fixture.replyCalls.get())
        } finally {
            compose.runOnUiThread { visible.value = false }; compose.waitForIdle()
            scheduler.records().filter { it.status == ScheduledLightingOffStatus.SCHEDULED }.forEach { check(scheduler.cancel(it.id)) }
            context.deleteOwnedState()
        }
    }

    @Test fun aBareNineRegistersTheNextClockOccurrenceAndAnExplicitTomorrowAlsoCancelsWithoutInference() {
        assumeTrue(checkNotNull(compose.activity.getSystemService(AlarmManager::class.java)).canScheduleExactAlarms())
        val context = IsolatedHomeContext(compose.activity)
        val elapsed = java.util.concurrent.atomic.AtomicLong(SystemClock.elapsedRealtime())
        val epoch = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        val zone = java.time.ZoneId.systemDefault()
        val now = java.time.Instant.ofEpochMilli(epoch.get()).atZone(zone)
        val expected = listOf(now.toLocalDate(), now.toLocalDate().plusDays(1)).flatMap { day ->
            listOf(9, 21).map { hour -> day.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli() }
        }.filter { it > epoch.get() }.minOrNull()!!
        fixture.devices = listOf(fixture.devices.first().copy(name = "照明", actions = ScheduledLightingOperation.entries.map { op ->
            IrRemoteAction("schedule-${op.name}", op.label, panasonicLightingSignal(op.signalOperation, 1, 38),
                IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
        }))
        val scheduler = fixture.configureScheduledLightingTest(context, elapsed::get, epoch::get)
        fixture.enableResultSpeech()
        try {
            show(); send("9時に照明を点灯にして。")
            val confirm = compose.onNodeWithTag("remote-chat-permission-confirm")
            compose.waitUntil(5000) { confirm.fetchSemanticsNodesOrEmpty() }; confirm.performClick()
            awaitPhase(InlineRemoteControlPhase.COMPLETED)
            val on = scheduler.records().single()
            assertTrue(on.absolute); assertEquals(expected, on.triggerAtEpochMs)
            assertEquals(ScheduledLightingOperation.ON, on.operation)
            assertTrue(fixture.cards().single().message.contains(android.text.format.DateFormat.format("M/d HH:mm", expected)))
            val left = chatTimerCountdown(expected - epoch.get())
            compose.waitUntil(5000) { compose.onAllNodesWithText("残り $left").fetchSemanticsNodes().isNotEmpty() }
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            epoch.addAndGet(minOf(10 * 60_000L, (expected - epoch.get()) / 2))
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            val adjusted = chatTimerCountdown(expected - epoch.get())
            compose.waitUntil(5000) { compose.onAllNodesWithText("残り $adjusted").fetchSemanticsNodes().isNotEmpty() }
            saveNativeScreenshot("home-clock-lighting-reservation.png")
            send("照明の点灯予約を止めて")
            compose.waitUntil(5000) { fixture.cards().size == 2 && fixture.cards().last().message.contains("取り消しました") && scheduler.records().single().status == ScheduledLightingOffStatus.CANCELLED }
            awaitPhase(InlineRemoteControlPhase.COMPLETED)
            send("明日の午前9時7分に照明を全灯にして")
            compose.waitUntil(5000) { confirm.fetchSemanticsNodesOrEmpty() }; confirm.performClick()
            compose.waitUntil(5000) { scheduler.records().size == 2 && fixture.cards().size == 3 && fixture.cards().last().message.contains("予約しました") }
            val full = scheduler.records().single { it.operation == ScheduledLightingOperation.FULL_ON }
            val tomorrow = now.toLocalDate().plusDays(1).atTime(9, 7).atZone(zone).toInstant().toEpochMilli()
            assertTrue(full.absolute); assertEquals(tomorrow, full.triggerAtEpochMs)
            send("照明予約を全部止めて")
            compose.waitUntil(5000) { fixture.cards().size == 4 && scheduler.records().all { it.status == ScheduledLightingOffStatus.CANCELLED } }
            assertTrue(fixture.signals.isEmpty()); assertTrue(fixture.normalMessages.isEmpty())
            assertEquals(0, fixture.models.get()); assertEquals(0, fixture.modelCalls.get()); assertEquals(0, fixture.replyCalls.get())
        } finally {
            compose.runOnUiThread { visible.value = false }; compose.waitForIdle()
            scheduler.records().filter { it.status == ScheduledLightingOffStatus.SCHEDULED }.forEach { check(scheduler.cancel(it.id)) }
            context.deleteOwnedState()
        }
    }

    @Test fun chatCancellationStopsTheRequestedLightingReservationsWithoutInferenceOrStoppingANormalTimer() {
        assumeTrue(checkNotNull(compose.activity.getSystemService(AlarmManager::class.java)).canScheduleExactAlarms())
        val context = IsolatedHomeContext(compose.activity)
        val elapsed = java.util.concurrent.atomic.AtomicLong(SystemClock.elapsedRealtime())
        val epoch = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        fixture.devices = listOf(fixture.devices.first().copy(name = "照明", actions = ScheduledLightingOperation.entries.map { op ->
            IrRemoteAction("schedule-${op.name}", op.label, panasonicLightingSignal(op.signalOperation, 1, 38),
                IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
        }))
        val scheduler = fixture.configureScheduledLightingTest(context, elapsed::get, epoch::get)
        val timers = ChatTimers(context, object : ChatTimerAlarms {
            override fun allowed() = true
            override fun register(record: ChatTimerRecord) = Unit
            override fun cancel(id: String) = Unit
        }, object : ChatTimerNotifications {
            override fun allowed() = true
            override fun show(record: ChatTimerRecord, audible: Boolean) = error("Not due")
            override fun dismiss(id: String) = Unit
            override fun active(id: String) = false
        }, elapsed::get, epoch::get, { 1 }, context.cacheDir.resolve("normal-timer"))
        val normalId = timers.start(40 * 60_000L).timerId!!
        fixture.configureChatTimers(timers)
        fixture.enableResultSpeech()
        try {
            show(); send("10分後に照明を点灯にして")
            val confirm = compose.onNodeWithTag("remote-chat-permission-confirm")
            compose.waitUntil(5000) { confirm.fetchSemanticsNodesOrEmpty() }; confirm.performClick()
            awaitPhase(InlineRemoteControlPhase.COMPLETED)
            val on = scheduler.records().single()
            val device = fixture.bindings.apiFactory { false }.catalog().devices.single()
            val action = device.actions.single { isScheduledLightingAction(device, it, ScheduledLightingOperation.OFF) }
            val off = scheduler.schedule(scheduler.prepare(30, device.id, action.id, device.revision).getOrThrow()).getOrThrow()
            send("照明の点灯予約を止めて")
            compose.waitUntil(5000) { fixture.cards().size == 2 && fixture.cards().last().message.contains("点灯予約1件を取り消しました") }
            assertTrue(fixture.cards().last().remoteControlCardMetadata()!!.lightingCancellation)
            assertEquals(ScheduledLightingOffStatus.CANCELLED, scheduler.records().single { it.id == on.id }.status)
            assertEquals(ScheduledLightingOffStatus.SCHEDULED, scheduler.records().single { it.id == off.id }.status)
            compose.waitUntil(5000) { compose.onAllNodesWithText("予約を取り消しました").fetchSemanticsNodes().size >= 2 }
            compose.onAllNodesWithTag("scheduled-lighting-off-remaining").assertCountEquals(0)
            compose.waitUntil(5000) { fixture.spokenResults.size == 2 }
            assertTrue(fixture.spokenResults.last().contains("点灯予約1件を取り消しました"))
            compose.onNodeWithText("家電操作").assertDoesNotExist()
            compose.onNodeWithTag(LIST).performScrollToNode(hasText("予約を取り消しました"))
            saveNativeScreenshot("home-reservation-chat-cancel.png")
            send("照明予約を止めて")
            compose.waitUntil(5000) { fixture.cards().size == 3 && fixture.cards().last().message.contains("消灯予約1件を取り消しました") }
            assertTrue(scheduler.records().all { it.status == ScheduledLightingOffStatus.CANCELLED })
            assertEquals(ChatTimerStatus.RUNNING, timers.records().single { it.id == normalId }.status)
            elapsed.addAndGet(31 * 60_000L)
            scheduler.dispatch(on.id); scheduler.dispatch(off.id)
            assertTrue(fixture.signals.isEmpty()); assertTrue(fixture.normalMessages.isEmpty())
            assertEquals(0, fixture.models.get()); assertEquals(0, fixture.modelCalls.get()); assertEquals(0, fixture.replyCalls.get())
        } finally {
            compose.runOnUiThread { visible.value = false }; compose.waitForIdle()
            scheduler.records().filter { it.status == ScheduledLightingOffStatus.SCHEDULED }.forEach { check(scheduler.cancel(it.id)) }
            timers.stop(all = true)
            context.deleteOwnedState()
        }
    }

    @Test fun reportedTenMinuteLightingOnRegistersCountsAndCancelsWithoutInferenceOrImmediateSend() {
        val alarmManager = checkNotNull(compose.activity.getSystemService(AlarmManager::class.java))
        assumeTrue(alarmManager.canScheduleExactAlarms())
        val context = IsolatedHomeContext(compose.activity)
        val elapsed = java.util.concurrent.atomic.AtomicLong(SystemClock.elapsedRealtime())
        val epoch = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        fixture.devices = listOf(fixture.devices.first().copy(name = "照明", actions = ScheduledLightingOperation.entries.map { op ->
            IrRemoteAction("schedule-${op.name}", op.label, panasonicLightingSignal(op.signalOperation, 1, 38),
                IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)
        }))
        val scheduler = fixture.configureScheduledLightingTest(context, elapsed::get, epoch::get)
        fixture.enableResultSpeech()
        try {
            show(); send("10分後に照明を点灯にして")
            val confirm = compose.onNodeWithTag("remote-chat-permission-confirm")
            compose.waitUntil(5000) { confirm.fetchSemanticsNodesOrEmpty() }
            assertTrue(scheduler.records().isEmpty()); assertTrue(fixture.signals.isEmpty())
            confirm.performClick()
            awaitPhase(InlineRemoteControlPhase.COMPLETED)
            val record = scheduler.records().single()
            assertEquals(ScheduledLightingOperation.ON, record.operation)
            assertEquals(ScheduledLightingOffStatus.SCHEDULED, record.status)
            assertTrue(fixture.cards().single().message.contains("の点灯を"))
            compose.waitUntil(5000) { compose.onAllNodesWithText("残り 10:00").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("照明の点灯予約").assertIsDisplayed()
            compose.onNodeWithText("照明の消灯予約").assertDoesNotExist()
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            elapsed.addAndGet(135_000L); epoch.addAndGet(135_000L)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(5000) { compose.onAllNodesWithText("残り 07:45").fetchSemanticsNodes().isNotEmpty() }
            send("点灯まであと何分ですか")
            compose.waitUntil(5000) { fixture.cards().size == 2 && fixture.cards().last().message.contains("点灯まで、残り7分45秒") }
            assertEquals(record.id, fixture.cards().last().remoteControlCardMetadata()?.scheduledLightingOffId)
            compose.waitUntil(5000) { fixture.spokenResults.size == 2 }
            assertTrue(fixture.spokenResults.last().contains("点灯まで、残り7分45秒"))
            compose.onNodeWithTag(LIST).performScrollToNode(hasText("残り 07:45"))
            saveNativeScreenshot("home-scheduled-lighting-on.png")
            compose.onNodeWithTag(LIST).performScrollToNode(hasTestTag("scheduled-lighting-off-cancel"))
            compose.onAllNodesWithTag("scheduled-lighting-off-cancel")[0].performClick()
            compose.waitUntil(5000) { scheduler.records().single().status == ScheduledLightingOffStatus.CANCELLED }
            assertTrue(fixture.signals.isEmpty()); assertTrue(fixture.normalMessages.isEmpty())
            assertEquals(0, fixture.models.get()); assertEquals(0, fixture.modelCalls.get()); assertEquals(0, fixture.replyCalls.get())
        } finally {
            compose.runOnUiThread { visible.value = false }
            compose.waitForIdle()
            scheduler.records().filter { it.status == ScheduledLightingOffStatus.SCHEDULED }.forEach { check(scheduler.cancel(it.id)) }
            context.deleteOwnedState()
        }
    }

    @Test fun timedLightingRequestRegistersAndCancelsWithoutSending() {
        val alarmManager = checkNotNull(compose.activity.getSystemService(AlarmManager::class.java))
        assumeTrue("This device must grant exact alarm access to exercise reservation registration.",
            alarmManager.canScheduleExactAlarms())
        val context = IsolatedHomeContext(compose.activity)
        val scheduler = fixture.configureScheduledLightingTest(context)
        fixture.enableResultSpeech()
        try {
            show()
            val request = "1440分後に書斎ライトを消して"
            send(request)
            val confirm = compose.onNodeWithTag("remote-chat-permission-confirm")
            compose.waitUntil(5_000) { confirm.fetchSemanticsNodesOrEmpty() }
            assertTrue(scheduler.records().isEmpty())
            assertTrue(fixture.signals.isEmpty())
            confirm.assertIsDisplayed().performClick()

            awaitPhase(InlineRemoteControlPhase.COMPLETED)
            val row = fixture.cards().single()
            val record = scheduler.records().single()
            assertEquals(record.id, row.remoteControlCardMetadata()?.scheduledLightingOffId)
            assertEquals(ScheduledLightingOffStatus.SCHEDULED, record.status)
            assertEquals("書斎ライト", record.deviceName)
            assertTrue(record.triggerAtEpochMs > System.currentTimeMillis() + 23 * 3_600_000L)
            assertEquals(1, fixture.messages().count { it.isSendbyMe && it.message == request })
            assertTrue(fixture.signals.isEmpty())
            compose.waitUntil(5_000) { fixture.spokenResults.size == 1 }
            assertTrue(fixture.spokenResults.single().contains("予約しました"))

            val cancelTag = "scheduled-lighting-off-cancel"
            val cancel = compose.onNodeWithTag(cancelTag)
            compose.waitUntil(5_000) { cancel.fetchSemanticsNodesOrEmpty() }
            compose.onNodeWithTag(LIST).performScrollToNode(hasTestTag(cancelTag))
            compose.onNodeWithText("予約済み").assertIsDisplayed()
            cancel.assertIsDisplayed().performClick()
            compose.waitUntil(5_000) { scheduler.records().single().status == ScheduledLightingOffStatus.CANCELLED }
            compose.waitUntil(5_000) {
                compose.onNodeWithText("予約を取り消しました").fetchSemanticsNodesOrEmpty()
            }
            compose.onNodeWithText("予約を取り消しました").assertIsDisplayed()
            cancel.assertDoesNotExist()
            assertEquals(row.messageID, fixture.cards().single().messageID)
            assertTrue(fixture.signals.isEmpty())
            assertTrue(fixture.normalMessages.isEmpty())
            assertEquals(0, fixture.models.get())
            assertEquals(1, fixture.spokenResults.size)
        } finally {
            compose.runOnUiThread { visible.value = false }
            compose.waitForIdle()
            scheduler.records().filter { it.status == ScheduledLightingOffStatus.SCHEDULED }.forEach {
                check(scheduler.cancel(it.id))
            }
            context.deleteOwnedState()
        }
    }

    @Test fun cancelRejectsALatePlanAndKeepsTheSameNeutralHistoryRow() {
        val entered = CountDownLatch(1)
        val release = fixture.release()
        fixture.respond = { _, prompt ->
            entered.countDown()
            withContext(NonCancellable) { release.await() }
            fixture.plan(prompt, "書斎ライト")
        }
        show()
        send("書斎ライトを消して")
        compose.waitUntil(5_000) { entered.count == 0L && fixture.cards().size == 1 }
        val id = fixture.cards().single().messageID
        compose.onNodeWithTag(LIST).performScrollToNode(hasTestTag(CANCEL))
        compose.onNodeWithTag(CANCEL).assertIsDisplayed().performClick()
        revealStatus("中止・送信なし")
        assertTrue(fixture.signals.isEmpty())
        release.complete(Unit)
        awaitPhase(InlineRemoteControlPhase.CANCELLED)
        compose.waitUntil(5_000) { fixture.finishedModels.get() == 1 && !RemoteControlChatModelLease.busy.value }
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        assertEquals(id, fixture.cards().single().messageID)
        assertEquals(1, fixture.models.get())
        assertEquals(1, fixture.modelCalls.get())
        assertEquals(0, fixture.signals.size)
        assertEquals(0, fixture.stateWrites.get())
    }

    @Test fun typedClarificationContinuesOnlyThePendingOperationAndSendsToTheNamedBedroom() {
        fixture.respond = { request, prompt ->
            if (request == 1) JSONObject().put("question", "書斎ライトと寝室照明のどちらですか？").toString()
            else fixture.plan(prompt, "寝室照明")
        }
        show()
        send("照明を消して")
        awaitPhase(InlineRemoteControlPhase.QUESTION)
        revealStatus("確認が必要・送信なし")
        assertTrue(fixture.signals.isEmpty())
        send("寝室")
        compose.waitUntil(5_000) { fixture.cards().size == 2 &&
            fixture.cards().last().remoteControlCardMetadata()?.phase == InlineRemoteControlPhase.COMPLETED }
        revealStatus("送信処理済み")
        val cards = fixture.cards()
        assertEquals(InlineRemoteControlPhase.QUESTION, cards.first().remoteControlCardMetadata()?.phase)
        assertEquals(listOf(fixture.devices[1].actions.single().signal), fixture.signals.toList())
        assertEquals(listOf("照明を消して", "寝室"), fixture.messages().drop(fixture.originalMessages.size)
            .filter { it.isSendbyMe }.map { it.message })
        assertEquals(2, fixture.models.get())
        assertEquals(4, fixture.modelCalls.get())
        assertTrue(fixture.normalMessages.isEmpty())
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        assertEquals(1, fixture.signals.size)
        assertEquals(0, fixture.stateWrites.get())
    }

    @Test
    fun explicitWebSearchAndSearchModeNeverDispatchAnApplianceCommand() {
        val queries = CopyOnWriteArrayList<String>()
        val gate = CompletableDeferred<Unit>()
        val bindings = WebSearchHomeBindings(
            search = { request ->
                queries.add(request.query)
                gate.await()
                WebSearchSnapshot(request.query, listOf(WebSearchHit("資料", "https://example.org/reference", "説明文")))
            },
            pageReader = WebSearchPageReader { _, _ -> error("Cancelled query must not read a page") },
        )
        show(webSearchBindings = bindings)
        val explicit = "照明を消してについてネットで調べて"
        send(explicit)
        compose.waitUntil(5_000) { queries.size == 1 }
        compose.onNodeWithTag("web-search-cancel").performClick()
        compose.onNodeWithTag(INPUT).assertTextContains(explicit)
        compose.onNodeWithTag("chat-web-search-toggle").performClick()
        send("照明を消して")
        compose.waitUntil(5_000) { queries.size == 2 }
        compose.onNodeWithTag("web-search-cancel").performClick()
        compose.onNodeWithTag(INPUT).assertTextContains("照明を消して")
        assertEquals(listOf("照明 消し方", "照明 消し方"), queries.toList())
        assertTrue(fixture.signals.isEmpty())
        assertTrue(fixture.normalMessages.isEmpty())
        assertEquals(0, fixture.models.get())
        assertEquals(fixture.originalMessages, fixture.messages())
        gate.complete(Unit)
    }

    @Test
    fun strataSearchUsesTheSamePanelAndCancelsWithoutSubmittingToTheModel() {
        fixture.configureServerSearch()
        val queries = CopyOnWriteArrayList<String>()
        val gate = CompletableDeferred<Unit>()
        show(webSearchBindings = WebSearchHomeBindings(
            search = { request ->
                queries.add(request.query)
                gate.await()
                WebSearchSnapshot(request.query, listOf(WebSearchHit("資料", "https://example.org/reference", "説明文")))
            },
            pageReader = WebSearchPageReader { _, _ -> error("Cancelled search must not extract") },
        ))
        compose.waitUntil(5_000) { fixture.viewModel.inferenceTarget.value == InferenceTarget.SERVER }
        compose.runOnIdle { fixture.viewModel.applyInitialSelectedModel("shared-search-fixture") }
        compose.waitUntil(5_000) { fixture.viewModel.selectedModel.value == "shared-search-fixture" && enabled(INPUT) }
        compose.onNodeWithTag("chat-web-search-toggle").assertIsEnabled()
        val explicit = "鶴岡の名産をネットで調べて"
        send(explicit)
        compose.waitUntil(5_000) { queries.size == 1 }
        compose.onNodeWithTag("web-search-cancel").performClick()
        compose.onNodeWithTag(INPUT).assertTextContains(explicit)
        compose.onNodeWithTag("chat-web-search-toggle").performClick()
        send("照明の操作方法")
        compose.waitUntil(5_000) { queries.size == 2 }
        compose.onNodeWithTag("web-search-cancel").performClick()
        compose.onNodeWithTag(INPUT).assertTextContains("照明の操作方法")
        assertEquals(listOf("鶴岡 名産", "照明 操作方法"), queries.toList())
        assertTrue(fixture.signals.isEmpty())
        assertTrue(fixture.normalMessages.isEmpty())
        assertEquals(fixture.originalMessages, fixture.messages())
        gate.complete(Unit)
    }

    @Test fun calendarScheduleWordingWithAnImageOpensRegistrationInsteadOfTheNormalModel() {
        val context = requireNotNull(isolatedContext)
        val image = createCalendarComposerTestImage(context, "さくらクリニック")
        try {
            show(activityResultRegistryOwner = CalendarImagePickerTestOwner(image))
            attachCalendarComposerImage()
            send("カレンダーに予定して下さい。")
            compose.waitUntil(15_000) {
                compose.onAllNodesWithTag("calendar-schedule-dialog").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("calendar-start-date").assertTextContains("2026-12-19")
            compose.onNodeWithTag("calendar-start-time").assertTextContains("09:30")
            compose.onNodeWithTag("calendar-end-time").assertTextContains("10:30")
            compose.onNodeWithTag("calendar-facility-preview").assertIsDisplayed()
            val preview = context.cacheDir.resolve("calendar-name-previews").listFiles().orEmpty().single()
            val message = fixture.messages().single { it.isSendbyMe && it.message == "カレンダーに予定して下さい。" }
            val attachment = File(URI(requireNotNull(message.attachmentUriString)))
            assertEquals(context.filesDir.resolve("chat_attachments"), attachment.parentFile)
            assertTrue(attachment.isFile)
            assertTrue(context.cacheDir.resolve("calendar-ocr-sources").listFiles().orEmpty().isEmpty())
            assertTrue(fixture.normalMessages.isEmpty())
            assertEquals(0, fixture.models.get())
            assertEquals(0, fixture.modelCalls.get())
            assertTrue(fixture.signals.isEmpty())
            saveNativeScreenshot("home-calendar-schedule-wording.png")
            compose.onNodeWithText("キャンセル").performClick()
            compose.waitUntil(5_000) {
                !preview.exists() && compose.onAllNodesWithTag("calendar-schedule-dialog").fetchSemanticsNodes().isEmpty()
            }
            assertTrue(attachment.isFile)
            assertTrue(context.contentResolver.openInputStream(image)?.use { it.read() != -1 } == true)
            assertTrue(fixture.messages().any { it.messageID == message.messageID && it.attachmentUriString == message.attachmentUriString })
            assertTrue(fixture.messages().none { !it.isSendbyMe && it.message.contains("保存しました") })
        } finally { context.contentResolver.delete(image, null, null) }
    }

    @Test fun travelTimeTextOpensRegistrationBeforeTheSelectedServerModel() {
        fixture.configureServerSearch()
        show()
        val today = LocalDate.now()
        val date = YearMonth.from(today).atDay(19).let { if (it < today) it.plusMonths(1) else it }
        send("8時45分から9時30分まで移動時間を入れてください。19日。")
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("calendar-schedule-dialog").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("calendar-title").assertTextContains("移動時間")
        compose.onNodeWithTag("calendar-start-date").assertTextContains(date.toString())
        compose.onNodeWithTag("calendar-start-time").assertTextContains("08:45")
        compose.onNodeWithTag("calendar-end-time").assertTextContains("09:30")
        assertTrue(fixture.normalMessages.isEmpty())
        assertEquals(0, fixture.models.get())
        assertEquals(0, fixture.modelCalls.get())
        assertTrue(fixture.signals.isEmpty())
        saveNativeScreenshot("home-calendar-travel-time-text.png")
        compose.onNodeWithText("キャンセル").performClick()
        compose.waitForIdle()
        assertTrue(fixture.messages().none { !it.isSendbyMe && it.message.contains("保存しました") })
    }

    @Test fun calendarDateQuestionsReadTheSavedAppointmentWithoutCallingTheNormalModel() {
        verifyCalendarDateQuestions(speechEnabled = false)
    }

    @Test fun weeklyCalendarQuestionsReadGoogleEventsBeforeTheSelectedServerModel() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("calendarProviderSandbox") == "true")
        assumeTrue(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(hasCalendarPermissions(context))
        fixture.configureServerSearch()
        val monday = LocalDate.now().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val weeks = listOf("今週", "来週", "再来週")
        val sandbox = runBlocking { CalendarProviderTestSandbox.create(context) }
        try {
            runBlocking {
                weeks.forEachIndexed { index, label ->
                    val date = monday.plusWeeks(index.toLong()).toString()
                    sandbox.store.save(sandbox.id, CalendarAppointmentDraft("照会テスト（$label）", date, "09:30", date, "10:30",
                        ZoneId.systemDefault().id, "テスト会場", "Googleカレンダーから読み取ったメモ").event())
                }
            }
            fixture.enableResultSpeech()
            show()
            weeks.forEachIndexed { index, label ->
                val previous = fixture.messages().size
                val prompt = "${label}の予定は?"
                send(prompt)
                compose.waitUntil(15_000) {
                    fixture.messages().drop(previous).any { !it.isSendbyMe && it.message.contains("照会テスト（$label）") }
                }
                val newRows = fixture.messages().drop(previous)
                assertEquals(1, newRows.count { it.isSendbyMe && it.message == prompt })
                val reply = newRows.single { !it.isSendbyMe }.message
                val from = monday.plusWeeks(index.toLong())
                assertTrue(reply, reply.contains("${from.year}年${from.monthValue}月${from.dayOfMonth}日"))
                assertTrue(reply, reply.contains("テスト会場"))
                assertTrue(reply, reply.contains("Googleカレンダーから読み取ったメモ"))
                weeks.filter { it != label }.forEach { assertFalse(reply, reply.contains("照会テスト（$it）")) }
                compose.waitUntil(5_000) { fixture.spokenResults.size == index + 1 }
                assertTrue(fixture.spokenResults.last().contains("照会テスト（$label）"))
            }
            assertTrue(fixture.normalMessages.isEmpty())
            assertEquals(0, fixture.models.get())
            assertEquals(0, fixture.modelCalls.get())
            assertTrue(fixture.signals.isEmpty())
            compose.onNodeWithTag(LIST).performScrollToIndex(fixture.messages().lastIndex)
            saveNativeScreenshot("home-calendar-weekly-read-result.png")
        } finally { sandbox.close() }
    }

    @Test fun calendarReadToolPreservesTheRequestedWeekAndLeavesSearchMode() {
        fixture.configureServerSearch()
        show()
        compose.onNodeWithTag("chat-web-search-toggle").performClick()
        compose.onNodeWithTag(INPUT).performTextInput("再来週")
        compose.onNode(hasContentDescription("Tools")).performClick()
        compose.onNodeWithTag("calendar-read-compose").assertIsEnabled().performClick()
        compose.onNodeWithTag(INPUT).assertTextContains("再来週\nGoogleカレンダーの予定を教えて")
        compose.onNode(hasContentDescription("DuckDuckGoで検索")).assertIsDisplayed()
        compose.onNodeWithTag(SEND).assertIsEnabled()
        assertEquals(fixture.originalMessages, fixture.messages())
        assertTrue(fixture.normalMessages.isEmpty())
    }

    @Test fun liveCalendarQuestionsReadSyncedEventsWithoutSendingThemToTheServerModel() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("calendarProviderSandbox") == "true")
        assumeTrue(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(hasCalendarPermissions(context))
        val zone = ZoneId.systemDefault()
        val nextMonday = LocalDate.now(zone).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).plusWeeks(1)
        val prompts = listOf("来週の予定を教えて。" to "テスト診察", "再来週の予定は？" to "テスト打ち合わせ")
        val sandbox = runBlocking { CalendarProviderTestSandbox.create(context) }
        val input = Channel<String>(Channel.UNLIMITED)
        try {
            runBlocking {
                prompts.forEachIndexed { index, (_, title) ->
                    val date = nextMonday.plusWeeks(index.toLong()).toString()
                    sandbox.store.save(sandbox.id, CalendarAppointmentDraft(title, date, "09:30", date, "10:30", zone.id,
                        "テスト会場", "予定のメモ").event())
                }
            }
            showLiveTranscripts(input)
            for ((prompt, title) in prompts) {
                assertTrue(input.trySend(prompt).isSuccess)
                compose.waitUntil(10_000) {
                    compose.onAllNodes(hasTestTag("chat-live-conversation-answer") and hasText(title, substring = true))
                        .fetchSemanticsNodes().isNotEmpty()
                }
                val answer = compose.onNodeWithTag("chat-live-conversation-answer")
                answer.assertTextContains("09:30", substring = true)
                answer.assertTextContains("テスト会場", substring = true)
                answer.assertTextContains("予定のメモ", substring = true)
                val otherTitle = prompts.first { it.second != title }.second
                compose.onNode(hasTestTag("chat-live-conversation-answer") and hasText(otherTitle, substring = true)).assertDoesNotExist()
            }
            assertTrue(fixture.normalMessages.isEmpty())
            assertEquals(0, fixture.modelCalls.get())
            val saved = fixture.messages()
            assertEquals(fixture.originalMessages, saved.filterNot(Message::isCalendarReadHistory))
            assertEquals(prompts.size, saved.count(Message::isCalendarReadHistory))
            val modelHistory = buildRemoteChatMessages(saved, "こんにちは", inputTokenBudget = 8_192)
            for ((question, title) in prompts) {
                assertTrue(modelHistory.none { question in it.content || title in it.content })
            }
            assertTrue(saved.none { it.localSourceSummary.orEmpty().contains("予定のメモ") })
            saveNativeScreenshot("home-live-calendar-read-result.png")
            compose.onNodeWithTag("chat-live-conversation-end").performClick()
            compose.onNodeWithTag("live-conversation-end-confirm").performClick()
            compose.onNodeWithTag("chat-live-conversation-panel").assertDoesNotExist()
            compose.onNodeWithTag(LIST).performScrollToIndex(saved.lastIndex)
            val details = compose.onAllNodesWithTag("calendar-read-history-details")
            details[details.fetchSemanticsNodes().lastIndex].performClick()
            compose.onNodeWithTag(LIST).performScrollToNode(hasText("09:30〜10:30　テスト打ち合わせ"))
            compose.onNodeWithText("09:30〜10:30　テスト打ち合わせ").assertIsDisplayed()
            saveNativeScreenshot("home-live-calendar-history.png")
        } finally {
            input.cancel()
            sandbox.close()
        }
    }

    @Test fun liveLightingTimeoutShowsTheResolvedRemoteInConversationAndHistory() {
        val signal = panasonicLightingSignal(PanasonicLightingOperation.FULL_ON, 1, 38)
        val target = IrRemoteDevice("live-light", "照明", "照明", listOf(
            IrRemoteAction("full-on", "全灯", signal, IrPlaybackMode.ORIGINAL,
                signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE),
        ), RemoteModel.PANASONIC_HK9488.id)
        fixture.configureRemoTimeout(target)
        val input = Channel<String>(Channel.UNLIMITED)
        try {
            showLiveTranscripts(input)
            assertTrue(input.trySend("照明を全灯にして。").isSuccess)
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag("live-remote-status") and hasText("Remoの応答なし"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("live-remote-target").assertTextContains("照明・全灯")
            val liveButton = hasTestTag("open-result-remote") and hasAnyAncestor(hasTestTag("chat-live-conversation-panel"))
            compose.onNode(liveButton).assertIsEnabled()
            assertEquals(listOf(signal), fixture.signals)
            assertTrue(fixture.normalMessages.isEmpty())
            assertEquals(0, fixture.modelCalls.get())

            compose.onNodeWithTag("chat-live-conversation-end").performClick()
            compose.onNodeWithTag("live-conversation-end-confirm").performClick()
            compose.onNodeWithTag(LIST).performScrollToNode(hasTestTag("open-result-remote"))
            compose.onNodeWithTag("open-result-remote").assertIsDisplayed()
            compose.onNodeWithTag(STATUS).assertTextContains("Remoの応答なし")
            assertEquals("live-light", fixture.cards().single().remoteControlCardMetadata()?.target?.deviceId)
            assertEquals(1, fixture.signals.size)
            saveNativeScreenshot("home-live-appliance-timeout-history.png")
        } finally {
            input.cancel()
        }
    }

    @Test fun liveMicrophoneChecksReplyAndSaveHistoryWithoutAModel() {
        val input = Channel<String>(Channel.UNLIMITED)
        val prompts = listOf("もしもし。", "もしもし?")
        val reply = "はい、聞こえています。"
        try {
            showLiveTranscripts(input)
            for ((index, prompt) in prompts.withIndex()) {
                assertTrue(input.trySend(prompt).isSuccess)
                compose.waitUntil(5_000) {
                    fixture.messages().size == fixture.originalMessages.size + (index + 1) * 2
                }
                compose.onNodeWithTag("chat-live-conversation-answer").assertTextContains(reply)
            }
            val history = fixture.messages().drop(fixture.originalMessages.size)
            assertEquals(prompts.flatMap { listOf(it, reply) }, history.map { it.message })
            assertEquals(listOf(true, false, true, false), history.map { it.isSendbyMe })
            assertTrue(history.all { it.status == MessageStatus.COMPLETED && it.errorCode == null })
            assertTrue(fixture.normalMessages.isEmpty())
            assertEquals(0, fixture.modelCalls.get())
            compose.onNodeWithTag("chat-live-conversation-end").performClick()
            compose.onNodeWithTag("live-conversation-end-confirm").performClick()
            compose.onNodeWithTag("chat-live-conversation-panel").assertDoesNotExist()
        } finally {
            input.cancel()
        }
    }

    @Test fun audioOnlyLiveConversationRefinesAnInferredWebQueryBeforeTheModelIsCalled() {
        val input = Channel<String>(Channel.UNLIMITED)
        val queries = CopyOnWriteArrayList<String>()
        try {
            showLiveTranscripts(input, WebSearchHomeBindings(
                search = { request -> queries.add(request.query); kotlinx.coroutines.awaitCancellation() },
                pageReader = WebSearchPageReader { _, _ -> error("Only the current result may be read") },
            ))
            assertTrue(input.trySend("今週末、横浜で子ども向けのイベントをネットで調べて").isSuccess)
            compose.waitUntil(8_000) { queries.size == 1 }
            assertTrue(input.trySend("屋内だけで").isSuccess)
            compose.waitUntil(8_000) { queries.size == 2 }
            assertEquals(listOf("横浜 子ども向け イベント 今週末", "横浜 子ども向け イベント 今週末 屋内"), queries.toList())
            assertTrue(input.trySend("京都の図書館をネットで調べて").isSuccess)
            compose.waitUntil(8_000) { queries.size == 3 }
            assertEquals("京都 図書館", queries.last())
            assertTrue(input.trySend("横浜のイベントの話に戻って、日曜だけで探して").isSuccess)
            compose.waitUntil(8_000) { queries.size == 4 }
            assertEquals("横浜 子ども向け イベント 日曜 屋内", queries.last())
            compose.onNodeWithTag("chat-live-conversation-end").performClick()
            compose.onNodeWithTag("live-conversation-end-confirm").performClick()
            compose.onNodeWithTag("chat-live-conversation-panel").assertDoesNotExist()
            assertEquals(fixture.originalMessages, fixture.messages())
            assertTrue(fixture.signals.isEmpty())
        } finally {
            input.cancel()
        }
    }

    @Test fun liveTopicReviewRepliesLocallyAndSavesAnOrdinaryChatTurn() {
        val input = Channel<String>(Channel.UNLIMITED)
        val previousBaseUrl = RetrofitClient.currentBaseUrl()
        val decisions = listOf(
            "旅行の日程は土曜日に決めました",
            "帰りの時間はまだ未定です",
            "旅行の件、日曜日に変更",
            "別の話をしましょう",
        )
        val question = "旅行の件、どこまで決めた？"
        val answer = "日程は日曜日です。帰りの時間は未定です。"
        LoopbackBackend(streamingReply = { "分かりました。" }).use { backend ->
            try {
                runBlocking { RetrofitClient.initialize(testBaseUrl(backend.origin)) }
                showLiveTranscripts(input, serverOrigin = backend.origin)
                val initialSize = fixture.messages().size
                for ((index, text) in decisions.withIndex()) {
                    assertTrue(input.trySend(text).isSuccess)
                    compose.waitUntil(8_000) {
                        fixture.messages().size == initialSize + (index + 1) * 2 &&
                            fixture.messages().last().status == MessageStatus.COMPLETED
                    }
                }
                assertEquals(decisions.size, backend.chatRequests.size)
                assertTrue(input.trySend(question).isSuccess)
                compose.waitUntil(8_000) { fixture.messages().lastOrNull()?.message == answer }
                compose.onNodeWithTag("chat-live-conversation-answer").assertTextContains(answer)
                assertEquals(listOf(question.replace('？', '?'), answer), fixture.messages().takeLast(2).map { it.message })
                assertEquals(decisions.size, backend.chatRequests.size)
                assertTrue(fixture.cards().isEmpty())
                assertTrue(fixture.signals.isEmpty())

                compose.onNodeWithTag("chat-live-conversation-end").performClick()
                compose.onNodeWithTag("live-conversation-end-confirm").performClick()
            } finally {
                input.cancel()
                runBlocking { RetrofitClient.initialize(testBaseUrl(previousBaseUrl)) }
            }
        }
    }

    @Test fun liveConversationAnswersAnotherQuestionBeforeDeliveringTheUpdatedSearch() {
        val input = Channel<String>(Channel.UNLIMITED)
        val requests = CopyOnWriteArrayList<Pair<String, CompletableDeferred<WebSearchHit>>>()
        val foregroundReply = CompletableDeferred<Unit>()
        val searchReply = CompletableDeferred<Unit>()
        val answerTag = "chat-live-conversation-answer"
        val foregroundAnswer = "飲み物とタオルを持っていくと便利です。"
        val searchAnswer = "横浜の日曜のイベントを見つけました。"
        val previousBaseUrl = RetrofitClient.currentBaseUrl()
        LoopbackBackend(streamingReply = { body ->
            if (body.toString().contains("日曜の候補")) {
                runBlocking { searchReply.await() }
                searchAnswer
            } else {
                runBlocking { foregroundReply.await() }
                foregroundAnswer
            }
        }).use { backend ->
            try {
                runBlocking { RetrofitClient.initialize(testBaseUrl(backend.origin)) }
                showLiveTranscripts(input, WebSearchHomeBindings(
                    search = { request ->
                        val result = CompletableDeferred<WebSearchHit>()
                        requests.add(request.query to result)
                        WebSearchSnapshot(request.query, listOf(result.await()))
                    },
                    pageReader = WebSearchPageReader { hit, _ -> WebSearchSource(hit) },
                ), backend.origin)
                assertTrue(input.trySend("今週末、横浜で子ども向けのイベントをネットで調べて").isSuccess)
                compose.waitUntil(8_000) { requests.size == 1 }
                assertTrue(input.trySend("外出するときの持ち物を教えて").isSuccess)
                compose.waitUntil(8_000) { backend.chatRequests.size == 1 }
                assertTrue(backend.chatRequests.single().body.toString().contains("持ち物"))

                requests[0].second.complete(WebSearchHit("土曜の候補", "https://example.org/saturday", "土曜日に開催"))
                compose.waitUntil(8_000) { compose.onAllNodes(hasText("検索結果の案内待ち")).fetchSemanticsNodes().isNotEmpty() }
                assertEquals(1, backend.chatRequests.size)
                assertTrue(input.trySend("日曜だけで探して").isSuccess)
                compose.waitUntil(8_000) { requests.size == 2 }
                assertEquals("横浜 子ども向け イベント 日曜", requests[1].first)
                requests[1].second.complete(WebSearchHit("日曜の候補", "https://example.org/sunday", "日曜日に開催"))
                compose.waitUntil(8_000) { compose.onAllNodes(hasText("検索結果の案内待ち")).fetchSemanticsNodes().isNotEmpty() }
                assertEquals(1, backend.chatRequests.size)

                foregroundReply.complete(Unit)
                compose.waitUntil(8_000) { backend.chatRequests.size == 2 }
                assertTrue(fixture.messages().any { !it.isSendbyMe && it.message == foregroundAnswer })
                val searchPrompt = backend.chatRequests.last().body.toString()
                assertTrue(searchPrompt.contains("日曜の候補"))
                assertFalse(searchPrompt.contains("土曜の候補"))
                searchReply.complete(Unit)
                compose.waitUntil(8_000) {
                    compose.onAllNodes(hasTestTag(answerTag) and hasText(searchAnswer, substring = true)).fetchSemanticsNodes().isNotEmpty()
                }

                assertTrue(input.trySend("京都の図書館をネットで調べて").isSuccess)
                compose.waitUntil(8_000) { requests.size == 3 }
                assertTrue(input.trySend("検索をやめて").isSuccess)
                compose.waitUntil(8_000) { compose.onAllNodesWithTag("web-search-panel").fetchSemanticsNodes().isEmpty() }
                requests[2].second.complete(WebSearchHit("京都の資料", "https://example.org/library", "開館時間"))
                assertTrue(input.trySend("もしもし").isSuccess)
                compose.waitUntil(8_000) {
                    compose.onAllNodes(hasTestTag(answerTag) and hasText("はい、聞こえています。")).fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(2, backend.chatRequests.size)
                assertTrue(fixture.signals.isEmpty())
            } finally {
                foregroundReply.complete(Unit)
                searchReply.complete(Unit)
                input.cancel()
                runBlocking { RetrofitClient.initialize(testBaseUrl(previousBaseUrl)) }
            }
        }
    }

    @Test fun composerWeatherRefreshAndWebFreshness() = verifyConversationFreshness(live = false)

    @Test fun liveWeatherRefreshAndWebFreshness() = verifyConversationFreshness(live = true)

    private fun verifyConversationFreshness(live: Boolean) {
        val input = Channel<String>(Channel.UNLIMITED)
        val weatherRequests = CopyOnWriteArrayList<LocalWeatherRequest>()
        val pageReads = CopyOnWriteArrayList<String>()
        val searchQueries = CopyOnWriteArrayList<String>()
        val publication = OffsetDateTime.now(JMA_TIME_ZONE).minusMinutes(2)
        val date = LocalDate.now(JMA_TIME_ZONE).plusDays(1)
        val searchHit = WebSearchHit("図書館の開館案内", "https://example.org/library", "旧い検索結果の説明")
        val pageBody = "図書館は午前9時に開館します。利用者カードを窓口に提示してください。"
        val searchAnswer = "案内では午前9時に開館します。"
        val bindings = WebSearchHomeBindings(
            search = { request ->
                searchQueries.add(request.query)
                WebSearchSnapshot(request.query, listOf(searchHit))
            },
            pageReader = WebSearchPageReader { hit, _ ->
                pageReads.add(hit.url)
                WebSearchSource(hit, pageBody, WebSearchBodyStatus.READ,
                    WebPageDates(updated = date.minusYears(1)), hit.url)
            },
        )
        val weather = LocalWeatherLookup { request ->
            weatherRequests.add(request)
            val count = weatherRequests.size
            if (count == 3) LocalWeatherToolResult.Unavailable else {
                val issuedAt = publication.plusMinutes((count - 1).toLong())
                LocalWeatherToolResult.Success(LocalWeatherForecast(
                    place = "横浜市", date = date, timeZone = JMA_TIME_ZONE,
                    conditions = if (count == 1) "晴れ" else "雨",
                    highCelsius = null, lowCelsius = null, maxPrecipitationPercent = null,
                    sourceLabel = "気象庁", sourceUrl = "https://www.jma.go.jp/bosai/forecast/",
                    issuedAt = issuedAt, jmaReports = setOf(LocalJmaForecastReport(issuedAt, false)),
                ))
            }
        }
        val previousBaseUrl = RetrofitClient.currentBaseUrl()
        LoopbackBackend(streamingReply = { body ->
            if (body.toString().contains("get_weather_forecast")) "[地域]の[日付]は[天気]です。" else searchAnswer
        }).use { backend ->
            try {
                runBlocking { RetrofitClient.initialize(testBaseUrl(backend.origin)) }
                if (live) {
                    showLiveTranscripts(input, bindings, backend.origin, weather)
                } else {
                    fixture.configureServerSearch(backend.origin)
                    show(webSearchBindings = bindings, weatherLookup = weather)
                    compose.waitUntil(5_000) { fixture.viewModel.inferenceTarget.value == InferenceTarget.SERVER }
                    compose.runOnIdle { fixture.viewModel.applyInitialSelectedModel("shared-search-fixture") }
                    compose.waitUntil(5_000) { fixture.viewModel.selectedModel.value == "shared-search-fixture" && enabled(INPUT) }
                    compose.onNodeWithTag("chat-web-search-toggle").performClick()
                }
                fun ask(question: String): String {
                    val before = fixture.messages().size
                    if (live) assertTrue(input.trySend(question).isSuccess) else send(question)
                    compose.waitUntil(12_000) {
                        val messages = fixture.messages()
                        messages.size == before + 2 && !messages.last().isSendbyMe && messages.last().status == MessageStatus.COMPLETED
                    }
                    return fixture.messages().last().message
                }

                val first = ask("横浜市の明日の天気予報をネットで調べて")
                assertTrue(first.contains("晴れ"))
                assertTrue(first.contains("発表時刻は"))
                assertTrue(first.contains("確認時刻は"))
                assertTrue(first.contains("気象庁"))
                val refreshed = ask("それ、最新？")
                assertTrue(refreshed.contains("雨"))
                assertEquals(listOf("横浜市", "横浜市"), weatherRequests.map { it.place })
                assertEquals(date, weatherRequests.last().targetDate)
                val unavailable = ask("さっきの予報をもう一度確認して。")
                assertTrue(unavailable.startsWith("最新の予報は確認できませんでした。"))
                assertTrue(unavailable.contains("前の回答で使った予報は"))
                assertEquals(3, weatherRequests.size)
                assertTrue(searchQueries.isEmpty())

                val web = ask("横浜市の中央図書館の最新の開館時間をネットで調べて")
                assertTrue(web.startsWith("確認した資料からは、情報が最新かまでは確認できませんでした。"))
                assertTrue(web.contains(searchAnswer))
                assertTrue(web.contains("更新日"))
                assertEquals(listOf(searchHit.url), pageReads.toList())
                val request = checkNotNull(backend.chatRequests.lastOrNull()).body
                val messages = request.getJSONArray("messages")
                val systemMessage = messages.getJSONObject(0)
                val userMessage = messages.getJSONObject(messages.length() - 1)
                assertEquals("system", systemMessage.getString("role"))
                assertFalse(systemMessage.getString("content").contains(pageBody))
                assertEquals("user", userMessage.getString("role"))
                assertTrue(userMessage.get("content").toString().contains(pageBody))
                assertFalse(request.has("tools"))
                assertTrue(fixture.cards().isEmpty())
                assertTrue(fixture.signals.isEmpty())
                compose.onNodeWithTag("laya-lighting-confirm").assertDoesNotExist()
                if (live) {
                    compose.onNodeWithTag("chat-live-conversation-answer").assertTextContains("情報が最新かまでは確認できませんでした。", substring = true)
                    compose.onNodeWithTag("chat-live-conversation-end").performClick()
                    compose.onNodeWithTag("live-conversation-end-confirm").performClick()
                }
            } finally {
                input.cancel()
                runBlocking { RetrofitClient.initialize(testBaseUrl(previousBaseUrl)) }
            }
        }
    }

    private fun showLiveTranscripts(
        input: Channel<String>,
        webSearchBindings: WebSearchHomeBindings? = null,
        serverOrigin: String? = null,
        weatherLookup: LocalWeatherLookup? = null,
    ) {
        fixture.configureServerSearch(serverOrigin)
        val settings = SettingsPreferences(requireNotNull(fixture.homeContext))
        runBlocking {
            settings.setLiveConversationCamera(false)
            settings.setLiveConversationReadAloud(false)
            settings.setLiveConversationRequireAddress(false)
        }
        show(webSearchBindings = webSearchBindings, weatherLookup = weatherLookup, liveRecognition = ChatLiveSpeechRecognition { callbacks ->
            callbacks.onListening()
            val text = input.receive()
            callbacks.audioFeedback.onEchoCancellationReady(true)
            callbacks.onSpeechStart()
            callbacks.onSpeechEnd()
            ChatLiveSpeechResult.Recognized(text)
        })
        compose.waitUntil(5_000) { fixture.viewModel.inferenceTarget.value == InferenceTarget.SERVER }
        compose.runOnIdle { fixture.viewModel.applyInitialSelectedModel("shared-search-fixture") }
        compose.onNode(hasContentDescription("Tools")).performClick()
        compose.onNodeWithTag("chat-live-conversation-open").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithTag("chat-live-conversation-panel").assertIsDisplayed()
    }

    @Test fun calendarRegistrationSpeaksTheVerifiedReceiptOnlyOnce() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("calendarProviderSandbox") == "true")
        assumeTrue(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(hasCalendarPermissions(context))
        val sandbox = runBlocking { CalendarProviderTestSandbox.create(context) }
        val image = createCalendarComposerTestImage(context)
        try {
            fixture.enableResultSpeech()
            show(activityResultRegistryOwner = CalendarImagePickerTestOwner(image))
            attachCalendarComposerImage()
            send("カレンダーに予定して下さい。")
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("calendar-schedule-dialog").fetchSemanticsNodes().isNotEmpty() }
            compose.waitUntil(5_000) { enabled("calendar-save") }
            assertTrue(fixture.spokenResults.isEmpty())
            compose.onNodeWithTag("calendar-save").performClick()
            compose.waitUntil(10_000) { fixture.spokenResults.size == 1 }
            assertTrue(fixture.spokenResults.single().startsWith("グーグルカレンダーに予定を保存したよ。"))
            assertTrue(fixture.spokenResults.single().contains("9時30分から10時30分まで、診察"))
            assertTrue(fixture.spokenResults.single().contains("19階の総合受付"))
            compose.onNodeWithText("閉じる").performClick()
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitForIdle()
            assertEquals(1, fixture.spokenResults.size)
        } finally {
            context.contentResolver.delete(image, null, null)
            sandbox.close()
        }
    }

    @Test fun calendarDateQuestionsSpeakOnceAndDoNotReplayAfterRecompositionOrResume() {
        verifyCalendarDateQuestions(speechEnabled = true)
    }

    private fun verifyCalendarDateQuestions(speechEnabled: Boolean) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("calendarProviderSandbox") == "true")
        assumeTrue(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(hasCalendarPermissions(context))
        val today = LocalDate.now()
        val date = YearMonth.from(today).atDay(19).let { if (it < today) it.plusMonths(1) else it }
        val sandbox = runBlocking { CalendarProviderTestSandbox.create(context) }
        try {
            runBlocking {
                sandbox.store.save(sandbox.id, CalendarAppointmentDraft("登録済みの診察（照会テスト）", date.toString(), "09:30", date.toString(), "10:30",
                    ZoneId.systemDefault().id, "テスト医院", "受付場所: 19階総合受付").event())
            }
            fixture.enableResultSpeech(speechEnabled)
            show()
            for ((index, prompt) in listOf("${date.monthValue}月19日の予定を教えて。", "19日の予定を教えて。").withIndex()) {
                val previous = fixture.messages().size
                send(prompt)
                compose.waitUntil(15_000) {
                    fixture.messages().drop(previous).any { !it.isSendbyMe && it.message.contains("09:30〜10:30　登録済みの診察（照会テスト）") }
                }
                val reply = fixture.messages().last { !it.isSendbyMe }.message
                assertTrue(reply.contains("${date.year}年${date.monthValue}月19日"))
                assertTrue(reply.contains("受付場所: 19階総合受付"))
                assertFalse(reply.contains("アクセスする権限がありません"))
                if (speechEnabled) {
                    compose.waitUntil(5_000) { fixture.spokenResults.size == index + 1 }
                    assertTrue(fixture.spokenResults.last().contains("9時30分から10時30分まで、登録済みの診察（照会テスト）"))
                    assertTrue(fixture.spokenResults.last().contains("受付場所は、19階の総合受付"))
                    assertFalse(fixture.spokenResults.last().contains("Asia/Tokyo"))
                } else assertTrue(fixture.spokenResults.isEmpty())
            }
            val speechBeforeResume = fixture.spokenResults.toList()
            compose.mainClock.advanceTimeBy(1_000)
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitForIdle()
            assertEquals(speechBeforeResume, fixture.spokenResults.toList())
            assertTrue(fixture.normalMessages.isEmpty())
            assertEquals(0, fixture.models.get())
            assertEquals(0, fixture.modelCalls.get())
            assertTrue(fixture.signals.isEmpty())
            compose.onNodeWithTag(LIST).performScrollToIndex(fixture.messages().lastIndex)
            saveNativeScreenshot("home-calendar-read-result.png")
        } finally { sandbox.close() }
    }

    @Test fun phoneLevelQuestionUsesThePhysicalSensorWithoutCallingAnyChatModel() {
        fixture.enableResultSpeech()
        show()
        send("今スマホは水平？")
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("device-motion-status").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(10_000) { fixture.messages().any { it.modelName == "端末の加速度センサー" && it.message.contains("測定日時") } }
        val result = fixture.messages().single { it.modelName == "端末の加速度センサー" }
        assertTrue(result.message.contains("実測"))
        assertTrue(result.message.contains("サンプル"))
        assertTrue(fixture.normalMessages.isEmpty())
        assertEquals(0, fixture.modelCalls.get())
        assertEquals(0, fixture.models.get())
        compose.waitUntil(5_000) { fixture.spokenResults.size == 1 }
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        assertEquals(1, fixture.spokenResults.size)
    }

    @Test fun phoneLevelGuideStopButtonEndsThePhysicalMeasurementWithoutInference() {
        show()
        send("水平になるまで教えて")
        compose.onNodeWithTag("device-motion-stop").assertIsDisplayed().performClick()
        compose.waitUntil(5_000) { fixture.messages().any { it.modelName == "端末の加速度センサー" && it.message.contains("停止しました") } }
        compose.onNodeWithTag("device-motion-stop").assertDoesNotExist()
        assertTrue(fixture.normalMessages.isEmpty())
        assertEquals(0, fixture.modelCalls.get())
    }

    @Test fun continuousLevelMeterRepeatsBeyondThirtySecondsSupportsSettingsAndReleasesScreenOnStop() {
        fixture.enableResultSpeech()
        show()
        val before = anyHomeWindowKeepsScreenOn()
        send("水平器モードを開始して")
        val startedAt = SystemClock.elapsedRealtime()
        compose.onNodeWithTag("device-motion-status").assertTextContains("測定中", substring = true)
        compose.waitUntil(5_000) { anyHomeWindowKeepsScreenOn() }
        compose.waitUntil(40_000) { SystemClock.elapsedRealtime() - startedAt >= 31_000 }
        assertTrue(fixture.spokenResults.isNotEmpty())
        compose.onNodeWithTag("device-motion-stop").assertIsDisplayed()
        assertTrue(fixture.messages().none { it.modelName == DEVICE_MOTION_MODEL_NAME && it.message.contains("測定日時") })
        compose.onNodeWithTag("device-motion-interval-3").assertIsDisplayed().performClick()
        compose.onNodeWithTag("device-motion-tolerance-0.5").assertIsDisplayed().performClick()
        compose.onNodeWithTag("device-motion-interval-3").assertIsSelected()
        compose.onNodeWithTag("device-motion-angles").assertIsDisplayed()
        saveNativeScreenshot("home-continuous-level-meter.png")
        compose.onNodeWithTag("device-motion-stop").performClick()
        compose.waitUntil(5_000) { fixture.messages().any { it.modelName == DEVICE_MOTION_MODEL_NAME && it.message.contains("停止しました") } }
        val result = fixture.messages().single { it.modelName == DEVICE_MOTION_MODEL_NAME }
        assertTrue(result.message.contains("実測"))
        assertTrue(result.message.contains("音声間隔3秒"))
        assertTrue(result.message.contains("目安0.5°以内"))
        compose.onNodeWithTag("device-motion-stop").assertDoesNotExist()
        assertEquals(before, anyHomeWindowKeepsScreenOn())
        assertTrue(fixture.normalMessages.isEmpty())
        assertEquals(0, fixture.modelCalls.get())
        assertEquals(0, fixture.models.get())
    }

    @Test fun continuousLevelMeterStopsOnBackgroundWithoutReplayingOrRestartingOnResume() {
        fixture.enableResultSpeech()
        show()
        send("水平器モードを開始して")
        compose.waitUntil(8_000) { fixture.spokenResults.isNotEmpty() }
        val count = fixture.spokenResults.size
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.waitUntil(5_000) { fixture.messages().any { it.modelName == DEVICE_MOTION_MODEL_NAME && it.message.contains("画面を離れた") } }
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        compose.onNodeWithTag("device-motion-stop").assertDoesNotExist()
        assertEquals(count, fixture.spokenResults.size)
        assertTrue(fixture.normalMessages.isEmpty())
    }

    private fun anyHomeWindowKeepsScreenOn(): Boolean {
        fun keepsOn(view: android.view.View): Boolean = view.keepScreenOn ||
            (view is android.view.ViewGroup && (0 until view.childCount).any { keepsOn(view.getChildAt(it)) })
        var result = false
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            result = android.view.inspector.WindowInspector.getGlobalWindowViews().any(::keepsOn)
        }
        return result
    }

    private fun show(startAtRoot: Boolean = false, webSearchBindings: WebSearchHomeBindings? = null,
        activityResultRegistryOwner: ActivityResultRegistryOwner? = null, liveRecognition: ChatLiveSpeechRecognition? = null,
        startChatId: Int = fixture.chatId, weatherLookup: LocalWeatherLookup? = null) {
        compose.setContent {
            MaterialTheme {
                val snackbar = remember { SnackbarHostState() }
                if (visible.value) CompositionLocalProvider(
                    LocalContext provides (fixture.homeContext ?: compose.activity),
                    LocalAppSnackbarHostState provides snackbar,
                    LocalRemoteControlHomeBindings provides fixture.bindings,
                    LocalWebSearchHomeBindings provides webSearchBindings,
                    LocalWeatherLookupOverride provides weatherLookup,
                    LocalLiveSpeechRecognition provides liveRecognition,
                    LocalActivityResultRegistryOwner provides (activityResultRegistryOwner ?: compose.activity),
                ) {
                    val nav = rememberNavController()
                    LaunchedEffect(nav) {
                        nav.currentBackStackEntryFlow.collect { visitedRoutes.add(it.destination.route.orEmpty()) }
                    }
                    NavHost(navController = nav, startDestination = if (startAtRoot) Routes.CHAT_ROOT else Routes.chat(startChatId)) {
                        composable(Routes.CHAT_ROOT) { Home(nav, fixture.viewModel) }
                        composable(Routes.CHAT_WITH_ID_ROUTE,
                            arguments = listOf(navArgument(Routes.CHAT_ID_ARG_ROUTE) { type = NavType.IntType })) { entry ->
                            Home(nav, fixture.viewModel, entry.arguments?.getInt(Routes.CHAT_ID_ARG_ROUTE))
                        }
                    }
                } else Text("fixture closed")
            }
        }
        compose.waitUntil(5_000) { compose.onNodeWithTag(INPUT).fetchSemanticsNodesOrEmpty() }
    }

    private fun attachCalendarComposerImage() {
        compose.onNode(hasContentDescription("Tools")).performClick()
        compose.onNodeWithText("画像を添付").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("attachment_remove_0").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("attachment_remove_0").assertIsDisplayed()
    }

    private fun send(text: String) {
        compose.waitUntil(5_000) { enabled(INPUT) }
        compose.onNodeWithTag(INPUT).performTextClearance()
        compose.onNodeWithTag(INPUT).performTextInput(text)
        compose.waitUntil(5_000) { enabled(SEND) }
        compose.onNodeWithTag(SEND).assertIsEnabled().performClick()
    }

    private fun awaitPhase(phase: InlineRemoteControlPhase, timeoutMs: Long = 5_000) {
        compose.waitUntil(timeoutMs) { fixture.cards().lastOrNull()?.remoteControlCardMetadata()?.phase == phase && enabled(INPUT) }
    }

    private fun enabled(tag: String): Boolean = runCatching {
        !compose.onNodeWithTag(tag).fetchSemanticsNode().config.contains(SemanticsProperties.Disabled)
    }.getOrDefault(false)

    private fun ordinaryGenerationFinished(): Boolean = runCatching {
        val node = compose.onNodeWithTag(SEND).fetchSemanticsNode().config
        node.contains(SemanticsProperties.ContentDescription) &&
            "Send Button" in node[SemanticsProperties.ContentDescription] &&
            !RemoteControlChatModelLease.normalDraining.value
    }.getOrDefault(false)

    private fun revealStatus(value: String) {
        val matcher = hasTestTag(STATUS) and hasText(value)
        compose.onNodeWithTag(LIST).performScrollToNode(matcher)
        compose.onNode(matcher).assertIsDisplayed()
    }

    /** Full window, including the app header/composer; no cropped Compose popup coordinates. */
    private fun screenshotCompletedHome() {
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        revealStatus("送信処理済み")
        compose.onNodeWithTag(INPUT).assertIsDisplayed()
        saveNativeScreenshot("home-remote-control-result.png")
    }

    private fun saveNativeScreenshot(name: String) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val drawn = CountDownLatch(1)
        instrumentation.runOnMainSync {
            Choreographer.getInstance().postFrameCallback {
                Choreographer.getInstance().postFrameCallback { drawn.countDown() }
            }
        }
        assertTrue("Homeの操作結果が描画されません。", drawn.await(2, TimeUnit.SECONDS))
        SystemClock.sleep(120)
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.getExternalFilesDir(null), name)
                .outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteraction.fetchSemanticsNodesOrEmpty(): Boolean =
        runCatching { fetchSemanticsNode(); true }.getOrDefault(false)

    private class Fixture(val homeContext: Context? = null, seedHistory: Boolean = true, holdCreatedChats: Boolean = false) {
        private val context = homeContext ?: InstrumentationRegistry.getInstrumentation().targetContext
        private val settings = SettingsPreferences(context)
        private val previous = runBlocking { SettingsSnapshot(settings) }
        private val chats = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        val pendingCreatedChat = CompletableDeferred<Int>()
        val finishChatCreation = CompletableDeferred<Unit>()
        val createdChats = AtomicInteger()
        private val app = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val viewModels = ViewModelStore()
        private val serverUrl = MutableStateFlow("http://127.0.0.1:1")
        var chatId: Int = 0
            private set
        lateinit var originalMessages: List<Message>
            private set
        val viewModel: OllamaViewModel
        val signals = CopyOnWriteArrayList<RemoSignal>()
        @Volatile var onTransmit: (RemoSignal) -> Unit = {}
        val normalMessages = CopyOnWriteArrayList<String>()
        val spokenResults = CopyOnWriteArrayList<String>()
        val models = AtomicInteger()
        val modelCalls = AtomicInteger()
        val replyCalls = AtomicInteger()
        val finishedModels = AtomicInteger()
        val stateWrites = AtomicInteger()
        val releases = mutableListOf<CompletableDeferred<Unit>>()
        var devices = listOf("書斎ライト", "寝室照明").mapIndexed { index, name ->
            IrRemoteDevice(UUID.randomUUID().toString(), name, "照明", listOf(IrRemoteAction(
                UUID.randomUUID().toString(), "消灯", panasonicLightingSignal(PanasonicLightingOperation.OFF, index + 1, 38),
                IrPlaybackMode.ORIGINAL, signalSource = IrSignalSource.PANASONIC_LIGHTING_COMPATIBLE)), RemoteModel.PANASONIC_HK9488.id)
        }
        private val coordinator = RemoteControlCoordinator()
        var respond: suspend (Int, String) -> String = { _, prompt -> plan(prompt, "書斎ライト") }
        var bindings = RemoteControlHomeBindings(apiFactory = ::api, newModel = {
            val request = models.incrementAndGet()
            object : RemoteControlChatModel {
                override suspend fun generate(plan: String): String { modelCalls.incrementAndGet(); return respond(request, plan) }
                override suspend fun generateReply(prompt: String): String {
                    replyCalls.incrementAndGet()
                    assertTrue(signals.isNotEmpty())
                    return "{\"reply_index\":1}"
                }
                override suspend fun finishSession() { finishedModels.incrementAndGet() }
            }
        }, onNormalChat = { normalMessages.add(it) })
            private set
        private var restoreNpuSettings: (suspend () -> Unit)? = null

        init {
            runBlocking {
                settings.saveInferenceTarget(InferenceTarget.LOCAL)
                settings.setTtsEnabled(false)
                settings.setCharacterAnimationEnabled(false)
                // Nonexistent fixture paths enable only the composer's availability check. The
                // injected model is the sole generation boundary and never reads these files.
                settings.saveLocalBaseModelInfo("home-fixture-base", "/nonexistent/home-fixture-base.litertlm")
                settings.saveLocalGenericModelInfo("home-fixture-generic", "/nonexistent/home-fixture-generic.litertlm")
                chatId = chats.chatDao().insertChat(Chat(title = "Home fixture", titleSource = TitleSource.MANUAL)).toInt()
                if (seedHistory) {
                    chats.messageDao().insertMessage(Message(chatId = chatId, message = "前の会話です", isSendbyMe = true))
                    chats.messageDao().insertMessage(Message(chatId = chatId, message = "会話の履歴を保持します", isSendbyMe = false))
                }
                originalMessages = chats.messageDao().getAllMessages(chatId).first()
            }
            val chatDao = if (!holdCreatedChats) chats.chatDao() else object : ChatDao by chats.chatDao() {
                override suspend fun insertChat(chat: Chat): Long {
                    val id = chats.chatDao().insertChat(chat)
                    createdChats.incrementAndGet()
                    pendingCreatedChat.complete(id.toInt())
                    finishChatCreation.await()
                    return id
                }
            }
            val repository = if (holdCreatedChats) ChatRepository(chats.messageDao(), chatDao) else ChatRepository(chats)
            viewModel = OllamaViewModel(repository,
                ModelPreferenceRepository(app.modelPreferenceDao()), settings, null,
                serverUrl, shouldAutoLoadModels = false,
                availableModelsFetcher = { _, _ -> emptyList() })
            viewModels.put("home-fixture", viewModel)
        }

        fun configureLayaTest(
            apiFactory: (() -> Boolean) -> RemoteControlApi,
            trial: LayaHomeTrialBindings,
            newModel: () -> RemoteControlChatModel,
            percentStore: LightingPercentStore? = null,
            luxMeterFactory: (() -> LightingLuxMeter)? = null,
        ) {
            bindings = bindings.copy(apiFactory = apiFactory, newModel = newModel, layaTrial = trial, lightingPercentStore = percentStore,
                lightingLuxMeterFactory = luxMeterFactory)
        }

        fun configureLuxMeter(factory: () -> LightingLuxMeter) { bindings = bindings.copy(lightingLuxMeterFactory = factory) }

        fun configureRoomTemperature(reader: suspend () -> RoomTemperatureReply) { bindings = bindings.copy(roomTemperature = reader) }
        fun configureRoomHumidity(reader: suspend () -> RoomSensorReply) { bindings = bindings.copy(roomHumidity = reader) }
        fun configureCurrentLocation(reader: suspend () -> CurrentLocationReply) { bindings = bindings.copy(currentLocation = reader) }
        fun configureChatTimers(timers: ChatTimers) { bindings = bindings.copy(chatTimers = timers) }
        fun configureGpsLocation(reader: suspend () -> CurrentLocationReply) { bindings = bindings.copy(gpsLocation = reader) }

        fun configureServerSearch(origin: String? = null) {
            check(homeContext is IsolatedHomeContext)
            if (origin != null) serverUrl.value = origin
            runBlocking {
                settings.saveRemoteProvider(RemoteProvider.STRATA)
                settings.saveInferenceTarget(InferenceTarget.SERVER)
            }
            viewModel.updateSelectedModel("shared-search-fixture")
        }

        fun configurePercentCalibration(steps: Int) {
            val store = AndroidLightingPercentStore(context)
            val device = api { true }.catalog().devices.single()
            assertTrue(store.compareAndSet(device.id, null, LightingPercentProfile(device.revision, 1, steps)))
            bindings = bindings.copy(lightingPercentStore = store)
        }

        fun registerSonyTv(vararg operations: SonyTvOperation) {
            val buttons = operations.map { operation ->
                IrRemoteAction(operation.name, operation.displayName, sonyTvSignal(operation), IrPlaybackMode.ORIGINAL,
                    signalSource = IrSignalSource.SONY_TV_COMPATIBLE)
            }
            devices = listOf(IrRemoteDevice("sony-tv", "テレビ", "テレビ", buttons, RemoteModel.SONY_RMF_TX400J.id))
        }

        fun configureScheduledLightingTest(
            context: Context,
            elapsed: () -> Long = SystemClock::elapsedRealtime,
            epoch: () -> Long = System::currentTimeMillis,
        ): ScheduledLightingOff {
            val settings = InfraredTransmitSettings(InfraredTransmitSource.NATURE_REMO, "192.0.2.1")
            InfraredTransmitSettingsStore(context).save(settings)
            val snapshot = infraredTransmitSnapshot(settings)
            val apiFactory: (() -> Boolean) -> RemoteControlApi = { active -> api(active, snapshot) }
            return ScheduledLightingOff(context, apiFactory, elapsed, epoch).also { scheduler ->
                bindings = bindings.copy(apiFactory = apiFactory, scheduledLightingOff = scheduler)
            }
        }

        fun enableResultSpeech(enabled: Boolean = true) {
            runBlocking { settings.setTtsEnabled(enabled) }
            bindings = bindings.copy(playRemoteResult = { spokenResults.add(it) })
        }

        fun enableQwenReplySpeech(voiceId: String = QWEN_LAMI_REALTIME_VOICE_MODEL_ID) = runBlocking {
            check(homeContext is IsolatedHomeContext)
            settings.setTtsVoiceModelId(voiceId)
            settings.setTtsEnabled(true)
        }

        fun release() = CompletableDeferred<Unit>().also { releases.add(it) }
        fun selectCreatedChat() {
            chatId = viewModel.chats.value.single { it.chatId != chatId }.chatId
            originalMessages = messages()
        }
        suspend fun renameChat(id: Int, title: String) {
            chats.chatDao().updateChatTitle(id, title, TitleSource.AUTO, TitleSource.TEMP)
        }
        fun messages(): List<Message> = runBlocking(Dispatchers.IO) { chats.messageDao().getAllMessages(chatId).first() }
        fun appendCompletedTurn(prompt: String, reply: String, card: SesameResultCardMetadata? = null) = runBlocking {
            viewModel.insertCompletedTurn(chatId, prompt, reply, replySourceSummary = card?.encode())
        }
        fun createExpiredPlaceholder(): Int = runBlocking(Dispatchers.IO) {
            val repository = ChatRepository(chats)
            val id = repository.newChat(Chat(title = "New chat", titleSource = TitleSource.TEMP))
            check(repository.deleteChatIfStillEmptyTempPlaceholder(id))
            id
        }
        fun cleanupEmptyChats(): Int = runBlocking(Dispatchers.IO) { ChatRepository(chats).cleanupEmptyTempPlaceholderChats() }
        fun deleteFixtureChat(chat: Chat) = runBlocking(Dispatchers.IO) { ChatRepository(chats).deleteChat(chat) }
        fun selectChat(id: Int) { chatId = id }
        fun foreignKeyViolations(): Int = runBlocking(Dispatchers.IO) {
            chats.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { it.count }
        }
        fun cards() = messages().filter { it.isRemoteControlCard() }
        fun newNormalAssistants() = messages().drop(originalMessages.size).filter { !it.isSendbyMe && !it.isRemoteControlCard() }
        fun useProductionNormalNpu(model: File) {
            check(homeContext is IsolatedHomeContext)
            bindings = bindings.copy(onNormalChat = null)
            runBlocking {
                val selection = settings.settingsData.first().inferenceBackendSelection
                val maxTokens = settings.npuStandardRouteMaxOutputTokensFlow.first()
                restoreNpuSettings = {
                    settings.saveInferenceBackendSelection(selection)
                    settings.saveNpuStandardRouteMaxOutputTokens(maxTokens)
                }
                settings.saveInferenceBackendSelection(InferenceBackendSelection.AUTOMATIC)
                settings.saveNpuStandardRouteMaxOutputTokens(128)
                settings.saveLocalBaseModelInfo(model.name, model.absolutePath)
                settings.clearLocalGenericModelInfo()
            }
        }
        fun useProductionNormalGenieX(model: GenieXModel) {
            check(homeContext is IsolatedHomeContext)
            bindings = bindings.copy(onNormalChat = null)
            runBlocking {
                settings.clearLocalBaseModelInfo()
                settings.clearLocalGenericModelInfo()
                settings.saveSharedGenieXModel(model.path, model)
                settings.saveLocalModelEngine(LocalModelEngine.GENIEX)
                settings.saveInferenceBackendSelection(InferenceBackendSelection.AUTOMATIC)
                settings.savePreferredBackendDryRunSetting(PreferredBackendDryRunSetting.DEFAULT)
            }
        }
        fun api(active: () -> Boolean) = api(active, InfraredTransmitSnapshot())

        fun configureRemoTimeout(device: IrRemoteDevice) {
            devices = listOf(device)
            val snapshot = InfraredTransmitSnapshot(InfraredTransmitSource.NATURE_REMO, "http://127.0.0.1/messages")
            bindings = bindings.copy(apiFactory = { active -> api(active, snapshot) })
            onTransmit = { throw RemoException("Remo test timeout", kind = RemoErrorKind.TIMEOUT) }
        }

        private fun api(active: () -> Boolean, snapshot: InfraredTransmitSnapshot) = RemoteControlApi(RemoteControlPorts(
            loadDevices = { devices }, capabilities = { PhoneIrCapabilities(true, listOf(38_000..38_000, 40_000..40_000)) },
            transmit = ::recordSignal,
            loadAcState = { error("The lighting fixture must not load AC state") },
            saveAcState = { _, _ -> stateWrites.incrementAndGet(); error("Unexpected AC write") },
            loadAcAuxState = { error("The lighting fixture must not load auxiliary state") },
            saveAcAuxState = { _, _ -> stateWrites.incrementAndGet(); error("Unexpected auxiliary write") },
            isRequestValid = active,
            transmitSnapshot = { snapshot },
            transmitRouted = { _, signal -> recordSignal(signal) },
        ), coordinator)

        private fun recordSignal(signal: RemoSignal) { signals.add(signal.copy(data = signal.data.toList())); onTransmit(signal) }

        fun plan(prompt: String, targetName: String): String {
            val history = JSONArray(prompt.lineSequence().first { it.startsWith("今回の読み取り履歴") }.substringAfter(": "))
            val result = history.optJSONObject(history.length() - 1)?.getJSONObject("result")
            val args = JSONObject()
            val tool = when {
                result == null -> "list_devices"
                result.has("devices") -> {
                    val candidates = result.getJSONArray("devices")
                    val target = (0 until candidates.length()).map { candidates.getJSONObject(it) }
                        .single { it.getString("name") == targetName }
                    args.put("device_id", target.getString("device_id")); "list_actions"
                }
                else -> {
                    val candidates = result.getJSONArray("operations")
                    val target = (0 until candidates.length()).map { candidates.getJSONObject(it) }
                        .single { it.getString("name") == "消灯" && it.getBoolean("can_send") }
                    args.put("device_id", result.getString("device_id")).put("operation_id", target.getString("operation_id"))
                        .put("device_revision", result.getString("device_revision")); "press"
                }
            }
            return JSONObject().put("tool", tool).put("arguments", args).toString()
        }

        fun close() {
            finishChatCreation.complete(Unit)
            runBlocking { restoreNpuSettings?.invoke(); previous.restore(settings) }
            chats.close(); app.close()
        }
    }

    /** All normal NPU history/telemetry/cache is test-owned; the absolute model path stays read-only. */
    private class IsolatedHomeContext(base: Context) : ContextWrapper(base) {
        private val namespace = "home_npu_fixture_${UUID.randomUUID().toString().replace('-', '_')}_"
        private val root = File(base.cacheDir, namespace).apply { check(mkdirs() || isDirectory) }
        private val preferenceNames = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getCodeCacheDir(): File = File(root, "code-cache").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no-backup").apply { mkdirs() }
        override fun getExternalFilesDir(type: String?): File = File(root, "external/${type.orEmpty()}").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val ownedName = namespace + name
            preferenceNames.add(ownedName)
            return baseContext.getSharedPreferences(ownedName, mode)
        }

        fun stageQwenModels(realFilesDir: File) {
            val relativeModelPath = "local_models/tts_audition/qwen3"
            val source = realFilesDir.canonicalFile.resolve(relativeModelPath)
            val destination = filesDir.canonicalFile.resolve(relativeModelPath)
            val immutableExtensions = setOf("pte", "tflite", "f32", "so")
            for (name in listOf("lami-cute", "lami-cute-gpu-predictor-bf16",
                LamiQwenRealtimeAssets.DIRECTORY_NAME, LamiQwenGpuBundle.DIRECTORY_NAME)) {
                val tree = source.resolve(name)
                check(tree.isDirectory && tree.canonicalFile == tree) { "Missing Qwen fixture model: $name" }
                for (entry in tree.walkTopDown().onEnter { it.name != ".program-cache" }) {
                    check(entry.canonicalFile == entry) { "Unexpected symlink in Qwen fixture assets" }
                    val output = destination.resolve(entry.relativeTo(source).path)
                    if (entry.isDirectory) {
                        check(output.mkdirs() || output.isDirectory)
                    } else if (entry.isFile) {
                        // Native model/cache files stay isolated when a backend may update them.
                        val immutableModel = entry.extension in immutableExtensions &&
                            entry.relativeTo(tree).path.split(File.separator).none { it.endsWith(".quant-cache") }
                        if (!immutableModel || runCatching { android.system.Os.link(entry.path, output.path) }.isFailure) {
                            entry.copyTo(output)
                        }
                    }
                }
            }
        }

        fun stageSupertonicModels(realFilesDir: File) {
            for (relative in listOf("local_models/tts_audition/supertonic3/light5",
                "local_models/tts_acceleration/supertonic3/light5-npu")) {
                val source = realFilesDir.canonicalFile.resolve(relative)
                val destination = filesDir.canonicalFile.resolve(relative)
                check(source.isDirectory && source.canonicalFile == source)
                for (entry in source.walkTopDown()) {
                    check(entry.canonicalFile == entry)
                    val output = destination.resolve(entry.relativeTo(source).path)
                    if (entry.isDirectory) check(output.mkdirs() || output.isDirectory)
                    else if (entry.isFile) {
                        if (entry.extension !in setOf("onnx", "bin") ||
                            runCatching { android.system.Os.link(entry.path, output.path) }.isFailure) entry.copyTo(output)
                    }
                }
            }
        }

        fun deleteOwnedPreferences() {
            preferenceNames.forEach { name ->
                check(name.startsWith(namespace))
                check(baseContext.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit())
                baseContext.deleteSharedPreferences(name)
            }
        }

        fun deleteOwnedState() {
            deleteOwnedPreferences()
            check(root.deleteRecursively())
        }
    }

    private fun digest(file: File): String = MessageDigest.getInstance("SHA-256")
        .digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) }

    private class SettingsSnapshot private constructor(
        private val target: InferenceTarget, private val tts: Boolean, private val animation: Boolean,
        private val baseName: String?, private val basePath: String?, private val genericName: String?, private val genericPath: String?,
    ) {
        suspend fun restore(settings: SettingsPreferences) {
            settings.saveInferenceTarget(target); settings.setTtsEnabled(tts); settings.setCharacterAnimationEnabled(animation)
            if (baseName != null && basePath != null) settings.saveLocalBaseModelInfo(baseName, basePath) else settings.clearLocalBaseModelInfo()
            if (genericName != null && genericPath != null) settings.saveLocalGenericModelInfo(genericName, genericPath) else settings.clearLocalGenericModelInfo()
        }
        companion object {
            suspend operator fun invoke(settings: SettingsPreferences) = SettingsSnapshot(
                settings.inferenceTargetFlow.first(), settings.ttsEnabledFlow.first(), settings.characterAnimationEnabledFlow.first(),
                settings.localBaseModelDisplayNameFlow.first(), settings.localBaseModelFilePathFlow.first(),
                settings.localGenericModelDisplayNameFlow.first(), settings.localGenericModelFilePathFlow.first())
        }
    }

    companion object {
        private val LAYA_HOME_TESTS = setOf(
            "aBareNineRegistersTheNextClockOccurrenceAndAnExplicitTomorrowAlsoCancelsWithoutInference",
            "chatCancellationStopsTheRequestedLightingReservationsWithoutInferenceOrStoppingANormalTimer",
            "reportedTenMinuteLightingOnRegistersCountsAndCancelsWithoutInferenceOrImmediateSend",
            "lightingCountdownAndPoliteRemainingQueryUseTheSameDeadlineAfterBackgrounding",
            "chatTimerStartsWithARealReceiptAndItsStopButtonCancelsTheCountdownWithoutInference",
            "layaLightingUsesHomeConfirmationAndTheAndroidRemoTransport",
            "layaLightingOffUsesHomeConfirmationAndTheAndroidRemoTransport",
            "layaLightingKesiteUsesTheRegisteredOffSignal",
            "layaLightingOffAliasUsesTheRegisteredOffSignal",
            "layaLightingHomophoneUsesTheRegisteredFullOnSignal",
            "layaLightingOnWithoutParticleUsesTheRegisteredOnSignal",
            "layaLightingOnWithParticleUsesTheRegisteredOnSignal",
            "fiveBrightnessStepsPostExactlyFiveRegisteredSignalsWithoutInference",
            "fiveDimmingStepsPostExactlyFiveRegisteredSignalsWithoutInference",
            "automaticPercentSetupUsesMeasuredChangesAndRegistersWithoutManualDimmingMessages",
            "automaticPercentSetupCompletesARealisticRangeBeyondFiftyThreePresses",
            "automaticPercentSetupRereadsTheRecordedHighLuxTransientInsteadOfStoppingAtThreeSends",
            "automaticPercentSetupCanStopDuringMeasurementAndRestoresTheScreenWithoutSending",
            "percentCalibrationThenSeventyPercentUsesTheAndroidRemoTransportWithoutInference",
            "compatibleAcHalfDegreesUseTheSelectedRemoWithoutCloudOrInference",
            "heatingAndTemperatureCommandsSendOnceOnDeviceAndOnYasakaniWithCodexOnOrOff",
            "compatibleAcStopUsesTheRetainedCloudLinkWithoutRawOrInference",
            "roomTemperatureReturnsTheSensorReadingAndSpeaksWithoutInferenceOrIr",
            "roomHumidityReturnsTheCorrectSensorAndSpeaksWithoutInferenceOrIr",
            "currentLocationUsesAndroidReadoutWithoutInferenceAndSpeaksOnlyThePlaceAndAccuracy",
            "currentLocationPermissionFailureShowsSettingsHelpWithoutGuessingAPlace",
            "explicitGpsInformationWaitsForTheSatelliteReaderWithoutUsingTheNetworkReader",
            "percentAdjustmentCanStopAfterTheAnchorAndOneDimWithoutSendingTheRest",
            "countedBrightnessCanStopAfterTwoPressesWithoutSendingTheRemainingThree",
            "unsupportedLightingWithoutParticleCannotReachNormalChatOrClaimASend",
            "layaLightingPreferredOnUsesTheRegisteredOrdinaryLightSignal",
            "layaLightingSleepRequiresConfirmationForTheRegisteredToggle",
            "layaLightingChannelSetupRequiresConfirmationEvenWhenClassifierSaysChat",
            "layaLightingRemembersOnlyOptedInOperationAndReturnsToConfirmationAfterRevoke",
        )
        private const val REAL_NPU_TEST = "automaticRealNpuConversationCompletesExactlyOneAssistantRowWithoutLateDuplication"
        private const val REAL_NPU_TEXT_FIRST_TEST = "realNpuTextStreamsImmediatelyWhileVoiceFollows"
        private const val ROOT_INITIALIZATION_TEST = "newChatInitializationSurvivesCatalogUpdatesWithoutReplacingTheScreen"
        private const val INPUT = "chat-composer-input"
        private const val SEND = "chat-composer-send"
        private const val LIST = "chat-message-list"
        private const val STATUS = "inline-remote-control-status"
        private const val CANCEL = "inline-remote-control-cancel"
    }
}
