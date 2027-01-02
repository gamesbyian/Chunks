package io.github.gamesbyian.chunks.model

import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Move Transfer between the local device engine and one rTorrent account, or between
 * any two exact clients that share the typed Copy workflow, moves the
 * torrent **job**, never downloaded files (owner contract,
 * docs/CROSS-ENGINE-TRANSFER-JOBS.md):
 *
 * 1. The user starts a Move; the existing reviewed Add handoff opens on the
 *    destination. Nothing is removed.
 * 2. A fresh exact-infohash observation on the destination verifies the new job.
 * 3. A *separate* confirmation removes only the source job (local: session
 *    removal keeping files; rTorrent: guarded d.erase). The stage is journaled
 *    before that mutation, so a crash or lost reply becomes UNCERTAIN and is
 *    resolved by observation, never by an automatic repeat.
 *
 * Source payload is never transferred, modified or deleted by this flow.
 */
internal object TransferMove {
    /** A closed or changed review cannot retire a reminder after the second independent read. */
    fun mayClearUncertainReminder(
        expected: Record,
        savedNow: Record?,
        selectedScopeDigest: String?,
        sourceNow: Observation
    ): Boolean = expected.stage == Stage.SOURCE_REMOVAL_UNCERTAIN &&
        selectedScopeDigest == expected.serverScopeDigest && savedNow == expected && sourceNow == Observation.Absent

    enum class Direction {
        LOCAL_TO_SERVER, SERVER_TO_LOCAL,
        /** Two exact clients named by [Record.serverScopeDigest] (source) and [Record.targetScopeDigest]. */
        CLIENT_TO_CLIENT
    }

    enum class Stage {
        /** Handoff opened; destination job not yet observed. */
        AWAITING_TARGET,
        /** Destination job observed by exact infohash; source untouched. */
        TARGET_VERIFIED,
        /** Journaled immediately before the one source-removal request. */
        SOURCE_REMOVAL_REQUESTED,
        /** The removal outcome is unknown; only observation may resolve it. */
        SOURCE_REMOVAL_UNCERTAIN
    }

    data class Record(
        val direction: Direction,
        val infoHash: String,
        val name: String,
        /** Opaque digest of the rTorrent endpoint + account, or of the source client; never the URL itself. */
        val serverScopeDigest: String,
        /** Host only, empty for a client-to-client Move; for "connect to …" guidance. */
        val serverLabel: String,
        val stage: Stage,
        /** Local-only native Add generation captured before destination handoff. */
        val sourceReviewToken: String? = null,
        /** Remote-only original save directory; never a command or deletion path. */
        val sourceDirectory: String? = null,
        /** Client-to-client only: opaque digest of the exact destination client. */
        val targetScopeDigest: String? = null
    ) {
        /** The complete identity of a v2 or hybrid job Move; null for a v1 Move. */
        val fullIdentity: TorrentIdentity? get() =
            if (Regex("[0-9a-f]{40}").matches(infoHash)) null else fullIdentityOf(infoHash)

        /** Whether an inventory lists anything this record's job could be. Conservative for full identities. */
        fun listedIn(hashes: Set<String>): Boolean = infoHash in hashes || fullIdentity?.let { id ->
            listOfNotNull(id.v1, id.v2, id.v2?.take(40)).any(hashes::contains)
        } == true

        init {
            require(Regex("[0-9a-f]{40}").matches(infoHash) ||
                (direction == Direction.CLIENT_TO_CLIENT && fullIdentityOf(infoHash)?.storedIdentity() == infoHash)) {
                tr("model.transfer_move.move_needs_an_exact_identity", "Move needs an exact identity")
            }
            require(Regex("[0-9a-f]{64}").matches(serverScopeDigest)) { tr("model.transfer_move.invalid_server_scope",
                "Invalid server scope") }
            require(sourceReviewToken == null ||
                Regex("[A-Za-z0-9:.-]{1,120}").matches(sourceReviewToken)) {
                tr("model.transfer_move.invalid_original_local_transfer_identity", "Invalid original local transfer identity")
            }
            require((direction == Direction.CLIENT_TO_CLIENT) == (targetScopeDigest != null)) {
                tr("model.transfer_move.only_a_client_to_client_move_names", "Only a client-to-client Move names its destination client")
            }
            require(targetScopeDigest == null || (targetScopeDigest != serverScopeDigest &&
                Regex("[0-9a-f]{64}").matches(targetScopeDigest))) { tr("model.transfer_move.invalid_destination_scope",
                    "Invalid destination scope") }
            require(sourceDirectory == null || (sourceDirectory.startsWith("/") &&
                sourceDirectory.length <= 4096 &&
                sourceDirectory.none { it.isISOControl() })) {
                tr("model.transfer_move.invalid_original_rtorrent_save_directory", "Invalid original rTorrent save directory")
            }
        }

        fun encode(): String {
            val legacy = sourceReviewToken == null && sourceDirectory == null
            val fields = listOf(
                if (targetScopeDigest != null) "v4" else if (legacy) "v1" else "v3",
                direction.name, infoHash, serverScopeDigest, stage.name,
                escape(serverLabel), escape(name)
            )
            // Tilde cannot be a native token or absolute directory. Keep the
            // last field unambiguous even on decoders that trim empty lines.
            val source = listOf(escape(sourceReviewToken ?: "~"), escape(sourceDirectory ?: "~"))
            return (if (targetScopeDigest != null)
                fields + source + targetScopeDigest
                else if (legacy) fields else fields + source)
                .joinToString("\n")
        }
    }

    private fun fullIdentityOf(value: String): TorrentIdentity? =
        if (Regex("[0-9a-f]{64}").matches(value)) TorrentIdentity(null, value)
        else TorrentIdentity.decode(value)?.takeIf { it.v1 != null && it.v2 != null }

    sealed class Observation {
        object Present : Observation()
        object Absent : Observation()
        /** Could not observe (not connected, engine stopped, read failed). */
        object Unknown : Observation()
    }

    sealed class Next {
        data class Save(val record: Record, val message: String) : Next()
        /** The Move is finished or abandoned: forget the journal entry. */
        data class Done(val message: String) : Next()
        data class Keep(val message: String) : Next()
    }

    fun start(direction: Direction, infoHash: String, name: String,
              serverScopeDigest: String, serverLabel: String,
              sourceReviewToken: String? = null, sourceDirectory: String? = null): Record =
        Record(direction, infoHash.lowercase(Locale.ROOT), name.take(2048),
            serverScopeDigest, serverLabel.take(253), Stage.AWAITING_TARGET,
            sourceReviewToken, sourceDirectory)

    /**
     * The journal's local source must still be the original native handle.
     * A legacy v1 Move did not record a generation and can only be cancelled
     * and restarted before a source Remove. A fresh same-hash Add is never
     * consent to remove the older journal's job.
     *
     * rTorrent source removal remains separately checked by its own
     * exact-hash/name/path preflight; there is no local-native token there.
     */
    /** A legacy journal without source provenance must not reach a Remove command. */
    fun hasReviewedSourceIdentity(record: Record): Boolean = when (record.direction) {
        Direction.LOCAL_TO_SERVER -> record.sourceReviewToken != null
        Direction.SERVER_TO_LOCAL -> record.sourceDirectory != null
        // Finishing always reads the source again and asks about that exact job.
        Direction.CLIENT_TO_CLIENT -> true
    }

    fun sourceIdentityMatches(record: Record, currentName: String, currentToken: String?,
                              currentDirectory: String? = null): Boolean =
        // rTorrent's adapter bounds names at 2048. At that exact limit
        // the server name might be truncated, so its suffix is unobservable.
        // Never authorize a destructive source-job mutation on that ambiguity.
        currentName.isNotBlank() && currentName.length < 2048 &&
            record.name == currentName && when (record.direction) {
            Direction.LOCAL_TO_SERVER ->
                record.sourceReviewToken != null &&
                    record.sourceReviewToken == currentToken
            Direction.SERVER_TO_LOCAL ->
                // The rTorrent adapter caps directories at 4096. At the
                // boundary a longer path may have been truncated.
                record.sourceDirectory != null &&
                    currentDirectory != null &&
                    currentDirectory.length < 4096 &&
                    record.sourceDirectory == currentDirectory
            // Says whether the job still looks as it did when it was copied. Not removal authority:
            // names settle with metadata, folders move, and local registrations end with the process.
            Direction.CLIENT_TO_CLIENT -> record.sourceDirectory == currentDirectory
        }

    /** A process death mid-removal leaves REQUESTED: treat it as unknown. */
    fun recovered(record: Record): Record =
        if (record.stage == Stage.SOURCE_REMOVAL_REQUESTED)
            record.copy(stage = Stage.SOURCE_REMOVAL_UNCERTAIN) else record

    fun onTargetObserved(record: Record, seen: Observation): Next = when {
        record.stage != Stage.AWAITING_TARGET && record.stage != Stage.TARGET_VERIFIED ->
            Next.Keep(tr("model.transfer_move.resolve_the_earlier_removal_first", "Resolve the earlier removal first."))
        seen == Observation.Present -> Next.Save(record.copy(stage = Stage.TARGET_VERIFIED),
            tr("model.transfer_move.the_new_job_is_on_the_you",
                "The new job is on the {destination}. You can now remove the original job.",
                destination(record)))
        seen == Observation.Absent -> Next.Save(record.copy(stage = Stage.AWAITING_TARGET),
            tr("model.transfer_move.not_on_the_yet_finish_its_add",
                "Not on the {destination} yet. Finish its Add review first; nothing was removed.",
                destination(record)))
        else -> Next.Keep(tr("model.transfer_move.chunks_could_not_check_the_nothing_was",
            "Chunks could not check the {destination}. Nothing was removed.",
            destination(record)))
    }

    /**
     * Must be persisted before the removal request. Requires the target to be
     * re-observed as present immediately beforehand (fresh preflight).
     */
    fun beginRemoval(record: Record, targetNow: Observation): Next = when {
        record.stage != Stage.TARGET_VERIFIED -> Next.Keep(tr("model.transfer_move.check_the_first",
            "Check the {destination} first.",
            destination(record)))
        !hasReviewedSourceIdentity(record) ->
            Next.Keep(tr("model.transfer_move.the_move_predates_original_source_identity_tracking",
                "The Move predates original-source identity tracking. Cancel and restart it; no Remove was sent."))
        targetNow != Observation.Present -> Next.Save(record.copy(stage = Stage.AWAITING_TARGET),
            tr("model.transfer_move.the_new_job_is_no_longer_confirmed",
                "The new job is no longer confirmed on the {destination}. The original job was kept.",
                destination(record)))
        else -> Next.Save(record.copy(stage = Stage.SOURCE_REMOVAL_REQUESTED), tr("model.transfer_move.removing_the_original_job",
            "Removing the original job…"))
    }

    /** [sourceAfter] is a fresh observation of the source after the request. */
    fun onRemovalResult(record: Record, sourceAfter: Observation): Next = when (sourceAfter) {
        Observation.Absent -> Next.Done(doneMessage(record))
        Observation.Present -> Next.Save(record.copy(stage = Stage.SOURCE_REMOVAL_UNCERTAIN),
            tr("model.transfer_move.the_original_job_is_still_listed_it",
                "The original job is still listed. It may be removed shortly; check again before deciding."))
        Observation.Unknown -> Next.Save(record.copy(stage = Stage.SOURCE_REMOVAL_UNCERTAIN),
            tr("model.transfer_move.chunks_could_not_confirm_whether_the_original",
                "Chunks could not confirm whether the original job was removed. Check again; nothing will be retried automatically."))
    }

    /** The source client refused before anything was sent, so the removal is still to be decided, not in doubt. */
    fun onRemovalRefused(record: Record, reason: String): Next =
        Next.Save(record.copy(stage = Stage.TARGET_VERIFIED), reason)

    /**
     * Resolve UNCERTAIN by observation only. If the source is still present,
     * the user may confirm removal again, because a fresh observation (not a
     * missing reply) shows the job exists: that is not a blind retry.
     */
    fun onSourceObserved(record: Record, seen: Observation): Next = when {
        record.stage != Stage.SOURCE_REMOVAL_UNCERTAIN -> Next.Keep("")
        seen == Observation.Absent -> Next.Done(doneMessage(record))
        seen == Observation.Present -> Next.Save(record.copy(stage = Stage.TARGET_VERIFIED),
            tr("model.transfer_move.the_original_job_is_still_there_recheck",
                "The original job is still there. Recheck the destination before removing it again."))
        else -> Next.Keep(tr("model.transfer_move.still_unable_to_check_the_original_job",
            "Still unable to check the original job. Nothing was changed."))
    }

    fun destination(record: Record) = when (record.direction) {
        Direction.LOCAL_TO_SERVER -> tr("common.remote_client_2", "remote client")
        Direction.SERVER_TO_LOCAL -> "local"
        Direction.CLIENT_TO_CLIENT -> tr("model.transfer_move.destination_client", "destination client")
    }

    private fun doneMessage(record: Record) =
        if (record.direction == Direction.CLIENT_TO_CLIENT)
            tr("model.transfer_move.moved_the_job_now_lives_on_the",
                "Moved: the job now lives on the destination client. Downloaded files remain on the original client and still use its " +
                "storage.")
        else if (record.direction == Direction.LOCAL_TO_SERVER)
            tr("model.transfer_move.moved_the_job_now_lives_on_the_2",
                "Moved: the job now lives on the remote client. Downloaded files remain on this device and still use its storage.")
        else tr("model.transfer_move.moved_the_job_now_lives_on_this",
            "Moved: the job now lives on this device. Downloaded files remain on the remote client and still use its storage.")

    fun decode(text: String): Record? = try {
        val parts = text.split('\n')
        val hasSourceToken = parts.size == 8 && parts[0] == "v2"
        val hasBoundSource = parts.size == 9 && parts[0] == "v3"
        val hasTarget = parts.size == 10 && parts[0] == "v4"
        require((parts.size == 7 && parts[0] == "v1") || hasSourceToken || hasBoundSource || hasTarget)
        val token = if (hasSourceToken) unescape(parts[7]) else if (hasBoundSource || hasTarget)
            unescape(parts[7]).takeUnless { it == "~" } else null
        val directory = if (hasBoundSource || hasTarget)
            unescape(parts[8]).takeUnless { it == "~" } else null
        recovered(Record(Direction.valueOf(parts[1]), parts[2], unescape(parts[6]), parts[3],
            unescape(parts[5]), Stage.valueOf(parts[4]), token, directory,
            if (hasTarget) parts[9] else null))
    } catch (_: Exception) { null }

    private fun escape(value: String) = value.replace("\\", "\\\\").replace("\n", "\\n")
    private fun unescape(value: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\') {
                // Only the encoder's newline and literal-backslash escapes
                // exist. Accepting arbitrary \x silently DROPPED the slash,
                // potentially making a damaged Move journal match a different
                // original name/Place before a destructive source-job erase.
                // Keep its ciphertext/private preference entry untouched;
                // decode() returns null and the Move must be reconciled.
                require(i + 1 < value.length) { tr("model.transfer_move.truncated_move_journal_escape", "Truncated Move journal escape") }
                out.append(when (value[i + 1]) {
                    'n' -> '\n'
                    '\\' -> '\\'
                    else -> throw IllegalArgumentException(tr("model.transfer_move.unknown_move_journal_escape",
                        "Unknown Move journal escape"))
                })
                i += 2
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }
}
