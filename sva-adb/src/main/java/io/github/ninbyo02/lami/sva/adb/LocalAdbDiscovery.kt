package io.github.ninbyo02.lami.sva.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.io.IOException
import java.net.BindException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

object LocalAdbDiscovery {
    enum class Service(val type: String) {
        PAIRING("_adb-tls-pairing._tcp"),
        CONNECTION("_adb-tls-connect._tcp"),
    }

    /** Resolve only services advertised by this device. The client always uses loopback. */
    fun ports(context: Context, service: Service): Flow<Int> = callbackFlow {
        val manager = context.getSystemService(NsdManager::class.java)
        // Checking a loopback port must not run on Android's UI thread. Keep
        // callbacks ordered even when a cached mDNS record is replaced.
        val executor = Dispatchers.IO.limitedParallelism(1).asExecutor()
        val lock = Any()
        var active = true
        val callbacks = mutableMapOf<String, NsdManager.ServiceInfoCallback>()
        var selected: String? = null
        fun key(info: NsdServiceInfo) = "${info.serviceName}/${info.network}"
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                close(IllegalStateException("ADB service discovery failed ($errorCode)"))
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

            override fun onServiceFound(info: NsdServiceInfo) {
                val serviceKey = key(info)
                synchronized(lock) {
                    if (!active || callbacks.containsKey(serviceKey)) return
                    val callback = object : NsdManager.ServiceInfoCallback {
                        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                            synchronized(lock) { callbacks.remove(serviceKey, this) }
                        }

                        override fun onServiceInfoCallbackUnregistered() = Unit
                        override fun onServiceLost() {
                            synchronized(lock) {
                                if (selected == serviceKey) {
                                    selected = null
                                    trySend(0)
                                }
                            }
                        }

                        override fun onServiceUpdated(info: NsdServiceInfo) {
                            val localAddresses = runCatching {
                                NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
                            }.getOrDefault(emptyList())
                            val available = info.port in 1..65535 && info.hostAddresses.any { it in localAddresses } &&
                                isLocalPortInUse(info.port)
                            synchronized(lock) {
                                if (active && callbacks[serviceKey] === this) {
                                    if (available) {
                                        selected = serviceKey
                                        trySend(info.port)
                                    } else if (selected == serviceKey) {
                                        selected = null
                                        trySend(0)
                                    }
                                }
                            }
                        }
                    }
                    callbacks[serviceKey] = callback
                    try {
                        manager.registerServiceInfoCallback(info, executor, callback)
                    } catch (failure: RuntimeException) {
                        callbacks.remove(serviceKey)
                    }
                }
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                synchronized(lock) {
                    val serviceKey = key(info)
                    callbacks.remove(serviceKey)?.let { runCatching { manager.unregisterServiceInfoCallback(it) } }
                    if (selected == serviceKey) {
                        selected = null
                        trySend(0)
                    }
                }
            }
        }
        manager.discoverServices(service.type, NsdManager.PROTOCOL_DNS_SD, listener)
        awaitClose {
            synchronized(lock) {
                active = false
                runCatching { manager.stopServiceDiscovery(listener) }
                callbacks.values.forEach { runCatching { manager.unregisterServiceInfoCallback(it) } }
                callbacks.clear()
            }
        }
    }

    /** mDNS can retain an old TLS port after wireless debugging restarts. Probe
     * occupancy without consuming an ADB connection or pairing attempt. */
    private fun isLocalPortInUse(port: Int): Boolean = try {
        ServerSocket().use { socket ->
            socket.reuseAddress = false
            socket.bind(InetSocketAddress("127.0.0.1", port))
        }
        false
    } catch (_: BindException) {
        true
    } catch (_: IOException) {
        false
    }
}
