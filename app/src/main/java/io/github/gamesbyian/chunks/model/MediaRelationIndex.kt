package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.l10n.tr

/** Offline-only candidates over exact existing transfer keys. Never authorize file/RPC mutations. */
enum class MediaCreditRole { WRITER, ACTOR, PERFORMER, BIOGRAPHICAL_SUBJECT, COMPOSER, DIRECTOR }

/** Only normalized provider-qualified identifiers may become exact identity facets. */
private val mediaFacetId = Regex("[a-z][a-z0-9-]*:(?:[A-Za-z0-9][A-Za-z0-9_.-]*:)*[A-Za-z0-9][A-Za-z0-9_.-]*")
private fun validMediaFacetId(value: String): Boolean =
    value.length in 3..256 && mediaFacetId.matches(value)

data class MediaPersonCredit(val personId: String, val role: MediaCreditRole, val displayName: String) {
    init {
        require(validMediaFacetId(personId)) { tr("model.media_relation_index.person_identity_requires_a_qualified_nonblank_provider",
            "Person identity requires a qualified, nonblank provider ID") }
        require(displayName.isNotBlank())
    }
}

/** A directed statement a provider makes about this member's work and another exact work. */
enum class MediaWorkLink { FOLLOWS, FOLLOWED_BY, BASED_ON }

/** One identified episode, issue, recording or file within a torrent, with verified source IDs. */
data class MediaContentMember(
    val memberId: String,
    val workId: String? = null,
    val seriesId: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val credits: Set<MediaPersonCredit> = emptySet(),
    /** Only high-specificity, verified, namespaced topic IDs belong here, with their display names. */
    val specificTopics: Map<String, String> = emptyMap(),
    /**
     * The same identity in other sources' namespaces, as the provider record itself states it
     * (e.g. `imdb:title:tt0105946`). They join exactly like [workId], or [seriesId] when there is no work.
     */
    val equivalentIds: Set<String> = emptySet(),
    /**
     * The story this member tells, as a provider states it: a book work is its own story; a film or show
     * states the work it is based on. Two members sharing one are adaptations of the same work.
     */
    val storyIds: Set<String> = emptySet(),
    /** Stated links to other exact works, by their provider-qualified ID. They never make two works the same. */
    val links: Map<String, MediaWorkLink> = emptyMap(),
    /** Fictional universes and characters the provider states for this work, by ID, with their display names. */
    val universes: Map<String, String> = emptyMap(),
    val characters: Map<String, String> = emptyMap(),
    /** The provider whose record states all of the above, by its display name. */
    val source: String? = null
) {
    init {
        require(memberId.isNotBlank())
        require(workId == null || validMediaFacetId(workId))
        require(seriesId == null || validMediaFacetId(seriesId))
        require((season == null) == (episode == null))
        require(season == null || (season >= 0 && episode!! >= 0))
        require(specificTopics.size <= 4 && specificTopics.keys.all(::validMediaFacetId) && specificTopics.values.all { it.isNotBlank() })
        require(equivalentIds.size <= 4 && equivalentIds.all(::validMediaFacetId))
        require(storyIds.size <= 2 && storyIds.all(::validMediaFacetId))
        require(links.size <= 8 && links.keys.all(::validMediaFacetId))
        require(universes.size <= 2 && characters.size <= 4 && (universes + characters).all { (id, name) ->
            validMediaFacetId(id) && name.isNotBlank() })
    }
}

data class MediaTransferMembers(val key: UnifiedTransferKey, val members: List<MediaContentMember>) {
    init { require(members.map { it.memberId }.distinct().size == members.size) }
}

enum class MediaRelationKind(val rank: Int) {
    SAME_TORRENT(120),
    SAME_WORK(100), ADJACENT_EPISODE(90), COMES_AFTER(88), COMES_BEFORE(87), SOURCE_WORK(86), BASED_ON_THIS(86),
    ADAPTATION(85), SAME_SERIES(80), SAME_UNIVERSE(76), SAME_CHARACTER(74), SHARED_WRITER(70), SHARED_DIRECTOR(68),
    BIOGRAPHICAL_SUBJECT_AND_ARTIST(65), SAME_ARTIST(55), SAME_COMPOSER(54), COMPOSER_AND_ARTIST(53), SHARED_ACTOR(45), SHARED_TOPIC(30)
}

data class MediaRelationEvidence(
    val kind: MediaRelationKind,
    val identifier: String,
    val name: String?,
    val sourceMemberId: String,
    val matchedMemberId: String,
    /** Every provider whose record states a fact behind this relation; empty when it needs none. */
    val statedBy: Set<String> = emptySet()
)

data class RelatedTransferCandidate(
    val key: UnifiedTransferKey,
    val evidence: List<MediaRelationEvidence>,
    /** Matched members are a proven subset, never a claim about an entire collection. */
    val matchedMembers: Int,
    val observedMembers: Int,
    /** Stable IDs of verified matched target members; opaque internal keys, not display filenames. */
    val matchedMemberIds: List<String> = emptyList(),
    /** True when member-level evidence exceeds the explicit bounded preview. */
    val memberEvidenceTruncated: Boolean = false
) {
    val strongestRelation: MediaRelationKind get() = evidence.first().kind
}

/** Inverted index; a details query only reads postings for terms in the selected transfer. */
/** Indexed on source facet, then by exact transfer key; never scan the entire catalog for a detail. */
class MediaRelationIndex private constructor(
    private val records: Map<UnifiedTransferKey, MediaTransferMembers>,
    private val postings: Map<String, Map<UnifiedTransferKey, List<MediaContentMember>>>,
    private val byInfohash: Map<String, List<UnifiedTransferKey>>
) {
    companion object {
        /** Detail previews are bounded even for multi-thousand-member collections. */
        private const val MAX_MEMBER_EVIDENCE_IDS = 256
        internal const val MAX_TOPIC_TRANSFERS = 6

        fun build(transfers: Collection<MediaTransferMembers>): MediaRelationIndex {
            require(transfers.map { it.key }.distinct().size == transfers.size) {
                tr("model.media_relation_index.ambiguous_duplicate_transfer_identities", "Ambiguous duplicate transfer identities")
            }
            val inverted = mutableMapOf<String, MutableMap<UnifiedTransferKey, MutableList<MediaContentMember>>>()
            for (transfer in transfers) for (member in transfer.members) {
                for (term in terms(member)) inverted.getOrPut(term) { mutableMapOf() }
                    .getOrPut(transfer.key) { mutableListOf() }.add(member)
            }
            // A theme many transfers share ("love", "World War II") says little about any two of them:
            // only a topic held by a few transfers relates them.
            val postings = inverted.filter { (term, byTransfer) ->
                !term.startsWith("topic:") || byTransfer.size <= MAX_TOPIC_TRANSFERS
            }.mapValues { (_, byTransfer) ->
                byTransfer.mapValues { (_, members) -> members.toList() }
            }
            return MediaRelationIndex(transfers.associateBy { it.key }, postings,
                transfers.groupBy { it.key.infoHash }.mapValues { (_, group) -> group.map { it.key } })
        }

        private fun terms(member: MediaContentMember): Set<String> = buildSet {
            member.workId?.let { add("work:" + it) }
            member.seriesId?.let { add("series:" + it) }
            val equivalentType = when { member.workId != null -> "work:"; member.seriesId != null -> "series:"; else -> null }
            if (equivalentType != null) for (id in member.equivalentIds) add(equivalentType + id)
            for (credit in member.credits) when (credit.role) {
                MediaCreditRole.WRITER -> add("writer:" + credit.personId)
                MediaCreditRole.DIRECTOR -> add("director:" + credit.personId)
                MediaCreditRole.ACTOR -> add("actor:" + credit.personId)
                MediaCreditRole.BIOGRAPHICAL_SUBJECT, MediaCreditRole.PERFORMER, MediaCreditRole.COMPOSER ->
                    add("subject-artist:" + credit.personId)
            }
            for (topic in member.specificTopics.keys) add("topic:" + topic)
            for (story in member.storyIds) add("story:" + story)
            for (universe in member.universes.keys) add("universe:" + universe)
            for (character in member.characters.keys) add("character:" + character)
            for (id in member.links.keys) add("link:" + id)
        }

        /** The IDs that name this member's own work or show; a film's series is not the film. */
        private fun ownIds(member: MediaContentMember): Set<String> =
            setOfNotNull(member.workId ?: member.seriesId).let { if (it.isEmpty()) it else it + member.equivalentIds }
    }

    private class Matches {
        val evidence = mutableListOf<MediaRelationEvidence>()
        val memberIds = mutableSetOf<String>()
    }

    /**
     * Works the viewed member names, and works that name it. [found] receives each candidate with its place relative to
     * the viewed work. Only a stated link to that exact work counts, never two works naming the same third one.
     */
    private fun linked(origin: MediaContentMember,
                       found: (UnifiedTransferKey, MediaContentMember, MediaRelationKind, String, Set<String>) -> Unit) {
        val own = ownIds(origin)
        for ((id, link) in origin.links) if (id !in own) {
            val kind = when (link) {
                MediaWorkLink.FOLLOWS -> MediaRelationKind.COMES_BEFORE
                MediaWorkLink.FOLLOWED_BY -> MediaRelationKind.COMES_AFTER
                MediaWorkLink.BASED_ON -> MediaRelationKind.SOURCE_WORK
            }
            for (term in listOf("work:$id", "series:$id")) for ((key, members) in postings[term].orEmpty())
                for (member in members) if (id in ownIds(member)) found(key, member, kind, id, setOfNotNull(origin.source))
        }
        for (id in own) for ((key, members) in postings["link:$id"].orEmpty()) for (member in members) {
            if (ownIds(member).any(own::contains)) continue
            val kind = when (member.links.getValue(id)) {
                MediaWorkLink.FOLLOWS -> MediaRelationKind.COMES_AFTER
                MediaWorkLink.FOLLOWED_BY -> MediaRelationKind.COMES_BEFORE
                MediaWorkLink.BASED_ON -> MediaRelationKind.BASED_ON_THIS
            }
            found(key, member, kind, id, setOfNotNull(member.source))
        }
    }

    /** The caller supplies privacy/lock-authorized exact keys; no network or engine mutation. */
    fun similar(
        source: UnifiedTransferKey,
        visible: Set<UnifiedTransferKey>,
        sameEnvironmentOnly: Boolean = false,
        limit: Int = 5
    ): List<RelatedTransferCandidate> {
        require(limit in 1..100) { tr("model.media_relation_index.use_an_explicit_bounded_results_window",
            "Use an explicit bounded results window") }
        val sourceRecord = records[source] ?: return emptyList()
        if (source !in visible) return emptyList()
        val hits = mutableMapOf<UnifiedTransferKey, Matches>()
        fun allowed(target: UnifiedTransferKey): Boolean = target != source && target in visible &&
            (!sameEnvironmentOnly || target.environment == source.environment)
        for (target in byInfohash[source.infoHash].orEmpty()) if (allowed(target)) {
            hits.getOrPut(target) { Matches() }.evidence.add(MediaRelationEvidence(
                MediaRelationKind.SAME_TORRENT, source.infoHash, null, "<transfer>", "<transfer>"))
        }
        // One visit per distinct facet prevents repeated 10x10 member joins for albums or collections.
        val sourceTerms = mutableMapOf<String, MutableList<MediaContentMember>>()
        for (member in sourceRecord.members) for (term in terms(member))
            sourceTerms.getOrPut(term) { mutableListOf() }.add(member)
        for (origin in sourceRecord.members) linked(origin) { target, member, kind, id, statedBy ->
            if (allowed(target)) hits.getOrPut(target) { Matches() }.let { match ->
                match.evidence.add(MediaRelationEvidence(kind, id, null, origin.memberId, member.memberId, statedBy))
                match.memberIds.add(member.memberId)
            }
        }
        for ((term, sources) in sourceTerms) if (!term.startsWith("link:")) for ((target, members) in postings[term].orEmpty()) {
            if (!allowed(target)) continue
            val kind = term.substringBefore(':')
            val match = hits.getOrPut(target) { Matches() }
            when (kind) {
                "subject-artist" -> {
                    var best: MediaRelationEvidence? = null
                    for (candidate in members) {
                        var candidateBest: MediaRelationEvidence? = null
                        for (origin in sources) {
                            val evidence = classify(term, origin, candidate) ?: continue
                            if (candidateBest == null || evidence.kind.rank > candidateBest.kind.rank)
                                candidateBest = evidence
                        }
                        if (candidateBest != null) {
                            match.memberIds.add(candidate.memberId)
                            if (best == null || candidateBest.kind.rank > best.kind.rank) best = candidateBest
                        }
                    }
                    if (best != null) match.evidence.add(best)
                }
                "series" -> {
                    var best = classify(term, sources.first(), members.first())!!
                    search@ for (origin in sources) for (candidate in members) {
                        if (origin.season != null && origin.season == candidate.season &&
                            origin.episode != null && candidate.episode != null &&
                            kotlin.math.abs(origin.episode - candidate.episode) == 1) {
                            best = classify(term, origin, candidate)!!
                            break@search
                        }
                    }
                    match.evidence.add(best)
                    for (candidate in members) match.memberIds.add(candidate.memberId)
                }
                else -> {
                    val evidence = classify(term, sources.first(), members.first()) ?: continue
                    match.evidence.add(evidence)
                    for (candidate in members) match.memberIds.add(candidate.memberId)
                }
            }
        }
        return hits.mapNotNull { (key, match) ->
            // Records that disagree about which comes first say nothing about the order.
            val kinds = match.evidence.map { it.kind }.toSet()
            if (MediaRelationKind.COMES_AFTER in kinds && MediaRelationKind.COMES_BEFORE in kinds)
                match.evidence.removeAll { it.kind == MediaRelationKind.COMES_AFTER || it.kind == MediaRelationKind.COMES_BEFORE }
            if (match.evidence.isEmpty()) return@mapNotNull null
            val evidence = match.evidence.groupBy { it.kind to it.identifier }.values
                .map { same -> same.first().copy(statedBy = same.flatMap { it.statedBy }.toSortedSet()) }
                .sortedWith(compareByDescending<MediaRelationEvidence> { it.kind.rank }
                    .thenBy { it.identifier }.thenBy { it.matchedMemberId })
            // An explanation is deliberately collapsed per relation, but the exact
            // matched issue/episode identities must remain auditable and bounded.
            val matchedIds = match.memberIds.sorted()
            RelatedTransferCandidate(key, evidence, matchedIds.size,
                records[key]?.members?.size ?: return@mapNotNull null,
                matchedIds.take(MAX_MEMBER_EVIDENCE_IDS),
                matchedIds.size > MAX_MEMBER_EVIDENCE_IDS)
        }.sortedWith(compareByDescending<RelatedTransferCandidate> { it.strongestRelation.rank }
            .thenByDescending { it.matchedMembers }
            .thenBy { it.key.environment.value }.thenBy { it.key.infoHash }).take(limit)
    }

    private fun classify(term: String, source: MediaContentMember,
                         candidate: MediaContentMember): MediaRelationEvidence? {
        val type = term.substringBefore(':')
        val identifier = term.substringAfter(':')
        val relation = when (type) {
            "work" -> MediaRelationKind.SAME_WORK
            "series" -> if (source.season != null && source.season == candidate.season &&
                kotlin.math.abs(source.episode!! - candidate.episode!!) == 1)
                    MediaRelationKind.ADJACENT_EPISODE else MediaRelationKind.SAME_SERIES
            "writer" -> MediaRelationKind.SHARED_WRITER
            "director" -> MediaRelationKind.SHARED_DIRECTOR
            "actor" -> MediaRelationKind.SHARED_ACTOR
            "topic" -> MediaRelationKind.SHARED_TOPIC
            "story" -> MediaRelationKind.ADAPTATION
            "universe" -> MediaRelationKind.SAME_UNIVERSE
            "character" -> MediaRelationKind.SAME_CHARACTER
            "subject-artist" -> {
                val sourceRoles = source.credits.filter { it.personId == identifier }.map { it.role }.toSet()
                val targetRoles = candidate.credits.filter { it.personId == identifier }.map { it.role }.toSet()
                when {
                    (MediaCreditRole.BIOGRAPHICAL_SUBJECT in sourceRoles && MediaCreditRole.PERFORMER in targetRoles) ||
                        (MediaCreditRole.PERFORMER in sourceRoles && MediaCreditRole.BIOGRAPHICAL_SUBJECT in targetRoles) ->
                        MediaRelationKind.BIOGRAPHICAL_SUBJECT_AND_ARTIST
                    MediaCreditRole.PERFORMER in sourceRoles && MediaCreditRole.PERFORMER in targetRoles ->
                        MediaRelationKind.SAME_ARTIST
                    MediaCreditRole.COMPOSER in sourceRoles && MediaCreditRole.COMPOSER in targetRoles ->
                        MediaRelationKind.SAME_COMPOSER
                    (MediaCreditRole.COMPOSER in sourceRoles && MediaCreditRole.PERFORMER in targetRoles) ||
                        (MediaCreditRole.PERFORMER in sourceRoles && MediaCreditRole.COMPOSER in targetRoles) ->
                        MediaRelationKind.COMPOSER_AND_ARTIST
                    else -> return null
                }
            }
            else -> return null
        }
        val humanName = when (type) {
            "writer", "actor", "director", "subject-artist" -> source.credits.firstOrNull { it.personId == identifier }?.displayName
            "topic" -> source.specificTopics[identifier]
            "universe" -> source.universes[identifier]
            "character" -> source.characters[identifier]
            else -> null
        }
        return MediaRelationEvidence(relation, identifier, humanName, source.memberId, candidate.memberId,
            setOfNotNull(source.source, candidate.source))
    }
}
