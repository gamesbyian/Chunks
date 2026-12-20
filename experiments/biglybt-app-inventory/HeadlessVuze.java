import com.aelitis.azureus.core.AzureusCoreFactory;
import org.gudy.azureus2.core3.config.COConfigurationManager;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.CountDownLatch;

class HeadlessVuze {
    public static void main(String[] args) throws Exception {
        COConfigurationManager.initialise();
        var secret = System.getenv("CHUNKS_FIXTURE_SECRET");
        var prefix = "Plugin.xmwebui.";
        COConfigurationManager.setParameter(prefix + "Port", 18096);
        COConfigurationManager.setParameter(prefix + "Bind IP", "127.0.0.1");
        COConfigurationManager.setParameter(prefix + "Pairing Enable", false);
        COConfigurationManager.setParameter(prefix + "Pairing Auto Auth", false);
        COConfigurationManager.setParameter("ui", "console");
        var core = AzureusCoreFactory.create();
        Runtime.getRuntime().addShutdownHook(new Thread(core::stop));
        core.start();
        // Vuze 5.7.6.0 can reset web password preferences during first startup.
        COConfigurationManager.setParameter(prefix + "Password Enable", true);
        COConfigurationManager.setParameter(prefix + "User", "chunks-fixture");
        COConfigurationManager.setParameter(prefix + "Password",
            MessageDigest.getInstance("SHA-1").digest(secret.getBytes(StandardCharsets.UTF_8)));
        COConfigurationManager.setParameter(prefix + "Pairing Enable", false);
        COConfigurationManager.setParameter(prefix + "Pairing Auto Auth", false);
        COConfigurationManager.save();
        if (!COConfigurationManager.getBooleanParameter(prefix + "Password Enable")) {
            throw new IllegalStateException("Vuze password protection unavailable");
        }
        new CountDownLatch(1).await();
    }
}
