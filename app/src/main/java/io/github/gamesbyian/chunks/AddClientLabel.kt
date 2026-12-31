package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import io.github.gamesbyian.chunks.rpc.ClientLabelField
import io.github.gamesbyian.chunks.rpc.ClientLabelText
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** O014: one of the client's own labels, chosen on the Add form and set once the new job is verified. */
internal object AddClientLabel {
    fun chosen(text: String?): String? = text?.trim()?.takeIf { it.isNotEmpty() }

    fun problem(text: String?): String? =
        chosen(text)?.let { ClientLabelText.problem(ClientLabelField(word = tr("add_client_label.label", "label"), single = true, values = emptyList(), known = emptyList()), it) }

    /** qBittorrent's own apps and most media managers go by its category, so that is what one label means there. */
    fun word(client: TorrentClient) = if (client.kind == TorrentClientKind.QBITTORRENT) tr("add_client_label.category", "category") else tr("add_client_label.label",
        "label")

    /** What to show: what the client has afterwards, or why nothing was set. */
    suspend fun apply(client: TorrentClient, environment: String?, hash: String, label: String, clientLabel: String,
                      current: () -> Boolean, waitMs: Long = 500): String =
        set(client, environment, hash, label, clientLabel, current, waitMs).text

    /** [set] only when a read of the client shows the label. */
    class Outcome(val set: Boolean, val text: String)

    private fun not(text: String) = Outcome(false, text)

    /** Never affects the Add itself. */
    suspend fun set(client: TorrentClient, environment: String?, hash: String, label: String, clientLabel: String,
                    current: () -> Boolean, waitMs: Long = 500): Outcome {
        val word = word(client)
        val field = try {
            withContext(Dispatchers.IO) { client.labels(hash) }?.let { fields -> fields.singleOrNull() ?: fields.firstOrNull { it.single } }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return not(tr("add_client_label.the_was_not_set_could_not_be",
                "The {word} was not set: {clientLabel} could not be read again. Set it in Details.",
                word, clientLabel))
        }
        if (field == null) return not(tr("add_client_label.the_was_not_set_does_not_report",
            "The {word} was not set: {clientLabel} does not report labels now.",
            word, clientLabel))
        val done = Outcome(true, tr("add_client_label.shows_the", "{clientLabel} shows the {word} “{label}”.", clientLabel, word, label))
        if (!current()) return not(tr("add_client_label.the_was_not_set_because_the_connection",
            "The {word} was not set, because the connection changed. Set it in Details.",
            word))
        if (label in field.values) return done
        val result = withContext(Dispatchers.IO) { RemoteLabels.change(client, environment, hash, field, label, true, waitMs, current) }
        return if (result == RemotePeerBans.Result.Verified) done
            else not(tr("add_client_label.the_is_not_confirmed",
                "The {word} is not confirmed. {result}",
                word, RemotePeerBans.describe(result, clientLabel, "")))
    }
}

/** Absent on clients without labels of their own. */
@Composable
internal fun AddClientLabelChoice(client: TorrentClient, clientLabel: String, text: String, enabled: Boolean, onText: (String) -> Unit) {
    if (client.reportsLabels) AddClientLabelField(AddClientLabel.word(client), clientLabel, client.kind, text, enabled, onText)
}

@Composable
private fun AddClientLabelField(word: String, clientLabel: String, kind: TorrentClientKind, text: String, enabled: Boolean, onText: (String) -> Unit) {
    val problem = AddClientLabel.problem(text)
    Column(Modifier.fillMaxWidth()) {
        OutlinedTextField(value = text, onValueChange = onText, singleLine = true, enabled = enabled, isError = problem != null,
            label = { Text(tr("add_client_label.on_optional",
                "{word} on {clientLabel} (optional)",
                word.replaceFirstChar { it.uppercase() }, clientLabel)) },
            modifier = Modifier.fillMaxWidth().testTag(ADD_CLIENT_LABEL_TAG))
        ManagerCategoryChoices(kind, text, enabled, onText)
        Text(problem ?: tr("add_client_label.set_once_the_new_transfer_is_confirmed",
            "Set once the new transfer is confirmed. The client's other apps show it too."),
            style = MaterialTheme.typography.bodySmall)
    }
}

internal const val ADD_CLIENT_LABEL_TAG = "chunks.add.client_label"

/** rTorrent's Add keeps its choices with its own session, for the exact source they were made for. */
@Composable
internal fun RTorrentAddLabel(draft: RemoteAddSession, source: String, clientLabel: String, enabled: Boolean, onChanged: () -> Unit) {
    AddClientLabelField("label", clientLabel, TorrentClientKind.RTORRENT, draft.clientLabel?.takeIf { it.first == source }?.second.orEmpty(), enabled) {
        draft.clientLabel = source to it
        onChanged()
    }
}
