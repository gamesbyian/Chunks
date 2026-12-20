package io.github.gamesbyian.chunks.storage;
import java.nio.file.*;
import java.util.*;
import java.io.*;
/**
 * Run with -ea and the SHA256 host fingerprint in a private disposable directory.
 * Loopback OpenSSH on 42222 must accept only the fresh "user" key for this OS account,
 * force internal-sftp, disable forwarding and have access to the empty 0700 "place".
 * Compile alongside production SftpDelivery with SSHJ 0.50.0 and runtime dependencies.
 */
public class SftpRecoveryInterop {
    interface Attempt { void run() throws Exception; }
    static void refused(Attempt attempt) throws Exception {
        try { attempt.run(); throw new AssertionError(); } catch(IOException expected) {}
    }
    public static void main(String[] args) throws Exception {
        if (!SftpRecoveryInterop.class.desiredAssertionStatus()) throw new IllegalStateException("Run with -ea");
        String id = UUID.randomUUID().toString().replace("-","");
        Path dir = Paths.get("place").toAbsolutePath(), stage = dir.resolve(".chunks-"+id+".part"), target = dir.resolve("copy-"+id+".bin");
        String uri = "sftp://127.0.0.1:42222"+dir;
        var client = new SftpDelivery(uri,System.getProperty("user.name"),args[0]);
        SftpDelivery.Login login = (ssh,user)->ssh.authPublickey(user,"user");
        byte[] bytes = new byte[131071];
        new Random(42).nextBytes(bytes);
        int[] writes = {0};
        int owner = (Integer) Files.getAttribute(dir, "unix:uid");
        var receipt = new SftpDelivery.Receipt() {
            public void beforeResume(String id) {}
            public void resumeCreated(int uid) { assert uid == owner; }
            public void beforeCreate() {}
            public void created(int uid) { assert uid == owner; writes[0]++; }
        };
        refused(()->new SftpDelivery(uri,System.getProperty("user.name"),"SHA256:"+"A".repeat(43)).transfer(login,id,bytes,false,()->true,receipt));
        assert Files.notExists(stage);
        try {
            client.transfer(login,id,bytes,false,()->stage.toFile().length()<16384,receipt);
            throw new AssertionError();
        } catch(IOException e){ if(!Files.exists(stage)) throw e; }
        assert writes[0]==1 && Files.size(stage)==16384;
        var wrongOwner = client.forOwner(owner + 1);
        refused(() -> wrongOwner.transfer(login,id,bytes,true,()->true,receipt));
        assert Files.size(stage) == 16384 && Files.notExists(target);
        try (var entries = Files.list(dir)) { assert entries.count() == 1; }
        Files.write(stage,Arrays.copyOfRange(bytes,16384,20480),StandardOpenOption.APPEND);
        bytes[9]++;
        refused(()->client.transfer(login,id,bytes,true,()->true,receipt));
        assert Files.size(stage)==20480;
        bytes[9]--;
        Files.writeString(target,"bystander",StandardOpenOption.CREATE_NEW);
        refused(()->client.transfer(login,id,bytes,true,()->true,receipt));
        assert Files.readString(target).equals("bystander") && Files.size(stage)==20480;
        Files.move(target,dir.resolve(id+".saved"));
        Path witness = Files.createLink(dir.resolve(id+".hardlink"),stage);
        assert client.forOwner(owner).transfer(login,id,bytes,true,()->true,receipt);
        assert Arrays.equals(bytes,Files.readAllBytes(target)) && Files.size(stage)==20480;
        assert client.forOwner(owner).transfer(login,id,bytes,true,()->true,receipt);
        assert writes[0]==1;
        assert Arrays.equals(Files.readAllBytes(witness),Arrays.copyOf(bytes,20480));
        bytes[42]++;
        refused(() -> client.transfer(login,id,bytes,true,()->true,receipt));
        bytes[42]--;
        assert Arrays.equals(bytes, Files.readAllBytes(target));
        String fresh = UUID.randomUUID().toString().replace("-", "");
        assert client.transfer(login, fresh, bytes, false, () -> true, receipt);
        assert writes[0] == 2;
        assert Arrays.equals(bytes, Files.readAllBytes(dir.resolve("copy-" + fresh + ".bin")));
        refused(() -> client.transfer(login, fresh, bytes, false, () -> true, receipt));
        assert writes[0] == 2;
        System.out.println("OpenSSH verified "+bytes.length);
    }
}
