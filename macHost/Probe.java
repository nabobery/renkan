import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class Probe {
    public static String run(String packagedHome) throws IOException {
        Path home = Path.of(System.getProperty("java.home"));
        if (!Files.isSameFile(home, Path.of(packagedHome))) {
            throw new IOException("Unexpected runtime");
        }
        if (!Files.readAllLines(home.resolve("release")).contains("MODULES=\"java.base\"")) {
            throw new IOException("Unexpected modules");
        }
        return "read java.base";
    }
}
