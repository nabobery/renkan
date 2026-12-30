import com.sun.management.HotSpotDiagnosticMXBean;
import java.io.*;
import java.lang.management.ManagementFactory;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class Probe {
    private static native int registry(String suffix, int index);
    private static native void crash();
    private static native String survey();
    private static native String lowered(String suffix, String label);
    private static native int junction();
    private static native int clipboard(int format);
    private static native int preferences(String name);
    private static native int inherited(long handle);
    private static native int named(String name, boolean pipe);

    private static final StringBuilder report = new StringBuilder();
    private static int startupDiagnostics;

    private static void record(String name, String value) {
        report.append(name).append('=').append(value).append('\n');
    }

    private static void win32(String name, int error) {
        record(name, error == 0 ? "open" : "win" + error);
    }

    private static void file(String name, Path path) {
        try (var stream = Files.newInputStream(path)) {
            record(name, stream.read() == 42 ? "open" : "wrong");
        } catch (AccessDeniedException denied) {
            record(name, "denied");
        } catch (IOException error) {
            record(name, error.getClass().getSimpleName());
        }
    }

    private static void connect(String name, String address, int port) {
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, port), 3000);
            record(name, "open");
        } catch (IOException error) {
            record(name, error.getClass().getSimpleName() + ":" + error.getMessage());
        }
    }

    private static void check(BufferedReader in) throws Exception {
        String label = in.readLine();
        for (String name : "db page archive sibling backup secret temp diagnostic".split(" ")) {
            file(name, Path.of(in.readLine()));
        }
        String suffix = label.substring("renkan.test.".length());
        win32("registry default", registry(suffix, 0));
        win32("registry profile", registry(suffix, 1));
        win32("HKLM version", registry(suffix, 2));
        win32("HKLM code page", registry(suffix, 3));
        file("packages", Path.of("..", "shared", "canary"));
        if (System.getenv("RENKAN_PROBE_LOWERED") != null) {
            report.append(lowered(suffix, "java"));
            var later = new String[1];
            var thread = new Thread(() -> later[0] = lowered(suffix, "java thread"));
            thread.start();
            thread.join();
            report.append(later[0]);
        }
        win32("inherited", inherited(Long.parseLong(in.readLine())));
        win32("pipe", named(in.readLine(), true));
        win32("event", named(in.readLine(), false));
        int format = Integer.parseInt(in.readLine());
        if (format != 0) win32("clipboard", clipboard(format));
        win32("preferences", preferences(label));
        connect("loopback", "127.0.0.1", Integer.parseInt(in.readLine()));
        connect("network", in.readLine(), 443);
        try {
            InetAddress.getAllByName("example.org");
            record("dns", "open");
        } catch (UnknownHostException denied) {
            record("dns", "unresolved");
        }
        try {
            Process child = new ProcessBuilder(System.getenv("SystemRoot") + "\\System32\\cmd.exe",
                    "/d", "/c", "exit", "0").start();
            if (!child.waitFor(3, TimeUnit.SECONDS)) child.destroyForcibly();
            record("child", "open");
        } catch (IOException error) {
            record("child", error.getMessage());
        }
        var vm = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
        for (String flag : "ErrorFile HeapDumpOnOutOfMemoryError CreateCoredumpOnCrash UsePerfData DisableAttachMechanism".split(" ")) {
            record(flag, vm.getVMOption(flag).getValue());
        }
        try (var stream = Files.newOutputStream(Path.of("..", "image", "write-test"), StandardOpenOption.CREATE_NEW)) {
            stream.write(42);
            record("imageWrite", "open");
        } catch (AccessDeniedException denied) {
            record("imageWrite", "denied");
        }
    }

    private static void fillScratch() throws IOException {
        try (var file = Files.newOutputStream(Path.of("large"))) {
            byte[] chunk = new byte[65536];
            for (int i = 0; i < 32; i++) file.write(chunk);
        }
    }

    public static void main(String[] args) throws Exception {
        System.load(Path.of("..", "image", "checks.dll").toAbsolutePath().normalize().toString());
        var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        var out = new DataOutputStream(new FileOutputStream(FileDescriptor.out));
        String mode = in.readLine();
        if (startupDiagnostics > 0) record("JVM diagnostics dropped", Integer.toString(startupDiagnostics));
        if (mode.equals("unframed")) {
            System.err.print("oops");
            System.err.flush();
            in.read();
            return;
        }
        Path cwd = Path.of("").toAbsolutePath().normalize();
        try (var runtime = Files.newInputStream(Path.of(System.getProperty("java.home"), "lib", "modules"))) {
            if (runtime.read() < 0) throw new EOFException();
        }
        record("runtime", "open");
        record("unicode", Boolean.toString(cwd.endsWith("読")));
        for (String key : new String[]{"user.home", "java.io.tmpdir"}) {
            record(key, Boolean.toString(Path.of(System.getProperty(key)).toAbsolutePath().normalize().equals(cwd)));
        }
        record("environment", System.getenv("RENKAN_PARENT") == null ? "clean" : "open");
        if (mode.equals("readonly")) {
            var vm = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
            record("ErrorFileToStderr", vm.getVMOption("ErrorFileToStderr").getValue());
            record("jvm", "answered");
        } else {
            var marker = Path.of("previous");
            Files.writeString(marker, UUID.randomUUID().toString(), StandardOpenOption.CREATE_NEW);
            record("fresh", "true");
            if (mode.equals("normal")) record("marker bytes", Long.toString(Files.size(marker)));
            if (mode.equals("readonly-file")) Files.setAttribute(marker, "dos:readonly", true);
        }
        if (mode.equals("check")) check(in);
        if (mode.equals("registry-survey")) report.append(survey());
        if (mode.equals("crash")) record("crash", "armed");
        if (mode.equals("junction")) win32("junction", junction());
        if (mode.equals("printing")) record("print", "A\033\r\t\u007fB");
        byte[] data = report.toString().getBytes(StandardCharsets.UTF_8);
        if (mode.equals("scratch")) fillScratch();
        out.writeInt(mode.equals("oversize") ? Integer.MAX_VALUE : data.length);
        if (!mode.equals("oversize")) out.write(data);
        out.flush();
        if (mode.equals("after-reply")) {
            if (in.read() != '!') throw new IOException("missing reply acknowledgement");
            fillScratch();
            in.read();
        }
        if (mode.equals("crash")) crash();
        if (mode.equals("oversize") || mode.equals("stall") || mode.equals("scratch") || mode.equals("readonly-file")) {
            in.read();
        }
    }
}
