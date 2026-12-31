package io.github.gamesbyian.chunks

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
import io.github.gamesbyian.chunks.l10n.tr

/** Bounded ZIP integrity review and readback of explicitly selected, verified nested files. */
internal object LocalNestedZipReview {
    const val MAX_ROOT_BYTES = 32L * 1024 * 1024
    const val MAX_MEMBER_INPUT = 8L * 1024 * 1024
    const val MAX_INFLATED = 24L * 1024 * 1024
    const val MAX_ENTRIES = 96
    /** Chosen files are held in memory together. */
    const val MAX_SELECTED = 8
    const val MAX_SELECTED_BYTES = 16 * 1024 * 1024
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

    data class FileChoice(val archives: List<String>, val name: String, val bytes: Long, val crc: Long)

    data class Report(
        val levels: List<Level>, val complete: Boolean, val choices: List<FileChoice> = emptyList(),
        val selectionBudget: Long = 0
    )

    fun inspect(staged: File, cache: File, cancelled: () -> Boolean = { false }): Report =
        traverse(staged, cache, emptySet(), cancelled).first

    fun readSelected(staged: File, cache: File, choice: FileChoice, cancelled: () -> Boolean): ByteArray? =
        readSelection(staged, cache, listOf(choice), cancelled)?.single()

    fun readSelection(staged: File, cache: File, selection: List<FileChoice>, cancelled: () -> Boolean): List<ByteArray>? {
        val distinct = selection.toSet()
        if (distinct.size != selection.size || selection.size !in 1..MAX_SELECTED ||
            selection.any { it.archives.isEmpty() || it.bytes !in 0L..LocalSingleZipMediaStoreExport.MAX_MEMBER_BYTES.toLong() } ||
            selection.sumOf { it.bytes } > MAX_SELECTED_BYTES) return null
        val (report, bytes) = traverse(staged, cache, distinct, cancelled)
        if (!report.complete || bytes.keys != distinct) return null
        return selection.map { bytes.getValue(it) }
    }

    private fun traverse(staged: File, cache: File, selection: Set<FileChoice>, cancelled: () -> Boolean):
        Pair<Report, Map<FileChoice, ByteArray>> {
        val length = staged.length()
        if (length !in 1..MAX_ROOT_BYTES) {
            return Report(listOf(Level(emptyList(), problem = tr("local_nested_zip_review.the_outer_zip_exceeds_the_input_limit",
                "The outer ZIP exceeds the input limit or is empty."))), false) to emptyMap()
        }
        val deadline = System.nanoTime() + REVIEW_NANOS
        val stopped = { cancelled() || Thread.currentThread().isInterrupted || System.nanoTime() - deadline >= 0L }
        val traversal = Traversal(cache, minOf(MAX_INFLATED, length * MAX_RATIO), selection, stopped)
        traversal.visit(staged, emptyList())
        if (stopped() || traversal.levels.any { it.problem != null }) {
            return Report(traversal.levels.toList(), false) to emptyMap()
        }
        return Report(traversal.levels.toList(), true, traversal.availableChoices(), traversal.selectionBudget) to
            traversal.selectedBytes
    }

    private class Traversal(
        private val cache: File, private var bytes: Long, private val selection: Set<FileChoice>, private val stopped: () -> Boolean
    ) {
        private var entries = MAX_ENTRIES
        val levels = mutableListOf<Level>()
        val choices = mutableListOf<FileChoice>()
        val selectedBytes = mutableMapOf<FileChoice, ByteArray>()
        val selectionBudget get() = minOf(bytes, MAX_SELECTED_BYTES.toLong())

        fun availableChoices(): List<FileChoice> = choices.filter { it.bytes <= bytes }

        fun visit(file: File, path: List<String>) {
            val stopReason = when {
                stopped() -> tr("local_nested_zip_review.the_review_stopped_or_reached_its_time",
                    "The review stopped or reached its time limit.")
                levels.size >= MAX_ARCHIVES -> tr("local_nested_zip_review.the_shared_archive_count_limit_was_reached",
                    "The shared archive count limit was reached.")
                path.size >= MAX_LEVELS -> tr("local_nested_zip_review.the_nested_zip_depth_limit_was_reached",
                    "The nested ZIP depth limit was reached.")
                bytes <= 0 || entries <= 0 -> tr("local_nested_zip_review.the_shared_zip_review_budget_was_exhausted",
                    "The shared ZIP review budget was exhausted.")
                else -> null
            }
            if (stopReason != null) {
                levels += Level(path, problem = stopReason)
                return
            }
            val limits = ZipPreflightLimits(maxEntries = entries, maxDeclaredBytes = bytes, maxRatio = MAX_RATIO)
            val observation = ZipPayloadVerifier.observe(file, limits, bytes,
                maxInputBytes = if (path.isEmpty()) MAX_ROOT_BYTES else MAX_MEMBER_INPUT, cancelled = stopped)
            val preview = observation.inventory
            if (preview.status == ZipPreflightStatus.BLOCKED) {
                levels += Level(path, problem = preview.reasons.firstOrNull() ?: tr("local_nested_zip_review.this_zip_could_not_be_verified",
                    "This ZIP could not be verified."))
                return
            }
            entries -= preview.names.size
            val verified = observation.payload
            val actual = verified.actualOutputBytes
            if (verified.status != ZipPayloadStatus.VERIFIED_READ_ONLY || actual == null) {
                levels += Level(path, preview.fileCount, preview.declaredOutputBytes,
                    problem = verified.reason ?: tr("local_nested_zip_review.this_zip_could_not_be_verified",
                        "This ZIP could not be verified."))
                return
            }
            levels += Level(path, preview.fileCount, preview.declaredOutputBytes, actual)
            bytes -= actual
            try {
                ZipFile(file).use { zip ->
                    val members = zip.entries()
                    while (members.hasMoreElements()) {
                        val member = members.nextElement()
                        if (path.isNotEmpty() && !member.isDirectory &&
                            LocalSingleZipMediaStoreExport.supportedExtension(member.name) != null &&
                            ZipEntryPreflight.canonicalPath(member.name, directory = false, maxDepth = 1) != null &&
                            member.size in 0L..LocalSingleZipMediaStoreExport.MAX_MEMBER_BYTES.toLong() && member.crc >= 0) {
                            val choice = FileChoice(path, member.name, member.size, member.crc)
                            choices += choice
                            if (choice in selection) {
                                if (choice in selectedBytes || member.size > bytes)
                                    throw IOException(tr("local_nested_zip_review.the_selected_nested_member_exceeds_its_remaining",
                                        "The selected nested member exceeds its remaining read budget"))
                                selectedBytes[choice] = LocalSingleZipMediaStoreExport.readChecked(zip, member, stopped)
                                bytes -= member.size
                            }
                        }
                        val mimeExtension = member.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                        if (member.isDirectory || !candidateName(member.name)) continue
                        val name = member.name
                        if (ZipEntryPreflight.canonicalPath(name, directory = false, maxDepth = limits.maxDepth) == null)
                            throw IOException(tr("local_nested_zip_review.nested_zip_path_could_not_be_confirmed",
                                "Nested ZIP path could not be confirmed"))
                        // The path is evidence shown to the person. Opening a member uses the exact ZipEntry below.
                        val child = path + name
                        val refusal = when {
                            stopped() -> tr("local_nested_zip_review.the_review_stopped_or_reached_its_time",
                                "The review stopped or reached its time limit.")
                            levels.size >= MAX_ARCHIVES -> tr("local_nested_zip_review.the_shared_archive_count_limit_was_reached",
                                "The shared archive count limit was reached.")
                            path.size + 1 >= MAX_LEVELS -> tr("local_nested_zip_review.the_nested_zip_depth_limit_was_reached",
                                "The nested ZIP depth limit was reached.")
                            mimeExtension != "zip" -> tr("local_nested_zip_review.this_nested_archive_format_is_unavailable_in",
                                "This nested archive format is unavailable in ZIP review.")
                            member.size !in 1..minOf(bytes, MAX_MEMBER_INPUT) ->
                                tr("local_nested_zip_review.this_member_exceeds_the_remaining_shared_staging",
                                    "This member exceeds the remaining shared staging budget or is empty.")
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
                            if (it.copiedBytes != member.size) throw IOException(tr("local_nested_zip_review.nested_zip_size_changed_during_staging",
                                "Nested ZIP size changed during staging"))
                            bytes -= it.copiedBytes
                            visit(it.file, child)
                        }
                        if (levels.size > MAX_ARCHIVES) return
                    }
                }
            } catch (_: IOException) {
                levels += Level(path, problem = tr("local_nested_zip_review.a_nested_member_could_not_be_staged",
                    "A nested member could not be staged or indexed safely."))
            } catch (_: SecurityException) {
                levels += Level(path, problem = tr("local_nested_zip_review.permission_to_read_a_nested_member_could",
                    "Permission to read a nested member could not be verified."))
            }
        }
    }
}
