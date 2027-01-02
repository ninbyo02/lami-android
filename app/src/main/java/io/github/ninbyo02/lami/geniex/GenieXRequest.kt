package io.github.ninbyo02.lami.geniex

import android.util.JsonReader
import android.util.JsonToken
import io.github.ninbyo02.lami.util.ChatAttachmentAudioPreparer
import io.github.ninbyo02.lami.util.LocalChatVideoPreparer
import java.io.StringReader
import org.json.JSONArray
import org.json.JSONObject

internal object GenieXRequestLimits {
    const val MAX_TURNS = 48
    const val MAX_TURN_CHARS = 10_000
    const val MAX_TEXT_CHARS = 12_000
    // Keep the escaped UTF-16 payload well below the shared Binder transaction buffer.
    const val MAX_JSON_CHARS = 96 * 1024
    const val MAX_PATH_CHARS = 4_096
    const val MAX_IMAGES = LocalChatVideoPreparer.MAX_FRAMES
    const val MAX_AUDIO_FILES = 1
    const val MAX_IMAGE_BYTES = 8L * 1024 * 1024
    const val MAX_AUDIO_BYTES = ChatAttachmentAudioPreparer.MAX_CACHED_SOURCE_BYTES

    const val JSON_SIZE_ERROR = "GenieX に送信する履歴のデータ量が上限を超えています"
    const val TURN_SIZE_ERROR = "GenieX の1件の入力は ${MAX_TURN_CHARS} 文字以内にしてください"
    const val IMAGE_SIZE_ERROR = "GenieX の画像は1件あたり 8 MB 以下にしてください"
    const val AUDIO_SIZE_ERROR = "GenieX の音声は 64 MB 以下にしてください"
    const val ATTACHMENT_COUNT_ERROR = "GenieX には画像を${MAX_IMAGES}件、音声を${MAX_AUDIO_FILES}件まで送れます"
    private const val TURN_COUNT_ERROR = "GenieX に送信できる履歴は ${MAX_TURNS} 件までです"

    fun requireTurnText(text: String) {
        require(text.length <= MAX_TURN_CHARS) { TURN_SIZE_ERROR }
    }

    fun requireTurnCount(count: Int) {
        require(count <= MAX_TURNS) { TURN_COUNT_ERROR }
    }
}

internal data class GenieXTurn(
    val role: String,
    val text: String,
    val imagePath: String? = null,
    val audioPath: String? = null,
    val imagePaths: List<String> = emptyList(),
) {
    val orderedImagePaths: List<String>
        get() = imagePaths.ifEmpty { listOfNotNull(imagePath) }
}

internal fun decodeGenieXTurns(history: String): List<GenieXTurn> {
    require(history.length <= GenieXRequestLimits.MAX_JSON_CHARS) { GenieXRequestLimits.JSON_SIZE_ERROR }
    return JsonReader(StringReader(history)).use { reader ->
        reader.beginArray()
        val turns = buildList {
            while (reader.hasNext()) {
                GenieXRequestLimits.requireTurnCount(size + 1)
                add(reader.readTurn())
            }
        }
        reader.endArray()
        require(reader.peek() == JsonToken.END_DOCUMENT) { "GenieX の履歴形式が正しくありません" }
        turns.also(::validateGenieXTurns)
    }
}

private fun JsonReader.readTurn(): GenieXTurn {
    var role: String? = null
    var text: String? = null
    var image: String? = null
    var audio: String? = null
    var images = emptyList<String>()
    beginObject()
    while (hasNext()) {
        when (nextName()) {
            "role" -> role = nextString()
            "text" -> text = nextString()
            "image" -> image = readNullableString()
            "audio" -> audio = readNullableString()
            "images" -> images = readImagePaths()
            else -> skipValue()
        }
    }
    endObject()
    return GenieXTurn(
        requireNotNull(role) { "GenieX の発言に役割がありません" },
        requireNotNull(text) { "GenieX の発言にテキストがありません" },
        image, audio, images,
    )
}

private fun JsonReader.readNullableString(): String? {
    if (peek() != JsonToken.NULL) return nextString()
    nextNull()
    return null
}

private fun JsonReader.readImagePaths(): List<String> {
    if (peek() == JsonToken.NULL) {
        nextNull()
        return emptyList()
    }
    beginArray()
    val paths = buildList {
        while (hasNext()) {
            require(size < GenieXRequestLimits.MAX_IMAGES) { GenieXRequestLimits.ATTACHMENT_COUNT_ERROR }
            add(nextString())
        }
    }
    endArray()
    return paths
}

internal fun List<GenieXTurn>.toRequestJson(): String {
    validateGenieXTurns(this)
    return JSONArray().apply {
        forEach { turn ->
            val message = JSONObject()
                .put("role", turn.role)
                .put("text", turn.text)
                .put("image", turn.imagePath)
                .put("audio", turn.audioPath)
            if (turn.imagePaths.isNotEmpty()) message.put("images", JSONArray(turn.imagePaths))
            put(message)
        }
    }.toString().also {
        require(it.length <= GenieXRequestLimits.MAX_JSON_CHARS) { GenieXRequestLimits.JSON_SIZE_ERROR }
    }
}

private fun validateGenieXTurns(turns: List<GenieXTurn>) {
    GenieXRequestLimits.requireTurnCount(turns.size)
    require(turns.lastOrNull()?.role == "user") { "GenieX の履歴には最後にユーザーの発言が必要です" }
    var textChars = 0
    var imageCount = 0
    var audioCount = 0
    for (turn in turns) {
        require(turn.role == "user" || turn.role == "assistant" || turn.role == "system") {
            "GenieX の発言の役割が正しくありません"
        }
        GenieXRequestLimits.requireTurnText(turn.text)
        textChars += turn.text.length
        require(textChars <= GenieXRequestLimits.MAX_TEXT_CHARS) {
            "GenieX に送信するテキストは合計 ${GenieXRequestLimits.MAX_TEXT_CHARS} 文字以内にしてください"
        }
        val imagePaths = turn.orderedImagePaths
        require(imagePaths.size <= GenieXRequestLimits.MAX_IMAGES - imageCount) {
            GenieXRequestLimits.ATTACHMENT_COUNT_ERROR
        }
        imageCount += imagePaths.size
        if (turn.audioPath != null) {
            audioCount++
            require(audioCount <= GenieXRequestLimits.MAX_AUDIO_FILES) { GenieXRequestLimits.ATTACHMENT_COUNT_ERROR }
        }
        // Include the legacy single image field even if the ordered list takes precedence.
        require((turn.imagePaths + listOfNotNull(turn.imagePath, turn.audioPath)).all {
            it.isNotEmpty() && it.length <= GenieXRequestLimits.MAX_PATH_CHARS
        }) { "GenieX の添付ファイルのパスが正しくありません" }
    }
}
