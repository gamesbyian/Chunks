package io.github.gamesbyian.chunks

import android.content.Context
import android.os.ParcelFileDescriptor
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import io.github.gamesbyian.chunks.model.SevenZipVolumeReview
import io.github.gamesbyian.chunks.model.SplitZip
import java.io.File
import java.io.InputStream
import java.io.SequenceInputStream
import io.github.gamesbyian.chunks.l10n.tr

/**
 * RAR, 7z and split ZIP archives held by a transfer's ZIP, each one file or a complete run of volumes in one folder.
 * They are recognised and decoded exactly as the transfer's own RAR and 7z archives are.
 */
internal object LocalZipInnerSets {
    enum class Kind(val label: String) { RAR("RAR"), SEVEN_ZIP("7z"), ZIP("ZIP") }

    /** [volumes] are paths in decoding order; the first one stands for the archive. */
    data class Set(val kind: Kind, val volumes: List<String>, val legacyNumbering: Boolean = false) {
        val lead get() = volumes.first()
    }

    /** Only complete, unambiguous sets; every other file stays an ordinary file of the ZIP. */
    fun find(files: List<Pair<String, Long>>): List<Set> {
        val listed = files.mapIndexed { index, (path, size) -> LocalTransferFile(index, path, size, size, true) }
        val rar = RarVolumeCandidates.identify(listed).orEmpty().filter {
            !it.ambiguous && it.form != RarVolumeCandidates.Form.MIXED && it.missingCount == 0 &&
                it.volumes.size in 1..LocalArchiveOutputManifest.MAX_RAR_VOLUMES && it.volumes.first().ordinal == 1 &&
                it.volumes.all { volume -> volume.file.sizeBytes > 0 }
        }.map { set ->
            Set(Kind.RAR, set.volumes.map { it.file.path }, set.form == RarVolumeCandidates.Form.LEGACY_OR_SINGLE)
        }
        val seven = SevenZipVolumeReview.groups(listed).orEmpty().filter { it.canExtract }
            .map { group -> Set(Kind.SEVEN_ZIP, group.files.map { it.path }) }
        val split = SplitZip.sets(files.filter { it.second > 0 }.map { it.first }).map { Set(Kind.ZIP, it) }
        return rar + seven + split
    }

    /** Whether [path] is named as a RAR or 7z archive, or as one volume of one or of a split ZIP. */
    fun isVolume(path: String): Boolean {
        if (SplitZip.isVolume(path)) return true
        val file = listOf(LocalTransferFile(0, path, 1, 1, true))
        return RarVolumeCandidates.identify(file).orEmpty().isNotEmpty() || SevenZipVolumeReview.groups(file).orEmpty().isNotEmpty()
    }

    /** Whether any of [files] is an archive that would be opened. */
    fun holds(files: List<Pair<String, Long>>, zips: Boolean = true, sets: Boolean = true) =
        zips && files.any { (path, size) -> size >= 22 && path.endsWith(".zip", ignoreCase = true) } ||
            find(files).any { if (it.kind == Kind.ZIP) zips else sets }

    /** Decodes read-only copies of one set. Null whenever the bytes or the worker's retirement are not certain. */
    interface Decoder {
        /** Why this kind cannot be decoded here at all. */
        fun unavailable(kind: Kind): String?
        /** Checks and lists a 7z set's files without writing them anywhere. */
        fun review(set: Set, volumes: List<Copy>, password: CharArray?, budget: Long, cancelled: () -> Boolean): List<LocalArchiveOutputManifest.Member>?
        /** Every file of the set in one ordered stream, already verified against the manifest. */
        fun <T : Any> extract(set: Set, volumes: List<Copy>, password: CharArray?, budget: Long, cancelled: () -> Boolean,
                              consume: (LocalArchiveOutputManifest.Manifest, InputStream) -> T?): T?
    }

    /** One private copy of a volume. */
    class Copy(val file: File, val size: Long, val sha256: String)

    /** The isolated one-attempt workers of the transfer's own archives, behind the same private output stage. */
    class AndroidDecoder(private val context: Context) : Decoder {
        override fun unavailable(kind: Kind) =
            if (kind == Kind.RAR && !LocalRarAndroidWorker.packaged(context)) tr("local_zip_inner_sets.this_build_does_not_include_the_rar",
                "This build does not include the RAR worker.") else null

        override fun review(set: Set, volumes: List<Copy>, password: CharArray?, budget: Long,
                            cancelled: () -> Boolean): List<LocalArchiveOutputManifest.Member>? = if (set.kind != Kind.SEVEN_ZIP) null
            else lend(volumes) { lent -> LocalSevenZipAndroidWorker.verify(context, lent, password ?: CharArray(0), cancelled) }
                ?.takeIf { members -> members.sumOf { it.size } <= budget }

        override fun <T : Any> extract(set: Set, volumes: List<Copy>, password: CharArray?, budget: Long, cancelled: () -> Boolean,
                                       consume: (LocalArchiveOutputManifest.Manifest, InputStream) -> T?): T? {
            if (set.kind == Kind.ZIP) return extractSplit(volumes, password, budget,
                LocalZipTransferExtraction.innerStage(context, cancelled), cancelled, consume)
            if (LocalArchiveOutputStage.busy)
                throw LocalZipTransferExtraction.Refusal(tr("local_zip_inner_sets.another_archive_is_being_extracted_try_again",
                    "Another archive is being extracted. Try again when it finishes."), temporary = true)
            val room = LocalArchiveSpace.outputBudget(context.cacheDir)
                ?: throw LocalZipTransferExtraction.Refusal(tr("common.there_is_too_little_free_space_to",
                    "There is too little free space to open the archives inside it."), temporary = true)
            val secret = if (set.kind == Kind.RAR) rarPassword(password) else null
            return try {
                lend(volumes) { lent ->
                    LocalArchiveOutputStage.withVerifiedOutput(context.cacheDir, minOf(budget, room), cancelled, { output, limit ->
                        when (set.kind) {
                            Kind.RAR -> LocalRarAndroidWorker(context, secret, cancelled).decodeAndRetire(set.legacyNumbering, lent, output, limit)
                            Kind.SEVEN_ZIP -> LocalSevenZipAndroidWorker.decodeAllAndRetire(context, lent, password ?: CharArray(0),
                                cancelled, output, limit)
                            Kind.ZIP -> null
                        }
                    }, consume)
                }
            } finally { secret?.fill(0) }
        }

        private fun <T : Any> lend(volumes: List<Copy>, use: (List<ArchiveReadOnlyVolume>) -> T?): T? {
            val opened = mutableListOf<ArchiveReadOnlyVolume>()
            try {
                for (volume in volumes) opened += ArchiveReadOnlyVolume(
                    ParcelFileDescriptor.open(volume.file, ParcelFileDescriptor.MODE_READ_ONLY), volume.size, volume.sha256)
                return use(opened.toList())
            } finally { opened.asReversed().forEach { runCatching { it.descriptor.close() } } }
        }
    }

    /**
     * Joins the volumes of a split ZIP into one private copy, checks every file in it as for any other ZIP, and then
     * gives them to [consume] in one stream, as the isolated workers do for the other kinds.
     */
    fun <T : Any> extractSplit(volumes: List<Copy>, password: CharArray?, budget: Long, stage: LocalZipTransferExtraction.InnerStage,
                               cancelled: () -> Boolean, consume: (LocalArchiveOutputManifest.Manifest, InputStream) -> T?): T? {
        val join = try { SplitZip.join(volumes.map { it.file }, LocalZipTransferExtraction.MAX_FILES) }
            catch (invalid: SplitZip.Invalid) { throw LocalZipTransferExtraction.Refusal(checkNotNull(invalid.message)) }
        return stage.hold(join.size, join::open).use { whole ->
            val members = LocalZipTransferExtraction.decodeAll(whole.file, password, cancelled = cancelled)
                .map { LocalArchiveOutputManifest.Member(it.path, it.size, it.sha256) }
            val size = members.sumOf { it.size }
            if (size > budget) throw LocalZipTransferExtraction.Refusal(tr("common.the_archives_inside_it_hold_too_many",
                "The archives inside it hold too many files or bytes to review together."))
            LocalZipTransferExtraction.withFiles(whole.file, password) { files ->
                if (files.map { it.name } != members.map { it.path }) null
                else SequenceInputStream(object : java.util.Enumeration<InputStream> {
                    private val each = files.iterator()
                    override fun hasMoreElements() = each.hasNext()
                    override fun nextElement() = each.next().let {
                        LocalSingleZipMediaStoreExport.checkedStream(it.open(), it.size, it.crc, cancelled)
                    }
                }).use { consume(LocalArchiveOutputManifest.Manifest(members, size), it) }
            }
        }
    }

    /** The RAR worker accepts printable ASCII only; any other password cannot be this archive's. */
    internal fun rarPassword(password: CharArray?): ByteArray? =
        password?.takeIf { it.size in 1..64 && it.all { char -> char.code in 32..126 } }
            ?.let { typed -> ByteArray(typed.size) { typed[it].code.toByte() } }
}
