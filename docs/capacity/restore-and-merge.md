# Restore and merge capacity

This records what restoring and merging a backup cost on generated libraries, and proposes the most each platform and heap class should admit. The desktop app restores and merges within the [limits below](#desktop-limits-in-use). Android offers neither yet: its [limits](#android-limits-encoded-but-off) are encoded but unused, and [ADR 0020](../adr/0020-merging-a-backup-into-a-collection.md) keeps merging unavailable there. One phone has been measured, below.

The harness is in `shared/src/capacityTest`, and the scripts that run it are in [`tools/capacity`](../../tools/capacity/README.md). Each run drives the real `LibraryController` and `RestoreController` through a generated Mihon backup, in a fresh process with fresh data. The raw results stay under `shared/build/capacity/`. No backup, library or path is committed.

## Where and how it was measured

| | Emulator | Desktop |
| --- | --- | --- |
| Device | `sdk_gphone64_arm64` emulator, API 36, arm64, memory class 192 MiB, large 512 MiB | Apple M4 host, 16 GiB |
| Runtime | ART, test APK with `largeHeap` | Temurin 21.0.13.1+2, one JVM per run with `-Xmx` set to the class |
| Heap classes | 192 and 128 MiB, held at the class by unused allocations above it | 512, 1024 and 2048 MiB |
| Budget given to the restore | 112/192 of the class: 112 and 74.7 MiB | 112/192 of the class: 298.7, 597.3 and 1194.7 MiB |
| Runs | 5 fresh runs for each entry of [`matrix.txt`](../../tools/capacity/matrix.txt) at each class, 350 in all | The same, 525 in all |
| When | 2026-12-18, 20:11–20:56 UTC, plus 15 reruns at 21:02–21:03 UTC | 2026-12-18, 21:03–21:38 UTC |
| Merge re-run | 2026-12-19, 15:50–16:10 UTC, 140 runs, plus 25 repeats at 16:23–16:25 UTC | 2026-12-19, 16:10–16:22 UTC, 180 runs |

The merge rows come from the re-run, which measured the library after a merge got its own share of the budget. That covers `merge` in all four shapes at every size and class, and on the emulator also uniform restores of 20,000 and 200,000 chapters, to check that a restore that can't merge is unchanged. The restore, cold, rollback and refusal rows come from the first matrix. Its merge rows measured the single shared budget, which no longer exists, so they are left out.

The libraries hold 1,000, 20,000 and 200,000 chapters, in four shapes: uniform titles, a skewed library with one large title, one title holding every chapter, and text that takes two bytes a letter. Each also has categories, assignments, history and saved searches. A merge first imports a tenth of the library, binds 100 local chapters, then merges the whole backup into it.

The emulator and the desktop are kept apart throughout. An emulator runs on the host's storage and CPU, so its timings say little about a phone's, and its memory class is the image's, not a real device's.

### Repeated runs

No other build ran on the machine during the kept runs. An earlier emulator matrix overlapped other builds and stopped on a harness fault, so it was discarded and the whole matrix was run again. Of the kept runs, these were repeated:

- `rollback`, uniform, 200,000 chapters, at 192 and 128 MiB. Every first run failed because the rollback scenario did not expect the preview limits to refuse the file before the write. The harness was fixed and all ten repeated.
- In the emulator re-run, three stretches (15:51–15:53, 15:57–15:59 and 16:03–16:07 UTC) ran far slower than the rest, while processes of an unrelated project were using the host's CPU. Writes there took up to 12.3 s, including the 20,000 chapter restore at 192 MiB, which this change does not touch and which wrote in 948–1,108 ms outside them. The five groups that ran in those stretches were repeated at 16:23–16:25 UTC, and the repeats replace them: merge of the largest title at 1,000 chapters and the uniform restore at 20,000 at 192 MiB, and merges of the skewed, largest-title and two-byte libraries at 20,000 chapters at 128 MiB.

## Scenarios

| Scenario | What it does |
| --- | --- |
| `restore` | Restores into an empty library. A save and a listing are asked for while the write runs, and wait behind it. Then a bookmark relist, a rescan with nothing connected, a reopen, and integrity and foreign-key checks. |
| `cold` | Opens, in a new process, the library a `restore` of the same run kept. |
| `merge` | Imports a tenth of the library, then merges the whole backup into it with the budget split into a preview share and a merge share, as a library that can merge splits it. |
| `rollback` | Restores into a database that cannot grow past its first title, then restores the same file where it can. |
| `noCapacity` | The capacity cannot be established, so the file is refused before anything is written. |
| `overCap` | The library is one chapter over the cap the run sets, so it is refused before anything is written. |

## Thresholds

The gates are experiment thresholds, not observed limits or promises. The 2 s timings and the 20,000 chapter size are provisional development targets, not device limits. A boundary holds when it has at least five fresh passing runs and no failures, and when every passing run holds every gate:

- the write, competing save, reading-place save, post-commit publication wait, and the first listing take at most 2 s, and the bookmark relist at most 1 s. The competing save is a category save that stands in for a reader's. The reading-place save is the reader's own, and only runs from after it was added record it
- a reopen and a rescan with nothing connected take at most 5 s
- the Java peak, less the unused allocations, leaves 20% of the class free
- free space on the database's volume is at least 1.25 times the database's growth plus 32 MiB

Native headroom has no budget yet. The figures below report native peaks, but the gate reads `undefined` until a native budget is chosen.

## Results

The post-commit publication wait (named `competingListing` in the kept raw results) ends at any newer listing observed after commit, which may come from the restore or competing save rather than the retry request. The tables use overall memory peaks; samples spanning phase changes still count there, while future phase peaks omit them.

The kept rescan timings used an immediate activity read to confirm admission; future runs wait for a newer listing and idle activity so a fast completion cannot cause a false failure. The kept skew backups placed rounding remainder in the last title; future backups distribute it from the start of the tail to preserve non-increasing sizes. These libraries have the same chapter totals but different tail distributions.

### Emulator

Every figure is the worst of the passing runs. "Save waits" is the competing save, which waited at least as long as the post-commit publication wait in all 260 runs that measured both.

| Heap class (MiB) | Scenario | Shape | Chapters | Passed | Outcome | Write (ms) | Save waits (ms) | First listing (ms) | Bookmark relist (ms) | Reopen (ms) | Rescan (ms) | Mixed / local-only rescan (ms) | Java peak (MiB) | Native peak (MiB) | PSS or RSS (MiB) | Database + journal (MiB) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 192 | cold | uniform | 1,000 | 5/5 | imported | - | - | - | - | 32 | - | - | 4.2 | 6.6 | 82 | 1.1 |
| 192 | cold | uniform | 20,000 | 5/5 | imported | - | - | - | - | 125 | - | - | 9.3 | 8.2 | 81 | 13 |
| 192 | cold | uniform | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | - | - | - | - | - | - | - | - |
| 192 | nocapacity | uniform | 1,000 | 5/5 | refused | - | - | - | - | 1 | - | - | 4.2 | 6.4 | 79 | 0.5 |
| 192 | overcap | uniform | 1,001 | 5/5 | refused | - | - | - | - | 1 | - | - | 6.3 | 7.5 | 79 | 0.5 |
| 192 | restore | largesttitle | 1,000 | 5/5 | imported | 63 | 71 | 7 | 7 | 6 | 7 | - | 11 | 8.0 | 81 | 1.2 |
| 192 | restore | largesttitle | 20,000 | 5/5 | imported | 925 | 993 | 72 | 31 | 39 | 55 | - | 19 | 12 | 104 | 12 |
| 192 | restore | largesttitle | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | - | - | - | - | 4.2 | 6.3 | 79 | 0.0 |
| 192 | restore | skew | 1,000 | 5/5 | imported | 96 | 132 | 36 | 8 | 6 | 9 | - | 11 | 8.1 | 90 | 1.3 |
| 192 | restore | skew | 20,000 | 5/5 | imported | 941 | 1027 | 96 | 38 | 48 | 65 | - | 17 | 12 | 103 | 13 |
| 192 | restore | skew | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | - | - | - | - | 5.7 | 6.4 | 79 | 0.5 |
| 192 | restore | uniform | 1,000 | 5/5 | imported | 75 | 85 | 9 | 13 | 10 | 14 | - | 11 | 8.1 | 90 | 1.3 |
| 192 | restore | uniform | 20,000 | 5/5 | imported | 1098 | 1182 | 83 | 42 | 65 | 71 | - | 21 | 12 | 106 | 13 |
| 192 | restore | uniform | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | - | - | - | - | 27 | 14 | 112 | 0.5 |
| 192 | restore | widetext | 1,000 | 5/5 | imported | 78 | 87 | 10 | 10 | 6 | 9 | - | 11 | 8.2 | 90 | 1.3 |
| 192 | restore | widetext | 20,000 | 5/5 | imported | 1122 | 1215 | 92 | 46 | 55 | 63 | - | 21 | 13 | 107 | 14 |
| 192 | restore | widetext | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | - | - | - | - | 28 | 14 | 129 | 0.5 |
| 192 | rollback | uniform | 1,000 | 5/5 | notApplied | 8 | - | 8 | - | 8 | - | - | 11 | 8.4 | 92 | 1.3 |
| 192 | rollback | uniform | 20,000 | 5/5 | notApplied | 5 | - | 85 | - | 61 | - | - | 18 | 12 | 104 | 13 |
| 192 | rollback | uniform | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | - | - | - | - | 28 | 14 | 113 | 0.5 |
| 128 | cold | uniform | 1,000 | 5/5 | imported | - | - | - | - | 26 | - | - | 4.5 | 6.6 | 81 | 1.1 |
| 128 | cold | uniform | 20,000 | 5/5 | imported | - | - | - | - | 133 | - | - | 9.6 | 8.2 | 81 | 13 |
| 128 | cold | uniform | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | - | - | - | - | - | - | - | - |
| 128 | nocapacity | uniform | 1,000 | 5/5 | refused | - | - | - | - | 1 | - | - | 4.4 | 6.4 | 80 | 0.1 |
| 128 | overcap | uniform | 1,001 | 5/5 | refused | - | - | - | - | 1 | - | - | 6.5 | 7.5 | 80 | 0.5 |
| 128 | restore | largesttitle | 1,000 | 5/5 | imported | 68 | 77 | 9 | 6 | 4 | 7 | - | 11 | 8.0 | 80 | 1.2 |
| 128 | restore | largesttitle | 20,000 | 5/5 | imported | 888 | 952 | 66 | 30 | 32 | 51 | - | 19 | 12 | 104 | 12 |
| 128 | restore | largesttitle | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | - | - | - | - | 4.9 | 6.4 | 80 | 0.5 |
| 128 | restore | skew | 1,000 | 5/5 | imported | 76 | 85 | 9 | 8 | 6 | 8 | - | 11 | 8.1 | 91 | 1.3 |
| 128 | restore | skew | 20,000 | 5/5 | imported | 938 | 1016 | 79 | 42 | 72 | 82 | - | 18 | 13 | 104 | 13 |
| 128 | restore | skew | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | - | - | - | - | 5.9 | 6.4 | 80 | 0.5 |
| 128 | restore | uniform | 1,000 | 5/5 | imported | 85 | 98 | 13 | 9 | 6 | 8 | - | 11 | 8.1 | 88 | 1.3 |
| 128 | restore | uniform | 20,000 | 5/5 | imported | 955 | 1034 | 79 | 41 | 47 | 66 | - | 21 | 12 | 105 | 13 |
| 128 | restore | uniform | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | - | - | - | - | 22 | 13 | 105 | 0.5 |
| 128 | restore | widetext | 1,000 | 5/5 | imported | 76 | 85 | 9 | 8 | 6 | 8 | - | 11 | 8.2 | 88 | 1.3 |
| 128 | restore | widetext | 20,000 | 5/5 | imported | 968 | 1048 | 81 | 41 | 59 | 61 | - | 21 | 13 | 106 | 14 |
| 128 | restore | widetext | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | - | - | - | - | 23 | 13 | 110 | 0.5 |
| 128 | rollback | uniform | 1,000 | 5/5 | notApplied | 6 | - | 7 | - | 7 | - | - | 11 | 8.4 | 90 | 1.3 |
| 128 | rollback | uniform | 20,000 | 5/5 | notApplied | 5 | - | 83 | - | 62 | - | - | 17 | 12 | 104 | 13 |
| 128 | rollback | uniform | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | - | - | - | - | 21 | 13 | 107 | 0.5 |

#### Merge, with its own share

From the re-run. "Merge share peak" is the most the merge's share held at once, read from the library's own budget. A merge refused by the preview limits reports the first listing and peaks of the earlier import it needed first.

| Heap class (MiB) | Scenario | Shape | Chapters | Passed | Outcome | Write (ms) | Save waits (ms) | First listing (ms) | Reopen (ms) | Rescan (ms) | Mixed / local-only rescan (ms) | Merge share peak (MiB) | Java peak (MiB) | Native peak (MiB) | PSS or RSS (MiB) | Database + journal (MiB) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 192 | merge | uniform | 1,000 | 5/5 | merged | 635 | - | 143 | 286 | - | 1,698 / 542 | 21 | 15 | 8.6 | 96 | 1.5 |
| 192 | merge | skew | 1,000 | 5/5 | merged | 413 | - | 69 | 101 | - | 490 / 386 | 21 | 15 | 8.7 | 92 | 1.5 |
| 192 | merge | largesttitle | 1,000 | 5/5 | merged | 152 | - | 67 | 42 | - | 260 / 242 | 21 | 13 | 8.6 | 89 | 1.5 |
| 192 | merge | widetext | 1,000 | 5/5 | merged | 427 | - | 143 | 153 | - | 568 / 587 | 21 | 15 | 9.1 | 91 | 1.6 |
| 192 | merge | uniform | 20,000 | 5/5 | merged | 2,704 | - | 338 | 395 | - | 843 / 266 | 21 | 24 | 15 | 106 | 15 |
| 192 | merge | skew | 20,000 | 5/5 | merged | 1,007 | - | 181 | 156 | - | 456 / 81 | 21 | 20 | 14 | 106 | 15 |
| 192 | merge | largesttitle | 20,000 | 5/5 | merged | 1,051 | - | 176 | 149 | - | 417 / 86 | 21 | 19 | 15 | 103 | 14 |
| 192 | merge | widetext | 20,000 | 5/5 | merged | 1,144 | - | 201 | 203 | - | 489 / 85 | 21 | 22 | 15 | 106 | 16 |
| 192 | merge | uniform | 200,000 | 5/5 | refusedByPreviewLimits | - | - | 192 | - | - | - | - | 27 | 15 | 109 | 14 |
| 192 | merge | skew | 200,000 | 5/5 | refusedByPreviewLimits | - | - | 215 | - | - | - | - | 18 | 13 | 98 | 13 |
| 192 | merge | largesttitle | 200,000 | 5/5 | refusedByPreviewLimits | - | - | 165 | - | - | - | - | 18 | 12 | 99 | 13 |
| 192 | merge | widetext | 200,000 | 5/5 | refusedByPreviewLimits | - | - | 183 | - | - | - | - | 29 | 16 | 109 | 15 |
| 192 | restore | uniform | 20,000 | 5/5 | imported | 989 | 1,168 | 178 | 137 | 278 | - | - | 19 | 12 | 100 | 13 |
| 192 | restore | uniform | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | - | - | - | - | 31 | 18 | 109 | 0.5 |
| 128 | merge | uniform | 1,000 | 5/5 | merged | 676 | - | 84 | 187 | - | 687 / 519 | 14 | 16 | 8.6 | 89 | 1.5 |
| 128 | merge | skew | 1,000 | 5/5 | merged | 93 | - | 25 | 18 | - | 123 / 78 | 14 | 13 | 8.6 | 90 | 1.5 |
| 128 | merge | largesttitle | 1,000 | 5/5 | merged | 81 | - | 23 | 17 | - | 119 / 79 | 14 | 13 | 8.6 | 85 | 1.4 |
| 128 | merge | widetext | 1,000 | 5/5 | merged | 117 | - | 29 | 18 | - | 130 / 81 | 14 | 13 | 8.6 | 87 | 1.6 |
| 128 | merge | uniform | 20,000 | 5/5 | merged | 1,084 | - | 208 | 157 | - | 565 / 81 | 14 | 20 | 14 | 106 | 15 |
| 128 | merge | skew | 20,000 | 5/5 | merged | 1,117 | - | 181 | 231 | - | 472 / 82 | 14 | 22 | 14 | 112 | 15 |
| 128 | merge | largesttitle | 20,000 | 5/5 | merged | 1,167 | - | 265 | 167 | - | 450 / 101 | 14 | 20 | 14 | 108 | 14 |
| 128 | merge | widetext | 20,000 | 5/5 | merged | 1,424 | - | 263 | 249 | - | 566 / 107 | 14 | 23 | 14 | 108 | 16 |
| 128 | merge | uniform | 200,000 | 5/5 | refusedByPreviewLimits | - | - | 183 | - | - | - | - | 24 | 15 | 102 | 14 |
| 128 | merge | skew | 200,000 | 5/5 | refusedByPreviewLimits | - | - | 177 | - | - | - | - | 18 | 12 | 97 | 14 |
| 128 | merge | largesttitle | 200,000 | 5/5 | refusedByPreviewLimits | - | - | 163 | - | - | - | - | 18 | 13 | 99 | 13 |
| 128 | merge | widetext | 200,000 | 5/5 | refusedByPreviewLimits | - | - | 202 | - | - | - | - | 24 | 15 | 106 | 15 |
| 128 | restore | uniform | 20,000 | 5/5 | imported | 960 | 1,139 | 179 | 134 | 273 | - | - | 19 | 12 | 98 | 13 |
| 128 | restore | uniform | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | - | - | - | - | 21 | 13 | 102 | 0.5 |

### Desktop

The same figures. Desktop reports no native peak. Each cold run is its own JVM, and the Reopen figure starts once that JVM is running and the library is opened, so it leaves out the JVM's own start.

| Heap class (MiB) | Scenario | Shape | Chapters | Passed | Outcome | Write (ms) | Save waits (ms) | First listing (ms) | Bookmark relist (ms) | Reopen (ms) | Rescan (ms) | Mixed / local-only rescan (ms) | Java peak (MiB) | Native peak (MiB) | PSS or RSS (MiB) | Database + journal (MiB) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 2048 | cold | uniform | 1,000 | 5/5 | imported | - | - | - | - | 196 | - | - | 9.2 | - | 77 | 1.1 |
| 2048 | cold | uniform | 20,000 | 5/5 | imported | - | - | - | - | 229 | - | - | 14 | - | 88 | 13 |
| 2048 | cold | uniform | 200,000 | 5/5 | imported | - | - | - | - | 997 | - | - | 63 | - | 149 | 125 |
| 2048 | nocapacity | uniform | 1,000 | 5/5 | refused | - | - | - | - | 1 | - | - | 9.3 | - | 82 | 0.5 |
| 2048 | overcap | uniform | 1,001 | 5/5 | refused | - | - | - | - | 1 | - | - | 9.3 | - | 83 | 0.5 |
| 2048 | restore | largesttitle | 1,000 | 5/5 | imported | 37 | 41 | 4 | 2 | 2 | 2 | - | 12 | - | 99 | 1.2 |
| 2048 | restore | largesttitle | 20,000 | 5/5 | imported | 502 | 524 | 22 | 37 | 26 | 20 | - | 91 | - | 169 | 12 |
| 2048 | restore | largesttitle | 200,000 | 5/5 | imported | 5757 | 6079 | 327 | 265 | 467 | 259 | - | 490 | - | 887 | 118 |
| 2048 | restore | skew | 1,000 | 5/5 | imported | 40 | 45 | 5 | 2 | 2 | 3 | - | 13 | - | 98 | 1.3 |
| 2048 | restore | skew | 20,000 | 5/5 | imported | 514 | 543 | 29 | 25 | 31 | 30 | - | 87 | - | 198 | 13 |
| 2048 | restore | skew | 200,000 | 5/5 | imported | 6263 | 6670 | 406 | 316 | 520 | 334 | - | 250 | - | 425 | 124 |
| 2048 | restore | uniform | 1,000 | 5/5 | imported | 40 | 45 | 5 | 2 | 2 | 2 | - | 13 | - | 97 | 1.2 |
| 2048 | restore | uniform | 20,000 | 5/5 | imported | 540 | 569 | 29 | 26 | 33 | 26 | - | 93 | - | 203 | 13 |
| 2048 | restore | uniform | 200,000 | 5/5 | imported | 6034 | 6407 | 373 | 311 | 518 | 328 | - | 268 | - | 461 | 125 |
| 2048 | restore | widetext | 1,000 | 5/5 | imported | 41 | 47 | 5 | 3 | 2 | 3 | - | 14 | - | 97 | 1.3 |
| 2048 | restore | widetext | 20,000 | 5/5 | imported | 540 | 569 | 31 | 24 | 32 | 26 | - | 84 | - | 196 | 14 |
| 2048 | restore | widetext | 200,000 | 5/5 | imported | 6681 | 7089 | 476 | 371 | 604 | 368 | - | 215 | - | 377 | 134 |
| 2048 | rollback | uniform | 1,000 | 5/5 | notApplied | 10 | - | 4 | - | 2 | - | - | 13 | - | 97 | 1.2 |
| 2048 | rollback | uniform | 20,000 | 5/5 | notApplied | 10 | - | 28 | - | 33 | - | - | 93 | - | 204 | 13 |
| 2048 | rollback | uniform | 200,000 | 5/5 | notApplied | 10 | - | 318 | - | 522 | - | - | 285 | - | 479 | 125 |
| 1024 | cold | uniform | 1,000 | 5/5 | imported | - | - | - | - | 199 | - | - | 9.2 | - | 76 | 1.1 |
| 1024 | cold | uniform | 20,000 | 5/5 | imported | - | - | - | - | 223 | - | - | 14 | - | 89 | 13 |
| 1024 | cold | uniform | 200,000 | 5/5 | imported | - | - | - | - | 797 | - | - | 64 | - | 148 | 125 |
| 1024 | nocapacity | uniform | 1,000 | 5/5 | refused | - | - | - | - | 1 | - | - | 10 | - | 83 | 0.5 |
| 1024 | overcap | uniform | 1,001 | 5/5 | refused | - | - | - | - | 1 | - | - | 10 | - | 83 | 0.5 |
| 1024 | restore | largesttitle | 1,000 | 5/5 | imported | 47 | 54 | 7 | 16 | 2 | 2 | - | 12 | - | 95 | 1.2 |
| 1024 | restore | largesttitle | 20,000 | 5/5 | imported | 515 | 546 | 31 | 22 | 24 | 22 | - | 89 | - | 168 | 12 |
| 1024 | restore | largesttitle | 200,000 | 5/5 | imported | 5841 | 6225 | 384 | 265 | 455 | 340 | - | 404 | - | 595 | 118 |
| 1024 | restore | skew | 1,000 | 5/5 | imported | 42 | 47 | 5 | 2 | 2 | 3 | - | 13 | - | 96 | 1.3 |
| 1024 | restore | skew | 20,000 | 5/5 | imported | 531 | 563 | 32 | 22 | 31 | 24 | - | 83 | - | 188 | 13 |
| 1024 | restore | skew | 200,000 | 5/5 | imported | 6777 | 7189 | 411 | 334 | 541 | 372 | - | 233 | - | 433 | 124 |
| 1024 | restore | uniform | 1,000 | 5/5 | imported | 45 | 50 | 4 | 2 | 2 | 2 | - | 12 | - | 96 | 1.2 |
| 1024 | restore | uniform | 20,000 | 5/5 | imported | 574 | 604 | 29 | 25 | 34 | 27 | - | 90 | - | 203 | 13 |
| 1024 | restore | uniform | 200,000 | 5/5 | imported | 6498 | 6914 | 415 | 435 | 653 | 400 | - | 196 | - | 363 | 125 |
| 1024 | restore | widetext | 1,000 | 5/5 | imported | 40 | 45 | 5 | 2 | 2 | 3 | - | 12 | - | 95 | 1.3 |
| 1024 | restore | widetext | 20,000 | 5/5 | imported | 543 | 578 | 34 | 27 | 43 | 26 | - | 92 | - | 206 | 14 |
| 1024 | restore | widetext | 200,000 | 5/5 | imported | 6476 | 6942 | 465 | 402 | 584 | 354 | - | 256 | - | 470 | 134 |
| 1024 | rollback | uniform | 1,000 | 5/5 | notApplied | 10 | - | 4 | - | 2 | - | - | 13 | - | 96 | 1.3 |
| 1024 | rollback | uniform | 20,000 | 5/5 | notApplied | 10 | - | 29 | - | 33 | - | - | 93 | - | 202 | 13 |
| 1024 | rollback | uniform | 200,000 | 5/5 | notApplied | 17 | - | 443 | - | 534 | - | - | 270 | - | 473 | 125 |
| 512 | cold | uniform | 1,000 | 5/5 | imported | - | - | - | - | 195 | - | - | 9.2 | - | 77 | 1.1 |
| 512 | cold | uniform | 20,000 | 5/5 | imported | - | - | - | - | 234 | - | - | 14 | - | 87 | 13 |
| 512 | cold | uniform | 200,000 | 5/5 | imported | - | - | - | - | 815 | - | - | 64 | - | 147 | 125 |
| 512 | nocapacity | uniform | 1,000 | 5/5 | refused | - | - | - | - | 2 | - | - | 9.3 | - | 81 | 0.5 |
| 512 | overcap | uniform | 1,001 | 5/5 | refused | - | - | - | - | 1 | - | - | 9.3 | - | 81 | 0.5 |
| 512 | restore | largesttitle | 1,000 | 5/5 | imported | 47 | 54 | 6 | 3 | 2 | 2 | - | 13 | - | 96 | 1.2 |
| 512 | restore | largesttitle | 20,000 | 5/5 | imported | 525 | 548 | 22 | 23 | 33 | 21 | - | 90 | - | 172 | 12 |
| 512 | restore | largesttitle | 200,000 | 5/5 | imported | 5738 | 6032 | 340 | 262 | 495 | 312 | - | 304 | - | 544 | 118 |
| 512 | restore | skew | 1,000 | 5/5 | imported | 41 | 46 | 5 | 2 | 2 | 3 | - | 13 | - | 95 | 1.3 |
| 512 | restore | skew | 20,000 | 5/5 | imported | 583 | 616 | 32 | 26 | 32 | 26 | - | 83 | - | 189 | 13 |
| 512 | restore | skew | 200,000 | 5/5 | imported | 7059 | 7464 | 404 | 313 | 550 | 341 | - | 222 | - | 390 | 124 |
| 512 | restore | uniform | 1,000 | 5/5 | imported | 52 | 59 | 7 | 3 | 3 | 4 | - | 13 | - | 95 | 1.3 |
| 512 | restore | uniform | 20,000 | 5/5 | imported | 848 | 880 | 32 | 40 | 35 | 35 | - | 91 | - | 208 | 13 |
| 512 | restore | uniform | 200,000 | 5/5 | imported | 6686 | 7125 | 439 | 345 | 599 | 380 | - | 206 | - | 346 | 125 |
| 512 | restore | widetext | 1,000 | 5/5 | imported | 48 | 54 | 6 | 2 | 3 | 3 | - | 13 | - | 96 | 1.3 |
| 512 | restore | widetext | 20,000 | 5/5 | imported | 565 | 595 | 32 | 27 | 36 | 29 | - | 93 | - | 204 | 14 |
| 512 | restore | widetext | 200,000 | 5/5 | imported | 6389 | 6741 | 400 | 366 | 586 | 401 | - | 207 | - | 391 | 134 |
| 512 | rollback | uniform | 1,000 | 5/5 | notApplied | 10 | - | 4 | - | 2 | - | - | 13 | - | 96 | 1.3 |
| 512 | rollback | uniform | 20,000 | 5/5 | notApplied | 12 | - | 29 | - | 44 | - | - | 92 | - | 203 | 13 |
| 512 | rollback | uniform | 200,000 | 5/5 | notApplied | 21 | - | 441 | - | 647 | - | - | 210 | - | 368 | 125 |

#### Merge, with its own share

From the re-run. The desktop reports no native peak. "Merge share peak" is the most the merge's share held at once, read from the library's own budget. A merge refused by the preview limits reports the first listing and peaks of the earlier import it needed first.

| Heap class (MiB) | Scenario | Shape | Chapters | Passed | Outcome | Write (ms) | Save waits (ms) | First listing (ms) | Reopen (ms) | Rescan (ms) | Mixed / local-only rescan (ms) | Merge share peak (MiB) | Java peak (MiB) | Native peak (MiB) | PSS or RSS (MiB) | Database + journal (MiB) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 2048 | merge | uniform | 1,000 | 5/5 | merged | 36 | - | 8 | 7 | - | 55 / 32 | 48 | 45 | - | 123 | 1.5 |
| 2048 | merge | skew | 1,000 | 5/5 | merged | 35 | - | 9 | 7 | - | 54 / 38 | 48 | 33 | - | 119 | 1.5 |
| 2048 | merge | largesttitle | 1,000 | 5/5 | merged | 30 | - | 7 | 6 | - | 56 / 33 | 48 | 39 | - | 129 | 1.5 |
| 2048 | merge | widetext | 1,000 | 5/5 | merged | 35 | - | 8 | 7 | - | 54 / 33 | 48 | 43 | - | 126 | 1.6 |
| 2048 | merge | uniform | 20,000 | 5/5 | merged | 567 | - | 72 | 83 | - | 192 / 25 | 48 | 95 | - | 245 | 15 |
| 2048 | merge | skew | 20,000 | 5/5 | merged | 587 | - | 72 | 80 | - | 191 / 30 | 48 | 87 | - | 239 | 15 |
| 2048 | merge | largesttitle | 20,000 | 5/5 | merged | 509 | - | 64 | 71 | - | 177 / 31 | 48 | 90 | - | 220 | 14 |
| 2048 | merge | widetext | 20,000 | 5/5 | merged | 561 | - | 80 | 81 | - | 198 / 31 | 48 | 104 | - | 268 | 16 |
| 2048 | merge | uniform | 200,000 | 5/5 | merged | 6,647 | - | 775 | 998 | - | 1,794 / 29 | 48 | 349 | - | 551 | 145 |
| 2048 | merge | skew | 200,000 | 5/5 | merged | 6,530 | - | 816 | 1,088 | - | 1,814 / 28 | 48 | 279 | - | 481 | 141 |
| 2048 | merge | largesttitle | 200,000 | 5/5 | merged | 6,078 | - | 676 | 889 | - | 1,638 / 28 | 48 | 507 | - | 734 | 134 |
| 2048 | merge | widetext | 200,000 | 5/5 | merged | 7,639 | - | 990 | 1,264 | - | 2,133 / 49 | 48 | 385 | - | 597 | 155 |
| 1024 | merge | uniform | 1,000 | 5/5 | merged | 34 | - | 9 | 7 | - | 56 / 33 | 48 | 42 | - | 126 | 1.5 |
| 1024 | merge | skew | 1,000 | 5/5 | merged | 33 | - | 9 | 11 | - | 62 / 40 | 48 | 43 | - | 129 | 1.5 |
| 1024 | merge | largesttitle | 1,000 | 5/5 | merged | 31 | - | 7 | 6 | - | 54 / 32 | 48 | 37 | - | 130 | 1.5 |
| 1024 | merge | widetext | 1,000 | 5/5 | merged | 34 | - | 8 | 7 | - | 56 / 32 | 48 | 41 | - | 133 | 1.5 |
| 1024 | merge | uniform | 20,000 | 5/5 | merged | 558 | - | 72 | 80 | - | 193 / 32 | 48 | 95 | - | 269 | 15 |
| 1024 | merge | skew | 20,000 | 5/5 | merged | 569 | - | 72 | 78 | - | 192 / 28 | 48 | 88 | - | 244 | 15 |
| 1024 | merge | largesttitle | 20,000 | 5/5 | merged | 506 | - | 102 | 70 | - | 186 / 32 | 48 | 90 | - | 218 | 14 |
| 1024 | merge | widetext | 20,000 | 5/5 | merged | 563 | - | 76 | 82 | - | 199 / 29 | 48 | 99 | - | 270 | 16 |
| 1024 | merge | uniform | 200,000 | 5/5 | merged | 6,479 | - | 779 | 1,000 | - | 1,820 / 28 | 48 | 317 | - | 534 | 145 |
| 1024 | merge | skew | 200,000 | 5/5 | merged | 6,436 | - | 747 | 982 | - | 1,770 / 30 | 48 | 263 | - | 454 | 141 |
| 1024 | merge | largesttitle | 200,000 | 5/5 | merged | 5,943 | - | 688 | 896 | - | 1,475 / 30 | 48 | 454 | - | 674 | 134 |
| 1024 | merge | widetext | 200,000 | 5/5 | merged | 6,625 | - | 779 | 1,016 | - | 1,815 / 29 | 48 | 281 | - | 486 | 155 |
| 512 | merge | uniform | 1,000 | 5/5 | merged | 36 | - | 9 | 7 | - | 58 / 34 | 48 | 24 | - | 121 | 1.5 |
| 512 | merge | skew | 1,000 | 5/5 | merged | 37 | - | 9 | 7 | - | 60 / 33 | 48 | 44 | - | 118 | 1.5 |
| 512 | merge | largesttitle | 1,000 | 5/5 | merged | 32 | - | 7 | 6 | - | 59 / 32 | 48 | 21 | - | 119 | 1.5 |
| 512 | merge | widetext | 1,000 | 5/5 | merged | 35 | - | 9 | 7 | - | 57 / 34 | 48 | 44 | - | 124 | 1.6 |
| 512 | merge | uniform | 20,000 | 5/5 | merged | 586 | - | 73 | 81 | - | 196 / 34 | 48 | 93 | - | 250 | 15 |
| 512 | merge | skew | 20,000 | 5/5 | merged | 561 | - | 73 | 79 | - | 191 / 32 | 48 | 88 | - | 244 | 15 |
| 512 | merge | largesttitle | 20,000 | 5/5 | merged | 520 | - | 64 | 71 | - | 178 / 30 | 48 | 89 | - | 218 | 14 |
| 512 | merge | widetext | 20,000 | 5/5 | merged | 612 | - | 74 | 82 | - | 213 / 39 | 48 | 88 | - | 239 | 16 |
| 512 | merge | uniform | 200,000 | 5/5 | refusedByPreviewLimits | - | - | 68 | - | - | - | - | 101 | - | 222 | 14 |
| 512 | merge | skew | 200,000 | 5/5 | refusedByPreviewLimits | - | - | 68 | - | - | - | - | 89 | - | 223 | 14 |
| 512 | merge | largesttitle | 200,000 | 5/5 | merged | 6,210 | - | 695 | 917 | - | 1,455 / 27 | 48 | 277 | - | 428 | 134 |
| 512 | merge | widetext | 200,000 | 5/5 | refusedByPreviewLimits | - | - | 67 | - | - | - | - | 101 | - | 187 | 15 |

### Phone

One phone, measured with the [normal-heap test build](../../tools/capacity/README.md#normal-heap-android-runs) on 2026-12-24 from 07:49 to 08:02 UTC, at revision 98a6486:

| | |
| --- | --- |
| Device | Nothing A142, Android 17 (API 37), arm64, 7.2 GiB of memory |
| Runtime | ART, test APK without `largeHeap`, heap at the regular memory class of 256 MiB (large 512 MiB), no unused allocations |
| Budget given to the restore | 112/192 of the class: 149.3 MiB. A restore keeps all of it for its preview. A library that can merge splits it into 112.0 MiB for the preview and 37.3 MiB for the merge |
| Runs | 5 fresh runs of `restore` and `merge` in all four shapes at 1,000 and 20,000 chapters, 80 in all, every one passing and every log matched to its result |
| Conditions | Charging over USB, 33–34 °C, thermal status 0 throughout, at least 142 GB free on the data volume |

The phone was measured again [after statement reuse](#after-statement-reuse), and those batches set the Android caps. The two December 24 batches used a phone with ample free space and no thermal throttling. This first batch covers restore and merge at 1,000 and 20,000 chapters. Every figure is the worst of the five runs.

| Scenario | Shape | Chapters | Passed | Outcome | Write (ms) | Save waits (ms) | First listing (ms) | Bookmark relist (ms) | Reopen (ms) | Rescan (ms) | Mixed / local-only rescan (ms) | Java peak (MiB) | Native peak (MiB) | PSS (MiB) | Database + journal (MiB) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| restore | largesttitle | 1,000 | 5/5 | imported | 266 | 343 | 84 | 61 | 74 | 102 | - | 10 | 14 | 86 | 1.3 |
| restore | largesttitle | 20,000 | 5/5 | imported | 4698 | 5384 | 693 | 391 | 431 | 873 | - | 21 | 17 | 108 | 12 |
| restore | skew | 1,000 | 5/5 | imported | 309 | 383 | 75 | 66 | 95 | 100 | - | 11 | 14 | 84 | 1.5 |
| restore | skew | 20,000 | 5/5 | imported | 4867 | 5639 | 772 | 458 | 595 | 982 | - | 19 | 17 | 108 | 13 |
| restore | uniform | 1,000 | 5/5 | imported | 336 | 412 | 88 | 61 | 116 | 104 | - | 10 | 14 | 86 | 1.4 |
| restore | uniform | 20,000 | 5/5 | imported | 4934 | 5730 | 797 | 469 | 515 | 982 | - | 18 | 18 | 105 | 13 |
| restore | widetext | 1,000 | 5/5 | imported | 315 | 387 | 74 | 62 | 75 | 110 | - | 11 | 14 | 88 | 1.5 |
| restore | widetext | 20,000 | 5/5 | imported | 5006 | 5807 | 803 | 484 | 557 | 995 | - | 19 | 18 | 110 | 14 |
| merge | largesttitle | 1,000 | 5/5 | merged | 343 | - | 118 | - | 108 | - | 1124 / 1058 | 12 | 14 | 85 | 1.6 |
| merge | largesttitle | 20,000 | 5/5 | merged | 5116 | - | 739 | - | 569 | - | 2263 / 1116 | 23 | 19 | 107 | 14 |
| merge | skew | 1,000 | 5/5 | merged | 373 | - | 118 | - | 124 | - | 1250 / 1146 | 12 | 15 | 90 | 1.7 |
| merge | skew | 20,000 | 5/5 | merged | 5413 | - | 816 | - | 669 | - | 2958 / 935 | 21 | 20 | 114 | 15 |
| merge | uniform | 1,000 | 5/5 | merged | 379 | - | 123 | - | 97 | - | 1153 / 1094 | 12 | 15 | 88 | 1.7 |
| merge | uniform | 20,000 | 5/5 | merged | 5620 | - | 860 | - | 697 | - | 2772 / 1019 | 22 | 20 | 116 | 15 |
| merge | widetext | 1,000 | 5/5 | merged | 390 | - | 124 | - | 113 | - | 1186 / 1108 | 12 | 15 | 84 | 1.7 |
| merge | widetext | 20,000 | 5/5 | merged | 5535 | - | 835 | - | 658 | - | 2436 / 993 | 23 | 20 | 116 | 16 |

The merge share held at most 28.0 MiB, its two sets, 3/4 of the share.

A second batch on the same phone, at the same revision, ran the rest of the matrix from 09:30 to 09:41 UTC: cold starts, rollback, both refusals and every 200,000 chapter row. It had 80 runs, every one passing, at 31–34 °C with thermal status 0 and at least 142 GB free. Each run started from cleared app data, as on the emulator. A cold run restores in one process and keeps the library, then opens it in a new one. Where that restore was refused by the preview limits, the cold run is recorded as the same refusal.

| Scenario | Shape | Chapters | Passed | Outcome | Write (ms) | First listing (ms) | Reopen (ms) | Java peak (MiB) | Native peak (MiB) | PSS (MiB) | Database + journal (MiB) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| cold | uniform | 1,000 | 5/5 | imported | - | - | 92 | 3.6 | 13 | 74 | 1.2 |
| cold | uniform | 20,000 | 5/5 | imported | - | - | 785 | 11 | 14 | 81 | 13 |
| cold | uniform | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | 39 | 26 | 159 | 0.64 |
| rollback | uniform | 1,000 | 5/5 | notApplied | 26 | 57 | 90 | 11 | 14 | 86 | 1.4 |
| rollback | uniform | 20,000 | 5/5 | notApplied | 20 | 650 | 599 | 16 | 18 | 97 | 13 |
| rollback | uniform | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | 37 | 26 | 119 | 0.64 |
| nocapacity | uniform | 1,000 | 5/5 | refused | - | - | 22 | 3.5 | 12 | 73 | 0.64 |
| overcap | uniform | 1,001 | 5/5 | refused | - | - | 33 | 5.6 | 13 | 78 | 0.64 |
| restore | largesttitle | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | 3.9 | 12 | 70 | 0.64 |
| restore | skew | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | 45 | 27 | 129 | 0.64 |
| restore | uniform | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | 40 | 26 | 159 | 0.64 |
| restore | widetext | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | 46 | 29 | 173 | 0.64 |
| merge | largesttitle | 200,000 | 5/5 | refusedByPreviewLimits | - | 682 | - | 17 | 18 | 102 | 13 |
| merge | skew | 200,000 | 5/5 | refusedByPreviewLimits | - | 747 | - | 17 | 18 | 94 | 14 |
| merge | uniform | 200,000 | 5/5 | refusedByPreviewLimits | - | 773 | - | 37 | 27 | 137 | 14 |
| merge | widetext | 200,000 | 5/5 | refusedByPreviewLimits | - | 787 | - | 44 | 30 | 145 | 15 |

A merge refused by the preview limits reports the first listing of the earlier import it needed first. Its memory peaks are the whole run's, so they include the refused preview.

#### Sustained load, SQLite's cache and a full disk

Three more batches ran on the same phone on 2026-12-30 from 19:29 to 19:58 UTC, at revision 7482944, with the normal-heap build. They ran while the phone charged over USB, with at least 142 GB free, except during the full-disk run below.

The first was a diagnostic batch with the [SQLite profile](../../tools/capacity/README.md#profiling-sqlite): restore and merge in all four shapes at 1,000 and 20,000 chapters, two runs each, 32 runs, all passing. The probe slows the write, so its timings are kept out of the tables above. They are under [where the write spends time](#where-the-write-spends-time).

The second ran restore and merge in all four shapes at 20,000 chapters back to back, five runs each, 40 runs in 9 minutes, all passing. Thermal status stayed at 0 throughout. The CPU read 40–46 °C, the skin 33–35 °C and the battery 32–33 °C. We observed no throttling. Each table entry shows the worst of the five runs in its group.

| Scenario | Shape | Chapters | Passed | Outcome | Write (ms) | Save waits (ms) | First listing (ms) | Bookmark relist (ms) | Reopen (ms) | Rescan (ms) | Mixed / local-only rescan (ms) | Java peak (MiB) | Native peak (MiB) | PSS (MiB) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| restore | largesttitle | 20,000 | 5/5 | imported | 3767 | 4319 | 569 | 328 | 373 | 751 | - | 21 | 18 | 120 |
| restore | skew | 20,000 | 5/5 | imported | 4115 | 4733 | 626 | 405 | 466 | 805 | - | 20 | 18 | 118 |
| restore | uniform | 20,000 | 5/5 | imported | 4169 | 4844 | 677 | 441 | 463 | 801 | - | 17 | 18 | 102 |
| restore | widetext | 20,000 | 5/5 | imported | 4256 | 4898 | 664 | 419 | 455 | 830 | - | 19 | 18 | 115 |
| merge | largesttitle | 20,000 | 5/5 | merged | 4383 | - | 622 | - | 516 | - | 2071 / 1054 | 22 | 19 | 111 |
| merge | skew | 20,000 | 5/5 | merged | 4586 | - | 697 | - | 581 | - | 2221 / 929 | 23 | 20 | 120 |
| merge | uniform | 20,000 | 5/5 | merged | 4590 | - | 728 | - | 613 | - | 2275 / 1015 | 23 | 20 | 122 |
| merge | widetext | 20,000 | 5/5 | merged | 4738 | - | 729 | - | 608 | - | 2324 / 975 | 24 | 21 | 106 |

Individual writes took 3,701–4,738 ms. The slowest write in each group took 3.8–4.7 s. All eight groups missed the 2 s write target. Restores also missed the 2 s targets for a competing save and post-commit publication. The longest save wait was 4,898 ms.

The third batch attempted to merge a 20,000 chapter backup into a library of 2,000 on a nearly full data volume. The test filled its own storage, topped up the filler after Android cleared caches, then released 9 MiB. The harness records usable space before the scenario and evaluates the disk gate from the measured database and journal growth. It doesn't enforce the gate before writing. The gate failed with 9,400,320 bytes free against 44,376,642 bytes needed. The database reached 7.7 MB and the journal 0.9 MB. The merge returned `NotApplied` and the instrumentation run failed.

A separate inspection of the retained 2.2 MB database found one import with 20 editions and 2,000 chapters, plus all 100 local chapters with their bindings. The database passed both the integrity and foreign-key checks. Removing the filler left 1.2 GB more free than at the start. The desktop's 72 MiB check would have refused the write up front.

#### After statement reuse

The same phone was measured again on 2027-01-01 from 18:51 to 21:48 UTC, after [statement reuse](#statement-reuse) and with the real reading-place save timed during each write. Every batch used the normal-heap build and charged over USB. Each run was a fresh process with its own instrumentation log, and every log was matched to its result line. Six batches ran:

| Batch | When (UTC) | Revision | Runs | Conditions | Kept for the caps |
| --- | --- | --- | --- | --- | --- |
| A | 18:51–19:31 | a9ec7b3 | 160, all passing | Screen on for 150 runs. Thermal status 0–1, battery 22–35% and 34–38 °C | No: interference |
| B | 19:38–20:37 | a9ec7b3 | 160, all passing | Screen on for 75 runs. Thermal status 0–1, battery 39–65% and 34–36 °C. The phone's own CPU was 5–55% busy before a run | No: interference |
| C | 20:43–20:54 | a9ec7b3 | 56 attempted, 55 lines | Screen off, CPU at most 15% busy, thermal status 0 | No: one run was killed |
| D | 21:04–21:36 | e488509 | 160, all passing | Screen off, CPU at most 14% busy, thermal status 0, battery 78–80% and 31–34 °C | Yes |
| F | 21:36–21:42 | e488509 | 20, all passing | As D | Yes |
| E, diagnostic | 21:42–21:48 | e488509 | 32, all passing | As D, with the SQLite profile | Shares only |

A, B, C and D ran restore and merge in all four shapes at 1,000, 5,000, 10,000 and 20,000 chapters, five runs each. F ran merges at 15,000 chapters, five runs in each shape, to narrow the merge boundary between 10,000 and 20,000. E is the profile batch described [under statement reuse](#statement-reuse). The revisions differ only in the test package's manifest, which e488509 keeps out of the system's backups. Free space on the data volume stayed at least 139 GB.

**Interference.** A and B ran while the phone's screen was often on and its own CPU busy. In A, the phone's free space fell by 1.2 GB while the batch ran. Of the runs with the screen on, 88 of 225 wrote more than 1.5 times as slowly as the slowest run of the same entry in D, and up to 14 times as slowly: a 20,000 chapter restore took up to 12,841 ms, and a merge of 1,000 chapters up to 1,400 ms. Only 2 of 95 screen-off runs were that slow. D and F therefore waited before each run, for up to 5 minutes, until the screen was off and the phone's CPU had been at most 15% busy for 3 s. Six runs in D had to wait. The A and B figures are kept below as what a busy phone can do to any size. They are not used for the caps. [Batches G and H](#in-the-foreground-with-the-screen-on) later showed that the screen being on does not itself slow a run.

**The killed run.** In C, the system started a full backup of the newly installed test package during a 20,000 chapter merge, and the backup stopped the process. The attempt left no result line, so the whole batch is void. The test package now sets `allowBackup="false"`, and D, E and F were built with that change.

Batch D holds the caps. Every figure is the worst of the five runs in its group. "Reading-place save" is `readingPlaceSave`, the reader's own save asked for during the write. In a fresh restore, it waits for the write and then finds no chapter. "Category save" is the `competingSave` proxy. The post-commit publication wait was within 2 ms of the category save in every restore.

##### 1,000 chapters

| Scenario | Shape | Chapters | Passed | Outcome | Write (ms) | Reading-place save (ms) | Category save (ms) | First listing (ms) | Bookmark relist (ms) | Reopen (ms) | Rescan (ms) | Mixed / local-only rescan (ms) | Java peak (MiB) | Native peak (MiB) | PSS (MiB) | Database + journal (MiB) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| restore | largesttitle | 1,000 | 5/5 | imported | 145 | 146 | 213 | 78 | 89 | 62 | 102 | - | 11 | 14 | 87 | 1.4 |
| restore | skew | 1,000 | 5/5 | imported | 171 | 171 | 239 | 70 | 71 | 82 | 120 | - | 11 | 14 | 90 | 1.6 |
| restore | uniform | 1,000 | 5/5 | imported | 175 | 176 | 248 | 73 | 85 | 79 | 103 | - | 11 | 14 | 90 | 1.6 |
| restore | widetext | 1,000 | 5/5 | imported | 153 | 157 | 221 | 68 | 80 | 63 | 104 | - | 10 | 14 | 93 | 1.6 |
| merge | largesttitle | 1,000 | 5/5 | merged | 172 | 183 | - | 129 | - | 108 | - | 1097 / 1150 | 12 | 15 | 90 | 1.7 |
| merge | skew | 1,000 | 5/5 | merged | 218 | 229 | - | 141 | - | 125 | - | 1189 / 1125 | 12 | 15 | 92 | 1.8 |
| merge | uniform | 1,000 | 5/5 | merged | 211 | 221 | - | 131 | - | 104 | - | 1218 / 1139 | 12 | 15 | 89 | 1.8 |
| merge | widetext | 1,000 | 5/5 | merged | 215 | 223 | - | 142 | - | 116 | - | 1228 / 1192 | 12 | 15 | 92 | 1.9 |

##### 5,000 chapters

| Scenario | Shape | Chapters | Passed | Outcome | Write (ms) | Reading-place save (ms) | Category save (ms) | First listing (ms) | Bookmark relist (ms) | Reopen (ms) | Rescan (ms) | Mixed / local-only rescan (ms) | Java peak (MiB) | Native peak (MiB) | PSS (MiB) | Database + journal (MiB) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| restore | largesttitle | 5,000 | 5/5 | imported | 538 | 540 | 777 | 239 | 197 | 191 | 326 | - | 12 | 17 | 96 | 3.8 |
| restore | skew | 5,000 | 5/5 | imported | 606 | 607 | 862 | 256 | 204 | 175 | 348 | - | 12 | 18 | 94 | 4.0 |
| restore | uniform | 5,000 | 5/5 | imported | 620 | 621 | 880 | 260 | 195 | 179 | 343 | - | 12 | 18 | 94 | 4.0 |
| restore | widetext | 5,000 | 5/5 | imported | 555 | 557 | 783 | 227 | 181 | 150 | 306 | - | 12 | 17 | 91 | 4.3 |
| merge | largesttitle | 5,000 | 5/5 | merged | 574 | 587 | - | 267 | - | 230 | - | 1424 / 1100 | 13 | 17 | 90 | 4.3 |
| merge | skew | 5,000 | 5/5 | merged | 652 | 661 | - | 285 | - | 225 | - | 1533 / 992 | 13 | 18 | 93 | 4.6 |
| merge | uniform | 5,000 | 5/5 | merged | 650 | 660 | - | 278 | - | 231 | - | 1403 / 1119 | 13 | 18 | 93 | 4.6 |
| merge | widetext | 5,000 | 5/5 | merged | 678 | 691 | - | 284 | - | 232 | - | 1368 / 1028 | 13 | 17 | 96 | 5.0 |

##### 10,000 chapters

| Scenario | Shape | Chapters | Passed | Outcome | Write (ms) | Reading-place save (ms) | Category save (ms) | First listing (ms) | Bookmark relist (ms) | Reopen (ms) | Rescan (ms) | Mixed / local-only rescan (ms) | Java peak (MiB) | Native peak (MiB) | PSS (MiB) | Database + journal (MiB) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| restore | largesttitle | 10,000 | 5/5 | imported | 966 | 967 | 1347 | 381 | 262 | 229 | 489 | - | 15 | 18 | 108 | 6.6 |
| restore | skew | 10,000 | 5/5 | imported | 1078 | 1088 | 1542 | 464 | 338 | 347 | 580 | - | 14 | 18 | 95 | 7.1 |
| restore | uniform | 10,000 | 5/5 | imported | 1146 | 1158 | 1637 | 490 | 343 | 300 | 604 | - | 14 | 18 | 106 | 7.1 |
| restore | widetext | 10,000 | 5/5 | imported | 976 | 977 | 1374 | 409 | 302 | 264 | 525 | - | 14 | 17 | 97 | 7.6 |
| merge | largesttitle | 10,000 | 5/5 | merged | 1105 | 1115 | - | 411 | - | 334 | - | 1749 / 1053 | 15 | 18 | 104 | 7.6 |
| merge | skew | 10,000 | 5/5 | merged | 1280 | 1290 | - | 471 | - | 362 | - | 1728 / 1046 | 15 | 18 | 105 | 8.2 |
| merge | uniform | 10,000 | 5/5 | merged | 1224 | 1234 | - | 457 | - | 367 | - | 1851 / 1067 | 15 | 18 | 103 | 8.3 |
| merge | widetext | 10,000 | 5/5 | merged | 1249 | 1258 | - | 491 | - | 370 | - | 1811 / 1013 | 15 | 19 | 105 | 8.7 |

##### 20,000 chapters

| Scenario | Shape | Chapters | Passed | Outcome | Write (ms) | Reading-place save (ms) | Category save (ms) | First listing (ms) | Bookmark relist (ms) | Reopen (ms) | Rescan (ms) | Mixed / local-only rescan (ms) | Java peak (MiB) | Native peak (MiB) | PSS (MiB) | Database + journal (MiB) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| restore | largesttitle | 20,000 | 5/5 | imported | 1646 | 1648 | 2292 | 648 | 332 | 362 | 740 | - | 21 | 18 | 102 | 12 |
| restore | skew | 20,000 | 5/5 | imported | 2318 | 2329 | 3171 | 852 | 481 | 539 | 923 | - | 20 | 18 | 111 | 13 |
| restore | uniform | 20,000 | 5/5 | imported | 2227 | 2228 | 3095 | 869 | 493 | 517 | 942 | - | 17 | 18 | 98 | 13 |
| restore | widetext | 20,000 | 5/5 | imported | 2199 | 2205 | 2927 | 730 | 440 | 521 | 890 | - | 17 | 17 | 103 | 14 |
| merge | largesttitle | 20,000 | 5/5 | merged | 2186 | 2196 | - | 707 | - | 509 | - | 2091 / 1012 | 23 | 20 | 112 | 14 |
| merge | skew | 20,000 | 5/5 | merged | 2382 | 2394 | - | 784 | - | 577 | - | 2345 / 1033 | 23 | 20 | 121 | 15 |
| merge | uniform | 20,000 | 5/5 | merged | 2433 | 2443 | - | 781 | - | 617 | - | 2349 / 1026 | 23 | 20 | 125 | 15 |
| merge | widetext | 20,000 | 5/5 | merged | 2378 | 2391 | - | 785 | - | 590 | - | 2392 / 1044 | 24 | 20 | 115 | 16 |

Batch F narrows the merge boundary:

##### 15,000 chapters

| Scenario | Shape | Chapters | Passed | Outcome | Write (ms) | Reading-place save (ms) | Category save (ms) | First listing (ms) | Bookmark relist (ms) | Reopen (ms) | Rescan (ms) | Mixed / local-only rescan (ms) | Java peak (MiB) | Native peak (MiB) | PSS (MiB) | Database + journal (MiB) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| merge | largesttitle | 15,000 | 5/5 | merged | 1648 | 1658 | - | 576 | - | 432 | - | 1848 / 1052 | 18 | 19 | 114 | 11 |
| merge | skew | 15,000 | 5/5 | merged | 1727 | 1737 | - | 616 | - | 463 | - | 2005 / 982 | 19 | 19 | 106 | 12 |
| merge | uniform | 15,000 | 5/5 | merged | 1764 | 1773 | - | 629 | - | 484 | - | 1952 / 1023 | 17 | 19 | 111 | 12 |
| merge | widetext | 15,000 | 5/5 | merged | 1789 | 1800 | - | 623 | - | 486 | - | 2006 / 977 | 18 | 19 | 118 | 13 |

The merge share held at most 28.0 MiB in every merge, the same as before.

What the caps rest on:

- **Fresh restores.** At 20,000 chapters, quiet restores wrote in 1,586–2,318 ms. A category save asked for during the write waited 2,224–3,171 ms, and the first listing took at most 869 ms. The write misses 2 s in three shapes and the category save in all four, so 20,000 chapters does not pass 2 s for every group. Every figure stays under the fresh restore's 5 s target. At 10,000 chapters every restore gate holds, with writes of 786–1,146 ms and category saves of at most 1,637 ms.
- **Merges.** At 15,000 chapters, quiet merges in batch F wrote in 1,602–1,789 ms, and the reading-place save returned in 1,612–1,800 ms. Every gate holds. At 20,000 chapters, every shape missed 2 s, with writes of 2,082–2,433 ms and reading-place saves of 2,090–2,443 ms. A merge's reading-place save returned 6–21 ms after its write.
- **Statement reuse.** Against the December batches, a 20,000 chapter write fell from 3,701–5,006 ms to 1,586–2,318 ms for a restore, and from 4,245–5,620 ms to 2,082–2,433 ms for a merge.
- **Memory.** The highest readings were 23.9 MiB of Java heap, 20.0 MiB of native memory and 125 MiB of PSS, all in 20,000 chapter merges. December's highest were 23.8, 20.6 and 122 MiB.
- **Margin.** A 15,000 chapter merge keeps 10% of its 2 s, and 7% in [batch G](#in-the-foreground-with-the-screen-on), with Renkan in front. On a busy phone, as in A and B, merges of 5,000 chapters already took up to 4,678 ms. The cap holds on a quiet phone only, as every measured cap here does.

#### In the foreground, with the screen on

D and F ran with the screen off, so no app was in front. A restore or merge a person starts runs with the screen on and Renkan in front. Two more batches ran on the same phone on 2027-01-02, at revision 3e3c584, with the normal-heap build. Each normal-heap run now starts a blank test activity that keeps the screen on, and fails if the activity leaves the resumed state before the run ends. `renkan.capacityForeground false` leaves the activity out. The phone was unlocked and charging over USB. For both batches, `stay_on_while_plugged_in` was set to 2 so that the phone would not lock, and set back to its earlier value of 0 afterwards.

| Batch | When (UTC) | Runs | What was in front | Conditions |
| --- | --- | --- | --- | --- |
| G | 04:58–05:29 | 120, all passing | The harness's activity, resumed through every run | Screen on, thermal status 0, battery 94–95% and 33 °C, the phone's CPU 8–15% busy before a run |
| H | 05:29–05:31 | 5, all passing | The launcher, with the test process behind it | As G |

G ran restore and merge in all four shapes at 10,000, 15,000 and 20,000 chapters, five runs each. H ran a uniform merge of 20,000 chapters five times, pressing Home before each run. Before each run, both waited for the phone's CPU to be at most 15% busy, as D did. Free space on the data volume stayed at least 139 GB. Earlier attempts at G are not counted. A two-run check passed, a first attempt measured nothing because of a fault in the host script, and a second stopped after 21 runs when the phone's power button put it to sleep and it locked.

The test read its own `/proc/self/cgroup`, `/proc/self/oom_score_adj` and importance at the start and end of each run. The host read the test process's `/proc/<pid>/cgroup`, its entry in `dumpsys activity processes` and the top activity a few seconds into each run. Every reading in a batch was the same:

| Batch | cpuset and cpu cgroup | Process state | `oom_score_adj` | Importance | Top activity |
| --- | --- | --- | --- | --- | --- |
| G | `top-app` | 2, top | 0 | 100, foreground | The harness's activity |
| H | `nt_foreground` | 4, foreground service | 0 | 125, foreground service | The launcher |

Each figure is the median and then the worst of the five runs, except the category save in D, which is the worst. The D and F columns are the same entry in the screen-off batches, which did not measure restores at 15,000 chapters.

| Scenario | Shape | Chapters | Passed | Write (ms) | Write in D or F (ms) | Reading-place save (ms) | Category save (ms) | Category save in D (ms) | First listing (ms) |
| --- | --- | ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| restore | largesttitle | 10,000 | 5/5 | 805 / 822 | 802 / 966 | 814 / 832 | 1,143 / 1,174 | 1,347 | 340 / 352 |
| restore | skew | 10,000 | 5/5 | 957 / 984 | 942 / 1,078 | 958 / 994 | 1,344 / 1,385 | 1,542 | 387 / 402 |
| restore | uniform | 10,000 | 5/5 | 953 / 976 | 945 / 1,146 | 953 / 982 | 1,356 / 1,372 | 1,637 | 397 / 405 |
| restore | widetext | 10,000 | 5/5 | 973 / 988 | 965 / 976 | 988 / 989 | 1,385 / 1,416 | 1,374 | 415 / 426 |
| restore | largesttitle | 15,000 | 5/5 | 1,225 / 1,236 | - | 1,226 / 1,241 | 1,709 / 1,718 | - | 484 / 493 |
| restore | skew | 15,000 | 5/5 | 1,412 / 1,465 | - | 1,413 / 1,475 | 1,959 / 2,015 | - | 549 / 562 |
| restore | uniform | 15,000 | 5/5 | 1,443 / 1,466 | - | 1,453 / 1,478 | 1,996 / 2,042 | - | 554 / 576 |
| restore | widetext | 15,000 | 5/5 | 1,474 / 1,479 | - | 1,475 / 1,492 | 2,035 / 2,051 | - | 560 / 574 |
| restore | largesttitle | 20,000 | 5/5 | 1,639 / 1,660 | 1,593 / 1,646 | 1,649 / 1,661 | 2,282 / 2,291 | 2,292 | 630 / 644 |
| restore | skew | 20,000 | 5/5 | 1,852 / 1,856 | 1,838 / 2,318 | 1,854 / 1,870 | 2,544 / 2,555 | 3,171 | 689 / 711 |
| restore | uniform | 20,000 | 5/5 | 1,917 / 1,954 | 1,887 / 2,227 | 1,918 / 1,956 | 2,627 / 2,691 | 3,095 | 717 / 747 |
| restore | widetext | 20,000 | 5/5 | 1,958 / 1,971 | 1,869 / 2,199 | 1,959 / 1,982 | 2,670 / 2,692 | 2,927 | 722 / 727 |
| merge | largesttitle | 10,000 | 5/5 | 1,095 / 1,118 | 1,089 / 1,105 | 1,103 / 1,127 | - | - | 402 / 406 |
| merge | skew | 10,000 | 5/5 | 1,220 / 1,225 | 1,194 / 1,280 | 1,227 / 1,238 | - | - | 440 / 452 |
| merge | uniform | 10,000 | 5/5 | 1,202 / 1,215 | 1,187 / 1,224 | 1,214 / 1,225 | - | - | 457 / 474 |
| merge | widetext | 10,000 | 5/5 | 1,223 / 1,247 | 1,193 / 1,249 | 1,234 / 1,256 | - | - | 449 / 480 |
| merge | largesttitle | 15,000 | 5/5 | 1,642 / 1,662 | 1,632 / 1,648 | 1,648 / 1,669 | - | - | 554 / 591 |
| merge | skew | 15,000 | 5/5 | 1,733 / 1,808 | 1,693 / 1,727 | 1,744 / 1,819 | - | - | 600 / 610 |
| merge | uniform | 15,000 | 5/5 | 1,743 / 1,843 | 1,731 / 1,764 | 1,751 / 1,852 | - | - | 618 / 625 |
| merge | widetext | 15,000 | 5/5 | 1,777 / 1,815 | 1,757 / 1,789 | 1,793 / 1,825 | - | - | 626 / 639 |
| merge | largesttitle | 20,000 | 5/5 | 2,226 / 2,239 | 2,139 / 2,186 | 2,234 / 2,247 | - | - | 700 / 726 |
| merge | skew | 20,000 | 5/5 | 2,289 / 2,307 | 2,291 / 2,382 | 2,296 / 2,318 | - | - | 766 / 776 |
| merge | uniform | 20,000 | 5/5 | 2,371 / 2,419 | 2,333 / 2,433 | 2,385 / 2,435 | - | - | 799 / 805 |
| merge | widetext | 20,000 | 5/5 | 2,442 / 2,483 | 2,331 / 2,378 | 2,451 / 2,497 | - | - | 786 / 800 |

What G and H show:

- **G matches D.** Every group's median write was 1.00–1.05 times D's or F's, and every run passed. Restores of 20,000 chapters wrote in 1,570–1,971 ms, and their category saves waited 2,200–2,692 ms, within the fresh restore's 5 s target. Merges of 15,000 chapters wrote in 1,621–1,843 ms, and their reading-place saves returned in 1,630–1,852 ms, within 2 s. Merges of 20,000 chapters wrote in 2,190–2,483 ms and missed 2 s, as in D. The first listing, bookmark relist, reopen and rescan held their gates in every run, with the first listing at most 805 ms and the reopen at most 597 ms.
- **H rejects the explanation that the screen-on runs were throttled in the background.** With the launcher in front, the test process was in this phone's `nt_foreground` group, not a background one, and its merges wrote in 2,337–2,355 ms, against 2,295–2,433 ms in D and 2,315–2,419 ms in G. So the screen being on, with or without Renkan in front, did not slow these runs. What slowed A and B is still unattributed. In those batches the phone's own CPU was up to 55% busy before a run, and in A its free space fell by 1.2 GB. The harness reads nothing of other apps, so it can't say which work that was.
- **Memory is higher in front.** With the activity on top, a started process held 26 MiB of native memory instead of 12, and 90–104 MiB of PSS instead of 73–80. The highest readings were 50.3 MiB of Java heap, 46.5 MiB of native memory and 201 MiB of PSS, all in 20,000 chapter merges, against 23.9, 20.0 and 125 MiB in D. Native memory grew at most 20.7 MiB above its start, against 7.8 MiB in D. The Java peak counts garbage not yet collected. A likely cause, not checked here, is that Android's runtime lets a foreground process's heap grow further before it collects. The Java headroom gate held in every run. The merge share held at most 28.0 MiB, as before.


### What the results say

On the emulator:

- Every 1,000 and 20,000 chapter restore passes every gate at both classes, in all four shapes. A 20,000 chapter write takes at most 1,122 ms, and a save asked for during it waits at most 1,215 ms.
- The preview limits refuse every 200,000 chapter restore at both classes, as expected. At 112 MiB they admit about 104,000 records, and at 74.7 MiB about 66,600. A 20,000 chapter library is about 28,000 records. Nothing between 20,000 and 200,000 chapters was measured.
- With its own share, every merge at 1,000 and 20,000 chapters merges at both classes, in all four shapes, and nothing refused it for room. At 128 MiB every one passes every gate: a 20,000 chapter merge writes in at most 1,424 ms, with a Java peak of at most 23 MiB. At 192 MiB every gate holds except one write: the first uniform 20,000 chapter run, right after a slow stretch, took 2,704 ms, and the other four took 1,063–1,459 ms. That group was not repeated.
- The merge share held at most 21 MiB at 192 MiB and 14 MiB at 128 MiB, which is the two sets of its limits, 3/4 of the share.
- The preview limits refuse every 200,000 chapter merge at both classes, as they did before, and nothing was written.
- A uniform restore with no merge on offer still has the whole budget as its preview, and still imports 20,000 chapters in at most 989 ms and refuses 200,000.
- Full-disk rollback left no rows and no receipt at 1,000 and 20,000 chapters, and the same file applied afterwards. Cold reopen took at most 133 ms, and the free-space gate held everywhere. The emulator's data volume had at least 2.3 GB free.

On the desktop:

- Every 1,000 and 20,000 chapter restore passes every gate at every class.
- Restores of 200,000 chapters fit in memory at every class, with a Java peak of at most 490 MiB, but every one fails the 2 s gates: the write takes 5.3–7.1 s and a save asked for during it waits 5.5–7.5 s. The first listing, relist, reopen and rescan stay under their gates.
- With its own share, every merge at 1,000 and 20,000 chapters merges and passes every gate at every class, including 512 MiB, where none could before. A 20,000 chapter write takes at most 612 ms, and the merge share held at most 48 MiB, its two sets.
- At 1,024 and 2,048 MiB every 200,000 chapter merge merges, and fails only the write gate (5.7–7.6 s).
- At 512 MiB the smaller preview now refuses the uniform, skewed and two-byte 200,000 chapter merges, which a restore at that class admits. The largest-title library is fewer records, still merges, and fails only the write gate (5.8–6.2 s).
- Reopen in a cold run, which leaves out the JVM's own start, takes 150–200 ms even for 1,000 chapters, and at most 997 ms at 200,000.

On the phone, after statement reuse, in the quiet batches:

- Every 1,000, 5,000 and 10,000 chapter restore and merge passed every defined gate, in all four shapes, and so did every 15,000 chapter merge. A 15,000 chapter merge wrote in at most 1,843 ms, and a reader's save asked for during it returned in at most 1,852 ms, both in batch G, under 2 s. Batch F's figures were 1,789 and 1,800 ms.
- At 20,000 chapters, every restore and merge completed, and every one missed a 2 s gate. In batch D, restores wrote in 1,586–2,318 ms and their category saves waited up to 3,171 ms, and merges wrote in 2,082–2,433 ms. In batch G, merges wrote in up to 2,483 ms. Everything else held its gate.
- Preparing the chapter inserts took at most 0.02% of a 20,000 chapter write in the profiled runs, down from 31–38%.
- On a busy phone, with the screen on, runs of every size were up to 14 times slower. Those batches are reported but set no cap.
- With Renkan's test activity in front and the screen on, runs took as long as with the screen off: every group's median write was 1.00–1.05 times the screen-off batches'. With the launcher in front, a merge took as long too, so the earlier slowness was not from the test process running in the background.

On the phone, before statement reuse:

- Across all five batches at 20,000 chapters, the highest readings were 23.84 MiB of Java heap (256 MiB class), 20.56 MiB of native memory and 122.20 MiB of PSS. The sustained batch recorded both heap maxima and reached 122.08 MiB of PSS. The SQLite diagnostic batch recorded the highest PSS.
- In the original matrix, every 1,000 chapter run passed every defined gate. Native headroom has no budget yet, so it stays undefined.
- In the original matrix and sustained batch, restores and merges completed in all four shapes at 20,000 chapters. Individual restore writes took 3,701–5,006 ms and merge writes took 4,245–5,620 ms. A competing save waited up to 5,807 ms. Only the 2 s write and wait gates failed. The first listing, relist, reopen and a restore's rescan with nothing connected stayed under their gates.
- Across the 1,000 and 20,000 chapter merges in those batches, the longest mixed rescan took 2,958 ms and the longest local-only rescan took 1,146 ms. Neither has a gate.
- A cold reopen takes at most 92 ms at 1,000 chapters and 785 ms at 20,000. A rollback into a database that cannot grow past its first title left no rows at 1,000 and 20,000 chapters, and both refusals stop before anything is written.
- The preview limits refuse every 200,000 chapter restore, merge, rollback and cold run before a write. The highest peaks of those refusals are 46 MiB of Java heap and 173 MiB of PSS.
- During 9 minutes of sustained load, individual writes took 3,701–4,738 ms. The phone stayed at thermal status 0.
- The highest SQLite page cache sample on the library connection was 2,111,975 bytes. Usage could have peaked between samples.
- The full-disk merge failed. A later inspection found the earlier import and local chapters intact.

All three agree on the shape of the cost. Memory is not what limits a large restore or merge here. The limit is the length of the single write transaction, and everything that waits behind it.

The first matrix's raw results carry an `admissibleUnderCurrentAccounting` field, which names the selected budget mode, not admission. The re-run's results drop it, and report `admitted`, both shares and the merge share's peak instead. The admission statements above follow outcomes. Java headroom qualifies a group only if every run actually had at least the requested heap; a group with any smaller heap is `n.a.`. The tables here retain the measured figures and have not been regenerated.

## How the budget is shared

A library that can merge, one built with a merge policy, splits its backup budget in two:

- The merge's share is a quarter of the budget, at least 16 MiB and at most 64 MiB, and never more than the budget. A comparison and the review's second set reserve only from it, each up to 3/8 of it, so two fit.
- The preview's share is the rest, up to the usual preview heap of about 508 MiB. The decoded file, staging and a fresh restore reserve only from it. On larger classes, what is above both shares is left unassigned.

Neither can use the other's share, so a large file no longer leaves a comparison without room. A library that can't merge keeps the whole budget for its preview, as before.

The cost is a smaller preview on a library that can merge:

| Class | Budget (MiB) | Merge share (MiB) | Preview share (MiB) | Preview records, restore only | Preview records, merge possible |
| --- | --- | --- | --- | --- | --- |
| Emulator 128 MiB | 74.7 | 18.7 | 56.0 | 66,647 | 47,986 |
| Emulator 192 MiB | 112.0 | 28.0 | 84.0 | 103,970 | 75,978 |
| Desktop 512 MiB | 298.7 | 64.0 | 234.7 | 290,584 | 226,602 |
| Desktop 1,024 MiB | 597.3 | 64.0 | 508.1 | 500,000 | 500,000 |
| Desktop 2,048 MiB | 1,194.7 | 64.0 | 508.1 | 500,000 | 500,000 |

The 1,024 and 2,048 MiB classes are unchanged. A 20,000 chapter library is about 28,000 records, so it still fits every class. A merge needs a budget of at least about 55 MiB, below which the preview's share can't hold its smallest limits.

## Proposed conservative profile

This profile proposes limits. The desktop app applies its 20,000 chapter cap. Android encodes the phone's caps, which no build applies yet. It admits only shapes that passed every gate together, at the sizes measured, and does not extrapolate between them. The chapter cap is the binding limit, and 20,000 chapters is a provisional development target.

| Platform and class | Restore | Merge |
| --- | --- | --- |
| Android phone, 256 MiB | Up to 20,000 chapters, into an empty library, with a target of about 5 s | Up to 15,000 chapters |
| Android emulator, 192 MiB | Up to 20,000 chapters | Up to 1,000 chapters for uniform libraries and 20,000 for the other three shapes |
| Android emulator, 128 MiB | Up to 20,000 chapters | Up to 20,000 chapters |
| Desktop, 512 MiB | Up to 20,000 chapters | Up to 20,000 chapters |
| Desktop, 1,024 and 2,048 MiB | Up to 20,000 chapters | Up to 20,000 chapters |

Above 20,000 chapters, the 2 s write gate fails wherever the preview admits the file, and the phone's 5 s restore target was not measured past 20,000. Raising the cap needs either a shorter transaction or a decision to relax that gate. The gates say to investigate before relaxing one.

The emulator rows are emulator results. The phone row rests on the quiet batches [after statement reuse](#after-statement-reuse): every restore and merge passed every defined gate up to 10,000 chapters, every merge of 15,000 chapters passed them too, and every run at 20,000 chapters missed a 2 s gate. A restore into an empty library takes a target of about 5 s instead, which every 20,000 chapter restore met. [Batch G](#in-the-foreground-with-the-screen-on) measured the same with the screen on and the harness in front, as a person would run a restore, and every group it shares with D and F held the same gates. Native headroom remains undefined.

### Desktop limits in use

The desktop app applies this profile's desktop cap as a provisional development target:

- A backup with more than 20,000 chapters is refused as too large while it is read, before anything is written. The cap is how the 2 s write target is kept, since nothing times a write that has started.
- The budget is split into a preview share and a merge share as described above. A restore keeps three quarters of the preview's lease for the decoded file and an eighth of the rest of its share for writing, and each set of a comparison asks for the least its limits allow, as the measured runs did.
- The budget is the app's maximum heap less 288 MiB for an open chapter and the rest of the app. The app runs with a 1 GiB maximum heap, which leaves 736 MiB, so both shares reach their caps: 64 MiB for merging and about 508 MiB for the preview. That is more than the 298.7 MiB the 512 MiB rows above were measured with. Below a maximum heap of about 343 MiB, the preview's share can't hold its smallest limits and no backup can be checked.

These limits were measured through the harness, which hands the backup over directly, not through the app's own file dialog. Before preparing a restore or merge and again before writing it, the desktop requires 72 MiB free on the disk that holds the library: 1.25 times 32 MiB, twice the largest database and journal measured at 20,000 chapters, plus 32 MiB. It refuses the write when it can't read the free space. The size of the library a backup merges into is not capped: the measured merges went into a library a tenth the size of the backup.

### Android limits, encoded but off

[`AndroidRestoreLimits.kt`](../../shared/src/jvmAndAndroidMain/kotlin/app/renkan/backup/AndroidRestoreLimits.kt) holds the limits the [phone](#phone) supports, as `RestoreCapacity` and `MergeCapacity` implementations. No Android build uses them. The app still stops at the preview, as [ADR 0020](../adr/0020-merging-a-backup-into-a-collection.md) requires, and `androidRestores` has no caller outside the tests. [AndroidRestoreLimitsTest](../../shared/src/jvmTest/kotlin/app/renkan/backup/AndroidRestoreLimitsTest.kt) drives the real `RestoreController` and `LibraryController` through them. Each refusal there leaves no write and the same library rows, as the desktop's free-space tests do.

| Limit | Value | Measurement it rests on |
| --- | --- | --- |
| Chapters in a backup, read for a restore or a merge | 20,000 | `ANDROID_RESTORE_CHAPTER_CAP`. A fresh restore writes into an empty library, so no reader's save can wait behind it, and its target is about 5 s. In batch D on 2027-01-01, every 20,000 chapter restore, five runs in each of four shapes, wrote in at most 2,318 ms, and a category save asked for during it waited at most 3,171 ms. In batch G, with the screen on and the harness in front, they wrote in at most 1,971 ms and the category save waited at most 2,692 ms. A larger file is refused as too large while it is read. |
| Chapters in a backup merged into a library with content | 15,000 | `ANDROID_MERGE_CHAPTER_CAP`, with the 2 s target. In batch F, every 15,000 chapter merge, five runs in each of four shapes, wrote in at most 1,789 ms, and the reader's save asked for during it returned in at most 1,800 ms. In batch G, in front with the screen on, they wrote in at most 1,843 ms and the save returned in at most 1,852 ms. Every 20,000 chapter merge in batches D and G missed 2 s, with writes of 2,082–2,483 ms. A larger file is refused as too large when it is compared, before anything is written. |
| Free space on the library's volume, before preparing and again before writing | 72 MiB | The desktop's rule: 1.25 times twice the largest database and journal at 20,000 chapters, plus 32 MiB. The phone's largest at 20,000 chapters was 16 MiB, before and after statement reuse, the same as the desktop's, so the figure is the same. The full-disk merge on 2026-12-30 failed with 9,400,320 bytes free against 44,376,642 needed. This check would have refused it before writing. |
| Native memory the system can still give, at every admission | 32 MiB | The reserve proposed from the phone's figures. A started process held 12–14 MiB. The worst restore or merge at 1,000 or 20,000 chapters peaked at 20.6 MiB, 20.2 MiB after statement reuse, and a preview the limits refused at 200,000 chapters at 30 MiB. With the harness in front, a started process held 26 MiB, the worst run peaked at 46.5 MiB, and none grew more than 20.7 MiB above its start. The highest SQLite page cache sample on the library connection was 2,111,975 bytes. |
| Heap | 112/192 of the class | Unchanged. The restore keeps three quarters of the preview's lease and an eighth of the rest of its share, and a merge share is a quarter of the budget, as the phone was measured with. |

The native reserve is applied as an admission check. `NativeRoom` asks how much memory the system can still give before it reports low memory. On Android, `androidNativeRoom` reads that from `ActivityManager.MemoryInfo` as `availMem` less `threshold`, and as nothing while `lowMemory` holds. An unknown or failed reading refuses. The capacity harness's `nativeHeadroom` gate still reads `undefined`. Nothing on a device has checked the Android reading.

**Decided: the write target.** The plan was to measure the phone again after statement reuse ([#234](https://github.com/nabobery/renkan/pull/234)), at 1,000, 5,000, 10,000 and 20,000 chapters, in all four shapes, five runs each, with a real reading-place save, `readingPlaceSave`, timed beside the category save proxy, `competingSave`. If 20,000 chapters passed 2 s, the cap would be 20,000. Otherwise a fresh restore into an empty library would get about 5 s and a cap of 20,000, because no reading-place save can wait behind it, and a merge would keep 2 s with the largest measured cap that passes. The write stays one transaction. It isn't split to shorten it.

The [batches after statement reuse](#after-statement-reuse) settled it. 20,000 chapters does not pass 2 s: every run missed a 2 s gate. So:

1. A fresh restore gets about 5 s and a cap of 20,000 chapters. Its slowest measured figure was a category save that waited 3,171 ms.
2. A merge keeps 2 s. It passed at 15,000 chapters, the one size measured between 10,000 and 20,000. Its slowest reading-place save, 1,852 ms in batch G, left 148 ms, or 7% of its 2 s, to spare. The cap is 15,000.
3. Both caps rest on quiet runs. [Batch G](#in-the-foreground-with-the-screen-on) measured them again with the screen on and the harness in front, and every group matched the screen-off batches, so both caps stand. On the same phone while it was busy with other work, runs of every size took up to 14 times as long, and 5,000 chapter merges took up to 4,678 ms, so a smaller cap wouldn't have kept them under their targets. Busy runs are reported and set no cap.
4. Before Android offers restore or merge, a second device must run the 15,000 chapter merge and the 20,000 chapter restore within their targets. A run-time limit on write time isn't an alternative: the write is one transaction, so stopping it late would roll back the whole restore or merge.

The limits rest on one phone with a 256 MiB class, as the [list below](#still-needed-from-a-physical-device) explains.

## Where the write spends time

The [optional SQLite profile](../../tools/capacity/README.md#profiling-sqlite) separates preparation
and execution of the two inserts in `SqlImportRows.storeChapter` from the other statements and
the commit. Both inserts go through `executeOne`, which adds `RETURNING 1` and checks that exactly
one row changed. Each 20,000 chapter run below prepared 40,000 chapter inserts and stepped them
80,000 times. A step can include constraint and index work, storage waits and time off CPU.

These are **desktop diagnostics only**. On 2026-12-29, 18:26–18:29 UTC, an Apple M4 with
Temurin 21.0.13.1 ran the uniform 20,000 chapter cases in fresh 512 MiB JVMs, using the harness
changes on top of `1e20f815` and AndroidX bundled SQLite 2.7.1. Other builds ran concurrently.
The first batch ran once per scenario and the second twice. All six passed their correctness
checks, including counts, integrity and foreign keys. Times are in ms, rounded independently.
BEGIN took less than 0.1 ms in each. The remainder includes binding, closing statements, Kotlin
work and the probe itself.

| Scenario and batch | Write | Chapter prepares | Chapter steps | Other prepares and steps | COMMIT step | Remainder |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Restore A | 1,117 | 351 | 529 | 34 | 9 | 194 |
| Restore B1 | 2,132 | 348 | 1,174 | 36 | 368 | 206 |
| Restore B2 | 6,361 | 353 | 5,526 | 152 | 50 | 281 |
| Merge A | 3,764 | 487 | 704 | 2,252 | 6 | 315 |
| Merge B1 | 1,154 | 277 | 452 | 15 | 257 | 153 |
| Merge B2 | 836 | 248 | 309 | 15 | 126 | 139 |

Preparing and stepping the two chapter inserts took most of the write in five runs. In merge A
the remaining statements took most of it, a delay neither repeat reproduced. A separate ordinary
run of each scenario wrote in 1,757 ms for restore and 1,968 ms for merge. The load varied too
much to estimate probe overhead. Keep these runs out of the capacity tables and gate decisions.

The largest observed pager cache reading was 2,112,384 bytes in both phases of all six runs.
Each write had 84 samples. Each first listing read had 42 for restore or 48 for merge. These are
samples of the library connection's current usage. They can miss spikes, overlap native heap
and PSS, and say nothing about the phone's cache. The earlier phone runs have no such samples.

On the [phone](#sustained-load-sqlites-cache-and-a-full-disk), the diagnostic batch ran each
restore and merge twice, in all four shapes, at 1,000 and 20,000 chapters. Individual writes
at 20,000 chapters took 6,530–19,209 ms with the probe and 3,701–4,738 ms in the sustained
batch that followed. Use the diagnostic runs to compare shares of the write time. The table
shows the range of the two runs in each group, in ms.

| Scenario | Shape | Chapters | Write | Chapter prepares | Chapter steps | Other prepares and steps | COMMIT step | Remainder |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| restore | largesttitle | 20,000 | 6,530–6,594 | 2,466–2,510 | 1,706–1,731 | 4 | 25–30 | 2,325 |
| restore | skew | 20,000 | 7,434–7,451 | 2,600–2,612 | 1,924–1,946 | 190–195 | 25–30 | 2,679–2,684 |
| restore | uniform | 20,000 | 9,633–12,594 | 3,299–4,352 | 2,423–3,071 | 260–322 | 20–27 | 3,625–4,829 |
| restore | widetext | 20,000 | 9,041–9,794 | 3,111–3,500 | 2,251–2,415 | 227–236 | 25–27 | 3,425–3,619 |
| merge | largesttitle | 20,000 | 7,405–7,481 | 2,579–2,658 | 1,844–1,887 | 4–6 | 23–37 | 2,906–2,943 |
| merge | skew | 20,000 | 8,295–10,021 | 2,747–3,357 | 2,143–2,511 | 139–148 | 20–24 | 3,237–3,991 |
| merge | uniform | 20,000 | 13,986–19,209 | 4,531–6,009 | 3,354–4,420 | 148–389 | 24–52 | 5,928–8,341 |
| merge | widetext | 20,000 | 8,361–17,590 | 2,735–5,730 | 2,245–4,415 | 138 | 21–28 | 3,216–7,286 |

In every shape, preparing the two chapter inserts took 31–38% of the write and stepping them
23–27%. The other statements took at most 3% and COMMIT under 1%. The remainder, binding,
closing, Kotlin work and the probe, took 35–43%, more than on the desktop. At 1,000 chapters the
remainder took 48–60%, preparing 23–31% and stepping 12–15%. The repeat across shapes at 20,000
chapters says preparation is the largest cost the change
could remove. [Statement reuse](#statement-reuse) now removes it, keeping row checks, receipts and
the single atomic write. The phone's own profile after the change is [under statement
reuse](#on-the-phone-after-statement-reuse). Android restore and merge remain unavailable.

In every 20,000 chapter diagnostic run on the phone, the highest pager cache sample was
2,111,975 bytes during both the write and the first listing. At 1,000 chapters the highest
samples ranged from 1.49 to 1.84 MB. The probe samples the library connection every 512
statements and just before COMMIT. SQLite reports approximate current usage with no high-water
mark for this counter, so the probe can miss a peak between samples. SQLite's `cache_size`
suggests a limit. These readings cannot establish that the cache was full.

### A native reserve

[The Android limits](#android-limits-encoded-but-off) now encode a reserve of **32 MiB** of native
memory, checked before each admission of a restore or merge. Nothing in the app calls them yet. The
value comes from these phone figures, which it holds for every run measured:

- A process that has only started holds 12–14 MiB of native memory.
- The worst restore or merge at 1,000 or 20,000 chapters peaked at 20.6 MiB, and a preview the limits
  refused at 200,000 chapters at 30 MiB.
- SQLite page cache usage overlaps native memory and PSS. The highest sample on the library
  connection was 2,111,975 bytes. Higher usage between samples could have gone unrecorded.

It rests on one phone with a 256 MiB class. It is proposed, not validated: nothing on a device
has checked the Android admission reading, and the harness's `nativeHeadroom` gate in
`tools/capacity/summarize.py` still reads `undefined` because no document or code defines it.

### Statement reuse

`SqlImportRows` now prepares each of its changes once per restore or merge and rebinds it for
every row. The row checks, receipts, constraints and single transaction are unchanged. A 20,000
chapter write prepares each chapter insert once instead of 20,000 times.

These are **desktop measurements only**. On 2027-01-01, 11:18–11:27 UTC, an Apple M4 with
Temurin 21.0.13.1 and AndroidX bundled SQLite 2.7.1 ran each batch in fresh 512 MiB JVMs, three
runs of every restore and merge shape at 1,000 and 20,000 chapters. "Before" is `94a59baa`.
"After" is `72a83804`, which differs only in the restore and merge write. The batches alternated:
ordinary after, ordinary before, diagnostic before, diagnostic after. Other builds ran
concurrently. All 192 runs of the four batches and the 12 of the repeat below passed their
correctness checks, including counts, integrity and foreign keys. Times are in ms. Each range
covers the three runs.

An earlier pass of the same batches, 144 runs that all passed, was discarded. It ran while another
job kept every core busy, so its timings measured that contention as well: 20,000 chapter
diagnostic writes after the change took 700–5,186 ms. The comparison was run again, alternating
the batches, once that job had finished. Only the rerun is reported below.

Ordinary runs, without the SQLite profile:

| Scenario | Shape | Chapters | Passed | Write before (ms) | Write after (ms) |
| --- | --- | --- | --- | ---: | ---: |
| restore | uniform | 1,000 | 3/3 and 3/3 | 45–95 | 31–41 |
| restore | skew | 1,000 | 3/3 and 3/3 | 45–57 | 39–43 |
| restore | largesttitle | 1,000 | 3/3 and 3/3 | 46–48 | 28–37 |
| restore | widetext | 1,000 | 3/3 and 3/3 | 45–51 | 34–42 |
| restore | uniform | 20,000 | 3/3 and 3/3 | 657–759 | 320–384 |
| restore | skew | 20,000 | 3/3 and 3/3 | 603–774 | 315–443 |
| restore | largesttitle | 20,000 | 3/3 and 3/3 | 626–662 | 290–383 |
| restore | widetext | 20,000 | 3/3 and 3/3 | 685–797 | 354–488 |
| merge | uniform | 1,000 | 3/3 and 3/3 | 37–42 | 23–25 |
| merge | skew | 1,000 | 3/3 and 3/3 | 35–38 | 23–26 |
| merge | largesttitle | 1,000 | 3/3 and 3/3 | 32–38 | 20–23 |
| merge | widetext | 1,000 | 3/3 and 3/3 | 36–38 | 25–37 |
| merge | uniform | 20,000 | 3/3 and 3/3 | 695–741 | 504–517 |
| merge | skew | 20,000 | 3/3 and 3/3 | 648–797 | 423–531 |
| merge | largesttitle | 20,000 | 3/3 and 3/3 | 587–726 | 423–501 |
| merge | widetext | 20,000 | 3/3 and 3/3 | 701–821 | 410–547 |

With the [SQLite profile](../../tools/capacity/README.md#profiling-sqlite), where "chapter
prepares" counts both inserts and the share is their preparation time over the write:

| Scenario | Shape | Chapters | Write before (ms) | Write after (ms) | Chapter prepares before / after | Chapter prepare share before | Chapter prepare share after |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: |
| restore | uniform | 1,000 | 48–65 | 37–47 | 2,000 / 2 | 21%–25% | 0.1%–0.2% |
| restore | skew | 1,000 | 46–49 | 34–53 | 2,000 / 2 | 24%–25% | 0.1%–0.1% |
| restore | largesttitle | 1,000 | 42–50 | 28–38 | 2,000 / 2 | 25%–29% | 0.1%–0.2% |
| restore | widetext | 1,000 | 45–52 | 35–52 | 2,000 / 2 | 23%–26% | 0.1%–0.1% |
| restore | uniform | 20,000 | 633–745 | 348–681 | 40,000 / 2 | 32%–36% | < 0.1% |
| restore | skew | 20,000 | 628–770 | 395–721 | 40,000 / 2 | 31%–36% | < 0.1% |
| restore | largesttitle | 20,000 | 609–693 | 330–2,776 | 40,000 / 2 | 33%–38% | < 0.1% |
| restore | widetext | 20,000 | 623–740 | 3,844–4,363 | 40,000 / 2 | 31%–37% | < 0.1% |
| merge | uniform | 1,000 | 37–43 | 29–86 | 2,000 / 2 | 28%–32% | 0.1%–0.2% |
| merge | skew | 1,000 | 39–39 | 27–38 | 2,000 / 2 | 30%–31% | 0.1%–0.3% |
| merge | largesttitle | 1,000 | 36–40 | 19–24 | 2,000 / 2 | 31%–34% | 0.1%–0.2% |
| merge | widetext | 1,000 | 37–41 | 23–25 | 2,000 / 2 | 30%–32% | 0.2%–0.2% |
| merge | uniform | 20,000 | 661–1,306 | 359–565 | 40,000 / 2 | 28%–35% | < 0.1% |
| merge | skew | 20,000 | 657–1,284 | 378–1,150 | 40,000 / 2 | 18%–36% | < 0.1% |
| merge | largesttitle | 20,000 | 714–1,260 | 326–1,721 | 40,000 / 2 | 32%–36% | < 0.1% |
| merge | widetext | 20,000 | 906–971 | 508–661 | 40,000 / 2 | 28%–32% | < 0.1% |

Between 11:24:42 and 11:25:03 every statement group slowed, not only the chapter inserts. The
slow restores fall in that window. The two slow merges outside it spent 0.7 and 1.3 s in
COMMIT. A repeat of the two slowest restore groups right afterwards, after and then before,
found no such delay:

| Scenario | Shape | Chapters | Write before (ms) | Write after (ms) | Chapter prepares before / after | Chapter prepare share before | Chapter prepare share after |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: |
| restore | largesttitle | 20,000 | 640–917 | 320–450 | 40,000 / 2 | 27%–39% | < 0.1% |
| restore | widetext | 20,000 | 767–881 | 434–585 | 40,000 / 2 | 30%–33% | < 0.1% |

Preparing the two chapter inserts took 21–34% of the write at 1,000 chapters and 18–39% at
20,000 before, and at most 0.3% after. Ordinary 20,000 chapter writes took 587–821 ms before and
290–547 ms after. After the change, stepping the two inserts took 42–92% of each profiled 20,000
chapter write, except the two merges whose COMMIT took 64% and 75%. These runs show what
preparation cost on the desktop. They say nothing about a phone.

#### On the phone, after statement reuse

Batch E ran on the [phone](#after-statement-reuse) on 2027-01-01, 21:42–21:48 UTC, at e488509
with the SQLite profile: restore and merge in all four shapes at 1,000 and 20,000 chapters, two
runs each, 32 runs, all passing their correctness checks. Each write prepared each chapter insert
once and stepped them 4,000 times at 1,000 chapters and 80,000 times at 20,000. Times are in ms,
and each range covers the two runs. The share is the chapter inserts' preparation time over the
write.

| Scenario | Shape | Chapters | Write | Chapter prepares | Chapter steps | Other prepares and steps | COMMIT step | Remainder | Chapter prepare share |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| restore | largesttitle | 1,000 | 129 | 0.2 | 27–28 | 2 | 10–13 | 87–89 | 0.12%–0.15% |
| restore | skew | 1,000 | 154 | 0.2 | 30 | 6–8 | 10–11 | 105–106 | 0.11%–0.15% |
| restore | uniform | 1,000 | 150 | 0.2 | 29–30 | 6 | 6–10 | 104–108 | 0.11%–0.13% |
| restore | widetext | 1,000 | 159–161 | 0.2 | 31–37 | 6 | 10–12 | 108–110 | 0.10%–0.12% |
| restore | largesttitle | 20,000 | 1,680–1,696 | 0.3–0.4 | 768–778 | 3 | 22–23 | 887–892 | 0.02% |
| restore | skew | 20,000 | 1,917–1,971 | 0.3 | 845–885 | 42–43 | 24–29 | 1,000–1,019 | 0.01%–0.02% |
| restore | uniform | 20,000 | 1,988–1,989 | 0.2 | 903–905 | 49–50 | 24 | 1,009–1,013 | 0.01% |
| restore | widetext | 20,000 | 1,995–2,074 | 0.2 | 917–949 | 52–55 | 25 | 1,001–1,045 | 0.01% |
| merge | largesttitle | 1,000 | 175–187 | 0.2 | 33 | 2–4 | 11–13 | 128–137 | 0.09%–0.13% |
| merge | skew | 1,000 | 199–205 | 0.2 | 33–34 | 4–5 | 11–12 | 149–155 | 0.11% |
| merge | uniform | 1,000 | 204–213 | 0.2 | 34–35 | 4–15 | 11 | 152–153 | 0.09%–0.11% |
| merge | widetext | 1,000 | 203–204 | 0.2 | 34–35 | 4 | 11–12 | 153–154 | 0.11% |
| merge | largesttitle | 20,000 | 2,224–2,304 | 0.3–0.4 | 896–929 | 3–6 | 26 | 1,298–1,344 | 0.01%–0.02% |
| merge | skew | 20,000 | 2,387–2,408 | 0.3 | 993–1,002 | 25–27 | 21–24 | 1,343–1,359 | 0.01% |
| merge | uniform | 20,000 | 2,472–2,476 | 0.3 | 1,044–1,053 | 26–27 | 26–32 | 1,370–1,371 | 0.01% |
| merge | widetext | 20,000 | 2,453–2,484 | 0.3–0.4 | 1,027–1,056 | 28–29 | 21–22 | 1,376–1,378 | 0.01% |

Preparing the chapter inserts took 31–38% of a 20,000 chapter write on the phone before the
change, and at most 0.02% after; at 1,000 chapters it fell from 23–31% to at most 0.15%. Every
statement of the write together took at most 1.84% to prepare. At 20,000 chapters, stepping the
two inserts now takes 40–46% of the write, the other statements at most 3% and COMMIT 1–2%. The
remainder, which is binding, reading rows, closing statements, Kotlin work and the probe, takes
50–58%, and 67–76% at 1,000 chapters. It is now the largest part of the write, and the probe
no longer slows the write much: these writes took 1,680–2,484 ms, against 1,586–2,433 ms in the
ordinary batch D that ran just before.

The probe samples the library connection every 512 prepared statements, so each write now has
only its first sample and the one before COMMIT. The highest write sample was still 2,111,975 bytes
at 20,000 chapters and 1.49–1.81 MB at 1,000.

## Still needed from a physical device

[One phone](#phone) has been measured: a 256 MiB class, its write and wait times, both budget shares, the peak merge reservation, native memory and PSS, SQLite's page cache on the library's own connections, a run under sustained load, a merge on a full data volume, and the same matrix again after statement reuse, with a reader's save timed during each write. A [native reserve](#a-native-reserve) is encoded for Android but not validated on a device.

Record the device model, Android version, regular memory class, build revision, test conditions, outcomes and failed attempts alongside each set of results. Still needed:

- A second device of any class, running the 15,000 chapter merge and the 20,000 chapter restore within their targets. This is required before Android offers restore or merge.
- A low-memory phone below 192 MiB and an older Android version. These are deferred.
- A definition of the harness's `nativeHeadroom` gate, and a device check of the Android admission reading against it.
- A cold launch of a release-like build of the app. The scripts build none, and opening the library in the test process doesn't count.
- A full disk on the device's own file system with the free-space check in force. The harness fills the database by capping its page count, and the full-disk merge above recorded free space without refusing on it.
- The system picker and file grants on the restore path. The harness hands the backup over directly, and the apps don't restore on Android yet.
- A second preview after the app restarts. The harness has no scenario for it.
- A run under thermal throttling. Sustained runs didn't make this phone throttle, and nothing was done to heat it.
- What a busy phone does to a restore or merge. The caps rest on quiet runs, with the screen off or with the harness in front. In batches A and B, runs of every size took up to 14 times as long while the phone's own CPU was busy. Batch H showed that a test process behind the launcher stays out of the background groups and runs as fast as in front. The harness reads nothing of other apps, so it can't name the work that slowed A and B.
- Merges between 15,000 and 20,000 chapters, if the merge cap is to rise.
- Sizes between 20,000 and 200,000 chapters, if a cap is to rise past 20,000.

## Reproducing

```sh
AVD=<your virtual device> sh tools/capacity/run-emulator.sh
sh tools/capacity/run-desktop.sh
python3 -B tools/capacity/summarize.py shared/build/capacity/emulator/results.jsonl
python3 -B tools/capacity/summarize.py shared/build/capacity/desktop/results.jsonl
```

See [`tools/capacity/README.md`](../../tools/capacity/README.md) for the variables each script takes.
