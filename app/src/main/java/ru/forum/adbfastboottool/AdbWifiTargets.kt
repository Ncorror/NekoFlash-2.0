package ru.forum.adbfastboottool

import java.net.Inet4Address
import java.net.InetAddress
import ru.forum.adbfastboottool.AdbWifiDiscovery.Endpoint
import ru.forum.adbfastboottool.AdbWifiDiscovery.Kind

internal object AdbWifiEndpointMatch {
    /** Current adbd advertises the complete pairing GUID as the CONNECT instance name. */
    fun isPairMate(serviceName: String, pairedGuid: String): Boolean {
        val raw = pairedGuid.trim()
        val guid = if (raw.startsWith("adb-", ignoreCase = true)) raw.drop(4) else raw
        if (guid.isBlank()) return false
        if (serviceName.equals("adb-$guid", ignoreCase = true)) return true
        // Some targets return only a serial. Never truncate a full GUID to its serial.
        return '-' !in guid && serviceName.startsWith("adb-$guid-", ignoreCase = true) &&
            serviceName.length > guid.length + 5
    }

    /** The pairing socket is one-shot. The independent CONNECT advertisement can arrive first. */
    data class Paired(val guid: String, val host: String, val pairingPort: Int) {
        fun connection(endpoints: List<Endpoint>): Endpoint? = endpoints.singleOrNull {
            it.kind == Kind.CONNECT && sameNumericHost(it.host, host) && it.port != pairingPort &&
                isPairMate(it.name, guid)
        }

        fun consumed(endpoint: Endpoint): Boolean =
            endpoint.kind == Kind.PAIR && sameNumericHost(endpoint.host, host) && endpoint.port == pairingPort
    }

    /** IPv6 literal normalization only: no DNS on the UI thread, no cross-interface link local matching. */
    fun sameNumericHost(a: String, b: String): Boolean {
        if (a == b) return true
        val left = a.substringBefore('%')
        val right = b.substringBefore('%')
        if (':' !in left || ':' !in right ||
            a.substringAfter('%', "") != b.substringAfter('%', "")) return false
        if (!left.matches(ipv6Literal) || !right.matches(ipv6Literal)) return false
        return try {
            InetAddress.getByName(left).address.contentEquals(InetAddress.getByName(right).address)
        } catch (_: java.net.UnknownHostException) {
            false
        }
    }

    private val ipv6Literal = Regex("[0-9a-fA-F:.]+")

    /** Continue an explicit CONNECT request on one newly announced port, never on a new identity. */
    fun replacement(previous: Endpoint, current: List<Endpoint>): Endpoint? {
        if (previous.kind != Kind.CONNECT || previous.name == "manual") return null
        return current.filter { it.kind == Kind.CONNECT && it.name.equals(previous.name, true) }
            .singleOrNull()?.takeIf { it.port != previous.port && sameNumericHost(it.host, previous.host) }
    }

    fun codeTargets(endpoints: List<Endpoint>, paired: Paired?): List<Endpoint> =
        endpoints.filter {
            it.kind == Kind.PAIR && !it.name.startsWith("studio-", ignoreCase = true) &&
                paired?.consumed(it) != true
        }.distinctBy { it.host to it.port }

    fun validCode(value: String): Boolean = value.length == 6 && value.all { it in '0'..'9' }

    fun bestHost(addresses: List<InetAddress>): String? {
        val unicast = addresses.filterNot { it.isAnyLocalAddress || it.isMulticastAddress || it.isLoopbackAddress }
        // Keep the scope on link-local IPv6 addresses. It identifies the interface to dial.
        return (unicast.firstOrNull { it is Inet4Address }
            ?: unicast.firstOrNull { !it.isLinkLocalAddress }
            ?: unicast.firstOrNull())?.hostAddress
    }
}
