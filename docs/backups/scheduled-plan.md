# Implementing scheduled backups

```mermaid
flowchart LR
    Timer[Due time or foreground entry] --> Runs
    Manual[Back up now] --> Runs[One writer per destination]
    Runs --> Read[LibraryDatabase.read]
    Read --> Snapshot[Bounded snapshot]
    Snapshot --> Encoder[Renkan encoder]
    Encoder --> Files[Desktop folder or Android document tree]
    Files --> Check[Renkan decoder and integrity checks]
    Check -->|Scheduled read-back| Status[Local run records and status]
    Status --> Prune[Retention for this schedule]
    Prune --> Files
    Check -->|Folder scan| Choice[Recovery choice]
    Choice --> Write[LibraryDatabase.write]
```

[ADR 0022](../adr/0022-scheduled-backups-in-a-renkan-format.md) defines what survives. Resolve the container, privacy and disconnected identity questions before freezing the first fixtures. Keep each change internal until recovery works within measured limits.

## Call paths

The paths below show where the proposed work meets existing code. Brackets mark new work.

```text
[Manual request or due run] -> [serialize by destination]
    -> ResourceBudget.tryReserve -> LibraryDatabase.read -> [portable rows]
    -> [after commit, encode and close] -> [reopen and verify]
    -> [publish and verify final file] -> [record success] -> [prune]

[Recovery] -> PickedBackup.read -> [private copy, verify and confirm]
    -> LibraryController.RestoreListing.write -> LibraryDatabase.write
        -> [check receipt] -> SqlImportReader.isFresh -> [restore rows and receipt]
    -> [unknown result] -> LibraryDatabase.read -> [retry receipt lookup only]
```

Use the existing test boundaries for the new cases.

```text
[Storage round trip] -> libraryTest -> withLibrary -> LibraryDatabase.read
    -> [encode, decode, recover and reopen] -> withRawConnection -> [compare stored facts]
[Interruption test] -> killChildWhenReady -> [child reaches READY_TO_BE_KILLED]
    -> [restart with the same folder] -> [check files and status]
[Grant test] -> [device picker] -> AndroidGrants.held
    -> [restart or library action] -> LibraryController.settle -> AndroidGrants.held
```

## Changes in order

1. **Format and snapshot.** Put the encoder, decoder and storage queries in `commonMain`. In `commonTest`, round-trip each record and decode frozen versions. Reject future versions, bad references, altered bytes, truncation and trailing data. In `jvmAndIosTest`, race a save with the snapshot. All facts must come from one commit. Prove a new unclassified column fails the inventory test.
2. **Verified writer.** Add shared stream handling in `jvmAndAndroidMain` and a desktop destination in `jvmMain`. Test with and without atomic publication. Inject a short write, full disk, failed close and revoked access during output and read-back. Race a manual run with a scheduled one. In `jvmTest`, follow [RestoreProcessTest](../../shared/src/jvmTest/kotlin/app/renkan/backup/RestoreProcessTest.kt) and kill before writing, during output and after verification on either side of publication. After restart the previous good file must open, and the result must explain any failure or recovered success.
3. **Retention.** Run past the count with another schedule, manual and protected copies, lookalike names and a replaced file. Kill between deletions. Restart, check the cleanup notice and retry. Assert the exact surviving run numbers and unchanged bytes of every protected file. Corrupt the newest and prove pruning protects the fallback.
4. **Recovery.** Discover files with no local records. Damage the newest copy. Check that recovery names the damage and offers the two preceding intact copies in order. Test refusal after a concurrent add. Kill before and after commit to check rollback and receipt recovery. Reopen a restored library and compare every portable field against the original, including earlier completions, unequal resume and furthest positions, cleared claims and hidden, removed and nonmember titles. Verify no grant or connection appears. Cover any new schema step in `LibraryMigrationTest` and `LibrarySchemaTest`.
5. **Desktop scheduling and status.** Use a controllable clock and explicit barriers for missed runs, competing windows, restart and shutdown. Check the last success and the reason for a later failure together. Measure each operation with a reader open and test refusal just beyond each limit. Enable desktop only after a real folder passes the write, restart and recovery cases.
6. **Android access and scheduling.** Extend ownership checks before wiring the picker. Exercise shared and distinct trees, replacement, disabling, failed commits, restart and revocation on a device. Repeat the writer and recovery cases with a provider without reliable rename. Keep [PickedUriTest.readingKeepsNoLastingAccess](../../shared/src/androidDeviceTest/kotlin/app/renkan/backup/PickedUriTest.kt) passing. Enable only after device capacity and grant checks pass.
