package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.platform.LocalContext
import io.github.gamesbyian.chunks.create.PublicReleaseListing.Result
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.rememberInformationClipboard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun PublicReleaseListingPanel(entry: PublicShareManifest, enabled: Boolean, current: () -> Boolean) {
    val scope = rememberCoroutineScope()
    val latestEntry by rememberUpdatedState(entry)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val authorized by rememberUpdatedState(current)
    var address by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    var matched by remember(entry) { mutableStateOf<Result?>(null) }
    var remote by remember(entry) { mutableStateOf<PublicReleaseListing.Received?>(null) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    var expanded by remember { mutableStateOf(false) }
    var author by remember { mutableStateOf("") }
    var page by remember { mutableStateOf(1) }
    var tag by remember { mutableStateOf("") }
    OutlinedButton(onClick = { expanded = !expanded }, enabled = enabled && !checking, modifier = button) {
        Text(if (expanded) tr("create.public_release_listing_panel.hide_release_options", "Hide release options") else tr("create.public_release_listing_panel.prepare_a_gitea_or_github_release",
            "Prepare a Gitea or GitHub release"))
    }
    if (!expanded) return
    Text(tr("create.public_release_listing_panel.use_a_public_repository_you_control_and",
        "Use a public repository you control and an existing neutral tag. Check email visibility first. Your account, email, release " +
        "title and tag may remain in activity feeds after withdrawal."))
    val draft = PublicReleaseListing.body(entry)
    val copy = rememberInformationClipboard(entry, sensitive = true) { authorized() }
    Text(entry.title)
    val readable = PublicReleaseListing.topic(entry.title, draft) == entry.magnet
    if (!readable) Text(tr("create.public_release_listing_panel.discovery_cannot_read_this_release_remove_extra",
        "Discovery cannot read this release. Remove extra magnet links from the description and hidden formatting from the title " +
        "before sharing."))
    Text(draft)
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(onClick = { copy.copy(entry.title) }, enabled = enabled, modifier = place) {
            Text(tr("create.public_release_listing_panel.copy_release_title", "Copy release title"))
        }
        OutlinedButton(onClick = { copy.copy(draft) }, enabled = enabled, modifier = place) {
            Text(tr("create.public_release_listing_panel.copy_release_body", "Copy release body"))
        }
    }
    Text(tr("create.public_release_listing_panel.publish_or_edit_in_gitea_or_github",
        "Publish or edit in Gitea or GitHub. Check one page of 10 public releases and the matching details without signing in. The " +
        "site sees your IP and requested repository."))
    val github = address.startsWith("https://github.com/")
    OutlinedTextField(address, { address = it; matched = null; page = 1 }, singleLine = true,
        label = { Text(tr("create.public_release_listing_panel.https_host_owner_repository", "https://host/owner/repository")) }, enabled = enabled && !checking, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(author, { author = it; matched = null }, singleLine = true,
        label = { Text(tr("create.public_release_listing_panel.release_author_login", "Release author login")) }, enabled = enabled && !checking, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(tag, { tag = it; matched = null }, singleLine = true,
        label = { Text(tr("create.public_release_listing_panel.release_tag", "Release tag")) }, enabled = enabled && !checking, modifier = Modifier.fillMaxWidth())
    Text(if (github) tr("create.public_release_listing_panel.github_anonymous_requests_to_api_github_com",
        "GitHub · Anonymous requests to api.github.com") else tr("create.public_release_listing_panel.gitea_anonymous_requests_to_the_repository_host",
        "Gitea · Anonymous requests to the repository host"))
    ReleaseEditorHandoff(address, tag, enabled && !checking) { authorized() && expanded }
    val preset = if (matched == Result.MATCH && address.length <= 512) PublicPublisherProfile(address, author) else null
    PublisherProfileControls(entry, preset, enabled && !checking, {
        authorized() && expanded && latestEntry === entry
    }, onPublishing = { active ->
        if (active) matched = null
        checking = active
    }) {
        matched = null
        page = 1
        tag = ""
        author = it.login
        address = it.repository
    }
    val checkMissingTag = matched == Result.ABSENT
    if (checkMissingTag) Text(tr("create.public_release_listing_panel.after_withdrawing_on_the_site_recheck_this",
        "After withdrawing on the site, recheck this page and send the tag to the same service to check public visibility. No changes " +
        "are made."))
    Text(tr("create.public_release_listing_panel.release_page", "Release page {page}", page))
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (page > 1) OutlinedButton(onClick = { page--; matched = null },
            enabled = enabled && !checking, modifier = place) { Text(tr("create.public_release_listing_panel.newer_releases",
                "Newer releases")) }
        if (page < 100) OutlinedButton(onClick = { page++; matched = null },
            enabled = enabled && !checking, modifier = place) { Text(tr("create.public_release_listing_panel.older_releases",
                "Older releases")) }
        OutlinedButton(onClick = {
            if (checking || !authorized()) return@OutlinedButton
            if (checkMissingTag && matched != Result.ABSENT) return@OutlinedButton
            val target = address
            val login = author
            val releaseTag = tag
            val selectedPage = page
            val includeTag = checkMissingTag
            fun unchanged() = authorized() && latestEntry === entry && address == target && author == login && tag == releaseTag &&
                page == selectedPage && lifecycle.currentState == Lifecycle.State.RESUMED
            checking = true
            matched = null
            remote = null
            scope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        val job = currentCoroutineContext()
                        fun active() = job.isActive && unchanged()
                        val observed = PublicReleaseListing().inspect(target, login, releaseTag, entry, selectedPage,
                            includeTag, current = ::active)
                        observed.outcome to observed.release?.preview()
                    }
                    if (unchanged()) {
                        remote = result.second
                        matched = result.first
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    if (unchanged()) matched = Result.UNCONFIRMED
                } finally { checking = false }
            }
        }, enabled = enabled && !checking && address.isNotBlank() && author.isNotBlank() && tag.isNotBlank(), modifier = place) {
            Text(when {
                checking -> tr("create.public_release_listing_panel.checking_listing", "Checking listing…")
                checkMissingTag -> tr("create.public_release_listing_panel.recheck_page_and_public_tag", "Recheck page and public tag")
                else -> tr("create.public_release_listing_panel.check_public_release_listing", "Check public release listing")
            })
        }
    }
    matched?.let { outcome ->
        Text(outcome.description, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (outcome == Result.BODY || outcome == Result.BOTH || outcome == Result.TITLE) {
            val shown = remote
            if (shown == null) Text(tr("create.public_release_listing_panel.the_listings_torrent_identity_is_unconfirmed_review",
                "The listing’s torrent identity is unconfirmed. Review the release at the site."))
            else PublicDifference(entry, shown) {
                authorized() && expanded && !checking && latestEntry === entry && remote === shown &&
                    matched == outcome && lifecycle.currentState == Lifecycle.State.RESUMED
            }
        }
        if (outcome == Result.MATCH && readable) {
            val verified = "$address/releases/tag/$tag"
            val login = author
            val digest = remember(verified, login, entry) {
                PublicReleaseListing.revision(verified, login, entry.title, draft)
            }
            val stillChecked: () -> Boolean = {
                authorized() && latestEntry === entry && author == login && matched == Result.MATCH && "$address/releases/tag/$tag" == verified
            }
            val clipboard = rememberInformationClipboard(verified, sensitive = true) { stillChecked() }
            OutlinedButton(onClick = { clipboard.copy(verified) }, enabled = enabled, modifier = button) {
                Text(tr("create.public_release_listing_panel.copy_checked_release_url", "Copy checked release URL"))
            }
            Text(tr("common.release_sha_256", "Release SHA-256 · {digest}", digest))
            Text(tr("create.public_release_listing_panel.send_this_separately_over_a_trusted_channel",
                "Send this separately over a trusted channel to check the URL, author, title, text and magnet. It does not verify " +
                "file bytes."))
            OutlinedButton(onClick = { clipboard.copy(digest) }, enabled = enabled, modifier = button) {
                Text(tr("common.copy_release_sha_256", "Copy release SHA-256"))
            }
            if (enabled) CheckedLinkQr(verified, "release", stillChecked)
        }
    }
    if (readable) {
        val target = address
        val login = author
        val releaseTag = tag
        val selectedPage = page
        ReleasePublishControls(target, login, releaseTag, selectedPage, entry, matched, enabled && !checking, {
            authorized() && expanded && latestEntry === entry && address == target && author == login && tag == releaseTag &&
                page == selectedPage && lifecycle.currentState == Lifecycle.State.RESUMED
        }, onWorking = { checking = it; remote = null }, reviewed = remote) { matched = it }
    }
}

@Composable
private fun ReleaseEditorHandoff(repo: String, tag: String, enabled: Boolean, current: () -> Boolean) {
    val editor = PublicReleaseListing.editor(repo, tag.takeIf { it.isNotBlank() }) ?: return
    val context = LocalContext.current
    var unavailable by remember(editor) { mutableStateOf(false) }
    val clipboard = rememberInformationClipboard(editor, sensitive = true) { enabled && current() }
    Text(tr("create.public_release_listing_panel.sign_in_at_the_site_and_confirm",
        "Sign in at the site and confirm the account and repository before publishing. The editor address excludes your release " +
        "title, body and magnet. Clear the tag to create a release."))
    Text(editor)
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    OutlinedButton(onClick = { clipboard.copy(editor) }, enabled = enabled, modifier = button) {
        Text(tr("create.public_release_listing_panel.copy_release_editor_url", "Copy release editor URL"))
    }
    if (repo.startsWith("https://github.com/")) {
        OutlinedButton(onClick = {
            if (!current()) return@OutlinedButton
            unavailable = try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(editor)).addCategory(Intent.CATEGORY_BROWSABLE))
                false
            } catch (_: android.content.ActivityNotFoundException) {
                true
            } catch (_: SecurityException) {
                true
            }
        }, enabled = enabled, modifier = button) {
            Text(if (tag.isBlank()) tr("create.public_release_listing_panel.open_new_release_on_github", "Open new release on GitHub") else tr("create.public_release_listing_panel.open_release_editor_on_github",
                "Open release editor on GitHub"))
        }
        if (unavailable) Text(tr("create.public_release_listing_panel.could_not_open_github_copy_the_editor",
            "Could not open GitHub. Copy the editor URL instead."))
    }
}

@Composable
private fun PublicDifference(entry: PublicShareManifest, shown: PublicReleaseListing.Received, current: () -> Boolean) {
    val changes = listOfNotNull("title".takeIf { shown.title != entry.title },
        "description".takeIf { shown.description != entry.description },
        tr("create.public_release_listing_panel.torrent_topics", "torrent topics").takeIf { shown.magnet != entry.magnet })
    Text(if (shown.magnet == entry.magnet) tr("create.public_release_listing_panel.same_torrent_topics_as_your_draft",
        "Same torrent topics as your draft.")
        else tr("create.public_release_listing_panel.torrent_topics_differ_editing_this_tag_could",
            "Torrent topics differ. Editing this tag could replace the torrent recipients discover."))
    if (changes.isNotEmpty()) Text(tr("create.public_release_listing_panel.different_fields",
        "Different fields · {changes}",
        changes.joinToString()))
    val clipboard = rememberInformationClipboard(shown, sensitive = true) { current() }
    io.github.gamesbyian.chunks.SelectableInformation(clipboard) {
        Text(tr("create.public_release_listing_panel.public_listing_at_last_check_release_sha",
            "Public listing at last check\n{shownTitle}\n{shownDescription}\n{magnet}\nRelease SHA-256 · {revision}",
            shown.title, shown.description, shown.magnet, shown.revision))
    }
    OutlinedButton({ clipboard.copy(shown.revision) }, Modifier.heightIn(min = 48.dp)) {
        Text(tr("create.public_release_listing_panel.copy_public_revision_sha_256", "Copy public revision SHA-256"))
    }
}
