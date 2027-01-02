package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.rpc.ScopedTransmissionHeaders

@Composable
internal fun TransmissionProxySignIn(
    endpoint: String, username: String, applied: ScopedTransmissionHeaders?, initiallyOpen: Boolean,
    enabled: Boolean, apply: (ScopedTransmissionHeaders?) -> Unit
) {
    var open by remember(initiallyOpen) { mutableStateOf(initiallyOpen) }
    val fields = remember(endpoint, username) { mutableStateMapOf<String, String>() }
    val title = tr("transmission_proxy_sign_in.title", "Proxy sign-in headers")
    DisclosureHeading(title, open) { open = !open }
    if (!open) return

    Text(tr("transmission_proxy_sign_in.description",
        "Enter only the service credentials your proxy administrator gave you. Browser sign-in and one-time codes aren’t supported here."),
        style = MaterialTheme.typography.bodySmall)
    if (applied != null) {
        Text(tr("transmission_proxy_sign_in.ready",
            "Headers are ready for this address and account. Connect to verify the sign-in."),
            style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { fields.clear(); apply(null) }, enabled = enabled,
            modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("transmission_proxy_sign_in.clear_for_connect", "Connect without these headers"))
        }
    }
    for (name in listOf("CF-Access-Client-Id", "CF-Access-Client-Secret", "X-API-Key", "X-Auth-Token")) {
        OutlinedTextField(fields[name].orEmpty(), {
            if (it.length <= ScopedTransmissionHeaders.MAX_VALUE) fields[name] = it
        }, label = { Text(name) }, enabled = enabled, singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            modifier = Modifier.fillMaxWidth())
    }
    val values = fields.filterValues { it.isNotEmpty() }.toList()
    val reviewed = remember(endpoint, username, values) { ScopedTransmissionHeaders.of(endpoint, username, values) }
    if (values.isNotEmpty() && reviewed == null) Text(tr("transmission_proxy_sign_in.invalid",
        "Use a secure client address and values without spaces. Cloudflare Access needs both service token fields."),
        style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = { apply(reviewed); fields.clear() }, enabled = enabled && reviewed != null,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(tr("transmission_proxy_sign_in.use_when_connecting", "Use headers when connecting"))
    }
}
