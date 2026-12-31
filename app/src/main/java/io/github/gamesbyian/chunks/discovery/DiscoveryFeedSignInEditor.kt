package io.github.gamesbyian.chunks.discovery

import io.github.gamesbyian.chunks.SecurePasswordInput
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import io.github.gamesbyian.chunks.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.DownloadSignIn
import io.github.gamesbyian.chunks.l10n.tr

internal data class FeedSignInDraft(
    val kind: DownloadSignIn.Kind = DownloadSignIn.Kind.HEADER,
    val name: String = "",
    val value: String = "",
    val lifetimeDays: String = ""
) {
    val valid: Boolean get() = DownloadSignIn.problem(kind, name.trim(), value) == null &&
        (lifetimeDays.isEmpty() || lifetimeDays.toIntOrNull()?.let { it in 1..9999 } == true)

    fun signIn(origin: String, now: Long): DownloadSignIn = DownloadSignIn(origin, kind, name.trim(), value,
        lifetimeDays.toLongOrNull()?.let { now + it * 86_400_000L })

    override fun toString(): String = "FeedSignInDraft(private)"
}

@Composable
internal fun FeedSignInFields(draft: FeedSignInDraft, onChange: (FeedSignInDraft) -> Unit) {
    Text(tr("discovery.discovery_feed_sign_in_editor.use_a_header_or_cookie_documented_by",
        "Use a header or cookie documented by the feed provider. Chunks sends it only when reading this feed from its HTTPS site. " +
        "Torrent file downloads have their own sign-ins."),
        style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DownloadSignIn.Kind.entries.forEach { kind ->
            FilterChip(selected = draft.kind == kind, onClick = { onChange(draft.copy(kind = kind, name = "", value = "")) },
                label = { Text(if (kind == DownloadSignIn.Kind.HEADER) tr("common.token_header", "Token header") else tr("common.cookie", "Cookie")) },
                modifier = Modifier.heightIn(min = 48.dp))
        }
    }
    OutlinedTextField(value = draft.name, onValueChange = { onChange(draft.copy(name = it.take(64))) },
        label = { Text(if (draft.kind == DownloadSignIn.Kind.HEADER) tr("discovery.discovery_feed_sign_in_editor.header_name",
            "Header name") else tr("common.cookie_name", "Cookie name")) }, singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth().testTag("chunks.discover.feed_signin_name"))
    SecurePasswordInput(value = draft.value, onValueChange = { onChange(draft.copy(value = it.take(4096))) },
        label = tr("discovery.discovery_feed_sign_in_editor.sign_in_value", "Sign-in value"),
        modifier = Modifier.fillMaxWidth().testTag("chunks.discover.feed_signin_value"))
    OutlinedTextField(value = draft.lifetimeDays, onValueChange = { onChange(draft.copy(lifetimeDays = it.filter(Char::isDigit).take(4))) },
        label = { Text(tr("discovery.discovery_feed_sign_in_editor.expires_after_this_many_days_optional",
            "Expires after this many days (optional)")) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth().testTag("chunks.discover.feed_signin_expiry"))
    if (draft.name.isNotBlank() && draft.value.isNotBlank()) {
        DownloadSignIn.problem(draft.kind, draft.name.trim(), draft.value)?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}
