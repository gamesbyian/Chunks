package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.BatchLocalCopy.Item
import io.github.gamesbyian.chunks.model.BatchLocalCopy.Result
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BatchLocalCopyTest {
    private fun status(hash: String) = LocalTransferStatus(infoHash = hash, name = "n",
        state = LocalTransferState.DOWNLOADING_METADATA, stopped = true, progressPpm = 0, wantedBytes = 0,
        doneBytes = 0, payloadDownloadedBytes = 0, payloadUploadedBytes = 0, peers = 0, savePath = "/p", error = null, nativeReviewToken = "registration")
    private fun item(n: Int) = Item("%040x".format(n), "T$n")

    @Test fun addsInOrderAndClassifiesDuplicatesAndRefusals() = runBlocking {
        val added = mutableListOf<String>()
        val report = BatchLocalCopy.run((1..4).map(::item),
            magnetFor = { if (it.name == "T3") null else "magnet:?xt=urn:btih:${it.infoHash}" },
            addMetadataOnly = { m -> added += m
                when {
                    m.endsWith(item(2).infoHash) -> LocalAddResult.Refused("already here, in any language", alreadyHere = true)
                    m.endsWith(item(4).infoHash) -> LocalAddResult.Refused("Choose an existing folder for this download")
                    else -> LocalAddResult.FetchingMetadata(status(m.takeLast(40)))
                }
            })
        assertEquals(listOf(Result.ADDED, Result.ALREADY_ON_LOCAL, Result.NO_MAGNET, Result.REFUSED),
            report.results.map { it.second })
        assertEquals(3, added.size)
        assertTrue(report.summary().startsWith("1 added to the local device, 1 already there"))
    }

    @Test fun moveJournalAndPortableAliasRequireIndependentLocalJobReadback() {
        for (result in Result.entries) {
            for (seen in listOf(TransferMove.Observation.Present,
                TransferMove.Observation.Absent, TransferMove.Observation.Unknown)) {
                val accepted = result == Result.ADDED || result == Result.ALREADY_ON_LOCAL
                assertEquals("Move target must be present for $result / $seen",
                    accepted && seen == TransferMove.Observation.Present,
                    BatchLocalCopy.observedDestinationForMove(result, seen))
            }
        }
    }

    @Test fun wrongTopicNeverDispatchesAndWrongReceiptStopsTheBatch() = runBlocking {
        val items = (1..3).map(::item)
        for (unexpected in listOf(status(item(3).infoHash), status(item(2).infoHash).copy(nativeReviewToken = ""),
                status(item(2).infoHash).copy(verifiedV2Identity = TorrentIdentity(null, item(2).infoHash + "a".repeat(24))))) {
            val calls = mutableListOf<String>()
            val report = BatchLocalCopy.run(items,
                magnetFor = { "magnet:?xt=urn:btih:" + if (it == items.first()) item(3).infoHash else it.infoHash },
                addMetadataOnly = { calls += it; LocalAddResult.FetchingMetadata(unexpected) })
            assertEquals(listOf("magnet:?xt=urn:btih:" + item(2).infoHash), calls)
            assertEquals(listOf(Result.NO_MAGNET, Result.UNCONFIRMED, Result.NOT_RUN), report.results.map { it.second })
        }
    }

    @Test fun stopsAtFirstUnknownOutcome() = runBlocking {
        var calls = 0
        val report = BatchLocalCopy.run((1..3).map(::item), { "magnet:?xt=urn:btih:${it.infoHash}" },
            { calls++; if (calls == 1) error("JNI threw") else LocalAddResult.FetchingMetadata(status(it.takeLast(40))) })
        assertEquals(1, calls)
        assertEquals(listOf(Result.UNCONFIRMED, Result.NOT_RUN, Result.NOT_RUN), report.results.map { it.second })
    }

    @Test fun validatesSelection() {
        assertNotNull(BatchLocalCopy.validate(emptyList()))
        assertNotNull(BatchLocalCopy.validate(listOf(item(1), item(1).copy(infoHash = item(1).infoHash.uppercase()))))
        assertNull(BatchLocalCopy.validate(listOf(item(1), item(2))))
    }
}
