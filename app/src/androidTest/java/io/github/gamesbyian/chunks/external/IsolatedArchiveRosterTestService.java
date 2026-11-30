package io.github.gamesbyian.chunks.external;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.FileDescriptor;
import java.io.IOException;
import java.security.MessageDigest;

/** Test APK only. Reads two bounded anonymous descriptors supplied by the caller. */
public final class IsolatedArchiveRosterTestService extends Service {
    public static final String INTERFACE = "chunks.test.verified-archive-roster";
    public static final int CHECK = IBinder.FIRST_CALL_TRANSACTION;

    private final Binder endpoint = new Binder() {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws android.os.RemoteException {
            if (code != CHECK) return super.onTransact(code, data, reply, flags);
            data.enforceInterface(INTERFACE);
            try (ParcelFileDescriptor first = ParcelFileDescriptor.CREATOR.createFromParcel(data);
                 ParcelFileDescriptor second = ParcelFileDescriptor.CREATOR.createFromParcel(data)) {
                if (data.dataAvail() != 0) throw new IOException("extra roster data");
                StructStat a = Os.fstat(first.getFileDescriptor());
                StructStat b = Os.fstat(second.getFileDescriptor());
                if (a.st_dev == b.st_dev && a.st_ino == b.st_ino) throw new IOException("duplicate volume");
                byte[] firstDigest = digest(first.getFileDescriptor(), a);
                byte[] secondDigest = digest(second.getFileDescriptor(), b);
                reply.writeNoException();
                reply.writeInt(Process.myUid());
                reply.writeInt(Process.myPid());
                reply.writeByteArray(firstDigest);
                reply.writeByteArray(secondDigest);
            } catch (Exception failure) {
                reply.setDataPosition(0);
                reply.writeException(new IllegalStateException("isolated roster read refused"));
            }
            return true;
        }

    };

    @Override public IBinder onBind(Intent intent) { return endpoint; }

    private static byte[] digest(FileDescriptor fd, StructStat stat) throws Exception {
        if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 0 ||
            stat.st_size < 1 || stat.st_size > 1024 * 1024 ||
            (Os.fcntlInt(fd, OsConstants.F_GETFL, 0) & OsConstants.O_ACCMODE) != OsConstants.O_RDONLY ||
            Os.lseek(fd, 0, OsConstants.SEEK_CUR) != 0)
            throw new IOException("invalid anonymous input");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[4096];
        for (long left = stat.st_size; left > 0;) {
            int count = Os.read(fd, buffer, 0, (int) Math.min(left, buffer.length));
            if (count <= 0) throw new IOException("short input");
            digest.update(buffer, 0, count);
            left -= count;
        }
        if (Os.read(fd, buffer, 0, 1) != 0) throw new IOException("long input");
        return digest.digest();
    }
}
