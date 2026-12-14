package io.github.ninbyo02.lami.db.repository

import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.entity.Chat
import kotlinx.coroutines.flow.Flow

class UserRepository(database: ChatDatabase) {
    private val chatRepository = ChatRepository(database)

    val allUsers: Flow<List<Chat>> = chatRepository.allChats

    suspend fun insert(chat: Chat) {
        chatRepository.newChat(chat)
    }

    suspend fun delete(chat: Chat) {
        chatRepository.deleteChat(chat)
    }
}
