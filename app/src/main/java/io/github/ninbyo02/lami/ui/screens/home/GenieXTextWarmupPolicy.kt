package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.db.entity.Message

/** Avoid loading a text-only context when pending or recent attachments need a projector. */
internal fun shouldPrewarmGenieXText(hasComposerMedia: Boolean, history: List<Message>): Boolean =
    !hasComposerMedia && history.takeLast(LocalConversationHistoryPolicy.MAX_HISTORY_MESSAGES).none { message ->
        !message.attachmentUriString.isNullOrBlank() ||
            message.attachmentUriStringsJson?.trim()?.let { it.isNotEmpty() && it != "[]" } == true
    }
