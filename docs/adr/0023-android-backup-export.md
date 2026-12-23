# ADR 0023: Exporting a Mihon or Komikku backup

## Status

Accepted for the desktop, which has an export action as [Desktop export](#desktop-export) describes. Proposed for Android and iOS, which offer no export action.

## Context

A modern `.tachibk` file contains a gzip member with one Protobuf message. The two apps give several fields different meanings. Neither a file extension nor a successful decode proves that a recipient will restore or merge a title safely. [ADR 0016](0016-offline-android-backup-decoding.md) describes the layouts.

## Decision

Prepare a file for Mihon 0.21.3 or Komikku 1.14.2 from one Android collection or the native source library. Use a single cancellable, bounded SQLite snapshot. End the read transaction before encoding, compressing or verifying. Refuse a file with no eligible titles. Exclude removed and hidden titles, hidden categories and their dependent records. Exclude imported titles linked to files or a source until the combined chapter order and reading state can be verified. Do not pick a winner when multiple profiles would share a source ID or multiple editions would share a key.

### What needs consent

Path-only identifiers are useful even without a reviewed rule for each source. Keep the exact stored text. Require one leading slash and valid path segments. Reject queries, fragments, device and absolute addresses, encoded separators, nested escapes and dot segments. Withhold local file names and absolute source identifiers. Before including paths, the screen must say “Title and chapter paths may contain private text. Anyone with the file can read it.” Require explicit agreement for this export, off by default. The grammar cannot tell a private word from a public one.

Notes and Komikku saved searches each need separate agreement. Only use a permitted source label with a visible title in the file. Never write settings, credentials, covers, trackers, feeds or extension data. Omitting categories also omits assignments. Explain that importing assignments may replace an existing category mapping.

### Saved searches

Komikku compares each incoming search against the rows present **before** the restore. It stores blank queries as null and compares them as empty strings. It stores absent, blank and `[]` filters as null and compares those as `[]`. Write a blank query as an empty string and always write field 3, using `"[]"` for absent or blank filters. This changes “filters not given” to “no filters” on a Renkan round trip. Keep other validated filter text verbatim. Emit each normalized source, name, query and filter tuple once. See the [recipient comparison and insert](https://github.com/komikku-app/komikku/blob/8a67013a8a2100647a35437b100e9b0b6dd21bac/app/src/main/java/eu/kanade/tachiyomi/data/backup/restore/restorers/SavedSearchRestorer.kt#L26-L46).

### Membership and reading

Write effective membership as favorite. Renkan's star is unrelated. Preserve add and membership dates in their original units only while membership still agrees. Never invent a date. Use live bookmarks, reading claims in the current generation and the actual resume page of the current revision. Never substitute the furthest page. Keep a duration only with the imported history time it describes.

### When publication can start

* **Android destination.** Keep Android publication off. A single-document picker can return an existing document after an overwrite prompt. Only consider a temporary tree grant with app-initiated creation. Require a complete, error-free child listing, a fresh document ID, an empty document and verified read-back. A listing can be stale. Test duplicate names, concurrent creation, revoked grants and interrupted writes with device providers before allowing them. An uncertain create or write must be reported without retrying or deleting the destination.
* **Capacity.** Set no default. Measure the projection, time blocking other saves, retained records, compressed staging space, verification decode and simultaneous backup work together. Measure desktop and small-heap Android runs. Restore and merge measurements do not establish export limits. Komikku and TachiyomiSY read whole documents and need separate recipient ceilings based on inflated bytes and record counts. No legacy output is enabled here. The desktop limits come from [the desktop export measurements](../capacity/android-export.md). Android runs and the recipients' ceilings remain unmeasured.
* **Komikku.** Support only a move into a fresh Komikku library. The [further emulator checks](#further-emulator-checks) passed. The desktop meets the other publication requirements, so it offers Komikku. Android keeps it off. The export screen must say “Use this file only with a fresh Komikku library. Restoring it can overwrite dates, move your reading position backwards and replace category assignments. Even if your favorites are empty, Komikku can still match titles outside your favorites.” Renkan cannot check the destination.

Publication also needs confirmation bound to the exact reviewed snapshot, counts and choices. Recheck visibility, listing version and pending edits after the picker and before the first irreversible operation. A desktop link needs a short dedicated claim. A provider call must not hold the listing lock. Closing must account for an in-flight write. Report interrupted publication without exposing private names or paths.

### Desktop export

The Backups screen opens the export. The person chooses the titles added from sources or one collection, and Mihon 0.21.3 or Komikku 1.14.2. Categories are included by default, with the note “Importing category assignments may replace a title's existing category assignments in the other app.” Paths, notes and Komikku saved searches each have their own choice, off by default and offered again for every export. Each choice follows its warning. The paths warning is the sentence above. The others are “Notes may contain private text. Anyone with the file can read them.” and “Saved searches may contain private text. Anyone with the file can read them.” For Komikku, the screen shows the fresh-library warning and an “I understand” choice. `DesktopBackupExports` refuses a request without paths, or for Komikku without that acknowledgement, whatever the screen sent.

Reviewing reads the snapshot, prepares the file and shows its counts of titles, chapters, titles left out, saved searches and dates Komikku can replace. It keeps only the request, the listing version and a SHA-256 digest of the encoded file. A changed choice hides the review until it is made again. Saving opens the system save dialog, which asks before it replaces a file. A destination among the app's own files is refused. An existing file is replaced only when it is a regular file, not a link, whose name ends in the target's extension, so a chapter archive or page picked by mistake is left alone and the save is refused. A new name of any kind can be created. After the dialog, the save requires the same listing version and no running action, then reads and prepares again. It writes only when the new digest matches the reviewed one, and is otherwise refused as changed. The export writes nothing to the library, so it needs no claim on it. No lock is held while the dialog is open or the file is written.

The file is staged under a random name with the `.part` suffix in `export-staging` in the app's data, where it is compressed, decoded and compared with the snapshot. The checked file is then copied into a new hidden file in the destination's folder, created exclusively so that an existing entry or link of that name is never followed, readable only by its owner where the file system has such permissions, and written and flushed through the one handle that created it. The destination is checked again, and the hidden file is moved over it in one atomic step instead of being linked. A failure or cancellation before the move deletes both files and leaves any earlier file of the destination's name alone. Closing the app cancels an export and waits until its files are gone. Results name no file, folder or title. A staged or hidden file can remain only when the process ends abruptly during a save, or when deleting it fails. Neither ever has the destination's name. Renkan does not clear `export-staging` on start, because another Renkan process on the same data could be saving through it.

Reading and saving each reserve heap from the budget that backup previews, restores and scheduled copies share, so the export can't take heap they hold. Nothing is reserved between the review and the save. A library beyond the desktop limits is refused before anything is written, with the words “The library is larger than an export can hold on this device. Nothing was written.”

### Komikku dates and reading position

The fresh-library warning is enough. Komikku stays an export target, and Renkan writes the stored date as it does for Mihon. The emulator checks showed what the warning describes: an older incoming date replaced a newer one, a file without a date cleared it, a lower incoming page replaced a higher one and incoming assignments replaced the existing ones. Komikku can replace a date and move a reading position backwards, and Renkan cannot check the destination, so the warning asks for a fresh library rather than preventing those changes.

Komikku 1.14.2 [matches a title by URL and source and compares versions](https://github.com/komikku-app/komikku/blob/8a67013a8a2100647a35437b100e9b0b6dd21bac/app/src/main/java/eu/kanade/tachiyomi/data/backup/restore/restorers/MangaRestorer.kt#L126-L159). If the backup version (field 109) is higher, Komikku keeps the local add date. Otherwise it takes the backup date. Renkan omits field 109, so [its default of zero](https://github.com/komikku-app/komikku/blob/8a67013a8a2100647a35437b100e9b0b6dd21bac/app/src/main/java/eu/kanade/tachiyomi/data/backup/models/BackupManga.kt#L28-L45) selects the backup date even on a tie. An absent add date (field 13) becomes zero. [The database update](https://github.com/komikku-app/komikku/blob/8a67013a8a2100647a35437b100e9b0b6dd21bac/data/src/main/sqldelight/tachiyomi/data/mangas.sq#L227-L238) writes that zero and clears any previous date. Never invent a higher version to preserve the date. That would give the incoming metadata, flags and notes precedence and misrepresent the sync version.

During an ordinary restore, [a nonzero incoming `lastPageRead`](https://github.com/komikku-app/komikku/blob/8a67013a8a2100647a35437b100e9b0b6dd21bac/app/src/main/java/eu/kanade/tachiyomi/data/backup/restore/restorers/MangaRestorer.kt#L231-L262) replaces even a higher local page, unless the local chapter is read and the incoming chapter is unread. [A nonempty set of resolved categories](https://github.com/komikku-app/komikku/blob/8a67013a8a2100647a35437b100e9b0b6dd21bac/app/src/main/java/eu/kanade/tachiyomi/data/backup/restore/restorers/MangaRestorer.kt#L404-L424) replaces the title’s existing assignments.

Mihon 0.21.3 keeps [the earliest positive favorite date](https://github.com/mihonapp/mihon/blob/feadad5e1e2bf638be6e2ca317d11657b09d4596/data/src/main/java/tachiyomi/data/backup/RestoreRepositoryImpl.kt#L65-L75) and [the higher page](https://github.com/mihonapp/mihon/blob/feadad5e1e2bf638be6e2ca317d11657b09d4596/data/src/main/java/tachiyomi/data/backup/RestoreRepositoryImpl.kt#L158-L174). For favorites, [field 107 in seconds](https://github.com/mihonapp/mihon/blob/feadad5e1e2bf638be6e2ca317d11657b09d4596/app/src/main/java/eu/kanade/tachiyomi/data/backup/models/BackupManga.kt#L64-L72) supplies the date when field 13 is absent or zero. Mihon export stays unchanged.

## Recipient checks

On 20 December 2026, a fresh offline Android 16 arm64 emulator ran Mihon 0.21.3 and Komikku 1.14.2. For a repeatable input, run `AndroidExportSampleTest` on the JVM with `RENKAN_EXPORT_SAMPLES=1`. It leaves synthetic files under `shared/build/export/`. Restore the newer sample in each app with library and categories selected, plus saved searches in Komikku. Create another backup in the recipient after each restore and inspect its Protobuf fields.

Both apps kept source ID 42, the series and chapter keys, favorite membership, add date 1700000000000, chapter and viewer flags 4 and 2, bookmark and last page 9. Both changed the category order from 1 to 0 and kept the assignment to “Sample shelf”. Mihon kept the uninstalled source's label. Komikku left it out.

In the same Komikku library, restoring the newer file a second time still yielded one saved search with filters `[]`. Restoring the older sample next replaced the date with 1500000000000. Restoring the absent-date sample next left field 13 absent on re-export, which decodes as zero. All four re-exports contained one saved search. This exercise used one title, one chapter and no installed extension. It says nothing about large restores or the safety of writing to a chosen folder.

### Further emulator checks

On 23 December 2026, the same emulator setup ran five more cases: Android 16 arm64, offline, Mihon 0.21.3 and Komikku 1.14.2. Each case started with the app's data cleared and used the same source, title and chapter keys. The inputs were the `AndroidExportSampleTest` samples, plus copies that differ from a sample in one or two fields, as listed in each case. After **each** restore, the recipient created a backup, and its Protobuf fields were inspected before the next step.

| App | Restore sequence | Expected result | Observed |
| --- | --- | --- | --- |
| Mihon | Restore the newer, older and absent-date samples in order, all without field 107. | Field 13 goes from 1700000000000 to 1500000000000 and stays at 1500000000000. | 1700000000000, 1500000000000, 1500000000000. No re-export had field 107. Pass. |
| Mihon | Restore the newer sample, then a favorite with no field 13 and field 107 set to 1400000000 seconds. | The add date becomes 1400000000000 milliseconds. | 1700000000000, then 1400000000000. Pass. |
| Komikku | Restore an unread chapter at page 9, then the same unread chapter at page 3. | `lastPageRead` drops to 3. | Chapter field 6 went from 9 to 3, and field 4 stayed absent (unread). Pass. |
| Komikku | Restore a non-favorite with a bookmarked chapter, then a favorite with the same keys, a different add date and no bookmark. | The matching title becomes a favorite, takes the incoming date and keeps the original bookmark. The bookmark distinguishes a merge from a new insert. | After the second restore: a favorite, field 13 1500000000000, the bookmark kept, one title and one chapter. Pass. |
| Komikku | Restore a title assigned to “Sample shelf”, then assign it only to “Other shelf” in a second backup. Restore categories both times. | Only “Other shelf” remains assigned. Check names because orders can change. | Only “Other shelf” was assigned, whether or not the second file still listed “Sample shelf”. “Sample shelf” stayed as an unassigned category. Pass. |

Komikku also did things the cases did not test:

* Every Komikku re-export had series field 109 set to 1, even right after the first insert, although no input had it.
* After the favorite was restored over the non-favorite, the re-export had fields 106 and 107 set to the restore time, in seconds. The input had neither.
* Every Komikku re-export left out the uninstalled source's label and held one saved search with filters `[]`.

These checks cover one title, one chapter and no installed extension. They say nothing about large restores or about writing to a chosen folder.

## Desktop measurement

On the same date, one Temurin 21 desktop JVM run of `AndroidExportCapacityTest` with `RENKAN_EXPORT_CHAPTERS=20000` used each of the four [capacity shapes](../capacity/restore-and-merge.md). Each library had 20,000 chapters with every hundredth key withheld, leaving 19,800. The read includes the SQLite projection. Preparation includes selection, gzip staging and verification. Times are rounded up to milliseconds. The heap figure sums individual heap pool peaks after resetting their counters and subtracts the pre-read usage. It includes garbage and the peaks may occur at different times.

| Shape | Read (ms) | Prepare and verify (ms) | Gzip bytes | Heap peak delta (MiB) |
| --- | ---: | ---: | ---: | ---: |
| Uniform | 71 | 154 | 131567 | 62.8 |
| Skew | 49 | 80 | 159036 | 24.6 |
| Largest title | 40 | 78 | 123293 | 25.2 |
| Wide text | 55 | 84 | 86262 | 37.4 |

These observations exclude competing work, native memory and the importing app. They do not set a release limit.

## Consequences

A file is an interchange of selected records. It cannot recover all Renkan state. The verification step checks file contents. The recipient checks above cover only those specific app versions and inputs.
