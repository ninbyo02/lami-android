package io.github.ninbyo02.lami.sva.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.NetworkInterface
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
        val executor = context.mainExecutor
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
                            if (info.port !in 1..65535 || info.hostAddresses.none { it in localAddresses }) return
                            synchronized(lock) {
                                if (active && callbacks[serviceKey] === this) {
                                    selected = serviceKey
                                    trySend(info.port)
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
}
