package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.rpc.BiglyBtQueueMove
import io.github.gamesbyian.chunks.rpc.BiglyBtQueueRoster
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private val biglyQueueMoveLock = Mutex()

@Composable
internal fun BiglyBtQueueReviewDialog(account: BiglyAccount? = null, close: () -> Unit) {
    val application = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val open = remember { AtomicBoolean(true) }
    val generation = remember { UUID.randomUUID().toString() }
    val receipts = ProtocolOperationReceipts.owner
    var endpoint by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val credential = remember(account) { RemoteCredentialLock.capture() }
    fun currentAccount() = account == null || RemoteCredentialLock.current(credential)
    var client by remember(account) { mutableStateOf(account?.let { BiglyBtRpc(it.credentials) }) }
    var review by remember { mutableStateOf<BiglyBtRpc.QueueReview?>(null) }
    var selected by remember { mutableStateOf<BiglyBtQueueRoster.Row?>(null) }
    var comparison by remember(account) { mutableStateOf<QueueMoveComparison<BiglyBtQueueRoster>?>(null) }
    var planned by remember { mutableStateOf<BiglyBtQueueMove?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var page by remember { mutableIntStateOf(0) }
    var request by remember { mutableStateOf<Job?>(null) }
    val touch = Modifier.heightIn(min = 48.dp)

    fun clearReview() {
        review = null
        selected = null
        planned = null
        page = 0
    }

    fun dismiss() {
        open.set(false)
        request?.cancel()
        password = ""
        client = null
        clearReview()
        close()
    }

    fun run(operation: suspend () -> Unit) {
        if (!open.get() || !currentAccount() || request != null) return
        val pending = scope.launch(start = CoroutineStart.LAZY) {
            try { operation() } finally { request = null }
        }
        request = pending
        pending.start()
    }

    fun readQueue(target: BiglyBtRpc, reconcile: Boolean) = run {
        clearReview()
        notice = null
        try {
            val fresh = withTimeout(40_000L) { target.reviewQueue() }
            if (!open.get()) return@run
            if (reconcile) {
                val unresolved = receipts.checkable(target.queueScope)
                val report = unresolved.singleOrNull()?.let {
                    comparison?.describe(it.ticket, fresh.binding, fresh.instance, fresh.roster)
                }
                unresolved.forEach { record ->
                    receipts.reconcile(record.ticket, fresh.roster.rows.any {
                        it.hash.equals(record.ticket.key.hash, ignoreCase = true)
                    })
                }
                val cleared = receipts.checkable(target.queueScope).isEmpty()
                notice = queueRecoveryNotice(report, cleared)
                if (cleared) comparison = null
            }
            client = target
            review = fresh
        } catch (_: TimeoutCancellationException) {
            notice = "BiglyBT did not answer before the queue read timed out."
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            notice = "Could not confirm the complete BiglyBT queue. Check the address, account and supported version."
        }
    }

    fun apply(target: BiglyBtRpc, current: BiglyBtRpc.QueueReview, row: BiglyBtQueueRoster.Row,
        move: BiglyBtQueueMove) = run {
        clearReview()
        notice = null
        biglyQueueMoveLock.withLock {
            if (!open.get() || receipts.checkable(target.queueScope).isNotEmpty()) return@withLock
            val key = ProtocolOperationReceiptOwner.Key(target.queueScope, row.hash.lowercase(Locale.ROOT))
            val ticket = receipts.begin(key, generation, ProtocolOperationKind.QUEUE_ORDER)
            if (ticket == null) {
                notice = "A previous request is still being checked. Read the current queue before changing it."
                return@withLock
            }
            try {
                comparison = current.roster.move(row, move)?.let { expected ->
                    QueueMoveComparison(ticket, current.binding, current.instance, current.roster, expected,
                        current.roster.rank(current.roster.rows.indexOf(row) + 1), expected.rank(expected.rows.indexOf(row) + 1))
                }
                val outcome = withTimeout(60_000L) {
                    withContext(ClientOperationWriteBoundary {
                        check(open.get() && currentAccount() && lifecycle.currentState == Lifecycle.State.RESUMED)
                        check(receipts.possibleWrite(ticket))
                    }) { target.moveInQueue(current, row, move) }
                }
                receipts.complete(ticket, outcome)
                notice = when (outcome) {
                    is ClientOperationOutcome.Verified -> "New BiglyBT queue order confirmed."
                    is ClientOperationOutcome.Refused -> outcome.reason
                    is ClientOperationOutcome.Uncertain, is ClientOperationOutcome.Pending ->
                        "The queue move could not be confirmed. Check the current order before choosing another move."
                }
            } catch (_: TimeoutCancellationException) {
                notice = "BiglyBT did not confirm the result. Read the current order before choosing another move."
            } finally {
                receipts.cancel(ticket)
                if (receipts.checkable(target.queueScope).none { it.ticket === ticket }) comparison = null
            }
        }
    }

    DisposableEffect(lifecycle) {
        ProtocolOperationReceipts.install(application)
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) dismiss() }
        lifecycle.addObserver(observer)
        onDispose {
            open.set(false)
            lifecycle.removeObserver(observer)
        }
    }

    val target = client
    val current = review
    val roster = current?.roster
    val active = request != null
    val unresolved = target != null && receipts.checkable(target.queueScope).isNotEmpty()
    ReviewableAlertDialog(onDismissRequest = ::dismiss, title = { Text("Review BiglyBT queue") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (account != null) Text(account.saved?.label ?: account.label ?: "Connected BiglyBT account")
            if (target == null && account == null) {
                Text("BiglyBT 4.2.0.0 with XMWebUI 1.3.3. Sign in for this review.")
                OutlinedTextField(endpoint, { if (it.length <= 2048) endpoint = it }, label = { Text("HTTPS RPC address") },
                    enabled = !active, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                OutlinedTextField(username, { if (it.length <= 256) username = it }, label = { Text("WebUI username") },
                    enabled = !active, singleLine = true)
                SecurePasswordInput(password, { if (it.length <= 512) password = it }, label = "WebUI password",
                    enabled = !active)
            }
            if (active) Text("Checking the BiglyBT queue…", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            notice?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            if (unresolved) Text("An earlier queue request still needs a read-only check.",
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (target != null && current != null && roster != null && !active) {
                val row = selected
                val move = planned
                if (row == null) {
                    QueueBlockers(remember(current) { roster.rows.map { it.blockers(moving = true) } }, roster::positionLabel) { page = it }
                    QueueFinder(remember(current) { roster.rows.map { it.reportName() + " " + it.hash } },
                        "Find by name or hash", roster::positionLabel) { page = it }
                    val displayedPage = page
                    val first = displayedPage * 8
                    val displayed = roster.rows.drop(first).take(8)
                    val summary = buildList {
                        add("BiglyBT queue · ${roster.rows.size} jobs")
                        if (roster.allStoppedAndKnown) add("All jobs are stopped and have metadata.")
                        else if (roster.movable) add("Some jobs are running or waiting. A new order can change which ones BiglyBT runs.")
                        else if (roster.rows.isNotEmpty()) add("Queue changes require metadata and a known folder for all jobs.")
                        displayed.forEachIndexed { index, job ->
                            add("${roster.positionLabel(first + index + 1)} · ${job.reportName()}")
                            add("Reported WebUI hash · ${job.hash}")
                            if (!job.known) add(job.blockers(moving = true).joinToString(" · "))
                        }
                    }.joinToString("\n")
                    val clipboard = rememberInformationClipboard(current to displayedPage, sensitive = true) {
                        open.get() && review === current && selected == null && page == displayedPage && request == null
                    }
                    SelectableInformation(clipboard) { Text(summary) }
                    OutlinedButton(onClick = { clipboard.copy(summary) }, modifier = touch) { Text("Copy displayed queue") }
                    if (roster.movable && roster.rows.size > 1 && !unresolved) displayed.forEachIndexed { index, job ->
                        val position = first + index + 1
                        if (BiglyBtQueueMove.entries.any { roster.targetPosition(position, it) != null })
                            OutlinedButton(onClick = { selected = job }, modifier = touch) {
                                Text("Review move for position ${roster.positionLabel(position)}")
                            }
                    }
                    if (roster.rows.size > 8) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { page-- }, enabled = page > 0, modifier = touch) { Text("Previous queue jobs") }
                        OutlinedButton(onClick = { page++ }, enabled = first + displayed.size < roster.rows.size,
                            modifier = touch) { Text("Next queue jobs") }
                    }
                } else {
                    val position = roster.rows.indexOf(row) + 1
                    Text(row.reportName(), style = MaterialTheme.typography.titleSmall)
                    Text("Reported WebUI hash · ${row.hash}")
                    if (move == null) BiglyBtQueueMove.entries.forEach { choice ->
                        if (roster.targetPosition(position, choice) != null) {
                            OutlinedButton(onClick = { planned = choice }, modifier = touch) { Text(choice.label) }
                        }
                    } else {
                        val destination = roster.targetPosition(position, move)
                        if (destination != null) {
                            Text("Move this job from position ${roster.positionLabel(position)} to ${roster.positionLabel(destination)}. " +
                                "Other jobs keep their relative order." + if (roster.allStoppedAndKnown) "" else
                                " BiglyBT may then start or pause jobs by its own queue rules.")
                            OutlinedButton(onClick = { apply(target, current, row, move) }, modifier = touch,
                                enabled = !unresolved) { Text("Confirm BiglyBT queue move") }
                        }
                    }
                    OutlinedButton(onClick = { selected = null; planned = null }, modifier = touch) { Text("Cancel queue move") }
                }
            }
        }
    }, dismissButton = {
        OutlinedButton(onClick = ::dismiss, modifier = touch) { Text("Close BiglyBT queue") }
    }, confirmButton = {
        OutlinedButton(onClick = {
            if (target != null) readQueue(target, reconcile = unresolved)
            else {
                val credentials = RemoteCredentials(endpoint.trim(), username, password)
                password = ""
                val adapter = runCatching { BiglyBtRpc(credentials) }.getOrElse {
                    notice = "Enter a valid BiglyBT HTTPS RPC address."
                    return@OutlinedButton
                }
                readQueue(adapter, reconcile = false)
            }
        }, enabled = currentAccount() && !active && selected == null && (target != null ||
            (endpoint.isNotBlank() && username.isNotBlank() && password.isNotEmpty())), modifier = touch) {
            Text(if (unresolved) "Check current queue order" else "Read BiglyBT queue")
        }
    })
}
