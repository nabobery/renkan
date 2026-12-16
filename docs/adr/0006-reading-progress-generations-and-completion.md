# ADR 0006: Separate resume and furthest progress, unread generations, and verified completion

## Status

Accepted.

## Context

Readers frequently jump back to reread earlier pages, switch between continuous, single-page, and two-page layouts, resize windows, or manually mark a chapter unread while background decoding or saves are in flight. A single mutable page pointer loses furthest progress on rereads, lets stale async callbacks undo a reset, and risks marking a chapter read when a user merely opened at the end or skipped damaged pages.

## Decision

Model reading progress, completion, and history in `shared/src/commonMain/kotlin/app/renkan/library/storage/ReadingProgress.kt` and `shared/src/commonMain/kotlin/app/renkan/reader/ChapterCompletion.kt` around four explicit contracts:

1. **Separate resume and furthest points.** Persist the logical page reference (reconciled by content digest across revisions), normalized offset within the oriented page, reading mode, reading direction, and furthest point reached. Rereading updates where the chapter reopens without rewinding furthest progress. Opening, restoring, resizing, or entering a neighboring chapter without movement writes no progress or history.
2. **Unread generations.** Marking a chapter unread increments its `generation` and clears its saved position while preserving bookmarks, reading history, and prior generation completion records. Every `ReaderSession` binds to its opened manifest revision and generation; late saves from superseded revisions or older generations are rejected permanently.
3. **Atomic settled commits.** When scrolling settles, a page turns, or the reading layout changes, commit anchor, furthest point, eligible completion, and history in one SQLite transaction. Drain accepted saves on `close()` without saving unsettled movement, and surface a save-failure notice if persistence fails.
4. **Verified automatic completion.** Mark a chapter read automatically only when the user drove arrival at the final edge (or advanced on a one-screen chapter), a current frame drew every visible terminal page (including both pages of a final spread), and every page in the chapter passed validation and region decoding in the current attempt. In a chapter with a file, check skipped pages sequentially while at the end. Require PNG full compressed-stream validation (`PngStreamCheck`) alongside decoding before counting a page.
5. **No requests only for completion.** Never ask a chapter's source for a page just to complete the chapter, also after it was resumed. Reading ahead of the view stays as it is, and so does what item 4 requires. **Retry** asks again for the pages that failed and for no skipped one. When the person stays at the end of such a chapter and a page failed or was not read in this visit, offer **Mark as read** over the pages without holding up reading, and let the person dismiss it, since it covers part of the last page. It records what marking the chapter in the library records, against the revision and generation the reader opened. It works for a title that was only browsed or was removed, which stays out of the library. Opening, restoring or resizing at the end offers nothing.

## Consequences

Cold restarts restore the last settled position accurately across single, spread, and continuous layouts without false completions or resurrected progress after an unread reset. JPEG compressed data is still validated structurally plus decoded by band rather than full-stream verified, so an unrequested damaged region in a skipped JPEG is a known limit documented in [docs/building.md](../building.md).

A chapter from a source that is read over two visits stays unread until the person marks it, because evidence from the earlier visit is not kept. Jumping to its last page costs only the pages around it, whatever the chapter's length.
