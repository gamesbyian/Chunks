package io.github.gamesbyian.chunks.add

import io.github.gamesbyian.chunks.model.MagnetDraftCheck
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import io.github.gamesbyian.chunks.AddRouting
import io.github.gamesbyian.chunks.CombinedReadOnlyProtocolProfile
import io.github.gamesbyian.chunks.LocalAddAttemptOwner
import io.github.gamesbyian.chunks.RemoteSessionOwner
import io.github.gamesbyian.chunks.Section
import io.github.gamesbyian.chunks.UniversalAddRouteTarget
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.SmartRoutingAddSuggestion
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.rememberAddRoutingSessions
import io.github.gamesbyian.chunks.rememberLocalRoutingPlace
import io.github.gamesbyian.chunks.rememberRTorrentRoutingDefault
import io.github.gamesbyian.chunks.remoteReview
import io.github.gamesbyian.chunks.routingKey
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.shell.AppNavigation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What the Add form's chosen target currently is. */
internal data class AddRoutingTarget(
    val isAuthenticatedRemote: Boolean,
    /** The signed-in rTorrent account, only when it is verified. */
    val verifiedRemoteScope: String?,
    val remoteName: String?,
    val unavailable: Boolean,
    val choicesEnabled: Boolean
)

/** Smart Routing's advice for the source on the Add form. Using it chooses a target and sends nothing. */
internal class AddRoutingAdvice(
    val enabled: Boolean,
    val connectedRTorrentId: String?,
    val suggestion: SmartRoutingAddSuggestion.Suggestion?,
    val suggestionIsSelected: Boolean,
    val personChose: () -> Unit,
    val useSuggestion: () -> Unit
)

/**
 * The saved routing policy applied to the reviewed source's own names, and the one opt-in pre-selection.
 * A person's own choice of target for a source outlives any later suggestion for it.
 */
@Composable
internal fun rememberAddRouting(
    add: AddWorkflow,
    owner: LocalAddAttemptOwner,
    session: RemoteSessionOwner,
    navigation: AppNavigation,
    protocolProfiles: List<CombinedReadOnlyProtocolProfile>,
    target: AddRoutingTarget,
    localPlace: String?,
    startNow: Boolean
): AddRoutingAdvice {
    val context = LocalContext.current
    val server by session.server
    val stale by session.stale
    val account by session.aliasScope
    val destination by owner.addDestination
    val draft by owner.sourceDraft
    val alias by owner.aliasDraft
    val reviewed by owner.reviewedTorrent
    val protocolAttempt = owner.protocolAttempt
    val protocolTargetId = (destination as? UniversalAddRouteTarget.Protocol)?.profileId
    // Read off the composition thread, and only while Add is shown.
    val visible = navigation.section == Section.ADD_CHOOSE
    var policy by remember(visible) { mutableStateOf<SmartRoutingPolicyStore.Policy?>(null) }
    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        policy = withContext(Dispatchers.IO) {
            (runCatching { SmartRoutingPolicyStore(context).read() }.getOrNull()
                as? SmartRoutingPolicyStore.Read.Ready)?.policy
        }
    }
    // A configuration change must not let routing override the person's
    // exact client selection for the same retained source.
    var autoAppliedFor by owner.routingAutoAppliedFor
    var personChoiceFor by owner.routingPersonChoiceFor
    val connectedRTorrentId = EnvironmentSnapshots.serverIdOfAliasScope(account)?.value
        ?.takeIf { server != null && target.verifiedRemoteScope != null }
    // A retained file is evidence only while it is the active source.
    // rTorrent can explicitly reselect its reviewed file over the same text.
    val preparingRemoteSource = target.isAuthenticatedRemote && owner.remoteHandoff != null
    val remoteReview = if (target.isAuthenticatedRemote && !preparingRemoteSource)
        owner.remoteSessions.forAccount(account) else null
    val source = AddRouting.source(
        preparingRemoteSource = preparingRemoteSource,
        addTargetIsAuthenticated = target.isAuthenticatedRemote,
        remoteReviewedFile = remoteReview?.selectedTorrent,
        remoteFileStillCurrent = remoteReview?.let {
            it.useFile && it.selectedBytes != null && it.textAtFileSelection == draft
        } == true,
        draftBlank = draft.isBlank(),
        localReviewedFile = reviewed?.preview as? TorrentMetainfoPreview)
    val text = draft.takeUnless { preparingRemoteSource || source != null }.orEmpty()
    val (magnetHash, magnetName, magnetHosts) = remember(text) {
        val parsed = MagnetDraftCheck.inspect(text) as? MagnetDraftCheck.Valid
        Triple(parsed?.infoHash, parsed?.displayName,
            parsed?.let { TorrentMetainfoReader.magnetTrackerHosts(it.normalized) })
    }
    // Capability-aware candidacy: each protocol client's own live session,
    // read off the main thread only while Add is shown and routing is on.
    val enabled = visible && policy?.enabled == true
    val localPlaceKnown = rememberLocalRoutingPlace(enabled, localPlace)
    val protocolSessions = rememberAddRoutingSessions(enabled, protocolProfiles)
    val rTorrent = server.takeIf { connectedRTorrentId != null && !stale }
    val rTorrentPlace = rememberRTorrentRoutingDefault(enabled, rTorrent)
    val result = remember(policy, source, magnetHash, magnetName, connectedRTorrentId, protocolProfiles,
        target.remoteName, protocolSessions, rTorrent, rTorrentPlace, startNow, alias, localPlaceKnown, magnetHosts) {
        val candidates = AddRouting.candidates(
            connectedRTorrentId = connectedRTorrentId, rTorrentLabel = target.remoteName,
            rTorrentLive = rTorrent != null, rTorrentPlaceKnown = rTorrentPlace != null,
            protocolProfiles = protocolProfiles, protocolSessions = protocolSessions,
            magnetSource = source == null, startNow = startNow, localPlaceKnown = localPlaceKnown)
        SmartRoutingAddSuggestion.evaluate(policy,
            source?.name ?: magnetName,
            source?.let { file ->
                if (file.files.isEmpty() && file.fileCount == 1) listOf(file.name)
                else file.files.filterNot { it.padding }.map { it.path }
            }.orEmpty(), candidates, trackerHosts = source?.trackerHosts ?: magnetHosts, sizeBytes = source?.sizeBytes,
            sourcePresent = source != null || magnetHash != null, displayName = alias,
            privateTorrent = source?.isPrivate)
    }
    val suggestion = (result as? SmartRoutingAddSuggestion.Result.Suggested)?.suggestion
    // The one handler for using a suggestion: the person's tap on the chip, or
    // the explicit opt-in pre-selection below. A target choice is a draft edit.
    fun use() {
        when (val adopted = AddRouting.targetFor(suggestion?.environmentId, connectedRTorrentId,
            protocolProfiles, protocolAttempt.busy, protocolAttempt.profileId)) {
            null -> Unit
            AddRouting.Target.Local -> add.chooseThisDevice()
            AddRouting.Target.AuthenticatedRTorrent -> add.chooseSignedInClient()
            is AddRouting.Target.Protocol -> add.chooseProtocolClient(adopted.profileId)
        }
    }
    val sourceKey = source?.routingKey() ?: magnetHash
    val suggestionIsSelected = AddRouting.isSelected(suggestion?.environmentId, protocolTargetId,
        target.isAuthenticatedRemote, connectedRTorrentId,
        localSelected = destination == UniversalAddRouteTarget.Local)
    LaunchedEffect(suggestion?.environmentId, sourceKey, policy?.autoSelect,
        navigation.section, add.reviewingSnapshotSource, target.unavailable) {
        if (navigation.section != Section.ADD_CHOOSE || add.reviewingSnapshotSource || target.unavailable)
            return@LaunchedEffect
        if (SmartRoutingAddSuggestion.shouldPreselect(policy, suggestion, sourceKey, autoAppliedFor, personChoiceFor,
                suggestionIsSelected, addInFlight = protocolAttempt.busy || !target.choicesEnabled)) {
            autoAppliedFor = sourceKey
            use()
        }
    }
    return AddRoutingAdvice(enabled, connectedRTorrentId, suggestion, suggestionIsSelected,
        personChose = { personChoiceFor = sourceKey }, useSuggestion = ::use)
}
