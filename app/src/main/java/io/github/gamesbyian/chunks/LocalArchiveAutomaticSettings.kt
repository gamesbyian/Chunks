package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.model.CollectionMembershipRules
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.security.MessageDigest

/**
 * A saved, revocable approval for every Local transfer it covers, now and later. It names an exact
 * folder on this device or a collection the person assigns; nothing inferred from a name can match.
 */
internal sealed interface LocalArchiveRule {
    val encoded: String

    /** Whether the transfer is in this folder or collection now. */
    fun covers(context: Context, savePath: String, recordIdentity: String): Boolean = when (this) {
        is Place -> inside(savePath, root)
        is Collection -> try {
            TransferCollectionStore(context).readForEdit(TransferCollectionStore.LOCAL_ENGINE_SCOPE, recordIdentity)
                .any { it.equals(name, ignoreCase = true) }
        } catch (_: RuntimeException) { false } // Unreadable membership covers nothing.
    }

    /** Bound to the folder as approved, so another card or a relocated Place needs its own rule. */
    data class Place(val kind: LocalPlaceKind, val root: String) : LocalArchiveRule {
        override val encoded get() = "place:${kind.key}:$root"
    }

    data class Collection(val name: String) : LocalArchiveRule {
        override val encoded get() = "collection:$name"
    }

    companion object {
        fun decode(value: String): LocalArchiveRule? {
            val rest = value.substringAfter(':')
            val rule = when (value.substringBefore(':')) {
                "place" -> LocalPlaceKind.fromKey(rest.substringBefore(':'))
                    ?.let { Place(it, rest.substringAfter(':')) }?.takeIf { exactFolder(it.root) }
                "collection" -> Collection(rest).takeIf { CollectionMembershipRules.cleanName(rest) == rest }
                else -> null
            }
            return rule?.takeIf { it.encoded == value }
        }

        /** An absolute path with no relative or empty parts, so a prefix test cannot escape it. */
        internal fun exactFolder(path: String): Boolean = path.length in 2..4096 && path.startsWith('/') &&
            '\u0000' !in path && path.drop(1).split('/').none { it.isEmpty() || it == "." || it == ".." }

        internal fun inside(folder: String, root: String): Boolean =
            exactFolder(folder) && exactFolder(root) && (folder == root || folder.startsWith("$root/"))
    }
}

/** Saved timing preferences, one-process consent for an exact native Local registration, and saved rules. */
internal class LocalArchiveAutomaticSettings(context: Context) {
    private val app = context.applicationContext
    private val store = context.applicationContext.getSharedPreferences("local-archive-automatic",
        Context.MODE_PRIVATE)

    data class Values(val enabled: Boolean = false, val early: Boolean = false, val nested: Boolean = false,
                      /** RAR and 7z archives inside ZIPs: a choice of its own, never implied by [nested]. */
                      val nestedSets: Boolean = false) {
        fun allows(review: LocalArchiveInventory.Review) =
            enabled && (early || (review.allFilesVerified && review.torrentProgressPpm == 1_000_000))
    }

    class Approval internal constructor(
        val values: Values, internal val key: String, internal val generation: Any,
        /** Null for the transfer's own approval. A rule is checked again at each use. */
        internal val rule: LocalArchiveRule? = null, internal val covered: () -> Boolean = { true }
    )

    /** How one exact transfer is allowed, if at all. */
    data class Consent(val direct: Boolean, val rule: LocalArchiveRule?, val excluded: Boolean) {
        val allowed get() = direct || (rule != null && !excluded)
    }

    /**
     * Admission for one exact Local transfer under the current timing settings. [recordIdentity] is its
     * verified private-record owner; without one no saved rule applies.
     */
    fun automaticApproval(
        infoHash: String, savePath: String, nativeToken: String, full: TorrentIdentity? = null,
        recordIdentity: String? = null
    ): Approval? {
        val key = approvalKey(infoHash, savePath, full) ?: return null
        return synchronized(writes) {
            val values = read()
            if (!values.enabled) return@synchronized null
            val rule = if (registrations[key] == nativeToken) null else {
                if (nativeToken.isBlank() || excluded(key)) return@synchronized null
                coveringRule(savePath, recordIdentity) ?: return@synchronized null
            }
            val generation = activeApprovals[key] ?: Any().also { activeApprovals = activeApprovals + (key to it) }
            Approval(values, key, generation, rule) { rule == null || covers(rule, key, savePath, recordIdentity) }
        }
    }

    fun consent(infoHash: String, savePath: String, nativeToken: String, full: TorrentIdentity?,
                recordIdentity: String?): Consent {
        val key = approvalKey(infoHash, savePath, full) ?: return Consent(false, null, false)
        return synchronized(writes) {
            Consent(registrations[key] == nativeToken, coveringRule(savePath, recordIdentity), excluded(key))
        }
    }

    /**
     * The transfer's own switch. Off also keeps a covering rule away from this exact transfer and folder,
     * across restarts; on lifts that before asking for a registration approval.
     */
    fun setConsent(infoHash: String, savePath: String, nativeToken: String, allowed: Boolean, full: TorrentIdentity?,
                   recordIdentity: String?, reviewedEpoch: Any): Boolean {
        val key = approvalKey(infoHash, savePath, full) ?: return false
        return synchronized(writes) {
            if (reviewedEpoch !== epoch.value) return@synchronized false
            val covered = coveringRule(savePath, recordIdentity) != null
            if (allowed) {
                val excluded = exclusions() ?: return@synchronized false
                if (key in excluded && !storeExclusions(excluded, excluded - key)) return@synchronized false
                covered || setApproved(infoHash, savePath, nativeToken, true, full, reviewedEpoch)
            } else {
                if (!setApproved(infoHash, savePath, nativeToken, false, full, reviewedEpoch)) return@synchronized false
                activeApprovals = activeApprovals - key
                if (!covered) return@synchronized true
                val excluded = exclusions() ?: return@synchronized false
                if (key in excluded && heldExclusions == null) return@synchronized true
                val next = excluded + key
                next.size <= MAX_EXCLUSIONS && storeExclusions(excluded, next)
            }
        }
    }

    /** Saved rules in a stable order. An unreadable or unconfirmed list grants nothing. */
    fun rules(): List<LocalArchiveRule> = synchronized(writes) {
        if (rulesUnconfirmed) return@synchronized emptyList()
        val stored = stringSet(RULES)?.takeIf { it.size <= MAX_RULES } ?: return@synchronized emptyList()
        decodedRules?.takeIf { it.encoded == stored }?.let { return@synchronized it.rules }
        val rules = stored.map { LocalArchiveRule.decode(it) ?: return@synchronized emptyList() }
            .sortedBy { it.encoded }
        RuleObservation(stored.toSet(), java.util.Collections.unmodifiableList(rules)).also { decodedRules = it }.rules
    }

    /** Adding never revives a retired grant; removing one retires every grant already handed out. */
    fun setRule(rule: LocalArchiveRule, present: Boolean, reviewedEpoch: Any = revocation): Boolean {
        if (LocalArchiveRule.decode(rule.encoded) != rule) return false
        return synchronized(writes) {
            if (reviewedEpoch !== epoch.value) return@synchronized false
            if (!present) activeApprovals = emptyMap()
            val before = rules().mapTo(LinkedHashSet()) { it.encoded }
            val after = if (present) before + rule.encoded else before - rule.encoded
            if (after.size > MAX_RULES) return@synchronized false
            val saved = store(RULES, after)
            rulesUnconfirmed = !saved
            saved
        }
    }

    private fun coveringRule(savePath: String, recordIdentity: String?): LocalArchiveRule? =
        if (recordIdentity == null) null else rules().firstOrNull { matches(it, savePath, recordIdentity) }

    private fun covers(rule: LocalArchiveRule, key: String, savePath: String, recordIdentity: String?): Boolean =
        recordIdentity != null && synchronized(writes) { !excluded(key) && rule in rules() } && matches(rule, savePath, recordIdentity)

    private fun matches(rule: LocalArchiveRule, savePath: String, recordIdentity: String): Boolean =
        rule.covers(app, savePath, recordIdentity)

    private fun excluded(key: String): Boolean = stringSet(EXCLUSIONS)?.let {
        it.size > MAX_EXCLUSIONS || key in it || heldExclusions?.contains(key) == true
    } ?: true

    private fun exclusions(): Set<String>? = stringSet(EXCLUSIONS)?.takeIf { it.size <= MAX_EXCLUSIONS }?.let {
        heldExclusions?.plus(it) ?: it
    }

    /** On a failed commit, keep both sets of refusals until an explicit edit is durably confirmed. */
    private fun storeExclusions(previous: Set<String>, next: Set<String>): Boolean {
        val saved = store(EXCLUSIONS, next)
        heldExclusions = if (saved) null else previous + next
        return saved
    }

    private fun stringSet(name: String): Set<String>? =
        try { store.getStringSet(name, null).orEmpty() } catch (_: ClassCastException) { null }

    private fun store(name: String, values: Set<String>): Boolean = try {
        store.edit().putStringSet(name, values).commit() && stringSet(name) == values
    } catch (_: RuntimeException) { false }

    /** A retired approval cannot regain authority when the same setting is enabled again. */
    fun stillApproved(approval: Approval): Boolean {
        if (activeApprovals[approval.key] !== approval.generation) return false
        if (approval.covered()) return activeApprovals[approval.key] === approval.generation
        synchronized(writes) {
            if (activeApprovals[approval.key] === approval.generation) activeApprovals = activeApprovals - approval.key
        }
        return false
    }

    fun read(): Values = synchronized(writes) {
        if (timingUnconfirmed) return@synchronized Values()
        try {
            val snapshot = store.all
            Values(snapshot[ENABLED] == true, snapshot[EARLY] == true, snapshot[NESTED] == true,
                snapshot[NESTED_SETS] == true)
        } catch (_: RuntimeException) { Values() }
    }

    fun save(values: Values): Boolean = synchronized(writes) {
        activeApprovals = emptyMap()
        val saved = try {
            store.edit().putBoolean(ENABLED, values.enabled).putBoolean(EARLY, values.early)
                .putBoolean(NESTED, values.nested).putBoolean(NESTED_SETS, values.nestedSets).commit()
        } catch (_: RuntimeException) { false }
        timingUnconfirmed = !saved
        saved
    }

    /** No consent from a retired native registration transfers to the next registration. */
    fun approved(infoHash: String, savePath: String, nativeToken: String, full: TorrentIdentity? = null): Boolean {
        val key = approvalKey(infoHash, savePath, full) ?: return false
        return synchronized(writes) { registrations[key] == nativeToken }
    }

    val revocation get() = epoch.value

    /** Off the main thread. False means the saved rules could not be confirmed cleared; none applies meanwhile. */
    fun revokeAll(): Boolean = synchronized(writes) {
        activeApprovals = emptyMap()
        registrations.clear()
        epoch.value = Any()
        val cleared = store(RULES, emptySet())
        rulesUnconfirmed = !cleared
        cleared
    }

    fun setApproved(infoHash: String, savePath: String, nativeToken: String, approved: Boolean, full: TorrentIdentity? = null, reviewedEpoch: Any = revocation): Boolean {
        val key = approvalKey(infoHash, savePath, full) ?: return false
        if (nativeToken.isBlank() || nativeToken.length > 256) return false
        return synchronized(writes) {
            if (reviewedEpoch !== epoch.value) return@synchronized false
            if (approved) {
                if (key !in registrations && registrations.size >= 64) return@synchronized false
                if (registrations[key] != nativeToken) {
                    activeApprovals = activeApprovals - key
                    registrations[key] = nativeToken
                }
            } else if (registrations[key] == nativeToken) {
                activeApprovals = activeApprovals - key
                registrations.remove(key)
            }
            true
        }
    }

    private fun approvalKey(infoHash: String, savePath: String, full: TorrentIdentity?): String? {
        if (!infoHash.matches(INFO_HASH) || !savePath.startsWith('/') ||
            savePath.length > 4096 || '\u0000' in savePath) return null
        if (full != null && (full.v2 == null || full.legacyLocator() != infoHash)) return null
        val bytes = "${full?.encode() ?: infoHash}\u0000$savePath".toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    }

    private data class RuleObservation(val encoded: Set<String>, val rules: List<LocalArchiveRule>)

    private companion object {
        const val ENABLED = "automatic-enabled"
        const val EARLY = "early-verified-archive-sets"
        const val NESTED = "nested-zips"
        const val NESTED_SETS = "nested-rar-7z"
        const val RULES = "standing-rules"
        const val EXCLUSIONS = "standing-rule-exclusions"
        const val MAX_RULES = 64
        const val MAX_EXCLUSIONS = 1024
        val INFO_HASH = Regex("[0-9a-f]{40}")
        val writes = Any()
        val epoch = androidx.compose.runtime.mutableStateOf(Any())
        var timingUnconfirmed = false
        var rulesUnconfirmed = false
        var decodedRules: RuleObservation? = null
        var heldExclusions: Set<String>? = null
        // The legacy disk key identifies only the hash and path. It grants no authority here.
        val registrations = mutableMapOf<String, String>()
        @Volatile var activeApprovals: Map<String, Any> = emptyMap()
    }
}
