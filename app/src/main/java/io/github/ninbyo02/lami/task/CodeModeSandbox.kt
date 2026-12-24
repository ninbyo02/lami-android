package io.github.ninbyo02.lami.task

import android.Manifest
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import io.github.ninbyo02.lami.BuildConfig
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val REQUEST = 1
private const val SUCCESS = 2
private const val REJECTED = 3
private const val NONCE = "nonce"
private const val INSTRUCTIONS = "instructions"
private const val IDS = "ids"
private const val TIMEOUT_MS = 5_000L

/** Declared only in the debug manifest, isolated UID, no permissions and no host callbacks. */
class CodeModeSandboxService : Service() {
    private var consumed = false
    private val endpoint by lazy {
        Messenger(Handler(Looper.getMainLooper()) { request ->
            val reply = request.replyTo ?: return@Handler true
            val nonce = request.data.getString(NONCE)
            if (consumed || request.what != REQUEST || nonce.isNullOrBlank() || nonce.length > 64) {
                return@Handler true
            }
            consumed = true
            val response = try {
                check(Process.isIsolated())
                check(checkSelfPermission(Manifest.permission.INTERNET) == PackageManager.PERMISSION_DENIED)
                val instructions = requireNotNull(request.data.getStringArrayList(INSTRUCTIONS))
                val output = CodeModeProgram.verified(instructions).evaluate()
                Message.obtain(null, SUCCESS).apply {
                    data = Bundle().apply {
                        putString(NONCE, nonce)
                        putStringArrayList(IDS, ArrayList(output))
                    }
                }
            } catch (_: Exception) {
                Message.obtain(null, REJECTED).apply {
                    data = Bundle().apply { putString(NONCE, nonce) }
                }
            }
            // Never send source, diagnostics, device data or exception messages.
            runCatching { reply.send(response) }
            true
        })
    }

    override fun onBind(intent: Intent): IBinder? =
        if (BuildConfig.DEBUG && Process.isIsolated()) endpoint.binder else null
}

/** One fresh sandbox instance per review; no long-lived bridge or capability token. */
internal object CodeModeSandbox {
    private val singleSession = Mutex()

    suspend fun evaluate(context: Context, program: CodeModeProgram): List<String> =
        withContext(Dispatchers.Main.immediate) {
            check(BuildConfig.DEBUG)
            check(singleSession.tryLock()) { "Code Modeは別の検証を実行中です。" }
            try {
                withTimeoutOrNull(TIMEOUT_MS) { runSession(context.applicationContext, program) }
                    ?: error("Code Mode隔離実行がタイムアウトしました。")
            } finally {
                singleSession.unlock()
            }
        }

    private suspend fun runSession(context: Context, program: CodeModeProgram): List<String> {
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val result = CompletableDeferred<List<String>>()
        val reply = Messenger(Handler(Looper.getMainLooper()) { message ->
            if (message.data.getString(NONCE) == nonce && !result.isCompleted) {
                if (!Process.isIsolatedUid(message.sendingUid) || message.what != SUCCESS) {
                    result.completeExceptionally(IllegalStateException("Code Mode隔離プランが拒否されました。"))
                } else {
                    val ids = message.data.getStringArrayList(IDS)
                    if (ids == null || ids.size !in 1..CodeModeProgram.MAX_STEPS) {
                        result.completeExceptionally(IllegalStateException("Code Mode隔離結果が不正です。"))
                    } else {
                        result.complete(ids.toList())
                    }
                }
            }
            true
        })
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                if (result.isCompleted) return
                try {
                    Messenger(service).send(Message.obtain(null, REQUEST).apply {
                        replyTo = reply
                        data = Bundle().apply {
                            putString(NONCE, nonce)
                            putStringArrayList(INSTRUCTIONS, ArrayList(program.instructions))
                        }
                    })
                } catch (_: Exception) {
                    disconnected()
                }
            }
            override fun onServiceDisconnected(name: ComponentName) = disconnected()
            override fun onNullBinding(name: ComponentName) = disconnected()
            override fun onBindingDied(name: ComponentName) = disconnected()

            private fun disconnected() {
                result.completeExceptionally(IllegalStateException("Code Mode隔離プロセスに接続できません。"))
            }
        }
        var bound = false
        try {
            bound = context.bindIsolatedService(
                Intent(context, CodeModeSandboxService::class.java),
                Context.BindServiceFlags.of(Context.BIND_AUTO_CREATE.toLong()),
                nonce, context.mainExecutor, connection,
            )
            check(bound) { "Code Mode隔離プロセスを開始できません。" }
            return result.await()
        } finally {
            result.cancel()
            if (bound) context.unbindService(connection)
        }
    }
}
