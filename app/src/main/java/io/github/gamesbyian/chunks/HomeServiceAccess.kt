package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal const val HOME_SERVICE_TAG = "chunks.home_service"

/** Beside an address field: offers the typed address after it was refused for being at home, and takes it back later. */
@Composable
internal fun HomeServiceAccess(address: String, use: HomeServices.Use, enabled: Boolean) {
    val origin = remember(address) { HomeServices.origin(address) }
    val allowed = origin != null && HomeServices.isAllowed(origin, use)
    val offered = origin != null && !allowed && (HomeServices.wasRefused(origin) || HomeServices.namesHome(origin))
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    if (allowed || offered || HomeServices.count > 0) Column(Modifier.testTag(HOME_SERVICE_TAG), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (offered) {
            Text("$origin is on a private network. Chunks does not connect there until you allow it. Allow it only if it is your own server. " +
                "It still needs encryption and a certificate Android trusts. This allows only this address and port, for this purpose.",
                style = MaterialTheme.typography.bodySmall)
            ConnectionNetworkAccess()
            OutlinedButton(onClick = { HomeServices.allow(origin!!, use) }, enabled = enabled, modifier = button) { Text("Allow this private address") }
        }
        if (allowed) {
            Text("Chunks may connect to $origin on a private network.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { HomeServices.forget(origin!!, use) }, enabled = enabled, modifier = button) { Text("Stop allowing this address") }
        }
        val others = HomeServices.count - if (allowed) 1 else 0
        if (others > 0) OutlinedButton(onClick = { HomeServices.forgetAll() }, enabled = enabled, modifier = button) {
            Text(if (HomeServices.count == 1) "Stop allowing the 1 private address" else "Stop allowing all ${HomeServices.count} private addresses")
        }
    }
}
