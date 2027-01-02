package io.github.gamesbyian.chunks.rpc

import java.net.URI
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message

/** Non-force ruTorrent erasedata integration; never a recursive directory delete. */
internal object RuTorrentDeleteData {
    // Hosted accounts commonly mount /ACCOUNT/rutorrent2/... rather than
    // /rutorrent2/... at the origin. The plugin must stay under the exact
    // authenticated tenant prefix and numbered instance; never guess another
    // mount or fall back to a primary instance for a destructive operation.
    private val mount = Regex("^/(?:[^/]+/)*rutorrent[0-9]{0,3}/plugins/httprpc/action\\.php$")
    fun endpoint(rpc: URI): URI? {
        val raw = rpc.rawPath.orEmpty()
        if (raw.length !in 1..2048 || !mount.matches(raw) ||
            rpc.host.isNullOrBlank() || rpc.rawUserInfo != null ||
            rpc.rawQuery != null || rpc.rawFragment != null ||
            raw.contains("//") || !stableRemoteMountPath(raw)) return null
        // Preserve the raw spelling, including harmless encoded tenant names.
        // Rebuilding with URI's component constructor would double-encode %20.
        val path = raw.removeSuffix("httprpc/action.php") + "erasedata/action.php"
        return URI.create("${rpc.scheme}://${rpc.rawAuthority}$path")
    }

    /** Existing account-specific ruTorrent hooks, never a custom5 convention alone. */
    fun registeredLegacyHooks(value: Any?, principal: String): Boolean {
        if (principal.isBlank()) return false
        val hooks = value as? Map<*, *> ?: return false
        val collect = hooks["erasedata0$principal"] as? String ?: return false
        val finish = hooks["erasedata1$principal"] as? String ?: return false
        if (collect.length !in 1..8192 || finish.length !in 1..8192) return false
        // Legacy ruTorrent registers these only after successful initialization.
        // Read the existing definitions; never install hooks or submit execute.*.
        return collect.contains("d.open=") && collect.contains("custom5=") &&
            collect.contains("f.multicall=") && collect.contains("file.append=") &&
            collect.contains("frozen_path=") && collect.contains("/erasedata/") &&
            finish.contains("custom5=") && finish.contains("/erasedata/fin.sh") &&
            finish.contains("system.pid=") && finish.contains("base_path=") &&
            finish.contains("is_multi_file=")
    }

    /** What rTorrent itself runs when a job is erased. Neither command reads `custom5` or touches payload files. */
    private val builtInErasedHooks = setOf("ui.unfocus_download=", "d.delete_tied=")

    /** Any other command could reach a script, so only these prove that a mark is ignored. */
    fun onlyBuiltInErasedHooks(value: Any?): Boolean = value is Map<*, *> && value.values.all { it in builtInErasedHooks }

    fun legacyBrowserAdapter(script: String): Boolean = script.length <= 150_000 &&
        script.contains("rTorrentStub.prototype.removewithdata") &&
        listOf("d.set_custom5", "d.delete_tied", "d.erase").all(script::contains)

    fun acceptedLegacyResponse(value: Any?): Boolean {
        val results = value as? List<*> ?: return false
        if (results.size != 3) return false
        val values = results.map { (it as? List<*>)?.singleOrNull() }
        return values[0] in listOf("", "1", 1L, 0L, "0") &&
            values.drop(1).all { it == 0L || it == "0" }
    }

    /**
     * A remote directory must be a canonical absolute path before its string
     * can prove filesystem non-overlap. Dot segments, duplicate separators
     * and backslashes could make an apparently disjoint path alias another.
     * Root may be examined as an OTHER job, but is never a safe selected
     * payload deletion destination.
     */
    fun safeDirectory(path: String, allowRoot: Boolean = false): Boolean {
        if (path == "/") return allowRoot
        return path.length in 2..4096 && path.startsWith("/") &&
            '\\' !in path &&
            path.none { it.code < 32 || it.code == 127 } &&
            path.substring(1).split('/').all {
                it.isNotEmpty() && it != "." && it != ".."
            }
    }

    fun safeFilePaths(paths: List<RemoteFile>): Boolean {
        if (paths.isEmpty() || paths.size > 12_000) return false
        val seen = HashSet<String>()
        return paths.all { file ->
            val p = file.path
            p.length in 1..4096 && !p.startsWith('/') && '\\' !in p &&
                p.none { it.code < 32 || it.code == 127 } &&
                p.split('/').all { it.isNotEmpty() && it != "." && it != ".." } &&
                seen.add(p.lowercase(java.util.Locale.ROOT))
        }
    }

    /**
     * For one hash, erasedata returns three XML-RPC command results as
     * JSON, sometimes with a leading void (empty-string) setter result and
     * decimal-string integer results. Its failure sentinel is JSON false.
     * Empty arrays and the wrong scalar count are refused. Keep this parser deliberately limited to the
     * actual accepted response shape: no Android JSON stub in host JVM tests,
     * no HTML, objects, trailers, nested arrays or permissive prefix parsing.
     */
    // rTorrent's setter/delete_tied/erase command results are success zeroes.
    // A three-element JSON array alone is not a successful cleanup receipt:
    // a nonzero or negative command result must not become QueuedForCleanup.
    // Legacy d.set_custom5 may return "" instead of its numeric zero.
    private val zeroThree = Regex("""\[\s*(?:0|"0")\s*,\s*(?:0|"0")\s*,\s*(?:0|"0")\s*\]""")
    private val voidThenZeroes = Regex("""\[\s*""\s*,\s*(?:0|"0")\s*,\s*(?:0|"0")\s*\]""")

    fun acceptedResponse(body: String): Boolean =
        body.length in 5..16384 &&
            (zeroThree.matches(body) || voidThenZeroes.matches(body))

}

/** Accepted queue != verified remote file deletion. */
sealed class RemoteDeleteDataOutcome {
    data object Unsupported : RemoteDeleteDataOutcome()
    data class Refused(val reason: RemoteDeleteRefusal) : RemoteDeleteDataOutcome()
    data class QueuedForCleanup(val hash: String, val sessionRemoved: Boolean = true) : RemoteDeleteDataOutcome()
    data class Partial(val hash: String) : RemoteDeleteDataOutcome()
    data class Uncertain(val hash: String) : RemoteDeleteDataOutcome()
}

/** Fixed, privacy-safe diagnostics. Never include server text, paths or credentials. */
enum class RemoteDeleteRefusal(private val explanationMessage: Message) {
    INVALID_REVIEW(message("rpc.ru_torrent_delete_data.the_reviewed_name_or_directory_is_invalid",
        "The reviewed name or directory is invalid. Refresh this transfer.")),
    TARGET_CHANGED(message("rpc.ru_torrent_delete_data.the_exact_transfers_name_or_directory_changed",
        "The exact transfer's name or directory changed. Refresh and review it again.")),
    INVENTORY_UNAVAILABLE(message("rpc.ru_torrent_delete_data.the_remote_session_inventory_could_not_be",
        "The remote session inventory could not be read. Check the connection and account permissions.")),
    INCOMPLETE_SESSION(message("rpc.ru_torrent_delete_data.complete_session_coverage_could_not_be_confirmed",
        "Complete session coverage could not be confirmed: the view is filtered or its coverage getter is unavailable. Deletion " +
        "cannot safely check for shared files.")),
    FILES_UNAVAILABLE(message("rpc.ru_torrent_delete_data.the_exact_payload_file_list_could_not",
        "The exact payload file list could not be read. Check this transfer in ruTorrent.")),
    UNSAFE_FILES(message("rpc.ru_torrent_delete_data.the_payload_paths_could_not_be_safely",
        "The payload paths could not be safely validated. Inspect this transfer's files in ruTorrent.")),
    SHARED_FILES(message("rpc.ru_torrent_delete_data.another_remote_transfer_shares_these_payload_files",
        "Another remote transfer shares these payload files, or its file mapping could not be verified.")),
    SESSION_CHANGED(message("rpc.ru_torrent_delete_data.the_remote_jobs_or_file_mappings_changed",
        "The remote jobs or file mappings changed during review. Refresh before a new review.")),
    AUTHENTICATION(message("rpc.ru_torrent_delete_data.the_client_rejected_authentication_or_access_reconnect",
        "The client rejected authentication or access. Reconnect this exact profile.")),
    CAPABILITY_RESTRICTED(message("rpc.ru_torrent_delete_data.the_client_restricts_data_deletion_capability_discovery",
        "The client restricts data-deletion capability discovery. Session-only Remove remains available; inspect permissions in " +
        "ruTorrent.")),
    CAPABILITY_UNKNOWN(message("rpc.ru_torrent_delete_data.a_safe_data_deletion_adapter_could_not",
        "A safe data-deletion adapter could not be verified. Recheck client capabilities; session-only Remove remains available.")),
    PLUGIN_METHOD_REFUSED(message("rpc.ru_torrent_delete_data.the_selected_deletion_endpoint_rejected_this_http",
        "The selected deletion endpoint rejected this HTTP method (405). No alternative deletion was attempted.")),
    PLUGIN_UNAVAILABLE(message("rpc.ru_torrent_delete_data.the_rutorrent_erasedata_endpoint_is_unavailable_on",
        "The ruTorrent erasedata endpoint is unavailable on this exact client route."));
    val explanation: String get() = explanationMessage.text
}

enum class RemoteRemovalStage(private val labelMessage: Message) {
    CAPABILITY(message("rpc.ru_torrent_delete_data.checking_this_remote_clients_data_deletion_support",
        "Checking this remote client’s data-deletion support…")),
    TARGET(message("rpc.ru_torrent_delete_data.checking_the_reviewed_transfer", "Checking the reviewed transfer…")),
    SESSION(message("rpc.ru_torrent_delete_data.checking_complete_remote_session_coverage", "Checking complete remote session coverage…")),
    FILES(message("rpc.ru_torrent_delete_data.checking_payload_paths_and_shared_files", "Checking payload paths and shared files…")),
    AUTHORIZATION(message("rpc.ru_torrent_delete_data.checking_access_to_this_clients_deletion_plugin",
        "Checking access to this client's deletion plugin…")),
    SUBMITTING(message("rpc.ru_torrent_delete_data.sending_the_approved_removal_once", "Sending the approved removal once…")),
    VERIFYING(message("rpc.ru_torrent_delete_data.checking_exact_remote_session_after_removal",
        "Checking exact remote session after removal…"));
    val label: String get() = labelMessage.text
}
