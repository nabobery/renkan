# Scheduled copies on desktop

A desktop copy no longer holds the library in memory. A page-heavy library of 1,015,080 rows, about twenty times the old 50,000-row limit, copied, verified and recovered on a 1 GiB heap with a chapter open. The live Java heap after each phase stayed within 0.2 MB of where it started. The desktop app takes its limits from these runs, as [Desktop limits in use](#desktop-limits-in-use) describes. Android and iOS leave scheduling and recovery disabled and still hold a copy in memory.

The original Windows figures cover one generated library shape on one machine. The [encrypted desktop trial](#encrypted-desktop-trial) below covers a different shape on macOS.

## What ran

Each trial ran in a fresh JVM with `-Xmx1g` on Windows 11 (build 26300, NTFS on a local SSD) with Temurin 21.0.13.1+2. The machine was building other projects at the same time, so times are slower and noisier than on an idle machine. One process ran at each size.

[NativeCopyCapacityTest](../../shared/src/jvmTest/kotlin/app/renkan/capacity/NativeCopyCapacityTest.kt) generated a library with [PageHeavyLibrary](../../shared/src/jvmTest/kotlin/app/renkan/library/storage/PageHeavyLibrary.kt). Each chapter had two page revisions of 20 pages, reading progress, a completion, history and a bookmark, with 50 chapters to a series. Series titles and edition names held 200 characters of text after a short label, 208 to 211 characters in all, and page entry names about 31, such as `Volume 01/Chapter 00123/004.jpg`. A separate three-page CBZ stayed open in the desktop reader, and the trial waited for rendered tiles before it measured anything. The copy folder already held two earlier copies of the same schedule, which kept two.

In order, the trial then

1. read every row once without staging it;
2. took a staged snapshot while a reading-position save waited on the same connection;
3. ran the schedule, which takes its own snapshot, writes the copy, verifies it before and after publication and prunes to two copies;
4. scanned the folder, which verified every copy again;
5. aborted a recovery at receipt insertion with a trigger and checked that the target stayed empty;
6. recovered into the empty target, refreshed the listing and checked the counts and saved position.

After each phase it ran a full collection and recorded the live heap. It also checked that no private file was left in the staging directory.

### Times in seconds

The competing save overlaps the snapshot, so it waits about as long as the snapshot takes. The scheduled write includes its own snapshot and both read-backs. Recovery and rollback include writing and checking the private copy.

| Library | Rows | Snapshot | Competing save | Scheduled write | Folder scan | Rollback | Recovery | Listing |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 10,000 chapters × 20 pages × 2 revisions | 461,400 | 4.1 | 4.1 | 11.2 | 4.3 | 13.1 | 12.0 | 3.9 |
| 22,000 chapters × 20 pages × 2 revisions | 1,015,080 | 6.1 | 6.1 | 21.7 | 7.4 | 17.9 | 22.0 | 9.4 |
| 44,000 chapters × 20 pages × 2 revisions | 2,030,160 | 12.7 | 12.7 | 50.5 | 15.1 | 42.0 | 43.7 | 18.4 |

A separate run at 1,015,080 rows timed the single read alone, the read with checking, the read with checking and encoding, and a staged snapshot. Two rounds took 6.3 and 3.5 s to read, 7.0 and 5.4 s with checking, 6.1 and 8.0 s with encoding and 6.4 and 8.6 s staged. Reading the rows from SQLite takes most of the time, so checking the staged file after the read would shorten the wait little.

### Sizes in MB

| Rows | Copy | Folder after pruning | Recovered database | Live heap after phases | Highest sampled heap |
| ---: | ---: | ---: | ---: | --- | ---: |
| 461,400 | 104.5 | 208.9 | 160.3 | 9.26 to 9.38 | 274 |
| 1,015,080 | 230.1 | 460.2 | 352.2 | 13.05 to 13.17 | 446 |
| 2,030,160 | 460.4 | 920.8 | 704.2 | 19.77 to 19.93 | 783 |

Copy and database sizes were read after recovery. The live heap is the whole process's Java heap after a full collection, from the start with the chapter open to the end of recovery. It grows with the library through the app's own state, such as the library listing, not with the copy. The highest sampled heap includes garbage that the collector had not yet reclaimed. It was highest during the scheduled write. To bound what a copy needs, [LargeCopyHeapTest](../../shared/src/jvmTest/kotlin/app/renkan/backup/LargeCopyHeapTest.kt)'s child process also ran the 1,015,080-row library alone in a 256 MiB JVM. It copied, read back, recovered and counted every row in 70 s.

## What a copy holds in memory

The snapshot streams each row out of the single read. It encodes the row, checks it and appends it to a private file in `staging` under the app's data. Read-back, folder scans and pruning stream the file and keep no rows. Recovery copies the chosen file to a private file while it reads and checks it. Then, in one transaction, it inserts each row as it reads the private file, and compares a digest of the rows read back with a digest of the rows inserted.

Two things still grow with the library.

- Checking keeps each row's identity and the position of the row it names, as two numbers for a lowercase UUID, until the copy ends. Category and saved-search names are kept only as 128-bit fingerprints. That takes up to about a hundred bytes for each page, bounded by the row limit. A library at the limit fits within the copy's heap reservation.
- The single read lasts as long as reading, checking and staging every row, and saves wait that long. A library at the row limit holds saves for about 6 s on this machine.

A version 2 encrypted copy adds fixed-size buffers for one chunk at a time. Reading a legacy version 1 file still needs the entire ciphertext and plaintext, so its separate 64 MiB limit remains.

## Desktop limits in use

The desktop app runs with a 1 GiB heap (`-Xmx1g` in [desktopApp/build.gradle.kts](../../desktopApp/build.gradle.kts)). `DESKTOP_COPY_CAPACITY` in [DesktopScheduledBackups.kt](../../shared/src/jvmMain/kotlin/app/renkan/backup/DesktopScheduledBackups.kt) holds these limits. [DesktopCopyLimitsTest](../../shared/src/jvmTest/kotlin/app/renkan/backup/DesktopCopyLimitsTest.kt) refuses a library one row beyond the row limit and checks that nothing reached the folder or stayed in staging. It also checks that the encoder admits a copy of exactly the byte limit and refuses one a byte longer.

| Limit | Value | Basis |
| --- | ---: | --- |
| Rows in a snapshot | 1,000,000 | Just below the 1,015,080 rows measured. Twice as many rows also copied and recovered, so the limit keeps the wait for saves near 6 s rather than the heap. |
| Bytes in a copy | 256 MiB | The 1,015,080-row copy held 230.1 MB (219 MiB), and a 460.4 MB copy also verified. Text is limited to the same 256 MiB. |
| Bytes in a new encrypted copy | 256 MiB before encryption | [Version 2](../adr/0053-streaming-encrypted-copies.md) adds a 49-byte header and a 16-byte tag for each 64 KiB or part of one. At the limit a file takes 268,501,041 bytes. |
| Bytes in one record | 64 KiB | Unchanged. The trial's longest text was 211 characters. |
| Heap reserved for a copy, a scan or a recovery | 256 MiB | Unchanged. A copy at the row limit leaves the live heap where it was, and the copy, read-back and recovery completed in a 256 MiB JVM. |
| Free space on the folder's disk before writing | Twice the complete encrypted file size | Sized from the staged snapshot, for the staging name and the published copy, and checked once after the snapshot, before writing. Before the snapshot, the folder and the app's data must each have some free space. |
| Free space in the app's data before recovery | The chosen file's size | For the private copy. |
| Free space on the library's disk before recovery | 512 MiB | The Windows trial recovered 1,015,080 rows into 336 MiB. The encrypted macOS trial recovered 996,631 rows into 452 MiB. |
| Files checked in one folder scan | 100 | Unchanged. A schedule keeps 2 to 30 copies, which leaves room for copies of other schedules. |

The row limit counts every page. A local chapter of 20 pages with one revision takes 22 rows: the chapter, its revision and one row for each page. Reading progress, a completion, history and a bookmark add up to four more. One million rows then hold about 35,000 to 38,000 such chapters, depending on how many share a series, or about 21,000 with two revisions of every chapter. The byte count follows the [format](../backups/format-v1.md) and `payloadSize` in [RenkanFormat.kt](../../shared/src/commonMain/kotlin/app/renkan/backup/RenkanFormat.kt). With a 7-byte entry name such as `001.jpg`, a page takes 219 bytes, the chapter row about 92 and the revision row 94, so a 20-page chapter takes about 4,570 bytes and 256 MiB holds about 58,000 of them. The row limit is reached first unless text is long.

The snapshot also needs room in the app's data for the staged file, which is as large as the copy. A disk that fills while staging ends the run before anything reaches the folder, and the staged file is deleted.

## Encrypted desktop trial

On arm64 macOS 26.5.2 with Temurin 21.0.13.1+2, the staged snapshot held 996,631 rows. The newest copy held 263,048,047 portable bytes (250.86 MiB). Its 49-byte header and 4,014 tags brought the file to 263,112,320 bytes. The recovered database occupied 473,784,320 bytes.

With `-Xmx256m`, the entire JVM fit inside the desktop copy reservation. These sampled peaks include the reader, the open library and garbage awaiting collection. The process also used native memory. Its highest sampled resident size was 336.1 MiB.

| Phase | Seconds | Peak Java heap (MiB) |
| --- | ---: | ---: |
| Staged snapshot | 11.2 | 187.1 |
| Scheduled write, both read-backs and pruning | 21.2 | 240.4 |
| Scan of the two remaining files | 2.4 | 203.2 |
| Forced rollback | 9.8 | 220.2 |
| Recovery | 40.6 | 210.5 |

The competing save waited 11.1 seconds. After collection, live heap was 12.8 MiB at the start, 112.0 MiB after the snapshot, 12.9 MiB after writing, 13.0 MiB after scanning and 13.1 MiB after recovery. The trial verified an empty target after rollback, checked the recovered chapter count and reading position, and found no outstanding reservation or private staging file.

The same shape also passed with the desktop's `-Xmx1g` and its shared preview budget. Writing and checking took 14.9 seconds, the scan 2.5 seconds and recovery 17.9 seconds. Sampled whole-JVM heap peaked at 365.0 MiB during the write, 209.3 MiB during the scan and 217.5 MiB during recovery. Live heap after collection was 13.1 MiB initially and 13.3 MiB after recovery. The reservation controls admission. It does not force garbage collection at 256 MiB. The smaller JVM demonstrates that the operation fits when the collector has less room.

Run the same encrypted library twice, once with the entire JVM capped at the copy reservation and once with the desktop app's heap and shared preview budget. The smaller process uses a dedicated 256 MiB budget because the app's normal reservations for other work alone exceed that heap. Both runs keep a chapter open, use the real desktop copy limits and use a generated secret held only in memory. They exercise no system secret store.

```sh
for heap in 256m 1g; do
  tools/gradle.sh :shared:jvmTest --tests app.renkan.capacity.NativeCopyCapacityTest \
    -Prenkan.capacity=native:21600x20x2 -Prenkan.capacityEncrypted=true \
    -Prenkan.capacityHeaps="$heap" -Prenkan.capacityRuns=1
done
```

Encrypted trials prefix each page name with `Collected Editions/English/High Resolution/` to approach the byte limit without exceeding the row limit. The child checks the file length against the header and expected number of tags. It logs measurements under `shared/build/capacity/native`.

## Shared heap

The copy reserves its heap from the same budget as a backup preview and a restore. At 1 GiB the launcher leaves 736 MiB for backups, after 96 MiB of reader input, 128 MiB of tiles and 64 MiB for the rest of the app. A merge takes 64 MiB of that, and the preview budget holds the remaining full preview reservation of about 508 MiB. A 256 MiB copy fits, but a copy and an open preview can't hold that heap at the same time. A due copy that finds the heap taken reports that it is waiting and tries again a minute later. A copy that fails for another reason, including free space that can't be read, keeps its due time and waits an hour before the next try. That wait is kept in memory, so starting Renkan again tries at once.

## Earlier measurements

Before copies were staged, a trial on arm64 macOS 26.5.2 measured libraries of remote chapters without pages. At 25,000 chapters it read 50,010 rows into a 5.11 MiB copy, and the process's Java heap rose 121 MiB. The desktop limits were then 50,000 rows and 6 MiB. Those runs held every row in memory and no longer describe the desktop.

Also before copies were staged, the trial ran with encrypted copies and those 50,000-row limits on Windows 11 with an Intel Core i5-10300H and 8 GiB of memory, saving the secret with DPAPI. Up to 24,000 chapters, every run wrote, verified and recovered an encrypted copy, and the Java heap stayed below 180 MiB. Those runs held every row in memory.

## Repeat the trial

From the repository root with the vendor JDK configured, run

```sh
./gradlew --offline --max-workers=2 --no-daemon :shared:jvmTest \
  --tests 'app.renkan.capacity.NativeCopyCapacityTest' \
  -Prenkan.capacity=native:10000x20x2,22000x20x2,44000x20x2 \
  -Prenkan.capacityHeaps=1g -Prenkan.capacityRuns=1
```

Each shape is chapters × pages × revisions. Each attempt writes a separate log under `shared/build/capacity/native`. Check the exit status and the `verified=true` marker in each new log. Times are recorded in nanoseconds and sizes in bytes. Ordinary test runs skip the measurements.

Linux, network and removable folders, libraries with many editions or long notes, and Android with its document providers still need measurements. See [ADR 0022](../adr/0022-scheduled-backups-in-a-renkan-format.md) and [ADR 0026](../adr/0026-staging-large-scheduled-copies.md).
