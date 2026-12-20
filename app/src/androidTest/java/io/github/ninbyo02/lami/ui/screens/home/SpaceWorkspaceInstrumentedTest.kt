package io.github.ninbyo02.lami.ui.screens.home

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.view.WindowInsets
import android.webkit.WebView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.matcher.RootMatchers.withDecorView
import androidx.test.espresso.matcher.ViewMatchers.hasDescendant
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed as isAndroidViewDisplayed
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.db.entity.Chat
import io.github.ninbyo02.lami.db.entity.ServerHost
import io.github.ninbyo02.lami.db.entity.TitleSource
import io.github.ninbyo02.lami.spaces.SpaceDocument
import io.github.ninbyo02.lami.spaces.SpaceDraftSelection
import io.github.ninbyo02.lami.spaces.SpaceLocation
import io.github.ninbyo02.lami.spaces.SpacePlacements
import io.github.ninbyo02.lami.spaces.SpaceRequest
import io.github.ninbyo02.lami.spaces.SpaceStore
import io.github.ninbyo02.lami.spaces.SPACE_CLOCK_SLOT
import io.github.ninbyo02.lami.spaces.SPACE_WEATHER_SLOT
import io.github.ninbyo02.lami.spaces.compileSpaceTypeScript
import io.github.ninbyo02.lami.spaces.spaceImagePath
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.util.RuntimeFlags
import io.github.ninbyo02.lami.viewmodels.RemoteChatAttachmentTransportInstrumentedTest.LoopbackBackend
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.hamcrest.Matchers.allOf
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SpaceWorkspaceInstrumentedTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private lateinit var backend: LoopbackBackend
    private lateinit var chat: Chat
    private lateinit var otherChat: Chat
    private lateinit var emptyDraftChat: Chat
    private val spaceIds = mutableSetOf<String>()
    private val environment = object : ExternalResource() {
        private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
        private val hostId = UUID.randomUUID().toString()
        private var previousEndpoint: BaseUrl? = null
        private lateinit var previousTarget: InferenceTarget
        private var previousTts = false

        override fun before() {
            RuntimeFlags.isUiTest = true
            backend = LoopbackBackend(advertiseModel = true) { body ->
                val prompt = currentPrompt(body)
                when {
                    prompt.endsWith(CREATE_WITH_IMAGE) -> spaceReply(
                        "Image space", "1", imagePath = checkNotNull(IMAGE_PATH.find(prompt)).value,
                    )
                    prompt.endsWith(REVISE_WITHOUT_IMAGE) -> spaceReply("Image removed", "1")
                    prompt.endsWith(CREATE_WITH_WEATHER) -> spaceReply("Clock and weather", "1", widgets = true)
                    prompt.endsWith(CREATE_RUNTIME_ERROR) -> spaceReply("Original", "1", RUNTIME_FAILURES)
                    prompt.endsWith(REPLACE_RUNTIME_ERROR) -> spaceReply("Newer", "2")
                    prompt.substringAfterLast("ユーザーの依頼\n").contains(ASYNC_ERROR) -> spaceReply("Repaired", "1")
                    prompt.endsWith(REVISE_RESTORED) -> spaceReply("After restore", "3")
                    prompt.endsWith(INVALID) && prompt.contains("TS2322") -> spaceReply("Second", "2")
                    prompt.endsWith(INVALID) -> spaceReply("Broken", "\"wrong\"", INVALID_DECLARATIONS)
                    else -> spaceReply("First", "1")
                }
            }
            runBlocking {
                val settings = SettingsPreferences(context)
                previousTarget = settings.inferenceTargetFlow.first()
                previousTts = settings.ttsEnabledFlow.first()
                settings.saveInferenceTarget(InferenceTarget.SERVER)
                settings.setTtsEnabled(false)
                val appDatabase = AppDatabase.getDatabase(context)
                val urls = appDatabase.baseUrlDao()
                previousEndpoint = urls.getActive()
                appDatabase.serverProfileDao().saveHost(ServerHost(hostId, "Space test", "127.0.0.1", "off"))
                val endpointId = urls.insert(BaseUrl(
                    url = backend.origin,
                    hostId = hostId,
                    provider = RemoteProvider.OPENAI_COMPATIBLE.storageValue,
                )).toInt()
                urls.setActive(endpointId)
                val chats = ChatDatabase.getDatabase(context).chatDao()
                val seed = Chat(title = "Space workflow " + System.nanoTime())
                chat = seed.copy(chatId = chats.insertChat(seed).toInt())
                val other = Chat(title = "Separate chat " + System.nanoTime())
                otherChat = other.copy(chatId = chats.insertChat(other).toInt())
                val empty = Chat(title = "New chat", titleSource = TitleSource.TEMP)
                emptyDraftChat = empty.copy(chatId = chats.insertChat(empty).toInt())
                val selection = SpaceDraftSelection(UUID.randomUUID().toString())
                SpaceStore.get(context).setDraftSelection(emptyDraftChat.chatId, selection)
            }
        }

        override fun after() {
            try {
                runBlocking {
                    val settings = SettingsPreferences(context)
                    val appDatabase = AppDatabase.getDatabase(context)
                    val urls = appDatabase.baseUrlDao()
                    appDatabase.serverProfileDao().deleteHost(hostId)
                    previousEndpoint?.let { urls.setActive(it.id) }
                    settings.saveInferenceTarget(previousTarget)
                    settings.setTtsEnabled(previousTts)
                    val database = ChatDatabase.getDatabase(context)
                    val messages = database.messageDao()
                    messages.getAllMessages(chat.chatId).first().forEach { messages.deleteMessage(it) }
                    database.chatDao().deleteChat(chat)
                    database.chatDao().deleteChat(otherChat)
                    database.chatDao().deleteChat(emptyDraftChat)
                    val store = SpaceStore.get(context)
                    store.setDraftSelection(chat.chatId, null)
                    store.setDraftSelection(emptyDraftChat.chatId, null)
                    for (id in spaceIds) {
                        SpaceLocation.entries.forEach { location ->
                            if (id in store.catalog.value?.placements?.get(location).orEmpty()) {
                                store.setPinned(id, location, false)
                            }
                        }
                        context.filesDir.resolve("spaces").resolve(id).deleteRecursively()
                        context.filesDir.resolve("spaces/deleted").resolve(id).deleteRecursively()
                    }
                    store.refresh()
                }
            } finally {
                backend.close()
                RuntimeFlags.isUiTest = false
            }
        }
    }

    @get:Rule
    val rule = RuleChain.outerRule(environment).around(compose)

    @Test
    fun usesAnImportedImageAfterDeletingTheOriginalAndRemovingItFromTheNextVersion() {
        val context = compose.activity.applicationContext
        val store = SpaceStore.get(context)
        selectChat(chat)
        openLibrary()
        compose.onNodeWithTag("create-space").performClick()
        val addImages = compose.onNodeWithTag("space-add-images")
        compose.waitUntil(10_000) { addImages.isDisplayed() }
        val draft = requireNotNull(runBlocking { store.draftSelection(chat.chatId) })
        spaceIds += draft.id

        val source = File.createTempFile("space-asset-", ".png", context.cacheDir)
        val bitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
        val imageId = try {
            bitmap.eraseColor(Color.BLUE)
            source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            runBlocking {
                store.importDraftImages(context, chat.chatId, draft, listOf(Uri.fromFile(source))).addedImageIds.single()
            }
        } finally {
            bitmap.recycle()
            source.delete()
        }

        compose.activityRule.scenario.recreate()
        compose.waitUntil(10_000) {
            compose.onNodeWithText(context.getString(R.string.space_image_label, 1)).isDisplayed()
        }
        val path = spaceImagePath(imageId)
        val prompt = send(CREATE_WITH_IMAGE)
        assertTrue(prompt.contains(path))
        assertFalse(prompt.contains("data:image"))
        openSavedVersion()
        assertImageIsLoaded()
        assertEquals(listOf(imageId), requireNotNull(runBlocking { store.read(draft.id) }).images.map { it.id })

        compose.activityRule.scenario.recreate()
        openLibrary()
        val title = hasText("Image space")
        compose.onNode(hasTestTag("space-library-item") and (title or hasAnyDescendant(title))).performClick()
        assertImageIsLoaded()
        clickEnabled("revise-space")
        val remove = compose.onNodeWithTag("space-remove-image-$imageId")
        compose.waitUntil(10_000) { remove.isDisplayed() }
        remove.performClick()
        compose.waitUntil(10_000) { !remove.isDisplayed() }
        assertEquals(listOf(imageId), runBlocking { store.draftSelection(chat.chatId)?.removedImageIds })
        assertTrue(send(REVISE_WITHOUT_IMAGE).contains("次のパスへの参照を削除"))
        openSavedVersion()
        assertPageText("Image removed:0")
        assertEquals(emptyList<String>(), runBlocking { store.read(draft.id)?.images?.map { it.id } })
        clickEnabled("space-versions")
        clickEnabled("space-version-1")
        assertImageIsLoaded()
    }

    @Test
    fun deletesOneSpaceAndItsPinsWithoutReplayingItsSavedReply() {
        val context = compose.activity.applicationContext
        val store = SpaceStore.get(context)
        selectChat(chat)
        openLibrary()
        compose.onNodeWithTag("create-space").performClick()
        compose.waitUntil(10_000) { compose.onNodeWithTag("space-exit-editing").isDisplayed() }
        val id = requireNotNull(runBlocking { store.draftSelection(chat.chatId) }).id.also { spaceIds += it }
        val otherId = UUID.randomUUID().toString().also { spaceIds += it }
        send(CREATE)
        openSavedVersion()
        assertPageText("First:0")
        evaluate("localStorage.setItem('test-count', '7')")
        val old = requireNotNull(runBlocking { store.read(id) })
        clickEnabled("space-close-viewer")
        runBlocking {
            savePlacementSpace(store, otherId, "Surviving space", 1)
            store.setPinned(id, SpaceLocation.SIDEBAR, true)
            store.setPinned(id, SpaceLocation.TAB, true)
            store.setPinned(otherId, SpaceLocation.TAB, true)
            store.setDraftSelection(otherChat.chatId, SpaceDraftSelection(id))
        }
        openLibrary()
        clickEnabled("space-delete-$id")
        clickEnabled("space-cancel-delete")
        assertEquals(old, runBlocking { store.read(id) })
        clickEnabled("space-delete-$id")
        clickEnabled("space-confirm-delete")
        compose.waitUntil(15_000) { !compose.onNodeWithTag("space-confirm-delete").isDisplayed() }
        compose.onNodeWithTag("space-delete-$id").assertDoesNotExist()
        compose.onNodeWithTag("space-delete-$otherId").assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.space_delete_cleanup_failed)).assertDoesNotExist()
        val reopened = SpaceStore(context.filesDir.resolve("spaces"))
        runBlocking {
            reopened.loadCatalog()
            assertTrue(reopened.isDeleted(id))
            assertNull(reopened.catalog.value?.get(id))
            assertEquals(listOf(otherId), reopened.catalog.value?.placements?.tabs)
            assertEquals(emptyList<String>(), reopened.catalog.value?.placements?.sidebar)
            assertNull(reopened.draftSelection(chat.chatId))
            assertNull(reopened.draftSelection(otherChat.chatId))
            assertFalse(context.filesDir.resolve("spaces/$id").exists())
            val replay = runCatching {
                reopened.save(
                    SpaceRequest(id, 0, CREATE),
                    checkNotNull(old.version.messageId),
                    SpaceDocument.fromReply(spaceReply("First", "1")),
                    old.javaScript,
                )
            }
            assertTrue(replay.exceptionOrNull() is FileNotFoundException)
        }
        compose.activityRule.scenario.recreate()
        compose.waitUntil(10_000) { compose.onNodeWithTag("space-main-tab-$otherId").isDisplayed() }
        compose.onNodeWithTag("space-main-tab-$id").assertDoesNotExist()
        compose.onNodeWithTag("open-saved-space").assertDoesNotExist()
    }

    @Test
    fun fullHeightSpaceUsesTheRemainingViewportWithoutUnrequestedConnections() {
        val context = compose.activity.applicationContext
        val store = SpaceStore.get(context)
        val id = UUID.randomUUID().toString().also { spaceIds += it }
        val title = "Full height Space menu"
        val source = """
            ${FENCE}html
            <!doctype html><html><head><meta charset="utf-8"><title>$title</title>
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <style>
              html, body { height: 100%; margin: 0; }
              body { display: flex; flex-direction: column; overflow: hidden; }
              main { flex: 1 1 auto; min-height: 0; overflow: auto; }
              .menu-card { display: block; min-height: 64px; }
            </style></head>
            <body><main id="menu"></main>
            <script type="text/typescript">
              const menu = document.querySelector('#menu');
              for (let i = 1; i <= 20; i++) {
                const card = document.createElement('div');
                card.className = 'menu-card';
                card.textContent = 'Card ' + i;
                menu?.appendChild(card);
              }
            </script></body></html>
            $FENCE
        """.trimIndent()
        runBlocking {
            val document = SpaceDocument.fromReply(source)
            val script = compileSpaceTypeScript(context, document.typeScript)
            store.save(SpaceRequest(id, 0, title), 1, document, script)
        }

        selectChat(chat)
        openLibrary()
        val itemTitle = hasText(title)
        val item = compose.onNode(hasTestTag("space-library-item") and (itemTitle or hasAnyDescendant(itemTitle)))
        compose.waitUntil(10_000) { item.isDisplayed() }
        item.performClick()
        compose.waitUntil(10_000) { compose.onNodeWithTag("space-web-view").isDisplayed() }
        compose.waitUntil(10_000) { evaluate("document.querySelectorAll('.menu-card').length") == "20" }
        val sizes = JSONArray(evaluate("""
            [innerHeight, document.documentElement.offsetHeight, document.body.offsetHeight,
             document.querySelector('main').clientHeight,
             document.querySelectorAll('.menu-card')[1].getBoundingClientRect().bottom]
        """.trimIndent()))
        val viewport = sizes.getInt(0)
        assertTrue("Expected the full Space viewport: $sizes", viewport > 200)
        assertEquals(viewport, sizes.getInt(1))
        assertEquals(viewport, sizes.getInt(2))
        assertTrue("The menu must be visible: $sizes", sizes.getInt(3) > 200)
        assertTrue(sizes.getDouble(4) <= viewport)
        val lastCard = JSONArray(evaluate("""
            (() => {
                const menu = document.querySelector('main');
                menu.scrollTop = menu.scrollHeight;
                const last = menu.lastElementChild.getBoundingClientRect();
                return [last.top, last.bottom];
            })()
        """.trimIndent()))
        assertTrue(lastCard.getDouble(0) >= 0 && lastCard.getDouble(1) <= viewport + 1)
        val metrics = compose.activity.windowManager.currentWindowMetrics
        val insets = metrics.windowInsets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val page = allOf(isAssignableFrom(WebView::class.java), isAndroidViewDisplayed())
        onView(page).inRoot(withDecorView(hasDescendant(page))).check { view, missing ->
            if (missing != null) throw missing
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            val bottom = location[1] + view.height
            assertTrue("WebView bottom $bottom overlaps the system bars", bottom <= metrics.bounds.bottom - insets.bottom + 1)
        }
        for (tag in listOf("gmail", "hotmail", "drive", "tasks", "calendar")) {
            compose.onNodeWithTag("space-$tag-open").assertDoesNotExist()
        }
        compose.onNode(hasTestTag("space-placement-$id") and hasAnyAncestor(hasTestTag("space-viewer")))
            .assertIsDisplayed()
    }

    @Test
    fun showsTheDeviceClockAndStoresWeatherLocationPerSpace() {
        val context = compose.activity.applicationContext
        val store = SpaceStore.get(context)
        selectChat(chat)
        openLibrary()
        clickEnabled("create-space")
        compose.waitUntil(10_000) { compose.onNodeWithTag("space-exit-editing").isDisplayed() }
        val id = requireNotNull(runBlocking { store.draftSelection(chat.chatId) }).id.also { spaceIds += it }
        val prompt = send(CREATE_WITH_WEATHER)
        assertTrue(prompt.contains("<time $SPACE_CLOCK_SLOT>"))
        assertTrue(prompt.contains("<section $SPACE_WEATHER_SLOT>"))
        openSavedVersion()
        assertPageText("Clock and weather:0")
        val timeExpression = "Math.abs(Date.parse(document.querySelector('time').dateTime) - Date.now()) < 2200"
        assertEquals("true", evaluate(timeExpression))
        assertEquals(
            "\"unconfigured\"",
            evaluate("document.querySelector('[$SPACE_WEATHER_SLOT]').dataset.lamiWeatherState"),
        )
        clickEnabled("space-weather-settings")
        compose.onNodeWithTag("space-weather-place").performTextReplacement("東京")
        clickEnabled("space-weather-save")
        compose.waitUntil(10_000) { !compose.onNodeWithTag("space-weather-place").isDisplayed() }
        val reopened = SpaceStore(context.filesDir.resolve("spaces"))
        runBlocking {
            reopened.loadWeatherPlace(id)
            assertEquals("東京", reopened.weatherPlace(id).first())
            assertNull(reopened.weatherPlace(UUID.randomUUID().toString()).first())
        }
    }

    @Test
    fun createsRejectsAndRevisesThenReopensSavedVersions() {
        val context = compose.activity.applicationContext
        val database = ChatDatabase.getDatabase(context)
        val mcpInstruction = "/mcp Google Drive"
        selectChat(chat)
        compose.onNodeWithTag("chat-composer-input").performTextReplacement(mcpInstruction)
        clickEnabled("chat-composer-send")
        compose.onNodeWithTag("mcp_session_dialog").assertIsDisplayed()
        assertNull(backend.chatRequests.poll(300, TimeUnit.MILLISECONDS))
        assertTrue(runBlocking { database.messageDao().getAllMessages(chat.chatId).first().isEmpty() })
        pressBack()
        compose.onNodeWithTag("mcp_session_dialog").assertDoesNotExist()

        openLibrary()
        compose.onNodeWithTag("create-space").performClick()
        val spaceInstruction = "$mcpInstruction を見出しにしてください。"
        val externalPrompt = send(spaceInstruction)
        assertTrue(externalPrompt.contains("<script type=\"text/typescript\">"))
        assertTrue(externalPrompt.endsWith(spaceInstruction))
        val question = runBlocking {
            database.messageDao().getAllMessages(chat.chatId).first().first { it.isSendbyMe }
        }
        val request = requireNotNull(SpaceRequest.decode(question.message))
        assertEquals(spaceInstruction, request.instruction)
        val id = request.id.also { spaceIds += it }
        val store = SpaceStore(context.filesDir.resolve("spaces"))
        openSavedVersion()
        assertPageText("First:0")
        assertEquals("\"First:1\"", evaluate("document.querySelector('#increment').click(); document.querySelector('#result').textContent"))
        val first = requireNotNull(runBlocking { store.read(id) })
        assertTrue(first.source.contains("const step: number = 1"))
        assertFalse(first.javaScript.contains(": number"))
        compose.onNodeWithTag("revise-space").performClick()

        val editing = compose.onNodeWithTag("space-exit-editing")
        compose.waitUntil(10_000) { editing.isDisplayed() }
        selectChat(otherChat)
        compose.waitUntil(10_000) { !editing.isDisplayed() }
        assertEquals(id, runBlocking { store.draftSelection(chat.chatId)?.id })
        assertNull(runBlocking { store.draftSelection(otherChat.chatId) })
        selectChat(chat)
        compose.waitUntil(10_000) { editing.isDisplayed() }

        assertTrue(send(INVALID).contains(first.source))
        val error = compose.onNodeWithTag("space-check-error")
        compose.waitUntil(50_000) { error.isDisplayed() }
        assertTrue(error.fetchSemanticsNode().config[SemanticsProperties.Text].joinToString().contains("TS2322"))
        compose.onNodeWithTag("space-error-details").performClick()
        compose.onNodeWithTag("space-diagnostic-details").assertTextContains("TS2304", substring = true)
        compose.onNodeWithText(compose.activity.getString(R.string.space_close)).performClick()
        assertEquals(listOf(1), runBlocking { store.versions(id).map { it.number } })

        compose.activityRule.scenario.recreate()
        compose.waitUntil(50_000) { error.isDisplayed() && editing.isDisplayed() }
        compose.onNodeWithTag("open-last-passing-space").performClick()
        compose.waitUntil(10_000) { compose.onNodeWithTag("space-web-view").isDisplayed() }
        assertPageText("First:1")
        compose.onNodeWithTag("space-close-viewer").performClick()

        val retry = compose.onNode(hasTestTag("space-retry-request") and isEnabled())
        val input = compose.onNodeWithTag("chat-composer-input")
        input.performTextReplacement("保留中の依頼")
        retry.performClick()
        compose.waitUntil(10_000) { retry.isDisplayed() }
        input.assertTextContains("保留中の依頼")
        input.performTextReplacement("")
        retry.performClick()
        compose.waitUntil(10_000) { compose.onNode(hasTestTag("chat-composer-input") and hasText(INVALID)).isDisplayed() }
        val retryPrompt = sendCurrent()
        assertTrue(retryPrompt.endsWith(INVALID))
        assertTrue(retryPrompt.contains(first.source) && retryPrompt.contains("TS2322"))
        openSavedVersion()
        assertPageText("Second:1")
        assertEquals(listOf(2, 1), runBlocking { store.versions(id).map { it.number } })

        compose.activityRule.scenario.recreate()
        openLibrary()
        val spaceTitle = hasText("Second")
        compose.onNode(hasTestTag("space-library-item") and (spaceTitle or hasAnyDescendant(spaceTitle))).performClick()
        assertPageText("Second:1")
        compose.onNodeWithTag("space-versions").performClick()
        compose.onNodeWithTag("space-version-1").performClick()
        assertPageText("First:1")
        compose.onNodeWithTag("space-restore-version").performClick()
        val origin = compose.onNodeWithTag("space-restore-origin")
        compose.waitUntil(10_000) { origin.isDisplayed() && compose.onNodeWithTag("space-web-view").isDisplayed() }
        origin.assertTextContains("v1", substring = true)
        compose.onNodeWithTag("space-versions").assertTextContains("v3")
        assertPageText("First:1")
        assertEquals("\"First:2\"", evaluate("document.querySelector('#increment').click(); document.querySelector('#result').textContent"))

        runBlocking {
            val restored = requireNotNull(store.read(id))
            assertEquals(listOf(3, 2, 1), store.versions(id).map { it.number })
            assertEquals(first.version.number, restored.version.restoredFrom)
            assertNull(restored.version.messageId)
            assertEquals(first.source, restored.source)
            assertEquals(first.javaScript, restored.javaScript)
            assertEquals(first.version, store.accepted(id, requireNotNull(first.version.messageId)))
        }
        assertTrue(backend.chatRequests.isEmpty())

        compose.onNodeWithTag("space-versions").performClick()
        compose.onNodeWithTag("space-version-2").performClick()
        assertPageText("Second:2")
        compose.onNodeWithTag("revise-space").performClick()
        val revisedPrompt = send(REVISE_RESTORED)
        assertTrue(revisedPrompt.contains(first.source))
        openSavedVersion()
        assertPageText("After restore:2")
        runBlocking {
            val lastQuestion = database.messageDao().getAllMessages(chat.chatId).first().last { it.isSendbyMe }
            assertEquals(3, requireNotNull(SpaceRequest.decode(lastQuestion.message)).baseVersion)
            assertEquals(listOf(4, 3, 2, 1), store.versions(id).map { it.number })
        }
        compose.onNodeWithTag("space-close-viewer").performClick()
        editing.performClick()
        compose.waitUntil(10_000) { !editing.isDisplayed() }
        assertNull(runBlocking { store.draftSelection(chat.chatId) })
        assertEquals(emptyDraftChat, runBlocking { database.chatDao().getChatById(emptyDraftChat.chatId) })
    }

    @Test
    fun repairsTheVersionThatFailedAtRuntimeAfterRecreatingTheActivity() {
        val context = compose.activity.applicationContext
        val database = ChatDatabase.getDatabase(context)
        val store = SpaceStore.get(context)
        selectChat(chat)
        openLibrary()
        compose.onNodeWithTag("create-space").performClick()
        send(CREATE_RUNTIME_ERROR)
        openSavedVersion()
        val firstRequest = runBlocking {
            val question = database.messageDao().getAllMessages(chat.chatId).first().first { it.isSendbyMe }
            requireNotNull(SpaceRequest.decode(question.message))
        }
        val id = firstRequest.id.also { spaceIds += it }
        val original = requireNotNull(runBlocking { store.read(id) })
        assertPageText("Original:0")
        waitForRuntimeError(STARTUP_ERROR)
        compose.onNodeWithTag("space-runtime-details").assertTextContains("JavaScript", substring = true)
        compose.onNodeWithTag("space-runtime-dismiss").performClick()
        compose.onNodeWithTag("space-runtime-error").assertDoesNotExist()

        compose.onNodeWithTag("revise-space").performClick()
        send(REPLACE_RUNTIME_ERROR)
        openSavedVersion()
        assertPageText("Newer:0")
        compose.onNodeWithTag("space-runtime-error").assertDoesNotExist()
        val newer = requireNotNull(runBlocking { store.read(id) })
        compose.onNodeWithTag("space-close-viewer").performClick()
        compose.onNodeWithTag("chat-composer-input").performTextReplacement(PENDING_INSTRUCTION)
        openSavedVersion()
        compose.onNodeWithTag("space-versions").performClick()
        compose.onNodeWithTag("space-version-1").performClick()
        waitForRuntimeError(STARTUP_ERROR)
        assertPageText("Original:0")
        evaluate("document.querySelector('#increment').click()")
        waitForRuntimeError(ASYNC_ERROR)
        compose.onNodeWithTag("space-runtime-repair").performClick()

        val filledInput = compose.onNode(hasTestTag("chat-composer-input") and hasText(ASYNC_ERROR, substring = true))
        compose.waitUntil(10_000) { filledInput.isDisplayed() }
        filledInput.assertTextContains(PENDING_INSTRUCTION, substring = true)
        filledInput.assertTextContains("v1", substring = true)
        assertTrue(backend.chatRequests.isEmpty())
        val repair = requireNotNull(runBlocking { store.draftSelection(chat.chatId)?.repair })
        assertEquals(1, repair.version)

        compose.activityRule.scenario.recreate()
        compose.waitUntil(10_000) { filledInput.isDisplayed() }
        val prompt = sendCurrent()
        assertTrue(prompt.contains(original.source))
        assertFalse(prompt.contains(newer.source))
        assertTrue(prompt.substringAfterLast("ユーザーの依頼\n").contains(ASYNC_ERROR))
        openSavedVersion()
        assertPageText("Repaired:1")
        runBlocking {
            val question = database.messageDao().getAllMessages(chat.chatId).first().last { it.isSendbyMe }
            val request = requireNotNull(SpaceRequest.decode(question.message))
            assertEquals(2, request.baseVersion)
            assertEquals(repair, request.repairSource)
            assertEquals(listOf(3, 2, 1), store.versions(id).map { it.number })
            assertEquals(SpaceDraftSelection(id), store.draftSelection(chat.chatId))
        }
    }

    @Test
    fun placesAndReordersSpacesInTheSidebarAndMainTabs() {
        val context = compose.activity.applicationContext
        val store = SpaceStore.get(context)
        val first = UUID.randomUUID().toString().also { spaceIds += it }
        val second = UUID.randomUUID().toString().also { spaceIds += it }
        runBlocking {
            savePlacementSpace(store, first, "Focus", 1)
            savePlacementSpace(store, second, "Checklist", 1)
        }
        selectChat(chat)
        openLibrary()
        for (id in listOf(first, second)) {
            compose.onNodeWithTag("space-placement-$id").performClick()
            clickEnabled("space-place-sidebar")
            compose.waitUntil(10_000) { id in store.catalog.value?.placements?.sidebar.orEmpty() }
            clickEnabled("space-place-tab")
            compose.waitUntil(10_000) { id in store.catalog.value?.placements?.tabs.orEmpty() }
            if (id == second) {
                clickEnabled("space-place-sidebar-earlier")
                clickEnabled("space-place-tab-earlier")
            }
            clickEnabled("space-close-placement")
        }
        compose.onNodeWithText(compose.activity.getString(R.string.space_close)).performClick()

        val expected = listOf(second, first)
        val reopened = SpaceStore(context.filesDir.resolve("spaces"))
        assertEquals(SpacePlacements(sidebar = expected, tabs = expected), runBlocking {
            reopened.loadCatalog()
            reopened.catalog.value?.placements
        })
        val firstTab = compose.onNodeWithTag("space-main-tab-$first")
        val secondTab = compose.onNodeWithTag("space-main-tab-$second")
        val firstTabBounds = firstTab.fetchSemanticsNode().boundsInRoot
        val secondTabBounds = secondTab.fetchSemanticsNode().boundsInRoot
        assertTrue("Checklist $secondTabBounds should precede Focus $firstTabBounds", secondTabBounds.left < firstTabBounds.left)

        val input = compose.onNodeWithTag("chat-composer-input")
        input.performTextReplacement(PENDING_INSTRUCTION)
        firstTab.performClick()
        assertPageText("Focus:0")
        assertEquals("\"Focus:1\"", evaluate("document.querySelector('#increment').click(); document.querySelector('#result').textContent"))
        input.assertDoesNotExist()
        secondTab.performClick()
        assertPageText("Checklist:0")

        compose.activityRule.scenario.recreate()
        assertPageText("Checklist:0")
        secondTab.assertIsSelected()
        compose.onNodeWithTag("space-chat-tab").performClick()
        input.assertTextContains(PENDING_INSTRUCTION)

        runBlocking { savePlacementSpace(store, first, "Focus updated", 2) }
        compose.onNodeWithContentDescription("チャット一覧").performClick()
        val firstShortcut = compose.onNodeWithTag("space-sidebar-$first")
        val secondShortcut = compose.onNodeWithTag("space-sidebar-$second")
        assertTrue(secondShortcut.fetchSemanticsNode().boundsInRoot.top < firstShortcut.fetchSemanticsNode().boundsInRoot.top)
        firstShortcut.performClick()
        assertPageText("Focus updated:1")
        firstTab.assertIsSelected().assertTextContains("Focus updated")

        compose.onNodeWithTag("space-placement-$first").performClick()
        clickEnabled("space-place-tab")
        clickEnabled("space-close-placement")
        compose.waitUntil(10_000) { input.isDisplayed() }
        firstTab.assertDoesNotExist()
        compose.onNodeWithContentDescription("チャット一覧").performClick()
        firstShortcut.performClick()
        assertPageText("Focus updated:1")

        compose.onNodeWithTag("space-placement-$first").performClick()
        clickEnabled("space-place-sidebar")
        clickEnabled("space-close-placement")
        compose.onNodeWithTag("space-close-viewer").performClick()
        openLibrary()
        compose.onNodeWithTag("space-placement-$first").assertIsDisplayed()
        assertEquals(SpacePlacements(sidebar = listOf(second), tabs = listOf(second)), store.catalog.value?.placements)
    }

    private suspend fun savePlacementSpace(store: SpaceStore, id: String, title: String, version: Int) {
        val document = SpaceDocument.fromReply(spaceReply(title, "1"))
        val script = compileSpaceTypeScript(compose.activity.applicationContext, document.typeScript)
        store.save(SpaceRequest(id, version - 1, title), version, document, script)
    }

    private fun clickEnabled(tag: String) {
        val button = compose.onNode(hasTestTag(tag) and isEnabled())
        compose.waitUntil(10_000) { button.isDisplayed() }
        button.performClick()
    }

    private fun waitForRuntimeError(message: String) {
        val details = compose.onNode(hasTestTag("space-runtime-details") and hasText(message, substring = true))
        compose.waitUntil(10_000) { details.isDisplayed() }
    }

    private fun selectChat(chat: Chat) {
        val drawer = compose.onNodeWithContentDescription("チャット一覧")
        compose.waitUntil(30_000) { drawer.isDisplayed() }
        drawer.performClick()
        compose.onNodeWithText(chat.title).performClick()
    }

    private fun openLibrary() {
        compose.onNodeWithContentDescription("チャット一覧").performClick()
        compose.onNodeWithTag("open-spaces").performClick()
        compose.onNodeWithTag("create-space").assertIsDisplayed()
    }

    private fun send(instruction: String): String {
        compose.onNodeWithTag("chat-composer-input").performTextReplacement(instruction)
        return sendCurrent()
    }

    private fun sendCurrent(): String {
        val send = compose.onNode(hasTestTag("chat-composer-send") and isEnabled())
        compose.waitUntil(20_000) { send.isDisplayed() }
        // The keyboard can move the composer between the visibility check and a touch event.
        send.performSemanticsAction(SemanticsActions.OnClick)
        return currentPrompt(requireNotNull(backend.chatRequests.poll(20, TimeUnit.SECONDS)).body)
    }

    private fun openSavedVersion() {
        val open = compose.onNodeWithTag("open-saved-space")
        val error = compose.onNodeWithTag("space-check-error")
        compose.waitUntil(50_000) { open.isDisplayed() || error.isDisplayed() }
        if (error.isDisplayed()) {
            throw AssertionError(error.fetchSemanticsNode().config[SemanticsProperties.Text].joinToString())
        }
        open.performClick()
        compose.waitUntil(10_000) { compose.onNodeWithTag("space-web-view").isDisplayed() }
    }

    private fun assertPageText(expected: String) {
        compose.waitUntil(10_000) { compose.onNodeWithTag("space-web-view").isDisplayed() }
        val deadline = SystemClock.elapsedRealtime() + 10_000
        do {
            val text = evaluate("document.querySelector('#result')?.textContent")
            if (text == JSONObject.quote(expected)) return
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        assertEquals(JSONObject.quote(expected), evaluate("document.querySelector('#result')?.textContent"))
    }

    private fun assertImageIsLoaded() {
        compose.waitUntil(10_000) { compose.onNodeWithTag("space-web-view").isDisplayed() }
        val deadline = SystemClock.elapsedRealtime() + 10_000
        val width = "document.querySelector('#asset')?.naturalWidth"
        do {
            if (evaluate(width) == "32") return
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        assertEquals("32", evaluate(width))
    }

    private fun evaluate(script: String): String {
        val result = CompletableFuture<String>()
        val page = allOf(isAssignableFrom(WebView::class.java), isAndroidViewDisplayed())
        onView(page).inRoot(withDecorView(hasDescendant(page))).check { view, missing ->
            if (missing != null) throw missing
            (view as WebView).evaluateJavascript(script) { result.complete(it) }
        }
        return result.get(5, TimeUnit.SECONDS)
    }

    companion object {
        private const val CREATE = "押した回数を数えるスペースを作ってください。"
        private const val CREATE_WITH_IMAGE = "画像1を表示するスペースを作ってください。"
        private const val REVISE_WITHOUT_IMAGE = "画像を外して表示を変更してください。"
        private const val CREATE_WITH_WEATHER = "端末の時計と天気予報を表示してください。"
        private val IMAGE_PATH = Regex("""/images/[0-9a-f-]{36}\.webp""")
        private const val INVALID = "増分の型が間違っている改版を試します。"
        private const val REVISE_RESTORED = "復元したスペースの増分を3にしてください。"
        private const val CREATE_RUNTIME_ERROR = "実行時エラーのあるスペースを作ってください。"
        private const val REPLACE_RUNTIME_ERROR = "現在のスペースを別の実装に置き換えてください。"
        private const val STARTUP_ERROR = "Startup sample failed"
        private const val ASYNC_ERROR = "Async increment failed"
        private const val PENDING_INSTRUCTION = "入力済みの要望も維持してください。"
        private val RUNTIME_FAILURES = """
            setTimeout(() => { throw new Error("$STARTUP_ERROR"); }, 0);
            document.querySelector("#increment")?.addEventListener("click", () => {
                setTimeout(() => { void Promise.reject(new Error("$ASYNC_ERROR")); }, 200);
            });
        """.trimIndent()
        private const val FENCE = "\u0060\u0060\u0060"
        private const val INVALID_DECLARATIONS =
            "const label: string = 1; const enabled: boolean = 1; const missing: number = undefinedValue;"

        private fun currentPrompt(body: JSONObject): String {
            val messages = body.getJSONArray("messages")
            return messages.getJSONObject(messages.length() - 1).getString("content")
        }

        private fun spaceReply(
            title: String,
            step: String,
            extraTypeScript: String = "",
            imagePath: String? = null,
            widgets: Boolean = false,
        ): String = """
            ${FENCE}html
            <!doctype html>
            <html lang="ja">
            <head><meta charset="utf-8"><title>$title</title></head>
            <body>
            <p id="result"></p><button id="increment">追加</button>
            ${imagePath?.let { """<img id="asset" src="$it" alt="素材">""" }.orEmpty()}
            ${if (widgets) "<time $SPACE_CLOCK_SLOT></time><section $SPACE_WEATHER_SLOT></section>" else ""}
            <script type="text/typescript">
            const step: number = $step;
            $extraTypeScript
            const name: string = "$title";
            const result = document.querySelector("#result");
            const increment = document.querySelector("#increment");
            if (result && increment) {
              let value = Number(localStorage.getItem("test-count") ?? "0");
              const render = () => { result.textContent = name + ":" + value; };
              increment.addEventListener("click", () => {
                value += step;
                localStorage.setItem("test-count", String(value));
                render();
              });
              render();
            }
            </script>
            </body>
            </html>
            $FENCE
        """.trimIndent()
    }
}
