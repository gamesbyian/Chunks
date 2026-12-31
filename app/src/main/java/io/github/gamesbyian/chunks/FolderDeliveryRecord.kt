package io.github.gamesbyian.chunks

import android.util.AtomicFile
import io.github.gamesbyian.chunks.media.PlexNameAnalyzer
import io.github.gamesbyian.chunks.storage.FolderDelivery
import io.github.gamesbyian.chunks.storage.writeVerifiedRecord
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message

/** The on-disk delivery receipt shared by Local delivery and remote folder copies. */
internal object FolderDeliveryRecord {
    enum class Phase(private val labelMessage: Message) {
        WAITING(message("folder_delivery_record.waiting_for_the_download_to_finish", "Waiting for the download to finish")), SENDING(message("folder_delivery_record.delivering", "Delivering")), RETRY(message("folder_delivery_record.will_try_again",
            "Will try again")),
        SIGN_IN(message("folder_delivery_record.enter_the_password_to_continue", "Enter the password to continue")), DONE(message("folder_delivery_record.delivered_and_read_back", "Delivered and read back")), REVIEW(message("common.needs_review", "Needs review")),
        ENDING(message("folder_delivery_record.removing_the_unfinished_file", "Removing the unfinished file"));
        val label: String get() = labelMessage.text
    }

    /** Which of a transfer's wanted files are sent, by file name ending only. */
    enum class Files(private val labelMessage: Message, private val endings: Set<String>?) {
        ALL(message("folder_delivery_record.all_wanted_files", "All wanted files"), null),
        VIDEO(message("folder_delivery_record.only_videos_and_subtitles", "Only videos and subtitles"), PlexNameAnalyzer.videoExtensions + PlexNameAnalyzer.subtitleExtensions),
        MUSIC(message("folder_delivery_record.only_music", "Only music"), setOf("mp3", "flac", "m4a", "m4b", "aac", "ogg", "oga", "opus", "wav", "aif", "aiff", "alac", "ape", "wv", "wma", "dsf", "dff"));
        val label: String get() = labelMessage.text

        fun takes(path: String) = endings == null || path.substringAfterLast('/').substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in endings
    }

    data class Rule(
        val owner: String, val hash: String, val added: Long?, val route: String, val folder: String, val unmetered: Boolean, val charging: Boolean,
        val phase: Phase = Phase.WAITING, val state: FolderDelivery.State = FolderDelivery.State(),
        val note: String? = null, val attempts: Int = 0,
        /** One confirmation. A late step of a forgotten delivery can never write over a new one. */
        val id: String = java.util.UUID.randomUUID().toString(),
        /** The [StandingFolderDeliveries] rule that set this up, if any. */
        val standing: String? = null,
        val files: Files = Files.ALL,
        /** The transfer's wanted bytes when it was last delivered. */
        val wanted: Long? = null,
        /** Copies get [PlexDeliveryNames]. */
        val plex: Boolean = false
    ) {
        val unfinished get() = phase != Phase.DONE && phase != Phase.REVIEW && phase != Phase.ENDING
    }

    /** An unreadable record is kept on disk and never acted on. */
    fun read(stored: File): Rule? = runCatching {
        decode(JSONObject(String(AtomicFile(stored).readFully(), Charsets.UTF_8)))
    }.getOrNull()

    fun write(target: AtomicFile, rule: Rule) {
        target.writeVerifiedRecord(encode(rule).toString().encodeToByteArray())
    }

    fun encode(rule: Rule): JSONObject = JSONObject().put("v", 1).put("owner", rule.owner).put("hash", rule.hash)
        .put("id", rule.id).put("standing", rule.standing ?: JSONObject.NULL).put("files", rule.files.name).put("added", rule.added ?: JSONObject.NULL).put("route", rule.route)
        .put("folder", rule.folder).put("unmetered", rule.unmetered).put("charging", rule.charging)
        .put("phase", rule.phase.name).put("note", rule.note ?: JSONObject.NULL).put("attempts", rule.attempts)
        .put("remote", rule.state.folder.name).put("part", rule.state.part ?: JSONObject.NULL)
        .put("partOf", rule.state.partOf ?: JSONObject.NULL)
        .put("appends", rule.state.appends).put("pieces", rule.state.pieces)
        .put("joining", rule.state.joining)
        .put("held", JSONObject().apply { rule.state.held.forEach { (key, file) ->
            put(key, JSONObject().put("size", file.size).put("sha256", file.sha256)) } })
        .put("replace", JSONArray(rule.state.replace)).put("aside", rule.state.aside ?: JSONObject.NULL)
        .put("asideOf", rule.state.asideOf ?: JSONObject.NULL)
        .put("sent", JSONObject(rule.state.sent as Map<*, *>)).put("verified", JSONArray(rule.state.verified))
        .put("partHeld", rule.state.partHeld?.let { JSONObject().put("size", it.size).put("sha256", it.sha256) } ?: JSONObject.NULL)
        .put("restarts", rule.state.restarts)
        .put("wanted", rule.wanted ?: JSONObject.NULL).put("plex", rule.plex)

    fun decode(json: JSONObject): Rule {
        require(json.getInt("v") == 1)
        fun text(name: String) = if (json.isNull(name)) null else json.getString(name)
        val sent = json.getJSONObject("sent")
        val verified = json.getJSONArray("verified")
        val held = json.optJSONObject("held") ?: JSONObject()
        val replace = json.optJSONArray("replace") ?: JSONArray()
        return Rule(
            owner = json.getString("owner"),
            hash = json.getString("hash"),
            added = if (json.isNull("added")) null else json.getLong("added"),
            route = json.getString("route"),
            folder = json.getString("folder"),
            unmetered = json.getBoolean("unmetered"),
            charging = json.getBoolean("charging"),
            phase = Phase.valueOf(json.getString("phase")),
            state = FolderDelivery.State(
                folder = FolderDelivery.Folder.valueOf(json.getString("remote")),
                part = text("part"),
                partOf = text("partOf"),
                sent = sent.keys().asSequence().associateWith(sent::getString),
                verified = buildSet { repeat(verified.length()) { add(verified.getString(it)) } },
                appends = json.optBoolean("appends"),
                pieces = json.optBoolean("pieces"),
                joining = json.optBoolean("joining"),
                held = held.keys().asSequence().associateWith { key ->
                    held.getJSONObject(key).let { FolderDelivery.Held(it.getLong("size"), it.getString("sha256")) }
                },
                replace = buildSet { repeat(replace.length()) { add(replace.getString(it)) } },
                aside = text("aside"),
                asideOf = text("asideOf"),
                partHeld = json.optJSONObject("partHeld")?.let {
                    FolderDelivery.Held(it.getLong("size"), it.getString("sha256"))
                },
                restarts = json.optBoolean("restarts")
            ),
            note = text("note"),
            attempts = json.getInt("attempts"),
            id = json.getString("id"),
            standing = text("standing"),
            files = Files.valueOf(json.optString("files", Files.ALL.name)),
            wanted = if (json.isNull("wanted")) null else json.getLong("wanted"),
            plex = json.optBoolean("plex")
        )
    }
}
