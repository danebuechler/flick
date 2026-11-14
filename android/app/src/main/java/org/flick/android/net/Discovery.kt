package org.flick.android.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import org.flick.android.proto.Proto
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

data class Discovered(val id: String, val name: String, val platform: String, val host: String, val port: Int)

/** Browses _flick._tcp with NsdManager. Android only initiates, so it does not advertise. */
class Discovery(context: Context, private val onFound: (Discovered) -> Unit, private val onLost: (String) -> Unit) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val executor = Executors.newSingleThreadExecutor()
    private val byName = ConcurrentHashMap<String, String>() // service name -> device id
    private val callbacks = ConcurrentHashMap<String, Any>()
    private var listener: NsdManager.DiscoveryListener? = null

    fun start() {
        if (listener != null) return
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) { Log.i(TAG, "mDNS browse started") }
            override fun onDiscoveryStopped(serviceType: String) { Log.i(TAG, "mDNS browse stopped") }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mDNS browse failed: $errorCode")
                listener = null
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceFound(info: NsdServiceInfo) = resolve(info)
            override fun onServiceLost(info: NsdServiceInfo) {
                unwatch(info.serviceName)
                byName.remove(info.serviceName)?.let(onLost)
            }
        }
        listener = l
        nsd.discoverServices(Proto.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l)
    }

    fun stop() {
        listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        listener = null
        callbacks.keys.toList().forEach(::unwatch)
    }

    private fun unwatch(name: String) {
        val cb = callbacks.remove(name) ?: return
        if (Build.VERSION.SDK_INT >= 34) runCatching { nsd.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback) }
    }

    private fun handle(info: NsdServiceInfo) {
        val attrs = info.attributes ?: return
        fun a(k: String) = attrs[k]?.let { String(it, Charsets.UTF_8) }
        val id = a("id") ?: return
        if (!Proto.isUuid(id)) return
        val platform = a("platform") ?: return
        if ((a("v")?.toIntOrNull() ?: 0) < 1) return
        val host = if (Build.VERSION.SDK_INT >= 34) {
            info.hostAddresses.firstOrNull { it is Inet4Address }?.hostAddress
        } else {
            @Suppress("DEPRECATION") info.host?.takeIf { it is Inet4Address }?.hostAddress
        } ?: return
        byName[info.serviceName] = id
        onFound(Discovered(id, a("name") ?: info.serviceName, platform, host, info.port))
    }

    private fun resolve(info: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT >= 34) {
            if (callbacks.containsKey(info.serviceName)) return
            val cb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    callbacks.remove(info.serviceName)
                }
                override fun onServiceUpdated(serviceInfo: NsdServiceInfo) = handle(serviceInfo)
                override fun onServiceLost() {
                    byName.remove(info.serviceName)?.let(onLost)
                }
                override fun onServiceInfoCallbackUnregistered() = Unit
            }
            callbacks[info.serviceName] = cb
            runCatching { nsd.registerServiceInfoCallback(info, executor, cb) }.onFailure { callbacks.remove(info.serviceName) }
        } else {
            executor.execute {
                val lock = Object()
                @Suppress("DEPRECATION")
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        synchronized(lock) { lock.notifyAll() }
                    }
                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        handle(serviceInfo)
                        synchronized(lock) { lock.notifyAll() }
                    }
                })
                // Before API 34 only one resolve may run at a time.
                synchronized(lock) { lock.wait(5000) }
            }
        }
    }

    companion object {
        const val TAG = "Flick"
    }
}
