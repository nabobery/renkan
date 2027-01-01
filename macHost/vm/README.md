# macOS Linux guest prototype

A Linux guest under Virtualization.framework met gates 1 to 4, 6 and 7 on this Mac. Gate 5 passed only after an extra re-seal step, because Compose's `packageDmg` strips the owner's entitlement. A clean install with Open Anyway is unverified. Each PASS holds only for the synthetic probe on one Mac.

Stage 1 added gates 8, 9 and 11. The owner now names its VM through public socket options and binds that record to the peer's audit token. An unwired macOS `HelperProcess` adapter confirms both exits and recovers at startup, and refuses whenever its evidence is incomplete, late or ambiguous. After a review, gates 1 to 4, 6, 8, 9 and 11 were rerun with the revised owner and adapter. Gate 10 measures which of the app's TCC grants the VM uses. It needs the Mac's owner to answer a prompt and has not run. Gate 5 has not been rerun with the stage-1 owner. Its last result is kept under `superseded` in the record.

The prototype runs trusted synthetic code only. No extension JAR has run in the guest. The desktop app and its release packaging are unchanged. Extensions stay off on macOS. Run `python3 macHost/vm/run.py` to print the [recorded checks](measurement.json) without building or launching anything.

## Design

One source run gets one VM. The parent (here `parent.py`, later `HelperSupervisor`) starts the owner and speaks [ADR 0043](../../docs/adr/0043-desktop-helper-process-and-protocol.md)'s frames on its standard input and output. The owner relays those bytes unchanged over a single vsock stream to the guest.

| Part | What it is |
| --- | --- |
| `owner/Owner.swift` | The owner. Ad-hoc signed with hardened runtime and only `com.apple.security.virtualization`. When the guest connects, it names the VZ service that holds the other end of the stream and refuses the connection if that process does not check out (see [Attribution](#attribution)). Boots one VM: 2 vCPUs, 256 MiB, a read-only squashfs root, a fresh 64 MiB scratch disk it creates with `O_EXCL`, and one vsock device. It configures no network, shared folder, console or clipboard device, no serial port, entropy, balloon, graphics, input, audio or USB. It listens on vsock port 5000, accepts the first connection and refuses every later one. Before the guest connects, the owner watches the input pipe for hangup without consuming frames. It stops the VM when its input closes, its parent exits (kqueue), it gets SIGTERM, SIGINT or SIGHUP, or the guest closes the stream. If the stop does not complete within 1 s, it exits anyway. |
| `responsibility/host.c` | A test helper app, `app.renkan.test.vmhost`, that LaunchServices starts. It starts the owner as an ordinary child. Gates 9 and 10 use it. |
| `shared/.../source/MacGuestLauncher.kt` | The macOS `HelperLauncher` and `HelperProcess` adapter in `jvmMain`. Nothing wires it into the app. See [Exit and recovery in the adapter](#exit-and-recovery-in-the-adapter). |
| `launch.c` | Probe-only launcher. Uses Darwin’s private `responsibility_spawnattrs_setdisclaim` with `POSIX_SPAWN_SETEXEC` so the owner has its own responsible PID. It replaces itself with the owner at the same PID. It is not in the DMG. |
| `guest/init.c` | PID 1. Mounts `/dev`, `/proc`, `/sys` and a 32 MiB `/tmp`, connects to the host's vsock port 5000, hands the stream to the JVM as fds 0 and 1, and powers off when the JVM exits. |
| `guest/Probe.java` | The trusted JVM probe. Sends hello, answers the open with what its mode measured, and acknowledges the `block` call with one data frame after its thread enters `TIMED_WAITING`. It never ends that answer. |
| `guest/vscan.c` | Tries ports 1–65,535 on CID 2 and 1–1,024 on CIDs 0 and 1. Each scan must report exactly that many connection resets, zero open ports and exit 0. |
| `guest/kernel.fragment`, `guest/kernel.config` | Linux 6.18.71 for arm64: tinyconfig plus the fragment. No modules, no initramfs, no IPv4 or IPv6, no Unix sockets, no network or 9p drivers. `kernel.config` is the full result that builds use. |
| `guest/build.sh` | The build recipe, run inside the build guest: kernel, static init and scanner, jlinked `java.base` runtime with a CDS archive, busybox and musl from the minirootfs, squashfs root. |
| `builder/Builder.swift` | Boots the trusted build environment from Alpine's signed `linux-virt` kernel, with NAT, one shared folder and a work disk. It is never packaged and runs no extension code. |
| `parent.py` | The Renkan-side parent of one run. It validates each frame header before reading the payload. |
| `events/` | The Apple Events test receiver and an ordinary host sender. |
| `package/probe-resources.gradle` | A Gradle init script that gives the probe and baseline separate build directories. Only the probe adds the owner and guest assets as app resources and restores the owner's executable bit. Release packaging never passes it. |

## Gate results

Recorded on macOS 26.5.2 (25F84), Mac16,1, arm64, Xcode 26.2, with Docker's VZ VM running throughout as a bystander. The owner's CDHash was `b2c16e250a4e9b0353e76313a717772b0b472083`. Gate 5 is the earlier owner's result, `770a3f67069877dd97285dec1140a7acc8d2bd26`.

| Gate | Result | Evidence on this Mac | What would falsify it |
| --- | --- | --- | --- |
| 1. One owner per source run | PASS | `codesign` shows only the virtualization entitlement, ad hoc with hardened runtime. In both runs the owner named its VM by the socket peer. That VM was the only new `com.apple.Virtualization.VirtualMachine` process, had parent 1 and had the owner as its responsible PID. The owner configured two disks and one socket device. A source check excludes serial ports and console attachments. The guest saw virtio devices `0x0002`, `0x0002` and `0x0013` only, no network interface but `lo`, and a read-only squashfs root. The trusted JVM answered the framed open. A second guest connection to port 5000 was refused. | VZ exposing another device or host endpoint by default on another macOS version. The owner gaining an entitlement or device. The guest finding a host service the scan missed. |
| 2. Termination | PASS | All 17 trials started with a detached sleeping grandchild and a guest acknowledgement of the blocked call. Polling confirmed both exits within 7.27 ms in every trial. kqueue `NOTE_EXIT` reported both within 7.27 ms. After owner SIGKILL the VM's exit was confirmed up to 4.62 ms after the owner's. The parent detected owner death through `owner.poll()`. The table below separates the observations. | An unconfirmed VM exit, a second VM or an unobserved descendant. |
| 3. No carried state | PASS | Source A wrote a random marker to `/tmp`, both ends of the scratch device, the hostname, the domain name and the kernel log. Its own reads found the marker in each of them. Writes to the root file system and the root device were refused. Source B, in the next run, found no `/tmp` entries and an all-zero scratch device. It found no marker in the root device, the kernel log, the hostname (`guest`) or the domain name (`(none)`). The boot IDs and VZ machine identifiers differed. Across two boots, the only device-tree difference was `/chosen/kaslr-seed`. Run C recorded resets across all three scanned ranges. The root image's SHA-256 did not change, and the parent removed all three scratch directories before runner cleanup. | B finding A's marker in a channel this probe does not search, such as host-side VZ caches or timing between concurrent VMs. A later design that reuses scratch, attaches a persistent disk, saves VM state or boots through EFI with a variable store. |
| 4. Apple Events | PASS for host control and guest scan. Guest denial UNVERIFIED | A receiver app built for this test accepted `aevt`/`odoc` from the host's `open` process, whose PID matched the event's sender. A custom event's no-prompt preflight returned -1744 (`errAEEventWouldRequireUserConsent`), so it was not sent. A fresh scan with the gate 1 artifact hashes found only loopback and connection resets on CID 2 ports 1–65,535 and CIDs 1 and 0 ports 1–1,024. The receiver's registration was removed afterwards. | Any host endpoint reachable from the guest, which would let a host-side relay send events. No Apple Event was attempted from the guest. ADR 0041 still requires an affirmative result for a reachable target. |
| 5. Packaging | PASS with the earlier owner and a required post-package re-sign step. Not rerun with the stage-1 owner. Clean install UNVERIFIED | Compose copied the owner as `rw-r--r--`. Even with the executable bit restored, the packaged owner lost hardened runtime and its entitlement. VZ refused to boot (code 2). The DMG’s app also lost hardened runtime and its JVM entitlements. The re-signed app passed deep strict verification, started with a temporary library and exited. Its nested owner booted a guest that answered. `spctl` rejected the quarantined image, app and helper. None was launched quarantined. | Gatekeeper or App Translocation blocking the nested helper on a clean install. Changes to Compose or jpackage signing. |
| 6. Budgets | PASS | Gate 5 measured DMG growth of 24.94 MiB, from 78,732,574 to 104,888,846 bytes, with the earlier owner. The kernel is 4,415,496 bytes and the root image 23,117,824. In 12 sequential cold starts with warm file caches, under a load average of 4.3–5.6 from other work on the Mac, the median hello took 461 ms. The open answer took a median 487 ms and at most 1,827 ms. The observed maxima for owner and VM together were 124.89 MiB resident and 104.66 MiB physical footprint. | Slower hardware, a cold file cache, first-launch assessment, concurrent VMs or real extension code. |
| 7. GPL | PASS for this build environment | `kernel.config` is committed. The source tarball is pinned by SHA-256 and its checksum file passed the kernel.org autosigner's signature. Two builds from fresh extractions, in separate boots of the build guest, produced the same Image (`576c88519c4f2db614548bd60b742b28beecad72530b0dae452e699016091c75`). Two root image builds also matched (`fe7e0b518d146578bf5b2329423e396debfae70df1302be8d0d7ee492bdfe9d9`). All 55 APK hashes and 70 installed versions matched `guest/buildenv.lock`. Source publication is planned below. | A different build path, host or toolchain version. Both runs used the same Mac, path and Alpine packages. Alpine removes superseded package versions from its repositories, so the lock alone does not guarantee a later rebuild. |
| 8. Attribution and exit beside another VM | PASS | 40 blocked-call trials ran with a decoy guest of ours running and Docker's VM alive. They covered cancellation, parent SIGKILL, owner SIGKILL and SIGTERM, with the owner started through the probe launcher and as a plain child. In every trial the owner named its VM by the socket peer, bound to its audit token. That VM was the only new VZ process beside the decoy, and the decoy survived untouched. Both exits were confirmed by polling and by kqueue within 8.16 ms in 39 trials, and within 134.64 ms by polling and 135.20 ms by kqueue in the first probe-launcher cancellation, where owner and VM both took that long to stop. In 10 pairs, two owners started together named distinct VMs, and stopping one left the other untouched. In 10 trials the parent killed its owner after the VM started and before the guest connected. The gate requires that the owner named no VM through its end and that one VZ process missing from the inventory taken before the run was there when it died. The unnamed-VM rule then confirmed the exit in 9.8–10.5 ms. When a decoy started inside that window, the rule refused, then cleared once the decoy ended. | A VZ release that hands the owner a socket whose peer is not the service, or runs one VM in several processes. |
| 9. Responsibility | PASS | Measured with Darwin's private responsibility lookup, as research evidence only. Through the probe launcher the owner, and so its VM, was its own responsible process. As a plain child, in gate 8, the owner and the VM were attributed to the app that started the chain, here the terminal host. In 3 trials, a test helper app started through LaunchServices was its own responsible process, with parent 1, and its child owner and that owner's VM were attributed to it. The VZ service (bundle version 259.6.4) carries `com.apple.private.tcc.check-allow-on-responsible-process` for `kTCCServiceSystemPolicyRemovableVolumes` only. | A macOS release that changes responsibility for LaunchServices-started apps or the VZ service's entitlement. |
| 10. TCC grants | NOT RUN | The harness builds the test helper app and a disposable 64 MiB APFS disk image. `diskutil` reports the image as removable, ejectable and not internal. The run waits for the Mac's owner, once to choose Allow and once to choose Don't Allow. See [Measuring TCC grants](#measuring-tcc-grants). | |
| 11. JVM adapter | PASS | `--live adapter` ran `MacGuestLiveTest` once under a fresh invocation ID, with `MacGuestLauncher` driving the real owner and guest, 20 trials in all. For 5 graceful ends, hello came in 254–282 ms and the end was confirmed 3–6 ms after the request. For 5 SIGKILLs of a child JVM playing the app, the next start accounted for its guest and removed the scratch in 55–94 ms. It took 47–60 ms for 5 cases that killed the owner too and left its scratch file. For 5 restarts while the earlier owner still ran, the start ended that owner and confirmed its VM in 50–65 ms, and the first run's end left the second run's record in place. Recovery now reads the whole process table and takes the ledger's lock, and took 14–38 ms before. The results name the SHA-256 of the owner, kernel and root, of the adapter's and the test's sources, the macOS version and the invocation ID, which `--live adapter` checks. | Attribution or recovery that differs in the packaged app, which starts the owner from the JVM launcher. |

The earlier probe’s two root builds matched at `32ec424fc594f4b9bf4afbb94eae99cee6b9280df4fe3926b6f74aed367bbf8c`. The earlier owner's gates booted `a2fbf4dddba9d473bdb9b8432444f584e3249ffb7db5fa3184f6c0dee02bf8e9`. Its `Probe.java` predates the committed one. An unpacked comparison found `opt/probe/Probe.class` to be the only differing file. The kernel hash stayed the same throughout.

Each gate’s SHA-256 fingerprint covers the host (macOS version and build, hardware model, architecture and Xcode), owner CDHash, guest build pairs and build input hashes. The report also compares the recorded build inputs with the checkout and marks every gate STALE when any file differs. Before stage 1 it compared the record only with itself, so the earlier results still printed PASS after `Probe.java` and `probe-resources.gradle` changed. A new build moves results with a different fingerprint under `superseded`, together with the build they describe.

### Exit and memory observations

Each trial started a `setsid sleep` grandchild through `sh`. The guest reported state `S`, parent 1 and a session equal to the grandchild’s PID. The observer used a monotonic clock from the trigger and polled libproc at nominal 0.5 ms intervals, with the owner checked first on each poll. It also read a kqueue with `NOTE_EXIT` registered for both PIDs once the owner named its VM. It checked each identity again after registering. These are times of observation.

| Trigger | Trials | Owner gone (ms) | VM gone (ms) | Stop path |
| --- | ---: | ---: | ---: | --- |
| Cancel, close and terminate | 5 | 1.91–3.40 | 0.65–1.30 | Parent input closed |
| Parent SIGKILL | 5 | 2.69–3.82 | 1.31–2.62 | Parent input closed |
| Owner SIGKILL | 5 | 0.64–2.65 | 1.94–7.27 | Parent polled owner exit. VM exit took up to 4.62 ms longer to observe. |
| Parent SIGKILL with input held open | 1 | 3.87 | 2.14 | kqueue reported parent exit |
| Owner SIGTERM with input open | 1 | 3.58 | 2.09 | Owner handled signal 15 |

On owner SIGKILL the parent removed the leftover scratch file and directory. On parent SIGKILL the owner unlinked the file and the runner recovered the empty directory.

The runner starts sampling on the owner launch notification, nominally every 5 ms. Across the 12 starts, the first sample came 1.26–19.70 ms after launch. The first-to-last valid sample span covered 95.6–98.3% of launch through confirmed exit (median 97.0%). Simultaneous owner and VM samples spanned a median 67.6%. They start only once the owner has named its VM, when the guest connects. Earlier runs took the VM from the process inventory at launch. Brief spikes can fall outside those samples. After 3 s blocked, owner and VM resident sizes were 11.86 and 51.66 MiB, with footprints of 11.42 and 92.34 MiB.

### Attribution

VZ hands the owner each guest connection as the file descriptor of a local (`AF_UNIX`) socket. The Virtualization service holds the other end. The owner reads the peer with `getsockopt` options `LOCAL_PEERPID` and `LOCAL_PEERTOKEN`. It then reads that process in the `sysctl` process table (`KERN_PROC_PID` and `KERN_PROCARGS2`) between two calls to `proc_pidpath_audittoken` with the peer's audit token. The kernel answers that call only while the token's PID version matches the live process, so a PID that changed hands between the two calls fails the second. A PID never returns to an earlier version, so the record read between them belongs to the token's process. The owner requires the VZ service's executable path at all three reads and a start no earlier than its own. It then reports the PID, start time and PID version on its error stream before it relays a byte. Any other result refuses the connection and stops the VM.

These are public interfaces: `sys/un.h` in the SDK declares both options, `libproc.h` declares `proc_pidpath_audittoken` for macOS 11 and later, and `sysctl` is public BSD. On this Mac the call refused a token with a bumped PID version, a token whose process had since called `exec`, and one whose process had exited, each with `ESRCH`. The `unix(4)` man page documents only `LOCAL_PEERCRED`, which carries no PID. No document promises that the guest's socket is a local socket with the service as its peer. Each run therefore tests it. The adapter takes the macOS versions it may start owners on from its caller. Nothing wires it into the app yet, so no production list of verified versions exists. VZ's own API exposes no service PID, and the XPC connection belongs to the framework. `launchctl print pid/<owner>` listed the service with its PID in one exploratory run and without it in another, and its output is documented as not API.

The peer credentials name the process that connected the socket. If that process passed its descriptor to another, the credentials would still name it, so they do not prove that the service still holds the other end. The peer must be Apple's VZ service binary, which is why the owner accepts this.

Before the guest connects there is no peer to read. If the owner ends in that window, no VZ process that was missing from the inventory taken before the owner started may remain. That rule reads no clock, so a backward clock step cannot hide a VM. A VM another app started earlier, such as Docker's, does not count. One started during the window keeps the exit unconfirmed until it ends (gate 8).

### Exit and recovery in the adapter

`MacGuestLauncher` runs the owner as a child of the JVM and reads its reports from the error stream. The guest's stream stays shut until the owner has named its VM with its PID version and that process checks out in the table through `ProcessHandle`. It must run the VZ service, hold the start time the owner reported, have started no earlier than the owner and be missing from the inventory taken before the owner started. `killTree` kills the owner only. No VZ process is ever signalled.

`awaitExit` returns true only after the owner's exit, the end of its reports, the named VM's absence, or no unnamed candidate left, and the removal of the run's scratch directory and record. Each observation must finish before the deadline. One that finishes after it counts for nothing. The process table answers each PID in one of three ways: no process holds it, another process holds it (the start time differs), or the process could not be read. Only the first two count as gone. A process with the recorded start time and another executable counts as neither. An unnamed candidate is any process of Renkan's user that runs the VZ service, or whose executable the table does not show, and that is missing from the inventory. A table read that finds a process of that user without a start time settles nothing. If the wall clock drifts more than 2 s from the monotonic clock during a run, the inventory settles nothing either.

The state directory holds a `lock` file, one `run-<uuid>.record` per run and a `runs/run-<uuid>/` scratch directory per run. The adapter resolves the directory once, then requires on every use that it still resolves there, that it and everything in it belongs to Renkan's user and is writable by nobody else, and that none of it is a link. Anything else in it refuses every start. Every change to the ledger holds the lock, first within the JVM and then as a file lock across processes. A run writes and removes only its own record. It writes through a temporary file created exclusively without following links, then renames it over the record. A record changes only if it still holds what the run last wrote.

Before the owner starts, the adapter records the run: its scratch directory, the wall clock, and the inventories of processes that run the owner's executable or the VZ service. It then adds the owner's PID, start time and executable, and later the VM's with its PID version. If anything fails after the owner started, the adapter closes the owner's input, waits 2 s for a graceful end, kills it, and removes the record only once both exits are confirmed. The next start reads every record first. A record that could not have come from the configured owner refuses every start, for example a record whose owner runs another executable or whose VM is not the VZ service. The next start kills an earlier owner only if its PID, start time and the configured owner executable all match. It waits up to the 5 s exit limit for each run's owner and VM to be gone, then removes that run's scratch directory and record. While anything stays unconfirmed, or a record or the table cannot be read, it throws and starts nothing. `HelperSupervisor` reports that as unavailable and tries again on the next start.

`MacGuestLauncherTest` covers these rules with fakes. Its 13 regressions for the review's findings failed against the previous adapter: a planted record naming a live VZ process as the owner, a record whose VM is not the service, one run's end erasing another's record, a lock held by another process, a link in place of `runs` or of a partial record, a state directory others can write, an unexpected entry, a failure after spawn, a backward clock step, a confirmation after its deadline during exit and during recovery, and a report without the PID version. `SystemProcessTableTest` showed that the table reported a zombie as gone. The tests need POSIX permissions and skip on Windows.

## Inputs

The four downloads are pinned in [pins.json](pins.json) and checked before use. `run.py --fetch` downloads them under `build/downloads/`.

| Input | URL | SHA-256 | Publisher check |
| --- | --- | --- | --- |
| Linux 6.18.71 source | https://cdn.kernel.org/pub/linux/kernel/v6.x/linux-6.18.71.tar.xz | `d11c81147c62c5e79497a5b21c53e157cc76ffca768b677f52d8433664896536` | `sha256sums.asc`, good signature from the Kernel.org checksum autosigner, key `B8868C80BA62A1FFFAF5FDA9632D3A06589DA6B1` |
| Alpine 3.25.1 minirootfs, aarch64 | https://dl-cdn.alpinelinux.org/alpine/v3.25/releases/aarch64/alpine-minirootfs-3.25.1-aarch64.tar.gz | `ec3045bc27d4fdb0a6f4405f7f8a71058477832225c03f853f062e949d442964` | Published `.sha256`, and a good `.asc` signature from Natanael Copa, key `0482D84022F52DF1C4E7CD43293ACD0907D9495A` |
| Alpine `linux-virt` 7.3.11-r0, aarch64, the build guest's kernel only | https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/linux-virt-7.3.11-r0.apk | `4562d3208109d16b778cc01842be2c3372d4b7a9d57c34b410e130fd27ac74ee` | The package's RSA signature by a key in the verified minirootfs, and its data hash |
| Temurin JDK 21.0.13.1+2, Alpine aarch64 | https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/OpenJDK21U-jdk_aarch64_alpine-linux_hotspot_21.0.13.1_2.tar.gz | `8e3ef290b2c182fed0f4318dfb928cde1f5b95bf5c28ff4bb236d38b0b177a74` | Adoptium's `.sha256.txt` and API checksum. The `.sig` was not checked, because the signing key could not be imported with a user ID |

### Build guest and package cache

NAT is an accepted input only for the trusted build guest to obtain Alpine’s signed toolchain packages through `apk`. The runtime owner has no network device. Keep the Alpine 3.25 `main/aarch64` cache outside releases. Before building, populate `build/share/apk-cache/` from that cache with the exact filenames in `guest/buildenv.lock`. The four pinned downloads alone do not include the toolchain.

`guest/install.sh` compares every cached APK name and SHA-256 with the lock before installation. It installs the local files with `apk --no-network`, using Alpine’s keys in the pinned minirootfs. The disposable RAM filesystem needs `--force-non-repository` to permit packages that disappear on reboot. It then compares the complete installed version list with the lock and checks the required package names. The cache has the compiler and dependencies directly, so the build omits the uncached `build-base` metapackage. Missing, additional or changed APKs and version drift stop the build.

## Reproduce

Use an Apple silicon Mac with Xcode. Probe downloads and build products stay under `macHost/vm/build/`. The Gradle wrapper keeps its usual logs in the repository’s `build/gradle-logs/`. Run the long steps through `agent-heavy run --label <name> --`.

| Command after `python3 macHost/vm/run.py` | Scope |
| --- | --- |
| `--fetch` | Download and verify the pins |
| `--toolchain config` | Boot the build guest and regenerate `kernel.config` from tinyconfig and the fragment into `build/share/out` |
| `--toolchain kernel 1`, then `kernel 2` | Two kernel builds from fresh extractions, in separate boots |
| `--toolchain rootfs 1`, then `rootfs 2` | Two root image builds |
| `--build-only` | Build the launch wrapper, sign the owner and stage only two complete, matching pairs. No VM launches |
| `--live owner termination state events startup` | Boot guests and record gates 1, 2, 3, 4 and 6 |
| `--live attribution responsibility` | Gates 8 and 9. Boot a decoy guest beside each trial, and start the test helper app through LaunchServices |
| `--live adapter` | Gate 11. Run `MacGuestLiveTest` through `tools/gradle.sh` under a fresh invocation ID and record its results |
| `--live tcc --tcc-decision allow` or `deny` | Gate 10, one run per answer to the prompt. Needs the Mac's owner at the screen. See [Measuring TCC grants](#measuring-tcc-grants) |
| `--live package` | Gate 5 builds the probe and baseline DMGs in separate directories under `build/package/gradle/`, re-seals the probe, launches the app with a temporary library, boots the copied helper and assesses quarantine |

Keep each output’s `.build.json` file beside it in `build/share/out/`. A successful build records the image SHA-256 and a hash of that step’s staged sources, toolchain lock, pins and build scripts. Staging checks all four records against the checkout and the image bytes before copying either pair. Rebuild any pair whose records are missing or stale, including builds made before these files were introduced.

Run `python3 -B -m unittest discover -s macHost/vm -v` for the runner tests. They launch no VMs or apps.

Gate 11 runs the JVM adapter against this build's owner and guest. `--live adapter` empties `build/live/`, then runs `MacGuestLiveTest` with `-Prenkan.macGuest`, `-Prenkan.macGuestOut` and a fresh `-Prenkan.macGuestRun` ID. It accepts only case files that carry that ID, the SHA-256 of this build's owner, kernel and root, the SHA-256 of the adapter's and the test's sources in the checkout, and this host's macOS version and architecture. Each of the four cases must appear once, with exactly five complete trials. The adapter's sources are part of gate 11's fingerprint, so a change to them marks the gate STALE. Without `-Prenkan.macGuest` the test is skipped.

The observer records the VZ processes already present before each run, and the VMs of any other run it started. It takes each run's VM from the owner's report and checks it against libproc. As research evidence it also compares the private responsible PID and the inventory of new VZ processes. It checks executable paths and process start times while waiting for exit. An owner that cannot name its VM, a named process that does not check out, a surviving unattributed VM, identity replacement or a failed observation makes the result INCONCLUSIVE. A failed or inconclusive gate exits nonzero. The runner signals only owners and guests it started, and no VZ process.

The scan covers only the listed ranges in a 32-bit port space. The argument for isolation beyond them relies on VZ dispatching connections to listeners registered for that VM and on the owner registering only port 5000 and refusing a second connection. The scan cannot establish those assumptions for all ports. Gate 4 runs its own guest scan and records the owner, kernel and root hashes.

The events gate opens the test receiver `app.renkan.test.vmreceiver` from `build/events`, then quits it and unregisters it with `lsregister -u`.

Compose marks the jpackage task's app resources `@Internal`, so a changed resource set does not make `createDistributableImpl` out of date. The package gate therefore reruns `createDistributableImpl` and `packageDmg` with `--rerun`.

The runner moves the owner from `Contents/app/resources/vm/` to `Contents/Helpers/` before signing it. The kernel and root stay under resources. It signs the app without `--deep`, using `--options runtime` and the verified `createDistributable` app’s `allow-jit`, `allow-unsigned-executable-memory` and `disable-library-validation` entitlements. The check reads the nested code requirement and CDHash from the seal. It launches the copied app with a temporary Java `user.home`, waits for a nonempty library database, then terminates that process and waits for exit. The probe parent launches the copied owner separately.

## Clean install, not run

The quarantine assessment used `spctl` only. Testing Open Anyway on a clean installation needs a second account or a macOS VM. The prototype created neither. To run the check on a clean system, follow these steps.

1. Run `--live package` and copy `build/package/resealed.dmg` into the clean account through a browser download or AirDrop, so that it carries a quarantine attribute.
2. Open the image, copy `Renkan.app` to `/Applications` and open it. Expect the warning that Apple could not verify the app.
3. In System Settings, under Privacy & Security, choose Open Anyway and authenticate. Record whether the app opens and whether it is translocated.
4. From the installation directory, check that `codesign -d --entitlements - Renkan.app/Contents/Helpers/renkan-vm-owner` lists only the virtualization entitlement. Then use the probe checkout and its compiled launch wrapper to run `parent.py` with that owner and the `Image` and `root.img` under `Contents/app/resources/vm/`. Record any Gatekeeper prompt for the owner, and whether the guest answers.
5. Delete the app and the image.

The app does not start the owner yet. Once it does, repeat step 4 with the app as the owner's parent.

## Source publication plan for releases

Attach a matching source archive to each release that ships the guest. Include the following materials.

- Linux 6.18.71 as pinned, `kernel.config`, `kernel.fragment`, the build and install scripts, package list, lock and reproduction instructions.
- BusyBox 1.38.0-r9 source with Alpine’s exact `.config`, patches and build recipe. The probe uses its shell, `setsid`, `sleep` and `dmesg`.
- The matching OpenJDK source for Temurin `jdk-21.0.13.1+2` and the recipe for the bundled `java.base` runtime.
- The shipped probe sources, including `init.c`, `vscan.c` and `Probe.java`.

Include the licence texts and notices next to the assets. Cover Linux and BusyBox (GPL-2.0), OpenJDK (GPL-2.0 with the Classpath Exception), musl 1.2.6-r9 linked statically into init and vscan and musl 1.2.6-r7 for the dynamic loader (MIT), and libgcc with the GCC Runtime Library Exception. Keep the toolchain APKs in the build cache. Distribute none of them with releases.

Publish the component versions, licences and SHA-256s of `Image` and `root.img` in release notes. CI must rebuild each twice from the published inputs and verified cache and compare both pairs with what ships.

## Measuring TCC grants

Gate 10 asks which of the app's TCC grants the VM uses. The test helper app stands in for Renkan, with its own identifier, `app.renkan.test.vmhost`. It first opens a control file on a disposable disk image volume itself, then starts an owner whose root image sits on that volume. The runner records the control read's `errno`, whether VZ started the VM and the responsible PIDs. Afterwards it detaches and deletes the volume, resets `SystemPolicyRemovableVolumes` for the test identifier with `tccutil` and unregisters the app. It touches no folder of the owner's and no grant of Renkan's.

macOS may ask whether VMHost can use files on a removable volume. Only the Mac's owner can answer, so the gate has not run. To run it, follow these steps.

1. After `--build-only`, run `python3 -B macHost/vm/run.py --live tcc --tcc-decision allow` at the Mac.
2. If macOS asks whether VMHost can use files on a removable volume, choose Allow within 2 minutes. Note whether the prompt named VMHost or another app, and whether it came once or twice.
3. Run `--live tcc --tcc-decision deny` and choose Don't Allow. The first run's reset should make the prompt return.
4. If no prompt appears in either run, macOS did not treat the disk image as a removable volume. Repeat both runs with a spare USB drive, adding `--tcc-volume /Volumes/<drive>`. The runner writes only a `renkan-tcc-probe` folder there and removes it afterwards.

Each run records its answer under `gate10tcc.decisions`, beside the other answer's run of the same build. It records `controlErrno`, the owner's outcome and `responsible`, and classifies them. The control read counts as allowed only at errno 0 and as denied only at `EPERM`. The VM counts as booted when the owner named it, and as denied only when VZ's start error carries `EPERM`. The owner opens both disk images itself while it builds their attachments, so a failure there (`invalid`) is the owner's own and says nothing about the service's grant. Any other outcome is inconclusive. The gate passes only once Allow shows both reads allowed, and Don't Allow shows the app denied and the VM either booted or denied by VZ. If the VM is then denied, the VZ service uses the starting app's removable-volume grant. If it boots, it does not.

## Open points

- Compose's `packageDmg` cannot ship the owner as it stands. The release pipeline must sign the nested owner and the app after jpackage and check the executable bit, both hardened runtime flags and both entitlement sets. Gate 5 must be rerun with the stage-1 owner.
- Only `java.base` is in the guest. The extension runtime, its JARs, how they reach the guest (ADR 0043 leaves this open), fetches through `SourceBroker` over the vsock, and memory with real extensions are unmeasured.
- `MacGuestLauncher` is not wired into the app. Started from the packaged app, the owner's VM would be attributed to Renkan and would use Renkan's removable-volume grant, if gate 10 confirms that the VZ service uses it. Starting the owner from a nested helper app through LaunchServices attributes it to the helper instead (gate 9). ADR 0055 leaves that choice open.
- The unnamed-VM rule polls the whole process table every 5 ms through `ProcessHandle`. It runs only when an owner ended before naming its VM, or at startup after a crash in that window. Every start also takes two inventories of the table. Their cost is unmeasured.
- A process of Renkan's user whose executable the table does not show, such as an unreaped zombie, that appears during a run keeps the unnamed-VM rule and recovery refusing until it is gone. One that was already there before the owner started does not count.
- The ledger's checks stop other users and links. Any process running as Renkan's user can still rewrite the ledger.
- `ProcessHandle` shows start times to the millisecond and no PID version. If the named VM exited and another VZ service took its PID within the same millisecond, the adapter would wait for that process too. That can happen only after the run's own VM has gone.
- `MacGuestLauncherTest` needs POSIX permissions and skips on Windows. Its test names contain spaces, which the CI skip baseline cannot list, so the Windows JVM run would fail the skip check. No hosted CI has run this branch.
- The guest's clock comes from the host's PL031 RTC. It carries no source state, but the guest can read the host time.
- Apple silicon only. Intel Macs stay local-files-only.
