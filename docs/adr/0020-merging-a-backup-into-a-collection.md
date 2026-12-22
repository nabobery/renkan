# ADR 0020: Merging a backup into an imported collection

## Status

Accepted on desktop. Extends the writing and recovery rules of [ADR 0019](./0019-imported-titles-without-pages.md) to libraries that have content.

The desktop app compares, confirms and writes a merge, with separate memory shares for the preview and the merge and the [desktop limits](../capacity/restore-and-merge.md#desktop-limits-in-use). Android still offers preview only, and stays Proposed there until the shares have been [measured on a phone](../capacity/restore-and-merge.md#still-needed-from-a-physical-device), including the memory used by SQLite.

## Context

ADR 0019 imports into an empty library only. A person who exports again from the other app, or who has a second library there, needs the new records added to what Renkan already has. The stored rows may have changed since the first import: titles were removed, categories renamed, reading started over.

A comparison is made and confirmed before anything is written. Other saves can happen in between, and the app can end at any point of the write.

## Decision

**What a merge may touch**

- The person chooses the collection, or a new one that matches nothing. Match titles, chapters, categories and searches only by the exact keys of that collection.
- A collection of its own gets new copies of the records that the person chose and that can be stored, also when another collection has the same ones. It reuses no record of another collection and changes none.
- Categories belong to the whole library. A title in the new collection can still be filed under an open category that the person chose to reuse by name.
- The comparison warns when a title of the file matches a visible one in any collection at that moment. It leaves out titles that are excluded, ambiguous or private. The warning doesn't depend on the groups chosen later, so it doesn't say that the title will be added. Without it there can still be a copy, and there can be one later.
- A change of only the warning refuses nothing. The warning replaces no check of the destination, the agreements, hidden titles, the proposed writes or the totals.
- Leave a title alone when it was removed, when files or a source lead to it, or when its stored origins contradict one another. Never change whether a title is in the library.
- Add what is missing. Replace a stored value only for one item that the person accepted by itself. Never write Renkan's own progress, completion, history or reading generation.
- A merge may create a hidden category whose name nothing here has.
- Never file a title again under a category that the person took it out of.
- Fill missing reading claims together only where nothing was ever said about reading the chapter. A stored false, 0 or negative page counts as something said. Only an accepted single item replaces it.
- When a title is in the right category already but the imported assignment is missing, store only the imported assignment. When the imported one exists and the person unfiled the title, leave both.

**Choosing and comparing**

- Compare only after the person chose where the file belongs. For a collection they also say that the file is from the same library, and whether it is from the same device. Nothing is chosen for them, since no backup names its account or profile.
- Collections have no name, so show a number, the day of the first import and how many titles show now. The number follows the order of the first receipts. Read receipts in pages with a limit for each visit, and say how many collections weren't found. With more than 1,000 collections only a new one can be chosen.
- Name a source of the file before the comparison only when a listed title of the file uses it. Give the number of the others.
- A comparison belongs to one version of the listing. When the library changes, withhold it, the collections and every agreement at once, and compare again. The kinds of records chosen stay.
- A change of the kinds of records ends the three agreements by number below, because their numbers can change with it. Show no numbers until the new ones are known. Until then accept no answer or single item either, since it would be one for the earlier kinds.
- Reserve memory for each comparison from a share of its own, which the decoded file can't use. The decoded file reserves from the rest, so a large file never leaves a comparison without room. Release a comparison's memory when it is refused, replaced or left. The first facts are gone before the next are read.

**Agreeing to what stays hidden**

The names of hidden titles and categories are never shown, so a person agrees to them by number. There are three agreements, all off at first:

| Agreement | Numbers shown |
| --- | --- |
| Change what is hidden here | Titles hidden here that can change and for which the file has something of the chosen groups, and titles not hidden here that the file puts in a hidden category the library has |
| Create hidden categories | New categories that start hidden |
| Hide titles that show now | Titles that show now and that the file would hide, in whichever category |

- A title can need two of them. One that shows now and goes into a hidden category the library has needs the first and the third.
- The numbers follow the chosen kinds of records, and never depend on these agreements. A person sees the same number before and after agreeing.
- A hidden title without the imported assignment that protects it gets only that assignment, and only with categories chosen and the first agreement. Everything else of the title waits for a new comparison.

**Identity of an attempt**

- A merge uses the receipt of ADR 0019 with three more parts: that it is a merge, the version of the merge rules, and a SHA-256 of the decisions. The digest covers the destination, the exclusions, every choice, every agreement with its numbers, and every proposed write. A fresh import has neither version nor digest.
- What the library held is not part of the identity, so a retry needs nothing but the attempt. The order in which choices were made and the page on screen don't count either.

**Writing**

- In one write transaction, look for the receipt first. The same attempt gets its receipt back, and the merge reads and writes nothing else. Before the commit the library still settles its source connections, as in every write transaction. Another attempt with that ID is refused.
- Then compare again on the same connection, with the same choices and limits. Any difference in what the decision rests on refuses the whole attempt and stores nothing. Nothing retries by itself, because the person agreed to something else.
- Each write has to change exactly one row. The totals have to equal the reviewed ones. Every title that must stay hidden has to be in a hidden category.
- Read the receipt back and compare all of it before the commit.
- A merge that changes nothing writes no receipt. It is checked in a read transaction.

**Confirming**

- Review fixes the choices on screen. Any other choice, another comparison or another listing ends the review, also when the same choices come back. Turning pages keeps it. Only the frame that shows the review can confirm it, in the same window and visit.
- A file that may be incomplete can be compared but not imported.
- Review reserves a second part of memory for one more set of facts, the plan and the writer, beside the comparison that stays shown. Without it nothing is offered for confirmation. Once nothing has to be waited for, Renkan asks again whether the file may stay and whether that second part is enough.
- A review that changes nothing only looks at the library again. When the library changed meanwhile, Renkan compares again and every agreement ends.
- The write is promised only while the library shows the listing that was reviewed, no action runs, and no change to how the library is organized was accepted without being shown yet. From then on actions wait for the merge to end, and such changes wait for it without a lock. Saving a place in a chapter, sources and repositories only wait for SQLite. Nothing waits for a chapter to close.
- A promised merge finishes even when the person leaves, closes the window or opens a chapter. Closing the library waits for it and for the read of its receipt when the write's result was lost, and no merge is promised once closing waits. Afterwards the session keeps only the attempt and its totals.
- A receipt that the library holds already for the attempt is taken as the result only while the reviewed listing still shows and an action could start, so not while an action runs or a removal or restore waits to be shown. Another change that is accepted and not shown yet doesn't stop it, since it writes nothing.
- The current result and the last receipt are shown apart. A refused merge says whether the library changed or grew too large, and the earlier receipt stays shown. When the result can't be read, Renkan reads the receipt of that attempt again by its ID when asked. It never writes the attempt again and never takes the latest receipt as proof of it, also when the receipt is missing, reads keep failing or a rollback may have failed. The latest receipt is read only at start. When that first read fails, checking again is still the start, since the process knows of no attempt, so it reads the latest receipt again.

**Order of imports**

- Give each receipt the next number of one sequence in its own transaction. The clock can go back, and SQLite may change row IDs that no column names, so neither decides which import was last.

**Names of sources**

- A stored source name can come from a search or from a hidden title. Keep a separate permission to show it, tied to the exact text. Only a title that may be shown grants it, together with the file that has the name. A different name in a later file replaces nothing.
- Show the name only while the collection also has a visible title of that source that wasn't removed. Otherwise show the exact source ID.
- A comparison calls a source by the same rule. Two titles that look alike on screen, also after long names are shortened, can't be accepted one by one.
- A merge may store only a permission or a missing name. That is a write with a receipt, and no count changes for it.

## Consequences

**A fresh import shows less than before.** When a person reveals a hidden category, a source name that only hidden titles support no longer shows there. The exact source ID shows instead. The name stays stored. The upgrade grants permission only for sources that have a visible title at that moment, since older libraries don't record where a name came from.

A change in an unrelated part of a compared title can refuse a whole merge, also when a chapter is replaced in a title that gets new chapters. The person then has to compare again.

The decoded file and two comparisons are in memory during the write, and changes to how the library is organized wait for it. [Restore and merge capacity](../capacity/restore-and-merge.md) records the memory and wait times on an emulator and on desktop.

Because a merge has its own share, a library that can merge reads a smaller backup than one that only restores. On the smallest heap measured, the preview admits about 48,000 records instead of 67,000. That is still well past a 20,000 chapter library.

A crash between the commit and its acknowledgement is safe only if recovery reads the receipt by the attempt's ID. The latest receipt doesn't prove that a certain attempt succeeded.
