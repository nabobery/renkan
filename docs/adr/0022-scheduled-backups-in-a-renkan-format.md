# ADR 0022: Scheduled backups in a Renkan format

## Status

Accepted on desktop, with unencrypted copies only. Encrypted copies on the desktop wait for device-local secret storage. Proposed for Android and iOS.

## Context

A person who loses a device needs to recover the library without the original installation. The device that wrote the backup may have stopped halfway through a copy.

A chapter can be marked read without a saved place. Reading it again can move the saved place back while the furthest point stays put. Marking it unread starts a new generation and keeps earlier completions ([ADR 0006](./0006-reading-progress-generations-and-completion.md)). The read flag and last page in a Mihon or Komikku backup can't express those facts. Use those formats only for exports the person asks for.

## Decision

### What a copy holds

Write one self-contained, versioned Renkan file per run. A copy needs neither an earlier file nor the schedule's records to prove it is complete. Copying the SQLite file would also copy device access and source configuration.

Keep the following facts together. The table names come from [LibrarySchema.kt](../../shared/src/commonMain/kotlin/app/renkan/library/storage/LibrarySchema.kt).

| Records | What must survive recovery |
| --- | --- |
| Series, editions and chapters | Renkan IDs, relationships, titles, numbers, translations and order. Keep favorites, removal times, membership, hidden categories and assignments, even for titles only browsed or since removed. |
| `manifest_revision` and `page` | Every revision, its chapter, order and publication date, page IDs and order, recorded digests, sizes, orientations and failures. Keep the revision a place or completion names even when another is current. |
| `reading_progress` | Whether a row exists, the unread generation, revision, resume page and offset, mode and direction, and the separate furthest page and offset. |
| `chapter_completion`, `chapter_bookmark` and `reading_history` | Every completed generation with its revision, the bookmark and the last reading time per chapter. Preserve the order of equal times. Infer none of these from another. |
| Remote and imported titles | Keep separate origins, chapter listings and order, links, membership as stated and as it stands now, and original category assignments apart from current ones. Keep imported read and bookmark flags, last page, generation, reading time and duration apart from Renkan's own facts. Preserve missing values, explicit zeros, units and number bits. |
| Import receipts | Always keep every receipt, including its groups and counts, in `import_commit.sequence` order. The clock can go back. |

Keep a cleared claim cleared. Never turn a claim into a completion, move a place to the latest revision, or record a new reading event during recovery. Keep hidden titles out of messages and counts of visible titles.

Leave notes and saved searches out by default. Include each group only when the person chooses it. Keep restored searches inactive, including searches that were live on the original device. Omitting a group leaves the original import receipts intact.

Exclude `local_file_binding`, device paths, document URIs, grants, credentials, source keys, cookies, server configuration, site approvals, extensions and their stores. Keep destinations, schedules and run records on this device. Include no chapter files, images or caches. Restoring the relationships gives no access to files or sources.

With each schema change, classify every new table and column as portable, local or derived. Test that inventory against the actual schema alongside `LibrarySchemaTest`. Fail on an unclassified column. For each portable change, test that a populated library comes back whole, including after an upgrade. For exclusions, check the bytes with distinct private values in the fixture.

### Disconnected origins

[ADR 0021](./0021-linking-imported-titles.md) matches exact keys that can contain private server addresses. The current tables for remote and imported chapters require those keys. Store origins in separate disconnected records with opaque IDs. Preserve which titles and chapters share an origin and which belong to different collections or source instances. Keep each claim with its chapter. Never invent a key to satisfy a constraint or discard a claim because its key is absent.

Reconnecting requires the person to confirm an explicit match. A matching title or an existing source on the new device gives no permission to reconnect.

### Format and privacy

Write one uncompressed stream of length-delimited records. A header identifies Renkan and gives the format version, copy ID and creation time. Scheduled copies also carry a schedule ID and increasing run number. A required final record gives the counts by kind, preceding byte length and SHA-256 of all preceding bytes, including the header. Require exact counts, length, digest and end of file. A file cut between records must fail too.

Copies are unencrypted by default. Before the person sets up the first schedule, warn them in plain words.

> Anyone with an unencrypted copy can read your library, including hidden titles and reading history.

Offer encryption with a recovery secret that works on a new device. Keep the secret out of the file and messages. If encryption was chosen and the run can't encrypt the copy, fail the run. Never fall back to writing an unencrypted copy.

Bound lengths, counts and total bytes before allocation. Refuse duplicate identities, invalid values, broken references and a place on a page of another revision. Use the same checks on read-back and recovery. A checksum detects damage. It gives no authority to trust the writer or delete a file.

Version the format independently of `LibrarySchema.VERSION` and the import adapter. Change the version when a record or its meaning changes. Keep a reader and frozen files for each released version. Map an older file's absent facts to their documented original meaning. Refuse unsupported versions and unknown records without importing a subset or trying another decoder. [BackupFile.decode](../../shared/src/jvmAndAndroidMain/kotlin/app/renkan/backup/BackupFile.kt) currently routes other input after markup and Aidoku checks to the Android decoder. Give Renkan recovery its own entry point.

### One consistent read

Reserve space first. Read the portable rows in one [LibraryDatabase.read](../../shared/src/commonMain/kotlin/app/renkan/library/storage/LibraryDatabase.kt) transaction. Use a dedicated storage query. In [SqlLibraryTransaction.kt](../../shared/src/commonMain/kotlin/app/renkan/library/storage/SqlLibraryTransaction.kt), `readingHistory` limits results and skips removed editions, and `readingProgress` checks completion only in the current generation.

A save that commits later belongs to a later copy. Never ask the reader to save unsettled movement. Other saves wait on the one connection, so end the read before encoding for a destination, opening a destination or checking a file. Keep archive, provider and network access outside every database transaction. If the snapshot won't fit, fail the run without dropping rows.

#### Staging a large snapshot

The Android code, which doesn't schedule copies yet, holds the snapshot in memory within its limits. The desktop doesn't. During the same single read, it encodes each row as the copy will hold it, checks it against the rows before it and the limits, and appends it to a private file in a staging directory among the app's own data on this device. The read lasts as long as reading, checking and staging every row, and saves wait that long. [The desktop measurements](../capacity/scheduled-copies.md) record that wait. The read writes only to that private file, never to the copy folder, a provider or the network. A row or byte limit reached during the read, or a full disk under the app's data, ends it and the run before anything reaches the copy folder, and the run reports a full disk as such.

The staged file holds the library's portable rows unencrypted, so keep it with the app's own data, outside any folder the person chose. Delete it when the run ends, fails or is cancelled. Name each staged file after the process that wrote it. Before each snapshot or recovery, delete any staged file that a stopped process left in that directory, and leave files that a running instance still writes. Never publish, keep or recover from a staged snapshot.

Check copies while they stream. Keep each identity and the position of the row it names, as two numbers when it is a lowercase UUID, and nothing else of the rows. Other identities stay as text. Keep category names and saved-search names only as 128-bit fingerprints, so that a repeated name is still found; two different names that share one refuse the copy rather than change it. That memory grows with the rows by up to about a hundred bytes for each page, bounded by the row limit. Read-back, folder scans and pruning keep no rows.

### Destinations

- On macOS, Windows and Linux, remember the chosen folder locally. Keep it separate from the temporary copies in [Main.kt](../../desktopApp/src/main/kotlin/app/renkan/desktop/Main.kt). Start with desktop.
- On Android, keep one-off backup picks temporary, as in [AndroidChapterPicker.backupsFrom](../../androidApp/src/main/kotlin/app/renkan/android/AndroidChapterPicker.kt). A schedule needs persisted read and write access to its chosen tree. Keep system backup disabled.
- On iOS, [RenkanViewController](../../shared/src/iosMain/kotlin/app/renkan/ui/RenkanViewController.kt) opens `RenkanApp()` without a library or picker. Defer scheduling until the app can open a library and retain access to a chosen destination.

[AndroidGrants.held](../../androidApp/src/main/kotlin/app/renkan/android/AndroidDocuments.kt) sees every persisted read grant. [LibraryController.settle](../../shared/src/jvmAndAndroidMain/kotlin/app/renkan/library/LibraryController.kt) releases reads absent from committed file bindings, including at start. That would take away a schedule's read access.

Before enabling Android, reconcile all owners by URI and access mode. Serialize acquisition, replacement and removal with reconciliation. Protect a pending choice until its outcome is known. Keep the old destination until the new one commits. Release only modes no binding, schedule or active run needs. If ownership can't be read, keep access and check again. Verify this on a device across restart, failed picks and revocation.

### Writing and keeping copies

Offer a daily schedule. Keep the chosen interval, retention count, next due time and last successful run locally. Runs are best effort. On foreground entry, check whether a run is overdue. Make one catch-up copy however many intervals were missed. Serialize manual and scheduled writes to the same destination through pruning. Recheck the schedule and destination after waiting.

The minimum retention count is 2 so a fallback remains if the newest copy breaks. Reject smaller counts when setting up or changing a schedule. If the stored count is invalid, skip pruning and report the problem.

1. Record the attempt and its intended destination locally before writing. If that fails, stop and report it. Allocate a unique name and create a new file exclusively. Never replace a file or delete one to make room.
2. Close the output, reopen it and verify the whole file against the intended copy ID, counts, length and digest. Where atomic publication without replacement is available, write beside the final file, verify, publish atomically and check the published file. Otherwise write directly to the unique destination. Its name or presence proves nothing.
3. Only after successful read-back at the final destination, record success and ownership locally. Keep the last success and time apart from the latest attempt and its result.
4. Keep the newest verified copies of this schedule in run order, up to the chosen count. Before each deletion, verify that the full count of newer intact copies will remain, always at least two. Delete an older copy only when its destination, file identity, run and digest still match the local record and it hasn't been marked to keep. Leave manual copies, other schedules, replacements and uncertain files alone. If safe deletion can't be established, keep the extra files and say why.

On restart, reconcile unfinished attempts before another run. Verify the exact published copy again before accepting a success lost after verification. Report the interruption even when the copy was recovered. Leave earlier copies alone if verification fails. If pruning stopped, keep the success, report incomplete cleanup and recompute the candidates before resuming. Never replay a list of deletions.

Report short output, insufficient space, lost access, failed verification and interruption in fixed words. Offer another folder or renewed access when needed. If even status can't be saved, show the failure while open and report any unresolved attempt on restart. Never include provider errors, paths or library contents.

### Recovery

On a fresh install, an encrypted copy needs only the file and its recovery secret. Decrypt and verify it before offering it as intact. If the secret is missing or wrong, offer another attempt without showing library contents or writing to the library.

Check the chosen folder independently of local records. Group copies by schedule so that two devices with overlapping run numbers stay separate. Within a schedule, offer the newest intact supported copy by run number and identify the next intact fallback by date and run number. Count files that failed by reason, because a file whose header can't be read can't be trusted to name its schedule or run, and say that they may include newer copies. Say when no fallback exists. Distinguish unreadable and unsupported files from corrupt ones. Never prune during discovery. A fresh install inherits no deletion rights. Confirm the choice against the exact bytes checked, using a bounded private copy. On the desktop, the private copy is a file in the same staging directory, written while the chosen file is read and checked whole. The recovery transaction reads only that private copy, never the chosen folder, inserts each row as it arrives, and checks the digest and every row again before committing. The private copy is deleted afterwards, whatever the outcome, and a copy left by a stopped process is deleted before the next recovery.

Android wires `BackupController` in [RenkanApplication.kt](../../androidApp/src/main/kotlin/app/renkan/android/RenkanApplication.kt), which only checks other apps' backups. The desktop's `Main.kt` wires restore and merge of other apps' backups and, separately, the scheduled copies and recovery this decision describes. The internal [RestoreController](../../shared/src/jvmAndAndroidMain/kotlin/app/renkan/backup/RestoreController.kt) prepares a fresh import or starts `MergeRun` with a merge policy. Neither mapping can restore native reading state.

Use a separate whole-library write. Follow [ADR 0019](./0019-imported-titles-without-pages.md) and [ADR 0020](./0020-merging-a-backup-into-a-collection.md) for admission and lost acknowledgements. Check [SqlImportReader.isFresh](../../shared/src/commonMain/kotlin/app/renkan/library/storage/SqlImportStorage.kt) before preparing and again inside `LibraryDatabase.write`. Any series, edition, category or import collection prevents a new recovery. Leave existing repositories, extensions and configured sources alone.

Write and check all rows and a recovery receipt in that transaction. Compare the rows read back with the rows written by a digest of their encoding, so that neither is held in memory. Roll back on any mismatch. Look up the exact attempt and file digest before testing emptiness on retry. If the commit result is unknown, retry only the receipt read. Refresh the listing separately. Never merge a Renkan copy or silently replace a library.

[PreviewLimits.within](../../shared/src/jvmAndAndroidMain/kotlin/app/renkan/backup/PreviewLimits.kt) sizes other apps' backups. The [capacity measurements](../capacity/restore-and-merge.md) don't establish what fits here. Share the available heap through [ResourceBudget](../../shared/src/jvmAndAndroidMain/kotlin/app/renkan/reader/ResourceBudget.kt) so overlapping work can't reserve it twice. Hold reservations until cleanup. Measure snapshot, verification and recovery separately, including competing saves, staging, database growth, rollback and listing refresh. Recheck capacity before writing. Refuse if required checks are unavailable.

## Consequences

Recovery restores reading facts offline. Reading the pages again needs fresh access. Today's `LibraryController.relink` needs an existing binding and `SqlLibraryWriter.linkChapter` refuses a chapter with revisions. Neither reconnects a restored chapter with revisions and no binding. Automatic reconnection, synchronization, merging, exports to other apps and exact-time background execution are outside this decision.

See the [implementation plan](../backups/scheduled-plan.md).
