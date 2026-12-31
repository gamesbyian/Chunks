package io.github.gamesbyian.chunks

import android.graphics.Bitmap

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import io.github.gamesbyian.chunks.media.ui.MediaTechnicalDetails
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

private sealed interface MappedMediaResult {
    data object ReadyToRead : MappedMediaResult
    data class Reading(val seek: Boolean) : MappedMediaResult
    data object Refused : MappedMediaResult
    data class TextPreview(val value: String) : MappedMediaResult
    data class Picture(val bitmap: Bitmap?) : MappedMediaResult
    data class Technical(val source: MediaByteSource, val seek: Boolean) : MappedMediaResult
}

@Composable
internal fun MappedMediaReview(file: MappingCheck.Found, owner: DetailCopyOwner, close: () -> Unit,
                               load: suspend (Boolean, () -> Boolean) -> MediaByteSource?) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val policy = remember { TransferPrivacyPolicyStore.revision }
    val foreground = remember { TransferPrivacyRuntime.lifecycleRevision }
    val current by rememberUpdatedState(owner.current)
    var result by remember(file, owner.generation) { mutableStateOf<MappedMediaResult>(MappedMediaResult.ReadyToRead) }
    val admitted = remember(file, owner.generation) { java.util.concurrent.atomic.AtomicBoolean(true) }
    val textFile = file.textEligible()
    val pictureFile = file.pictureEligible()
    val large = (file.node.size ?: 0L) > RemotePathMapper.SNAPSHOT_BYTES && !pictureFile
    val byPiece = file.pieceRanges != null
    DisposableEffect(admitted) { onDispose { admitted.set(false) } }
    fun allowed() = admitted.get() && lifecycle.currentState == Lifecycle.State.RESUMED && current() &&
        policy == TransferPrivacyPolicyStore.revision && foreground == TransferPrivacyRuntime.lifecycleRevision
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { close() }

    fun request(seek: Boolean) {
        if (result == MappedMediaResult.ReadyToRead && allowed()) result = MappedMediaResult.Reading(seek)
    }

    val reading = result as? MappedMediaResult.Reading
    if (reading != null) LaunchedEffect(admitted, reading) {
        val task = currentCoroutineContext()
        fun accepting() = task.isActive && allowed()
        val observed = try {
            withContext(Dispatchers.IO) {
                val snapshot = load(reading.seek, ::allowed)
                if (snapshot == null || !accepting()) return@withContext MappedMediaResult.Refused
                when {
                    textFile || pictureFile -> {
                        if (snapshot.size != file.node.size || snapshot.size !in 1..PicturePreview.MAX_BYTES.toLong())
                            return@withContext MappedMediaResult.Refused
                        val bytes = snapshot.read(0, snapshot.size.toInt())
                        if (textFile) MappedMediaResult.TextPreview(LocalFileInspection.inertText(bytes))
                        else MappedMediaResult.Picture(PicturePreview.decode(bytes))
                    }
                    else -> MappedMediaResult.Technical(snapshot, reading.seek)
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            MappedMediaResult.Refused
        }
        if (accepting()) result = observed
    }
    ReviewableAlertDialog(onDismissRequest = close, title = {
        Text(if (textFile) tr("mapped_media_review.mapped_text", "Mapped text") else if (pictureFile) tr("mapped_media_review.mapped_picture", "Mapped picture") else tr("mapped_media_review.mapped_media", "Mapped media"))
    }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(file.path)
            if (large && result == MappedMediaResult.ReadyToRead && (byPiece || file.ranges != null) && allowed()) {
                if (byPiece) Text(tr("mapped_media_review.read_whole_pieces_on_demand_from_this",
                    "Read whole pieces on demand from this seekable folder, including shared bytes in adjacent files. Only bytes " +
                    "matching the torrent’s piece hashes reach the preview. Up to 128 MiB is read with up to 8 MiB cached in memory. " +
                    "Your provider may download more. This does not verify the whole file."))
                else Text(tr("mapped_media_review.for_seekable_folders_read_only_the_blocks",
                    "For seekable folders, read only the blocks needed for media details and a preview frame. Each 256 KiB block is " +
                    "compared with the verified file. Chunks reads up to 128 MiB and keeps up to 1 MiB of blocks in memory. The " +
                    "provider may download more."))
                OutlinedButton(onClick = { request(seek = true) }) { Text(tr("mapped_media_review.use_verified_ranges",
                    "Use verified ranges")) }
            }
            if (!allowed()) Text(tr("mapped_media_review.access_changed_reopen_this_review", "Access changed. Reopen this review.")) else when (val observed = result) {
                is MappedMediaResult.Reading -> Text(tr("mapped_media_review.checking_the_mapped_file", "Checking the mapped file…"))
                MappedMediaResult.Refused -> Text(if (byPiece)
                    tr("mapped_media_review.could_not_confirm_the_mapped_file_find",
                        "Could not confirm the mapped file. Find it again before previewing.")
                    else tr("mapped_media_review.could_not_confirm_this_file_check_every",
                        "Could not confirm this file. Check every piece again before inspecting it."))
                MappedMediaResult.ReadyToRead -> if (!byPiece) {
                    if (large) Text(tr("mapped_media_review.for_a_folder_without_seeking_read_the",
                        "For a folder without seeking, read the whole file for header inspection. Only the first and last 4 MiB are " +
                        "retained. No frame preview."))
                    Text(tr("mapped_media_review.read_bytes_from_this_devices_mapped_folder",
                        "Read {nodeCount} bytes from this device’s mapped folder and compare them with the full piece check. The " +
                        "provider may download the file. Inspection data stays in memory for this review.",
                        file.node.size))
                    OutlinedButton(onClick = { request(seek = false) }) { Text(tr("mapped_media_review.read_and_compare_file",
                        "Read and compare file")) }
                }
                is MappedMediaResult.TextPreview -> {
                    Text(tr("mapped_media_review.verified_snapshot_utf_8_preview_unsupported_characters",
                        "Verified snapshot · UTF-8 preview. Unsupported characters and hidden controls appear as �."))
                    val access = DetailCopyOwner(owner.generation to file, current = ::allowed)
                    SelectableDetailText(access, observed.value) { Text(observed.value) }
                    CopyDetailValue(access, tr("common.copy_text_preview", "Copy text preview"), observed.value)
                }
                is MappedMediaResult.Picture -> {
                    Text(tr("mapped_media_review.matches_the_checked_payload_drawn_on_this",
                        "Matches the checked payload. Drawn on this device from that copy."))
                    PicturePreviewImage(observed.bitmap, file.path)
                }
                is MappedMediaResult.Technical -> {
                    Text(if (byPiece) tr("mapped_media_review.checking_requested_pieces_only_a_changed_piece",
                        "Checking requested pieces only. A changed piece or an unavailable seek may prevent inspection.")
                        else if (observed.seek) tr("mapped_media_review.verified_ranges_enabled_if_seeking_fails_close",
                            "Verified ranges enabled. If seeking fails, close this review and choose Read and compare file.")
                        else tr("mapped_media_review.matches_the_checked_payload_inspection_uses_this",
                            "Matches the checked payload. Inspection uses this snapshot."))
                    MediaTechnicalDetails(file.node.name, { observed.source }, copyOwner = owner,
                        readAllowed = ::allowed, relativePathForNaming = file.path, allowFramePreview = !large || observed.seek)
                }
            }
        }
    }, confirmButton = { OutlinedButton(onClick = close) { Text(tr("common.close", "Close")) } })
}
