package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.media.MediaConfidence
import io.github.gamesbyian.chunks.routing.RoutingCondition
import io.github.gamesbyian.chunks.routing.SmartRoutingEvaluator
import io.github.gamesbyian.chunks.routing.RoutingEvidenceField
import io.github.gamesbyian.chunks.routing.RoutingRuleStatus
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Side-effect-free first phase of Smart Routing. This deliberately has no
 * engine, RPC, Android, persistent store or network dependencies.
 *
 * It suggests an exact configured environment for the existing Universal Add
 * review. A suggestion is never an Add authorization, consent to Move, or a
 * claim that another environment contains a registered job.
 */
internal object SmartRoutingPreview {
    enum class Kind {
        MOVIE, TV, BOOK, COMIC, MUSIC, AUDIOBOOK, GAME, SOFTWARE,
        DOCUMENT, PICTURE, ARCHIVE
    }

    enum class Outcome {
        /** The caller may *show* this proposal in Universal Add review. */
        PROPOSED,
        /** No confident classification, or multiple incompatible signals. */
        ASK,
        /** A rule matched but its exact configured destination is unavailable. */
        TARGET_UNAVAILABLE,
        /** An explicit user choice names an unavailable exact destination. */
        EXPLICIT_TARGET_UNAVAILABLE
    }

    /** Caller-supplied file inventory, from already authorized local inspection.
     * No original tracker URLs, passkeys, addresses or credentials are needed.
     */
    data class Evidence(val title: String, val fileNames: List<String> = emptyList(),
        val trackerHosts: Set<String>? = null, val sizeBytes: Long? = null, val completeFileList: Boolean = true,
        val displayName: String? = null, val privateTorrent: Boolean? = null) {
        init {
            require(title.length <= 2048 && title.none { it.isISOControl() })
            require(fileNames.size <= 2000 &&
                fileNames.all { it.length <= 4096 && it.none(Char::isISOControl) })
        }
    }

    data class Classification(
        val kind: Kind?,
        val confidence: Int,
        /** Diagnostic categories only; never expose source names or tracker paths. */
        val signals: List<String>,
        val ambiguous: Boolean
    )

    /** Caller must derive this from the current authenticated capability and
     * verified destination Place, never from a saved-only profile/row/filter.
     */
    data class Destination(
        val environmentId: String,
        val live: Boolean,
        val acceptsAdd: Boolean,
        val placeKnown: Boolean,
        val label: String = ""
    ) {
        init { require(environmentId.isNotBlank() && environmentId.length <= 256 &&
            environmentId.none { it.isISOControl() }) }
        val usable: Boolean get() = live && acceptsAdd && placeKnown
    }

    data class Rule(
        val id: String,
        /** Highest number first; saved list order breaks ties. */
        val priority: Int,
        val kind: Kind?,
        val minimumConfidence: Int,
        /** Exact configured environment ID; never a mere "remote" type. */
        val targetEnvironmentId: String,
        val conditions: List<RoutingCondition> = emptyList()
    ) {
        init {
            require(id.isNotBlank() && id.length <= 120 && id.none { it.isISOControl() })
            require(minimumConfidence in 0..100)
            require(conditions.size <= 16 && (kind != null || conditions.isNotEmpty()))
            require(targetEnvironmentId.isNotBlank() && targetEnvironmentId.length <= 256 &&
                targetEnvironmentId.none { it.isISOControl() })
        }
    }

    /** The same stable priority order serves the saved policy's decisions and advisory views. */
    class RuleOrder(rules: List<Rule>) {
        init {
            require(rules.size <= 500)
            val ids = HashSet<String>(rules.size)
            require(rules.all { ids.add(it.id) }) { tr("model.smart_routing_preview.duplicate_routing_rule_ids",
                "Duplicate routing rule IDs") }
        }

        val entries: List<IndexedValue<Rule>> = rules.withIndex().sortedByDescending { it.value.priority }
    }

    data class RuleSelection(
        val match: IndexedValue<Rule>?,
        val missing: Set<RoutingEvidenceField> = emptySet()
    )

    data class Decision(
        val outcome: Outcome,
        val classification: Classification,
        val ruleId: String? = null,
        /** A candidate only. Add still requires explicit user review/confirmation. */
        val destination: Destination? = null,
        val reason: String,
        val missingEvidence: Set<RoutingEvidenceField> = emptySet()
    )

    private val video = setOf("mkv", "mp4", "avi", "mov", "webm", "m4v")
    private val books = setOf("epub", "mobi", "azw", "azw3")
    private val comics = setOf("cbz", "cbr")
    private val music = setOf("flac", "mp3", "ogg", "m4a", "aac", "wav", "opus")
    private val audiobooks = setOf("m4b")
    private val pictures = setOf("jpg", "jpeg", "png", "webp", "heic", "gif")
    private val archives = setOf("zip", "rar", "7z", "tar", "gz")
    private val docs = setOf("pdf", "doc", "docx", "odt", "txt", "rtf")
    private val software = setOf("apk", "exe", "msi", "deb", "rpm")
    private val games = setOf("nes", "sfc", "smc", "gba", "nsp", "xci")
    private const val FILM_RELEASE = 92
    private val filmYear = Regex("[ ._(\\[\\-](?:19|20)[0-9]{2}(?:$|[ ._)\\]\\-])")
    private val filmQuality = Regex("(?i)(?:^|[ ._(\\[\\-])(?:2160p|1080p|720p|480p|4k|uhd|blu-?ray|b[dr]rip|web-?dl|webrip|dvdrip|remux)(?:$|[ ._)\\]\\-])")
    private fun film(name: String) = filmYear.containsMatchIn(name) && filmQuality.containsMatchIn(name)

    /** The most a name and file list can ever prove about [kind]. */
    fun highestConfidence(kind: Kind) = when (kind) {
        Kind.MOVIE -> FILM_RELEASE
        Kind.ARCHIVE, Kind.DOCUMENT, Kind.PICTURE -> 75
        Kind.TV -> 96
        Kind.BOOK, Kind.COMIC, Kind.MUSIC, Kind.GAME, Kind.SOFTWARE -> 90
        Kind.AUDIOBOOK -> 95 // audiobook-specific container, not generic audio
    }

    private val episode = Regex("(?i)(?:^|[ ._\\-])s[0-9]{1,2}e[0-9]{1,3}(?:$|[ ._\\-])")

    fun classify(evidence: Evidence): Classification {
        if (!evidence.completeFileList) return Classification(null, 0, listOf("incomplete-file-list"), true)
        val candidates = if (evidence.fileNames.isEmpty()) listOf(evidence.title)
            else evidence.fileNames
        val titleHasEpisode by lazy(LazyThreadSafetyMode.NONE) { episode.containsMatchIn(evidence.title) }
        var recognized: Kind? = null
        for (name in candidates) {
            // Classify only the final file extension, not a directory that
            // happens to contain a dot or a private tracker host.
            val leaf = name.fileLabelLeaf()
            val ext = leaf.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val kind = when {
                ext in video -> if (episode.containsMatchIn(leaf) ||
                    titleHasEpisode) Kind.TV else Kind.MOVIE
                ext in comics -> Kind.COMIC
                ext in books -> Kind.BOOK
                ext in audiobooks -> Kind.AUDIOBOOK
                ext in music -> Kind.MUSIC
                ext in pictures -> Kind.PICTURE
                ext in archives -> Kind.ARCHIVE
                ext in docs -> Kind.DOCUMENT
                ext in software -> Kind.SOFTWARE
                ext in games -> Kind.GAME
                else -> null
            }
            if (kind != null) {
                if (recognized != null && kind != recognized)
                    return Classification(null, 0, listOf("mixed-file-types"), true)
                recognized = kind
            }
        }
        val kind = recognized ?: return Classification(null, 0, listOf("no-recognized-file-types"), false)
        val confidence = when (kind) {
            // Video files are also clips, concerts and tutorials, unless the name has a film release's year and quality.
            Kind.MOVIE -> if (film(evidence.title) || candidates.any { film(it.substringAfterLast('/')) }) FILM_RELEASE else 65
            else -> highestConfidence(kind)
        }
        return Classification(kind, confidence,
            listOf(if (evidence.fileNames.isEmpty()) "title-extension" else "file-extensions",
                if (kind == Kind.TV) "episode-pattern" else "single-content-kind"), false)
    }

    /** An offline review can inspect several rules against the same exact classification and evidence. */
    class Observation(private val evidence: Evidence) {
        val classification by lazy(LazyThreadSafetyMode.NONE) { classify(evidence) }
        private val evaluator by lazy(LazyThreadSafetyMode.NONE) {
            SmartRoutingEvaluator(evidence.title,
                evidence.fileNames.takeIf { it.isNotEmpty() && evidence.completeFileList },
                evidence.trackerHosts, evidence.sizeBytes, evidence.displayName, evidence.privateTorrent)
        }

        fun conditions(conditions: List<RoutingCondition>): SmartRoutingEvaluator.Result =
            evaluator.evaluate(conditions, MediaConfidence.MEDIUM)

        fun assess(rule: Rule): SmartRoutingEvaluator.Result {
            if (rule.kind != null) {
                if (!evidence.completeFileList) return SmartRoutingEvaluator.Result(
                    RoutingRuleStatus.MISSING_EVIDENCE, setOf(RoutingEvidenceField.FILES))
                if (rule.kind != classification.kind || classification.confidence < rule.minimumConfidence)
                    return SmartRoutingEvaluator.Result(RoutingRuleStatus.NOT_MATCHED)
            }
            return if (rule.conditions.isEmpty()) SmartRoutingEvaluator.Result(RoutingRuleStatus.MATCHED)
            else conditions(rule.conditions)
        }

        fun select(order: RuleOrder): RuleSelection {
            var missing: MutableSet<RoutingEvidenceField>? = null
            for (entry in order.entries) {
                val assessed = assess(entry.value)
                if (assessed.status == RoutingRuleStatus.MATCHED) return RuleSelection(entry)
                if (assessed.missing.isNotEmpty()) {
                    val fields = missing ?: linkedSetOf<RoutingEvidenceField>().also { missing = it }
                    fields += assessed.missing
                }
            }
            return RuleSelection(null, missing.orEmpty())
        }

        /** A matching unavailable target never silently falls through to an unrelated server. */
        fun decide(
            order: RuleOrder,
            destinations: List<Destination>,
            explicitEnvironmentId: String? = null,
            fallbackEnvironmentId: String? = null
        ): Decision {
            val category = classification
            // Only the selected environment matters. A second observation of it makes even a usable one ambiguous.
            fun usableDestination(id: String) = destinations.singleOrNull { it.environmentId == id }
                ?.takeIf { it.usable }
            if (explicitEnvironmentId != null) {
                val exact = usableDestination(explicitEnvironmentId)
                return if (exact != null)
                    Decision(Outcome.PROPOSED, category, destination = exact,
                        reason = "explicit-user-target; review-required")
                else Decision(Outcome.EXPLICIT_TARGET_UNAVAILABLE, category,
                    reason = "explicit-exact-target-unavailable")
            }
            val (selection, missing) = select(order)
            val chosen = selection?.value
            if (chosen == null) {
                if (fallbackEnvironmentId != null) {
                    val exact = usableDestination(fallbackEnvironmentId)
                    return if (exact != null) Decision(Outcome.PROPOSED, category,
                        destination = exact, reason = "saved-fallback; review-required")
                    else Decision(Outcome.EXPLICIT_TARGET_UNAVAILABLE, category, reason = "saved-fallback-unavailable")
                }
                val reason = when {
                    missing.isNotEmpty() -> "missing-condition-evidence"
                    category.ambiguous || category.kind == null -> "classification-ambiguous-or-unknown"
                    else -> "no-confident-rule"
                }
                return Decision(Outcome.ASK, category, reason = reason, missingEvidence = missing)
            }
            val exact = usableDestination(chosen.targetEnvironmentId)
            if (exact == null)
                return Decision(Outcome.TARGET_UNAVAILABLE, category, ruleId = chosen.id,
                    reason = "matched-rule-exact-target-unavailable")
            return Decision(Outcome.PROPOSED, category, chosen.id, exact,
                "matched-rule; review-required")
        }
    }

    fun decide(
        evidence: Evidence,
        rules: List<Rule>,
        destinations: List<Destination>,
        explicitEnvironmentId: String? = null,
        fallbackEnvironmentId: String? = null
    ): Decision {
        require(destinations.size <= 100)
        return Observation(evidence).decide(RuleOrder(rules), destinations, explicitEnvironmentId, fallbackEnvironmentId)
    }
}
