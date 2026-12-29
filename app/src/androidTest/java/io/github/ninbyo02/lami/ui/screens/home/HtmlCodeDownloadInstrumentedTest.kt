package io.github.ninbyo02.lami.ui.screens.home

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onNodeWithText
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.codex.CodexConversation
import io.github.ninbyo02.lami.codex.CodexHtmlArtifact
import io.github.ninbyo02.lami.codex.CodexHtmlClient
import io.github.ninbyo02.lami.codex.CodexHtmlMessage
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.ui.text.Segment
import io.github.ninbyo02.lami.ui.text.parseFencedCodeSegments
import io.github.ninbyo02.lami.util.HtmlCodeDownload
import io.github.ninbyo02.lami.viewmodels.StrataConnectionSettings
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.Assume.assumeTrue
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipInputStream

class HtmlCodeDownloadInstrumentedTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()
    private val resolver get() = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver

    @Test
    fun storedFusedHtmlFenceAlsoShowsDownloadButton() {
        composeTestRule.setContent {
            MaterialTheme {
                PlainAssistantMessage("保存してください。\n```html<!doctype html>\n<html><body>ゲーム</body></html>\n```")
            }
        }
        composeTestRule.onNodeWithTag("downloadHtmlCode").assertIsDisplayed()
        composeTestRule.onNodeWithTag("shareHtmlCode").assertIsDisplayed()
    }

    /** Opt-in recovery of the exact response reported by the user. */
    @Test
    fun restoreReportedHtmlResponseAndSaveItsOriginalSource() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("restoreReportedHtml") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val recovery = JSONObject(app.filesDir.resolve("html-download-recovery.json").readText())
        val message = recovery.getString("message")
        val code = parseFencedCodeSegments(message).filterIsInstance<Segment.Code>().single()
        assertTrue(code.isClosed)
        val uri = HtmlCodeDownload.save(resolver, code.code, recovery.getString("fileName"))
        assertEquals("\uFEFF${code.code}", resolver.openInputStream(uri)!!.bufferedReader(Charsets.UTF_8).use { it.readText() })
        InstrumentationRegistry.getArguments().getString("htmlBrowserPackage")?.let { browser ->
            app.grantUriPermission(browser, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val statement = ChatDatabase.getDatabase(app).openHelper.writableDatabase.compileStatement(
            "UPDATE chat_table SET message = ? WHERE messageID = ? AND message = ?",
        )
        try {
            statement.bindString(1, message)
            statement.bindLong(2, recovery.getLong("messageID"))
            statement.bindString(3, recovery.getString("oldMessage"))
            assertEquals("Only the reported response must be updated", 1, statement.executeUpdateDelete())
        } finally {
            statement.close()
        }
        resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)!!.use {
            assertTrue(it.moveToFirst())
            println("Recovered HTML saved: ${it.getString(0)} ($uri)")
        }
    }

    @Test
    fun downloadIsPublishedAsUtf8HtmlAndCanBeGrantedToAnExternalBrowser() {
        val code = "<!DOCTYPE html><html><button onclick=\"this.textContent='動いた'\">実行</button></html>"
        val uri = HtmlCodeDownload.save(resolver, code)
        try {
            resolver.query(uri, arrayOf(
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.MIME_TYPE,
                MediaStore.Downloads.RELATIVE_PATH,
                MediaStore.Downloads.IS_PENDING,
            ), null, null, null)!!.use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertTrue(cursor.getString(0).endsWith(".html"))
                assertEquals("text/html", cursor.getString(1))
                assertEquals("Download/LAMI/", cursor.getString(2))
                assertEquals(0, cursor.getInt(3))
            }
            val bytes = resolver.openInputStream(uri)!!.use { it.readBytes() }
            assertArrayEquals(("\uFEFF" + code).toByteArray(Charsets.UTF_8), bytes)
            val intent = HtmlCodeDownload.openIntent(uri)
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(uri, intent.data)
            assertEquals("text/html", intent.type)
            assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals(uri, intent.clipData!!.getItemAt(0).uri)

        } finally {
            resolver.delete(uri, null, null)
        }
    }

    @Test
    fun codeBlockButtonSavesTheSourceAndOffersToOpenIt() {
        val code = "<html><body>HTMLダウンロードテスト</body></html>"
        val before = downloads()
        try {
            composeTestRule.setContent {
                MaterialTheme { PlainAssistantMessage("```html\n$code\n```") }
            }
            composeTestRule.onNodeWithTag("downloadHtmlCode").assertIsDisplayed().performClick()
            composeTestRule.waitUntil(10_000) {
                composeTestRule.onAllNodes(androidx.compose.ui.test.hasTestTag("openDownloadedHtml"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("openDownloadedHtml").assertIsDisplayed()
            composeTestRule.onNodeWithTag("htmlDownloadStatus").assertIsDisplayed()
            val uri = (downloads() - before).single()
            assertEquals("\uFEFF$code", resolver.openInputStream(uri)!!.bufferedReader(Charsets.UTF_8).use { it.readText() })
        } finally {
            (downloads() - before).forEach { resolver.delete(it, null, null) }
        }
    }

    @Test
    fun largeGameSourceUsesABoundedPreviewAndDownloadsTheFullHtml() {
        val code = "<html>\n<body>\n<!-- ${"x".repeat(1_400_000)} -->\n<button>ゲームを開始</button>\n</body>\n</html>"
        val before = downloads()
        try {
            composeTestRule.setContent {
                MaterialTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        PlainAssistantMessage("```html\n$code\n```")
                    }
                }
            }
            composeTestRule.onNodeWithTag("htmlCodePreview").assertIsDisplayed()
            composeTestRule.onNodeWithTag("openHtmlBrowserPlayer").assertIsDisplayed()
            composeTestRule.onNodeWithText("ゲームを開始", substring = true).assertDoesNotExist()
            composeTestRule.onNodeWithTag("downloadHtmlCode").performClick()
            composeTestRule.waitUntil(10_000) {
                composeTestRule.onAllNodes(androidx.compose.ui.test.hasTestTag("openDownloadedHtml"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            val uri = (downloads() - before).single()
            val saved = resolver.openInputStream(uri)!!.bufferedReader(Charsets.UTF_8).use { it.readText() }
            assertTrue("The saved HTML must include the entire source", saved == "\uFEFF$code")
        } finally {
            (downloads() - before).forEach { resolver.delete(it, null, null) }
        }
    }

    @Test
    fun shareButtonPackagesTheNamedHtmlAndOpensTheSharesheet() {
        val code = "<html><button onclick=\"this.textContent='プレイ中'\">スタート</button></html>"
        val fileName = "lami-share-${System.nanoTime()}.html"
        val before = downloads(HtmlCodeDownload.ZIP_MIME_TYPE)
        val share = AtomicReference<Intent>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CHOOSER) return null
                share.set(intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            composeTestRule.setContent {
                MaterialTheme {
                    PlainAssistantMessage("ダウンロード用HTML（PCの保存ファイル）: $fileName\n\n```html\n$code\n```")
                }
            }
            composeTestRule.onNodeWithTag("shareHtmlCode").assertIsDisplayed().performClick()
            composeTestRule.waitUntil(10_000) { share.get() != null }
            val uri = (downloads(HtmlCodeDownload.ZIP_MIME_TYPE) - before).single()
            val intent = share.get()
            assertEquals(Intent.ACTION_SEND, intent.action)
            assertEquals("application/zip", intent.type)
            assertEquals(uri, intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
            assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals(uri, intent.clipData!!.getItemAt(0).uri)
            resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)!!.use {
                assertTrue(it.moveToFirst())
                assertEquals(fileName.removeSuffix(".html") + ".zip", it.getString(0))
            }
            ZipInputStream(resolver.openInputStream(uri)!!).use { archive ->
                assertEquals(fileName, archive.nextEntry.name)
                assertArrayEquals(("\uFEFF" + code).toByteArray(Charsets.UTF_8), archive.readBytes())
                assertNull(archive.nextEntry)
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            (downloads(HtmlCodeDownload.ZIP_MIME_TYPE) - before).forEach { resolver.delete(it, null, null) }
        }
    }

    @Test
    fun streamingClosedCodeDoesNotOfferAnIncompleteDownload() {
        composeTestRule.setContent {
            MaterialTheme {
                PlainAssistantMessage("```html\n<html>生成中</html>\n```\n続き", isStreaming = true)
            }
        }
        composeTestRule.onNodeWithTag("downloadHtmlCode").assertDoesNotExist()
        composeTestRule.onNodeWithTag("shareHtmlCode").assertDoesNotExist()
    }

    @Test
    fun revisedLargeHtmlStaysCompactButDownloadsTheEntireFileWithLiteralEscapes() {
        val code = "<html><script>const separator = '\\n';</script>\n" +
            (1..60).joinToString("\n") { "<!-- HTML revision line $it -->" } + "\n</html>"
        val before = downloads()
        try {
            composeTestRule.setContent {
                MaterialTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        PlainAssistantMessage("修正後の完成ファイルです。\n````html\n$code\n````")
                    }
                }
            }
            composeTestRule.onNodeWithTag("downloadHtmlCode").assertIsDisplayed().performClick()
            composeTestRule.waitUntil(10_000) { downloads().size > before.size }
            val uri = (downloads() - before).single()
            assertEquals("\uFEFF$code", resolver.openInputStream(uri)!!.bufferedReader(Charsets.UTF_8).use { it.readText() })
            composeTestRule.onNodeWithText("<!-- HTML revision line 60 -->").assertDoesNotExist()
            composeTestRule.onNodeWithTag("expandCodeBlock").performScrollTo().performClick()
            composeTestRule.onNodeWithText("<!-- HTML revision line 60 -->").assertExists()
        } finally {
            (downloads() - before).forEach { resolver.delete(it, null, null) }
        }
    }

    @Test
    fun completeDocumentWithoutFinalMarkdownFenceCanStillBeDownloaded() {
        composeTestRule.setContent {
            MaterialTheme { PlainAssistantMessage("```html\n<html>修正版</html>") }
        }
        composeTestRule.onNodeWithTag("downloadHtmlCode").assertIsDisplayed()
    }

    @Test
    fun unexecutedEditIsShownAsAnErrorWithoutRenderingItsMarkupAsHtml() {
        composeTestRule.setContent {
            MaterialTheme { PlainAssistantMessage("<tool_call>\n<function=write>\n<html>未実行</html>\n</function>\n</tool_call>") }
        }
        composeTestRule.onNodeWithText("編集指示が実行されませんでした。この出力は完成したHTMLではありません。").assertIsDisplayed()
        composeTestRule.onNodeWithTag("downloadHtmlCode").assertDoesNotExist()
    }

    @Test
    fun restoredCodexVersionDownloadsToTheSameItem() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = SettingsPreferences(context)
        val originalConnection = runBlocking { settings.legacyServerSettings().codex.connection }
        val conversation = CodexConversation("cc57af0a-7307-4bcb-9e8c-ac1f9c943a7d")
        val artifact = CodexHtmlArtifact(
            id = UUID.randomUUID().toString().replace("-", ""),
            path = "games/codex-${System.nanoTime()}.html",
            version = 2,
        )
        val second = "<html><p>Version 2 has a longer file.</p></html>"
        val first = "<html>初版</html>"
        val restoreRequest = AtomicReference<JSONObject>()
        val before = downloads()

        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val bridgeUrl = "http://127.0.0.1:${server.localPort}/v1/"
            val prefix = "/v1/html-artifacts/${artifact.id}"
            val worker = thread(isDaemon = true) {
                while (!server.isClosed) {
                    val socket = try { server.accept() } catch (_: java.net.SocketException) { break }
                    socket.use {
                        val reader = it.getInputStream().bufferedReader(Charsets.UTF_8)
                        val requestLine = reader.readLine().orEmpty()
                        val headers = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }
                            .associate { header -> header.substringBefore(':').lowercase() to header.substringAfter(':').trim() }
                        val path = requestLine.split(' ').getOrNull(1)
                        val result = when (path) {
                            "$prefix/restore" -> {
                                val body = CharArray(headers.getValue("content-length").toInt())
                                for (index in body.indices) body[index] = reader.read().toChar()
                                restoreRequest.set(JSONObject(String(body)))
                                JSONObject().put("version", 3)
                            }
                            "$prefix/latest" -> JSONObject()
                                .put("version", if (restoreRequest.get() == null) 2 else 3)
                                .put("source", if (restoreRequest.get() == null) second else first)
                            prefix -> {
                                val versionList = JSONArray()
                                if (restoreRequest.get() != null) versionList.put(JSONObject().put("version", 3)
                                    .put("created_at", 3000).put("restored_from", 1))
                                versionList.put(JSONObject().put("version", 2).put("created_at", 2000))
                                versionList.put(JSONObject().put("version", 1).put("created_at", 1000))
                                JSONObject().put("versions", versionList)
                            }
                            else -> JSONObject()
                        }
                        val allowed = headers["authorization"] == "Bearer fixture-key" &&
                            headers["x-lami-conversation"] == conversation.id && "x-lami-legacy-chat-key" !in headers
                        val bytes = result.toString().toByteArray(Charsets.UTF_8)
                        val status = if (allowed) "200 OK" else "401 Unauthorized"
                        val output = it.getOutputStream()
                        output.write("HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        output.write(bytes)
                        output.flush()
                    }
                }
            }
            try {
                runBlocking { settings.saveCodexConnectionSettings(StrataConnectionSettings(bridgeUrl, "fixture-key")) }
                val client = CodexHtmlClient(settings) { conversation }
                val completeMessage = "ダウンロード用HTML（PCの保存ファイル）: ${artifact.path}\n\n```html\n$second\n```"
                composeTestRule.setContent {
                    MaterialTheme {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            PlainAssistantMessage(
                                completeMessage,
                                codexHtmlMessage = CodexHtmlMessage(bridgeUrl, listOf(artifact)),
                                codexHtmlClient = client,
                            )
                        }
                    }
                }
                composeTestRule.onNodeWithTag("downloadHtmlCode").performClick()
                composeTestRule.waitUntil(10_000) {
                    composeTestRule.onAllNodes(hasText("ダウンロード → LAMI に v2 を保存しました。"))
                        .fetchSemanticsNodes().isNotEmpty()
                }
                val saved = (downloads() - before).single()
                assertEquals("\uFEFF$second", resolver.openInputStream(saved)!!.bufferedReader().use { it.readText() })

                composeTestRule.onNodeWithTag("codexHtmlHistory").performClick()
                composeTestRule.waitUntil(10_000) {
                    composeTestRule.onAllNodes(hasText("v2 · 最新版")).fetchSemanticsNodes().isNotEmpty()
                }
                composeTestRule.onNodeWithTag("restoreCodexHtmlVersion1").performScrollTo().performClick()
                composeTestRule.onNodeWithTag("confirmCodexHtmlRestore").performClick()
                composeTestRule.waitUntil(10_000) {
                    composeTestRule.onAllNodes(hasText("v3 · 最新版")).fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(1, restoreRequest.get().getInt("version"))
                assertEquals(2, restoreRequest.get().getInt("expected_version"))
                composeTestRule.onNodeWithText("閉じる").performClick()
                composeTestRule.onNodeWithTag("downloadHtmlCode").performClick()
                composeTestRule.waitUntil(10_000) {
                    composeTestRule.onAllNodes(hasText("ダウンロード → LAMI に v3 を保存しました。"))
                        .fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(setOf(saved), downloads() - before)
                assertEquals("\uFEFF$first", resolver.openInputStream(saved)!!.bufferedReader().use { it.readText() })
            } finally {
                (downloads() - before).forEach { resolver.delete(it, null, null) }
                context.getSharedPreferences("codex_html_downloads", android.content.Context.MODE_PRIVATE).edit()
                    .remove(artifact.id).remove("${artifact.id}.version").apply()
                runBlocking { settings.saveCodexConnectionSettings(originalConnection) }
                server.close()
                worker.join(2_000)
            }
        }
    }

    private fun downloads(mimeType: String = HtmlCodeDownload.MIME_TYPE): Set<Uri> {
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        return resolver.query(
            collection, arrayOf(MediaStore.Downloads._ID),
            "${MediaStore.Downloads.RELATIVE_PATH} = ? AND ${MediaStore.Downloads.MIME_TYPE} = ?",
            arrayOf(HtmlCodeDownload.relativePath, mimeType), null,
        )!!.use { cursor ->
            buildSet {
                while (cursor.moveToNext()) add(Uri.withAppendedPath(collection, cursor.getLong(0).toString()))
            }
        }
    }
}
