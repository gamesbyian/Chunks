package io.github.gamesbyian.chunks.connections

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.SavedRemoteProfiles
import io.github.gamesbyian.chunks.SecretDraft
import io.github.gamesbyian.chunks.model.RemoteBackendKind

/**
 * The Connections form. Nonsecret drafts are restored together; a restored draft is NEVER refilled with a
 * different remembered account's password or submitted by itself. A saved password is used from here but
 * never put in a field.
 */
internal class ConnectionForm(
    val endpointState: MutableState<String>,
    val rpcPathState: MutableState<String>,
    val usernameState: MutableState<String>,
    val nameState: MutableState<String>,
    val editedState: MutableState<Boolean>,
    val signedOutState: MutableState<Boolean>,
    val backendState: MutableState<RemoteBackendKind>,
    val secret: SecretDraft
) {
    var endpoint by endpointState
    /** Advanced manual endpoint path; joined with a hostname-only address. */
    var rpcPath by rpcPathState
    var username by usernameState
    var name by nameState
    var edited by editedState
    /** The person's own Disconnect, kept through recreation so nothing signs in again by itself. */
    var signedOut by signedOutState
    var backend by backendState

    // A password belongs to one address and user: changing either drops it.
    fun typeEndpoint(value: String) {
        if (endpoint != value) secret.clear()
        endpoint = value
        edited = true
    }

    fun typeUsername(value: String) {
        if (username != value) secret.clear()
        username = value
        edited = true
    }

    fun typeRpcPath(value: String) {
        if (rpcPath != value) secret.clear()
        rpcPath = value
        edited = true
    }

    fun typeName(value: String) {
        name = value
        edited = true
    }

    fun typedSecret() { edited = true }
}

@Composable
internal fun rememberConnectionForm(profiles: SavedRemoteProfiles): ConnectionForm {
    val remembered = profiles.remembered.value
    val endpoint = rememberSaveable { mutableStateOf(remembered?.endpoint.orEmpty()) }
    val rpcPath = rememberSaveable { mutableStateOf("") }
    val username = rememberSaveable { mutableStateOf(remembered?.username.orEmpty()) }
    val name = rememberSaveable { mutableStateOf("") }
    val edited = rememberSaveable { mutableStateOf(false) }
    // A separate saved flag is essential: saving the startup-attempt flag would disable legitimate
    // read-only reconnect after ordinary process death.
    val signedOut = rememberSaveable { mutableStateOf(profiles.signedOut) }
    // The optional backend choice persists as nonsecret UI state; a password,
    // accepted read, client transport or authentication ticket never does.
    val backend = rememberSaveable { mutableStateOf(RemoteBackendKind.RTORRENT) }
    val secret = remember { SecretDraft().apply { if (!edited.value) remembered?.let { useSaved(it.password) } } }
    return remember(endpoint, rpcPath, username, name, edited, signedOut, backend, secret) {
        ConnectionForm(endpoint, rpcPath, username, name, edited, signedOut, backend, secret)
    }
}
