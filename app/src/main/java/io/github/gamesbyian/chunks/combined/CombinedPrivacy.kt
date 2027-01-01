package io.github.gamesbyian.chunks.combined

import android.app.Activity
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.CombinedPrivacyEvidence
import io.github.gamesbyian.chunks.CombinedReadOnlyProtocolAdmission
import io.github.gamesbyian.chunks.CombinedReadOnlyProtocolProfile
import io.github.gamesbyian.chunks.CombinedSavedProfile
import io.github.gamesbyian.chunks.SavedProfileIdentity
import io.github.gamesbyian.chunks.TransferCollectionStore
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope
import io.github.gamesbyian.chunks.privacy.TransferDeviceAuthenticator
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.privacy.TransferPrivacyVisibility
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * What the all-clients list may show right now, client by client. Every client is locked until its own
 * exact lock mode has been read for the current accounts and policy, including clients that have no lock.
 */
internal class CombinedPrivacy(
    val local: TransferPrivacyVisibility.Decision,
    val server: TransferPrivacyVisibility.Decision?,
    val saved: Map<EnvironmentId, TransferPrivacyVisibility.Decision>,
    val protocol: Map<EnvironmentId, TransferPrivacyVisibility.Decision>,
    val serverScope: String?,
    val protocolScopes: Map<EnvironmentId, String?>,
    /** Saved profiles whose stored identity matches their account, with that account. */
    val verifiedSaved: Map<EnvironmentId, String>,
    val requestedScopes: Set<String>,
    val evidence: CombinedPrivacyEvidence?,
    val policyRevision: Int,
    val lifecycleRevision: Int,
    /** Changes with every unlock or lock, so that the screen redraws at once and selections end. */
    val visibilityRevision: Int
) {
    val protocolAllowed: Set<EnvironmentId> = protocol.filterValues { it.mayShow }.keys
    /** The modes in hand still describe these accounts under the policy as it is now. */
    fun evidenceCurrent(): Boolean =
        evidence?.current(requestedScopes, TransferPrivacyPolicyStore.revision) == true
}

@Composable
internal fun rememberCombinedPrivacy(
    context: Context,
    activity: Activity?,
    serverAliasScope: String?,
    savedProfiles: List<CombinedSavedProfile>,
    protocolProfiles: List<CombinedReadOnlyProtocolProfile>
): CombinedPrivacy {
    // Privacy policy storage and SHA-256 preference-key derivation must never
    // run during composition. Until a cancellable, exact-scope asynchronous
    // read completes, every environment is locked, including opt-out scopes.
    val lifecycleRevision = TransferPrivacyRuntime.lifecycleRevision
    // Reading this revision makes the whole screen redraw at once on an unlock or lock, not on the next tick.
    val visibilityRevision = TransferPrivacyRuntime.visibilityRevision
    val policyRevision = TransferPrivacyPolicyStore.revision
    val localScope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
    val serverScope = remember(serverAliasScope) {
        serverAliasScope?.let(RemoteTransferPrivacyScope::fromAuthenticatedAliasScope)
    }
    // Profile identity is verified before admission: neither a renamed
    // account nor a different ruTorrent instance may borrow a prior policy.
    val protocolScopes = remember(protocolProfiles.map { it.id to it.backend }) {
        protocolProfiles.associate { it.environment to CombinedReadOnlyProtocolAdmission.privacyScope(it) }
    }
    val verifiedSaved = remember(savedProfiles) {
        savedProfiles.mapNotNull { profile ->
            val scope = profile.aliasScope ?: return@mapNotNull null
            if (SavedProfileIdentity.matches(profile.id, scope)) EnvironmentId(profile.id) to scope else null
        }.toMap()
    }
    val savedScopes = remember(savedProfiles, verifiedSaved) {
        savedProfiles.associate { profile ->
            val id = EnvironmentId(profile.id)
            id to verifiedSaved[id]?.takeIf { it == profile.aliasScope }
                ?.let(RemoteTransferPrivacyScope::fromAuthenticatedAliasScope)
        }
    }
    val requested = remember(serverScope, savedScopes, protocolScopes) {
        buildSet {
            add(localScope)
            serverScope?.let { add(it) }
            savedScopes.values.filterNotNull().forEach { add(it) }
            protocolScopes.values.filterNotNull().forEach { add(it) }
        }
    }
    var loaded by remember { mutableStateOf<CombinedPrivacyEvidence?>(null) }
    LaunchedEffect(context, requested, policyRevision, lifecycleRevision) {
        // A return to the app reads the policy again while the current one stays in force.
        if (loaded?.current(requested, policyRevision) != true) loaded = null
        try {
            val modes = withContext(Dispatchers.IO) {
                val store = TransferPrivacyPolicyStore(context)
                requested.associateWith(store::mode)
            }
            loaded = CombinedPrivacyEvidence(requested, policyRevision, modes)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // A failed preference read never turns an unknown mode into NEVER.
            loaded = null
        }
    }
    // An old policy result is invisible immediately after account or policy changes,
    // even before LaunchedEffect starts the next read.
    val evidence = loaded?.takeIf { it.current(requested, policyRevision) }
    val session = TransferPrivacyRuntime.session
    val deviceSecure by lazy(LazyThreadSafetyMode.NONE) {
        activity != null && TransferDeviceAuthenticator.hasSecureLock(activity)
    }
    fun decide(scope: String?) = evidence?.decision(scope, session) { deviceSecure } ?: TransferPrivacyVisibility.LOCKED
    return CombinedPrivacy(
        local = decide(localScope),
        server = serverScope?.let { decide(it) },
        saved = savedScopes.mapValues { (_, scope) -> decide(scope) },
        protocol = protocolScopes.mapValues { (_, scope) -> decide(scope) },
        serverScope = serverScope, protocolScopes = protocolScopes, verifiedSaved = verifiedSaved,
        requestedScopes = requested, evidence = evidence, policyRevision = policyRevision,
        lifecycleRevision = lifecycleRevision, visibilityRevision = visibilityRevision)
}
