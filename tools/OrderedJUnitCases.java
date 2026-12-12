import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.runner.JUnitCore;
import org.junit.runner.Request;

/** Run the diagnostic's fixed case list once in this JVM and retain bounded stage receipts. */
class OrderedJUnitCases {
    public static void main(String[] selectors) throws Exception {
        Path journal = Path.of(System.getenv("CHUNKS_ORDERED_JUNIT_EVENTS"));
        Files.createFile(journal);
        for (int index = 0; index < selectors.length; index++) {
            String selector = selectors[index];
            if (!selector.matches("io\\.github\\.gamesbyian\\.chunks\\.[a-zA-Z0-9_.]+#[a-zA-Z0-9_]+")) {
                throw new IllegalArgumentException("Invalid fixed case");
            }
            String[] names = selector.split("#");
            Files.writeString(journal, "BEGIN " + index + "\n", StandardOpenOption.APPEND);
            var result = new JUnitCore().run(Request.method(Class.forName(names[0]), names[1]));
            String outcome = result.wasSuccessful() && result.getRunCount() == 1
                && result.getIgnoreCount() == 0 && result.getAssumptionFailureCount() == 0
                ? "passed" : result.getAssumptionFailureCount() != 0 || result.getIgnoreCount() != 0
                ? "skipped" : "failed";
            Files.writeString(journal, "END " + index + " " + outcome + "\n", StandardOpenOption.APPEND);
            if (!outcome.equals("passed")) System.exit(1);
        }
    }
}
