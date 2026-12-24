import com.biglybt.core.CoreFactory;
import com.biglybt.core.config.COConfigurationManager;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.CountDownLatch;

class HeadlessBigly {
    public static void main(String[] args) throws Exception {
        COConfigurationManager.initialise();
        var secret = System.getenv("CHUNKS_FIXTURE_SECRET");
        var prefix = "Plugin.xmwebui.";
        COConfigurationManager.setParameter(prefix + "Port", 18096);
        COConfigurationManager.setParameter(prefix + "Bind IP", "127.0.0.1");
        COConfigurationManager.setParameter(prefix + "Password Enable", true);
        COConfigurationManager.setParameter(prefix + "User", "chunks-fixture");
        COConfigurationManager.setParameter(prefix + "Password",
            MessageDigest.getInstance("SHA-1").digest(secret.getBytes(StandardCharsets.UTF_8)));
        COConfigurationManager.setParameter(prefix + "Pairing Enable", false);
        COConfigurationManager.setParameter(prefix + "Pairing Auto Auth", false);
        COConfigurationManager.setParameter("ui", "console");
        COConfigurationManager.setParameter("Default save path", "/fixture/default");
        var core = CoreFactory.create();
        Runtime.getRuntime().addShutdownHook(new Thread(core::stop));
        core.start();
        new CountDownLatch(1).await();
    }
}
