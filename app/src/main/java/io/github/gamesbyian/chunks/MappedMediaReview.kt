package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import io.github.gamesbyian.chunks.media.ui.MediaTechnicalDetails
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun MappedMediaReview(file: MappingCheck.Found, owner: DetailCopyOwner, close: () -> Unit,
                               load: suspend (Boolean, () -> Boolean) -> MediaByteSource?) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val policy = remember { TransferPrivacyPolicyStore.revision }
    val foreground = remember { TransferPrivacyRuntime.lifecycleRevision }
    val scope = rememberCoroutineScope()
    var source by remember(file, owner.generation) { mutableStateOf<MediaByteSource?>(null) }
    var preview by remember(file, owner.generation) { mutableStateOf<String?>(null) }
    var picture by remember(file, owner.generation) { mutableStateOf<android.graphics.Bitmap?>(null) }
    var seeking by remember { mutableStateOf(false) }
    val admitted = remember(file, owner.generation) { java.util.concurrent.atomic.AtomicBoolean(true) }
    DisposableEffect(admitted) { onDispose { admitted.set(false) } }
    var reading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    fun allowed() = admitted.get() && lifecycle.currentState == Lifecycle.State.RESUMED && owner.current() &&
        policy == TransferPrivacyPolicyStore.revision && foreground == TransferPrivacyRuntime.lifecycleRevision
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) close() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    ReviewableAlertDialog(onDismissRequest = close, title = { Text(if (file.textEligible()) "Mapped text" else if (file.pictureEligible()) "Mapped picture" else "Mapped media") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(file.path)
            val checked = source
            // A picture is kept whole, because it can only be drawn whole.
            val large = (file.node.size ?: 0L) > RemotePathMapper.SNAPSHOT_BYTES && !file.pictureEligible()
            val byPiece = file.pieceRanges != null
            if (large && checked == null && (byPiece || file.ranges != null) && !reading && !failed && allowed()) {
                if (byPiece) Text("Read whole pieces on demand from this seekable folder, including shared bytes in adjacent files. " +
                    "Only bytes matching the torrent’s v1 piece hashes reach the preview. Up to 128 MiB is read with up to 8 MiB cached in memory. " +
                    "Your provider may download more. This does not verify the whole file.")
                else Text("For seekable folders, read only the blocks needed for media details and a preview frame. " +
                    "Each 256 KiB block is compared with the verified file. Chunks reads up to 128 MiB and keeps up to 1 MiB of blocks in memory. The provider may download more.")
                OutlinedButton(onClick = {
                    if (!reading && allowed()) {
                        reading = true
                        scope.launch {
                            val result = withContext(Dispatchers.IO) { load(true, ::allowed) }
                            if (allowed()) {
                                source = result
                                seeking = result != null
                                failed = result == null
                            }
                            reading = false
                        }
                    }
                }) { Text("Use verified ranges") }
            }
            when {
                !allowed() -> Text("Access changed. Reopen this review.")
                reading -> Text("Checking the mapped file…")
                failed && byPiece -> Text("Could not confirm the mapped file. Find it again before previewing.")
                checked == null && byPiece -> Unit
                failed -> Text("Could not confirm this file. Check every piece again before inspecting it.")
                checked == null -> {
                    if (large) Text("For a folder without seeking, read the whole file for header inspection. Only the first and last 4 MiB are retained. No frame preview.")
                    Text("Read ${file.node.size} bytes from this device’s mapped folder and compare them with the full piece check. The provider may download the file. Inspection data stays in memory for this review.")
                    OutlinedButton(onClick = {
                        if (!reading && allowed()) {
                            reading = true
                            scope.launch {
                                var drawn: android.graphics.Bitmap? = null
                                val (result, text) = withContext(Dispatchers.IO) {
                                    val snapshot = load(false, ::allowed)
                                    val plain = snapshot?.takeIf { file.textEligible() && it.size == file.node.size }
                                        ?.let { LocalFileInspection.inertText(it.read(0, it.size.toInt())) }
                                    if (file.pictureEligible() && snapshot != null && snapshot.size == file.node.size)
                                        drawn = PicturePreview.decode(snapshot.read(0, snapshot.size.toInt()))
                                    snapshot to plain
                                }
                                if (allowed()) {
                                    preview = text
                                    picture = drawn
                                    source = result
                                    failed = result == null
                                }
                                reading = false
                            }
                        }
                    }) { Text("Read and compare file") }
                }
                file.textEligible() -> {
                    val text = preview.orEmpty()
                    Text("Verified snapshot · UTF-8 preview. Unsupported characters and hidden controls appear as �.")
                    val access = DetailCopyOwner(owner.generation to file, current = ::allowed)
                    SelectableDetailText(access, text) { Text(text) }
                    CopyDetailValue(access, "Copy text preview", text)
                }
                file.pictureEligible() -> {
                    Text("Matches the checked payload. Drawn on this device from that copy.")
                    PicturePreviewImage(picture, file.path)
                }
                else -> {
                    Text(if (byPiece) "Checking requested pieces only. A changed piece or an unavailable seek may prevent inspection."
                        else if (seeking) "Verified ranges enabled. If seeking fails, close this review and choose Read and compare file."
                        else "Matches the checked payload. Inspection uses this snapshot.")
                    MediaTechnicalDetails(file.node.name, { checked }, copyOwner = owner,
                        readAllowed = ::allowed, relativePathForNaming = file.path, allowFramePreview = !large || seeking)
                }
            }
        }
    }, confirmButton = { OutlinedButton(onClick = close) { Text("Close") } })
}
