package io.github.gamesbyian.chunks.discovery

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.RetryStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val FEED_PROBLEMS_TAG = "chunks.discover.watch_problems"

/** F02.08: the watched sources whose last background check failed, with the cause and the next try. */
internal fun feedCheckProblems(subs: List<FeedSubscription>, states: Map<String, DiscoveryWatchPolicy.FeedState>, now: Long): List<String> =
    subs.mapNotNull { sub ->
        val state = states[sub.id] ?: return@mapNotNull null
        RetryStatus.line(state.failures, state.cause, state.nextDueMillis, now)?.let { "${sub.label}: $it" }
    }

/** Read again after each check, whose time is [lastCheck]. */
@Composable
internal fun FeedCheckProblems(subs: List<FeedSubscription>, lastCheck: Long?) {
    val context = LocalContext.current
    var lines by remember { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(subs, lastCheck) {
        lines = withContext(Dispatchers.IO) { feedCheckProblems(subs, DiscoveryWatchStore(context).states(), System.currentTimeMillis()) }
    }
    if (lines.isNotEmpty()) Column(Modifier.testTag(FEED_PROBLEMS_TAG), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        lines.forEach { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}
