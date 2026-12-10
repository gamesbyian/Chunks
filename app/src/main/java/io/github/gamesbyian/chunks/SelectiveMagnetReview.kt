package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.MetainfoReview
import io.github.gamesbyian.chunks.model.SelectiveMagnet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val FILES_PER_PAGE = 12

@Composable
internal fun SelectiveMagnetReview(review: MetainfoReview.Reviewed, owner: DetailCopyOwner,
                                   read: suspend () -> ByteArray?, current: () -> Boolean) {
    val files = remember(review) { SelectiveMagnet.files(review.preview) }
    if (files.isEmpty()) return
    var open by remember(review, owner.generation) { mutableStateOf(false) }
    var page by remember(review, owner.generation) { mutableIntStateOf(0) }
    var selection by remember(review, owner.generation) { mutableStateOf(emptySet<Int>()) }
    var checking by remember(review, owner.generation) { mutableStateOf(false) }
    var status by remember(review, owner.generation) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    val clipboard = rememberInformationClipboard(review to owner.generation, sensitive = true) { open && owner.current() && current() }
    OutlinedButton(onClick = {
        if (!current() || !owner.current()) return@OutlinedButton
        open = !open
        if (!open) {
            selection = emptySet()
            page = 0
            status = null
        }
    }, enabled = !checking, modifier = target) { Text(if (open) "Close file selection" else "Review a selected-files magnet") }
    if (!open) return
    Text("Choose the files to request. A receiving app can ignore the selection. This link contains no trackers or Web Seeds.",
        style = MaterialTheme.typography.bodySmall)
    val firstFile = page * FILES_PER_PAGE
    val pageEnd = minOf(files.size, firstFile + FILES_PER_PAGE)
    files.subList(firstFile, pageEnd).forEach { file ->
        FilterChip(selected = file.index in selection, enabled = !checking,
            onClick = {
                selection = if (file.index in selection) selection - file.index else selection + file.index
                status = null
            }, label = { Text(file.path) }, modifier = target)
    }
    if (page > 0) OutlinedButton(onClick = { page-- }, enabled = !checking, modifier = target) { Text("Previous files") }
    if (pageEnd < files.size) OutlinedButton(onClick = { page++ }, enabled = !checking, modifier = target) { Text("Next files") }
    val checked = selection
    val link = remember(review, checked) { SelectiveMagnet.prepare(review.preview, checked) }
    Text("${checked.size} of ${files.size} files selected", style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = {
        if (link == null || !current() || !owner.current() || checking || selection != checked) return@OutlinedButton
        checking = true
        status = null
        scope.launch {
            try {
                val observed = withContext(Dispatchers.IO) { MetainfoReview.of(read(), review.preview.infoHashV1) }
                status = when {
                    !current() || !owner.current() || selection != checked -> null
                    observed !is MetainfoReview.Reviewed || observed.completeDefinitionSha256 != review.completeDefinitionSha256 ->
                        "Read the torrent definition again before copying the selection."
                    clipboard.copy(link) -> "Copied the selected-files magnet."
                    else -> "The selected-files magnet could not be copied."
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                status = "The torrent definition could not be verified again."
            } finally {
                checking = false
            }
        }
    }, enabled = link != null && !checking, modifier = target) { Text("Copy selected-files magnet") }
    status?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}
