package io.github.gamesbyian.chunks.storage;

import java.io.IOException;
import java.net.URI;
import java.security.MessageDigest;
import java.util.EnumSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.sftp.*;
import net.schmizz.sshj.userauth.method.AuthPassword;
import net.schmizz.sshj.userauth.password.PasswordUtils;
import static net.schmizz.sshj.sftp.OpenMode.*;

/** Only for a dedicated, single-writer OpenSSH directory. SFTP v3 has no inode identity. */
public final class SftpDelivery {
    private final String host, root, pin, user;
    private final int port;
    private final int expectedOwner;
    public record Tunnel(java.net.InetAddress address, javax.net.SocketFactory sockets) {}
    public interface Route {
        Tunnel select(String host, int port, BooleanSupplier current) throws IOException;
    }
    private final Route route;

    private SftpDelivery(SftpDelivery destination, int uid) {
        if (uid <= 0) throw new IllegalArgumentException("Invalid directory owner");
        route = destination.route;
        host = destination.host;
        root = destination.root;
        pin = destination.pin;
        user = destination.user;
        port = destination.port;
        expectedOwner = uid;
    }

    public SftpDelivery forOwner(int uid) {
        return new SftpDelivery(this, uid);
    }
    public static final int MAX_ATTEMPTS = 8;
    public static final long MAX_BYTES = 64L * 1024 * 1024 * 1024;
    /** Up to this size every block waits for its reply and the private name is read back before it is published. */
    private static final int SMALL = 8 * 1024 * 1024;
    private static final int PIPELINED = 32;
    private static final int LARGE_BLOCK = 32768;
    private static final long COPY_STEP = 64L * 1024 * 1024;

    /** The exact bytes to deliver. They stay the same, and can be read again, for as long as one call runs. */
    public interface Content {
        long size();
        /** Fills exactly {@code length} bytes or fails. */
        void read(long offset, byte[] into, int length) throws IOException;

        static Content of(byte[] bytes) {
            return new Content() {
                public long size() { return bytes.length; }
                public void read(long offset, byte[] into, int length) {
                    System.arraycopy(bytes, Math.toIntExact(offset), into, 0, length);
                }
            };
        }
    }

    public SftpDelivery(String address, String user, String pin) {
        this(address, user, pin, (host, port, current) -> null);
    }

    public SftpDelivery(String address, String user, String pin, Route route) {
        this.route = route;
        URI uri = URI.create(address);
        String path = uri.getRawPath();
        if (!"sftp".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null ||
                uri.getQuery() != null || uri.getFragment() != null || uri.getPort() == 0 ||
                uri.getPort() > 65535 || path == null || path.length() > 512 ||
                !path.matches("(/[A-Za-z0-9_-][A-Za-z0-9._-]{0,99})+") ||
                !user.matches("[a-zA-Z0-9._-]{1,128}") || !pin.matches("SHA256:[A-Za-z0-9+/]{43}"))
            throw new IllegalArgumentException("Invalid SFTP destination");
        expectedOwner = 0;
        this.host = uri.getHost();
        this.port = uri.getPort() == -1 ? 22 : uri.getPort();
        this.root = path;
        this.pin = pin;
        this.user = user;
    }

    /** Preserve historical readback identity. New relays accept one spelling per host. */
    public boolean relayDestination() {
        if (host.endsWith(".") || !host.matches("[a-z0-9.-]+")) return false;
        if (!host.matches("[0-9.]+")) return true;
        String[] parts = host.split("[.]");
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (!part.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(part) > 255) return false;
        }
        return true;
    }

    public boolean siblingOf(SftpDelivery source) {
        return relayDestination() && source.relayDestination() && host.equals(source.host) &&
            port == source.port && user.equals(source.user) && pin.equals(source.pin) &&
            !root.equals(source.root) && root.substring(0, root.lastIndexOf('/')).equals(
                source.root.substring(0, source.root.lastIndexOf('/')));
    }

    public String identity() {
        return "sftp\n" + host + "\n" + port + "\n" + user + "\n" + root + "\n" + pin;
    }

    public interface Login { void authenticate(SSHClient client, String user) throws IOException; }
    public enum Phase { PREFIX, WRITE, STAGE_CHECK, FINAL_CHECK }

    public interface Receipt {
        default void progress(Phase phase, long count) {}
        void beforeCreate() throws IOException;
        void created(int uid) throws IOException;
        default String[] previousAttempts() { return new String[0]; }
        void beforeResume(String attempt) throws IOException;
        void resumeCreated(int uid) throws IOException;
    }

    // SSHClient.authPassword also answers keyboard-interactive prompts. The reviewed
    // password is only for the password method, once per independently pinned connection.
    public static Login passwordLogin(String password, BooleanSupplier current) {
        return (ssh, name) -> {
            check(current.getAsBoolean());
            char[] value = password.toCharArray();
            try {
                ssh.auth(name, new AuthPassword(PasswordUtils.createOneOff(value)));
            } finally {
                PasswordUtils.blankOut(value);
            }
        };
    }

    public boolean deliver(String password, String id, byte[] bytes, boolean resume,
                           BooleanSupplier current, Receipt receipt) throws IOException {
        return deliver(password, id, Content.of(bytes), resume, current, receipt);
    }

    public boolean deliver(String password, String id, Content bytes, boolean resume,
                           BooleanSupplier current, Receipt receipt) throws IOException {
        check(!password.isEmpty() && password.length() <= 512);
        return transfer(passwordLogin(password, current), id, bytes, resume, current, receipt);
    }

    public interface Receiver {
        void verified(long offset, byte[] data, int length) throws IOException;
    }

    /** Read only the missing suffix of an acknowledged copy, block by block against the expected bytes.
     * The caller verifies its private prefix. */
    public void retrieve(String password, String id, Content expected, long offset, BooleanSupplier current,
                         Receiver receiver) throws IOException {
        check(!password.isEmpty() && password.length() <= 512);
        retrieve(passwordLogin(password, current), id, expected, offset, current, receiver);
    }

    void retrieve(Login login, String id, Content expected, long offset, BooleanSupplier current,
                  Receiver receiver) throws IOException {
        check(expectedOwner > 0 && id.matches("[a-f0-9]{32}") && sized(expected.size()) &&
                offset >= 0 && offset <= expected.size());
        try (SSHClient ssh = connect(login, current);
             SFTPClient sftp = ssh.newSFTPClient()) {
            int uid = inspect(sftp);
            String path = root + "/copy-" + id + ".bin";
            check(current.getAsBoolean());
            withVerifiedRead(sftp, path, uid, expected.size(), file -> {
                same(file, expected, offset, expected.size(), current, receiver);
                check(current.getAsBoolean() && regular(file.fetchAttributes(), uid) == expected.size());
            });
        }
    }

    /** This path never creates a stage or retries a missing delivery. */
    public boolean readBack(String password, String id, byte[] bytes, BooleanSupplier current) throws IOException {
        return readBack(password, id, bytes.length, digest(bytes), current);
    }

    /** The whole published copy is read and must have exactly this size and SHA-256. */
    public boolean readBack(String password, String id, long size, String sha256, BooleanSupplier current)
            throws IOException {
        check(!password.isEmpty() && password.length() <= 512);
        return readBack(passwordLogin(password, current), id, size, sha256, current);
    }

    boolean readBack(Login login, String id, long size, String sha256, BooleanSupplier current) throws IOException {
        check(id.matches("[a-f0-9]{32}") && sized(size) && sha256.matches("[a-f0-9]{64}"));
        try (SSHClient ssh = connect(login, current);
             SFTPClient sftp = ssh.newSFTPClient()) {
            int uid = inspect(sftp);
            check(current.getAsBoolean());
            verify(sftp, root + "/copy-" + id + ".bin", uid, size, sha256, current, ignored -> {});
            return current.getAsBoolean() && inspect(sftp) == uid && current.getAsBoolean();
        }
    }

    private static final class Stage {
        final String path;
        final long size;
        Stage(String path, long size) { this.path = path; this.size = size; }
    }

    private Stage longest(SFTPClient sftp, int uid, String id, String[] attempts, BooleanSupplier current)
            throws IOException {
        String stage = root + "/.chunks-" + id + ".part";
        String best = stage;
        long size = regular(sftp.lstat(stage), uid);
        for (String attempt : attempts) {
            check(current.getAsBoolean() && attempt.matches("[a-f0-9]{32}"));
            String candidate = root + "/.chunks-" + id + "-" + attempt + ".part";
            long length = regular(sftp.lstat(candidate), uid);
            if (length > size) {
                size = length;
                best = candidate;
            }
        }
        return new Stage(best, size);
    }

    public static final class Progress {
        public final long matched;
        public final boolean published;
        private Progress(long matched, boolean published) { this.matched = matched; this.published = published; }
    }

    /** Compare the final file or the longest acknowledged partial. Never create, copy, rename or retry. */
    public Progress progress(String password, String id, byte[] bytes, String[] attempts, BooleanSupplier current)
            throws IOException {
        return progress(password, id, Content.of(bytes), attempts, current);
    }

    public Progress progress(String password, String id, Content bytes, String[] attempts, BooleanSupplier current)
            throws IOException {
        check(!password.isEmpty() && password.length() <= 512);
        return progress(passwordLogin(password, current), id, bytes, attempts, current);
    }

    Progress progress(Login login, String id, Content bytes, String[] attempts, BooleanSupplier current)
            throws IOException {
        check(id.matches("[a-f0-9]{32}") && sized(bytes.size()) && attempts.length <= MAX_ATTEMPTS);
        try (SSHClient ssh = connect(login, current);
             SFTPClient sftp = ssh.newSFTPClient()) {
            int uid = inspect(sftp);
            check(current.getAsBoolean());
            String target = root + "/copy-" + id + ".bin";
            boolean published = exists(sftp, target);
            Stage selected = published ? new Stage(target, bytes.size()) : longest(sftp, uid, id, attempts, current);
            check(selected.size <= bytes.size() && regular(sftp.lstat(selected.path), uid) == selected.size &&
                    current.getAsBoolean());
            try (RemoteFile file = sftp.open(selected.path, EnumSet.of(READ))) {
                check(regular(file.fetchAttributes(), uid) == selected.size);
                compare(file, bytes, selected.size, current);
            }
            check(current.getAsBoolean() && inspect(sftp) == uid && exists(sftp, target) == published &&
                    regular(sftp.lstat(selected.path), uid) == selected.size && current.getAsBoolean());
            return new Progress(selected.size, published);
        }
    }

    boolean transfer(Login login, String id, byte[] bytes, boolean resume,
                     BooleanSupplier current, Receipt receipt) throws IOException {
        return transfer(login, id, Content.of(bytes), resume, current, receipt);
    }

    boolean transfer(Login login, String id, Content bytes, boolean resume,
                     BooleanSupplier current, Receipt receipt) throws IOException {
        check(id.matches("[a-f0-9]{32}") && sized(bytes.size()));
        // One extra reading of a small copy costs little. A large one is read in full once, under its final name.
        boolean twice = bytes.size() <= SMALL;
        String stage = root + "/.chunks-" + id + ".part";
        String target = root + "/copy-" + id + ".bin";
        try (SSHClient ssh = connect(login, current); SFTPClient sftp = ssh.newSFTPClient()) {
            int uid = inspect(sftp);
            if (exists(sftp, target)) {
                check(resume);
            } else {
                check(current.getAsBoolean());
                checkSpace(sftp.getSFTPEngine(), bytes.size());
                String output = stage;
                if (resume) {
                    // No inode binding in v3. A replaced stage (including a hard link) must
                    // never be reopened for writing or renamed, even after a full prefix match.
                    String[] attempts = receipt.previousAttempts();
                    check(attempts.length < MAX_ATTEMPTS);
                    Stage longest = longest(sftp, uid, id, attempts, current);
                    long size = longest.size;
                    String attempt = UUID.randomUUID().toString().replace("-", "");
                    output = root + "/.chunks-" + id + "-" + attempt + ".part";
                    try (CopyHandle old = open(sftp, longest.path, false)) {
                        check(size == regular(old.fetchAttributes(), uid) && size <= bytes.size());
                        compare(old, bytes, size, current);
                        check(current.getAsBoolean());
                        receipt.beforeResume(attempt);
                        check(inspect(sftp) == uid && current.getAsBoolean());
                        try (CopyHandle fresh = open(sftp, output, true)) {
                            check(regular(fresh.fetchAttributes(), uid) == 0 && inspect(sftp) == uid);
                            receipt.resumeCreated(uid);
                            check(current.getAsBoolean());
                            old.copyPrefix(fresh, size, current);
                            if (twice) compare(fresh, bytes, size, current);
                            check(fresh.length() == size);
                            receipt.progress(Phase.PREFIX, size);
                            writeTail(fresh, bytes, size, current, receipt);
                        }
                    }
                } else {
                    receipt.beforeCreate();
                    check(inspect(sftp) == uid && current.getAsBoolean());
                    try (CopyHandle file = open(sftp, stage, true)) {
                        check(regular(file.fetchAttributes(), uid) == 0 && inspect(sftp) == uid);
                        receipt.created(uid);
                        writeTail(file, bytes, 0, current, receipt);
                    }
                }
                if (twice) verify(sftp, output, uid, bytes, current, n -> receipt.progress(Phase.STAGE_CHECK, n));
                else check(regular(sftp.lstat(output), uid) == bytes.size());
                check(inspect(sftp) == uid && !exists(sftp, target) && current.getAsBoolean());
                // Ordinary v3 RENAME only. The OpenSSH POSIX extension would replace bystanders.
                sftp.rename(output, target);
            }
            check(current.getAsBoolean());
            try (SSHClient reader = connect(login, current); SFTPClient remote = reader.newSFTPClient()) {
                check(inspect(remote) == uid && (resume || !exists(remote, stage)));
                verify(remote, target, uid, bytes, current, n -> receipt.progress(Phase.FINAL_CHECK, n));
                return current.getAsBoolean();
            }
        }
    }

    // Filesystem availability is only a preflight. Account quotas can still interrupt a write.
    private void checkSpace(SFTPEngine engine, long bytes) throws IOException {
        Request request = engine.newExtendedRequest("statvfs@openssh.com").putString(root);
        Response stats = engine.request(request).retrieve(engine.getTimeoutMs(), TimeUnit.MILLISECONDS)
                .ensurePacketTypeIs(PacketType.EXTENDED_REPLY);
        stats.readUInt64(); // preferred block size
        long unit = stats.readUInt64();
        stats.readUInt64(); // total blocks
        stats.readUInt64(); // free blocks including reserved space
        long available = stats.readUInt64();
        check(unit > 0 && available >= 1 + (bytes - 1) / unit);
    }

    private static boolean sized(long size) { return size > 0 && size <= MAX_BYTES; }

    private static void writeTail(RemoteFile file, Content bytes, long offset, BooleanSupplier current, Receipt receipt)
            throws IOException {
        long start = offset, size = bytes.size();
        boolean small = size <= SMALL;
        byte[] block = new byte[small ? 16384 : LARGE_BLOCK];
        // The server applies one handle's writes in order, so a cut-off file is always a prefix. A resume checks it.
        var output = small ? null : file.new RemoteFileOutputStream(offset, PIPELINED);
        while (offset < size) {
            int count = (int) Math.min(block.length, size - offset);
            check((!small || file.length() == offset) && current.getAsBoolean());
            bytes.read(offset, block, count);
            if (small) file.write(offset, block, 0, count);
            else output.write(block, 0, count);
            offset += count;
            receipt.progress(Phase.WRITE, offset - start);
        }
        // Collects every outstanding reply, including a full disk or quota.
        if (!small) output.flush();
        check(file.length() == size);
    }

    // SSHJ exposes extended requests and protected file handles, but no copy-data wrapper.
    private static final class CopyHandle extends RemoteFile {
        CopyHandle(SFTPEngine engine, String path, byte[] handle) {
            super(engine, path, handle);
        }

        /** In steps, so that a long copy on the server's disk cannot outlast one reply's timeout. */
        void copyPrefix(CopyHandle destination, long length, BooleanSupplier current) throws IOException {
            for (long offset = 0; offset < length;) {
                check(current.getAsBoolean());
                long count = Math.min(COPY_STEP, length - offset);
                Request request = requester.newExtendedRequest("copy-data").putString(handle)
                        .putUInt64(offset).putUInt64(count).putString(destination.handle).putUInt64(offset);
                requester.request(request).retrieve(requester.getTimeoutMs(), TimeUnit.MILLISECONDS)
                        .ensureStatusPacketIsOK();
                offset += count;
            }
        }
    }

    private static CopyHandle open(SFTPClient client, String path, boolean create) throws IOException {
        SFTPEngine engine = client.getSFTPEngine();
        int modes = OpenMode.toMask(create ? EnumSet.of(READ, WRITE, CREAT, EXCL) : EnumSet.of(READ));
        FileAttributes attrs = create ? new FileAttributes.Builder().withPermissions(0600).build()
                : FileAttributes.EMPTY;
        Request request = engine.newRequest(PacketType.OPEN).putString(path).putUInt32(modes).putFileAttributes(attrs);
        byte[] handle = engine.request(request).retrieve(engine.getTimeoutMs(), TimeUnit.MILLISECONDS)
                .ensurePacketTypeIs(PacketType.HANDLE).readBytes();
        return new CopyHandle(engine, path, handle);
    }

    /** Same-server copy into a new private file. Callers verify both layouts and own the destination folder. */
    static void recoveryCopy(SFTPClient client, String source, String target, long size, BooleanSupplier current)
            throws IOException {
        check(current.getAsBoolean());
        try (CopyHandle original = open(client, source, false)) {
            check(original.length() == size && current.getAsBoolean());
            try (CopyHandle fresh = open(client, target, true)) {
                original.copyPrefix(fresh, size, current);
                check(current.getAsBoolean() && fresh.length() == size);
            }
        }
    }

    private SSHClient connect(Login login, BooleanSupplier current) throws IOException {
        return connect(host, port, user, pin, route, login, current, true);
    }

    /** One pinned sign-in. Only callers whose bytes are checked elsewhere may use another SFTP server. */
    public static SSHClient connect(String host, int port, String user, String pin, Route route, Login login,
                             BooleanSupplier current, boolean requireOpenSsh) throws IOException {
        check(current.getAsBoolean());
        SSHClient ssh = new SSHClient();
        try {
            ssh.setConnectTimeout(12000);
            ssh.setTimeout(15000);
            ssh.addHostKeyVerifier(pin);
            Tunnel tunnel = route.select(host, port, current);
            if (tunnel != null) ssh.setSocketFactory(tunnel.sockets());
            check(current.getAsBoolean());
            // SSHJ's InetAddress overload does reverse DNS. Supply numeric text inside the tunnel.
            ssh.connect(tunnel == null ? host : tunnel.address().getHostAddress(), port);
            check(current.getAsBoolean() &&
                    (!requireOpenSsh || ssh.getTransport().getServerVersion().startsWith("OpenSSH_")));
            login.authenticate(ssh, user);
            check(current.getAsBoolean());
            return ssh;
        } catch (IOException | RuntimeException e) {
            ssh.close();
            throw e;
        }
    }

    private int inspect(SFTPClient sftp) throws IOException {
        check(sftp.version() == 3 && root.equals(sftp.canonicalize(root)));
        FileAttributes attrs = sftp.lstat(root);
        check(attrs.has(FileAttributes.Flag.UIDGID) && attrs.getType() == FileMode.Type.DIRECTORY &&
                attrs.getMode().getPermissionsMask() == 0700);
        // A private leaf under a shared writable directory could be redirected.
        // Require a non-root owner and a protected chain up to the server root.
        int owner = attrs.getUID();
        check(owner > 0 && (expectedOwner == 0 || owner == expectedOwner));
        String parent = root;
        do {
            parent = parent.substring(0, Math.max(1, parent.lastIndexOf('/')));
            FileAttributes ancestor = sftp.lstat(parent);
            check(ancestor.has(FileAttributes.Flag.UIDGID) && ancestor.has(FileAttributes.Flag.MODE) &&
                    ancestor.getType() == FileMode.Type.DIRECTORY &&
                    (ancestor.getUID() == 0 || ancestor.getUID() == owner) &&
                    (ancestor.getMode().getPermissionsMask() & 0022) == 0);
        } while (!parent.equals("/"));
        return owner;
    }

    private static boolean exists(SFTPClient sftp, String path) throws IOException {
        try {
            sftp.lstat(path);
            return true;
        } catch (SFTPException e) {
            if (e.getStatusCode() == Response.StatusCode.NO_SUCH_FILE) return false;
            throw e;
        }
    }

    private static long regular(FileAttributes attrs, int uid) throws IOException {
        check(attrs.has(FileAttributes.Flag.UIDGID) && attrs.getUID() == uid &&
                attrs.getType() == FileMode.Type.REGULAR && attrs.getMode().getPermissionsMask() == 0600 &&
                attrs.has(FileAttributes.Flag.SIZE) && attrs.getSize() >= 0);
        return attrs.getSize();
    }

    @FunctionalInterface
    private interface VerifiedRead {
        void read(RemoteFile file) throws IOException;
    }

    /** Confirm both the named file and the exact opened handle before consuming any bytes. */
    private static void withVerifiedRead(SFTPClient sftp, String path, int uid, long size, VerifiedRead read)
            throws IOException {
        check(regular(sftp.lstat(path), uid) == size);
        try (RemoteFile file = sftp.open(path, EnumSet.of(READ))) {
            check(regular(file.fetchAttributes(), uid) == size);
            read.read(file);
        }
    }

    /** The complete file under this name, compared with the expected bytes. */
    private static void verify(SFTPClient sftp, String path, int uid, Content bytes, BooleanSupplier current,
                               java.util.function.LongConsumer progress) throws IOException {
        withVerifiedRead(sftp, path, uid, bytes.size(), file -> {
            same(file, bytes, 0, bytes.size(), current, (offset, data, count) -> progress.accept(offset + count));
            check(ends(file, bytes.size()));
        });
    }

    /** The complete file under this name, by digest. */
    private static void verify(SFTPClient sftp, String path, int uid, long size, String sha256, BooleanSupplier current,
                               java.util.function.LongConsumer progress) throws IOException {
        withVerifiedRead(sftp, path, uid, size, file -> {
            MessageDigest digest = sha256();
            blocks(file, 0, size, current, (offset, data, count) -> {
                digest.update(data, 0, count);
                progress.accept(offset + count);
            });
            check(ends(file, size) && hex(digest.digest()).equals(sha256));
        });
    }

    private static void compare(RemoteFile file, Content bytes, long length, BooleanSupplier current) throws IOException {
        same(file, bytes, 0, length, current, (offset, data, count) -> {});
        check(ends(file, length));
    }

    private static boolean ends(RemoteFile file, long length) throws IOException {
        return file.read(length, new byte[1], 0, 1) == -1 && file.length() == length;
    }

    /** Stops at the first byte that differs. */
    private static void same(RemoteFile file, Content expected, long from, long to, BooleanSupplier current,
                             Receiver receiver) throws IOException {
        byte[] ours = new byte[LARGE_BLOCK];
        blocks(file, from, to, current, (offset, theirs, count) -> {
            expected.read(offset, ours, count);
            for (int i = 0; i < count; i++) check(theirs[i] == ours[i]);
            check(current.getAsBoolean());
            receiver.verified(offset, theirs, count);
        });
    }

    private static void blocks(RemoteFile file, long from, long to, BooleanSupplier current, Receiver receiver)
            throws IOException {
        boolean small = to - from <= SMALL;
        byte[] block = new byte[small ? 16384 : LARGE_BLOCK];
        var ahead = small ? null : file.new ReadAheadRemoteFileInputStream(PIPELINED, from);
        for (long offset = from; offset < to;) {
            check(current.getAsBoolean());
            int want = (int) Math.min(block.length, to - offset);
            int count = small ? file.read(offset, block, 0, want) : ahead.read(block, 0, want);
            check(count > 0 && count <= want);
            receiver.verified(offset, block, count);
            offset += count;
        }
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static String digest(byte[] bytes) { return hex(sha256().digest(bytes)); }

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder();
        for (byte value : bytes) text.append(Character.forDigit(value >> 4 & 15, 16)).append(Character.forDigit(value & 15, 16));
        return text.toString();
    }

    private static void check(boolean condition) throws IOException {
        if (!condition) throw new IOException("SFTP delivery needs review");
    }
}
