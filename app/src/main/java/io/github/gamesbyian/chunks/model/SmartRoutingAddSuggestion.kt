package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.routing.RoutingEvidenceField
import io.github.gamesbyian.chunks.routing.RoutingFallback
import io.github.gamesbyian.chunks.routing.RoutingRuleStatus
import io.github.gamesbyian.chunks.routing.canonicalHost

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
    data class Candidate(
        val environmentId: String,
        val label: String,
        /** Authenticated live session (Local: engine running). */
        val live: Boolean,
        /** This environment can accept this kind of source now. */
        val acceptsAdd: Boolean,
        /** A default or chosen Save to folder is known for it. */
        val placeKnown: Boolean
    )

    data class Suggestion(
        val environmentId: String,
        val label: String,
        val ruleId: String?,
        val kind: SmartRoutingPreview.Kind?,
        val confidence: Int,
        val conditionCount: Int = 0
    ) {
        val basis: String get() = when {
            ruleId == null -> "saved fallback"
            kind == null -> "matching conditions"
            conditionCount > 0 -> kindLabel(kind).lowercase() + " and additional conditions"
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
        candidates: List<Candidate>,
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
        candidates: List<Candidate>
    ): Result {
        val byId = candidates.groupBy { it.environmentId }
        val destinations = candidates.map {
            SmartRoutingPreview.Destination(it.environmentId, it.live, it.acceptsAdd, it.placeKnown)
        }.distinctBy { it.environmentId }
        // Two candidates claiming the same ID are ambiguous: never usable.
        val safe = destinations.filter { (byId[it.environmentId]?.size ?: 0) == 1 }
        val decision = observation.decide(policy.ruleOrder, safe, fallbackEnvironmentId = policy.fallbackEnvironmentId)
        return when (decision.outcome) {
            SmartRoutingPreview.Outcome.PROPOSED -> {
                val id = requireNotNull(decision.proposedEnvironmentId)
                val label = byId[id]?.singleOrNull()?.label ?: return Result.Ask("ambiguous-target")
                val rule = policy.rules.firstOrNull { it.id == decision.ruleId }
                Result.Suggested(Suggestion(id, label, decision.ruleId, rule?.kind, decision.classification.confidence,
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
    ): Candidate {
        val caps = session?.capabilities.orEmpty()
        val sourceOk = if (magnetSource) io.github.gamesbyian.chunks.rpc.ClientCapability.ADD_MAGNET in caps
            else io.github.gamesbyian.chunks.rpc.ClientCapability.ADD_TORRENT_FILE in caps
        val startOk = startNow || io.github.gamesbyian.chunks.rpc.ClientCapability.ADD_STOPPED in caps
        return Candidate(environmentId, label, live = session != null,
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
        targets: List<Candidate>,
        /** The job's own file paths when already read (read-only); empty = name only. */
        fileNames: List<String> = emptyList(),
        sizeBytes: Long? = null,
        /** Null when nobody read it: a rule that asks then stays undecided. */
        privateTorrent: Boolean? = null
    ): Suggestion? {
        if (policy?.leaveInPlace == true || metadataPending == true || originalName.isNullOrBlank() ||
            (metadataPending == null && fileNames.isEmpty())) return null
        val here = Candidate(currentEnvironmentId, "current", live = true, acceptsAdd = true, placeKnown = true)
        val result = evaluate(policy?.copy(fallback = RoutingFallback.Ask), originalName, fileNames,
            targets.filter { it.environmentId != currentEnvironmentId } + here, sizeBytes = sizeBytes, privateTorrent = privateTorrent)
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
        if (text.length > 20_000) return "Sample too long. Use at most 20,000 characters."
        val (title, files) = sample(text) ?: return null
        val evidence = evidence(title, files, trackerHosts, sizeBytes, displayName, privateTorrent)
        val observation = SmartRoutingPreview.Observation(evidence)
        val found = observation.classification
        val recognised = when {
            !evidence.completeFileList -> "Incomplete file list. Content type and file conditions are unavailable"
            found.ambiguous -> "Mixed or unclear content"
            found.kind == null -> "Unrecognised content"
            else -> "Recognised as " + kindLabel(found.kind).lowercase() + " (" + found.confidence + "% sure)"
        }
        fun ruleNumber(id: String?) = (policy?.rules?.indexOfFirst { it.id == id } ?: -1) + 1
        val result = when {
            policy == null || !policy.applies -> Result.Disabled
            title.isBlank() -> Result.NoSource
            else -> {
                val candidates = targets.map { (id, label) -> Candidate(id, label, live = true, acceptsAdd = true, placeKnown = true) }
                evaluate(policy, observation, candidates)
            }
        }
        return recognised + ". " + when (result) {
            Result.Disabled -> if (policy?.enabled == true) "There are no rules yet, so Add asks."
                else "Smart Routing is off, so Add asks."
            Result.NoSource -> "Add asks."
            is Result.Ask -> if (result.missingEvidence.isEmpty()) "No rule is sure enough, so Add asks."
                else "Add asks. Missing evidence: " + result.missingEvidence.joinToString(", ") { it.name.lowercase() } + "."
            is Result.Unavailable -> if (result.ruleId.isEmpty()) "The saved fallback client is unavailable, so Add asks."
                else "Rule ${ruleNumber(result.ruleId)} matches, but its client is no longer set up, so Add asks."
            is Result.Suggested -> if (result.suggestion.ruleId == null) "The saved fallback is ${result.suggestion.label}."
                else "Rule ${ruleNumber(result.suggestion.ruleId)} suggests ${result.suggestion.label}."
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
        return policy.ruleOrder.entries.drop(start).take(8).map { (i, rule) ->
            val result = if (i == winner) "First match" else {
                val trial = observation.assess(rule)
                when {
                    trial.status == RoutingRuleStatus.MATCHED -> "Also matches, lower in the order"
                    trial.missing.isNotEmpty() -> "Missing " + trial.missing.joinToString { it.name.lowercase() }
                    rule.kind != null && category.kind != rule.kind -> "Needs ${kindLabel(rule.kind).lowercase()}"
                    rule.kind != null && category.confidence < rule.minimumConfidence ->
                        "Confidence ${category.confidence}% is below ${rule.minimumConfidence}%"
                    else -> "Conditions do not match"
                }
            }
            "Rule ${i + 1} · ${labels[rule.targetEnvironmentId] ?: "Client unavailable"} · $result"
        }
    }

    fun kindLabel(kind: SmartRoutingPreview.Kind): String = when (kind) {
        SmartRoutingPreview.Kind.MOVIE -> "Movie"
        SmartRoutingPreview.Kind.TV -> "TV episode"
        SmartRoutingPreview.Kind.BOOK -> "Book"
        SmartRoutingPreview.Kind.COMIC -> "Comic"
        SmartRoutingPreview.Kind.MUSIC -> "Music"
        SmartRoutingPreview.Kind.AUDIOBOOK -> "Audiobook"
        SmartRoutingPreview.Kind.GAME -> "Game"
        SmartRoutingPreview.Kind.SOFTWARE -> "Software"
        SmartRoutingPreview.Kind.DOCUMENT -> "Document"
        SmartRoutingPreview.Kind.PICTURE -> "Pictures"
        SmartRoutingPreview.Kind.ARCHIVE -> "Archive"
    }
}
