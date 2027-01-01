package ru.forum.adbfastboottool

import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Never expose an exception message from the protocol/peer. The enum is a safe diagnostic. */
internal class WifiPairFailure(
    val kind: Kind, cause: Throwable? = null, val dialledHost: String? = null
) : IOException(kind.name, cause) {
    enum class Kind { KEY, RESOLVE, DIAL_TRANSIENT, NETWORK, TLS, AUTH, PROTOCOL, TARGET_CHANGED }

    companion object {
        fun beforeExchange(e: IOException, numericHost: String? = null) = WifiPairFailure(when (e) {
            is UnknownHostException -> Kind.RESOLVE
            is ConnectException, is NoRouteToHostException, is SocketTimeoutException -> Kind.DIAL_TRANSIENT
            else -> Kind.NETWORK
        }, e, numericHost)

        fun duringExchange(e: Throwable): WifiPairFailure {
            // adb-kt 1.0.13 reports authenticated PeerInfo decryption failure as PairingException.
            // A silent peer/EOF is ambiguous, not proof the user typed a wrong code.
            val kind = when {
                e.javaClass.name == "io.github.rhythmcache.adb.pairing.PairingException" &&
                    e.message?.startsWith("Failed to decrypt peer's PeerInfo") == true -> Kind.AUTH
                e is SSLException || e.javaClass.name.startsWith("org.bouncycastle.tls.TlsFatalAlert") -> Kind.TLS
                e is EOFException || e is SocketException || e is SocketTimeoutException ||
                    e.javaClass.simpleName == "TlsNoCloseNotifyException" -> Kind.NETWORK
                else -> Kind.PROTOCOL
            }
            return WifiPairFailure(kind, e)
        }
    }
}

/** At most two dial attempts. Never replay a password after a TLS/pairing exchange has begun. */
internal suspend fun <T> pairWithBoundedRetry(
    stillValid: () -> Boolean,
    waitBeforeRetry: suspend () -> Unit,
    attempt: suspend (String?) -> T
): T {
    if (!stillValid()) throw WifiPairFailure(WifiPairFailure.Kind.TARGET_CHANGED)
    return try {
        attempt(null)
    } catch (first: WifiPairFailure) {
        if (first.kind != WifiPairFailure.Kind.DIAL_TRANSIENT) throw first
        waitBeforeRetry()
        if (!stillValid()) throw WifiPairFailure(WifiPairFailure.Kind.TARGET_CHANGED)
        attempt(first.dialledHost)
    }
}
