import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class Probe {
    private static native void entered();

    public static boolean headless() {
        return Boolean.getBoolean("java.awt.headless") && ModuleLayer.boot().findModule("java.desktop").isEmpty();
    }

    public static void hang() {
        entered();
        for (;;) java.util.concurrent.locks.LockSupport.park();
    }

    public static String run(String packagedHome, boolean sourceB) throws IOException {
        Path home = Path.of(System.getProperty("java.home"));
        if (!Files.isSameFile(home, Path.of(packagedHome))) {
            throw new IOException("Unexpected runtime");
        }
        if (!Files.readAllLines(home.resolve("release")).contains("MODULES=\"java.base\"")) {
            throw new IOException("Unexpected modules");
        }
        return sourceB ? "B read java.base" : "A read java.base";
    }
}
