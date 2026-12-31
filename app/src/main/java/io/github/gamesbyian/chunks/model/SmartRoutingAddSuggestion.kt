package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.routing.RoutingEvidenceField
import io.github.gamesbyian.chunks.routing.RoutingFallback
import io.github.gamesbyian.chunks.routing.RoutingRuleStatus
import io.github.gamesbyian.chunks.routing.canonicalHost
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Smart Routing's first integration with Universal Add: a *suggestion* for
 * the shared target picker, computed from the persisted policy, the reviewed
 * source's own name/file list and the exact destinations that can accept an
 * Add right now (Local, the authenticated rTorrent session, and connected
 * Transmission/qBittorrent/Deluge clients with a live session).
 *
 * Never selects a target by itself: the person taps the suggestion, and the
 * one Add submission then re-checks capability, folder and state.
 */
internal object SmartRoutingAddSuggestion {
    data class Suggestion(
        val environmentId: String,
        val label: String,
        val ruleId: String?,
        val kind: SmartRoutingPreview.Kind?,
        val confidence: Int,
        val conditionCount: Int = 0
    ) {
        val basis: String get() = when {
            ruleId == null -> tr("model.smart_routing_add_suggestion.saved_fallback", "saved fallback")
            kind == null -> tr("model.smart_routing_add_suggestion.matching_conditions", "matching conditions")
            conditionCount > 0 -> tr("model.smart_routing_add_suggestion.and_additional_conditions",
                "{kindLabel} and additional conditions",
                kindLabel(kind).lowercase())
            else -> kindLabel(kind).lowercase() + " rule"
        }
    }

    sealed interface Result {
        data object Disabled : Result
        data object NoSource : Result
        /** Ask: ambiguous/unknown content or no confident rule. */
        data class Ask(val reason: String, val missingEvidence: Set<RoutingEvidenceField> = emptySet()) : Result
        /** A rule matched, but its exact client cannot take the Add now. */
        data class Unavailable(val ruleId: String, val reason: String) : Result
        data class Suggested(val suggestion: Suggestion) : Result
    }

    fun evaluate(
        policy: SmartRoutingPolicyStore.Policy?,
        sourceTitle: String?,
        fileNames: List<String>,
        candidates: List<SmartRoutingPreview.Destination>,
        trackerHosts: List<String>? = null,
        sizeBytes: Long? = null,
        sourcePresent: Boolean = !sourceTitle.isNullOrBlank(),
        displayName: String? = null,
        privateTorrent: Boolean? = null
    ): Result {
        if (policy == null || !policy.applies) return Result.Disabled
        if (!sourcePresent) return Result.NoSource
        val evidence = evidence(sourceTitle.orEmpty(), fileNames, trackerHosts, sizeBytes, displayName, privateTorrent)
        return evaluate(policy, SmartRoutingPreview.Observation(evidence), candidates)
    }

    private val SmartRoutingPolicyStore.Policy.applies: Boolean
        get() = enabled && (rules.isNotEmpty() || fallback != RoutingFallback.Ask)

    private fun evidence(title: String, files: List<String>, trackerHosts: List<String>?, sizeBytes: Long?,
                         displayName: String?, privateTorrent: Boolean?): SmartRoutingPreview.Evidence {
        val complete = files.size <= 2000 && files.none { it.length > 4096 || it.any(Char::isISOControl) }
        return SmartRoutingPreview.Evidence(title.take(2048).filterNot(Char::isISOControl),
            if (complete) files else emptyList(), trackerHosts?.mapNotNull(::canonicalHost)?.toSet(),
            sizeBytes?.takeIf { it >= 0 }, complete,
            displayName?.let { runCatching { TransferDisplayNames.validateAlias(it) }.getOrNull() }, privateTorrent)
    }

    private fun evaluate(
        policy: SmartRoutingPolicyStore.Policy,
        observation: SmartRoutingPreview.Observation,
        candidates: List<SmartRoutingPreview.Destination>,
        allowFallback: Boolean = true
    ): Result {
        val fallback = if (allowFallback) policy.fallbackEnvironmentId else null
        val decision = observation.decide(policy.ruleOrder, candidates, fallbackEnvironmentId = fallback)
        return when (decision.outcome) {
            SmartRoutingPreview.Outcome.PROPOSED -> {
                val target = requireNotNull(decision.destination)
                val rule = policy.rules.firstOrNull { it.id == decision.ruleId }
                Result.Suggested(Suggestion(target.environmentId, target.label, decision.ruleId, rule?.kind, decision.classification.confidence,
                    rule?.conditions?.size ?: 0))
            }
            SmartRoutingPreview.Outcome.TARGET_UNAVAILABLE,
            SmartRoutingPreview.Outcome.EXPLICIT_TARGET_UNAVAILABLE ->
                Result.Unavailable(decision.ruleId.orEmpty(), decision.reason)
            SmartRoutingPreview.Outcome.ASK -> Result.Ask(decision.reason, decision.missingEvidence)
        }
    }

    /**
     * A protocol client's candidacy from its own live session: it must have
     * answered (live), support this source kind and the chosen Start mode,
     * and report a Save to folder. A client that has not answered yet is not
     * usable, so a matching rule says "unavailable" rather than guessing.
     */
    fun candidateFor(
        environmentId: String,
        label: String,
        session: io.github.gamesbyian.chunks.rpc.ClientSessionInfo?,
        magnetSource: Boolean,
        startNow: Boolean
    ): SmartRoutingPreview.Destination {
        val caps = session?.capabilities.orEmpty()
        val sourceOk = if (magnetSource) io.github.gamesbyian.chunks.rpc.ClientCapability.ADD_MAGNET in caps
            else io.github.gamesbyian.chunks.rpc.ClientCapability.ADD_TORRENT_FILE in caps
        val startOk = startNow || io.github.gamesbyian.chunks.rpc.ClientCapability.ADD_STOPPED in caps
        return SmartRoutingPreview.Destination(environmentId, live = session != null, label = label,
            acceptsAdd = sourceOk && startOk,
            // Use the same path contract as the actual Add review.
            placeKnown = session?.defaultDownloadDirectory?.let { directory ->
                runCatching { io.github.gamesbyian.chunks.rpc.ClientHashes.requireDirectory(directory) }.isSuccess
            } == true)
    }

    /**
     * Whether Universal Add should pre-select [suggestion]'s client now. Only
     * with the explicit opt-in, at most once per reviewed source identity,
     * never while an Add is in flight, and never over a target the person
     * picked themselves for this source. Selection is a draft edit, not an Add.
     */
    fun shouldPreselect(
        policy: SmartRoutingPolicyStore.Policy?,
        suggestion: Suggestion?,
        sourceKey: String?,
        alreadyAppliedFor: String?,
        personChoseTargetFor: String?,
        alreadySelected: Boolean,
        addInFlight: Boolean
    ): Boolean = policy?.enabled == true && policy.autoSelect && suggestion != null &&
        sourceKey != null && alreadyAppliedFor != sourceKey && personChoseTargetFor != sourceKey &&
        !alreadySelected && !addInFlight

    /**
     * Metadata-late Ask: once a job's real name is known (never while its
     * metadata is pending), a confident rule pointing at ANOTHER connected
     * client than the one holding the job becomes a Move suggestion in
     * Details. Advisory only: the person still taps Copy and Finish move.
     * A rule pointing at the current client means "stay": no suggestion.
     */
    fun moveSuggestion(
        policy: SmartRoutingPolicyStore.Policy?,
        originalName: String?,
        metadataPending: Boolean?,
        currentEnvironmentId: String,
        targets: List<SmartRoutingPreview.Destination>,
        /** The job's own file paths when already read (read-only); empty = name only. */
        fileNames: List<String> = emptyList(),
        sizeBytes: Long? = null,
        /** Null when nobody read it: a rule that asks then stays undecided. */
        privateTorrent: Boolean? = null
    ): Suggestion? {
        if (policy == null || !policy.enabled || policy.rules.isEmpty() || policy.leaveInPlace ||
            metadataPending == true || originalName.isNullOrBlank() ||
            (metadataPending == null && fileNames.isEmpty())) return null
        val reviewed = evidence(originalName, fileNames, null, sizeBytes, null, privateTorrent)
        val result = evaluate(policy, SmartRoutingPreview.Observation(reviewed), targets, allowFallback = false)
        val suggestion = (result as? Result.Suggested)?.suggestion ?: return null
        return suggestion.takeIf { it.environmentId != currentEnvironmentId }
    }

    /**
     * Options' "Try a name": what the saved rules would do for a typed name
     * (one per line; the first is the torrent name, any further lines are its
     * files). Pure and offline; it explains the rules, not whether a client is
     * connected right now. Every configured target counts as available.
     */
    fun explain(policy: SmartRoutingPolicyStore.Policy?, text: String, targets: List<Pair<String, String>>,
        trackerHosts: List<String>? = null, sizeBytes: Long? = null, displayName: String? = null,
        privateTorrent: Boolean? = null): String? {
        if (text.length > 20_000) return tr("model.smart_routing_add_suggestion.sample_too_long_use_at_most_20",
            "Sample too long. Use at most 20,000 characters.")
        val (title, files) = sample(text) ?: return null
        val evidence = evidence(title, files, trackerHosts, sizeBytes, displayName, privateTorrent)
        val observation = SmartRoutingPreview.Observation(evidence)
        val found = observation.classification
        val recognised = when {
            !evidence.completeFileList -> tr("model.smart_routing_add_suggestion.incomplete_file_list_content_type_and_file",
                "Incomplete file list. Content type and file conditions are unavailable")
            found.ambiguous -> tr("model.smart_routing_add_suggestion.mixed_or_unclear_content", "Mixed or unclear content")
            found.kind == null -> tr("model.smart_routing_add_suggestion.unrecognised_content", "Unrecognised content")
            else -> tr("model.smart_routing_add_suggestion.recognised_as_sure",
                "Recognised as {kindLabel} ({confidence}% sure)",
                kindLabel(found.kind).lowercase(), found.confidence)
        }
        fun ruleNumber(id: String?) = (policy?.rules?.indexOfFirst { it.id == id } ?: -1) + 1
        val result = when {
            policy == null || !policy.applies -> Result.Disabled
            title.isBlank() -> Result.NoSource
            else -> {
                val candidates = targets.map { (id, label) -> SmartRoutingPreview.Destination(id, true, true, true, label) }
                evaluate(policy, observation, candidates)
            }
        }
        return recognised + ". " + when (result) {
            Result.Disabled -> if (policy?.enabled == true) tr("model.smart_routing_add_suggestion.there_are_no_rules_yet_so_add",
                "There are no rules yet, so Add asks.")
                else tr("model.smart_routing_add_suggestion.smart_routing_is_off_so_add_asks", "Smart Routing is off, so Add asks.")
            Result.NoSource -> tr("model.smart_routing_add_suggestion.add_asks", "Add asks.")
            is Result.Ask -> if (result.missingEvidence.isEmpty()) tr("model.smart_routing_add_suggestion.no_rule_is_sure_enough_so_add",
                "No rule is sure enough, so Add asks.")
                else tr("model.smart_routing_add_suggestion.add_asks_missing_evidence",
                    "Add asks. Missing evidence: {missingEvidence}.",
                    result.missingEvidence.joinToString(", ") { it.name.lowercase() })
            is Result.Unavailable -> if (result.ruleId.isEmpty()) tr("model.smart_routing_add_suggestion.the_saved_fallback_client_is_unavailable_so",
                "The saved fallback client is unavailable, so Add asks.")
                else tr("model.smart_routing_add_suggestion.rule_matches_but_its_client_is_no",
                    "Rule {ruleNumber} matches, but its client is no longer set up, so Add asks.",
                    ruleNumber(result.ruleId))
            is Result.Suggested -> if (result.suggestion.ruleId == null) tr("model.smart_routing_add_suggestion.the_saved_fallback_is",
                "The saved fallback is {suggestionLabel}.",
                result.suggestion.label)
                else tr("model.smart_routing_add_suggestion.rule_suggests",
                    "Rule {ruleNumber} suggests {suggestionLabel}.",
                    ruleNumber(result.suggestion.ruleId), result.suggestion.label)
        }
    }

    private fun sample(text: String): Pair<String, List<String>>? {
        val lines = text.lineSequence().map { it.trim().filterNot(Char::isISOControl) }
            .filter { it.isNotEmpty() }.take(2002).map { it.take(4097) }.toList()
        if (lines.isEmpty()) return null
        val title = lines.first().take(2048)
        val files = if (lines.size > 1) lines.drop(1) else emptyList()
        return title to files
    }

    /** Run the production decision once in priority order and once per visible rule in isolation.
     * A matched rule with an unavailable destination still takes precedence over later matches. */
    fun ruleReasons(policy: SmartRoutingPolicyStore.Policy, text: String, labels: Map<String, String>,
                    start: Int, tracker: String = "", size: Long? = null, alias: String = "",
                    privateTorrent: Boolean? = null): List<String> {
        if (text.length > 20_000 || start !in policy.rules.indices) return emptyList()
        val (title, files) = sample(text) ?: return emptyList()
        val evidence = evidence(title, files, listOfNotNull(canonicalHost(tracker.trim())).takeIf { it.isNotEmpty() },
            size, alias, privateTorrent)
        val observation = SmartRoutingPreview.Observation(evidence)
        // Only rule identity matters here. Configured clients are labelled below without a live probe.
        val winner = observation.select(policy.ruleOrder).match?.index
        val category = observation.classification
        val entries = policy.ruleOrder.entries
        return entries.subList(start, minOf(start + 8, entries.size)).map { (i, rule) ->
            val result = if (i == winner) tr("model.smart_routing_add_suggestion.first_match", "First match") else {
                val trial = observation.assess(rule)
                when {
                    trial.status == RoutingRuleStatus.MATCHED -> tr("model.smart_routing_add_suggestion.also_matches_lower_in_the_order",
                        "Also matches, lower in the order")
                    trial.missing.isNotEmpty() -> tr("common.missing",
                        "Missing {missing}",
                        trial.missing.joinToString { it.name.lowercase() })
                    rule.kind != null && category.kind != rule.kind -> tr("model.smart_routing_add_suggestion.needs",
                        "Needs {kindLabel}",
                        kindLabel(rule.kind).lowercase())
                    rule.kind != null && category.confidence < rule.minimumConfidence ->
                        tr("model.smart_routing_add_suggestion.confidence_is_below",
                            "Confidence {confidence}% is below {minimumConfidence}%",
                            category.confidence, rule.minimumConfidence)
                    else -> tr("model.smart_routing_add_suggestion.conditions_do_not_match", "Conditions do not match")
                }
            }
            "Rule ${i + 1} · ${labels[rule.targetEnvironmentId] ?: tr("common.client_unavailable", "Client unavailable")} · $result"
        }
    }

    fun kindLabel(kind: SmartRoutingPreview.Kind): String = when (kind) {
        SmartRoutingPreview.Kind.MOVIE -> tr("common.movie", "Movie")
        SmartRoutingPreview.Kind.TV -> tr("common.tv_episode", "TV episode")
        SmartRoutingPreview.Kind.BOOK -> tr("common.book", "Book")
        SmartRoutingPreview.Kind.COMIC -> tr("common.comic", "Comic")
        SmartRoutingPreview.Kind.MUSIC -> tr("common.music", "Music")
        SmartRoutingPreview.Kind.AUDIOBOOK -> tr("common.audiobook", "Audiobook")
        SmartRoutingPreview.Kind.GAME -> tr("common.game", "Game")
        SmartRoutingPreview.Kind.SOFTWARE -> tr("common.software", "Software")
        SmartRoutingPreview.Kind.DOCUMENT -> tr("common.document", "Document")
        SmartRoutingPreview.Kind.PICTURE -> tr("model.smart_routing_add_suggestion.pictures", "Pictures")
        SmartRoutingPreview.Kind.ARCHIVE -> tr("common.archive", "Archive")
    }
}
