package io.github.ninbyo02.lami.asr.platform.sva

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import io.github.ninbyo02.lami.sva.adb.LocalAdb
import io.github.ninbyo02.lami.sva.adb.LocalAdbDiscovery
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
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
    private var pending: Pending? = null
    @Volatile private var session: Session? = null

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

    /** Discover the paired service only while handset standby needs it and Wi-Fi is connected. */
    suspend fun maintainAutomaticConnection(context: Context, canConnect: () -> Boolean) {
        val app = context.applicationContext
        if (binder() != null || !paired(app)) return
        val wifi = app.getSystemService(WifiManager::class.java)
        wifiAvailability(app).collectLatest { available ->
            if (!available) return@collectLatest
            // The radio can already be off when ConnectivityManager still reports
            // its previous Wi-Fi network during teardown.
            while (wifi.isWifiEnabled && paired(app) && binder() == null) {
                val nextAttempt = SystemClock.elapsedRealtime() + AUTOMATIC_RETRY_MILLIS
                if (canConnect()) {
                    Log.d("LamiSva", "local_shell_auto_start")
                    try {
                        start(app)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.w("LamiSva", "local_shell_auto_start_failed", failure)
                    } catch (failure: LinkageError) {
                        Log.w("LamiSva", "local_adb_unavailable", failure)
                    }
                }
                if (binder() != null) break
                delay((nextAttempt - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            }
        }
    }

    private fun wifiAvailability(context: Context) = callbackFlow {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        // Local wireless debugging works on Wi-Fi without internet access, even
        // when cellular is Android's default network.
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        val networks = mutableSetOf<Network>()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                networks.add(network)
                trySend(true)
            }

            override fun onLost(network: Network) {
                networks.remove(network)
                trySend(networks.isNotEmpty())
            }
        }
        manager.registerNetworkCallback(request, callback)
        awaitClose { manager.unregisterNetworkCallback(callback) }
    }.distinctUntilChanged()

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
