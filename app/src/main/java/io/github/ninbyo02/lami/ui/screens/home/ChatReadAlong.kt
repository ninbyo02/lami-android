package io.github.ninbyo02.lami.ui.screens.home

import android.text.Spannable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.widget.TextView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInRoot
import io.github.ninbyo02.lami.math.findLatexMath
import io.github.ninbyo02.lami.tts.ChatReadAlongSpeech
import java.text.BreakIterator
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.first

internal data class ChatReadAlongSentence(
    val part: Int,
    val text: String,
    val start: Int,
    val end: Int,
    val spoken: String,
)

internal fun chatReadAlongSentences(
    parts: List<Pair<Int, String>>,
    preserveLayout: Boolean,
): List<ChatReadAlongSentence> = buildList {
    val boundaries = BreakIterator.getSentenceInstance(Locale.JAPANESE)
    for ((part, text) in parts) {
        val formulas = findLatexMath(text)
        boundaries.setText(text)
        var start = boundaries.first()
        var end = boundaries.next()
        while (end != BreakIterator.DONE) {
            if (formulas.none { end > it.start && end < it.end }) {
                var first = start
                var last = end
                while (first < last && text[first].isWhitespace()) first++
                while (last > first && text[last - 1].isWhitespace()) last--
                val spoken = sanitizeAssistantTextForTts(text.substring(first, last), preserveLayout)
                if (spoken.isNotBlank()) add(ChatReadAlongSentence(part, text, first, last, spoken))
                start = end
            }
            end = boundaries.next()
        }
    }
}

internal data class ChatReadAlongBounds(val top: Float, val bottom: Float) {
    fun scrollToFit(viewTop: Float, viewBottom: Float): Int {
        if (viewTop >= viewBottom) return 0
        return when {
            bottom - top > viewBottom - viewTop || top < viewTop -> (top - viewTop).roundToInt()
            bottom > viewBottom -> (bottom - viewBottom).roundToInt()
            else -> 0
        }
    }
}

internal class ChatReadAlongRequest(val messageId: Int, private val parts: List<Int>) {
    private val textByPart = mutableStateMapOf<Int, String>()
    var speech: ChatReadAlongSpeech? = null
    var sentence by mutableStateOf<ChatReadAlongSentence?>(null)
        private set
    var bounds by mutableStateOf<ChatReadAlongBounds?>(null)
        private set
    var scrollPaused by mutableStateOf(false)

    fun onRendered(part: Int, text: String) {
        if (part in parts) textByPart[part] = text
    }

    suspend fun renderedParts(): List<Pair<Int, String>> =
        snapshotFlow { parts.mapNotNull { part -> textByPart[part]?.let { part to it } } }
            .first { it.size == parts.size }

    fun showSentence(next: ChatReadAlongSentence?) {
        if (next != sentence) {
            bounds = null
            sentence = next
        }
    }

    fun updateBounds(forSentence: ChatReadAlongSentence, visibleBounds: ChatReadAlongBounds?) {
        if (sentence == forSentence) bounds = visibleBounds
    }
}

/** Applies the cue to the existing Markdown spans and gets its wrapped line bounds. */
internal class ChatReadAlongTextPart(
    private val request: ChatReadAlongRequest,
    private val part: Int,
    highlightColor: Int,
) {
    private var view: TextView? = null
    private var lastText: CharSequence? = null
    private var renderedText = ""
    private var coordinates: LayoutCoordinates? = null
    private var highlighted: ChatReadAlongSentence? = null
    private val span = BackgroundColorSpan(highlightColor)

    fun onRendered(textView: TextView) {
        view = textView
        val text = textView.text
        if (lastText !== text) {
            lastText = text
            renderedText = text.toString()
            request.onRendered(part, renderedText)
        }
        update(request.sentence)
    }

    fun onPositioned(position: LayoutCoordinates) {
        coordinates = position
        publishBounds()
    }

    fun update(next: ChatReadAlongSentence?) {
        val textView = view ?: return
        val text = textView.text
        val cue = next?.takeIf { it.part == part && renderedText == it.text }
        var marked = text as? Spannable
        if (highlighted != cue || cue != null && marked?.getSpanStart(span) != cue.start) {
            marked?.removeSpan(span)
            highlighted = cue
            if (cue != null) {
                if (marked == null) marked = SpannableString(text)
                marked.setSpan(span, cue.start, cue.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (marked != null && marked !== text) {
                textView.text = marked
                lastText = textView.text
            }
            textView.invalidate()
        }
        publishBounds()
    }

    private fun publishBounds() {
        val cue = highlighted ?: return
        val position = coordinates?.takeIf { it.isAttached } ?: return
        val textView = view ?: return
        val layout = textView.layout ?: return
        if (cue.end > layout.text.length) return
        val startLine = layout.getLineForOffset(cue.start)
        val endLine = layout.getLineForOffset(cue.end - 1)
        val origin = position.positionInRoot().y + textView.totalPaddingTop - textView.scrollY
        request.updateBounds(cue, ChatReadAlongBounds(origin + layout.getLineTop(startLine), origin + layout.getLineBottom(endLine)))
    }

    fun dispose() {
        highlighted?.let { request.updateBounds(it, null) }
        (view?.text as? Spannable)?.removeSpan(span)
        view?.invalidate()
    }
}
