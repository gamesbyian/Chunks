package io.github.gamesbyian.chunks.model

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipFile
import io.github.gamesbyian.chunks.l10n.tr

enum class ZipPayloadStatus { VERIFIED_READ_ONLY, BLOCKED }

/**
 * Verification of *actual inflated ZIP payload bytes*, without extracting or
 * creating any output file. Success never grants filesystem write authority.
 */
data class ZipPayloadVerification(
    val status: ZipPayloadStatus,
    val verifiedFiles: Int,
    val actualOutputBytes: Long?,
    val reason: String?
)

object ZipPayloadVerifier {
    const val DEFAULT_MAX_EXPANDED_BYTES: Long = 64L * 1024 * 1024
    const val MAX_ACCEPTED_EXPANDED_BYTES: Long = 1024L * 1024 * 1024

    fun verify(
        stagedZip: File,
        limits: ZipPreflightLimits = ZipPreflightLimits(),
        maxExpandedBytes: Long = DEFAULT_MAX_EXPANDED_BYTES,
        cancelled: () -> Boolean = { false }
    ): ZipPayloadVerification =
        observe(stagedZip, limits, maxExpandedBytes, cancelled = cancelled).payload

    internal data class Observation(
        val inventory: ZipPreflightResult,
        val payload: ZipPayloadVerification,
        val memberDigests: Map<String, String>
    )

    /**
     * Observe the staged file once for its inventory and expanded bytes.
     * A publisher may capture digests from the same verified inflation to
     * witness its later write and independent destination readback.
     */
    internal fun observe(
        stagedZip: File,
        limits: ZipPreflightLimits = ZipPreflightLimits(),
        maxExpandedBytes: Long = DEFAULT_MAX_EXPANDED_BYTES,
        maxInputBytes: Long = ZipArchiveInventory.DEFAULT_MAX_INPUT_BYTES,
        cancelled: () -> Boolean = { false },
        captureMemberDigests: Boolean = false
    ): Observation {
        require(maxExpandedBytes in 1..MAX_ACCEPTED_EXPANDED_BYTES) {
            tr("model.zip_payload_verifier.invalid_streamed_verification_byte_budget", "Invalid streamed verification byte budget")
        }
        val inventory = ZipArchiveInventory.inspect(stagedZip, limits, maxInputBytes)
        val digests = if (captureMemberDigests) mutableMapOf<String, String>() else null
        val payload = verifyMembers(stagedZip, inventory, limits, maxExpandedBytes, cancelled, digests)
        return Observation(inventory, payload,
            if (payload.status == ZipPayloadStatus.VERIFIED_READ_ONLY) digests.orEmpty() else emptyMap())
    }

    private fun verifyMembers(
        stagedZip: File,
        preview: ZipPreflightResult,
        limits: ZipPreflightLimits,
        maxExpandedBytes: Long,
        cancelled: () -> Boolean,
        digests: MutableMap<String, String>?
    ): ZipPayloadVerification {
        if (preview.status == ZipPreflightStatus.BLOCKED)
            return blocked(preview.reasons.firstOrNull() ?: tr("model.zip_payload_verifier.archive_metadata_is_unsafe",
                "Archive metadata is unsafe"))
        if (preview.declaredOutputBytes != null && preview.declaredOutputBytes > maxExpandedBytes)
            return blocked(tr("model.zip_payload_verifier.declared_zip_output_exceeds_the_streamed_verification",
                "Declared ZIP output exceeds the streamed verification budget"))

        return try {
            ZipFile(stagedZip).use verification@ { zip ->
                val buffer = ByteArray(32 * 1024)
                val digest = if (digests != null) MessageDigest.getInstance("SHA-256") else null
                var files = 0
                var total = 0L
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    // Refuse missing checksums and sizes; silent partial verification
                    // would be worse than reporting a bounded unsupported archive.
                    if (entry.size < 0 || entry.crc < 0 || entry.compressedSize < 0)
                        return@verification blocked(tr("model.zip_payload_verifier.zip_member_has_unknown_size_or_crc",
                            "ZIP member has unknown size or CRC"))
                    files++
                    if (files > limits.maxEntries)
                        return@verification blocked(tr("model.zip_payload_verifier.zip_file_count_exceeds_verification_limit",
                            "ZIP file count exceeds verification limit"))
                    var actual = 0L
                    val crc = CRC32()
                    zip.getInputStream(entry).use { stream ->
                        while (true) {
                            if (cancelled() || Thread.currentThread().isInterrupted)
                                return@verification blocked(tr("model.zip_payload_verifier.zip_verification_was_interrupted",
                                    "ZIP verification was interrupted"))
                            val count = stream.read(buffer)
                            if (count < 0) break
                            if (count == 0) return@verification blocked(tr("model.zip_payload_verifier.zip_stream_made_no_progress",
                                "ZIP stream made no progress"))
                            if (count.toLong() > maxExpandedBytes - total)
                                return@verification blocked(tr("model.zip_payload_verifier.actual_zip_expansion_exceeded_byte_budget",
                                    "Actual ZIP expansion exceeded byte budget"))
                            if (count.toLong() > maxExpandedBytes - actual)
                                return@verification blocked(tr("model.zip_payload_verifier.zip_member_exceeded_verification_byte_budget",
                                    "ZIP member exceeded verification byte budget"))
                            total += count
                            actual += count
                            crc.update(buffer, 0, count)
                            digest?.update(buffer, 0, count)
                            val compressed = entry.compressedSize
                            if (compressed == 0L && actual > 0L ||
                                compressed > 0L && (actual / compressed > limits.maxRatio ||
                                    actual / compressed == limits.maxRatio &&
                                    actual % compressed > 0L))
                                return@verification blocked(tr("model.zip_payload_verifier.actual_zip_member_expansion_ratio_exceeded_limit",
                                    "Actual ZIP member expansion ratio exceeded limit"))
                        }
                    }
                    if (actual != entry.size)
                        return@verification blocked(tr("model.zip_payload_verifier.zip_member_actual_output_size_differs_from",
                            "ZIP member actual output size differs from its header"))
                    if (crc.value != entry.crc)
                        return@verification blocked(tr("model.zip_payload_verifier.zip_member_crc_mismatch", "ZIP member CRC mismatch"))
                    if (digest != null) digests?.put(entry.name, digest.digest().toHexString())
                }
                if (files != preview.fileCount)
                    return@verification blocked(tr("model.zip_payload_verifier.zip_file_inventory_changed_during_verification",
                        "ZIP file inventory changed during verification"))
                ZipPayloadVerification(ZipPayloadStatus.VERIFIED_READ_ONLY, files, total, null)
            }
        } catch (_: IOException) {
            blocked(tr("model.zip_payload_verifier.zip_data_was_unreadable_or_incomplete", "ZIP data was unreadable or incomplete"))
        } catch (_: SecurityException) {
            blocked(tr("model.zip_payload_verifier.zip_file_read_permission_was_denied", "ZIP file read permission was denied"))
        }
    }

    private fun blocked(reason: String): ZipPayloadVerification =
        ZipPayloadVerification(ZipPayloadStatus.BLOCKED, 0, null, reason)
}
