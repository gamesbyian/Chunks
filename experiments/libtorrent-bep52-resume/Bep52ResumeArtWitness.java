import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import org.libtorrent4j.AddTorrentParams;
import org.libtorrent4j.Vectors;
import org.libtorrent4j.swig.error_code;
import org.libtorrent4j.swig.libtorrent;
import org.libtorrent4j.swig.load_torrent_limits;

/** Compare the exact reference fixture layer before and after native resume readback. */
public final class Bep52ResumeArtWitness {
    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    /** The two reference fixtures each contain one 32-byte key and three piece hashes. */
    private static byte[] referenceLayer(byte[] bytes) {
        String bencoded = new String(bytes, StandardCharsets.ISO_8859_1);
        String header = "12:piece layersd32:";
        int index = bencoded.indexOf(header);
        require(index >= 0 && index == bencoded.lastIndexOf(header), "Missing unique reference layer");
        int start = index + header.length();
        int end = start + 32 + 3 + 96;
        require(end < bytes.length && bencoded.startsWith("96:", start + 32)
                && bencoded.charAt(end) == 'e', "Incorrect reference layer geometry");
        return Arrays.copyOfRange(bytes, start, end);
    }

    private static void verifyIdentity(AddTorrentParams params, String v1, String v2) {
        var info = params.getTorrentInfo();
        require(info != null && info.isValid(), "Invalid native readback");
        var hashes = info.infoHashes();
        require(hashes.hasV2() && v2.equals(hashes.swig().getV2().to_hex()), "Wrong full v2 digest");
        require(hashes.hasV1() == (v1 != null) && (v1 == null || v1.equals(hashes.getV1().toHex())),
                "Wrong v1 digest or version flag");
    }

    private static byte[] export(AddTorrentParams params) {
        var result = libtorrent.write_torrent_file_buf_ex(params.swig());
        try {
            return Vectors.byte_vector2bytes(result);
        } finally {
            result.delete();
        }
    }

    private static void qualify(Path fixture, String format, String v1, String v2, boolean candidate) throws Exception {
        byte[] originalLayer = referenceLayer(Files.readAllBytes(fixture));
        var error = new error_code();
        var params = new AddTorrentParams(libtorrent.load_torrent_file(fixture.toString(), error, new load_torrent_limits()));
        require(error.value() == 0, "Native rejected the reference definition");
        verifyIdentity(params, v1, v2);
        require(Arrays.equals(originalLayer, referenceLayer(export(params))), "Original layer readback differs");
        var saved = libtorrent.write_resume_data_buf_ex(params.swig());
        var restored = new AddTorrentParams(libtorrent.read_resume_data_ex(saved, error));
        require(error.value() == 0, "Native rejected its own resume buffer");
        verifyIdentity(restored, v1, v2);

        boolean layerMatched;
        byte[] bytes = null;
        try {
            bytes = export(restored);
            layerMatched = true;
        } catch (RuntimeException failure) {
            require(!candidate && failure.getMessage() != null && failure.getMessage().contains("piece layer"),
                    "Unexpected native layer export failure");
            layerMatched = false;
        }
        require(layerMatched == candidate, "Unexpected sparse resume export result");
        if (layerMatched) require(Arrays.equals(originalLayer, referenceLayer(bytes)), "Restored layer bytes differ");
        System.out.printf("CHUNKS_ART_BEP52 format=%s full_identity=verified sparse_layer_export=%s%n",
                format, layerMatched);
    }

    public static void main(String[] args) throws Exception {
        require(args.length == 2 && (args[1].equals("stock") || args[1].equals("candidate")), "Expected fixture root and variant");
        Path fixtures = Path.of(args[0]);
        boolean candidate = args[1].equals("candidate");
        qualify(fixtures.resolve("v2.torrent"), "v2", null,
                "f70d723b1225a9464475f4bd6eda3b8f3f8351e860161c0af4bb9a07b5ea5803", candidate);
        qualify(fixtures.resolve("hybrid.torrent"), "hybrid", "b70fcdad793557516af6ac2a212113772ef6d95e",
                "833747dc06519439e142a286baeade438898b2a13abce011308593a4c5a46a51", candidate);
    }
}
