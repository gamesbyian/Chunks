package io.github.gamesbyian.chunks.sevenzprobe;

import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.Os;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Runs only generated legal archive fixtures in a separately signed test APK. */
public final class IsolatedSevenZipInstrumentation extends Instrumentation {
    private final String[] names = {"split.7z.001", "split.7z.002", "split.7z.003"};
    private String expected;

    @Override public void onCreate(Bundle arguments) {
        expected = arguments.getString("expected");
        start();
    }

    @Override public void onStart() {
        Bundle receipt = new Bundle();
        try {
            require(expected != null && expected.matches("[a-f0-9]{64}"), "expected digest");
            runFixture();
            receipt.putString("stream", "CHUNKS_7ZIP_ISOLATED: bytes=24000 sha256=" + expected +
                " readonly_volumes=3 refusals=3 inputs_unchanged=true\n");
            finish(-1, receipt);
        } catch (Exception | AssertionError failure) {
            receipt.putString("stream", failure.getClass().getSimpleName() + ": " + failure.getMessage() + "\n");
            finish(0, receipt);
        }
    }

    private void runFixture() throws Exception {
        Context app = getTargetContext();
        ArrayBlockingQueue<IBinder> endpoints = new ArrayBlockingQueue<>(1);
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) { endpoints.offer(binder); }
            @Override public void onServiceDisconnected(ComponentName name) { }
        };
        require(app.bindService(new Intent(app, IsolatedSevenZipService.class), connection, Context.BIND_AUTO_CREATE),
            "bind isolated decoder");
        try {
            IBinder binder = endpoints.poll(10, TimeUnit.SECONDS);
            require(binder != null, "isolated binder unavailable");
            ArrayList<ParcelFileDescriptor> descriptors = new ArrayList<>();
            try {
                for (String name : names) descriptors.add(stage(app, name, false));
                ArrayList<String> before = new ArrayList<>();
                for (ParcelFileDescriptor descriptor : descriptors) before.add(digest(descriptor));
                require(expected.equals(decode(binder, descriptors, "public-synthetic-witness")), "output digest mismatch");
                require(decode(binder, descriptors, "wrong-synthetic-value") == null, "wrong password accepted");
                require(decode(binder, descriptors.subList(0, 2), "public-synthetic-witness") == null, "missing volume accepted");
                try (ParcelFileDescriptor writable = stage(app, names[0], true)) {
                    require(decode(binder, Arrays.asList(writable, descriptors.get(1), descriptors.get(2)),
                        "public-synthetic-witness") == null, "writable input accepted");
                }
                for (int i = 0; i < descriptors.size(); i++)
                    require(before.get(i).equals(digest(descriptors.get(i))), "source bytes changed");
            } finally {
                for (ParcelFileDescriptor descriptor : descriptors) descriptor.close();
            }
        } finally {
            app.unbindService(connection);
        }
    }

    private ParcelFileDescriptor stage(Context app, String asset, boolean writable) throws Exception {
        File temporary = File.createTempFile("fixture-", ".part", app.getCacheDir());
        try {
            try (InputStream input = app.getAssets().open(asset)) {
                Files.copy(input, temporary.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            return ParcelFileDescriptor.open(temporary,
                writable ? ParcelFileDescriptor.MODE_READ_WRITE : ParcelFileDescriptor.MODE_READ_ONLY);
        } finally {
            require(temporary.delete(), "unlink staged input");
        }
    }

    private String digest(ParcelFileDescriptor descriptor) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long size = Os.fstat(descriptor.getFileDescriptor()).st_size;
        byte[] bytes = new byte[4096];
        for (long offset = 0; offset < size;) {
            int read = Os.pread(descriptor.getFileDescriptor(), bytes, 0,
                (int) Math.min(bytes.length, size - offset), offset);
            require(read > 0, "short source read");
            digest.update(bytes, 0, read);
            offset += read;
        }
        var encoded = new StringBuilder();
        for (byte value : digest.digest()) encoded.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        return encoded.toString();
    }

    private String decode(IBinder binder, java.util.List<ParcelFileDescriptor> descriptors, String synthetic) throws Exception {
        Parcel request = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        char[] password = synthetic.toCharArray();
        try {
            request.writeInterfaceToken(IsolatedSevenZipService.INTERFACE);
            request.writeCharArray(password);
            request.writeInt(descriptors.size());
            for (ParcelFileDescriptor descriptor : descriptors) descriptor.writeToParcel(request, 0);
            require(binder.transact(IsolatedSevenZipService.DECODE, request, reply, 0), "isolated decode transaction");
            reply.readException();
            require(reply.readInt() != Process.myUid() && reply.readInt() != Process.myPid(), "decoder not isolated");
            return reply.readString();
        } finally {
            Arrays.fill(password, '\0');
            request.recycle();
            reply.recycle();
        }
    }

    private void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
