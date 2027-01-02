# Mihon and Komikku export on desktop

This records what a desktop export cost on generated libraries, and the limits the desktop app takes from it. At 20,000 chapters, the most heap any run used above its start was 121.9 MiB, with a scheduled copy running beside the export. The figures cover one Windows machine. Android offers no export, as [ADR 0023](../adr/0023-android-backup-export.md) describes, and has not been measured. What Komikku and TachiyomiSY can restore remains unmeasured. [What the recipients read](#what-the-recipients-read) gives the files a trial would restore, how those apps read them, and what is still missing.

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

These limits stay unmeasured on macOS, Linux and other heap sizes. They also stay unmeasured for libraries from sources, for long notes and many saved searches, and for files the recipients must read whole. ADR 0023 keeps the recipients' own ceilings open, and [What the recipients read](#what-the-recipients-read) describes how to measure them.

## What the recipients read

No Komikku or TachiyomiSY restore has been measured. On 1 January 2027 the measuring machine had neither app's APK and no virtual device with its data intact, so nothing was installed or restored. This section records the files a trial would restore, what the recipients' source says about reading them, and the steps that remain.

### How Komikku and TachiyomiSY read a backup

Both apps read the whole inflated file into one byte array and decode it into one `Backup` object with every title, chapter, category and saved search. Neither sets a limit on file size or record count. Picking a file decodes it once to validate it, and the restore decodes it again and keeps the whole `Backup` until the restore ends. Both manifests set `android:largeHeap="true"`, so the heap limit that applies is the device's `dalvik.vm.heapsize`, not its growth limit.

| App | Release and commit | Reading | Restore |
| --- | --- | --- | --- |
| Komikku | v1.14.2, [`8a67013`](https://github.com/komikku-app/komikku/tree/8a67013a8a2100647a35437b100e9b0b6dd21bac) | [`BackupDecoder.decode`](https://github.com/komikku-app/komikku/blob/8a67013a8a2100647a35437b100e9b0b6dd21bac/app/src/main/java/eu/kanade/tachiyomi/data/backup/BackupDecoder.kt) calls `readByteArray()` on the gzip stream, then `decodeFromByteArray`. [`BackupFileValidator`](https://github.com/komikku-app/komikku/blob/8a67013a8a2100647a35437b100e9b0b6dd21bac/app/src/main/java/eu/kanade/tachiyomi/data/backup/BackupFileValidator.kt) decodes the file when it is picked. | [`BackupRestorer`](https://github.com/komikku-app/komikku/blob/8a67013a8a2100647a35437b100e9b0b6dd21bac/app/src/main/java/eu/kanade/tachiyomi/data/backup/restore/BackupRestorer.kt) decodes it again and restores one title at a time. |
| TachiyomiSY | 1.13.2, [`96f96c6`](https://github.com/jobobby04/TachiyomiSY/tree/96f96c644475dfc16643e5fa882f19af2a21e1d4) | [`BackupDecoder.decode`](https://github.com/jobobby04/TachiyomiSY/blob/96f96c644475dfc16643e5fa882f19af2a21e1d4/app/src/main/java/eu/kanade/tachiyomi/data/backup/BackupDecoder.kt) works the same way, and so does [`BackupFileValidator`](https://github.com/jobobby04/TachiyomiSY/blob/96f96c644475dfc16643e5fa882f19af2a21e1d4/app/src/main/java/eu/kanade/tachiyomi/data/backup/BackupFileValidator.kt). | [`BackupRestorer`](https://github.com/jobobby04/TachiyomiSY/blob/96f96c644475dfc16643e5fa882f19af2a21e1d4/app/src/main/java/eu/kanade/tachiyomi/data/backup/restore/BackupRestorer.kt) decodes it again and restores titles in groups of 100. |

On the same date, TachiyomiSY's `master` branch decoded titles one at a time through a `BackupReader`, but no release had that yet, and Komikku had released v1.14.3. A ceiling measured on these two releases applies only to them.

A recipient's peak is at least the inflated bytes plus the decoded objects for every record. Only the inflated bytes and record counts below are measured. How much heap the decoded objects take on a device is not.

### Files a trial restores

`AndroidExportCapacityTest` builds each file with the export's own projection, encoder, gzip staging and verification decode, and keeps every title's and chapter's path-only key. As in the [ADR 0023 run](../adr/0023-android-backup-export.md), every hundredth chapter key is withheld, so a file holds 99 percent of the library's chapters. A Komikku file holds the generated library's ten saved searches, except in the largest-title shape, which has none. A Mihon file never holds saved searches, so it is 342 inflated bytes smaller where the Komikku file has them, and otherwise has the same counts.

| | |
| --- | --- |
| Machine | macOS 26.5.2 on an Apple M4 with 16 GiB of memory |
| Runtime | Temurin 21.0.13.1+2, Gradle's test JVM with its default heap |
| Code | Commit `5b909fa` with the test change that writes these files |
| When | 1 January 2027 |

| Library chapters | Shape | Titles | Chapters in file | Categories | Komikku gzip bytes | Komikku inflated bytes | Mihon inflated bytes |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 1,000 | Uniform | 10 | 990 | 17 | 7,078 | 60,116 | 59,774 |
| 1,000 | Skew | 11 | 990 | 18 | 9,068 | 61,845 | 61,503 |
| 1,000 | Largest title | 1 | 990 | 0 | 6,529 | 52,267 | 52,267 |
| 1,000 | Wide text | 10 | 990 | 17 | 5,173 | 93,343 | 93,001 |
| 10,000 | Uniform | 100 | 9,900 | 20 | 66,442 | 616,583 | 616,241 |
| 10,000 | Skew | 101 | 9,900 | 20 | 81,327 | 633,388 | 633,046 |
| 10,000 | Largest title | 1 | 9,900 | 0 | 62,720 | 542,317 | 542,317 |
| 10,000 | Wide text | 100 | 9,900 | 20 | 43,885 | 940,024 | 939,682 |
| 20,000 | Uniform | 200 | 19,800 | 20 | 131,567 | 1,258,233 | 1,257,891 |
| 20,000 | Skew | 201 | 19,800 | 20 | 159,036 | 1,276,197 | 1,275,855 |
| 20,000 | Largest title | 1 | 19,800 | 0 | 123,293 | 1,110,033 | 1,110,033 |
| 20,000 | Wide text | 200 | 19,800 | 20 | 86,262 | 1,894,324 | 1,893,982 |

The largest title holds no categories or saved searches because that shape assigns none. The desktop's 20,000-chapter limit therefore produces at most 1.81 MiB of inflated Protobuf in these shapes. Long notes, descriptions and many saved searches can make a file larger at the same chapter count, and these shapes do not cover them.

### What a recipient trial needs

* **APKs.** The official arm64 release assets: `Komikku-arm64-v8a-v1.14.2.apk` (35,366,678 bytes, SHA-256 `be6bfc5d79362da5014ff24e3379b21d319c384aa011289abae43aab43446849`) and `TachiyomiSY-arm64-v8a-v1.13.2.apk.apk` (34,015,457 bytes, SHA-256 `5e6fc7261c71559c2def99973575a77e319961ee3d71e13432bd19155bef6d35`), as the projects' GitHub releases list them. Check each digest before installing, and record the signer from `apksigner verify --print-certs`.
* **Device.** A disposable Android 16 arm64 emulator, offline, with its default heap. Record `dalvik.vm.heapsize` and `dalvik.vm.heapgrowthlimit`.
* **Fixtures.** The files above, from the command under [Repeat the trial](#repeat-the-trial).

For each app (`app.komikku`, `eu.kanade.tachiyomi.sy`) and each file:

1. Clear the app's data with `adb shell pm clear`, push the file to the device's Download folder, and start the app once offline. Clear every log buffer with `adb logcat -b all -c`, then record the app's PID with `adb shell pidof <package>`.
2. Keep `adb logcat -b main,system,events,crash -v threadtime,uid` running into a file for the whole restore. The low-memory killer writes its readable kill reason to the main buffer. The restore job runs in the app's process, so this one PID covers it.
3. Restore the file from the app's backup settings with the library and categories selected, plus saved searches where the app offers them.
4. Record whether validation accepted the file, the time from starting the restore to the restore-complete notice, and the restore's outcome. Sample the app's Java heap once a second with `adb shell dumpsys meminfo <package>`. If the PID changes or disappears, find the `am_proc_died` line for that package and the old PID in the events buffer, which confirms the death. Count it as a memory failure only when the logs also show one of these for that package and PID: an `OutOfMemoryError` in the crash buffer, an `am_kill` line in the events buffer that gives low memory as the reason, or a low-memory killer line in the main buffer naming that process and PID. Record any other error, such as a failed validation, an exception other than `OutOfMemoryError`, or an error notice, as a restore error with its message.
5. Create a backup in the app with library, chapters, categories and saved searches selected. Decode it with `CompressedBackup` and compare its title, chapter, category and saved search counts with the input's counts in the table above. A Komikku file holds ten saved searches, or none in the largest-title shape, and a Mihon file holds none.
6. Restore the same file a second time, then create a second backup with the same choices. Its saved search count must equal both the input's count and the first backup's. Where the input holds no saved searches, this step checks nothing about them.

Rerun each size that failed once from step 1, on fresh app data, and record both attempts as separate rows. The replay in step 6 does not count as a second attempt.

Record one row per app, target, shape, size and attempt: the outcome, the time, the highest heap sample, and the failure's kind and message. Then give each app, target and shape the largest size that restored and matched its input, and the smallest size that failed twice, with whether that failure was a memory failure or another restore error. A size that fails once and then passes its rerun counts as neither and stays in the rows, and when no failure repeats, the upper bound stays unknown. When both sizes are known, the recipient's limit lies between them. When every size passes, the largest is only a lower bound. Put the rows, the APK digests and the device properties in a new table in this document.

## Repeat the trial

From the repository root with the vendor JDK configured, run

```sh
./gradlew --offline --max-workers=2 :shared:jvmTest \
  --tests 'app.renkan.capacity.ExportCapacityTest' \
  -Prenkan.capacity=export:1000,10000,20000,40000 -Prenkan.capacityRuns=2
```

Each run writes a log under `shared/build/capacity/export`. Check the `verified=true` marker in each. Times are in nanoseconds and sizes in bytes. Ordinary test runs skip the measurement.

To write the recipient files, run

```sh
RENKAN_EXPORT_CHAPTERS=1000,10000,20000 RENKAN_EXPORT_SAMPLES=1 ./gradlew --offline --max-workers=2 \
  :shared:jvmTest --tests 'app.renkan.backup.AndroidExportCapacityTest' \
  --tests 'app.renkan.backup.AndroidExportSampleTest'
```

It leaves `<Target>-<Shape>-<chapters>.tachibk` files in a new `shared/build/export/capacity-*` folder and prints one `Recipient` line per file, with its counts, gzip bytes and inflated bytes. With `RENKAN_EXPORT_SAMPLES=1`, the second filter also keeps the small `AndroidExportSampleTest` files.
