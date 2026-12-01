package io.github.gamesbyian.chunks.unrarprobe;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.DeadObjectException;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.system.StructStat;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;

/** Exercise real Binder descriptor transfer to an isolated UID. */
final class IsolatedInputWitness {
    private static final AtomicLong attempts = new AtomicLong();

    private static void require(boolean b, String message) {
        if (!b) throw new AssertionError(message);
    }
    private static String digest(byte[] data) throws Exception {
        return hex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static String hex(byte[] digest) {
        StringBuilder text = new StringBuilder();
        for (byte b : digest)
            text.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        return text.toString();
    }

    // Own exactly one binding per worker generation. Rebinding explicitly
    // after observed death avoids depending on Android's crash-restart backoff
    // or a callback queued for a previous ServiceConnection.
    private static final class WorkerBinding implements AutoCloseable {
        private final Context context;
        private final ArrayBlockingQueue<IBinder> ready = new ArrayBlockingQueue<>(1);
        private final ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                ready.offer(binder);
            }
            @Override public void onServiceDisconnected(ComponentName name) {}
        };
        private boolean bound;

        WorkerBinding(Context context) { this.context = context; }

        IBinder connect() throws Exception {
            require(!bound, "worker binding already owned");
            bound = context.bindService(new Intent(context, IsolatedInputService.class),
                    connection, Context.BIND_AUTO_CREATE);
            require(bound, "isolated service bind refused");
            IBinder service = ready.poll(15, TimeUnit.SECONDS);
            require(service != null && service.isBinderAlive(), "isolated service bind timeout or dead Binder");
            return service;
        }

        @Override public void close() {
            if (bound) {
                bound = false;
                context.unbindService(connection);
            }
        }
    }

    static void run(Context context, byte[] fixture, StringBuilder receipt) throws Exception {
        File sentinel = Files.createTempFile(context.getCacheDir().toPath(), "isolation-", ".bin").toFile();
        Files.write(sentinel.toPath(), new byte[]{12, 34, 56});
        final byte[] sentinelBefore = new byte[]{12, 34, 56};
        final StructStat sentinelIdentity = Os.lstat(sentinel.getAbsolutePath());
        verifySentinel(sentinel, sentinelIdentity, sentinelBefore);
        WorkerBinding binding = new WorkerBinding(context);
        FileDescriptor writer = null, reader = null;
        try {
            IBinder service = binding.connect();
            // The previous run proved this transport works. Now require the
            // full positive/negative contract on this exact carrier.
            writer = Os.open(context.getCacheDir().getAbsolutePath(),
                    0x410000 | OsConstants.O_RDWR | OsConstants.O_CLOEXEC, 0600);
            reader = readonly(writer, fixture, false);
            Os.close(writer);
            writer = null;
            verifyCarrier(service, sentinel, sentinelIdentity, sentinelBefore, reader, fixture, false, receipt);
            Os.close(reader);
            reader = null;
            receipt.append("CHUNKS_UNRAR_ISOLATED: tmpfile=verified\n");

            // Independently test the sealed memory carrier. Only a classified
            // parent read-only reopen failure AFTER sealing and byte proof is
            // a supported capability limitation. No read-write FD is sent.
            writer = Os.memfd_create("chunks-synthetic-rar", 3);
            try {
                reader = readonly(writer, fixture, true);
            } catch (ReadonlyReopenDenied denied) {
                receipt.append("CHUNKS_UNRAR_ISOLATED: memfd=parent_readonly_reopen_")
                    .append(denied.errnoClass).append(" seals_and_parent_bytes=verified\n");
            }
            Os.close(writer);
            writer = null;
            if (reader != null) {
                verifyCarrier(service, sentinel, sentinelIdentity, sentinelBefore, reader, fixture, true, receipt);
                receipt.append("CHUNKS_UNRAR_ISOLATED: memfd=verified\n");
            }
            verifySentinel(sentinel, sentinelIdentity, sentinelBefore);
            receipt.append("CHUNKS_UNRAR_ISOLATED: PASS\n");
            int pid = decodeCampaign(context, service, receipt);
            decodeOutputCampaign(context, service, pid, receipt, true);
            byte[][] compressed = {fixture, WitnessInstrumentation.asset(context, 1)};
            for (int mode : new int[]{IsolatedInputService.STALL_FOR_TIMEOUT, IsolatedInputService.STALL_FOR_CANCEL, IsolatedInputService.STALL_FOR_CPU, IsolatedInputService.STALL_FOR_MEMORY,
                    IsolatedInputService.LIMIT_ADDRESS_SPACE, IsolatedInputService.STALL_FOR_KERNEL_CPU}) {
                String label = mode == IsolatedInputService.STALL_FOR_TIMEOUT ? "timeout" :
                    mode == IsolatedInputService.STALL_FOR_CANCEL ? "cancel" :
                    mode == IsolatedInputService.STALL_FOR_CPU ? "cpu" :
                    mode == IsolatedInputService.STALL_FOR_MEMORY ? "memory" :
                    mode == IsolatedInputService.LIMIT_ADDRESS_SPACE ? "address_space" : "kernel_cpu";
                decodeCase(context, service, null, 0, "compressed5", label, compressed,
                    1048, false, false, receipt, mode);
                require(!service.isBinderAlive(), "interrupted worker Binder still alive");
                binding.close();
                binding = new WorkerBinding(context);
                service = binding.connect();
                int[] recovered = {-1, -1};
                decodeCase(context, service, recovered, 0, "compressed5", "after_" + label, compressed,
                    1048, true, false, receipt);
                require(recovered[1] != pid, "replacement worker has the terminated PID");
                pid = recovered[1];
                receipt.append("CHUNKS_UNRAR_WORKER: ").append(label)
                    .append(" pre_open_reached=true binder_death=true fresh_pid=true source_bytes=verified\n");
                if (mode == IsolatedInputService.STALL_FOR_CPU)
                    receipt.append("CHUNKS_UNRAR_WORKER: process_cpu_threshold_ms=1000 observed=true\n");
                if (mode == IsolatedInputService.STALL_FOR_MEMORY)
                    receipt.append("CHUNKS_UNRAR_WORKER: resident_growth_threshold_kib=32768 observed=true\n");
                if (mode == IsolatedInputService.LIMIT_ADDRESS_SPACE)
                    receipt.append("CHUNKS_UNRAR_WORKER: address_space_limit_readback=true small_mapping=true " +
                        "oversized_mapping_enomem=true worker_retired=true\n");
                if (mode == IsolatedInputService.STALL_FOR_KERNEL_CPU)
                    receipt.append("CHUNKS_UNRAR_WORKER: kernel_sigxcpu=true binder_death_before_wall=true\n");
            }
            decodeOutputCampaign(context, service, pid, receipt, false);
            verifySentinel(sentinel, sentinelIdentity, sentinelBefore);
        } finally {
            if (reader != null) Os.close(reader);
            if (writer != null) Os.close(writer);
            binding.close();
            // Exclusively created synthetic fixture only.
            Files.deleteIfExists(sentinel.toPath());
        }
    }

    private static int decodeCampaign(Context context, IBinder service, StringBuilder receipt) throws Exception {
        int[] identity = {-1, -1};
        String[] kinds = {"compressed5", "legacy4", "modern4", "modern5"};
        for (int kind = 0; kind < kinds.length; ++kind) {
            byte[][] good = new byte[kind == 0 ? 2 : 3][];
            for (int i = 0; i < good.length; ++i)
                good[i] = kind == 0 ? WitnessInstrumentation.asset(context, i) :
                    WitnessInstrumentation.corpusAsset(context, kind - 1, i);
            int budget = kind == 0 ? 1048 : 207050;
            byte[][] missing = good.clone(); missing[missing.length - 1] = null;
            byte[][] reversed = good.clone();
            for (int i = 0; i < reversed.length; ++i) reversed[i] = good[good.length - 1 - i];
            byte[][] corrupt = good.clone(); corrupt[1] = good[1].clone();
            corrupt[1][corrupt[1].length / 2] ^= 0x40;
            decodeCase(context, service, identity, kind, kinds[kind], "positive", good, budget, true, false, receipt);
            decodeCase(context, service, identity, kind, kinds[kind], "missing_last", missing, budget, false, false, receipt);
            decodeCase(context, service, identity, kind, kinds[kind], "reversed", reversed, budget, false, false, receipt);
            decodeCase(context, service, identity, kind, kinds[kind], "corrupt", corrupt, budget, false, false, receipt);
            decodeCase(context, service, identity, kind, kinds[kind], "duplicate_inode", good, budget, false, true, receipt);
            decodeCase(context, service, identity, kind, kinds[kind], "budget", good, budget - 1, false, false, receipt);
            decodeCase(context, service, identity, kind, kinds[kind], "positive_after_refusals", good, budget, true, false, receipt);
        }
        receipt.append("CHUNKS_UNRAR_ISOLATED_DECODE: PASS formats=4 positives=8 refusals=20 distinct_uid=true\n");
        return identity[1];
    }

    private static void decodeCase(Context context, IBinder service, int[] identity,
                                   int kind, String format, String label, byte[][] inputs,
                                   int budget, boolean positive, boolean duplicate,
                                   StringBuilder receipt) throws Exception {
        decodeCase(context, service, identity, kind, format, label, inputs, budget, positive, duplicate, receipt, 0);
    }

    private static void decodeCase(Context context, IBinder service, int[] identity,
                                   int kind, String format, String label, byte[][] inputs,
                                   int budget, boolean positive, boolean duplicate,
                                   StringBuilder receipt, int mode) throws Exception {
        FileDescriptor[] readers = new FileDescriptor[inputs.length];
        ParcelFileDescriptor[] pins = new ParcelFileDescriptor[inputs.length];
        Parcel request = Parcel.obtain(), response = Parcel.obtain();
        try {
            openDecodeInputs(context, inputs, readers, pins);
            long attempt = attempts.incrementAndGet();
            if (mode != 0) {
                interruptAtNativeOpen(service, attempt, mode, inputs, pins);
                verifyDecodeSources(readers, inputs);
                return;
            }
            writeDecodeRequest(request, attempt, mode, kind, budget, inputs, pins, duplicate, null, null);
            require(service.transact(IsolatedInputService.DECODE, request, response, 0), "decode Binder response");
            response.readException();
            int uid = response.readInt(), pid = response.readInt();
            require(uid != Process.myUid() && pid != Process.myPid() && uid > 0 && pid > 0,
                "decoder process identity");
            if (identity[0] == -1) { identity[0] = uid; identity[1] = pid; }
            require(identity[0] == uid && identity[1] == pid, "decoder process changed unexpectedly");
            byte[] result = response.createByteArray();
            require(response.dataAvail() == 0, "trailing decode reply");
            if (positive) {
                require(result != null && result.length == budget, "decoded length");
                if (kind == 0)
                    require(digest(result).equals("05abc6df769ec4637bcb82ddc1b5514d910d62502b40c1336aa15436405e2696"), "decoded compressed digest");
                else WitnessInstrumentation.verifyCorpusOutput(result);
            } else require(result == null, "unexpected decoded data");
            verifyDecodeSources(readers, inputs);
            receipt.append("CHUNKS_UNRAR_ISOLATED_DECODE: ").append(format).append("/")
                .append(label).append(positive ? " verified" : " refused")
                .append(" source_bytes=verified\n");
        } finally {
            request.recycle(); response.recycle();
            for (ParcelFileDescriptor pin : pins) if (pin != null) pin.close();
            for (FileDescriptor reader : readers) if (reader != null) Os.close(reader);
        }
    }

    private static void openDecodeInputs(Context context, byte[][] inputs, FileDescriptor[] readers,
                                         ParcelFileDescriptor[] pins) throws Exception {
        for (int i = 0; i < inputs.length; ++i) {
            if (inputs[i] == null) continue;
            FileDescriptor writer = Os.open(context.getCacheDir().getAbsolutePath(),
                0x410000 | OsConstants.O_RDWR | OsConstants.O_CLOEXEC, 0600);
            try { readers[i] = readonly(writer, inputs[i], false); }
            finally { Os.close(writer); }
            pins[i] = ParcelFileDescriptor.dup(readers[i]);
        }
    }

    private enum StageCase {
        POSITIVE, BUDGET, CORRUPT, NAMED, READ_WRITE, READBACK_CORRUPT, MISSING_LAST, REVERSED, MIXED, SPECIAL, REPEAT
    }

    private enum StageFixture {
        STORED_RAR5(3, 207050, 205000, 2, "CHUNKS_UNRAR_OUTPUT"),
        COMPRESSED_RAR4(4, 115328, 95872, 9, "CHUNKS_UNRAR_COMPRESSED4_OUTPUT"),
        LEGACY_COMPRESSED_RAR4(5, 115328, 95872, 9, "CHUNKS_UNRAR_COMPRESSED4_LEGACY_OUTPUT");

        final int kind, size, partialSize, rows;
        final String marker;
        StageFixture(int kind, int size, int partialSize, int rows, String marker) {
            this.kind = kind;
            this.size = size;
            this.partialSize = partialSize;
            this.rows = rows;
            this.marker = marker;
        }
    }

    private static void decodeOutputCampaign(Context context, IBinder service, int expectedPid,
                                             StringBuilder receipt, boolean generic) throws Exception {
        for (StageFixture fixture : StageFixture.values()) {
            byte[][] exact = new byte[3][];
            for (int i = 0; i < exact.length; ++i) {
                exact[i] = fixture.kind == 3 ? WitnessInstrumentation.corpusAsset(context, 2, i) :
                    WitnessInstrumentation.compressed4Asset(context, i);
                if (fixture == StageFixture.LEGACY_COMPRESSED_RAR4)
                    exact[i] = asLegacyVolume(exact[i], i);
            }
            for (StageCase control : StageCase.values()) {
                byte[][] inputs = exact.clone();
                switch (control) {
                case CORRUPT:
                    inputs[1] = exact[1].clone();
                    inputs[1][inputs[1].length / 2] ^= 0x40;
                    break;
                case MISSING_LAST:
                    if (fixture.kind == 3) continue;
                    inputs[2] = null;
                    break;
                case REVERSED:
                    if (fixture.kind == 3) continue;
                    inputs[1] = exact[2];
                    inputs[2] = exact[1];
                    break;
                case MIXED:
                    if (fixture.kind == 3) continue;
                    inputs[1] = WitnessInstrumentation.corpusAsset(context, 1, 1);
                    break;
                case SPECIAL:
                    if (fixture.kind == 3) continue;
                    inputs[0] = asFifo(exact[0]);
                    break;
                default:
                    break;
                }
                String outcome = decodeOutputCase(context, service, expectedPid, fixture, control, inputs, generic);
                receipt.append(generic ? "CHUNKS_GENERIC_" + fixture.marker : fixture.marker).append(": ").append(control.name().toLowerCase(java.util.Locale.ROOT))
                    .append(" ").append(outcome).append(" source_bytes=verified\n");
            }
        }
    }

    private static byte[] asFifo(byte[] input) {
        byte[] altered = input.clone();
        ByteBuffer volume = ByteBuffer.wrap(altered).order(ByteOrder.LITTLE_ENDIAN);
        int header = 7 + Short.toUnsignedInt(volume.getShort(12));
        int size = Short.toUnsignedInt(volume.getShort(header + 5));
        require(headerCrc(altered, header, size) == volume.getShort(header),
            "expected original compressed RAR4 header integrity");
        volume.put(header + 15, (byte) 3); // Unix.
        volume.putInt(header + 28, 0x11a4); // FIFO + 0644.
        volume.putShort(header, headerCrc(altered, header, size));
        return altered;
    }

    private static byte[] asLegacyVolume(byte[] input, int index) throws Exception {
        String[] expected = {
            "68c6fdd26fe6e0dd3433ab6e0b61118d04626020d45f359b7f9e825165e2a4e8",
            "9ef08e44fe5e12d1288dd85c2037d5954e426e7d90e3ca844c857b5700853497",
            "a5b33242eefbfbd8c41fd6cdb48b1de996d14e2a7d530964f10c53e98124b5be"
        };
        byte[] altered = input.clone();
        ByteBuffer volume = ByteBuffer.wrap(altered).order(ByteOrder.LITTLE_ENDIAN);
        int size = Short.toUnsignedInt(volume.getShort(12));
        int flags = Short.toUnsignedInt(volume.getShort(10));
        require(volume.get(9) == 0x73 && (flags & 0x11) == 0x11 &&
            headerCrc(altered, 7, size) == volume.getShort(7), "expected modern RAR4 volume header");
        volume.putShort(10, (short) (flags & ~0x10));
        volume.putShort(7, headerCrc(altered, 7, size));
        require(digest(altered).equals(expected[index]), "derived legacy RAR4 input identity");
        return altered;
    }

    private static short headerCrc(byte[] bytes, int header, int size) {
        CRC32 crc = new CRC32();
        crc.update(bytes, header + 2, size - 2);
        return (short) crc.getValue();
    }

    private static String decodeOutputCase(Context context, IBinder service, int expectedPid,
                                           StageFixture fixture, StageCase control, byte[][] inputs, boolean generic) throws Exception {
        FileDescriptor[] readers = new FileDescriptor[inputs.length];
        ParcelFileDescriptor[] pins = new ParcelFileDescriptor[inputs.length];
        File named = control == StageCase.NAMED ?
            Files.createTempFile(context.getCacheDir().toPath(), "output-canary-", ".bin").toFile() : null;
        FileDescriptor independent = null;
        int expectedSize = fixture.size;
        int budget = control == StageCase.BUDGET ? expectedSize - 1 :
            generic && control == StageCase.POSITIVE ? expectedSize + 1024 : expectedSize;
        boolean invalidSink = control == StageCase.NAMED || control == StageCase.READ_WRITE;
        try {
            openDecodeInputs(context, inputs, readers, pins);
            StructStat before;
            StageReceipt staged;
            int access = control == StageCase.READ_WRITE ? OsConstants.O_RDWR : OsConstants.O_WRONLY;
            String location = named == null ? context.getCacheDir().getAbsolutePath() : named.getAbsolutePath();
            FileDescriptor writable = Os.open(location, (named == null ? 0x410000 : OsConstants.O_NOFOLLOW) |
                access | OsConstants.O_CLOEXEC, 0600);
            try {
                before = Os.fstat(writable);
                try (ParcelFileDescriptor output = ParcelFileDescriptor.dup(writable)) {
                    independent = Os.open("/proc/self/fd/" + output.getFd(),
                        OsConstants.O_RDONLY | OsConstants.O_CLOEXEC, 0);
                    staged = requestStagedOutput(service, expectedPid,
                        generic ? (fixture.kind == 5 ? 7 : 6) : fixture.kind,
                        inputs, pins, budget, output, invalidSink);
                    if (control == StageCase.READBACK_CORRUPT) {
                        require(staged.bytes == expectedSize, "worker output required before corruption");
                        byte[] firstByte = new byte[1];
                        require(Os.pread(independent, firstByte, 0, 1, 0) == 1, "readback fault byte");
                        firstByte[0] ^= 0x40;
                        require(Os.pwrite(writable, firstByte, 0, 1, 0) == 1, "readback fault write");
                        Os.fsync(writable);
                    }
                }
            } finally { Os.close(writable); }
            // All writable aliases are closed before examining the output.
            StructStat after = Os.fstat(independent);
            require(before.st_size == 0 && before.st_dev == after.st_dev && before.st_ino == after.st_ino &&
                before.st_nlink == after.st_nlink && after.st_size >= 0 && after.st_size <= budget,
                "stage identity or size changed");
            verifyDecodeSources(readers, inputs);
            if (control == StageCase.POSITIVE || control == StageCase.REPEAT || control == StageCase.READBACK_CORRUPT) {
                require(staged.bytes == expectedSize && after.st_size == expectedSize, "exact stage length");
                String expectedManifest = fixture.kind == 3 ? "205000:vols/bigfile.txt:" +
                    WitnessInstrumentation.MEMBER1 + "\n2050:vols/smallfile.txt:" +
                    WitnessInstrumentation.MEMBER2 + "\n" : WitnessInstrumentation.compressed4Manifest(context);
                require(expectedManifest.equals(staged.manifest), "ordered member manifest did not match the independent fixture");
                boolean stageMatches = matchesStagedManifest(independent, staged);
                require(stageMatches == (control != StageCase.READBACK_CORRUPT),
                    "reread member digest did not distinguish stage corruption");
                byte[] bytes = new byte[expectedSize];
                for (int offset = 0; offset < bytes.length;) {
                    int size = Os.pread(independent, bytes, offset, Math.min(32 * 1024, bytes.length - offset), offset);
                    require(size > 0, "empty stage read");
                    offset += size;
                }
                try {
                    if (fixture.kind == 3) WitnessInstrumentation.verifyCorpusOutput(bytes);
                    else require(digest(bytes).equals(
                        "058fc9769c94f23167b2406972d78d9761ec05223c67cc55c3228e6597a8d283"),
                        "compressed RAR4 oracle disagrees");
                } catch (AssertionError corrupt) {
                    if (control == StageCase.READBACK_CORRUPT &&
                            (fixture.kind == 3 ? corrupt.getMessage().startsWith("corpus first member bytes;") :
                             "compressed RAR4 oracle disagrees".equals(corrupt.getMessage())))
                        return "readback_refused after_worker_success=true manifest_reread=refused";
                    throw corrupt;
                }
                require(control != StageCase.READBACK_CORRUPT, "same-length stage corruption went undetected");
                return "member_digests=verified bytes=" + fixture.size + " manifest_rows=" + fixture.rows +
                    " manifest_reread=verified";
            }
            require(staged.bytes == 0 && staged.manifest == null, "refused stage reported success");
            if (invalidSink || control == StageCase.SPECIAL)
                require(after.st_size == 0, "refused sink or special first member produced bytes");
            if (control == StageCase.BUDGET)
                require(after.st_size == fixture.partialSize, "budget refusal should leave only the bounded prefix");
            return control == StageCase.BUDGET ? "refused partial_bytes=" + fixture.partialSize : "refused";
        } finally {
            if (independent != null) Os.close(independent);
            for (ParcelFileDescriptor pin : pins) if (pin != null) pin.close();
            for (FileDescriptor reader : readers) if (reader != null) Os.close(reader);
            if (named != null) Files.delete(named.toPath());
        }
    }

    private static final class StageReceipt {
        final int bytes;
        final String manifest;

        StageReceipt(int bytes, String manifest) {
            this.bytes = bytes;
            this.manifest = manifest;
        }
    }

    private static boolean matchesStagedManifest(FileDescriptor stage, StageReceipt receipt) throws Exception {
        String[] rows = receipt.manifest.split("\n", -1);
        if (rows.length < 2 || rows.length > 33 || !rows[rows.length - 1].isEmpty()) return false;
        byte[] buffer = new byte[32 * 1024];
        int offset = 0;
        for (int row = 0; row < rows.length - 1; row++) {
            String[] fields = rows[row].split(":", -1);
            if (fields.length != 3 || !fields[0].matches("0|[1-9][0-9]{0,8}") ||
                !fields[2].matches("[a-f0-9]{64}")) return false;
            int remaining = Integer.parseInt(fields[0]);
            if (remaining > receipt.bytes - offset) return false;
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            while (remaining > 0) {
                int size = Os.pread(stage, buffer, 0, Math.min(buffer.length, remaining), offset);
                if (size <= 0) return false;
                digest.update(buffer, 0, size);
                offset += size;
                remaining -= size;
            }
            if (!hex(digest.digest()).equals(fields[2])) return false;
        }
        return offset == receipt.bytes && Os.pread(stage, buffer, 0, 1, offset) == 0;
    }

    private static StageReceipt requestStagedOutput(IBinder service, int expectedPid, int kind, byte[][] inputs,
                                           ParcelFileDescriptor[] pins, int budget,
                                           ParcelFileDescriptor output, boolean invalidSink) throws Exception {
        Parcel request = Parcel.obtain(), response = Parcel.obtain();
        try {
            writeDecodeRequest(request, attempts.incrementAndGet(), 0, kind, budget, inputs, pins, false, null, null);
            output.writeToParcel(request, 0);
            require(service.transact(IsolatedInputService.DECODE_TO_STAGE, request, response, 0),
                "staged output Binder response");
            try {
                response.readException();
            } catch (IllegalStateException rejected) {
                if (invalidSink) return new StageReceipt(0, null);
                throw rejected;
            }
            require(!invalidSink, "invalid stage descriptor admitted");
            int uid = response.readInt(), pid = response.readInt();
            require(uid > 0 && uid != Process.myUid() && pid == expectedPid, "staged output worker identity");
            int total = response.readInt();
            require(response.dataAvail() >= 4 && response.dataAvail() <= 8200, "manifest reply bound");
            String manifest = response.readString();
            require(response.dataAvail() == 0, "staged output reply carried unexpected data");
            return new StageReceipt(total, manifest);
        } finally { request.recycle(); response.recycle(); }
    }

    private static void writeDecodeRequest(Parcel request, long attempt, int mode, int kind, int budget,
                                           byte[][] inputs, ParcelFileDescriptor[] pins, boolean duplicate,
                                           ParcelFileDescriptor ready, ParcelFileDescriptor release) {
        request.writeInterfaceToken(IsolatedInputService.INTERFACE);
        request.writeLong(attempt); request.writeInt(mode);
        request.writeInt(kind); request.writeInt(budget); request.writeInt(inputs.length);
        if (mode != 0) { ready.writeToParcel(request, 0); release.writeToParcel(request, 0); }
        for (int i = 0; i < inputs.length; ++i) {
            int source = duplicate && i == 1 ? 0 : i;
            request.writeInt(inputs[source] == null ? 0 : inputs[source].length);
            if (pins[source] != null) pins[source].writeToParcel(request, 0);
        }
    }

    private static void verifyDecodeSources(FileDescriptor[] readers, byte[][] inputs) throws Exception {
        for (int i = 0; i < inputs.length; ++i) if (readers[i] != null) {
            verifyBytes(readers[i], inputs[i]);
            require(Os.fstat(readers[i]).st_nlink == 0, "input became named");
        }
    }

    private static void interruptAtNativeOpen(IBinder service, long attempt, int mode,
                                              byte[][] inputs, ParcelFileDescriptor[] pins) throws Exception {
        ParcelFileDescriptor[] ready = ParcelFileDescriptor.createPipe();
        try (ParcelFileDescriptor readyRead = ready[0]; ParcelFileDescriptor readyWrite = ready[1]) {
            ParcelFileDescriptor[] release = ParcelFileDescriptor.createPipe();
            try (ParcelFileDescriptor releaseRead = release[0]; ParcelFileDescriptor releaseWrite = release[1]) {
                CountDownLatch death = new CountDownLatch(1);
                IBinder.DeathRecipient observer = death::countDown;
                service.linkToDeath(observer, 0);
                try {
                    FutureTask<Void> call = new FutureTask<>(() -> {
                        Parcel request = Parcel.obtain(), response = Parcel.obtain();
                        try {
                            writeDecodeRequest(request, attempt, mode, 0, 1048, inputs, pins, false, readyWrite, releaseRead);
                            require(service.transact(IsolatedInputService.DECODE, request, response, 0), "stall Binder response");
                            response.readException();
                            throw new AssertionError("interrupted native decode returned a result");
                        } catch (DeadObjectException expected) {
                            return null;
                        } finally { request.recycle(); response.recycle(); }
                    });
                    Thread rpc = new Thread(call, "synthetic-decode-barrier");
                    rpc.setDaemon(true);
                    rpc.start();
                    StructPollfd signal = new StructPollfd();
                    signal.fd = readyRead.getFileDescriptor();
                    signal.events = (short) OsConstants.POLLIN;
                    byte[] marker = new byte[1];
                    require(Os.poll(new StructPollfd[]{signal}, 3_000) == 1 &&
                        (signal.revents & OsConstants.POLLIN) != 0 &&
                        Os.read(signal.fd, marker, 0, marker.length) == 1 && marker[0] == 1, "native open barrier not reached");
                    if (mode == IsolatedInputService.STALL_FOR_CANCEL) {
                        refuseConcurrentDecode(service, inputs, pins);
                        cancelAttempt(service, attempt - 1, false);
                        cancelAttempt(service, attempt, true);
                    }
                    if (mode == IsolatedInputService.STALL_FOR_CPU) {
                        signal.revents = 0;
                        require(Os.poll(new StructPollfd[]{signal}, 7_000) == 1 &&
                            (signal.revents & OsConstants.POLLIN) != 0 &&
                            Os.read(signal.fd, marker, 0, marker.length) == 1 && marker[0] == 2,
                            "process CPU threshold witness missing");
                    }
                    if (mode == IsolatedInputService.STALL_FOR_MEMORY) {
                        signal.revents = 0;
                        require(Os.poll(new StructPollfd[]{signal}, 7_000) == 1 &&
                            (signal.revents & OsConstants.POLLIN) != 0 &&
                            Os.read(signal.fd, marker, 0, marker.length) == 1 && marker[0] == 3,
                            "resident growth threshold witness missing");
                    }
                    if (mode == IsolatedInputService.LIMIT_ADDRESS_SPACE) {
                        signal.revents = 0;
                        require(Os.poll(new StructPollfd[]{signal}, 5_000) == 1 &&
                            (signal.revents & OsConstants.POLLIN) != 0 &&
                            Os.read(signal.fd, marker, 0, marker.length) == 1 && marker[0] == 5,
                            "kernel address-space refusal witness missing");
                    }
                    if (mode == IsolatedInputService.STALL_FOR_KERNEL_CPU) {
                        requireKernelCpuSignal(signal, marker, death, call);
                        requireKernelCpuDeath(signal, marker, death, call);
                    } else {
                        require(death.await(7, TimeUnit.SECONDS), "no isolated Binder death after interruption");
                    }
                    call.get(2, TimeUnit.SECONDS);
                } finally { service.unlinkToDeath(observer, 0); }
            }
        }
    }

    private static void requireKernelCpuSignal(StructPollfd signal, byte[] marker,
                                               CountDownLatch death, FutureTask<Void> call) throws Exception {
        long until = android.os.SystemClock.elapsedRealtime() + 5_000;
        StringBuilder observed = new StringBuilder();
        while (observed.length() < 24) {
            long remaining = until - android.os.SystemClock.elapsedRealtime();
            if (remaining <= 0) break;
            signal.revents = 0;
            if (Os.poll(new StructPollfd[]{signal}, (int) remaining) != 1 ||
                (signal.revents & OsConstants.POLLIN) == 0 ||
                Os.read(signal.fd, marker, 0, marker.length) != 1) break;
            if (marker[0] == 4) return;
            observed.append(Byte.toUnsignedInt(marker[0])).append(',');
        }
        throw new AssertionError("kernel SIGXCPU witness missing, diagnostic markers=" + observed +
            " (6=other origin 7=running 8=cpu second 9=soft CPU reached 10=soft limit advanced)" +
            " binderDeath=" + (death.getCount() == 0) + " rpcDone=" + call.isDone());
    }

    private static void requireKernelCpuDeath(StructPollfd signal, byte[] marker,
                                              CountDownLatch death, FutureTask<Void> call) throws Exception {
        long until = android.os.SystemClock.elapsedRealtime() + 12_000;
        StringBuilder observed = new StringBuilder();
        // The parent owns a write end, so pipe EOF cannot substitute for Binder
        // death. Sample its latch while draining only fixed diagnostic bytes.
        while (death.getCount() != 0 && observed.length() < 24) {
            long remaining = until - android.os.SystemClock.elapsedRealtime();
            if (remaining <= 0) break;
            signal.revents = 0;
            if (Os.poll(new StructPollfd[]{signal}, (int) Math.min(remaining, 250L)) == 1 &&
                (signal.revents & OsConstants.POLLIN) != 0 &&
                Os.read(signal.fd, marker, 0, marker.length) == 1) {
                observed.append(Byte.toUnsignedInt(marker[0])).append(',');
            }
        }
        require(death.getCount() == 0,
            "kernel SIGXCPU observed, but no Binder death in 12000ms; CPU diagnostics=" + observed +
            " (10-13=quarters between soft and hard while limit advanced 14=hard CPU reached)" +
            " rpcDone=" + call.isDone());
    }

    private static void refuseConcurrentDecode(IBinder service, byte[][] inputs, ParcelFileDescriptor[] pins) throws Exception {
        Parcel request = Parcel.obtain(), response = Parcel.obtain();
        try {
            writeDecodeRequest(request, attempts.incrementAndGet(), 0, 0, 1048, inputs, pins, false, null, null);
            require(service.transact(IsolatedInputService.DECODE, request, response, 0), "second decode Binder response");
            try {
                response.readException();
                throw new AssertionError("second native decode entered an active worker");
            } catch (IllegalStateException refused) {
                require("isolated worker already active or stale request".equals(refused.getMessage()), "unexpected busy response");
            }
        } finally { request.recycle(); response.recycle(); }
    }

    private static void cancelAttempt(IBinder service, long attempt, boolean active) throws Exception {
        Parcel request = Parcel.obtain(), response = active ? null : Parcel.obtain();
        try {
            request.writeInterfaceToken(IsolatedInputService.INTERFACE);
            request.writeLong(attempt);
            require(service.transact(IsolatedInputService.CANCEL, request, response, active ? IBinder.FLAG_ONEWAY : 0),
                "cancel Binder dispatch");
            if (response != null) {
                response.readException();
                require(response.readInt() == 0 && response.dataAvail() == 0, "stale cancel changed the active request");
            }
        } finally {
            request.recycle();
            if (response != null) response.recycle();
        }
    }

    private static void verifyCarrier(IBinder service, File sentinel, StructStat identity, byte[] sentinelBytes,
                                      FileDescriptor reader, byte[] fixture, boolean sealed,
                                      StringBuilder receipt) throws Exception {
        String carrier = sealed ? "memfd" : "tmpfile";
        String expected = digest(fixture);
        try (ParcelFileDescriptor fd = ParcelFileDescriptor.dup(reader)) {
            int[] actual = check(service, sentinel, identity, sentinelBytes, fixture.length, fd, expected, sealed);
            require(actual[0] != Process.myUid() && actual[1] != Process.myPid() && actual[2] == 1,
                "isolated input identity");
            receipt.append("CHUNKS_UNRAR_ISOLATED: private_path=")
                .append(IsolatedInputService.pathDisposition(actual[3]))
                .append(" parent_inode_and_bytes=verified accessible_control=verified negative_control=enotdir\n");
            receipt.append("CHUNKS_UNRAR_ISOLATED: ").append(carrier)
                .append(" readonly_input bytes=").append(fixture.length).append(" sha256=").append(expected)
                .append(" distinct_uid=true private_path_denied=true sealed=").append(sealed)
                .append(" write_refused=true\n");
            try {
                check(service, sentinel, identity, sentinelBytes, fixture.length - 1, fd, expected, sealed);
                throw new AssertionError("wrong length accepted");
            } catch (IllegalArgumentException refused) {
                require("isolated input refused:identity:other".equals(refused.getMessage()), "wrong-length refusal reason");
                receipt.append("CHUNKS_UNRAR_ISOLATED: ").append(carrier).append(" wrong_length=refused\n");
            }
            try (ParcelFileDescriptor named = ParcelFileDescriptor.open(sentinel, ParcelFileDescriptor.MODE_READ_ONLY)) {
                try {
                    check(service, sentinel, identity, sentinelBytes, sentinelBytes.length, named, digest(sentinelBytes), sealed);
                    throw new AssertionError("named inode accepted");
                } catch (IllegalArgumentException refused) {
                    require("isolated input refused:identity:other".equals(refused.getMessage()) ||
                        "isolated input refused:stat:access_denied".equals(refused.getMessage()), "named inode refusal reason");
                    receipt.append("CHUNKS_UNRAR_ISOLATED: ").append(carrier).append(" named_inode=refused\n");
                }
            }
            int[] again = check(service, sentinel, identity, sentinelBytes, fixture.length, fd, expected, sealed);
            require(java.util.Arrays.equals(actual, again), "isolated process or result changed");
            receipt.append("CHUNKS_UNRAR_ISOLATED: ").append(carrier).append(" repeat=verified\n");
        }
        verifyBytes(reader, fixture);
    }

    private static void verifyBytes(FileDescriptor descriptor, byte[] fixture) throws Exception {
        byte[] actual = new byte[fixture.length];
        int offset = 0;
        while (offset < actual.length) {
            int n = Os.pread(descriptor, actual, offset, actual.length - offset, offset);
            require(n > 0, "anonymous input short parent read");
            offset += n;
        }
        require(java.util.Arrays.equals(actual, fixture), "anonymous input bytes changed");
    }

    private static final class ReadonlyReopenDenied extends IOException {
        final String errnoClass;
        ReadonlyReopenDenied(String errnoClass) { this.errnoClass = errnoClass; }
    }

    private static FileDescriptor readonly(FileDescriptor writer, byte[] fixture, boolean sealed) throws Exception {
        int offset = 0;
        while (offset < fixture.length) {
            int n = Os.write(writer, fixture, offset, fixture.length - offset);
            require(n > 0, "anonymous write");
            offset += n;
        }
        Os.fsync(writer);
        if (sealed) {
            Os.fcntlInt(writer, IsolatedInputService.ADD_SEALS, IsolatedInputService.ALL_SEALS);
            require((Os.fcntlInt(writer, IsolatedInputService.GET_SEALS, 0) & IsolatedInputService.ALL_SEALS) ==
                IsolatedInputService.ALL_SEALS, "memfd seals absent");
            // Independently prove the kernel refuses writes before handoff.
            try {
                Os.pwrite(writer, new byte[]{0}, 0, 1, 0);
                throw new AssertionError("sealed input writable");
            } catch (android.system.ErrnoException denied) {
                require(denied.errno == OsConstants.EPERM, "unexpected seal failure");
            }
        }
        StructStat before = Os.fstat(writer);
        require(OsConstants.S_ISREG(before.st_mode) && before.st_nlink == 0 &&
                before.st_size == fixture.length, "anonymous input identity");
        verifyBytes(writer, fixture);
        try (ParcelFileDescriptor pin = ParcelFileDescriptor.dup(writer)) {
            FileDescriptor reader;
            try {
                reader = Os.open("/proc/self/fd/" + pin.getFd(),
                    OsConstants.O_RDONLY | OsConstants.O_CLOEXEC, 0);
            } catch (android.system.ErrnoException denied) {
                if (sealed && (denied.errno == OsConstants.EACCES || denied.errno == OsConstants.EPERM))
                    throw new ReadonlyReopenDenied(denied.errno == OsConstants.EACCES ? "eacces" : "eperm");
                throw denied;
            }
            boolean retained = false;
            try {
                StructStat view = Os.fstat(reader);
                require(view.st_dev == before.st_dev && view.st_ino == before.st_ino &&
                    view.st_nlink == 0 && view.st_size == before.st_size, "descriptor readback");
                retained = true;
                return reader;
            } finally {
                if (!retained) Os.close(reader);
            }
        }
    }

    private static boolean sameSentinel(StructStat actual, StructStat original, int length) {
        return OsConstants.S_ISREG(actual.st_mode) && actual.st_dev == original.st_dev &&
            actual.st_ino == original.st_ino && actual.st_nlink == 1 && actual.st_size == length;
    }

    private static void verifySentinel(File file, StructStat identity, byte[] expected) throws Exception {
        String path = file.getAbsolutePath();
        require(sameSentinel(Os.lstat(path), identity, expected.length), "parent sentinel path identity");
        FileDescriptor fd = Os.open(path, OsConstants.O_RDONLY | OsConstants.O_CLOEXEC |
            OsConstants.O_NOFOLLOW, 0);
        try {
            require(sameSentinel(Os.fstat(fd), identity, expected.length), "parent sentinel descriptor identity");
            byte[] actual = new byte[expected.length];
            int offset = 0;
            while (offset < actual.length) {
                int n = Os.pread(fd, actual, offset, actual.length - offset, offset);
                require(n > 0, "parent sentinel short read");
                offset += n;
            }
            require(java.util.Arrays.equals(actual, expected), "parent sentinel bytes changed");
            require(sameSentinel(Os.fstat(fd), identity, expected.length) &&
                sameSentinel(Os.lstat(path), identity, expected.length), "parent sentinel changed during read");
        } finally { Os.close(fd); }
    }

    private static int[] check(IBinder service, File sentinel, StructStat identity, byte[] sentinelBytes,
                               int bytes, ParcelFileDescriptor descriptor, String expected, boolean sealed) throws Exception {
        verifySentinel(sentinel, identity, sentinelBytes);
        Parcel request = Parcel.obtain(), response = Parcel.obtain();
        try {
            request.writeInterfaceToken(IsolatedInputService.INTERFACE);
            request.writeString(sentinel.getAbsolutePath());
            request.writeInt(bytes);
            request.writeInt(sealed ? 1 : 0);
            request.writeInt(1);
            descriptor.writeToParcel(request, 0);
            require(service.transact(IsolatedInputService.CHECK, request, response, 0), "no Binder response");
            response.readException();
            int[] facts = {response.readInt(), response.readInt(), response.readInt(), response.readInt()};
            IsolatedInputService.pathDisposition(facts[3]);
            require(expected.equals(response.readString()), "isolated input digest");
            return facts;
        } finally {
            request.recycle();
            response.recycle();
            // Also check after every refusal, so a missing or substituted
            // sentinel can never be accepted as isolated denial.
            verifySentinel(sentinel, identity, sentinelBytes);
        }
    }
}
