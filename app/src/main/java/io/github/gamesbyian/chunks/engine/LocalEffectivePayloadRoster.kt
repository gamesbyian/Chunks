package io.github.gamesbyian.chunks.engine

import java.io.File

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
                "Selected Place or payload file count is unsupported"
            }
            require(reviewedMap == observedMap && observedMap.keys.all { it in declared.indices }) {
                "Native resume map differs from the reviewed file indices and paths"
            }
            require(observedMap.isEmpty() || declared.none(DeclaredFile::symlink)) {
                "Native mapped layouts with symbolic-link entries are unsupported"
            }
            val declaredOwners = HashMap<String, Int>()
            for ((index, entry) in declared.withIndex()) {
                if (entry.padding) continue
                LocalPayloadCollisionSurvey.relativePathProblem(entry.path)?.let { throw IllegalArgumentException(it) }
                val key = LocalPayloadCollisionSurvey.aliasKey(entry.path)
                require(declaredOwners.put(key, index) == null) { "Declared payload names are ambiguous" }
            }
            var priorEnd = 0L
            val files = declared.mapIndexed { index, entry ->
                require(entry.offset >= priorEnd && entry.size >= 0 && entry.size <= Long.MAX_VALUE - entry.offset) {
                    "Native file geometry is invalid"
                }
                priorEnd = entry.offset + entry.size
                val mapped = observedMap[index]
                require(mapped == null || !entry.padding) { "Native resume map targets a padding entry" }
                if (mapped != null) {
                    LocalPayloadCollisionSurvey.relativePathProblem(mapped)?.let { throw IllegalArgumentException(it) }
                    val originalOwner = declaredOwners[LocalPayloadCollisionSurvey.aliasKey(mapped)]
                    require(originalOwner == null || originalOwner == index && mapped == entry.path) {
                        "Mapped file aliases a declared payload name"
                    }
                }
                FileEntry(index, entry, if (entry.padding) null else mapped ?: entry.path)
            }
            val backingPaths = files.mapNotNull(FileEntry::backingPath)
            require(backingPaths.isNotEmpty()) { "No physical payload paths are available" }
            val survey = LocalPayloadCollisionSurvey.inspect(place, backingPaths)
            if (survey is LocalPayloadCollisionSurvey.Result.Unknown) throw IllegalArgumentException(survey.problem)
            return LocalEffectivePayloadRoster(files, backingPaths, survey)
        }
    }
}
