import java.nio.file.*;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.libtorrent4j.alerts.*;
import org.libtorrent4j.*;
import org.libtorrent4j.swig.error_code;
import org.libtorrent4j.swig.settings_pack.bool_types;
import org.libtorrent4j.swig.torrent_flags_t;

public final class CertificateTorrent {
    private static SessionManager session() {
        SettingsPack config = new SettingsPack().listenInterfaces("127.0.0.1:0s");
        config.setEnableDht(false);
        config.setEnableLsd(false);
        for (var key : new bool_types[]{bool_types.enable_natpmp, bool_types.enable_upnp,
                                       bool_types.enable_incoming_utp, bool_types.enable_outgoing_utp})
            config.setBoolean(key.swigValue(), false);
        SessionManager result = new SessionManager(false);
        result.start(new SessionParams(config));
        result.resume();
        return result;
    }

    private static TorrentHandle add(SessionManager manager, byte[] torrent, String path) throws Exception {
        return add(manager, torrent, path, path);
    }

    private static TorrentHandle add(SessionManager manager, byte[] torrent, String path, String peer) throws Exception {
        AddTorrentParams params = new AddTorrentParams();
        params.setTorrentInfo(TorrentInfo.bdecode(torrent));
        params.setSavePath(Path.of(path).toAbsolutePath().toString());
        params.setFlags(new torrent_flags_t().or_(TorrentFlags.PAUSED));
        error_code error = new error_code();
        TorrentHandle job = new TorrentHandle(manager.swig().add_torrent(params.swig(), error));
        if (error.value() != 0) throw new IllegalStateException(error.message());
        job.setSslCertificate(peer + ".crt", peer + ".key", "params.pem");
        job.resume();
        return job;
    }

    private static final class Rejection implements AlertListener {
        final CountDownLatch rejected = new CountDownLatch(1);
        public int[] types() { return null; }
        public void alert(Alert<?> alert) {
            if (alert instanceof PeerErrorAlert closed) {
                if (closed.error().getMessage().contains("certificate verify failed")) rejected.countDown();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        Path original = Files.createDirectory(Path.of("source")).resolve("fixture.bin");
        byte[] bytes = new byte[17000];
        Arrays.fill(bytes, (byte) 0x35);
        Files.write(original, bytes);
        Entry root = new TorrentBuilder().path(original.toAbsolutePath().toFile()).pieceSize(16384)
                .flags(TorrentBuilder.V1_ONLY).generate().entry();
        root.dictionary().get("info").dictionary().put("ssl-cert", new Entry(Files.readString(Path.of("ca.crt"))));
        byte[] torrent = root.bencode();
        if (!Entry.bdecode(torrent).dictionary().get("info").dictionary().containsKey("ssl-cert"))
            throw new AssertionError("Missing root certificate");
        SessionManager source = session();
        try {
            TorrentHandle sender = add(source, torrent, "source");
            long limit = System.nanoTime() + 10_000_000_000L;
            while ((!sender.havePiece(1) || source.swig().ssl_listen_port() == 0) && System.nanoTime() < limit)
                Thread.sleep(50);
            int port = source.swig().ssl_listen_port();
            if (!sender.havePiece(1) || port <= 0) throw new AssertionError("No sending peer " +
                    sender.status(TorrentHandle.QUERY_NAME).errorCode().getMessage());
            if (args.length == 1) {
                Files.write(Path.of("fixture.info"), root.dictionary().get("info").bencode());
                Process independent = new ProcessBuilder("python3", "-I", args[0], Integer.toString(port))
                        .inheritIO().start();
                try {
                    Path ready = Path.of("ready.port");
                    limit = System.nanoTime() + 15_000_000_000L;
                    while (!Files.exists(ready) && independent.isAlive() && System.nanoTime() < limit)
                        Thread.sleep(50);
                    int independentPort = Integer.parseInt(Files.readString(ready));
                    Path received = Files.createDirectory(Path.of("reverse")).resolve("fixture.bin");
                    SessionManager downloader = session();
                    try {
                        TorrentHandle job = add(downloader, torrent, "reverse", "recipient");
                        job.swig().connect_peer(new TcpEndpoint("127.0.0.1", independentPort).swig());
                        limit = System.nanoTime() + 12_000_000_000L;
                        while ((!job.havePiece(0) || !job.havePiece(1)) && System.nanoTime() < limit)
                            Thread.sleep(50);
                        if (!job.havePiece(0) || !job.havePiece(1) || !Arrays.equals(bytes, Files.readAllBytes(received)))
                            throw new AssertionError("Independent peer did not deliver the verified file");
                        System.out.println("Native TLS peer verified both independent blocks and exact bytes");
                    } finally {
                        downloader.stop();
                    }
                    if (!independent.waitFor(5, TimeUnit.SECONDS) || independent.exitValue() != 0)
                        throw new AssertionError("Independent SSL peer did not verify the torrent");
                } finally {
                    independent.destroyForcibly();
                    independent.waitFor();
                }
            }
            Rejection rejection = new Rejection();
            source.addListener(rejection);
            for (String peer : new String[]{"foreign", "recipient"}) {
                Path target = Files.createDirectory(Path.of(peer)).resolve("fixture.bin");
                SessionManager destination = session();
                try {
                    TorrentHandle job = add(destination, torrent, peer);
                    job.swig().connect_peer(new TcpEndpoint("127.0.0.1", port).swig());
                    if (peer.equals("foreign")) {
                        if (!rejection.rejected.await(8, TimeUnit.SECONDS) || job.havePiece(0) || job.havePiece(1))
                            throw new AssertionError("No verified rejection of unrelated issuer");
                        System.out.println("Issuer mismatch rejected with no pieces");
                        continue;
                    }
                    limit = System.nanoTime() + 10_000_000_000L;
                    while (!job.havePiece(1) && System.nanoTime() < limit) Thread.sleep(50);
                    if (!job.havePiece(0) || !job.havePiece(1) || !Arrays.equals(bytes, Files.readAllBytes(target)))
                        throw new AssertionError("No verified download " +
                                job.status(TorrentHandle.QUERY_NAME).errorCode().getMessage());
                    System.out.println("SSL listener received two verified pieces and exact bytes");
                } finally {
                    destination.stop();
                }
            }
        } finally {
            source.stop();
        }
    }
}
