package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.net.URI
import io.github.gamesbyian.chunks.l10n.tr

/** Some installations put secrets in a path. A clipboard origin has only the scheme, host and port. */
internal fun connectionClipboardOrigin(endpoint: String): String? = try {
    val uri = URI(endpoint.trim())
    val host = uri.host
    if (host.isNullOrEmpty() || uri.port !in -1..65535 || uri.port == 0 ||
        !(uri.scheme.equals("https", ignoreCase = true) || uri.scheme.equals("http", ignoreCase = true))) {
        null
    } else {
        val port = if (uri.port == -1) "" else ":${uri.port}"
        "${uri.scheme}://$host$port"
    }
} catch (_: java.net.URISyntaxException) { null }

@Composable
internal fun ConnectionOriginCopy(profileId: String, endpoint: String, authorized: () -> Boolean) {
    val origin = remember(endpoint) { connectionClipboardOrigin(endpoint) } ?: return
    // The saved profile ID includes the original endpoint and account. Keeping
    // the configured endpoint in the in-memory key also revokes edits with the same origin.
    val clipboard = rememberInformationClipboard(profileId to endpoint, sensitive = true, authorized)
    SelectableInformation(clipboard) {
        Text(origin, style = MaterialTheme.typography.bodySmall)
    }
    OutlinedButton(onClick = { clipboard.copy(origin) }, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(tr("connection_origin_copy.copy_connection_origin", "Copy connection origin"))
    }
}
