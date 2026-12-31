package ru.forum.adbfastboottool

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.Closeable
import java.util.ArrayDeque

/**
 * Foreground-only DNS-SD discovery; never opens an ADB connection on its own.
 * Resolves one NSD service at a time because legacy Android NSD implementations
 * can reject concurrent resolveService() calls.
 */
internal class AdbWifiDiscovery(
    context: Context,
    private val onChanged: (List<Endpoint>, Boolean) -> Unit
) : Closeable {
    enum class Kind(val serviceType: String) {
        CONNECT("_adb-tls-connect._tcp."),
        PAIR("_adb-tls-pairing._tcp.")
    }

    data class Endpoint(val name: String, val host: String, val port: Int, val kind: Kind) {
        val key: String get() = "${kind.name}:$name"
    }

    private val appContext = context.applicationContext
    private val networks = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val manager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val main = Handler(Looper.getMainLooper())
    private val lock = (appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
        .createMulticastLock("NekoFlash-ADB-discovery").apply { setReferenceCounted(false) }
    private val listeners = mutableListOf<NsdManager.DiscoveryListener>()
    // Service names can reappear with a different port before an old lookup resolves.
    private val seen = mutableMapOf<String, NsdServiceInfo>()
    private val endpoints = linkedMapOf<String, Endpoint>()
    private class Lookup(val service: NsdServiceInfo, val kind: Kind, val attempt: Int = 0) {
        val key = "${kind.name}:${service.serviceName}"
    }

    private val pending = ArrayDeque<Lookup>()
    private var resolving: Lookup? = null
    private var running = false
    private var hadFailure = false

    fun start() {
        if (running) return
        running = true
        hadFailure = false
        runCatching { lock.acquire() }.onFailure { hadFailure = true }
        Kind.entries.forEach(::discover)
        publish()
    }

    private fun discover(kind: Kind) {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                main.post {
                    if (!running) runCatching { manager.stopServiceDiscovery(this) }
                }
            }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                main.post {
                    hadFailure = true
                    runCatching { manager.stopServiceDiscovery(this) }
                    publish()
                }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                main.post {
                    if (!running || (kind == Kind.PAIR && serviceInfo.serviceName.startsWith("studio-", true))) return@post
                    val key = "${kind.name}:${serviceInfo.serviceName}"
                    if (seen.put(key, serviceInfo) != null) {
                        pending.removeAll { it.key == key }
                        if (endpoints.remove(key) != null) publish()
                    }
                    pending.addLast(Lookup(serviceInfo, kind))
                    resolveNext()
                }
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                main.post {
                    val key = "${kind.name}:${serviceInfo.serviceName}"
                    if (!running) return@post
                    seen.remove(key)
                    pending.removeAll { it.key == key }
                    endpoints.remove(key)
                    publish()
                }
            }
        }
        listeners.add(listener)
        runCatching {
            manager.discoverServices(kind.serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            hadFailure = true
            publish()
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (!running || resolving != null || pending.isEmpty()) return
        val lookup = pending.removeFirst()
        resolving = lookup
        // A missing callback must not block both queues indefinitely. Late callbacks belong
        // to the old lookup, even when a new one uses the same service name.
        val timeout = Runnable { complete(lookup, null) }
        main.postDelayed(timeout, 4_000L)
        val callback = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                main.post {
                    main.removeCallbacks(timeout)
                    complete(lookup, null)
                }
            }
            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                main.post {
                    main.removeCallbacks(timeout)
                    complete(lookup, serviceInfo)
                }
            }
        }
        runCatching { manager.resolveService(lookup.service, callback) }.onFailure {
            main.removeCallbacks(timeout)
            complete(lookup, null)
        }
    }

    @Suppress("DEPRECATION")
    private fun complete(lookup: Lookup, info: NsdServiceInfo?) {
        if (!running || resolving !== lookup) return
        resolving = null
        if (seen[lookup.key] === lookup.service) {
            val addresses = when {
                info == null -> emptyList()
                Build.VERSION.SDK_INT >= 34 -> info.hostAddresses
                else -> listOfNotNull(info.host)
            }
            val local = runCatching {
                networks.allNetworks.flatMap { network ->
                    networks.getLinkProperties(network)?.linkAddresses.orEmpty().map { it.address }
                }
            }.getOrDefault(emptyList())
            if (addresses.any { it in local }) {
                resolveNext()
                return
            }
            val host = AdbWifiEndpointMatch.bestHost(addresses)
            if (info != null && !host.isNullOrBlank() && info.port in 1..65535) {
                endpoints[lookup.key] = Endpoint(lookup.service.serviceName, host, info.port, lookup.kind)
                publish()
            } else if (lookup.attempt < 2) {
                main.postDelayed({
                    if (running && seen[lookup.key] === lookup.service) {
                        pending.addLast(Lookup(lookup.service, lookup.kind, lookup.attempt + 1))
                        resolveNext()
                    }
                }, 400L * (lookup.attempt + 1))
            } else {
                hadFailure = true
                publish()
            }
        }
        resolveNext()
    }

    private fun publish() {
        if (running) onChanged(endpoints.values.sortedWith(
            compareBy<Endpoint> { it.kind != Kind.PAIR }.thenBy { it.name }
        ), hadFailure)
    }

    override fun close() {
        running = false
        resolving = null
        main.removeCallbacksAndMessages(null)
        listeners.forEach { runCatching { manager.stopServiceDiscovery(it) } }
        listeners.clear()
        pending.clear()
        seen.clear()
        endpoints.clear()
        runCatching { if (lock.isHeld) lock.release() }
    }
}
