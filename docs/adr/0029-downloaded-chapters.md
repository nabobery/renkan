# ADR 0029: Downloaded chapters

## Status

Accepted for the store of downloaded pages. Amends [ADR 0012](./0012-source-calls-through-a-request-broker.md) where it says that images are not kept and that pages cannot be read offline: both stay true except for chapters the person downloads. [ADR 0030](./0030-downloads-give-way-to-reading.md) amends how a downloaded page is committed: through its opening, in the write that checks the opening's permission and account, and with the digest read once the page was read. The queue of downloads, and the reader's use of what was kept, are not built yet and will follow this record.

## Context

A chapter from a source is read page by page through the request broker of ADR 0012. Each image is checked like one from an archive and compared with the digest its page got from the first complete, valid read. Nothing is kept, so a chapter from a source cannot be read without a connection.

People want to download chapters, read them on a train, and keep a few for later. A download must reuse the checks that reading uses, keep nothing that was not permitted when it arrived, survive a crash at any point without bringing back what the person deleted, and never fill the device so far that the library itself cannot be saved.

## Decision

### Where pages live

Downloaded pages are private files of the app: in `noBackupFilesDir` on Android and in the data folder on the desktop, under a folder named `offline`. The person does not pick the folder, and changing it is not offered. A later **Export as CBZ** can copy a chapter out.

Each downloaded copy has its own folder, named by the copy's ID, a random lowercase UUID. A page is the file named by its ordinal in that folder, such as `offline/<copy>/0`. Library IDs never become paths, and no name a source gave ends up in one.

### Copies per revision

A copy belongs to one manifest revision of one chapter, and a revision has at most one copy. `offline_copy` holds its ID, chapter, revision, state (`partial`, `complete` or `releasing`), whether the person chose to keep it, and when it began. `offline_page` holds one row for each page it has, with the page's size and when it was stored. A page row names the copy and the revision, and both foreign keys go through that revision, so a page of another revision cannot be filed under a copy. Two unique indexes, on `manifest_revision (chapter_id, id)` and on `page (manifest_revision_id, id)`, give those keys something to refer to. The digest stays in `page.content_sha256` only.

A page is stored only against the chapter's current revision, only once its digest was set, and only when its size matches what was recorded. When every page of the revision has a row, the copy is complete. When the source changes the pages and the person chooses **Use new pages**, the next download makes a new copy. The old copy stays until the new one is complete, and a kept copy stays until the person releases it.

### Rows decide what is kept

Keeping a page writes it to `<ordinal>.<uuid>.partial` in the copy's folder, forces it to the disk, reads it back and compares its SHA-256 with the page's digest, moves it over `<ordinal>` in one step, and only then commits the page's row. The store takes the ordinal and the digest from the page's row, not from the caller, and the commit checks the digest again. If the commit is refused, fails or is cancelled after the move, Renkan reads the rows again and deletes the moved file only when no row names it.

One page is written at a time in a store, from opening its sink until the sink is closed. That keeps a failed page from deleting a file another page just put in place, and keeps two pages from counting on the same free space. A sink is kept once and is not begun again once closed, so a second attempt to keep the same page fails before it touches a file. Closing a sink while its page is being kept waits for the keep to end before the next page can be written.

When it starts, before any download, read or deletion, the store compares its files with the rows:

- It deletes every `.partial` file, and every file and folder of a copy that no row names. It never adopts a file because its bytes match a digest: equal bytes do not prove that keeping them was permitted.
- A page row whose file is missing, is not a plain file or has another size loses its row, and its copy becomes partial. A file that cannot be inspected stops the start instead, so a passing device error never costs a row.
- It finishes deleting copies marked `releasing`.
- It leaves alone names that are not copy IDs. It follows no symbolic link: a link where a copy folder or page should be is removed as a link, and its pages count as missing.

Deleting a copy has two phases: mark it `releasing` and commit, then delete its files, then delete its rows. A crash at any point either finishes the deletion at the next start or leaves the copy as it was. Nothing deleted comes back. When marking fails, the store reads the copy again and lets it be used only if the mark was not stored.

### Leases and one owner

Reading a copy, or adding pages to it, holds a lease on it in the process. Leases are taken under the same lock that marks a copy for deletion, so a copy is never marked while a lease is being taken. Deleting a leased copy waits until its last lease ends. That also keeps Windows from refusing to delete a file that is open.

One process owns the store at a time, through a file lock on `offline/owner.lock`, and one store in that process, by the folder's real path. The process checks its own stores before it opens the lock file, because on some systems closing a second channel to a locked file releases the lock. Only the owner reconciles, downloads and deletes. Another process that finds the lock held, such as a second desktop window's process, gets no store; it may later be given read-only access to complete copies. A closed store refuses further work, also through leases taken before, and a lease or sink works only with the store that made it.

### Failures of the device

A file error while keeping a page throws `OfflineStorageException` with the kind `Full` or `Unavailable`. It is a runtime exception, like `PageStorageException`, so the image checks do not report it as a damaged page. A page that reads back differently, or cannot be moved into place, is `Unavailable`.

Before a page is written, the store checks that the free space covers its declared size plus a margin for SQLite and the reader's spill files. When a source declares no size, it checks as the bytes arrive. The margin starts at 200 MiB and is a parameter, to be measured on a phone.

Reading a kept page checks its size and digest as it streams, and reports a mismatch at its end as unreadable data, before the reader accepts the page. It never asks a source.

### Backups and sync

Both tables are device-only. Backups, copies, exports and merges leave them out, as ADR 0022 leaves out files, images and caches. They need a chapter, so they never make a library count as not fresh by themselves.

## Consequences

Chapters can be read without a connection once they are downloaded, at the cost of their files in private storage. Removing an edition keeps its downloads, as ADR 0004 keeps files.

A copy whose rows say more than its files is repaired at the next start, by losing the missing pages. A copy whose files say more than its rows loses those files. A crash between moving a page into place and committing its row therefore costs that page's download, not its correctness.

Forcing each page to the disk and reading it back costs time and wear on every download. The free-space check and the margin can still lose a race with another app that fills the disk.

The store has not yet been measured on a phone. Before calling it verified, check on an Android device that forcing a file and moving it in one step work on the app's private storage, measure how long the start-up comparison takes for a large store, and measure the margin. On Windows, check paths under `%LOCALAPPDATA%` and that names differing only in case cannot collide, which the lowercase IDs and numeric page names already avoid.
