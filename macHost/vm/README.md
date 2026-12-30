# macOS Linux guest prototype

A Linux guest under Virtualization.framework met gates 1 to 4, 6 and 7 on this Mac. Gate 5 passed only after an extra re-seal step, because Compose's `packageDmg` strips the owner's entitlement. A clean install with Open Anyway is unverified. Each PASS is provisional: it holds for the synthetic probe on one Mac, and the falsifiers are listed below.

The prototype runs trusted synthetic code only. No extension JAR has run in the guest. The desktop app, its packaging on `main` and extension execution are unchanged, and extensions stay off on macOS. Run `python3 macHost/vm/run.py` to print the [recorded checks](measurement.json) without building or launching anything.

## Design

One source run gets one VM. The parent (here `parent.py`, later `HelperSupervisor`) starts the owner and speaks [ADR 0043](../../docs/adr/0043-desktop-helper-process-and-protocol.md)'s frames on its standard input and output. The owner relays those bytes unchanged over a single vsock stream to the guest.

| Part | What it is |
| --- | --- |
| `owner/Owner.swift` | The owner. Ad-hoc signed with hardened runtime and only `com.apple.security.virtualization`. Boots one VM: 2 vCPUs, 256 MiB, a read-only squashfs root, a fresh 64 MiB scratch disk it creates with `O_EXCL`, and one vsock device. It configures no network, shared folder, console or clipboard device, no serial port, entropy, balloon, graphics, input, audio or USB. It listens on vsock port 5000, accepts the first connection and refuses every later one. It stops the VM when its input closes, its parent exits (kqueue), it gets SIGTERM, SIGINT or SIGHUP, or the guest closes the stream. If the stop does not complete within 1 s, it exits anyway. |
| `guest/init.c` | PID 1. Mounts `/dev`, `/proc`, `/sys` and a 32 MiB `/tmp`, connects to the host's vsock port 5000, hands the stream to the JVM as fds 0 and 1, and powers off when the JVM exits. |
| `guest/Probe.java` | The trusted JVM probe. Sends hello, answers the open with what its mode measured, and blocks forever on a call whose argument is `block`. |
| `guest/vscan.c` | Tries a vsock connection to every port of a context ID. |
| `guest/kernel.fragment`, `guest/kernel.config` | Linux 6.18.71 for arm64: tinyconfig plus the fragment. No modules, no initramfs, no IPv4 or IPv6, no Unix sockets, no network or 9p drivers. `kernel.config` is the full result that builds use. |
| `guest/build.sh` | The build recipe, run inside the build guest: kernel, static init and scanner, jlinked `java.base` runtime with a CDS archive, busybox and musl from the minirootfs, squashfs root. |
| `builder/Builder.swift` | Boots the trusted build environment from Alpine's signed `linux-virt` kernel, with NAT, one shared folder and a work disk. It is never packaged and runs no extension code. |
| `parent.py` | The Renkan-side parent of one run. It validates each frame header before reading the payload. |
| `events/` | The Apple Events test receiver and an ordinary host sender. |
| `package/probe-resources.gradle` | A probe-only Gradle init script. It adds the owner and guest assets as app resources and restores the owner's executable bit. Release packaging never passes it. |

## Gate results

Recorded on macOS 26.5.2 (25F84), arm64, Xcode 26.2. The owner's CDHash was `9191625ef66d58d286fbef49526c3249b8de8748`.

| Gate | Result | Evidence on this Mac | What would falsify it |
| --- | --- | --- | --- |
| 1. One owner per source run | PASS | `codesign` shows only the virtualization entitlement, ad hoc with hardened runtime. Each run created exactly one new `com.apple.Virtualization.VirtualMachine` process (ppid 1). The owner's configuration reported 2 disks and 1 socket device, and zero of every other kind. The guest saw virtio devices `0x0002`, `0x0002` and `0x0013` only, no network interface but `lo`, and a read-only squashfs root. The trusted JVM answered the framed open. A second guest connection to port 5000 was refused. | VZ exposing another device or host endpoint by default on another macOS version. The owner gaining an entitlement or device. The guest finding a host service the scan missed. |
| 2. Termination | PASS | The guest started `setsid sleep` through `sh`. It was reported with parent 1 and its own session before each trigger. A call was blocked in the JVM. An independent runner polled libproc every 0.5 ms. Over 5 trials per case, the owner and the VM process were gone after cancellation (supervisor-style Cancel, close, SIGTERM) in 3.9–5.2 ms and 1.4–4.2 ms. After SIGKILL of the parent, they were gone in 6.7–11.8 ms and 2.8–5.9 ms. After SIGKILL of the owner, they were gone in 0.7–2.4 ms and 0.7–10.5 ms. No owner or VM process was left. After cancellation and parent death, the owner logged the stream closing and the VM stopping. After owner death, the parent read the end of the owner's output. | A VM process outliving its client on another macOS version. A run that starts more than one VM process. A stop that hangs past the owner's 1 s fallback while the owner cannot exit. |
| 3. No carried state | PASS | Source A wrote a random marker to `/tmp`, both ends of the scratch device, the hostname, the domain name and the kernel log. Its own reads found the marker in each of them. Writes to the root file system and the root device were refused. Source B, in the next run, found no `/tmp` entries and an all-zero scratch device. It found no marker in the root device, the kernel log, the hostname (`guest`) or the domain name (`(none)`). The boot IDs and VZ machine identifiers differed. Across two boots, the only device-tree difference was `/chosen/kaslr-seed`. After A, every host vsock port refused a third run. The root image's SHA-256 did not change, and the parent deleted each scratch directory. | B finding A's marker in a channel this probe does not search, such as host-side VZ caches or timing between concurrent VMs. A later design that reuses scratch, attaches a persistent disk, saves VM state or boots through EFI with a variable store. |
| 4. Apple Events | PASS | A receiver app built for this test accepted `aevt`/`odoc` from the host's `open` process, whose PID matched the event's sender. A custom event's no-prompt preflight returned -1744 (`errAEEventWouldRequireUserConsent`), so it was not sent. The guest has no host process. It has no network interface, and every vsock port on the host (CID 2, 1–65535), local and hypervisor (CID 1 and 0, 1–1024) context IDs was reset. The receiver's registration was removed afterwards. | Any host endpoint reachable from the guest, which would let a host-side relay send events. This result is structural: no Apple Event was attempted from inside the guest, because Linux has no Apple Events client. |
| 5. Packaging | PASS with a re-seal step. Clean install UNVERIFIED | A real `:desktopApp:packageDmg` run with the probe init script bundled the owner and assets under `Contents/app/resources/vm`. Plain Compose packaging failed in two ways. It copied the owner without its executable bit (`rw-r--r--`). Once the probe build restored that bit, `packageDmg` re-signed the owner ad hoc with no entitlements and no hardened runtime, and VZ refused to boot (`VZErrorDomain Code=2`, missing entitlement). After packaging, the runner re-signed the owner, re-sealed the app without `--deep` and rebuilt a UDZO image. In that image the owner had only the virtualization entitlement, hardened runtime and the CDHash above. The app passed `codesign --verify --deep --strict`, and a copy taken out of the image booted a guest that answered. With a quarantine attribute, `spctl` rejected the image (no usable signature), the app and the owner. Nothing was launched quarantined. | Gatekeeper, App Translocation or Open Anyway blocking the nested owner on a clean install. A Compose or jpackage update changing which files it re-signs. |
| 6. Budgets | PASS | The DMG grew 23.95 MiB, from 78,735,616 to 103,841,692 bytes. The kernel is 4,415,496 bytes and the root image 23,117,824. Over 12 sequential cold VM starts (warm file caches, load average 8–11 from other jobs), the first framed response (the open's answer) came a median 563 ms after owner launch, with a maximum of 1,196 ms. The median hello was 513 ms. Peak host memory, owner plus VM process, was 126 MiB resident and 108 MiB physical footprint. Idle with a blocked call after 3 s, the owner used 9.8 MiB resident and 3.4 MiB footprint, and the VM process 12.7 MiB resident and 92.6 MiB footprint. | A slower Mac or a heavier machine load. The first launch after install, when the system assesses a new binary. One run on this Mac took about 400 ms from exec to the owner's first line for a newly signed binary. |
| 7. GPL | PASS for this build environment | `kernel.config` is committed. The source tarball is pinned by SHA-256 and its checksum file passed the kernel.org autosigner's signature. Two builds from fresh extractions, in separate boots of the build guest, produced the same Image (`576c88519c4f2db614548bd60b742b28beecad72530b0dae452e699016091c75`). Two root image builds also matched (`32ec424fc594f4b9bf4afbb94eae99cee6b9280df4fe3926b6f74aed367bbf8c`). The toolchain is pinned in `guest/buildenv.lock`. The plan is below. | A different build path, host or toolchain version. Both runs used the same Mac, path and Alpine packages. Alpine removes superseded package versions from its repositories, so the lock alone does not guarantee a later rebuild. |

## Inputs

Every input is pinned in [pins.json](pins.json) and checked before use. `run.py --fetch` downloads them under `build/downloads/`.

| Input | URL | SHA-256 | Publisher check |
| --- | --- | --- | --- |
| Linux 6.18.71 source | https://cdn.kernel.org/pub/linux/kernel/v6.x/linux-6.18.71.tar.xz | `d11c81147c62c5e79497a5b21c53e157cc76ffca768b677f52d8433664896536` | `sha256sums.asc`, good signature from the Kernel.org checksum autosigner, key `B8868C80BA62A1FFFAF5FDA9632D3A06589DA6B1` |
| Alpine 3.25.1 minirootfs, aarch64 | https://dl-cdn.alpinelinux.org/alpine/v3.25/releases/aarch64/alpine-minirootfs-3.25.1-aarch64.tar.gz | `ec3045bc27d4fdb0a6f4405f7f8a71058477832225c03f853f062e949d442964` | Published `.sha256`, and a good `.asc` signature from Natanael Copa, key `0482D84022F52DF1C4E7CD43293ACD0907D9495A` |
| Alpine `linux-virt` 7.3.11-r0, aarch64, the build guest's kernel only | https://dl-cdn.alpinelinux.org/alpine/v3.25/main/aarch64/linux-virt-7.3.11-r0.apk | `4562d3208109d16b778cc01842be2c3372d4b7a9d57c34b410e130fd27ac74ee` | The package's RSA signature by a key in the verified minirootfs, and its data hash |
| Temurin JDK 21.0.13.1+2, Alpine aarch64 | https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/OpenJDK21U-jdk_aarch64_alpine-linux_hotspot_21.0.13.1_2.tar.gz | `8e3ef290b2c182fed0f4318dfb928cde1f5b95bf5c28ff4bb236d38b0b177a74` | Adoptium's `.sha256.txt` and API checksum. The `.sig` was not checked, because the signing key could not be imported with a user ID |

The build guest installs the packages in `guest/buildenv-packages` from Alpine 3.25 `main` with `apk`. `apk` checks Alpine's signatures. `guest/buildenv.lock` records the installed versions and the SHA-256 of every cached package.

## Reproduce

Use an Apple silicon Mac with Xcode. All downloads and outputs stay under `macHost/vm/build/`. Run the long steps through `agent-heavy run --label <name> --`.

| Command after `python3 macHost/vm/run.py` | Scope |
| --- | --- |
| `--fetch` | Download and verify the pins |
| `--toolchain config` | Boot the build guest and regenerate `kernel.config` from tinyconfig and the fragment into `build/share/out` |
| `--toolchain kernel 1`, then `kernel 2` | Two kernel builds from fresh extractions, in separate boots |
| `--toolchain rootfs 1`, then `rootfs 2` | Two root image builds |
| `--build-only` | Sign the owner, compare each pair of builds and stage the first. Nothing launches |
| `--live owner termination state events startup` | Boot guests and record gates 1, 2, 3, 4 and 6 |
| `--live package` | Gate 5: the probe `packageDmg`, then a baseline `packageDmg` so the app image in `desktopApp/build` is the release one again, the re-seal, a boot from a copied app and the quarantine assessment |

Run `python3 -B -m unittest discover -s macHost/vm -v` for the runner tests. They launch nothing.

The events gate opens the test receiver `app.renkan.test.vmreceiver` from `build/events`, then quits it and unregisters it with `lsregister -u`.

Compose marks the jpackage task's app resources `@Internal`, so a changed resource set does not make `createDistributableImpl` out of date. The package gate therefore reruns `createDistributableImpl` and `packageDmg` with `--rerun`.

## Clean install, not run

Gatekeeper and Open Anyway were not checked, because that needs a second macOS user account or a macOS VM. The prototype created neither. To check it:

1. Run `--live package` and copy `build/package/resealed.dmg` into the clean account through a browser download or AirDrop, so that it carries a quarantine attribute.
2. Open the image, copy `Renkan.app` to `/Applications` and open it. Expect the warning that Apple could not verify the app.
3. In System Settings, under Privacy & Security, choose Open Anyway and authenticate. Record whether the app opens and whether it is translocated.
4. In Terminal, check that `codesign -d --entitlements - /Applications/Renkan.app/Contents/app/resources/vm/renkan-vm-owner` lists only the virtualization entitlement. Then run `parent.py` with that owner and the bundled `Image` and `root.img`. Record any Gatekeeper prompt for the owner, and whether the guest answers.
5. Delete the app and the image.

The app does not start the owner yet. Once it does, repeat step 4 with the app as the owner's parent.

## Source publication plan for releases

A release that bundles the guest ships GPL-2.0 binaries: the Linux kernel and busybox. The JRE is GPL-2.0 with the Classpath Exception. Each such release needs the following.

1. A source archive attached to the same GitHub release as the DMG, named for the release. It contains `linux-6.18.71.tar.xz` exactly as pinned, `kernel.fragment`, `kernel.config`, `build.sh`, `buildenv-packages`, `buildenv.lock` and this README's build steps. Publishing the scripts that control compilation, including the configuration, is what GPL-2.0 section 3 requires along with the source.
2. Busybox 1.38.0-r9 and musl 1.2.6-r7 come from the Alpine 3.25.1 minirootfs. Attach their Alpine source packages, or the upstream busybox tarball plus Alpine's aports patches for that revision, to the release as well. Do not only link to Alpine, because Alpine can remove that revision.
3. The Temurin runtime is GPL-2.0 with the Classpath Exception. Attach the matching OpenJDK source, `jdk-21.0.13.1+2`, or keep a written offer valid for three years. Attaching it is simpler.
4. Attach the build guest's package set, the `.apk` files listed in `buildenv.lock`, so that the build can be repeated after Alpine drops those versions. The GPL does not require the compiler, but a reproduction claim needs it.
5. In the release notes, list each component, its licence and the SHA-256 of the bundled `Image` and `root.img`. CI rebuilds both from the attached sources in two runs and fails unless all four hashes match.
6. Include the licence texts in the app bundle next to the guest assets.

## Open points

- Compose's `packageDmg` cannot ship the owner as it stands. A release needs the re-seal step, or a packaging hook that signs the owner after jpackage signs, plus a check that fails the build when the bundled owner lacks its entitlement or executable bit.
- Only `java.base` is in the guest. The extension runtime, its JARs, how they reach the guest (ADR 0043 leaves this open), fetches through `SourceBroker` over the vsock, and memory with real extensions are unmeasured.
- The parent left the scratch directory behind when it was killed. The runner removed it. Renkan must delete leftover scratch directories itself, for example at the next start.
- The guest's clock comes from the host's PL031 RTC. It carries no source state, but the guest can read the host time.
- Apple silicon only. Intel Macs stay local-files-only.
