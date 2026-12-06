package io.github.gamesbyian.chunks

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Offline definition evidence for one exact Local registration. No disk-payload assertion is made. */
internal object LocalCrossSeedComparison {
    class Source private constructor(private val hash: String, private val generation: String, private val place: String) {
        fun current(status: LocalTransferStatus?): Boolean = status != null && status.infoHash == hash &&
            status.nativeReviewToken == generation && status.savePath == place && status.metadataKnown

        companion object {
            fun capture(hash: String, status: LocalTransferStatus?): Source? = status
                ?.takeIf { it.infoHash == hash && it.metadataKnown && it.nativeReviewToken.isNotEmpty() }
                ?.let { Source(hash, it.nativeReviewToken, it.savePath) }
        }
    }

    enum class Result(val message: String) {
        SAME_TORRENT("Already the same torrent. This definition identifies the selected transfer."),
        MATCHING_LAYOUT("Needs verification. The definitions agree on v1 piece hashes and file paths."),
        MAPPING_NEEDED("Needs verification. The v1 piece hashes agree, and the file mapping differs."),
        DIFFERENT_PIECE_LENGTH("Needs verification. The definitions use different v1 piece lengths."),
        DIFFERENT_PAYLOAD("The definitions disagree on payload size or v1 piece hashes."),
        SOURCE_UNAVAILABLE("The selected transfer's v1 definition could not be read. Review its metadata and try again."),
        DOCUMENT_UNAVAILABLE("The selected document could not be read as a supported v1 torrent."),
        SOURCE_CHANGED("The selected transfer changed. Choose the definition again to compare the current transfer.")
    }

    fun capture(port: LocalDetailsPort?, hash: String): Source? = try {
        Source.capture(hash, port?.status(hash))
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    // Definition paths can be private. These evidence objects are deliberately not loggable.
    data class LayoutRow(val path: String, val offset: Long, val length: Long, val padding: Boolean) {
        override fun toString() = "LayoutRow(private)"
    }

    data class LayoutSummary(val totalBytes: Long, val pieceLength: Long, val privateTorrent: Boolean,
                             val fileCount: Int, val rows: List<LayoutRow>) {
        override fun toString() = "LayoutSummary(private)"
    }

    data class Report(val result: Result, val selected: LayoutSummary? = null, val imported: LayoutSummary? = null) {
        override fun toString() = "CrossSeedReport(${result.name})"
    }

    private const val MAX_PREVIEW_ROWS = 8

    internal fun layoutSummary(preview: TorrentMetainfoPreview): LayoutSummary {
        val files = layout(preview)
        var offset = 0L
        val rows = files.take(MAX_PREVIEW_ROWS).map { file ->
            LayoutRow(file.path, offset, file.sizeBytes, file.padding).also { offset += file.sizeBytes }
        }
        return LayoutSummary(preview.sizeBytes, preview.pieceLength, preview.isPrivate, files.size, rows)
    }

    fun compare(port: LocalDetailsPort, hash: String, source: Source, candidate: SharedTorrentDocument.Reviewed): Result =
        compareReport(port, hash, source, candidate).result

    fun compareReport(port: LocalDetailsPort, hash: String, source: Source,
                      candidate: SharedTorrentDocument.Reviewed): Report {
        return try {
            if (!source.current(port.status(hash))) return Report(Result.SOURCE_CHANGED)
            val original = port.metainfo(hash) ?: return Report(Result.SOURCE_UNAVAILABLE)
            val preview = TorrentMetainfoReader.preview(original)
            if (preview.infoHashV1 != hash) return Report(Result.SOURCE_UNAVAILABLE)
            val observed = compareDefinitions(preview, original, candidate)
            val report = Report(observed, layoutSummary(preview), layoutSummary(candidate.preview))
            if (source.current(port.status(hash))) report else Report(Result.SOURCE_CHANGED)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            Report(Result.SOURCE_UNAVAILABLE)
        }
    }

    private fun compareDefinitions(base: TorrentMetainfoPreview, definition: ByteArray,
                                   candidate: SharedTorrentDocument.Reviewed): Result {
        val imported = candidate.preview
        return when {
            base.infoHashV1 == imported.infoHashV1 -> Result.SAME_TORRENT
            base.sizeBytes != imported.sizeBytes -> Result.DIFFERENT_PAYLOAD
            base.pieceLength != imported.pieceLength -> Result.DIFFERENT_PIECE_LENGTH
            !TorrentMetainfoReader.v1PieceHashes(definition).contentEquals(TorrentMetainfoReader.v1PieceHashes(candidate.bytes)) ->
                Result.DIFFERENT_PAYLOAD
            layout(base) == layout(imported) -> Result.MATCHING_LAYOUT
            else -> Result.MAPPING_NEEDED
        }
    }

    private fun layout(preview: TorrentMetainfoPreview): List<TorrentMetainfoFile> = preview.files.ifEmpty {
        listOf(TorrentMetainfoFile(preview.name, preview.sizeBytes, padding = false))
    }
}

@Composable
internal fun LocalCrossSeedDefinitionPicker(infoHash: String, engine: () -> LocalDetailsPort?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var captured by remember(infoHash) { mutableStateOf<LocalCrossSeedComparison.Source?>(null) }
    var working by remember(infoHash) { mutableStateOf(false) }
    var result by remember(infoHash) { mutableStateOf<LocalCrossSeedComparison.Report?>(null) }
    var showLayouts by remember(infoHash) { mutableStateOf(false) }
    val contract = remember {
        object : ActivityResultContracts.OpenDocument() {
            override fun createIntent(context: Context, input: Array<String>): Intent =
                super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        }
    }
    val picker = rememberLauncherForActivityResult(contract) { document: Uri? ->
        val source = captured
        captured = null
        if (source == null || document == null) {
            working = false
        } else scope.launch {
            result = withContext(Dispatchers.IO) {
                val candidate = try {
                    SharedTorrentDocument.read(context.contentResolver, document)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    return@withContext LocalCrossSeedComparison.Report(LocalCrossSeedComparison.Result.DOCUMENT_UNAVAILABLE)
                }
                val port = engine() ?: return@withContext LocalCrossSeedComparison.Report(LocalCrossSeedComparison.Result.SOURCE_CHANGED)
                LocalCrossSeedComparison.compareReport(port, infoHash, source, candidate)
            }
            working = false
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = {
            working = true
            result = null
            showLayouts = false
            scope.launch {
                captured = withContext(Dispatchers.IO) { LocalCrossSeedComparison.capture(engine(), infoHash) }
                if (captured == null) {
                    result = LocalCrossSeedComparison.Report(LocalCrossSeedComparison.Result.SOURCE_UNAVAILABLE)
                    working = false
                } else {
                    try {
                        picker.launch(arrayOf("*/*"))
                    } catch (_: android.content.ActivityNotFoundException) {
                        captured = null
                        result = LocalCrossSeedComparison.Report(LocalCrossSeedComparison.Result.DOCUMENT_UNAVAILABLE)
                        working = false
                    }
                }
            }
        }, enabled = !working, modifier = Modifier.heightIn(min = 48.dp)) { Text("Compare a .torrent for cross-seeding") }
        result?.let { observed ->
            Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(observed.result.message)
                Text("This comparison uses torrent definitions. Files on disk still need verification.",
                    style = MaterialTheme.typography.bodySmall)
            }
            val selected = observed.selected
            val imported = observed.imported
            if (selected != null && imported != null) {
                if (selected.privateTorrent != imported.privateTorrent) {
                    Text("The definitions differ in tracker privacy. No tracker was contacted.",
                        style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(onClick = { showLayouts = !showLayouts },
                    modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (showLayouts) "Hide definition layouts" else "Review definition layouts")
                }
                if (showLayouts) {
                    Text("Declared file order and byte offsets only. These are not verified backing paths or an approved file mapping.",
                        style = MaterialTheme.typography.bodySmall)
                    CrossSeedLayoutSummary("Selected definition", selected)
                    CrossSeedLayoutSummary("Imported definition", imported)
                }
            }
        }
    }
}

@Composable
private fun CrossSeedLayoutSummary(label: String, summary: LocalCrossSeedComparison.LayoutSummary) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        Text("${summary.fileCount} declared entries · ${summary.totalBytes} bytes · piece length ${summary.pieceLength} bytes",
            style = MaterialTheme.typography.bodySmall)
        Text(if (summary.privateTorrent) "Private torrent" else "Public torrent",
            style = MaterialTheme.typography.bodySmall)
        for (row in summary.rows) {
            Text(row.path, style = MaterialTheme.typography.bodyMedium)
            Text("Offset ${row.offset} bytes · length ${row.length} bytes" + if (row.padding) " · padding" else "",
                style = MaterialTheme.typography.bodySmall)
        }
        if (summary.rows.size < summary.fileCount) {
            Text("First ${summary.rows.size} of ${summary.fileCount} declared entries; remaining entries are not shown.",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}
