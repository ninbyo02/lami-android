package io.github.ninbyo02.lami.assistant

import android.app.assist.AssistStructure
import android.graphics.Rect
import android.text.InputType
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo

/** A bounded, display-order representation shared by assist and live screen capture. */
internal class ScreenTextCollector {
    private val lines = LinkedHashSet<String>()
    private var length = 0
    val full: Boolean get() = length >= MAX_CHARS

    fun add(value: CharSequence?) {
        if (full) return
        val text = value?.take(MAX_CHARS - length)?.toString()?.trim()?.takeIf(String::isNotEmpty) ?: return
        for (line in text.lineSequence()) {
            val normalized = line.trim().replace(WHITESPACE, " ").take(MAX_CHARS - length)
            if (normalized.isNotEmpty() && lines.add(normalized)) length += normalized.length + 1
            if (full) break
        }
    }

    fun result(): String? = lines.joinToString("\n").takeIf(String::isNotBlank)

    private companion object {
        const val MAX_CHARS = 8_000
        val WHITESPACE = Regex("[\\s\\p{Z}]+")
    }
}

private const val MAX_SCREEN_NODES = 512

private fun passwordInput(inputType: Int): Boolean {
    val variation = inputType and InputType.TYPE_MASK_VARIATION
    return when (inputType and InputType.TYPE_MASK_CLASS) {
        InputType.TYPE_CLASS_TEXT -> variation in setOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        )
        InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        else -> false
    }
}

/** Android supplies the focused activity's view tree as part of an assist invocation. */
internal fun assistStructureText(structure: AssistStructure?): String? {
    if (structure == null) return null
    val collector = ScreenTextCollector()
    var visited = 0
    data class Entry(val node: AssistStructure.ViewNode, val parentX: Int, val parentY: Int)
    for (index in 0 until structure.windowNodeCount) {
        val window = structure.getWindowNodeAt(index)
        val bounds = Rect(0, 0, window.width, window.height)
        val pending = ArrayDeque<Entry>()
        pending.addLast(Entry(window.rootViewNode, 0, 0))
        while (pending.isNotEmpty() && visited < MAX_SCREEN_NODES && !collector.full) {
            val (node, parentX, parentY) = pending.removeLast()
            visited++
            if (node.visibility != View.VISIBLE || node.isAssistBlocked || passwordInput(node.inputType)) continue
            val x = parentX + node.left
            val y = parentY + node.top
            if (Rect.intersects(bounds, Rect(x, y, x + node.width, y + node.height))) {
                collector.add(node.text)
                collector.add(node.contentDescription)
            }
            val count = minOf(node.childCount, MAX_SCREEN_NODES - visited - pending.size).coerceAtLeast(0)
            for (child in count - 1 downTo 0) {
                pending.addLast(Entry(node.getChildAt(child), x - node.scrollX, y - node.scrollY))
            }
        }
        if (visited >= MAX_SCREEN_NODES || collector.full) break
    }
    return collector.result()
}

/** Only the visible portion of the currently shared application may contribute text. */
internal fun accessibilityWindowText(root: AccessibilityNodeInfo, bounds: Rect): String? {
    val collector = ScreenTextCollector()
    val pending = ArrayDeque<AccessibilityNodeInfo>()
    pending.addLast(root)
    val nodeBounds = Rect()
    var visited = 0
    while (pending.isNotEmpty() && visited < MAX_SCREEN_NODES && !collector.full) {
        val node = pending.removeLast()
        visited++
        if (!node.isVisibleToUser || node.isPassword || node.isAccessibilityDataSensitive) continue
        node.getBoundsInScreen(nodeBounds)
        if (Rect.intersects(bounds, nodeBounds)) {
            collector.add(node.text)
            collector.add(node.contentDescription)
        }
        val count = minOf(node.childCount, MAX_SCREEN_NODES - visited - pending.size).coerceAtLeast(0)
        for (child in count - 1 downTo 0) node.getChild(child)?.let(pending::addLast)
    }
    return collector.result()
}

private val TEXT_QUESTION = Regex(
    "文字|テキスト|文章|メッセージ|エラー|設定|翻訳|要約|読み上げ|読んで|書いてあ|read|text|translate|summari[sz]e|error|setting",
    RegexOption.IGNORE_CASE,
)
private val VISUAL_QUESTION = Regex(
    "画像|写真|スクリーンショット|スクショ|図|アイコン|色|形|配置|位置|どこ|比較|変化|変わ|違い|違う|切り替|切替|前の画面|さっきの画面|見た目|絵|image|picture|icon|layout|colou?r|where|compar|difference|change|previous",
    RegexOption.IGNORE_CASE,
)

/** Unambiguous reading questions can use text alone. Other questions benefit from the image. */
internal fun screenQuestionNeedsImage(question: String, screenText: String?): Boolean =
    screenText.isNullOrBlank() || VISUAL_QUESTION.containsMatchIn(question) || !TEXT_QUESTION.containsMatchIn(question)

internal fun screenTextForPrompt(screenText: String): String =
    "画面から取得した文字情報\n" + screenText.lineSequence().joinToString("\n") { "・$it" }
