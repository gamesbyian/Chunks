package io.github.gamesbyian.chunks.engine;

import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.libtorrent4j.*;
import org.libtorrent4j.swig.error_code;
import org.libtorrent4j.swig.torrent_flags_t;

import static org.junit.Assert.*;
import static org.libtorrent4j.swig.settings_pack.bool_types.*;

/** Observe actual first announces at four healthy endpoints across two tiers. */
public class NativeAnnouncePolicyTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void firstAnnouncesRespectBothChoices() throws Exception {
        DesktopLibtorrent.INSTANCE.ensureLoaded();
        for (int mask = 0; mask < 4; mask++) observe((mask & 1) != 0, (mask & 2) != 0);
    }

    @Test public void udpPreferenceAppliesWhenLoadingSameHostTiers() throws Exception {
        DesktopLibtorrent.INSTANCE.ensureLoaded();
        for (boolean prefer : new boolean[]{true, false}) {
            SessionManager session = new SessionManager(false);
            try {
                SettingsPack config = new SettingsPack().listenInterfaces("127.0.0.1:0");
                config.setEnableDht(false);
                config.setEnableLsd(false);
                config.setBoolean(enable_natpmp.swigValue(), false);
                config.setBoolean(enable_upnp.swigValue(), false);
                session.start(new SessionParams(config));
                LocalAnnouncePolicy defaults = new LocalAnnouncePolicy(false, false, true, false);
                assertEquals(defaults, LocalAnnouncePolicy.Companion.read(session.settings()));
                SettingsPack change = new SettingsPack();
                new LocalAnnouncePolicy(false, false, prefer, false).applyTo(change);
                session.applySettings(change);
                File payload = temp.newFile();
                Files.write(payload.toPath(), new byte[16384]);
                TorrentBuilder builder = new TorrentBuilder().path(payload).pieceSize(16384).flags(TorrentBuilder.V1_ONLY);
                AddTorrentParams params = new AddTorrentParams();
                params.setTorrentInfo(TorrentInfo.bdecode(builder.generate().entry().bencode()));
                params.setSavePath(temp.newFolder().getAbsolutePath());
                params.setFlags(new torrent_flags_t().or_(TorrentFlags.PAUSED));
                String https = "https://127.0.0.1:8443/announce";
                String udp = "udp://127.0.0.1:6969/announce";
                params.setTrackers(java.util.Arrays.asList(https, udp));
                params.setTrackerTiers(java.util.Arrays.asList(0, 1));
                error_code error = new error_code();
                TorrentHandle handle = new TorrentHandle(session.swig().add_torrent(params.swig(), error));
                assertEquals(0, error.value());
                assertEquals(prefer ? udp : https, handle.trackers().get(0).url());
                assertEquals(prefer ? https : udp, handle.trackers().get(1).url());
            } finally { session.stop(); }
        }
    }

    private void observe(boolean tiers, boolean trackers) throws Exception {
        HttpServer[] servers = new HttpServer[4];
        Set<String> paths = ConcurrentHashMap.newKeySet();
        SessionManager session = new SessionManager(false);
        try {

            File payload = temp.newFile();
            Files.write(payload.toPath(), new byte[16384]);
            TorrentBuilder builder = new TorrentBuilder().path(payload).pieceSize(16384).flags(TorrentBuilder.V1_ONLY);
            for (int i = 0; i < 4; i++) {
                HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                servers[i] = server;
                String key = "/" + i;
                server.createContext("/announce", exchange -> {
                    try {
                        if (exchange.getRequestURI().getRawQuery().contains("event=started")) paths.add(key);
                        byte[] response = "d8:intervali3600e5:peers0:e".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                        exchange.sendResponseHeaders(200, response.length);
                        exchange.getResponseBody().write(response);
                    } finally { exchange.close(); }
                });
                server.start();
                builder.addTracker("http://127.0.0.1:" + server.getAddress().getPort() + "/announce", i / 2);
            }
            SettingsPack config = new SettingsPack().listenInterfaces("127.0.0.1:0");
            config.setEnableDht(false);
            config.setEnableLsd(false);
            config.setBoolean(enable_natpmp.swigValue(), false);
            config.setBoolean(enable_upnp.swigValue(), false);
            LocalAnnouncePolicy policy = new LocalAnnouncePolicy(tiers, trackers, !tiers, trackers);
            policy.applyTo(config);
            session.start(new SessionParams(config));
            session.resume();
            assertEquals(policy, LocalAnnouncePolicy.Companion.read(session.settings()));
            File metadata = temp.newFile();
            Files.write(metadata.toPath(), builder.generate().entry().bencode());
            AddTorrentParams params = new AddTorrentParams(org.libtorrent4j.swig.libtorrent.load_torrent_file(metadata.getAbsolutePath()));
            assertEquals(4, params.getTrackers().size());
            params.setSavePath(temp.newFolder().getAbsolutePath());
            params.setFlags(new torrent_flags_t().or_(TorrentFlags.DISABLE_PEX));
            error_code error = new error_code();
            TorrentHandle handle = new TorrentHandle(session.swig().add_torrent(params.swig(), error));
            assertEquals(0, error.value());
            assertEquals(4, handle.trackers().size());
            int perTier = trackers ? 2 : 1;
            long until = System.nanoTime() + 8_000_000_000L;
            while (paths.size() < perTier * (tiers ? 2 : 1) && System.nanoTime() < until) Thread.sleep(25);
            Thread.sleep(250);
            assertEquals(paths.toString(), perTier, paths.stream().filter(p -> p.equals("/0") || p.equals("/1")).count());
            assertEquals(paths.toString(), tiers ? perTier : 0, paths.stream().filter(p -> p.equals("/2") || p.equals("/3")).count());
        } finally {
            try { session.stop(); } finally { for (HttpServer server : servers) if (server != null) server.stop(0); }
        }
    }
}
