package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.ReviewableAlertDialog
import io.github.gamesbyian.chunks.SecurePasswordInput
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.create.PublicReleaseListing.Result
import io.github.gamesbyian.chunks.create.PublicReleasePublisher.Action
import io.github.gamesbyian.chunks.create.PublicReleasePublisher.Outcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O161: one reviewed release write with an access token typed for this action. The token stays in memory,
 * is cleared when the write starts and is never saved, copied or restored.
 */
@Composable
internal fun ReleasePublishControls(repo: String, author: String, tag: String, page: Int, entry: PublicShareManifest,
                                    checked: Result?, enabled: Boolean, current: () -> Boolean,
                                    onWorking: (Boolean) -> Unit, publishOnly: Boolean = false,
                                    reviewed: PublicReleaseListing.Received? = null,
                                    onSettled: (Result) -> Unit) {
    // A withdrawn release is a hidden draft. Never offer to publish the same tag again from here.
    var withdrew by remember(repo, author, tag, entry) { mutableStateOf(false) }
    var outcomeConsumed by remember(repo, author, tag, entry) { mutableStateOf(false) }
    val action = if (publishOnly && (checked != Result.TAG_NOT_FOUND || outcomeConsumed)) null else when (checked) {
        Result.TAG_NOT_FOUND -> Action.PUBLISH.takeIf { !withdrew }
        Result.TITLE, Result.BODY, Result.BOTH -> Action.REVISE.takeIf { reviewed != null }
        Result.MATCH -> Action.WITHDRAW.takeIf { reviewed != null }
        else -> null
    }
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(current)
    var token by remember(repo, author, tag, entry, reviewed, checked) { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var reviewing by remember(repo, author, tag, page, entry, checked, reviewed) { mutableStateOf<Action?>(null) }
    var outcome by remember(repo, author, tag, entry) { mutableStateOf<Outcome?>(null) }
    outcome?.let { Text(it.description, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    if (action == null && !working) return
    if (reviewed != null && action != Action.PUBLISH)
        Text(tr("create.release_publish_controls.reviewed_release_avoid_simultaneous_edits_a_change",
            "Reviewed release #{id}. Avoid simultaneous edits. A change can race the final check.",
            reviewed.id))
    val github = repo.startsWith("https://github.com/")
    Text(if (github) tr("create.release_publish_controls.optional_change_this_release_with_a_github",
        "Optional: change this release with a GitHub token that can write releases in this repository. The token goes only to " +
        "api.github.com for this action and is not saved.")
        else tr("create.release_publish_controls.optional_change_this_release_with_a_gitea",
            "Optional: change this release with a Gitea token with write:repository and read:user scopes. The token goes only to the " +
            "repository host for this action and is not saved."))
    SecurePasswordInput(token, { token = it.trim() }, enabled = enabled && !working,
        label = tr("create.release_publish_controls.access_token", "Access token"),
        modifier = Modifier.fillMaxWidth())
    val label = when (action) {
        Action.PUBLISH -> tr("create.release_publish_controls.publish_this_release", "Publish this release…")
        Action.REVISE -> tr("create.release_publish_controls.update_the_public_release_to_this_text",
            "Update the public release to this text…")
        Action.WITHDRAW -> tr("create.release_publish_controls.withdraw_release_to_a_draft", "Withdraw release to a draft…")
        null -> tr("common.working", "Working…")
    }
    OutlinedButton(onClick = { reviewing = action }, enabled = enabled && !working && action != null && token.isNotEmpty(),
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(if (working) tr("common.working", "Working…") else label) }
    val review = reviewing ?: return
    ReviewableAlertDialog(onDismissRequest = { reviewing = null },
        title = { Text(when (review) {
            Action.PUBLISH -> tr("create.release_publish_controls.publish_release", "Publish release?")
            Action.REVISE -> tr("create.release_publish_controls.update_public_release", "Update public release?")
            Action.WITHDRAW -> tr("create.release_publish_controls.withdraw_release", "Withdraw release?")
        }) },
        text = { Text(tr("create.release_publish_controls.the_site_sees_your_ip_address_chunks",
            "{review} The site sees your IP address. Chunks sends the change once and then checks the public listing.",
            when (review) {
            Action.PUBLISH -> tr("create.release_publish_controls.publish_tag_in_as_the_title_text",
                "Publish tag {tag} in {repo} as {author}. The title, text and magnet shown above become public and can be copied by " +
                "anyone. If the tag is missing, the site creates it at the default branch.",
                tag, repo, author)
            Action.REVISE -> tr("create.release_publish_controls.replace_the_public_title_and_text_of",
                "Replace the public title and text of tag {tag} in {repo} with the reviewed share above. Earlier text can remain in " +
                "feeds and copies.",
                tag, repo)
            Action.WITHDRAW -> tr("create.release_publish_controls.convert_tag_in_to_a_draft_the",
                "Convert tag {tag} in {repo} to a draft. The tag and files stay. Copies, feeds and caches can still hold the release.",
                tag, repo)
        })) },
        confirmButton = { TextButton(onClick = {
            reviewing = null
            val key = token
            token = ""
            if (!enabled || working || review != action || !latest() || key.isEmpty()) return@TextButton
            if (publishOnly) outcomeConsumed = true
            working = true
            onWorking(true)
            outcome = null
            scope.launch {
                try {
                    val report = withContext(Dispatchers.IO) {
                        val job = currentCoroutineContext()
                        PublicReleasePublisher().run(review, repo, author, tag, entry, page, key, reviewed) { job.isActive && latest() }
                    }
                    outcome = report.outcome
                    if (review == Action.WITHDRAW && report.outcome != Outcome.REFUSED) withdrew = true
                    val settled = report.listing
                    if (settled != null && latest() && (review != Action.PUBLISH || page == 1)) onSettled(settled)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    outcome = Outcome.UNCERTAIN
                } finally {
                    working = false
                    onWorking(false)
                }
            }
        }) { Text(when (review) {
            Action.PUBLISH -> tr("create.release_publish_controls.publish", "Publish")
            Action.REVISE -> tr("create.release_publish_controls.update", "Update")
            Action.WITHDRAW -> tr("create.release_publish_controls.withdraw", "Withdraw")
        }) } },
        dismissButton = { TextButton(onClick = { reviewing = null }) { Text(tr("common.cancel", "Cancel")) } })
}
