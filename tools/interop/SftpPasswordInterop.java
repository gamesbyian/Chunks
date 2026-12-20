package io.github.gamesbyian.chunks.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Run against a fresh installed_sftp.sh fixture. Read the short-lived login from its private file. */
public final class SftpPasswordInterop {
    private static final String ID = "32103210321032103210321032103210";
    private static final byte[] PAYLOAD = new byte[32769];

    private static SftpDelivery endpoint(String pin) {
        return new SftpDelivery("sftp://127.0.0.1:42224/delivery", "fixture", pin);
    }

    private static void refused(SftpDelivery endpoint, String password, boolean active) throws IOException {
        try {
            endpoint.readBack(password, ID, PAYLOAD, () -> active);
            throw new AssertionError("Unexpected readback");
        } catch (IOException expected) {
            // The identical object must succeed with the right pin, credential and permission.
        }
    }

    public static void main(String[] args) throws Exception {
        List<String> login = Files.readAllLines(Path.of(args[0]));
        String pin = login.get(0);
        String password = login.get(1);
        SftpDelivery client = endpoint(pin);
        for (int i = 0; i < PAYLOAD.length; i++) PAYLOAD[i] = (byte) (i * 31);
        if (!client.deliver(password, ID, PAYLOAD, false, () -> true, new SftpDelivery.Receipt() {
            public void beforeCreate() {}
            public void created(int uid) {}
            public void beforeResume(String attempt) { throw new AssertionError(); }
            public void resumeCreated(int uid) { throw new AssertionError(); }
        })) throw new AssertionError("No delivery");
        refused(endpoint("SHA256:" + (pin.charAt(7) == 'A' ? "B" : "A") + pin.substring(8)), password, true);
        refused(client, password + "invalid", true);
        refused(client, password, false);
        if (!client.readBack(password, ID, PAYLOAD, () -> true)) throw new AssertionError("No readback");
    }
}
