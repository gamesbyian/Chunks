package io.github.gamesbyian.chunks.engine;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.Arrays;
import java.util.function.BooleanSupplier;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.libtorrent4j.*;
import org.libtorrent4j.swig.error_code;
import org.libtorrent4j.swig.settings_pack;
import org.libtorrent4j.swig.torrent_flags_t;

import static org.junit.Assert.*;
import static org.libtorrent4j.swig.settings_pack.int_types.*;

/** Isolated share-mode swarm. Demand peers have no other source of pieces. */
public class NativeShareModeTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private final List<SessionManager> sessions = new ArrayList<>();

    private TorrentHandle add(byte[] metainfo, File root, boolean share) {
        AddTorrentParams params = new AddTorrentParams();
        params.setTorrentInfo(TorrentInfo.bdecode(metainfo));
        params.setSavePath(root.getAbsolutePath());
        torrent_flags_t flags = new torrent_flags_t().or_(TorrentFlags.DISABLE_PEX);
        params.setFlags(share ? flags.or_(TorrentFlags.SHARE_MODE) : flags);
        return restore(params);
    }

    private TorrentHandle restore(AddTorrentParams params) {
        SettingsPack config = new SettingsPack().listenInterfaces("127.0.0.1:0");
        config.setEnableDht(false);
        config.setEnableLsd(false);
        config.setBoolean(settings_pack.bool_types.allow_multiple_connections_per_ip.swigValue(), true);
        config.setBoolean(settings_pack.bool_types.close_redundant_connections.swigValue(), false);
        config.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false);
        config.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false);
        config.setInteger(share_mode_target.swigValue(), 2);
        SessionManager session = new SessionManager(false);
        sessions.add(session);
        session.start(new SessionParams(config));
        session.resume();
        error_code error = new error_code();
        TorrentHandle handle = new TorrentHandle(session.swig().add_torrent(params.swig(), error));
        assertEquals(0, error.value());
        return handle;
    }

    private void connect(TorrentHandle handle, int session) {
        int port = sessions.get(session).swig().listen_port();
        assertTrue(port > 0);
        handle.swig().connect_peer(new TcpEndpoint("127.0.0.1", port).swig());
    }

    private static TorrentStatus read(TorrentHandle handle) {
        TorrentStatus status = handle.status(TorrentHandle.QUERY_NAME);
        assertFalse(status.errorCode().getMessage(), status.errorCode().isError());
        return status;
    }

    private static void await(String stage, BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + 20_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) fail(stage);
            Thread.sleep(50);
        }
    }

    private static void verifyPiece(TorrentHandle receiver, File directory, int index, byte[] source)
            throws Exception {
        assertTrue(receiver.havePiece(index));
        byte[] actual = new byte[16384];
        try (RandomAccessFile data = new RandomAccessFile(new File(directory, "fixture.bin"), "r")) {
            data.seek(index * 16384L);
            data.readFully(actual);
        }
        assertArrayEquals(Arrays.copyOfRange(source, index * 16384, (index + 1) * 16384), actual);
    }

    private static AddTorrentParams capture(SessionManager session, TorrentHandle handle) throws Exception {
        var saved = new java.util.concurrent.CompletableFuture<byte[]>();
        AlertListener listener = new AlertListener() {
            public int[] types() { return null; }
            public void alert(org.libtorrent4j.alerts.Alert<?> event) {
                if (event instanceof org.libtorrent4j.alerts.SaveResumeDataAlert data)
                    saved.complete(AddTorrentParams.writeResumeDataBuf(data.params()));
            }
        };
        session.addListener(listener);
        try {
            handle.saveResumeData(TorrentHandle.SAVE_INFO_DICT.or_(TorrentHandle.FLUSH_DISK_CACHE));
            byte[] bytes = saved.get(10, java.util.concurrent.TimeUnit.SECONDS);
            error_code error = new error_code();
            var restored = new AddTorrentParams(org.libtorrent4j.swig.libtorrent.read_resume_data_ex(
                Vectors.bytes2byte_vector(bytes), error));
            assertEquals(0, error.value());
            return restored;
        } finally { session.removeListener(listener); }
    }

    @Test public void pausedRestartNeedsAnIndependentPrioritySnapshot() throws Exception {
        DesktopLibtorrent.INSTANCE.ensureLoaded();
        File source = temp.newFolder("source");
        File payload = new File(source, "fixture.bin");
        byte[] bytes = new byte[16 * 16384];
        new java.util.Random(123).nextBytes(bytes);
        Files.write(payload.toPath(), bytes);
        byte[] metainfo = new TorrentBuilder().path(payload).pieceSize(16384)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode();
        try {
            TorrentHandle relay = add(metainfo, temp.newFolder("relay"), false);
            await("incomplete", () -> read(relay).totalWanted() == bytes.length);
            relay.pause();
            await("paused", () -> read(relay).flags().and_(TorrentFlags.PAUSED).non_zero());
            relay.filePriority(0, Priority.LOW);
            await("custom", () -> relay.filePriority(0) == Priority.LOW);
            assertNull(LocalCompletionEvidence.INSTANCE.hold(read(relay)));
            var before = capture(sessions.get(0), relay);
            assertTrue(LocalSavedSelection.INSTANCE.describe(before, relay).contains("All match"));
            relay.setFlags(TorrentFlags.SHARE_MODE);
            await("entered", () -> read(relay).flags().and_(TorrentFlags.SHARE_MODE).non_zero() &&
                relay.filePriority(0) == Priority.IGNORE);
            assertNotNull(LocalCompletionEvidence.INSTANCE.hold(read(relay)));
            var share = capture(sessions.get(0), relay);
            String entry = LocalSavedSelection.INSTANCE.describe(before, relay);
            assertTrue(entry.contains("live only"));
            assertTrue(entry.contains("#0 · 1 → 0"));
            assertFalse(entry.contains(payload.getName()));
            assertTrue(LocalSavedSelection.INSTANCE.describe(share, relay).contains("saved and live"));
            assertArrayEquals(new Priority[]{Priority.LOW}, before.filePriorities());
            assertArrayEquals(new Priority[]{Priority.IGNORE}, share.filePriorities());
            assertTrue(share.getFlags().and_(TorrentFlags.SHARE_MODE).non_zero());
            assertTrue(share.getFlags().and_(TorrentFlags.PAUSED).non_zero());
            sessions.remove(0).stop();
            TorrentHandle restarted = restore(share);
            await("paused relay restored", () -> read(restarted).flags().and_(TorrentFlags.SHARE_MODE).non_zero()
                && read(restarted).flags().and_(TorrentFlags.PAUSED).non_zero());
            assertEquals(Priority.IGNORE, restarted.filePriority(0));
            assertNotNull(LocalCompletionEvidence.INSTANCE.hold(read(restarted)));
            restarted.unsetFlags(TorrentFlags.SHARE_MODE);
            await("off", () -> !read(restarted).flags().and_(TorrentFlags.SHARE_MODE).non_zero());
            assertEquals(Priority.IGNORE, restarted.filePriority(0));
            assertTrue(LocalSavedSelection.INSTANCE.describe(share, restarted).contains("saved only"));
            await("ignored selection stays incomplete in Local", () -> LocalCompletionEvidence.INSTANCE.hold(read(restarted)) != null);
            assertTrue(LocalSavedSelection.INSTANCE.describe(before, restarted).contains("Different priorities"));
            assertTrue(LocalSavedSelection.INSTANCE.describe(before, restarted).contains("Now skipped · 1"));
            restarted.filePriority(0, before.filePriorities()[0]);
            await("restored", () -> restarted.filePriority(0) == Priority.LOW &&
                read(restarted).totalWanted() == bytes.length);
            assertNull(LocalCompletionEvidence.INSTANCE.hold(read(restarted)));
            String exit = LocalSavedSelection.INSTANCE.describe(share, restarted);
            assertTrue(exit.contains("cannot prove the original"));
            assertTrue(exit.contains("#0 · 0 → 1"));
            var after = capture(sessions.get(0), restarted);
            assertArrayEquals(before.filePriorities(), after.filePriorities());
            assertFalse(after.getFlags().and_(TorrentFlags.SHARE_MODE).non_zero());
            assertTrue(after.getFlags().and_(TorrentFlags.PAUSED).non_zero());
            sessions.remove(0).stop();
            TorrentHandle normal = restore(after);
            await("restored normal selection", () -> normal.filePriority(0) == Priority.LOW &&
                read(normal).totalWanted() == bytes.length);
            assertTrue(read(normal).flags().and_(TorrentFlags.PAUSED).non_zero());
            assertFalse(read(normal).flags().and_(TorrentFlags.SHARE_MODE).non_zero());
            assertEquals(0L, read(normal).totalPayloadDownload());
            assertArrayEquals(bytes, Files.readAllBytes(payload.toPath()));
        } finally { for (SessionManager session : sessions) session.stop(); }
    }

    @Test public void demandAndRecovery() throws Exception {
        transferAndRecover(false);
    }

    @Test public void partialRelayRestartsBeforeExitAndStillRecoversTheServedPiece() throws Exception {
        transferAndRecover(true);
    }

    private void transferAndRecover(boolean restart) throws Exception {
        DesktopLibtorrent.INSTANCE.ensureLoaded();
        File source = temp.newFolder("source");
        File payload = new File(source, "fixture.bin");
        byte[] bytes = new byte[16 * 16384];
        new java.util.Random(123).nextBytes(bytes);
        Files.write(payload.toPath(), bytes);
        byte[] metainfo = new TorrentBuilder().path(payload).pieceSize(16384)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode();
        try {
            TorrentHandle sender = add(metainfo, source, false);
            File directory = temp.newFolder("relay");
            TorrentHandle relay = add(metainfo, directory, true);
            File a = temp.newFolder("first");
            File b = temp.newFolder("second");
            TorrentHandle first = add(metainfo, a, false);
            TorrentHandle second = add(metainfo, b, false);
            await("source and empty share registration", () -> sender.havePiece(15)
                && read(relay).isFinished() && sessions.get(0).swig().listen_port() > 0
                && sessions.get(1).swig().listen_port() > 0);
            assertTrue(read(relay).flags().and_(TorrentFlags.SHARE_MODE).non_zero());
            assertEquals(Priority.IGNORE, relay.filePriority(0));
            assertNotNull(LocalCompletionEvidence.INSTANCE.hold(read(relay)));
            assertNull(LocalCompletionEvidence.INSTANCE.hold(read(sender)));
            connect(relay, 0);
            await("source handshake", () -> read(relay).numSeeds() == 1);
            assertEquals(0, read(relay).numPieces());
            assertEquals(0L, read(relay).totalPayloadDownload());
            connect(first, 1);
            connect(second, 1);
            await("two independent consumers", () -> read(relay).numPeers() == 3
                && read(first).numPeers() == 1 && read(second).numPeers() == 1);
            // A further attachment causes a native share-mode opportunity
            // evaluation after the source and demand are both known.
            connect(add(metainfo, temp.newFolder("third"), false), 1);
            await("verified delivery through relay", () -> read(first).numPieces() > 0
                && read(second).numPieces() > 0 && read(relay).totalPayloadUpload() >= 32768);
            TorrentStatus observed = read(relay);
            assertTrue(observed.numPieces() > 0 && observed.numPieces() < 16);
            assertTrue(observed.totalPayloadDownload() >= 16384 && observed.totalPayloadDownload() < bytes.length);
            int piece = 0;
            while (piece < 16 && !(first.havePiece(piece) && second.havePiece(piece))) piece++;
            assertTrue(piece < 16 && relay.havePiece(piece));
            verifyPiece(first, a, piece, bytes);
            verifyPiece(second, b, piece, bytes);
            relay.pause();
            await("held before exit", () -> read(relay).flags().and_(TorrentFlags.PAUSED).non_zero());
            TorrentHandle exiting;
            int owner;
            if (restart) {
                var snapshot = capture(sessions.get(1), relay);
                sessions.remove(1).stop();
                assertTrue(snapshot.getFlags().and_(TorrentFlags.SHARE_MODE).non_zero());
                assertTrue(snapshot.getFlags().and_(TorrentFlags.PAUSED).non_zero());
                exiting = restore(snapshot);
                owner = sessions.size() - 1;
                int index = piece;
                await("partial relay after restart", () -> exiting.havePiece(index)
                    && read(exiting).flags().and_(TorrentFlags.PAUSED).non_zero());
                assertTrue(read(exiting).flags().and_(TorrentFlags.SHARE_MODE).non_zero());
            } else {
                exiting = relay;
                owner = 1;
            }
            exiting.unsetFlags(TorrentFlags.SHARE_MODE);
            await("exit", () -> !read(exiting).flags().and_(TorrentFlags.SHARE_MODE).non_zero());
            // Clearing SHARE_MODE alone does not recover the user's priorities.
            assertEquals(Priority.IGNORE, exiting.filePriority(0));
            exiting.filePriority(0, Priority.DEFAULT);
            await("wanted bytes restored", () -> exiting.filePriority(0) == Priority.DEFAULT
                && read(exiting).totalWanted() == bytes.length);
            assertTrue(read(exiting).flags().and_(TorrentFlags.PAUSED).non_zero());
            assertTrue(exiting.havePiece(piece));
            var saved = capture(sessions.get(owner), exiting);
            assertTrue(saved.getFlags().and_(TorrentFlags.PAUSED).non_zero());
            assertFalse(saved.getFlags().and_(TorrentFlags.SHARE_MODE).non_zero());
            sessions.remove(owner).stop();
            TorrentHandle normal = restore(saved);
            int transferred = piece;
            await("partial normal registration after restart", () -> normal.havePiece(transferred)
                && read(normal).totalWanted() == bytes.length);
            assertTrue(read(normal).flags().and_(TorrentFlags.PAUSED).non_zero());
            assertFalse(read(normal).flags().and_(TorrentFlags.SHARE_MODE).non_zero());
            verifyPiece(normal, directory, transferred, bytes);
            assertArrayEquals(bytes, Files.readAllBytes(payload.toPath()));
        } finally {
            for (SessionManager session : sessions) session.stop();
        }
    }
}
