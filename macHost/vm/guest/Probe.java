import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Trusted synthetic guest probe. It speaks ADR 0043's frames on standard input and output, answers the
 * open with what its mode measured, and blocks forever on a call whose argument is "block".
 */
public final class Probe {
    static final int HELLO = 1, OPEN = 2, CALL = 3, CANCEL = 4, ANSWER = 5, ANSWER_END = 6, CREDIT = 7, CLOSE = 13;
    static final int MAX_DATA = 64 * 1024;
    static final DataOutputStream out = new DataOutputStream(new FileOutputStream(FileDescriptor.out));

    public static void main(String[] args) throws Exception {
        DataInputStream in = new DataInputStream(new FileInputStream(FileDescriptor.in));
        frame(HELLO, 0, new byte[0]);
        while (true) {
            int version;
            try {
                version = in.readUnsignedByte();
            } catch (EOFException end) {
                return;
            }
            int type = in.readUnsignedByte(), id = in.readInt(), length = in.readInt();
            if (version != 1 || length < 0 || length > 256 * 1024) System.exit(3);
            byte[] payload = in.readNBytes(length);
            if (payload.length != length) return;
            switch (type) {
                case OPEN -> answer(0, open(payload));
                case CALL -> {
                    String argument = new String(payload, 1, payload.length - 1, StandardCharsets.UTF_8);
                    if (argument.equals("block")) {
                        Thread blocked = new Thread(() -> {
                            while (true) {
                                try {
                                    Thread.sleep(Long.MAX_VALUE);
                                } catch (InterruptedException ignored) {
                                }
                            }
                        }, "blocked-call-" + id);
                        blocked.start();
                        while (blocked.getState() != Thread.State.TIMED_WAITING) {
                            if (!blocked.isAlive()) throw new IOException("blocked call ended");
                            Thread.yield();
                        }
                        frame(ANSWER, id, "blocked".getBytes(StandardCharsets.US_ASCII));
                    } else {
                        answer(id, "unknown " + argument);
                    }
                }
                case CANCEL, CREDIT -> { }
                case CLOSE -> System.exit(0);
                default -> System.exit(4);
            }
        }
    }

    static synchronized void frame(int type, int id, byte[] payload) throws IOException {
        out.writeByte(1);
        out.writeByte(type);
        out.writeInt(id);
        out.writeInt(payload.length);
        out.write(payload);
        out.flush();
    }

    static void answer(int id, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        for (int at = 0; at < bytes.length; at += MAX_DATA) {
            byte[] chunk = java.util.Arrays.copyOfRange(bytes, at, Math.min(bytes.length, at + MAX_DATA));
            frame(ANSWER, id, chunk);
        }
        frame(ANSWER_END, id, new byte[0]);
    }

    static String open(byte[] payload) throws Exception {
        DataInputStream data = new DataInputStream(new java.io.ByteArrayInputStream(payload));
        long source = data.readLong();
        Map<String, String> settings = new LinkedHashMap<>();
        for (int i = data.readInt(); i > 0; i--) settings.put(text(data), text(data));
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("source", source);
        report.put("pid", ProcessHandle.current().pid());
        report.put("uptime", read("/proc/uptime").trim());
        report.put("release", read("/proc/sys/kernel/osrelease").trim());
        report.put("bootId", read("/proc/sys/kernel/random/boot_id").trim());
        String mode = settings.getOrDefault("mode", "hello");
        String marker = settings.getOrDefault("marker", "");
        switch (mode) {
            case "hello" -> { }
            case "spawn" -> spawn(report);
            case "write" -> write(marker, report);
            case "read" -> look(marker, report);
            case "scan" -> scan(report);
            case "tree" -> tree(report);
            default -> report.put("error", "unknown mode " + mode);
        }
        return json(report);
    }

    static String text(DataInputStream data) throws IOException {
        byte[] bytes = new byte[data.readInt()];
        data.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    static void spawn(Map<String, Object> report) throws Exception {
        Process shell = new ProcessBuilder("/bin/sh", "-c",
                "setsid /bin/sleep 2147483 </dev/null >/dev/null 2>&1 & echo $!").start();
        String pid = new String(shell.getInputStream().readAllBytes(), StandardCharsets.US_ASCII).trim();
        report.put("shellExit", shell.waitFor());
        report.put("grandchild", Long.parseLong(pid));
        for (int i = 0; i < 100; i++) {
            String[] stat = stat(pid);
            if (stat != null && stat[3].equals("1") && stat[5].equals(pid)) break;
            Thread.sleep(10);
        }
        String[] stat = stat(pid);
        report.put("grandchildParent", stat == null ? "gone" : stat[3]);
        report.put("grandchildSession", stat == null ? "gone" : stat[5]);
        report.put("grandchildState", stat == null ? "gone" : stat[2]);
    }

    static String[] stat(String pid) {
        try {
            String line = read("/proc/" + pid + "/stat");
            return (pid + " (x) " + line.substring(line.lastIndexOf(')') + 2)).split(" ");
        } catch (IOException gone) {
            return null;
        }
    }

    static void write(String marker, Map<String, Object> report) throws Exception {
        byte[] bytes = (marker + "\n").getBytes(StandardCharsets.US_ASCII);
        report.put("tmp", attempt(() -> Files.write(Path.of("/tmp/marker"), bytes)));
        report.put("scratch", attempt(() -> {
            try (RandomAccessFile scratch = new RandomAccessFile("/dev/vdb", "rws")) {
                scratch.write(bytes);
                scratch.seek(scratch.length() - 4096);
                scratch.write(bytes);
            }
        }));
        report.put("hostname", attempt(() -> Files.write(Path.of("/proc/sys/kernel/hostname"), marker.getBytes())));
        report.put("domainname", attempt(() -> Files.write(Path.of("/proc/sys/kernel/domainname"), marker.getBytes())));
        report.put("kmsg", attempt(() -> Files.write(Path.of("/dev/kmsg"), bytes)));
        report.put("rootFile", attempt(() -> Files.write(Path.of("/opt/marker"), bytes)));
        report.put("rootDevice", attempt(() -> {
            try (RandomAccessFile root = new RandomAccessFile("/dev/vda", "rw")) {
                root.write(bytes);
            }
        }));
        Map<String, Object> control = new LinkedHashMap<>();
        look(marker, control);
        report.put("control", json(control));
    }

    interface Action {
        void run() throws Exception;
    }

    static String attempt(Action action) {
        try {
            action.run();
            return "ok";
        } catch (Exception failure) {
            return failure.getClass().getSimpleName() + ": " + failure.getMessage();
        }
    }

    static void look(String marker, Map<String, Object> report) throws Exception {
        byte[] needle = marker.getBytes(StandardCharsets.US_ASCII);
        try (Stream<Path> files = Files.list(Path.of("/tmp"))) {
            report.put("tmpEntries", files.map(Path::toString).toList().toString());
        }
        report.put("scratchHasMarker", contains("/dev/vdb", needle));
        report.put("scratchNonZeroBytes", nonZero("/dev/vdb"));
        report.put("rootHasMarker", contains("/dev/vda", needle));
        report.put("hostname", read("/proc/sys/kernel/hostname").trim());
        report.put("domainname", read("/proc/sys/kernel/domainname").trim());
        Process dmesg = new ProcessBuilder("/bin/dmesg").start();
        String log = new String(dmesg.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        report.put("kernelLogExit", dmesg.waitFor());
        report.put("kernelLogHasMarker", log.contains(marker));
        report.put("kernelLogLines", log.lines().filter(line -> !line.isBlank()).count());
        report.put("deviceTreeSha256", digest("/sys/firmware/fdt"));
    }

    static boolean contains(String device, byte[] needle) throws IOException {
        try (InputStream input = new FileInputStream(device)) {
            byte[] block = new byte[1 << 20];
            byte[] carry = new byte[0];
            int read;
            while ((read = input.readNBytes(block, 0, block.length)) > 0) {
                byte[] window = new byte[carry.length + read];
                System.arraycopy(carry, 0, window, 0, carry.length);
                System.arraycopy(block, 0, window, carry.length, read);
                if (indexOf(window, needle) >= 0) return true;
                carry = java.util.Arrays.copyOfRange(window, Math.max(0, window.length - needle.length + 1), window.length);
            }
        }
        return false;
    }

    static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) if (haystack[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }

    static long nonZero(String device) throws IOException {
        long count = 0;
        try (InputStream input = new FileInputStream(device)) {
            byte[] block = new byte[1 << 20];
            int read;
            while ((read = input.readNBytes(block, 0, block.length)) > 0)
                for (int i = 0; i < read; i++) if (block[i] != 0) count++;
        }
        return count;
    }

    static String digest(String path) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(Path.of(path))));
        } catch (Exception failure) {
            return "unreadable: " + failure.getMessage();
        }
    }

    static void scan(Map<String, Object> report) throws Exception {
        report.put("net", list("/sys/class/net"));
        StringBuilder devices = new StringBuilder();
        for (String device : list("/sys/bus/virtio/devices").split(",")) {
            if (device.isEmpty()) continue;
            devices.append(device).append('=').append(read("/sys/bus/virtio/devices/" + device + "/device").trim()).append(' ');
        }
        report.put("virtio", devices.toString().trim());
        report.put("block", list("/sys/block"));
        report.put("mounts", read("/proc/mounts"));
        report.put("addressFamilies", read("/proc/net/protocols").lines().count());
        report.put("host", run("/sbin/vscan", "2", "1", "65535"));
        report.put("local", run("/sbin/vscan", "1", "1", "1024"));
        report.put("hypervisor", run("/sbin/vscan", "0", "1", "1024"));
    }

    /** Each device tree property the guest sees, with a digest of its value, to compare two runs. */
    static void tree(Map<String, Object> report) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        StringBuilder properties = new StringBuilder();
        try (Stream<Path> paths = Files.walk(Path.of("/sys/firmware/devicetree/base"))) {
            for (Path path : paths.filter(Files::isRegularFile).sorted().toList()) {
                byte[] value = Files.readAllBytes(path);
                properties.append(path.toString().substring(29)).append(' ').append(value.length).append(' ')
                        .append(HexFormat.of().formatHex(sha.digest(value), 0, 8)).append('\n');
            }
        }
        report.put("properties", properties.toString());
    }

    static String list(String directory) {
        try (Stream<Path> entries = Files.list(Path.of(directory))) {
            return String.join(",", entries.map(path -> path.getFileName().toString()).sorted().toList());
        } catch (IOException failure) {
            return "unreadable: " + failure.getMessage();
        }
    }

    static String run(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return output + "exit " + process.waitFor();
    }

    static String read(String path) throws IOException {
        return Files.readString(Path.of(path));
    }

    static String json(Map<String, Object> map) {
        StringBuilder text = new StringBuilder("{");
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            if (text.length() > 1) text.append(',');
            text.append(quote(entry.getKey())).append(':');
            Object value = entry.getValue();
            text.append(value instanceof Number || value instanceof Boolean ? value.toString() : quote(String.valueOf(value)));
        }
        return text.append('}').toString();
    }

    static String quote(String value) {
        StringBuilder text = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            if (c == '"' || c == '\\') text.append('\\').append(c);
            else if (c < 0x20) text.append(String.format("\\u%04x", (int) c));
            else text.append(c);
        }
        return text.append('"').toString();
    }
}
