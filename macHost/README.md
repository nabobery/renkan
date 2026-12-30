# macOS XPC confinement probe

Keep extension execution off. The packaged JVM ran, but the worker read a parent pasteboard, recovered a previous worker's marker outside its container, and created a child that outlived it. Killing the parent also left a blocked worker alive at the two-second check.

The [Linux guest prototype](vm/README.md) measures the alternative that [ADR 0055](../docs/adr/0055-macos-extensions-in-a-linux-guest.md) proposes.

This standalone experiment runs trusted synthetic code only. It does not change the desktop app. Run `python3 macHost/run.py` to display the [recorded results](measurement.json) without building or launching anything.

## Candidate results

[ADR 0041](../docs/adr/0041-mac-host-boundary.md) proposes rejecting this execution design. The [recorded results](measurement.json) separate the baseline from the two candidate builds. Both candidates used the same service entitlements as the working baseline. The parent and all runtime binaries had none.

| Property tested | Result | Evidence on this Mac |
| --- | --- | --- |
| Parent releases its known named board before the next source | PASS | Both markers were readable initially. After forced exit and the Data wipe, only the released marker was gone. |
| Releasing known names clears all named boards | FAIL | Source B still read the second marker. The test released both synthetic boards afterward. |
| General pasteboard access is denied by policy | FAIL | Both workers reported access behavior 2, always allow, for general and named boards. Actual general clipboard reads and writes remain unverified. |
| JVM runs headless without a direct AppKit dependency | PASS | Java checked the headless property and absence of java.desktop. otool showed no direct AppKit link. The NSPasteboard class was absent at the native check after startup. |
| Headless mode blocks parent pasteboard access | FAIL | ApplicationServices read the exact synthetic marker from the parent's named board. |
| Headless mode prevents state transfer | FAIL | Source A held a native pasteboard reference until forced exit. After the wipe, source B found one item and read the exact marker. |
| App Sandbox denies process creation | FAIL | The JNI callback forked a live child. A separate posix_spawn of the system true utility exited successfully. |
| Worker observes parent death while Java is blocked | PASS | A kqueue EVFILT_PROC watcher on a separate queue recorded NOTE_EXIT in Data and called _exit. The runner confirmed the worker PID was gone. |
| The watcher terminates descendants | FAIL | The child remained asleep at two seconds. The runner then terminated it and verified exit. |
| External supervision on cancellation | PASS | Both recorded PIDs were gone in 85.5 ms. |
| External supervision on parent death | PASS | Both recorded PIDs were gone in 89.0 ms, including the wait for parent SIGKILL. |
| Ownership of every possible descendant | UNVERIFIED | Only a worker and one direct child were in each verified group. |
| Apple Events denial | UNVERIFIED | The parent confirmed Finder was running. No-prompt preflights by PID and bundle ID both returned -600. Neither returned an explicit denial. No event was sent. |

Apple documents [pasteboard access behavior](https://developer.apple.com/documentation/appkit/nspasteboard/accessbehavior-swift.enum) and [release of a named board](https://developer.apple.com/documentation/appkit/nspasteboard/releaseglobally%28%29). The observed policy is machine-specific. The general pasteboard test queried only the policy. The marker tests used random private names. In an earlier headless trial that released the local reference before termination, the second worker found no item at index one. The retained-reference counterexample rules out relying on that behavior.

The probe found no documented App Sandbox entitlement to deny named boards, fork or exec. Apple's [App Sandbox entitlement reference](https://developer.apple.com/library/archive/documentation/Miscellaneous/Reference/EntitlementKeyReference/Chapters/EnablingAppSandbox.html) describes child inheritance. No custom sandbox profile was used.

The runner acted as a supervisor outside the app. It checked the process group, executable paths and parent-child relationship before the trigger. It rechecked each PID's path and group before signaling it individually. It never signaled an entire process group. Timings start at the trigger and end when both PIDs disappear. The runner had to outlive the parent. This experiment does not demonstrate atomic termination of an arbitrary process tree.

## Reproduce

The parent is `app.renkan.test.machost` and the service is `app.renkan.test.machost.worker`. Reserve these IDs for this probe. Live modes delete **all contents of the fixed worker's Data directory** before each trial and at cleanup. The runner keeps the container and its metadata. Run only one checkout at a time. Stop if macOS requests permission.

Run from a checkout under the user's home with an arm64 JDK 21 home in JAVA_HOME or pass `--jdk`. Build products, synthetic parent files and the temporary keychain go under `macHost/build`. The build-only and release modes never launch the app.

| Command after `python3 macHost/run.py` | Scope |
| --- | --- |
| `--native` | Live file and process checks without Java |
| `--build-only` | Compile, package, sign and verify |
| `--jvm` | Eight signatures and five fresh process starts with the smallest successful set |
| `--controls` | Persistence, admission, process lifetime and permissions. Exit 1 reflects failed controls. |
| `--boards` | AppKit policy query, forced exit and parent release of one of two synthetic boards |
| `--headless` | Headless marker tests, Finder permission preflight, process creation, kqueue and independent supervision |
| `--release` | Archive, checksum, extract, verify, quarantine and assess locally |

Run `python3 -B -m unittest discover -s macHost -v` for the runner tests. The recorded host was macOS 26.5.2 arm64 with Xcode 26.2 and Temurin 21.0.13.1. The baseline controls, startup sample and ZIP used matching parent and worker CDHashes. The candidate builds have their own hashes. Both candidate modes exited 1 because confinement checks failed.

## Signatures and startup

The runner signed each binary ad hoc with hardened runtime, verified each signature and checked its entitlements with `codesign -d --entitlements :-`. The parent required the service identifier and exact CDHash for XPC replies. The service required the parent's identifier. This check alone cannot authenticate an ad-hoc publisher. The parent matched the reply PID to the live peer. Diagnostics reported sandbox status 0 for the parent and 1 for the worker. Worker signing flags were 0x22011301, including [CS_RUNTIME](https://github.com/apple-oss-distributions/xnu/blob/main/osfmk/kern/cs_blobs.h).

| Binary | Entitlements in the selected build |
| --- | --- |
| Parent | None |
| XPC service | `com.apple.security.app-sandbox`, `com.apple.security.cs.allow-jit`, `com.apple.security.cs.disable-library-validation` |
| Runtime helper `jspawnhelper` | None |
| Runtime libraries `libjava.dylib`, `libjimage.dylib`, `libjli.dylib`, `libjsig.dylib`, `libnet.dylib`, `libnio.dylib`, `libosxsecurity.dylib`, `libsyslookup.dylib`, `libverify.dylib` and `libzip.dylib` | None |
| Server libraries `server/libjsig.dylib` and `server/libjvm.dylib` | None |

The service always kept App Sandbox. The mask adds 1 for JIT, 2 for unsigned executable memory and 4 for disabling library validation. The recorded run counted mask 4 as a failure and selected mask 5 over 6 because [unsigned executable memory](https://developer.apple.com/documentation/bundleresources/entitlements/com.apple.security.cs.allow-unsigned-executable-memory) grants broader access.

| Mask | Result |
| --- | --- |
| 0, 1, 2, 3 | FAIL. With [library validation](https://developer.apple.com/documentation/bundleresources/entitlements/com.apple.security.cs.disable-library-validation) enabled, dlopen reported different Team IDs. |
| 4 | No Java reply. XPC was interrupted, and the cause was not measured. |
| 5, 6, 7 | PASS. Java verified the embedded runtime and read its java.base module list. |

The runner now counts a mask as failed only when Java replies with a startup status or a load error. A trial without a Java reply is inconclusive. The runner chooses a passing mask only when every mask with fewer entitlements failed, and otherwise stops. A rerun therefore needs evidence for mask 4 before mask 5 can be shown to be the minimum.

The fresh JVMs reported A, B, A, B, A in distinct processes. Time from dlopen through JNI_CreateJavaVM was 20.759, 20.239, 20.608, 34.639 and 20.131 ms. Median 20.608 ms. These are cold process starts with potentially warm filesystem caches. They exclude XPC startup and the Java call.

## Baseline controls

- The unsandboxed parent read the home fixture in place. The service got EPERM for it and the synthetic stage, archive, sibling, backup, source secret, preferences, scratch, diagnostic file and FIFO. The service found no open descriptor matching the parent's DB inode and device. No actual Documents file or picker grant was used.
- A UDP connect to a documentation address sent no data. The service received EPERM there, on loopback TCP and for a DNS packet addressed to the local test socket. This leaves system DNS resolution unverified.
- A temporary file keychain contained a synthetic item. The same lookup returned success in the parent and item-not-found in the service with interaction disabled. The runner deleted the temporary keychain. Apple Events permission preflight with prompting disabled returned -600, so it did not establish a denial.
- The service read a synthetic parent value on a uniquely named pasteboard. After a forced exit and Data wipe, the next service found neither the old scratch and container files nor the preference. It did recover the previous service's named pasteboard value. The test released its boards and never used the general clipboard.
- A second connection from the same client process and a replay on the first connection were refused. After SIGKILL, a new XPC worker with a different PID rejected the old challenge. This measures one-use admission for the tested client and token.
- Java signaled entry through JNI, then parked indefinitely. Its callback forked a child. Two seconds after explicit worker termination the child remained asleep. Two seconds after parent SIGKILL both worker and child remained asleep. The runner checked PID existence and process state before killing recorded survivors and verifying exit. The observation window is shorter than the probe's emergency alarms.

## Ad-hoc distribution

The proposed GitHub Releases download pairs a ZIP with SHA256SUMS. Comparing the ZIP with a checksum from the same release detects mismatched bytes but cannot independently establish who published both. No release was uploaded.

The runner used `ditto -c -k`, verified the checksum with `shasum -a 256 -c` and extracted into a fresh directory. Both before and after adding and reading back the quarantine attribute, `codesign --verify --deep --strict` returned 0 and `spctl --assess --type execute` returned 3, rejected. The archive, build and extracted copy occupied 104,898,827 bytes together. The runner removed them without launching the extracted app.

The proposed manual flow assumes a person verifies the checksum and uses Open Anyway in System Settings under Privacy & Security. That interaction remains unverified. The recorded table lists what Developer ID signing, profiles, Keychain groups, notarization and clean-install checks would establish.
