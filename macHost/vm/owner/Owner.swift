// Owns one Linux guest for one source run. Its standard input and output carry the parent's frames,
// relayed unchanged over the guest's single vsock stream. The guest has no network, shared folder,
// clipboard, entropy, balloon, graphics, input, audio or USB device. Events go to standard error as JSON lines.
import Darwin
import Foundation
import Virtualization

let port: UInt32 = 5000

struct Options {
    var kernel = "", root = "", scratch = ""
    var scratchMiB: UInt64 = 64, cpus = 2, memoryMiB: UInt64 = 256
}

func now() -> Double {
    var time = timespec()
    clock_gettime(CLOCK_REALTIME, &time)
    return Double(time.tv_sec) * 1000 + Double(time.tv_nsec) / 1_000_000
}

func emit(_ event: String, _ extra: [String: Any] = [:]) {
    var record = extra
    record["event"] = event
    record["ms"] = now()
    guard let data = try? JSONSerialization.data(withJSONObject: record, options: [.sortedKeys]) else { exit(70) }
    FileHandle.standardError.write(data + Data("\n".utf8))
}

func badArguments() -> Never {
    emit("bad-arguments")
    exit(64)
}

func parse() -> Options {
    var options = Options()
    var args = CommandLine.arguments.dropFirst().makeIterator()
    while let flag = args.next() {
        guard let value = args.next() else { emit("bad-arguments"); exit(64) }
        switch flag {
        case "--kernel": options.kernel = value
        case "--root": options.root = value
        case "--scratch": options.scratch = value
        case "--scratch-mib":
            guard let size = UInt64(value), (1...64).contains(size) else { badArguments() }
            options.scratchMiB = size
        case "--cpus":
            let limits = VZVirtualMachineConfiguration.minimumAllowedCPUCount...VZVirtualMachineConfiguration.maximumAllowedCPUCount
            guard let count = Int(value), limits.contains(count) else { badArguments() }
            options.cpus = count
        case "--memory-mib":
            guard let size = UInt64(value), size > 0,
                  size <= VZVirtualMachineConfiguration.maximumAllowedMemorySize >> 20,
                  size << 20 >= VZVirtualMachineConfiguration.minimumAllowedMemorySize else { badArguments() }
            options.memoryMiB = size
        default: badArguments()
        }
    }
    guard !options.kernel.isEmpty, !options.root.isEmpty, !options.scratch.isEmpty else { badArguments() }
    return options
}

/// Creates the scratch disk, which must not exist yet, as a sparse file of zeros.
func createScratch(_ path: String, mib: UInt64) {
    let fd = open(path, O_RDWR | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0o600)
    guard fd >= 0 else { emit("scratch-failed", ["errno": errno]); exit(65) }
    guard ftruncate(fd, off_t(mib << 20)) == 0 else {
        let error = errno
        close(fd)
        unlink(path)
        emit("scratch-failed", ["errno": error])
        exit(65)
    }
    close(fd)
}

func transfer(_ fd: Int32, waitingFor events: Int16, operation: () -> Int) -> Int {
    while true {
        let count = operation()
        if count >= 0 { return count }
        if errno == EINTR { continue }
        guard errno == EAGAIN else { return -1 }
        var item = pollfd(fd: fd, events: events, revents: 0)
        while poll(&item, 1, -1) < 0 {
            if errno != EINTR { return -1 }
        }
    }
}

// An early frame keeps the pipe readable. Check for hangup without draining it or spinning.
func watchParentInput(_ fd: Int32, closed: @escaping () -> Void) -> DispatchSourceTimer {
    let watch = DispatchSource.makeTimerSource(queue: .main)
    watch.schedule(deadline: .now(), repeating: .milliseconds(25))
    watch.setEventHandler {
        var item = pollfd(fd: fd, events: Int16(POLLIN), revents: 0)
        let result = poll(&item, 1, 0)
        if (result < 0 && errno != EINTR) || item.revents & Int16(POLLHUP | POLLERR | POLLNVAL) != 0 {
            closed()
        }
    }
    watch.resume()
    return watch
}

final class Owner: NSObject, VZVirtualMachineDelegate, VZVirtioSocketListenerDelegate {
    let machine: VZVirtualMachine

    init(machine: VZVirtualMachine) {
        self.machine = machine
    }

    var connection: VZVirtioSocketConnection?
    var inputWatch: DispatchSourceTimer?
    var refused = 0
    var finishing = false

    func finish(_ reason: String) {
        dispatchPrecondition(condition: .onQueue(.main))
        if finishing { return }
        finishing = true
        inputWatch?.cancel()
        emit("finish", ["reason": reason, "state": machine.state.rawValue])
        DispatchQueue.main.asyncAfter(deadline: .now() + 1) { emit("stop-timeout"); exit(3) }
        if machine.canStop {
            machine.stop { error in
                emit("stopped", error.map { ["error": "\($0)"] } ?? [:])
                exit(0)
            }
        } else {
            emit("stopped", ["state": machine.state.rawValue])
            exit(0)
        }
    }

    func guestDidStop(_ virtualMachine: VZVirtualMachine) {
        emit("guest-stopped")
        exit(0)
    }

    func virtualMachine(_ virtualMachine: VZVirtualMachine, didStopWithError error: Error) {
        emit("guest-error", ["error": "\(error)"])
        exit(1)
    }

    func listener(_ listener: VZVirtioSocketListener, shouldAcceptNewConnection connection: VZVirtioSocketConnection,
                  from socketDevice: VZVirtioSocketDevice) -> Bool {
        guard self.connection == nil, !finishing else {
            refused += 1
            emit("refused", ["sourcePort": connection.sourcePort, "count": refused])
            return false
        }
        self.connection = connection
        inputWatch?.cancel()
        emit("connected", ["sourcePort": connection.sourcePort, "destinationPort": connection.destinationPort])
        relay(from: FileHandle.standardInput.fileDescriptor, to: connection.fileDescriptor, end: "parent-closed")
        relay(from: connection.fileDescriptor, to: FileHandle.standardOutput.fileDescriptor, end: "guest-closed")
        return true
    }

    func relay(from source: Int32, to target: Int32, end: String) {
        Thread.detachNewThread {
            var buffer = [UInt8](repeating: 0, count: 64 * 1024)
            var first = true
            while true {
                let count = transfer(source, waitingFor: Int16(POLLIN)) { read(source, &buffer, buffer.count) }
                if count <= 0 { break }
                if first { emit("first-bytes", ["direction": end]); first = false }
                var offset = 0
                while offset < count {
                    let written = transfer(target, waitingFor: Int16(POLLOUT)) {
                        buffer[offset..<count].withUnsafeBytes { write(target, $0.baseAddress, count - offset) }
                    }
                    if written <= 0 { DispatchQueue.main.async { self.finish(end + "-write") }; return }
                    offset += written
                }
            }
            DispatchQueue.main.async { self.finish(end) }
        }
    }
}

emit("launch", ["pid": getpid(), "parent": getppid()])
signal(SIGPIPE, SIG_IGN)
let options = parse()
createScratch(options.scratch, mib: options.scratchMiB)
atexit { unlink(options.scratch) }

let configuration = VZVirtualMachineConfiguration()
let boot = VZLinuxBootLoader(kernelURL: URL(fileURLWithPath: options.kernel))
boot.commandLine = "root=/dev/vda ro rootfstype=squashfs init=/sbin/init quiet"
configuration.bootLoader = boot
let platform = VZGenericPlatformConfiguration()
platform.machineIdentifier = VZGenericMachineIdentifier()
configuration.platform = platform
configuration.cpuCount = options.cpus
configuration.memorySize = options.memoryMiB << 20
do {
    configuration.storageDevices = [
        VZVirtioBlockDeviceConfiguration(attachment: try VZDiskImageStorageDeviceAttachment(
            url: URL(fileURLWithPath: options.root), readOnly: true)),
        VZVirtioBlockDeviceConfiguration(attachment: try VZDiskImageStorageDeviceAttachment(
            url: URL(fileURLWithPath: options.scratch), readOnly: false)),
    ]
} catch { emit("invalid", ["error": "\(error)"]); exit(66) }
configuration.socketDevices = [VZVirtioSocketDeviceConfiguration()]
configuration.networkDevices = []
configuration.directorySharingDevices = []
configuration.consoleDevices = []
configuration.entropyDevices = []
configuration.memoryBalloonDevices = []
configuration.graphicsDevices = []
configuration.keyboards = []
configuration.pointingDevices = []
configuration.audioDevices = []
configuration.usbControllers = []
do { try configuration.validate() } catch { emit("invalid", ["error": "\(error)"]); exit(66) }
emit("configured", [
    "storage": configuration.storageDevices.count, "sockets": configuration.socketDevices.count,
    "network": configuration.networkDevices.count, "sharing": configuration.directorySharingDevices.count,
    "consoles": configuration.consoleDevices.count,
    "entropy": configuration.entropyDevices.count, "balloon": configuration.memoryBalloonDevices.count,
    "graphics": configuration.graphicsDevices.count, "keyboards": configuration.keyboards.count,
    "pointing": configuration.pointingDevices.count, "audio": configuration.audioDevices.count,
    "usb": configuration.usbControllers.count,
    "machine": platform.machineIdentifier.dataRepresentation.base64EncodedString(),
])

let machine = VZVirtualMachine(configuration: configuration)
let owner = Owner(machine: machine)
machine.delegate = owner
let listener = VZVirtioSocketListener()
listener.delegate = owner
guard let socket = machine.socketDevices.first as? VZVirtioSocketDevice else { emit("invalid-socket"); exit(66) }
socket.setSocketListener(listener, forPort: port)

var sources: [DispatchSourceProtocol] = []
for number in [SIGTERM, SIGINT, SIGHUP] {
    signal(number, SIG_IGN)
    let source = DispatchSource.makeSignalSource(signal: number, queue: .main)
    source.setEventHandler { owner.finish("signal-\(number)") }
    source.resume()
    sources.append(source)
}
let parent = getppid()
if parent == 1 { emit("orphaned"); exit(67) }
let watch = DispatchSource.makeProcessSource(identifier: parent, eventMask: .exit, queue: .main)
watch.setEventHandler { owner.finish("parent-exited") }
watch.resume()
if getppid() != parent { owner.finish("parent-exited") }
owner.inputWatch = watchParentInput(STDIN_FILENO) {
    if owner.connection == nil { owner.finish("parent-closed") }
}

machine.start { result in
    switch result {
    case .success: emit("started")
    case .failure(let error): emit("start-failed", ["error": "\(error)"]); exit(1)
    }
}
dispatchMain()
