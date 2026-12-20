package io.github.ninbyo02.lami.spaces

import io.github.ninbyo02.lami.ui.text.Segment
import io.github.ninbyo02.lami.ui.text.isHtmlCode
import io.github.ninbyo02.lami.ui.text.parseFencedCodeSegments
import org.jsoup.Jsoup
import java.util.UUID

internal const val SPACE_SCRIPT_PATH = "/space.js"

internal class SpaceException(message: String) : Exception(message)

internal data class SpaceRepairSource(val version: Int, val token: String) {
    fun encode() = "$version $token"

    companion object {
        fun decode(text: String): SpaceRepairSource? {
            val version = text.substringBefore(' ').toIntOrNull()?.takeIf { it > 0 } ?: return null
            val token = text.substringAfter(' ', "").takeIf(::isSpaceId) ?: return null
            return SpaceRepairSource(version, token)
        }
    }
}

internal data class SpaceRequest(
    val id: String,
    val baseVersion: Int,
    val instruction: String,
    val repairSource: SpaceRepairSource? = null,
    val imageIds: List<String> = emptyList(),
) {
    fun historyText() = buildString {
        append("[[LAMI_SPACE_V1 $id $baseVersion")
        repairSource?.let { append(' ').append(it.encode()) }
        if (imageIds.isNotEmpty()) append(" images ").append(imageIds.joinToString(" "))
        appendLine("]]")
        append(instruction)
    }

    fun modelPrompt(currentSource: String?, previousError: String?, removedImageIds: List<String> = emptyList()): String = buildString {
        appendLine("LAMIのスペース用の完成したミニアプリを1つ作ってください。")
        appendLine("返答には html コードフェンスで囲んだ完全なHTMLを1つだけ入れてください。<!doctype html>から</html>まで省略せず、<title>を付けてください。")
        appendLine("CSSは<style>に、処理は<script type=\"text/typescript\">の1個のブロックに書いてください。外部ライブラリ・外部通信・インラインイベント属性は使わず、標準のブラウザAPIとaddEventListenerを使ってください。")
        appendLine("TypeScriptはstrictで検査します。DOMのnullを処理し、localStorageを使う場合は保存形式とキーを改版で引き継いでください。")
        appendLine("同期済みのGoogleカレンダーを表示する場合は、表示したい場所に空の<section $SPACE_CALENDAR_SLOT></section>を1個置いてください。LAMIの接続設定で選んだ予定をその中に表示して自動更新します。CSSで .lami-calendar-event などのスタイルを調整できます。")
        appendLine("Gmail、Hotmail、Google Drive、Google Tasks の連携パネルが依頼に必要な場合だけ、<head>に<meta name=\"lami-connections\" content=\"gmail,drive\">のように必要なサービスを指定してください。指定できる値は gmail、hotmail、drive、tasks です。LAMIのスペース一覧からも連携設定を選べます。")
        appendLine("時計は空の<time $SPACE_CLOCK_SLOT></time>にLAMIが端末の現在時刻とタイムゾーンで表示します。独自の描画でも端末時刻のnew Date()を使ってください。")
        appendLine("実際の天気予報は空の<section $SPACE_WEATHER_SLOT></section>にLAMIが選択地域の予報を表示します。時刻やボタンで切り替わる演出は実際の予報と区別し、予報の代わりに表示しないでください。")
        appendLine("連携パネル、カレンダー、時計、天気予報はユーザーの依頼に必要なものだけ指定してください。スペースの表示領域は生成したHTMLが自由に使えます。")
        if (imageIds.isNotEmpty()) {
            appendLine()
            appendLine("添付された画像素材です。素材を表示するときは、次の端末内パスをそのままHTMLのimg要素のsrc属性やCSSのurl()に指定してください。")
            imageIds.forEachIndexed { index, id -> appendLine("画像${index + 1} は ${spaceImagePath(id)}") }
        }
        if (removedImageIds.isNotEmpty()) {
            appendLine("ユーザーが次の版から外した素材です。HTML・CSS・TypeScriptから次のパスへの参照を削除してください。")
            removedImageIds.forEach { appendLine(spaceImagePath(it)) }
        }
        if (currentSource != null) {
            appendLine()
            val target = repairSource?.let { "実行時エラーが起きたv${it.version}" } ?: "現在保存しているスペース"
            appendLine("$target のソースです。依頼に沿って改版し、新しい完全なHTMLを返してください。")
            appendLine("---- 現在のソース ----")
            appendLine(currentSource)
            appendLine("---- 現在のソースの終わり ----")
        }
        if (previousError != null) {
            appendLine()
            appendLine("直前に保存できなかった理由です。今回のHTMLで修正してください。")
            appendLine(previousError)
        }
        appendLine()
        appendLine("ユーザーの依頼")
        append(instruction)
    }

    companion object {
        private val header = Regex(
            """\[\[LAMI_SPACE_V1 ([0-9a-f-]{36}) (\d+)(?: (\d+ [0-9a-f-]{36}))?""" +
                """(?: images ([0-9a-f-]{36}(?: [0-9a-f-]{36}){0,${SPACE_IMAGE_LIMIT - 1}}))?]]""",
        )

        fun decode(text: String): SpaceRequest? {
            val firstLine = text.indexOf('\n')
            if (firstLine < 0) return null
            val match = header.matchEntire(text.substring(0, firstLine)) ?: return null
            val id = match.groupValues[1].takeIf(::isSpaceId) ?: return null
            val version = match.groupValues[2].toIntOrNull() ?: return null
            val repair = match.groups[3]?.let { SpaceRepairSource.decode(it.value) ?: return null }
            if (repair != null && repair.version > version) return null
            val images = match.groups[4]?.value?.split(' ').orEmpty()
            if (!validSpaceImageIds(images)) return null
            val instruction = text.substring(firstLine + 1)
            if (instruction.isBlank()) return null
            return SpaceRequest(id, version, instruction, repair, images)
        }
    }
}

internal fun isSpaceId(id: String): Boolean =
    runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)

internal data class SpaceDocument(
    val title: String,
    val source: String,
    val page: String,
    val typeScript: String,
) {
    companion object {
        private const val MAX_HTML_BYTES = 256 * 1024
        private const val MAX_TS_BYTES = 160 * 1024
        private const val TS_TYPE = "text/typescript"
        private val closeHtml = Regex("""</html>\s*$""", RegexOption.IGNORE_CASE)

        fun fromReply(reply: String): SpaceDocument {
            if (reply.lineSequence().any { line ->
                    line.trimStart().startsWith("保存済みのHTML（今回の修正は未完了）") ||
                        line.trimStart().startsWith("修正前のHTML（今回の修正は未完了）")
                }
            ) {
                throw SpaceException("今回の改版で新しいHTMLを取得できませんでした。")
            }
            val candidates = parseFencedCodeSegments(reply)
                .filterIsInstance<Segment.Code>()
                .filter { isHtmlCode(it.lang, it.code) }
                .map { it.code.trim().removePrefix("\uFEFF").trimStart() }
                .filter { isHtmlCode(null, it) && closeHtml.containsMatchIn(it) }
                .filter { it.contains(TS_TYPE, ignoreCase = true) }
            val source = candidates.singleOrNull()
                ?: throw SpaceException("TypeScriptを含む完成したHTMLを1つ受け取れませんでした。")
            if (source.toByteArray().size > MAX_HTML_BYTES) {
                throw SpaceException("スペースのHTMLが256 KBを超えています。")
            }
            val document = Jsoup.parse(source)
            val script = document.select("script").singleOrNull()?.takeIf {
                it.attr("type").trim().equals(TS_TYPE, ignoreCase = true) && !it.hasAttr("src")
            } ?: throw SpaceException("HTMLにはインラインのTypeScriptを1つ入れてください。")
            val typeScript = script.data()
            if (typeScript.isBlank() || typeScript.toByteArray().size > MAX_TS_BYTES) {
                throw SpaceException("TypeScriptは空でない160 KB以下のコードにしてください。")
            }
            val title = document.title().trim().take(80).ifBlank { "スペース" }
            document.select("base, meta[http-equiv], link, iframe, frame, object, embed").remove()
            script.remove()
            document.body().appendElement("script").attr("type", "module").attr("src", SPACE_SCRIPT_PATH)
            document.outputSettings().prettyPrint(false)
            return SpaceDocument(title, source, document.outerHtml(), typeScript)
        }
    }
}

internal fun hasSpaceTypeScript(code: String): Boolean =
    code.contains("<script", ignoreCase = true) && code.contains("text/typescript", ignoreCase = true)
