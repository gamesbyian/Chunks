package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.Alignment
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/**
 * A genuine empty inventory, with no connected or saved remote environment.
 * Filtering, privacy locking, stale remote inventory and saved disconnected
 * connections must never be mistaken for first launch.
 *
 * These are navigation links only. No engine, RPC, provider or mutation runs
 * until the user proceeds through the existing authorized Add/Connect flow.
 */
@Composable
internal fun NoTransfersWelcome(onAdd: () -> Unit, onConnections: (() -> Unit)?) {
    val large = androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        androidx.compose.material3.Card(shape = RoundedCornerShape(24.dp)) {
            // The mascots stand on the panel that holds the words, as on the brand boards.
            if (!large) WelcomeMascots()
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr("no_transfers_welcome.welcome_to_chunks", "Welcome to Chunks"), style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.testTag(ChunksSemantics.WELCOME_HEADING).semantics { heading() })
                Text(tr("no_transfers_welcome.download_here_or_connect",
                    "Download here on this device, or connect to a torrent app on another machine and manage its downloads from here."),
                    style = MaterialTheme.typography.bodyMedium)
                val add: @Composable (Modifier) -> Unit = { each ->
                    ActionTile(tr("common.add_a_torrent", "Add a torrent"), ChunksColors.PurpleLight, onAdd,
                        each.testTag(ChunksSemantics.WELCOME_ADD),
                        icon = R.drawable.chunks_glyph_add, stacked = false)
                }
                val connect: (@Composable (Modifier) -> Unit)? = onConnections?.let { open -> { each ->
                    OutlinedButton(onClick = open, contentPadding = CompactButtonPadding,
                        shape = MouldedButtonShape("welcome.connections", ChunksMoulds.Tile.corner),
                        modifier = each.heightIn(min = 56.dp).testTag(ChunksSemantics.WELCOME_CONNECTIONS)) {
                        GlyphLabel(R.drawable.chunks_glyph_connections, tr("common.connections", "Connections"))
                    }
                } }
                if (large) { add(Modifier.fillMaxWidth()); connect?.invoke(Modifier.fillMaxWidth()) }
                else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    add(Modifier.weight(1f)); connect?.invoke(Modifier.weight(1f))
                }
                ExploreChunksEntry()
            }
        }
        io.github.gamesbyian.chunks.privacy.FirstRunLockOffer()
    }
}

/** The library's dimensional folder between its download and storage blocks, on the reference yellow in both themes. Decorative. */
@Composable
private fun WelcomeMascots() {
    Box(Modifier.fillMaxWidth().height(148.dp).background(ChunksDarkPalette.yellow)) {
        listOf(Triple(R.drawable.chunks_art_download, -100, 104), Triple(R.drawable.chunks_art_storage, 100, 104),
            Triple(R.drawable.chunks_art_folder, 0, 144)).forEach { (art, across, size) ->
            Image(painterResource(art), contentDescription = null,
                modifier = Modifier.align(Alignment.BottomCenter).offset(x = across.dp).size(size.dp))
        }
    }
}

/** Decorative friendly folder. Yields to the words at large text sizes. */
@Composable
internal fun EmptyListArt() {
    if (androidx.compose.ui.platform.LocalDensity.current.fontScale < 1.5f) androidx.compose.foundation.Image(
        androidx.compose.ui.res.painterResource(R.drawable.chunks_art_folder), contentDescription = null,
        modifier = Modifier.size(80.dp))
}

/**
 * A verified login retained in the legacy vault is a configured remote client
 * even before the asynchronously loaded roster contains its profile. Passing
 * only its presence prevents an incorrect first-install declaration without
 * granting the browser access to credentials or an RPC session.
 */
internal fun configuredRemoteForWelcome(
    connected: Boolean, hasRosterProfile: Boolean, hasRememberedVaultLogin: Boolean
): Boolean = connected || hasRosterProfile || hasRememberedVaultLogin

/** An initial/stale/filtered empty list is not evidence of an unused setup. */
internal fun showLocalFirstRunWelcome(
    hasConnectionsAction: Boolean,
    inventoryConfirmed: Boolean,
    inventoryStale: Boolean,
    inventoryEmpty: Boolean,
    hasRemoteEnvironment: Boolean,
    search: String,
    addOpen: Boolean,
    filterIsDefault: Boolean = true,
    restoreHealthy: Boolean = true,
    noIncomingSource: Boolean = true
): Boolean = hasConnectionsAction && inventoryConfirmed && !inventoryStale && inventoryEmpty &&
    !hasRemoteEnvironment && search.isBlank() && !addOpen && filterIsDefault &&
    restoreHealthy && noIncomingSource

internal enum class FirstRunWelcome { WELCOME, CHECKING_DEVICE }

/**
 * A confirmed live empty inventory or durable absence of resume work permits
 * Welcome. While an untouched inventory awaits that evidence, show its check
 * under the same remote, privacy, filter and pending-source conditions.
 */
internal fun canonicalFirstRunWelcome(
    noPersistedJobs: Boolean?,
    nativeRunning: Boolean,
    nativeConfirmed: Boolean,
    nativeStale: Boolean,
    nativeCount: Int,
    inventoryUntouched: Boolean,
    hasRemoteProfile: Boolean,
    restrictedView: Boolean,
    privacyAllowed: Boolean,
    pendingExternalSource: Boolean
): FirstRunWelcome? {
    if (hasRemoteProfile || restrictedView || !privacyAllowed || pendingExternalSource) return null

    // An early empty poll or a stopped engine must not mask known resume work
    // or a previously observed nonempty native inventory.
    val genuinelyEmpty = nativeCount == 0 && !nativeStale && noPersistedJobs != false &&
        (if (nativeRunning) nativeConfirmed else noPersistedJobs == true)
    return when {
        genuinelyEmpty -> FirstRunWelcome.WELCOME
        inventoryUntouched && noPersistedJobs == null -> FirstRunWelcome.CHECKING_DEVICE
        else -> null
    }
}
