package io.github.ninbyo02.lami.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object HtmlBrowserPlayer {
    private var server: LoopbackHtmlServer? = null

    private fun register(context: Context, code: String): Uri = synchronized(this) {
        if (server == null) {
            val preferences = context.getSharedPreferences("html_browser_player", Context.MODE_PRIVATE)
            val preferred = preferences.getInt("port", 0)
            server = try { LoopbackHtmlServer(preferred) } catch (_: Exception) { LoopbackHtmlServer() }
            preferences.edit().putInt("port", server!!.port).apply()
        }
        Uri.parse(server!!.register(code))
    }

    suspend fun prepare(context: Context, code: String): Uri {
        val url = withContext(Dispatchers.IO) { register(context.applicationContext, code) }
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

    @Synchronized fun close() { server?.close(); server = null }
}
