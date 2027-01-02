package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.l10n.tr

/**
 * Where the reviewed files of each transfer are, and how far that is settled. A reattached, renamed or moved layout
 * goes from pending to durable in steps, and every step that fails must leave the transfer unable to start, with both
 * its old and its new files reserved. Those steps are decided here; the engine does the native work and the saving
 * between them, and calls this under its own monitor.
 */
internal class LocalFileLayouts(states: LocalRegistrationStates, private val problems: LocalStartProblems) {
    val needsCheck = tr("engine.local_torrent_engine.reattached_files_need_a_complete_recheck_files",
        "Reattached files need a complete Recheck files before Start")
    val savingUnconfirmed = tr("engine.local_torrent_engine.saving_the_reattachment_did_not_confirm_restart",
        "Saving the reattachment did not confirm. Restart the app's engine before using this transfer; its old and new file layouts " +
        "both stay reserved until then.")
    val filesChanged = tr("engine.local_torrent_engine.a_reattached_file_is_no_longer_the",
        "A reattached file is no longer the file that was checked. Start is blocked. Review the file layout in Details.")

    /** Committed reviewed layouts. A transfer without one uses the names its torrent declares. */
    private val current = states.map<LocalRetainedFileMap.Record>(LocalRegistrationStates.Ends.WITH_HANDLE, fence = true)
    /** The files no longer match the review: read-only until a recovery choice. */
    private val unresolved: MutableSet<String> = states.set(LocalRegistrationStates.Ends.WITH_JOB, fence = true)
    /** A layout's save did not confirm: fenced from snapshots, Start and Remove until restart. */
    private val indeterminate: MutableSet<String> = states.set(LocalRegistrationStates.Ends.WITH_SESSION)
    /** Confirmed by a check, and being saved and read back. Nothing else may change the transfer until then. */
    private val staged = states.map<LocalRetainedFileMap.Record>(LocalRegistrationStates.Ends.WITH_SESSION)
    /** Only a save promotion of an already admitted pending layout can recover without replacing the native handle. */
    private val readbackOwners = states.map<LocalFolderOwner>(LocalRegistrationStates.Ends.WITH_SESSION)

    fun pendingReadbacks(): Map<String, LocalFolderOwner> = readbackOwners.toMap()

    fun restoredPending(key: String, owner: LocalFolderOwner) {
        if (problems[key] != savingUnconfirmed || !readbackOwners.remove(key, owner)) return
        indeterminate.remove(key)
        holdForCheck(key)
    }

    operator fun get(key: String): LocalRetainedFileMap.Record? = current[key]
    fun isStaged(key: String) = staged.containsKey(key)
    fun staged(key: String): LocalRetainedFileMap.Record? = staged[key]
    fun isIndeterminate(key: String) = key in indeterminate
    fun isUnresolved(key: String) = key in unresolved
    /** Some snapshot may hold either layout, so nothing may rely on one of them. */
    fun isUnsettled(key: String) = key in indeterminate || staged.containsKey(key)
    /** No transfer has a layout in doubt, so the files of all of them are known. */
    val allSettled: Boolean get() = unresolved.isEmpty() && indeterminate.isEmpty() && staged.isEmpty()

    /** Transfers that save nothing until a restart reads which layout is theirs. */
    val indeterminateCount: Int get() = indeterminate.size

    /** Why [key]'s layout forbids a start or a change, before its files are looked at. */
    fun problem(key: String): String? = when {
        isUnsettled(key) -> savingUnconfirmed
        key in unresolved -> filesChanged
        else -> null
    }

    /** A saved transfer was admitted with [record], or with the declared names. */
    fun admit(key: String, record: LocalRetainedFileMap.Record?) { if (record != null) current[key] = record else current.remove(key) }

    fun stage(key: String, record: LocalRetainedFileMap.Record) = record.also { staged[key] = it }

    /** [record] is durable and its files still match. */
    fun commit(key: String, record: LocalRetainedFileMap.Record): Boolean {
        if (!staged.remove(key, record)) return false
        current[key] = record
        return true
    }

    /** [record] is durable, but the transfer it was for has been replaced. */
    fun abandon(key: String, record: LocalRetainedFileMap.Record) { staged.remove(key, record) }

    /** [record] is durable, but other files hold its names now: it does not start, now or after a restart. */
    fun commitUnresolved(key: String, record: LocalRetainedFileMap.Record) {
        staged.remove(key)
        current[key] = record
        unresolve(key)
    }

    fun unresolve(key: String) {
        unresolved += key
        problems[key] = filesChanged
    }

    /** The same files returned and were checked again. Only this reason for not starting ends. */
    fun resolve(key: String) {
        unresolved.remove(key)
        problems.remove(key, filesChanged)
    }

    /** Another layout replaces the unresolved one; what forbids its start is decided when it is admitted. */
    fun forgetUnresolved(key: String) { unresolved.remove(key) }

    /** The folder is about to change. Every save from here on must keep Start held until a fresh check. */
    fun moving(key: String, record: LocalRetainedFileMap.Record) {
        current[key] = record.moved()
        unresolved += key
    }

    /** Saving threw, which does not prove that nothing was saved. Both layouts stay until a restart reads which it is. */
    fun saveFailed(key: String) {
        indeterminate += key
        problems[key] = savingUnconfirmed
    }

    /** As [saveFailed], for the exact [record] that was staged; another one is left alone. Always false, as the answer. */
    fun saveFailed(key: String, record: LocalRetainedFileMap.Record, owner: LocalFolderOwner? = null): Boolean {
        if (staged[key] !== record) return false
        indeterminate += key
        staged.remove(key)
        val previous = current[key]
        if (owner != null && previous != null && !previous.verified && previous.prior != null &&
            previous.map == record.map && previous.identities == record.identities) readbackOwners[key] = owner
        problems[key] = savingUnconfirmed
        return false
    }

    fun holdForCheck(key: String) { problems[key] = needsCheck }
    fun checked(key: String) { if (awaitsCheck(key)) problems.remove(key) }
    fun awaitsCheck(key: String) = problems[key] == needsCheck
    fun waitsForFiles(key: String) = problems[key] == filesChanged
}
