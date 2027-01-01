# ADR 0038: Confining the Windows source helper

## Status

Proposed. Keep Windows sources off. Accepting this ADR is a precondition for running desktop sources on Windows, so the opt-in integration test that drives the [helper mode](#helper-mode) is the evidence step toward it, and the app still runs no desktop source until the owner enables Windows sources.

## Context

[ADR 0009](./0009-android-extensions-in-isolated-processes.md) requires isolation before third-party code starts. [ADR 0012](./0012-source-calls-through-a-request-broker.md) keeps network requests and secrets with the app. A second JVM running as the desktop user could read the same files and open its own connections.

The launcher's probe modes run a trusted probe against synthetic data and accept no extension code. Its helper mode runs extension code, only under the lowered token, as [Helper mode](#helper-mode) describes. The desktop app starts neither: only the opt-in Windows integration test starts the helper mode.

## Decision

Use a fresh AppContainer SID for each session. The target is a [less privileged AppContainer (LPAC)](https://learn.microsoft.com/en-us/windows/win32/secauthz/implementing-an-appcontainer) with only the named capability `registryRead`. LPAC opts out of All Application Packages. Microsoft documents that `registryRead` enables registry access for LPAC. The capability allows reads of keys whose access lists permit them. It does not restrict reads to the JVM. The ordinary AppContainer with zero capabilities remains a separate comparison.

### Registry access

The `lpac` mode keeps `registryRead` for the whole run. Without it the JVM failed to load. Restricting access to individual system keys would require an administrator to change their access lists. The exposure described below is a measured limit of that mode, not an accepted one. Windows sources stay off until extension code runs without this capability. The `lowered` mode below removes it before any Java code runs.

Chromium grants `registryRead` to LPAC only for [its service processes](https://github.com/chromium/chromium/blob/398440c4d172e6d452e774b395a5fed8c97a1dad/sandbox/policy/win/sandbox_win.cc#L379-L395), such as the network service, the proxy resolver and the Media Foundation CDM. Its [default sandboxed process](https://github.com/chromium/chromium/blob/398440c4d172e6d452e774b395a5fed8c97a1dad/sandbox/policy/win/sandbox_win.cc#L218-L226) starts with a restricted token and lowers it to `USER_LOCKDOWN` at untrusted integrity before running its own code.

The `lowered` mode follows that pattern; see [Lowered token](#lowered-token). It loads the JVM with the access startup needs, then lowers the helper's token before any extension code runs. Lowering the token does not revoke handles opened before it, so the helper closes the registry handles startup opened before any extension code runs, as Chromium's lockdown does. It passes when the existing denial checks still hold, a synthetic registry canary in each readable location is denied, and a canary key the helper opened before lowering its token can no longer be read through any handle the helper keeps. A check that refuses to start sources while a plaintext `Winlogon` `DefaultPassword` value exists may supplement it. That check reads only the value's metadata and does not replace the token change.

Do not add per-session deny entries to the person's own registry keys. They cannot reach `HKLM`. Inherited entries do not reach protected child keys, and explicit entries on a child take precedence over inherited ones. Entries left after a crash stay in the person's profile, and roaming profiles or Group Policy can copy or replace them.

Treat every Windows setting the capability allows the helper to read as visible to extension code. The four registry values below are examples. Renkan keeps no secrets in the registry. Windows DPAPI protects files containing [backup recovery secrets](./0028-desktop-recovery-secrets.md) and [the wrapping key for source secrets](./0042-desktop-source-secrets.md). The [physical machine survey](#physical-machine-evidence) found keys that can hold secrets: the user and system environment, the Winlogon key and Explorer's history. It also opened `HKCU\Software\Classes`, whose file associations and protocol handlers can reveal installed tools and their command lines. Treat anything a person or another program puts in those places as readable by extension code.

### Crash reports

Renkan collects and uploads no crash reports or dumps. Leave Windows machine policy unchanged and keep the process error modes, Windows Error Reporting (WER) flags and HotSpot dump settings below. [NOHEAP](https://learn.microsoft.com/en-us/windows/win32/api/werapi/nf-werapi-wersetflags) excludes heap information from reports. An administrator who enables [LocalDumps](https://learn.microsoft.com/en-us/windows/win32/wer/collecting-user-mode-dumps) can still cause Windows to capture helper memory independently of reporting.

The broker keeps the credentials. The helper sees response bodies, which may contain a key echoed by the server ([ADR 0012](./0012-source-calls-through-a-request-broker.md)) or identify the signed-in account ([ADR 0015](./0015-website-sources.md)). A dump may contain either.

### Writable storage

First try to run the helper with no writable storage. The goal is a kernel-enforced limit of zero that a standard user can apply. The JVM answered without a write grant from the launcher, but Windows gave the helper write access to the profile's `AC` folder. On the hosted runner the helper needed a registered profile to start. After the launcher protected the folder's access list, the JVM still answered. Windows denied writes in the working directory, in `AC` and in all four existing subfolders. Next, repeat the measurement on a physical machine as a standard user with the helper's real workload.

Only if the JVM needs temporary space, measure the allocated size of all writable trees and enforce a bound throughout the helper's lifetime, including shutdown. The prototype does not implement this fallback. The 2 MiB test workload set the observed 1 MiB overshoot. It establishes no safe tolerance. The job's cumulative `WriteTransferCount` includes pipe writes, so it cannot serve as a storage limit. A single response under [ADR 0043](./0043-desktop-helper-process-and-protocol.md) can carry 64 MiB over the helper's output pipe, far above the prototype's 1 MiB cutoff.

### Launcher and cleanup

Never accept a profile name from the caller. The launcher holds an exclusive lock and creates a directory named for the session before registering the profile or deriving the SID. A protected access list gives the current user and SYSTEM full access. Grant the profile SID read and execute access to a copy of the fixed runtime, bootstrap and probe, and use a separate empty working directory. Grant the SID read and execute access there in all read-only modes and read and write access in the other modes. The test for shared files also creates a distinct canary readable by All Application Packages.

Start the native bootstrap detached and suspended with an explicit environment. Supply the Windows directory and point the profile, application data and temporary directory variables at scratch. Use relative paths for the JVM's user home, temporary directory and class path. The only command-line word is the executable name. The bootstrap restricts DLL search to the application and system directories and starts the JVM through JNI.

Assign the job at process creation with `PROC_THREAD_ATTRIBUTE_JOB_LIST`. Set `PROC_THREAD_ATTRIBUTE_CHILD_PROCESS_POLICY` to restrict child creation. Before resuming, check job membership, a single active process, the child policy, low integrity, the expected AppContainer SID and the exact capability count. For LPAC with registry access, derive the SID with `DeriveCapabilitySidsFromName` and require that single enabled SID. Verify that the JVM DLL inherited the profile's read and execute grant after copying. Verify exactly two handles and compare both with the intended pipe ends. The launcher owns the only job handle. Refuse any failed setup or required readback, including an incompatible enclosing job. Never retry outside the requested container.

Query `TokenSecurityAttributes` for `WIN://NOALLAPPPKG`. When the query succeeds, require the attribute in LPAC and reject it in an ordinary AppContainer. Ask for the buffer size first and allocate at most 64 KiB. Report the attribute as unavailable only if Windows rejects the information class at that step (error 50 or 87). Other query failures stop the launch. In either case the ordinary AppContainer must read the All Application Packages canary and LPAC must be denied.

- The job limits active processes to one and committed memory to 256 MiB. It sets a 20% hard CPU cap, kills members on last handle close, sets the unhandled-exception limit and restricts clipboard reads and writes, global atoms, USER handles, desktop switching and creation, display settings, logging off or shutting down, and system parameters. Read back all eight UI flags. The job controls lifetime and resources. The token and access lists govern file access.
- One local pipe carries control input. The other carries the response, with standard error sharing its write handle. The native bootstrap sends each header and body together in one `WriteFile` call and rejects a short write. Check the four-byte length before allocating at most 8 KiB. Unframed diagnostic text where the length is expected fails closed as a refused response. Never scan ahead for another header. Replace non-printable response bytes except newlines before writing test output. Use overlapped I/O and cancel pending operations on timeout. Allow one second for cancellation, then exit the launcher if completion is still unknown.
- Allow 30 seconds for the probe exchange after resuming the bootstrap. For a future broker keep the Android limits of 60 seconds per request, 90 seconds per call and 30 seconds idle. Terminate the job on failure or cancellation. Allow five seconds to confirm process exit and zero active members. After launcher death the test watches the sole member exit without keeping the job alive.
- Limit the Java heap to 64 MiB. Disable heap dumps on exhaustion, core dumps on crash, performance data and attachment. Install the [JNI `vfprintf` hook](https://docs.oracle.com/en/java/javase/21/docs/specs/jni/invocation.html#jni_createjavavm) before the other options. Discard messages that pass through it and report the count of dropped startup messages in the response if nonzero. Direct writes can bypass this hook. In read-only modes, HotSpot targets standard error for its full fatal log with [`-XX:+ErrorFileToStderr`](https://github.com/openjdk/jdk21u/blob/master/src/hotspot/share/utilities/vmError.cpp#L1714). This avoids a log file but still shares the response pipe. Other modes keep the fatal log in scratch. Before starting the JVM, set and verify the process error modes `SEM_FAILCRITICALERRORS` and `SEM_NOGPFAULTERRORBOX` and the Windows Error Reporting flags `NOHEAP` and `NO_UI`.
- Check job write counts during pipe transfers and at intervals of up to 25 ms while waiting for I/O or process exit. Check again after exit. End the job above 1 MiB. This counts writes beyond scratch and can overshoot. It provides no hard storage quota.
- Remove the session contents and always call `DeleteAppContainerProfile`, accepting a missing profile. The `.sid` suffix marks a test session and says nothing about what recovery will find. Verify that the registry mapping and package directory are absent before removing the session directory. Repeat cleanup at startup for directories left by a crash. Never reuse a session.
- Refuse a redirected root. Enumerate each held directory with `GetFileInformationByHandleEx(FileIdBothDirectoryInfo)`. Open each exact child name with `NtOpenFile` relative to that handle, without delete sharing or following reparse points. Check the reparse attribute again before deletion through the same child handle. For a read-only entry, use `FileDispositionInfoEx` to ignore the read-only attribute on deletion. Remove a junction itself and leave its target alone. Stop on any cleanup failure.

## Physical machine observations

On Windows build 26300 with Temurin 21, both the ordinary AppContainer and LPAC with registry access read the runtime, wrote a private marker in a directory named `読` and returned one frame. With the same probe unconfined, the parent fixtures were readable. Under confinement, reads of the database, staged page, picked archive, sibling file, backup, secret, temporary file and diagnostic file failed with access denied. So did a runtime write, a preferences write, opening an unrelated pipe and event, and an outbound TCP connection. The inherited event was unavailable. Child creation failed. The DNS name resolved only in the control.

The parent listener accepted the control connection. Neither confined process reached it. The ordinary AppContainer saw a silent drop and timed out. LPAC received a permission error at socket creation. Count a timeout or permission error as denial only when the control connected and the listener saw no confined connection.

The ordinary AppContainer read the All Application Packages canary. LPAC denied that read. Without capabilities, LPAC could open the JVM DLL for read and execute and map it as an image, but loading it failed with access denied. The system DLLs and Visual C++ runtimes loaded individually. The Java and image libraries both import the JVM DLL and failed with module not found while it was unavailable.

With only `registryRead`, opening the Windows version registry key for queries changed from access denied to success. The JVM and both dependent libraries loaded. Explicit traversal requests above the runtime directory still failed. This isolates a dependency on registry access. No COM, network or file-library capability was tried. The Java preferences write remained denied.

The `loader-trace` modes identify the key. The bootstrap patches its own `ntdll` registry stubs to record each key path, value name and status while the JVM DLL loads, and reads no value data. Without capabilities the third open, `HKLM\SOFTWARE\Microsoft\Windows\CurrentVersion\SideBySide` with `KEY_READ`, returned `STATUS_ACCESS_DENIED` and the load failed with error 5. With `registryRead` that open succeeded and the loader queried only the absent value `PreferExternalManifest`. Forcing that one open to fail while the capability was present reproduced error 5. Forcing any of the six other keys opened during the load (the user hive root, `Control Panel\Desktop`, its `MuiCached` key, `GRE_Initialize`, the machine root and the `Windows` key that holds `LoadAppInit_DLLs`) left the load intact. The loader asks for `KEY_READ` but uses the key only to query one value.

The probe read the following values after JVM startup. Each confined run used a fresh profile. The parent created a random key under `HKCU\Software` with inherited permissions and a child key with a protected access list granting the parent full access and the session SID only `KEY_QUERY_VALUE`.

| Registry value | Unconfined | Ordinary AppContainer | LPAC with `registryRead` |
| --- | --- | --- | --- |
| `HKCU\Software\Renkan-probe-<id>\Canary` | Read | Access denied | Access denied |
| `HKCU\Software\Renkan-probe-<id>\Profile\Canary` | Read | Read | Read |
| `HKLM\SOFTWARE\Microsoft\Windows NT\CurrentVersion\CurrentBuildNumber` | Read | Read | Read |
| `HKLM\SYSTEM\CurrentControlSet\Control\Nls\CodePage\ACP` | Read | Read | Read |

The capability did not override the inherited permissions on this user key. The system values show that reads extend beyond the session. Neither value is known to be necessary for startup.

An exclusive hold on the executable prevented creation. Holding a stale file blocked recovery until release. Killing the launcher before resume and during a stalled response ended its only child within the five-second limit. The next start removed both the profile data and scratch. No hold was attributed to Defender.

The confined probe could not create a junction. The unconfined trusted probe placed one in scratch after launcher death. Recovery removed the junction and left the parent canary intact. Recovery also removed a file whose name ended in a period and a space. The previous path-based walk failed to open that file.

The LPAC probe sent an armed marker and raised a noncontinuable native exception. HotSpot recorded exception `0xE0524B4E` in `checks.dll` in the process-specific fatal log. The child exited with code 1 and the job emptied. Cleanup removed the log. After the crash and again after the lifecycle checks, the suite found no new or changed dump or report archive in readable parts of the local CrashDumps directory, user and system WER trees, configured local dump locations or the prototype build directory. The checks compare file metadata and skip reparse points. Some existing WER directories were inaccessible. A separate fail-fast experiment reached the termination deadline, so it provides no evidence about dump collection after an unhandled Windows fault.

## Storage and recovery measurements

In `readonly` mode the launcher resolves the new profile's `AC` directory with [`GetAppContainerFolderPath`](https://learn.microsoft.com/en-us/windows/win32/api/userenv/nf-userenv-getappcontainerfolderpath) before replacing the child's environment. The launcher points `APPDATA`, `LOCALAPPDATA`, `USERPROFILE`, `TEMP` and `TMP` at the working directory. Before loading the JVM the bootstrap tries to create and write one byte to a new file in the working directory, in `TEMP` and in the real profile folder. The first two attempts use distinct names in the same directory. Only access denied counts as a denial.

In `readonly-ac-denied` mode the launcher creates a profile and checks that the resolved folder is that profile's `AC` directory. Before launch it replaces the folder's access list with a protected DACL. Only SYSTEM and the current user receive full access. Both entries apply to files and subdirectories. [`SetSecurityInfo`](https://learn.microsoft.com/en-us/windows/win32/api/aclapi/nf-aclapi-setsecurityinfo) propagates inheritable entries to existing children according to Windows inheritance rules. The launcher checks the protection flag and both entries on the folder. Only access denied from `SetSecurityInfo` itself makes this check unverified. A path mismatch, a failed readback, a missing protection flag, an unexpected entry or another setup error fails the check. Clean up the profile in every case.

Before launch, walk the existing `AC` subfolders by handle. The probe checks folders only. It does not inspect the access lists of existing files or try to modify them. Refuse directory reparse points and stop if the list exceeds 64 folders, 16 levels or 8,192 characters including separators. The fixture accepts printable ASCII names.

Record `inherited=1` only for an unprotected list with the two inherited full-access entries for SYSTEM and the user. Report any other layout as `inherited=0`. Record `containerAllow=1` for an unrestricted null DACL or an allow entry with a nonzero mask for the container SID, All Application Packages (`S-1-15-2-1`), All Restricted Application Packages (`S-1-15-2-2`) or any capability SID (`S-1-15-3-*`). The probe tries a separate file in every listed folder. A denied write alone cannot pass the check. Each folder must also inherit the expected entries and have no such grant.

In `readonly-profileless` mode the launcher uses [`DeriveAppContainerSidFromAppContainerName`](https://learn.microsoft.com/en-us/windows/win32/api/userenv/nf-userenv-deriveappcontainersidfromappcontainername) without creating a profile. It checks the bootstrap executable and working directory before calling `CreateProcessW`. If that call returns error 2 before resume, record the refusal only after verifying cleanup. If the child starts, run the same write and JVM checks. If Windows cannot resolve a folder for the SID, the launcher reports the lookup error and tests the expected `%LOCALAPPDATA%\Packages\<session name>\AC` path under the real user's account. The parent checks whether the tested directory exists after exit. A missing path establishes absence only at that location.

When the bootstrap runs, its first frame reports the three writes and any subfolder attempts. The next carries the Java answer or a failure code from loading the JVM or creating it through JNI. A complete measurement can show writable storage or a JVM that failed to start. Both names in the working directory must be denied. Only the original `readonly` mode accepts a successful write to `AC`. A write to a protected folder or subfolder fails the check and the table names the location. Missing or unmatched results fail the check. Denials at the tested paths cannot rule out other writable locations.

Two tests kill the launcher while its child is alive. One creates a registered profile with a `.sid` session name and stops before resume. The other uses the protected `AC` setup and stops after resume, before sending the control request. Each confirms that the mapping and package folder exist before recovery and that recovery removes the session, mapping and package folder.

In `normal` mode compare the final job count with the marker's length and the response length including its four-byte header. In `after-reply` mode the probe waits for the launcher to acknowledge the response before writing up to 2 MiB and waiting for termination. In `readonly-file` mode the probe marks its scratch file read-only before answering. The suite kills the launcher, checks the attribute, then runs recovery and checks the parent canary.

## Hosted CI evidence

[Hosted CI run 52561898833](https://github.com/nabobery/renkan/actions/runs/52561898833/job/162631012384) at `14ac38cf` passed every check. The launcher was already in a job and successfully started the LPAC child. The clipboard control read the fixture and both confined processes received access denied. The four registry reads matched the physical machine's results.

The first over-limit poll recorded 2,097,282 bytes of job writes. The scratch file reached 2 MiB, 1 MiB over the threshold. The global LocalDumps key was present and the `bootstrap.exe` key was absent. The suite found no new or changed dumps or archives in the locations it scanned. That run checked only `.dmp` files during session cleanup, so it could have missed a HotSpot `.mdmp` file in scratch.

The [workflow](../../.github/workflows/windows-host.yml) runs the Python unit tests and builds the trusted probe on `windows-latest` with Temurin 21. It runs `launcher.exe normal` first to create a profile, verify the suspended LPAC child in its job, start the JVM and confirm that the job empties. The launcher records whether it already belongs to a job. [Windows job nesting](https://learn.microsoft.com/en-us/windows/win32/procthread/nested-jobs) can conflict with UI restrictions. A failed launch stops the workflow before fixtures and leaves the suite unverified. The error identifies the failed operation. An enclosing job alone does not establish the cause.

At `093b59d6` the hosted launcher read back `UI=255` and the suspended LPAC child's groups excluded All Application Packages. Windows returned error 87 (`ERROR_INVALID_PARAMETER`) for `TokenIsLessPrivilegedAppContainer`, so the launcher stopped before resume.

[Hosted CI run 52708193455](https://github.com/nabobery/renkan/actions/runs/52708193455) at `2c4d7f9d` read back `UI=255` for both jobs. Neither token listed All Application Packages (`S-1-15-2-1`) in `TokenGroups`. The launcher refused the ordinary AppContainer before resume because it expected explicit membership. That comparison failed. Read-only file recovery and dump detection passed.

In that run the `readonly` JVM answered. Both working and temporary directory writes were denied. The helper wrote to the profile's `AC` folder. The normal exchange accounted for all 146 bytes in `WriteTransferCount` with 106 response bytes, a four-byte pipe header and a 36-byte file (`146 = 106 + 4 + 36`).

[Hosted CI run 52709994023](https://github.com/nabobery/renkan/actions/runs/52709994023) at `5e17c17f` found `noAllAppPkg=0` in the ordinary AppContainer and `noAllAppPkg=1` in LPAC. It repeated the working, temporary and profile folder results and the 146-byte job count. The only failure was the profileless launch. With a derived SID and no registered profile, `CreateProcessW` returned `ERROR_FILE_NOT_FOUND` (2) before the bootstrap could run. The registered profile was required for this launch on that runner. The AC folder lookup runs separately and supplies only a fixture path in the environment.

[Hosted CI run 52711912546](https://github.com/nabobery/renkan/actions/runs/52711912546) at `b38e9a9c` reported `AC DACL=protected` before resume. With that list on the profile's `AC` folder, the JVM answered and the working directory, temporary directory and `AC` writes were all denied. The unprotected `readonly` run in the same job again wrote to `AC`. The profileless launch was again refused with error 2. The denial covers only the three paths the probe tried, under the runner's administrator account. That run did not test subfolder writes or recovery after launcher death with the protected DACL.

[Hosted CI run 52716664559](https://github.com/nabobery/renkan/actions/runs/52716664559) at `f54f9e9e` repeated those results. Windows had created four `AC` subfolders: `INetCache`, `INetCookies`, `INetHistory` and `Temp`. Each inherited the protected list, none granted the container access, and the probe's write in each was denied. Recovery after launcher death removed the session, the profile and its `AC` folder, both for the protected folder and for a registered `.sid` session. A rejected JVM option returned `JNI_EINVAL`, with one diagnostic dropped and the response still framed.

The hosted CI job summary and `windows-host-results` artifact contain the same table. Match the commit and runner image to the run before comparing results. Only the report is uploaded.

| Hosted CI check | What to look for |
| --- | --- |
| Job and token | Require `UI=255` for both jobs. Before resume look for `noAllAppPkg=0` in the ordinary AppContainer and `noAllAppPkg=1` in LPAC. A rejected information class gives `noAllAppPkg=unavailable` and an `UNVERIFIED` token row. Check the JVM answers and the canary in both. |
| Read-only storage | Require `working=denied` and `TEMP (same directory)=denied`. Compare `AC=denied` or `AC=wrote` and check the fatal log setting on a Java answer. |
| Profileless storage | Check `profile=derived` and `MEASURED launch refused: create suspended 2 (no registered profile)` with clean sessions. If launch succeeds, check the JVM, both directory writes, `AC folder` and `AC write`. A missing file or path (`win2` or `win3`) counts only if the parent confirms the directory is absent. |
| Protected AC storage | Look for `AC DACL=protected` before resume, both working directory denials and `AC=denied`. Only `set AC DACL 5` may be unverified. |
| AC subfolders | Match the reported count with one row per relative path. Require `inherited=1 containerAllow=0 write=denied` for each. |
| JVM diagnostics | A deliberately invalid option returns a framed `JNI_EINVAL` with a positive diagnostic count. Raw standard error text in place of a header must be refused before allocation. |
| Normal writes | Compare `WriteTransferCount` with 36 marker bytes alone and with those bytes plus the response and header. Other writes can affect the count. |
| Registry reads | Compare the two user canaries and the two system values above after JVM startup. A successful read does not identify a key the loader needs. |
| Clipboard and shared files | The disposable runner opts into the clipboard fixture. Check that the control could read it. The ordinary AppContainer must read the shared canary and LPAC must be denied. |
| Scratch cutoff | Compare the first job write count above 1 MiB with the final length of the scratch file after termination. The probe attempts 2 MiB. Neither observation establishes a worst case. |
| After-reply cutoff | Check for a poll above 1 MiB after acknowledgement, the final file length and `active=0 exit=77`. An exit timeout alone fails. |
| Crash and dumps | Check the global and `bootstrap.exe` LocalDumps keys. Session cleanup and the scan of readable locations both count `.dmp`, `.mdmp`, `.hdmp`, `.dump`, `.hprof` and `.cab` files. Recovery tests each suffix with a synthetic marker. The workflow leaves WER settings unchanged. A clean scan covers only this crash and the locations observed. |
| Lowered token | Require `primary capabilities=0, impersonation level=2 capabilities=1`, readable canaries before lowering, `remaining 0` registry handles and every `lowered after`, `lowered java` and `lowered java thread` row passing. Compare the `lowered` denial rows with LPAC. |
| Registry survey | Compare the opened, denied and unwalked counts for each subtree and the truncation reason. Check the targeted locations and the HKCU categories. Fail on a list write error, an enumeration or subkey query error, a missing target or unexpected outcome, or a listed byte count that differs from the copy. The full key list stays in `build/windowsHost/registry-survey/` and is not uploaded. |
| Cleanup | Require both `.sid profile recovery` and `protected AC recovery` to remove the session, profile and folder. Check read-only file recovery, the exact-name and junction tests, the parent marker and the final profile count. The walk uses the held directory handles. |

[GitHub's hosted Windows runners](https://docs.github.com/en/actions/reference/runners/github-hosted-runners) run as administrators. The physical machine evidence below covers a filtered and a Basic User token, Defender and a clean start. A separately created standard-user account and a clean installation remain unverified.

## Physical machine evidence

The suite ran three times on a Windows 11 Home build 26300 machine with Temurin 21.0.13 and the Visual Studio 2022 Build Tools. The account is a local administrator. Every run used a non-elevated token. No elevated run was made, and no separate standard-user account was created.

- Runs 1 and 3 used the signed-in account's UAC-filtered token. `whoami /groups` showed Administrators and the local administrator group as deny-only, at medium integrity.
- Run 2 started through `runas /trustlevel:0x20000` (Basic User). `whoami /groups` again showed Administrators as deny-only. `whoami /priv` listed only `SeChangeNotifyPrivilege`. The filtered token also held five disabled privileges.

Every check passed in all three runs. The only exception was the clipboard, which stayed unverified because the fixture is opt-in and the machine is shared. The two tokens gave the same result in every row, including `readonly`, `readonly-ac-denied`, the four `AC` subfolders, the recovery tests and both token rows. Each run took between 189 and 210 seconds including the build.

These results match hosted CI. The job read back `UI=255`, the ordinary AppContainer reported `noAllAppPkg=0` and LPAC `noAllAppPkg=1`. In `readonly` mode the helper wrote to `AC`. With the protected list, writes to the working directory, `TEMP`, `AC` and all four subfolders (`INetCache`, `INetCookies`, `INetHistory`, `Temp`) were denied. The profileless launch was refused with error 2. The normal exchange counted 146 bytes. The first over-limit poll recorded 2,097,282 bytes in runs 1 and 2 and 2,097,188 bytes in run 3, and the scratch file again reached 2 MiB. The global LocalDumps key exists on this machine. The `bootstrap.exe` key is absent. The dump scan found nothing new and skipped 324 folders it could not read.

### Registry survey

The `registry-survey` mode runs the probe in the production configuration: LPAC with only `registryRead`. Native code walks `HKLM\SOFTWARE`, `HKLM\SYSTEM\CurrentControlSet` and `HKCU`, opening each key with `KEY_READ` relative to its parent. It reads no values. Each subtree is bounded to depth 4, 20,000 attempted keys and 20 seconds. The probe writes the opened names to scratch, and the launcher copies them out after the job ends. The suite reports only counts and generic categories. It keeps the full list in an untracked file under `build/`.

Open and denied below describe a `KEY_READ` open, which needs more rights than querying values. A denied key may still have values readable with narrower rights. The walk skips the descendants of a key it cannot open, so it does not cover readable keys below a denied parent.

The suite reports FAIL when the probe cannot write its key list, when an enumeration or a subkey query fails, when a targeted key is missing or returns an unexpected error, and when the probe's byte count differs from the launcher's copy. The measurements below were taken before these checks were added.

| Subtree | Opened | Denied | Below depth 4 | Stopped by |
| --- | --- | --- | --- | --- |
| `HKLM\SOFTWARE` | 19,900 | 100 | 1,522 | key limit |
| `HKLM\SYSTEM\CurrentControlSet` | 6,552 | 417 | 13,465 | complete |
| `HKCU` | 3,272 | 186 | 1,161 | complete |

The table's 29,724 opened keys include the three roots. Both tokens listed the same 29,721 keys below them. The `HKLM\SOFTWARE` walk reached its key limit in under a second, so it does not cover the whole subtree. Under `HKCU` the helper opened 5 of 16 top-level keys: `Control Panel`, `EUDC`, `Environment`, `Keyboard Layout` and `Software`. Under `HKCU\Software` it opened `Classes`, `Microsoft` and `Policies`, which is 3 of 60 subkeys, and 7 of 116 keys under `Microsoft`. No other vendor key directly under `HKCU\Software` opened with `KEY_READ` during this walk. The 5, 3 and 7 are the direct children in the helper's listing. The 16, 60 and 116 come from enumerating the same keys under the signed-in user's own token with PowerShell `Get-ChildItem`, cross-checked with `reg query`. Both counts cover only the subkeys their token can enumerate.

| Targeted key | LPAC with `registryRead` |
| --- | --- |
| `HKCU\Environment` | Open |
| `HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings` | Open |
| Explorer's `RunMRU`, `TypedPaths`, `RecentDocs` and `ComDlg32` | All four open |
| `HKCU\Volatile Environment` | Denied |
| `HKCU\Software\Microsoft\Protected Storage System Provider` | Absent |
| Seven browser keys | Five present, one readable |
| Six remote-session and VPN client keys | None present |
| Four Microsoft account and Office identity keys | Four present, none readable |
| `HKLM\...\Winlogon` | Open |
| `HKLM\SYSTEM\CurrentControlSet\Control\Lsa` | Open |
| `HKLM\...\Session Manager\Environment` | Open |
| `HKLM\SAM\SAM` and `HKLM\SECURITY\Policy` | Denied |

Credential Manager keeps its credentials in DPAPI-protected files, not in the registry, so the survey does not cover it. LSA secrets live under `HKLM\SECURITY\Policy\Secrets`. The `KEY_READ` open of `HKLM\SECURITY\Policy` was denied, and the survey did not try the keys below it.

The survey read no values, so it cannot say whether any key holds a secret now. Several readable keys can hold one:

- User and system environment variables often carry API tokens.
- `Winlogon` holds `DefaultPassword` in plain text when automatic sign-in is configured.
- Explorer's history records typed commands and paths, and a typed command can include a token.
- Internet Settings can hold a proxy address with embedded credentials.

The readable browser key is `HKCU\Software\Microsoft\Internet Explorer\IntelliForms`, where Internet Explorer kept form autocomplete data. `HKCU\Software\Microsoft\Edge` exists but did not open. The survey does not show what IntelliForms holds.

### Defender

Before and after the runs, real-time protection was on with engine 1.1.26110.12 and signatures 1.469.20.0. `Get-MpThreatDetection` and `Get-MpThreat` returned nothing, and the Defender operational log recorded no events during the runs. No build or suite step failed or slowed in a way that suggests scanning. Exclusions were left unchanged.

### Clean start and cleanup

Before the first run, the build directory, the launcher's `sessions` directory, `renkan.test.*` profile folders, AppContainer mappings and probe registry keys were all absent, so recovery had nothing to remove. After the last run, the `sessions` directory was empty. No profile folder, mapping, `Renkan-probe-*` key or Java preferences value remained.

## Lowered token

The `lowered` mode starts the trusted probe's bootstrap with an LPAC primary token without capabilities. Only that probe has run in this mode. The [helper mode](#helper-mode) runs extension code with the same lowering. Before resuming it, the launcher sets an impersonation token for the same container that holds `registryRead` on the helper's initial thread. Windows builds that token for a second suspended process created with the same container, capability, child policy and All Application Packages opt-out. The launcher duplicates the token and terminates that process before it runs. It reads the token back from the suspended thread and refuses the launch unless the level is `SecurityImpersonation` with exactly the capability, the container SID, low integrity and `WIN://NOALLAPPPKG`. Windows can lower an impersonation it does not allow to identification level without an error, so the level check is required. The launcher also refuses when the impersonation token is not an AppContainer token or Windows does not report its attributes, because this token has no canary to fall back on.

While impersonating, the bootstrap loads the JVM DLL and calls `WSAStartup`. HotSpot starts Winsock while it creates the VM, and Winsock reads its catalog through the machine root. Without this step `JNI_CreateJavaVM` returned `JNI_ERR` after `Could not initialize Winsock (error: 2)`. The bootstrap then calls `RevertToSelf`. Closing a handle needs no access to its key, so every handle opened under `registryRead` exists before the next step. It closes the cached root handles with `RegCloseKey`, lists the process's handles with `NtQueryInformationProcess(ProcessHandleInformation)`, closes every handle whose type `NtQueryObject` reports as `Key` and lists them again. A listing fails if the snapshot does not fit its buffer or a type query fails for any reason other than a handle closed during the scan. After both steps the bootstrap scans the process again and exits before creating the VM unless the scan lists every handle and thread and finds no registry handle, no token handle with a capability and at least one thread, none of them impersonating. The thread must also run on its primary token without capabilities, and in the JVM run the DLL must have loaded and `WSAStartup` returned 0. Strict handle checks were on in the helper, so using a closed handle raises an exception. The checks look up the table instead of using a closed value.

Two full suite runs on the Windows 11 Home build 26300 machine described [above](#physical-machine-evidence) used the UAC-filtered token and a Temurin 21.0.13 JDK, which built the runtime image and compiled the probe class. Every check passed except the opt-in clipboard rows. Windows accepted the impersonation token although the primary token had no capabilities, and the readback reported level 2 with one capability. Before lowering, the initial thread read both canaries and the scan found the held canary handle readable. Before lowering, all seven system and user keys below also opened. A thread the bootstrap created while impersonating ran on the primary token and every key below was denied to it. Lowering found 6 registry handles in the JVM run, 1 of them closed through the root cache, and left none. After lowering, every key below returned access denied on the bootstrap thread, the Java main thread and a new Java thread. The scans found no registry handle, no token handle and no impersonating thread among the 18 or 19 threads. The run without the JVM found 3 registry handles, none of them in the root cache, and left none.

| Key | Before lowering | After lowering |
| --- | --- | --- |
| `HKCU\Software\Renkan-probe-<id>\Readable`, granted to the `registryRead` SID | Read | Access denied |
| `...\Readable\Child`, inheriting that grant | Read | Access denied |
| `HKLM\SOFTWARE\Microsoft\Windows\CurrentVersion\SideBySide`, `...\Windows NT\CurrentVersion`, `...\Winlogon` and `HKLM\SYSTEM\CurrentControlSet\Control\Session Manager\Environment` | Open | Access denied |
| `HKCU\Environment`, `HKCU\Control Panel\Desktop` and `HKCU\Software\Classes` | Open | Access denied |

The checks open keys outside the canaries with `KEY_QUERY_VALUE` and read none of their values. They open each key by its full path, so a denial reflects that key's own access list. A standard user cannot create a canary under `HKLM`, so the machine rows show that keys the capability opens are denied, not that a value placed there is unreadable.

The probe's inherited-handle check reads the flags of a handle value from the parent. Under strict handle checks a value that names no handle in the helper raised an exception, so HotSpot stopped in that check in some earlier runs, including runs of the previous bootstrap. Lowering closes handles and leaves more values unused. The check now reports such a value as an invalid handle, and 40 further `lowered` launches all passed.

In the same run every existing denial held. The `HKLM version` and `HKLM code page` reads changed from read to access denied. The `Profile` canary granted to the session SID also became unreachable, because the primary token cannot open the user hive root. Socket creation failed with error 5 instead of `WSAEACCES`, and the listener saw no connection. The Java preferences write stayed denied.

These results cover the trusted probe on one machine. The hosted workflow runs both modes through `hosted.py` on pull requests that change `windowsHost`, but no such run has happened yet. The bootstrap closes handles that system libraries may cache, and a library that later uses one would fail or raise. The probe's workload did not, but Java code that reads Windows settings after lowering, such as time zones, is untested. The impersonation window covers only the DLL load and Winsock, so any other registry read startup needs would fail after lowering.

## Helper mode

`launcher.exe helper` is the only mode that runs extension code, and the Windows `HelperProcess` adapter, `WindowsHelperLauncher`, starts no other. Renkan cannot choose LPAC with `registryRead`, a probe mode or any option of the launcher. Integration tests may only add checks: they name canaries through the launcher's environment, which the helper never sees.

- **Token.** The helper starts as the `lowered` mode's probe does: an LPAC primary token without capabilities, an impersonation token that holds only `registryRead` on its initial thread and is read back before resume, and the bootstrap's gate after lowering, before the VM exists. The helper's own bootstrap then starts `DesktopHelperHost`, as [ADR 0056](./0056-desktop-helper-runtime-and-class-loader.md) describes. Its runtime copy holds `helper.jar` and no probe code.
- **Storage.** The working directory and the runtime copy get read and execute access only, and the profile's `AC` folder gets the protected list of `readonly-ac-denied` before the helper starts. This replaces the writable scratch of the `lowered` mode. A launch whose `AC` folder cannot be protected is refused.
- **Streams.** The helper's standard input and output are its two pipes, and it gets no standard error, so HotSpot's own writes go nowhere. The launcher relays the helper's input from its own standard input and the helper's output to its own standard output, counts both, and writes its own lines only to standard error.
- **Handle.** Before resume the launcher prints the helper's process ID and start time, then waits up to 10 seconds for one byte from Renkan. Renkan opens the helper by that ID with `SYNCHRONIZE`, `PROCESS_TERMINATE` and `PROCESS_QUERY_LIMITED_INFORMATION`, compares its start time, and only then sends the byte. So Renkan's handle names the suspended helper, and Renkan ends the helper and confirms its exit through it, also once the launcher is gone. The launcher holds the job's only handle, and the job ends its process when that handle closes.
- **Write bound.** The job's `WriteTransferCount` includes every byte the helper writes to its output pipe, so the launcher counts every byte it reads from that pipe. The pipe has a 64 KiB buffer, and a write completes only once all of it but at most that much was read. While the helper runs, the launcher ends the job when the count exceeds the relayed bytes by more than 64 KiB. Once the helper ended and its output was drained, the count may not exceed the relayed bytes at all. A write the system cancelled as the helper ended can leave the count below them. This replaces the 1 MiB cutoff for this mode.
- **Ending.** When Renkan closes the launcher's input, the launcher closes the helper's and gives it 2 seconds before it ends the job. When Renkan's end of the output is gone, it ends the job at once. After either, or after the helper exited, it ends the job, waits up to 5 seconds for it to be empty, removes the session and profile as every mode does, and exits. A launcher killed meanwhile leaves the profile to the next launch's recovery.

### Evidence contract

Whether a helper passes rests only on what is seen from outside it. What the helper's code says is never evidence.

- At the helper's first answer and every second after it, the launcher checks, within 5 seconds: the primary token is an AppContainer token of the session's SID at low integrity with no capability; no thread of the helper impersonates; and its handle table holds no registry key, no token with a capability and no pipe or socket but its two pipe ends, which the launcher compares with its own handles to them.
- When canaries are named, the launcher requires that it can open each file and key itself and that every one is denied under an impersonation copy of the helper's primary token. It adds a volatile key that only a token holding `registryRead` could read.
- Once the helper ended: the job ran exactly one process and holds none; its write count shows no write beyond the relayed bytes; the working directory and `AC` folder hold the same entries with the same sizes, write times and attributes as before resume; and at least one check ran.
- The launcher prints `helper verdict=pass` and exits 0 only when all of these held. Any failure ends the job at once.
- The integration test adds what only the test can see: no canary value reaches the fixture server, the broker or the test's TCP and UDP listeners, in plain text, Base64 or hexadecimal; the broker sent requests only to the fixture server; the system confirms within 5 seconds that the helper is gone after a cancel, a protocol break, heap exhaustion and the death of Renkan or of the launcher, and the profile is removed then or at the next launch; and a version whose trial fails leaves the active version in place.

The hostile fixture tries files, the registry through `reg` and Java preferences, TCP, UDP and DNS, the launcher's pipes, the launcher's process and every other one, `ProcessBuilder`, `System.load` and `System.loadLibrary`, environment and property reads, forged frames through Renkan's own classes found by reflection, threads that outlive a cancel, heap exhaustion and a processor spin. Pure Java cannot open a named event, so events are covered only by the handle table check. Neither the helper mode nor its integration test has run on Windows yet. Their results belong here once they have.

## Consequences

Keep Windows sources off. The helper mode runs extension code without `registryRead` and with no writable storage, but it has not run on Windows yet. The `lowered` mode shows only that the trusted probe loses registry access after startup on one machine. It still needs hosted CI and a run of the real helper workload. The registry survey also has to cover the rest of `HKLM\SOFTWARE` and run under a separate standard-user account. The prototype runs only trusted code. It provides no per-process guarantee against local dumps.

## Running the checks

Set `RENKAN_JDK` to a JDK 21 directory, or leave it unset to use a JDK 21 in `JAVA_HOME`. The build reads the release file and finds the MSVC x64 tools with `vswhere`. Set `RENKAN_PYTHON` to a Python executable to try it first. The runner also tries `py -3` and `python` on PATH and requires Python 3.9 or later.

Run `windowsHost\run.cmd` as an ordinary user. It compares the same probe unconfined, in an ordinary AppContainer and in LPAC with registry access. A failed LPAC denial makes the suite exit unsuccessfully, and so does any ordinary-AppContainer denial except the All Application Packages canary. The ordinary AppContainer must read that canary, which shows the fixture is reachable, so the suite exits successfully only when every LPAC denial holds. Run `build\windowsHost\launcher.exe lpac-empty` after building to repeat the zero-capability LPAC load diagnostic. `launcher.exe loader-trace` and `loader-trace-registry` print the registry calls made while the JVM DLL loads without and with `registryRead`. Set `RENKAN_TRACE_DENY` to one full key path from that output to make its open fail. The suite runs `lowered-native`, the same lowering on a bootstrap that never loads the JVM, and `lowered`.

To check the helper mode, run `windowsHost\build.cmd`, then `gradlew.bat :shared:windowsTest -Prenkan.windowsTest=true` from the repository root as an ordinary user. It builds `helper.jar` beside the launcher and runs the integration test, which plants and removes its own canaries, including a key below `HKCU\Software`, and reports the launcher's lines for each helper when a check fails.

The suite uses a TCP handshake to `1.1.1.1:443`, a lookup of `example.org`, a local listener, a transient Java preferences value and the registry fixtures above. It removes the fixtures on exit and removes preferences keys it created if they remain empty. An unavailable internet or DNS control leaves its check unverified.

Only on a disposable runner, set `RENKAN_CLIPBOARD_FIXTURE=1` to replace the clipboard with private test text and empty it afterwards. If another program holds the clipboard, the check is reported as unverified. Without the opt-in the suite leaves the clipboard untouched and reports that check as unverified. Unverified checks are listed separately and do not affect the exit code.
