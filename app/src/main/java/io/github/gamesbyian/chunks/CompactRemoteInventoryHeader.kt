package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Compact read-only header for a single authenticated server. The first
 * content below it can be a real transfer rather than an oversized welcome
 * panel. Identity is still explicit, with the persisted palette swatch and
 * name together, but raw credentials/RPC paths stay in connection settings.
 */
@Composable
internal fun CompactRemoteInventoryHeader(
    environmentLabel: String,
    environment: EnvironmentId?,
    loadedCount: Int,
    view: String,
    stale: Boolean,
    loading: Boolean,
    onAllEnvironments: () -> Unit,
    /** Wall-clock time of the last successful list read, if any. */
    observedAtEpochMillis: Long? = null
) {
    val countText = tr("compact_remote_inventory_header.transfer",
        "{loadedCount} {loadedCount, plural, one {transfer} other {transfers}}",
        loadedCount)
    val viewText = if (view == "main") "" else tr("compact_remote_inventory_header.view", " · {view} view", view)
    // Only an out-of-date list needs its age; keep the clock ticking so
    // "2 min ago" does not silently stay "just now".
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    if (stale && observedAtEpochMillis != null) LaunchedEffect(observedAtEpochMillis) {
        while (true) {
            now = System.currentTimeMillis()
            delay(30_000)
        }
    }
    val freshness = remoteFreshnessText(stale, loading, observedAtEpochMillis, now)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // The transfer-list gutters leave 376dp on the primary 412dp
        // local. It can hold a named environment badge and the All
        // environments button side by side at ordinary text sizes.
        // Preserve stacking at 320dp and when accessibility fonts enlarge.
        val stacked = maxWidth < 352.dp || LocalDensity.current.fontScale >= 1.5f
        val label = "$environmentLabel · $countText$viewText$freshness"
        if (stacked) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                EnvironmentBadge(label, server = true, environment = environment,
                    modifier = Modifier.semantics { heading() })
                OutlinedButton(onClick = onAllEnvironments,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(tr("compact_remote_inventory_header.all_clients", "All clients…"))
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                EnvironmentBadge(label, server = true, environment = environment,
                    modifier = Modifier.weight(1f).semantics { heading() })
                OutlinedButton(onClick = onAllEnvironments,
                    modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(tr("compact_remote_inventory_header.all_clients", "All clients…"))
                }
            }
        }
    }
}

/**
 * Honest list freshness. A stale list says how old its last successful read
 * is; a list that has never been read says so instead of implying an age.
 */
internal fun remoteFreshnessText(
    stale: Boolean, loading: Boolean, observedAtEpochMillis: Long?, nowEpochMillis: Long
): String = when {
    stale && observedAtEpochMillis == null -> tr("compact_remote_inventory_header.last_known_not_yet_read", " · last known, not yet read")
    stale -> tr("compact_remote_inventory_header.last_known",
        " · last known, {observedAgeText}",
        observedAgeText(nowEpochMillis - observedAtEpochMillis!!))
    loading -> " · refreshing"
    else -> ""
}

internal fun observedAgeText(ageMillis: Long): String {
    val minutes = (ageMillis.coerceAtLeast(0) / 60_000)
    return when {
        minutes < 1 -> tr("compact_remote_inventory_header.read_just_now", "read just now")
        minutes < 60 -> tr("compact_remote_inventory_header.read_min_ago", "read {minutes} min ago", minutes)
        minutes < 48 * 60 -> tr("compact_remote_inventory_header.read_h_ago", "read {minutes} h ago", minutes / 60)
        else -> tr("compact_remote_inventory_header.read_days_ago", "read {minutes} days ago", minutes / (24 * 60))
    }
}

/** Shared compact identity for everyday Local and remote navigation. */
@Composable
internal fun CompactChunksHeader() {
    // The heading face at its own proportions, about four fifths of its usual size.
    val word = MaterialTheme.typography.headlineMedium.copy(fontSize = 21.sp, lineHeight = 26.sp)
    DisplayTextScale { Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(tr("compact_remote_inventory_header.chunks", "Chunks"), style = word, fontWeight = FontWeight.ExtraBold, maxLines = 1, softWrap = false,
            modifier = Modifier.semantics { heading() })
        Text(".", style = word, color = ChunksColors.Pink)
    } }
}
