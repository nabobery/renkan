# Mihon and Komikku export on desktop

This records what a desktop export cost on generated libraries, and the limits the desktop app takes from it. At 20,000 chapters, the most heap any run used above its start was 121.9 MiB, with a scheduled copy running beside the export. The figures cover one Windows machine. Android offers no export, as [ADR 0023](../adr/0023-android-backup-export.md) describes, and has not been measured.

## What ran

| | |
| --- | --- |
| Machine | Windows 11 Home, Intel Core i5-10300H, 7.8 GiB of memory |
| Runtime | Temurin 21.0.13.1+2, a fresh JVM for each run with `-Xmx1g`, the desktop app's heap |
| Code | Commit `39024f1` of the export change |
| When | 23 December 2026, 22:47–22:59 local time |
| Runs | Two for each size and shape, 32 in all |

[ExportCapacityTest](../../shared/src/jvmTest/kotlin/app/renkan/capacity/ExportCapacityTest.kt) generated a Komikku backup in one of the four [capacity shapes](restore-and-merge.md) and imported it as a collection, then gave its titles and chapters path-only keys. It opened a separate three-page CBZ in the desktop reader and waited for drawn tiles. The heap budget for backups was the launcher's: the 1 GiB heap less 96 MiB of reader input, 128 MiB of tiles and 64 MiB for the rest of the app, which leaves 736 MiB. Merging takes 64 MiB of that, and the preview budget takes the rest up to the preview limits' ceiling of 508.1 MiB. The export and the scheduled copy reserve from that preview budget.

The trial changed two limits so that it measured the export rather than its refusals. It let the export read any number of chapters, so that 40,000 could be measured, and kept every other export limit. It widened the scheduled copy's limits of that commit, 50,000 rows and 6 MiB, which refused the larger of these libraries, to 1,000,000 rows and 64 MiB, and kept the copy's 256 MiB reservation. Every chapter is at least one row of a copy, so a library near the export's limit could reach the copy limits of that commit. The app's copy limits have since been raised to 1,000,000 rows and 256 MiB, so a copy of these sizes now fits them.

Each run started a scheduled copy of the whole library and, at the same moment, reviewed a Komikku export of the collection with paths, notes and saved searches. After the copy ended, it saved the export through `DesktopBackupExports`: a second read and preparation, a digest comparison, a staged gzip file, its verification decode and the move into place. That code staged the file in the destination's folder. A save now stages it in the app's data and copies it into the folder before the move, which adds one write of the file, at most 312,413 bytes here, and holds no more heap. Every copy finished as saved. The run then decoded the saved file and checked its chapter count. It also timed one more read of the collection's snapshot on its own, which is how long a save made in the meantime would wait.

The heap column sums the peak of each heap pool after resetting them with the chapter open, less the heap in use then. It includes garbage and the copy's own use, and the pool peaks may come at different times. Other builds were running on the machine at the time, which explains the slowest review and save times. The read column was less affected.

## Results

Times are medians of the two runs in milliseconds. The heap column is the larger of the two.

| Chapters | Shape | Read | Review | Save | File bytes | Heap peak (MiB) |
| ---: | --- | ---: | ---: | ---: | ---: | ---: |
| 1,000 | Uniform | 10 | 4,133 | 2,890 | 7,161 | 14.8 |
| 1,000 | Skew | 12 | 1,287 | 641 | 9,156 | 15.1 |
| 1,000 | Largest title | 9 | 83 | 47 | 6,629 | 14.7 |
| 1,000 | Wide text | 10 | 98 | 67 | 5,237 | 13.9 |
| 10,000 | Uniform | 73 | 289 | 220 | 67,256 | 69.2 |
| 10,000 | Skew | 79 | 535 | 1,031 | 82,349 | 75.2 |
| 10,000 | Largest title | 55 | 243 | 183 | 63,856 | 45.8 |
| 10,000 | Wide text | 74 | 336 | 236 | 44,487 | 80.3 |
| 20,000 | Uniform | 152 | 4,435 | 2,292 | 133,236 | 107.9 |
| 20,000 | Skew | 134 | 3,174 | 3,128 | 160,970 | 98.4 |
| 20,000 | Largest title | 120 | 2,580 | 3,103 | 125,624 | 102.3 |
| 20,000 | Wide text | 154 | 3,930 | 2,879 | 87,433 | 121.9 |
| 40,000 | Uniform | 382 | 792 | 1,789 | 264,642 | 185.0 |
| 40,000 | Skew | 681 | 4,129 | 3,977 | 312,413 | 203.4 |
| 40,000 | Largest title | 295 | 1,288 | 982 | 249,208 | 171.6 |
| 40,000 | Wide text | 409 | 929 | 1,637 | 173,070 | 172.5 |

An earlier run of the same matrix on the code before its destination check gave the same file sizes, heap peaks up to 109 MiB at 20,000 chapters and up to 224 MiB at 40,000.

## Desktop limits in use

`DESKTOP_EXPORT_CAPACITY` in [DesktopBackupExports.kt](../../shared/src/jvmMain/kotlin/app/renkan/backup/DesktopBackupExports.kt) sets these.

| Limit | Value | Basis |
| --- | ---: | --- |
| Chapters in one export | 20,000 | The largest size at which every shape stayed within the heap reserved. At 40,000 chapters the peaks reached 203.4 MiB. A larger library is refused before anything is written. The count includes chapters the file would leave out. |
| Heap reserved while reading or saving | 128 MiB | Above the 121.9 MiB peak at 20,000 chapters, which already included the scheduled copy's use. The copy reserves its own 256 MiB, so the two reserve 384 MiB of the 508.1 MiB budget, about three times what they used together. |
| Snapshot read | 1,000,000 rows, 64 MiB of text, 16 MiB for one title and 32 MiB kept | Every measured library, including 40,000 chapters, read within them. They stop a library with long text before the chapter limit would. |
| Snapshot queries and search | 200,000 queries, 500,000 pattern nodes and 50,000,000 scan steps | Every measured library read within them. |
| File | The default backup limits: 64 MiB compressed, 128 MiB inflated, 500,000 records, 50,000 titles, 32 MiB for one title, 256 KiB for one text and four levels of nesting | The largest measured file held 312,413 bytes. |

Nothing is reserved between a review and the save. A restore preview reserves the whole preview budget, so an export waiting on one is refused as lacking memory until the preview ends.

These limits stay unmeasured on macOS, Linux and other heap sizes. They also stay unmeasured for libraries from sources, for long notes and many saved searches, and for files the recipients must read whole. ADR 0023 keeps the recipients' own ceilings open.

## Repeat the trial

From the repository root with the vendor JDK configured, run

```sh
./gradlew --offline --max-workers=2 :shared:jvmTest \
  --tests 'app.renkan.capacity.ExportCapacityTest' \
  -Prenkan.capacity=export:1000,10000,20000,40000 -Prenkan.capacityRuns=2
```

Each run writes a log under `shared/build/capacity/export`. Check the `verified=true` marker in each. Times are in nanoseconds and sizes in bytes. Ordinary test runs skip the measurement.
