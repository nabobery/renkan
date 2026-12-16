---
id: reader-session
name: Reading session, progress and decoding
paths:
  - "shared/src/*/kotlin/app/renkan/reader/**"
  - "shared/src/*/kotlin/app/renkan/ui/ReaderScreen*.kt"
  - "shared/src/commonMain/kotlin/app/renkan/library/storage/ReadingProgress.kt"
  - "shared/src/jvmAndIosTest/kotlin/app/renkan/library/storage/ReadingProgressTest.kt"
  - "shared/src/jvmAndAndroidMain/kotlin/app/renkan/library/LibraryController.kt"
  - "shared/src/commonMain/kotlin/app/renkan/library/index/PageImageCheck.kt"
  - "shared/src/commonMain/kotlin/app/renkan/library/index/WebpCheck.kt"
  - "shared/src/commonMain/kotlin/app/renkan/library/index/LosslessStart.kt"
  - "shared/src/jvmAndAndroidMain/kotlin/app/renkan/library/index/ChapterPages.kt"
  - "shared/src/jvmAndAndroidMain/kotlin/app/renkan/library/index/PngStreamCheck.kt"
  - "shared/src/jvmAndAndroidMain/kotlin/app/renkan/library/index/LocalChapterIndexer.kt"
  - "androidApp/src/main/kotlin/app/renkan/android/RenkanApplication.kt"
  - "desktopApp/src/main/kotlin/app/renkan/desktop/Main.kt"
  - "shared/src/jvmTest/kotlin/app/renkan/library/ChapterReadingTest.kt"
---

`ReaderSession` runs decoding, saving, layout and reloading concurrently. State a
concurrency finding as an interleaving: the two operations, the order in which
they run, and the wrong result the person sees. Without that order, leave the
finding out.

Trace these sequences through a changed path:

1. A save or decode finishes after `markChanged()`, `markReset()`, `reopen()` or
   `close()`.
2. `setViewport()` or `setLayout()` runs while a decode is in flight.
3. `retry()` starts a new attempt while the previous attempt still reports rows
   to `ChapterCompletion`.
4. Cancellation arrives between `reserve()` or `tryReserve()` on a
   `ResourceBudget` and the allocation it covers.
5. Reading a page fails after `ReaderResources` created its private file.

For completion, look for a way to mark a chapter read without the person reaching
its end, or with a page that never decoded. A missed completion is a smaller
defect than a false one. `PngStreamCheck` is part of that evidence, so a PNG it
wrongly accepts can complete a chapter.

A chapter from a source is never asked for a page only to complete it. Look for a
request whose only purpose is evidence. Pages around the view and pages the person
retries may be asked for. Its end offers `markRead()` instead, which records what
the person says and needs no evidence. That is not a false completion. Report it
when it can run without that choice, or against a revision or generation other
than the one that was opened.

For decoding, compare the bytes reserved with the bytes held at the peak. The
orientation copy in `AndroidPageImaging` holds two bitmaps at once, and the
reservation must cover both. `wholeImageBytes` from `PageImageCheck` is added to
the reservation for images that decode as a whole, so a value that is too small
or that overflows breaks the limit without an error. Report a reservation that is
released before the memory or decoder it covers.

A lossless or transparent WebP makes a decoder keep the whole image, and a few
bytes can ask for large decoding tables. `WebpCheck` and `LosslessStart` estimate
that memory, so look for a file that needs more than they state. Android's
decoder fills rows it has no data for and reports success. `AndroidPageImaging`
decodes the last rows first, so a page cut short fails. Report a path where such
a page can still count.

ADR 0006, ADR 0014 and `docs/building.md` accept that JPEG and WebP data is
checked by structure and by decoding, not as a full stream. A damaged region of a
skipped JPEG or WebP can therefore count as read.
