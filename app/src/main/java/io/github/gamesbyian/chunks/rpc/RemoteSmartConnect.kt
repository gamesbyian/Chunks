package io.github.gamesbyian.chunks.rpc

import java.net.URI
import java.io.IOException
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.tr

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
    private val exactPathCharacters = Regex("[A-Za-z0-9._~%/-]+")
    private val legacyHttpFailures = listOf(
        "429" to Category.RATE_LIMIT,
        "407" to Category.PROXY,
        "5\\d{2}" to Category.SERVICE,
        "(?:401|403)" to Category.AUTH
    ).map { (status, category) -> Regex("(?i)HTTP(?:/\\d+(?:\\.\\d+)?)?\\s+$status(?:\\D|$)") to category }

    private val NO_GATEWAY: String get() = tr("rpc.remote_smart_connect.no_rtorrent_gateway_here_http_404", "No rTorrent gateway here (HTTP 404)")

    data class Candidate(val endpoint: String, val description: String)
    data class Verified<T>(
        val credentials: RemoteCredentials,
        val response: T,
        val description: String,
        val attempts: Int
    )

    /** One tried candidate, safe to show: description, path only, outcome. */
    data class Attempt(val description: String, val path: String, val outcome: String, val notFound: Boolean = false)

    class ConnectionFailed(
        val category: Category,
        val tested: Int,
        val attempts: List<Attempt> = emptyList(),
        /** F08.12: where a NETWORK or TLS failure happened, from the exception class only; null when unknown. */
        val stage: TransportFailure.Stage? = null
    ) : IOException(
        when (category) {
            Category.AUTH -> tr("rpc.remote_smart_connect.login_rejected_check_the_username_password_for",
                "Login rejected. Check the username/password for this rTorrent instance.")
            Category.IDENTITY -> tr("rpc.remote_smart_connect.the_rpc_gateway_allowed_public_reads_without",
                "The RPC gateway allowed public reads without verifying the supplied login. Check the exact account endpoint or " +
                "connect anonymously only if that is intentional.")
            Category.PROXY -> tr("rpc.remote_smart_connect.a_network_proxy_requires_separate_authentication_http",
                "A network proxy requires separate authentication (HTTP 407). Chunks stopped endpoint discovery.")
            Category.RATE_LIMIT -> tr("rpc.remote_smart_connect.the_server_is_limiting_connection_attempts_http",
                "The server is limiting connection attempts (HTTP 429). Chunks stopped checking addresses to protect your login.")
            Category.TLS -> tr("rpc.remote_smart_connect.secure_connection_failed_check_the_https_hostname",
                "Secure connection failed. Check the HTTPS hostname/certificate. Chunks will not bypass TLS.")
            Category.NETWORK -> tr("rpc.remote_smart_connect.the_host_is_unreachable_or_did_not",
                "The host is unreachable or did not respond. Check its address and network.")
            Category.SERVICE -> tr("rpc.remote_smart_connect.the_seedbox_gateway_could_not_process_a",
                "The seedbox gateway could not process a read-only connection check. Chunks stopped checking other paths rather than " +
                "risking another instance.")
            Category.PROTOCOL -> tr("rpc.remote_smart_connect.the_endpoint_answered_but_its_rtorrent_identity",
                "The endpoint answered, but its rTorrent identity could not be verified. Chunks stopped looking at other paths.")
            Category.ENDPOINT -> tr("rpc.remote_smart_connect.no_compatible_rtorrent_xml_rpc_endpoint_was",
                "No compatible rTorrent XML-RPC endpoint was verified. Paste the complete ruTorrent URL, or enter your provider's " +
                "exact RPC path under Advanced connection settings.")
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
                tr("rpc.remote_smart_connect.the_server_asked_chunks_to_stop_making",
                    "The server asked Chunks to stop making connection attempts."),
                tr("rpc.remote_smart_connect.check_the_provider_status_or_try_connecting",
                    "Check the provider status or try connecting later; Chunks will not automatically retry with your credentials."))
            Category.PROXY -> listOf(
                tr("rpc.remote_smart_connect.check_whether_your_network_vpn_or_company",
                    "Check whether your network, VPN or company proxy requires separate sign-in."),
                tr("rpc.remote_smart_connect.a_proxy_login_cannot_be_fixed_by",
                    "A proxy login cannot be fixed by guessing rTorrent paths or changing the seedbox password."))
            Category.IDENTITY -> listOf(
                tr("rpc.remote_smart_connect.the_endpoint_returned_version_and_transfers_without",
                    "The endpoint returned version and transfers without challenging the supplied login."),
                tr("rpc.remote_smart_connect.confirm_the_exact_rutorrent_http_rpc_address",
                    "Confirm the exact ruTorrent/HTTP-RPC address for this account and instance."),
                tr("rpc.remote_smart_connect.if_the_endpoint_intentionally_permits_anonymous_access",
                    "If the endpoint intentionally permits anonymous access, clear both login fields before connecting."))
            Category.AUTH -> listOf(
                tr("rpc.remote_smart_connect.use_the_same_username_and_password_that",
                    "Use the same username and password that open ruTorrent in your browser."),
                tr("rpc.remote_smart_connect.some_providers_use_a_separate_web_ui",
                    "Some providers use a separate web-UI password from the SSH/FTP one."),
                tr("rpc.remote_smart_connect.chunks_stopped_after_the_login_was_refused",
                    "Chunks stopped after the login was refused so repeated guesses cannot lock your account."))
            Category.TLS -> listOf(
                tr("rpc.remote_smart_connect.open_the_same_address_in_your_devices",
                    "Open the same address in your device's browser and check that it shows a valid padlock."),
                tr("rpc.remote_smart_connect.if_your_server_uses_its_own_certificate",
                    "If your server uses its own certificate, open Private certificate below and enter its fingerprint or add its " +
                    "authority. Chunks never skips certificate checks."))
            Category.NETWORK -> listOf(
                tr("rpc.remote_smart_connect.check_the_hostname_for_typos_and_that",
                    "Check the hostname for typos and that the local device is online."),
                tr("rpc.remote_smart_connect.if_the_host_is_only_reachable_on",
                    "If the host is only reachable on a home network or VPN, connect to that network first."))
            Category.SERVICE -> listOf(
                tr("rpc.remote_smart_connect.the_exact_seedbox_gateway_returned_a_server",
                    "The exact seedbox gateway returned a server-side error; it may be temporarily unavailable."),
                tr("rpc.remote_smart_connect.check_your_provider_status_or_retry_this",
                    "Check your provider status or retry this exact address later. Chunks will not search other account paths after " +
                    "this response."))
            Category.PROTOCOL -> listOf(
                tr("rpc.remote_smart_connect.the_endpoint_replied_but_chunks_could_not",
                    "The endpoint replied, but Chunks could not prove that the response came from the expected rTorrent instance."),
                tr("rpc.remote_smart_connect.paste_your_exact_rutorrent_or_xml_rpc",
                    "Paste your exact ruTorrent or XML-RPC address; Chunks will not try another account path after an ambiguous " +
                    "reply."))
            Category.ENDPOINT -> buildList {
                if (!explicit) add(tr("rpc.remote_smart_connect.open_rutorrent_in_your_browser_and_paste",
                    "Open ruTorrent in your browser and paste the full address from the address bar (for example " +
                    "https://host/username/rutorrent/)."))
                else add(tr("rpc.remote_smart_connect.check_that_this_exact_address_opens_rutorrent",
                    "Check that this exact address opens ruTorrent or your provider's RPC page in a browser."))
                add(tr("rpc.remote_smart_connect.if_your_provider_documents_an_xml_rpc",
                    "If your provider documents an XML-RPC address (often ending in /RPC2 or /RPC1), paste that instead."))
                if (failure.attempts.any { it.notFound })
                    add(tr("rpc.remote_smart_connect.addresses_answering_not_found_are_not_the",
                        "Addresses answering “not found” are not the right path on this server."))
            }
        }
    }

    /** Short user-facing reason for one candidate's failure. */
    internal fun describe(failure: Exception): String {
        val message = failure.message.orEmpty()
        val status = (failure as? RpcHttpStatusException)?.status ?: Regex("(?i)HTTP(?:/\\d+(?:\\.\\d+)?)?\\s+(\\d{3})").find(message)?.groupValues?.get(1)?.toIntOrNull()
        return when {
            failure is RpcFault -> tr("rpc.remote_smart_connect.answered_but_rtorrent_refused_the_read_only",
                "Answered, but rTorrent refused the read-only check")
            status == 404 -> NO_GATEWAY
            status == 401 || status == 403 -> tr("rpc.remote_smart_connect.login_refused_http", "Login refused (HTTP {status})", status)
            status == 407 -> tr("rpc.remote_smart_connect.network_proxy_authentication_required_http_407",
                "Network proxy authentication required (HTTP 407)")
            status == 429 -> tr("rpc.remote_smart_connect.server_rate_limit_reached_http_429", "Server rate limit reached (HTTP 429)")
            status in 300..399 -> tr("rpc.remote_smart_connect.redirected_http_chunks_does_not_follow_redirects",
                "Redirected (HTTP {status}); Chunks does not follow redirects with your login",
                status)
            status != null -> tr("rpc.remote_smart_connect.server_error_http", "Server error (HTTP {status})", status)
            failure is RpcReplyTooLarge -> tr("rpc.remote_smart_connect.answered_with_an_unexpectedly_large_reply",
                "Answered with an unexpectedly large reply")
            else -> tr("rpc.remote_smart_connect.answered_but_not_with_an_rtorrent_xml", "Answered, but not with an rTorrent XML-RPC reply")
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
            stableRemoteMountPath(path) && exactPathCharacters.matches(path)) {
            tr("rpc.remote_smart_connect.enter_an_rpc_path_that_starts_with",
                "Enter an RPC path that starts with / (for example /RPC2), without spaces, ? or #")
        }
        val raw = input.trim()
        val uri = try { URI(if ("://" in raw) raw else "https://$raw") }
            catch (_: Exception) { throw IllegalArgumentException(tr("rpc.remote_smart_connect.enter_a_valid_seedbox_address",
                "Enter a valid seedbox address")) }
        // Even the advanced-path join must not silently discard an ambiguous
        // supplied host path such as https://host// before adding /RPC2.
        require("//" !in uri.rawPath.orEmpty()) {
            tr("rpc.remote_smart_connect.ambiguous_endpoint_path_use_one_slash_between",
                "Ambiguous endpoint path; use one slash between path segments")
        }
        require(uri.rawPath.orEmpty().trim('/').isEmpty() && uri.rawQuery == null &&
            uri.rawFragment == null && uri.rawUserInfo == null) {
            tr("rpc.remote_smart_connect.the_address_already_includes_a_path_or",
                "The address already includes a path or credentials. Enter only the hostname.")
        }
        return "${uri.scheme}://${uri.rawAuthority}$path"
    }

    /** No network access, no login attempts, at most six HTTPS candidates. */
    fun candidates(input: String, username: String): List<Candidate> {
        val raw = input.trim()
        require(raw.isNotEmpty() && raw.length <= 2048) { tr("rpc.remote_smart_connect.enter_a_valid_seedbox_address",
            "Enter a valid seedbox address") }
        // Accept a hostname pasted from a provider dashboard, without
        // asking the user to type https:// themselves.
        val prepared = if ("://" in raw) raw else "https://$raw"
        // URISyntaxException includes the entire rejected input in its
        // message. Never surface a pasted token/password through diagnostics.
        val uri = try { URI(prepared) }
            catch (_: Exception) { throw IllegalArgumentException(tr("rpc.remote_smart_connect.enter_a_valid_seedbox_address",
                "Enter a valid seedbox address")) }
        require(uri.scheme.equals("https", true) ||
            (uri.scheme.equals("http", true) &&
                uri.host in setOf("localhost", "127.0.0.1", "[::1]"))) {
            tr("rpc.remote_smart_connect.a_secure_https_address_is_required", "A secure HTTPS address is required")
        }
        require(!uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
            uri.rawQuery == null && uri.rawFragment == null &&
            (uri.rawAuthority?.length?.let { it in 1..255 } == true)) {
            tr("rpc.remote_smart_connect.enter_a_host_url_without_embedded_credentials",
                "Enter a host/URL without embedded credentials, query or fragment")
        }
        val origin = "${uri.scheme.lowercase()}://${uri.rawAuthority}"
        // Never collapse a pasted // path into hostname-only discovery or
        // trust inconsistent reverse-proxy normalization of tenant mounts.
        // Literal repeated separators have no single stable account route.
        val suppliedPath = uri.rawPath.orEmpty()
        require("//" !in suppliedPath) { tr("rpc.remote_smart_connect.ambiguous_endpoint_path_use_one_slash_between",
            "Ambiguous endpoint path; use one slash between path segments") }
        val rawPath = suppliedPath.trimEnd('/')
        // Avoid URI normalization/path traversal changing the intended tenant
        // or accidentally selecting a different backend mount.
        require(stableRemoteMountPath(rawPath)) {
            tr("rpc.remote_smart_connect.unsafe_path_segments_in_endpoint_address", "Unsafe path segments in endpoint address")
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
                add(webRoot.removeSuffix("/rutorrent") + "/rtorrent/rpc", tr("rpc.remote_smart_connect.feral_nginx_xml_rpc",
                    "Feral nginx XML-RPC"))
            }
            add("$webRoot/plugins/httprpc/action.php", tr("rpc.remote_smart_connect.this_rutorrent_instance", "This ruTorrent instance"))
            return entries.values.toList()
        }
        if (rawPath.isNotBlank()) {
            // /RPC1, /RPC2, /xmlrpc, /username, and custom mounts are exact.
            // Refuse to search other mounts behind an explicit URL.
            add(rawPath, tr("rpc.remote_smart_connect.provided_rpc_address", "Provided RPC address"))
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
                val stage = TransportFailure.stageOf(failure)
                val category = when {
                    failure is RemoteIdentityUnverified -> Category.IDENTITY
                    failure is RpcHttpStatusException -> observedHttpCategory(failure.status)
                    stage == TransportFailure.Stage.TLS_CERTIFICATE ||
                        stage == TransportFailure.Stage.TLS_CHANGED || stage == TransportFailure.Stage.TLS -> Category.TLS
                    stage != TransportFailure.Stage.UNKNOWN -> Category.NETWORK
                    failure is SignInProblem -> Category.AUTH
                    failure is IOException -> legacyIoCategory(failure.message.orEmpty())
                    else -> Category.PROTOCOL
                }
                attempts += Attempt(candidate.description, path, when (category) {
                    Category.ENDPOINT -> describe(failure)
                    Category.AUTH -> tr("rpc.remote_smart_connect.login_refused", "Login refused")
                    Category.IDENTITY -> tr("rpc.remote_smart_connect.public_reads_did_not_authenticate_supplied_credentials",
                        "Public reads did not authenticate supplied credentials")
                    Category.PROXY -> tr("rpc.remote_smart_connect.network_proxy_requires_sign_in", "Network proxy requires sign-in")
                    Category.RATE_LIMIT -> tr("rpc.remote_smart_connect.server_is_limiting_connection_attempts",
                        "Server is limiting connection attempts")
                    Category.TLS -> tr("rpc.remote_smart_connect.secure_connection_failed", "Secure connection failed")
                    Category.NETWORK -> "Unreachable"
                    Category.SERVICE -> tr("rpc.remote_smart_connect.server_gateway_error_no_further_paths_tried",
                        "Server gateway error; no further paths tried")
                    Category.PROTOCOL -> tr("rpc.remote_smart_connect.could_not_verify_rtorrent_identity_no_further",
                        "Could not verify rTorrent identity; no further paths tried")
                }, notFound = category == Category.ENDPOINT)
                if (category != Category.ENDPOINT)
                    throw ConnectionFailed(category, attempted, attempts,
                        if (category == Category.NETWORK || category == Category.TLS)
                            stage.takeIf { it != TransportFailure.Stage.UNKNOWN }
                        else null)
            }
        }
        throw ConnectionFailed(Category.ENDPOINT, attempted, attempts)
    }

    // Only an observed 404 authorizes another credential-bearing RPC path probe.
    private fun observedHttpCategory(status: Int): Category = when (status) {
        401, 403 -> Category.AUTH
        404 -> Category.ENDPOINT
        407 -> Category.PROXY
        429 -> Category.RATE_LIMIT
        in 500..599 -> Category.SERVICE
        else -> Category.PROTOCOL
    }

    private fun legacyIoCategory(message: String): Category {
        legacyHttpFailures.firstOrNull { (pattern, _) -> pattern.containsMatchIn(message) }
            ?.let { return it.second }
        return Category.PROTOCOL
    }
}
