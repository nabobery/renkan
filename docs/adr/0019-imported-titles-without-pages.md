# ADR 0019: Titles imported from a backup, kept without pages

## Status

Accepted on desktop. Narrows one rule of [ADR 0011](./0011-source-instances-and-remote-editions.md), as described below.

The desktop app restores a backup into an empty library, within the [desktop limits](../capacity/restore-and-merge.md#desktop-limits-in-use). Android still offers preview only, and stays Proposed there until a phone has been measured against the [limits for writes](./0018-backup-previews.md#confirmation-in-an-isolated-library).

## Context

A backup from another app names titles and chapters and says what was read, but it holds no pages. Its source IDs say which website or server a title came from on the other device. They don't say that Renkan has that source, that the person approved it, or which account was used. Two libraries can use one source ID and one path for different titles.

[ADR 0006](./0006-reading-progress-generations-and-completion.md) stores progress as a point in a page of one revision, and completion as evidence from decoded pages. A backup has neither. [ADR 0018](./0018-backup-previews.md) decides which records an import may take. This decision is about how the library keeps them.

## Decision

**Identity**

- Keep what came from a backup in its own tables, beside `edition` and `chapter`, which keep their app-owned IDs. Create no source instance, file binding, revision or page for it, and leave the source reference of its series empty, because that reference is unique in the whole library.
- Call one library or profile of another app a collection. The person says which one a file belongs to. Nothing in a file identifies it. Find a title by its collection, source ID and key, and a chapter by its title and key, all as exact text. A source ID stays decimal text, and source 0 means files on the other device.
- Give an edition and a chapter at most one imported origin. Keep it when a file or source is linked later, and never point it at another edition. Records of two collections are never joined.
- Order chapters by the stored order, highest first, and then by their place in the file. Number them from 0 and read them ascending. These apps store 0 for the newest chapter. Keep the stored order too.

**Membership and categories**

- Keep what the file said about membership apart from whether the title is in Renkan's library now, and both apart from removal. A title outside the library is in neither the library nor the removed titles. It can't be a favorite, be removed or restored, or join or leave a category. An edition is in the library only if neither its source nor its import keeps it out, so a link can't add it.
- ADR 0011 lets no title outside the library join a category. An import may still store the categories the file gave such a title, because they decide who may see it. Without them, a title hidden in the other app would show here through its history. No other action may do so.
- Refuse the whole import when a title hidden in the file has no hidden category here.
- Keep each category and assignment as the file had them, apart from the current ones. Renaming, hiding and unfiling leave that record alone. Deleting a category clears only its link to the record. A new category with the old name isn't linked.

**Facts**

- Keep no place for what only steers the other app or could grant access: the sync versions of titles and chapters, the next update time, cover addresses, trackers, merge links, feeds and details typed over the source's own. An import counts the ones it leaves out as unsupported, also single values of a title or chapter that is stored.
- Keep selected standalone searches from the modern Komikku layout apart from live searches. Give each a new ID. Compare the exact source, name, query and filter text within the collection, including presence. A missing source means zero with a separate flag. Neither form grants file access. Keep null, empty text and an empty array distinct. Ignore missing, unusable or repeated source labels. A search may need its own imported source row but never makes a source visible.
- Keep only validated filter arrays with headers, separators, checkboxes, three-state choices, selections, groups and sorts. Keep the exact representation, including option order. Never load a type named by the file or execute the search. A later export must validate the stored values again.
- Store every other value as the file had it, in the unit it used, and null for one the file left out. An explicit 0 or false stays different from null. Keep chapter numbers as the bits of their 32-bit value, because SQLite turns a NaN into null. The title, chapter number and translation that the library shows are separate copies, which a linked source may change later.
- Omit each optional text value containing a NUL, including an individual genre or translator, and count it as unstorable. Keep valid empty strings and the order of the remaining values. A fallback title or a display number adds no omission.
- Count one reading record per chapter with a true read flag, a bookmark or a positive last page. When reading is selected, keep all written reading fields of retained chapters, even when none qualifies for that count. When deselected, count each qualifying record once. On other retained chapters count each written false flag, zero or negative page as a separate omitted field. Count history independently.
- A read flag and a last page are claims of the other app. They create no completion, position or history of Renkan's. A bookmark also becomes a bookmark here.
- A claim belongs to the chapter's reading generation. Clearing it starts a new generation and keeps the bookmark and the last-read time. Nothing gives a stored claim a later generation, so neither an old backup nor a link brings it back. Once the chapter has pages, the ordinary reset does this.

**Writing**

- A fresh import goes into an empty library only. [ADR 0020](./0020-merging-a-backup-into-a-collection.md) covers a library with content. Empty means no series, edition, category or collection. Removed and hidden titles count, and so do titles that were only read. Repositories, extensions and sources don't, and stay as they are.
- Write everything and a receipt in one transaction. Look for the receipt before anything else, then check that the library is empty. Require a stored title, including a nonmember, or a category. Searches alone cannot start a library.
- A receipt belongs to one attempt: its collection, the SHA-256 of the exact staged file bytes through EOF, including any gzip framing, the adapter version, the app that was chosen and the exact groups, also groups that stored nothing. The same attempt gets its receipt back and writes nothing. An attempt that differs in any part is refused.
- Count what is stored while writing. Refuse and roll back when the numbers differ from those that were confirmed, which are copied before the first title is read. The writer never leaves out a record on its own.
- Refuse a blank key and text with a NUL character before writing. The schema refuses a NUL in a key again.

The first Android mapping uses adapter version 1. Advance the version when a released change to decoding, selection, conversion or counting could alter facts or outcomes for the same file and choices. Presentation and schema versions are independent. Preserve earlier receipts.

Receipt counts contain only positive totals by record and outcome. Whole-file warnings and unused fields stay in the preview. The schema lists the allowed names, so adding one later rebuilds a table.

### Recovery

Before preparing rows and again inside the write transaction, check for the attempt's receipt. A match gives the stored time and counts. Report any difference from the preview. Reuse of the ID with different choices or input is a conflict. For a new import, verify the full receipt before commit.

After the write starts, closing a window detaches the preview. Shutdown waits for the transaction and recovery. If acknowledgement is lost, check the receipt in a new transaction. A failed read leaves the result unknown and blocks a new import. Retry only the read. If a failed rollback leaves its transaction open, retries on that connection fail too, and the person has to restart the app to read through a new one. Until a read succeeds, also after a restart, the result stays unknown. A new process can report the last committed receipt, by the order ADR 0020 stores, without the backup file.

Refresh the library separately. A failed refresh leaves the receipt intact. Withhold stale category names and imported details. Revealing hidden categories applies only to the current window, destination and import.

## Consequences

A library can keep titles, categories and reading claims without their sources, and can show later what an import did, also after the process ended during it.

An imported chapter needs pages before it can open. [ADR 0021](./0021-linking-imported-titles.md) describes how to link files and sources and what happens when another edition already uses the same key.

A fresh import into a library that has content is refused. Removing every title still leaves the removed titles in storage. [ADR 0020](./0020-merging-a-backup-into-a-collection.md) describes how a merge compares the file with that library.

One large import is one transaction, so other saves wait for it.
