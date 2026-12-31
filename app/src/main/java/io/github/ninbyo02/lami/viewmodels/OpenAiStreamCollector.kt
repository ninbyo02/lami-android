package io.github.ninbyo02.lami.viewmodels

import java.io.InputStream

internal data class OpenAiStreamResult(
    val text: String,
    val model: String?,
    val timeToFirstTokenMs: Long?,
    val assistantUpdateCount: Int,
)

private val priorityFlushChars = setOf('。', '、', '！', '？', '\n')
private const val STREAMING_UI_UPDATE_INTERVAL_MS = 80L

/** Collects the SSE response bodies for one chat turn, including tool continuations. */
internal class OpenAiStreamCollector(
    private val elapsedMs: () -> Long,
    private val ensureActive: () -> Unit,
    private val onActivity: () -> Unit,
    private val onChunk: (OpenAiCompatibleStreamChunk) -> Unit,
    private val onContent: (String) -> Unit,
    private val flushOnDelta: (String) -> Boolean = { false },
) {
    private val text = StringBuilder()
    private var model: String? = null
    private var timeToFirstTokenMs: Long? = null
    private var assistantUpdateCount = 0
    private var lastFlushedText: String? = null
    private var lastUpdateAtMs: Long? = null

    val receivedText: String get() = text.toString()

    fun collect(response: InputStream): OpenAiCompatibleStreamChunk {
        response.bufferedReader().use { reader ->
            while (true) {
                ensureActive()
                val line = reader.readLine()
                ensureActive()
                if (line == null) {
                    throw RemoteResponseException(RemoteResponseException.Reason.INCOMPLETE_STREAM)
                }
                val chunk = parseOpenAiCompatibleStreamingLine(line) ?: continue
                if (!chunk.text.isNullOrEmpty() || !chunk.reasoningText.isNullOrEmpty()) {
                    onActivity()
                }
                onChunk(chunk)
                model = model ?: chunk.model
                if (!chunk.text.isNullOrEmpty()) {
                    appendContent(chunk.text)
                }
                if (chunk.done) return chunk
            }
        }
    }

    fun beginToolContinuation() {
        if (text.isNotBlank()) text.append("\n\n")
    }

    fun finish(): OpenAiStreamResult {
        ensureActive()
        val finalText = receivedText.trim()
        if (finalText.isEmpty()) {
            throw RemoteResponseException(RemoteResponseException.Reason.EMPTY_RESPONSE)
        }
        publishContent(finalText)
        return OpenAiStreamResult(finalText, model, timeToFirstTokenMs, assistantUpdateCount)
    }

    private fun appendContent(delta: String) {
        val now = elapsedMs()
        timeToFirstTokenMs = timeToFirstTokenMs ?: now
        text.append(delta)
        // A new Codex speech segment can advance the UI before the next scheduled update.
        val flushImmediately = flushOnDelta(delta)
        val previousUpdate = lastUpdateAtMs
        if (flushImmediately || delta.last() in priorityFlushChars ||
            previousUpdate == null || now - previousUpdate >= STREAMING_UI_UPDATE_INTERVAL_MS
        ) {
            publishContent(receivedText)
            lastUpdateAtMs = now
        }
    }

    private fun publishContent(value: String) {
        if (lastFlushedText == value) return
        ensureActive()
        onContent(value)
        lastFlushedText = value
        assistantUpdateCount++
    }
}
