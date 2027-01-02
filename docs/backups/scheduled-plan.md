# Implementing scheduled backups

```mermaid
flowchart LR
    Timer[Due time or foreground entry] --> Runs
    Manual[Back up now] --> Runs[One writer per destination]
    Runs --> Read[LibraryDatabase.read]
    Read --> Snapshot[Bounded snapshot]
    Snapshot --> Encoder[Renkan encoder and optional encryption]
    Encoder --> Files[Desktop folder or Android document tree]
    Files --> Check[Decrypt if needed, decode and verify]
    Check -->|Scheduled read-back| Status[Local run records and status]
    Status --> Prune[Retention for this schedule]
    Prune --> Files
    Check -->|Folder scan| Choice[Recovery choice]
    Choice --> Write[LibraryDatabase.write]
```

[ADR 0022](../adr/0022-scheduled-backups-in-a-renkan-format.md) defines what survives. Keep each change internal until recovery works within measured limits.

## Call paths

The paths below show where the proposed work meets existing code. Brackets mark new work.

```text
[Manual request or due run] -> [serialize by destination]
    -> ResourceBudget.tryReserve -> LibraryDatabase.read -> [portable rows]
    -> [after commit, encode, encrypt if chosen and close] -> [reopen and verify]
    -> [publish and verify final file] -> [record success] -> [prune]

[Recovery] -> PickedBackup.read -> [private copy, decrypt if needed, verify and confirm]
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

1. **Format and snapshot.** Put the encoder, decoder and storage queries in `commonMain`. In `commonTest`, round-trip length-delimited records and decode frozen versions. Reject future versions, broken references, SHA-256 mismatches, truncation and trailing data. In `jvmAndIosTest`, race a save with the snapshot. All facts must come from one commit. Prove a new unclassified column fails the inventory test.
2. **Portable data.** Check all four combinations of notes and saved searches, starting with both absent. Inspect the bytes for excluded values. Preserve every receipt in commit order even when timestamps run backwards. Round-trip opaque IDs for two identically named titles from different sources and several chapters sharing one origin. Keep the relationships and claims distinct without exposing source keys or addresses.
3. **Optional encryption.** Test that a default copy opens without a secret. Opt in, verify the encrypted output by reopening it and check that neither private text nor the secret appears in the file. Force encryption to fail and confirm that no plaintext copy is written.
4. **Verified writer.** Add shared stream handling in `jvmAndAndroidMain` and a desktop destination in `jvmMain`. Test with and without atomic publication. Inject a short write, full disk, failed close and revoked access during output and read-back. Race a manual run with a scheduled one. In `jvmTest`, follow [RestoreProcessTest](../../shared/src/jvmTest/kotlin/app/renkan/backup/RestoreProcessTest.kt) and kill before writing, during output and after verification on either side of publication. After restart the previous good file must open, and the result must explain any failure or recovered success.
5. **Retention.** Reject counts below two on creation and edit. Verify that pruning with an invalid stored count deletes nothing. Run past counts of two and three with another schedule, manual and protected copies, lookalike names and a replaced file. Kill between deletions. Restart, check the cleanup notice and retry. Assert the exact surviving run numbers and unchanged bytes of every protected file. Corrupt the newest and prove pruning protects the fallback.
6. **Recovery.** On a fresh install, try opening an encrypted copy without a secret and then with the wrong secret. Neither attempt may reveal contents or change the library. Recover with the right secret and no original device state. With three copies, damage the newest and check that recovery explains the damage and offers the other two in order. Test refusal after a concurrent add. Kill before and after commit to check rollback and receipt recovery. Reopen the library and compare every portable field, including earlier completions, unequal resume and furthest positions, cleared claims, hidden titles, removed titles and nonmembers. Restored searches must stay inactive.
7. **Explicit reconnection.** Restore disconnected records beside a configured source. Verify that no grant or connection appears automatically. Cancel a match, then confirm one. Only the selected origin reconnects, with the same IDs, relationships and claims. Cover schema changes in `LibraryMigrationTest` and `LibrarySchemaTest` as they land.
8. **Desktop scheduling and status.** Verify the warning about access to hidden titles and history before the first schedule. Check that encryption, notes and saved searches start off. Use a controllable clock to miss several daily runs and confirm that competing windows trigger only one catch-up run on foreground entry. Use a barrier to shut down during a run. Check that the last success and a later failure survive restart. Measure each operation with a reader open and test refusal just beyond each limit. Enable desktop only after a real folder passes the write, restart and recovery cases.
9. **Android access and scheduling.** Extend ownership checks before wiring the picker. Exercise shared and distinct trees, replacement, disabling, failed commits, restart and revocation on a device. Repeat the scheduling, privacy, writer and recovery cases with a provider without reliable rename. Keep [PickedUriTest.readingKeepsNoLastingAccess](../../shared/src/androidDeviceTest/kotlin/app/renkan/backup/PickedUriTest.kt) passing. Enable only after device capacity and grant checks pass. [Android scheduled backups](./android-schedule.md) describes the wiring and the gates that remain.
