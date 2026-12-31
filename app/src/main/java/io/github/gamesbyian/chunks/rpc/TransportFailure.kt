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
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message

/**
 * F08.12 connection stage of a failed transport exchange, classified at the wrap site. Only the CLASS of the
 * underlying exception is kept: never its message, which can name a host, an address, a path or a certificate
 * subject. The wrapping message is unchanged, so this adds a reason without exposing anything new.
 */
class TransportFailure(message: String, val stage: Stage) : IOException(message) {
    enum class Stage(private val explanationMessage: Message) {
        DNS(message("rpc.transport_failure.the_addresss_name_could_not_be_found",
            "The address's name could not be found (DNS). Check the address and this device's network.")),
        REFUSED(message("rpc.transport_failure.the_host_was_found_but_did_not",
            "The host was found but did not accept the connection on that port. Check the port, and that the client's web interface " +
            "is running.")),
        TIMEOUT(message("rpc.transport_failure.the_host_did_not_answer_in_time",
            "The host did not answer in time. It may be down, blocked by a firewall, or on a network this device cannot reach.")),
        NO_ROUTE(message("rpc.transport_failure.this_device_has_no_route_to_that",
            "This device has no route to that host. Check this device's network or VPN.")),
        TLS_CERTIFICATE(message("rpc.transport_failure.the_secure_connection_was_refused_because_the",
            "The secure connection was refused because the host's certificate is not trusted or does not match the address. Chunks " +
            "does not fall back to an insecure connection.")),
        TLS_CHANGED(message("rpc.transport_failure.the_hosts_certificate_is_not_the_one",
            "The host's certificate is not the one you saved for this client, so nothing was sent. If you renewed it, check the new " +
            "fingerprint on the server, then save it under Private certificate.")),
        TLS(message("rpc.transport_failure.the_secure_tls_connection_could_not_be",
            "The secure (TLS) connection could not be set up. Chunks does not fall back to an insecure connection.")),
        CONNECTION_LOST(message("rpc.transport_failure.the_connection_was_cut_off_before_a",
            "The connection was cut off before a complete reply arrived.")),
        UNKNOWN(message("rpc.transport_failure.could_not_reach_or_verify_this_client", "Could not reach or verify this client."));
        val explanation: String get() = explanationMessage.text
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
