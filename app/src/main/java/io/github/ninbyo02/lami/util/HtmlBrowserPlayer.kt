package io.github.ninbyo02.lami.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object HtmlBrowserPlayer {
    private const val MAX_SESSIONS = 8
    private val sessions = LinkedHashSet<LoopbackHtmlServer>()

    @Synchronized
    private fun publish(session: LoopbackHtmlServer) {
        sessions.add(session)
        if (sessions.size > MAX_SESSIONS) {
            val oldest = sessions.first()
            sessions.remove(oldest)
            oldest.close()
        }
    }

    @Synchronized
    private fun discard(session: LoopbackHtmlServer) {
        sessions.remove(session)
        session.close()
    }

    suspend fun prepare(context: Context, code: String, allowMotionSensors: Boolean = false): Uri {
        var pending: LoopbackHtmlServer? = null
        var delivered = false
        try {
            // Keep ownership even if cancellation occurs when returning from I/O.
            withContext(Dispatchers.IO) { pending = LoopbackHtmlServer(code, allowMotionSensors) }
            val session = checkNotNull(pending)
            val url = Uri.parse(session.url)
            withContext(Dispatchers.Main) {
                ContextCompat.startForegroundService(context, Intent(context, HtmlBrowserPlayerService::class.java))
                publish(session)
            }
            delivered = true
            return url
        } finally {
            if (!delivered) pending?.let(::discard)
        }
    }

    @Synchronized
    fun close() {
        sessions.forEach { it.close() }
        sessions.clear()
    }
}
