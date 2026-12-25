package io.github.gamesbyian.chunks.media

import java.io.File

/**
 * "Existing and future matches" rule created by an explicit user choice: future transfers whose
 * recognized title (comparison form), media family and (when both known) year match inherit the
 * chosen identity. Only fills transfers with no assignment; never overrides a per-transfer choice.
 */
data class MediaAssignmentRule(
    val id: String,
    val normalizedTitle: String,
    val family: String,
    val year: Int?,
    val candidate: MediaCandidate,
    val createdAtMs: Long,
    /** TV only: limits the rule to one season; a season rule wins over a whole-show rule. */
    val season: Int? = null,
    /** The user's chosen detail poster, applied only while it remains a valid poster for the target. */
    val posterUrl: String? = null,
    /** The user's chosen detail banner, applied only while it remains a valid banner for the target. */
    val bannerUrl: String? = null,
    /** The user's square tile crop (TileFocus), carried as chosen. */
    val squareCrop: Int? = null,
    val posterFocus: Int? = null,
    val bannerFocus: Int? = null
) {
    fun matches(r: MediaRecognition): Boolean {
        if (r.kind == MediaKind.ADULT || r.kind == MediaKind.UNKNOWN) return false
        if (season != null && (family != "tv" || r.season != season)) return false
        val t = r.title?.let { MediaText.withoutArticle(MediaText.normalize(it)) } ?: return false
        if (t != normalizedTitle || familyOf(r.kind) != family) return false
        // Movie remakes can share titles. Never spread a user-chosen work by
        // title alone; an unknown-year legacy movie rule fails closed.
        if (family == "movie") return year != null && r.year == year
        return year == null || r.year == null || r.year == year
    }

    companion object {
        /** The most specific matching rule: a season rule over a whole-show rule, then the newest. */
        fun best(rules: List<MediaAssignmentRule>, r: MediaRecognition): MediaAssignmentRule? =
            rules.lastOrNull { it.season != null && it.matches(r) } ?: rules.lastOrNull { it.season == null && it.matches(r) }

        fun familyOf(k: MediaKind): String = when {
            k.isTv -> "tv"; k == MediaKind.MOVIE || k == MediaKind.VIDEO -> "movie"
            k == MediaKind.MUSIC_ALBUM || k == MediaKind.AUDIO -> "music"; k == MediaKind.BOOK || k == MediaKind.AUDIOBOOK -> "book"
            else -> k.name.lowercase()
        }
    }
}

interface MediaRuleStore {
    fun all(): List<MediaAssignmentRule>
    fun put(rule: MediaAssignmentRule)
    fun remove(id: String)
    fun clear()
    /** Images for one identified artist, author or film series. */
    fun groupImages(): List<MediaGroupImageRule>
    fun putGroupImage(rule: MediaGroupImageRule)
    fun removeGroupImage(groupId: String)
}

class InMemoryMediaRuleStore : MediaRuleStore {
    private val rules = LinkedHashMap<String, MediaAssignmentRule>()
    @Synchronized override fun all() = rules.values.toList()
    @Synchronized override fun put(rule: MediaAssignmentRule) { rules[rule.id] = rule }
    @Synchronized override fun remove(id: String) { rules.remove(id) }
    @Synchronized override fun clear() { rules.clear(); groups.clear() }
    private val groups = LinkedHashMap<String, MediaGroupImageRule>()
    @Synchronized override fun groupImages() = groups.values.toList()
    @Synchronized override fun putGroupImage(rule: MediaGroupImageRule) { groups.remove(rule.group.ref.id); groups[rule.group.ref.id] = rule }
    @Synchronized override fun removeGroupImage(groupId: String) { groups.remove(groupId) }
}

class FileMediaRuleStore(private val file: File, private val max: Int = 500) : MediaRuleStore {
    private val rules = LinkedHashMap<String, MediaAssignmentRule>()
    private val groups = LinkedHashMap<String, MediaGroupImageRule>()
    init {
        runCatching {
            val saved = if (file.isFile && file.length() < 4_000_000) Json.parse(file.readText()) else null
            saved?.get("groups")?.array?.forEach { j ->
                runCatching {
                    val noun = j["k"]!!.string!!
                    require(noun in setOf(MediaImageGroup.ARTIST, MediaImageGroup.AUTHOR, MediaImageGroup.SERIES))
                    val rule = MediaGroupImageRule(MediaImageGroup(MediaCreatorRef(j["i"]!!.string!!, j["n"]!!.string!!), noun),
                        ArtworkCandidate(j["p"]!!.string!!, j["u"]!!.string!!, ArtworkRole.valueOf(j["r"]!!.string!!),
                            j["w"]?.int, j["h"]?.int, credit = j["c"]?.string), j["at"]?.long ?: 0)
                    groups[rule.group.ref.id] = rule
                }
            }
            saved?.get("rules")?.array?.forEach { j ->
                val c = MediaCodec.candidate(j["c"]) ?: return@forEach
                val r = MediaAssignmentRule(j["id"]!!.string!!, j["t"]!!.string!!, j["f"]!!.string!!, j["y"]?.int, c, j["at"]?.long ?: 0,
                    j["s"]?.int?.takeIf { it in 0..9999 }, j["p"]?.string?.takeIf { it.startsWith("https://") && it.length <= 2048 },
                    j["b"]?.string?.takeIf { it.startsWith("https://") && it.length <= 2048 }, j["sc"]?.int?.takeIf(TileFocus::valid),
                    j["pf"]?.int?.takeIf(TileFocus::valid), j["bf"]?.int?.takeIf(TileFocus::valid))
                rules[r.id] = r
            }
        }
    }
    @Synchronized override fun all() = rules.values.toList()
    @Synchronized override fun put(rule: MediaAssignmentRule) { rules.remove(rule.id); rules[rule.id] = rule; while (rules.size > max) rules.remove(rules.keys.first()); save() }
    @Synchronized override fun remove(id: String) { if (rules.remove(id) != null) save() }
    @Synchronized override fun clear() { rules.clear(); groups.clear(); save() }
    @Synchronized override fun groupImages() = groups.values.toList()
    @Synchronized override fun putGroupImage(rule: MediaGroupImageRule) {
        groups.remove(rule.group.ref.id); groups[rule.group.ref.id] = rule
        while (groups.size > max) groups.remove(groups.keys.first())
        save()
    }
    @Synchronized override fun removeGroupImage(groupId: String) { if (groups.remove(groupId) != null) save() }
    private fun save() = MediaFiles.atomicWrite(file, Json.obj("v" to Json.num(1), "rules" to Json.arr(rules.values.map { r ->
        Json.obj("id" to Json.Str(r.id), "t" to Json.Str(r.normalizedTitle), "f" to Json.Str(r.family), "y" to Json.num(r.year),
            "c" to MediaCodec.candidate(r.candidate), "at" to Json.num(r.createdAtMs), "s" to Json.num(r.season),
            "p" to Json.str(r.posterUrl), "b" to Json.str(r.bannerUrl), "sc" to Json.num(r.squareCrop),
            "pf" to Json.num(r.posterFocus), "bf" to Json.num(r.bannerFocus)) }),
        "groups" to Json.arr(groups.values.map { g -> Json.obj("i" to Json.Str(g.group.ref.id), "n" to Json.Str(g.group.ref.name),
            "k" to Json.Str(g.group.noun), "p" to Json.Str(g.image.provider), "u" to Json.Str(g.image.url), "r" to Json.Str(g.image.role.name),
            "w" to Json.num(g.image.width), "h" to Json.num(g.image.height), "c" to Json.str(g.image.credit),
            "at" to Json.num(g.createdAtMs)) })).encode())
}
