# ADR 0024: Exporting an Aidoku backup from the desktop

## Status

Proposed. The desktop export screen offers Aidoku beside Mihon and Komikku. Android and iOS write no Aidoku backup.

## Context

[ADR 0017](0017-offline-aidoku-backup-decoding.md) decodes Aidoku's `.aib` backups, and `AidokuBackupEncoder` stages a JSON `.aib` from records it is given and checks it with that decoder. Nothing built those records from the library.

A Renkan library holds titles imported from Android backups and titles from Android sources, all named by decimal source IDs. Aidoku names a source by text that means something only within one library. No Aidoku source uses a decimal ID, so a restored title has no installed source in Aidoku and can't update. Aidoku still lists it with its chapters and history.

These facts come from the source of [Aidoku 0.9.1](https://github.com/Aidoku/Aidoku/tree/v0.9.1), the latest release on 23 December 2026:

- [`Backup.load`](https://github.com/Aidoku/Aidoku/blob/v0.9.1/Aidoku/Core/Backup/Models/Backup.swift) tries a property list first and then JSON with times in seconds since 1970.
- [A restore](https://github.com/Aidoku/Aidoku/blob/v0.9.1/Aidoku/Core/Backup/BackupManager.swift) clears Aidoku's titles, library, categories, history and chapters for each table the file holds, then inserts the file's rows. Tables the file leaves out stay as they were, such as trackers and reading sessions. It joins rows by keys and category names in Swift dictionaries, where canonically equal text is one key and the first row wins.
- [The reader](https://github.com/Aidoku/Aidoku/blob/v0.9.1/Aidoku/Features/Reader/ReaderViewController.swift) counts pages from 1 and stores that number as the history's `progress`, a 16-bit integer, as is `sourceOrder`.
- [Chapters are listed](https://github.com/Aidoku/Aidoku/blob/v0.9.1/Aidoku/Core/Database/CoreDataManager%2BChapter.swift) by `sourceOrder`, from 0 at the top of the source's list.
- [A category](https://github.com/Aidoku/Aidoku/blob/v0.9.1/Aidoku/Core/Backup/Models/BackupCategory.swift) decodes from a name alone or from an object with an order. Earlier versions read names only.
- Content ratings are safe (0), suggestive (1) and NSFW (2). There is no unknown rating.

## Decision

Export from one Android collection or the native source library, as [ADR 0023](0023-android-backup-export.md) does, with the same single cancellable, bounded SQLite snapshot whose read transaction ends before anything is encoded.

### The same exclusions and consent

Select titles with the Mihon rules of ADR 0023, which have nothing specific to a source. Removed and hidden titles, hidden categories, imported titles linked to files or a source, local files (source 0), source IDs shared by two profiles, keys shared by two editions and text that refers to a withheld key all stay out. Paths need the same explicit agreement before anything is read, because every title and chapter key is a path. The Mihon rules also withhold a title whose description or author mentions a withheld key, though Aidoku's file never holds that text. This leaves out a little more than it must, but one set of rules decides what leaves the library.

Never write settings, credentials, trackers, sources, source lists, covers, addresses or reading sessions. Aidoku has no field for notes or saved searches, so neither is written and neither choice changes the file.

### What Aidoku needs differently

- **Source.** Write the decimal source ID as Aidoku's source text. The export screen must say that Aidoku has no source for these titles, so they can't update there.
- **Equal text.** Aidoku joins canonically equal text as one key. Path agreement admits only ASCII keys, which are canonical already, so two different keys can never become one. Category names are free text. Leave out every category whose name is canonically equal to another's, together with its assignments. Also leave out a name with more than 100 combining marks in a row, or with a character the platform may not know, using ADR 0017's rule, because the two apps may disagree about its form. A name left out for these or other reasons still counts when names are compared, so a written name equal to it stays out too. A name with more than 400 marks in a row is not compared, because a name that can be written decomposes into runs of at most 303 marks.
- **Pages.** Renkan counts pages from 0 and Aidoku 0.9.1 from 1, so `progress` is Renkan's resume page plus one. Some earlier versions counted from 0, and a file restored there opens one page later. A page that would not fit in 16 bits is left out of `progress`, and the history row stays, also for an unread chapter with no reading time. `total` is never written.
- **History.** Write a history row for a chapter that is read, has a resume page past the first, or has a reading time. A read chapter is `completed`. An unknown time is Aidoku's own "never" date. Duration and bookmarks have no field.
- **Membership.** Write a library row only for a title in the library. Keep a title outside the library only for its history. Keep the add date only where ADR 0023 keeps it. Opened and updated dates are Aidoku's "never" date.
- **Chapter order.** Keep the order of the Mihon export and number it from 0, as Aidoku does. A title with more than 32,768 chapters stays out.
- **Categories.** Write names, which every Aidoku version reads, in Renkan's category order. Aidoku orders categories with no stated order by itself, so their order is not kept. Write only categories that a written title uses.
- **Status and rating.** Map Mihon's ongoing, completed, cancelled and on hiatus to Aidoku's states, and every other state to unknown. Renkan has no rating and Aidoku no unknown one, so write safe (0). Write the default viewer.
- **Language.** Renkan stores no chapter language, so write it empty. How Aidoku's language filter treats that is unchecked.

### Limits and writing

Use the review and save of ADR 0023's desktop export. The review reads the library, selects records and counts the encoded bytes and records into a digest, so a library past the limits is refused before any file exists. It fixes the name and time the file records. The save reads the library again, writes the same name and time, and refuses the file as changed unless its digest matches the review's. Like the Mihon and Komikku files, it writes the file in the app's own data and decodes it again as `AidokuBackupEncoder` does. It then copies the file into a new hidden file beside the chosen one and moves that over the chosen file atomically, so a failure or a cancellation leaves the chosen file as it was. Once the file has been moved into place, the save is reported as saved, even if removing the staged copy or a later step fails. A file that already has the chosen name is replaced only when it is a regular file ending in `.aib`. Only the export's own staged and copied files are deleted.

The review and the save each hold `DESKTOP_AIDOKU_CAPACITY.heapBytes` from the same budget as a backup preview, a restore and a scheduled copy, so the heap is never held twice. A busy budget is reported and nothing is read. The desktop admits at most 200,000 chapters, 2,000 titles, 272,100 records and 36 MiB of JSON, and reserves 384 MiB. [The capacity record](../capacity/aidoku-export.md) gives the Windows measurements these come from.

### Warning on the screen

The screen must say "Restoring this file in Aidoku replaces its library, categories, chapters and history. Its titles have no source in Aidoku and can't update." before the export starts. Renkan can't check the destination.

## Verification

Tests on the desktop JVM and, for the selection, iOS read a stored library, select records, write the file and decode it again with the ADR 0017 decoder. They compare titles, chapters, categories, membership, history and page numbers, and cover the exclusions, the agreements, equal category names, refusal past each limit before writing, a library that changed after the review, and the chosen file left as it was after a failed or cancelled save.

[AidokuExportSampleTest](../../shared/src/jvmTest/kotlin/app/renkan/backup/AidokuExportSampleTest.kt) writes a synthetic library with categories, favourites, a title kept only for its history, read, resumed and bookmarked chapters, dates, a page past 16 bits and category names Aidoku would join. It writes the file with and without categories, decodes both and compares every written field. With `RENKAN_EXPORT_SAMPLES=1` it keeps both files under `shared/build/export/`.

No Aidoku app has restored a file from this path. On 1 January 2027 the Mac used for the check had Xcode 26.2 and the iOS 26.2 simulator, with no Aidoku app, IPA or build installed. [Aidoku 0.9.1's nightly workflow](https://github.com/Aidoku/Aidoku/blob/v0.9.1/.github/workflows/nightly.yml) runs on an `xcode-27` image. No build of the unmodified app was made or tried there, and nothing was restored in a simulator. The earlier macOS check of Aidoku 0.5's backup code used the encoder with records written by hand, not records from a library. A release build of Aidoku on a physical device still has to create, rename, import, restore, re-export and delete a test copy from this export, without touching other backups. That check also has to confirm the page numbering and category order.

## Consequences

An Aidoku file holds only what both apps can represent. Restoring it replaces most of Aidoku's library, and its titles can't update there. Android and iOS can't make one.
