package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** One file as its list shows it. [index] is its client's own number for it; [done] is null when the list does not say. */
internal data class ListedFile(val index: Int, val path: String, val size: Long, val done: Long?) {
    val name get() = path.substringAfterLast('/')
    val unfinished get() = done != null && done < size
}

internal enum class FileUse(private val labelMessage: Message, private val doingMessage: Message) {
    OPEN(message("common.open", "Open"), message("file_actions.opening", "Opening")), OPEN_WITH(message("common.open_with", "Open with…"), message("file_actions.opening", "Opening")), DOWNLOAD(message("file_actions.download_to_device", "Download to device…"), message("file_actions.finding", "Finding")),
    LINK(message("file_actions.copy_web_link", "Copy web link"), message("file_actions.finding", "Finding")), SHARE(message("file_actions.share_file", "Share file…"), message("file_actions.preparing", "Preparing")), PROPERTIES(message("file_actions.properties", "Properties"), Message { "" });
    private val label: String get() = labelMessage.text
    private val doing: String get() = doingMessage.text

    /** [stream] for a file that plays from its server. [app] is the one it always goes to. */
    fun label(stream: Boolean, app: String? = null) = when {
        this == OPEN -> (if (stream) tr("file_actions.stream", "Stream") else label) + app?.let { " in $it" }.orEmpty()
        this == OPEN_WITH && stream -> tr("file_actions.stream_with", "Stream with…")
        else -> label
    }
    fun doing(stream: Boolean) = if (stream && (this == OPEN || this == OPEN_WITH)) tr("file_actions.streaming", "Streaming") else doing
}

/** Played from the server as it is read. Other files there open the same way, but nobody calls that streaming. */
internal fun streams(remote: Boolean, name: String) = remote && LocalPayloadAccess.mimeOf(name).substringBefore('/').lowercase(Locale.ROOT) in setOf("video", "audio")

/** A file that was just found and checked, and every way it can be used from here. */
internal class ReadyFile(
    /** A new temporary read grant for one other app, or null when it is refused. */
    val grant: suspend () -> LocalPayloadAccess.Source?,
    /** An address that another app may read by itself, without Chunks: a document here, or a web address open to anyone. */
    val direct: Uri? = null,
    val link: String? = null,
    val copy: RemoteHandoffFile? = null,
    /** How it is reached, for Properties. */
    val route: String,
    val mime: String
)

internal sealed interface FileReading {
    class Ready(val file: ReadyFile) : FileReading
    /** The person can settle this in the client's file access. [why] is null when nothing is set up yet. */
    class Setup(val why: String?) : FileReading
    class Refused(val why: String) : FileReading
}

/** Where the files of one transfer are, and how one of them is found and checked. */
internal class FileSource(
    val place: String,
    /** Files are elsewhere, so they can be downloaded and can have a web link. */
    val remote: Boolean,
    val read: suspend (ListedFile) -> FileReading,
    /** The client's file access, shown over the file that needed it. It calls its argument once files can be read. */
    val setup: (@Composable (ready: () -> Unit) -> Unit)? = null
)

/** The app a person chose to always open one kind of file with. Kinds are broad for media and exact for anything else. */
internal object FileApps {
    private const val PREFS = "chunks_file_apps_v1"
    class App(val component: ComponentName, val label: String)

    fun kind(mime: String) = mime.lowercase(Locale.ROOT).let { if (it.substringBefore('/') in setOf("video", "audio", "image")) it.substringBefore('/') else it }
    fun kindLabel(name: String, mime: String) = when (kind(mime)) {
        "video" -> tr("file_actions.videos", "videos"); "audio" -> tr("file_actions.music_and_audio", "music and audio"); "image" -> tr("file_actions.pictures", "pictures")
        else -> name.substringAfterLast('.', "").takeIf { it.isNotEmpty() && it.length <= 8 }?.let { tr("file_actions.files",
            ".{value} files",
            it.lowercase(Locale.ROOT)) } ?: tr("file_actions.files_like_this",
            "files like this")
    }
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun remember(context: Context, mime: String, app: ComponentName) = prefs(context).edit().putString(kind(mime), app.flattenToString()).apply()
    fun forget(context: Context, mime: String) = prefs(context).edit().remove(kind(mime)).apply()

    /** Android's own "every file" kind says nothing about a file, so no app is remembered for it. */
    fun rememberable(mime: String) = mime != "application/octet-stream"

    /** Names a kind of file to Android without naming a file. */
    fun probe(context: Context, mime: String) = view(Uri.Builder().scheme("content").authority(LocalPayloadAccess.authority(context)).build(), mime)

    private fun rememberedComponent(context: Context, mime: String): ComponentName? =
        prefs(context).getString(kind(mime), null)?.let(ComponentName::unflattenFromString)

    /** Only resolve the remembered component when opening a file or labelling its menu. */
    fun remembered(context: Context, view: Intent): App? {
        val saved = rememberedComponent(context, view.type.orEmpty()) ?: return null
        val manager = context.packageManager
        return handlers(context, view, saved.packageName)
            .firstOrNull { it.activityInfo.packageName == saved.packageName && it.activityInfo.name == saved.className }
            ?.let { App(saved, it.loadLabel(manager).toString()) }
    }

    class Choices(val apps: List<App>, val remembered: ComponentName?)

    fun choices(context: Context, view: Intent): Choices {
        val manager = context.packageManager
        val apps = handlers(context, view).map {
            App(ComponentName(it.activityInfo.packageName, it.activityInfo.name), it.loadLabel(manager).toString())
        }.sortedBy { it.label.lowercase(Locale.ROOT) }.toList()
        return Choices(apps, rememberedComponent(context, view.type.orEmpty()))
    }

    private fun handlers(context: Context, view: Intent, packageName: String? = null) =
        context.packageManager.queryIntentActivities(Intent(view).setPackage(packageName), PackageManager.MATCH_DEFAULT_ONLY)
            .asSequence().filter { it.activityInfo.packageName != context.packageName && it.activityInfo.exported }

    fun view(uri: Uri, mime: String): Intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).apply {
        if (uri.scheme == "content") {
            clipData = ClipData.newRawUri("File", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /** [view] for exactly [app]. */
    fun of(view: Intent, app: ComponentName): Intent = Intent(view).setComponent(app)

    /** Whether some app here (or exactly [app]) opens [view]. A web page viewer does not count for a file type it did not name. */
    fun opens(context: Context, view: Intent, app: ComponentName? = null) =
        handlers(context, view, app?.packageName).any {
            app == null || it.activityInfo.packageName == app.packageName && it.activityInfo.name == app.className
        }
}

/** One file action at a time for a list of files. A row only says which file and what to do with it. */
internal class FileActions(val remote: Boolean, /** False while the list is being read again. */ val enabled: Boolean, val run: (ListedFile, FileUse) -> Unit)

/** Null where a list has no way to use its files. */
internal val LocalFileActions = staticCompositionLocalOf<FileActions?> { null }

internal const val FILE_ACTIONS_TAG = "chunks.file_actions"

/** The same menu on every file, wherever its list is. */
@Composable
internal fun FileActionsButton(file: ListedFile, modifier: Modifier = Modifier) {
    val actions = LocalFileActions.current ?: return
    var open by remember(file.path) { mutableStateOf(false) }
    val context = LocalContext.current
    val stream = streams(actions.remote, file.name)
    val always = key(context, file.name, open) {
        if (!open) null else produceState<FileApps.App?>(null) {
            value = withContext(Dispatchers.IO) { FileApps.remembered(context, FileApps.probe(context, LocalPayloadAccess.mimeOf(file.name))) }
        }.value
    }
    Box(modifier) {
        OutlinedButton(onClick = { open = true }, enabled = actions.enabled, contentPadding = PaddingValues(0.dp),
            modifier = Modifier.size(48.dp).testTag("$FILE_ACTIONS_TAG.${file.index}").semantics { contentDescription = tr("file_actions.actions_for",
                "Actions for {fileName}",
                file.name) }) {
            Text("⋮", style = MaterialTheme.typography.titleLarge)
        }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            if (file.unfinished) Text(tr("file_actions.not_finished_yet_so_it_cant_be", "Not finished yet, so it can't be opened."), Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
            for (use in FileUse.entries) {
                if (!actions.remote && (use == FileUse.DOWNLOAD || use == FileUse.LINK)) continue
                val app = always?.takeIf { use == FileUse.OPEN }
                DropdownMenuItem({ Text(use.label(stream, app?.label)) }, leadingIcon = app?.let { { AppMark(it.component, 28.dp) } }, onClick = { open = false; actions.run(file, use) },
                    enabled = use == FileUse.PROPERTIES || !file.unfinished,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("$FILE_ACTIONS_TAG.${use.name}"))
            }
            if (actions.remote && !file.unfinished) Text(tr("file_actions.plays_from_where_it_is_nothing_is",
                "{stream, select, yes {Plays} other {Opens}} from where it is. Nothing is downloaded whole.",
                stream),
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp).widthIn(max = 240.dp), style = MaterialTheme.typography.bodySmall)
        }
    }
}

private class Pending(val file: ListedFile, val use: FileUse)

/** Gives the lists in [content] their file menu and shows what an action needs or found over them. */
@Composable
internal fun FileActionsHost(source: FileSource?, owner: Any, enabled: Boolean = true, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(source)
    var working by remember(owner) { mutableStateOf<Pending?>(null) }
    var task by remember(owner) { mutableStateOf<Job?>(null) }
    var notice by remember(owner) { mutableStateOf<Pair<Pending, String>?>(null) }
    var needsSetup by remember(owner) { mutableStateOf<Pair<Pending, String?>?>(null) }
    var choosing by remember(owner) { mutableStateOf<Pair<Pending, ReadyFile>?>(null) }
    var downloading by remember(owner) { mutableStateOf<RemoteHandoffFile?>(null) }
    var properties by remember(owner) { mutableStateOf<ListedFile?>(null) }
    DisposableEffect(owner) { onDispose { task?.cancel() } }

    val clipboard = rememberInformationClipboard(owner, sensitive = true) { true }

    fun launch(pending: Pending, action: suspend () -> Unit) {
        if (task?.isActive == true) return
        notice = null; needsSetup = null
        working = pending
        task = scope.launch {
            try { action() } catch (cancel: CancellationException) { throw cancel
            } catch (error: Exception) { notice = pending to tr("file_actions.could_not_be_read",
                "{place} could not be read: {error}",
                latest?.place, RemoteProtocolConnect.explain(error))
            } finally { working = null }
        }
    }

    /** Hands the file to another app: by its own address where that is safe, else through a temporary checked read. */
    suspend fun hand(pending: Pending, file: ReadyFile, app: ComponentName?, chooser: Boolean) {
        val direct = file.direct?.let { FileApps.view(it, file.mime) }
        suspend fun start(view: Intent) = try {
            context.startActivity(when {
                app != null -> FileApps.of(view, app)
                chooser -> Intent.createChooser(view, tr("common.open_with_2", "Open with")).addFlags(view.flags)
                else -> view
            })
            true
        } catch (_: Exception) { false }
        if (direct != null && withContext(Dispatchers.IO) { FileApps.opens(context, direct, app) } && start(direct)) return
        val grant = withContext(Dispatchers.IO) { file.grant() }
        val uri = grant?.let { LocalPayloadAccess.issue(context, it) }
        if (uri == null) { notice = pending to NOT_GRANTED; return }
        if (!start(FileApps.view(uri, file.mime))) {
            LocalPayloadAccess.revoke(context, uri)
            notice = pending to tr("file_actions.no_app_here_opens_you_can_still",
                "No app here opens {fileName}.{copy, select, yes { You can still download it.} other {}}",
                pending.file.name, file.copy != null)
        }
    }

    suspend fun use(pending: Pending, file: ReadyFile) {
        when (pending.use) {
            FileUse.OPEN -> hand(pending, file, withContext(Dispatchers.IO) { FileApps.remembered(context, FileApps.probe(context, file.mime)) }
                ?.component, chooser = false)
            FileUse.OPEN_WITH -> choosing = pending to file
            FileUse.DOWNLOAD -> if (file.copy != null) downloading = file.copy
                else notice = pending to tr("file_actions.this_file_cannot_be_copied_whole_because",
                    "This file cannot be copied whole, because some of it could not be checked.")
            FileUse.LINK -> file.link.let { link ->
                notice = pending to if (link == null) NO_LINK else {
                    if (!clipboard.copy(link)) tr("file_actions.the_link_could_not_be_copied", "The link could not be copied.")
                    else tr("file_actions.copied_whoever_has_this_link_can_read",
                        "Copied. Whoever has this link can read the file{direct, select, yes {, if they also have the account.} other " +
                        "{.}}",
                        file.direct == null)
                }
            }
            FileUse.SHARE -> {
                val grant = withContext(Dispatchers.IO) { file.grant() }
                val uri = grant?.let { LocalPayloadAccess.issue(context, it) }
                if (grant == null || uri == null) notice = pending to NOT_GRANTED
                else try { context.startActivity(LocalPayloadAccess.chooser(uri, grant.mime, share = true)) } catch (_: Exception) {
                    LocalPayloadAccess.revoke(context, uri)
                    notice = pending to tr("file_actions.no_app_here_accepts", "No app here accepts {fileName}.", pending.file.name)
                }
            }
            FileUse.PROPERTIES -> Unit
        }
    }

    fun begin(pending: Pending) {
        if (pending.use == FileUse.PROPERTIES) { properties = pending.file; return }
        launch(pending) {
            val from = latest ?: return@launch
            val read = from.read(pending.file)
            currentCoroutineContext().ensureActive()
            when (read) {
                is FileReading.Ready -> use(pending, read.file)
                is FileReading.Refused -> notice = pending to read.why
                is FileReading.Setup -> if (from.setup == null) notice = pending to (read.why ?: tr("file_actions.chunks_cannot_read_files_on_yet",
                    "Chunks cannot read files on {place} yet.",
                    from.place)) else needsSetup = pending to read.why
            }
        }
    }

    // The list keeps its place while [source] comes and goes with a refresh.
    CompositionLocalProvider(LocalFileActions provides source?.let { now -> remember(owner, now.remote, enabled) {
        FileActions(now.remote, enabled) { file, use -> begin(Pending(file, use)) } } }, content = content)
    if (source == null) return

    working?.let { WorkingDialog(it, source.place, streams(source.remote, it.file.name)) { task?.cancel(); working = null } }
    notice?.let { (pending, text) -> FileDialog(pending.file.name, { notice = null }) { Text(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$FILE_ACTIONS_TAG.notice")) } }
    needsSetup?.let { (pending, why) ->
        val stream = streams(source.remote, pending.file.name)
        val goOn = { if (needsSetup?.first === pending) { needsSetup = null; begin(pending) } }
        ReviewableAlertDialog(onDismissRequest = { needsSetup = null },
            title = { Text(when { why != null -> tr("common.file_access", "File access"); stream -> tr("file_actions.set_up_streaming", "Set up streaming"); else -> tr("file_actions.set_up_file_access",
                "Set up file access") }) },
            modifier = Modifier.testTag("$FILE_ACTIONS_TAG.setup"),
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(why ?: (tr("file_actions.to_stream_files_on_chunks_needs_to",
                    "To {stream, select, yes {stream} other {open}} files on {place}, Chunks needs to reach its downloads folder. You " +
                    "set this up once.",
                    stream, source.place)))
                Text(pending.file.name, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary, maxLines = 2,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                source.setup?.invoke(goOn)
            } },
            dismissButton = { TextButton(onClick = { needsSetup = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.not_now",
                "Not now")) } },
            // Setting it up goes on by itself. This is for a person who changed something elsewhere.
            confirmButton = { if (why != null) TextButton(onClick = goOn,
                modifier = Modifier.heightIn(min = 48.dp).testTag("$FILE_ACTIONS_TAG.again")) { Text(tr("common.try_again", "Try again")) } })
    }
    choosing?.let { (pending, file) ->
        AppChoice(pending.file, file.mime, streams(source.remote, pending.file.name), { choosing = null }, { choosing = null; launch(pending) { hand(pending, file, null, chooser = true) } }) { app ->
            choosing = null
            launch(pending) { hand(pending, file, app, chooser = false) }
        }
    }
    downloading?.let { RemoteFileDownloadDialog(it, source.place) { downloading = null } }
    properties?.let { FileProperties(it, source) { properties = null } }
}

private val NOT_GRANTED: String get() = tr("file_actions.not_opened_this_clients_transfers_must_be",
    "Not opened. This client's transfers must be unlocked without protection, the file must still be where it was found, and other " +
    "apps can read at most four files at a time.")
private val NO_LINK: String get() = tr("file_actions.this_file_has_no_web_link_that",
    "This file has no web link that is safe to copy. A link is offered for a client whose file access is a web address without an " +
    "access key.")

@Composable
private fun FileDialog(title: String, close: () -> Unit, content: @Composable () -> Unit) =
    ReviewableAlertDialog(onDismissRequest = close, title = { Text(title) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() } },
        confirmButton = { TextButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.close", "Close")) } })

/** Not shown for a moment, so a file on this device opens without a flash of it. */
@Composable
private fun WorkingDialog(pending: Pending, place: String, stream: Boolean, cancel: () -> Unit) {
    val slow by produceState(false, pending) { delay(400); value = true }
    if (slow) ReviewableAlertDialog(onDismissRequest = cancel, title = { Text(pending.use.doing(stream) + "…") },
        text = { Text(tr("file_actions.finding_on_and_checking_it_against_the",
            "Finding {fileName} on {place} and checking it against the torrent.",
            pending.file.name, place), Modifier.semantics { liveRegion = LiveRegionMode.Polite }) },
        confirmButton = { TextButton(onClick = cancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) } })
}

@Composable
private fun AppChoice(file: ListedFile, mime: String, stream: Boolean, close: () -> Unit, more: () -> Unit, choose: (ComponentName) -> Unit) {
    val context = LocalContext.current
    val view = remember(mime) { FileApps.probe(context, mime) }
    var always by remember { mutableStateOf(false) }
    var forgotten by remember(context, mime) { mutableStateOf(false) }
    val choices = key(context, view) {
        produceState<FileApps.Choices?>(null) {
            value = withContext(Dispatchers.IO) { FileApps.choices(context, view) }
        }.value
    }
    val kind = FileApps.kindLabel(file.name, mime)
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    FileDialog(if (stream) tr("file_actions.stream_with_2", "Stream with") else tr("common.open_with_2", "Open with"), close) {
        Text(file.name, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary, maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        val shown = choices?.apps
        if (shown == null) Text(tr("file_actions.looking_for_apps", "Looking for apps…"))
        else if (shown.isEmpty()) Text(tr("file_actions.no_app_here_says_it_opens_this", "No app here says it opens this kind of file."))
        else {
            shown.firstOrNull { !forgotten && it.component == choices?.remembered }?.let { app ->
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppMark(app.component, 28.dp)
                    Text(tr("file_actions.always_gets", "{appLabel} always gets {kind}.", app.label, kind), style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = { FileApps.forget(context, mime); forgotten = true }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("file_actions.stop_always_using",
                    "Stop always using {appLabel}",
                    app.label)) }
            }
            if (FileApps.rememberable(mime)) FilterChip(always, { always = !always }, { Text(tr("file_actions.always_use_it_for",
                "Always use it for {kind}",
                kind)) }, modifier = Modifier.testTag("$FILE_ACTIONS_TAG.always"))
            shown.forEach { app ->
                OutlinedButton(onClick = {
                    if (always) FileApps.remember(context, mime, app.component)
                    choose(app.component)
                }, modifier = button, contentPadding = CompactButtonPadding) {
                    Row(Modifier.weight(1f), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        AppMark(app.component)
                        Text(app.label, Modifier.weight(1f))
                    }
                }
            }
        }
        OutlinedButton(onClick = more, modifier = button) { Text(tr("file_actions.androids_own_list", "Android's own list")) }
        Text(tr("file_actions.the_app_gets_only_this_file_only",
            "The app gets only this file, only to read. It decides what it can play or show."), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun FileProperties(file: ListedFile, source: FileSource, close: () -> Unit) {
    val context = LocalContext.current
    FileDialog(file.name, close) {
        val folder = file.path.substringBeforeLast('/', "")
        if (folder.isNotEmpty()) Text(tr("file_actions.folder_in_the_transfer", "Folder in the transfer: {folder}", folder))
        Text(tr("file_actions.size_bytes", "Size: {fileCount} ({fileCount2} bytes)", Units.bytes(file.size), file.size))
        Text(tr("file_actions.state", "State: {detail}", when {
            file.done == null -> tr("file_actions.this_list_does_not_say_whether_it", "this list does not say whether it is finished")
            file.unfinished -> tr("file_actions.of_downloaded",
                "{done} of {fileCount} downloaded",
                Units.bytes(file.done), Units.bytes(file.size))
            else -> tr("file_actions.finished", "finished")
        }))
        Text(tr("file_actions.on", "On: {place}", source.place))
        Text(tr("file_actions.type", "Type: {fileName}", LocalPayloadAccess.mimeOf(file.name)))
        var stopped by remember { mutableStateOf(false) }
        TextButton(onClick = { LocalPayloadAccess.revokeAll(context); stopped = true }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.stop_access_for_other_apps",
            "Stop access for other apps")) }
        if (stopped) Text(tr("common.other_apps_can_no_longer_read_files",
            "Other apps can no longer read files through Chunks. They keep what they already read."),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
    }
}

/** The files of one transfer on this device. */
internal fun localFileSource(context: Context, infoHash: String, engine: () -> LocalDetailsPort?,
                             expected: io.github.gamesbyian.chunks.model.UnifiedTransferObservation?) = FileSource(tr("common.this_device",
                                 "this device"), remote = false, read = { listed ->
    withContext(Dispatchers.IO) {
        val review = if (!LocalPayloadAccess.available(context)) return@withContext FileReading.Refused(tr("file_actions.files_of_protected_transfers_cannot_be_given",
            "Files of protected transfers cannot be given to other apps."))
            else engine()?.checksumReview(infoHash)?.takeIf { it.matchesOwner(expected) }
        val file = review?.files?.singleOrNull { it.index == listed.index && it.path == listed.path }
        if (review == null || file == null) FileReading.Refused(tr("file_actions.this_file_is_not_finished_or_it",
            "This file is not finished, or it changed. Refresh Details and try again."))
        else FileReading.Ready(ReadyFile(grant = {
            val worker = currentCoroutineContext()[Job]
            engine()?.prepareFileAccess(context, review, file) { worker?.isActive == false }
        }, route = tr("common.on_this_device", "On this device"), mime = LocalPayloadAccess.mimeOf(listed.name)))
    }
})

/** The files of one transfer on a remote client, through that client's saved file access. */
internal fun remoteFileSource(
    context: Context, clientId: String, clientLabel: String, hash: String, client: TorrentClient, privacyScope: String?,
    metainfo: suspend (String) -> ByteArray? = { client.metainfo(it) }, registered: TorrentIdentity? = null,
    transfer: suspend (String) -> ClientTorrent? = { client.torrent(it) },
    treeFactory: (Context, String) -> MappedTree = ::mappedTree, setup: (@Composable (ready: () -> Unit) -> Unit)? = null
): FileSource {
    val app = context.applicationContext
    val store = RemotePathRuleStore(app)
    fun rules() = (store.read(clientId) as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty()
    return FileSource(clientLabel, remote = true, setup = setup, read = { listed ->
        withContext(Dispatchers.IO) {
            if (!client.reportsMetainfo && client.kind != TorrentClientKind.RTORRENT) return@withContext FileReading.Refused(
                tr("file_actions.does_not_give_chunks_the_original_torrents",
                    "{clientLabel} does not give Chunks the original torrents, which files are checked with. Its files cannot be " +
                    "opened from here.",
                    clientLabel))
            if (rules().isEmpty()) return@withContext FileReading.Setup(null)
            val torrent = transfer(hash)?.takeIf { it.hash.equals(hash, ignoreCase = true) } ?: return@withContext FileReading.Refused(tr("common.no_longer_lists_this_transfer",
                "{clientLabel} no longer lists this transfer.",
                clientLabel))
            val directory = torrent.downloadDirectory
            val routes = directory?.let { rules().readRoutes(it) }.orEmpty()
            if (routes.isEmpty())
                return@withContext FileReading.Setup(tr("file_actions.this_transfer_is_in_a_folder_on",
                    "This transfer is in a folder on {clientLabel} that is not set up yet. Add that folder.",
                    clientLabel))
            val files = try { client.finishedFiles(hash) } catch (cancel: CancellationException) { throw cancel }
            val definition = metainfo(hash)
            var refusal: FileReading? = null
            for (rule in routes) {
                fun current() = rule in rules()
                if (!current()) continue
                val route = rule.treeUri
                if (isServerRoute(route) && !serverSignedIn(route)) KeptServerSignIns.resume(app, route)
                if (isServerRoute(route) && !serverSignedIn(route)) {
                    if (refusal == null) refusal = FileReading.Setup(tr("file_actions.sign_in_to_to_read_this_file",
                        "Sign in to {serverRouteLabel} to read this file.",
                        serverRouteLabel(route)))
                    continue
                }
                when (val check = RemotePathMapper.check(rule.remoteRoot, treeFactory(app, route), torrent,
                    definition, registered = registered, files = files, only = listed.index, current = ::current)) {
                    is MappingCheck.Verified -> if (current()) return@withContext ready(
                        app, rule, check.files.single(), listed, privacyScope, treeFactory, ::current)
                    is MappingCheck.Refused -> if (check.reason == MappingCheck.Reason.SIGN_IN) {
                        KeptServerSignIns.refused(app, route)
                        if (refusal == null) refusal = FileReading.Setup(tr("file_actions.refused_the_sign_in_enter_its_password",
                            "{serverRouteLabel} refused the sign-in. Enter its password again.",
                            serverRouteLabel(route)))
                    } else if (refusal == null) refusal = FileReading.Refused(RemotePathMapper.explain(check))
                }
            }
            refusal ?: FileReading.Setup(tr("file_actions.file_access_changed_check_the_saved_routes",
                "File access changed. Check the saved routes."))
        }
    })
}

private fun ready(app: Context, rule: RemotePathRule, found: MappingCheck.Found, listed: ListedFile, privacyScope: String?,
                  treeFactory: (Context, String) -> MappedTree, mapped: () -> Boolean): FileReading {
    val size = found.node.size
    val bytes = found.checkedBytes
    if (size == null || size != listed.size) return FileReading.Refused(tr("file_actions.the_file_changed_since_this_list_was",
        "The file changed since this list was read. Refresh the files and try again."))
    val copy = if (bytes == null || privacyScope == null) null else RemoteHandoffFile(found.path, size, found.payloadSha256, privacyScope,
        // The saved folder is the authority. Removing it ends every open reader.
        mapped, found.unproven) { live -> bytes(treeFactory(app, rule.treeUri), live) }
    val server = isServerRoute(rule.treeUri)
    val web = WebFolderReadRoutes.isWebFolder(rule.treeUri)
    return FileReading.Ready(ReadyFile(
        grant = { copy?.let { LocalPayloadAccess.prepareRemote(app, it.name, it.size, it.privacyScope, it.authorized, it.bytes) } },
        // Files of protected transfers never leave Chunks, by any way.
        direct = if (privacyScope == null || !LocalPayloadAccess.unprotected(app, privacyScope)) null
            else if (web) WebFolderReadRoutes.direct(rule.treeUri, found.node) else if (!server) Uri.parse(found.node.uri) else null,
        link = if (web) WebFolderReadRoutes.link(rule.treeUri, found.node) else null,
        copy = copy, route = if (server) serverRouteKind(rule.treeUri) else tr("common.folder_on_this_device", "Folder on this device"),
        mime = LocalPayloadAccess.mimeOf(listed.name)))
}

/** [remoteFileSource] with this client's file access in reach. */
@Composable
internal fun RemoteFileActions(clientId: String, clientLabel: String, hash: String, client: TorrentClient, current: Boolean, owner: DetailCopyOwner?,
                               metainfo: suspend (String) -> ByteArray? = { client.metainfo(it) }, registered: TorrentIdentity? = null,
                               transfer: suspend (String) -> ClientTorrent? = { client.torrent(it) },
                               treeFactory: (Context, String) -> MappedTree = ::mappedTree, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val access = remember(clientId) { FileAccessState() }
    val store = remember(context) { RemotePathRuleStore(context) }
    val picker = androidx.compose.runtime.key(hash, clientId) { rememberRemotePathFolderPicker() }
    // A refresh briefly has no owner. Whether other apps may read is asked again each time a file is handed over.
    var scope by remember(clientId, hash) { mutableStateOf(owner?.privacyScope) }
    if (owner?.privacyScope != null) androidx.compose.runtime.SideEffect { scope = owner.privacyScope }
    val place = shortClientName(clientLabel)
    val latestOwner by androidx.compose.runtime.rememberUpdatedState(owner)
    val source = if (scope == null) null
        else remember(clientId, place, hash, client, scope) {
            remoteFileSource(context, clientId, place, hash, client, scope, metainfo, registered, transfer, treeFactory) { ready ->
                FileAccessRules(access, clientId, store)
                FileAccessEditor(clientId, place, true, access, store, treeFactory, System::currentTimeMillis, picker, tr("common.this_transfer",
                    "this transfer"),
                    suggestRoot = { withContext(Dispatchers.IO) { downloadsRoot(client, hash, transfer) } },
                    proofs = { withContext(Dispatchers.IO) {
                        val row = transfer(hash)
                        if (row == null) FileProofs.None(tr("file_actions.no_longer_lists_this_transfer",
                            "{place} no longer lists this transfer.",
                            place))
                        else FileProofs.Some(FileProof(row, metainfo(hash),
                            try { client.finishedFiles(hash) } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }, registered))
                    } }, login = { savedLogin(context, clientId) }, begin = true, ready = { ready() }, lease = { latestOwner?.current() == true }) { _, _, _ -> }
                FileAccessStatus(access)
            }
        }
    FileActionsHost(source, clientId to hash, enabled = current && owner != null, content = content)
}
