package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.model.fileLabelLeaf
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Local, title-free counts for settings (TRANSFER-ARTWORK "diagnostic counts ... without telemetry
 * or content titles"). Never uploaded; contains no names, IDs or paths.
 */
data class MediaDiagnostics(
    val byState: Map<MediaAssignmentState, Int>,
    val byProvider: Map<String, Int>,
    val userImages: Int,
    val corrections: Int
) {
    fun summary(providerName: (String) -> String = { it }): String {
        val states = listOf(MediaAssignmentState.AUTOMATIC, MediaAssignmentState.CHOSEN_BY_USER, MediaAssignmentState.SUGGESTED,
            MediaAssignmentState.COULDNT_IDENTIFY, MediaAssignmentState.CATEGORY_ART_BY_USER)
            .mapNotNull { s -> byState[s]?.takeIf { it > 0 }?.let { "${s.label.lowercase(Locale.ROOT)} $it" } }
        val providers = byProvider.entries.sortedByDescending { it.value }.joinToString(", ") { "${providerName(it.key)} ${it.value}" }
        if (states.isEmpty() && userImages == 0) return tr("media.media_diagnostics.no_transfers_identified_yet",
            "No transfers identified yet")
        return listOfNotNull(
            states.joinToString(" · ").replaceFirstChar { it.titlecase(Locale.ROOT) }.ifEmpty { null },
            providers.takeIf { it.isNotEmpty() }?.let { tr("media.media_diagnostics.matches_by_source", "Matches by source: {value}", it) },
            listOfNotNull(userImages.takeIf { it > 0 }?.let { tr("media.media_diagnostics.your_images", "Your images: {value}", it) },
                corrections.takeIf { it > 0 }?.let { tr("media.media_diagnostics.corrections", "Corrections: {value}", it) }).joinToString(" · ").ifEmpty { null }
        ).joinToString("\n")
    }

    companion object {
        fun of(assignments: Collection<TransferMediaAssignment>) = MediaDiagnostics(
            byState = assignments.groupingBy { it.state }.eachCount(),
            byProvider = assignments.mapNotNull { it.displayMatch?.ref?.provider }.groupingBy { it }.eachCount(),
            userImages = assignments.count { it.userArtwork != null },
            // A user choice made where an automatic answer or suggestions existed counts as a correction.
            corrections = assignments.count { it.state == MediaAssignmentState.CHOSEN_BY_USER &&
                (it.suggestions.isNotEmpty() || it.lastStatus == MediaLookupStatus.MATCHED) })
    }
}

/**
 * Finds a conventional cover image already inside a transfer's own file list (folder.jpg, cover.jpg…).
 * Selection only: reading it is the host's job, from completed local files it is already permitted
 * to read — never a remote payload read. Using it is an explicit user action.
 */
object LocalCoverFinder {
    private val names = listOf("cover", "folder", "front", "poster", "albumartsmall", "albumart", "thumb")
    private val exts = setOf("jpg", "jpeg", "png", "webp")

    private val nonLetters = Regex("[^a-z]")

    fun pick(files: List<MediaFileHint>): MediaFileHint? {
        var best: MediaFileHint? = null
        var bestDepth = Int.MAX_VALUE
        var bestRank = Int.MAX_VALUE
        for (file in files) {
            val size = file.sizeBytes
            if (size != null && size !in 4_096L..6L * 1024 * 1024) continue
            val leaf = file.path.fileLabelLeaf()
            if (leaf.substringAfterLast('.', "").lowercase(Locale.ROOT) !in exts) continue
            val depth = file.path.count { it == '/' || it == '\\' }
            if (depth > 2 || depth > bestDepth) continue
            val stem = leaf.substringBeforeLast('.').lowercase(Locale.ROOT).replace(nonLetters, "")
            val rank = names.indexOfFirst { stem.startsWith(it) }
            if (rank < 0) continue
            val previous = best
            if (depth == bestDepth && previous != null &&
                (rank > bestRank || rank == bestRank && file.path >= previous.path)) continue
            best = file
            bestDepth = depth
            bestRank = rank
        }
        return best
    }
}
