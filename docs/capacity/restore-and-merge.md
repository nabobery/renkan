# Restore and merge capacity

This records what restoring and merging a backup cost on generated libraries, and proposes the most each platform and heap class should admit. Neither restore nor merge is offered in either app yet, and nothing here changes that. Accepting these numbers comes before any of it is wired in. [ADR 0020](../adr/0020-merging-a-backup-into-a-collection.md) keeps merging unavailable until limits exist.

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

The libraries hold 1,000, 20,000 and 200,000 chapters, in four shapes: uniform titles, a skewed library with one large title, one title holding every chapter, and text that takes two bytes a letter. Each also has categories, assignments, history and saved searches. A merge first imports a tenth of the library, binds 100 local chapters, then merges the whole backup into it.

The emulator and the desktop are kept apart throughout. An emulator runs on the host's storage and CPU, so its timings say little about a phone's, and its memory class is the image's, not a real device's.

### Repeated runs

No other build ran on the machine during the kept runs. An earlier emulator matrix overlapped other builds and stopped on a harness fault, so it was discarded and the whole matrix was run again. Of the kept runs, these were repeated:

- `rollback`, uniform, 200,000 chapters, at 192 and 128 MiB. Every first run failed because the rollback scenario did not expect the preview limits to refuse the file before the write. The harness was fixed and all ten repeated.
- `mergeMeasured`, uniform, 20,000 chapters, at 192 MiB. One run took 2,260 ms to write against 952–1,193 ms for the other four. It overlapped nothing known, and all five were repeated: 1,001–1,096 ms. The repeat replaces the first five.

## Scenarios

| Scenario | What it does |
| --- | --- |
| `restore` | Restores into an empty library. A save and a listing are asked for while the write runs, and wait behind it. Then a bookmark relist, a rescan with nothing connected, a reopen, and integrity and foreign-key checks. |
| `cold` | Opens, in a new process, the library a `restore` of the same run kept. |
| `merge` | Merges under the accounting the app has now. |
| `mergeMeasured` | The same merge, given a budget past the usual preview limits plus a 64 MiB allowance, so that what a merge costs can be measured. The unused allocations still hold the real heap at the class. The app could not do this today. |
| `rollback` | Restores into a database that cannot grow past its first title, then restores the same file where it can. |
| `noCapacity` | The capacity cannot be established, so the file is refused before anything is written. |
| `overCap` | The library is one chapter over the cap the run sets, so it is refused before anything is written. |

## Thresholds

The gates are experiment thresholds, not observed limits or promises. A boundary holds when it has at least five fresh passing runs and no failures, and when every passing run holds every gate:

- the write, competing save, post-commit publication wait, and the first listing take at most 2 s, and the bookmark relist at most 1 s
- a reopen and a rescan with nothing connected take at most 5 s
- the Java peak, less the unused allocations, leaves 20% of the class free
- free space on the database's volume is at least 1.25 times the database's growth plus 32 MiB

Native headroom has no budget yet. The figures below report native peaks, but the gate reads `undefined` until a native budget is chosen.

## Results

The post-commit publication wait (named `competingListing` in the kept raw results) ends at any newer listing observed after commit, which may come from the restore or competing save rather than the retry request. The tables use overall memory peaks; samples spanning phase changes still count there, while future phase peaks omit them.

The kept rescan timings used an immediate activity read to confirm admission; future runs wait for a newer listing and idle activity so a fast completion cannot cause a false failure. The kept skew backups placed rounding remainder in the last title; future backups distribute it from the start of the tail to preserve non-increasing sizes. These libraries have the same chapter totals but different tail distributions.

### Emulator

Every figure is the worst of the passing runs. "Save waits" is the competing save, which waited at least as long as the post-commit publication wait in all 260 runs that measured both. A refused merge reports the first listing and peaks of the earlier import it needed first.

| Heap class (MiB) | Scenario | Shape | Chapters | Passed | Outcome | Write (ms) | Save waits (ms) | First listing (ms) | Bookmark relist (ms) | Reopen (ms) | Rescan (ms) | Mixed / local-only rescan (ms) | Java peak (MiB) | Native peak (MiB) | PSS or RSS (MiB) | Database + journal (MiB) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 192 | cold | uniform | 1,000 | 5/5 | imported | - | - | - | - | 32 | - | - | 4.2 | 6.6 | 82 | 1.1 |
| 192 | cold | uniform | 20,000 | 5/5 | imported | - | - | - | - | 125 | - | - | 9.3 | 8.2 | 81 | 13 |
| 192 | cold | uniform | 200,000 | 5/5 | refusedByPreviewLimits | - | - | - | - | - | - | - | - | - | - | - |
| 192 | merge | uniform | 1,000 | 5/5 | refusedNoMergeRoom | - | - | 4 | - | - | - | - | 12 | 8.0 | 93 | 0.9 |
| 192 | merge | uniform | 20,000 | 5/5 | refusedNoMergeRoom | - | - | 16 | - | - | - | - | 17 | 14 | 101 | 2.2 |
| 192 | merge | uniform | 200,000 | 5/5 | refusedByPreviewLimits | - | - | 79 | - | - | - | - | 31 | 16 | 117 | 14 |
| 192 | mergemeasured | largesttitle | 1,000 | 5/5 | merged | 78 | - | 15 | - | 11 | - | 109 / 84 | 13 | 8.6 | 94 | 1.5 |
| 192 | mergemeasured | largesttitle | 20,000 | 5/5 | merged | 1078 | - | 68 | - | 85 | - | 247 / 105 | 20 | 14 | 108 | 14 |
| 192 | mergemeasured | largesttitle | 200,000 | 5/5 | merged | 9850 | - | 422 | - | 1027 | - | 1196 / 75 | 106 | 16 | 296 | 134 |
| 192 | mergemeasured | skew | 1,000 | 5/5 | merged | 97 | - | 19 | - | 18 | - | 120 / 91 | 13 | 8.6 | 94 | 1.5 |
| 192 | mergemeasured | skew | 20,000 | 5/5 | merged | 1123 | - | 81 | - | 64 | - | 254 / 82 | 22 | 14 | 112 | 15 |
| 192 | mergemeasured | skew | 200,000 | 5/5 | merged | 11948 | - | 579 | - | 802 | - | 1513 / 75 | 112 | 19 | 199 | 141 |
| 192 | mergemeasured | uniform | 1,000 | 5/5 | merged | 99 | - | 22 | - | 12 | - | 127 / 88 | 13 | 8.6 | 94 | 1.5 |
| 192 | mergemeasured | uniform | 20,000 | 5/5 | merged | 1096 | - | 82 | - | 63 | - | 232 / 76 | 22 | 14 | 112 | 15 |
| 192 | mergemeasured | uniform | 200,000 | 5/5 | merged | 11694 | - | 601 | - | 906 | - | 1649 / 83 | 103 | 18 | 195 | 145 |
| 192 | mergemeasured | widetext | 1,000 | 5/5 | merged | 94 | - | 19 | - | 12 | - | 117 / 80 | 13 | 8.6 | 94 | 1.6 |
| 192 | mergemeasured | widetext | 20,000 | 5/5 | merged | 1065 | - | 94 | - | 65 | - | 243 / 76 | 21 | 15 | 110 | 16 |
| 192 | mergemeasured | widetext | 200,000 | 5/5 | merged | 11093 | - | 617 | - | 851 | - | 1483 / 74 | 107 | 18 | 199 | 155 |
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
| 128 | merge | uniform | 1,000 | 5/5 | refusedNoMergeRoom | - | - | 2 | - | - | - | - | 12 | 8.0 | 91 | 0.9 |
| 128 | merge | uniform | 20,000 | 5/5 | refusedNoMergeRoom | - | - | 13 | - | - | - | - | 18 | 14 | 102 | 2.2 |
| 128 | merge | uniform | 200,000 | 5/5 | refusedByPreviewLimits | - | - | 82 | - | - | - | - | 26 | 15 | 112 | 14 |
| 128 | mergemeasured | largesttitle | 1,000 | 5/5 | merged | 77 | - | 20 | - | 10 | - | 106 / 77 | 13 | 8.5 | 93 | 1.5 |
| 128 | mergemeasured | largesttitle | 20,000 | 5/5 | merged | 980 | - | 63 | - | 43 | - | 192 / 73 | 21 | 14 | 108 | 14 |
| 128 | mergemeasured | largesttitle | 200,000 | 5/5 | merged | 10009 | - | 445 | - | 613 | - | 1163 / 73 | 104 | 17 | 220 | 133 |
| 128 | mergemeasured | skew | 1,000 | 5/5 | merged | 83 | - | 17 | - | 11 | - | 102 / 76 | 13 | 8.6 | 91 | 1.5 |
| 128 | mergemeasured | skew | 20,000 | 5/5 | merged | 1011 | - | 84 | - | 67 | - | 235 / 78 | 21 | 14 | 111 | 15 |
| 128 | mergemeasured | skew | 200,000 | 5/5 | merged | 10570 | - | 553 | - | 760 | - | 1395 / 72 | 109 | 18 | 195 | 141 |
| 128 | mergemeasured | uniform | 1,000 | 5/5 | merged | 84 | - | 18 | - | 12 | - | 107 / 77 | 13 | 8.6 | 92 | 1.5 |
| 128 | mergemeasured | uniform | 20,000 | 5/5 | merged | 962 | - | 78 | - | 63 | - | 240 / 73 | 20 | 14 | 111 | 15 |
| 128 | mergemeasured | uniform | 200,000 | 5/5 | merged | 10401 | - | 571 | - | 771 | - | 1515 / 76 | 102 | 18 | 257 | 145 |
| 128 | mergemeasured | widetext | 1,000 | 5/5 | merged | 96 | - | 26 | - | 12 | - | 107 / 76 | 13 | 8.6 | 92 | 1.6 |
| 128 | mergemeasured | widetext | 20,000 | 5/5 | merged | 1101 | - | 82 | - | 79 | - | 222 / 107 | 23 | 14 | 113 | 16 |
| 128 | mergemeasured | widetext | 200,000 | 5/5 | merged | 10571 | - | 561 | - | 771 | - | 1443 / 72 | 105 | 18 | 197 | 155 |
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

### Desktop

The same figures. Desktop reports no native peak. Each cold run is its own JVM, and the Reopen figure starts once that JVM is running and the library is opened, so it leaves out the JVM's own start.

| Heap class (MiB) | Scenario | Shape | Chapters | Passed | Outcome | Write (ms) | Save waits (ms) | First listing (ms) | Bookmark relist (ms) | Reopen (ms) | Rescan (ms) | Mixed / local-only rescan (ms) | Java peak (MiB) | Native peak (MiB) | PSS or RSS (MiB) | Database + journal (MiB) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 2048 | cold | uniform | 1,000 | 5/5 | imported | - | - | - | - | 196 | - | - | 9.2 | - | 77 | 1.1 |
| 2048 | cold | uniform | 20,000 | 5/5 | imported | - | - | - | - | 229 | - | - | 14 | - | 88 | 13 |
| 2048 | cold | uniform | 200,000 | 5/5 | imported | - | - | - | - | 997 | - | - | 63 | - | 149 | 125 |
| 2048 | merge | uniform | 1,000 | 5/5 | merged | 34 | - | 6 | - | 5 | - | 45 / 29 | 38 | - | 128 | 1.5 |
| 2048 | merge | uniform | 20,000 | 5/5 | merged | 654 | - | 32 | - | 40 | - | 93 / 36 | 89 | - | 221 | 15 |
| 2048 | merge | uniform | 200,000 | 5/5 | merged | 6813 | - | 475 | - | 643 | - | 717 / 25 | 338 | - | 521 | 145 |
| 2048 | mergemeasured | largesttitle | 1,000 | 5/5 | merged | 33 | - | 5 | - | 4 | - | 45 / 27 | 37 | - | 127 | 1.4 |
| 2048 | mergemeasured | largesttitle | 20,000 | 5/5 | merged | 562 | - | 24 | - | 44 | - | 76 / 26 | 91 | - | 223 | 14 |
| 2048 | mergemeasured | largesttitle | 200,000 | 5/5 | merged | 6168 | - | 354 | - | 493 | - | 550 / 35 | 565 | - | 769 | 133 |
| 2048 | mergemeasured | skew | 1,000 | 5/5 | merged | 34 | - | 6 | - | 5 | - | 45 / 28 | 40 | - | 125 | 1.5 |
| 2048 | mergemeasured | skew | 20,000 | 5/5 | merged | 583 | - | 30 | - | 37 | - | 91 / 25 | 86 | - | 217 | 15 |
| 2048 | mergemeasured | skew | 200,000 | 5/5 | merged | 6528 | - | 482 | - | 630 | - | 705 / 26 | 267 | - | 449 | 141 |
| 2048 | mergemeasured | uniform | 1,000 | 5/5 | merged | 33 | - | 6 | - | 4 | - | 44 / 26 | 40 | - | 128 | 1.5 |
| 2048 | mergemeasured | uniform | 20,000 | 5/5 | merged | 618 | - | 31 | - | 38 | - | 89 / 25 | 88 | - | 216 | 15 |
| 2048 | mergemeasured | uniform | 200,000 | 5/5 | merged | 6785 | - | 462 | - | 607 | - | 750 / 29 | 341 | - | 538 | 145 |
| 2048 | mergemeasured | widetext | 1,000 | 5/5 | merged | 34 | - | 7 | - | 5 | - | 55 / 27 | 40 | - | 126 | 1.6 |
| 2048 | mergemeasured | widetext | 20,000 | 5/5 | merged | 579 | - | 38 | - | 38 | - | 101 / 25 | 87 | - | 213 | 16 |
| 2048 | mergemeasured | widetext | 200,000 | 5/5 | merged | 6679 | - | 519 | - | 602 | - | 644 / 30 | 351 | - | 538 | 155 |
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
| 1024 | merge | uniform | 1,000 | 5/5 | merged | 35 | - | 5 | - | 5 | - | 46 / 32 | 41 | - | 126 | 1.5 |
| 1024 | merge | uniform | 20,000 | 5/5 | merged | 599 | - | 32 | - | 38 | - | 90 / 25 | 90 | - | 218 | 15 |
| 1024 | merge | uniform | 200,000 | 5/5 | merged | 7153 | - | 448 | - | 627 | - | 661 / 25 | 283 | - | 474 | 145 |
| 1024 | mergemeasured | largesttitle | 1,000 | 5/5 | merged | 32 | - | 5 | - | 4 | - | 44 / 28 | 38 | - | 134 | 1.4 |
| 1024 | mergemeasured | largesttitle | 20,000 | 5/5 | merged | 539 | - | 24 | - | 33 | - | 139 / 26 | 90 | - | 221 | 14 |
| 1024 | mergemeasured | largesttitle | 200,000 | 5/5 | merged | 7826 | - | 631 | - | 574 | - | 558 / 39 | 414 | - | 625 | 133 |
| 1024 | mergemeasured | skew | 1,000 | 5/5 | merged | 34 | - | 6 | - | 5 | - | 47 / 31 | 40 | - | 126 | 1.5 |
| 1024 | mergemeasured | skew | 20,000 | 5/5 | merged | 583 | - | 32 | - | 38 | - | 100 / 27 | 92 | - | 218 | 15 |
| 1024 | mergemeasured | skew | 200,000 | 5/5 | merged | 6978 | - | 435 | - | 603 | - | 698 / 25 | 260 | - | 444 | 141 |
| 1024 | mergemeasured | uniform | 1,000 | 5/5 | merged | 33 | - | 6 | - | 5 | - | 48 / 29 | 41 | - | 126 | 1.5 |
| 1024 | mergemeasured | uniform | 20,000 | 5/5 | merged | 602 | - | 30 | - | 39 | - | 103 / 29 | 90 | - | 218 | 15 |
| 1024 | mergemeasured | uniform | 200,000 | 5/5 | merged | 8477 | - | 543 | - | 707 | - | 667 / 37 | 231 | - | 405 | 145 |
| 1024 | mergemeasured | widetext | 1,000 | 5/5 | merged | 33 | - | 6 | - | 5 | - | 45 / 36 | 32 | - | 125 | 1.6 |
| 1024 | mergemeasured | widetext | 20,000 | 5/5 | merged | 623 | - | 32 | - | 39 | - | 92 / 25 | 86 | - | 214 | 16 |
| 1024 | mergemeasured | widetext | 200,000 | 5/5 | merged | 6798 | - | 499 | - | 598 | - | 703 / 41 | 300 | - | 481 | 155 |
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
| 512 | merge | uniform | 1,000 | 5/5 | refusedNoMergeRoom | - | - | 3 | - | - | - | - | 14 | - | 95 | 0.9 |
| 512 | merge | uniform | 20,000 | 5/5 | refusedNoMergeRoom | - | - | 5 | - | - | - | - | 25 | - | 122 | 2.2 |
| 512 | merge | uniform | 200,000 | 5/5 | refusedNoMergeRoom | - | - | 29 | - | - | - | - | 105 | - | 238 | 14 |
| 512 | mergemeasured | largesttitle | 1,000 | 5/5 | merged | 32 | - | 5 | - | 4 | - | 44 / 27 | 38 | - | 119 | 1.4 |
| 512 | mergemeasured | largesttitle | 20,000 | 5/5 | merged | 547 | - | 24 | - | 33 | - | 80 / 26 | 91 | - | 222 | 14 |
| 512 | mergemeasured | largesttitle | 200,000 | 5/5 | merged | 6184 | - | 314 | - | 516 | - | 542 / 25 | 302 | - | 442 | 134 |
| 512 | mergemeasured | skew | 1,000 | 5/5 | merged | 49 | - | 11 | - | 5 | - | 71 / 31 | 40 | - | 126 | 1.5 |
| 512 | mergemeasured | skew | 20,000 | 5/5 | merged | 586 | - | 33 | - | 39 | - | 90 / 28 | 83 | - | 214 | 15 |
| 512 | mergemeasured | skew | 200,000 | 5/5 | merged | 6932 | - | 483 | - | 758 | - | 749 / 30 | 258 | - | 447 | 141 |
| 512 | mergemeasured | uniform | 1,000 | 5/5 | merged | 34 | - | 7 | - | 5 | - | 47 / 28 | 41 | - | 123 | 1.5 |
| 512 | mergemeasured | uniform | 20,000 | 5/5 | merged | 631 | - | 30 | - | 41 | - | 90 / 25 | 89 | - | 221 | 15 |
| 512 | mergemeasured | uniform | 200,000 | 5/5 | merged | 6908 | - | 479 | - | 631 | - | 765 / 48 | 263 | - | 436 | 145 |
| 512 | mergemeasured | widetext | 1,000 | 5/5 | merged | 34 | - | 6 | - | 5 | - | 44 / 27 | 42 | - | 127 | 1.5 |
| 512 | mergemeasured | widetext | 20,000 | 5/5 | merged | 607 | - | 32 | - | 52 | - | 91 / 28 | 84 | - | 216 | 16 |
| 512 | mergemeasured | widetext | 200,000 | 5/5 | merged | 7513 | - | 542 | - | 635 | - | 848 / 24 | 252 | - | 412 | 155 |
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

### What the results say

On the emulator:

- Every 1,000 and 20,000 chapter restore passes every gate at both classes, in all four shapes. A 20,000 chapter write takes at most 1,122 ms, and a save asked for during it waits at most 1,215 ms.
- The preview limits refuse every 200,000 chapter restore at both classes, as expected. At 112 MiB they admit about 104,000 records, and at 74.7 MiB about 66,600. A 20,000 chapter library is about 28,000 records. Nothing between 20,000 and 200,000 chapters was measured.
- Every merge is refused at both classes under the current accounting: for lack of room at 1,000 and 20,000 chapters, and by the preview limits at 200,000. Nothing was written in any refused run.
- The measured merge passes every gate at 1,000 and 20,000 chapters, with a Java peak of at most 23 MiB and a write of at most 1,123 ms. At 200,000 chapters every shape writes for 9.5–11.9 s. At 128 MiB its Java peak of up to 109 MiB also leaves less than the 20% headroom.
- Full-disk rollback left no rows and no receipt at 1,000 and 20,000 chapters, and the same file applied afterwards. Cold reopen took at most 133 ms, and the free-space gate held everywhere. The emulator's data volume had at least 2.3 GB free.

On the desktop:

- Every 1,000 and 20,000 chapter restore passes every gate at every class.
- Restores of 200,000 chapters fit in memory at every class, with a Java peak of at most 490 MiB, but every one fails the 2 s gates: the write takes 5.3–7.1 s and a save asked for during it waits 5.5–7.5 s. The first listing, relist, reopen and rescan stay under their gates.
- Under the current accounting, a merge is refused for lack of room at 512 MiB and admitted at 1,024 and 2,048 MiB. It passes every gate at 20,000 chapters, and fails the write gate at 200,000 (6.5–7.2 s).
- The measured merge passes every gate at 1,000 and 20,000 chapters at every class, and fails only the write gate at 200,000 (5.9–8.5 s).
- Reopen in a cold run, which leaves out the JVM's own start, takes 150–200 ms even for 1,000 chapters, and at most 997 ms at 200,000.

Both platforms agree on the shape of the cost. Memory is not what limits a large restore or merge here. The limit is the length of the single write transaction, and everything that waits behind it.

The raw results' `admissibleUnderCurrentAccounting` field names the selected budget mode, not admission. Future results call it `usesProductionAccounting` and report `admitted` separately from the observed outcome. The admission statements above follow outcomes. Java headroom qualifies a group only if every run actually had at least the requested heap; a group with any smaller heap is `n.a.`. The tables here retain the measured figures and have not been regenerated.

## Merge under the current accounting

Below a budget of about 508 MiB, `PreviewLimits.within(available).reservedBytes` equals the whole budget, and `RestoreController` holds that as the preview's lease. A merge's comparison then finds nothing left to reserve, so production refuses every merge with `NotEnoughMemory`. That covers both Android classes and the 512 MiB desktop class. The `mergeMeasured` scenario shows what a merge would cost if it were let through. These are the options, and none is chosen here:

1. **Split the budget between the preview and the merge.** `RestoreController` would lease the preview only part of `available` when the file is opened for a merge, and keep the rest for the comparison and the writer. This changes production accounting in `RestoreController` and needs its own tests. Every class keeps merging, with smaller preview limits for a merge than for a restore. The measured 20,000 chapter merge needed at most 23 MiB of Java heap in all, which bounds the share it needs at that size.
2. **Shrink the preview limits while a merge runs.** The merge's preview would be read with `PreviewLimits.within(available - allowance)`. With the 64 MiB allowance measured here, the 192 MiB class keeps about 40,000 records, enough for a 20,000 chapter library. The 128 MiB class has nothing left. With a 32 MiB allowance it keeps about 34,600 records, enough for a 20,000 chapter library with a small margin. This is the smallest change: one call site, plus tests.
3. **No merge on that class.** Merging stays unavailable wherever the accounting leaves no room: both Android classes and the 512 MiB desktop class. It is offered only on desktop classes of 1,024 MiB and more, within the profile below. Nothing in production changes.

## Proposed conservative profile

This profile proposes limits and does not set them. It admits only shapes that passed every gate together, at the sizes measured, and does not extrapolate between them. The chapter cap is the binding limit. The preview limits stay as they are.

| Platform and class | Restore | Merge |
| --- | --- | --- |
| Android emulator, 192 MiB | Up to 20,000 chapters | Unavailable under the current accounting; up to 20,000 chapters if option 1 or 2 is taken |
| Android emulator, 128 MiB | Up to 20,000 chapters | Unavailable under the current accounting; up to 20,000 chapters under option 1, or option 2 with an allowance of at most 32 MiB, once measured |
| Desktop, 512 MiB | Up to 20,000 chapters | Unavailable under the current accounting; up to 20,000 chapters if option 1 or 2 is taken |
| Desktop, 1,024 and 2,048 MiB | Up to 20,000 chapters | Up to 20,000 chapters |

Above 20,000 chapters, the 2 s write gate fails wherever the preview admits the file. Raising the cap needs either a shorter transaction or a decision to relax that gate. The gates say to investigate before relaxing one.

The emulator rows are emulator results. A phone needs its own row before any Android limit is set.

## Still needed from a physical device

- Real memory classes, including a low-memory phone below 192 MiB, measured without the unused-allocation stand-in.
- Native memory and PSS on real hardware, including SQLite's page cache, and a native budget so that the native headroom gate can be judged.
- Write, competing-wait and listing times on phone storage. The emulator writes through the host's SSD.
- A cold launch of a release-like build of the app, not only reopening the library in the test process.
- A full disk on the device's own file system. The harness fills the database by capping its page count, not by running out of space.
- The system picker and file grants on the restore path. The harness hands the backup over directly.
- An older Android version, a second preview, and a run under thermal throttling.
- Sizes between 20,000 and 200,000 chapters, if the cap is to rise.

## Reproducing

```sh
sh tools/capacity/run-emulator.sh
sh tools/capacity/run-desktop.sh
python3 -B tools/capacity/summarize.py shared/build/capacity/emulator/results.jsonl
python3 -B tools/capacity/summarize.py shared/build/capacity/desktop/results.jsonl
```

See [`tools/capacity/README.md`](../../tools/capacity/README.md) for the variables each script takes.
