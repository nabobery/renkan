---
id: library-storage
name: Library storage and migrations
paths:
  - "shared/src/*/kotlin/app/renkan/library/storage/**"
  - "shared/src/jvmAndAndroidMain/kotlin/app/renkan/library/LibraryController.kt"
  - "shared/src/jvmAndAndroidMain/kotlin/app/renkan/reader/ReaderSession.kt"
---

For a new migration step, start from a library that holds rows, not an empty one.
Check that:

- a new constraint accepts every row that an earlier version could write;
- a column without a value for old rows is nullable or has a correct default;
- the code reading the column handles a row from before the upgrade;
- a failure leaves the old file unchanged.

For a changed write in `SqlLibraryTransaction.kt`, trace its callers in
`LibraryController` and, for `saveReadingPosition`, in `ReaderSession`. Check what
happens when the transaction commits and the caller is cancelled.

A late writer must not restore reset progress or overwrite newer pages:

- `saveReadingPosition`, `resetReading` and `markRead` compare the generation, and
  the revision the caller saw.
- `discardReading` compares the generation, and refuses a chapter that has pages.
- `importEdition`, `relinkChapter` and `addMissingPageDetails` compare the revision
  the caller saw.
- `importEdition` and `resetReading` can be called without a revision. Check that a
  new caller doing so has nothing to compare.
- Favorites, bookmarks, categories and removal compare neither, by design.

`LibraryDatabase` runs its blocks one at a time. Two blocks cannot overlap, so a
race needs state that is read in one block and used in a later one. File access,
decoding or network calls inside a `read` or `write` block stall the whole
library. Report those with the call that reaches them.

A query finding needs the table, the missing index or the repeated query, and the
number of rows that makes it slow.
