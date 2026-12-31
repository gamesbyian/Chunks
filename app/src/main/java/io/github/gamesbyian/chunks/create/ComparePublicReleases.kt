package io.github.gamesbyian.chunks.create

import androidx.compose.foundation.layout.heightIn
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.create.PublicReleaseListing.Result
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rememberInformationClipboard
import kotlinx.coroutines.*
import io.github.gamesbyian.chunks.l10n.tr

/** Independently check one selected public page for each selected account. Only selected sites may receive a missing tag. No token. */
internal fun PublicReleaseListing.compareProfiles(entry: PublicShareManifest,
    targets: Map<PublicPublisherProfile, String>, pages: Map<PublicPublisherProfile, Int> = emptyMap(),
    lookups: Set<PublicPublisherProfile> = emptySet(), current: () -> Boolean): Map<PublicPublisherProfile, Result>? {
    if (!targets.keys.containsAll(lookups) || targets.size !in 2..4 || targets.keys.distinctBy { it.repository }.size != targets.size ||
        pages.any { (profile, page) -> profile !in targets || page !in 1..100 } ||
        targets.values.any { !PublicReleaseListing.segment.matches(it) }) return null
    val draft = PublicReleaseListing.Draft(entry)
    val results = linkedMapOf<PublicPublisherProfile, Result>()
    for ((profile, tag) in targets) {
        if (!current()) return null
        results[profile] = try {
            inspect(profile.repository, profile.login, tag, draft, page = pages[profile] ?: 1,
                checkMissingTag = profile in lookups, current = current).outcome
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            Result.UNCONFIRMED
        }
    }
    return results.takeIf { current() }
}

private data class ProfileComparison(
    val review: PublicPublisherProfiles.Review, val outcomes: Map<PublicPublisherProfile, Result>
)

@Composable
internal fun ComparePublicReleases(entry: PublicShareManifest, saved: List<PublicPublisherProfile>,
                                  enabled: Boolean, current: () -> Boolean, onPublishing: (Boolean) -> Unit) {
    val context = LocalContext.current.applicationContext
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    val latest by rememberUpdatedState(current)
    val available by rememberUpdatedState(enabled)
    var open by remember(entry, saved, TransferPrivacyRuntime.visibilityRevision) { mutableStateOf(false) }
    var busy by remember(entry, saved, TransferPrivacyRuntime.visibilityRevision, open) { mutableStateOf(false) }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton({ open = !open }, button, enabled = enabled) {
        Text(if (!open) tr("create.compare_public_releases.compare_public_releases", "Compare public releases") else if (busy) tr("create.compare_public_releases.stop_checking_releases",
            "Stop checking releases") else tr("create.compare_public_releases.hide_comparison",
            "Hide comparison"))
    }
    if (!open) return
    val scope = rememberCoroutineScope()
    var pageText by remember(entry, saved, TransferPrivacyRuntime.visibilityRevision) { mutableStateOf(emptyMap<PublicPublisherProfile, String>()) }
    val readable = remember(entry) { PublicReleaseListing.topic(entry.title, PublicReleaseListing.body(entry)) == entry.magnet }
    var tags by remember(entry, saved, TransferPrivacyRuntime.visibilityRevision) { mutableStateOf(emptyMap<PublicPublisherProfile, String>()) }
    var lookups by remember(entry, saved, TransferPrivacyRuntime.visibilityRevision) { mutableStateOf(emptySet<PublicPublisherProfile>()) }
    var comparison by remember(entry, saved, TransferPrivacyRuntime.visibilityRevision) { mutableStateOf<ProfileComparison?>(null) }
    var failed by remember(entry, saved, TransferPrivacyRuntime.visibilityRevision) { mutableStateOf(false) }
    Text(tr("create.compare_public_releases.enter_tags_for_two_to_four_different",
        "Enter tags for two to four different repositories. Leave others blank. Each selected site sees your IP, repository and " +
        "requests for one selected page of ten public releases and any matching detail. GitHub uses api.github.com. The comparison is " +
        "anonymous. For a missing tag on page 1 with a visibility check, you can then sign in and publish this draft separately at " +
        "each site. Each submission needs its own token and confirmation."))
    for (profile in saved) {
        val tag = tags[profile].orEmpty()
        Text(listOf(profile.label, profile.repository, profile.login).filter { it.isNotEmpty() }.joinToString(" · "))
        OutlinedTextField(tag, {
            lookups = lookups - profile
            tags = if (it.isEmpty()) tags - profile else tags + (profile to it.take(101))
            comparison = null
            failed = false
        }, label = { Text(tr("create.compare_public_releases.tag_for", "Tag for {repository}", profile.repository)) }, singleLine = true, enabled = enabled && !busy,
            isError = tag.isNotEmpty() && !PublicReleaseListing.segment.matches(tag))
        if (tag.isNotEmpty()) {
            val page = pageText[profile] ?: "1"
            OutlinedTextField(page, { value ->
                lookups = lookups - profile
                pageText = pageText + (profile to value)
                comparison = null
                failed = false
            }, label = { Text(tr("create.compare_public_releases.release_page_for_1_100",
                "Release page for {profileLabel} (1–100)",
                profile.label.ifEmpty { profile.repository })) },
                enabled = enabled && !busy, singleLine = true, isError = page.toIntOrNull() !in 1..100)
            if (PublicReleaseListing.segment.matches(tag)) {
                androidx.compose.material3.FilterChip(
                    selected = profile in lookups,
                    onClick = {
                        lookups = if (profile in lookups) lookups - profile else lookups + profile
                        comparison = null
                        failed = false
                    },
                    label = { Text(tr("create.compare_public_releases.if_missing_send_this_tag_to_to",
                        "If missing, send this tag to {repository} to check public visibility",
                        profile.repository)) },
                    enabled = enabled && !busy, modifier = button
                )
            }
        }
        comparison?.takeIf { it.review.current() }?.let { shown ->
            val outcome = shown.outcomes[profile] ?: return@let
            Text(outcome.description)
            if (readable && profile in lookups && (pageText[profile] ?: "1") == "1") {
                key(profile, tag, foreground, entry) {
                    ReleasePublishControls(profile.repository, profile.login, tag, 1, entry, outcome, enabled && !busy, {
                        latest() && open && foreground == TransferPrivacyRuntime.lifecycleRevision &&
                            tags[profile] == tag && profile in lookups && (pageText[profile] ?: "1") == "1" &&
                            shown.review.current() && comparison?.review === shown.review &&
                            comparison?.outcomes?.get(profile) == Result.TAG_NOT_FOUND
                    }, onWorking = onPublishing, publishOnly = true) { verified ->
                        if (shown.review.current() && comparison?.review === shown.review) {
                            comparison = comparison?.let { it.copy(outcomes = it.outcomes + (profile to verified)) }
                        }
                    }
                }
            }
            if (readable && outcome == Result.MATCH) {
                val url = "${profile.repository}/releases/tag/$tag"
                val digest = remember(entry, url, profile.login) {
                    PublicReleaseListing.revision(url, profile.login, entry.title, PublicReleaseListing.body(entry))
                }
                val clipboard = rememberInformationClipboard(url, sensitive = true) {
                    available && latest() && open && !busy && tags[profile] == tag &&
                        shown.review.current() && comparison?.review === shown.review &&
                        comparison?.outcomes?.get(profile) == Result.MATCH &&
                        foreground == TransferPrivacyRuntime.lifecycleRevision
                }
                Text(url)
                OutlinedButton({ clipboard.copy(url) }, button, enabled = enabled && !busy) { Text(tr("create.compare_public_releases.copy_checked_url_for",
                    "Copy checked URL for {repository}",
                    profile.repository)) }
                Text(tr("common.release_sha_256", "Release SHA-256 · {digest}", digest))
                Text(tr("create.compare_public_releases.send_separately_to_verify_the_release_details",
                    "Send separately to verify the release details. File bytes need a separate check."))
                OutlinedButton({ clipboard.copy(digest) }, button, enabled = enabled && !busy) { Text(tr("create.compare_public_releases.copy_release_sha_256_for",
                    "Copy release SHA-256 for {repository}",
                    profile.repository)) }
            }
        }
    }
    val direct = lookups
    if (direct.isNotEmpty()) Text(tr("create.compare_public_releases.one_extra_anonymous_lookup_per_missing_tag",
        "One extra anonymous lookup per missing tag at the selected sites. A hidden release can also return 404."))
    val chosen = tags
    val pages = chosen.keys.associateWith { (pageText[it] ?: "1").toIntOrNull() ?: 0 }
    val selectedPages = pageText
    val distinct = chosen.keys.distinctBy { it.repository }.size == chosen.size
    if (!distinct) Text(tr("create.compare_public_releases.choose_just_one_author_per_repository", "Choose just one author per repository."))
    if (failed) Text(tr("create.compare_public_releases.the_comparison_stopped_check_your_saved_profiles",
        "The comparison stopped. Check your saved profiles before trying again."))
    OutlinedButton({
        if (busy || !latest() || !open || chosen != tags || selectedPages != pageText || direct != lookups) return@OutlinedButton
        busy = true
        comparison = null
        failed = false
        scope.launch {
            try {
                val checked = withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    fun active() = job.isActive && open && latest() && available && chosen == tags && selectedPages == pageText && direct == lookups &&
                        foreground == TransferPrivacyRuntime.lifecycleRevision
                    val review = PublicPublisherProfiles.review(context, saved)?.takeIf { active() } ?: return@withContext null
                    val found = PublicReleaseListing().compareProfiles(entry, chosen, pages, direct) {
                        active() && review.current()
                    } ?: return@withContext null
                    if (active() && PublicPublisherProfiles.read(context) == saved && review.current() && active())
                        ProfileComparison(review, found) else null
                }
                if (open && latest() && chosen == tags && selectedPages == pageText && direct == lookups) {
                    comparison = checked?.takeIf { it.review.current() }
                    failed = comparison == null
                }
            } finally { busy = false }
        }
    }, button, enabled = enabled && !busy && distinct && chosen.size in 2..4 &&
        pages.values.all { it in 1..100 } && chosen.values.all { PublicReleaseListing.segment.matches(it) }) {
        Text(if (busy) tr("create.compare_public_releases.checking_public_listings", "Checking public listings…") else tr("create.compare_public_releases.check_repositories",
            "Check {chosenCount} repositories",
            chosen.size))
    }
}
