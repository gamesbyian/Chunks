import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;

import org.libtorrent4j.TorrentBuilder;
import org.libtorrent4j.TorrentFlags;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;
import org.libtorrent4j.swig.add_torrent_params;
import org.libtorrent4j.swig.byte_vector;
import org.libtorrent4j.swig.error_code;
import org.libtorrent4j.swig.libtorrent;
import org.libtorrent4j.swig.session;
import org.libtorrent4j.swig.session_params;
import org.libtorrent4j.swig.settings_pack;
import org.libtorrent4j.swig.torrent_handle;
import org.libtorrent4j.swig.torrent_status;

public final class MappedResumeJniWitness {
    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private static session newSession() {
        var settings = new settings_pack();
        settings.set_str(settings_pack.string_types.listen_interfaces.swigValue(), "127.0.0.1:0");
        for (var setting : new settings_pack.bool_types[] { settings_pack.bool_types.enable_dht,
                settings_pack.bool_types.enable_lsd, settings_pack.bool_types.enable_natpmp,
                settings_pack.bool_types.enable_upnp }) {
            settings.set_bool(setting.swigValue(), false);
        }
        return new session(new session_params(settings));
    }

    private static byte[] bytes(int count, int seed) {
        byte[] result = new byte[count];
        for (int i = 0; i < count; i++) result[i] = (byte)((seed + i * 31 + i / 197) % 251);
        return result;
    }

    private static boolean checking(torrent_status status) {
        return status.getState() == torrent_status.state_t.checking_files ||
                status.getState() == torrent_status.state_t.checking_resume_data;
    }

    private static boolean stopped(torrent_handle handle) {
        return handle.flags().and_(TorrentFlags.PAUSED).non_zero();
    }

    private static int check(torrent_handle handle, boolean corrupt) throws InterruptedException {
        if (!checking(handle.status())) handle.force_recheck();
        handle.resume();
        handle.set_flags(TorrentFlags.STOP_WHEN_READY);
        long deadline = System.nanoTime() + 15_000_000_000L;
        while (System.nanoTime() < deadline) {
            var status = handle.status();
            if (!checking(status) && stopped(handle) &&
                    !status.getFlags().and_(TorrentFlags.STOP_WHEN_READY).non_zero()) {
                require(status.getIs_finished() == !corrupt, "Unexpected finished state");
                require(handle.have_piece(0) && handle.have_piece(1) == !corrupt &&
                        handle.have_piece(2) && handle.have_piece(3), "Unexpected piece roster");
                return status.getProgress_ppm();
            }
            Thread.sleep(20);
        }
        throw new IllegalStateException("Stopped recheck timed out");
    }

    private static torrent_handle add(session session, add_torrent_params params, String expectedHash) {
        var error = new error_code();
        var handle = session.add_torrent(params, error);
        require(error.value() == 0 && handle.is_valid(), "Registration refused");
        require(new TorrentHandle(handle).infoHash().toHex().equals(expectedHash) && stopped(handle),
                "Wrong exact or stopped registration");
        return handle;
    }

    private static void witness(Path root, String mapped) throws Exception {
        Files.createDirectory(root);
        Path torrentRoot = Files.createDirectory(root.resolve("Series"));
        Path a = torrentRoot.resolve("a.bin");
        Path b = torrentRoot.resolve("b.bin");
        Path mappedFile = root.resolve(mapped);
        Files.createDirectories(mappedFile.getParent());
        byte[] aBytes = bytes(20_001, 17);
        byte[] bBytes = bytes(30_000, 83);
        Files.write(a, aBytes);
        Files.write(b, bBytes);
        byte[] definition = new TorrentBuilder().path(torrentRoot.toFile()).pieceSize(16 * 1024)
                .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode();
        var metadata = new TorrentInfo(definition);
        var roster = metadata.files();
        require(roster.numFiles() == 2, "The fixture must have two unpadded members");
        int index = roster.filePath(0).equals("Series/a.bin") ? 0 : 1;
        require(roster.filePath(index).equals("Series/a.bin") && roster.filePath(1 - index).equals("Series/b.bin"),
                "The declared file roster changed");
        String hash = metadata.infoHash().toHex();
        var initial = new add_torrent_params();
        initial.set_ti(metadata.swig());
        initial.setSave_path(root.toString());
        initial.setFlags(initial.getFlags().or_(TorrentFlags.PAUSED).and_(TorrentFlags.AUTO_MANAGED.inv()));

        byte_vector encoded;
        var firstSession = newSession();
        try {
            var handle = add(firstSession, initial, hash);
            require(check(handle, false) == 1_000_000, "Original files did not verify");
            handle.rename_file(index, mapped);
            long deadline = System.nanoTime() + 10_000_000_000L;
            while ((!Files.exists(mappedFile) || Files.exists(a)) && System.nanoTime() < deadline) Thread.sleep(20);
            require(!Files.exists(a) && Arrays.equals(aBytes, Files.readAllBytes(mappedFile)) &&
                    Arrays.equals(bBytes, Files.readAllBytes(b)), "Fixture bytes did not corroborate actual rename");
            var snapshot = handle.get_resume_data(TorrentHandle.SAVE_INFO_DICT);
            String exported = snapshot.get_renamed_files().get(index);
            require(mapped.equals(exported), "Exported mapping mismatch for " + mapped + ". Got " + exported);
            encoded = libtorrent.write_resume_data_buf_ex(snapshot);
        } finally {
            firstSession.delete();
        }
        var error = new error_code();
        var decoded = libtorrent.read_resume_data_ex(encoded, error);
        require(error.value() == 0 && mapped.equals(decoded.get_renamed_files().get(index)) &&
                root.toString().equals(decoded.getSave_path()), "Decoded mapping or Place mismatch");
        var restored = newSession();
        try {
            var handle = add(restored, decoded, hash);
            require(check(handle, false) == 1_000_000, "Cold check lost bytes");
            require(mapped.equals(handle.get_resume_data().get_renamed_files().get(index)), "Cold check lost mapping");
            FileTime time = Files.getLastModifiedTime(b);
            try (var file = new RandomAccessFile(b.toFile(), "rw")) {
                int boundary = index == 0 ? 0 : bBytes.length - 1;
                file.seek(boundary);
                file.write(bBytes[boundary] ^ 1);
            }
            Files.setLastModifiedTime(b, time);
            require(Files.size(b) == bBytes.length && time.equals(Files.getLastModifiedTime(b)), "Corruption changed fixture metadata");
            int corruptPpm = check(handle, true);
            require(corruptPpm > 0 && corruptPpm < 1_000_000 &&
                    Arrays.equals(aBytes, Files.readAllBytes(mappedFile)) && !Files.exists(a),
                    "The check accepted shared corruption or changed mapped bytes");
            System.out.printf("CHUNKS_JNI_MAP_ROUNDTRIP path=%s saved_exact=1 restored_stopped=1 checked_ppm=1000000 shared_corrupt_ppm=%d%n",
                    mapped, corruptPpm);
        } finally {
            restored.delete();
        }
    }

    public static void main(String[] args) throws Exception {
        require(args.length == 1 && Files.isDirectory(Path.of(args[0])), "A disposable fixture directory is required");
        Path places = Path.of(args[0]).toAbsolutePath();
        witness(places.resolve("external"), "Archive/renamed.bin");
        witness(places.resolve("nested"), "Series/Nested/renamed.bin");
    }
}
