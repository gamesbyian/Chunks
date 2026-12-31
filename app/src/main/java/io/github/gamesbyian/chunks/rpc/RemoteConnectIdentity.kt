package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import io.github.gamesbyian.chunks.l10n.tr

/**
 * A public XML-RPC version/main view cannot verify a supplied username.
 *
 * This is intentionally the same bounded HTTP challenge evidence used by
 * the protected #891 read-only acceptance gate, now applied before the
 * Android connection is labelled authenticated or its login is remembered.
 * It is not proof of human ownership or permission to mutate. A deliberately
 * anonymous connection remains possible without supplying credentials.
 */
internal class RemoteIdentityUnverified : SignInProblem(
    tr("rpc.remote_connect_identity.the_rpc_gateway_returned_public_reads_without",
        "The RPC gateway returned public reads without verifying the supplied authentication identity")
)

internal fun requireRemoteConnectIdentityEvidence(
    credentials: RemoteCredentials,
    remote: RTorrentRemote
) {
    if ((credentials.username.isNotEmpty() || credentials.password.isNotEmpty()) &&
        remote.readAuthenticationEvidence() != RemoteReadAuthEvidence.READ_CHALLENGE_ACCEPTED) {
        throw RemoteIdentityUnverified()
    }
}


/** The documented inventory and identity challenge belong to the same transport. */
private suspend inline fun <T> RTorrentRemote.observeVerified(
    credentials: RemoteCredentials, read: RTorrentRemote.(String) -> T
): T {
    val observed = read(version())
    requireRemoteConnectIdentityEvidence(credentials, this)
    return observed
}

internal data class VerifiedRTorrentInventory(
    val connection: RTorrentRemote, val version: String, val transfers: List<RemoteTransfer>
) {
    override fun toString() = "Verified rTorrent inventory"
}

/** Foreground Connect includes live metadata state in the initial inventory. */
internal suspend fun connectVerifiedRTorrent(credentials: RemoteCredentials, view: String): VerifiedRTorrentInventory =
    RTorrentRemote(credentials).observeVerified(credentials) { version ->
        VerifiedRTorrentInventory(this, version, listTransfersWithMetadata(view))
    }


/**
 * A saved account is not automatically signed in again after process death,
 * logout, password rotation or proxy reconfiguration. Reauthenticate its
 * exact endpoint on a fresh transport before showing the inventory under the
 * stored account identity in the combined transfer view.
 *
 * The returned list is one complete read-only main view; failure leaves the
 * combined UI's previous observations stale. Never run mutations here.
 */
internal suspend fun verifiedSavedProfileMainInventory(
    credentials: RemoteCredentials
): List<RemoteTransfer> =
    RTorrentRemote(credentials).observeVerified(credentials) { listTransfers("main") }

/**
 * Progress reads for one saved account on a session of its own. The account is verified before the first
 * answer is used, exactly as for its list, and again whenever a caller starts a new session.
 */
internal fun verifiedLiveProgress(credentials: RemoteCredentials): io.github.gamesbyian.chunks.LiveProgressRead {
    val connection = RTorrentRemote(credentials)
    var verified = false
    return io.github.gamesbyian.chunks.LiveProgressRead { hashes ->
        if (!verified) {
            connection.observeVerified(credentials) { Unit }
            verified = true
        }
        connection.readLiveProgress(hashes)
    }
}
