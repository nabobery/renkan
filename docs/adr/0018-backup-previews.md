# ADR 0018: Checking a backup before importing it

## Status

Proposed.

## Context

ADR 0016 decodes Android backups into a snapshot and a report, but nothing shows them to a person. Before anything is written to the library, people should be able to see what a file holds, what Renkan would leave out and why.

A backup can hold titles that were hidden in the other app. Being hidden and being impossible to import are different: a title in a hidden category can be imported together with that category, while two records with one key can't be told apart whether they are hidden or not. The library compares category names without surrounding spaces and without the case of ASCII letters, so names that differ in a file can be one name in the library.

A file reached through a document provider can stall, change or lose its access while it is read. Plain Protobuf has no checksum, and a file cut between two records decodes as a smaller backup.

## Decision

**Check a backup** on Android and desktop reads one file and shows what it holds. It imports nothing. The controller receives no database, grants, sources or network, only the state the library already shows.

- On the desktop, open the file the dialog was closed with, not its list of selected files, which can be out of date. Take the size from the open file. Open it on a thread of its own, since a disk or share that stopped answering can hold up opening without end. Cancelling leaves that thread behind, which closes what it still opens. Open one file only once at a time and at most four in all, and refuse the next one, so that such threads can't pile up.
- Open the chosen file once and copy it to a private file that only its owner can read, limited in size. Decode only that copy, also after the person names the app, and delete it before the preview is shown. Delete copies of an ended process at the next start.
- On Android, read a backup with the temporary access that came with the choice. Close the file when reading is cancelled, even if its provider never answers. Take no lasting grant, and release none, even when the library holds one for the same file. Give the backup picker its own launcher, so that its result can't reach a chapter import.
- Refuse a copy whose size differs from the one the provider gave. Without a size, show the preview. Say so when the file has no checksum, and whether its size was known. A matching size proves only that the copy is as long as the file was.
- Reserve memory before copying, and hold it until the preview is dropped. Scale the decoder's limits to the heap that is left beside an open chapter's file budget. On Android, decoded pages are outside that heap. Budget two bytes for each inflated byte and 512 for each record: the costliest generated file took 95 of the 112 MiB reserved for it on Android 16. Refuse when even the smallest share does not fit. When the library can also merge a backup, the limits scale to the preview's share of the budget, and the rest is kept for the merge.
- A new choice, closing, opening a chapter and receiving shared text in the same window end the earlier work and wait for its cleanup. With several windows, only the one that chose last shows and closes the backup, and its picker opens from that window even when another one is in front. A chapter reads nothing, and shared text opens nothing, until the cleanup of what was chosen before it is done. Neither waits for a later choice, and shared text does not close one. Only the latest choice can change what is shown. Keep none of it in saved state.
- Keep Aidoku files out with `readsAidoku = false`, and refuse a decoded one independently. Give unsupported formats one message that names no app, since an Aidoku file and an early Tachiyomi one can start alike.
- Report every problem in fixed words. Never show or log a failure's own text, which can hold the file's address.

What may be shown and what may be imported are decided in `AndroidExclusions`, beside the report, and not in the interface.

- **Withheld** records are only counted. Withhold titles in a hidden category, also when they are in an open one too, titles whose category is missing, and entries that merge a withheld title or one the file does not hold. Doubt spreads to every copy of a title, and to every category that shares an order or a stored name with a hidden one.
- **Blocked** records must not be imported. To the report's own, add hidden and open categories that the library would join, with their titles.
- Withheld titles that no hidden category would protect here must not be imported either. An entry that merges a title the file does not hold is always one of them, and so is whatever merges it, because nothing says what hid the missing title.
- Show a source only if a listed title uses it, and count the others. Show no reading dates, chapter names, notes, trackers, searches, addresses or file names.

`RestoreDecisions` says for each record whether an import takes it, or the first reason it does not. The preview adds up its answers, and a writer has to ask it too. It knows nothing about the library, so a writer settles names the library already has. When a title names one category again, only the first reference is taken and the others are counted as repeated. Groups that Renkan can't store keep their counts, have no checkbox and include nothing.

Saved searches start unchecked because they may contain private text. Show only counts and explain that the stored searches cannot yet be viewed or used. Validate root searches once under the preview reservation. Keep exact query text and accept only known inert filter shapes and class mappings. A single unsupported child excludes the entire search because the other app matches filters by position. Exceeding the overall budget ends the preview. A first import needs at least one included title, including one outside the library, or a category.

Count the selected records and their omissions separately from warnings about the whole file. A warning can describe a value Renkan keeps, such as a negative page number. Count source definitions without a usable name, including unused definitions. Separately report how many title and search references lack a reliable nonlocal source name. For visible titles use the exact source ID when a name is missing, repeated or unsafe. A search gives no permission to display a name.

Count chapters and fields when analysing the file. Reuse those totals when paging or changing groups. Use the same scaled limits for decoding, search validation and preparation. Before a write, check the displayed totals against a second count by position, including the first reason for every omitted record. Count an omitted field only if its parent is retained. Each group keeps its own selection even when nothing in it qualifies.

Count one custom-details record per title with any override. A blank or rejected custom cover still marks an override. Keep only its presence when discarding the address. Only a retained ordinary cover counts as an unsupported title field.

Compare only category names with the library, since Renkan can't reliably tell which account or file a title came from. `LibraryState.categoriesCurrent` says whether the last listing succeeded. Without it, say that nothing was compared. Never take it as no conflicts.

### Confirmation in an isolated library

The desktop app offers confirmation, within the [desktop limits](../capacity/restore-and-merge.md#desktop-limits-in-use). Those limits were measured through the capacity harness rather than in the app with its file dialog. Before preparing and again before writing, the desktop requires 72 MiB free on the disk that holds the library and refuses the write when it can't read the free space. Android still offers preview only. A confirmation flow needs a capacity policy for the open library and its staging directory. It can decline at any stage. Recheck the resident listing, available memory and database volume before writing. Wire limits bound decoding and mapping independently of this decision.

Keep the full preview reservation until the retained data has a proven upper bound. Refuse a fresh write if the remaining budget cannot cover preparation or if a required capacity check is unavailable. A receipt still permits inspecting another backup.

Before enabling writes for a platform and heap size, measure the limits together in the regular app with its picker. Include native memory, staging and database space, rollback, competing saves, the old and new listings held together during a refresh, rescans and another preview after restart. Test refusal just beyond each limit. A fresh write's limits cannot establish that a merge fits.

Hash the staged bytes through EOF below format detection, including gzip framing. If choosing the source app requires another read, require the same length and SHA-256 on both passes. Discard the copy before displaying the preview. Plain Protobuf with unknown size can only be previewed. A verified gzip stream has its own length and checksum.

Only the window that chose the file can confirm the displayed result. Bind that result to its decoded contents, selected groups, revision and current library listing. Changing groups invalidates consent even when the same groups are selected again. Paging alone preserves it. Keep saved searches off for each new choice. Rotation keeps the choice. Showing another library in its window ends it, also while its picker waits to open, unless the write has started.

## Consequences

People can check a backup of any supported app, including what would be left out, without changing their library. Counts still reveal that something hidden exists.

A file replaced by another of the same length while it is copied is not noticed unless its checksum fails. A plain Protobuf file that was already incomplete can't be recognised.

Once a file is open on the desktop, cancelling closes it, but a read that the system itself holds up ends only when the disk answers. Until then closing the preview, quitting and a chapter opened meanwhile wait for it, as they do for a chapter's file.

Large libraries can exceed the limits of a device with a small heap. iOS has no picker or gzip adapter yet, so it doesn't offer the screen.
