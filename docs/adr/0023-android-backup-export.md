# ADR 0023: Exporting a Mihon or Komikku backup

## Status

Proposed. Private file preparation only. No export action is available in the app.

## Context

A modern `.tachibk` file contains a gzip member with one Protobuf message. The two apps give several fields different meanings. Neither a file extension nor a successful decode proves that a recipient will restore or merge a title safely. [ADR 0016](0016-offline-android-backup-decoding.md) describes the layouts.

## Decision

Prepare a file for Mihon 0.21.3 or Komikku 1.14.2 from one Android collection or the native source library. Use a single cancellable, bounded SQLite snapshot. End the read transaction before encoding, compressing or verifying. Refuse a file with no eligible titles. Exclude removed and hidden titles, hidden categories and their dependent records. Exclude imported titles linked to files or a source until the combined chapter order and reading state can be verified. Do not pick a winner when multiple profiles would share a source ID or multiple editions would share a key.

### What needs consent

Path-only identifiers are useful even without a reviewed rule for each source. Keep the exact stored text. Require one leading slash and valid path segments. Reject queries, fragments, device and absolute addresses, encoded separators, nested escapes and dot segments. Withhold local file names and absolute source identifiers. Before including paths, the screen must say “Title and chapter paths may contain private text. Anyone with the file can read it.” Require explicit agreement for this export, off by default. The grammar cannot tell a private word from a public one.

Notes and Komikku saved searches each need separate agreement. Only use a permitted source label with a visible title in the file. Never write settings, credentials, covers, trackers, feeds or extension data. Omitting categories also omits assignments. Explain that importing assignments may replace an existing category mapping.

### Saved searches

Komikku compares each incoming search against the rows present **before** the restore. It stores blank queries as null and compares them as empty strings. It stores absent, blank and `[]` filters as null and compares those as `[]`. Write a blank query as an empty string and always write field 3, using `"[]"` for absent or blank filters. This changes “filters not given” to “no filters” on a Renkan round trip. Keep other validated filter text verbatim. Emit each normalized source, name, query and filter tuple once. See the [recipient comparison and insert](https://github.com/komikku-app/komikku/blob/8a67013a8a2100647a35437b100e9b0b6dd21bac/app/src/main/java/eu/kanade/tachiyomi/data/backup/restore/restorers/SavedSearchRestorer.kt#L26-L46).

### Membership and reading

Write effective membership as favorite. Renkan's star is unrelated. Preserve add and membership dates in their original units only while membership still agrees. Never invent a date. Use live bookmarks, reading claims in the current generation and the actual resume page of the current revision. Never substitute the furthest page. Keep a duration only with the imported history time it describes.

### When publication can start

* **Android destination.** Keep Android publication off. A single-document picker can return an existing document after an overwrite prompt. Only consider a temporary tree grant with app-initiated creation. Require a complete, error-free child listing, a fresh document ID, an empty document and verified read-back. A listing can be stale. Test duplicate names, concurrent creation, revoked grants and interrupted writes with device providers before allowing them. An uncertain create or write must be reported without retrying or deleting the destination.
* **Capacity.** Set no default. Measure the projection, time blocking other saves, retained records, compressed staging space, verification decode and simultaneous backup work together. Measure desktop and small-heap Android runs. Restore and merge measurements do not establish export limits. Komikku and TachiyomiSY read whole documents and need separate recipient ceilings based on inflated bytes and record counts. No legacy output is enabled here.
* **Komikku dates.** Keep Komikku publication off. The recipient overwrote a newer add date on the emulator. Omitting the field also lost the date. A warning alone cannot preserve the recipient’s data. Enabling Komikku needs a decision on whether to support only restores into an empty library or accept the risk of overwriting dates.

Publication also needs confirmation bound to the exact reviewed snapshot, counts and choices. Recheck visibility, listing version and pending edits after the picker and before the first irreversible operation. A desktop link needs a short dedicated claim. A provider call must not hold the listing lock. Closing must account for an in-flight write. Report interrupted publication without exposing private names or paths.

## Recipient checks

On 20 December 2026, a fresh offline Android 16 arm64 emulator ran Mihon 0.21.3 and Komikku 1.14.2. For a repeatable input, run `AndroidExportSampleTest` on the JVM with `RENKAN_EXPORT_SAMPLES=1`. It leaves synthetic files under `shared/build/export/`. Restore the newer sample in each app with library and categories selected, plus saved searches in Komikku. Create another backup in the recipient after each restore and inspect its Protobuf fields.

Both apps kept source ID 42, the series and chapter keys, favorite membership, add date 1700000000000, chapter and viewer flags 4 and 2, bookmark and last page 9. Both changed the category order from 1 to 0 and kept the assignment to “Sample shelf”. Mihon kept the uninstalled source's label. Komikku left it out.

In the same Komikku library, restoring the newer file a second time still yielded one saved search with filters `[]`. Restoring the older sample next replaced the date with 1500000000000. Restoring the absent-date sample next left field 13 absent on re-export, which decodes as zero. All four re-exports contained one saved search. This exercise used one title, one chapter and no installed extension. It says nothing about large restores or the safety of writing to a chosen folder.

## Desktop measurement

On the same date, one Temurin 21 desktop JVM run of `AndroidExportCapacityTest` with `RENKAN_EXPORT_CHAPTERS=20000` used each of the four [capacity shapes](../capacity/restore-and-merge.md). Each library had 20,000 chapters with every hundredth key withheld, leaving 19,800. The read includes the SQLite projection. Preparation includes selection, gzip staging and verification. Times are rounded up to milliseconds. The heap figure sums individual heap pool peaks after resetting their counters and subtracts the pre-read usage. It includes garbage and the peaks may occur at different times.

| Shape | Read (ms) | Prepare and verify (ms) | Gzip bytes | Heap peak delta (MiB) |
| --- | ---: | ---: | ---: | ---: |
| Uniform | 71 | 154 | 131567 | 62.8 |
| Skew | 49 | 80 | 159036 | 24.6 |
| Largest title | 40 | 78 | 123293 | 25.2 |
| Wide text | 55 | 84 | 86262 | 37.4 |

These observations exclude competing work, native memory and the importing app. They do not set a release limit.

## Consequences

A file is an interchange of selected records. It cannot recover all Renkan state. The verification step checks file contents. The recipient checks above cover only those specific app versions and inputs.
