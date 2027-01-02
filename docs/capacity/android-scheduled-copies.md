# Android scheduled copy trial

Use a disposable API 30+ lab device or emulator with an empty primary Documents folder, a normal heap of at least 128 MiB and at least 128 MiB free on both volumes. Use no personal device, library or backup. The [device test](../../shared/src/androidDeviceTest/kotlin/app/renkan/backup/ScheduledCopyCapacityDeviceTest.kt) does nothing without `renkan.scheduledCopy`. It shares only test utilities and the normal-heap APK with the restore and merge trials.

## Run one trial

Follow the [build guide](../building.md), put the SDK's `aapt` on your path and set `serial` to the designated device. Both heap configurations write to the same APK path. Check the build and device before installation as in the [capacity guide](../../tools/capacity/README.md).

```sh
tools/gradle.sh --offline :shared:assembleAndroidDeviceTest -Prenkan.capacityNormalHeap=true || exit 1
apk=shared/build/outputs/apk/androidTest/shared-androidTest.apk
git rev-parse HEAD
shasum -a 256 "$apk"
adb devices -l
adb -s "${serial:?set the lab serial}" shell pm list packages app.renkan.shared.capacity
aapt dump xmltree "$apk" AndroidManifest.xml
```

Stop if any check fails. Confirm the lab serial matches, the package list is empty, `largeHeap` is false and the APK package and instrumentation target are both `app.renkan.shared.capacity`. Install once per batch.

```sh
adb -s "${serial:?}" install -t "$apk" || exit 1
```

Use a new suffix of 1–32 ASCII letters or digits for every run. Stop if either creation fails. Pick **only** the newly created folder within two minutes. Keep the screen orientation fixed while picking and the folder exclusive through the run.

```sh
trial=RenkanTrial-A01
out=shared/build/capacity/scheduled
mkdir -p "$out" && mkdir "$out/$trial" || exit 1
adb -s "${serial:?}" shell mkdir "/sdcard/Documents/$trial" || exit 1
adb -s "$serial" shell am instrument -w -r \
  -e class app.renkan.backup.ScheduledCopyCapacityDeviceTest \
  -e renkan.scheduledCopy "encrypted:100:$trial" \
  app.renkan.shared.capacity/androidx.test.runner.AndroidJUnitRunner \
  > "$out/$trial/instrumentation.txt" 2>&1 || exit 1
```

Repeat in separate instrumentation processes with `plain` and `encrypted` and 1–500 chapters, each with 20 synthetic page records. Keep the revision, APK digest, device build and raw output together. Accept a run only with all eight phase records, `"verified":true` and `OK (1 test)`. A ten-minute coroutine deadline cannot interrupt every provider call. Stop the batch on a hang, crash or partial output and record the failure. The test releases its grant and removes its private scratch data on normal unwinding. It leaves all SAF files in place. Retire the disposable environment after the batch.

## Read the evidence

Each `scheduledCopy` status carries JSON. Durations are nanoseconds and sizes are bytes. The system picker, persisted grant, primary-storage provider, SQLite and `TreeSchedule` are real. The clock, library, one-byte competing budget reservation and receipt-insert abort are synthetic. Free space comes from the primary volume and encryption uses a fresh in-memory secret, which keeps the timings comparable with earlier runs. The trial checks the v2 envelope. The [production adapters](#production-adapters) trial covers `AndroidTreeSpace` and the Keystore.

- `budgetConflict` checks refusal without advancing the last success. `snapshot` measures the reserved read alone. `snapshotWithSave` repeats it while a reading-position save queues on the same connection. This phase includes checking the snapshot and awaiting the save. `saveWaitNanos` runs from submission to entry into the write transaction. `competingSaveNanos` includes dispatch, commit and return.
- `writeAndReadBack` includes another snapshot, writing run 3, verification and retention checks. `folderScan` verifies all three from a fresh journal. Retention is two. Run 3 reports `Saved` and keeps runs 1 and 2, because Renkan never deletes a copy on Android. Final logical file lengths are in run order.
- `rollback` and `recovery` each include reading the chosen file. The test checks for an empty target after rollback, then checks the receipt, saved position and digest of all portable rows. `listingQueries` reads membership, chapters and progress only.

The sampler observes process heap, native allocation and file sizes about every 20 ms and PSS about every 250 ms. Peaks include boundary readings for memory, the schedule directory and the main database file where applicable. Only phases using SQLite report database sizes. Brief journal or WAL files can escape sampling. Missing memory readings are null. Android keeps the snapshot in memory. The 64 MiB reservation accounts for admission only.

These trial bounds establish no production limits. Provider allocation, full UI refresh, active reader pressure, other providers, manual cleanup and restart still need separate evidence. The [production adapters](#production-adapters) trial checks their behaviour but records no capacity figures. See [ADR 0022](../adr/0022-scheduled-backups-in-a-renkan-format.md).

## Production adapters

The [integration test](../../shared/src/androidDeviceTest/kotlin/app/renkan/backup/ScheduledCopyIntegrationDeviceTest.kt) runs `TreeSchedule` with the production `AndroidTreeDocuments`, its `AndroidTreeSpace` and `AndroidSecretStore`. It records no timings. Its five-file folder limit and copy sizes are test values and set no production limit. A wrapper lets it read and write only the documents it created. It never deletes a document, and it checks that the production adapter declines every deletion.

`unsupportedStorageUnknownSpaceMissingKeyAndLostAccessStayDistinct` runs in every device suite. It uses only the test's own provider, a key under a random test alias and private scratch data, and removes all three. That provider can't report free space, so it reads as unsupported storage. Wrapped to claim support, it stands for a supported folder whose space is unknown. Unsupported storage, unknown free space, a missing key and lost write access each give their own result, with no recorded success, attempt or run. The missing key reads as `KeyLost` from Android 12 and as `KeyUnavailable` on Android 11. Each result saves a retry, and the test moves its clock to that retry before the next attempt.

On the primary user of the test phone, folders created by the shell were missing from the media index. The commands below ask Android to index just the new trial folder before opening the picker. The production space check still has to succeed.

### Run the opt-in stages

The opt-in trial has three stages, each in its own instrumentation process, so the second stage starts from what a restarted app would find. Use the device and checks from [Run one trial](#run-one-trial) with the default test APK. Its package and instrumentation target are `app.renkan.shared.test`, so check that package list instead, and it has `largeHeap` set to true, which is fine because this trial records no memory. Don't reinstall between stages. Use a new suffix of 1–32 ASCII letters or digits for every trial. The `RenkanIntegration-` prefix keeps it apart from the capacity trial's folders and the other device tests.

```sh
tools/gradle.sh --offline :shared:assembleAndroidDeviceTest || exit 1
apk=shared/build/outputs/apk/androidTest/shared-androidTest.apk
adb -s "${serial:?set the lab serial}" install -t "$apk" || exit 1
trial=RenkanIntegration-A01
out=shared/build/capacity/integration
mkdir -p "$out" && mkdir "$out/$trial" || exit 1
adb -s "$serial" shell mkdir "/sdcard/Documents/$trial" || exit 1
adb -s "$serial" shell content call --uri content://media --method scan_file --arg "/storage/emulated/0/Documents/$trial" || exit 1
stage() {
  adb -s "$serial" shell am instrument -w -r \
    -e class app.renkan.backup.ScheduledCopyIntegrationDeviceTest#scheduledCopiesWhenRequested \
    -e renkan.scheduledIntegration "$1:$trial" \
    app.renkan.shared.test/androidx.test.runner.AndroidJUnitRunner > "$out/$trial/$1.txt" 2>&1
}
stage fill || exit 1
```

Pick **only** the new folder within two minutes. Under the picker's temporary access the fill stage checks that the folder has room. It then takes the persisted grant and saves a recovery secret under a test-only Keystore alias. It writes two encrypted copies. Its wrapper then reports no free space for one run, which gives `CapacityUnavailable` and keeps the last success. The stage waits out the retry that run saves before it goes on. The always-on test covers `AndroidTreeSpace` itself returning no space. Each of the next three copies reports `Saved` and keeps every earlier copy, because Renkan never deletes a copy on Android. With one slot left, `retention()` reports `OneLeft`, cleanup `Pending` and the newest success. At five files it reports `Blocked`. The next run is refused as `TooLarge` with the `Folder` limit, and the last success stays put. The stage checks the v2 envelope of every copy and keeps the grant, key, journal and synthetic library for the next stage. Its last `scheduledIntegration` status names the oldest copy. If it stops because the provider reported no free space, `AndroidTreeSpace` couldn't map the folder to a volume. Record the device build and stop. Never substitute an injected value. A failed fill releases what it took.

Remove that one synthetic file by hand and nothing else, either in the Files app as a person would or with the shell. Delete it permanently or move it out of the folder. A file the Files app moves to its trash can stay in the folder under another name, and then the resume stage refuses to start.

```sh
adb -s "$serial" shell rm "/sdcard/Documents/$trial/<name from the fill status>"
stage resume || exit 1
```

The resume stage changes nothing and keeps its state if the grant is gone, nothing was removed or anything else in the folder changed. Otherwise it reopens the secret store and journal. Retention reports `OneLeft` for the same schedule. Run 6 reports `Saved` with a new last success and the same schedule ID. The schedule forgets run 1, and the folder is `Blocked` again. A fresh journal then scans the folder. With an empty secret store, as on a new device, all five copies are `Locked`. With the reopened key, runs 6 to 2 are intact. Run 6 is recovered into an empty synthetic library and matches every portable row, and a retry returns the receipt. Last, it releases write access. The next run reports `LostAccess` with the last success kept, and retention reports `Unknown`. The stage then releases the grant and removes the test alias and scratch data, whether it passed or failed.

If the resume stage refuses to start, or you won't finish the trial, release what fill kept.

```sh
stage abandon || exit 1
```

Accept a trial only with `OK (1 test)` and the final status of both stages. Each stage has a ten-minute deadline, which can't interrupt every provider call. Stop on a hang, crash or partial output and record the failure. All SAF files stay in place. Retire the folder with the environment.

### Stop during a write

[ScheduledCopyInterruptionDeviceTest](../../shared/src/androidDeviceTest/kotlin/app/renkan/backup/ScheduledCopyInterruptionDeviceTest.kt) uses the default test APK and the same device checks as the integration trial. Use an empty, exclusive primary Documents folder. Both stages need the same installation. The test uses synthetic reading data, a simulated daily clock and a two-copy retention target.

```sh
trial=RenkanInterrupt-A01
adb -s "${serial:?}" shell mkdir "/sdcard/Documents/$trial" || exit 1
adb -s "$serial" shell content call --uri content://media --method scan_file --arg "/storage/emulated/0/Documents/$trial" || exit 1
interrupt_stage() {
  adb -s "$serial" shell am instrument -w -r \
    -e class app.renkan.backup.ScheduledCopyInterruptionDeviceTest \
    -e renkan.scheduledInterruption "$1:$trial" \
    app.renkan.shared.test/androidx.test.runner.AndroidJUnitRunner
}
interrupt_stage stop
```

Choose only that folder. After saving run 1 the test reports zero available bytes for one space check. It expects `Full`, an unchanged last success and the same verified copy. The volume stays writable. This checks refusal before writing and leaves an actual out-of-space write untested.

Wait for `Paused writing after one byte`. Within two minutes, run this in a second terminal with the same device selected.

```sh
adb -s "${serial:?}" shell am force-stop app.renkan.shared.test
```

The first instrumentation process must terminate at that point. If the stop is missed, the stage fails and reports the copy result. Start over with a new folder in that case.

After a successful stop, run `interrupt_stage resume` in the original terminal. Require `Interrupted`, recovery of run 1, a successful run 3 at the retry time the interruption saved, and `OK (1 test)`. Before each recovery, the test checks that the only problem is `Damaged` for the document whose ID it saved after writing one byte. Recovery into a separate empty database must match every portable row each time. The second stage releases the grant, removes the private test data and deletes the private parent directory if empty. Retire the disposable folder and test installation after the trial, including if the process stops before cleanup.

### Phone results

On a Nothing Phone (A142), Android 17 (API 37), the system picker granted access to separate test folders on primary storage. The unindexed folder gave no space estimate. After indexing, the integration trial saved five encrypted copies. With retention set to two the adapter left the extra files in place and reported `CleanupIncomplete`. The five-file test limit blocked the next copy. Removing only the oldest file allowed run 6 on the same schedule. Recovery into an empty library matched all 16 portable rows. Releasing write access gave `LostAccess` and preserved the last success. The separate space and encrypted recovery tests also passed with their folder arguments.

The interruption trial reported `Full` when the test supplied zero available bytes. A real force-stop left one complete copy and one byte of run 2. On restart the journal reported `Interrupted`, the scan marked the partial file `Damaged` and run 1 restored all 16 rows. Run 3 then saved and restored all 16 rows with the partial file still present. Neither trial filled the volume or exercised a provider write failing with `ENOSPC`.

### Still to verify in the app

These trials exercise the adapters and `TreeSchedule` directly. The app skips the schedule controller while `AndroidScheduleCapacity.measured` is null. Use a lab build with [measured capacity limits](../backups/android-schedule.md#gates-before-offering-it) to check the following behavior on a device.

- Choosing a folder explains that old copies need manual cleanup.
- The last successful backup stays visible apart from the cleanup warning, and after a refused or failed run.
- `ManualCleanup.NearLimit` appears at `OneLeft`, and `Blocked` appears at the folder limit with a way to free space.
- After manual cleanup the same schedule resumes on the next foreground entry without setting it up again.
- Unknown space, a missing key, lost access and copies beyond the target each show their own fixed words.
- A folder from another provider is refused when it is chosen. A folder deleted after setup while Renkan keeps its access reads as gone. One deleted through the picker's delete action loses its grant first and reads as lost access, which is expected here; turning off then asks whether to forget the unfinished copy, as [the Android schedule notes](../backups/android-schedule.md#gates-before-offering-it) decide. A Keystore key removed after setup reads as lost on Android 12 and later, and as unavailable on Android 11. With a copy left unfinished, turning off asks before it forgets the copy in each case, and the copy's file stays.
- A copy stopped before its document and digest were recorded is cleared as `Interrupted` at the next run without a folder check, and turning off then succeeds. Check this on its own: stop during the one-byte write, delete the folder while Renkan keeps its access, then reopen and turn off.
- After a failed copy, or an interrupted one that doesn't verify, the next try waits an hour, then twice as long after each further failure, up to a day, across restarts. An interrupted copy that verifies when next checked is saved, and the next one is due a day after it was made.

Real app restarts, app updates, the Files app on other Android versions, removable volumes and providers that report no space still need their own evidence.
