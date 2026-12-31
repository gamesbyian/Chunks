package io.github.gamesbyian.chunks.engine

import java.io.File
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Universal Add's view of foreign partial files (FOREIGN-PARTIAL-TORRENT-RECOVERY P1).
 *
 * [offer] is read-only: it reports which declared files have exactly one regular
 * `<declared><client suffix>` sibling that the person may choose to reuse. [adoptReviewed]
 * runs only after that explicit choice, on the IO lane, immediately before native Add. It
 * re-scans the live folder and renames only the reviewed candidates that are still byte-size
 * identical, never replacing anything. A rename is not progress: the native checked Add
 * verifies every piece, and [undo] restores the original names if Add is refused.
 */
internal object ForeignPartialAddPlan {
    data class Offer(
        /** Canonical folder the review scanned; adoption refuses any other folder. */
        val folder: String,
        val reusable: List<ForeignPartialLayoutScanner.Candidate>,
        /** Declared files with several plausible client copies: left untouched. */
        val ambiguousFiles: Int,
        /** aria2 control or BitComet fragment state: recognised, never trusted or removed. */
        val untouchedAuxiliary: Int,
        val truncated: Boolean,
        /** Partial copies sharing their data with another file name (hard links), or unknown: never adopted. */
        val linkedFiles: Int = 0,
        val registration: LocalFolderOwner? = null,
        val restriction: String? = null,
        val definition: TorrentIdentity? = null,
        val suffix: String? = null,
        /** libtorrent's `.<hash>.parts` for this torrent: loose pieces next to files that were skipped. Never imported. */
        val partFile: Boolean = false
    ) {
        val reusableBytes: Long get() = reusable.sumOf { it.sizeBytes }
        val clients: List<ForeignPartialLayoutScanner.Kind> get() = reusable.map { it.kind }.distinct()
        val hasAnything: Boolean get() =
            reusable.isNotEmpty() || ambiguousFiles > 0 || untouchedAuxiliary > 0 || linkedFiles > 0 || partFile
    }

    sealed interface Adoption {
        data object NotRequested : Adoption
        data class Renamed(val receipt: ForeignPartialRebind.Receipt) : Adoption
        data class Refused(val problem: String) : Adoption
    }

    /** Null when nothing recognisable is present or the layout cannot be inspected safely. */
    fun offer(torrentBytes: ByteArray, folder: File, suffix: String? = null): Offer? {
        val identity = try { TorrentMetainfoReader.reviewLocalFile(torrentBytes).identity }
            catch (_: Exception) { return null }
        return readNativePayload(torrentBytes) { it.nativePayloadPaths() }?.let {
            val parts = hasPartFile(identity, folder)
            (offerForPaths(it, folder, suffix) ?: if (!parts) null else canonical(folder)?.let { root ->
                Offer(root, emptyList(), ambiguousFiles = 0, untouchedAuxiliary = 0, truncated = false, suffix = suffix) })
                ?.copy(definition = identity, partFile = parts)
        }
    }

    /** qBittorrent, Deluge and other libtorrent apps keep it at the top of the download folder under a 40-digit hash. */
    private fun hasPartFile(identity: TorrentIdentity, folder: File) =
        listOfNotNull(identity.v1, identity.v2?.take(40)).any {
            java.nio.file.Files.isRegularFile(File(folder, ".$it.parts").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
        }

    /** Same as [offer] for an existing job whose declared paths come from native metadata. */
    fun offerForPaths(declaredPaths: List<String>, folder: File, suffix: String? = null): Offer? {
        if (!folder.isDirectory || declaredPaths.isEmpty()) return null
        val found = ForeignPartialLayoutScanner.scan(folder, declaredPaths, suffix)
            as? ForeignPartialLayoutScanner.Result.Found ?: return null
        return offerFromScan(folder, suffix, found)
    }

    private fun offerFromScan(folder: File, suffix: String?, found: ForeignPartialLayoutScanner.Result.Found): Offer? {
        val unambiguous = found.candidates.filter { it.kind.importable && it.declaredPath !in found.ambiguous }
        val reusable = unambiguous.filterNot { it.sharedOrUnknownLinks }
        val offer = Offer(
            folder = canonical(folder) ?: return null,
            reusable = reusable, suffix = suffix,
            ambiguousFiles = found.ambiguous.size,
            untouchedAuxiliary = found.candidates.count { !it.kind.importable },
            truncated = found.truncated,
            linkedFiles = unambiguous.count { it.sharedOrUnknownLinks })
        return offer.takeIf { it.hasAnything }
    }

    fun adoptReviewed(torrentBytes: ByteArray, folder: File, reviewed: Offer?): Adoption {
        if (reviewed == null || reviewed.reusable.isEmpty()) return Adoption.NotRequested
        val identity = try { TorrentMetainfoReader.reviewLocalFile(torrentBytes).identity }
            catch (_: Exception) { null }
        if (identity == null || identity != reviewed.definition || reviewed.registration != null)
            return Adoption.Refused(tr("engine.foreign_partial_add_plan.the_reviewed_torrent_definition_changed",
                "The reviewed torrent definition changed"))
        val paths = readNativePayload(torrentBytes) { it.nativePayloadPaths() }
            ?: return Adoption.Refused(tr("engine.foreign_partial_add_plan.torrent_file_paths_could_not_be_inspected",
                "Torrent file paths could not be inspected"))
        return adoptReviewedPaths(paths, folder, reviewed)
    }

    fun adoptReviewedPaths(declaredPaths: List<String>, folder: File, reviewed: Offer?,
                           cancelled: () -> Boolean = { false }): Adoption {
        if (reviewed == null || reviewed.reusable.isEmpty()) return Adoption.NotRequested
        reviewed.restriction?.let { return Adoption.Refused(it) }
        val declared = declaredPaths.mapTo(HashSet(), LocalPayloadCollisionSurvey::aliasKey)
        if (reviewed.reusable.any { LocalPayloadCollisionSurvey.aliasKey(it.relativeCandidatePath) in declared })
            return Adoption.Refused(tr("engine.foreign_partial_add_plan.a_partial_name_also_belongs_to_the",
                "A partial name also belongs to the declared payload"))
        if (canonical(folder) != reviewed.folder)
            return Adoption.Refused(tr("engine.foreign_partial_add_plan.the_download_folder_changed_after_review",
                "The download folder changed after review"))
        val result = ForeignPartialRebind.adoptAfterScan(folder, reviewed.reusable, cancelled) inspect@{ _, _ ->
            val scan = ForeignPartialLayoutScanner.scan(folder, declaredPaths, reviewed.suffix)
                as? ForeignPartialLayoutScanner.Result.Found
            val live = scan?.let { offerFromScan(folder, reviewed.suffix, it) }
            if (scan == null || live == null)
                return@inspect ForeignPartialLayoutScanner.Result.Unknown(tr("engine.foreign_partial_add_plan.the_partial_files_are_no_longer_present",
                    "The partial files are no longer present"))
            if (live.reusable.toSet() != reviewed.reusable.toSet())
                return@inspect ForeignPartialLayoutScanner.Result.Unknown(tr("engine.foreign_partial_add_plan.the_partial_files_changed_after_review",
                    "The partial files changed after review"))
            scan
        }
        return when (result) {
            is ForeignPartialRebind.Result.Adopted -> Adoption.Renamed(result.receipt)
            is ForeignPartialRebind.Result.Refused -> Adoption.Refused(
                result.problem + if (result.rolledBack) "" else tr("engine.foreign_partial_add_plan.some_names_could_not_be_restored",
                    ". Some names could not be restored"))
        }
    }

    private fun canonical(folder: File): String? = try { folder.canonicalPath } catch (_: Exception) { null }

    fun undo(folder: File, adoption: Adoption): Boolean =
        adoption !is Adoption.Renamed || ForeignPartialRebind.undo(folder, adoption.receipt)

    fun clientLabel(kind: ForeignPartialLayoutScanner.Kind): String = when (kind) {
        ForeignPartialLayoutScanner.Kind.CUSTOM -> tr("engine.foreign_partial_add_plan.chosen_partial_suffix", "chosen partial suffix")
        ForeignPartialLayoutScanner.Kind.QBITTORRENT -> tr("engine.foreign_partial_add_plan.qbittorrent_qb", "qBittorrent (.!qB)")
        ForeignPartialLayoutScanner.Kind.TRANSMISSION -> tr("engine.foreign_partial_add_plan.transmission_part", "Transmission (.part)")
        ForeignPartialLayoutScanner.Kind.UTORRENT -> tr("engine.foreign_partial_add_plan.torrent_ut", "µTorrent (.!ut)")
        ForeignPartialLayoutScanner.Kind.BITTORRENT -> tr("engine.foreign_partial_add_plan.bittorrent_bt", "BitTorrent (.!bt)")
        ForeignPartialLayoutScanner.Kind.BITCOMET -> tr("engine.foreign_partial_add_plan.bitcomet_bc", "BitComet (.bc!)")
        ForeignPartialLayoutScanner.Kind.ARIA2_CONTROL -> tr("engine.foreign_partial_add_plan.aria2_control_file", "aria2 control file")
        ForeignPartialLayoutScanner.Kind.BITCOMET_PIECE_PART -> tr("engine.foreign_partial_add_plan.bitcomet_piece_fragment",
            "BitComet piece fragment")
    }
}
