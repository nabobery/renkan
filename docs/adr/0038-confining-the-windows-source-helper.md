# ADR 0038: Confining the Windows source helper

## Status

Proposed. Keep Windows sources off.

## Context

[ADR 0009](./0009-android-extensions-in-isolated-processes.md) requires isolation before third-party code starts. [ADR 0012](./0012-source-calls-through-a-request-broker.md) keeps network requests and secrets with the app. A second JVM running as the desktop user could read the same files and open its own connections.

The standalone Windows prototype runs a trusted probe against synthetic data. It accepts no extension code. The desktop app never starts it.

## Decision

Use a new AppContainer profile with no capabilities for each session. Never accept a profile name from the caller. The launcher holds an exclusive lock and creates a directory named for the new profile before registering it. A protected access list gives the current user and SYSTEM full access. Grant the profile SID read and execute access to a copy of the fixed runtime, bootstrap and probe, and read and write access to a separate empty working directory. The test for shared files also creates a distinct canary readable by All Application Packages.

Start the native bootstrap detached and suspended with an explicit environment. Supply the Windows directory and point the profile, application data and temporary directory variables at scratch. Use relative paths for Java home-directory and temporary-file settings and the class path. The only command-line word is the executable name. The bootstrap restricts DLL search to the application and system directories and starts the JVM through JNI.

Assign the job at process creation with `PROC_THREAD_ATTRIBUTE_JOB_LIST`. Set `PROC_THREAD_ATTRIBUTE_CHILD_PROCESS_POLICY` to restrict child creation. Before resuming, check job membership, a single active process, the child policy, low integrity, the expected AppContainer SID and zero capabilities. Verify exactly two handles and compare both with the intended pipe ends. The launcher owns the only job handle. Refuse any failed setup or readback, including an incompatible enclosing job. Never retry outside the requested container.

- The job limits active processes to one and committed memory to 256 MiB. It sets a 20% hard CPU cap, kills members on last handle close, sets the unhandled-exception limit and restricts clipboard reads and writes. The job controls lifetime and resources. The token and access lists govern file access.
- One local pipe carries control input. The other carries the response, with standard error sharing its write handle. Check the four-byte length before allocating at most 8 KiB. Use overlapped I/O and cancel pending operations on timeout. Allow one second for cancellation, then exit the launcher if completion is still unknown.
- Bound startup and the probe exchange to 30 seconds. For a future broker keep the Android limits of 60 seconds per request, 90 seconds per call and 30 seconds idle. Terminate the job on failure or cancellation. Allow five seconds to confirm process exit and zero active members. After launcher death the test watches the sole member exit without keeping the job alive.
- Limit the Java heap to 64 MiB. Disable heap dumps on exhaustion, core dumps on crash, performance data and attachment. Put the fatal error log in scratch. Set and read back the per-process Windows Error Reporting flag `NOHEAP` before starting the JVM.
- Check job write counts during pipe transfers and at intervals of up to 25 ms while waiting for I/O. End the job above 1 MiB. This counts writes beyond scratch and can overshoot. It provides no hard storage quota.
- Remove the session contents, delete the profile and verify that its registry mapping and package directory are gone before removing the session directory. Repeat cleanup at startup for directories left by a crash. Reject reparse points and stop on any cleanup failure. Never reuse a session.

## Observations

On Windows build 26300 with Temurin 21, the ordinary AppContainer read the runtime, wrote its own marker in a directory named `読` and returned one frame. With the same probe unconfined, the parent fixtures were readable. Under confinement, reads of the database, staged page, picked archive, sibling file, backup, secret, temporary file and diagnostic file failed with access denied. So did a runtime write, a preferences write, opening an unrelated pipe and event, and an outbound TCP connection. The inherited event was unavailable. Child creation failed. The DNS name resolved only in the control.

The parent listener accepted the control connection and saw no confined connection. The confined call timed out without an explicit permission error. The clipboard offered no readable format to the control, so the job flags alone cannot establish clipboard isolation.

The ordinary AppContainer read the All Application Packages canary. The [less privileged AppContainer](https://learn.microsoft.com/en-us/windows/win32/secauthz/implementing-an-appcontainer) opted out of that group. With no capabilities, loading the JVM DLL failed with access denied before Java started. The launcher ended the session.

An exclusive hold on the executable prevented creation. Holding a stale file blocked recovery until release. Killing the launcher before resume and during a stalled response ended its only child within the five-second limit. The next start removed both the profile data and scratch. These holds simulate sharing violations. No hold was attributed to Defender.

## Consequences

The prototype does not establish a boundary for running extensions. A usable runtime with sufficiently limited access, a successful clipboard control, explicit loopback denial and a hard bound on writable storage remain open. [Windows local dumps](https://learn.microsoft.com/en-us/windows/win32/wer/collecting-user-mode-dumps) can be collected independently of reporting. [NOHEAP](https://learn.microsoft.com/en-us/windows/win32/api/werapi/nf-werapi-wersetflags) excludes heap information from reports. No per-process guarantee against local dumps was established. Do not change machine policy to run the helper.

Run `windowsHost\run.cmd` as an ordinary user to build and repeat the checks. The suite exits unsuccessfully on a missing control or failed denial. It uses a TCP handshake to `1.1.1.1:443`, a lookup of `example.org`, a local listener and a transient value under the current user's existing Java preferences key. It checks for a clipboard data handle without copying the contents. Hosted and clean-install results remain unverified.
