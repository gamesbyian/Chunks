package io.github.gamesbyian.chunks.rpc

import java.util.Locale
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Reviewed, data-only provider hints for hostname-only Smart Connect.
 *
 * Entries are convenience templates, never proof of compatibility: every
 * candidate still has to pass the read-only version + main-view probe.
 * Hosts match on whole DNS labels (`host == domain` or `*.domain`), never
 * substrings, so `evilwhatbox.ca` or `whatbox.ca.example` do not match.
 * Updates ship only with reviewed app releases; nothing is downloaded.
 */
object RemoteProviderCatalog {
    enum class Requirement {
        NONE,
        /** Needs a safe account name; `{account}` is substituted. */
        ACCOUNT,
        /** Only when the account is the host's first label (user.provider). */
        ACCOUNT_IS_HOST_LABEL
    }

    data class PathTemplate(
        val path: String,
        val description: String,
        val requires: Requirement = Requirement.NONE
    )

    data class FileAccess(
        val reference: String,
        val guidance: String,
        val reviewed: String = "2026-12-29",
        val sftp: Sftp? = null
    )

    /** Where a customer finds the sign-in for SFTP. Links only: nothing about the account is put in them. */
    data class Sftp(
        /** Which password it is, and where the provider shows it. */
        val password: String,
        /** The provider's own instructions. */
        val instructions: String,
        /** The provider's customer page, when its address is certain. */
        val portal: String? = null,
        val reviewed: String = "2027-01-01"
    )

    data class Provider(
        val id: String,
        val name: String,
        val reference: String,
        val reviewed: String,
        val domains: List<String>,
        /** Optional first-label prefix, e.g. RapidSeedbox `rt-*` hosts. */
        val hostLabelPrefix: String? = null,
        /** Empty: fall back to the bounded generic list. */
        val templates: List<PathTemplate> = emptyList(),
        /** Shown before connecting; never contains credentials. */
        val tip: String? = null,
        /** False until a real Android-to-provider journey is recorded. */
        val liveAccepted: Boolean = false,
        val files: FileAccess? = null
    ) {
        fun matches(host: String): Boolean {
            val h = host.lowercase(Locale.ROOT).trimEnd('.')
            val domainHit = domains.any { h == it || h.endsWith(".$it") }
            return domainHit && (hostLabelPrefix == null || h.startsWith(hostLabelPrefix))
        }
    }

    private const val HTTPRPC = "/rutorrent/plugins/httprpc/action.php"

    val generic = listOf(
        PathTemplate(HTTPRPC, "ruTorrent HTTP-RPC"),
        PathTemplate("/RPC2", "Common direct SCGI"),
        PathTemplate("/xmlrpc", "Common XML-RPC"),
        PathTemplate("/{account}", "Account SCGI mount", Requirement.ACCOUNT)
    )

    val providers by localized { listOf(
        Provider(
            id = "seedhost", name = "SeedHost",
            reference = "https://www.seedhost.eu/client-area/knowledgebase/299/Transdrone-basic-configuration.html",
            reviewed = "2026-10-28", domains = listOf("seedhost.eu"),
            templates = listOf(
                // Some installations put the account in the host, others in
                // the path. Keep the exact host the user entered.
                PathTemplate(HTTPRPC, "SeedHost ruTorrent", Requirement.ACCOUNT_IS_HOST_LABEL),
                PathTemplate("/RPC1", "SeedHost direct RPC", Requirement.ACCOUNT_IS_HOST_LABEL),
                PathTemplate("/{account}$HTTPRPC", "SeedHost account ruTorrent", Requirement.ACCOUNT),
                PathTemplate("/{account}/RPC1", "SeedHost account SCGI", Requirement.ACCOUNT),
                PathTemplate(HTTPRPC, "SeedHost ruTorrent"),
                PathTemplate("/RPC1", "SeedHost direct RPC")
            ),
            tip = tr("rpc.remote_provider_catalog.numbered_instances_rutorrent2_rutorrent3_are_separate_pa",
                "Numbered instances (/rutorrent2/, /rutorrent3/) are separate: paste that instance's full address."),
            files = FileAccess("https://www.seedhost.eu/client-area/knowledgebase/487/Download-Your-Finished-Files-in-the-Browser.html",
                tr("rpc.remote_provider_catalog.use_the_rtorrent_rutorrent_app_password_from",
                    "Use the rTorrent / ruTorrent app password from Seedhost’s Apps tab."),
                sftp = Sftp(tr("rpc.remote_provider_catalog.seedhost_sftp_password",
                    "SeedHost shows the SSH and SFTP password under Client Area → My Services → your service → Information → " +
                    "FTP & SSH details. An app, such as ruTorrent, can have a different password."),
                    "https://www.seedhost.eu/client-area/knowledgebase/293/SSH-how-to-get-connected.html",
                    "https://www.seedhost.eu/client-area/clientarea.php"))
        ),
        Provider(
            id = "ultra", name = "Ultra.cc",
            reference = "https://docs.ultra.cc/misc-guides/mobile-apps",
            reviewed = "2026-10-28", domains = listOf("usbx.me"),
            templates = listOf(PathTemplate("/RPC2", "Ultra.cc direct RPC"),
                PathTemplate(HTTPRPC, "ruTorrent HTTP-RPC")),
            files = FileAccess("https://docs.ultra.cc/connection-details/access-your-ultra-service-with-webdav",
                tr("rpc.remote_provider_catalog.use_the_webdav_address_and_http_password",
                    "Use the WebDAV address and HTTP password from your Ultra control panel."),
                sftp = Sftp(tr("rpc.remote_provider_catalog.ultra_sftp_password",
                    "Ultra shows the host and user name on the Connect tab of its control panel, where you also set the SSH/FTP " +
                    "password. It is not your control panel password."),
                    "https://docs.ultra.cc/connection-details/ssh/connect-to-your-ultra-slot-via-ssh"))
        ),
        Provider(
            id = "whatbox", name = "Whatbox",
            reference = "https://whatbox.ca/wiki/editing_rtorrentrc",
            reviewed = "2026-10-28", domains = listOf("whatbox.ca"),
            templates = listOf(PathTemplate("/xmlrpc", "Whatbox XML-RPC"),
                PathTemplate(HTTPRPC, "ruTorrent HTTP-RPC")),
            files = FileAccess("https://whatbox.ca/wiki/Streaming_Audio_and_Video",
                tr("rpc.remote_provider_catalog.use_your_whatbox_slot_password_for_file", "Use your Whatbox slot password for file access."),
                sftp = Sftp(tr("rpc.remote_provider_catalog.whatbox_sftp_password",
                    "Whatbox uses your slot password for SFTP. Your password for its website can be different."),
                    "https://whatbox.ca/wiki/SSH"))
        ),
        Provider(
            id = "appbox", name = "Appbox",
            reference = "https://billing.appbox.co/knowledgebase/166/ruTorrent-and-Transdroid.html?language=english",
            reviewed = "2026-10-28", domains = listOf("appboxes.co"),
            templates = listOf(PathTemplate("/RPC2", "Appbox direct RPC"),
                PathTemplate(HTTPRPC, "ruTorrent HTTP-RPC"))
        ),
        Provider(
            // The dedicated HTTPS rt-* service uses rpc.php, not httprpc.
            id = "rapidseedbox", name = "RapidSeedbox",
            reference = "https://help.rapidseedbox.com/en/articles/8504545-connecting-your-home-sonarr-radarr-to-rsb-s-deluge-and-rutorrent",
            reviewed = "2026-10-28", domains = listOf("seedbox.vip"), hostLabelPrefix = "rt-",
            templates = listOf(PathTemplate("/plugins/rpc/rpc.php", "RapidSeedbox ruTorrent RPC"),
                PathTemplate("/rutorrent/plugins/rpc/rpc.php", "RapidSeedbox prefixed RPC")),
            files = FileAccess("https://help.rapidseedbox.com/en/articles/1088608-how-to-access-your-files-using-https-web-access",
                tr("rpc.remote_provider_catalog.use_the_https_web_access_address_and",
                    "Use the HTTPS Web Access address and password listed in the RapidSeedbox Client Area."))
        ),
        Provider(
            // The slot name must come from a pasted URL; the HTTP login is
            // often literally "rutorrent", so hostname-only stays generic.
            id = "feral", name = tr("rpc.remote_provider_catalog.feral_hosting", "Feral Hosting"),
            reference = "https://www.feralhosting.com/wiki/software/transdrone",
            reviewed = "2026-10-28", domains = listOf("feralhosting.com"),
            tip = tr("rpc.remote_provider_catalog.paste_your_full_rutorrent_address_https_server",
                "Paste your full ruTorrent address (https://server.feralhosting.com/slot/rutorrent/) so Chunks can use your slot's " +
                "own RPC gateway."),
            files = FileAccess("https://www.feralhosting.com/wiki/slots/www/dl-via-http",
                tr("rpc.remote_provider_catalog.use_sftp_for_your_slot_browser_downloads",
                    "Use SFTP for your slot. Browser downloads require a separately configured protected folder."),
                sftp = Sftp(tr("rpc.remote_provider_catalog.feral_sftp_password",
                    "Feral shows the server, user name and password for SSH and SFTP on your slot’s Software page."),
                    "https://www.feralhosting.com/wiki/slots/ssh"))
        ),
        Provider(
            id = "hostingbydesign", name = tr("rpc.remote_provider_catalog.hosting_by_design", "Hosting by Design"), domains = listOf("hostingby.design", "seedbox.io"),
            reference = "https://docs.hostingby.design/application-hosting/applications/filebrowser", reviewed = "2026-12-29",
            files = FileAccess("https://docs.hostingby.design/application-hosting/applications/filebrowser",
                tr("rpc.remote_provider_catalog.use_your_slots_sftp_details_filebrowser_is",
                    "Use your slot’s SFTP details. Filebrowser is separately installed and has its own web interface."))
        ),
        Provider(
            id = "gigarapid", name = "GigaRapid", domains = listOf("giga-rapid.com"),
            reference = "https://docs.giga-rapid.com/en/guides/beginners/how-to-connect-to-your-gigadrive-via-ftp",
            reviewed = "2026-12-29",
            files = FileAccess("https://giga-rapid.com/products/gigadrive",
                tr("rpc.remote_provider_catalog.use_the_sftp_details_for_the_installed",
                    "Use the SFTP details for the installed server app. WebDAV requires a separately configured Nextcloud."))
        ),
        Provider(
            id = "seedboxescc", name = "Seedboxes.cc", domains = listOf("seedboxes.cc"),
            reference = "https://docs.seedboxes.cc/howtos/how-to-connect-remotely-to-your-seedbox-via-the-web-browser", reviewed = "2026-12-29",
            files = FileAccess("https://docs.seedboxes.cc/howtos/how-to-connect-remotely-to-your-seedbox-via-the-web-browser",
                tr("rpc.remote_provider_catalog.use_the_sftp_details_from_your_seedbox",
                    "Use the SFTP details from your seedbox dashboard."),
                sftp = Sftp(tr("rpc.remote_provider_catalog.seedboxescc_sftp_password",
                    "Seedboxes.cc shows the port under SFTP/SSH Access and the user name and password under Login Information in " +
                    "your client area."),
                    "https://docs.seedboxes.cc/howtos/how-to-connect-via-ssh/"))
        ),
        Provider(
            id = "bytesized", name = tr("rpc.remote_provider_catalog.bytesized_hosting", "Bytesized Hosting"),
            reference = "https://bytesized-hosting.com/pages/remote-torrent-adder",
            reviewed = "2026-10-28", domains = listOf("bysh.me"),
            tip = tr("rpc.remote_provider_catalog.paste_the_full_rutorrent_address_from_your",
                "Paste the full ruTorrent address from your Bytesized dashboard; its RPC route is not verified yet.")
        )
    ) }

    fun match(host: String?): Provider? =
        host?.takeIf { it.isNotBlank() }?.let { h -> providers.firstOrNull { it.matches(h) } }

    /**
     * One-line, credential-free note for the Connect form, or null when the
     * input is unparsable or the host is not in the catalog. Says plainly
     * that a match is a documented hint, not live provider acceptance.
     */
    fun hint(input: String): String? {
        val raw = input.trim().takeIf { it.isNotEmpty() && it.length <= 2048 } ?: return null
        val uri = try { java.net.URI(if ("://" in raw) raw else "https://$raw") } catch (_: Exception) { return null }
        if (uri.rawUserInfo != null) return null
        val provider = match(uri.host) ?: return null
        val hostnameOnly = uri.rawPath.orEmpty().trim('/').isEmpty()
        return buildString {
            append(tr("rpc.remote_provider_catalog.recognised", "Recognised {providerName}. ", provider.name))
            if (hostnameOnly && provider.templates.isNotEmpty())
                append(tr("rpc.remote_provider_catalog.chunks_will_try_its_documented_addresses_first",
                    "Chunks will try its documented addresses first, read-only. "))
            provider.tip?.let { append(it).append(' ') }
            append(tr("rpc.remote_provider_catalog.based_on_provider_docs_reviewed",
                "Based on provider docs reviewed {reviewed}",
                provider.reviewed))
            append(if (provider.liveAccepted) "." else tr("rpc.remote_provider_catalog.not_yet_tested_by_chunks_with_this",
                "; not yet tested by Chunks with this provider."))
        }
    }

    /** Ordered templates for a hostname-only input; deduplication is the caller's. */
    fun plan(host: String, account: String?): List<Pair<String, String>> {
        val h = host.lowercase(Locale.ROOT)
        val provider = match(h)
        val templates = provider?.templates?.takeIf { it.isNotEmpty() } ?: generic
        return templates.mapNotNull { t ->
            when (t.requires) {
                Requirement.NONE -> t.path to t.description
                Requirement.ACCOUNT -> account?.let { t.path.replace("{account}", it) to t.description }
                Requirement.ACCOUNT_IS_HOST_LABEL ->
                    if (account != null && h.startsWith(account.lowercase(Locale.ROOT) + ".")) t.path to t.description else null
            }
        }
    }
}
