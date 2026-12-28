# ADR 0043: Desktop helper process and its protocol

## Status

Proposed.

## Context

[ADR 0009](./0009-android-extensions-in-isolated-processes.md) runs extension code on Android only in an isolated process, and [ADR 0012](./0012-source-calls-through-a-request-broker.md) sends every request a source makes through `SourceBroker`, in Renkan's own process. `SourceRelay` holds the parent's rules for a running source behind `SourceGuest` and `SourceLine`: at most 16 fetches, the watchdog for answers a source leaves unread, the deadlines for calls and images, marking a source lost, and the order in which it ends. On Android, `BinderGuest` gives each call and fetch its own pair of sockets.

The desktop has no isolated process. A source there will run in a separate helper process, which a later change confines on each system. Whatever confines it, Renkan still needs a parent side that owns the process, talks to it over its two standard streams, and ends it when it misbehaves, without trusting it to cooperate.

## Decision

The parent side has three parts.

**The wire.** `HelperWire` in `jvmAndAndroidMain` defines frames that both the parent and the helper read and write. Each frame starts with a version, a type, an ID and a payload length. The reader checks all four before it allocates anything for the payload: the version must be 1, the type must be known and meant for the reading side, the ID must be one that type allows, and the length must lie within that type's bounds. A data frame carries at most 64 KiB, and a call, an open or a fetch request at most 256 KiB, as a `FetchRequest` does. Payloads use `SourceWire`'s plain forms. Nothing is serialized as a Java object, and `SourceStart`, `PackageCode`, `SourceAccess` and exceptions never cross: the open carries only the source ID and its settings, which are no secret. The wire depends on nothing in storage, the UI or credentials.

Calls and the answer to the open use IDs Renkan chooses, 0 for the open. Fetches use IDs the helper chooses, which only grow. Each direction of data has one kind of ID: answers flow to Renkan and fetch bodies to the helper. Each side may send 256 KiB of an answer before the other has read it, and grants credit as it reads. Every call ends with exactly one end of its answer, also after Renkan cancels it. A frame for a call that ended, an answer beyond its credit, a fetch ID used again, or anything before the helper's hello breaks the protocol.

**The connection.** `HelperConnection` in `jvmMain` carries one epoch's calls and fetches over the two streams. A reader thread drains the helper's output into each call's buffer, which never holds more than the credit given. A writer thread sends what is queued. At most 32 calls may be open, those cancelled but not yet ended included, and at most 1 MiB of fetch data and 4,096 frames may be queued. Calls and the open are bounded by the number of calls rather than by bytes, so at worst about 8 MiB of them wait to be sent. Each call's watchdog ends as soon as its answer does. A pipe that stalls in either direction, or an answer nobody reads, holds up neither other calls nor a caller that gives up. Any break of the protocol, and either stream ending, loses the connection at once.

**The supervisor.** `HelperSupervisor` in `jvmMain` runs one helper at a time through a `HelperProcess` adapter: its streams, its process ID, ending it with everything it started, and waiting for the system to confirm it is gone. Each start is an epoch with its own process and one-use connection. `DesktopGuest` is the `SourceGuest` of one epoch, and nothing reaches any helper through it once its epoch ended. The supervisor's watchdog runs apart from callers and holds none of their locks.

On a timeout, a broken protocol or invalidation, the supervisor marks the epoch ended, closes both ends of the connection, ends the process tree without asking it, and waits for the operating system, not the helper, to confirm the exit. Ending on request first asks the helper to close and waits for it to exit, then does the same. If the exit is not confirmed, the supervisor refuses every later start. It never retries.

The limits are:

| Limit | Value | Source |
| --- | --- | --- |
| Opening, as a trial | 30 s | ADR 0009 |
| One request | 60 s | ADR 0012 |
| One call, its image body included | 90 s | ADR 0012 |
| Requests open at once | 16 | ADR 0012 |
| One response body | 64 MiB | ADR 0012 |
| Idle source | 30 s | ADR 0012 |
| From start to the helper's hello | 30 s | This ADR |
| From asking the helper to end to its exit | 2 s | This ADR |
| From ending it unasked to confirming its exit | 5 s | This ADR |
| Calls open at once, those cancelled but not yet ended included | 32 | This ADR |
| Fetch data queued for the helper | 1 MiB | This ADR |
| Frames queued for the helper | 4,096 | This ADR |
| Calls and the open queued for the helper, at worst | 32 × 256 KiB, about 8 MiB | Derived: only the frame count bounds them, and each call or open carries at most 256 KiB |

`SourceRelay`, `SourceBroker` and `SourceSessions` keep enforcing the limits from ADRs 0009 and 0012. `HelperLimits` holds the last three, and the 90 s for the supervisor's own watchdog on each call.

`ChildProcessLauncher` starts a helper as an ordinary child process with no environment from Renkan and its error output discarded. It confines nothing, so it never runs extension code: it exists for tests and probes. Tests use it with a scripted Kotlin `main` that runs no extension code. The confinement for each system implements `HelperProcess` in its place.

## Consequences

- A helper that floods, hangs, crashes, speaks another version or breaks the protocol costs Renkan at most one bounded buffer per call and the time of its limits, and the next epoch starts clean.
- A helper whose exit is never confirmed stops all desktop sources until Renkan restarts, rather than risk extension code running in two processes.
- Ending a process tree depends on the adapter. `ChildProcessLauncher` ends only what it can still find under the helper, which a helper that already exited no longer has.
- The open does not yet say where the extension's code is. The confined adapters decide how a helper gets it.
- Nothing in the desktop app uses the supervisor yet, and no `SourceRunner` wires it to `SourceSessions`.
