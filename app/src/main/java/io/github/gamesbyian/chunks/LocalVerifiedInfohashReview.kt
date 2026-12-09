package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalVerifiedInfohashes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LocalVerifiedInfohashReview(infoHash: String, owner: DetailCopyOwner, engine: () -> LocalDetailsPort?) =
    key(owner.generation) {
        val scope = rememberCoroutineScope()
        val provider by rememberUpdatedState(engine)
        val allowed by rememberUpdatedState(owner.current)
        var reading by remember { mutableStateOf(false) }
        var observed by remember { mutableStateOf<LocalVerifiedInfohashes?>(null) }
        var status by remember { mutableStateOf<String?>(null) }
        val action = Modifier.heightIn(min = 48.dp)
        OutlinedButton(onClick = {
            if (reading || !allowed()) return@OutlinedButton
            reading = true
            observed = null
            status = null
            scope.launch {
                try {
                    val result = withContext(Dispatchers.IO) { provider()?.verifiedInfohashes(infoHash) }
                    if (allowed()) {
                        observed = result
                        if (result == null) status = "Full infohashes are unavailable for this registration."
                    }
                } finally {
                    reading = false
                }
            }
        }, enabled = !reading && allowed(), modifier = action) {
            Text(if (reading) "Checking full infohashes…" else "Check full infohashes")
        }
        status?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        val reviewed = observed
        if (reviewed != null && allowed()) {
            val current = { allowed() && observed === reviewed }
            val clipboard = rememberInformationClipboard(owner.generation to reviewed, sensitive = true, authorized = current)
            val digests = listOfNotNull(reviewed.identity.v1?.let { "v1" to it }, reviewed.identity.v2?.let { "v2" to it })
            SelectableInformation(clipboard) {
                Column {
                    digests.forEach { (version, hash) -> Text("$version infohash · $hash") }
                }
            }
            digests.forEach { (version, hash) ->
                OutlinedButton(onClick = {
                    if (!reading && current()) {
                        reading = true
                        scope.launch {
                            try {
                                val latest = withContext(Dispatchers.IO) { provider()?.verifiedInfohashes(infoHash) }
                                if (current()) {
                                    if (latest == reviewed) clipboard.copy(hash)
                                    else {
                                        observed = null
                                        status = "The registration changed. Check its full infohashes again."
                                    }
                                }
                            } finally {
                                reading = false
                            }
                        }
                    }
                }, enabled = !reading, modifier = action) { Text("Copy $version infohash") }
            }
        }
    }
