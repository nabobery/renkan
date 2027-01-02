# Backup comparisons

On 21 December 2026, Renkan [8a90664](https://github.com/nabobery/renkan/commit/8a906643642320fda473dc6dc18d57135bda2e2d) decoded 16 Android backups and refused the truncated one on both the desktop JVM and the Android host. Both also decoded three files from Aidoku's backup code. The reference apps wrote the Android re-exports in this run. [Separate checks](#checks-on-other-revisions) cover Renkan exports, pickers and an Android emulator.

No row has a full app pass. **Partial** records a step that ran. **Blocked** means the main action is unavailable.

At this revision [desktop](../desktopApp/src/main/kotlin/app/renkan/desktop/Main.kt) and [Android](../androidApp/src/main/kotlin/app/renkan/android/MainActivity.kt) both offer a backup preview. Neither launcher offers [restore or merge](https://github.com/nabobery/renkan/issues/49), scheduling or recovery. The host tests do not cover [phone capacity measurements](https://github.com/nabobery/renkan/issues/47) or [on-device picker checks](https://github.com/nabobery/renkan/issues/48).

| Case | Result | What Renkan checked | What remains |
| --- | --- | --- | --- |
| B01.1 | Partial | [Modern and legacy inputs](#android-inputs) decoded separately. Mihon and Komikku also restored a [modern sample from Renkan](#android-export). | Repeat with an expanded library through the app's restore and [export](https://github.com/nabobery/renkan/issues/52) actions once available. Legacy output still needs a writer and a separate round trip. |
| B01.2 | Blocked | The decoder counted omitted settings without exposing a test secret in its report. Preview excluded generated tracker links. | Selective export of settings and tracker links falls outside #52. Test both choices with dummy values and check that no credentials leave the app. |
| B02.1 | Partial | The expanded Komikku files kept a hidden category and search filters in separate fresh restores. Three missing names in its re-export resolved using prior labels in memory. | With #49, preview the second import into the same library. Check the names there, then merge and recheck the names, hidden category and filters. |
| B02.2 | Blocked | Preview marked every generated feed and merged entry unsupported even when selected. The app samples lack both. | Komikku needs samples and export choices for feeds, merges and groups beyond #52. Compare each choice on and off and check that the preview explains every loss before import. |
| B03.1 | Partial | A named synthetic `.aib` passed the [Aidoku 0.5 lifecycle check](#aidoku-export) on macOS. No Aidoku 0.9.1 app was available for a simulator restore of the library export. [App previews](adr/0017-offline-aidoku-backup-decoding.md) still exclude Aidoku backups. | Repeat the [full lifecycle](https://github.com/nabobery/renkan/issues/53) with a release build on a physical device. Check lists, servers and user settings locally with sensitive settings off and on. |
| B03.2 | Partial | JSON and binary property lists preserved the [tested dates and identities](#aidoku-inputs). Renkan decoded its own [library export](#aidoku-export) with the dates and identities it wrote. | Repeat date and missing-field checks with release exports from a physical device under #53. |
| B04.1 | Partial | [Desktop](#scheduled-backups-and-recovery) kept the requested copies and recovered the latest intact one. The [Android emulator and phone](#android-folder-access) recovered the latest complete copy and kept extra copies. | Once [scheduling](https://github.com/nabobery/renkan/issues/54) is available in the app, repeat across restart with measured limits. Check the in-app warning when safe deletion is unavailable. |
| B04.2 | Partial | The in-memory planner kept a reset. Separate SQLite tests found no changes to apply on replay. A [desktop test](#restore-and-preview) combined restore and merge. | After #49, restore fresh, make newer edits, reset a chapter, merge an older file and replay it. Check for duplicate chapters, any reversal of the reset and any tracker posts. |
| B04.3 | Partial | Withdrawing during review wrote nothing. Leaving during a write let it finish once. | With #49, select one group, cancel during preparation, verify nothing changed and retry to completion. Compare every unselected group before and after. |
| B04.4 | Partial | The Android decoder returned `CompressedTruncated` for `cut`, with and without an app choice. [Other cuts](#truncated-files) depend on the format. | Through #49 and #53, try truncated Android and Aidoku files and verify that refusal leaves the library and receipts unchanged. |

## Android inputs

- **Modern**. [PinnedBackupsTest](../shared/src/jvmAndAndroidTest/kotlin/app/renkan/backup/PinnedBackupsTest.kt) compared the expanded Mihon 0.21.3 and Komikku 1.14.2 `.tachibk` files with each app's own re-export. Each had seven titles including one outside the library, 20 chapters, two bookmarks and two categories. Mihon's files matched byte for byte. Komikku's differed in three source names, change times and versions.
- **Legacy**. The same test decoded TachiyomiSY 1.7.0 `.proto.gz` exports with history on, off and on again. The two exports with history matched byte for byte. Turning history off changed only the decoded history. Both titles kept their local source, category and default library membership. One chapter recorded last page index 1, the second page. This covers one fork.
- **SQLite**. [PinnedSearchRestoreTest](../shared/src/jvmTest/kotlin/app/renkan/backup/PinnedSearchRestoreTest.kt) reopened a separate database for each expanded modern input and compared source and title keys, chapter read flags, bookmarks and last pages. A separate restore with saved searches selected compared Komikku's search name, query, filters and source with the file.

Two tests used generated Android records on both targets. [AndroidBackupDecoderTest](../shared/src/commonTest/kotlin/app/renkan/backup/AndroidBackupDecoderTest.kt) checked date units, viewer and chapter flags, and the omission of settings. [RestoreDecisionsTest](../shared/src/commonTest/kotlin/app/renkan/backup/RestoreDecisionsTest.kt) checked exclusions with unsupported groups selected and cleared.

## Aidoku inputs

[PinnedAidokuBackupsTest](../shared/src/jvmAndAndroidTest/kotlin/app/renkan/backup/PinnedAidokuBackupsTest.kt) read files a Mac program made with Aidoku's backup code. All three files had six titles, five chapters and two unknown last-read times. The test compared upload, last-read and opened times in the 0.4.3 JSON file and the binary copy made when 0.5 renamed it. The decoder treated the library and history locks as unknown in all three files, including the separate 0.5 binary export.

With generated files, [AidokuBackupDecoderTest](../shared/src/commonTest/kotlin/app/renkan/backup/AidokuBackupDecoderTest.kt) distinguished missing tables from empty ones and read the same last-read time from both date formats. [AidokuLockTest](../shared/src/commonTest/kotlin/app/renkan/backup/AidokuLockTest.kt) checked that missing settings leave both locks unknown.

## Truncated files

A separate byte comparison confirmed that `cut` contains the first 88 bytes of the 177-byte `instances` file.

[BackupControllerTest](../shared/src/jvmAndAndroidTest/kotlin/app/renkan/backup/BackupControllerTest.kt) refused generated gzip files with missing trailer bytes. Raw Protobuf cut between records still produced a preview when the provider gave no size. Reporting the original size exposed the short copy. [AidokuDocumentTest](../shared/src/commonTest/kotlin/app/renkan/backup/AidokuDocumentTest.kt) rejected every incomplete prefix of a generated JSON sample starting at one byte and of a binary sample starting at eight bytes.

[RenkanFormatTest](../shared/src/commonTest/kotlin/app/renkan/backup/RenkanFormatTest.kt) rejected every incomplete prefix of a small Renkan copy, including the empty file. This checks the format reader alone.

## Scheduled backups and recovery

These JVM tests used simulated days and test limits. They called the backup and storage code directly.

- [RenkanFolderTest](../shared/src/jvmTest/kotlin/app/renkan/backup/RenkanFolderTest.kt) kept scheduled runs 5 and 4 at a limit of two. The manual copy and another schedule's copy survived. [DesktopScheduleTest](../shared/src/jvmTest/kotlin/app/renkan/backup/DesktopScheduleTest.kt) saw one catch-up across two windows. Unknown or insufficient space blocked later writes without changing the last success.
- [RenkanRecoveryTest](../shared/src/jvmTest/kotlin/app/renkan/backup/RenkanRecoveryTest.kt) kept encrypted runs 5, 4 and 3. After the test damaged run 5, a scan with a fresh journal and the exported recovery secret found runs 4 and 3 in order. The test restored run 4 into an empty library. The entire snapshot matched after reopening. A separate [reconnection test](../shared/src/jvmAndIosTest/kotlin/app/renkan/library/storage/ReconnectionTest.kt) linked only the confirmed edition to its source and preserved its bookmark.
- [TreeScheduleTest](../shared/src/jvmTest/kotlin/app/renkan/backup/TreeScheduleTest.kt) used a simulated Android document provider. With deletion enabled, four encrypted runs left copies 4 and 3. After damage to 4, a fresh library recovered 3 and matched its snapshot. With deletion disabled, the scheduler kept three copies at a limit of two and reported `CleanupIncomplete`.

## Merge checks

These tests used generated records on the JVM. They did not monitor tracker traffic.

[MergeReadingTest](../shared/src/commonTest/kotlin/app/renkan/backup/MergeReadingTest.kt) checked that a reset chapter kept its local state even when the incoming claim was selected. [MergeStorageTest](../shared/src/jvmAndIosTest/kotlin/app/renkan/library/storage/MergeStorageTest.kt) compared database rows for all 31 nonempty group selections and planned a replay after each write. [MergeWriteTest](../shared/src/jvmTest/kotlin/app/renkan/backup/MergeWriteTest.kt) exercised withdrawal during review and departure during a write. [ADR 0020](adr/0020-merging-a-backup-into-a-collection.md) requires a promised merge to finish.

## Checks on other revisions

Each link below identifies the revision used for that check. These results are separate from the test counts for `8a90664`.

### Android export

For B01.1, [the recipient checks at 69f8d34](https://github.com/nabobery/renkan/blob/69f8d3407afce8e26eb67715c555385c84a43b1e/docs/adr/0023-android-backup-export.md#recipient-checks) used one title and one chapter on an offline Android 16 emulator. Mihon 0.21.3 and Komikku 1.14.2 restored the writer's output and made new backups. Both kept favourite membership, source ID, title and chapter keys, add date, chapter and viewer flags, bookmark, category assignment and last page. Both renumbered the category from 1 to 0. Komikku dropped the uninstalled source's label.

Repeating the import in Komikku left one saved search with filters `[]`. An older add date then replaced the newer one. When the next file omitted the date, Komikku's re-export omitted it too. The writer had no export screen. This check did not exercise the expanded library in B02.1.

### Aidoku export

For B03.1 and B03.2, [the writer at 2ffdde1](https://github.com/nabobery/renkan/blob/2ffdde183d830adb4b269409446b37b6f96dcf15/docs/building.md#common-tasks) created a named JSON backup. A Mac harness running Aidoku 0.5 code renamed a disposable copy, imported it beside a file of the same name and restored it into in-memory Core Data. The harness read the rows after resetting the context. Renkan decoded the binary re-export. Two title IDs, three chapter IDs, one category, both history positions, completion flags and fractional reading dates matched. Deleting the test copies left the original and the other file intact.

The harness used substitutes for database queries, file locations and updates. Neither file contained settings. For B04.4, Aidoku's loader also rejected a copy missing its last byte.

[AidokuExportSampleTest](../shared/src/jvmTest/kotlin/app/renkan/backup/AidokuExportSampleTest.kt) exports a synthetic library from SQLite and decodes the file with Renkan's own decoder. Titles, source and title keys, library membership, add dates, categories, chapter order and numbers, completion, pages counted from 1 and last-read dates matched what was written. A page past 16 bits kept its history row without `progress`. Bookmarks, reading time, the source label and a title with no reading state left nothing in the file, as [ADR 0024](adr/0024-aidoku-backup-export.md) intends. Set `RENKAN_EXPORT_SAMPLES=1` to keep both files under `shared/build/export/`. No Aidoku app read these files. On 1 January 2027 the Mac had Xcode 26.2 and no Aidoku app, IPA or build. [Aidoku 0.9.1's nightly workflow](https://github.com/Aidoku/Aidoku/blob/v0.9.1/.github/workflows/nightly.yml) runs on an `xcode-27` image, and no build of the unmodified app was tried.

### Restore and preview

For B04.2, [PickedPathTest at 80dba93](https://github.com/nabobery/renkan/blob/80dba93e24a49011e4fd72642b126f6571db2947/shared/src/jvmTest/kotlin/app/renkan/backup/PickedPathTest.kt) restored one title and merged a second into the same collection. It used a simulated desktop dialog, test limits, real files and SQLite. It did not merge over newer reading progress.

For B04.4, [PickedBackupPreviewTest at f38806d](https://github.com/nabobery/renkan/blob/f38806d312a75ddc1c348735279cba682e78939a/shared/src/androidDeviceTest/kotlin/app/renkan/backup/PickedBackupPreviewTest.kt) distinguished a short transfer from an unreadable file missing its final byte on an Android emulator. The test stopped at preview.

### Android folder access

For B04.1, [TreeScheduleDeviceTest at 1e6b0c2](https://github.com/nabobery/renkan/blob/1e6b0c2e9a43f725b3e1460d2a328249736685ca/shared/src/androidDeviceTest/kotlin/app/renkan/backup/TreeScheduleDeviceTest.kt) used the system picker and primary storage on an Android API 36 emulator. Five simulated days triggered one catch-up. With retention set to two, the scheduler kept all three encrypted copies and reported `CleanupIncomplete`. The [Android adapter](../shared/src/androidMain/kotlin/app/renkan/backup/AndroidTreeDocuments.kt) cannot guarantee that a document is unchanged at deletion time, so it leaves extra copies in place.

Releasing write access blocked the next run and preserved the last success. With a fresh journal and the recovery secret, Renkan restored run 3 into empty SQLite storage. All eight snapshot rows matched. Retrying without read access or the secret returned the stored receipt.

The [phone trials](capacity/android-scheduled-copies.md#phone-results) verified encrypted recovery, manual cleanup at the folder limit, lost write access and recovery after a force-stop during a write. Low space was simulated at the preflight check. The Android launcher still leaves scheduling and recovery off.

## Reproduce the host checks

Run at `8a90664` with Temurin 21 and cached dependencies. Set `ROOT` to the Android fixture directory and `ANDROID_LIST` and `AIDOKU_LIST` to absolute paths to the two [fixture lists](building.md#common-tasks). The files and lists are private. The tests verify the roles and SHA-256 hashes against the lists. Without the properties the replay tests can return successfully without reading a file. [CI](../.github/workflows/ci.yml) omits them.

```sh
./gradlew --offline --max-workers=2 --no-daemon \
	-Prenkan.backupDirectory="$ROOT" -Prenkan.backupList="$ANDROID_LIST" \
	-Prenkan.aidokuBackupList="$AIDOKU_LIST" \
	:shared:jvmTest --tests 'app.renkan.backup.Pinned*Test' --tests 'app.renkan.backup.AidokuLockTest' \
	--tests 'app.renkan.backup.*BackupDecoderTest' --tests 'app.renkan.backup.RestoreDecisionsTest' \
	--tests 'app.renkan.backup.BackupControllerTest' --tests 'app.renkan.backup.AidokuDocumentTest' \
	--tests 'app.renkan.backup.MergeWriteTest' --tests 'app.renkan.backup.MergeReadingTest' \
	--tests 'app.renkan.library.storage.MergeStorageTest' \
	--tests 'app.renkan.backup.Renkan*Test' --tests 'app.renkan.backup.DesktopScheduleTest' \
	--tests 'app.renkan.backup.TreeScheduleTest' --tests 'app.renkan.backup.TreeAccessTest' \
	--tests 'app.renkan.library.storage.Backup*Test' --tests 'app.renkan.library.storage.RecoveryStorageTest' \
	--tests 'app.renkan.library.storage.ReconnectionTest' \
	:shared:testAndroidHostTest --tests 'app.renkan.backup.Pinned*Test' --tests 'app.renkan.backup.AidokuLockTest' \
	--tests 'app.renkan.backup.*BackupDecoderTest' --tests 'app.renkan.backup.RestoreDecisionsTest' \
	--tests 'app.renkan.backup.BackupControllerTest' --tests 'app.renkan.backup.AidokuDocumentTest' \
	--tests 'app.renkan.backup.Renkan*Test'
```

On macOS with Temurin 21.0.13.1, 316 JVM tests and 160 Android host tests passed. Only the JVM ran `PinnedSearchRestoreTest`, the merge checks and the scheduling and recovery tests. This command runs no device or simulator tests.

Check the XML under `shared/build/test-results/jvmTest` and `shared/build/test-results/testAndroidHostTest` for `Pinned backups replayed: 16 decoded, 1 refused` on each target. Check for both `PinnedAidokuBackupsTest` cases on each target. Aidoku replay prints no success message. Check the captured output for `replay skipped` because a skipped replay still counts as a passing test.
