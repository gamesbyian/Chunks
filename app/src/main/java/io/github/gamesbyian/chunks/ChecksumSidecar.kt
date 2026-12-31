package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.LocalChecksumComparison.Algorithm
import io.github.gamesbyian.chunks.LocalChecksumManifest.Observation
import io.github.gamesbyian.chunks.LocalChecksumManifest.Status
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import io.github.gamesbyian.chunks.model.Units
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O056: a checksum file that came with the transfer itself, such as `movie.sfv` or `SHA256SUMS`. Its names are
 * relative to its own folder. Each must be exactly one file of the reviewed inventory, so a name can never lead to
 * another file. A match says the files agree with that text; anyone could have written it.
 */
internal object ChecksumSidecar {
    /** Recognize checksum names such as x.md5, md5sum.txt or MD5SUMS. */
    private val checksumName = Regex("""(?:.*\.)?(sha256|sha1|md5)(?:sums?)?|(?:.*[._-])?(sha256|sha1|md5)sums?\.txt""")

    fun algorithm(path: String): Algorithm? {
        val name = path.substringAfterLast('/').lowercase(Locale.ROOT)
        if (name.endsWith(".sfv")) return Algorithm.CRC32
        val match = checksumName.matchEntire(name) ?: return null
        return when (match.groups[1]?.value ?: match.groups[2]?.value) {
            "sha256" -> Algorithm.SHA256
            "sha1" -> Algorithm.SHA1
            "md5" -> Algorithm.MD5
            else -> null
        }
    }

    fun readable(path: String, size: Long) = size in 1L..LocalChecksumManifest.MAX_BYTES.toLong() && algorithm(path) != null

    /** One row per named file, with its full path in the transfer, or why the text cannot be used. */
    fun rows(path: String, content: ByteArray): Parsed {
        val algorithm = algorithm(path) ?: return Parsed.Refused(tr("checksum_sidecar.is_not_a_checksum_file_chunks_reads",
            "{path} is not a checksum file Chunks reads.",
            path))
        if (content.size > LocalChecksumManifest.MAX_BYTES) return Parsed.Refused(tr("checksum_sidecar.is_larger_than_256_kib",
            "{path} is larger than 256 KiB.",
            path))
        // Older release tools wrote these in their own code page. Such a name then has no exact file.
        val text = try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString() }
            catch (_: CharacterCodingException) { content.toString(Charsets.ISO_8859_1) }
        val lines = text.removePrefix("\uFEFF").lineSequence().map { line -> plain(algorithm, line) }
        return when (val parsed = LocalChecksumManifest.parseLines(lines, algorithm, emptyList())) {
            is LocalChecksumManifest.ReviewResult.Refused -> Parsed.Refused("$path: ${parsed.reason}")
            is LocalChecksumManifest.ReviewResult.Ready -> {
                val folder = path.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
                Parsed.Rows(algorithm, parsed.plan.entries.map { it.row.copy(path = folder + it.row.path) })
            }
        }
    }

    sealed interface Parsed {
        data class Rows(val algorithm: Algorithm, val rows: List<LocalChecksumComparison.Row>) : Parsed
        data class Refused(val reason: String) : Parsed
    }

    private val sfvRow = Regex("(?:\\./)?(.+?)[ \\t]+([0-9a-fA-F]{8})")
    private val sumRow = Regex("([0-9a-fA-F]+)[ \\t]+\\*?(?:\\./)?(.+)")

    private fun plain(algorithm: Algorithm, line: String): String {
        val row = line.trimEnd()
        if (row.startsWith(if (algorithm == Algorithm.CRC32) ';' else '#')) return ""
        return if (algorithm == Algorithm.CRC32) sfvRow.matchEntire(row)?.destructured
            ?.let { (name, digest) -> name.replace('\\', '/').removePrefix("./") + " " + digest } ?: row
        else sumRow.matchEntire(row)?.destructured?.let { (digest, name) -> "$digest  $name" } ?: row
    }

    /** What reading every named file showed. [open] lends the bytes of one inventory path, already checked. */
    fun compare(parsed: Parsed.Rows, sizes: Map<String, Long>, open: (String) -> MediaByteSource?,
                live: () -> Boolean, progress: (Long) -> Unit): List<Observation> {
        var total = 0L
        return parsed.rows.map { row ->
            val size = sizes[row.path]
            val status = if (size == null) Status.UNLISTED else {
                val digest = try { open(row.path)?.let { digest(parsed.algorithm, it, size, live) { read -> progress(total + read) } } }
                    catch (failure: IOException) { if (!live()) throw failure else null }
                total += size
                progress(total)
                when {
                    digest == null -> Status.UNREADABLE
                    digest.equals(row.digest, ignoreCase = true) -> Status.MATCH
                    else -> Status.DIFFERENT
                }
            }
            Observation(row.path, status)
        }
    }

    fun content(source: MediaByteSource, size: Long, live: () -> Boolean): ByteArray {
        require(size in 1L..LocalChecksumManifest.MAX_BYTES.toLong())
        val result = ByteArray(size.toInt())
        var offset = 0
        each(source, size, live, {}) { block ->
            block.copyInto(result, offset)
            offset += block.size
        }
        return result
    }

    private fun digest(algorithm: Algorithm, source: MediaByteSource, size: Long, live: () -> Boolean, progress: (Long) -> Unit): String {
        if (algorithm == Algorithm.CRC32) {
            val crc = CRC32()
            each(source, size, live, progress) { crc.update(it) }
            return "%08x".format(crc.value)
        }
        val digest = MessageDigest.getInstance(when (algorithm) {
            Algorithm.SHA256 -> "SHA-256"
            Algorithm.SHA1 -> "SHA-1"
            else -> "MD5"
        })
        each(source, size, live, progress) { digest.update(it) }
        return digest.digest().toHexString()
    }

    private fun each(source: MediaByteSource, size: Long, live: () -> Boolean, progress: (Long) -> Unit, use: (ByteArray) -> Unit) {
        var at = 0L
        while (at < size) {
            if (!live()) throw IOException(tr("checksum_sidecar.the_check_was_stopped", "The check was stopped"))
            val count = minOf(size - at, BLOCK).toInt()
            val block = source.read(at, count)
            if (block.size !in 1..count) throw IOException(tr("checksum_sidecar.could_not_read_the_exact_file_range",
                "Could not read the exact file range"))
            use(block)
            at += block.size
            progress(at)
        }
    }

    fun summary(rows: List<Observation>): String {
        val counts = rows.groupingBy { it.status }.eachCount()
        return tr("checksum_sidecar.of_match",
            "{counts} of {rowsCount} match{mapNotNull}",
            counts[Status.MATCH] ?: 0, rows.size, listOf(Status.DIFFERENT to "differ", Status.UNLISTED to tr("checksum_sidecar.not_found_here", "not found here"), Status.UNREADABLE to tr("checksum_sidecar.could_not_be_read",
                "could not be read"))
                .mapNotNull { (status, text) -> counts[status]?.let { " · $it $text" } }.joinToString(""))
    }

    private const val BLOCK = 1024L * 1024
}

/** A mapped transfer's own checksum files, each checked against the files it names. Every byte read is piece-checked first. */
@Composable
internal fun MappedSidecarChecks(files: List<MappingCheck.Found>, allowed: () -> Boolean,
                                 open: (MappingCheck.Found, () -> Boolean) -> MediaByteSource?) {
    val sidecars = remember(files) {
        files.filter { it.checkedBytes != null && ChecksumSidecar.readable(it.path, it.node.size ?: 0) }.take(MAX_SIDECARS)
    }
    if (sidecars.isEmpty()) return
    val scope = rememberCoroutineScope()
    var task by remember(files) { mutableStateOf<Job?>(null) }
    var read by remember(files) { mutableLongStateOf(0L) }
    var report by remember(files) { mutableStateOf<List<String>>(emptyList()) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    fun check(sidecar: MappingCheck.Found) {
        if (task != null) return
        read = 0
        report = emptyList()
        task = scope.launch {
            try {
                report = withContext(Dispatchers.IO) {
                    val worker = currentCoroutineContext()[Job]
                    val live = { worker?.isActive == true && allowed() }
                    val source = open(sidecar, live) ?: throw IOException("unavailable")
                    when (val parsed = ChecksumSidecar.rows(sidecar.path, ChecksumSidecar.content(source, sidecar.node.size ?: 0, live))) {
                        is ChecksumSidecar.Parsed.Refused -> listOf(parsed.reason)
                        is ChecksumSidecar.Parsed.Rows -> {
                            val byPath = files.associateBy { it.path }
                            val rows = ChecksumSidecar.compare(parsed, files.associate { it.path to (it.node.size ?: 0) },
                                { path -> byPath[path]?.let { open(it, live) } }, live) { read = it }
                            listOf(tr("checksum_sidecar.this_says_the_files_agree_with_that",
                                "{path} · {algorithmLabel}: {rows}. This says the files agree with that file, not who wrote it.",
                                sidecar.path, parsed.algorithm.label, ChecksumSidecar.summary(rows))) +
                                rows.filter { it.status != Status.MATCH }.take(MAX_LISTED).map { "${it.status.label} · ${it.path}" }
                        }
                    }
                }
            } catch (cancel: CancellationException) { throw cancel
            } catch (_: IOException) { report = listOf(tr("checksum_sidecar.the_check_stopped_before_it_finished_nothing",
                "The check stopped before it finished. Nothing was changed."))
            } finally { task = null }
        }
    }
    sidecars.forEach { sidecar ->
        OutlinedButton({ check(sidecar) }, button.testTag("$SIDECAR_TAG.${sidecar.path}"), enabled = task == null) {
            Text(tr("checksum_sidecar.check_files_with", "Check files with {path}", sidecar.path))
        }
    }
    Text(tr("checksum_sidecar.reads_every_file_it_names_from_your", "Reads every file it names from your folder or server."), style = MaterialTheme.typography.bodySmall)
    if (task != null) {
        Text(tr("checksum_sidecar.read", "{read} read…", Units.bytes(read)))
        OutlinedButton({ task?.cancel(); task = null; report = listOf(tr("common.stopped", "Stopped.")) }, button) { Text(tr("common.stop", "Stop")) }
    }
    report.forEachIndexed { index, line ->
        Text(line, if (index == 0) Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$SIDECAR_TAG.report") else Modifier,
            style = MaterialTheme.typography.bodySmall)
    }
}

private const val MAX_SIDECARS = 8
private const val MAX_LISTED = 50
internal const val SIDECAR_TAG = "chunks.checksum_sidecar"
