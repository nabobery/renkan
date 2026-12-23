# Aidoku export on desktop

An Aidoku export of 2,000 generated titles with 198,000 chapters wrote 34.75 MB of JSON. The Java heap pools rose by at most 320.7 MiB. The desktop app takes its limits from these runs, as [Desktop limits in use](#desktop-limits-in-use) describes. [ADR 0024](../adr/0024-aidoku-backup-export.md) records the export's design.

## What ran

[AidokuExportCapacityTest](../../shared/src/jvmTest/kotlin/app/renkan/backup/AidokuExportCapacityTest.kt) writes each of the four [capacity shapes](restore-and-merge.md#scenarios) as a Komikku backup, restores it into a fresh library and gives every title and chapter a path key. Every hundredth chapter gets a key that path agreement withholds. The test reads the collection once and selects Aidoku records. Then it stages the file and decodes it again with `AidokuBackupEncoder`. It then finds the smallest value of each read limit that still reads the library, and checks whether the desktop's limits admit it.

The runs took place on 23 and 24 December 2026, on Windows 11 Home 10.0.26300 with an Intel Core i5-10300H and 7.8 GiB of memory, using Temurin 21.0.13.1+2. The test JVM ran with `-Xmx1g`, the desktop app's heap. Another Gradle build sometimes ran on the same machine, so the times are rough. Each size ran more than once. The table gives the second run at 20,000 chapters and the range of the runs at 200,000. The first library in each JVM includes JIT warm-up.

The heap figure is the sum of the peaks of each heap pool after resetting their counters, minus the usage before the read. It includes garbage, and the peaks may fall at different times. It covers the read, the selection, staging and verification together.

## Results

| Shape | Chapters asked | Titles written | Chapters written | Records | JSON bytes | Read (ms) | Select (ms) | Stage and verify (ms) | Heap peak delta (MiB) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Uniform | 20,000 | 200 | 19,800 | 27,220 | 3,402,725 | 941 | 891 | 2,264 | 49.9 |
| Skew | 20,000 | 201 | 19,800 | 27,282 | 3,406,223 | 183 | 45 | 333 | 55.3 |
| Largest title | 20,000 | 1 | 19,800 | 19,802 | 2,620,360 | 97 | 28 | 152 | 46.7 |
| Wide text | 20,000 | 200 | 19,800 | 27,220 | 3,615,015 | 122 | 51 | 356 | 54.6 |
| Uniform | 200,000 | 2,000 | 198,000 | 272,020 | 34,752,305 | 4,259–5,438 | 1,746–6,635 | 4,816–8,213 | 255.4–320.7 |
| Skew | 200,000 | 2,000 | 99,000 | 140,643 | 17,433,211 | 3,666–3,791 | 166–295 | 1,040–1,337 | 196.3–214.7 |
| Wide text | 200,000 | 2,000 | 198,000 | 272,020 | 36,678,195 | 3,827 | 291 | 3,313 | 314.2 |

At 200,000 chapters the skewed library's largest title has 100,000 chapters, and the largest-title library has one title with all of them. Aidoku numbers chapters in 16 bits, so both titles stay out. The largest-title library then had nothing to write.

### Smallest read limits

| Shape | Chapters | Queries | Rows | Text bytes | Title bytes | Kept bytes |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Uniform | 20,000 | 3,009 | 223,652 | 1,576,710 | 7,974 | 7,349,788 |
| Skew | 20,000 | 3,024 | 223,670 | 1,579,284 | 768,561 | 7,355,928 |
| Largest title | 20,000 | 24 | 220,010 | 1,558,974 | 1,558,917 | 7,119,372 |
| Wide text | 20,000 | 3,009 | 223,652 | 2,217,751 | 11,086 | 7,265,150 |
| Uniform | 200,000 | 30,009 | 2,236,052 | 16,156,150 | 8,178 | 74,203,548 |
| Skew | 200,000 | 30,024 | 2,236,070 | 16,144,435 | 7,883,061 | 74,181,110 |
| Wide text | 200,000 | 30,009 | 2,236,052 | 22,369,351 | 11,190 | 72,962,750 |

## Desktop limits in use

`DESKTOP_AIDOKU_CAPACITY` in [DesktopBackupExports.kt](../../shared/src/jvmMain/kotlin/app/renkan/backup/DesktopBackupExports.kt) admits nothing larger than the measured Uniform and Skew libraries of 200,000 chapters, and refuses a library with more than 200,000 chapters before selecting anything. The desktop check admitted both and refused the wide-text library of that size at its text limit.

| Limit | Value | Basis |
| --- | ---: | --- |
| Queries | 30,100 | Just above the 30,024 measured. |
| Rows | 2,240,000 | Just above the 2,236,070 measured. |
| Text bytes read | 16,500,000 | Just above the 16,156,150 measured. Two-byte text of the same library needs 22.4 MB and is refused. |
| Text bytes of one title | 7,900,000 | Just above the 7,883,061 of the skewed library's largest title. |
| Kept bytes | 74,300,000 | Just above the 74,203,548 measured. |
| Titles in the file | 2,000 | The measured number. |
| Records in the file | 272,100 | Just above the 272,020 measured. |
| Bytes in the file | 36 MiB | The measured file held 34.75 MB (33.1 MiB). The size is counted before a file exists. |
| Heap reserved | 384 MiB | Above the largest peak delta of 320.7 MiB, with room for garbage the counters missed. |

The export reserves its heap from the same budget as a backup preview, a restore and a scheduled copy. At 1 GiB the launcher leaves 736 MiB for backups. The preview budget holds about 508 MiB, so the export fits but can't run beside an open preview or a 256 MiB scheduled copy. A busy budget is reported, and the export reads nothing. The reader's decoding budgets are separate and already set aside.

These limits stay unmeasured on macOS and Linux, with other heaps, for native source libraries, and for libraries with many titles of few chapters, long category names or many categories. The figures exclude Aidoku itself.

## Repeat the measurement

From the repository root with the vendor JDK configured, run

```sh
RENKAN_AIDOKU_EXPORT_CHAPTERS=200000 ./gradlew --offline --max-workers=2 :shared:jvmTest \
  --tests 'app.renkan.backup.AidokuExportCapacityTest'
```

Use 1000, 20000, 25000 or 200000. The variable also runs the test JVM with a 1 GiB heap. The results are in the test's captured output under `shared/build/test-results/jvmTest`. Ordinary test runs skip the measurement.
