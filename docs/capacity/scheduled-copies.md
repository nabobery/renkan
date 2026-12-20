# Scheduled copies on desktop

The desktop trial completed nine encrypted runs with a chapter open. At 25,000 generated chapters, the median save queued during a snapshot took 40 ms and the highest sampled Java heap use was 237 MiB. These figures cover one generated library shape on one machine. Production limits remain unset and the launchers leave scheduling and recovery disabled.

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

## Repeat the trial

From the repository root with the vendor JDK configured, run

```sh
./gradlew --offline --max-workers=2 --no-daemon :shared:jvmTest \
  --tests 'app.renkan.capacity.NativeCopyCapacityTest' \
  -Prenkan.capacity=native:1000,10000,25000 -Prenkan.capacityRuns=3
```

Each attempt writes a separate log under `shared/build/capacity/native`. Check the exit status and the `verified=true` marker in each new log. Times are recorded in nanoseconds and sizes in bytes. Ordinary test runs skip the measurements.

Before choosing limits, measure libraries with many editions, long text, many page revisions and a populated destination. Check different heap sizes and file systems and repeat on Android with its document providers. See [ADR 0022](../adr/0022-scheduled-backups-in-a-renkan-format.md).
