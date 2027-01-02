package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.RemoteProtocolReadOnlyClient
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.ScopedTransmissionHeaders
import io.github.gamesbyian.chunks.rpc.RpcHttpStatusException
import java.io.IOException
import java.net.URI
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Connect for Transmission, qBittorrent and Deluge from the ONE existing
 * Connections form. Credentials are frozen by the caller before this runs;
 * every result is an authenticated, complete, exact-client read.
 */
internal object RemoteProtocolConnect {
    /**
     * Accept what people paste from their browser (the Web UI page) and turn
     * it into the exact API endpoint each adapter validates. Never changes
     * scheme, host, port or account; never adds credentials.
     */
    fun normalizeEndpoint(kind: RemoteBackendKind, raw: String): String {
        val trimmed = raw.trim()
        val uri = try { URI(trimmed) } catch (_: Exception) { return trimmed }
        if (uri.scheme == null || uri.host == null || uri.rawQuery != null || uri.rawFragment != null) return trimmed
        val path = uri.rawPath.orEmpty().ifEmpty { "/" }
        val fixed = when (kind) {
            RemoteBackendKind.BIGLYBT, RemoteBackendKind.TRANSMISSION -> when {
                path.endsWith("/rpc") -> path
                path.endsWith("/transmission/web/") || path.endsWith("/transmission/web") ->
                    path.substringBeforeLast("/web") + "/rpc"
                path.endsWith("/transmission/") || path.endsWith("/transmission") ->
                    path.trimEnd('/') + "/rpc"
                path == "/" -> "/transmission/rpc"
                else -> path
            }
            RemoteBackendKind.QBITTORRENT -> if (path.endsWith("/")) path else "$path/"
            RemoteBackendKind.DELUGE -> when {
                path.endsWith("/json") -> path
                else -> path.trimEnd('/') + "/json"
            }
            RemoteBackendKind.ARIA2 -> if (path == "/") "/jsonrpc" else path
            RemoteBackendKind.RTORRENT -> path
        }
        return trimmed.substring(0, trimmed.length - uri.rawPath.orEmpty().length) + fixed
    }

    /** Explicit ID wins; a blank one is adopted only if exactly one daemon is registered. */
    suspend fun resolveDelugeDaemon(credentials: RemoteCredentials, explicit: String): String {
        if (explicit.isNotBlank()) return explicit.trim()
        val ids = DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds()
        return selectDaemon(ids)
    }

    class DaemonChoice(val ids: List<String>) : io.github.gamesbyian.chunks.rpc.DaemonProblem(tr("remote_protocol_connect.choose_a_registered_deluge_daemon",
        "Choose a registered Deluge daemon"))

    internal fun selectDaemon(ids: List<String>): String {
        if (ids.distinct().size != ids.size) throw ClientRefusedException(tr("remote_protocol_connect.deluge_returned_duplicate_daemon_ids",
            "Deluge returned duplicate daemon IDs"))
        return when (ids.size) {
            1 -> ids.single()
            0 -> throw ClientRefusedException(tr("remote_protocol_connect.this_deluge_web_ui_has_no_registered",
                "This Deluge Web UI has no registered daemon"))
            else -> throw DaemonChoice(ids.toList())
        }
    }

    data class Verified(
        val configuration: RemoteProtocolReadOnlyClient.Configuration,
        val read: RemoteProtocolReadOnlyClient.VerifiedRead
    ) {
        override fun toString(): String = "Verified remote protocol connection (<redacted>)"
    }

    suspend fun connect(
        kind: RemoteBackendKind,
        endpoint: String,
        username: String,
        password: String,
        delugeDaemonDraft: String,
        reader: RemoteProtocolReadOnlyClient = RemoteProtocolReadOnlyClient(),
        transmissionHeaders: ScopedTransmissionHeaders? = null
    ): Verified {
        require(kind != RemoteBackendKind.RTORRENT) { tr("remote_protocol_connect.rtorrent_uses_its_existing_connect",
            "rTorrent uses its existing Connect") }
        val exact = normalizeEndpoint(kind, endpoint)
        if (transmissionHeaders != null) {
            require(kind == RemoteBackendKind.TRANSMISSION)
            transmissionHeaders.forRequest(URI(exact), username)
        }
        val credentials = RemoteCredentials(exact,
            if (kind == RemoteBackendKind.DELUGE || kind == RemoteBackendKind.ARIA2) "" else username, password, transmissionHeaders)
        val daemon = if (kind == RemoteBackendKind.DELUGE) resolveDelugeDaemon(credentials, delugeDaemonDraft) else null
        val configuration = RemoteProtocolReadOnlyClient.Configuration(kind, credentials, daemon)
        return Verified(configuration, reader.inspect(configuration))
    }

    /** Fixed, credential-free wording; never echoes server bodies or URLs. */
    fun explain(error: Throwable): String = when (error) {
        is DaemonChoice -> tr("remote_protocol_connect.this_web_ui_has_several_daemons_choose",
            "This Web UI has several daemons. Choose one or enter its ID, then connect again.")
        is RpcHttpStatusException -> when (error.status) {
            401, 403 -> tr("remote_protocol_connect.the_login_was_refused_check_the_username",
                "The login was refused. Check the username and password.")
            404 -> tr("remote_protocol_connect.nothing_answered_at_that_address_check_the",
                "Nothing answered at that address. Check the client's URL.")
            else -> tr("remote_protocol_connect.the_client_answered_with_an_error_http",
                "The client answered with an error (HTTP {status}).",
                error.status)
        }
        is ClientRefusedException -> error.message?.takeIf { "://" !in it }
            ?: tr("remote_protocol_connect.the_client_refused_the_connection", "The client refused the connection.")
        is IllegalArgumentException -> error.message?.takeIf { "://" !in it }
            ?: tr("remote_protocol_connect.check_the_address_https_is_required", "Check the address. HTTPS is required.")
        // F08.12: a classified connection stage (DNS, refused, timeout, TLS...) says where it failed.
        is io.github.gamesbyian.chunks.rpc.TransportFailure ->
            if (error.stage == io.github.gamesbyian.chunks.rpc.TransportFailure.Stage.UNKNOWN)
                tr("remote_protocol_connect.could_not_reach_or_verify_this_client",
                    "Could not reach or verify this client. Nothing was changed.")
            else tr("remote_protocol_connect.nothing_was_changed", "{explanation} Nothing was changed.", error.stage.explanation)
        is io.github.gamesbyian.chunks.rpc.Aria2Rpc.MetadataUnavailable ->
            tr("remote_protocol_connect.aria2_returned_incomplete_torrent_metadata_use_inspect",
                "aria2 returned incomplete torrent metadata. Use Inspect an additional client to check for a magnet handoff.")
        is IOException -> when {
            error is io.github.gamesbyian.chunks.rpc.SignInProblem ->
                tr("remote_protocol_connect.the_login_was_refused_check_the_username",
                    "The login was refused. Check the username and password.")
            error is io.github.gamesbyian.chunks.rpc.DaemonProblem -> error.message!!
            else -> tr("remote_protocol_connect.could_not_reach_or_verify_this_client",
                "Could not reach or verify this client. Nothing was changed.")
        }
        else -> tr("remote_protocol_connect.could_not_verify_this_client_nothing_was", "Could not verify this client. Nothing was changed.")
    }
}
