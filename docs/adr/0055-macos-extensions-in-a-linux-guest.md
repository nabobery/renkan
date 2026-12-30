# ADR 0055: Run macOS extensions in a Linux guest under Virtualization.framework

## Status

Proposed. The decision is pending review. Until it is accepted and the conditions below are met, [ADR 0041](./0041-mac-host-boundary.md) stands, and macOS stays local-files-only.

## Context

ADR 0041 rejected a nested App Sandbox XPC worker. A fresh worker read an earlier worker's named pasteboard. The worker could fork, and a child outlived it. Nothing outside the worker could account for every descendant. ADR 0041 named a Linux guest under Virtualization.framework as one direction to measure. A custom Seatbelt profile, another direction ADR 0041 listed, is not pursued.

The [Linux guest prototype](../../macHost/vm/README.md) ran trusted synthetic code only, on macOS 26.5.2 on Apple silicon. Its results:

- One ad-hoc-signed owner with hardened runtime and only `com.apple.security.virtualization` booted one VM per source run. The VM had a read-only squashfs root, a fresh scratch disk and one vsock device, and no network, shared folder, console, clipboard, entropy or other device. The owner relayed ADR 0043's frames between its standard streams and the guest's single vsock stream, and a JVM in the guest answered the open.
- A guest process that detached itself with `setsid` could not outlive the VM. After cancellation, parent SIGKILL during a blocked call, or owner SIGKILL, an outside observer saw the owner and the VM process gone within 12 ms in 15 of 15 trials.
- A second source run found nothing the first had written: `/tmp`, scratch, root, hostname, domain name, kernel log, boot ID and machine identifier. The guest reached no host vsock port and had no network interface. That leaves it no path to Apple Events or any other host service.
- A Compose DMG grew 24 MiB with the kernel, the root image and a `java.base` runtime. The open's answer came a median 563 ms after the owner launched on a loaded machine. Host memory peaked at 126 MiB resident for the owner and the VM process together.
- The kernel and root image builds were bit-identical across two runs.

The prototype also found that Compose's `packageDmg` cannot ship the owner as it stands. Compose drops the executable bit from app resources. When the bit is restored, jpackage re-signs the owner without its entitlement or hardened runtime. Re-signing the owner after packaging, re-sealing the app and rebuilding the image fixed both.

## Decision (proposed)

On Apple silicon, run each source's extension code in its own Linux guest, never on the host.

- **The owner.** A small native binary signed ad hoc with hardened runtime and only `com.apple.security.virtualization` implements `HelperProcess` for `HelperSupervisor`. It is the helper process ADR 0043 describes. Its standard streams carry the frames. It owns exactly one VM and accepts exactly one vsock connection. The supervisor ends a helper by ending the owner, and the system confirms its exit. The VM process ends with its client.
- **The guest.** It gets a read-only root image that the release builds reproducibly, plus a fresh, empty scratch disk per run that the parent creates and deletes. It gets no network, shared folder, console, clipboard, entropy, balloon, graphics, input, audio or USB device. The guest kernel has no modules, no initramfs and no IP or Unix socket support.
- **The boundary.** Credentials, file grants, library paths and network access stay in Renkan, as [ADR 0012](./0012-source-calls-through-a-request-broker.md) requires. The only channel is the vsock stream carrying ADR 0043's frames.
- **Releases.** Each release publishes the kernel source, configuration, build recipe and the other components' sources, following the prototype's source-publication plan. CI rebuilds the guest twice and fails unless the hashes match.
- **Intel Macs** stay local-files-only.

## Conditions before acceptance

- Check a clean install with Open Anyway on a second account or a macOS VM, including running the nested owner after the app is approved.
- Add a packaging step that signs the owner after jpackage signs, and a check that fails the build when the bundled owner lacks its entitlement, its hardened runtime or its executable bit.
- Run the real extension runtime in the guest: the modules it needs beyond `java.base`, how a version's code reaches the guest, fetches through `SourceBroker` over the vsock, and memory and start-up time with real extensions.
- Delete scratch directories that a killed parent left behind.
- Agree on how kernel and JRE security updates reach releases.

## Consequences

- Process lifetime and cross-source state no longer depend on macOS sandbox policy. They depend on the guest kernel and on the VM ending with its client. ADR 0041's three failures are closed by construction, not by a profile.
- Each source run costs a VM: about 0.6 s to start on a loaded machine, and up to the guest's configured memory. Many sources running at once multiply that cost.
- Renkan ships and maintains a Linux kernel, busybox, musl and a second JRE, and takes on their GPL obligations.
- The prototype's limits carry over until they are measured: one Mac, one macOS version, synthetic code, and warm file caches. A macOS update could change how VZ ends a VM or which devices a guest sees. Each check needs rerunning on the build people download.
