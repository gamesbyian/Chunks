package io.github.gamesbyian.chunks.engine;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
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

/** Direct JNI witness. Loopback peers only, no trackers or Chunks scheduling. */
public class NativeQueueCapacityTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static SettingsPack limits(int downloads, int seeds, int total, int checking) {
        SettingsPack pack = new SettingsPack();
        pack.setInteger(active_downloads.swigValue(), downloads);
        pack.setInteger(active_seeds.swigValue(), seeds);
        pack.setInteger(active_limit.swigValue(), total);
        pack.setInteger(active_checking.swigValue(), checking);
        return pack;
    }

    private static void await(List<TorrentHandle> jobs, int downloads, int seeds, int total) throws Exception {
        long deadline = System.nanoTime() + 15_000_000_000L;
        String last = "";
        int stable = 0;
        do {
            int d = 0, s = 0, other = 0;
            StringBuilder report = new StringBuilder();
            for (TorrentHandle job : jobs) {
                TorrentStatus status = job.status(TorrentHandle.QUERY_NAME);
                assertFalse(status.errorCode().getMessage(), status.errorCode().isError());
                assertTrue(status.flags().and_(TorrentFlags.AUTO_MANAGED).non_zero());
                boolean held = status.flags().and_(TorrentFlags.PAUSED).non_zero();
                report.append(status.state()).append(held ? " waiting " : " running ");
                if (status.state() == TorrentStatus.State.DOWNLOADING) {
                    if (!held) d++;
                } else if (status.state() == TorrentStatus.State.SEEDING) {
                    if (!held) s++;
                } else other++;
            }
            last = report.toString();
            if (other == 0 && d + s == total && d <= downloads && s <= seeds) {
                if (++stable == 5) return;
            } else stable = 0;
            Thread.sleep(100);
        } while (System.nanoTime() < deadline);
        fail("No stable download/seed/total observation for " + downloads + "/" + seeds + "/" + total + ": " + last);
    }

    @Test public void onlyLaterAutomaticDownloadWaitsWithoutPausingTheFirst() throws Exception {
        DesktopLibtorrent.INSTANCE.ensureLoaded();
        File source = temp.newFolder("source");
        File empty = temp.newFolder("downloads");
        SettingsPack config = limits(1, 1, -1, 1).listenInterfaces("127.0.0.1:0");
        config.setEnableDht(false);
        config.setEnableLsd(false);
        config.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false);
        config.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false);
        config.setBoolean(settings_pack.bool_types.dont_count_slow_torrents.swigValue(), false);
        config.setInteger(auto_manage_interval.swigValue(), 2);
        SessionManager session = new SessionManager(false);
        session.start(new SessionParams(config));
        try {
            session.resume();
            assertFalse(session.isPaused());
            assertEquals(1, session.maxActiveDownloads());
            assertEquals(1, session.maxActiveSeeds());
            List<TorrentHandle> jobs = new ArrayList<>();
            for (int index = 0; index < 2; index++) {
                File file = new File(source, "task-" + index + ".bin");
                byte[] bytes = new byte[17000];
                Arrays.fill(bytes, (byte)(index + 1));
                Files.write(file.toPath(), bytes);
                byte[] torrent = new TorrentBuilder().path(file).pieceSize(16384)
                    .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode();
                AddTorrentParams params = new AddTorrentParams();
                params.setTorrentInfo(TorrentInfo.bdecode(torrent));
                params.setSavePath((index < 2 ? empty : source).getAbsolutePath());
                params.setFlags(new torrent_flags_t().or_(TorrentFlags.PAUSED).or_(TorrentFlags.AUTO_MANAGED));
                error_code error = new error_code();
                jobs.add(new TorrentHandle(session.swig().add_torrent(params.swig(), error)));
                assertEquals(0, error.value());
            }
            await(jobs, 1, 0, 1);
            TorrentHandle first = jobs.get(0);
            TorrentHandle target = jobs.get(1);
            assertTrue(first.queuePosition() >= 0 && first.queuePosition() < target.queuePosition());
            assertFalse(first.status(true).flags().and_(TorrentFlags.PAUSED).non_zero());
            assertTrue(target.status(true).flags().and_(TorrentFlags.PAUSED).non_zero());
            target.unsetFlags(TorrentFlags.AUTO_MANAGED);
            target.pause();
            Thread.sleep(2300);
            assertFalse(target.status(true).flags().and_(TorrentFlags.AUTO_MANAGED).non_zero());
            assertTrue(target.status(true).flags().and_(TorrentFlags.PAUSED).non_zero());

            // Enrol while paused. Do not resume, reorder, or touch the active job.
            target.setFlags(TorrentFlags.AUTO_MANAGED);
            long until = System.nanoTime() + 4_500_000_000L;
            do {
                assertTrue(target.status(true).flags().and_(TorrentFlags.AUTO_MANAGED).non_zero());
                assertTrue(target.status(true).flags().and_(TorrentFlags.PAUSED).non_zero());
                assertFalse(first.status(true).flags().and_(TorrentFlags.PAUSED).non_zero());
                assertTrue(first.queuePosition() < target.queuePosition());
                Thread.sleep(100);
            } while (System.nanoTime() < until);
            first.unsetFlags(TorrentFlags.AUTO_MANAGED);
            first.pause();
            await(jobs.subList(1, 2), 1, 0, 1);
            assertTrue(first.status(true).flags().and_(TorrentFlags.PAUSED).non_zero());
        } finally {
            session.stop();
        }
    }

    @Test public void independentLimitsAndCompletionAtAFullSeedQueue() throws Exception {
        DesktopLibtorrent.INSTANCE.ensureLoaded();
        File source = temp.newFolder("source");
        File empty = temp.newFolder("downloads");
        SettingsPack config = limits(1, 1, -1, 1).listenInterfaces("127.0.0.1:0");
        config.setEnableDht(false);
        config.setEnableLsd(false);
        config.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false);
        config.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false);
        config.setBoolean(settings_pack.bool_types.dont_count_slow_torrents.swigValue(), false);
        config.setInteger(auto_manage_interval.swigValue(), 2);
        SessionManager session = new SessionManager(false);
        session.start(new SessionParams(config));
        try {
            session.resume();
            assertFalse(session.isPaused());
            assertEquals(1, session.maxActiveDownloads());
            assertEquals(1, session.maxActiveSeeds());
            List<TorrentHandle> jobs = new ArrayList<>();
            for (int index = 0; index < 4; index++) {
                File file = new File(source, "task-" + index + ".bin");
                byte[] bytes = new byte[17000];
                Arrays.fill(bytes, (byte)(index + 1));
                Files.write(file.toPath(), bytes);
                byte[] torrent = new TorrentBuilder().path(file).pieceSize(16384)
                    .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode();
                AddTorrentParams params = new AddTorrentParams();
                params.setTorrentInfo(TorrentInfo.bdecode(torrent));
                params.setSavePath((index < 2 ? empty : source).getAbsolutePath());
                params.setFlags(new torrent_flags_t().or_(TorrentFlags.PAUSED).or_(TorrentFlags.AUTO_MANAGED));
                error_code error = new error_code();
                jobs.add(new TorrentHandle(session.swig().add_torrent(params.swig(), error)));
                assertEquals(0, error.value());
            }
            await(jobs, 1, 1, 2);
            // A manual Start does not consume an automatic slot. A returned
            // job could immediately refill it even at an observed full cap.
            TorrentHandle manual = jobs.get(0);
            manual.unsetFlags(TorrentFlags.AUTO_MANAGED);
            manual.resume();
            await(jobs.subList(1, 4), 1, 1, 2);
            TorrentStatus forced = manual.status(TorrentHandle.QUERY_NAME);
            assertFalse(forced.flags().and_(TorrentFlags.PAUSED).non_zero());
            assertFalse(forced.flags().and_(TorrentFlags.AUTO_MANAGED).non_zero());
            assertEquals(TorrentStatus.State.DOWNLOADING, forced.state());
            manual.setFlags(TorrentFlags.AUTO_MANAGED);
            await(jobs, 1, 1, 2);
            session.applySettings(limits(0, 1, -1, 1));
            await(jobs, 0, 1, 1);
            // A manual Stop must withdraw from admission even when already
            // waiting. Reopening capacity must leave that exact job held.
            manual.unsetFlags(TorrentFlags.AUTO_MANAGED);
            manual.pause();
            session.applySettings(limits(2, 1, -1, 1));
            await(jobs.subList(1, 4), 1, 1, 2);
            Thread.sleep(2300); // beyond the configured management interval
            TorrentStatus stopped = manual.status(TorrentHandle.QUERY_NAME);
            assertTrue(stopped.flags().and_(TorrentFlags.PAUSED).non_zero());
            assertFalse(stopped.flags().and_(TorrentFlags.AUTO_MANAGED).non_zero());
            manual.setFlags(TorrentFlags.AUTO_MANAGED);
            await(jobs, 2, 1, 3);
            session.applySettings(limits(1, 0, -1, 1));
            await(jobs, 1, 0, 1);
            session.applySettings(limits(2, 2, 0, 1));
            await(jobs, 2, 2, 0);
            session.applySettings(limits(2, 1, -1, 2));
            await(jobs, 2, 1, 3);
            assertEquals(2, session.settings().activeChecking());
            session.applySettings(limits(1, 2, -1, 1));
            await(jobs, 1, 2, 3);
            SettingsPack shared = limits(2, 2, 2, 1);
            new LocalQueuePolicy(true, 2048, 2048, 60, 2, 256).applyTo(shared);
            session.applySettings(shared);
            await(jobs, 0, 2, 2);
            SettingsPack reset = limits(2, 2, 2, 1);
            new LocalQueuePolicy(false, 2048, 2048, 60, 2, 256).applyTo(reset);
            session.applySettings(reset);
            await(jobs, 2, 0, 2);
            session.applySettings(limits(-1, -1, -1, -1));
            await(jobs, 2, 2, 4);
            assertEquals(-1, session.settings().activeChecking());
            session.applySettings(limits(2, 1, -1, 1));
            await(jobs, 2, 1, 3);

            SessionManager peer = new SessionManager(false);
            peer.start(new SessionParams(config));
            try {
                peer.resume();
                AddTorrentParams offer = new AddTorrentParams();
                offer.setTorrentInfo(jobs.get(0).torrentFile());
                offer.setSavePath(source.getAbsolutePath());
                offer.setFlags(new torrent_flags_t());
                error_code error = new error_code();
                TorrentHandle sender = new TorrentHandle(peer.swig().add_torrent(offer.swig(), error));
                assertEquals(0, error.value());
                long deadline = System.nanoTime() + 10_000_000_000L;
                while ((!sender.havePiece(1) || peer.swig().listen_port() == 0) && System.nanoTime() < deadline)
                    Thread.sleep(50);
                assertTrue(sender.havePiece(1));
                assertTrue(peer.swig().listen_port() > 0);
                TorrentHandle recipient = jobs.get(0);
                recipient.swig().connect_peer(new TcpEndpoint("127.0.0.1", peer.swig().listen_port()).swig());
                await(jobs, 1, 1, 2);
                assertTrue(recipient.havePiece(0));
                assertTrue(recipient.havePiece(1));
                assertEquals(TorrentStatus.State.SEEDING, recipient.status(TorrentHandle.QUERY_NAME).state());
                assertArrayEquals(Files.readAllBytes(new File(source, "task-0.bin").toPath()),
                    Files.readAllBytes(new File(empty, "task-0.bin").toPath()));
                session.applySettings(limits(2, 3, -1, 1));
                await(jobs, 1, 3, 4);
            } finally {
                peer.stop();
            }
        } finally {
            session.stop();
        }
    }
}
