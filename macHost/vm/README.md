# macOS Linux guest prototype

A Linux guest under Virtualization.framework met gates 1 to 4, 6 and 7 on this Mac. Gate 5 passed only after an extra re-seal step, because Compose's `packageDmg` strips the owner's entitlement. A clean install with Open Anyway is unverified. Each PASS holds only for the synthetic probe on one Mac.

The prototype runs trusted synthetic code only. No extension JAR has run in the guest. The desktop app and its release packaging are unchanged. Extensions stay off on macOS. Run `python3 macHost/vm/run.py` to print the [recorded checks](measurement.json) without building or launching anything.

## Design

One source run gets one VM. The parent (here `parent.py`, later `HelperSupervisor`) starts the owner and speaks [ADR 0043](../../docs/adr/0043-desktop-helper-process-and-protocol.md)'s frames on its standard input and output. The owner relays those bytes unchanged over a single vsock stream to the guest.

| Part | What it is |
| --- | --- |
| `owner/Owner.swift` | The owner. Ad-hoc signed with hardened runtime and only `com.apple.security.virtualization`. Boots one VM: 2 vCPUs, 256 MiB, a read-only squashfs root, a fresh 64 MiB scratch disk it creates with `O_EXCL`, and one vsock device. It configures no network, shared folder, console or clipboard device, no serial port, entropy, balloon, graphics, input, audio or USB. It listens on vsock port 5000, accepts the first connection and refuses every later one. Before the guest connects, the owner watches the input pipe for hangup without consuming frames. It stops the VM when its input closes, its parent exits (kqueue), it gets SIGTERM, SIGINT or SIGHUP, or the guest closes the stream. If the stop does not complete within 1 s, it exits anyway. |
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

Recorded on macOS 26.5.2 (25F84), Mac16,1, arm64, Xcode 26.2. The owner's CDHash was `770a3f67069877dd97285dec1140a7acc8d2bd26`.

| Gate | Result | Evidence on this Mac | What would falsify it |
| --- | --- | --- | --- |
| 1. One owner per source run | PASS | `codesign` shows only the virtualization entitlement, ad hoc with hardened runtime. Both runs had one new `com.apple.Virtualization.VirtualMachine` process with parent 1 and the owner as responsible PID. The owner configured two disks and one socket device. A source check excludes serial ports and console attachments. The guest saw virtio devices `0x0002`, `0x0002` and `0x0013` only, no network interface but `lo`, and a read-only squashfs root. The trusted JVM answered the framed open. A second guest connection to port 5000 was refused. | VZ exposing another device or host endpoint by default on another macOS version. The owner gaining an entitlement or device. The guest finding a host service the scan missed. |
| 2. Termination | PASS | All 17 trials started with a detached sleeping grandchild and a guest acknowledgement of the blocked call. The outside observer confirmed both exits within 3.66 ms in every trial. After owner SIGKILL two trials required later polls to confirm VM exit. The parent detected owner death through `owner.poll()`. The table below separates the observations. | An unconfirmed VM exit, a second VM or an unobserved descendant. |
| 3. No carried state | PASS | Source A wrote a random marker to `/tmp`, both ends of the scratch device, the hostname, the domain name and the kernel log. Its own reads found the marker in each of them. Writes to the root file system and the root device were refused. Source B, in the next run, found no `/tmp` entries and an all-zero scratch device. It found no marker in the root device, the kernel log, the hostname (`guest`) or the domain name (`(none)`). The boot IDs and VZ machine identifiers differed. Across two boots, the only device-tree difference was `/chosen/kaslr-seed`. Run C recorded resets across all three scanned ranges. The root image's SHA-256 did not change, and the parent removed all three scratch directories before runner cleanup. | B finding A's marker in a channel this probe does not search, such as host-side VZ caches or timing between concurrent VMs. A later design that reuses scratch, attaches a persistent disk, saves VM state or boots through EFI with a variable store. |
| 4. Apple Events | PASS for host control and guest scan. Guest denial UNVERIFIED | A receiver app built for this test accepted `aevt`/`odoc` from the host's `open` process, whose PID matched the event's sender. A custom event's no-prompt preflight returned -1744 (`errAEEventWouldRequireUserConsent`), so it was not sent. A fresh scan with the gate 1 artifact hashes found only loopback and connection resets on CID 2 ports 1–65,535 and CIDs 1 and 0 ports 1–1,024. The receiver's registration was removed afterwards. | Any host endpoint reachable from the guest, which would let a host-side relay send events. No Apple Event was attempted from the guest. ADR 0041 still requires an affirmative result for a reachable target. |
| 5. Packaging | PASS with a required post-package re-sign step. Clean install UNVERIFIED | Compose copied the owner as `rw-r--r--`. Even with the executable bit restored, the packaged owner lost hardened runtime and its entitlement. VZ refused to boot (code 2). The DMG’s app also lost hardened runtime and its JVM entitlements. The re-signed app passed deep strict verification, started with a temporary library and exited. Its nested owner booted a guest that answered. `spctl` rejected the quarantined image, app and helper. None was launched quarantined. | Gatekeeper or App Translocation blocking the nested helper on a clean install. Changes to Compose or jpackage signing. |
| 6. Budgets | PASS | The resealed DMG grew 24.94 MiB, from 78,732,574 to 104,888,846 bytes. The kernel is 4,415,496 bytes and the root image 23,117,824. In 12 sequential cold starts with warm file caches, the median hello took 220 ms. The open answer took a median 233 ms and at most 316 ms. The observed maxima for owner and VM together were 124.23 MiB resident and 104.19 MiB physical footprint. | Slower hardware, a cold file cache, first-launch assessment, concurrent VMs or real extension code. |
| 7. GPL | PASS for this build environment | `kernel.config` is committed. The source tarball is pinned by SHA-256 and its checksum file passed the kernel.org autosigner's signature. Two builds from fresh extractions, in separate boots of the build guest, produced the same Image (`576c88519c4f2db614548bd60b742b28beecad72530b0dae452e699016091c75`). Two root image builds also matched (`a2fbf4dddba9d473bdb9b8432444f584e3249ffb7db5fa3184f6c0dee02bf8e9`). All 55 APK hashes and 70 installed versions matched `guest/buildenv.lock`. Source publication is planned below. | A different build path, host or toolchain version. Both runs used the same Mac, path and Alpine packages. Alpine removes superseded package versions from its repositories, so the lock alone does not guarantee a later rebuild. |

The earlier probe’s two root builds matched at `32ec424fc594f4b9bf4afbb94eae99cee6b9280df4fe3926b6f74aed367bbf8c`. The blocked-call acknowledgement and scanner changes produced the new root hash above. The kernel hash stayed the same.

Each gate’s SHA-256 fingerprint covers the host (macOS version and build, hardware model, architecture and Xcode), owner CDHash, guest build pairs and build input hashes. The report checks it against the record in the same file. A new build drops results with a different fingerprint. The hardware model was added from the same Mac after the recorded run. The fingerprints use the original build hashes. The run predates the startup pipe watcher, receiver readiness file and separate packaging directories.

The recorded gate 3 run predates the `dmesg` exit check. It counted log lines but did not record the command’s exit status. New runs require exit 0 and nonblank output for both the marker control and the absence check.

### Exit and memory observations

Each trial started a `setsid sleep` grandchild through `sh`. The guest reported state `S`, parent 1 and a session equal to the grandchild’s PID. The observer used a monotonic clock from the trigger and polled libproc at nominal 0.5 ms intervals. These are times of observation, with the owner checked first on each poll.

| Trigger | Trials | Owner gone (ms) | VM gone (ms) | Stop path |
| --- | ---: | ---: | ---: | --- |
| Cancel, close and terminate | 5 | 1.56–3.03 | 0.79–1.08 | Parent input closed |
| Parent SIGKILL | 5 | 2.34–3.50 | 1.58–1.98 | Parent input closed |
| Owner SIGKILL | 5 | 0.77–0.92 | 0.79–3.13 | Parent polled owner exit. VM exit took up to 2.24 ms longer to observe. |
| Parent SIGKILL with input held open | 1 | 2.40 | 1.64 | kqueue reported parent exit |
| Owner SIGTERM with input open | 1 | 3.65 | 0.59 | Owner handled signal 15 |

On owner SIGKILL the parent removed the leftover scratch file and directory. On parent SIGKILL the owner unlinked the file and the runner recovered the empty directory.

The runner starts sampling on the owner launch notification, nominally every 5 ms. Across the 12 starts, the first sample came 1.18–6.01 ms after launch. The first-to-last valid sample span covered 92.0–96.1% of launch through confirmed exit (median 94.4%). Simultaneous owner and attributed VM samples spanned a median 81.3%. Brief spikes can fall outside those samples. After 3 s blocked, owner and VM resident sizes were 11.83 and 61.88 MiB, with footprints of 11.45 and 92.36 MiB.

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
| `--live package` | Gate 5 builds the probe and baseline DMGs in separate directories under `build/package/gradle/`, re-seals the probe, launches the app with a temporary library, boots the copied helper and assesses quarantine |

Keep each output’s `.build.json` file beside it in `build/share/out/`. A successful build records the image SHA-256 and a hash of that step’s staged sources, toolchain lock, pins and build scripts. Staging checks all four records against the checkout and the image bytes before copying either pair. Rebuild any pair whose records are missing or stale, including builds made before these files were introduced.

Run `python3 -B -m unittest discover -s macHost/vm -v` for the runner tests. They launch no VMs or apps.

The observer records the VZ processes already present before each run. It accepts a single new VZ process only when its parent PID or its responsible PID equals the owner’s PID. It checks executable paths and process start times while waiting for exit. Ambiguous attribution, a surviving unattributed VM, identity replacement or a failed observation makes the result INCONCLUSIVE. A failed or inconclusive gate exits nonzero. No VZ process is ever signalled. This use of private Darwin APIs is research evidence only. A production adapter still needs reliable attribution and exit confirmation.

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

## Open points

- Compose's `packageDmg` cannot ship the owner as it stands. The release pipeline must sign the nested owner and the app after jpackage and check the executable bit, both hardened runtime flags and both entitlement sets.
- Only `java.base` is in the guest. The extension runtime, its JARs, how they reach the guest (ADR 0043 leaves this open), fetches through `SourceBroker` over the vsock, and memory with real extensions are unmeasured.
- The owner unlinks its scratch file on normal exit. The parent removes the directory. After a killed parent the observer records and removes leftovers separately. The production supervisor must sweep stale per-run scratch at startup, including after owner SIGKILL.
- The guest's clock comes from the host's PL031 RTC. It carries no source state, but the guest can read the host time.
- Apple silicon only. Intel Macs stay local-files-only.
