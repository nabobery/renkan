# ADR 0032: Reading and completing a downloaded chapter

## Status

Proposed. Built for the reader on Android. The desktop downloads nothing and reads no downloads yet. Amends [ADR 0021](./0021-linking-imported-titles.md), which kept a chapter its source no longer lists from opening only because images from a source were not kept: a complete download of its current pages now opens it. Builds on the store of [ADR 0029](./0029-downloaded-chapters.md) and the requests of [ADR 0030](./0030-downloads-give-way-to-reading.md), and changes neither. The queue's own screen is not built yet.

## Context

[ADR 0029](./0029-downloaded-chapters.md) keeps downloaded pages as private files, one copy per revision of a chapter, and [ADR 0030](./0030-downloads-give-way-to-reading.md) downloads them through an opening. Nothing read them back: a downloaded chapter still opened through its source, which needs a connection.

Completion ([ADR 0006](./0006-reading-progress-generations-and-completion.md)) needs evidence for every page from the current visit. A chapter with a file reads its skipped pages at the end to get it. A chapter from a source never asks the source for a page only to complete the chapter ([ADR 0012](./0012-source-calls-through-a-request-broker.md)), and offers **Mark as read** instead. A downloaded chapter sits between them: some or all of its pages are files on this device.

A kept file can change under the app: the device can lose or damage it, or another process can write to it. The store checks its size and digest on every read, and that failure must lead the person to download the page again, not to a message about the source.

## Decision

### Where a chapter's pages come from

A chapter opened for reading has one of three origins:

| Origin | Pages | Skipped pages read at the end | Mark as read |
| --- | --- | --- | --- |
| Files | Its file or folder | Every page without evidence | Never |
| Source | Its source, page by page | Only pages the person retried | Offered |
| Download | Its copy's files, and its source for pages the copy lacks | Pages in the copy's files, and pages the person retried | Offered only while the copy is not complete |

- A chapter opens from its download when it has no file, the person did not choose **Use new pages**, and the copy of its current revision is not being deleted. The copy is leased before its rows are read.
- A page the copy keeps is read from its file, through the checks indexing makes and against the digest it was kept with. A page it lacks is looked up in the copy's rows again, since the download may have kept it since, and otherwise read from the source.
- The source is opened only when the first page the copy lacks is read, so a complete download asks nothing of it.
- A chapter whose source no longer lists it gets no source. A page its copy lacks then fails, and asks nothing. The source checks that it still lists the chapter once it is held, before each request, so a chapter a refresh stopped listing while it was open asks nothing more either.

### Completion

- A page counts toward completion only when it was read and decoded in the current visit. Being kept is not evidence.
- When the person reaches the end, the reader looks the copy's rows up again and then reads the pages without evidence that are in its files. A copy that completed while the chapter was open therefore completes the chapter as a file does. These checks run once at each arrival at the end, as they do for files.
- The source is never asked for a page only to complete the chapter. A partial download offers **Mark as read** once those checks ended, when a page failed or lacks evidence that no file can bring. A complete download completes like a file and never offers it. A failed page stops the checks, but the copy's rows are still looked up again once the person settles at the end, before **Mark as read** is offered, so a download that completed while the chapter was open doesn't offer it.
- Every other rule of completion still holds: the person's own arrival at the final edge, a drawn frame covering every visible terminal page, both pages of a final spread among them, and evidence for every page.

### A damaged download

- A kept page whose file is missing, is a link, or reads back with another size or digest fails as a damaged download. The reader offers **Download again** and **Retry**, and says nothing about the source.
- When the device fails to tell what a kept page's file is, to open it or to read it, the page is not damaged: the reader offers **Retry**, and **Download again** stops without deleting or forgetting anything, as [ADR 0029](0029-downloaded-chapters.md) keeps the rows of a file it can't inspect.
- **Download again** reads every kept page of the copy back. It deletes the file of each page that does not read back, then forgets its row, so a download keeps only those pages again. While the row is there, no download writes the page, and a crash between the two loses only the row at the next start. Cancelled before it deletes a file, it changes nothing. Once it began deleting, it finishes and forgets the pages it deleted. Pages that read back stay. When the copy's folder became a link, it deletes and forgets nothing and fails as storage that can't be used, so later pages can still be kept once the folder is a folder again. One repair runs at a time, so none forgets a page that was downloaded again after another one judged it, and a download running meanwhile keeps again the pages a repair forgot before it ends. Of an edition outside the library, which the queue does not take, it forgets nothing and says to add the title. It checks the title again once it found damaged pages and before it deletes any, and removing the title waits from then until the chapter is asked for, so a title removed while its pages are read back loses nothing.
- It then asks for the chapter as the person, with `enqueue`. A request that failed is retried, and one the person paused is resumed. Any other request stays as it is: one waiting for the person to confirm another account keeps waiting, since that confirmation belongs to the queue.
- **Retry** opens the chapter's pages again, which reads the pages kept since.
- While **Download again** is being asked for, the reader says so and doesn't offer it again. Then it says what came of it: that the damaged pages are queued to download again, that the download waits for the person to confirm the source's different account, which Renkan can't do yet, that the title must be in the library, or that the device couldn't read the download. Leaving the chapter in any way, also for the next one or for new pages, clears what it said, also while it is still being asked for: that goes on and says nothing more, so the next chapter shows nothing of it and can ask for its own.

### Deleting a download that is being read

The open chapter holds the copy's lease until it closes or a retry replaces its pages. Deleting the copy waits for that lease, as [ADR 0029](./0029-downloaded-chapters.md) decides. Pages read meanwhile still come from the files the lease keeps, and nothing is added to the copy. The next opening finds no copy and reads from the source.

### New pages at the source

- **Use new pages** in the reader reads the source's new pages, as before, and leaves the download of the earlier pages as it is.
- **Use new pages** on a chapter whose download failed because its source lists other pages works outside the reader. When the library still has the pages the download began with, Renkan asks the source for the new ones, as the reader would. It then points the request at the pages the library has now and retries it, with `usePages` and `retry`. It isn't offered for a chapter its source no longer lists, and when the source stopped listing it after the offer was shown, even while Renkan waited for the source, the source is asked nothing. Nor is it for a title outside the library, and pages the source lists while the title leaves the library, or while a refresh stops listing the chapter, are not stored, so a complete download of the pages it had stays current. When the source doesn't answer, Renkan says why, as the reader does, and the request stays as it was. The write checks again that the request still failed for that reason with the same pages, that the source lists the chapter and that its title is in the library, and rolls both steps back when either changes nothing, so the person is told the download changed rather than that the pages are the same.
- The copy of the earlier pages stays. A copy the person chose to keep stays until the person releases it, as [ADR 0029](./0029-downloaded-chapters.md) decides.

### Where a downloaded chapter opens

- The chapter list shows whether a chapter's current pages are downloaded, partly downloaded, or have new pages at the source to download.
- A chapter its source no longer lists opens from the library, from Outside the library, from the history and as a neighbour, when its current pages are completely downloaded. A partial download doesn't open it, since the pages it lacks would have to come from that source. A chapter only the backup has still never opens.
- The history marks such a chapter as downloaded and opens it. Without a complete download it shows that the source no longer lists it, and doesn't open, for a title from a source as for a linked title.
- Whether such a download is complete is decided once the store leased it, after it compared its files with the rows. A download the rows called complete that lost a file before then doesn't open the chapter, and the source is asked nothing.
- A chapter of a title from a source opens when sources can be read on the device and the source still lists it, or from a complete download. One linked to a file opens from the file's pages.

### One store, opened late

The Android app opens the store at `noBackupFilesDir/offline` when a chapter first needs it, after the store compared its files with the library's rows. When another process owns it, or it fails to open, chapters open from their sources, and one the source no longer lists can't open.

## Consequences

Downloaded chapters read and complete without a connection. A complete download is read only from files, so reading it costs no request, and completing it needs no source.

A partial download asks the source for the pages it lacks while reading, as any chapter from a source does, and reading it does not add those pages to the copy. Only the queue adds pages.

A damaged file costs one page's download, not the copy. Reading every kept page back on **Download again** costs time for a large copy.

Deleting a download waits until the person closes the chapter. A person who deletes the download of the chapter they are reading keeps reading it until they leave.

No table or column changes.
