package io.github.gamesbyian.chunks.engine;

import java.io.File;
import java.nio.file.Files;
import java.util.Set;
import java.util.HashSet;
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

    @Test public void realBootstrapQueriesCarryReadOnlyOnlyWhenChosen() throws Exception {
        DesktopLibtorrent.INSTANCE.ensureLoaded();
        java.net.InetAddress loopback = java.net.InetAddress.getByName("127.0.0.1");
        for (int mask = 0; mask < 4; mask++) {
            boolean readOnly = (mask & 1) != 0;
            boolean privacy = (mask & 2) != 0;
            SessionManager session = new SessionManager(false);
            try (java.net.DatagramSocket listener = new java.net.DatagramSocket(0, loopback)) {
                SettingsPack config = new SettingsPack().listenInterfaces("127.0.0.1:0");
                config.setEnableLsd(false);
                config.setBoolean(enable_natpmp.swigValue(), false);
                config.setBoolean(enable_upnp.swigValue(), false);
                // Replace the default bootstrap hosts. No response, peer or public DHT required.
                config.setDhtBootstrapNodes("127.0.0.1:" + listener.getLocalPort());
                config.setEnableDht(true);
                LocalAnnouncePolicy policy = new LocalAnnouncePolicy(false, false, true, false, readOnly, privacy);
                policy.applyTo(config);
                session.start(new SessionParams(config));
                listener.setSoTimeout(6000);
                byte[] data = new byte[2048];
                java.net.DatagramPacket packet = new java.net.DatagramPacket(data, data.length);
                listener.receive(packet);
                assertEquals(loopback, packet.getAddress());
                Entry message = Entry.bdecode(java.util.Arrays.copyOf(data, packet.getLength()));
                assertEquals("q", message.dictionary().get("y").string());
                assertEquals("get_peers", message.dictionary().get("q").string());
                assertEquals(readOnly, message.dictionary().containsKey("ro"));
                if (readOnly) assertEquals(1L, message.dictionary().get("ro").integer());
                assertEquals(policy, LocalAnnouncePolicy.Companion.read(session.settings()));

                // The next packet is an explicit synthetic lookup. Never send
                // the target to a public router or answer the native queries.
                Sha1Hash target = Sha1Hash.parseHex("1234567890123456789012345678901234567890");
                session.swig().dht_get_peers(target.swig());
                packet.setLength(data.length);
                listener.receive(packet);
                assertEquals(loopback, packet.getAddress());
                Entry lookup = Entry.bdecode(java.util.Arrays.copyOf(data, packet.getLength()));
                assertEquals("get_peers", lookup.dictionary().get("q").string());
                assertEquals(readOnly, lookup.dictionary().containsKey("ro"));
                byte[] sent = lookup.dictionary().get("a").dictionary().get("info_hash").bencode();
                assertEquals(23, sent.length); // "20:" plus the binary hash
                Sha1Hash actual = Sha1Hash.fromBytes(java.util.Arrays.copyOfRange(sent, 3, 23));
                assertEquals(!privacy, target.equals(actual));
                assertEquals(0x12 & 0xe0, sent[3] & 0xe0);

            } finally {
                session.stop();
            }
        }
    }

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
                LocalAnnouncePolicy defaults = new LocalAnnouncePolicy();
                assertEquals(defaults, LocalAnnouncePolicy.Companion.read(session.settings()));
                SettingsPack change = new SettingsPack();
                new LocalAnnouncePolicy(false, false, prefer, false, false, false).applyTo(change);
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
        LoopbackTracker[] servers = new LoopbackTracker[4];
        SessionManager session = new SessionManager(false);
        try {

            File payload = temp.newFile();
            Files.write(payload.toPath(), new byte[16384]);
            TorrentBuilder builder = new TorrentBuilder().path(payload).pieceSize(16384).flags(TorrentBuilder.V1_ONLY);
            for (int i = 0; i < 4; i++) {
                servers[i] = new LoopbackTracker();
                builder.addTracker(servers[i].getAnnounceUrl(), i / 2);
            }
            SettingsPack config = new SettingsPack().listenInterfaces("127.0.0.1:0");
            config.setEnableDht(false);
            config.setEnableLsd(false);
            config.setBoolean(enable_natpmp.swigValue(), false);
            config.setBoolean(enable_upnp.swigValue(), false);
            LocalAnnouncePolicy policy = new LocalAnnouncePolicy(tiers, trackers, !tiers, trackers, false, false);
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
            while (started(servers).size() < perTier * (tiers ? 2 : 1) && System.nanoTime() < until) Thread.sleep(25);
            Thread.sleep(250);
            Set<String> paths = started(servers);
            assertEquals(paths.toString(), perTier, paths.stream().filter(p -> p.equals("/0") || p.equals("/1")).count());
            assertEquals(paths.toString(), tiers ? perTier : 0, paths.stream().filter(p -> p.equals("/2") || p.equals("/3")).count());
        } finally {
            try { session.stop(); } finally { for (LoopbackTracker server : servers) if (server != null) server.close(); }
        }
    }

    private static Set<String> started(LoopbackTracker[] servers) {
        Set<String> paths = new HashSet<>();
        for (int i = 0; i < servers.length; i++) {
            if (servers[i].getStarts().get() > 0) paths.add("/" + i);
        }
        return paths;
    }
}
