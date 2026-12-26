---
name: renkan-reader-invariants
description: Use when editing ReaderSession, ChapterCompletion, layout, page decoding, resource budgets, archive indexing, or reader recovery paths in Renkan.
---

# Renkan reader invariants

Protect memory bounds, data integrity, and reading progress accuracy across continuous and paged reading.

## Archive and decoding bounds

- Validate ZIP headers, local-to-central entry agreement, strict UTF-8 entry names, safe relative paths, and byte caps before indexing or reading. Keep `ZipPreflight` aligned with `commons-compress` so preflight and reader never disagree on archive structure.
- Reserve decoder slots, input bytes, and decoded pixel budgets through `ResourceBudget` before opening decoders or allocating bitmaps. Release every reservation and close decoders, streams, and staged files in `finally` paths on error and cancellation.
- Decode tall images in horizontal bands; never materialize a full tall raster in memory.
- Apply EXIF orientations 1 through 8 identically across `AndroidPageImaging` and `DesktopPageImaging`, including inverse region mapping for cropped bands and mirrored orientations.
- Isolate damaged individual pages in sequence so valid neighboring pages still open while automatic completion stays blocked.

## Progress, generations, and completion

- Keep resume position separate from furthest progress so deliberate rereads update resume without rewinding furthest progress.
- Never write reading progress or history on chapter open, restore, resize, or layout-free chapter entry.
- Bind every `ReaderSession` to its chapter revision and unread generation. Reject late writes from superseded revisions or older generations, and never let a generic failure overwrite a `CHANGED` or `RESET` notice.
- Keep unsettled movement out of persistence on `close()`. When adding or updating save-error recovery, retain only the latest failed settled save, retry on next `settle()` or once after draining in-flight saves on `close()`, and clear the unsaved notice only when the latest save succeeds.
- Require all three conditions for automatic completion: user-driven arrival at the final edge (or forward action on a one-screen chapter), a drawn frame covering every visible terminal page (both pages on a final spread), and current-attempt validation plus decode evidence for every page in the chapter.
- Never ask a chapter's source for a page only to complete the chapter. Skipped pages are read at the end only for chapters with a file and for the pages a download keeps in its files. A chapter from a source, or a partial download, offers **Mark as read** there instead, with the opened revision and generation. A kept page is never evidence until it is read and decoded in the current visit. See [ADR 0012](../../../docs/adr/0012-source-calls-through-a-request-broker.md) and [ADR 0032](../../../docs/adr/0032-reading-downloaded-chapters.md).

## Deterministic tests

- Synchronize reader tests on state emissions (`StateFlow`, published notices, explicit barriers) rather than `delay(...)`. When nothing signals the condition, poll it until a deadline, as `awaitAttempts` does. Reserve other bounded `delay(...)` waits only for negative assertions proving an unwanted write or callback did not run.
- In test fakes (`Saves`, `FakePages`), capture scripted `failWith` and barrier references before incrementing attempt counters or signaling readiness.
- Re-run changed `ReaderSessionTest` suites multiple times with `--rerun` to catch timing races.
