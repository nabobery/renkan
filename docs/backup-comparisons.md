# Backup comparisons

On 20 December 2026, Renkan [47ca244](https://github.com/nabobery/renkan/commit/47ca24418fd0feb09b43d4450acda48e6d926679) decoded 16 Android backups and refused the truncated one on both the desktop JVM and the Android host. Both also decoded three files from Aidoku's backup code. The reference apps wrote the Android re-exports. Renkan wrote none.

No row has a full app pass. **Partial** records a step that ran. **Blocked** means the main action is unavailable.

At this revision [desktop](../desktopApp/src/main/kotlin/app/renkan/desktop/Main.kt) and [Android](../androidApp/src/main/kotlin/app/renkan/android/MainActivity.kt) both offer a backup preview. Neither launcher offers [restore or merge](https://github.com/nabobery/renkan/issues/49). The host tests do not cover [phone capacity measurements](https://github.com/nabobery/renkan/issues/47) or [on-device picker checks](https://github.com/nabobery/renkan/issues/48).

| Case | Result | What Renkan checked | What remains |
| --- | --- | --- | --- |
| B01.1 | Partial | [Modern and legacy inputs](#android-inputs) decoded separately. Only the expanded modern libraries reached SQLite. | After #49 and [Android export](https://github.com/nabobery/renkan/issues/52), import Renkan's output into each target and compare favourites, sources, dates, flags, bookmarks, categories and last page. Legacy output needs a separate writer. |
| B01.2 | Blocked | The decoder counted omitted settings without exposing a test secret in its report. Preview excluded generated tracker links. | Selective export of settings and tracker links falls outside #52. Test both choices with dummy values and check that no credentials leave the app. |
| B02.1 | Partial | The expanded Komikku files kept a hidden category and search filters in separate fresh restores. Three missing names in its re-export resolved using prior labels in memory. | With #49, preview the second import into the same library. Check the names there, then merge and recheck the names, hidden category and filters. |
| B02.2 | Blocked | Preview marked every generated feed and merged entry unsupported even when selected. The app samples lack both. | Komikku needs samples and export choices for feeds, merges and groups beyond #52. Compare each choice on and off and check that the preview explains every loss before import. |
| B03.1 | Blocked | [App previews](adr/0017-offline-aidoku-backup-decoding.md) exclude Aidoku backups. | [Aidoku writing](https://github.com/nabobery/renkan/issues/53) and physical release samples are missing. Create, name, rename, import, restore, re-export and delete only an owned synthetic `.aib` copy. Check lists, servers and user settings locally with sensitive settings off and on. |
| B03.2 | Partial | JSON and binary property lists preserved the [tested dates and identities](#aidoku-inputs). | Repeat date and missing-field checks with release exports from a physical device under #53. |
| B04.1 | Blocked | This revision has no [scheduled backups](https://github.com/nabobery/renkan/issues/54). | Schedule more copies than the retention count, check which survive and recover the latest complete one. |
| B04.2 | Partial | The in-memory planner kept a reset. Separate SQLite tests found no changes to apply on replay. | After #49, restore fresh, make newer edits, reset a chapter, merge an older file and replay it. Check for duplicate chapters, any reversal of the reset and any tracker posts. |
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

## Merge checks

These tests used generated records on the JVM. They did not monitor tracker traffic.

[MergeReadingTest](../shared/src/commonTest/kotlin/app/renkan/backup/MergeReadingTest.kt) checked that a reset chapter kept its local state even when the incoming claim was selected. [MergeStorageTest](../shared/src/jvmAndIosTest/kotlin/app/renkan/library/storage/MergeStorageTest.kt) compared database rows for all 31 nonempty group selections and planned a replay after each write. [MergeWriteTest](../shared/src/jvmTest/kotlin/app/renkan/backup/MergeWriteTest.kt) exercised withdrawal during review and departure during a write. [ADR 0020](adr/0020-merging-a-backup-into-a-collection.md) requires a promised merge to finish.

## Reproduce the checks

Run at the revision above with Temurin 21 and cached dependencies. Set `ROOT` to the Android fixture directory and `ANDROID_LIST` and `AIDOKU_LIST` to absolute paths to the two [fixture lists](building.md#common-tasks). The files and lists are private. The tests verify the roles and SHA-256 hashes against the lists. Without the properties the replay tests can return successfully without reading a file. [CI](../.github/workflows/ci.yml) omits them.

```sh
./gradlew --offline --max-workers=2 --no-daemon \
	-Prenkan.backupDirectory="$ROOT" -Prenkan.backupList="$ANDROID_LIST" \
	-Prenkan.aidokuBackupList="$AIDOKU_LIST" \
	:shared:jvmTest --tests 'app.renkan.backup.Pinned*Test' --tests 'app.renkan.backup.AidokuLockTest' \
	--tests 'app.renkan.backup.*BackupDecoderTest' --tests 'app.renkan.backup.RestoreDecisionsTest' \
	--tests 'app.renkan.backup.BackupControllerTest' --tests 'app.renkan.backup.AidokuDocumentTest' \
	--tests 'app.renkan.backup.MergeWriteTest' --tests 'app.renkan.backup.MergeReadingTest' \
	--tests 'app.renkan.library.storage.MergeStorageTest' \
	:shared:testAndroidHostTest --tests 'app.renkan.backup.Pinned*Test' --tests 'app.renkan.backup.AidokuLockTest' \
	--tests 'app.renkan.backup.*BackupDecoderTest' --tests 'app.renkan.backup.RestoreDecisionsTest' \
	--tests 'app.renkan.backup.BackupControllerTest' --tests 'app.renkan.backup.AidokuDocumentTest'
```

On macOS with Temurin 21.0.13.1, 207 JVM tests and 148 Android host tests passed. Only the JVM ran `PinnedSearchRestoreTest` and the merge checks. No device or iOS simulator ran these checks. Check the XML under `shared/build/test-results/jvmTest` and `shared/build/test-results/testAndroidHostTest` for `Pinned backups replayed: 16 decoded, 1 refused` on each target. Check for both `PinnedAidokuBackupsTest` cases on each target. Aidoku replay prints no success message. Check the captured output for `replay skipped` because a skipped replay still counts as a passing test.
