package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.ZipArchiveInventory
import io.github.gamesbyian.chunks.model.ZipEntryPreflight
import io.github.gamesbyian.chunks.model.ZipPayloadStatus
import io.github.gamesbyian.chunks.model.ZipPayloadVerifier
import io.github.gamesbyian.chunks.model.ZipPreflightLimits
import io.github.gamesbyian.chunks.model.ZipPreflightStatus
import io.github.gamesbyian.chunks.storage.AnonymousZipReviewStage
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.zip.ZipFile

/** Independent CRC and layout review only. A nested ZIP never grants filesystem write authority. */
internal object LocalNestedZipReview {
    const val MAX_ROOT_BYTES = 32L * 1024 * 1024
    const val MAX_MEMBER_INPUT = 8L * 1024 * 1024
    const val MAX_INFLATED = 24L * 1024 * 1024
    const val MAX_ENTRIES = 96
    const val MAX_LEVELS = 3
    private const val MAX_ARCHIVES = 12
    private const val MAX_RATIO = 200L
    private const val REVIEW_NANOS = 12_000_000_000L
    private val extensions = setOf("zip", "rar", "7z")

    fun candidateName(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase(Locale.ROOT) in extensions

    data class Level(
        val path: List<String>,
        val memberCount: Int? = null,
        val declaredBytes: Long? = null,
        val streamedBytes: Long? = null,
        val problem: String? = null
    )

    data class Report(val levels: List<Level>, val complete: Boolean)

    fun inspect(staged: File, cache: File, cancelled: () -> Boolean = { false }): Report {
        val length = staged.length()
        if (length !in 1..MAX_ROOT_BYTES) {
            return Report(listOf(Level(emptyList(), problem = "The outer ZIP exceeds the input limit or is empty.")), false)
        }
        val deadline = System.nanoTime() + REVIEW_NANOS
        val traversal = Traversal(cache, minOf(MAX_INFLATED, length * MAX_RATIO),
            stopped = { cancelled() || Thread.currentThread().isInterrupted || System.nanoTime() - deadline >= 0L })
        traversal.visit(staged, emptyList())
        return Report(traversal.levels.toList(), traversal.levels.all { it.problem == null })
    }

    private class Traversal(private val cache: File, private var bytes: Long, private val stopped: () -> Boolean) {
        private var entries = MAX_ENTRIES
        val levels = mutableListOf<Level>()

        fun visit(file: File, path: List<String>) {
            val stopReason = when {
                stopped() -> "The review stopped or reached its time limit."
                levels.size >= MAX_ARCHIVES -> "The shared archive count limit was reached."
                path.size >= MAX_LEVELS -> "The nested ZIP depth limit was reached."
                bytes <= 0 || entries <= 0 -> "The shared ZIP review budget was exhausted."
                else -> null
            }
            if (stopReason != null) {
                levels += Level(path, problem = stopReason)
                return
            }
            val limits = ZipPreflightLimits(maxEntries = entries, maxDeclaredBytes = bytes, maxRatio = MAX_RATIO)
            val preview = ZipArchiveInventory.inspect(file, limits, if (path.isEmpty()) MAX_ROOT_BYTES else MAX_MEMBER_INPUT)
            if (preview.status == ZipPreflightStatus.BLOCKED) {
                levels += Level(path, problem = preview.reasons.firstOrNull() ?: "This ZIP could not be verified.")
                return
            }
            entries -= preview.names.size
            val verified = ZipPayloadVerifier.verify(file, limits, bytes, cancelled = stopped)
            val actual = verified.actualOutputBytes
            if (verified.status != ZipPayloadStatus.VERIFIED_READ_ONLY || actual == null) {
                levels += Level(path, preview.fileCount, preview.declaredOutputBytes,
                    problem = verified.reason ?: "This ZIP could not be verified.")
                return
            }
            levels += Level(path, preview.fileCount, preview.declaredOutputBytes, actual)
            bytes -= actual
            try {
                ZipFile(file).use { zip ->
                    val members = zip.entries()
                    while (members.hasMoreElements()) {
                        val member = members.nextElement()
                        val mimeExtension = member.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                        if (member.isDirectory || !candidateName(member.name)) continue
                        val name = member.name
                        if (ZipEntryPreflight.canonicalPath(name, directory = false, maxDepth = limits.maxDepth) == null)
                            throw IOException("Nested ZIP path could not be confirmed")
                        // The path is evidence shown to the person. Opening a member uses the exact ZipEntry below.
                        val child = path + name
                        val refusal = when {
                            stopped() -> "The review stopped or reached its time limit."
                            levels.size >= MAX_ARCHIVES -> "The shared archive count limit was reached."
                            path.size + 1 >= MAX_LEVELS -> "The nested ZIP depth limit was reached."
                            mimeExtension != "zip" -> "This nested archive format is unavailable in ZIP review."
                            member.size !in 1..minOf(bytes, MAX_MEMBER_INPUT) ->
                                "This member exceeds the remaining shared staging budget or is empty."
                            else -> null
                        }
                        if (refusal != null) {
                            levels += Level(child, problem = refusal)
                            // The remaining siblings cannot fit a global stop/count/byte budget.
                            if (stopped() || levels.size > MAX_ARCHIVES || bytes <= 0L) return
                            continue
                        }
                        // Charge the second inflation separately. The first verifies the outer
                        // archive; this bounded read stages the child for independent checks.
                        AnonymousZipReviewStage.stage(cache, member.size, stopped) { zip.getInputStream(member) }.use {
                            if (it.copiedBytes != member.size) throw IOException("Nested ZIP size changed during staging")
                            bytes -= it.copiedBytes
                            visit(it.file, child)
                        }
                        if (levels.size > MAX_ARCHIVES) return
                    }
                }
            } catch (_: IOException) {
                levels += Level(path, problem = "A nested member could not be staged or indexed safely.")
            } catch (_: SecurityException) {
                levels += Level(path, problem = "Permission to read a nested member could not be verified.")
            }
        }
    }
}
