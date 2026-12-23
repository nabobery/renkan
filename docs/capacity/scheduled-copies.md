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

The copy reserves its heap from the same budget as a backup preview and a restore. At 1 GiB the launcher leaves 736 MiB for backups, after 96 MiB of reader input, 128 MiB of tiles and 64 MiB for the rest of the app. A merge takes 64 MiB of that, and the preview budget holds the remaining full preview reservation of about 508 MiB. A 256 MiB copy fits, but a copy and an open preview can't hold that heap at the same time. A due copy that finds the heap taken reports that it is waiting and tries again a minute later. A copy that fails for another reason, including free space that can't be read, keeps its due time and waits an hour before the next try, so neither the timer nor a window coming to the front reserves the heap or reads the library again in the meantime. That wait is kept in memory, so starting Renkan again tries at once. The reader's decoding budgets are separate and already set aside.

An encrypted copy has the same limits. Its envelope adds 37 bytes, which the free-space check already includes. The recovery secret is kept in the system's secret store ([ADR 0024](../adr/0024-desktop-recovery-secrets.md)).

### Encrypted copies with the desktop limits on Windows

The trial ran again in its desktop mode on Windows 11 Home Single Language 10.0.26300 with an Intel Core i5-10300H, 8 GiB of memory, an NTFS disk and Temurin 21.0.13.1+2. That mode uses `DESKTOP_COPY_CAPACITY` instead of the trial's own limits. It saves the recovery secret with DPAPI in the trial's temporary folder, and each copy reads it back from there. Each run used a fresh 512 MiB JVM with a chapter open, and two other Gradle builds shared the machine. All nine runs wrote an encrypted copy, verified it, rolled back the first recovery, recovered and checked the chapter count and saved position.

The largest size was 24,000 chapters, because 25,000 makes 50,010 rows and the desktop refuses it as too large.

| Generated chapters | Rows | Copy MiB | Snapshot | Competing save | Scheduled write | Folder scan | Rollback | Recovery | Listing | Highest Java heap MiB |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1,000 | 2,010 | 0.20 | 728.6 | 53.3 | 2,860.7 | 88.0 | 308.8 | 68.5 | 710.7 | 48.2 |
| 10,000 | 20,010 | 2.03 | 51.6 | 53.3 | 740.7 | 72.2 | 270.3 | 374.6 | 278.5 | 133.8 |
| 24,000 | 48,010 | 4.90 | 226.6 | 144.2 | 2,571.4 | 272.3 | 1,224.4 | 781.0 | 789.9 | 176.0 |

Times are medians of three runs in milliseconds. The 1,000-chapter runs include a slow first start, and the machine was shared, so the times are only a rough guide. The heap stayed below the 256 MiB reservation in every run. At 24,000 chapters the recovered database held 11.7 MiB and the staging file and published copy together took 9.8 MiB of directory entries, within the 12 MiB free-space check. Resident memory wasn't sampled on Windows. To repeat it, pass `-Prenkan.capacity=desktop:1000,10000,24000` to the command below. On macOS and Linux that mode saves and removes a test entry in the keychain or Secret Service.

The row limit counts every page. The measured chapters came from a source and had no pages, so each took 2 rows. A local chapter of 20 pages takes 22: the chapter, its revision and one row for each page. The row limit alone would stop such a library at about 2,270 chapters, but the byte limit stops it first.

The byte count follows the [format](../backups/format-v1.md) and `payloadSize` in [RenkanFormat.kt](../../shared/src/commonMain/kotlin/app/renkan/backup/RenkanFormat.kt). A page row takes a 5-byte frame and a 207-byte payload plus its entry name. The payload holds two 36-character IDs, the ordinal, a 64-character content hash, the source ordinal, width, height, byte count and orientation, and an absent failure. With a 7-byte entry name such as `001.jpg`, a page takes 219 bytes. The chapter row takes about 92 bytes and the revision row 94, so a 20-page chapter takes about 4,570 bytes. 6 MiB then holds about 1,370 such chapters. Longer entry names, reading progress and history lower that number.

Both figures are calculated upper bounds, not measurements. Copies of a larger library are refused as too large until a library with many pages is measured.

Apart from the encrypted runs above, these limits stay unmeasured on Windows, Linux and other file systems. They also stay unmeasured for libraries with many pages, many editions, long text or many page revisions.

## Repeat the trial

From the repository root with the vendor JDK configured, run

```sh
./gradlew --offline --max-workers=2 --no-daemon :shared:jvmTest \
  --tests 'app.renkan.capacity.NativeCopyCapacityTest' \
  -Prenkan.capacity=native:1000,10000,25000 -Prenkan.capacityRuns=3
```

Each attempt writes a separate log under `shared/build/capacity/native`. Check the exit status and the `verified=true` marker in each new log. Times are recorded in nanoseconds and sizes in bytes. Ordinary test runs skip the measurements.

Before choosing limits, measure libraries with many editions, long text, many page revisions and a populated destination. Check different heap sizes and file systems and repeat on Android with its document providers. See [ADR 0022](../adr/0022-scheduled-backups-in-a-renkan-format.md).
