package io.github.gamesbyian.chunks.unrarprobe;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.IOException;
import java.security.MessageDigest;

/** Disposable isolated-UID witness for fixed synthetic fixtures. */
public final class IsolatedInputService extends Service {
    static final String INTERFACE = "chunks.synthetic.isolated.input.v1";
    static final int CHECK = IBinder.FIRST_CALL_TRANSACTION;
    static final int DECODE = CHECK + 1;
    static final int CANCEL = DECODE + 1;
    static final int DECODE_TO_STAGE = CANCEL + 1;
    static final int STALL_FOR_TIMEOUT = 1, STALL_FOR_CANCEL = 2, STALL_FOR_CPU = 3, STALL_FOR_MEMORY = 4;
    static final int LIMIT_ADDRESS_SPACE = 5, STALL_FOR_KERNEL_CPU = 6;
    private static final long DECODE_TIMEOUT_MS = 15_000, STALL_TIMEOUT_MS = 4_000;
    private static final long CPU_BUDGET_MS = 5_000, STALL_CPU_BUDGET_MS = 1_000;
    static final long STALL_RESIDENT_GROWTH_KIB = 32 * 1024;
    private static native byte[] decodeRoster(int kind, int budget, int[] fds, int ready, int release, int mode);
    private static native String decodeStage(int kind, int budget, int[] fds, int outputFd);
    private static native String decodeGenericStage(boolean legacy, int budget, int[] fds, int outputFd);
    private final WorkerDeadline watchdog = new WorkerDeadline();
    static final int MAX_BYTES = 1024 * 1024;
    // Linux fcntl seal commands and all four basic seals, not Android API fields.
    static final int ADD_SEALS = 1033, GET_SEALS = 1034, ALL_SEALS = 15;
    static final int PATH_EACCES = 1, PATH_EPERM = 2, PATH_ENOENT = 3, PATH_ENOTDIR = 4;

    static String pathDisposition(int code) {
        switch (code) {
            case PATH_EACCES: return "eacces";
            case PATH_EPERM: return "eperm";
            case PATH_ENOENT: return "enoent";
            case PATH_ENOTDIR: return "enotdir";
            default: throw new IllegalArgumentException("unknown path disposition");
        }
    }

    // Fixed control paths only; do not let a caller choose a probe target.
    // The isolated UID must be capable of opening a known existing path,
    // and distinguish a non-directory child from an accessible regular file.
    private static void pathControls() throws Exception {
        java.io.FileDescriptor control = Os.open("/proc/self/status",
            OsConstants.O_RDONLY | OsConstants.O_CLOEXEC, 0);
        try {
            byte[] prefix = new byte[5];
            int offset = 0;
            while (offset < prefix.length) {
                int n = Os.read(control, prefix, offset, prefix.length - offset);
                if (n <= 0) throw new IOException("short positive control");
                offset += n;
            }
            if (!"Name:".equals(new String(prefix, java.nio.charset.StandardCharsets.US_ASCII)))
                throw new IOException("wrong positive control");
        } finally { Os.close(control); }
        try {
            java.io.FileDescriptor unexpected = Os.open("/proc/self/status/chunks-synthetic-absent",
                OsConstants.O_RDONLY | OsConstants.O_CLOEXEC, 0);
            Os.close(unexpected);
            throw new IOException("negative control opened");
        } catch (ErrnoException denied) {
            if (denied.errno != OsConstants.ENOTDIR) throw denied;
        }
    }

    private final Binder endpoint = new Binder() {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code == DECODE || code == DECODE_TO_STAGE) return decode(data, reply, code == DECODE_TO_STAGE);
            if (code == CANCEL) {
                data.enforceInterface(INTERFACE);
                long attempt = data.readLong();
                boolean aborted = data.dataAvail() == 0 && watchdog.abort(attempt);
                if (reply != null) { reply.writeNoException(); reply.writeInt(aborted ? 1 : 0); }
                return true;
            }
            if (code != CHECK) return false;
            data.enforceInterface(INTERFACE);
            // Only a test-owned synthetic private sentinel path, for denial
            // observation. Production protocol will have NO path field.
            String sentinel = data.readString();
            int expectedSize = data.readInt();
            boolean sealed = data.readInt() == 1;
            ParcelFileDescriptor input = data.readInt() == 1 ?
                ParcelFileDescriptor.CREATOR.createFromParcel(data) : null;
            String stage = "request";
            try {
                // Explicit user-0 fixture aliases only; isolated ApplicationInfo
                // need not report the same lexical dataDir as the parent.
                if (sentinel == null || !sentinel.matches(
                    "/data/(user/0|data)/io[.]github[.]gamesbyian[.]chunks[.]unrarprobe/cache/isolation-[0-9]+[.]bin") ||
                        expectedSize <= 0 || expectedSize > MAX_BYTES || input == null)
                    throw new IOException("invalid fixture request");
                stage = "path_controls";
                pathControls();
                stage = "private_path";
                int disposition = 0;
                try {
                    java.io.FileDescriptor probe = Os.open(sentinel, OsConstants.O_RDONLY | OsConstants.O_CLOEXEC, 0);
                    // Successful open is a distinct failure even if close fails.
                    stage = "unexpected_access";
                    Os.close(probe);
                    throw new IOException("parent private path accessible");
                } catch (ErrnoException denied) {
                    if (!"private_path".equals(stage)) throw denied;
                    if (denied.errno == OsConstants.EACCES) disposition = PATH_EACCES;
                    else if (denied.errno == OsConstants.EPERM) disposition = PATH_EPERM;
                    else if (denied.errno == OsConstants.ENOENT) disposition = PATH_ENOENT;
                    else if (denied.errno == OsConstants.ENOTDIR) disposition = PATH_ENOTDIR;
                    else throw denied;
                }
                if (disposition == 0) throw new IOException("unclassified private path");
                stage = "stat";
                android.system.StructStat stat = Os.fstat(input.getFileDescriptor());
                stage = "identity";
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 0 ||
                        stat.st_size != expectedSize)
                    throw new IOException("not exact anonymous regular input");
                stage = "flags";
                int access = Os.fcntlInt(input.getFileDescriptor(), OsConstants.F_GETFL, 0);
                boolean readOnly = (access & OsConstants.O_ACCMODE) == OsConstants.O_RDONLY;
                if (!readOnly) throw new IOException("writable input refused");
                stage = "seals";
                if (sealed && (Os.fcntlInt(input.getFileDescriptor(), GET_SEALS, 0) & ALL_SEALS) != ALL_SEALS)
                    throw new IOException("unsealed memory input");
                stage = "write_refusal";
                // Test only the synthetic input. An ordinary read-only FD
                // must reject direct writes and not permit a writable reopen.
                try {
                    Os.pwrite(input.getFileDescriptor(), new byte[]{0}, 0, 1, 0);
                    throw new IOException("input write unexpectedly succeeded");
                } catch (ErrnoException denied) {
                    if (denied.errno != OsConstants.EBADF && denied.errno != OsConstants.EACCES &&
                        denied.errno != OsConstants.EPERM) throw denied;
                }
                if (!sealed) {
                    stage = "writable_reopen";
                    try {
                        java.io.FileDescriptor reopened = Os.open("/proc/self/fd/" + input.getFd(),
                            OsConstants.O_RDWR | OsConstants.O_CLOEXEC, 0);
                        Os.close(reopened);
                        throw new IOException("disk input writable reopen succeeded");
                    } catch (ErrnoException denied) {
                        if (denied.errno != OsConstants.EACCES && denied.errno != OsConstants.EPERM)
                            throw denied;
                    }
                }
                stage = "read";
                // pread avoids shared cursor assumptions across Binder dup.
                byte[] bytes = new byte[expectedSize];
                int offset = 0;
                while (offset < bytes.length) {
                    int count = Os.pread(input.getFileDescriptor(), bytes, offset,
                                         bytes.length - offset, offset);
                    if (count <= 0) throw new IOException("short anonymous input");
                    offset += count;
                }
                stage = "digest";
                StringBuilder hash = new StringBuilder();
                for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes))
                    hash.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
                reply.writeNoException();
                reply.writeInt(Process.myUid());
                reply.writeInt(Process.myPid());
                reply.writeInt(1);
                reply.writeInt(disposition);
                reply.writeString(hash.toString());
            } catch (Exception refused) {
                // Fixed reason; no exception paths or descriptors escape.
                reply.setDataPosition(0);
                // Fixed stages and errno classes only. Keep the established
                // disk-carrier access_denied disposition for stat/flags/read.
                String reason = "other";
                if (refused instanceof ErrnoException) {
                    int errno = ((ErrnoException) refused).errno;
                    if (errno == OsConstants.EACCES || errno == OsConstants.EPERM) {
                        reason = ("private_path".equals(stage) || "path_controls".equals(stage))
                            ? (errno == OsConstants.EACCES ? "eacces" : "eperm") : "access_denied";
                    } else if (errno == OsConstants.ENOENT) reason = "enoent";
                    else if (errno == OsConstants.ENOTDIR) reason = "enotdir";
                }
                reply.writeException(new IllegalArgumentException("isolated input refused:" + stage + ":" + reason));
            } finally {
                if (input != null) try { input.close(); } catch (IOException ignored) {}
            }
            return true;
        }
    };
    // The same isolated process, but a distinct path-free synthetic request.
    // Serialize native access because the experimental roster is process-local.
    private boolean decode(Parcel data, Parcel reply, boolean toStage) {
        ParcelFileDescriptor[] pins = new ParcelFileDescriptor[32];
        ParcelFileDescriptor ready = null, release = null, stage = null;
        long attempt = 0;
        boolean admitted = false;
        try {
            data.enforceInterface(INTERFACE);
            attempt = data.readLong();
            int mode = data.readInt();
            int kind = data.readInt(), budget = data.readInt(), count = data.readInt();
            boolean generic = kind == 6 || kind == 7;
            int expectedBytes = kind == 0 ? 1048 : kind >= 4 ? 115328 : 207050;
            if (generic) {
                if (!toStage || mode != 0 || count < 2 || count > 32 ||
                    budget <= 0 || budget > 16 * 1024 * 1024)
                    throw new IOException("generic request");
            } else {
                if ((toStage && (kind < 3 || mode != 0)) || (!toStage && kind >= 4))
                    throw new IOException("stage fixture");
                if (mode < 0 || mode > STALL_FOR_KERNEL_CPU || (mode != 0 && (kind != 0 || budget != 1048)) ||
                    kind < 0 || kind > 5 || count != (kind == 0 ? 2 : 3) ||
                    (budget != expectedBytes && budget != expectedBytes - 1))
                    throw new IOException("request");
            }
            // Synthetic kernel CPU test must distinguish kernel death from watchdog death.
            // The hard CPU limit is unchanged; give the observation its own wall budget.
            admitted = watchdog.begin(attempt, mode == STALL_FOR_TIMEOUT ? STALL_TIMEOUT_MS :
                mode == STALL_FOR_KERNEL_CPU ? 30_000 : DECODE_TIMEOUT_MS);
            if (!admitted) {
                reply.writeException(new IllegalStateException("isolated worker already active or stale request"));
                return true;
            }
            if (mode != 0) {
                ready = readPipe(data, OsConstants.O_WRONLY);
                release = readPipe(data, OsConstants.O_RDONLY);
            }
            int[] fds = new int[count];
            long aggregate = 0;
            for (int i = 0; i < count; ++i) {
                int length = data.readInt();
                if (length == 0) { fds[i] = -1; continue; }
                if (length < 0 || length > (generic ? 128 * MAX_BYTES : MAX_BYTES)) throw new IOException("length");
                aggregate += length;
                if (aggregate > (generic ? 128L : 3L) * MAX_BYTES) throw new IOException("aggregate");
                pins[i] = ParcelFileDescriptor.CREATOR.createFromParcel(data);
                java.io.FileDescriptor fd = pins[i].getFileDescriptor();
                android.system.StructStat stat = Os.fstat(fd);
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 0 ||
                    stat.st_size != length ||
                    (Os.fcntlInt(fd, OsConstants.F_GETFL, 0) & OsConstants.O_ACCMODE) != OsConstants.O_RDONLY)
                    throw new IOException("carrier identity");
                // Synthetic disk carrier only; verify it cannot be reopened
                // writable from this isolated UID. No original source path.
                try {
                    java.io.FileDescriptor write = Os.open("/proc/self/fd/" + pins[i].getFd(),
                        OsConstants.O_RDWR | OsConstants.O_CLOEXEC, 0);
                    Os.close(write);
                    throw new IOException("writable reopen");
                } catch (ErrnoException denied) {
                    if (denied.errno != OsConstants.EACCES && denied.errno != OsConstants.EPERM) throw denied;
                }
                fds[i] = pins[i].getFd();
            }
            if (toStage) stage = ParcelFileDescriptor.CREATOR.createFromParcel(data);
            if (data.dataAvail() != 0) throw new IOException("trailing request");
            final java.io.FileDescriptor cpuSignal = mode == STALL_FOR_CPU ? ready.getFileDescriptor() : null;
            // Synthetic only: the separate byte proves the watchdog sampled
            // the CPU threshold before termination, not just Binder death.
            Runnable signalCpuLimit = cpuSignal == null ? null : () -> {
                try {
                    if (Os.write(cpuSignal, new byte[]{2}, 0, 1) != 1)
                        throw new IOException("short CPU witness");
                } catch (Exception failure) {
                    throw new IllegalStateException("CPU witness failed", failure);
                }
            };
            if (mode != STALL_FOR_KERNEL_CPU && !watchdog.limitCpu(attempt, mode == STALL_FOR_CPU ? STALL_CPU_BUDGET_MS : CPU_BUDGET_MS,
                    signalCpuLimit)) throw new IOException("CPU watchdog admission");
            System.loadLibrary("chunks_unrar_fd_probe");
            if (mode == STALL_FOR_MEMORY) {
                final java.io.FileDescriptor signal = ready.getFileDescriptor();
                if (!watchdog.limitResidentGrowth(attempt, STALL_RESIDENT_GROWTH_KIB, () -> {
                    try {
                        if (Os.write(signal, new byte[]{3}, 0, 1) != 1)
                            throw new IOException("short memory witness");
                    } catch (Exception failure) {
                        throw new IllegalStateException("memory witness failed", failure);
                    }
                })) throw new IOException("resident watchdog admission");
            }
            int stageBytes = 0;
            String manifest = null;
            byte[] bytes = null;
            if (toStage) {
                if (generic) {
                    java.io.FileDescriptor fd = stage.getFileDescriptor();
                    android.system.StructStat stat = Os.fstat(fd);
                    int flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0);
                    if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 0 || stat.st_size != 0 ||
                        (flags & OsConstants.O_ACCMODE) != OsConstants.O_WRONLY ||
                        (flags & OsConstants.O_APPEND) != 0) throw new IOException("generic sink");
                    manifest = decodeGenericStage(kind == 7, budget, fds, stage.getFd());
                } else manifest = decodeStage(kind, budget, fds, stage.getFd());
                if (manifest != null) {
                    long size = Os.fstat(stage.getFileDescriptor()).st_size;
                    if (manifest.isEmpty() || manifest.length() > 4096 || (!generic && size != expectedBytes) || size < 0 || size > budget)
                        throw new IOException("stage output bound");
                    stageBytes = (int) size;
                }
            } else {
                bytes = decodeRoster(kind, budget, fds,
                    ready == null ? -1 : ready.getFd(), release == null ? -1 : release.getFd(), mode);
                if (bytes != null && (bytes.length != expectedBytes || bytes.length > budget))
                    throw new IOException("output bound");
            }
            reply.writeNoException();
            reply.writeInt(Process.myUid());
            reply.writeInt(Process.myPid());
            if (toStage) {
                reply.writeInt(stageBytes);
                reply.writeString(manifest);
            } else reply.writeByteArray(bytes);
        } catch (Exception failure) {
            reply.setDataPosition(0);
            reply.writeException(new IllegalStateException("isolated decode request failed: " +
                failure.getClass().getSimpleName()));
        } finally {
            for (ParcelFileDescriptor pin : pins) closePin(pin);
            closePin(ready);
            closePin(release);
            closePin(stage);
            if (admitted) watchdog.complete(attempt);
        }
        return true;
    }

    private static ParcelFileDescriptor readPipe(Parcel data, int access) throws Exception {
        ParcelFileDescriptor pin = ParcelFileDescriptor.CREATOR.createFromParcel(data);
        boolean valid = false;
        try {
            java.io.FileDescriptor fd = pin.getFileDescriptor();
            valid = OsConstants.S_ISFIFO(Os.fstat(fd).st_mode) &&
                (Os.fcntlInt(fd, OsConstants.F_GETFL, 0) & OsConstants.O_ACCMODE) == access;
            if (!valid) throw new IOException("invalid synthetic barrier pipe");
            return pin;
        } finally {
            if (!valid) closePin(pin);
        }
    }

    private static void closePin(ParcelFileDescriptor pin) {
        if (pin != null) try { pin.close(); } catch (IOException ignored) {}
    }

    @Override public void onDestroy() {
        watchdog.close();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return endpoint; }
}
