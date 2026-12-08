package io.github.gamesbyian.chunks.sevenzprobe;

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
import java.nio.channels.SeekableByteChannel;
import java.util.ArrayList;
import java.util.Arrays;
import org.apache.commons.compress.utils.MultiReadOnlySeekableByteChannel;

/** Disposable proof of descriptor-only encrypted decoding under an Android isolated UID. */
public final class IsolatedSevenZipService extends Service {
    static final String INTERFACE = "chunks.synthetic.7zip.isolated.v1";
    static final int DECODE = IBinder.FIRST_CALL_TRANSACTION;
    static final int VOLUMES = 3;
    static final String MEMBER = "split.bin";

    private final Binder endpoint = new Binder() {
        @Override protected boolean onTransact(int code, Parcel request, Parcel reply, int flags) {
            if (code != DECODE || reply == null) return false;
            request.enforceInterface(INTERFACE);
            char[] password = request.createCharArray();
            ArrayList<ParcelFileDescriptor> descriptors = new ArrayList<>();
            ArrayList<SeekableByteChannel> channels = new ArrayList<>();
            String digest = null;
            try {
                int count = request.readInt();
                if (password == null || password.length < 1 || password.length > 128 || count != VOLUMES)
                    throw new IOException("Invalid isolated fixture request");
                for (int i = 0; i < count; i++)
                    descriptors.add(ParcelFileDescriptor.CREATOR.createFromParcel(request));
                if (request.dataAvail() != 0) throw new IOException("Unexpected fixture request fields");

                long bytes = 0;
                for (int i = 0; i < descriptors.size(); i++) {
                    var descriptor = descriptors.get(i).getFileDescriptor();
                    var stat = Os.fstat(descriptor);
                    int access = Os.fcntlInt(descriptor, OsConstants.F_GETFL, 0) & OsConstants.O_ACCMODE;
                    if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 0 || access != OsConstants.O_RDONLY ||
                        stat.st_size < 1 || stat.st_size > 10 * 1024 ||
                        (i + 1 < count && stat.st_size != 10 * 1024))
                        throw new IOException("Unexpected anonymous input");
                    bytes += stat.st_size;
                }
                if (bytes > 1024 * 1024) throw new IOException("Input exceeds budget");
                for (ParcelFileDescriptor descriptor : descriptors) {
                    var channel = new ParcelFileDescriptor.AutoCloseInputStream(descriptor).getChannel();
                    channels.add(channel);
                    channel.position(0);
                }
                try (var joined = new MultiReadOnlySeekableByteChannel(channels)) {
                    digest = SevenZProbe.verifiedDigest(joined, MEMBER, 24000, password);
                }
            } catch (IOException | ErrnoException refused) {
                // A known refusal returns no digest. Unexpected runtime errors fail instrumentation.
            } finally {
                if (password != null) Arrays.fill(password, '\0');
                for (SeekableByteChannel channel : channels)
                    try { channel.close(); } catch (IOException ignored) { }
                for (ParcelFileDescriptor descriptor : descriptors)
                    try { descriptor.close(); } catch (IOException ignored) { }
            }
            reply.writeNoException();
            reply.writeInt(Process.myUid());
            reply.writeInt(Process.myPid());
            reply.writeString(digest);
            return true;
        }
    };

    @Override public IBinder onBind(Intent intent) { return endpoint; }
}
