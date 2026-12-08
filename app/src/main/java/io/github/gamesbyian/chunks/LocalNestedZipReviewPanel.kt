package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.Units
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

internal fun inspectNestedLocalZip(context: Context, uri: Uri, expectedSha256: String): LocalNestedZipReview.Report? =
    LocalZipDocumentInspector.stage(context, uri, LocalNestedZipReview.MAX_ROOT_BYTES).use { stage ->
        val view = stage.file ?: return@use null
        if (stage.sha256 != expectedSha256) return@use null
        LocalNestedZipReview.inspect(view, context.cacheDir)
    }

@Composable
internal fun LocalNestedZipReviewPanel(uri: Uri, expectedSha256: String) = key(uri, expectedSha256) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var active by remember { mutableStateOf<Job?>(null) }
    var result by remember { mutableStateOf<LocalNestedZipReview.Report?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    val action = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    OutlinedButton(
        onClick = {
            val pending = active
            if (pending != null) {
                pending.cancel()
                status = "Nested ZIP review cancelled."
            } else {
                status = "Checking nested ZIPs…"
                result = null
                active = scope.launch {
                    try {
                        val observed = runInterruptible(Dispatchers.IO) {
                            inspectNestedLocalZip(context, uri, expectedSha256)
                        }
                        result = observed
                        status = when {
                            observed == null -> "Choose and review the ZIP again to confirm its bytes."
                            observed.complete -> "Nested ZIP integrity review complete."
                            else -> "Nested ZIP integrity could only be checked in part."
                        }
                    } finally {
                        active = null
                    }
                }
            }
        },
        modifier = action
    ) { Text(if (active == null) "Inspect nested ZIPs" else "Cancel nested ZIP review") }
    status?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    result?.let { report ->
        val currentReview = { result === report && active == null }
        val clipboard = rememberInformationClipboard(report, sensitive = true, authorized = currentReview)
        SelectableInformation(clipboard) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Read-only review. Keep the original archive for seeding or later extraction.",
                    style = MaterialTheme.typography.bodySmall)
                report.levels.forEach { level ->
                    val name = if (level.path.isEmpty()) "Outer ZIP" else level.path.joinToString(" › ")
                    Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    level.memberCount?.let { Text("$it files") }
                    level.declaredBytes?.let { Text("Declared size " + Units.bytes(it)) }
                    level.streamedBytes?.let { Text("Verified expanded bytes " + Units.bytes(it)) }
                    level.problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
        }
        ArchivePathCopy(report.levels.mapNotNull { it.path.lastOrNull() }.distinct(), "Copy path in parent ZIP…",
            "chunks.nested-zip.copy-member", clipboard, currentReview)
    }
}
