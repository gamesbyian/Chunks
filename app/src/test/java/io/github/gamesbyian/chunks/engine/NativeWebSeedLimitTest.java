package io.github.gamesbyian.chunks.engine;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.io.File;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.libtorrent4j.*;
import org.libtorrent4j.swig.error_code;
import org.libtorrent4j.swig.settings_pack;
import static org.junit.Assert.*;

/** Observe real pending HTTP ranges on distinct servers, independent of settings readback. */
public class NativeWebSeedLimitTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void futureMirrorsRespectLimitAndEstablishedRequestsSurviveReduction() throws Exception {
        DesktopLibtorrent.INSTANCE.ensureLoaded();
        SessionManager session = new SessionManager(false);
        List<ServerSocket> servers = new ArrayList<>();
        List<Thread> listeners = new ArrayList<>();
        List<String> urls = new ArrayList<>();
        Set<Integer> seen = ConcurrentHashMap.newKeySet();
        CountDownLatch release = new CountDownLatch(1);
        LocalWebSeedLimit policy = LocalWebSeedLimit.INSTANCE;
        try {
            SettingsPack pack = new SettingsPack().listenInterfaces("127.0.0.1:0");
            pack.setEnableDht(false);
            pack.setEnableLsd(false);
            pack.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false);
            pack.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false);
            for (int i = 0; i < 4; i++) {
                ServerSocket http = new ServerSocket();
                servers.add(http);
                http.bind(new InetSocketAddress("127.0.0.1", 0));
                Thread listener = new Thread(() -> {
                    try (Socket client = http.accept()) {
                        client.setSoTimeout(5000);
                        BufferedReader headers = new BufferedReader(new InputStreamReader(
                            client.getInputStream(), StandardCharsets.US_ASCII));
                        String line;
                        while ((line = headers.readLine()) != null && !line.isEmpty()) {
                            if (line.matches("(?i)range: *bytes=.*")) seen.add(http.getLocalPort());
                        }
                        release.await(28, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (IOException closed) {
                        // The main thread closes any remaining listeners during teardown.
                        // A missing request fails the exact range and peer counts below.
                    }
                }, "held-web-seed-" + i);
                listeners.add(listener);
                listener.start();
                urls.add("http://127.0.0.1:" + http.getLocalPort() + "/test.bin");
            }
            session.start(new SessionParams(pack));
            session.resume();
            assertEquals(3, policy.read(session.settings()));
            assertThrows(IllegalArgumentException.class, () -> policy.applyTo(new SettingsPack(), 0));
            assertThrows(IllegalArgumentException.class, () -> policy.applyTo(new SettingsPack(), 21));
            SettingsPack initial = new SettingsPack();
            policy.applyTo(initial, 1);
            session.applySettings(initial);
            File file = temp.newFile("fixture.bin");
            Files.write(file.toPath(), new byte[4 * 1024 * 1024]);
            AddTorrentParams params = new AddTorrentParams();
            params.setTorrentInfo(TorrentInfo.bdecode(new TorrentBuilder().path(file).pieceSize(16384)
                .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()));
            params.setFlags(TorrentFlags.DISABLE_PEX);
            params.setUrlSeeds(urls);
            params.setSavePath(temp.newFolder("output").getAbsolutePath());
            error_code error = new error_code();
            TorrentHandle handle = new TorrentHandle(session.swig().add_torrent(params.swig(), error));
            assertEquals(0, error.value());
            int expected = 0;
            for (int limit : new int[]{1, 2, 4, 1}) {
                SettingsPack target = new SettingsPack();
                policy.applyTo(target, limit);
                session.applySettings(target);
                expected = Math.max(limit, expected);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (seen.size() < expected && System.nanoTime() < deadline) Thread.sleep(50);
                // Include another full scheduler tick before comparing both independent counts.
                Thread.sleep(1250);
                assertEquals(limit, policy.read(session.settings()));
                assertEquals(expected, seen.size());
                assertEquals(expected, handle.status().numPeers());
            }
        } finally {
            release.countDown();
            try {
                session.stop();
            } finally {
                for (ServerSocket server : servers) server.close();
                for (Thread listener : listeners) listener.join(6000);
            }
        }
    }
}
