package io.github.gamesbyian.chunks.engine;

import java.io.File;
import org.libtorrent4j.alerts.*;
import java.util.concurrent.atomic.AtomicReference;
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


/** Force each outgoing protocol against a rejecting and a compatible native receiver. */
public class NativePeerTransportsTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private final List<SessionManager> sessions = new ArrayList<>();

    private settings_pack.enc_level negotiated;

    private TorrentHandle add(byte[] metainfo, File root, LocalPeerTransports transports) {
        SettingsPack config = new SettingsPack().listenInterfaces("127.0.0.1:0");
        config.setEnableDht(false);
        config.setEnableLsd(false);
        config.setBoolean(settings_pack.bool_types.allow_multiple_connections_per_ip.swigValue(), true);
        config.setBoolean(settings_pack.bool_types.close_redundant_connections.swigValue(), false);
        config.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false);
        config.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false);
        if (negotiated == settings_pack.enc_level.pe_rc4) {
            transports = new LocalPeerTransports(transports.getAcceptTcp(), transports.getAcceptUtp(),
                transports.getDialTcp(), transports.getDialUtp(), LocalHandshake.REQUIRE);
        }
        transports.applyTo(config);
        if (negotiated == settings_pack.enc_level.pe_plaintext) {
            config.setInteger(settings_pack.int_types.in_enc_policy.swigValue(), settings_pack.enc_policy.pe_forced.swigValue());
            config.setInteger(settings_pack.int_types.out_enc_policy.swigValue(), settings_pack.enc_policy.pe_forced.swigValue());
            config.setInteger(settings_pack.int_types.allowed_enc_level.swigValue(), negotiated.swigValue());
        }
        SessionManager session = new SessionManager(false);
        sessions.add(session);
        session.start(new SessionParams(config));
        session.resume();
        if (negotiated != settings_pack.enc_level.pe_plaintext)
            assertEquals(transports, LocalPeerTransports.read(session.settings()));
        else assertThrows(IllegalArgumentException.class, () -> LocalPeerTransports.read(session.settings()));
        AddTorrentParams params = new AddTorrentParams();
        params.setTorrentInfo(TorrentInfo.bdecode(metainfo));
        params.setSavePath(root.getAbsolutePath());
        torrent_flags_t flags = new torrent_flags_t().or_(TorrentFlags.DISABLE_PEX);
        params.setFlags(flags);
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

    @Test public void tcpOnly() throws Exception { exercise(true); }
    @Test public void utpOnly() throws Exception { exercise(false); }

    @Test public void negotiatedStream() throws Exception {
        DesktopLibtorrent.INSTANCE.ensureLoaded();
        negotiated = settings_pack.enc_level.pe_rc4;
        exercise(true);
    }
    @Test public void negotiatedHeaderOnly() throws Exception {
        DesktopLibtorrent.INSTANCE.ensureLoaded();
        negotiated = settings_pack.enc_level.pe_plaintext;
        exercise(true);
    }

    private void exercise(boolean tcp) throws Exception {
        DesktopLibtorrent.INSTANCE.ensureLoaded();
        File source = temp.newFolder("source");
        File payload = new File(source, "fixture.bin");
        byte[] bytes = new byte[4 * 16384];
        new java.util.Random(123).nextBytes(bytes);
        Files.write(payload.toPath(), bytes);
        byte[] metainfo = new TorrentBuilder().path(payload).pieceSize(16384)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode();
        try {
            TorrentHandle reject = add(metainfo, source, new LocalPeerTransports(!tcp, tcp, true, true));
            AtomicReference<PeerBlockedAlert.Reason> blocked = new AtomicReference<>();
            sessions.get(0).addListener(new AlertListener() {
                public int[] types() { return null; }
                public void alert(Alert<?> event) {
                    if (event instanceof PeerBlockedAlert peer) blocked.set(peer.reason());
                }
            });
            File sink = temp.newFolder("sink");
            TorrentHandle receiver = add(metainfo, sink, new LocalPeerTransports(false, false, tcp, !tcp));
            await("rejecting seed ready", () -> reject.havePiece(3) && sessions.get(0).swig().listen_port() > 0);
            AtomicReference<Integer> utpConnectError = new AtomicReference<>();
            sessions.get(1).addListener(new AlertListener() {
                public int[] types() { return null; }
                public void alert(Alert<?> event) {
                    if (event instanceof PeerDisconnectedAlert peer && peer.operation() == Operation.CONNECT &&
                            peer.socketType() == org.libtorrent4j.swig.socket_type_t.utp.swigValue())
                        utpConnectError.set(peer.error().getValue());
                }
            });
            connect(receiver, 0);
            if (tcp) {
                await("rejected by transport policy", () -> blocked.get() != null);
                assertEquals(PeerBlockedAlert.Reason.TCP_DISABLED, blocked.get());
            } else {
                // utp_socket_manager drops the SYN before peer_blocked_alert can fire.
                await("outgoing uTP timed out", () -> utpConnectError.get() != null);
                assertTrue("ETIMEDOUT: " + utpConnectError.get(),
                    List.of(110, 60, 10060).contains(utpConnectError.get()));
            }
            assertEquals(0, read(receiver).totalDone());
            File other = temp.newFolder("allowed");
            Files.write(new File(other, "fixture.bin").toPath(), bytes);
            TorrentHandle allow = add(metainfo, other, new LocalPeerTransports(tcp, !tcp, true, true));
            await("compatible seed ready", () -> allow.havePiece(3) && sessions.get(2).swig().listen_port() > 0);
            receiver.setFlags(TorrentFlags.UPLOAD_MODE);
            connect(receiver, 2);
            LocalPeerSocket expected = tcp ? LocalPeerSocket.TCP : LocalPeerSocket.UTP;
            await("both endpoints report the selected protocol", () ->
                receiver.peerInfo().stream().anyMatch(peer -> LocalPeerSocket.observe(peer) == expected)
                && allow.peerInfo().stream().anyMatch(peer -> LocalPeerSocket.observe(peer) == expected));
            if (negotiated != null) {
                LocalPeerProtection expectedFlag = negotiated == settings_pack.enc_level.pe_rc4
                    ? LocalPeerProtection.STREAM : LocalPeerProtection.HEADER;
                await("both native endpoints report " + expectedFlag, () ->
                    receiver.peerInfo().stream().anyMatch(peer -> LocalPeerProtection.observe(peer) == expectedFlag)
                    && allow.peerInfo().stream().anyMatch(peer -> LocalPeerProtection.observe(peer) == expectedFlag));
            }
            receiver.unsetFlags(TorrentFlags.UPLOAD_MODE);
            await("all pieces", () -> read(receiver).isSeeding());
            assertArrayEquals(bytes, Files.readAllBytes(new File(sink, "fixture.bin").toPath()));
        } finally {
            for (SessionManager session : sessions) session.stop();
        }
    }
}
