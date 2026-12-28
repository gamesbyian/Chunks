package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.SelectableInformation
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.rememberInformationClipboard
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The handoff helper requires the real Android main Looper at both authority
 * checks. Bind the user-authorized operation to Main even when a reviewing
 * scope has another dispatcher. withContext retains the caller's cancellation.
 */
internal suspend fun shareReviewedPublicFeed(
    context: Context, review: PublicShareManifest, format: PublicShareExportFormat,
    current: () -> Boolean
) = withContext(Dispatchers.Main.immediate) {
    check(current()) { "Public feed review is no longer current" }
    OwnedDiagnosticShare.shareReviewed(
        context, format.fileName, review.bytes(format), format.mime, format.label, current
    )
}

/** No discovery, tracker access, publication, or persistence occurs while reviewing. */
@Composable
internal fun PublicShareManifestPanel(
    created: TorrentMetainfoBuilder.Created,
    request: TorrentMetainfoBuilder.Request,
    trackerOptions: (@Composable () -> Unit)? = null,
    isCurrent: () -> Boolean
) {
    val available = remember(created, request.private) {
        PublicShareManifest.available(created, request.private)
    }
    if (!available) return

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context.applicationContext) { PublicShareCollectionStore(context) }
    val latestCurrent by rememberUpdatedState(isCurrent)
    var expanded by remember(created) { mutableStateOf(false) }
    var title by remember(created) {
        mutableStateOf(request.name.takeIf { it.length <= PublicShareManifest.MAX_TITLE }.orEmpty())
    }
    var description by remember(created) { mutableStateOf("") }
    var reviewed by remember(created) { mutableStateOf<PublicShareManifest?>(null) }
    var busy by remember(created) { mutableStateOf(false) }
    var message by remember(created) { mutableStateOf<String?>(null) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)

    OutlinedButton(onClick = {
        expanded = !expanded
        reviewed = null
        message = null
    }, enabled = !busy, modifier = button) {
        Text(if (expanded) "Hide sharing options" else "More sharing options")
    }
    if (!expanded) return

    trackerOptions?.invoke()
    BrowserSeederOptions(created, request, !busy) { latestCurrent() && expanded }
    Text("Subscription feed file (one public torrent)")
    Text("You can also explicitly save this entry on this device for a later multi-entry export.")
    Text("Export a portable manifest for this public torrent. The reviewed title, description and " +
        "full torrent topics will be visible to recipients. Tracker URLs, web seeds, local paths " +
        "and credentials are not copied from the torrent. Do not enter private information.")
    Text("Feed export creates a local file. Recipients can keep copies after you share them.")
    OutlinedTextField(value = title, onValueChange = { value ->
        reviewed = null
        if (value.length <= PublicShareManifest.MAX_TITLE) {
            title = value
            message = null
        } else {
            message = "Public title is limited to 256 characters."
        }
    }, label = { Text("Public title") }, singleLine = true, enabled = !busy,
        modifier = Modifier.fillMaxWidth())
    OutlinedTextField(value = description, onValueChange = { value ->
        reviewed = null
        if (value.length <= PublicShareManifest.MAX_DESCRIPTION) {
            description = value
            message = null
        } else {
            message = "Public description is limited to 1,024 characters."
        }
    }, label = { Text("Public description (optional)") }, enabled = !busy,
        modifier = Modifier.fillMaxWidth())
    OutlinedButton(onClick = {
        reviewed = null
        message = null
        if (!latestCurrent()) {
            message = "This creation review has changed. Create and review the torrent again."
        } else {
            try {
                reviewed = PublicShareManifest.review(created, request.private, title, description, Instant.now())
            } catch (failure: IllegalArgumentException) {
                message = failure.message ?: "The public entry could not be reviewed."
            }
        }
    }, enabled = !busy && title.isNotBlank(), modifier = button) {
        Text("Review public feed entry")
    }

    reviewed?.let { review ->
        val clipboard = rememberInformationClipboard(review, sensitive = true) {
            latestCurrent() && expanded && reviewed === review
        }
        SelectableInformation(clipboard) {
            Column {
                Text("Reviewed public entry")
                Text("Title: " + review.title)
                Text("Description: " + review.description.ifEmpty { "(none)" })
                Text("Share ID: " + review.shareId)
                Text("Magnet: " + review.magnet)
                Text("Reviewed: " + review.reviewedAt)
                Text("Public · Created in Chunks · Availability unverified")
            }
        }
        for (format in PublicShareExportFormat.entries) {
            OutlinedButton(onClick = {
                // The exact reviewed snapshot must still own the current Create result.
                if (!latestCurrent() || reviewed !== review) {
                    reviewed = null
                    message = "This creation review has changed. Nothing was shared."
                } else {
                    busy = true
                    message = null
                    scope.launch {
                        try {
                            shareReviewedPublicFeed(context, review, format) {
                                latestCurrent() && expanded && reviewed === review
                            }
                            if (latestCurrent() && reviewed === review) {
                                message = "Feed file handed to Android for sharing or saving. No feed was hosted or published."
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            message = "Could not hand off the reviewed manifest. Nothing will be retried automatically."
                        } finally {
                            busy = false
                        }
                    }
                }
            }, enabled = !busy, modifier = button) { Text(if (format == PublicShareExportFormat.JSON) "Export reviewed feed file" else "Export reviewed Atom feed") }
        }
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(onClick = {
                if (!latestCurrent() || reviewed !== review) {
                    reviewed = null
                    message = "This creation review has changed. Nothing was saved."
                } else {
                    busy = true
                    message = null
                    scope.launch {
                        try {
                            val result = withContext(Dispatchers.IO) {
                                val observed = store.observe()
                                if (observed == null) PublicShareCollectionStore.Result.UNAVAILABLE
                                else store.addNew(observed, review) {
                                    latestCurrent() && expanded && reviewed === review
                                }
                            }
                            message = publicShareSaveMessage(result)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            message = "The saved change could not be confirmed. Reload the collection."
                        } finally { busy = false }
                    }
                }
            }, enabled = !busy, modifier = place) { Text("Save reviewed public entry") }
            OutlinedButton(onClick = { reviewed = null; message = null }, enabled = !busy,
                modifier = place) { Text("Discard feed review") }
        }
    }
    message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}
