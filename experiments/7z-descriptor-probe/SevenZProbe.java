import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;

/** Host witness for a single, nonempty, verified regular member. Produces a digest and no files. */
class SevenZProbe {
    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("Pass archive, expected member, and byte limit");
        char[] password = System.getenv().getOrDefault("CHUNKS_7Z_FIXTURE_PASSWORD", "").toCharArray();
        try (var channel = FileChannel.open(Paths.get(args[0]), StandardOpenOption.READ)) {
            long inputBytes = channel.size();
            if (inputBytes > 1024 * 1024) throw new IOException("Fixture input limit");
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
                long limit = Long.parseLong(args[2]);
                if (entries.hasNext() || !entry.getName().equals(args[1]) ||
                    entry.isDirectory() || !entry.hasStream() || !entry.getHasWindowsAttributes() ||
                    (attributes & 0x8000) == 0 || unixFileType != 0100000 ||
                    !entry.getHasCrc() || entry.getSize() < 1 || entry.getSize() > limit) {
                    throw new IOException("Member is outside the verified regular-file subset");
                }
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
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
                System.out.println(hex);
            }
        } finally {
            Arrays.fill(password, '\0');
        }
    }
}
