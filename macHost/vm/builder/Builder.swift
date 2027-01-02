// Boots the trusted Linux build environment: NAT network, one shared folder and a work disk.
// It never runs extension code and is never packaged. The gate owner in ../owner has none of these devices.
import Foundation
import Virtualization

struct Options {
    var kernel = "", initrd = "", share = "", disk = "", cmdline = "console=hvc0"
    var cpus = 4, memoryMiB: UInt64 = 4096
}

func parse() -> Options {
    var options = Options()
    var args = CommandLine.arguments.dropFirst().makeIterator()
    while let flag = args.next() {
        guard let value = args.next() else { fatalError("\(flag) needs a value") }
        switch flag {
        case "--kernel": options.kernel = value
        case "--initrd": options.initrd = value
        case "--share": options.share = value
        case "--disk": options.disk = value
        case "--cmdline": options.cmdline = value
        case "--cpus": options.cpus = Int(value)!
        case "--memory-mib": options.memoryMiB = UInt64(value)!
        default: fatalError("Unknown flag \(flag)")
        }
    }
    return options
}

final class Watcher: NSObject, VZVirtualMachineDelegate {
    func guestDidStop(_ virtualMachine: VZVirtualMachine) {
        FileHandle.standardError.write("builder: guest stopped\n".data(using: .utf8)!)
        exit(0)
    }

    func virtualMachine(_ virtualMachine: VZVirtualMachine, didStopWithError error: Error) {
        FileHandle.standardError.write("builder: stopped with \(error)\n".data(using: .utf8)!)
        exit(1)
    }
}

let options = parse()
let configuration = VZVirtualMachineConfiguration()
let boot = VZLinuxBootLoader(kernelURL: URL(fileURLWithPath: options.kernel))
boot.initialRamdiskURL = URL(fileURLWithPath: options.initrd)
boot.commandLine = options.cmdline
configuration.bootLoader = boot
configuration.platform = VZGenericPlatformConfiguration()
configuration.cpuCount = options.cpus
configuration.memorySize = options.memoryMiB << 20
let console = VZVirtioConsoleDeviceSerialPortConfiguration()
console.attachment = VZFileHandleSerialPortAttachment(fileHandleForReading: nil, fileHandleForWriting: FileHandle.standardOutput)
configuration.serialPorts = [console]
let network = VZVirtioNetworkDeviceConfiguration()
network.attachment = VZNATNetworkDeviceAttachment()
configuration.networkDevices = [network]
let share = VZVirtioFileSystemDeviceConfiguration(tag: "share")
share.share = VZSingleDirectoryShare(directory: VZSharedDirectory(url: URL(fileURLWithPath: options.share), readOnly: false))
configuration.directorySharingDevices = [share]
configuration.storageDevices = [VZVirtioBlockDeviceConfiguration(attachment:
    try! VZDiskImageStorageDeviceAttachment(url: URL(fileURLWithPath: options.disk), readOnly: false))]
configuration.entropyDevices = [VZVirtioEntropyDeviceConfiguration()]
try! configuration.validate()

let watcher = Watcher()
let machine = VZVirtualMachine(configuration: configuration)
machine.delegate = watcher
signal(SIGINT, SIG_IGN)
let interrupt = DispatchSource.makeSignalSource(signal: SIGINT, queue: .main)
interrupt.setEventHandler { machine.stop { _ in exit(130) } }
interrupt.resume()
machine.start { result in
    if case .failure(let error) = result {
        FileHandle.standardError.write("builder: start failed \(error)\n".data(using: .utf8)!)
        exit(1)
    }
}
dispatchMain()
