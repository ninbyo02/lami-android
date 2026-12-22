package io.github.ninbyo02.lami.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import io.github.ninbyo02.lami.game.GameApi
import io.github.ninbyo02.lami.game.HtmlGameSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object HtmlBrowserPlayer {
    private var server: LoopbackHtmlServer? = null
    private var gameServer: LoopbackHtmlServer? = null
    private var game: HtmlGameSession? = null

    @Synchronized fun activeGame(): GameApi? = game
    @Synchronized fun stopGame() { gameServer?.close(); gameServer = null; game = null }

    private fun registerGame(context: Context, code: String): Uri = synchronized(this) {
        stopGame()
        val session = HtmlGameSession()
        val sdk = context.assets.open("game/lami-game.js").bufferedReader().use { it.readText() }
        val isolated = LoopbackHtmlServer(game = session, gameSdk = sdk)
        try {
            val uri = Uri.parse(isolated.register(code))
            gameServer = isolated
            game = session
            uri
        } catch (failure: Exception) {
            isolated.close()
            throw failure
        }
    }

    private fun register(context: Context, code: String): Uri = synchronized(this) {
        if (server == null) {
            val preferences = context.getSharedPreferences("html_browser_player", Context.MODE_PRIVATE)
            val preferred = preferences.getInt("port", 0)
            server = try { LoopbackHtmlServer(preferred) } catch (_: Exception) { LoopbackHtmlServer() }
            preferences.edit().putInt("port", server!!.port).apply()
        }
        Uri.parse(server!!.register(code))
    }

    suspend fun prepare(context: Context, code: String, gameEnabled: Boolean = false): Uri {
        val url = withContext(Dispatchers.IO) {
            if (gameEnabled) registerGame(context.applicationContext, code) else register(context.applicationContext, code)
        }
        try {
            withContext(Dispatchers.Main) {
                ContextCompat.startForegroundService(context, Intent(context, HtmlBrowserPlayerService::class.java))
            }
        } catch (failure: Exception) {
            close()
            throw failure
        }
        return url
    }

    @Synchronized fun close() { server?.close(); server = null; stopGame() }
}
