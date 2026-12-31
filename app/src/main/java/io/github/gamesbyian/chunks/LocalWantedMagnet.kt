package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalVerifiedInfohashes
import io.github.gamesbyian.chunks.model.TorrentIdentityHandoff
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Keep only public topics and file indices. Native indices include gaps for hidden pad files. */
internal data class LocalWantedMagnet private constructor(val link: String, val wanted: Int, val total: Int) {
    override fun toString() = "Reviewed file selection"

    fun qrModules() = if (link.length > 1024) null else
        com.google.zxing.qrcode.QRCodeWriter().encode(link, com.google.zxing.BarcodeFormat.QR_CODE, 0, 0)

    companion object {
        fun read(engine: LocalTorrentEngine, reviewed: LocalVerifiedInfohashes): LocalWantedMagnet? = synchronized(engine) {
            val hash = reviewed.identity.legacyLocator()
            if (reviewed.nativeRegistration.isBlank() || engine.readVerifiedInfohashes(hash) != reviewed ||
                engine.discovery(hash)?.privateTorrent != false) return null
            val inventory = engine.readVerifiedFileInventory(hash) ?: return null
            val row = inventory.status
            if (row.identityUnresolved || row.nativeReviewToken != reviewed.nativeRegistration ||
                row.verifiedV2Identity != reviewed.identity.takeIf { it.v2 != null }) return null
            val files = inventory.files
            if (files.size < 2 || files.any { it.index !in 0..9999 || it.wanted != (it.priority > 0) } ||
                files.zipWithNext().any { (a, b) -> a.index >= b.index }) return null
            val indices = files.filter { it.wanted }.map { it.index }
            if (indices.isEmpty() || indices.size == files.size) return null
            val ranges = mutableListOf<String>()
            var i = 0
            while (i < indices.size) {
                val first = indices[i]
                while (i < indices.lastIndex && indices[i + 1] == indices[i] + 1) i++
                ranges += if (indices[i] == first) "$first" else "$first-${indices[i]}"
                if (ranges.size > 256) return null
                i++
            }
            val link = TorrentIdentityHandoff.topics(reviewed.identity) + "&so=" + ranges.joinToString(",")
            if (link.length > 8192 || engine.readVerifiedInfohashes(hash) != reviewed)
                return null
            LocalWantedMagnet(link, indices.size, files.size)
        }
    }
}

@Composable
internal fun LocalWantedMagnetReview(reviewed: LocalVerifiedInfohashes, provider: () -> LocalDetailsPort?, current: () -> Boolean) {
    val scope = rememberCoroutineScope()
    val allowed by rememberUpdatedState(current)
    var busy by remember(reviewed) { mutableStateOf(false) }
    var preview by remember(reviewed) { mutableStateOf<LocalWantedMagnet?>(null) }
    var message by remember(reviewed) { mutableStateOf<String?>(null) }
    val touch = Modifier.heightIn(min = 48.dp)
    val clipboard = rememberInformationClipboard(reviewed to preview, sensitive = true) { allowed() && preview != null }
    var code by remember(reviewed) { mutableStateOf<com.google.zxing.common.BitMatrix?>(null) }
    var session by remember(reviewed) { mutableStateOf<Any?>(null) }
    androidx.lifecycle.compose.LifecycleResumeEffect(reviewed) {
        session = Any()
        onPauseOrDispose { session = null; code = null }
    }
    fun check(copy: LocalWantedMagnet?, showQr: Boolean = false) {
        if (busy || !allowed()) return
        val started = session
        code = null
        busy = true
        message = null
        scope.launch {
            try {
                val fresh = withContext(Dispatchers.IO) { provider()?.wantedMagnet(reviewed) }
                val matrix = if (showQr && fresh != null && fresh == copy)
                    withContext(Dispatchers.Default) { fresh.qrModules() } else null
                if (allowed()) {
                    if (copy != null && copy == fresh && preview === copy) {
                        if (!showQr) clipboard.copy(copy.link)
                        else if (started != null && session === started) code = matrix
                    }
                    else {
                        preview = fresh
                        message = when {
                            fresh == null -> tr("local_wanted_magnet.choose_a_subset_of_files_in_a",
                                "Choose a subset of files in a public transfer. Up to 256 ranges can be shared.")
                            copy != null -> tr("local_wanted_magnet.file_selection_changed_review_it_again_before",
                                "File selection changed. Review it again before sharing.")
                            else -> null
                        }
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                preview = null
                message = tr("local_wanted_magnet.could_not_confirm_the_file_selection", "Could not confirm the file selection.")
            } finally { busy = false }
        }
    }
    OutlinedButton({ check(null) }, touch, enabled = !busy) { Text(tr("local_wanted_magnet.review_magnet_for_wanted_files",
        "Review magnet for wanted files")) }
    message?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    preview?.let { shown ->
        Text(tr("local_wanted_magnet.wanted_files_of_file_numbers_start_at",
            "Wanted files · {wanted} of {total}. File numbers start at zero and include padding positions.",
            shown.wanted, shown.total))
        Text(tr("local_wanted_magnet.bep_53_selection", "BEP 53 selection · {substringAfter}", shown.link.substringAfter("&so=")))
        Text(tr("local_wanted_magnet.this_link_contains_no_names_or_trackers",
            "This link contains no names or trackers. Anyone with it can discover the entire torrent. Some clients ignore file " +
            "selections."))
        OutlinedButton({ check(shown) }, touch, enabled = !busy) { Text(tr("local_wanted_magnet.copy_selective_magnet",
            "Copy selective magnet")) }
        if (shown.link.length <= 1024) {
            OutlinedButton({
                if (code != null) code = null else check(shown, showQr = true)
            }, touch, enabled = !busy && session != null) {
                Text(if (code == null) tr("local_wanted_magnet.show_selective_magnet_qr_code", "Show selective magnet QR code") else tr("local_wanted_magnet.hide_selective_magnet_qr_code",
                    "Hide selective magnet QR code"))
            }
            if (allowed()) code?.let { io.github.gamesbyian.chunks.create.ShareCode(it, tr("local_wanted_magnet.selective_magnet_qr_code",
                "Selective magnet QR code")) }
        } else Text(tr("local_wanted_magnet.this_selection_is_too_long_for_a", "This selection is too long for a QR code."))
    }
}
