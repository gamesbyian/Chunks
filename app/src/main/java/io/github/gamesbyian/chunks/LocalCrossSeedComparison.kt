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

    fun compare(port: LocalDetailsPort, hash: String, source: Source, candidate: SharedTorrentDocument.Reviewed): Result {
        return try {
            if (!source.current(port.status(hash))) return Result.SOURCE_CHANGED
            val original = port.metainfo(hash) ?: return Result.SOURCE_UNAVAILABLE
            val preview = TorrentMetainfoReader.preview(original)
            if (preview.infoHashV1 != hash) return Result.SOURCE_UNAVAILABLE
            val observed = compareDefinitions(preview, original, candidate)
            if (source.current(port.status(hash))) observed else Result.SOURCE_CHANGED
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            Result.SOURCE_UNAVAILABLE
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
    var result by remember(infoHash) { mutableStateOf<LocalCrossSeedComparison.Result?>(null) }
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
                    return@withContext LocalCrossSeedComparison.Result.DOCUMENT_UNAVAILABLE
                }
                val port = engine() ?: return@withContext LocalCrossSeedComparison.Result.SOURCE_CHANGED
                LocalCrossSeedComparison.compare(port, infoHash, source, candidate)
            }
            working = false
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = {
            working = true
            result = null
            scope.launch {
                captured = withContext(Dispatchers.IO) { LocalCrossSeedComparison.capture(engine(), infoHash) }
                if (captured == null) {
                    result = LocalCrossSeedComparison.Result.SOURCE_UNAVAILABLE
                    working = false
                } else {
                    try {
                        picker.launch(arrayOf("application/x-bittorrent", "application/octet-stream"))
                    } catch (_: android.content.ActivityNotFoundException) {
                        captured = null
                        result = LocalCrossSeedComparison.Result.DOCUMENT_UNAVAILABLE
                        working = false
                    }
                }
            }
        }, enabled = !working, modifier = Modifier.heightIn(min = 48.dp)) { Text("Compare a .torrent for cross-seeding") }
        result?.let { observed ->
            Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(observed.message)
                Text("This comparison uses torrent definitions. Files on disk still need verification.",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
