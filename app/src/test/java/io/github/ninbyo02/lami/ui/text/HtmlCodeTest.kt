package io.github.ninbyo02.lami.ui.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlCodeTest {
    @Test
    fun storedHtmlWithFusedOpeningFenceStillHasADownloadableCodeSegment() {
        val source = "<!doctype html>\n<html lang=\"ja\">\n<style>nav{grid-template-columns:1fr 90px 1fr}</style>\n</html>"
        val segments = parseFencedCodeSegments("以下を保存してください。\n```html$source\n```")
        val code = segments.filterIsInstance<Segment.Code>().single()
        assertEquals(source, code.code)
        assertTrue(code.isClosed)
        assertTrue(isHtmlCode(code.lang, code.code))
    }

    @Test
    fun htmlLabelsAndFileNamesAllowFragments() {
        for (lang in listOf("html", "HTML", "htm", "text/html", "text/html;charset=utf-8", "index.html", "game.htm")) {
            assertTrue(lang, isHtmlCode(lang, "<button onclick=\"alert('こんにちは')\">実行</button>"))
        }
        assertFalse(isHtmlCode("html", " \n "))
    }

    @Test
    fun unlabeledDocumentsAreRecognizedWithoutTreatingOtherCodeAsHtml() {
        assertTrue(isHtmlCode(null, "\uFEFF  <!DOCTYPE HTML>\n<html lang=\"ja\"></html>"))
        assertTrue(isHtmlCode(null, " <html><body>こんにちは</body></html>"))
        assertFalse(isHtmlCode(null, "<htmlish>example</htmlish>"))
        assertFalse(isHtmlCode("javascript", "const html = '<html></html>';"))
        assertFalse(isHtmlCode("xml", "<html></html>"))
        assertFalse(isHtmlCode(null, "説明です。\n<html></html>"))
    }

    @Test
    fun rawHtmlIsKeptInOneCodeBlockIncludingAllStyleAndScriptLines() {
        val document = """
            <!DOCTYPE html>
            <html lang="ja">
            <style>button { color: red; }</style>
            <button onclick="count()">数える</button>
            <script>
            let n = 0;
            function count() {
                document.querySelector('button').textContent = ++n;
            }
            </script>
            </html>
        """.trimIndent()
        assertEquals(listOf(Segment.Code("html", document)), parseFencedCodeSegments(document))
    }

    @Test
    fun fencedHtmlExportsOnlyTheSourceWithoutProseFencesOrLineNumbers() {
        val code = "<html>\n<body>こんにちは</body>\n</html>"
        val segments = parseFencedCodeSegments("保存して開いてください。\n```html\n$code\n```\n完了です。")
        assertEquals(Segment.Code("html", code), segments.filterIsInstance<Segment.Code>().single())
    }

    @Test
    fun repeatedBridgeDownloadHeadingIsShownOnceAndNamesTheOriginalFile() {
        val path = "games/落ちもの.html"
        val heading = "ダウンロード用HTML（PCの保存ファイル）: $path"
        val source = "<html>ゲーム</html>"
        val text = "操作を確認しました。\n\n$heading\n\n$heading\n\n```html\n$source\n```"
        assertEquals(
            listOf(
                Segment.Text("操作を確認しました。\n\n$heading"),
                Segment.Code("html", source, htmlFileName = "落ちもの.html", pcHtmlPath = path),
            ),
            prepareHtmlAttachments(parseFencedCodeSegments(text)),
        )
    }

    @Test
    fun longAndTildeFencesKeepEmbeddedMarkdownAndStillOfferTheFullHtml() {
        val source = "<html><script>const example = `\n```js\ncode\n```\n`;</script></html>"
        for (fence in listOf("````", "~~~~")) {
            val segment = parseFencedCodeSegments("保存用\n${fence}html\n$source\n$fence").filterIsInstance<Segment.Code>().single()
            assertEquals(source, segment.code)
            assertTrue(canDownloadHtml(segment, false))
            assertFalse(canDownloadHtml(segment, true))
        }
    }

    @Test
    fun completeHtmlCanBeSavedAfterGenerationEvenIfTheClosingMarkdownFenceIsMissing() {
        val source = "<html><body>完成版</body></html>"
        val segment = parseFencedCodeSegments("```html\n$source").filterIsInstance<Segment.Code>().single()
        assertFalse(segment.isClosed)
        assertTrue(canDownloadHtml(segment, false))
        assertFalse(canDownloadHtml(segment.copy(code = "<html><body>途中"), false))
        assertFalse(canDownloadHtml(segment, true))
    }

    @Test
    fun unexecutedToolOutputIsKeptOutOfMarkdownAndIsNeverTreatedAsACompletedHtmlFile() {
        val raw = "<tool_call>\n<function=write>\n<parameter=content>\n<html>未実行</html>\n</parameter>\n</function>\n</tool_call>"
        val segments = parseFencedCodeSegments("修正します\n$raw")
        assertTrue(segments.filterIsInstance<Segment.Text>().any { it.text.contains("実行されませんでした") })
        val code = segments.filterIsInstance<Segment.Code>().single()
        assertEquals(raw, code.code)
        assertFalse(canDownloadHtml(code, false))
    }
}
