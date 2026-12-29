# ADR 0021: Linking imported titles to files and sources

## Status

Accepted on desktop. Decides the linking that [ADR 0019](./0019-imported-titles-without-pages.md) leaves to a later decision. Narrows what ordinary Add and Read from a source do in [ADR 0011](./0011-source-instances-and-remote-editions.md), and what adding files does in [ADR 0004](./0004-device-local-file-access-and-relink.md), for titles that came from a backup.

[ADR 0048](./0048-closing-while-the-library-opens.md) amends the order in which closing waits for a link, under **Writing and closing**.

[ADR 0032](./0032-reading-downloaded-chapters.md) amends **Chapters of a title linked to a source**: a chapter its source no longer lists opens when its current pages are completely downloaded, and still asks the source nothing.

The library screen offers **Link a file…**, **Link a folder…** and **Add to library** for eligible imported titles. The desktop app creates those titles by restoring or merging a backup. Android can't create them yet, and this stays Proposed there until Android offers restore.

## Context

A title imported from a backup has chapters, claims and history, but no pages. To read it, a person needs either files on this device or a source set up in Renkan. The backup can't say which of these is the same title: it names a source ID and keys from another device, and two libraries can use one source ID and one key for different titles.

Some sources build their keys from the server address the person entered. Komga, for one, puts it at the start of every title and chapter key. The same title then has another key when the other app used another spelling of the address, and a backup's keys contain a private address.

Renkan keeps a source's editions apart by instance and keys (ADR 0011), and an imported title's origin apart from both (ADR 0019). A merge leaves a title alone once files or a source lead to it ([ADR 0020](./0020-merging-a-backup-into-a-collection.md)). Ordinary Add from a source can restore a removed edition, and adding a folder can attach files to the edition that a bound chapter belongs to.

## Decision

**What a link is**

- A link gives an imported edition either files, chapter by chapter, or one source. Never both, and never a second source. The edition and its chapters keep their IDs, their imported origin and every imported fact. Nothing is merged, moved, adopted, split or retired. Nothing unlinks.
- A removed title can't be linked. The person restores it first.
- No table can enforce one kind of link, so the writer checks it.
- A link stores no progress, completion or history, and never asks a source for anything on its own.

**Membership stays separate**

- Linking never adds, removes or restores a title. Linking a source gives its edition the same membership as its import has, and both stay equal.
- **Add to library** is its own action, for an imported title outside the library that wasn't removed. It makes both the import and any source treat the title as a member. The membership the file stated stays as it was. Like removing and restoring, the action is refused while another action runs, waits for a merge that is being written, and is checked again when it runs.
- A linked title outside the library is read from where it shows, as a member is. Its chapters with linked files, and those its source lists now, open there, and the reader offers the same resume, Mark as unread and Clear imported reading that **Reading** describes.
- Only Restore brings an imported title back from Removed. ADRs 0004 and 0011 still decide how other titles come back.
- Adding a source title that has an imported origin leaves it as it is when it is a member that wasn't removed, and says that it is in the library already, without asking about other titles of the same name. Otherwise Add is refused, and the person is pointed to Add to library or Restore. Reading such a title keeps its IDs, membership and removal. Opening may still update its listing, as the chapters below describe.
- Adding files is refused when one of them is bound to a chapter of an imported edition. This is checked before anything is asked and again in the write, so no container is bound, no chapter is added beside the imported ones, no chapter gets new pages and nothing is restored.

**Agreeing**

- Add to library and both kinds of link belong to the window, the visit and the listing that showed them, to one title and, for a hidden title, to the one category that window reveals.
- A source link also belongs to the configured source as it was connected when the person found the title: its permission, approved sites, extension and the account it is signed in with.
- Another listing, leaving the window, hiding the category again or any change of the source ends the agreement, also for a dialog that is still open. Revealing the category again doesn't bring it back. The write checks all of it again.

**Linking files**

- From the chapter's place in the library, the person chooses a file or folder for one imported chapter. Nothing is matched by name or path, also for titles from files on the other device. Another chapter of the edition can be linked later in the same way.
- The chapter must have no pages and no file, the edition no source, and the chosen file or folder no binding of any kind. Its pages become the chapter's first revision.
- Access is kept as ADR 0004 says: only for committed bindings, checked again after the action. When the outcome can't be read, every grant is kept.
- Rescan and Relink treat linked chapters like any other chapter with a file. Rescan checks linked chapters too, also in titles outside the library that weren't removed.

**Linking a source**

- Only collections in the Android format can link a source. The title's source ID must be the exact decimal text of a configured source's ID, which is never 0.
- The first link of a collection's source asks which configured source it is. Before the person confirms, Renkan explains that every later link of that collection's source will use the same one, and that a link can't be undone. The choice says which source to use. It doesn't prove that it is the same account.
- The person finds the title themselves, by browsing or searching that source as usual. The backup gives nothing to the extension: no request, title, key, address, site to approve, suggestion or fallback. Its keys never appear on screen, in logs or in messages, and its names never appear in a refusal. Where ADRs 0019 and 0020 let an imported name show, it still shows.
- The source's own series key must be exactly the imported series key. When the imported title has chapters, at least one of the source's chapter keys must be exactly an imported chapter key. Nothing is trimmed, rewritten, changed in case, or compared by prefix, number, name or position. Renkan shows how many chapters match, how many are new and how many the source doesn't list, and the person confirms these numbers also when nothing was imported for the title.
- When an edition of that source already has the series key, under any edition key, the link is refused. The message is the same whether that edition is in the library, only read, removed or hidden, and names nothing. No edition or series is joined, split or adopted.
- Before the first link of a title, Renkan says that later imports of a backup will leave the whole title alone, also the chapters that have no file or source.

**Chapters of a title linked to a source**

| Chapter | Listed | Opens |
| --- | --- | --- |
| Listed by the source now | first, in the source's order | yes |
| Listed before and no longer | next, by its last place, then in the order it was stored | no, until the source lists it again, unless it is completely downloaded ([ADR 0032](./0032-reading-downloaded-chapters.md)) |
| Only in the backup so far | last, in the imported order | no |

- Each of the three groups is labelled.
- A chapter only in the backup gets no record of the source, so nothing can ask the source about it.
- A chapter the source no longer lists asks the source nothing until it is listed again. Images from a source aren't kept (ADR 0012), so a stored page count alone doesn't let it open. A complete download of its current pages does ([ADR 0032](./0032-reading-downloaded-chapters.md)), and is read from its files only.
- Moving to the next or previous chapter skips chapters that can't open. History opens a chapter only when the list could open it.
- When a later listing, from a refresh or from opening, first includes such a chapter's key, the chapter takes its place with the same ID, claims, bookmark and history. Editions without an imported origin keep the behaviour of ADR 0011.
- A listing that gives an imported chapter's key to another chapter of the same edition is refused as a whole.
- A source that lists chapters in another order changes only where they are listed. Pages that change inside a chapter are a new revision, which only Use new pages accepts ([ADR 0012](./0012-source-calls-through-a-request-broker.md)).
- A listing never renames an imported title: the name the backup gave stays.

**Browsing a source**

- Before Read or Add stores a new edition, Renkan looks for an imported title with the same source ID and series key, in a collection that has no source yet or has this one.
- When that title shows now and could be linked, the person chooses to link it or to keep the two apart. Keeping them apart lets Read or Add store the source's edition as usual, and that edition then refuses a later link to that title, as Linking a source says. When Read or Add stores nothing, nothing is kept and the choice is asked again.
- When more than one such title shows, from different collections, Renkan picks none. The person chooses one of them or keeps all apart. Each is shown with its collection's number and the day of its first import, as ADR 0020 shows collections. Titles not chosen are kept apart too.
- Otherwise, when the matching imported title is hidden, removed or its collection already uses another source, Read and Add go on as usual and nothing mentions it.
- Neither choice changes an edition that exists already or a chapter that is open.
- A hidden imported title also counts for nothing when Add asks whether to keep another title of the same name.

**Reading**

- What the other app said stays a claim (ADR 0019). A read flag never completes a chapter here.
- **Clear imported reading** stays available for a chapter with an active claim and no pages. A chapter with an active claim and pages offers **Mark as unread**, also before it was read here.
- Progress that doesn't exist yet belongs to generation 0.
- A reader may offer to go near the page where the other app stopped. It offers this only when all of these hold, and checks them again when the person accepts:
  - the collection is in the Android format, so pages count from 0
  - the stored page, counted from 0, is at least 1 and at most the number of pages minus 2, as stored and without clamping, so chapters of one or two pages get no offer
  - the claim is active in the current generation, and the file didn't say the chapter was read
  - the source's chapter or the chosen file matches exactly, and the translation agrees
  - the chapter still has the first pages stored after the link, without Use new pages or a reset since
  - nothing here has been read or saved for the chapter yet
- Accepting only moves the view. A place is saved only when reading settles there, as [ADR 0006](./0006-reading-progress-generations-and-completion.md) requires. Arriving this way never counts as reaching the end or toward completion. Nothing jumps by itself. When Renkan can't show that the pages are still those the other app read, or can't save the place safely, it offers nothing.

**Privacy**

- Whether a title came from a backup decides what an outdated listing withholds, not whether it has pages. Every imported title and its history stay hidden then, linked or not.
- A title that is shown only while it is open gives no permission to change it. A title outside the library in a hidden category can be changed from Outside the library only while that category is revealed there, and the write checks this again.
- A title linked to a source shows that source's name. The rules of ADR 0020 for imported source names stay.
- Refusals use fixed words: the library changed, the source changed, the title is kept separately, no chapter matches, or the title can't be linked. None names a title, key or address.

**Writing and closing**

- A link is an action of the library. It starts only while no other action runs and no restore or merge is being written or promised. A link that commits first ends every comparison of a merge, and the merge refuses when it checks again.
- Browsing happens before the action. Files are chosen and read during the action, as when adding files, and outside every transaction. No lock of the listing, its admission, open chapters or the writer is held while files or the network are awaited.
- One write transaction stores the link and checks again every fact it relies on: the source and account, membership, removal, existing links and keys, the chapters and their generations, and the files. Any difference refuses the whole link.
- The action can be cancelled while files are chosen and read. Once it hands the link to the writer, the write, the reading back and the check of access finish even when cancelled.
- Closing first stops links from starting and from reaching the writer. Admitting a link and registering it as the running action are one step, so closing sees every link it has to wait for. Closing then closes the open chapter, so its settled place and a pending mark are saved. It stops a link that hadn't reached the writer, waits for one that had until its access is checked, then waits for queued changes and a restore or merge being written, and closes the database last. Nothing is closed by force while a lock is held.
- After writing, Renkan reads the link back in a new transaction. That shows what the library holds, not which attempt wrote it. When it can't be read, the outcome stays unknown and nothing is tried again by itself.

**Merging**

- A merge leaves a linked title alone as ADR 0020 says, also its chapters without a file or source. Linking one chapter gives no permission to change another.

## Consequences

People can read imported titles from files or a source they set up, and keep the other app's claims, bookmarks and history on the same chapters.

On Android, eligible titles offer **Link to its source** in the **More actions** menu or in their details under **Outside the library**. When a title in a source matches an imported title, Renkan offers to link them. **Read** and **Add** ask about the link first. The reader can offer to go near the page where the other app stopped, as **Reading** describes.

When the other app used another spelling of a server address, no chapter matches and the title can't be linked to that source. Renkan doesn't guess. Real backups will show how often this happens.

A title that was read or added from a source before the backup was imported can't be linked to it, and the two stay separate. Linking the imported title first, or Renkan's question while browsing, avoids this.

Linking cannot be undone, and later imports leave a linked title alone. A long series of local files is linked one chapter at a time.

The link keeps every imported key and fact, and the membership the file stated, beside what the library shows. It copies no file path, grant, configured server, profile or credential into the imported facts. Imported keys may hold the other app's server address already, and stay as they were.

Sources run only on Android, so only Android links sources. Whether two profiles of one source can be told apart on a device, and how file access behaves there, still has to be checked on a device.

The decision is meant for the current schema, with no new table or column.
