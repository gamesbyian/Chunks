package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalWebSeedView
import io.github.gamesbyian.chunks.model.Units
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * O220 web seeds in canonical Local Details, read-only: each web seed by scheme and host only (the
 * rest of its address is never shown), plain HTTP named as unencrypted, and the traffic now coming
 * from web-seed connections. Read on expand or Refresh only, off the main thread.
 */
@Composable
internal fun LocalDetailsWebSeeds(infoHash: String, engine: () -> LocalDetailsPort?) {
    var expanded by rememberSaveable(infoHash) { mutableStateOf(false) }
    var view by remember(infoHash) { mutableStateOf<LocalWebSeedView?>(null) }
    var refresh by remember(infoHash) { mutableIntStateOf(0) }
    LaunchedEffect(infoHash, expanded, refresh) {
        if (!expanded) return@LaunchedEffect
        view = withContext(Dispatchers.IO) {
            try { engine()?.webSeedView(infoHash) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
    }
    OutlinedButton(onClick = { expanded = !expanded },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .testTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS)
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }) {
        Text(if (expanded) "Hide web seeds" else "Web seeds…")
    }
    if (!expanded) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (line in localWebSeedLines(view)) Text(line, style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { refresh++ },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS_REFRESH)
        ) { Text("Refresh web seeds") }
    }
}

internal fun localWebSeedLines(view: LocalWebSeedView?): List<String> {
    if (view == null) return listOf("Web seeds could not be read. The local engine may not be running.")
    if (view.seeds.isEmpty()) return listOf("This transfer has no web seeds. Web seeds are web servers that also hold the files.")
    return buildList {
        add("Web seeds are web servers that also hold the files. Every piece from them is checked like a piece " +
            "from a peer. They are shown by address only.")
        for ((scheme, host) in view.seeds) add(when (scheme) {
            "" -> "A web seed with an unreadable address."
            "http" -> "$host (HTTP, not encrypted: the network can see what is downloaded from it)."
            else -> "$host (HTTPS)."
        })
        add(if (view.connected == 0) "No web seed is in use now. The engine uses them while it still wants data."
            else "${view.connected} web seed ${if (view.connected == 1) "connection" else "connections"} in use now: " +
                "${Units.bytes(view.receivedWhileConnected)} received over ${if (view.connected == 1) "it" else "them"}, " +
                "${Units.bytes(view.downBytesPerSecond.toLong())}/s.")
    }
}
