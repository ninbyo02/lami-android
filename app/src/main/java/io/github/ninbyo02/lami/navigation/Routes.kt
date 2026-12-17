package io.github.ninbyo02.lami.navigation

object Routes {
    const val HOME = "home"
    const val CHAT = "chat"
    const val CHAT_ROOT = CHAT
    const val CHAT_ID_ARG = "chatID"
    const val CHAT_WITH_ID = "$CHAT/{$CHAT_ID_ARG}"
    const val CHAT_ID_ARG_ROUTE = "chatId"
    const val CHAT_WITH_ID_ROUTE = "$CHAT/{$CHAT_ID_ARG_ROUTE}"
    const val SETTINGS = "setting"
    const val ABOUT = "about"
    const val NOTICE = "notice"
    const val TASKS_ROOT = "tasks"
    const val TASK_ID_ARG = "taskId"
    const val TASKS_WITH_CHAT_ROUTE = "$TASKS_ROOT?$CHAT_ID_ARG_ROUTE={$CHAT_ID_ARG_ROUTE}&$TASK_ID_ARG={$TASK_ID_ARG}"
    const val SPRITE_SETTINGS = "settings/sprite_settings"
    const val SPRITE_EDITOR = "settings/sprite_editor"
    const val LOCAL_BASE_MODEL = "settings/local_base_model"
    const val LOCAL_GENERIC_FALLBACK_MODEL = "settings/local_generic_fallback_model"
    const val SERVER_SETTINGS = "settings/servers"

    fun chat(chatId: Int): String = "$CHAT/$chatId"

    fun tasks(chatId: Int?, taskId: String? = null): String {
        val arguments = listOfNotNull(chatId?.let { "$CHAT_ID_ARG_ROUTE=$it" }, taskId?.let { "$TASK_ID_ARG=$it" })
        return if (arguments.isEmpty()) TASKS_ROOT else "$TASKS_ROOT?${arguments.joinToString("&")}"
    }

    fun chatNew(): String = CHAT_ROOT

    fun chatRoutePattern(): String = CHAT_WITH_ID_ROUTE
}

sealed interface SettingsRoute {
    val route: String

    data object ServerSettings : SettingsRoute {
        override val route: String = Routes.SERVER_SETTINGS
    }

    data object SpriteSettings : SettingsRoute {
        override val route: String = Routes.SPRITE_SETTINGS
    }

    data object SpriteEditor : SettingsRoute {
        override val route: String = Routes.SPRITE_EDITOR
    }

    data object LocalBaseModel : SettingsRoute {
        override val route: String = Routes.LOCAL_BASE_MODEL
    }

    data object LocalGenericFallbackModel : SettingsRoute {
        override val route: String = Routes.LOCAL_GENERIC_FALLBACK_MODEL
    }
}
