package io.github.gamesbyian.chunks.external;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.RemoteException;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/** One-shot decoder in the disposable test APK. */
public final class IsolatedArchiveDecoderTestService extends Service {
    public static final String INTERFACE = "chunks.test.archive-decoder";
    public static final int DECODE = IBinder.FIRST_CALL_TRANSACTION;
    public static final int RETIRE = DECODE + 1;
    private final AtomicInteger owner = new AtomicInteger(-1);

    private static native String decodeStage(int budget, int[] volumes, int output);

    private final Binder endpoint = new Binder() {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code != DECODE && code != RETIRE) return super.onTransact(code, data, reply, flags);
            data.enforceInterface(INTERFACE);
            int caller = Binder.getCallingUid();
            if (code == RETIRE) {
                // An abort may race the synchronous call before it reaches the worker.
                if ((owner.compareAndSet(-1, caller) || owner.get() == caller) && data.dataAvail() == 0)
                    Process.killProcess(Process.myPid());
                return true;
            }
            if (!owner.compareAndSet(-1, caller)) throw new IllegalStateException("worker already used");
            int budget = data.readInt();
            try (ParcelFileDescriptor first = ParcelFileDescriptor.CREATOR.createFromParcel(data);
                 ParcelFileDescriptor second = ParcelFileDescriptor.CREATOR.createFromParcel(data);
                 ParcelFileDescriptor output = ParcelFileDescriptor.CREATOR.createFromParcel(data)) {
                if (data.dataAvail() != 0) throw new IOException("extra decoder request data");
                System.loadLibrary("chunks_unrar_fd_probe");
                String manifest = decodeStage(budget, new int[]{first.getFd(), second.getFd()}, output.getFd());
                reply.writeNoException();
                reply.writeInt(Process.myUid());
                reply.writeInt(Process.myPid());
                reply.writeString(manifest);
            } catch (Exception | LinkageError failure) {
                reply.setDataPosition(0);
                reply.writeException(new IllegalStateException("isolated descriptor decode failed", failure));
            }
            return true;
        }
    };

    @Override public IBinder onBind(Intent intent) { return endpoint; }
}
