package io.github.gamesbyian.chunks.rpc

import java.net.URI
import java.net.UnknownHostException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.SocketException
import java.io.EOFException
import java.net.NoRouteToHostException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import javax.net.ssl.SSLException

/**
 * Bounded, same-origin, read-only discovery for rTorrent XML-RPC gateways.
 *
 * Only a bare host is eligible for multi-path discovery. A pasted ruTorrent
 * web root is mapped to its *own* plugin, and any explicit RPC address is
 * tested verbatim. In particular, rutorrent2 must never fall through to the
 * primary rutorrent instance and accidentally display/mutate its transfers.
 *
 * No insecure-HTTP downgrade, sibling-host guessing, redirects, DNS/IP scan,
 * password embedding, common-credential sweeps or mutations.
 */
object RemoteSmartConnect {
    // Some reverse proxies decode path escapes before selecting a tenant
    // mount. An encoded separator/control must not change which rTorrent
    // instance an explicit user path actually reaches.
    private val ambiguousPathEscape =
        Regex("(?i)%(?:25)*(?:2f|5c|0[0-9a-f]|1[0-9a-f]|7f)")
    // The transport already refuses traversal after repeated proxy decoding.
    // Reject the same aliases in discovery before sending any credentials.
    private val dotTraversalSegment =
        Regex("(?i)(?:^|/)(?:\\.|%(?:25)*2e){1,2}(?:/|$)")

    data class Candidate(val endpoint: String, val description: String)
    data class Verified<T>(
        val credentials: RemoteCredentials,
        val response: T,
        val description: String,
        val attempts: Int
    )

    /** One tried candidate, safe to show: description, path only, outcome. */
    data class Attempt(val description: String, val path: String, val outcome: String)

    class ConnectionFailed(
        val category: Category,
        val tested: Int,
        val attempts: List<Attempt> = emptyList(),
        /** F08.12: where a NETWORK or TLS failure happened, from the exception class only; null when unknown. */
        val stage: TransportFailure.Stage? = null
    ) : IOException(
        when (category) {
            Category.AUTH -> "Login rejected. Check the username/password for this rTorrent instance."
            Category.IDENTITY -> "The RPC gateway allowed public reads without verifying the supplied login. Check the exact account endpoint or connect anonymously only if that is intentional."
            Category.PROXY -> "A network proxy requires separate authentication (HTTP 407). Chunks stopped endpoint discovery."
            Category.RATE_LIMIT -> "The server is limiting connection attempts (HTTP 429). Chunks stopped checking addresses to protect your login."
            Category.TLS -> "Secure connection failed. Check the HTTPS hostname/certificate. Chunks will not bypass TLS."
            Category.NETWORK -> "The host is unreachable or did not respond. Check its address and network."
            Category.SERVICE -> "The seedbox gateway could not process a read-only connection check. Chunks stopped checking other paths rather than risking another instance."
            Category.PROTOCOL -> "The endpoint answered, but its rTorrent identity could not be verified. Chunks stopped looking at other paths."
            Category.ENDPOINT -> "No compatible rTorrent XML-RPC endpoint was verified. Paste the complete ruTorrent URL, or enter your provider's exact RPC path under Advanced connection settings."
        }
    )

    enum class Category { AUTH, IDENTITY, PROXY, RATE_LIMIT, TLS, NETWORK, SERVICE, PROTOCOL, ENDPOINT }

    /** Targeted next steps for a failed connection; never echoes secrets. */
    fun repairAdvice(failure: ConnectionFailed, input: String): List<String> {
        val explicit = "://" in input && try {
            URI(input.trim()).rawPath.orEmpty().trim('/').isNotEmpty()
        } catch (_: Exception) { false }
        // A classified connection stage (DNS, refused, timeout, certificate...) leads the generic advice.
        val stage = failure.stage?.takeIf { failure.category == Category.NETWORK || failure.category == Category.TLS }
            ?.explanation
        return listOfNotNull(stage) + when (failure.category) {
            Category.RATE_LIMIT -> listOf(
                "The server asked Chunks to stop making connection attempts.",
                "Check the provider status or try connecting later; Chunks will not automatically retry with your credentials.")
            Category.PROXY -> listOf(
                "Check whether your network, VPN or company proxy requires separate sign-in.",
                "A proxy login cannot be fixed by guessing rTorrent paths or changing the seedbox password.")
            Category.IDENTITY -> listOf(
                "The endpoint returned version and transfers without challenging the supplied login.",
                "Confirm the exact ruTorrent/HTTP-RPC address for this account and instance.",
                "If the endpoint intentionally permits anonymous access, clear both login fields before connecting.")
            Category.AUTH -> listOf(
                "Use the same username and password that open ruTorrent in your browser.",
                "Some providers use a separate web-UI password from the SSH/FTP one.",
                "Chunks stopped after the login was refused so repeated guesses cannot lock your account.")
            Category.TLS -> listOf(
                "Open the same address in your device's browser and check that it shows a valid padlock.",
                "If your server uses its own certificate, open Private certificate below and enter its fingerprint or add its authority. " +
                    "Chunks never skips certificate checks.")
            Category.NETWORK -> listOf(
                "Check the hostname for typos and that the local device is online.",
                "If the host is only reachable on a home network or VPN, connect to that network first.")
            Category.SERVICE -> listOf(
                "The exact seedbox gateway returned a server-side error; it may be temporarily unavailable.",
                "Check your provider status or retry this exact address later. Chunks will not search other account paths after this response.")
            Category.PROTOCOL -> listOf(
                "The endpoint replied, but Chunks could not prove that the response came from the expected rTorrent instance.",
                "Paste your exact ruTorrent or XML-RPC address; Chunks will not try another account path after an ambiguous reply.")
            Category.ENDPOINT -> buildList {
                if (!explicit) add("Open ruTorrent in your browser and paste the full address from the address bar " +
                    "(for example https://host/username/rutorrent/).")
                else add("Check that this exact address opens ruTorrent or your provider's RPC page in a browser.")
                add("If your provider documents an XML-RPC address (often ending in /RPC2 or /RPC1), paste that instead.")
                if (failure.attempts.any { it.outcome.startsWith("No rTorrent gateway") })
                    add("Addresses answering “not found” are not the right path on this server.")
            }
        }
    }

    /** Short user-facing reason for one candidate's failure. */
    internal fun describe(failure: Exception): String {
        val message = failure.message.orEmpty()
        val status = Regex("(?i)HTTP(?:/\\d+(?:\\.\\d+)?)?\\s+(\\d{3})").find(message)?.groupValues?.get(1)?.toIntOrNull()
        return when {
            failure is RpcFault -> "Answered, but rTorrent refused the read-only check"
            status == 404 -> "No rTorrent gateway here (HTTP 404)"
            status == 401 || status == 403 -> "Login refused (HTTP $status)"
            status == 407 -> "Network proxy authentication required (HTTP 407)"
            status == 429 -> "Server rate limit reached (HTTP 429)"
            status in 300..399 -> "Redirected (HTTP $status); Chunks does not follow redirects with your login"
            status != null -> "Server error (HTTP $status)"
            failure is RpcReplyTooLarge -> "Answered with an unexpectedly large reply"
            else -> "Answered, but not with an rTorrent XML-RPC reply"
        }
    }

    /**
     * Advanced manual endpoint: joins a hostname (or bare origin) with an
     * exact RPC path such as `/RPC2`, so [candidates] tests only that one
     * address. A blank path returns [input] unchanged. Refuses an input that
     * already names a path, so the two fields can never disagree about which
     * instance is meant.
     */
    fun withExactPath(input: String, rpcPath: String): String {
        val path = rpcPath.trim()
        if (path.isEmpty()) return input
        require(path.length <= 512 && path.startsWith("/") && "//" !in path &&
            !ambiguousPathEscape.containsMatchIn(path) &&
            !dotTraversalSegment.containsMatchIn(path) &&
            Regex("[A-Za-z0-9._~%/-]+").matches(path) &&
            path.split('/').none { it == "." || it == ".." || it.equals("%2e", true) ||
                it.equals("%2e%2e", true) || it.equals(".%2e", true) || it.equals("%2e.", true) }) {
            "Enter an RPC path that starts with / (for example /RPC2), without spaces, ? or #"
        }
        val raw = input.trim()
        val uri = try { URI(if ("://" in raw) raw else "https://$raw") }
            catch (_: Exception) { throw IllegalArgumentException("Enter a valid seedbox address") }
        // Even the advanced-path join must not silently discard an ambiguous
        // supplied host path such as https://host// before adding /RPC2.
        require("//" !in uri.rawPath.orEmpty()) {
            "Ambiguous endpoint path; use one slash between path segments"
        }
        require(uri.rawPath.orEmpty().trim('/').isEmpty() && uri.rawQuery == null &&
            uri.rawFragment == null && uri.rawUserInfo == null) {
            "The address already includes a path or credentials. Enter only the hostname."
        }
        return "${uri.scheme}://${uri.rawAuthority}$path"
    }

    /** No network access, no login attempts, at most six HTTPS candidates. */
    fun candidates(input: String, username: String): List<Candidate> {
        val raw = input.trim()
        require(raw.isNotEmpty() && raw.length <= 2048) { "Enter a valid seedbox address" }
        // Accept a hostname pasted from a provider dashboard, without
        // asking the user to type https:// themselves.
        val prepared = if ("://" in raw) raw else "https://$raw"
        // URISyntaxException includes the entire rejected input in its
        // message. Never surface a pasted token/password through diagnostics.
        val uri = try { URI(prepared) }
            catch (_: Exception) { throw IllegalArgumentException("Enter a valid seedbox address") }
        require(uri.scheme.equals("https", true) ||
            (uri.scheme.equals("http", true) &&
                uri.host in setOf("localhost", "127.0.0.1", "[::1]"))) {
            "A secure HTTPS address is required"
        }
        require(!uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
            uri.rawQuery == null && uri.rawFragment == null &&
            (uri.rawAuthority?.length?.let { it in 1..255 } == true)) {
            "Enter a host/URL without embedded credentials, query or fragment"
        }
        val origin = "${uri.scheme.lowercase()}://${uri.rawAuthority}"
        // Never collapse a pasted // path into hostname-only discovery or
        // trust inconsistent reverse-proxy normalization of tenant mounts.
        // Literal repeated separators have no single stable account route.
        val suppliedPath = uri.rawPath.orEmpty()
        require("//" !in suppliedPath) { "Ambiguous endpoint path; use one slash between path segments" }
        val rawPath = suppliedPath.trimEnd('/')
        // Avoid URI normalization/path traversal changing the intended tenant
        // or accidentally selecting a different backend mount.
        require(!dotTraversalSegment.containsMatchIn(rawPath) &&
            !ambiguousPathEscape.containsMatchIn(rawPath)) {
            "Unsafe path segments in endpoint address"
        }
        val entries = linkedMapOf<String, Candidate>()
        fun add(path: String, description: String) {
            if (entries.size >= 6) return
            val endpoint = RemoteEndpointHints.rpcAddress(origin + path)
            entries.putIfAbsent(endpoint, Candidate(endpoint, description))
        }

        // Full provider URLs take precedence. NEVER escape a chosen instance.
        val webRoot = when {
            Regex("(?i)(?:^|/)rutorrent[0-9]{0,3}$").containsMatchIn(rawPath) -> rawPath
            Regex("(?i)(?:^|/)rutorrent[0-9]{0,3}/index\\.(?:php|html)$")
                .containsMatchIn(rawPath) -> rawPath.substringBeforeLast('/')
            else -> null
        }
        if (webRoot != null) {
            // Feral documents a separate /ACCOUNT/rtorrent/rpc gateway.
            // ACCOUNT is taken only from the pasted ruTorrent path, *not*
            // from the HTTP auth username (often literally "rutorrent").
            if (uri.host.endsWith(".feralhosting.com", true) &&
                Regex("^/[^/]+/rutorrent$", RegexOption.IGNORE_CASE).matches(webRoot)) {
                add(webRoot.removeSuffix("/rutorrent") + "/rtorrent/rpc", "Feral nginx XML-RPC")
            }
            add("$webRoot/plugins/httprpc/action.php", "This ruTorrent instance")
            return entries.values.toList()
        }
        if (rawPath.isNotBlank()) {
            // /RPC1, /RPC2, /xmlrpc, /username, and custom mounts are exact.
            // Refuse to search other mounts behind an explicit URL.
            add(rawPath, "Provided RPC address")
            return entries.values.toList()
        }

        // HTTP principals are opaque. Do not turn " alice " into the tenant
        // mount /alice/ during hostname-only discovery. Such accounts must
        // paste their exact RPC/ruTorrent path; authentication itself still
        // sends the supplied username verbatim.
        val safeUser = username.takeIf {
            it == it.trim() && it.length in 1..64 &&
                Regex("[A-Za-z0-9_.-]+").matches(it) &&
                it != "." && it != ".."
        }
        // Reviewed provider templates (source URL + date in the catalog), or
        // bounded generic nginx/Apache patterns. Custom providers remain
        // possible through an explicit, user-pasted full URL.
        for ((path, description) in RemoteProviderCatalog.plan(uri.host, safeUser)) add(path, description)
        return entries.values.toList()
    }

    /**
     * The probe must perform only idempotent reads: authenticated version and
     * a complete accepted transfer view. A 200 login page or a version-only
     * response must not be mistaken for a connected profile.
     *
     * A bad password/cert or unreachable host ends the process immediately:
     * guessing more paths could lock accounts or expose credentials.
     */
    suspend fun <T> connect(
        input: String,
        username: String,
        password: String,
        /** Called before each candidate: 1-based index, total, candidate. */
        onAttempt: (Int, Int, Candidate) -> Unit = { _, _, _ -> },
        probe: suspend (RemoteCredentials) -> T
    ): Verified<T> {
        val choices = candidates(input, username)
        var attempted = 0
        val attempts = ArrayList<Attempt>()
        for (candidate in choices) {
            attempted++
            onAttempt(attempted, choices.size, candidate)
            val path = try { URI(candidate.endpoint).rawPath.orEmpty().ifEmpty { "/" } }
                catch (_: Exception) { "/" }
            val credentials = RemoteCredentials(candidate.endpoint, username, password)
            try {
                val result = probe(credentials)
                return Verified(credentials, result, candidate.description, attempted)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                val category = when {
                    failure is RemoteIdentityUnverified -> Category.IDENTITY
                    failure is SSLException -> Category.TLS
                    // Connection resets and prematurely truncated response
                    // streams do not prove the current RPC path is wrong.
                    // Never let them trigger another credential-bearing path probe.
                    failure is UnknownHostException || failure is ConnectException ||
                        failure is SocketTimeoutException || failure is SocketException ||
                        failure is EOFException || failure is NoRouteToHostException -> Category.NETWORK
                    failure is IOException &&
                        Regex("(?i)HTTP(?:/\\d+(?:\\.\\d+)?)?\\s+429(?:\\D|$)")
                            .containsMatchIn(failure.message.orEmpty()) -> Category.RATE_LIMIT
                    failure is IOException &&
                        Regex("(?i)HTTP(?:/\\d+(?:\\.\\d+)?)?\\s+407(?:\\D|$)")
                            .containsMatchIn(failure.message.orEmpty()) -> Category.PROXY
                    // A reverse-proxy 5xx is not evidence that its path is
                    // wrong. Trying sibling mounts could target a different
                    // tenant and multiply credential-bearing requests.
                    failure is IOException &&
                        Regex("(?i)HTTP(?:/\\d+(?:\\.\\d+)?)?\\s+5\\d{2}(?:\\D|$)")
                            .containsMatchIn(failure.message.orEmpty()) -> Category.SERVICE
                    failure is IOException &&
                        Regex("(?i)HTTP(?:/\\d+(?:\\.\\d+)?)?\\s+(?:401|403)(?:\\D|$)")
                            .containsMatchIn(failure.message.orEmpty()) ->
                        Category.AUTH
                    failure is IOException && (failure.message.orEmpty().contains("authentication challenge", true) ||
                            failure.message.orEmpty().contains("authentication required", true) ||
                            failure.message.orEmpty().contains("authentication identity", true) ||
                            failure.message.orEmpty().contains("Digest", true)) ->
                        Category.AUTH
                    // A real HTTP 404 is the one safe signal that this
                    // candidate URL has no gateway. RPC faults, malformed
                    // responses and arbitrary IO failures are ambiguous and
                    // must not trigger another credential-bearing path probe.
                    failure is RpcHttpStatusException && failure.status == 404 -> Category.ENDPOINT
                    else -> Category.PROTOCOL
                }
                attempts += Attempt(candidate.description, path, when (category) {
                    Category.ENDPOINT -> describe(failure)
                    Category.AUTH -> "Login refused"
                    Category.IDENTITY -> "Public reads did not authenticate supplied credentials"
                    Category.PROXY -> "Network proxy requires sign-in"
                    Category.RATE_LIMIT -> "Server is limiting connection attempts"
                    Category.TLS -> "Secure connection failed"
                    Category.NETWORK -> "Unreachable"
                    Category.SERVICE -> "Server gateway error; no further paths tried"
                    Category.PROTOCOL -> "Could not verify rTorrent identity; no further paths tried"
                })
                if (category != Category.ENDPOINT)
                    throw ConnectionFailed(category, attempted, attempts,
                        if (category == Category.NETWORK || category == Category.TLS)
                            TransportFailure.stageOf(failure).takeIf { it != TransportFailure.Stage.UNKNOWN }
                        else null)
            }
        }
        throw ConnectionFailed(Category.ENDPOINT, attempted, attempts)
    }
}
