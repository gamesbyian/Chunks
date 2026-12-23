package io.github.gamesbyian.chunks.rpc

import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * F08.12 connection stage of a failed transport exchange, classified at the wrap site. Only the CLASS of the
 * underlying exception is kept: never its message, which can name a host, an address, a path or a certificate
 * subject. The wrapping message is unchanged, so this adds a reason without exposing anything new.
 */
class TransportFailure(message: String, val stage: Stage) : IOException(message) {
    enum class Stage(val explanation: String) {
        DNS("The address's name could not be found (DNS). Check the address and this device's network."),
        REFUSED("The host was found but did not accept the connection on that port. Check the port, and that " +
            "the client's web interface is running."),
        TIMEOUT("The host did not answer in time. It may be down, blocked by a firewall, or on a network this " +
            "device cannot reach."),
        NO_ROUTE("This device has no route to that host. Check this device's network or VPN."),
        TLS_CERTIFICATE("The secure connection was refused because the host's certificate is not trusted or does " +
            "not match the address. Chunks does not fall back to an insecure connection."),
        TLS_CHANGED("The host's certificate is not the one you saved for this client, so nothing was sent. If you renewed it, " +
            "check the new fingerprint on the server, then save it under Private certificate."),
        TLS("The secure (TLS) connection could not be set up. Chunks does not fall back to an insecure connection."),
        CONNECTION_LOST("The connection was cut off before a complete reply arrived."),
        UNKNOWN("Could not reach or verify this client.")
    }

    companion object {
        /** The stage of [error], from it and its causes (at most 8 deep); never reads a message. */
        fun stageOf(error: Throwable): Stage {
            var current: Throwable? = error
            var depth = 0
            var tls = false
            while (current != null && depth++ < 8) {
                when (current) {
                    is TransportFailure -> return current.stage
                    is UnknownHostException -> return Stage.DNS
                    is ConnectException -> return Stage.REFUSED
                    is SocketTimeoutException -> return Stage.TIMEOUT
                    is NoRouteToHostException -> return Stage.NO_ROUTE
                    is SavedCertificateMismatch -> return Stage.TLS_CHANGED
                    is SSLPeerUnverifiedException, is CertificateException,
                    is java.security.cert.CertPathValidatorException -> return Stage.TLS_CERTIFICATE
                    is SSLHandshakeException, is SSLException -> tls = true
                    is EOFException, is SocketException -> if (!tls) return Stage.CONNECTION_LOST
                }
                current = current.cause?.takeIf { it !== current }
            }
            return if (tls) Stage.TLS else Stage.UNKNOWN
        }

        /** The replacement for a redacted transport wrap: same [message], plus the classified stage. */
        fun wrap(message: String, error: Throwable) = TransportFailure(message, stageOf(error))
    }
}
