package io.github.gamesbyian.chunks.engine

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import io.github.gamesbyian.chunks.l10n.tr

/** Bind a resume map to declared file indices and geometry before using any backing path. */
internal class LocalEffectivePayloadRoster private constructor(
    val files: List<FileEntry>,
    val backingPaths: List<String>,
    val survey: LocalPayloadCollisionSurvey.Result
) {
    data class DeclaredFile(
        val path: String, val offset: Long, val size: Long, val padding: Boolean, val symlink: Boolean = false
    )

    data class FileEntry(val index: Int, val declared: DeclaredFile, val backingPath: String?)

    companion object {
        /** The two maps come from the reviewed plan and an independent native readback. */
        fun surveyed(
            place: File,
            declared: List<DeclaredFile>,
            reviewedMap: Map<Int, String>,
            observedMap: Map<Int, String>
        ): LocalEffectivePayloadRoster {
            require(place.isAbsolute && LocalPayloadCollisionSurvey.supportsNativeFileCount(declared.size)) {
                tr("engine.local_effective_payload_roster.selected_place_or_payload_file_count_is",
                    "Selected Place or payload file count is unsupported")
            }
            require(reviewedMap == observedMap && observedMap.keys.all { it in declared.indices }) {
                tr("engine.local_effective_payload_roster.native_resume_map_differs_from_the_reviewed",
                    "Native resume map differs from the reviewed file indices and paths")
            }
            require(observedMap.isEmpty() || declared.none(DeclaredFile::symlink)) {
                tr("engine.local_effective_payload_roster.native_mapped_layouts_with_symbolic_link_entries",
                    "Native mapped layouts with symbolic-link entries are unsupported")
            }
            val declaredOwners = HashMap<String, Int>()
            for ((index, entry) in declared.withIndex()) {
                if (entry.padding) continue
                LocalPayloadCollisionSurvey.relativePathProblem(entry.path)?.let { throw IllegalArgumentException(it) }
                val key = LocalPayloadCollisionSurvey.aliasKey(entry.path)
                require(declaredOwners.put(key, index) == null) { tr("engine.local_effective_payload_roster.declared_payload_names_are_ambiguous",
                    "Declared payload names are ambiguous") }
            }
            var priorEnd = 0L
            val files = declared.mapIndexed { index, entry ->
                require(entry.offset >= priorEnd && entry.size >= 0 && entry.size <= Long.MAX_VALUE - entry.offset) {
                    tr("engine.local_effective_payload_roster.native_file_geometry_is_invalid", "Native file geometry is invalid")
                }
                priorEnd = entry.offset + entry.size
                val mapped = observedMap[index]
                require(mapped == null || !entry.padding) { tr("engine.local_effective_payload_roster.native_resume_map_targets_a_padding_entry",
                    "Native resume map targets a padding entry") }
                if (mapped != null) {
                    LocalPayloadCollisionSurvey.relativePathProblem(mapped)?.let { throw IllegalArgumentException(it) }
                    val originalOwner = declaredOwners[LocalPayloadCollisionSurvey.aliasKey(mapped)]
                    require(originalOwner == null || originalOwner == index && mapped == entry.path) {
                        tr("engine.local_effective_payload_roster.mapped_file_aliases_a_declared_payload_name",
                            "Mapped file aliases a declared payload name")
                    }
                }
                FileEntry(index, entry, if (entry.padding) null else mapped ?: entry.path)
            }
            val backingPaths = files.mapNotNull(FileEntry::backingPath)
            require(backingPaths.isNotEmpty()) { tr("engine.local_effective_payload_roster.no_physical_payload_paths_are_available",
                "No physical payload paths are available") }
            val survey = LocalPayloadCollisionSurvey.inspect(place, backingPaths)
            if (survey is LocalPayloadCollisionSurvey.Result.Unknown) throw IllegalArgumentException(survey.problem)
            for (index in observedMap.keys) {
                val entry = files[index]
                requireExclusiveMappedBacking(place, requireNotNull(entry.backingPath), entry.declared.size)
            }
            return LocalEffectivePayloadRoster(files, backingPaths, survey)
        }

        // Repeat this observation at dispatch. The size and link count do
        // not grant byte, ownership or reattachment authority by themselves.
        private fun requireExclusiveMappedBacking(place: File, relativePath: String, length: Long) {
            val target = place.toPath().resolve(relativePath)
            val attributes = try {
                Files.readAttributes(target, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: IOException) {
                throw IllegalArgumentException(tr("engine.local_effective_payload_roster.the_mapped_backing_file_is_unavailable",
                    "The mapped backing file is unavailable"))
            }
            require(attributes.isRegularFile && attributes.size() == length) {
                tr("engine.local_effective_payload_roster.reattachment_requires_an_existing_regular_file_of",
                    "Reattachment requires an existing regular file of the reviewed length")
            }
            require(PayloadLinkCount.of(target) == 1) { tr("engine.local_effective_payload_roster.the_mapped_file_has_shared_or_unverified",
                "The mapped file has shared or unverified backing") }
        }
    }
}
