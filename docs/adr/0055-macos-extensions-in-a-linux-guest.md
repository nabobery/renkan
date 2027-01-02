# ADR 0055: Run macOS extensions in a Linux guest under Virtualization.framework

## Status

Proposed. Renkan builds toward this design. [ADR 0041](./0041-mac-host-boundary.md) stands. macOS sources stay off until all three stages below pass on the downloaded release build.

Stage 1 settled, on one Mac with trusted code and in an adapter nothing wires in, how the owner names its VM, how `awaitExit` confirms both exits and how a start recovers an earlier run. How to start the owner and which TCC grants the VM uses (gate 10) remain open, and so does every other condition before acceptance.

## Context

ADR 0041 rejected a nested App Sandbox XPC worker. A fresh worker read an earlier worker's named pasteboard. The worker could fork, and a child outlived it. Nothing outside the worker could account for every descendant. ADR 0041 named a Linux guest under Virtualization.framework as one direction to measure.

Before stage 1, the [Linux guest prototype](../../macHost/vm/README.md) ran trusted synthetic code only, on macOS 26.5.2 on Apple silicon. The measurements in this section are that earlier prototype's. [Stage 1 results](#stage-1-results) and the prototype guide hold the current owner's.

- One ad-hoc-signed owner with hardened runtime and only `com.apple.security.virtualization` booted one VM per source run. The VM had a read-only squashfs root, a fresh scratch disk and one vsock device, and no network, shared folder, console, clipboard, entropy or other device. The owner relayed ADR 0043's frames between its standard streams and the guest's single vsock stream, and a JVM in the guest answered the open.
- An outside observer tracked owner and attributed VZ service exits separately during blocked calls. It tested cancellation, parent and owner SIGKILL, the parent-exit watcher with the input pipe held open, and SIGTERM. The detached guest process was in its own session before each trigger. In two of five owner SIGKILL trials the VM remained observable after the owner disappeared. Confirmation lagged by up to 2.24 ms. Both exits were confirmed within 3.66 ms in all 17 trials.
- The next source found no marker in the channels tested, including scratch, root, `/tmp`, hostname, domain name and kernel log. Boot IDs and VZ machine identifiers changed.
- Only loopback appeared in the guest. Connections reset on ports 1–65,535 of CID 2 and 1–1,024 of CIDs 0 and 1. These ranges cover part of the 32-bit port space. Isolation elsewhere depends on VZ dispatching to each VM’s own listeners and the owner refusing later connections on its single listener. That is an argument about the design. The guest did not attempt an Apple Event.
- The resealed DMG grew 24.94 MiB with the kernel, the root image and a `java.base` runtime. The open's answer came a median 233 ms after the owner launched. The observed host memory maximum was 124.23 MiB resident for the owner and the VM process together.
- The kernel and root image builds were bit-identical across two runs in the same locked environment.

The prototype also found that Compose's `packageDmg` cannot ship the owner as it stands. Compose drops the executable bit from app resources. When the bit is restored, jpackage re-signs the owner without its entitlement or hardened runtime. The packaged app also lost hardened runtime and JVM entitlements. The prototype moves the owner to `Contents/Helpers/`, signs it there, then signs the app with hardened runtime and Compose’s JVM entitlements before rebuilding the image.

## Decision

### Scope

Run extension code only in a Linux guest on Apple silicon, never on the host. Ship the guest only in the arm64 DMG. Require both the app binary and the host to be arm64. Keep a list in code of macOS versions that passed the checks below. Leave sources off on every other version.

The x86_64 DMG ships no guest. Intel Macs stay local-files-only permanently. [Virtualization.framework supports x86_64 Linux on Intel Macs](https://developer.apple.com/documentation/Virtualization/running-linux-in-a-virtual-machine). The prototype did not measure Intel. Maintaining an x86_64 kernel would cost too much for a platform whose [last macOS release was Tahoe](https://developer.apple.com/videos/play/wwdc2026/102/?id=402).

### Lifetime

[ADR 0043](./0043-desktop-helper-process-and-protocol.md) allows one helper at a time. Run one guest at a time. Start a fresh guest for each source run. Destroy it when the run ends or its authority changes. Never reuse it across sources, accounts or versions. Calls to the same running source may overlap under [ADR 0012](./0012-source-calls-through-a-request-broker.md).

### Host and guest

- A small native owner signed ad hoc with hardened runtime and only `com.apple.security.virtualization` boots one VM. It accepts one vsock connection and refuses all later ones. It relays ADR 0043's frames between that stream and its standard streams. A host-side `HelperProcess` adapter accounts for both the owner and the VM.
- Each run gets a reproducibly built, read-only root and a fresh scratch disk. The owner creates the disk exclusively and unlinks it on normal exit. The parent removes the per-run directory. At startup the supervisor sweeps abandoned scratch, including files left after owner SIGKILL.
- The guest gets no network, shared folder, console, clipboard, entropy, balloon, graphics, input, audio or USB device. Its kernel has no modules, initramfs, IP or Unix socket support. Credentials, file grants, library paths and network access stay in Renkan. The vsock stream is the only live channel to the host.
- Allow NAT only in the trusted build guest to obtain Alpine's signed toolchain packages through `apk`. Check cached package SHA-256s and installed versions against `buildenv.lock`. Keep the build guest and all toolchain APKs outside releases.

## Conditions

### Before acceptance

Use trusted fixtures only. Run the checks on the distribution build with the signing identity people receive.

- Accept ADR 0043.
- Attribute the Virtualization.framework (VZ) service to its owner in production. Refuse to run code if ownership is ambiguous. Use public APIs or record the use of private APIs in an accepted decision. On each macOS version, test the APIs at startup. Disable sources if an API is missing or behaves differently.
- After a graceful stop or `killTree()`, `HelperProcess.awaitExit` may return true only when the OS confirms the exits of the owner and the whole attributed VM independently. Neither owner exit nor stream EOF confirms that the VZ service exited. Return false if attribution or exit remains unconfirmed at ADR 0043's deadline. The supervisor then refuses further starts.
- Decide how to launch the owner and record which process macOS treats as responsible for the VZ service. Measure which of Renkan's TCC grants the service holds, including access to a picked folder or a removable volume. The [prototype launcher](../../macHost/vm/README.md#design) uses a private API and is absent from the DMG.
- Verify startup recovery after parent or owner death. [`HelperSupervisor`](../../shared/src/jvmMain/kotlin/app/renkan/source/HelperSupervisor.kt) remembers an unconfirmed exit only in memory. Before starting another source, account for any VM left by an earlier app run and confirm its exit. Check that abandoned scratch is gone.
- Test malformed and oversized frames, a second vsock connection, a fork bomb, CPU spin on every vCPU, memory exhaustion, full scratch and stalled owner reads. End every run within ADR 0043's limits. Allow 2 seconds for a graceful exit and 5 seconds to confirm a forced exit.
- Sign the nested owner and the app after jpackage in the release pipeline. Check the owner's executable bit, both hardened runtime flags and the exact virtualization and JVM entitlements on the distributed image.
- Check a [clean install](../../macHost/vm/README.md#clean-install-not-run) with Open Anyway on a second account or a macOS VM. After approval, verify that the installed app can start its nested owner and the guest answers.
- Repeat ADR 0041's state and descendant checks. Show that the next source cannot recover state, including through host services. Have an outside observer confirm that the whole VM stops after cancellation or parent death, including during a blocked call.
- Show that the guest has no usable host bridge to system DNS outside the broker, files covered by picker grants or an Apple Event target. Document the configured and observed devices. For each check, show that a host control can reach the target, attempt access through the interfaces the guest has and independently observe the refusal. The prototype's bounded port scan leaves these checks open.

### Stage 1 results

Stage 1 ran on one Mac, macOS 26.5.2 (25F84), with trusted synthetic code only, and not on the distribution build. The [prototype guide](../../macHost/vm/README.md#gate-results) holds the evidence for gates 8 to 11.

| Condition | State | Evidence |
| --- | --- | --- |
| Attribute the VZ service in production | Mechanism measured. The distribution-build run and a production list of verified versions remain. | VZ hands the owner the guest's stream as a local socket whose peer is the VZ service. The owner reads that peer with `LOCAL_PEERPID` and `LOCAL_PEERTOKEN`, which the public `sys/un.h` declares. It reads the process in the `sysctl` table between two calls to the public `proc_pidpath_audittoken`, which the kernel answers only while the token's PID version matches the live process. So the start time it reports belongs to the token's process. It refuses the connection unless the process is the service and started after the owner. Gate 8 ran 40 trials beside a decoy VM of ours and Docker's VM. It records only how many VZ processes were there when it began, which alone does not establish that the same Docker process ran throughout each trial. The owner named the only new VZ process every time, and the private responsible PID agreed wherever it could tell. No document promises the socket's peer, so each run tests it. |
| `awaitExit` confirms both exits | Met in the unwired adapter | `MacGuestLauncher` keeps the guest's stream shut until the VM is named. It confirms the owner's exit, then the named VM's absence in the process table, then removes the run's scratch and record. A process that could not be read, or that holds the recorded start time with another executable, counts as neither present nor gone. An owner that ends before naming its VM leaves the exit unconfirmed while any VZ process missing from the inventory taken before the owner started remains. That rule reads no clock. One deadline covers the observations, the ledger's lock and the removal of the record, and anything that finishes after it leaves the exit unconfirmed. The scratch directory counts as gone only when the system reports that no such file exists. Gate 8 counts an early owner death only when an inventory that ended within 5 s confirmed it and the parent's last record reports that SIGKILL ended that owner. In gate 8 the rule refused while a decoy started inside the window, with every timely inventory after the decoy was ready naming it, and cleared once the decoy ended. |
| Decide how to launch the owner and measure TCC grants | Responsibility measured. TCC and the decision remain. | Started as a child of the app, the owner and its VM are attributed to the app. The private disclaim attributes them to the owner. A helper app that LaunchServices starts is its own responsible process, and its child owner and that owner's VM are attributed to it. The VZ service checks only `kTCCServiceSystemPolicyRemovableVolumes` against its responsible process. Gate 10 measures whether the VM then uses the app's grant. It settles that only when both answers ran on the same kind of volume with the root image at the same path, and counts a VZ denial only when the error names that root image by its exact path or file URL and names no other file. Otherwise the result is inconclusive. It needs the Mac's owner to answer a prompt. On macOS 26.5.2 a disk image brought no prompt, mounted in a folder or under `/Volumes`, and the test app read its file under both answers, so the gate is inconclusive until it runs on a physical removable drive. |
| Startup recovery | Met in the unwired adapter | The adapter records each run in its own file before the owner starts, and changes any record only while it holds a file lock that every launcher and process shares. The state directory must belong to the user, be writable by nobody else and hold no links or unexpected entries. The next start refuses any record that could not have come from the configured owner. It signals no process it knows only from a record: the JVM checks a start time and then signals by PID in a separate call, so a process that took the PID in between would get the signal, and the JVM cannot hold an audit token. The owner ends itself once its parent exits. The start waits for each run's owner and VM within ADR 0043's 5 s, counted from its call with resolving the owner, the ledger's lock and reading the records included, and refuses once they have passed even when the ledger was empty. It then removes that run's scratch and record, and while anything stays unconfirmed it refuses and keeps the record. An owner that fails after it starts is ended through its `Process` handle, and its record stays until both exits are confirmed. Gate 11 ran it against the real guest once under a fresh invocation ID: 5 app kills, 5 kills of app and owner together, 5 restarts while the earlier owner still ran and 5 owners stopped so that they outlived their app. Every start after a kill accounted for the earlier guest within 174 ms. In each restart the owner ended itself, and the start confirmed it and its VM gone within 52 ms. Each stopped owner kept every start refusing, with its record kept, until it resumed and ended itself. |

The remaining conditions above were not part of stage 1.

Stage 1 leaves these limits.

- The peer credentials name the process that connected the socket. If it passed its descriptor to another process, the credentials would still name it, so the owner cannot prove that the service still holds the other end. The peer must be Apple's VZ service binary.
- The JVM reads PIDs and millisecond start times, and no PID version. The owner binds its report to the token, and the adapter then matches PID and start time. It could mistake another VZ process for the named VM only if that process took the VM's PID within the same millisecond, after the VM had exited.
- A process of Renkan's user that the table cannot read, such as a new zombie, keeps the unnamed-VM rule and recovery refusing until it is gone.
- The ledger resists other users and links, not code running as Renkan's user.
- An earlier owner that cannot act on its parent's exit, for example because it is stopped, keeps every start refusing until it ends. Renkan cannot end it safely from the JVM.

#### Proposed: how to start the owner

Renkan must choose how to start the owner before the TCC result can settle the TCC condition.

- **A child of the JVM**, as `MacGuestLauncher` does now. It is the simplest option. The VM is attributed to Renkan, so it uses whatever removable-volume grant Renkan holds, if gate 10 confirms that.
- **A nested helper app that LaunchServices starts** (`NSWorkspace.openApplication`). It is public, and gate 9 measured the attribution. The VM is attributed to the helper, whose only grants would be its own. The helper is not the JVM's child, so the adapter needs a socket in place of inherited pipes and one more signed and notarized bundle. It already confirms exits through the process table rather than `waitpid`.
- **The private disclaim** stays probe-only.

Recommendation: start the owner from a nested helper app if gate 10 shows that the VM uses the starting app's grant, and as a child of the JVM otherwise. Both ways stay open until then: gate 10 must run on a physical removable drive before `MacGuestLauncher` is wired in, and its result chooses between them. Nothing before that depends on the choice, since macOS extensions stay off. A nested helper also means new communication, parent-exit watching and startup recovery, because LaunchServices gives it no pipes from Renkan, and its behaviour in an app opened with Open Anyway is untested. Either way, list verified macOS versions in code, and enable sources on a version only after a trusted guest passes attribution and exit there. The owner's refusal of an unnamed peer is the runtime check.

### Before any third-party extension runs

After acceptance, a controlled compatibility trial needs the project owner's explicit approval. Public execution stays off.

- Deliver [verified code](./0039-signed-desktop-extension-packages.md) only in frames or on a read-only block device the parent builds for that run from a file whose hash it checked. Never use virtio-fs or a shared folder.
- Have `HelperSupervisor` start the guest through the production `HelperProcess` adapter. Verify with trusted fixtures that fetches cross vsock and go through `SourceBroker`.
- Record each trial before any code from that version runs. Keep the active version until the trial succeeds, as in [ADR 0009](./0009-android-extensions-in-isolated-processes.md).

### Before public enablement

- Run the real extension runtime with representative desktop extensions. Identify the JRE modules needed beyond `java.base`. ADR 0039 records that the Keiyoushi Runtime has no desktop JAR yet.
- Measure cold start and host memory use with real code. Set and test the guest RAM limit. Check concurrent page requests, cancellation and offline reading.
- Upgrade the ad-hoc-signed app and show that it can still read existing source secrets. [ADR 0042](./0042-desktop-source-secrets.md#ad-hoc-signing) explains why a changed code hash matters to the login keychain.
- Write down how security updates for the kernel, JRE, busybox and musl reach releases. Strip probe-only utilities from the production guest. Archive the Alpine toolchain cache separately. As [gate 7](../../macHost/vm/README.md#gate-results) records, the lock alone cannot recover packages Alpine removes.
- Attach a matching source archive to every release that ships the guest. Include the kernel source, configuration, build recipe and other components' sources under the [source publication plan](../../macHost/vm/README.md#source-publication-plan-for-releases). Have CI rebuild the kernel and root image twice and fail if either pair of hashes differs from what ships.
- Run every gate on the downloaded DMG built by CI. Record the architecture and macOS version with each result. Enable only versions that pass.

## Alternatives

- The fallback under ADR 0041 is to read local files only.
- A VM shared across sources can carry state between them. Meeting ADR 0041 requires restarting it with fresh state at every change, which gives one VM per run.
- Reject Seatbelt. A profile leaves extension code on the host kernel and in the app's process tree. It gives no independent proof that all descendants have exited or that host services carry no state between runs. ADR 0041 records that the interface is deprecated and undocumented. No Seatbelt profile was measured.
- Requiring WebAssembly sources would drop compatibility with the JVM extensions in ADR 0039.
- Connecting to a server the person already runs, such as a Suwayomi-style server, is a separate source feature. It cannot confine code running locally. ADR 0041 already rules out a helper on another machine.

## What would reverse this

Revert to ADR 0041 if any of the following happens.

- Attribution or exit confirmation cannot stay reliable across macOS updates.
- A VM outlives its owner and its exit remains unconfirmed past ADR 0043's deadline.
- A clean install requires disabling Gatekeeper, removing quarantine by hand, installing privileged components or approving the app or owner repeatedly.
- The guest reaches any host endpoint beyond the owner's listener, or a macOS update adds devices by default.
- The VZ service holds Renkan's TCC grants and no public API can prevent it. Gate 9 found LaunchServices to change the responsible process, and gate 10 has yet to show whether that keeps the grant away.
- Renkan cannot keep the guest reproducible and patched.
- Real extensions need host networking, shared folders or credentials in the guest.

## Consequences

Each run starts with a fresh boot. The prototype measured trusted synthetic code on one Mac, on one macOS version, with warm file caches. It leaves the distribution build, clean install, system DNS, picker grants, Apple Events and `SourceBroker` over vsock unverified.

Start-up time and memory use with real extensions remain unmeasured. If they exceed the budgets, revise the budgets. Never share a VM to meet them.

Renkan takes on a Linux kernel, busybox, musl and a second JRE, along with their maintenance, source publication and notice obligations.
