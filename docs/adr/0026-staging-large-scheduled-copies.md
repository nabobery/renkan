# ADR 0026: Staging large scheduled copies and recoveries on the desktop

## Status

Accepted on desktop. Supersedes [ADR 0022](./0022-scheduled-backups-in-a-renkan-format.md) where the desktop held a whole snapshot, the rows of a copy being checked, or the rows of a recovery in memory. The rest of ADR 0022 still holds, and the Android code, which doesn't schedule copies yet, still holds the snapshot in memory within its limits.

## Context

Under ADR 0022 the desktop read the portable rows into a bounded snapshot in memory, and checked and recovered a copy with its rows in memory too. The largest library that fit was set by the heap rather than by the copy's own limits, and a library with many pages ran out of room long before a copy of it reached 256 MiB.

## Decision

### Staging a snapshot

Read the portable rows in one [LibraryDatabase.read](../../shared/src/commonMain/kotlin/app/renkan/library/storage/LibraryDatabase.kt) transaction, as ADR 0022 says. During that read, encode each row as the copy will hold it, check it against the rows before it and the limits, and append it to a private file in a staging directory among the app's own data on this device. End the read before encoding for a destination, opening a destination or checking a file.

The read lasts as long as reading, checking and staging every row, and saves wait that long. [The desktop measurements](../capacity/scheduled-copies.md) record that wait. The read writes only to that private file, never to the copy folder, a provider or the network. A row or byte limit reached during the read, or a full disk under the app's data, ends it and the run before anything reaches the copy folder, and the run reports a full disk as such.

### Private files

A staged file holds the library's portable rows unencrypted, so keep it with the app's own data, outside any folder the person chose. Delete it when the run ends, fails or is cancelled. Name each staged file after the process that wrote it. Before each snapshot or recovery, and before checking the space either needs, delete any staged file that a stopped process left in that directory, and leave files that a running instance still writes. Never publish, keep or recover from a staged snapshot.

### Checking copies as they stream

Keep each identity and the position of the row it names, as two numbers when it is a lowercase UUID, and nothing else of the rows. Other identities stay as text. Keep category names and saved-search names only as 128-bit fingerprints, so that a repeated name is still found; two different names that share one refuse the copy rather than change it. That memory grows with the rows by up to about a hundred bytes for each page, bounded by the row limit. Mix identities with a seed chosen when checking starts, and refuse a copy whose identities still crowd one part of a table, so that a copy can't make checking slower than linear. Read-back, folder scans and pruning keep no rows.

### Recovering through a private copy

The private copy that confirms a choice against the exact bytes checked is a file in the same staging directory, written while the chosen file is read and checked whole. The recovery transaction reads only that private copy, never the chosen folder, inserts each row as it arrives, and checks the digest and every row again before committing. Compare the rows read back with the rows written by a digest of their encoding, so that neither is held in memory. The private copy is deleted afterwards, whatever the outcome.

## Consequences

The desktop can copy and recover a library up to the copy's own limits on a heap far smaller than the copy. Saves wait for the whole staged read, and staging needs free space among the app's data as well as in the copy folder. A process that stops mid-run leaves a private file with unencrypted rows until the next snapshot or recovery deletes it.
