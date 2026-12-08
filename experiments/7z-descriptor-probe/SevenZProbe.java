package io.github.gamesbyian.chunks.sevenzprobe;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;
import org.apache.commons.compress.utils.MultiReadOnlySeekableByteChannel;

/** Host witness for a single, nonempty, verified regular member. Produces a digest and no files. */
class SevenZProbe {
    private static final long MAX_INPUT = 1024 * 1024;

    public static void main(String[] args) throws Exception {
        try {
            digestMember(args);
        } catch (IOException refused) {
            System.err.println("CHUNKS_7ZIP_REFUSED");
            System.exit(1);
        }
    }

    private static void digestMember(String[] args) throws Exception {
        if (args.length < 3 || args.length > 10)
            throw new IllegalArgumentException("Pass archive, expected member, byte limit, and any following volumes");
        char[] password = System.getenv().getOrDefault("CHUNKS_7Z_FIXTURE_PASSWORD", "").toCharArray();
        try (var channel = openInput(args)) {
            System.out.println(verifiedDigest(channel, args[1], Long.parseLong(args[2]), password));
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    static String verifiedDigest(SeekableByteChannel channel, String expected, long limit, char[] password) throws IOException {
        long inputBytes = channel.size();
        var reader = SevenZFile.builder()
            .setSeekableByteChannel(channel)
            .setMaxMemoryLimitKiB(32 * 1024)
            .setTryToRecoverBrokenArchives(false);
        if (password.length != 0) reader.setPassword(password);
        try (var archive = reader.get()) {
            var entries = archive.getEntries().iterator();
            if (!entries.hasNext()) throw new IOException("Archive is empty");
            var entry = entries.next();
            int attributes = entry.getWindowsAttributes();
            int unixFileType = (attributes >>> 16) & 0170000;
            if (entries.hasNext() || !entry.getName().equals(expected) ||
                entry.isDirectory() || !entry.hasStream() || !entry.getHasWindowsAttributes() ||
                (attributes & 0x8000) == 0 || unixFileType != 0100000 ||
                !entry.getHasCrc() || entry.getSize() < 1 || entry.getSize() > limit) {
                throw new IOException("Member is outside the verified regular-file subset");
            }
            MessageDigest digest;
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (java.security.NoSuchAlgorithmException unavailable) {
                throw new IOException("SHA-256 unavailable", unavailable);
            }
            byte[] buffer = new byte[8192];
            long count = 0;
            try (var input = archive.getInputStream(entry)) {
                int read;
                while ((read = input.read(buffer)) != -1) {
                    count += read;
                    if (count > limit) throw new IOException("Expanded byte limit");
                    digest.update(buffer, 0, read);
                }
            }
            if (count != entry.getSize() || channel.size() != inputBytes)
                throw new IOException("Read size changed");
            var hex = new StringBuilder();
            for (byte value : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", value & 255));
            return hex.toString();
        }
    }

    private static SeekableByteChannel openInput(String[] args) throws IOException {
        var first = Paths.get(args[0]).toAbsolutePath().normalize();
        var name = first.getFileName().toString();
        var volumeCount = args.length - 2;
        if (volumeCount > 1 ? !name.endsWith(".7z.001") : !name.endsWith(".7z"))
            throw new IOException("Unrecognized archive or first volume");
        var channels = new ArrayList<SeekableByteChannel>();
        long firstSize = 0;
        long total = 0;
        try {
            for (int i = 0; i < volumeCount; i++) {
                Path path = first;
                if (i > 0) {
                    path = Paths.get(args[i + 2]).toAbsolutePath().normalize();
                    String suffix = String.format(Locale.ROOT, "%03d", i + 1);
                    Path expected = first.resolveSibling(name.substring(0, name.length() - 3) + suffix);
                    if (!path.equals(expected)) throw new IOException("Volume does not match the exact ordered set");
                }
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing or nonregular volume");
                var channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                channels.add(channel);
                long size = channel.size();
                if (i == 0) firstSize = size;
                if (size < 1 || size > MAX_INPUT - total || size > firstSize ||
                    (i + 1 < volumeCount && size != firstSize)) throw new IOException("Volume size outside bounds");
                total += size;
            }
            if (channels.size() == 1) return channels.get(0);
            return new MultiReadOnlySeekableByteChannel(channels);
        } catch (IOException | RuntimeException failure) {
            for (var channel : channels) {
                try { channel.close(); }
                catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
            }
            throw failure;
        }
    }
}
