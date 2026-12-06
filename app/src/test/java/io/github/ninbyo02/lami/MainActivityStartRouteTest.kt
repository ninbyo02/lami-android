package io.github.ninbyo02.lami

import io.github.ninbyo02.lami.navigation.Routes
import io.github.ninbyo02.lami.navigation.SettingsRoute
import org.junit.Assert.assertEquals
import org.junit.Test

class MainActivityStartRouteTest {
    @Test
    fun resolveStartRoute_returnsChatRoot_whenRestoredIsNullOrInvalid() {
        val allowed = setOf(
            Routes.HOME,
            Routes.CHATS,
            Routes.CHAT_ROOT,
            Routes.SETTINGS,
            Routes.ABOUT,
            Routes.NOTICE
        )

        assertEquals(Routes.CHAT_ROOT, resolveStartRoute(restored = null, allowed = allowed))
        assertEquals(Routes.CHAT_ROOT, resolveStartRoute(restored = "unknown", allowed = allowed))
    }

    @Test
    fun settingsAndOtherUtilityPagesNeverBecomeTheStartupScreen() {
        val pages = setOf(Routes.SETTINGS, Routes.ABOUT, Routes.NOTICE, Routes.CHATS,
            SettingsRoute.LocalBaseModel.route, SettingsRoute.LocalGenericFallbackModel.route,
            SettingsRoute.SpriteSettings.route, SettingsRoute.SpriteEditor.route)
        for (page in pages) assertEquals(page, Routes.CHAT_ROOT, resolveStartRoute(page, pages))
    }

    @Test
    fun anExistingChatCanStillBeRestored() {
        val allowed = setOf(Routes.HOME, Routes.CHAT_ROOT)
        for (route in listOf(Routes.HOME, Routes.CHAT_ROOT, Routes.chat(42)))
            assertEquals(route, route, resolveStartRoute(route, allowed))
    }

    @Test
    fun malformedChatRoutesCannotCrashStartupNavigation() {
        for (route in listOf("chat/", "chat/text", "chat/0", "chat/-1", "chat/2/setting", Routes.CHAT_WITH_ID_ROUTE))
            assertEquals(route, Routes.CHAT_ROOT, resolveStartRoute(route, setOf(route)))
    }
}
