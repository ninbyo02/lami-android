package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import io.github.ninbyo02.lami.conversation.ConversationStyleSelection
import io.github.ninbyo02.lami.conversation.NEUTRAL_STYLE
import io.github.ninbyo02.lami.db.entity.Message
import io.github.ninbyo02.lami.db.entity.MessageStatus
import io.github.ninbyo02.lami.geniex.GenieXRequestLimits
import io.github.ninbyo02.lami.geniex.GenieXTurn
import io.github.ninbyo02.lami.util.ChatAttachmentAudioPreparer
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray

internal fun isChatAudio(uri: Uri): Boolean =
    uri.lastPathSegment?.substringAfterLast('.')?.lowercase() in setOf("wav", "mp3")

internal fun isChatVideo(uri: Uri): Boolean =
    uri.lastPathSegment?.substringAfterLast('.')?.equals("mp4", ignoreCase = true) == true

internal fun Message.chatAttachmentUris(): List<Uri> {
    val strings = attachmentUriStringsJson?.let { json ->
        runCatching {
            val array = JSONArray(json)
            List(array.length()) { array.getString(it) }
        }.getOrElse { listOf(json) }
    }.orEmpty().ifEmpty { listOfNotNull(attachmentUriString) }
    return strings.map(Uri::parse)
}

private const val GENIEX_CHAT_CONTEXT_CHARACTERS = 3_000

/**
 * Normal product text chat uses one system-role style instruction and native model templating.
 * Keep contextual/media and live inference on their existing routes. Reserve the instruction
 * inside the existing text budget rather than expanding the history window.
 */
internal fun buildGenieXProductConversation(
    messages: List<Message>,
    currentTurn: GenieXTurn,
    imageSupported: Boolean,
    audioSupported: Boolean,
    ordinaryTextPrompt: String?,
    guideLiveReply: Boolean,
    style: ConversationStyleSelection = ConversationStyleSelection.Neutral,
): List<GenieXTurn> {
    val liveInstruction = liveConversationInstructions(style, local = true)
    val turns = buildGenieXConversation(
        messages, currentTurn, imageSupported, audioSupported,
        reservedContextCharacters = if (guideLiveReply) liveInstruction.length else 0,
    )
    if (guideLiveReply) return liveConversationGenieXTurns(turns, instruction = liveInstruction)
    if (ordinaryTextPrompt == null || turns.any { it.orderedImagePaths.isNotEmpty() || it.audioPath != null }) {
        return turns
    }
    val instruction = NaturalConversationPolicy.forLocalChat(ordinaryTextPrompt, style)
    // Do not push an already very long current input beyond the established budget.
    if (currentTurn.text.length + instruction.length > GENIEX_CHAT_CONTEXT_CHARACTERS) {
        require(style.id == NEUTRAL_STYLE) { "会話スタイルと入力がローカル会話の予算を超えています。" }
        return turns
    }
    return listOf(GenieXTurn("system", instruction)) + buildGenieXConversation(
        messages, currentTurn, imageSupported, audioSupported,
        reservedContextCharacters = instruction.length,
    )
}

internal fun buildGenieXConversation(
    messages: List<Message>,
    currentTurn: GenieXTurn,
    imageSupported: Boolean,
    audioSupported: Boolean,
    reservedContextCharacters: Int = 0,
): List<GenieXTurn> {
    GenieXRequestLimits.requireTurnText(currentTurn.text)
    // Budget the 4096-token window for the prompt, reply, and optional media.
    var remainingHistoryCharacters = (GENIEX_CHAT_CONTEXT_CHARACTERS - currentTurn.text.length - reservedContextCharacters.coerceAtLeast(0)).coerceAtLeast(0)
    var includeRecentMedia = (imageSupported || audioSupported) &&
        currentTurn.orderedImagePaths.isEmpty() && currentTurn.audioPath == null
    val history = mutableListOf<GenieXTurn>()
    var newerRole = currentTurn.role
    for (message in messages.takeLast(LocalConversationHistoryPolicy.MAX_HISTORY_MESSAGES).asReversed()) {
        if (message.status != MessageStatus.COMPLETED || message.message.isBlank()) continue
        val role = if (message.isSendbyMe) "user" else "assistant"
        val separatorLength = if (role == newerRole) 2 else 0
        if (message.message.length > remainingHistoryCharacters - separatorLength) break
        val media = if (includeRecentMedia && message.isSendbyMe) message.chatAttachmentUris() else emptyList()
        fun recentPath(audio: Boolean): String? = media.firstNotNullOfOrNull { uri ->
            if (uri.scheme != "file" || isChatVideo(uri) || isChatAudio(uri) != audio) return@firstNotNullOfOrNull null
            val maxBytes = if (audio) GenieXRequestLimits.MAX_AUDIO_BYTES.toLong() else GenieXRequestLimits.MAX_IMAGE_BYTES
            uri.path?.takeIf {
                val file = File(it)
                file.isFile && file.length() in 1L..maxBytes
            }
        }
        val image = if (includeRecentMedia && imageSupported) recentPath(audio = false) else null
        val audio = if (includeRecentMedia && audioSupported) recentPath(audio = true) else null
        if (image != null || audio != null) includeRecentMedia = false
        history += GenieXTurn(role, message.message, image, audio)
        remainingHistoryCharacters -= message.message.length + separatorLength
        newerRole = role
    }
    val turns = mutableListOf<GenieXTurn>()
    for (turn in history.asReversed().dropWhile { it.role != "user" } + currentTurn) {
        val previous = turns.lastOrNull()
        if (previous?.role == turn.role) {
            // Some model templates require alternating roles after a stopped reply.
            val imageTurn = if (turn.orderedImagePaths.isEmpty()) previous else turn
            turns[turns.lastIndex] = previous.copy(
                text = previous.text + "\n\n" + turn.text,
                imagePath = imageTurn.imagePath,
                imagePaths = imageTurn.imagePaths,
                audioPath = turn.audioPath ?: previous.audioPath,
            )
        } else {
            turns += turn
        }
    }
    return turns
}

internal fun chatAudioDisplayName(context: Context, uri: Uri): String =
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }?.takeIf(String::isNotBlank) ?: uri.lastPathSegment.orEmpty().substringAfterLast('/')

internal suspend fun prepareGenieXAudio(context: Context, uri: Uri): File = withContext(Dispatchers.IO) {
    val name = chatAudioDisplayName(context, uri)
    val extension = when (context.contentResolver.getType(uri)?.lowercase()) {
        "audio/wav", "audio/x-wav", "audio/vnd.wave", "audio/wave" -> "wav"
        "audio/mpeg", "audio/mp3" -> "mp3"
        else -> name.substringAfterLast('.', "").lowercase().takeIf { it in setOf("wav", "mp3") }
    } ?: error("WAV または MP3 の音声を選択してください")
    val directory = context.filesDir.resolve("chat_attachments/audio-" + UUID.randomUUID())
    check(directory.mkdirs()) { "音声の保存先を作成できません" }
    val baseName = name.substringBeforeLast('.').replace(Regex("[/\\\\\\p{Cntrl}]"), "_")
        .take(50).ifBlank { "音声" }
    val audio = directory.resolve("$baseName.$extension")
    try {
        val input = checkNotNull(context.contentResolver.openInputStream(uri)) { "音声を開けません" }
        input.use { source ->
            audio.outputStream().use { destination ->
                ChatAttachmentAudioPreparer.copySourceBytes(source, destination, currentCoroutineContext())
            }
        }
        val durationMs = MediaMetadataRetriever().use { metadata ->
            metadata.setDataSource(audio.absolutePath)
            metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        }
        require(durationMs != null && durationMs in 1..30_000L) { "30秒以内の WAV または MP3 を選択してください" }
        currentCoroutineContext().ensureActive()
        audio
    } catch (failure: Throwable) {
        directory.deleteRecursively()
        throw failure
    }
}
