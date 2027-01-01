package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.RadioButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.privacy.TransferPrivacyVisibility
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** The saved ways to one client's files, and what the last test of them said. */
internal class FileAccessState {
    var rules by mutableStateOf<RemotePathRuleStore.Read?>(null)
    var generation by mutableIntStateOf(0)
    var busy by mutableStateOf(false)
    var status by mutableStateOf<String?>(null)
    val saved get() = (rules as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty()
}

@Composable
internal fun FileAccessRules(access: FileAccessState, clientId: String, store: RemotePathRuleStore) =
    LaunchedEffect(access, clientId, access.generation) { access.rules = withContext(Dispatchers.IO) { store.read(clientId) } }

/** One finished transfer that a folder can be tested with. */
internal class FileProof(val torrent: ClientTorrent, val metainfo: ByteArray?, val files: List<ClientFile>?, val registered: TorrentIdentity? = null)

internal sealed interface FileProofs {
    class Some(val candidates: List<suspend () -> FileProof?>) : FileProofs {
        constructor(proof: FileProof) : this(listOf(suspend { proof }))
    }
    class None(val why: String) : FileProofs
}

/**
 * The one editor for how a client's files are reached: in the client's settings, in a transfer's Details, and where a
 * file is opened before this is set up. A folder is saved only after a finished transfer's pieces match there.
 */
@Composable
internal fun FileAccessEditor(
    clientId: String, clientLabel: String, current: Boolean, access: FileAccessState, store: RemotePathRuleStore,
    treeFactory: (Context, String) -> MappedTree, clock: () -> Long, folderPicker: RemotePathFolderPicker,
    /** What a new folder is tested with, as in "checked with this transfer". */
    proof: String,
    suggestRoot: suspend () -> String?, proofs: suspend (root: String) -> FileProofs,
    changed: () -> Unit = {}, testable: Boolean = false,
    /** The client's own saved sign-in. It is only ever offered, and only for a folder on the client's own server. */
    login: suspend () -> RemoteCredentials? = { null },
    /** Starts at the first field when nothing is set up yet. */
    begin: Boolean = false,
    /** Files can be read now: a folder was saved or signed in to. */
    ready: () -> Unit = {}, lease: () -> Boolean = { current },
    discoveryAllowed: (RemoteCredentials) -> Boolean = { true },
    /** A moved-file search asked for SFTP access to the folder of this directory: its documented route is filled in. */
    recoveryDirectory: String? = null, verified: (RemotePathRule, FileProof, MappingCheck.Verified) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val liveLease by rememberUpdatedState(lease)
    val mayDiscover by rememberUpdatedState(discoveryAllowed)
    val draft = folderPicker.draft
    val saved = access.saved
    val enabled = current && !access.busy
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)

    suspend fun release(tree: String) = withContext(Dispatchers.IO) {
        if (store.treeInUse(tree)) return@withContext
        if (!isServerRoute(tree)) AndroidTreeReadGrants.releaseUnused(context, Uri.parse(tree))
        else { signOutServerRoute(tree); KeptServerSignIns.forget(context, tree) }
    }

    /** The first finished transfer whose bytes are there, or why the first one tried was not. */
    suspend fun test(root: String, tree: String, providerTree: MappedTree? = null,
                     onSignInRefused: () -> Unit = {},
                     keep: (FileProof, MappingCheck.Verified) -> Boolean): Pair<String?, Pair<FileProof, MappingCheck.Verified>?> {
        val candidates = when (val found = proofs(root)) {
            is FileProofs.None -> return found.why to null
            is FileProofs.Some -> found.candidates
        }
        return withContext(Dispatchers.IO) {
            suspend fun run(): Pair<String?, Pair<FileProof, MappingCheck.Verified>?> {
                var why: String? = null
                for (open in candidates) {
                    if (!liveLease()) {
                        val refused = MappingCheck.Refused(MappingCheck.Reason.FOLDER_UNAVAILABLE)
                        return notSaved(RemotePathMapper.explain(refused)) to null
                    }
                    val candidate = open() ?: continue
                    when (val check = RemotePathMapper.check(root, providerTree ?: treeFactory(context, tree), candidate.torrent, candidate.metainfo,
                        registered = candidate.registered, files = candidate.files, current = { liveLease() })) {
                        is MappingCheck.Verified -> return if (keep(candidate, check)) null to (candidate to check)
                            else tr("file_access_editor.the_pieces_matched_but_the_folder_could",
                                "The pieces matched, but the folder could not be saved.") to null
                        is MappingCheck.Refused -> {
                            if (providerTree == null && check.reason == MappingCheck.Reason.SIGN_IN) KeptServerSignIns.refused(context, tree)
                            why = why ?: RemotePathMapper.explain(check)
                            // Asking again with the same account would only be refused again.
                            if (check.reason == MappingCheck.Reason.SIGN_IN) {
                                onSignInRefused()
                                break
                            }
                        }
                    }
                }
                val reason = why?.let { notSaved(it) }
                    ?: RemotePathMapper.explain(MappingCheck.Refused(MappingCheck.Reason.NO_METAINFO))
                return reason to null
            }
            if (isServerRoute(tree)) run() else AndroidTreeReadGrants.whileUsing(context, Uri.parse(tree)) { run() }
        }
    }

    fun work(failed: String, action: suspend () -> Unit) {
        if (access.busy) return
        access.busy = true; access.status = null
        scope.launch {
            try { action() } catch (cancel: CancellationException) { throw cancel
            } catch (error: Exception) { access.status = tr("file_access_editor.could_not_be_read",
                "{failed}{clientLabel} could not be read: {error}",
                failed, clientLabel, RemoteProtocolConnect.explain(error))
            } finally { access.busy = false }
        }
    }

    if (access.rules is RemotePathRuleStore.Read.Unreadable) {
        Text(tr("file_access_editor.saved_folders_for_could_not_be_read",
            "Saved folders for {clientLabel} could not be read, so none is used.",
            clientLabel), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = {
            scope.launch { withContext(Dispatchers.IO) { store.remove(clientId, "") }; access.generation++ }
        }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("file_access_editor.clear_saved_folders", "Clear saved folders")) }
    }
    saved.forEach { rule ->
        key(rule) {
            val server = serverRouteLabel(rule.treeUri)
            Text(if (server == null) tr("file_access_editor.s_is_a_folder_on_this_device",
                "{clientLabel}'s {remoteRoot} is a folder on this device, checked with {pieces} pieces.",
                clientLabel, rule.remoteRoot, rule.proof.pieces)
                else tr("file_access_editor.s_is_read_over_from_checked_with",
                    "{clientLabel}'s {remoteRoot} is read over {serverRouteKind} from {server}, checked with {pieces} pieces.",
                    clientLabel, rule.remoteRoot, serverProtocol(rule.treeUri) ?: tr("file_access_editor.the_web", "the web"), server, rule.proof.pieces), style = MaterialTheme.typography.bodySmall)
            if (server != null) ServerRouteSignIn(rule.treeUri, enabled, ready)
            ResponsiveActionGroup(maxColumns = 3) { cell ->
                if (testable) OutlinedButton(onClick = {
                    work("") {
                        val (why, ok) = test(rule.remoteRoot, rule.treeUri) { _, _ -> true }
                        access.status = if (ok != null) tr("file_access_editor.it_works_pieces_of_a_finished_transfer",
                            "It works. {pieces} pieces of a finished transfer match.",
                            ok.second.pieces)
                            else if (why == null) null else why.removePrefix(notSaved(""))
                    }
                }, enabled = enabled, modifier = cell.testTag("$REMOTE_PATHS_TAG.retest")) { Text(tr("file_access_editor.test", "Test")) }
                OutlinedButton(onClick = {
                    draft.editing = rule; draft.remoteRoot = rule.remoteRoot
                    draft.tree = if (server == null) Uri.parse(rule.treeUri) else null
                    draft.expanded = true
                }, enabled = enabled, modifier = cell.testTag("$REMOTE_PATHS_TAG.edit")) { Text(tr("common.edit", "Edit")) }
                OutlinedButton(onClick = {
                    scope.launch {
                        if (!withContext(Dispatchers.IO) { store.remove(clientId, rule) }) {
                            access.status = tr("file_access_editor.this_route_changed_check_its_current_settings",
                                "This route changed. Check its current settings.")
                            access.generation++
                            return@launch
                        }
                        release(rule.treeUri)
                        if (draft.editing == rule) draft.clear()
                        changed(); access.status = tr("file_access_editor.is_no_longer_mapped",
                            "{remoteRoot} is no longer mapped.",
                            rule.remoteRoot); access.generation++
                    }
                }, modifier = cell.testTag("$REMOTE_PATHS_TAG.remove")) { Text(tr("common.remove", "Remove")) }
            }
        }
    }

    var keepPassword by remember(clientId) { mutableStateOf(false) }

    fun testAndSave(tree: String, password: String?) {
        val root = RemotePaths.normalRoot(draft.remoteRoot.trim())
        val editing = draft.editing?.takeIf { it in saved }
        // A server setup signs in first; a setup that cannot be tested must not keep that sign-in.
        fun abandon() { if (isServerRoute(tree) && saved.none { it.treeUri == tree }) signOutServerRoute(tree) }
        if (access.busy || !liveLease()) return abandon()
        val epoch = RemoteCredentialLock.capture()
        val visibility = TransferPrivacyRuntime.visibilityRevision
        val lifecycle = TransferPrivacyRuntime.lifecycleRevision
        val policy = TransferPrivacyPolicyStore.revision
        fun authorized() = liveLease() && RemoteCredentialLock.current(epoch) &&
            TransferPrivacyRuntime.visibilityRevision == visibility && TransferPrivacyRuntime.lifecycleRevision == lifecycle &&
            TransferPrivacyPolicyStore.revision == policy
        if (root == null) { access.status = RemotePathMapper.explain(MappingCheck.Refused(MappingCheck.Reason.BAD_ROOT)); return abandon() }
        if (saved.any { it != editing && !compatibleFileAccessRoutes(it, root, tree) }) {
            access.status = tr("file_access_editor.use_the_exact_saved_root_with_a",
                "Use the exact saved root with a different connection method, or choose a separate folder."); return abandon()
        }
        val keep = keepPassword && !password.isNullOrEmpty()
        work(tr("file_access_editor.not_saved", "Not saved. ")) {
            try {
                var stored: RemotePathRule? = null
                val (why, ok) = test(root, tree) { candidate, check ->
                    val rule = RemotePathRule(root, tree, RemotePathRule.Proof(candidate.torrent.hash.lowercase(), check.pieces, check.files.size, clock()))
                    val written = synchronized(RemoteCredentialLock.monitor) {
                        authorized() && (if (editing == null) store.add(clientId, rule) else store.replace(clientId, editing, rule))
                    }
                    if (written) stored = (store.read(clientId) as? RemotePathRuleStore.Read.Rules)?.rules?.singleOrNull {
                        it.remoteRoot == root && it.treeUri == tree && it.proof == rule.proof
                    }
                    stored != null
                }
                val rule = stored
                access.status = if (ok == null || rule == null) why else {
                    if (!authorized()) return@work
                    val remembered = !keep || withContext(Dispatchers.IO) {
                        synchronized(RemoteCredentialLock.monitor) {
                            authorized() && KeptServerSignIns.keep(context, tree, requireNotNull(password)) &&
                                KeptServerSignIns.kept(context, tree)
                        }
                    }
                    if (editing != null && editing.treeUri != tree) release(editing.treeUri)
                    if (!authorized()) return@work
                    draft.expanded = false; draft.editing = null
                    verified(rule, ok.first, ok.second); access.generation++
                    if (authorized()) ready()
                    tr("file_access_editor.saved_on_is_this_folder_pieces_match",
                        "Saved. {root} on {clientLabel} is this folder; {pieces} pieces match.{remembered, select, yes {} other { The " +
                        "sign-in could only be kept for this session.}}",
                        root, clientLabel, ok.second.pieces, remembered)
                }
            } finally {
                if (isServerRoute(tree)) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    if (!store.treeInUse(tree)) signOutServerRoute(tree)
                }
            }
        }
    }

    fun start() {
        draft.expanded = true
        scope.launch {
            try { suggestRoot()?.let { if (draft.remoteRoot.isEmpty()) draft.remoteRoot = it } }
            catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { }
        }
    }
    var inspected by remember(clientId) { mutableStateOf(false) }
    var credentials by remember(clientId) { mutableStateOf<RemoteCredentials?>(null) }
    var suggestion by remember(clientId) { mutableStateOf<SeedboxFileAccess?>(null) }
    var discoveryJob by remember(clientId) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var savingDiscovery by remember(clientId) { mutableStateOf(false) }
    var separate by remember(clientId) { mutableStateOf(false) }
    var inputPassword by remember(clientId) { mutableStateOf("") }
    val loaded = access.rules is RemotePathRuleStore.Read.Rules
    val noSaved = loaded && saved.isEmpty()
    LaunchedEffect(clientId, loaded, saved, current) {
        if (!loaded || !current) return@LaunchedEffect
        try {
            credentials = withContext(Dispatchers.IO) { login() }
            val own = credentials
            if (own != null && mayDiscover(own) &&
                SeedboxFileAccess.provider(own.endpoint)?.id in SeedboxFileAccess.autoHttpsProviders) {
                suggestion = kotlinx.coroutines.withTimeoutOrNull(12_000) {
                    suggestRoot()?.let { SeedboxFileAccess.derive(own, it) }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            suggestion = null
        } finally {
            inspected = true
        }
        if (begin && noSaved && suggestion == null && !draft.expanded) start()
    }

    LaunchedEffect(clientId, draft.expanded) {
        if (draft.expanded && credentials == null) {
            credentials = try { withContext(Dispatchers.IO) { login() } }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
    }

    fun discover(candidate: SeedboxFileAccess, password: String) {
        if (!enabled || password.length !in 1..512 || !lease()) return
        val owner = credentials?.takeIf(mayDiscover) ?: return
        val credentialTicket = RemoteCredentialLock.capture()
        val visibility = TransferPrivacyRuntime.visibilityRevision
        val lifecycle = TransferPrivacyRuntime.lifecycleRevision
        val policy = TransferPrivacyPolicyStore.revision
        access.busy = true
        access.status = null
        discoveryJob = scope.launch {
            var stagedRule: RemotePathRule? = null
            var installedSignIn = false
            var installedPassword = false
            var passwordKept = false
            var finished = false
            try {
                val route = candidate.folder.encode()
                val job = requireNotNull(kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job])
                fun authorized() = job.isActive && liveLease() && RemoteCredentialLock.current(credentialTicket) &&
                    TransferPrivacyRuntime.visibilityRevision == visibility && TransferPrivacyRuntime.lifecycleRevision == lifecycle &&
                    TransferPrivacyPolicyStore.revision == policy && mayDiscover(owner)

                // The proposed credential is private to the check until both bytes and profile agree.
                val reader = WebFolderReadRoutes.server()
                val tree = WebFolderTree(candidate.folder, password, reader, ::authorized)
                var signInRefused = false
                val result = kotlinx.coroutines.withTimeoutOrNull(30_000) {
                    test(candidate.root, route, tree, onSignInRefused = { signInRefused = true }) { _, _ -> true }
                }
                val proofResult = result?.second
                if (!authorized()) {
                    access.status = tr("file_access_editor.file_access_authorization_ended_open_file_access",
                        "File access authorization ended. Open File access again.")
                    return@launch
                }
                if (proofResult == null) {
                    access.status = result?.first ?: tr("file_access_editor.the_file_access_check_timed_out_try",
                        "The file access check timed out. Try again or use Manual setup.")
                    if (signInRefused) separate = true
                    return@launch
                }
                val (candidateFile, check) = proofResult
                if (candidate.requiresProtectedLinks) {
                    val protected = withContext(Dispatchers.IO) {
                        check.files.firstOrNull()?.let { reader.requiresSignIn(candidate.folder, it.node, ::authorized) } == true
                    }
                    if (!protected || !authorized()) {
                        access.status = tr("file_access_editor.feral_downloads_must_require_a_sign_in",
                            "Feral downloads must require a sign-in before Chunks can save this route.")
                        return@launch
                    }
                }
                savingDiscovery = true
                val rule = RemotePathRule(candidate.root, route, RemotePathRule.Proof(candidateFile.torrent.hash.lowercase(),
                    check.pieces, check.files.size, clock()))
                val keep = keepPassword
                val stored = withContext(Dispatchers.IO) {
                    if (!authorized() || login() != owner) return@withContext false
                    synchronized(RemoteCredentialLock.monitor) {
                        if (!authorized() || !store.add(clientId, rule)) return@synchronized false
                        stagedRule = (store.read(clientId) as? RemotePathRuleStore.Read.Rules)?.rules?.singleOrNull {
                            it.treeUri == rule.treeUri && it.remoteRoot == rule.remoteRoot && it.proof == rule.proof
                        } ?: return@synchronized false
                        if (!authorized()) return@synchronized false
                        if (!WebFolderReadRoutes.signedIn(route)) {
                            installedSignIn = WebFolderReadRoutes.signIn(route, password)
                            if (!installedSignIn) return@synchronized false
                        }
                        if (!authorized()) return@synchronized false
                        if (keep) {
                            passwordKept = KeptServerSignIns.kept(context, route)
                            if (!passwordKept) {
                                KeptServerSignIns.keep(context, route, password)
                                installedPassword = KeptServerSignIns.kept(context, route)
                                passwordKept = installedPassword
                            }
                        }
                        authorized()
                    }
                }
                if (!stored || !authorized() || !WebFolderReadRoutes.signedIn(route)) {
                    access.status = tr("file_access_editor.the_saved_client_or_its_file_access",
                        "The saved client or its file access changed. Open File access again.")
                    return@launch
                }
                inputPassword = ""
                draft.expanded = false
                if (!authorized()) return@launch
                verified(stagedRule ?: return@launch, candidateFile, check)
                if (!authorized()) return@launch
                finished = true
                access.generation++
                access.status = tr("file_access_editor.file_access_verified_and_saved_the_sign",
                    "File access verified and saved.{keep, select, yes { The sign-in is available for this session.} other {}}",
                    keep && !passwordKept)
                ready()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                access.status = tr("file_access_editor.the_saved_client_or_its_file_access_2",
                    "The saved client or its file access could not be checked. Try Manual setup.")
            } finally {
                val staged = stagedRule
                if (!finished && staged != null) withContext(NonCancellable + Dispatchers.IO) {
                    synchronized(RemoteCredentialLock.monitor) {
                        store.remove(clientId, staged)
                        if (!store.treeInUse(staged.treeUri)) {
                            if (installedSignIn) WebFolderReadRoutes.signOut(staged.treeUri)
                            if (installedPassword) KeptServerSignIns.forget(context, staged.treeUri)
                        }
                    }
                }
                savingDiscovery = false
                access.busy = false
            }
        }
    }

    val privacyRevision = TransferPrivacyRuntime.visibilityRevision to TransferPrivacyPolicyStore.revision
    val discoveredFor = credentials
    val canShowDiscovery = remember(privacyRevision, discoveredFor, discoveryAllowed) {
        discoveredFor?.let(discoveryAllowed) == true
    }
    val proposed = suggestion.takeIf { canShowDiscovery }
    val recovery = remember(privacyRevision, discoveredFor, discoveryAllowed, recoveryDirectory) {
        val own = discoveredFor?.takeIf(discoveryAllowed) ?: return@remember null
        recoveryDirectory?.let { SeedboxFileAccess.recoveryRoute(own, it) }
    }
    val shownRecovery = loaded && !draft.expanded && recovery != null &&
        saved.none { SftpReadRoutes.isSftp(it.treeUri) && RemotePaths.contains(it.remoteRoot, recoveryDirectory.orEmpty()) }
    if (shownRecovery && recovery != null) {
        Text(tr("file_access_editor.sftp_access_for_this_search", "{providerName} SFTP access for this search", recovery.provider),
            style = MaterialTheme.typography.titleSmall)
        val own = credentials
        // Start on a folder that does not cross a saved route's folder; saving a crossing one is refused.
        var folder by remember(recovery.roots, saved) { mutableStateOf(recovery.roots.firstOrNull { candidate ->
            saved.none { it.remoteRoot != candidate && RemotePaths.overlaps(it.remoteRoot, candidate) }
        } ?: recovery.root) }
        if (recovery.roots.size > 1) {
            Text(tr("file_access_editor.folder_to_allow_for_searching", "Folder to allow for searching"),
                style = MaterialTheme.typography.labelLarge)
            for (root in recovery.roots) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .selectable(root == folder, enabled, Role.RadioButton) { folder = root },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                RadioButton(root == folder, onClick = null, enabled = enabled)
                Text(root)
            }
        }
        SftpReadSetup(folder, enabled, null, suggested = recovery.sftp, opened = true,
            savedSignIn = if (recovery.sharesClientSignIn && !own?.password.isNullOrEmpty()) ({ own?.password }) else null) { route, password ->
            draft.remoteRoot = folder
            testAndSave(route, password)
        }
        KeepPasswordChoice(keepPassword, enabled) { keepPassword = it }
        TextButton(onClick = ::start, enabled = current) { Text(tr("file_access_editor.manual_setup", "Manual setup")) }
    }
    val shownDiscovery = !shownRecovery && loaded && !draft.expanded && proposed != null &&
        saved.all { compatibleFileAccessRoutes(it, proposed.root, proposed.folder.encode()) }
    if (shownDiscovery && proposed != null) {
        Text(tr("file_access_editor.file_access", "{providerName} file access", proposed.provider.name), style = MaterialTheme.typography.titleSmall)
        val canReuse = proposed.sameLoginOrigin && !credentials?.password.isNullOrEmpty()
        if (canReuse && !separate) {
            OutlinedButton(onClick = { credentials?.password?.let { discover(proposed, it) } }, enabled = enabled,
                modifier = button) { Text(tr("file_access_editor.verify_using_saved_sign_in", "Verify using saved sign-in")) }
        }
        if (!canReuse || separate) {
            val privateLinks = proposed.requiresProtectedLinks
            var account by remember(proposed.folder) { mutableStateOf(proposed.folder.user) }
            Text(if (privateLinks) tr("file_access_editor.use_the_sign_in_for_your_protected",
                "Use the sign-in for your protected Feral downloads folder.")
                else proposed.provider.files?.guidance.orEmpty(), style = MaterialTheme.typography.bodySmall)
            if (privateLinks) OutlinedTextField(account, { if (it.length <= 128) account = it }, enabled = enabled,
                label = { Text(tr("file_access_editor.file_access_account", "File access account")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            SecurePasswordInput(inputPassword, { inputPassword = it }, label = tr("file_access_editor.file_access_password",
                "File access password"), enabled = enabled)
            val folder = if (!privateLinks) proposed.folder
                else (WebFolder.review(proposed.folder.base, account) as? WebFolder.Review.Folder)?.folder
                    ?.takeIf { it.user.isNotEmpty() }
            OutlinedButton(onClick = { folder?.let { discover(proposed.copy(folder = it), inputPassword) } },
                enabled = enabled && inputPassword.isNotEmpty() && folder != null, modifier = button) { Text(tr("file_access_editor.verify_file_access",
                    "Verify file access")) }
        } else TextButton(onClick = { separate = true }, enabled = enabled) { Text(tr("file_access_editor.use_a_different_password",
            "Use a different password")) }
        KeepPasswordChoice(keepPassword, enabled) { keepPassword = it }
        if (savingDiscovery) Text(tr("file_access_editor.saving_verified_file_access", "Saving verified file access…"), style = MaterialTheme.typography.bodySmall)
        else if (access.busy) TextButton(onClick = { discoveryJob?.cancel() }) { Text(tr("common.cancel_check", "Cancel check")) }
        else TextButton(onClick = ::start, enabled = current) { Text(tr("file_access_editor.manual_setup", "Manual setup")) }
    } else if (shownRecovery) {
        // The SFTP fields above are the setup.
    } else if (noSaved && !inspected && !draft.expanded) {
        Text(tr("file_access_editor.checking_file_access_options", "Checking file access options…"), style = MaterialTheme.typography.bodySmall)
    } else if (!draft.expanded) {
        credentials?.let { SeedboxFileAccess.provider(it.endpoint)?.files?.guidance }?.let {
            Text(it, style = MaterialTheme.typography.bodySmall)
        }
    }

    if (!draft.expanded && !shownDiscovery && !shownRecovery && (!noSaved || inspected)) OutlinedButton(onClick = ::start, enabled = current, modifier = button.testTag("$REMOTE_PATHS_TAG.setup")) {
        Text(if (saved.isEmpty()) tr("file_access_editor.set_up_file_access", "Set up file access…") else tr("file_access_editor.add_a_file_access_route", "Add a file access route…"))
    } else if (draft.expanded) key(draft.editing) {
        val editing = draft.editing
        if (editing != null) Text(tr("file_access_editor.changing_how_is_reached",
            "Changing how {remoteRoot} is reached.",
            editing.remoteRoot), style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(draft.remoteRoot, { draft.remoteRoot = it }, label = { Text(tr("file_access_editor.downloads_folder_on_the_client",
            "Downloads folder on the client")) }, singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("$REMOTE_PATHS_TAG.root"))
        val named = enabled && draft.remoteRoot.isNotBlank()
        val route = editing?.treeUri.orEmpty()
        val web = WebFolder.of(route)
        // A setup that already uses another way starts there. So does one that chose a folder and came back.
        var others by remember { mutableStateOf((editing != null && web == null) || draft.tree != null) }
        if (editing == null || web != null || !others) WebFolderReadSetup(named, web?.base.orEmpty(), web?.user.orEmpty(), clientLabel, credentials, ::testAndSave)
        KeepPasswordChoice(keepPassword, enabled) { keepPassword = it }
        DisclosureHeading(tr("file_access_editor.other_connection_methods", "Other connection methods"), others, Modifier.testTag("$REMOTE_PATHS_TAG.others")) { others = !others }
        if (others) {
            val sftp = credentials?.let { SeedboxFileAccess.sftp(it, draft.remoteRoot) }
            SftpReadSetup(draft.remoteRoot, enabled, SftpReadRoutes.place(route), suggested = sftp, test = ::testAndSave)
            val dav = if (WebDavReadRoutes.isWebDav(route)) LocalFolderDeliveries.DavRoute.of(route) else null
            val suggestedDav = credentials?.let(SeedboxFileAccess::webDav)
            WebDavReadSetup(named, dav?.folder ?: suggestedDav?.first.orEmpty(),
                dav?.user ?: suggestedDav?.second.orEmpty(), ::testAndSave)
            Text(tr("common.folder_on_this_device", "Folder on this device"), style = MaterialTheme.typography.titleSmall)
            ResponsiveActionGroup(maxColumns = 2) { cell ->
                OutlinedButton(onClick = folderPicker.choose, enabled = !access.busy, modifier = cell.testTag("$REMOTE_PATHS_TAG.choose")) {
                    Text(if (draft.tree == null) tr("file_access_editor.choose_folder", "Choose folder") else tr("common.change_folder", "Change folder"))
                }
                OutlinedButton(onClick = { draft.tree?.let { testAndSave(it.toString(), null) } }, enabled = named && draft.tree != null,
                    modifier = cell.testTag("$REMOTE_PATHS_TAG.test")) { Text(tr("common.test_save", "Test & save")) }
            }
        }
        Text(tr("file_access_editor.saved_only_after_s_pieces_match_there",
            "Saved only after {proof}'s pieces match there. Chunks only reads.",
            proof), style = MaterialTheme.typography.bodySmall)
        if (!begin || saved.isNotEmpty()) TextButton(onClick = { if (editing != null) draft.clear() else draft.expanded = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel",
            "Cancel")) }
    }
}

/** Off main. A saved client's own sign-in, or null when it is not kept on this device. */
internal fun savedLogin(context: Context, id: String): RemoteCredentials? =
    RemoteBackgroundMonitor.savedClients(context).singleOrNull { it.id == id }?.credentials

/** Whether [folder] is on the very server that [login] signs in to. A client's sign-in is offered nowhere else. */
internal fun sameServer(login: RemoteCredentials, folder: WebFolder): Boolean = try {
    val client = java.net.URI(login.endpoint.trim())
    val web = java.net.URI(folder.base)
    fun port(uri: java.net.URI) = if (uri.port == -1) 443 else uri.port
    client.scheme.equals("https", ignoreCase = true) && client.rawUserInfo == null && !client.host.isNullOrBlank() &&
        client.host.equals(web.host, ignoreCase = true) && port(client) == port(web)
} catch (_: Exception) { false }

/** The name of a client without its kind, account or address. */
internal fun shortClientName(label: String): String = label.substringAfterLast(" · ").let { name ->
    if ("://" !in name) name else try { java.net.URI(name.substringAfterLast(" @ ").trim()).host } catch (_: Exception) { null } ?: tr("common.this_client",
        "this client")
}.trim().ifEmpty { tr("common.this_client", "this client") }

/** The folder above this transfer that most of the client's transfers are in, or this transfer's own. */
internal suspend fun downloadsRoot(client: TorrentClient, hash: String, transfer: suspend (String) -> ClientTorrent?): String? {
    val here = transfer(hash) ?: return null
    val directory = here.downloadDirectory ?: return null
    val all = try { client.torrents() } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { emptyList() }
    return mostUsedDownloadsRoot(all, rootAllowed = { RemotePaths.contains(it, directory) }) ?: here.parentDownloadsRoot()
}

private fun ClientTorrent.parentDownloadsRoot(): String? =
    downloadDirectory?.trimEnd('/')?.removeSuffix("/" + name)?.ifEmpty { null }

private inline fun mostUsedDownloadsRoot(
    rows: List<ClientTorrent>, rowAllowed: (ClientTorrent) -> Boolean = { true }, rootAllowed: (String) -> Boolean = { true }
): String? {
    val counts = LinkedHashMap<String, Int>()
    for (row in rows) {
        if (!rowAllowed(row)) continue
        val root = row.parentDownloadsRoot() ?: continue
        if (rootAllowed(root)) counts[root] = (counts[root] ?: 0) + 1
    }
    return counts.maxByOrNull { it.value }?.key
}

/** A saved client as file access uses it. It only reads. */
internal class FileAccessClient(
    val label: String, val client: TorrentClient, val profile: RememberedRemoteProtocolProfiles.Profile? = null,
    val metainfo: suspend (String) -> ByteArray?
) {
    companion object {
        private const val TRIES = 3

        /** Off main. Null when the client is not saved, or never gives out the torrent that its files are checked with. */
        fun of(context: Context, id: String): FileAccessClient? {
            val profile = RemoteBackgroundMonitor.savedClients(context).singleOrNull { it.id == id } ?: return null
            if (profile.backend == RemoteBackendKind.RTORRENT) {
                val remote = RTorrentRemote(profile.credentials)
                return FileAccessClient(profile.label, RTorrentClientAdapter(remote), profile) { remote.readOriginalMetainfo(it) }
            }
            if (!RemoteBackgroundMonitor.automatable(profile)) return null
            val client = io.github.gamesbyian.chunks.rpc.RemoteTorrentClients.create(profile.backend, profile.credentials, profile.delugeDaemonHostId)
            return if (client.reportsMetainfo) FileAccessClient(profile.label, client, profile) { client.metainfo(it) } else null
        }
    }

    private fun finished(row: ClientTorrent) = io.github.gamesbyian.chunks.media.CompletionHandoff.complete(row, client.kind)

    /** The folder that most finished transfers are in. */
    suspend fun usualFolder(): String? = withContext(Dispatchers.IO) {
        // A list may give a transfer's own folder. The folder above it is the one to share.
        mostUsedDownloadsRoot(client.torrents(), rowAllowed = ::finished)
    }

    /** A few small finished transfers in [root]. */
    suspend fun proofCandidates(root: String): FileProofs = withContext(Dispatchers.IO) {
        val here = ArrayList<ClientTorrent>(TRIES)
        for (row in client.torrents()) {
            if (!finished(row) || row.downloadDirectory?.let { RemotePaths.contains(root, it) } != true) continue
            val firstLarger = here.indexOfFirst { compareValues(it.totalBytes, row.totalBytes) > 0 }
            val index = if (firstLarger < 0) here.size else firstLarger
            if (index == TRIES) continue
            if (here.size == TRIES) here.removeAt(here.lastIndex)
            here.add(index, row)
        }
        if (here.isEmpty()) return@withContext FileProofs.None(tr("file_access_editor.nothing_on_has_finished_in_yet_files",
            "Nothing on {label} has finished in {root} yet. Files are checked against a finished transfer first.",
            label, root))
        // Only open the next exact transfer when the previous candidate could not prove the folder.
        FileProofs.Some(here.map { listed -> suspend { readProof(listed.hash) } })
    }

    private suspend fun readProof(hash: String): FileProof? {
        val row = client.torrent(hash)?.takeIf { it.hash.equals(hash, ignoreCase = true) } ?: return null
        val torrent = metainfo(row.hash) ?: return null
        val files = try {
            client.finishedFiles(row.hash)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        return FileProof(row, torrent, files)
    }

}

/** File access in a client's settings: how this device reaches the files that the client downloaded. */
@Composable
internal fun FileAccessSection(profileId: String, open: Boolean, toggle: () -> Unit,
                               saved: (Context, String) -> FileAccessClient? = FileAccessClient::of,
                               treeFactory: (Context, String) -> MappedTree = ::mappedTree,
                               recoveryDirectory: String? = null, ready: () -> Unit = {}) {
    val ownerActivity = LocalActivity.current
    val context = LocalContext.current.applicationContext
    val store = remember(context) { RemotePathRuleStore(context) }
    val access = remember(profileId) { FileAccessState() }
    FileAccessRules(access, profileId, store)
    val rules = access.saved
    val summary = when {
        access.rules is RemotePathRuleStore.Read.Unreadable -> tr("file_access_editor.saved_folders_could_not_be_read",
            "Saved folders could not be read")
        rules.isEmpty() -> tr("file_access_editor.not_set_up_open_stream_and_save", "Not set up · open, stream and save files")
        else -> rules.map { rule -> if (!isServerRoute(rule.treeUri)) tr("common.folder_on_this_device", "Folder on this device") else
            serverRouteKind(rule.treeUri) + if (serverSignedIn(rule.treeUri)) "" else tr("file_access_editor.sign_in_needed",
                " · sign-in needed") }.distinct().joinToString(", ")
    }
    // A kept password is not a missing one.
    LaunchedEffect(rules) { withContext(Dispatchers.IO) { rules.forEach { KeptServerSignIns.resume(context, it.treeUri) } } }
    ClientSettingsSection(tr("common.file_access", "File access"), summary, open, toggle) {
        val found by produceState<Result<FileAccessClient?>?>(null, profileId) {
            value = withContext(Dispatchers.IO) { runCatching { saved(context, profileId) } }
        }
        val client = found?.getOrNull()
        when {
            found == null -> Text(tr("file_access_editor.reading_this_client", "Reading this client…"), style = MaterialTheme.typography.bodySmall)
            found?.isFailure == true -> Text(tr("file_access_editor.this_clients_saved_login_could_not_be",
                "This client's saved login could not be read."), style = MaterialTheme.typography.bodySmall)
            client == null -> Text(tr("file_access_editor.this_client_does_not_give_chunks_the",
                "This client does not give Chunks the original torrents, which files are checked with, so its files cannot be opened " +
                "from here."),
                style = MaterialTheme.typography.bodySmall)
            else -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("file_access_editor.separate_from_the_clients_login_a_second",
                    "Separate from the client's login: a second way in, only to read files. Then open, stream or save them from a " +
                    "transfer's Files."),
                    style = MaterialTheme.typography.bodySmall)
                val picker = key(profileId) { rememberRemotePathFolderPicker() }
                FileAccessEditor(profileId, client.label, open, access, store, treeFactory, System::currentTimeMillis, picker,
                    tr("file_access_editor.a_finished_transfer", "a finished transfer"), client::usualFolder, client::proofCandidates, testable = true,
                    login = { savedLogin(context, profileId) }, discoveryAllowed = { credentials ->
                        val exact = client.profile?.takeIf { it.credentials == credentials && it.lastVerifiedAtMillis > 0 }
                        val privacyScope = when (exact?.backend) {
                            null -> null
                            RemoteBackendKind.RTORRENT -> RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(
                                RemoteVerifiedUiIdentity.aliasScopeOf(credentials))
                            else -> CombinedReadOnlyProtocolAdmission.accountPrivacyScope(exact.backend, exact.id)
                        }
                        open && privacyScope != null &&
                            TransferPrivacyVisibility.current(context, ownerActivity, privacyScope).mayShow
                    }, ready = ready, recoveryDirectory = recoveryDirectory) { _, _, _ -> }
                FileAccessStatus(access)
            }
        }
    }
}

@Composable
internal fun FileAccessStatus(access: FileAccessState) = (if (access.busy) tr("common.checking", "Checking…") else access.status)?.let {
    Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$REMOTE_PATHS_TAG.status"), style = MaterialTheme.typography.bodySmall)
}

private fun notSaved(reason: String) = tr("file_access_editor.not_saved_2", "Not saved. {reason}", reason)
