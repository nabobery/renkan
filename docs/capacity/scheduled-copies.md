# Scheduled copies on desktop

The desktop trial completed nine encrypted runs with a chapter open. At 25,000 generated chapters, the median save queued during a snapshot took 40 ms and the highest sampled Java heap use was 237 MiB. These figures cover one generated library shape on one machine. The desktop app takes its limits from them, as [Desktop limits in use](#desktop-limits-in-use) describes. Android and iOS leave scheduling and recovery disabled.

## What ran

Each trial used a fresh 512 MiB JVM on arm64 macOS 26.5.2 with Temurin 21.0.13.1+2. [NativeCopyCapacityTest](../../shared/src/jvmTest/kotlin/app/renkan/capacity/NativeCopyCapacityTest.kt) created one remote edition with the stated number of chapters and opened a separate three-page CBZ in the desktop reader. It waited for rendered tiles before sampling.

The first snapshot queued a reading-position save on the same library connection. After the save committed, the scheduled run took its own snapshot, wrote an encrypted file, verified it before and after publication and recorded success. A folder scan verified the published copy again. A trigger aborted the first recovery at receipt insertion. The trial checked that the target was still empty, retried, refreshed the listing and checked the chapter count and saved position. The reader stayed open throughout.

### Median times in milliseconds

Three fresh processes ran at each size. The competing save overlaps the first snapshot. The scheduled write includes its own snapshot and read-backs. Recovery and rollback include verification of the selected file.

| Generated chapters | Snapshot | Competing save | Scheduled write | Folder scan | Rollback | Recovery | Listing |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1,000 | 5.5 | 4.4 | 113.8 | 5.3 | 13.4 | 14.1 | 13.4 |
| 10,000 | 20.5 | 19.4 | 295.0 | 33.9 | 94.7 | 101.3 | 105.4 |
| 25,000 | 41.3 | 40.1 | 486.0 | 79.3 | 220.8 | 260.3 | 251.8 |

### Largest observations in MiB

| Generated chapters | Copy | Target database | SQLite journal | Destination entries | Java heap | Resident memory |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1,000 | 0.20 | 1.08 | 0.13 | 0.41 | 39.29 | 140.14 |
| 10,000 | 2.03 | 5.24 | 0.13 | 4.06 | 207.07 | 331.03 |
| 25,000 | 5.11 | 12.20 | 0.13 | 10.21 | 237.03 | 377.33 |

Copy and target database sizes were read after recovery. The other columns are sampled peaks and can miss short spikes. The destination column sums directory entries, counting a staging name and a published hard link separately. Memory includes the whole process. The trial reserves 256 MiB from the preview budget and checks for 128 MiB of free space at the recovery target. Those are inputs to the experiment.

## Desktop limits in use

The desktop app runs with a 1 GiB heap (`-Xmx1g` in [desktopApp/build.gradle.kts](../../desktopApp/build.gradle.kts)). `DESKTOP_COPY_CAPACITY` in [DesktopScheduledBackups.kt](../../shared/src/jvmMain/kotlin/app/renkan/backup/DesktopScheduledBackups.kt) admits nothing larger than the largest measured library. One more run of the trial at 25,000 chapters read 50,010 rows into a 5.11 MiB copy. The whole process's Java heap rose from 111 MiB with the chapter open to a peak of 232.5 MiB.

| Limit | Value | Basis |
| --- | ---: | --- |
| Rows in a snapshot | 50,000 | Just below the 50,010 rows measured at 25,000 chapters without pages. A larger library is refused as too large before anything is written. |
| Bytes in a copy | 6 MiB | The measured copy held 5.11 MiB. Text is limited to the same 6 MiB, which a copy can't exceed anyway. |
| Bytes in one record | 64 KiB | The trial's limit. |
| Heap reserved for a copy, a scan or a recovery | 256 MiB | The trial's reservation, about twice the 121 MiB rise measured. |
| Free space on the folder's disk before writing | 12 MiB | Twice the largest copy plus encryption overhead, for the staging file and the published copy. Checked before the snapshot and again while writing. |
| Free space on the library's disk before recovery | 128 MiB | The trial's check. The recovered database held 12.2 MiB. |
| Files checked in one folder scan | 100 | A schedule keeps 2 to 30 copies, which leaves room for copies of other schedules. A larger folder is refused rather than partly listed. |

The copy reserves its heap from the same budget as a backup preview and a restore. At 1 GiB the launcher leaves 736 MiB for backups, after 96 MiB of reader input, 128 MiB of tiles and 64 MiB for the rest of the app. A merge takes 64 MiB of that, and the preview budget holds the remaining full preview reservation of about 508 MiB. A 256 MiB copy fits, but a copy and an open preview can't hold that heap at the same time. A due copy that finds the heap taken reports that it is waiting and tries again a minute later. The reader's decoding budgets are separate and already set aside.

Copies are never encrypted on the desktop. Encryption there waits for a place on the device to keep the recovery secret.

The row limit counts every page. The measured chapters came from a source and had no pages, so each took 2 rows. A local chapter of 20 pages takes 22: the chapter, its revision and one row for each page. A library of such chapters reaches the limit at about 2,270 chapters, and its copies are refused as too large until a library with many pages is measured.

These limits stay unmeasured on Windows, Linux and other file systems. They also stay unmeasured for libraries with many pages, many editions, long text or many page revisions.

## Repeat the trial

From the repository root with the vendor JDK configured, run

```sh
./gradlew --offline --max-workers=2 --no-daemon :shared:jvmTest \
  --tests 'app.renkan.capacity.NativeCopyCapacityTest' \
  -Prenkan.capacity=native:1000,10000,25000 -Prenkan.capacityRuns=3
```

Each attempt writes a separate log under `shared/build/capacity/native`. Check the exit status and the `verified=true` marker in each new log. Times are recorded in nanoseconds and sizes in bytes. Ordinary test runs skip the measurements.

Before choosing limits, measure libraries with many editions, long text, many page revisions and a populated destination. Check different heap sizes and file systems and repeat on Android with its document providers. See [ADR 0022](../adr/0022-scheduled-backups-in-a-renkan-format.md).
