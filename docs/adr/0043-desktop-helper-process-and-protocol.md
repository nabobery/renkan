# ADR 0043: Desktop helper process and its protocol

## Status

Proposed.

## Context

[ADR 0009](./0009-android-extensions-in-isolated-processes.md) runs extension code on Android only in an isolated process, and [ADR 0012](./0012-source-calls-through-a-request-broker.md) sends every request a source makes through `SourceBroker`, in Renkan's own process. `SourceRelay` holds the parent's rules for a running source behind `SourceGuest` and `SourceLine`: at most 16 fetches, the watchdog for answers a source leaves unread, the deadlines for calls and images, marking a source lost, and the order in which it ends. On Android, `BinderGuest` gives each call and fetch its own pair of sockets.

The desktop has no isolated process. A source there will run in a separate helper process, which a later change confines on each system. Whatever confines it, Renkan still needs a parent side that owns the process, talks to it over its two standard streams, and ends it when it misbehaves, without trusting it to cooperate.

## Decision

The parent side has three parts.

**The wire.** `HelperWire` in `jvmAndAndroidMain` defines frames that both the parent and the helper read and write. Each frame starts with a version, a type, an ID and a payload length. The reader checks all four before it allocates anything for the payload: the version must be 1, the type must be known and meant for the reading side, the ID must be one that type allows, and the length must lie within that type's bounds. A data frame carries at most 64 KiB, and a call, an open or a fetch request at most 256 KiB, as a `FetchRequest` does. Payloads use `SourceWire`'s plain forms. Nothing is serialized as a Java object, and `SourceStart`, `PackageCode`, `SourceAccess` and exceptions never cross: the open carries the source ID, its settings, which are no secret, and the manifest of the code that follows it. The wire depends on nothing in storage, the UI or credentials.

**The code.** A helper gets a version's code only in frames, never as a path, a directory or a class path. `DesktopGuest.open` takes the `VerifiedJar` that `JarPackageInspector.snapshot` made just before the start, after checking the approved digest and signer again as [ADR 0039](./0039-signed-desktop-extension-packages.md) requires, and refuses one whose frames a helper would refuse with `SourceProblem.TooLarge` before anything is queued. The open's payload ends with the manifest: the package's SHA-256 as 32 bytes, the entry classes as a count and `SourceWire` texts, the number of entries and the exact number of bytes the Code frames carry. Code frames (type 14) go only to the helper, on ID 0, with 1 to 64 KiB each. Their bytes are the snapshot's entries in its order, each its name as `SourceWire` text, then the length of its content and the content. Machinery under `META-INF/` that ADR 0039 names stays behind, as the snapshot leaves it out.

| Bound | Value | Source |
| --- | --- | --- |
| Entries | 10,000 | ADR 0039 |
| One entry's name | 1,024 bytes of UTF-8, not empty | ADR 0039 |
| All contents together | 32 MiB | ADR 0039 |
| All Code frames of one open | 43,874,432 bytes: the contents, and for each entry its name and two lengths | This ADR |

The writer sends the Code frames right after the open, one at a time and made only as the one before is written, before anything queued behind the open. So the code counts against none of the queue allowances below, since no call can be of use before it. The open's watchdog covers the code as well as its answer, so a helper that stops reading the code is ended like one that stops reading anything else. The open counts as answered only once both its answer ended and its last Code frame was written, whichever comes second. A helper may answer the open before the writer is done, for example to refuse it early, and that answer reaches the open's line at once, but the watchdog runs on until the code is sent. Treating such an answer as a break of the protocol would be the other choice, and it would race: a helper that read the last byte can answer before the writer thread has marked the code as sent. A frame for the open after its answer ended still breaks the protocol, whether or not the code has all been sent. The code is sent once per epoch, as the open is.

The helper side is `HelperCodeReader` beside the wire. It takes the manifest from the open, and breaks the protocol on a Code frame beyond the declared bytes or after the last of them, an entry beyond the declared count, a name that is empty, longer than 1,024 bytes, not whole UTF-8 or given twice, a content longer than the bytes still to come or than 32 MiB with the entries before it, code that ends within an entry or has fewer entries than declared, and an entry class whose class file is missing. It allocates each name and content only once its length passed those checks. The helper is untrusted, so these checks protect the helper from a broken parent and make a cut transfer visible, not Renkan from the helper.

**The trial.** A trial (type 15) goes only to the helper, on ID 0, in place of an open, and carries nothing but the manifest of the code. The Code frames follow it as they follow an open, under the same rules, and the helper reads them with the same `HelperCodeReader`. The helper starts the entry classes without any network and answers on stream 0 with the `TrialAnswer` of what they created, as a framed answer of at most 1 MiB. A connection that carries a trial takes no call, and a fetch from its helper breaks the protocol, so no request of a version in trial reaches `SourceRelay` or `SourceBroker`. The supervisor ends the epoch unless the trial's answer ends within ADR 0009's 30 seconds, where an open keeps the 90 seconds of a call. An epoch carries one open or one trial, never both.

Calls and the answer to the open use IDs Renkan chooses, 0 for the open. Each call ID is used once, in whatever order calls are made, so calls made at the same time may reach the helper in either order. The open comes before every call: a call made before it is refused without using its ID. The connection keeps at most 128 call IDs above the lowest one not yet used. Past that, an ID taken but never used counts as used, and a call with it is refused. Fetches use IDs the helper chooses, which only grow. Each direction of data has one kind of ID: answers flow to Renkan and fetch bodies to the helper. Each side may send 256 KiB of an answer before the other has read it, and grants credit as it reads. Every call ends with exactly one end of its answer, also after Renkan cancels it. A frame for a call that ended or was never made, an answer beyond its credit, a fetch ID used again, or anything before the helper's hello breaks the protocol.

**The connection.** `HelperConnection` in `jvmMain` carries one epoch's calls and fetches over the two streams. A reader thread drains the helper's output into each call's buffer, which never holds more than the credit given, copied into blocks of 64 KiB however small its frames. Anything that fails while the reader handles a frame ends the connection, as a broken frame does. A writer thread sends what is queued, and starts with the reader only once whoever owns the connection is ready to hear it end. At most 32 calls may be open, those cancelled but not yet ended included, and the helper may have at most 32 fetches whose answers Renkan is still sending. That is twice the 16 requests `SourceRelay` lets the broker make at once, since the relay can admit another fetch before the line of one that ended closes. What waits to be sent has its own allowances: 2 MiB for calls and the open, 1 MiB for fetch data, and 4,096 frames in all. A call that would go past its allowance is refused at once, since a helper that lets that much wait has stopped reading. Fetch data waits for room, and is cut to fit it. Each call's watchdog ends as soon as its answer does, and the open's once its code was written too. A pipe that stalls in either direction, or an answer nobody reads, holds up neither other calls nor a caller that gives up. Any break of the protocol, and either stream ending, loses the connection at once.

**The supervisor.** `HelperSupervisor` in `jvmMain` runs one helper at a time through a `HelperProcess` adapter: its streams, its process ID, ending it with everything it started, waiting for the system to confirm it is gone, and then what the adapter's trusted side concluded of it, a `HelperVerdict`. An adapter without a trusted side, such as `ChildProcessLauncher`, gives none, which confirms nothing. Once the system confirmed the exit, the supervisor waits up to 30 seconds for the verdict before the next helper may start. Each start is an epoch with its own process and one-use connection. `DesktopGuest` is the `SourceGuest` of one epoch, and nothing reaches any helper through it once its epoch ended. The supervisor's watchdog and teardown run apart from callers, on two threads of their own that callers blocked in reads or writes cannot take, and hold none of their locks.

On a timeout, a broken protocol or invalidation, the supervisor marks the epoch ended, closes both ends of the connection, ends the process tree without asking it, and waits for the operating system, not the helper, to confirm the exit. Ending on request first asks the helper to close, waits for the reader to find the helper's output ended and for the helper to exit, then does the same. The reader judges every frame the helper sent until then, and notes whether the output ended between frames before anything else ended the connection. If the exit is not confirmed, the supervisor refuses every later start. It never retries.

The limits are:

| Limit | Value | Source |
| --- | --- | --- |
| Opening, as a trial | 30 s | ADR 0009 |
| One request | 60 s | ADR 0012 |
| One call, its image body included | 90 s | ADR 0012 |
| Requests open at once | 16 | ADR 0012 |
| One response body | 64 MiB | ADR 0012 |
| Idle source | 30 s | ADR 0012 |
| From the helper's process having started to its hello | 30 s | This ADR |
| From asking the helper to end to the end of its output and its exit | 2 s | This ADR |
| From ending it unasked to confirming its exit | 5 s | This ADR |
| From its confirmed exit to its adapter's verdict | 30 s | This ADR |
| Calls open at once, those cancelled but not yet ended included | 32 | This ADR |
| Fetches whose answers Renkan is still sending | 32 | This ADR |
| Call IDs kept above the lowest unused one | 128 | This ADR |
| Calls and the open queued for the helper | 2 MiB | This ADR |
| Fetch data queued for the helper | 1 MiB | This ADR |
| Frames queued for the helper | 4,096 | This ADR |
| An answer either side may send before the other reads it | 256 KiB | This ADR |

`SourceRelay`, `SourceBroker` and `SourceSessions` keep enforcing the limits from ADRs 0009 and 0012. `HelperLimits` holds the time from the started process to its hello, which leaves the launch itself to the system, to a graceful end, to a confirmed exit and to the verdict after it, and the supervisor's own watchdogs: 90 s on each call and 30 s on a trial. `HelperConnection` holds the calls, fetches and queues, and `HelperWire` the size of a frame and the window.

`ChildProcessLauncher` starts a helper as an ordinary child process with no environment from Renkan and its error output discarded. It confines nothing, so it never runs extension code: it exists for tests and probes. Tests use it with a scripted Kotlin `main` that runs no extension code. The confinement for each system implements `HelperProcess` in its place.

## Consequences

- A helper that floods, hangs, crashes, speaks another version or breaks the protocol costs Renkan at most one bounded buffer per call and the time of its limits, and the next epoch starts clean.
- A helper whose exit is never confirmed stops all desktop sources until Renkan restarts, rather than risk extension code running in two processes.
- Ending a process tree depends on the adapter. `ChildProcessLauncher` ends only what it can still find under the helper, which a helper that already exited no longer has.
- The code arrives in memory and nowhere else, so a helper needs no readable package file and no writable storage for it. The 32 MiB bound on contents stays ADR 0039's, not one measured for a helper's heap. A review measured `HelperCodeReader` taking 10,000 names of the longest length and then one 32 MiB entry, which exhausted a 64 MiB helper heap. No package `JarPackageInspector` accepts can be that, since one of at most 4 MiB can't hold 10,000 names of 1,024 bytes, but the reader's bounds allow it. The heap needs measuring again once a real confined loader takes the code.
- The open's payload gained the manifest while the protocol version stayed 1. That holds only because the parent and its helper ship in one build and change in lockstep, so no helper of the earlier layout can meet this parent. Before any helper is distributed apart from Renkan, a change of a payload's layout must bump the version.
- `DesktopHelperHost` is the helper's entry point. It reads the Code frames with `HelperCodeReader` and defines the version's classes from them in memory, as [ADR 0056](./0056-desktop-helper-runtime-and-class-loader.md) describes, for a trial or for one source. `ScriptedHelper` still stands in for it in the supervisor's own tests and runs no code it receives.
- `DesktopTrial` tries a version through the supervisor. It accepts a report that the version started only when the report came whole with nothing after it, the trial's answer ended, all of the code was written, the epoch still ran then, once asked to end the helper's output ended between frames within the graceful end and before the connection ended, its connection heard no break of the protocol, and the adapter's verdict was `pass` with status 0, as [ADR 0038](./0038-confining-the-windows-source-helper.md) describes. Anything less fails the trial. Once the connection is lost, a line whose answer had not ended gives nothing more, not even what it held. Only tests drive `DesktopTrial`: nothing in the desktop app uses the supervisor yet, and no `SourceRunner` wires it to `SourceSessions`.
