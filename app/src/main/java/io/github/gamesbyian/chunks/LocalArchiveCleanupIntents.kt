package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalExclusiveRename
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournal
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.UUID

/**
 * O054: what a confirmed archive deletion was about to do, written before the archive is
 * skipped. If the app stops between skipping and deleting, or a volume could not be deleted,
 * the person can finish exactly that deletion. A record is never permission by itself: the
 * remaining volumes are hashed again, the extracted files are verified again, and the person
 * confirms again.
 *
 * Native registration tokens last only for one run of the engine, so a record names the full
 * torrent identity and Place instead.
 */
internal object LocalArchiveCleanupIntents {
    data class Volume(val index: Int, val path: String, val size: Long, val sha256: String)

    data class Record(
        val id: String, val identity: TorrentIdentity, val place: String, val operationId: String, val volumes: List<Volume>
    )

    private const val HEADER = "chunks-archive-cleanup-v1"
    private const val COMPLETE = "complete"
    private const val MAX_RECORDS = 256
    private val ID = Regex("[0-9a-f]{32}")
    private val SHA = Regex("[0-9a-f]{64}")

    fun root(context: Context): Path = context.filesDir.toPath().resolve("archive-cleanup-intents")

    fun newId(): String = UUID.randomUUID().toString().replace("-", "")

    /** True only when the exact record reads back. */
    fun write(root: Path, record: Record): Boolean = try {
        Files.createDirectories(root)
        ExclusiveFsyncJournal.create(root, record.id).use { journal ->
            journal.appendSnapshot(buildList {
                add(HEADER)
                add(record.identity.encode())
                add(encode(record.place))
                add(record.operationId)
                record.volumes.forEach { add("${it.index} ${it.size} ${it.sha256} ${encode(it.path)}") }
                add(COMPLETE)
            })
        }
        read(root, record.id) == record
    } catch (_: IOException) { false } catch (_: IllegalArgumentException) { false }

    /** The deletion finished, or never began. A record left behind by a crash here has nothing left to delete. */
    fun settle(root: Path, id: String) {
        if (ID.matches(id)) try { Files.deleteIfExists(root.resolve("$id.log")) } catch (_: IOException) { /* See above. */ }
    }

    fun read(root: Path, id: String): Record? = try {
        val lines = if (ID.matches(id)) ExclusiveFsyncJournal.readCompleteLines(root.resolve("$id.log")) else null
        if (lines == null || lines.size < 6 || lines.first() != HEADER || lines.last() != COMPLETE) null
        else {
            val volumes = lines.subList(4, lines.size - 1).map { line ->
                val fields = line.split(' ')
                require(fields.size == 4 && SHA.matches(fields[2]))
                Volume(fields[0].toInt(), decode(fields[3]), fields[1].toLong(), fields[2])
            }
            Record(id, requireNotNull(TorrentIdentity.decode(lines[1])), decode(lines[2]), lines[3], volumes).takeIf {
                ID.matches(it.operationId) && volumes.map(Volume::index).toSet().size == volumes.size &&
                    volumes.all { volume -> volume.index >= 0 && volume.size > 0 }
            }
        }
    } catch (_: IllegalArgumentException) { null }

    /**
     * Records of this exact transfer in this Place whose volumes are all skipped by it now and
     * not all gone. Files the person chose to download again are wanted, so they are never offered.
     */
    fun interrupted(root: Path, engine: LocalTorrentEngine, infoHash: String): List<LocalArchiveSourceCleanup.Origin.Interrupted> {
        val records = records(root)
        if (records.isEmpty()) return emptyList()
        val inventory = engine.readVerifiedFileInventory(infoHash) ?: return emptyList()
        val status = inventory.status
        val identity = status.verifiedV2Identity ?: TorrentIdentity(status.infoHash, null)
        val place = canonical(status.savePath) ?: return emptyList()
        val files = inventory.files.associateBy { it.index }
        return records.filter { record ->
            record.identity == identity && record.place == place && record.volumes.all { volume ->
                files[volume.index]?.let { it.path == volume.path && it.sizeBytes == volume.size && !it.wanted && it.priority == 0 } == true
            } && record.volumes.any { !LocalExclusiveRename.absent(File(status.savePath).toPath().resolve(it.path)) }
        }.map {
            LocalArchiveSourceCleanup.Origin.Interrupted(it, status.verifiedV2Identity, status.infoHash,
                status.nativeReviewToken, status.savePath)
        }
    }

    private fun records(root: Path): List<Record> = try {
        if (!Files.isDirectory(root)) emptyList()
        else Files.newDirectoryStream(root, "*.log").use { entries ->
            entries.asSequence().take(MAX_RECORDS).mapNotNull { read(root, it.fileName.toString().removeSuffix(".log")) }.toList()
        }
    } catch (_: IOException) { emptyList() }

    fun canonical(place: String): String? = try { File(place).canonicalPath } catch (_: IOException) { null }

    private fun encode(text: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray())
    private fun decode(text: String) = String(Base64.getUrlDecoder().decode(text))
}
