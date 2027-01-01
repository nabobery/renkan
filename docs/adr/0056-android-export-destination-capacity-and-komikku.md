# ADR 0056: Where an Android export goes, how large it can be, and whether it offers Komikku

## Status

Proposed. Android offers no export. [ADR 0023](0023-android-backup-export.md) stays as it is: accepted for the desktop and proposed for Android and iOS. This ADR changes none of its decisions. It proposes answers to the three questions ADR 0023 leaves open for Android and names the evidence each answer still needs.

## Context

Common code writes the file: `AndroidExport` in `shared/src/commonMain` selects the records, and `AndroidBackupEncoder` writes them. An Android export of the same library with the same choices would therefore hold the same records as a desktop one. Two choices ADR 0023 made apply on every platform.

* **Path-only keys.** The export screen shows the paths sentence, and the person agrees for each export. The choice starts off. `AndroidExport.prepare` returns no file without that agreement, so an Android screen can't skip it.
* **Saved searches.** The file always has field 3, with `"[]"` for absent or blank filters. ADR 0023 records that this turns "filters not given" into "no filters". Komikku 1.14.2 decodes a missing field 3 as an empty string. It compares that raw value with each stored row's filters, reading a stored null as `[]`, then stores the empty string as null. Each restore of such a file would add the search again. See the [recipient comparison and insert](https://github.com/komikku-app/komikku/blob/8a67013a8a2100647a35437b100e9b0b6dd21bac/app/src/main/java/eu/kanade/tachiyomi/data/backup/restore/restorers/SavedSearchRestorer.kt#L26-L46) and the [field default](https://github.com/komikku-app/komikku/blob/8a67013a8a2100647a35437b100e9b0b6dd21bac/app/src/main/java/eu/kanade/tachiyomi/data/backup/models/BackupSavedSearch.kt#L9-L15).

Three things differ on Android: where the file can be saved, how much memory the app has, and whether Komikku's date behavior calls for a different answer there.

## Decision

### Destination

Save an Android export into a folder the person picks with `ACTION_OPEN_DOCUMENT_TREE`, in a document that Renkan creates there. Keep the single-document picker declined, as ADR 0023 requires, because it can return an existing document after an overwrite prompt.

Write through the `TreeDocuments` adapter that scheduled copies use, `AndroidTreeDocuments`. It already does most of what ADR 0023 asks:

* `children` refuses a listing that is still loading or reports an error, and one with a blank, repeated or root document ID.
* `create` calls `DocumentsContract.createDocument` and requires a document ID under the tree other than the root.
* `output` opens the document for reading and writing and refuses it unless it is empty.
* `deleteIfUnchanged` never deletes on Android.
* `TreeFolder.write` requires the new ID to be absent from the listing taken before creation and present in the one taken after the write. It then reads the file back and compares its digest.

The export needs its own writer on that adapter, because `TreeFolder` writes Renkan copies. It would check the written file by decoding it, as the desktop export does, and show an uncertain create or write as uncertain. It wouldn't try again, delete the destination, or name the file or folder.

For a one-off export, don't keep the folder grant after the save. Keep the grant only for the duration of the save, so there is nothing to reconcile against `local_file_binding` or a schedule's folder afterwards.

Before this is turned on, the device tests need to cover more than they do now. `TreeScheduleDeviceTest` uses only `com.android.externalstorage.documents`. `ScheduledCopyIntegrationDeviceTest` uses that provider and the test's own provider, and `TreeAccessDeviceTest` only the test's own provider. The cases ADR 0023 lists still need evidence from those providers, the Downloads provider and at least one cloud provider: two documents created with the same name, two creates at once, a grant revoked during the write, and a write interrupted when the process ends.

### Capacity

Set no Android default. The desktop limits of 20,000 chapters and 128 MiB of heap come from [measurements with a 1 GiB heap](../capacity/android-export.md) and don't carry over to a phone. `ExportCapacityTest` runs only on the desktop JVM.

Measure an Android export on the devices of [the physical-device list](../capacity/restore-and-merge.md#still-needed-from-a-physical-device), including one with less than 192 MiB of heap. Measure reading, preparing, verifying and saving into a tree. The desktop measurements ran a scheduled copy during the review and waited for it to finish before saving. On Android, also measure a save with a scheduled copy running at the same time, which the desktop measurements didn't cover. Record native memory and PSS as well as heap. Reserve the export's heap from the same budget that previews, restores and scheduled copies use, as on the desktop.

The importing apps' own limits stay open. Komikku and TachiyomiSY read the whole inflated document. Their limits need measurements of inflated bytes and record counts on a phone before Renkan can warn that a file is too large for them.

### Komikku dates

On Android, give Komikku the desktop's answer. Write the stored add date and show the fresh-library warning word for word. Offer Komikku once the destination and capacity are settled, at the same time as Mihon.

The recipient checks in ADR 0023 ran Komikku 1.14.2 on Android 16. The platform that made the file doesn't change what the importing app does with it. The other choices are worse:

* **Leave field 13 out.** Komikku writes zero and clears every title's add date, instead of only the ones a stale file would replace.
* **Write a higher sync version (field 109).** ADR 0023 rejects this. It would make incoming metadata, flags and notes take precedence.

`AndroidExportRecipientTest` checks both targets. A stored date stays in field 13, and an absent date stays absent, which Komikku reads as zero. A stored zero stays zero. Fields 106 and 109 are never written, although the library keeps the title's change time from field 106. A fresh restore discards field 109, so the library has no sync version to write. Chapter fetch and upload dates, history times and durations survive the round trip.

## Open questions

* **Keeping Komikku off on Android until a phone check.** Komikku could stay off on Android until someone confirms the warning on a phone with a library that isn't fresh. This ADR proposes not waiting, because the emulator checks in ADR 0023 already showed what the warning describes. This needs the owner's decision.
* **The grant's lifetime.** Releasing the grant means the person picks the folder again for every export. Keeping it would need its own row and reconciliation, as schedules have.
* **Which providers count.** Someone needs to choose the cloud provider and the minimum Android version the device tests must cover.

## Tests

* `AndroidExportTest` (JVM and iOS simulator) checks the selection and a round trip through each layout. It covers favorites, source labels, add and favorite dates, chapter and viewer flags, bookmarks, categories and their flags, last page, duration and saved searches with `"[]"`. It also checks that a library replay of the Komikku file adds no saved search.
* `AndroidExportRecipientTest` (JVM) checks dates in both layouts and Komikku's date cases. It restores the same Komikku file twice with Komikku's saved-search rule and finds no new rows. A file without field 3 adds every search again on the second restore.
* `DesktopBackupExportsTest` (JVM) round-trips the saved desktop file for both targets and replays the Komikku file.
* `AndroidExportSampleTest` writes the synthetic files for the recipient checks in ADR 0023.

## Consequences

An Android export needs no new format decision. The file, its agreements and its saved-search rule are those of the desktop. Android export stays off until the destination's device evidence and the capacity measurements exist. Komikku's date trade-off stays the one ADR 0023 records, and its warning is the only protection, because Renkan can't check the destination library.
