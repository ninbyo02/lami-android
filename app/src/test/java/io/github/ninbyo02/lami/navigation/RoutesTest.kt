package io.github.ninbyo02.lami.navigation

import org.junit.Assert.assertEquals
import org.junit.Test

class RoutesTest {
    @Test
    fun chat_withId_route_is_compatible() {
        assertEquals("chat/123", Routes.chat(123))
    }

    @Test
    fun chat_new_route_is_chat_root() {
        assertEquals("chat", Routes.chatNew())
    }

    @Test
    fun chat_with_id_route_pattern_is_defined() {
        assertEquals("chat/{chatId}", Routes.CHAT_WITH_ID_ROUTE)
    }

    @Test
    fun task_center_route_carries_optional_source_chat() {
        assertEquals("tasks", Routes.tasks(null))
        assertEquals("tasks?chatId=123", Routes.tasks(123))
        assertEquals("tasks?chatId=123&taskId=agenda-task", Routes.tasks(123, "agenda-task"))
        assertEquals("tasks?taskId=agenda-task", Routes.tasks(null, "agenda-task"))
        assertEquals("tasks?chatId={chatId}&taskId={taskId}", Routes.TASKS_WITH_CHAT_ROUTE)
    }
}
