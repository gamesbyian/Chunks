package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import java.net.URI
import org.json.JSONArray
import org.json.JSONObject

/** What a person may have to enter for one client. Chunks decides this from the client type; a file never does. */
internal enum class SignInField(val key: String, private val title: Message) {
    USERNAME("username", message("setup_guidance.username", "Username")),
    PASSWORD("password", message("setup_guidance.password", "Password")),
    RPC_SECRET("rpcSecret", message("setup_guidance.rpc_secret", "RPC secret")),
    DAEMON("daemon", message("setup_guidance.daemon", "Deluge daemon ID"));
    val label: String get() = title.text

    companion object {
        fun of(client: RemoteBackendKind): List<SignInField> = when (client) {
            RemoteBackendKind.DELUGE -> listOf(PASSWORD, DAEMON)
            RemoteBackendKind.ARIA2 -> listOf(RPC_SECRET)
            else -> listOf(USERNAME, PASSWORD)
        }

        /** Whether Connect can start without it. The client can still refuse. */
        fun optional(client: RemoteBackendKind, field: SignInField) = when (client) {
            RemoteBackendKind.RTORRENT -> true
            RemoteBackendKind.BIGLYBT -> false
            else -> field == USERNAME || field == DAEMON
        }

        /** Chunks' own guidance: true for every installation of the client, so it names no provider. */
        fun help(client: RemoteBackendKind): String = when (client) {
            RemoteBackendKind.RTORRENT -> tr("setup_guidance.help_rtorrent",
                "The login of your ruTorrent page or of your host's RPC address. Your host's control panel or welcome message has it.")
            RemoteBackendKind.QBITTORRENT -> tr("setup_guidance.help_qbittorrent",
                "The login of the qBittorrent Web UI. On that computer: Tools > Options > Web UI > Authentication.")
            RemoteBackendKind.TRANSMISSION -> tr("setup_guidance.help_transmission",
                "The login for Transmission's remote access. On that computer it is with the remote settings, or rpc-username in settings.json. The password cannot be read back there, only changed.")
            RemoteBackendKind.DELUGE -> tr("setup_guidance.help_deluge",
                "The password of the Deluge Web UI, not of the daemon. You can change it in the Web UI under Preferences > Interface.")
            RemoteBackendKind.ARIA2 -> tr("setup_guidance.help_aria2",
                "The value of rpc-secret in aria2's configuration, or after --rpc-secret where aria2 is started.")
            RemoteBackendKind.BIGLYBT -> tr("setup_guidance.help_biglybt",
                "The login of BiglyBT's web remote. On that computer: Options > Plugins, at the web remote's settings.")
        }
    }
}

/**
 * Optional advice in a settings file about where to find a sign-in, for one client of the same file. It is someone's text:
 * it is shown as a suggestion, and it never names a field, an address or a rule that Chunks follows.
 */
internal data class SetupGuidance(val client: RemoteBackendKind, val name: String, val field: SignInField, val text: String,
                                  /** Host and path of public documentation. Shown as text and never opened or read. */
                                  val source: String?, val appliesTo: String?) {
    fun about(entry: PortableSetup.Entry) = entry.client == client && entry.label == name

    companion object {
        const val PART = "signInHelp"
        const val MAX_ROWS = 48
        const val MAX_TEXT = 400
        const val MAX_SOURCE = 200
        const val MAX_APPLIES = 60
        private val REQUIRED = setOf("client", "name", "field", "text")
        private val ALLOWED = REQUIRED + setOf("source", "appliesTo")
        // "password: hunter2" is an answer, not advice. A long run of letters and digits is a key.
        private val ANSWER = Regex("\\b(?:pass(?:word|wd|phrase|code)?|secret|token|api[ _-]?key|cookie|username|user|login)\\s*(?:[:=]|is\\s*[\"'“])\\s*\\S", RegexOption.IGNORE_CASE)
        private val KEY = Regex("(?=[A-Za-z0-9+_=-]*[0-9])(?=[A-Za-z0-9+_=-]*[A-Za-z])[A-Za-z0-9+_=-]{24,}")

        /** Throws for anything unexpected, so that the whole file is refused as one. */
        fun decode(rows: JSONArray, entries: List<PortableSetup.Entry>): List<SetupGuidance> {
            require(rows.length() in 1..MAX_ROWS)
            val found = List(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                val keys = row.keys().asSequence().toSet()
                require(keys.containsAll(REQUIRED) && ALLOWED.containsAll(keys))
                val client = RemoteBackendKind.entries.single { PortableSetup.clientKey(it) == row.get("client") }
                val name = row.get("name") as String
                val field = SignInField.entries.single { it.key == row.get("field") }
                require(field in SignInField.of(client) && entries.count { it.client == client && it.label == name } == 1)
                SetupGuidance(client, name, field, plain(row.get("text") as String, MAX_TEXT),
                    if ("source" in keys) source(row.get("source") as String) else null,
                    if ("appliesTo" in keys) plain(row.get("appliesTo") as String, MAX_APPLIES) else null)
            }
            require(found.distinctBy { Triple(it.client, it.name, it.field) }.size == found.size)
            return found
        }

        fun encode(rows: List<SetupGuidance>) = JSONArray().also { out ->
            for (row in rows) out.put(JSONObject().put("client", PortableSetup.clientKey(row.client)).put("name", row.name)
                .put("field", row.field.key).put("text", row.text).also { json ->
                    row.source?.let { json.put("source", it) }; row.appliesTo?.let { json.put("appliesTo", it) }
                })
        }

        private fun plain(text: String, limit: Int): String {
            require(text.isNotBlank() && text.length <= limit && text == text.trim())
            require(text.none { it.isISOControl() || it in '\u200B'..'\u200F' || it in '\u2028'..'\u202E' || it in '\u2060'..'\u2069' || it == '\uFEFF' })
            require(!ANSWER.containsMatchIn(text) && !KEY.containsMatchIn(text))
            return text
        }

        private fun source(text: String): String {
            plain(text, MAX_SOURCE)
            val uri = URI(text)
            require(uri.scheme == "https" && !uri.host.isNullOrBlank() && '.' in uri.host && uri.port == -1 && uri.rawUserInfo == null &&
                uri.rawQuery == null && uri.rawFragment == null)
            return text
        }
    }
}
