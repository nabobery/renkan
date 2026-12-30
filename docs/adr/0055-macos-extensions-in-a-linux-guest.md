# ADR 0055: Run macOS extensions in a Linux guest under Virtualization.framework

## Status

Proposed. The decision is pending review. Until it is accepted and the conditions below are met, [ADR 0041](./0041-mac-host-boundary.md) stands, and macOS stays local-files-only.

## Context

ADR 0041 rejected a nested App Sandbox XPC worker. A fresh worker read an earlier worker's named pasteboard. The worker could fork, and a child outlived it. Nothing outside the worker could account for every descendant. ADR 0041 named a Linux guest under Virtualization.framework as one direction to measure. A custom Seatbelt profile, another direction ADR 0041 listed, is not pursued.

The [Linux guest prototype](../../macHost/vm/README.md) ran trusted synthetic code only, on macOS 26.5.2 on Apple silicon. Its results:

- One ad-hoc-signed owner with hardened runtime and only `com.apple.security.virtualization` booted one VM per source run. The VM had a read-only squashfs root, a fresh scratch disk and one vsock device, and no network, shared folder, console, clipboard, entropy or other device. The owner relayed ADR 0043's frames between its standard streams and the guest's single vsock stream, and a JVM in the guest answered the open.
- An outside observer tracked owner and attributed VZ service exits separately during blocked calls. It tested cancellation, parent and owner SIGKILL, the parent-exit watcher with the input pipe held open, and SIGTERM. The detached guest process was in its own session before each trigger. In two of five owner SIGKILL trials the VM remained observable after the owner disappeared. Confirmation lagged by up to 2.24 ms. Both exits were confirmed within 3.66 ms in all 17 trials.
- The next source found no marker in the channels tested, including scratch, root, `/tmp`, hostname, domain name and kernel log. Boot IDs and VZ machine identifiers changed.
- Only loopback appeared in the guest. Connections reset on ports 1–65,535 of CID 2 and 1–1,024 of CIDs 0 and 1. These ranges cover part of the 32-bit port space. Isolation elsewhere depends on VZ dispatching to each VM’s own listeners and the owner refusing later connections on its single listener. That is an argument about the design. The guest did not attempt an Apple Event.
- The resealed DMG grew 24.94 MiB with the kernel, the root image and a `java.base` runtime. The open's answer came a median 233 ms after the owner launched. The observed host memory maximum was 124.23 MiB resident for the owner and the VM process together.
- The kernel and root image builds were bit-identical across two runs in the same locked environment.

The prototype also found that Compose's `packageDmg` cannot ship the owner as it stands. Compose drops the executable bit from app resources. When the bit is restored, jpackage re-signs the owner without its entitlement or hardened runtime. The packaged app also lost hardened runtime and JVM entitlements. The prototype moves the owner to `Contents/Helpers/`, signs it there, then signs the app with hardened runtime and Compose’s JVM entitlements before rebuilding the image.

## Decision (proposed)

On Apple silicon, run each source's extension code in its own Linux guest, never on the host.

- **The owner.** A small native binary signed ad hoc with hardened runtime and only `com.apple.security.virtualization` owns one VM and accepts one vsock connection. Its standard streams carry the frames. A host-side `HelperProcess` adapter owns the termination contract for both the owner and the VM.
- **The guest.** Each run gets a reproducibly built, read-only root and a fresh scratch disk. The owner creates the disk exclusively and unlinks it on normal exit. The parent removes the per-run directory. At startup the supervisor sweeps abandoned scratch, including files left after owner SIGKILL. The guest gets no network, shared folder, console, clipboard, entropy, balloon, graphics, input, audio or USB device. Its kernel has no modules, initramfs, IP or Unix socket support.
- **The build.** NAT is accepted only in the trusted build guest for Alpine’s signed toolchain packages through `apk`. Check cached package SHA-256s and installed versions against `buildenv.lock`. Keep the build guest and all toolchain APKs outside releases.
- **The boundary.** Credentials, file grants, library paths and network access stay in Renkan, as [ADR 0012](./0012-source-calls-through-a-request-broker.md) requires. The only channel is the vsock stream carrying ADR 0043's frames.
- **Releases.** Each release publishes the kernel source, configuration, build recipe and the other components' sources, following the prototype's source-publication plan. CI rebuilds the guest twice and fails unless the hashes match.
- **Intel Macs** stay local-files-only.

## Conditions before acceptance

- Demonstrate reliable host-side attribution of the VZ service to this owner. After `killTree()` or a graceful stop, `HelperProcess.awaitExit` may report success only after the OS confirms that both the owner and the whole attributed VM have exited. Owner exit and stream EOF alone are insufficient. If attribution or exit cannot be confirmed within [ADR 0043](./0043-desktop-helper-process-and-protocol.md)’s deadline, return false. `HelperSupervisor` records the unconfirmed helper and refuses to restart. The prototype’s private Darwin APIs still need a production decision.
- Check a clean install with Open Anyway on a second account or a macOS VM, including running the nested owner after the app is approved.
- Sign the nested owner and app after jpackage in the release pipeline. Check the owner’s executable bit, both hardened runtime flags and the exact virtualization and JVM entitlements on the distributed image.
- Run the real extension runtime in the guest: the modules it needs beyond `java.base`, how a version's code reaches the guest, fetches through `SourceBroker` over the vsock, and memory and start-up time with real extensions.
- Verify startup recovery after parent and owner death.
- Repeat ADR 0041’s checks on the intended distribution build and signing identity. Obtain affirmative evidence for system DNS outside the broker, picker grants and Apple Events to a reachable target. A host control and bounded guest scan leave the Apple Events requirement open.
- Agree on how kernel and JRE security updates reach releases.

## Consequences

- The measurements cover trusted synthetic code on one Apple silicon Mac. They leave the distribution build, clean install, system DNS, picker grants, affirmative Apple Events result, real extensions, `SourceBroker` over vsock and memory with real code open. Intel is unmeasured and remains out of scope. ADR 0041 still applies.
- Each concurrent source run adds a VM and its memory cost. The synthetic startup measurements do not predict production latency.
- Renkan ships and maintains a Linux kernel, busybox, musl and a second JRE, and takes on source publication and notice obligations.
- The prototype's limits carry over until they are measured: one Mac, one macOS version, synthetic code, and warm file caches. A macOS update could change how VZ ends a VM or which devices a guest sees. Each check needs rerunning on the build people download.
