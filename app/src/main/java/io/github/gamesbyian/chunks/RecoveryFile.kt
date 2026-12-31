package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.discovery.FeedSubscription
import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import java.net.URI
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.text.Normalizer
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/**
 * F10.13 encrypted recovery file (owner-approved design in REMOTE-INTEGRATIONS-AND-PREFERENCES): chosen sign-ins,
 * sealed with a key made from a passphrase, so that another device can sign in to the same places.
 *
 * Layout: magic, version, PBKDF2 rounds, salt, nonce, then AES-256-GCM output. Everything before the output is
 * authenticated with it, so one changed byte anywhere makes the file unreadable.
 */
internal object RecoveryFile {
    const val MIN_PASSPHRASE = 12
    const val MAX_PASSPHRASE = 256
    const val MAX_BYTES = 1024 * 1024
    const val ROUNDS = 600_000
    const val MAX_ROUNDS = 5_000_000
    const val FILE_NAME = "chunks-recovery.chunksrecovery"
    private val MAGIC = "CHUNKS-RECOVERY\n".toByteArray(Charsets.US_ASCII)
    private const val VERSION: Byte = 1
    private const val SALT = 16
    private const val NONCE = 12
    private const val TAG = 16
    private val HEADER = MAGIC.size + 1 + 4 + SALT + NONCE

    val NOT_RECOVERY: String get() = tr("recovery_file.this_is_not_a_chunks_recovery_file", "This is not a Chunks recovery file.")
    val OTHER_VERSION: String get() = tr("recovery_file.this_recovery_file_was_made_by_a",
        "This recovery file was made by a different Chunks version.")
    val TOO_LARGE: String get() = tr("recovery_file.this_file_is_too_large_to_be", "This file is too large to be a Chunks recovery file.")
    val WRONG_OR_DAMAGED: String get() = tr("recovery_file.the_passphrase_is_wrong_or_the_file",
        "The passphrase is wrong or the file is damaged. Nothing was changed.")

    /** A saved client's sign-in, exactly as the saved connection holds it. */
    data class Client(
        val kind: RemoteBackendKind, val label: String, val credentials: RemoteCredentials,
        val daemon: String?, /** [PrivateCertificateStore]'s own record. */ val certificate: String?
    ) {
        /** Throws for an address or account that no saved connection could have. */
        val id: String = if (kind == RemoteBackendKind.RTORRENT) RememberedRemoteProfileRoster.identityOf(credentials.endpoint, credentials.username)
            else RemoteBackendIdentity.of(kind, credentials.endpoint, credentials.username, daemon).value
        override fun toString() = "RecoveryFile.Client(<redacted>)"
    }

    /** An SFTP or WebDAV folder address with its account, as [SftpReadRoutes] and [WebDavReadRoutes] write it. */
    data class Server(val route: String, val password: String) {
        override fun toString() = "RecoveryFile.Server(<redacted>)"
    }

    data class Header(val name: String, val value: String, val expiresAt: Long?) {
        override fun toString() = "RecoveryFile.Header(<redacted>)"
    }

    /** A Discover source. A sign-in that is a cookie never goes in. */
    data class Source(
        val label: String, val url: String, val kind: FeedSubscription.Kind, val apiKey: String?,
        val prowlarrBase: String?, val header: Header?
    ) {
        val host: String get() = runCatching { URI(url).host }.getOrNull().orEmpty()
        override fun toString() = "RecoveryFile.Source(<redacted>)"
    }

    data class Contents(val clients: List<Client>, val servers: List<Server>, val sources: List<Source>) {
        val isEmpty get() = clients.isEmpty() && servers.isEmpty() && sources.isEmpty()
        override fun toString() = "RecoveryFile.Contents(<redacted>)"
    }

    class Refused(message: String) : Exception(message)

    fun passphraseProblem(first: String, second: String): String? = when {
        first.length < MIN_PASSPHRASE -> tr("recovery_file.use_at_least_characters",
            "Use at least {minPASSPHRASE} characters.",
            MIN_PASSPHRASE)
        first.length > MAX_PASSPHRASE -> tr("recovery_file.use_at_most_characters",
            "Use at most {maxPASSPHRASE} characters.",
            MAX_PASSPHRASE)
        first != second -> tr("recovery_file.the_two_passphrases_are_different", "The two passphrases are different.")
        else -> null
    }

    /** Slow on purpose. Call off the main thread. */
    fun seal(contents: Contents, passphrase: String, random: SecureRandom = SecureRandom()): ByteArray {
        require(passphrase.length in MIN_PASSPHRASE..MAX_PASSPHRASE && !contents.isEmpty)
        val salt = ByteArray(SALT).also(random::nextBytes)
        val nonce = ByteArray(NONCE).also(random::nextBytes)
        val header = ByteBuffer.allocate(HEADER).put(MAGIC).put(VERSION).putInt(ROUNDS).put(salt).put(nonce).array()
        val plain = encode(contents).toByteArray(Charsets.UTF_8)
        try {
            if (plain.size > MAX_BYTES - HEADER - TAG) throw Refused(tr("recovery_file.this_is_too_much_for_one_recovery",
                "This is too much for one recovery file. Choose fewer."))
            return header + cipher(Cipher.ENCRYPT_MODE, passphrase, ROUNDS, salt, nonce, header).doFinal(plain)
        } finally { plain.fill(0) }
    }

    /** What can be told before a passphrase is asked for. Does no key work. */
    fun problem(file: ByteArray): String? = when {
        file.size > MAX_BYTES -> TOO_LARGE
        file.size < MAGIC.size + 1 || !file.copyOf(MAGIC.size).contentEquals(MAGIC) -> NOT_RECOVERY
        file[MAGIC.size] != VERSION -> OTHER_VERSION
        file.size <= HEADER + TAG || ByteBuffer.wrap(file, MAGIC.size + 1, 4).int !in ROUNDS..MAX_ROUNDS -> NOT_RECOVERY
        else -> null
    }

    /** Slow on purpose. Call off the main thread. */
    fun open(file: ByteArray, passphrase: String): Contents {
        problem(file)?.let { throw Refused(it) }
        val header = file.copyOf(HEADER)
        val fields = ByteBuffer.wrap(header).position(MAGIC.size + 1) as ByteBuffer
        val rounds = fields.int
        val salt = ByteArray(SALT).also { fields.get(it) }
        val nonce = ByteArray(NONCE).also { fields.get(it) }
        val plain = try {
            require(passphrase.length in 1..MAX_PASSPHRASE)
            cipher(Cipher.DECRYPT_MODE, passphrase, rounds, salt, nonce, header).doFinal(file, HEADER, file.size - HEADER)
        } catch (_: Exception) { throw Refused(WRONG_OR_DAMAGED) }
        return try { decode(String(plain, Charsets.UTF_8)) }
            catch (_: Exception) { throw Refused(tr("recovery_file.this_recovery_file_has_contents_chunks_cannot",
                "This recovery file has contents Chunks cannot use. Nothing was changed.")) }
            finally { plain.fill(0) }
    }

    private fun cipher(mode: Int, passphrase: String, rounds: Int, salt: ByteArray, nonce: ByteArray, header: ByteArray): Cipher {
        // Keyboards write accented letters in different ways; the same typed passphrase must give the same key.
        val typed = Normalizer.normalize(passphrase, Normalizer.Form.NFC).toCharArray()
        val spec = PBEKeySpec(typed, salt, rounds, 256)
        val key = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
            finally { spec.clearPassword(); typed.fill('\u0000') }
        try {
            return Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG * 8, nonce))
                updateAAD(header)
            }
        } finally { key.fill(0) }
    }

    private fun encode(contents: Contents): String = JSONObject()
        .put("clients", JSONArray(contents.clients.map {
            JSONObject().put("type", PortableSetup.clientKey(it.kind)).put("name", it.label).put("address", it.credentials.endpoint)
                .put("user", it.credentials.username).put("password", it.credentials.password)
                .putOpt("daemon", it.daemon).putOpt("certificate", it.certificate)
        }))
        .put("servers", JSONArray(contents.servers.map { JSONObject().put("route", it.route).put("password", it.password) }))
        .put("sources", JSONArray(contents.sources.map { source ->
            JSONObject().put("name", source.label).put("address", source.url).put("type", source.kind.name)
                .putOpt("key", source.apiKey).putOpt("prowlarr", source.prowlarrBase)
                .putOpt("header", source.header?.let { JSONObject().put("name", it.name).put("value", it.value).putOpt("until", it.expiresAt) })
        })).toString()

    /** One damaged entry refuses the whole file; nothing in it is guessed at. */
    private fun decode(text: String): Contents {
        val json = ExactRpcJson.objectBody(text)
        fun <T> rows(name: String, max: Int, read: (JSONObject) -> T): List<T> = json.getJSONArray(name).let { all ->
            require(all.length() <= max)
            (0 until all.length()).map { read(all.getJSONObject(it)) }
        }
        fun JSONObject.secret(sizes: IntRange) = (get("password") as String).also { require(it.length in sizes) }
        fun JSONObject.text(name: String, sizes: IntRange) = (get(name) as String).also { value ->
            require(value.length in sizes && value.none(Char::isISOControl))
        }
        fun JSONObject.maybe(name: String, sizes: IntRange) = if (has(name)) text(name, sizes) else null
        val clients = rows("clients", MAX_CLIENTS) { row ->
            val kind = RemoteBackendKind.entries.single { PortableSetup.clientKey(it) == row.getString("type") }
            Client(kind, row.text("name", 1..100).also { require(RememberedRemoteProfileRoster.validFriendlyName(it)) },
                RemoteCredentials(row.text("address", 1..2048).also { require(portable(it)) }, row.text("user", 0..512), row.secret(0..4096)),
                row.maybe("daemon", 1..512), row.maybe("certificate", 1..200_000))
        }
        val servers = rows("servers", MAX_SERVERS) { row ->
            Server(row.text("route", 1..4096).also { require(isAccountRoute(it) && serverRouteLabel(it) != null) }, row.secret(1..512))
        }
        val sources = rows("sources", MAX_SOURCES) { row ->
            Source(row.text("name", 1..80), row.text("address", 1..4096), FeedSubscription.Kind.valueOf(row.getString("type")),
                row.maybe("key", 1..200), row.maybe("prowlarr", 1..4096), if (!row.has("header")) null else row.getJSONObject("header").let {
                    Header(it.text("name", 1..64), it.text("value", 1..4096), if (it.has("until")) it.getLong("until") else null)
                })
        }
        require(clients.map { it.id }.distinct().size == clients.size && servers.map { it.route }.distinct().size == servers.size)
        return Contents(clients, servers, sources).also { require(!it.isEmpty) }
    }

    /** An HTTPS address without a login, query or fragment: the only kind that goes in or comes out. */
    fun portable(address: String): Boolean = try {
        val uri = URI(address)
        uri.scheme.equals("https", true) && !uri.host.isNullOrEmpty() && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null
    } catch (_: Exception) { false }

    /** Both saved-client lists, full. */
    private const val MAX_CLIENTS = 24
    const val MAX_SERVERS = 24
    private const val MAX_SOURCES = 100
}
