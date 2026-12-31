package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.l10n.tr

/** A preview-only, Chunks-local display label; no RPC or filesystem authority. */
data class AliasReviewProposal(
    val hash: String,
    val originalName: String,
    val suggestedName: String,
    val explanation: String,
    val alternatives: List<DisplayNameSuggestion>
)

/** A specifically reviewed name, scoped to the selected account at storage time. */
data class AliasReviewWrite(val hash: String, val originalName: String, val alias: String)

object AliasReviewPlanner {
    const val MAX_REVIEW_ITEMS = 100
    internal fun lastPage(total: Int) = (total - 1).coerceAtLeast(0) / MAX_REVIEW_ITEMS

    /** Filter the entire current inventory before bounding the expensive suggestion work. */
    internal fun <T> page(items: List<T>, query: String, requested: Int, name: (T) -> String): Pair<Int, List<T>> {
        val term = query.trim()
        val matches = if (term.isEmpty()) items else items.filter { name(it).contains(term, ignoreCase = true) }
        val start = requested.coerceIn(0, lastPage(matches.size)) * MAX_REVIEW_ITEMS
        return matches.size to matches.subList(start, start + minOf(matches.size - start, MAX_REVIEW_ITEMS))
    }

    private val v1Hash = Regex("[0-9a-fA-F]{40}")

    /**
     * Current-view suggestions only. Never replace a user alias, never silently
     * infer metadata, and never allow a duplicate hash to enter a batch.
     */
    fun discover(
        transfers: List<RemoteTransfer>,
        hasAlias: (RemoteTransfer) -> Boolean,
        limit: Int = MAX_REVIEW_ITEMS,
        /** Confirmed media identity names for this exact transfer, offered ahead of filename cleanup. */
        identified: (RemoteTransfer) -> List<DisplayNameSuggestion> = { emptyList() }
    ): List<AliasReviewProposal> = discoverFrom(transfers, { it.hash }, { it.name }, hasAlias, limit, identified, v1Hash::matches)

    /** Same review over any exact-identity inventory, e.g. Local Device stored identities (v1, v2 or hybrid pair). */
    fun <T> discoverFrom(
        items: List<T>,
        identity: (T) -> String,
        name: (T) -> String,
        hasAlias: (T) -> Boolean,
        limit: Int = MAX_REVIEW_ITEMS,
        identified: (T) -> List<DisplayNameSuggestion> = { emptyList() },
        validIdentity: (String) -> Boolean
    ): List<AliasReviewProposal> {
        require(limit in 1..MAX_REVIEW_ITEMS)
        val seen = HashSet<String>()
        val results = ArrayList<AliasReviewProposal>()
        for (item in items) {
            val id = identity(item); val original = name(item)
            if (!validIdentity(id) ||
                !seen.add(id.uppercase(java.util.Locale.ROOT)) ||
                hasAlias(item)) continue
            val choices = (identified(item) + TransferDisplayNames.suggestions(original))
                .distinctBy { it.name }.filter { it.name != original && runCatching { TransferDisplayNames.validateAlias(it.name) }.isSuccess }
            val first = choices.firstOrNull() ?: continue
            results += AliasReviewProposal(
                id, original, first.name, first.explanation, choices
            )
            if (results.size == limit) break
        }
        return results
    }

    fun isV1Hash(identity: String): Boolean = v1Hash.matches(identity)

    /**
     * Validate the entire batch before any persistence. Every selected identity
     * must originate in this exact preview; no silent mass-apply or empty draft.
     */
    fun prepare(
        proposals: List<AliasReviewProposal>,
        selectedNames: Map<String, String>,
        validIdentity: (String) -> Boolean = v1Hash::matches
    ): List<AliasReviewWrite> {
        require(selectedNames.isNotEmpty() && selectedNames.size <= MAX_REVIEW_ITEMS) {
            tr("model.alias_review_planner.choose_between_1_and_100_names_to", "Choose between 1 and 100 names to review.")
        }
        val allowed = proposals.associateBy { it.hash }
        require(allowed.size == proposals.size) { tr("model.alias_review_planner.duplicate_transfer_identity_in_review",
            "Duplicate transfer identity in review.") }
        require(selectedNames.keys.all { it in allowed }) { tr("model.alias_review_planner.review_contains_a_stale_transfer",
            "Review contains a stale transfer.") }
        return selectedNames.map { (hash, text) ->
            val proposal = requireNotNull(allowed[hash])
            require(validIdentity(hash)) { tr("model.alias_review_planner.unsupported_transfer_hash", "Unsupported transfer hash.") }
            val alias = TransferDisplayNames.validateAlias(text)
            require(alias != proposal.originalName) {
                tr("model.alias_review_planner.a_proposed_name_matches_the_original_leave",
                    "A proposed name matches the original; leave it unchecked instead.")
            }
            AliasReviewWrite(hash, proposal.originalName, alias)
        }
    }
}
