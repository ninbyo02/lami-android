package io.github.ninbyo02.lami.asr.platform.sva

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import io.github.ninbyo02.lami.sva.adb.LocalAdb
import io.github.ninbyo02.lami.sva.adb.LocalAdbDiscovery
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Local ADB launches only the DSP binder. Its lifetime is tied to LAMI's app process. */
internal object SvaLocalShell {
    private const val AUTOMATIC_RETRY_MILLIS = 30_000L

    private class Pending(val token: String) {
        val lifetime = Binder()
        val received = CompletableDeferred<IBinder>()
        var binder: IBinder? = null
    }

    private data class Session(val binder: IBinder, val lifetime: IBinder, val death: IBinder.DeathRecipient)

    private val lock = Any()
    private val launcher = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pending: Pending? = null
    @Volatile private var session: Session? = null
    private var lastAutomaticAttempt = -AUTOMATIC_RETRY_MILLIS
    private var automaticAttemptInFlight = false

    fun binder(): IBinder? = session?.binder?.takeIf { it.isBinderAlive }

    fun paired(context: Context): Boolean = LocalAdb.paired(context)

    fun accept(token: String, binder: IBinder): IBinder? = synchronized(lock) {
        val request = pending ?: return@synchronized null
        if (request.token != token || request.binder != null || !binder.isBinderAlive) return@synchronized null
        request.binder = binder
        request.received.complete(binder)
        request.lifetime
    }

    suspend fun start(context: Context, port: Int? = null) = launcher.withLock {
        if (binder() != null) return@withLock
        val app = context.applicationContext
        check(paired(app)) { "LAMI has not been paired with wireless debugging" }
        if (port != null) {
            startAtPort(app, port)
            return@withLock
        }
        // Keep discovery running if a cached or concurrently advertised port
        // cannot authenticate. The accepted Binder proves the usable endpoint.
        val attempted = mutableSetOf<Int>()
        var lastFailure: Exception? = null
        val connected = withTimeoutOrNull(25_000L) {
            LocalAdbDiscovery.ports(app, LocalAdbDiscovery.Service.CONNECTION).first { candidate ->
                if (candidate <= 0 || !attempted.add(candidate)) return@first false
                try {
                    startAtPort(app, candidate)
                    true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    lastFailure = failure
                    false
                }
            }
        }
        if (connected == null && binder() == null) {
            throw SvaUnavailable("No usable local wireless debugging connection port was discovered", lastFailure)
        }
    }

    private suspend fun startAtPort(app: Context, connectPort: Int) {
        val token = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val request = Pending(token)
        synchronized(lock) { pending = request }
        var installed = false
        try {
            LocalAdb.startService(app, connectPort, token)
            val remote = withTimeoutOrNull(8_000L) { request.received.await() }
                ?: throw SvaUnavailable("DSP shell service did not start")
            withContext(Dispatchers.IO) {
                val service = ISvaShellService.Stub.asInterface(remote)
                check(remote.interfaceDescriptor == ISvaShellService::class.java.name && service.isSupported()) {
                    "Qualcomm DSP is unavailable"
                }
                val death = IBinder.DeathRecipient { onDeath(remote) }
                synchronized(lock) {
                    remote.linkToDeath(death, 0)
                    session = Session(remote, request.lifetime, death)
                    installed = true
                }
                SvaWakeWordStore.changed()
            }
        } finally {
            val abandoned = synchronized(lock) {
                if (pending === request) pending = null
                request.binder.takeUnless { installed }
            }
            if (abandoned != null) withContext(NonCancellable + Dispatchers.IO) {
                runCatching { ISvaShellService.Stub.asInterface(abandoned).destroy() }
            }
        }
    }

    /** Retry while handset wake standby needs the paired service. Once the
     * Binder is alive, there is no periodic work during DSP standby. */
    suspend fun maintainAutomaticConnection(context: Context, canConnect: () -> Boolean) {
        val app = context.applicationContext
        while (paired(app) && binder() == null) {
            if (canConnect()) requestAutomaticStart(app)
            delay(AUTOMATIC_RETRY_MILLIS)
        }
    }

    private fun requestAutomaticStart(context: Context) {
        if (binder() != null || !paired(context)) return
        synchronized(lock) {
            val now = SystemClock.elapsedRealtime()
            if (automaticAttemptInFlight || now - lastAutomaticAttempt < AUTOMATIC_RETRY_MILLIS) return
            lastAutomaticAttempt = now
            automaticAttemptInFlight = true
        }
        val app = context.applicationContext
        scope.launch {
            // The Settings.Global wireless-debugging flag is not a public app
            // API. Discover and authenticate against the actual local listener.
            try { start(app) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { Log.w("LamiSva", "local_shell_auto_start_failed", failure) }
            catch (failure: LinkageError) { Log.w("LamiSva", "local_adb_unavailable", failure) }
            finally { synchronized(lock) { automaticAttemptInFlight = false } }
        }
    }

    fun discard(binder: IBinder) {
        val old = remove(binder) ?: return
        runCatching { old.binder.unlinkToDeath(old.death, 0) }
        runCatching { ISvaShellService.Stub.asInterface(binder).destroy() }
        SvaWakeWordStore.changed()
    }

    private fun onDeath(binder: IBinder) {
        if (remove(binder) != null) SvaWakeWordStore.changed()
    }

    private fun remove(binder: IBinder): Session? = synchronized(lock) {
        val current = session ?: return@synchronized null
        if (current.binder != binder) return@synchronized null
        session = null
        current
    }
}
