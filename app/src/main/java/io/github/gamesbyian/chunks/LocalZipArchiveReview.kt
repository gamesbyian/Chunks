package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.model.ZipArchiveInventory
import io.github.gamesbyian.chunks.model.ZipPayloadStatus
import io.github.gamesbyian.chunks.model.ZipPayloadVerification
import io.github.gamesbyian.chunks.model.ZipPayloadVerifier
import io.github.gamesbyian.chunks.model.ZipPreflightResult
import io.github.gamesbyian.chunks.model.ZipPreflightStatus
import java.io.File
import io.github.gamesbyian.chunks.storage.AnonymousZipReviewStage
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Result contains only bounded metadata. The temporary ZIP is never retained. */
internal data class LocalZipReview(
    val label: String,
    val stagedBytes: Long,
    val inventory: ZipPreflightResult? = null,
    val verification: ZipPayloadVerification? = null,
    val failure: String? = null,
    val nestedFingerprint: String? = null
)

/**
 * An Android document-URI bridge for the existing conservative ZIP verifier.
 * No filesystem destination, extraction, remote request or torrent mutation.
 *
 * The caller supplies a user-selected content URI. Copying to a new app-private
 * temporary file prevents a provider changing archive bytes between central
 * directory inspection and streaming verification. Bound bytes while copying
 * even when providers lie about their length or stream indefinitely.
 */
internal object LocalZipDocumentInspector {
    const val MAX_INPUT_BYTES = ZipArchiveInventory.DEFAULT_MAX_INPUT_BYTES
    /**
     * Legacy cache objects are not authority to delete. Names, age and file
     * type cannot prove that the current node is the original stage. The new
     * anonymous staging path leaves NO directory entry; its close releases
     * bytes without a delete operation. Preserve old ambiguous named copies
     * for user/OS cache review instead of risking unrelated bytes.
     */
    @Suppress("UNUSED_PARAMETER")
    fun cleanAbandonedCopies(
        cacheDir: File,
        nowMs: Long = System.currentTimeMillis()
    ): Int = 0

    fun inspect(context: Context, uri: Uri, maxInputBytes: Long = MAX_INPUT_BYTES): LocalZipReview {
        require(maxInputBytes in 1..MAX_INPUT_BYTES)
        if (uri.scheme != "content")
            return LocalZipReview("Selected document", 0,
                failure = "Choose a document using Android's file picker.")

        val resolver = context.contentResolver
        val label = try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (column >= 0) cursor.getString(column) else null
                } else null
            }
        } catch (_: Exception) { null }
        val safeLabel = label?.take(160)?.filter { !it.isISOControl() && it != '/' && it != '\\' }
            ?.trim()?.takeIf { it.isNotBlank() } ?: "Selected document"

        val staged = stage(context, uri, maxInputBytes, captureDigest = true)
        return staged.use { owned ->
            val stagedFile = owned.file
                ?: return@use LocalZipReview(safeLabel, owned.copiedBytes, failure = owned.failure)
            val inventory = ZipArchiveInventory.inspect(stagedFile, maxInputBytes = maxInputBytes)
            if (inventory.status == ZipPreflightStatus.BLOCKED)
                return@use LocalZipReview(safeLabel, owned.copiedBytes, inventory = inventory)
            val verified = ZipPayloadVerifier.verify(stagedFile, maxExpandedBytes = LocalSingleZipMediaStoreExport.MAX_STREAMED_BYTES)
            val fingerprint = owned.sha256?.takeIf {
                verified.status == ZipPayloadStatus.VERIFIED_READ_ONLY &&
                    owned.copiedBytes <= LocalNestedZipReview.MAX_ROOT_BYTES &&
                    inventory.names.any(LocalNestedZipReview::candidateName)
            }
            LocalZipReview(safeLabel, owned.copiedBytes, inventory, verified, nestedFingerprint = fingerprint)
        }
    }

    internal class Staged(
        val file: File?, val copiedBytes: Long, val failure: String?,
        private val retained: AnonymousZipReviewStage? = null
    ) : java.io.Closeable {
        val sha256: String? get() = retained?.sha256

        /** Never delete a pathname. Release the owned anonymous descriptor. */
        override fun close() { retained?.close() }
    }

    /**
     * Stage into an anonymous, pinned inode without a public name or cleanup
     * journal. API29 requires O_TMPFILE; API30+ may use memfd. If the actual
     * Android kernel/filesystem cannot provide either, fail closed instead
     * of reopening a named cache path for destructive writing.
     */
    fun stage(context: Context, uri: Uri, maxInputBytes: Long = MAX_INPUT_BYTES,
              cancelled: () -> Boolean = { false }, captureDigest: Boolean = false): Staged {
        require(maxInputBytes in 1..MAX_INPUT_BYTES)
        if (uri.scheme != "content")
            return Staged(null, 0, "Choose a document using Android's file picker.")
        return try {
            val owned = AnonymousZipReviewStage.stage(context.contentResolver, uri,
                context.cacheDir, maxInputBytes, cancelled, captureDigest)
            Staged(owned.file, owned.copiedBytes, null, owned)
        } catch (_: SecurityException) {
            Staged(null, 0, "Android did not grant access to this document.")
        } catch (error: IOException) {
            val reason = when {
                error.message?.contains("exceeds permitted staging bytes") == true ->
                    "Local ZIP exceeds the " + Units.bytes(maxInputBytes) + " review input limit."
                error.message?.contains("input stream made no progress") == true ->
                    "The ZIP document stream made no progress."
                else -> "Safe anonymous ZIP staging is unsupported or the document could not be read."
            }
            Staged(null, 0, reason)
        } catch (_: RuntimeException) {
            Staged(null, 0, "The ZIP document provider could not be inspected safely.")
        }
    }

}

@Composable
internal fun LocalZipReviewScreen(onBack: (() -> Unit)? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var review by remember { mutableStateOf<LocalZipReview?>(null) }
    var source by remember { mutableStateOf<Uri?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { selected ->
        if (selected != null) {
            review = null
            source = selected
            busy = true
            scope.launch {
                // Fail closed on unexpected providers, but don't print private URI
                // or local file paths in the interface or a public diagnostic.
                val result = withContext(Dispatchers.IO) {
                    try { LocalZipDocumentInspector.inspect(context, selected) }
                    catch (_: Exception) {
                        LocalZipReview("Selected document", 0,
                            failure = "This document could not be inspected.")
                    }
                }
                review = result
                busy = false
            }
        }
    }

    // A plain scrolling Column keeps a running extraction's state and picker
    // registration alive; lazy items would be disposed when scrolled away.
    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (onBack != null) {
            OutlinedButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Back")
            }
        }
        Text("Local ZIP review", style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold)
        Text("Choose a ZIP saved on this device. Chunks checks archive paths, member types and actual decompressed bytes. Review supported files before saving new copies to Downloads/Chunks Exports. The original ZIP is kept.")
        LocalZipInterruptedExtractions()
        // Android document providers disagree on ZIP MIME types. Show all
        // openable documents, then trust ONLY our actual ZIP validation.
        ActionTile(if (busy) "Checking ZIP…" else "Choose local ZIP", ChunksColors.Yellow,
            onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy,
            modifier = Modifier.fillMaxWidth(), icon = R.drawable.chunks_glyph_archive, stacked = false,
            identity = "Choose local ZIP")
        Text("Read-only limits: up to 256 MiB ZIP input and 64 MiB expanded output. Larger or unsupported archives are not verified or extracted. The private temporary copy is discarded after each review or extraction.",
            style = MaterialTheme.typography.bodySmall)
        val shown = review
        val reviewedSource = source
        if (shown != null) LocalZipReviewResults(shown) { !busy && review === shown && source == reviewedSource }
        val verifiedReview = review
        val verifiedSource = source
        if (verifiedReview != null && verifiedSource != null &&
            verifiedReview.verification?.status == ZipPayloadStatus.VERIFIED_READ_ONLY) {
            verifiedReview.nestedFingerprint?.let { LocalNestedZipReviewPanel(verifiedSource, it) }
            LocalZipExtractionPanel(verifiedSource, verifiedReview)
        }
    }
}

@Composable
internal fun LocalZipReviewResults(review: LocalZipReview, isCurrent: () -> Boolean = { true }) {
    val clipboard = rememberInformationClipboard(review, sensitive = true, authorized = isCurrent)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SelectableInformation(clipboard) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(review.label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text("Copied for inspection: " + Units.bytes(review.stagedBytes))
                    val preflight = review.inventory
                    when {
                        review.failure != null -> Text("Not verified: " + review.failure,
                            color = MaterialTheme.colorScheme.error)
                        preflight == null -> Text("No ZIP result available.",
                            color = MaterialTheme.colorScheme.error)
                        preflight.status == ZipPreflightStatus.BLOCKED ->
                            Text("Unsafe or unsupported ZIP: " + preflight.reasons.joinToString("; "),
                                color = MaterialTheme.colorScheme.error)
                        review.verification?.status == ZipPayloadStatus.VERIFIED_READ_ONLY -> {
                            val outcome = requireNotNull(review.verification)
                            Text("Read-only integrity checks passed for " + outcome.verifiedFiles +
                                " files (" + Units.bytes(outcome.actualOutputBytes ?: 0L) +
                                " decompressed).", color = MaterialTheme.colorScheme.primary)
                        }
                        else -> Text("ZIP not verified: " +
                            (review.verification?.reason ?: "No streamed integrity result"),
                            color = MaterialTheme.colorScheme.error)
                    }
                    if (preflight != null && preflight.status != ZipPreflightStatus.BLOCKED) {
                        Text("Contents preview: " + preflight.fileCount + " files")
                        preflight.previewSourceNames.forEach { name ->
                            androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                ChunksGlyph(R.drawable.chunks_glyph_file, 20.dp, ChunksColors.TextSecondary)
                                Text(boldLeaf(name), style = MaterialTheme.typography.bodyMedium, maxLines = 2,
                                    overflow = TextOverflow.Ellipsis)
                            }
                        }
                        val hiddenPaths = preflight.names.size - preflight.previewSourceNames.size
                        if (hiddenPaths > 0) {
                            Text("And $hiddenPaths more entries…",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Text("A successful review does not authorize extraction, deletion, or changes to seeding. Archives stored on a remote rTorrent client are not accessible through this device-only picker.",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            ArchivePathCopy(review.inventory?.previewSourceNames.orEmpty(), "Copy reviewed member path…",
                "chunks.zip.copy-member", clipboard, isCurrent)
        }
    }
}

/** An inline picker keeps Android clipboard dispatch in the focused review window. */
@Composable
internal fun ArchivePathCopy(
    paths: List<String>, label: String, rowTag: String, clipboard: InformationClipboard, isCurrent: () -> Boolean
) {
    if (paths.isEmpty()) return
    var choosingPath by remember(clipboard) { mutableStateOf(false) }
    if (!choosingPath) {
        OutlinedButton(onClick = { if (isCurrent()) choosingPath = true },
            modifier = Modifier.heightIn(min = 48.dp)) { Text(label) }
    } else {
        PartBackHandler { choosingPath = false }
        Text("Choose a member path to copy.", style = MaterialTheme.typography.bodySmall)
        paths.forEachIndexed { index, path ->
            TextButton(onClick = { choosingPath = false; clipboard.copy(path) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("$rowTag.$index")) {
                Text(path, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        OutlinedButton(onClick = { choosingPath = false }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Cancel path selection")
        }
    }
}
