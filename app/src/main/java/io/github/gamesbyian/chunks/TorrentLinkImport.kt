package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.LocalMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.Locale

/**
 * A typed or pasted torrent web link, before anything is fetched
 * ([ADD-SOURCE-INTAKE]). Every hop's host is resolved and refused if it names
 * this device or a private network. The production transport pins those answers
 * before connecting, independently guards the socket endpoint, and retains normal
 * TLS hostname and certificate checks. HTTPS is the rule. Plain HTTP is accepted
 * only where [inspect] is asked for a source the person entered or shared
 * (O022), and only for an address that carries nothing that looks private.
 * Feeds, clipboard prefill and every unattended or authenticated path keep HTTPS.
 */
internal sealed class TorrentLinkCheck {
    object NotALink : TorrentLinkCheck()
    data class Problem(val message: String) : TorrentLinkCheck()
    /** [display] is the host and last path segment only; queries (tokens, passkeys) are never shown. */
    data class Fetchable(val uri: URI, val display: String, val expectedV2: String? = null,
                         val selected: Set<Int>? = null, val expectedV1: String? = null) : TorrentLinkCheck() {
        /** An unencrypted source: others on the network can read the request and change the file. */
        val cleartext get() = uri.scheme.equals("http", ignoreCase = true)
        override fun toString() = "Torrent link"
    }

    companion object {
        const val PLAIN_HTTP =
            "Chunks fetches torrent links over HTTPS only. Open this link in your browser, then share or open the downloaded .torrent with Chunks."
        const val UNSUPPORTED =
            "This web link cannot be fetched. Use an https:// link to a .torrent file."
        const val PRIVATE_HTTP =
            "This http:// link looks like it carries a private key or token, so Chunks will not send it unencrypted. Use the site's https:// link."
        const val CLEARTEXT_WARNING =
            "Not encrypted: others on the network can see this address and could change the file. Check the name and files before adding."
        const val CREDENTIALS =
            "This link contains a username or password. Chunks does not send those; use a link without them."

        /** [allowHttp] is only for a literal source the person entered, scanned or explicitly shared. */
        fun inspect(raw: String, allowHttp: Boolean = false): TorrentLinkCheck {
            val text = raw.trim()
            val lower = text.lowercase(Locale.ROOT)
            if (!lower.startsWith("https://") && !lower.startsWith("http://")) return NotALink
            if (text.length > 4096 || text.any { it.isISOControl() || it == ' ' }) return Problem(UNSUPPORTED)
            val uri = try { URI(text) } catch (_: Exception) { return Problem(UNSUPPORTED) }
            // HTTP omits fragments. Fetching this page could substitute an unrelated torrent.
            if (uri.fragment?.startsWith("chunks-peer-v1:", ignoreCase = true) == true)
                return Problem("In Local Add, choose Paste browser peer code or link to check this definition offline.")
            val cleartext = uri.scheme.equals("http", ignoreCase = true)
            if (cleartext && !allowHttp) return Problem(PLAIN_HTTP)
            if (uri.rawUserInfo != null) return Problem(CREDENTIALS)
            if (cleartext && !carriesNothingPrivate(uri)) return Problem(PRIVATE_HTTP)
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return Problem(UNSUPPORTED)
            if (uri.port != -1 && uri.port !in 1..65535) return Problem(UNSUPPORTED)
            return Fetchable(uri, displayOf(uri, host))
        }

        /**
         * Whether an address can be shown to hold no credential: no query or fragment, no key/value path
         * parameter, no segment naming a secret and no long random-looking run. Anything else is refused.
         */
        fun carriesNothingPrivate(uri: URI): Boolean {
            if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return false
            val path = uri.path ?: return false
            if ('=' in path) return false
            return path.split('/').all { raw ->
                val segment = if (raw.endsWith(".torrent", ignoreCase = true)) raw.dropLast(8) else raw
                val words = segment.lowercase(Locale.ROOT).split(Regex("[^a-z]+"))
                val mixed = segment.any { it.isUpperCase() } && segment.any { it.isLowerCase() } &&
                    segment.any { it.isDigit() }
                words.none { it in SECRET_WORDS } &&
                    !(segment.length >= 24 && mixed && segment.none { it == '.' || it == ' ' }) &&
                    segment.split(Regex("[^A-Za-z0-9]+")).none { run ->
                        run.length >= 32 || run.length >= 16 && run.any { it.isDigit() } && run.any { it.isLetter() }
                    }
            }
        }

        private val SECRET_WORDS = setOf("passkey", "token", "apikey", "authkey", "rsskey", "secret", "auth",
            "torrentpass", "key")

        /** Host plus the last path segment, decoded and bounded; never the query. */
        fun displayOf(uri: URI, host: String = uri.host.orEmpty()): String {
            val last = uri.path.orEmpty().trimEnd('/').substringAfterLast('/')
                .filterNot { it.isISOControl() }.take(80)
            return if (last.isEmpty()) host.lowercase(Locale.ROOT) else host.lowercase(Locale.ROOT) + " · " + last
        }

        /** A clipboard link worth placing in an empty Add: HTTPS that looks like a torrent download. */
        fun plausibleTorrentLink(raw: String): Boolean {
            val check = inspect(raw) as? Fetchable ?: return false
            val path = check.uri.path.orEmpty().lowercase(Locale.ROOT)
            return path.endsWith(".torrent") || "/torrent" in path || "/download" in path ||
                check.uri.rawQuery.orEmpty().lowercase(Locale.ROOT).let { "torrent" in it }
        }
    }
}

/** Addresses a fetched link may never reach: this device, private networks and special ranges. */
internal object TorrentLinkAddressPolicy {
    fun allowed(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress) return false
        val b = address.address.map { it.toInt() and 0xFF }
        return when (address) {
            is Inet4Address -> !(b[0] == 0 || b[0] == 10 || b[0] == 127 ||
                (b[0] == 100 && b[1] in 64..127) ||            // carrier-grade NAT
                (b[0] == 169 && b[1] == 254) || (b[0] == 172 && b[1] in 16..31) ||
                (b[0] == 192 && b[1] == 168) || (b[0] == 192 && b[1] == 0 && b[2] == 0) ||
                (b[0] == 198 && b[1] in 18..19) || b[0] >= 224)
            is Inet6Address -> {
                val mapped = b.subList(0, 10).all { it == 0 } && b[10] == 0xFF && b[11] == 0xFF
                // Well-known DNS64/NAT64 IPv6 answers encode an IPv4
                // destination in their final 32 bits. Without unwrapping it,
                // 64:ff9b::10.0.0.1 would bypass the IPv4 private-address
                // guard. Retain IPv6-only access to *public* NAT64 peers.
                val wellKnownNat64 = b[0] == 0x00 && b[1] == 0x64 &&
                    b[2] == 0xFF && b[3] == 0x9B &&
                    b.subList(4, 12).all { it == 0 }
                // Java exposes deprecated IPv4-compatible ::a.b.c.d as an
                // Inet6Address (unlike ::ffff:a.b.c.d, which may become v4).
                // Those literal private targets must not bypass the policy.
                val ipv4Compatible = b.subList(0, 12).all { it == 0 }
                val ipv4Tail = { offset: Int ->
                    InetAddress.getByAddress(b.subList(offset, offset + 4)
                        .map { it.toByte() }.toByteArray())
                }
                when {
                    mapped || wellKnownNat64 || ipv4Compatible -> allowed(ipv4Tail(12))
                    // Local-use NAT64 (/48), 6to4 and Teredo may route through
                    // translation/tunnel infrastructure. Their private target
                    // cannot be reliably established from the visible host
                    // address, so refuse instead of treating them as public.
                    b[0] == 0x00 && b[1] == 0x64 && b[2] == 0xFF &&
                        b[3] == 0x9B && b[4] == 0x00 && b[5] == 0x01 -> false
                    b[0] == 0x20 && b[1] == 0x02 -> false // 6to4 2002::/16
                    b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x00 &&
                        b[3] == 0x00 -> false // Teredo 2001::/32
                    else -> !((b[0] and 0xFE) == 0xFC || // unique local fc00::/7
                        (b[0] == 0xFE && (b[1] and 0xC0) == 0x80) || // fe80::/10
                        (b[0] == 0x20 && b[1] == 0x01 &&
                            b[2] == 0x0D && b[3] == 0xB8)) // documentation
                }
            }
            else -> false
        }
    }
}

internal sealed class TorrentLinkResult {
    data class Fetched(val bytes: ByteArray, val preview: LocalMetainfoPreview, val display: String,
                       val proposedFiles: LocalMagnetFiles? = null) :
        TorrentLinkResult()
    data class Refused(val message: String) : TorrentLinkResult()

    companion object {
        const val LOCAL_NETWORK = "This link points to this device or a private network. Chunks only fetches torrent links from public sites."
        const val PROXY = "Chunks cannot verify the destination behind this network proxy. Open the link in your browser, then share the downloaded .torrent with Chunks."
        const val NO_HOST = "This link's site could not be found. Check the link or your connection. Nothing was added."
        const val TIMEOUT = "The site did not answer in time. Nothing was added; you can try again."
        const val OFFLINE = "The torrent could not be downloaded. Check your connection and try again. Nothing was added."
        const val FEED_REDIRECT = "This feed link redirected to another site. Nothing was added."
        const val DOWNGRADE = "This link redirected to an insecure http:// address, so Chunks stopped. Nothing was added."
        const val TOO_MANY_REDIRECTS = "This link redirected too many times. Nothing was added."
        const val REFUSED = "The site refused this link. It may need you to sign in, or the link has expired. Chunks does not use your browser's login."
        const val NOT_FOUND = "The site says this torrent no longer exists at that link."
        const val BUSY = "The site is busy or unavailable right now. Try again later."
        const val WEB_PAGE = "This link opened a web page, not a .torrent file. Open it in your browser and share the downloaded .torrent with Chunks."
        const val TOO_LARGE = "This link returned more than 10 MiB, which is too large for a .torrent file. Nothing was added."
        const val NOT_TORRENT = "The link did not return a supported BitTorrent .torrent file. Nothing was added."
        const val CLEARTEXT_PRIVATE = "This torrent is private or carries a private tracker key, and it arrived " +
            "unencrypted. Get it from the site's https:// link instead. Nothing was added."
        const val UNEXPECTED = "The site returned an unexpected response. Nothing was added."
        const val STOPPED = "Stopped before the download finished. Nothing was added."

        private const val WHERE = "Options → Privacy & network → Download sign-ins"
        fun signInExpired(host: String) = "Your saved sign-in for $host has expired, so Chunks did not use the link. " +
            "Update it in $WHERE. Nothing was added."
        fun signInUnreadable(host: String) = "Your saved sign-in for $host cannot be read on this device, so Chunks did " +
            "not use the link. Enter it again in $WHERE. Nothing was added."
        fun signInRefused(host: String) = "$host refused your saved sign-in. It may have expired or been revoked; " +
            "update or remove it in $WHERE. Nothing was added."
        fun signInCrossSite(host: String) = "$host sent this link on to another site, so Chunks stopped without " +
            "sending your sign-in there. Nothing was added."
    }
}

/**
 * Bounded, read-only fetch of one torrent link, only after the person asks.
 * Redirects are followed by hand so each hop is checked; nothing is retried
 * automatically and no cookie, login or browser state is used. The returned
 * bytes go to the existing reviewed .torrent Add, which still needs the usual
 * confirmation. Messages never contain the link or its query.
 */
internal class TorrentLinkFetcher(
    private val resolve: (String) -> List<InetAddress> = defaultTorrentLinkResolver(),
    private val transport: TorrentLinkTransport = defaultTorrentLinkTransport(homeUse = HomeServices.Use.SOURCES),
    private val maxBytes: Int = MAX_BYTES,
    private val maxRedirects: Int = 5,
    private val timeoutMs: Int = 15_000,
    private val signIns: DownloadSignInSource = DownloadSignInSource.current,
    private val clock: () -> Long = System::currentTimeMillis
) {
    fun fetch(start: TorrentLinkCheck.Fetchable, local: Boolean = false,
              qBittorrentDocument: Boolean = false, sameSiteOnly: Boolean = false, proceed: () -> Boolean = { true }): TorrentLinkResult {
        if ((!local && start.expectedV2 != null) || start.expectedV1 != null && (!local || start.expectedV2 == null)) return TorrentLinkResult.Refused(TorrentLinkResult.NOT_TORRENT)
        var uri = start.uri
        // Once any hop is HTTPS, a later plain-HTTP hop is a downgrade.
        var secured = false
        // F01.18: a saved sign-in belongs to the link's own site. An expired or unreadable one stops here, before any
        // request: never a silent fetch without it.
        val origin = DownloadSignIn.origin(start.uri)
        val signIn = when (val found = if (origin == null) DownloadSignInLookup.None else
            try { signIns.lookup(origin, clock()) } catch (_: Exception) { DownloadSignInLookup.Unreadable(origin) }) {
            DownloadSignInLookup.None -> null
            is DownloadSignInLookup.Usable -> found.signIn
            is DownloadSignInLookup.Expired -> return TorrentLinkResult.Refused(TorrentLinkResult.signInExpired(start.uri.host.orEmpty()))
            is DownloadSignInLookup.Unreadable -> return TorrentLinkResult.Refused(TorrentLinkResult.signInUnreadable(start.uri.host.orEmpty()))
        }
        repeat(maxRedirects + 1) {
            // An unattended caller can withdraw before any further request.
            if (!proceed()) return TorrentLinkResult.Refused(TorrentLinkResult.STOPPED)
            val encrypted = uri.scheme.equals("https", ignoreCase = true)
            val permittedCleartext = start.cleartext && !secured && uri.scheme.equals("http", ignoreCase = true)
            if (!encrypted && !permittedCleartext)
                return TorrentLinkResult.Refused(TorrentLinkResult.DOWNGRADE)
            // A redirect is a new source chosen by a remote site, not a user
            // waiver of the original HTTPS-only/credential/length/port policy.
            // Reuse the exact admission check on EVERY hop before DNS or I/O.
            val hop = when (val check = TorrentLinkCheck.inspect(uri.toString(), allowHttp = permittedCleartext)) {
                is TorrentLinkCheck.Fetchable -> check
                is TorrentLinkCheck.Problem -> return TorrentLinkResult.Refused(check.message)
                TorrentLinkCheck.NotALink -> return TorrentLinkResult.Refused(TorrentLinkResult.UNEXPECTED)
            }
            if (sameSiteOnly && (origin == null || DownloadSignIn.origin(hop.uri) != origin))
                return TorrentLinkResult.Refused(TorrentLinkResult.FEED_REDIRECT)
            secured = secured || encrypted
            val host = hop.uri.host ?: return TorrentLinkResult.Refused(TorrentLinkResult.UNEXPECTED)
            val addresses = try { resolve(host).toList() } catch (_: UnknownHostException) {
                return TorrentLinkResult.Refused(TorrentLinkResult.NO_HOST)
            } catch (_: SecurityException) {
                return TorrentLinkResult.Refused(TorrentLinkResult.OFFLINE)
            }
            if (addresses.isEmpty()) return TorrentLinkResult.Refused(TorrentLinkResult.NO_HOST)
            if (!(if (HomeServices.origin(hop.uri) == HomeServices.origin(start.uri) && encrypted) 
                    HomeServices.admits(hop.uri, addresses, HomeServices.Use.SOURCES)
                else addresses.all(TorrentLinkAddressPolicy::allowed))) return TorrentLinkResult.Refused(TorrentLinkResult.LOCAL_NETWORK)
            // A signed fetch stays on its own site: a redirect elsewhere stops, so the sign-in is never sent there and
            // the link is never quietly fetched without it.
            if (signIn != null && DownloadSignIn.origin(uri) != signIn.origin)
                return TorrentLinkResult.Refused(TorrentLinkResult.signInCrossSite(start.uri.host.orEmpty()))
            val headers = signIn?.let { mapOf(it.header()) } ?: emptyMap()
            try {
                fun current(): Boolean {
                    if (!proceed()) return false
                    if (!sameSiteOnly || signIn == null) return true
                    return signIns.lookup(signIn.origin, clock()) == DownloadSignInLookup.Usable(signIn) && proceed()
                }
                if (!current()) return TorrentLinkResult.Refused(TorrentLinkResult.STOPPED)
                transport.getSigned(uri, addresses, timeoutMs, headers, ::current).use { response ->
                    when (response.status) {
                        in 300..399 -> {
                            val location = response.header("Location")
                                ?: return TorrentLinkResult.Refused(TorrentLinkResult.UNEXPECTED)
                            uri = try { uri.resolve(location.trim()) } catch (_: Exception) {
                                return TorrentLinkResult.Refused(TorrentLinkResult.UNEXPECTED)
                            }
                            return@use
                        }
                        401, 403 -> return TorrentLinkResult.Refused(
                            if (signIn != null) TorrentLinkResult.signInRefused(start.uri.host.orEmpty()) else TorrentLinkResult.REFUSED)
                        404, 410 -> return TorrentLinkResult.Refused(TorrentLinkResult.NOT_FOUND)
                        429, in 500..599 -> return TorrentLinkResult.Refused(TorrentLinkResult.BUSY)
                        200 -> return read(response, start, local || qBittorrentDocument, !encrypted)
                        else -> return TorrentLinkResult.Refused(TorrentLinkResult.UNEXPECTED)
                    }
                }
            } catch (refused: TorrentLinkTransportRefusal) {
                return TorrentLinkResult.Refused(refused.reason)
            } catch (_: SocketTimeoutException) {
                return TorrentLinkResult.Refused(TorrentLinkResult.TIMEOUT)
            } catch (_: java.io.InterruptedIOException) {
                return TorrentLinkResult.Refused(TorrentLinkResult.TIMEOUT)
            } catch (_: UnknownHostException) {
                return TorrentLinkResult.Refused(TorrentLinkResult.NO_HOST)
            } catch (_: IOException) {
                return TorrentLinkResult.Refused(TorrentLinkResult.OFFLINE)
            }
        }
        return TorrentLinkResult.Refused(TorrentLinkResult.TOO_MANY_REDIRECTS)
    }

    private fun read(response: TorrentLinkHop, start: TorrentLinkCheck.Fetchable, fullReview: Boolean,
                     cleartext: Boolean): TorrentLinkResult {
        val declared = response.contentLength
        if (declared > maxBytes) return TorrentLinkResult.Refused(TorrentLinkResult.TOO_LARGE)
        val out = java.io.ByteArrayOutputStream()
        response.body().use { input ->
            val buffer = ByteArray(16 * 1024)
            var emptyReads = 0
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                // A broken HTTPS stream may repeatedly return zero without
                // ending. Apply the same finite no-progress bound as Android
                // content-document intake rather than spinning indefinitely.
                if (n == 0) {
                    if (++emptyReads > 16) return TorrentLinkResult.Refused(TorrentLinkResult.OFFLINE)
                    continue
                }
                emptyReads = 0
                if (out.size() + n > maxBytes) return TorrentLinkResult.Refused(TorrentLinkResult.TOO_LARGE)
                out.write(buffer, 0, n)
            }
        }
        val bytes = out.toByteArray()
        val first = bytes.firstOrNull { !it.toInt().toChar().isWhitespace() }
        if (first == '<'.code.toByte()) return TorrentLinkResult.Refused(TorrentLinkResult.WEB_PAGE)
        val preview = try {
            if (fullReview) TorrentMetainfoReader.reviewLocalFile(bytes) else TorrentMetainfoReader.reviewForAdd(bytes)
        } catch (_: Exception) {
            return TorrentLinkResult.Refused(TorrentLinkResult.NOT_TORRENT)
        }
        if (cleartext && (preview.isPrivate || !addressesCarryNothingPrivate(bytes)))
            return TorrentLinkResult.Refused(TorrentLinkResult.CLEARTEXT_PRIVATE)
        if (start.expectedV2 != null && preview.v2InfoHash != start.expectedV2)
            return TorrentLinkResult.Refused("The downloaded file does not match the magnet’s full v2 hash. Nothing was added.")
        if (start.expectedV1 != null && (preview.infoHashV1 != start.expectedV1 || preview.isPrivate))
            return TorrentLinkResult.Refused("This exact source must be a public hybrid matching both magnet hashes.")
        return TorrentLinkResult.Fetched(bytes, preview, start.display)
    }

    /** An unreadable or partly unusual tracker list cannot be shown to be public. */
    private fun addressesCarryNothingPrivate(bytes: ByteArray): Boolean {
        val addresses = TorrentMetainfoReader.declaredAddresses(bytes) ?: return false
        return addresses.all { address ->
            val uri = try { URI(address) } catch (_: Exception) { return@all false }
            TorrentLinkCheck.carriesNothingPrivate(uri)
        }
    }

    companion object {
        const val MAX_BYTES = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.MAX_BYTES
    }
}

/**
 * Under an Add source field holding a web link: what will be fetched (host
 * and file name only) and the one explicit action that fetches it.
 */
@androidx.compose.runtime.Composable
internal fun TorrentLinkPanel(
    check: TorrentLinkCheck,
    fetching: Boolean,
    enabled: Boolean,
    onFetch: (TorrentLinkCheck.Fetchable) -> Unit,
    signIns: DownloadSignInSource = DownloadSignInSource.current
) {
    val small = androidx.compose.material3.MaterialTheme.typography.bodySmall
    // F01.18: whether this link's site has a saved sign-in, read on the IO lane.
    var signInNote by androidx.compose.runtime.remember(check) { androidx.compose.runtime.mutableStateOf<String?>(null) }
    androidx.compose.runtime.LaunchedEffect(check, signIns) {
        signInNote = (check as? TorrentLinkCheck.Fetchable)?.let { link ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                describeLinkSignIn(signIns, link.uri, System.currentTimeMillis()) }
        }
    }
    when (check) {
        TorrentLinkCheck.NotALink -> Unit
        is TorrentLinkCheck.Problem -> androidx.compose.material3.Text(check.message,
            color = androidx.compose.material3.MaterialTheme.colorScheme.error, style = small,
            modifier = androidx.compose.ui.Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        is TorrentLinkCheck.Fetchable -> androidx.compose.foundation.layout.Column(
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp)) {
            androidx.compose.material3.Text("Torrent link: " + check.display,
                style = androidx.compose.material3.MaterialTheme.typography.bodyMedium)
            if (check.cleartext) androidx.compose.material3.Text(TorrentLinkCheck.CLEARTEXT_WARNING,
                color = androidx.compose.material3.MaterialTheme.colorScheme.error, style = small,
                modifier = androidx.compose.ui.Modifier.testTag("chunks.add.link.cleartext"))
            androidx.compose.material3.Text(
                "Chunks downloads only the .torrent file from this site when you tap below, then shows it for review. " +
                    "Nothing is added until you confirm.", style = small)
            if (check.expectedV1 != null) androidx.compose.material3.Text(
                "Optional HTTPS review for a public hybrid. The file must also match v1 hash ${check.expectedV1}. " +
                    "Adding the magnet directly is a separate choice.", style = small)
            if (check.expectedV2 != null) androidx.compose.material3.Text(
                "Verify this exact source against v2 hash ${check.expectedV2}. Only trackers in the downloaded file will be used.",
                style = small)
            check.selected?.let {
                androidx.compose.material3.Text("This magnet selects ${it.size} file indices. Review the matching files before adding.", style = small)
            }
            signInNote?.let { androidx.compose.material3.Text(it, style = small,
                modifier = androidx.compose.ui.Modifier.testTag("chunks.add.link.signin")) }
            Button(
                onClick = { onFetch(check) }, enabled = enabled && !fetching,
                modifier = androidx.compose.ui.Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { androidx.compose.material3.Text(if (fetching) "Getting torrent…" else "Get torrent from link") }
        }
    }
}
