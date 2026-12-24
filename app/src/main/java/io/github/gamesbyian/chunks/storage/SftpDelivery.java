package io.github.gamesbyian.chunks.storage;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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
    /** Up to this size every block waits for its own reply. Larger files keep several requests in flight. */
    private static final long SMALL = 8L * 1024 * 1024;
    private static final long MAX_SIZE = 64L * 1024 * 1024 * 1024;
    private static final long COPY_STEP = 8L * 1024 * 1024;
    private static final int BLOCK = 16384, LARGE_BLOCK = 32768, IN_FLIGHT = 32;

    /** Verified bytes to send, read forward once, with the size and SHA-256 they were verified against. */
    public record Payload(InputStream stream, long size, String sha256) {
        public static Payload of(byte[] bytes) {
            return new Payload(new ByteArrayInputStream(bytes), bytes.length, hex(sha256Digest().digest(bytes)));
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
        return deliver(password, id, Payload.of(bytes), resume, current, receipt);
    }

    public boolean deliver(String password, String id, Payload payload, boolean resume,
                           BooleanSupplier current, Receipt receipt) throws IOException {
        check(!password.isEmpty() && password.length() <= 512);
        return transfer(passwordLogin(password, current), id, payload, resume, current, receipt);
    }

    public interface Receiver {
        void received(long offset, byte[] data, int length) throws IOException;
    }

    /**
     * Read only the missing suffix of an acknowledged copy. Nothing here checks the bytes themselves: the caller must
     * match the complete file, including the prefix it kept, with the receipt's SHA-256 before using any of it.
     */
    public void retrieve(String password, String id, long size, long offset, BooleanSupplier current,
                         Receiver receiver) throws IOException {
        check(!password.isEmpty() && password.length() <= 512);
        retrieve(passwordLogin(password, current), id, size, offset, current, receiver);
    }

    void retrieve(Login login, String id, long size, long offset, BooleanSupplier current,
                  Receiver receiver) throws IOException {
        check(expectedOwner > 0 && id.matches("[a-f0-9]{32}") && size > 0 && size <= MAX_SIZE &&
                offset >= 0 && offset <= size);
        try (SSHClient ssh = connect(login, current);
             SFTPClient sftp = ssh.newSFTPClient()) {
            int uid = inspect(sftp);
            String path = root + "/copy-" + id + ".bin";
            check(current.getAsBoolean() && regular(sftp.lstat(path), uid) == size);
            try (RemoteFile file = sftp.open(path, EnumSet.of(READ))) {
                check(regular(file.fetchAttributes(), uid) == size);
                read(file, offset, size, size > SMALL, current, receiver);
                check(current.getAsBoolean() && regular(file.fetchAttributes(), uid) == size);
            }
        }
    }

    /** This path never creates a stage or retries a missing delivery. */
    public boolean readBack(String password, String id, byte[] bytes, BooleanSupplier current) throws IOException {
        return readBack(password, id, bytes.length, hex(sha256Digest().digest(bytes)), current);
    }

    public boolean readBack(String password, String id, long size, String sha256, BooleanSupplier current)
            throws IOException {
        check(!password.isEmpty() && password.length() <= 512 && id.matches("[a-f0-9]{32}") &&
                size > 0 && size <= MAX_SIZE);
        try (SSHClient ssh = connect(passwordLogin(password, current), current);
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
        return progress(password, id, Payload.of(bytes), attempts, current);
    }

    public Progress progress(String password, String id, Payload payload, String[] attempts, BooleanSupplier current)
            throws IOException {
        check(!password.isEmpty() && password.length() <= 512 && id.matches("[a-f0-9]{32}") &&
                payload.size > 0 && payload.size <= MAX_SIZE && attempts.length <= MAX_ATTEMPTS);
        try (SSHClient ssh = connect(passwordLogin(password, current), current);
             SFTPClient sftp = ssh.newSFTPClient()) {
            int uid = inspect(sftp);
            check(current.getAsBoolean());
            String target = root + "/copy-" + id + ".bin";
            boolean published = exists(sftp, target);
            Stage selected = published ? new Stage(target, payload.size) : longest(sftp, uid, id, attempts, current);
            check(selected.size <= payload.size && regular(sftp.lstat(selected.path), uid) == selected.size &&
                    current.getAsBoolean());
            long matched = published ? selected.size : settled(selected.size, payload.size);
            try (RemoteFile file = sftp.open(selected.path, EnumSet.of(READ))) {
                check(regular(file.fetchAttributes(), uid) == selected.size);
                comparePrefix(file, payload, matched, selected.size, current);
            }
            check(current.getAsBoolean() && inspect(sftp) == uid && exists(sftp, target) == published &&
                    regular(sftp.lstat(selected.path), uid) == selected.size && current.getAsBoolean());
            return new Progress(matched, published);
        }
    }

    boolean transfer(Login login, String id, byte[] bytes, boolean resume,
                     BooleanSupplier current, Receipt receipt) throws IOException {
        return transfer(login, id, Payload.of(bytes), resume, current, receipt);
    }

    boolean transfer(Login login, String id, Payload payload, boolean resume,
                     BooleanSupplier current, Receipt receipt) throws IOException {
        long total = payload.size;
        check(id.matches("[a-f0-9]{32}") && total > 0 && total <= MAX_SIZE);
        String stage = root + "/.chunks-" + id + ".part";
        String target = root + "/copy-" + id + ".bin";
        int uid;
        // Closed before the final read: idle behind a NAT for minutes, its close could fail a good delivery.
        try (SSHClient ssh = connect(login, current); SFTPClient sftp = ssh.newSFTPClient()) {
            uid = inspect(sftp);
            if (exists(sftp, target)) {
                check(resume);
            } else {
                check(current.getAsBoolean());
                checkSpace(sftp.getSFTPEngine(), total);
                String output = stage;
                if (resume) {
                    // No inode binding in v3. A replaced stage (including a hard link) must
                    // never be reopened for writing or renamed, even after a full prefix match.
                    String[] attempts = receipt.previousAttempts();
                    check(attempts.length < MAX_ATTEMPTS);
                    Stage longest = longest(sftp, uid, id, attempts, current);
                    long size = settled(longest.size, total);
                    String attempt = UUID.randomUUID().toString().replace("-", "");
                    output = root + "/.chunks-" + id + "-" + attempt + ".part";
                    try (CopyHandle old = open(sftp, longest.path, false)) {
                        check(longest.size == regular(old.fetchAttributes(), uid) && longest.size <= total);
                        String prefix = comparePrefix(old, payload, size, longest.size, current);
                        check(current.getAsBoolean());
                        receipt.beforeResume(attempt);
                        check(inspect(sftp) == uid && current.getAsBoolean());
                        try (CopyHandle fresh = open(sftp, output, true)) {
                            check(regular(fresh.fetchAttributes(), uid) == 0 && inspect(sftp) == uid);
                            receipt.resumeCreated(uid);
                            check(current.getAsBoolean());
                            for (long at = 0; at < size; at += COPY_STEP) {
                                check(current.getAsBoolean());
                                old.copyRange(fresh, at, Math.min(COPY_STEP, size - at));
                            }
                            check(prefix.equals(hash(fresh, size, total > SMALL, current, ignored -> {})));
                            receipt.progress(Phase.PREFIX, size);
                            writeTail(fresh, payload, size, current, receipt);
                        }
                    }
                } else {
                    receipt.beforeCreate();
                    check(inspect(sftp) == uid && current.getAsBoolean());
                    try (CopyHandle file = open(sftp, stage, true)) {
                        check(regular(file.fetchAttributes(), uid) == 0 && inspect(sftp) == uid);
                        receipt.created(uid);
                        writeTail(file, payload, 0, current, receipt);
                    }
                }
                verify(sftp, output, uid, total, payload.sha256, current, n -> receipt.progress(Phase.STAGE_CHECK, n));
                check(inspect(sftp) == uid && !exists(sftp, target) && current.getAsBoolean());
                // Ordinary v3 RENAME only. The OpenSSH POSIX extension would replace bystanders.
                sftp.rename(output, target);
            }
        }
        check(current.getAsBoolean());
        try (SSHClient reader = connect(login, current); SFTPClient remote = reader.newSFTPClient()) {
            check(inspect(remote) == uid && (resume || !exists(remote, stage)));
            verify(remote, target, uid, total, payload.sha256, current, n -> receipt.progress(Phase.FINAL_CHECK, n));
            return current.getAsBoolean();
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

    /** The payload stream must already stand at [offset]. After an interrupted write only the settled part is a plain prefix. */
    private static void writeTail(RemoteFile file, Payload payload, long offset, BooleanSupplier current, Receipt receipt)
            throws IOException {
        boolean large = payload.size > SMALL;
        byte[] block = new byte[large ? LARGE_BLOCK : BLOCK];
        long start = offset;
        // Not closed on failure: closing would wait for replies to blocks that may never be answered.
        RemoteFile.RemoteFileOutputStream output = file.new RemoteFileOutputStream(offset, large ? IN_FLIGHT : 0);
        while (offset < payload.size) {
            int count = (int) Math.min(block.length, payload.size - offset);
            readFully(payload.stream, block, count);
            check((large || file.length() == offset) && current.getAsBoolean());
            output.write(block, 0, count);
            if (!large) output.flush();
            offset += count;
            receipt.progress(Phase.WRITE, offset - start);
        }
        output.flush();
        check(file.length() == payload.size);
    }

    private static void readFully(InputStream stream, byte[] into, int count) throws IOException {
        for (int filled = 0; filled < count;) {
            int read = stream.read(into, filled, count - filled);
            check(read > 0);
            filled += read;
        }
    }

    // SSHJ exposes extended requests and protected file handles, but no copy-data wrapper.
    private static final class CopyHandle extends RemoteFile {
        CopyHandle(SFTPEngine engine, String path, byte[] handle) {
            super(engine, path, handle);
        }

        void copyRange(CopyHandle destination, long offset, long length) throws IOException {
            Request request = requester.newExtendedRequest("copy-data").putString(handle)
                    .putUInt64(offset).putUInt64(length).putString(destination.handle).putUInt64(offset);
            requester.request(request).retrieve(requester.getTimeoutMs(), TimeUnit.MILLISECONDS)
                    .ensureStatusPacketIsOK();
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

    private static void verify(SFTPClient sftp, String path, int uid, long size, String sha256, BooleanSupplier current,
                               java.util.function.LongConsumer progress) throws IOException {
        check(regular(sftp.lstat(path), uid) == size);
        try (RemoteFile file = sftp.open(path, EnumSet.of(READ))) {
            check(regular(file.fetchAttributes(), uid) == size);
            check(sha256.equals(hash(file, size, size > SMALL, current, progress)));
        }
    }

    /** SHA-256 of a file that must hold exactly [length] bytes. */
    private static String hash(RemoteFile file, long length, boolean large, BooleanSupplier current,
                               java.util.function.LongConsumer progress) throws IOException {
        MessageDigest digest = sha256Digest();
        read(file, 0, length, large, current, (offset, block, count) -> {
            digest.update(block, 0, count);
            progress.accept(offset + count);
        });
        check(file.read(length, new byte[1], 0, 1) == -1 && file.length() == length);
        return hex(digest.digest());
    }

    /**
     * The part of an unfinished stage whose writes were all answered. When one write of a large file is refused,
     * later ones already sent may still have landed past it, so that much of the end is sent again.
     */
    private static long settled(long size, long total) {
        return total <= SMALL ? size : Math.max(0, size - (IN_FLIGHT + 2L) * LARGE_BLOCK);
    }

    /** Matches [length] of a [size]-byte remote partial with the payload, which then stands at [length]; returns that prefix's SHA-256. */
    private static String comparePrefix(RemoteFile file, Payload payload, long length, long size, BooleanSupplier current)
            throws IOException {
        MessageDigest digest = sha256Digest();
        byte[] expected = new byte[LARGE_BLOCK];
        read(file, 0, length, payload.size > SMALL, current, (offset, block, count) -> {
            readFully(payload.stream, expected, count);
            for (int i = 0; i < count; i++) check(block[i] == expected[i]);
            digest.update(block, 0, count);
        });
        check(file.read(size, new byte[1], 0, 1) == -1 && file.length() == size);
        return hex(digest.digest());
    }

    private static void read(RemoteFile file, long offset, long end, boolean large, BooleanSupplier current,
                             Receiver receiver) throws IOException {
        byte[] block = new byte[large ? LARGE_BLOCK : BLOCK];
        // Requests reach past the end only as far as the server answers with end of file.
        InputStream ahead = large && offset < end
                ? file.new ReadAheadRemoteFileInputStream(IN_FLIGHT, offset, end - offset) : null;
        while (offset < end) {
            check(current.getAsBoolean());
            int want = (int) Math.min(block.length, end - offset);
            int count = ahead == null ? file.read(offset, block, 0, want) : ahead.read(block, 0, want);
            check(count > 0 && count <= want && current.getAsBoolean());
            receiver.received(offset, block, count);
            offset += count;
        }
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String hex(byte[] digest) {
        StringBuilder text = new StringBuilder(digest.length * 2);
        for (byte value : digest) text.append(Character.forDigit((value >> 4) & 15, 16)).append(Character.forDigit(value & 15, 16));
        return text.toString();
    }

    private static void check(boolean condition) throws IOException {
        if (!condition) throw new IOException("SFTP delivery needs review");
    }
}
