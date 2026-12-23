package io.github.gamesbyian.chunks.storage;

import java.io.IOException;
import java.net.URI;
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
        default void progress(Phase phase, int count) {}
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
        check(!password.isEmpty() && password.length() <= 512);
        return transfer(passwordLogin(password, current), id, bytes, resume, current, receipt);
    }

    public interface Receiver {
        void verified(int offset, byte[] data, int length) throws IOException;
    }

    /** Read only the missing suffix of an acknowledged copy. The caller verifies its private prefix. */
    public void retrieve(String password, String id, byte[] expected, int offset, BooleanSupplier current,
                         Receiver receiver) throws IOException {
        check(expectedOwner > 0 && !password.isEmpty() && password.length() <= 512 &&
                id.matches("[a-f0-9]{32}") && expected.length > 0 && expected.length <= 8388608 &&
                offset >= 0 && offset <= expected.length);
        try (SSHClient ssh = connect(passwordLogin(password, current), current);
             SFTPClient sftp = ssh.newSFTPClient()) {
            int uid = inspect(sftp);
            String path = root + "/copy-" + id + ".bin";
            check(current.getAsBoolean() && regular(sftp.lstat(path), uid) == expected.length);
            try (RemoteFile file = sftp.open(path, EnumSet.of(READ))) {
                check(regular(file.fetchAttributes(), uid) == expected.length);
                byte[] block = new byte[16384];
                while (offset < expected.length) {
                    check(current.getAsBoolean());
                    int count = file.read(offset, block, 0, Math.min(block.length, expected.length - offset));
                    check(count > 0 && count <= expected.length - offset);
                    for (int i = 0; i < count; i++) check(expected[offset + i] == block[i]);
                    check(current.getAsBoolean());
                    receiver.verified(offset, block, count);
                    offset += count;
                }
                check(current.getAsBoolean() && regular(file.fetchAttributes(), uid) == expected.length);
            }
        }
    }

    /** This path never creates a stage or retries a missing delivery. */
    public boolean readBack(String password, String id, byte[] bytes, BooleanSupplier current) throws IOException {
        check(!password.isEmpty() && password.length() <= 512 && id.matches("[a-f0-9]{32}") &&
                bytes.length > 0 && bytes.length <= 8388608);
        try (SSHClient ssh = connect(passwordLogin(password, current), current);
             SFTPClient sftp = ssh.newSFTPClient()) {
            int uid = inspect(sftp);
            check(current.getAsBoolean());
            verify(sftp, root + "/copy-" + id + ".bin", uid, bytes, current);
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
        check(!password.isEmpty() && password.length() <= 512 && id.matches("[a-f0-9]{32}") &&
                bytes.length > 0 && bytes.length <= 8388608 && attempts.length <= MAX_ATTEMPTS);
        try (SSHClient ssh = connect(passwordLogin(password, current), current);
             SFTPClient sftp = ssh.newSFTPClient()) {
            int uid = inspect(sftp);
            check(current.getAsBoolean());
            String target = root + "/copy-" + id + ".bin";
            boolean published = exists(sftp, target);
            Stage selected = published ? new Stage(target, bytes.length) : longest(sftp, uid, id, attempts, current);
            check(selected.size <= bytes.length && regular(sftp.lstat(selected.path), uid) == selected.size &&
                    current.getAsBoolean());
            try (RemoteFile file = sftp.open(selected.path, EnumSet.of(READ))) {
                check(regular(file.fetchAttributes(), uid) == selected.size);
                compare(file, bytes, (int) selected.size, current);
            }
            check(current.getAsBoolean() && inspect(sftp) == uid && exists(sftp, target) == published &&
                    regular(sftp.lstat(selected.path), uid) == selected.size && current.getAsBoolean());
            return new Progress(selected.size, published);
        }
    }

    boolean transfer(Login login, String id, byte[] bytes, boolean resume,
                     BooleanSupplier current, Receipt receipt) throws IOException {
        check(id.matches("[a-f0-9]{32}") && bytes.length > 0 && bytes.length <= 8388608);
        String stage = root + "/.chunks-" + id + ".part";
        String target = root + "/copy-" + id + ".bin";
        try (SSHClient ssh = connect(login, current); SFTPClient sftp = ssh.newSFTPClient()) {
            int uid = inspect(sftp);
            if (exists(sftp, target)) {
                check(resume);
            } else {
                check(current.getAsBoolean());
                checkSpace(sftp.getSFTPEngine(), bytes.length);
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
                        check(size == regular(old.fetchAttributes(), uid) && size <= bytes.length);
                        compare(old, bytes, (int) size, current);
                        check(current.getAsBoolean());
                        receipt.beforeResume(attempt);
                        check(inspect(sftp) == uid && current.getAsBoolean());
                        try (CopyHandle fresh = open(sftp, output, true)) {
                            check(regular(fresh.fetchAttributes(), uid) == 0 && inspect(sftp) == uid);
                            receipt.resumeCreated(uid);
                            check(current.getAsBoolean());
                            if (size > 0) old.copyPrefix(fresh, size);
                            compare(fresh, bytes, (int) size, current);
                            receipt.progress(Phase.PREFIX, (int) size);
                            writeTail(fresh, bytes, (int) size, current, receipt);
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
                verify(sftp, output, uid, bytes, current, n -> receipt.progress(Phase.STAGE_CHECK, n));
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

    private static void writeTail(RemoteFile file, byte[] bytes, int offset, BooleanSupplier current, Receipt receipt)
            throws IOException {
        int start = offset;
        while (offset < bytes.length) {
            int count = Math.min(16384, bytes.length - offset);
            check(file.length() == offset && current.getAsBoolean());
            file.write(offset, bytes, offset, count);
            offset += count;
            receipt.progress(Phase.WRITE, offset - start);
        }
    }

    // SSHJ exposes extended requests and protected file handles, but no copy-data wrapper.
    private static final class CopyHandle extends RemoteFile {
        CopyHandle(SFTPEngine engine, String path, byte[] handle) {
            super(engine, path, handle);
        }

        void copyPrefix(CopyHandle destination, long length) throws IOException {
            Request request = requester.newExtendedRequest("copy-data").putString(handle)
                    .putUInt64(0).putUInt64(length).putString(destination.handle).putUInt64(0);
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

    private static void verify(SFTPClient sftp, String path, int uid, byte[] bytes,
                               BooleanSupplier current) throws IOException {
        verify(sftp, path, uid, bytes, current, ignored -> {});
    }

    private static void verify(SFTPClient sftp, String path, int uid, byte[] bytes, BooleanSupplier current,
                               java.util.function.IntConsumer progress) throws IOException {
        check(regular(sftp.lstat(path), uid) == bytes.length);
        try (RemoteFile file = sftp.open(path, EnumSet.of(READ))) {
            check(regular(file.fetchAttributes(), uid) == bytes.length);
            compare(file, bytes, bytes.length, current, progress);
        }
    }

    private static void compare(RemoteFile file, byte[] bytes, int length, BooleanSupplier current) throws IOException {
        compare(file, bytes, length, current, ignored -> {});
    }

    private static void compare(RemoteFile file, byte[] bytes, int length, BooleanSupplier current,
                                java.util.function.IntConsumer progress) throws IOException {
        byte[] buffer = new byte[16384];
        for (int offset = 0; offset < length;) {
            check(current.getAsBoolean());
            int count = file.read(offset, buffer, 0, Math.min(buffer.length, length - offset));
            check(count > 0 && count <= length - offset);
            for (int i = 0; i < count; i++) check(buffer[i] == bytes[offset + i]);
            offset += count;
            progress.accept(offset);
        }
        check(file.read(length, buffer, 0, 1) == -1 && file.length() == length);
    }

    private static void check(boolean condition) throws IOException {
        if (!condition) throw new IOException("SFTP delivery needs review");
    }
}
