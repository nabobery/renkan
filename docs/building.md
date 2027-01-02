# Building Renkan

Renkan is a Kotlin Multiplatform project with four modules:

| Module | Contents |
| --- | --- |
| `shared` | Shared Kotlin code and the Compose Multiplatform interface |
| `androidApp` | The Android launcher |
| `desktopApp` | The desktop launcher for macOS, Windows and Linux |
| `iosApp` | The Xcode project for the iPhone and iPad launcher |

## Requirements

- JDK 21. The build stops if Gradle cannot find a JDK 21 for its daemon. To package the desktop app, use a vendor build such as Eclipse Temurin, because the Compose packaging task rejects Homebrew JDKs.
- The Android SDK. Set `ANDROID_HOME`, or add `sdk.dir` to an untracked `local.properties` file. The build compiles against Android API 37.1 and downloads that platform if it is missing and the SDK licenses are accepted.
- For iOS, a Mac with Apple silicon and Xcode 26 with an iOS simulator runtime. The Xcode project's deployment target is iOS 15, the minimum of the Kotlin framework it links.

The Gradle wrapper pins Gradle 9.6.1 and checks the distribution's SHA-256 checksum before using it. Versions of Kotlin, Compose Multiplatform and the Android Gradle plugin are in `gradle/libs.versions.toml`.

## Common tasks

| Task | Command | Output |
| --- | --- | --- |
| Run the shared tests on the JVM, the Android host and, on a Mac, the iOS simulator | `./gradlew :shared:allTests` | `shared/build/reports/tests/` |
| Test the Android backup picker on the host | `./gradlew :androidApp:testDebugUnitTest` | `androidApp/build/reports/tests/testDebugUnitTest/` |
| Build the Android debug APK | `./gradlew :androidApp:assembleDebug` | `androidApp/build/outputs/apk/debug/androidApp-debug.apk` |
| Install on a connected device or emulator | `./gradlew :androidApp:installDebug` | |
| Run the desktop app | `./gradlew :desktopApp:run` | |
| Package the desktop app as an app bundle on macOS or an app folder on Windows | `./gradlew :desktopApp:createDistributable` | `desktopApp/build/compose/binaries/main/app/` |
| Package the desktop app as a Windows installer, on Windows | `./gradlew :desktopApp:packageMsi` | `desktopApp/build/compose/binaries/main/msi/` |

Tests that open the bundled SQLite library live in `shared/src/jvmAndIosTest` and run on the JVM and the iOS simulator. The Android host test JVM cannot load the library's Android native code, so they are not part of `testAndroidHostTest`. Tests for indexing chapter archives and folders, for staging copies of files that cannot be read in place, and for matching system picker results to picks live in `shared/src/jvmAndAndroidTest` and run on the JVM and the Android host. Reading tests that need no decoder, such as page access, private page copies and the shared memory budgets, also live there. Tests of the desktop file access, tests that add, rescan, relink and read real files through it and an on-disk library, the reading session and screen tests, and the desktop decoder tests live in `shared/src/jvmTest`. Some of them create symbolic links and, except on Windows, a named pipe. One starts a child JVM with a 40 MB heap to check that a 1200 × 30000 page is decoded in bands. Android's region decoder cannot run on the host JVM, so these tests do not cover Android page decoding, including how Android turns and mirrors pages.

Tests of the extension catalog decoder and source ID text live in `shared/src/commonTest`, and tests of compressed catalogs live in `shared/src/jvmAndAndroidTest`. They use small synthetic indexes. The optional replay accepts two Keiyoushi indexes from December 2026, the [13 December revision](https://github.com/keiyoushi/extensions/blob/0387c71e8e97f3d364edd5c22bb63451aff1d975/index.pb) and the copy fetched on 27 December at 13:16:38 UTC. Supply the original compressed index and a JSON array of its source IDs extracted independently as decimal strings in index order. The compressed SHA-256 selects the [expected counts](../shared/src/jvmAndAndroidTest/kotlin/app/renkan/catalog/PinnedCatalog.kt). The replay checks every ID in order. It skips when both properties are absent and fails on a single input or an unknown digest.

```sh
./gradlew :shared:jvmTest :shared:testAndroidHostTest -Prenkan.catalogIndex=/path/to/index.pb -Prenkan.catalogSourceIds=/path/to/ids.json
```

The [backup comparisons](backup-comparisons.md) cover Android and Aidoku files, scheduled Renkan copies and recovery. Each row lists the checks that still need an app or device.

Tests of the Android backup decoder live in `shared/src/commonTest`, and tests of compressed backup files in `shared/src/jvmAndAndroidTest`. `LargeBackupTest` in `shared/src/jvmTest` decodes generated files close to the default limits and prints their size, time and memory. All of them write their own backups. `PinnedBackupsTest` also replays 17 files with generated content, when you have them: 14 exported by or made from exports of Mihon 0.21.3 and Komikku 1.14.2, and 3 exported by TachiyomiSY 1.7.0. They are not published. Pass the directory they are in and a list with one `<SHA-256>  <role>  <path in the directory>` per line, with two spaces between the parts:

```sh
./gradlew :shared:jvmTest :shared:testAndroidHostTest -Prenkan.backupDirectory=/path/to/backups -Prenkan.backupList=/path/to/list.txt
```

The roles are `mihon-` and `komikku-` followed by `seed` for an export of the expanded library, `seed-again` for the export after restoring it, `clean` for a small library, `replay` for that library after an older backup was restored over it, `instances` for it with three sources that share a path, and `later` for another export of that. `instances` alone is the backup with the three sources, and `cut` is the start of it. `early-on`, `early-off` and `early-again` are TachiyomiSY's exports of one library with its history, without it, and with it again. Without both properties the test checks nothing and says so. With one of them, or with a missing or different file, it fails.

What a preview counts and hides is tested in `BackupPreviewTest` and `RestoreDecisionsTest` in `shared/src/commonTest`, and how it copies, cancels and cleans up in `BackupControllerTest` in `shared/src/jvmAndAndroidTest`. `PinnedBackupsTest` previews the 17 files too. On a device, `PickedUriTest` reads from a provider that stalls, fails or gives no size. `PickedBackupPreviewTest` checks what the preview shows when the provider denies access, the file changes, a transfer ends early or the backup exceeds the size limit. `PreviewMemoryTest` previews the costliest files the limits allow while it fills the rest of the heap.

The debug app was also checked on an Android 17 phone through the system picker, with test files in a folder of their own under Downloads:

- A chosen file gave Renkan temporary access owned by the activity that chose it, and nothing was persisted.
- The picker, the question about which app made the file and the preview each kept their place through rotation.
- Replacing the file, or cutting it to 3 bytes, while Renkan asked which app made it still showed the copy taken when it was chosen. Choosing the replaced file again showed its new content.
- A file one byte short was refused as damaged, and a 40 MiB file as too large. Neither left a copy behind.
- Stopping Renkan while it asked which app made the file ended its access. The next start deleted the copy and showed no preview.

Renkan starts copying a file as soon as it is chosen, and on this phone its grant couldn't be withdrawn between choosing and opening. `PickedBackupPreviewTest` covers access with a test provider that denies it on open, which is not the same as a grant withdrawn after the file was chosen.

Tests of the Aidoku backup decoder are in the same places, and `LargeAidokuBackupTest` measures its large files. `BackupFileTest` covers how a file's first bytes choose its format. `PinnedAidokuBackupsTest` also replays 3 files that Aidoku's own backup code wrote from generated content, when you have them. They are not published. Pass a list with one `<SHA-256>  <role>  <path relative to the list>` per line:

```sh
./gradlew :shared:jvmTest :shared:testAndroidHostTest -Prenkan.aidokuBackupList=/path/to/list.txt
```

The roles are `json` for a backup made by 0.4.3, `binary` for one made by 0.5, and `json-renamed-as-binary` for the first one after 0.5 renamed it. Without the property the test checks nothing and says so. With a missing or different file it fails.

`AidokuBackupEncoderTest` runs on the JVM and Android host. The internal writer takes titles with Aidoku source keys and writes a named JSON `.aib` with Unix seconds. It omits settings, source configuration, addresses and trackers. Missing settings leave both locks unknown. On the desktop, the export screen builds those titles from the library and saves a file for Aidoku 0.9.1, as [ADR 0024](adr/0024-aidoku-backup-export.md) describes. `AidokuExportTest` covers the selection on the JVM and the iOS simulator, and `AidokuExportFileTest` the saved file on the JVM. Android and iOS write no Aidoku backup. The app still refuses Aidoku previews.

For a separate compatibility check, a Mac harness ran [Aidoku 0.5’s backup code](https://github.com/Aidoku/Aidoku/blob/5529d387b7ed7152efd189a3a0d45e6cf0a24400/Shared/Data/Backup/BackupManager.swift) with an in-memory Core Data store and substitutes for database queries, file locations and updates. Use only generated data and a disposable copy in a fresh directory. This version can delete the file it imports and clears tables on restore. The check renamed the copy, imported it beside a file of the same name, restored it, reset the database context and checked the stored rows. Renkan read the binary re-export with two titles, one category, three chapters and two history rows, one complete at 3 of 3 and one partial at 2 of 3. Deleting the test copies left the original and the other file unchanged. Checking a release build on a physical device remains open.

Tests of repository addresses, redirects and the HTTP client live in `shared/src/jvmAndAndroidTest`. The HTTP tests talk to a small server on the test machine itself. Tests of repository storage and of sources and the editions added from them live in `shared/src/jvmAndIosTest`. Tests of refreshing live in `shared/src/jvmTest`, including some that stop a child JVM just before and just after it commits a catalog. No test contacts the internet. Tests of approving, trying and recovering extensions use a scripted trial, and tests of browsing and reading sources use a scripted source. Tests in `shared/src/jvmAndAndroidTest` check what crosses the process boundary and how `SourceBroker` handles requests against local servers. Tests in `shared/src/androidHostTest` also send requests through the Android extension client and its relay.

Tests in `shared/src/androidDeviceTest` need a connected device or emulator. They start code from the test's own package in the real isolated process, as a trial and as a source, use the device's key storage, and open the sign-in page on sites served by the test itself. Deleting what that page stored depends on the web view the device has, so say which version you tested: `adb shell dumpsys webviewupdate` names it. The tests passed with Android System WebView 133 on an emulator, and with WebView 159 on a phone running Android 17. `AndroidWebpTest` decodes pages with the device's own WebP decoder, which changes with the Android version, so run it on an old and a current one:

```sh
./gradlew :shared:connectedAndroidDeviceTest
```

In `WebsiteSourceTest`, the server returns 401 for `/private` and 403 for `/forbidden`, both with empty bodies. To repeat just that check against a local server with those responses, forward its port with `adb reverse tcp:8080 tcp:8080` and pass `-Pandroid.testInstrumentationRunnerArguments.class=app.renkan.source.WebsiteSourceTest#serverRefusalsAreRecordedOnlyForTheirOwnRequests -Pandroid.testInstrumentationRunnerArguments.renkan.refusalPort=8080` to the connected test task. Remove the mapping with `adb reverse --remove tcp:8080` afterwards. Without the port argument, the server runs inside the test.

`PublishedExtensionTest` also reads from a real server through a published Komga extension, and does nothing without its arguments. The server must have exactly one title for each of two accounts, with `Standard` in its name, the status ongoing and five chapters. Copy the package to the device, forward the port, build and install the tests, and start them with the instrumentation runner:

```sh
adb push komga.apk /data/local/tmp/komga.apk
adb reverse tcp:25600 tcp:25600
./gradlew :shared:assembleAndroidDeviceTest
adb install -r -t shared/build/outputs/apk/androidTest/shared-androidTest.apk
adb shell am instrument -w -e class app.renkan.source.PublishedExtensionTest \
  -e renkan.komga /data/local/tmp/komga.apk -e renkan.komgaServer http://127.0.0.1:25600 \
  -e renkan.komgaKeys <KEY_1>,<KEY_2> -e renkan.komgaPages <SHA256_1>,<SHA256_2>,... \
  app.renkan.shared.test/androidx.test.runner.AndroidJUnitRunner
```

`renkan.komgaPages` holds the SHA-256 of every page in reading order, taken from the files the server was given. Use a server and accounts made for testing.

`PublishedWebsiteTest` replays a published extension of a website in the same way, against one HTTPS server on the development machine that stands in for all its sites. It never contacts a real one. Every name the extension asks for leads to that server, which needs a certificate for each, issued by a test authority:

```sh
adb push extension.apk ca.pem /data/local/tmp/
adb reverse tcp:8443 tcp:8443
adb shell am instrument -w -e class app.renkan.source.PublishedWebsiteTest \
  -e renkan.website /data/local/tmp/extension.apk -e renkan.websiteSource <SOURCE_ID> \
  -e renkan.websiteSites https://<FIRST_SITE> -e renkan.websitePort 8443 \
  -e renkan.websiteCertificate /data/local/tmp/ca.pem -e renkan.websitePages <PAGE_COUNT> \
  app.renkan.shared.test/androidx.test.runner.AndroidJUnitRunner
```

It allows each further site the source asks for, and logs every step it reached under `RenkanWebsite`. Reading the first chapter of the first title must give `renkan.websitePages` pages.

Run each task once with network access to cache its dependencies. Then repeat the same tasks with `--offline`.

### Physical Android checks

On a Nothing Phone (A142), Android 17 (API 37), with WebView 159, the connected suite finished with 116 passes, no failures and two picker tests skipped without folder arguments. Some tests return immediately without their opt-in arguments. The sign-in checks used local pages. A local server reached through USB returned 401 and 403 in successive calls. Only 401 requested sign-in, and only 403 supported a permission refusal. The two bind tests simulated a thrown `SecurityException` and a false return from `bindService`. A real account sign-in remains unchecked.

With TalkBack 17 enabled, a temporary test activity showed the Compose screens with synthetic state. Keyboard focus moved through the grouped source actions and from Back through Sites, Add to library and the first chapter. The title stayed scrolled when the refused-site count changed. The reader offered no Retry for an empty action set and focused Retry when available. The title layout dialog exposed the three layouts and enabled direction choices for paged reading. Canceling Add and Rename by touch returned to Categories. TalkBack focus returned to the heading. With TalkBack off, neither button took keyboard focus on touch dismissal.

The title sent accessibility content changes for a new refusal but none for an identical repeat. Two consecutive, identical repository failures each produced content changes. The logs did not expose the words spoken for these screens. Spoken order and announcement counts still need a listener.

In the debug app the system picker granted access to a folder of three synthetic CBZ chapters. After one file moved, Rescan identified that chapter. Relinking it through the file picker and restarting kept read access to the document and the tree needed by the other two chapters. Moving and relinking the same file again released the previous document grant and preserved the saved place.

In continuous mode an injected short swipe saved a position on page 1. A fling reached page 4. With a simulated drag still down, switching the system rotation to landscape and back preserved the settled position. A subsequent backward scroll changed the resume position without reducing furthest progress. Physical rotation by hand remains unchecked.

## Helper scripts

`tools/gradle.sh` runs the Gradle wrapper with a JDK 21, offline unless you pass `--online`, with two workers and a plain console. It writes the whole output to a log in `build/gradle-logs/`, prints the failing tasks, compiler errors, test counts and the result, and returns Gradle's own exit status. Arguments reach Gradle unchanged.

```sh
tools/gradle.sh :shared:jvmTest --tests 'app.renkan.reader.ReaderSessionTest'
tools/gradle.sh --online -- :androidApp:assembleDebug
```

Test tasks run their classes in parallel JVMs, one per processor, but never more than Gradle's workers, so two through `tools/gradle.sh`. Pass `-Prenkan.testForks=<count>` to choose the number, and `-Prenkan.testForks=1` to run one class at a time.

To set up your own shell the same way, source `tools/device/env.sh`. It sets `JAVA_HOME` to a JDK 21 that is not from Homebrew, keeping the one you have if it already is, and sets `ANDROID_HOME` with `platform-tools` and `emulator` first on `PATH` when it finds the SDK.

### Driving an emulator

```sh
tools/device/emu.sh up                     # boot the first AVD headless, or reuse an attached emulator
tools/device/emu.sh test --class app.renkan.reader.AndroidWebpTest
tools/device/ui.py labels                  # visible text and descriptions, with their centres
tools/device/ui.py tap 'Library'
tools/device/ui.py wait-for 'Downloads' --fail-on 'error' --timeout 60
tools/device/ui.py shot build/device/screen.png
tools/device/emu.sh down                   # stop the emulator emu.sh started, and nothing else
```

The device helpers' waits end; Gradle runs, and the emulator's own `-list-avds`, have no time limit. Booting stops as soon as the emulator process exits, and stops polling for a finished boot after ten minutes. Each adb call in `emu.sh` ends after `RENKAN_ADB_TIMEOUT` seconds, 30 by default, and each one in `ui.py` after 30 seconds, or sooner at `wait-for`'s deadline. `emu.sh test` fails when Gradle or a test fails and when no test ran; skipped tests do not count. `emu.sh down` fails, and keeps its record, when the emulator is still running afterwards. `ui.py wait-for` exits 1 when a `--fail-on` label appears, 2 on timeout, 3 when the process given by `--watch-pid` has exited and 4 when no device is attached or it goes away. Every `ui.py` command exits 5 on an invalid argument, including a regular expression that does not compile, a missing adb, or more than one device and none chosen; `labels`, `tap` and `has` also exit 5 when the screen could not be read. `ui.py` uses `--serial`, then `ANDROID_SERIAL`, then the only attached device.

When `agent-heavy` is on `PATH`, the scripts run Gradle, emulator boots and device test runs under it, so parallel sessions on one machine share a bounded number of heavy jobs. Emulator boots and device tests also hold its `android-device` resource, so only one of them runs at a time; inside another `agent-heavy run` that lacks it, they refuse to start. Exit status 75 then means it stayed busy and nothing started. Without it, they run directly, and two `emu.sh test` runs at once in one checkout can count each other's results.

The scripts' own tests use fake tools and need no device: `python3 -B -m unittest tools/device/test_device_tools.py`.

### Serving chapters for an offline reading demo

Use a fresh, disposable **Renkan fixture** install with the download and retention controls. Keep a network allowed by the download settings active until the chapters finish. USB forwarding alone does not satisfy that check. All fixture traffic stays on loopback.

Build the extension offline, then start the server with `ANDROID_SERIAL` set or pass `--serial` with the device you chose. Only the build below includes the demo module. It generates a signing key under the module's `build/` and reuses it until cleaned.

```sh
tools/gradle.sh --offline -Pkotlin.incremental=false -Pkotlin.compiler.execution.strategy=in-process -Prenkan.demoSource=true :demoSource:assembleRelease
tools/device/demo-source.py start
```

1. In **Extension repositories**, add `http://127.0.0.1:8080/index.pb`. Install **Renkan offline fixture** inside Renkan and approve its signer. Under **Sources**, set it up, approve just that loopback site, browse to **Renkan Offline Demo** and add it to the library.
2. Queue all six chapters. Each has 24 numbered pages, delayed by 0.75 seconds each (adjust with `--delay` in seconds). Pause partway through a chapter and resume. Compare the page requests in `build/demo-source/pages.log` with the queue's progress. A pending request can appear again.
3. Once all chapters finish, turn the source off. Press Ctrl-C in the terminal before disconnecting USB. This closes the server and removes its own reverse mapping. Enable airplane mode, restart Renkan and read the downloads.
4. Complete chapters 1–3 and bookmark chapter 2. Leave progress in chapter 4 and keep chapter 5 open. Set retention to keep the last eligible chapter per title. Check that chapter 1 loses its copy, chapter 3 keeps its copy, and the bookmark, saved position and open chapter stay intact.
5. Restore the previous network settings and remove only the disposable fixture install. The helper never installs or removes an app.

## Navigation

**Library** starts as a list. Choose **Show as grid** beside the Add buttons to see editions side by side, or **Show as list** to switch back. The choice lasts for this window. If the window is too narrow or the text too large for two tiles, the library uses the list until they fit again.

Choose an edition to see its chapters and actions. In a wide window, the edition replaces recent reading beside the library. Choose **Back to editions** to return to your place. **History** lists recently read chapters. **Browse** opens **Sources** and **Extension repositories**. **More** holds device settings, downloads and backups. Each platform shows only the destinations it supports. If only Library is available, the navigation bar stays hidden.

Navigation sits at the bottom in windows narrower than 600 dp and along the side in wider windows. Back returns to the screen you came from. From History, Browse or More, Back returns to Library.

## Local files

Android and desktop support **Add CBZ file** and **Add folder**. The iPhone and iPad app still shows an empty library.

On the desktop you can also drop one CBZ or ZIP file or one folder from Finder or Explorer onto the window. It is added exactly as if you had chosen it with **Add CBZ file** or **Add folder**. A link is followed to the file or folder it leads to, as the picker follows it. A file or folder on a mounted drive or network share, a Windows `\\server\share` path included, is added like any other; one that doesn't answer within 15 seconds is refused as unreachable. If you chose it in a dialog, the library says “A drive or network share didn't answer. Check that it's connected.”, or “Renkan is still waiting for a drive or network share. Try again shortly.” while earlier lookups still hold both of the threads they use. Renkan refuses a drop of more than one item, a web address or anything else that isn't a file or folder, a file of another kind, and a drop while another action runs. A chapter open in its own window doesn't stop a drop on the library window. The bar at the bottom says why until you dismiss it. [ADR 0047](adr/0047-desktop-file-drops.md) records how drops relate to the pickers, and [ADR 0049](adr/0049-desktop-windows-and-drops-while-work-runs.md) how drops from shares are checked.

- In a folder of chapters, each CBZ, ZIP or image subfolder becomes a chapter. Renkan skips loose images such as a cover.
- A folder containing only images becomes one chapter.
- Pages are PNG, JPEG and still WebP images. An animated WebP, or one whose structure is damaged, keeps its place in the chapter and shows a message.
- A chapter added by a version that did not read WebP leaves its `.webp` files out. **Rescan** finds them and asks before it updates the chapter. If you decline, the chapter opens with the pages it had. If you accept, the files take their place among the pages, and your place stays with the image you were on.
- Adding a file again keeps its chapter ID. A copy at another location gets its own ID. Use **Relink** for a file you moved.
- If you add a file and later add its folder, the other chapters join the same series. Renkan refuses the import if the files already belong to different series.

Renkan asks before updating changed pages. Choosing **Keep current** cancels the entire import, including any new chapters in the selection. If a provider is still listing a folder, wait for it to finish and try again. Renkan refuses a folder when it or a subfolder it checks exceeds 10,000 entries. Desktop listings count links and special files toward that limit and skip them during import.

### Checking a backup

On Android and desktop, open **Check a backup** under **More** or from an empty library. It shows what a backup from Mihon, Komikku or an early Tachiyomi-style app holds. It imports nothing.

- If the file doesn't prove which app made it, Renkan asks, because the apps read some fields differently.
- Under **What to include**, choose groups to see what an import would keep, what it would leave out and why. Groups without a checkbox can't be imported yet.
- Warnings under **In the whole file** are independent of your choices. They can describe values Renkan keeps.
- Titles that were hidden in the other app, or may have been, are only counted. So are titles that can't be imported.
- Categories are compared with your library by name. Titles aren't.
- Saved searches show only counts and start unchecked, because they may contain private text. Stored searches stay inactive and can't yet be viewed or used.
- Renkan refuses a file whose size changed while it was copied. If a file has no checksum, Renkan says so, because it can't tell whether the file was already incomplete.
- The size of backup that fits depends on the memory Android gives the app.

### Restore, merge and linked chapters

The desktop app offers **Review import** and **Confirm import**. It refuses a backup with more than 20,000 chapters as too large before anything is written, and before it prepares an import and again before it writes it, it needs at least 72 MiB free on the disk that holds your library. It refuses when there is less or the free space can't be read. Android stops at the preview for now. The [capacity measurements](capacity/restore-and-merge.md) have phone results for write times and native memory, including SQLite's page cache, but no phone limit or native reserve has been set from them.

On the desktop, a fresh restore puts the selected records into an empty library. If Renkan says the library changed after you reviewed the backup, nothing was imported. Choose the file again to review it. If the library already has content, even removed titles, a merge lets you choose an existing collection or start a new one. For an existing collection, check that the backup came from the same library and say whether it came from the same device. **Compare** shows the changes before you review and confirm them.

Backups contain no pages. If your test library already has an imported title without a source, open **More actions** for a chapter without pages. Choose **Link a file…** for a CBZ or ZIP archive or **Link a folder…** for a folder of page images. Pick a file or folder that no other chapter uses. Each choice links one chapter. If you leave a title’s details in **Outside the library** before the picker returns, the file won’t be linked. Restore a removed title before linking it. Linking leaves membership and reading progress unchanged.

### Scheduled backups

On the desktop, **Backups** under **More** sets up a daily copy of your library to a folder you choose. Android and iOS don't offer it yet.

- Choose a folder, how many copies to keep, from 2 to 30, and whether to include notes and saved searches. Both start unchecked. **Encrypt copies** also starts unchecked. Unencrypted copies need you to confirm a warning that anyone with a copy can read your library.
- When you choose encryption, Renkan makes a recovery secret, keeps it in the system's secret store and shows it once. Save it somewhere safe: you need it to recover on another device or after reinstalling, and Renkan can't show it again. Windows keeps it with DPAPI for your user account, macOS in the login keychain and Linux in the Secret Service through `secret-tool`. Without a store, the screen says so and offers only unencrypted copies. If the secret can't be read when a copy is due, the copy fails and no unencrypted copy is written. Turning the schedule off removes the secret from the store. [ADR 0028](adr/0028-desktop-recovery-secrets.md) has the details.
- While Renkan is open, it makes a copy once a day and reads it back before counting it. After missed days, starting Renkan or bringing any of its windows to the front makes one copy. A copy that fails is tried again an hour later, or when Renkan starts again.
- The screen shows the folder, when the next copy is due, the last copy that was saved and how the latest one ended. A failed copy leaves earlier copies alone. The reasons never name files or folders.
- Renkan deletes only older copies of this schedule beyond the number kept, and only after checking that they are its own and unchanged.
- **Back up now** makes a copy to the schedule's folder at once and reads it back, also while the schedule is paused or waiting after a failed copy. A scheduled copy that falls due meanwhile waits for it, and pressing again while it runs starts no second copy. The schedule never deletes copies made this way, and they don't change when the next scheduled copy is due.
- When the last saved copy is 3 days old or older, or the latest copy failed, the library shows a notice under its top bar that opens **Backups**. It goes away once a copy is saved. Without a schedule there is no notice.
- **Pause** stops new scheduled copies, including the catch-up copy when the window comes to the front, until you choose **Resume**. **Back up now** still makes a copy while paused. The schedule keeps its settings and copies and stays paused when Renkan starts again. Resuming makes one copy at once if one is due.
- **Change folder** moves the schedule to another folder once Renkan has checked that it can write there. Until then, and if the change fails, copies keep going to the current folder. Copies already in the current folder stay there and the schedule never deletes them, nor any file that was already in the new folder. It deletes only older copies it makes in the new folder. If a copy left unfinished can't be checked yet, the schedule stays in its folder and Renkan asks you to try again later.
- If another Renkan window on the same data paused, resumed, moved or turned off the schedule first, **Pause**, **Resume** and **Change folder** change nothing and the screen shows the schedule as it is now.
- **Turn off** stops the schedule and leaves every copy in the folder. If a copy left unfinished can't be checked yet, the schedule stays on and Renkan asks you to try again later. Setting up again starts a separate schedule, which never deletes the earlier schedule's copies.
- Under **Recover a library**, choose a folder of copies. Renkan checks every copy and offers the newest intact one and the next one to fall back on, for each schedule and for the copies made with **Back up now**. A copy made with **Back up now** names no schedule or device, so those copies are offered together, ordered by the clock of the device that made each one. It counts the files it can't use, by reason, and says they may include newer copies. It recovers only into an empty library and never merges a copy. For encrypted copies, type or paste the recovery secret and choose **Open encrypted copies**. A wrong secret shows nothing from the copies and changes nothing.
- A copy holds up to 1,000,000 rows and at most 256 MiB. Every row of the library counts, including each series, edition, chapter, page revision, page and reading record, so a library of 22,000 chapters with two 20-page revisions each already has about 1,015,000. A larger library is refused as too large before anything reaches the copy folder. The same limits apply with or without encryption. New [encrypted copies](backups/encrypted-copies.md) need a version of Renkan that reads envelope version 2. Older encrypted copies still open with the same secret. While Renkan takes a copy of a library that large, saving your place waits for up to several seconds. The [capacity measurements](capacity/scheduled-copies.md#desktop-limits-in-use) explain the limits.
- Copies hold no chapter files. A recovered library has your titles and reading but no access to files or sources.

### Exporting for another app

On the desktop, **Backups** under **More** has **Export a backup**, which saves the titles under **Titles added from sources**, or one imported collection, as a file for Mihon 0.21.3, Komikku 1.14.2 or Aidoku 0.9.1. Android and iOS don't offer it yet. For Mihon and Komikku, [ADR 0023](adr/0023-android-backup-export.md) describes the export, and [ADR 0056](adr/0056-android-export-destination-capacity-and-komikku.md) what Android still needs. [ADR 0024](adr/0024-aidoku-backup-export.md) describes the Aidoku file.

- Every file needs title and chapter paths, so you have to agree to include them for each export, whichever app it is for. For Mihon and Komikku, notes have their own choice, and for Komikku, saved searches too. All of these start unchecked.
- A saved search without filters is written with filters `[]`, so restoring the same file again in Komikku adds no second copy. A search whose filters were never given comes back as one with no filters.
- For Komikku, confirm that you'll use the file only with a fresh Komikku library. Komikku can replace add dates, move your reading position backwards and replace category assignments with the file's.
- For Aidoku, confirm that you understand what a restore does. Restoring the file in Aidoku replaces its library, categories, chapters and history. The file's titles have no source in Aidoku and can't update.
- **Review the export** shows what the file holds and leaves out. **Save the file…** saves it only if the library hasn't changed since the review.

### Reading

Open an edition in the library and choose a chapter to read it. Pages appear in one column, scaled to the window's width, until you choose another layout. Drag, use the mouse wheel, or press Page Up, Page Down, Space or the arrow keys to move through the column. On Android, where Renkan has a single window, the back arrow, Escape or the Android Back gesture returns to the edition or history you opened the chapter from.

On a computer, each chapter opens in its own window, titled with the title and the chapter, and the library window stays as it was. Choosing a chapter that is already open brings its window forward. Each window has its own keyboard focus, and its pages move only its own chapter: keys go to the window in front, and the mouse wheel, drags and taps to the window they happen in. The back arrow or Escape closes the chapter's window and shows the library. Closing the window, or **Close reader** in its **Window** menu, closes the chapter too, keeping the last place it settled on. Closing the library window while a chapter is open hides it, and **Show library** in a chapter window's **Window** menu brings it back. A question about a rescan or relink you started from a chapter window shows in that window, and its file dialogs open over it. If you close that window first, the library window shows again with them, even when it was the last window open. Otherwise closing the last open window quits Renkan. Minimizing a chapter window frees the memory its pages use. Restoring it shows the same place, without saving a place or marking anything read, and a scroll, swipe or drag under way when you minimized it doesn't carry over. [ADR 0046](adr/0046-desktop-reader-windows.md) and [ADR 0049](adr/0049-desktop-windows-and-drops-while-work-runs.md) record these rules.

- Renkan saves where you stopped once scrolling comes to rest, along with the furthest point you reached. Opening, resizing or restoring a chapter never changes the saved place.
- A chapter opens where you stopped, without showing the first page first.
- For a linked chapter from an Android backup, the reader may offer to go near the page where the other app stopped. On a computer you reach it by restoring or merging a backup and then linking a file to one of its chapters. Android doesn't offer it yet, since it doesn't restore or merge backups. If the other app stopped on page 12, **Go to page 12** checks that the place still matches before jumping there. The jump saves no progress and never marks the chapter read. **Not now** dismisses the offer for this visit and leaves you where you are.
- After **Rescan** or **Relink** updates a chapter, its saved place moves to the page with the same image. If no page has the same image, the chapter opens at its first page. A page's name or position alone never carries the place.
- If the library updates a chapter while it is open, Renkan stops saving its place and says so, without offering other actions. Go back and open it again.
- Each page is read from the chapter again and checked against the library before it is shown. A page that changed, could not be read when it was added, or was added before Renkan checked page contents shows a message in its place. **Rescan** updates such chapters. A page that is missing or changed also offers **Retry**, which shows it again only once its bytes match the library again.
- When pages cannot be shown, including pages outside the view, a bar at the bottom names the first one and offers what can help: **Retry** reads failed pages again, **Rescan** checks the library's files, and **Relink** chooses where the chapter's file or folder is now. A chapter that cannot be opened offers the same choices. If **Relink** finds the same pages, the open chapter reads them from the new location at once, even while an earlier **Retry** still waits for the old one. If it finds other pages, Renkan asks first, and after you accept, it stops saving the open chapter's place until you open it again. The library's progress and questions appear over the chapter, and **Cancel** stops the library's work. The library's message about how **Rescan** or **Relink** ended appears when you return to it.
- Renkan decodes only bands of a page near the view, never a whole tall page at once, except for a WebP page on a computer, whose decoder offers no part of a page alone. Pages that do not fit in memory are kept in a private temporary file while the chapter is open and deleted when it closes or at the next start.

#### Layouts and chapters

The top bar shows the chapter and the page or range of pages in view. When large text leaves room for only one line, the bar shows the page numbers and screen readers can still announce the chapter title.

Open **Reading mode** and choose **Continuous**, **Single page** or **Two pages** under **Layout**. For a page at a time, open the sheet again and choose **Right to left**, **Left to right** or **Top to bottom** under **Reading direction**. A continuous column always runs from top to bottom. **Close** or Escape dismisses the sheet without changing your place and returns the keyboard to the pages.

- **Single page** fits one page whole in the window. **Two pages** shows pages in pairs, fitted whole together. The first page, usually the cover, and every page wider than it is tall stay alone. Pairing starts again after a wide page, so the last page can be alone too.
- **Right to left** puts the earlier page of a pair on the right, **Left to right** puts it on the left, and **Top to bottom** puts it above the later one.
- Changing the layout, the direction or the window's size keeps the page you are on, and in a column the part of it at the top of the window.
- Choosing a layout saves it with your place, and the chapter reopens in that layout unless its title has a layout of its own. A page turn saves your place too. After you jump to the other app's page, changing the layout alone saves neither your place nor the layout. Renkan saves both when you turn to another screen or when scrolling comes to rest at a new place. If the jump lands at the end, the first forward turn or scroll there saves nothing and doesn't count as reaching the end. The next one counts as reaching the end. After that first forward turn or scroll, or after you move to a new place, choosing a layout saves both your place and the layout as usual.

To read every chapter of a title the same way, open the title, then **More actions** → **Layout for this title…**, and choose a layout and, for a page at a time, a direction. Each choice applies at once. **Reset layout** forgets it, and **Done** closes the dialog. The choice stays on this device and never goes into a backup or an export. Choosing or resetting it changes no chapter's place, and a chapter already open keeps its layout.

A chapter opens in its title's layout when the title has one. Otherwise the next or previous chapter keeps the layout you are reading in, and any other chapter opens in the layout saved with its place, or as a continuous column when it has none. **Reading mode** in the reader changes only the chapter you are reading.

A page at a time turns with these inputs:

| Input | Forward | Back |
| --- | --- | --- |
| Tap | The outer third the next page comes from: left for **Right to left**, right for **Left to right**, bottom for **Top to bottom** | The opposite outer third |
| Swipe | Bring the next page in: drag right for **Right to left**, left for **Left to right**, up for **Top to bottom** | The other way |
| Mouse wheel or trackpad | Scroll down. One notch turns one page, and the wheel rests briefly after each turn | Scroll up |
| Keys | Page Down, Space, Down arrow, and Left arrow for **Right to left** or Right arrow for **Left to right** | Page Up, Up arrow, and the other arrow |

A turn shows the next screen from its first page.

**Previous chapter** and **Next chapter** in the top bar open the neighbouring chapters of the edition. Turning forward again on the last screen, after reaching it, opens the next chapter, and turning back on the first screen opens the previous one. The next chapter opens at its first page and the previous one at its last page, both in the layout you are reading in, or in the title's layout when it has one. Neither saves a place, joins recent reading or counts as read until you move in it. The chapter you leave keeps its last saved place and is not marked read unless it was finished.

An edition's chapters are listed and read in the order of their titles, counting numbers by value, so Ch. 1, Ch. 1.5, Ch. 2 and Ch. 10 follow each other. Chapters with the same title in different translations each keep their own entry.

#### Finishing a chapter

Renkan marks a chapter **Read** in the library once you reach its end yourself, by scrolling, a key or a page turn, or by moving forward on a chapter that fits in one screen, and a frame draws every part of the visible pages, down to the chapter's last row, with no part still loading or failed. With a page at a time, the last screen counts once you turn to it, or turn forward on it when you did not turn to it, and every page on that screen must be drawn, including the one beside the last page. If a jump to the other app's page lands at the end, the first forward turn or scroll only ends the jump and the next one counts. Every page must also have been read, checked and decoded without failing in this visit. If you skipped pages of a chapter from a file or folder, Renkan reads and decodes them one at a time while you stay at the end, then completes the chapter. Opening a chapter at its end, including the previous chapter, restoring its place there, resizing the window, or decoding the end ahead of the view never marks it read. Opening the next chapter before Renkan finished checking never marks the one you left read. A chapter with a page that cannot be shown is not marked read by itself until **Retry**, **Rescan** or **Relink** lets that page be shown. A retried page must decode again the rows that failed, at whatever size they are now shown. If you are still at the end when a retry succeeds, the chapter is marked read without another scroll.

At the end of a chapter from a source, Renkan checks any downloaded pages you skipped. It never asks the source for pages just to finish the chapter. If a page is still unchecked and the chapter isn't fully downloaded, Renkan offers **Mark as read** over the pages. Choosing it does what **Mark as read** in the library does, also for a title you only browsed or removed, which stays out of the library. You can ignore it and read on. **Not now** uncovers the page until you leave the end and reach it again. It also goes away when you leave the end, and opening a chapter at its end does not show it until you move. If the chapter's pages were replaced or its progress started over meanwhile, Renkan marks nothing and says so. **Retry** downloads the pages that failed again, and the chapter then completes by itself if every other page was read in this visit.

Before a PNG page counts towards finishing a chapter, Renkan checks its whole compressed image data: every chunk checksum, a single complete zlib stream with a valid checksum, the exact number of rows for its size and interlacing, and valid row filters. Zero bytes after the stream in its last data chunk are accepted as padding, which some encoders write. Any other data after the stream, such as a second stream or a later data chunk that is not empty, fails the page, and Renkan never decompresses it. A page larger than the image size limits fails before any of its data is decompressed. A page that fails this check shows a message, although adding it to the library succeeded. JPEG and WebP pages get the structural checks made when they are added and must decode, but Renkan does not validate their compressed data in full, so a damaged area inside one can still count. Android's WebP decoder fills rows it has no data for and reports success. Renkan therefore also decodes the last rows of a WebP page before any part of it counts, which failed for every shortened file in tests on Android 8.0 and Android 16. That finds missing data, not every kind of damage.

A chapter stays read when you read it again or leave it, and Renkan does not check its pages again when you reach its end. When you return to the library, it shows whether the chapter is read as its saved progress records. Reading progress is kept per start of reading: **Mark as unread** starts a chapter's progress over, clearing its place, while keeping the record that it was read before. If progress starts over while a chapter is open or still opening, Renkan stops saving its place and says so, separately from a chapter that changed. In a chapter from a file or folder, a skipped page that cannot be decoded beside the pages on screen within the decoded-pixel limit leaves the chapter unread and says it is too large to show, while Renkan checks the other skipped pages. A page too large to show offers **Retry**, which may succeed once fewer pixels are on screen, for example in a smaller window.

Reading uses fixed limits for the whole app, whichever chapter is open:

| Limit | Android | Desktop |
| --- | --- | --- |
| Pages open for decoding at once | 2 | 3 |
| Page files kept in memory | 48 MB in total, at most 32 MB per page | 96 MB in total, at most 64 MB per page |
| Decoded pixels, including work in progress | 64 MB | 128 MB |
| Recent covers of sources, kept small | 12 MB | Not used |

On a very large window, pages may be decoded at half the window's width or less, so that the visible part fits the decoded-pixel limit. Two pages side by side share the limit for what is visible, and each is decoded for its own width. With a page at a time, Renkan reads and decodes the pages on screen first, and starts on the screens before and after them only once they are drawn. A page whose decoding needs more memory than that limit, such as a very large interlaced PNG or progressive JPEG, shows a message instead. So does a large WebP page that is lossless or has transparency, because its decoder keeps the whole image: at 4 bytes a pixel, a lossless page of about 16 million pixels is too large on Android. On a computer that holds for every WebP page, and a lossless one needs the memory twice.

On a computer, all chapter windows share the decoded-pixel limit. When a window's pages can't fit beside what the others use, it gives back the memory its pages use and says “Waiting for image memory that other reader windows use. Close, minimize or shrink one of them.” It draws its pages once there is room. Reaching the end in a waiting window doesn’t finish the chapter until its pages are drawn again.

Renkan shows JPEG and WebP pages the way their EXIF orientation says, including turned and mirrored pages, and fits them by their turned size. It reads only the orientation in the first EXIF block, which in a JPEG must come before the image data, and shows a page as stored when the tag is missing, damaged or not one of the eight defined values. Renkan applies the orientation itself rather than relying on the platform's decoder. On Android, a turned or mirrored band is decoded as stored and then copied, so it takes twice the memory while it is made, which counts towards the decoded-pixel limit. In a library upgraded from an earlier version, a turned page is laid out at its stored shape until it is first read. **Rescan** records orientations for existing pages without changing their chapters or saved places.

### Organizing the library

Each edition and each chapter in the library has a **More actions** menu. Favorites, categories and removal apply to a whole edition, so two translations of a series stay separate. Bookmarks and read marks apply to one chapter.

- **Add to favorites** marks an edition as a favorite. The **Favorites** chip lists only favorites.
- **Categories…** changes which categories hold an edition. Each checkbox takes effect immediately. To manage categories, open **Categories**. Choose **Add category** and enter a name, or use **Rename**, **Hide**, **Unhide** or **Delete** on a category. When the library has less than 600 dp of width, find **Categories** in **Library menu**. At 600 dp or more, **Categories** appears at the top of the library. Names ignore the case of the letters A to Z, so two categories cannot differ only by those. Other letters, such as É and é, count as different. Deleting a category keeps its editions.
- An edition in a hidden category is left out of **All**, **Favorites** and recent reading, even if it also belongs to an open category. Choosing that open category lists local and source editions without an imported origin. For an imported edition, choose a hidden category it belongs to. **Show hidden categories** adds the hidden categories' chips and includes their editions in recent reading.
- **Bookmark** marks a chapter. **Remove bookmark** clears the mark.
- **Mark as read** records the chapter as read and keeps its saved place. **Mark as unread** starts its progress over, as described in [Finishing a chapter](#finishing-a-chapter). The chapter's bookmark, its recent reading entry and the other editions' chapters stay as they were. If the chapter changed after the library last showed it, Renkan marks nothing and asks you to try again.

**History** lists up to 50 chapters outside hidden categories, most recent first, each with how long ago you last read it. With **Show hidden categories**, it lists up to 50 chapters from all categories. Choose a connected chapter to open it. Dates ahead of the device clock say **Future date**. When at least 840 dp remains beside the navigation rail, **Library** also shows this list beside the editions under **Recently read**.

Renkan records a reading date when it saves your place, including when you choose a layout, or when you finish a chapter. Opening, resizing, restoring or marking a chapter leaves its reading date unchanged. This also applies when you open it with **Previous chapter** or **Next chapter**.

After an upgrade, a chapter can appear in **History** without you reading it again. If Renkan has no reading date of its own for that chapter, it uses the date already stored from a backup.

For titles already stored from a backup, **Not connected** means the backup supplied no pages. **Clear imported reading** dismisses the other app’s read flag and page hint together. The bookmark and reading date stay. **Outside the library** lists imported titles that were never added, including those with no history. Choose **Show hidden categories** and a hidden category to see its titles there. You can turn **Show hidden categories** off while the list loads. Each time you open **Removed**, choose **Show hidden titles** separately to see hidden editions. Check the counts before unhiding or deleting a category. A title stays hidden while any other hidden category holds it.

On Android, choose **Link to its source** in the title’s **More actions** menu or its details under **Outside the library**. For the first link, the option appears only when at least one source is ready. Choose one. Later links in that collection use the same source, and the option appears only while that source is ready. Titles imported from files on the other device can’t link to a source.

Find the title yourself by browsing or searching. In **Link to source?**, check the title, source, collection number and first import date. Review how many chapters match, how many are new and how many the source doesn’t list, then choose **Link it**. A link can’t be undone. Later imports leave the title alone. The **Linked** header shows that the other app’s reading claims stay on the same chapters.

**Remove from library** takes an edition out of the editions, recent reading and **Rescan**. It never deletes files: Renkan keeps access to them, along with the edition's progress, bookmarks, categories and favorite mark. The message that confirms the removal offers **Undo**. To restore an edition later, even after a restart, open **Removed** and choose **Restore**. When the library has less than 600 dp of width, find **Removed** in **Library menu**. At 600 dp or more, **Removed** appears at the top of the library. Adding the same file or folder again also restores the edition, with its chapter IDs and reading data. A folder whose files belong partly to a removed edition and partly to another edition is refused, as for any two series. While an add, **Rescan** or **Relink** runs, removing, **Undo** and **Restore** are unavailable, and Renkan says so if one is asked for anyway. Adding, **Rescan** and **Relink**, in the library and in an open chapter, are unavailable from the moment you remove or restore an edition until every removal and restore you asked for has finished. Other changes in this section apply while an add, **Rescan** or **Relink** runs. Their messages appear under the running action and stay, after the action's own message, once it ends. A long message shows its first lines with **Show all**, which opens the full text.

### Recovering access

**Rescan** checks the contents of each chapter, even if the provider reports no file size. If Renkan cannot open a chapter, it keeps the library entry and offers **Relink**. Choose the new file or folder. Renkan asks for confirmation if the pages differ or it cannot verify a match. Chapters with unreadable page contents show **Not fully checked**.

Renkan usually skips unreadable chapters. If skipping a chapter would split a series, the entire import stops. Repair the named chapter or use **Rescan** and **Relink**, then add the folder again.

On desktop, Renkan can detect a missing chapter by its saved path directly inside the selected folder. A missing chapter in the same series does not block adding the others. Android document IDs do not reliably identify the parent of a missing file, so Android checks only entries the provider lists.

If the library database cannot be opened, the add buttons stay disabled. This can happen when a newer version of Renkan wrote the database. Opening the library upgrades its database in place, keeping every chapter and its reading progress. A database upgraded this way, including one upgraded to record read chapters, to organize the library, to record page orientations and reading layouts, to keep extension repositories, to keep extensions, to keep sources, or to keep saved searches, cannot be opened by an earlier version of Renkan.

## Extension repositories

On Android, **Extension repositories** under **Browse** lists the repositories you added. A repository publishes a list of extensions for reading from online sources. Renkan can show these lists and install extensions from them. [Sources](#sources) describes which of them it can read from.

- **Add repository** takes the `https://` address of a repository's index file. Renkan contacts a repository only when you add it, choose **Refresh**, **Install** or **Update**, or allow something it asked. Renkan keeps up to 100 repositories.
- Each repository shows where it comes from, when it was last refreshed and how many extensions and sources it lists. If a refresh fails, the repository says why and keeps its last list, which stays available offline and after a restart. **Cancel refresh** stops a refresh.
- Repositories refresh independently, so a slow one does not hold up the others. Up to eight refresh at once, and each gives up after a minute if it doesn't have the whole list by then.
- If a repository sends Renkan to another server, or keeps its list on one, Renkan names that server and asks first. It also asks before accepting a list that states a different signing key. Renkan does not follow an address on your device or local network unless the repository itself is there.
- **Show extensions** lists what the repository published: each extension's package, version, languages and content, and each source's ID, address, mirrors and notice. Only extensions declared safe are listed until you choose other content. **Languages** limits the list. Both choices apply to every repository. An extension this version of Renkan cannot use says why.
- **Turn off** keeps a repository and its last list, but neither refreshes nor shows the list. **Remove** deletes the repository and its list. Neither changes your library. Extensions installed from a repository cannot be used while it is off, and after it was removed only once you install them again.

### Extensions

- **Install** downloads an extension of at most 4 MiB and checks its signature, name and version against the repository's list. If the file is on another server, Renkan names that server and asks first.
- When approval is needed, review the repository, package, version, format and signing key. Renkan explains why it asks, shows the package's content warning and compares the listed sources with those the installed version last provided, when known. **Approve and try** starts the trial. **Cancel** declines without starting it.
- Renkan first tries an approved version in a separate process that cannot reach your library, files or network. The version becomes active only if it starts within 30 seconds. **Cancel installation** stops the download or the trial.
- An extension must be signed with APK signature scheme 2, alone or with later schemes, so that the signature covers the whole file. It may expand to at most 32 MiB.
- Renkan provides version 1.6 of the library extensions are built against. One that needs a part Renkan does not have is reported as incompatible.
- **Update** appears when the repository lists a newer version. If the update fails, the installed version stays as it was.
- If Renkan stops during a trial, it says so on the next start and does not try that version again unless you ask. It doesn't report an interrupted check of the installed Keiyoushi Runtime, because the Runtime may only have run beside an extension. If the file of the active version is damaged, Renkan goes back to the version before it, if it has one it can still use. Otherwise it asks you to install the extension again. **Install again** repairs a damaged file with the same version, and tries that version like any other.
- If Renkan can't read an extension's file when it starts, it keeps every version and does not use the extension until you restart Renkan or install the extension again. If the file can't be read during **Check now**, Renkan says so and you can check again.
- **Your extensions**, below the repositories, also lists extensions no repository offers any more. **Remove extension** stops Renkan using one. Renkan deletes the files of every version it kept on its next start.

Extensions are Renkan's own copies. They do not appear among the apps in Android's settings.

To try repositories without a public server, use the `fixture` build. It installs beside the app and also accepts `http://` addresses on the device itself. Forward the port to the device, then serve a folder containing an index. The server runs until you stop it:

```sh
./gradlew :androidApp:installFixture
adb reverse tcp:8080 tcp:8080
python3 -m http.server 8080 --bind 127.0.0.1 --directory /path/to/folder
```

Then add `http://127.0.0.1:8080/index.pb`. Other builds accept only `https://`.

A version of an extension becomes active only if it creates exactly the sources its index lists, with the same IDs and languages. To try an extension that uses the Keiyoushi Runtime, also add an index that lists `keiyoushi.runtime`, install it, and choose **Check now** on the extension.

## Sources

On desktop, a title restored from an Android backup can show its source and reading history. The backup contains no pages. You can link a local file or folder to an eligible chapter, or read a complete download already on this device. Desktop cannot fetch missing pages, check for new chapters or replace a deleted download. History and the reader offer only chapters you can open without the source.

On Android, **Sources** under **Browse** sets up your own Komga server, or a website, read through its extension. Some extensions cannot be set up or fail while reading, as [below](#what-website-sources-cannot-do). Renkan contacts a source when you browse it, check for new chapters, download chapters or read pages you haven't downloaded.

**Sources** groups the list by what you can do with each source. **Your sources** lists the sources you set up that are ready to use. Choose **Browse** beside the server address or the sites you allowed. A source you can't use now appears under **Unsupported**, **Permission denied** or **Unavailable**, which explains why and what to do next. **Unsupported** means Renkan can't run it here yet, such as an extension that uses the Keiyoushi Runtime. **Permission denied** means something has to be allowed first, such as an extension installed from another repository. **Unavailable** covers the rest, such as a source that is off or whose extension is missing. You may see **Turn on**, **Change key**, **Sign out** or **Use the installed extension…**. **Set up a source** lists what your installed extensions offer. Choose **Set up** on a row marked **Your server** or **Website**.

- For a Komga server, **Set up** takes the server's `https://` address and an API key, which you create in your account settings on the server. Renkan keeps the key on the device, encrypted, and adds it to requests itself, without giving it to the extension. The extension reaches no address but that server. **Change key** replaces it with another key of the same account. If the key can't be saved during setup, the source stays and asks for it again.
- The extension offers several sources. Use another one for a second account. Each has its own library entries and reading progress, even for the same title.
- Renkan sets up sources only of the version its repository lists. When the repository lists a newer one, **Sources** asks you to update the extension first. Sources you set up before stay as they are.
- **Search all sources** asks each source in turn when you choose **Search**, and lists what it found in one list, under each source's name. **Show more from** a source asks it for its next page. One that fails says why. Choose **Ask** it **again** unless trying again can't help, as for a source that can't be searched or can't run on this device. Enter or share a link to a series on a Komga server you set up to open that title. Renkan asks no source about other links.
- **Browse** lists titles by popularity or date, or those your search finds. A title without a cover keeps the cover's space, so the list stays aligned. In **Filters**, collapse or expand groups and open a filter to pick from its choices. Repeated names are numbered. Choose **Search with these** to run the search, then **Save this search…** to keep its text and filters for that source. Pick a name under **Saved searches** to run it again. If a choice is no longer offered, choose a replacement or use **Reset** to clear the filters. If the filters can't be loaded, Renkan says why. **Load the filters again** appears only when trying again can help, so a source that doesn't support filters just says so. When the source needs a site you haven't allowed, **Sites…** in **Filters** lets you allow it. If a source takes too long, the titles already shown stay and **Try again** asks for the rest. Choose a title to see its source, cover, details and chapters. Use **Show the whole description** to expand a long description and **Show less** to collapse it. Choose **Read** on a chapter to open it without adding the title to the library. Chapters you read appear under **History**. **Add to library** keeps the progress you already have. If the library has an edition with that title, Renkan asks before adding another.
- When a source title matches an imported title, choose an imported title to review its collection, first import date and chapter counts before confirming the link. Choose **Keep them apart** to store a separate edition. **Close** leaves the choice open. **Read** and **Add to library** ask again before storing anything. If the source stops being ready before anything is stored, the choice is dropped and asked again once it is ready. If you link through **Read**, the selected chapter opens after confirmation. Linking through **Add to library** keeps the imported title’s membership unchanged. If it isn’t in your library yet, choose **Add to library** in **Outside the library**.
- A title shows its cover and the details its source gives. Renkan stores neither.
- **Check for new chapters** in an edition's **More actions** menu asks its source right away. On Android, background checks are off by default. To turn them on, open **More**, choose **Settings** and turn on **Scheduled refresh**. It starts with a daily check. Choose **Refresh interval** to change how often it runs.
- Renkan keeps each chapter's page count and your place. It reads downloaded pages from the device and asks the source for the rest. If the server or website is unavailable, the reader says why it cannot show a page and offers **Retry** when another try can help. A source Renkan can't run on this device, one whose extension uses the Keiyoushi Runtime, a device that denied permission to start it, or a source that lacks what the chapter needs shows only its explanation, and **Back to library** leaves it. Anything else, such as a timeout, a server failure, an image address that expired or a source that was unavailable for a moment, still offers **Retry**, which opens the chapter at your place. After a page fails to arrive or arrives damaged, Renkan asks the source for the chapter's pages again, so the next try uses fresh addresses.
- If a chapter's images differ from those you read before, Renkan does not show them until you choose **Use new pages**. The chapter then starts again from its first page.
- **Turn off** stops Renkan asking a source. What you added from it stays. A source cannot be deleted yet.
- **Sources** says when a source's extension is not installed, its repository is off or removed, or the extension's file is damaged or could not be read. If its repository is off, turn it on again. If its file could not be read, restarting Renkan may be enough. Otherwise install the extension again from a repository that lists it. If that is another repository or one you added again, or the extension has another signer, Renkan asks before it connects the source to it, and connecting also turns the source on. Otherwise a source that is off still needs **Turn on**. A source can't be set up while its extension can't be used.
- The library says under an edition's name when its source can't be used, and why. Its chapters, bookmarks and reading progress stay as they are.
- If the file of an extension is found damaged while a source already runs, what it is doing goes on. Renkan checks the file again before it next starts the extension.

Filters that an extension loads from its server may be missing, because extensions have no place to keep files. With the Komga extension, these are its libraries, genres, writers and publishers.

### Downloading chapters

Open an edition from a source in **Library**. Tap a chapter title or press Enter to read it. To select it for download, use the download icon beside the chapter or hold down the title. Tick any other chapters you want and choose **Download selected**. Back clears the selection first.

The download arrow beside the edition offers **Select chapters** and the next 1, 5 or 10 unread chapters. Renkan starts with the earliest unread chapter the source still lists, even if you've read later ones. It skips chapters already downloaded or in the queue. Each translation counts separately.

Check the source, sign-in status and how many chapters the queue will add. Choose **Download** or **Download signed out**. If the account or count changes, check the updated details and confirm again.

Open **More**, choose **Settings** and look under **Downloads**. On Android, **Download on unmetered networks only** is on by default. **Pause downloads** holds every queued download on this device, including any you add later, until you turn it off.

Open **Download queue** under **More** or use the arrow in the library's top bar to see how many chapters are queued, running, paused, waiting or failed. Drag the handle beside a chapter to move it within its source. **More actions** lets you move, pause or cancel a download, or **Retry** after repeated failures. If the whole queue stops, the screen says why.

**Pause all** pauses individual requests already in the queue. **Resume all** puts those requests back in the queue, along with any you paused one at a time. It doesn't turn off **Pause downloads**.

On Android, downloads keep going when you leave this screen or switch to another app. If Android interrupts a download, Renkan keeps the pages it has saved and resumes at the first missing page.

The download notification shows how many chapters are left and tells you if you need to take action. Android 14 and later show downloads you start in the app as user-initiated transfers. Renkan doesn't ask for notification permission yet.

If notifications are off for Renkan or its Downloads channel, downloads still run and the queue shows **Download notifications are off**. Choose **Open settings** to turn notifications on. Renkan checks again when you return. You can mute library refresh notices separately.

A chapter marked **Downloaded** opens without its source, even if the source no longer lists it. A chapter marked **Partly downloaded** still needs the source for the missing pages.

Under **More**, open **Download storage** to see how much space downloads use in total and per title, and which rule is active.

Choose **Keep** to protect a copy. **Stop keeping** can release it immediately. To remove an unprotected copy yourself, choose **Delete**, then **Delete download**. Your reading progress stays.

**Release completed downloads** is **Off** by default. **After a delay** releases completed chapters after the number of days you set. **Keep last per title** keeps the last few completed chapters in chapter order. You choose how many. Choose **Preview** to see which copies Renkan would release now, then **Apply rule**.

These rules never release partial or kept copies, or chapters that are bookmarked, unread or open. If you reopen a completed chapter to reread it, it stays protected until you choose **Mark as unread**.

If you choose **Use new pages**, Renkan can release the earlier copy once the new download finishes, even with the rule set to **Off**. Choose **Keep** first to save the earlier copy.

### Websites

- For a website, **Set up** names the sites that the repository lists for the source. Only its first address is chosen beforehand. The extension reaches no other site until you allow it. Each approval is for one address, with its scheme, host and port, and not for a whole domain.
- When a source asks for another site, such as the one that has its images, Renkan refuses the request and says so. On a title screen, scroll to the top to find the message and **Sites…** above the title details. On Android and iOS, the title also offers a screen reader the refusal as an announcement once, wherever the list is scrolled, and again only when the source asks for a site it hadn't asked for yet. When the pinned message above the list already says a site needs approval, it takes the place of that announcement. The desktop app doesn't pass that announcement on to screen readers, so there the message is found where it is shown. Allow the site there or under **Sites…** in **Sources**, then try again. Setting up one website can take several approvals. Removing a site closes what you have open from that source. Renkan then sends that site nothing, but keeps its sign-in cookies, encrypted, until you choose **Sign out** or sign in again.
- Renkan offers no site that is given as an IP address or a local name, or that uses plain `http://`. It also refuses a name that leads to your device or local network, unless the device uses a proxy, which then looks the name up.
- When a source fails, Renkan says a site needs approval only if it refused a request to that site. It asks you to sign in again only if the site requested it or Renkan couldn't read your saved sign-in. If several requests from the same source overlap, the message can apply to another request that was in progress at the same time.
- **Sign in…** shows the website's own page. It shows only sites you allowed, and the window names the one on show. Choose **Done** when you are signed in. Renkan then keeps the site's cookies on the device, encrypted, and adds them to requests itself, without giving them to the extension. If you leave the page without **Done**, Renkan stores no sign-in. What you already sent to the site stays with the site.
- Allowing sites limits what the extension asks for, not what a website does on its own sign-in page. A site can send what you enter there on to another site before Android lets Renkan stop it. Renkan then hides that page and goes back. The sign-in window says so above the page, so check the site it names before you enter anything.
- If a website sends you to another site to sign in, that site must be allowed too. Renkan offers to allow it only when the source itself asks for it, so you cannot sign in to some websites.
- Renkan deletes everything the sign-in page stored on the device before and after each use. A web view that is too old for that shows no page: update Android System WebView or Chrome in your app store, then try again. You can go on reading without signing in.
- If the app ends while the sign-in page is open, Renkan stores no sign-in and removes what the page kept the next time it starts.
- A website that no longer accepts how you are signed in offers **Sign in again…**. **Sign out** deletes the cookies. Each source has its own.
- When a website ends your sign-in by itself, Renkan says so once and shows the source signed out. What you were browsing there goes: the source lists its popular titles again as you are now, a title you had open closes, and a title you opened from a search of all sources goes back to that search, without the source's results. Renkan does not link a title it found before the sign-in ended.
- A website you allowed can learn what you search for and read there, and can tell the extension who is signed in.

### What website sources cannot do

- A source that shows pages in a web view of its own, solves a website's automated check, or needs the QuickJs library fails with a message. So does one that keeps data of its own with a chapter.
- Extensions that use the Keiyoushi Runtime can be installed but not set up. A source whose extension starts to use it with an update stops working. **Sources** and the library say why, before anything is asked of it.
- The settings of an extension are not shown and keep their defaults.

To try a source without a public server, use the `fixture` build described above. It accepts `http://` addresses on the device itself for sources too. Forward the server's port with `adb reverse`.

## Storage and permissions

| Platform | Library location | File access |
| --- | --- | --- |
| Android | `library.db` in the app's no-backup directory | Renkan uses the network permission only for extension repositories, the extensions you install, the sources you set up and the pages you sign in on. Extension packages are in `extensions`, and the encrypted keys and sign-in cookies of sources in `source-keys`. The system picker grants read access to selected documents and folders. Renkan releases a grant when no chapter needs it. Archives that cannot be read in place use a temporary copy in `staging`. Reading such a chapter copies it when the first page is read and reuses the copy for the pages that follow. If reading a page is interrupted, the copy is deleted and the next page read copies the archive again. Pages kept in files while reading go to `pages`. A backup you check is copied to `backups` while it is read. It is read with the access that came with your choice, and Renkan keeps none. |
| macOS | `~/Library/Application Support/Renkan/library.db` | The unsandboxed app reads selected paths directly. It checks the folder identity before and after opening each page. |
| Windows | `%LOCALAPPDATA%\Renkan\library.db` | The Swing chooser selects folders. If Java provides no file identity, the app cannot distinguish a replacement directory at the same path. |
| Linux | `$XDG_DATA_HOME/renkan/library.db` or `~/.local/share/renkan/library.db` | Where supported, the app opens pages relative to the directory handle it used for listing. |

Only one Renkan process can open a library at a time. It keeps the library until it quits, however many of its windows are open. If Renkan says the library is already open, use your app switcher to find the Renkan that has it. If it cannot open the library folder, check that you can read and write the folder above for your platform, then open Renkan again. Leave `library.lock` in place even after a crash. Quit older versions before upgrading.

On desktop, pages kept in files while reading go to `pages` next to `library.db`, the copy of a backup you check goes to `backups` while it is read, and a Mihon, Komikku or Aidoku export is written and checked in `export-staging` before it is copied to the folder you chose. Desktop pages are decoded with the Java runtime's image readers, so the packaged runtime must include the `java.desktop` module, which the default Compose packaging already does.

Desktop imports check that each page is still a regular file immediately before opening it. These checks reduce the risk of a file or directory changing between inspection and use. A replacement can still occur in that interval. If a saved path now goes through a symbolic link, use **Relink** to choose the intended location.

## iOS

The Kotlin/Native tests run on an iOS simulator. By default, the Kotlin Gradle plugin picks Xcode's default test device and starts it only for the duration of the test run. To use a particular simulator, pass its name or UDID:

```sh
xcrun simctl list devices available
./gradlew :shared:iosSimulatorArm64Test -Prenkan.iosSimulator=<UDID>
```

Results are written to `shared/build/test-results/iosSimulatorArm64Test/`.

The Xcode project builds the shared code as a static framework through a Gradle build phase. Xcode runs that phase with the `java` it finds, so either install a JDK 21 that `/usr/libexec/java_home` can locate, or start Xcode or `xcodebuild` from a shell with `JAVA_HOME` set. The iOS build does not need the Android SDK.

To build the app for the simulator without a signing identity:

```sh
xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp -configuration Debug \
  -destination 'generic/platform=iOS Simulator' -derivedDataPath iosApp/build \
  CODE_SIGNING_ALLOWED=NO build
```

Choose an available simulator from the list above. Replace `<UDID>` with its identifier to boot it, install the app and launch Renkan.

```sh
xcrun simctl bootstatus <UDID> -b
open -a Simulator
xcrun simctl install <UDID> iosApp/build/Build/Products/Debug-iphonesimulator/Renkan.app
xcrun simctl launch <UDID> app.renkan
```

You can also open `iosApp/iosApp.xcodeproj` in Xcode, select the shared `iosApp` scheme and an iPhone or iPad simulator, and run it. Running on a physical device needs your own development team under Signing & Capabilities.

## Continuous integration

Each pull request, each merge queue group and each push to `main` run the CI workflow. Its Linux job always runs; it calls the Apple and Windows workflows for every merge queue group and push to `main`, and for a pull request whose changes can affect them, which `.github/scripts/select_jobs.py` decides from the merge of the pull request into its base:

| Jobs | Runner | Checks | Run on a pull request that changes |
| --- | --- | --- | --- |
| Build and test | Linux | Shared tests on the JVM and the Android host, Android lint for `shared` and `androidApp`, the Android debug APK, the desktop JAR, and the paths and names used in the CodeRabbit documents | Anything |
| Apple | macOS | Shared tests on an iOS simulator, a simulator build of the iOS app and a launch check | `shared` other than its JVM and Android source sets, `iosApp`, Gradle files including the app build scripts, `.gitattributes`, `ci.yml`, `apple.yml`, the test report script or the selection script |
| Windows | Windows | Shared JVM tests in two shards, and an upgrade between two MSIs that differ only in version, described below | `shared`, `desktopApp`, Gradle files including the app build scripts, `.gitattributes`, `ci.yml`, `windows.yml`, its scripts, the shard list, the skip list, the test report script or the selection script |

The **Required checks** job always reports. It passes only when every job passed, or was skipped because the pull request does not need it, and fails when a job failed, was cancelled, was abandoned or was skipped although it was needed. GitHub documents `success`, `failure`, `cancelled` and `skipped` as the results a needed job can have, but it also gives `abandoned` for a called workflow, such as Apple, whose job no runner took, as in CI run 53175910346. With `.github/scripts/check_test_shards.py` it also checks the JVM test results. Every test that skips itself through an assumption, on Linux or in the Windows shards, must be listed with the reason in `.github/jvm-test-skips.txt`, and every test listed there must skip, so a new skip fails until someone lists it and an entry that runs again fails until someone removes it. Every class the shard list names must exist, and when Windows ran, its two shards together must have run every test of the Linux run exactly once. The first shard runs the classes `.github/windows-jvm-test-shard.txt` lists, through `-Prenkan.jvmTestOnly`, and the second every other class, through `-Prenkan.jvmTestExcept`, so a new class runs in the second shard until someone lists it to rebalance them. A newer push to a pull request cancels its older run; every push to `main` runs to the end in its own group. Required checks reads the needed jobs' results in one step, which fails only on its own errors, such as a missing `jq` or a result or job selection that is not exactly one of those five results or `true` or `false`, which it names with the value, and fails in the next step, **Fail because a needed job did not pass**, when one did not. `.github/workflows/apple-rerun.yml` reruns the failed jobs of a CI, Apple or Desktop release run once when every unsuccessful job is one no hosted runner took: cancelled with no steps and no runner, and annotated "The job was not acquired by Runner of type hosted". `.github/scripts/rerun_unstarted.py` makes that decision. It leaves out Required checks only in a CI run with exactly one such job, whose one failed step is the one that fails because a needed job did not pass, and only when the `ci.yml` the run used is byte for byte the default branch's. A `ci.yml` that differs takes away only that exemption: in a pull request that changes `ci.yml`, a run whose Required checks failed because a needed job did not pass is not rerun, but a run whose Required checks job is itself one no runner took, or that has none, is still judged job by job. It reruns nothing when a job started and failed, was cancelled or timed out, or when the run is not a finished, failed first attempt, both when it is first read and just before the rerun. A pull request run must name exactly one pull request, through the run's pull request list and the `refs/pull/<number>/merge` refs of the workflows in this repository's `.github/workflows` that it calls. It is rerun only while that pull request is the one open pull request from its branch and still has the head the run tested, because the rerun would test the old head and cancel the newer run. A merge queue run is never rerun, since the repository belongs to a personal account and has no merge queue; that rule should be revisited if one is set up. When gh cannot read an answer or refuses the rerun, the workflow fails with the reason and reruns nothing. The workflow runs the default branch's copy of itself and of the script, so a change to either takes effect only once it is on `main`.

Every test job uploads its JUnit results, passing or not, and `.github/scripts/report_tests.py` lists each failed test in the job summary with the file and line the failure points at and a `./gradlew … --tests` command that runs that test alone. When two source sets have a file of that name, it names the one the failed task runs. Kotlin/Native failures name no line, so a simulator failure names only the test's file. A results file that is not whole XML, as a test JVM that died while writing leaves, is named in the summary and the other files still report. The summary also gives the job's time against the budget in its `TIME_BUDGET_MINUTES`, which is reported and never fails the job. Linux runs its tests with `--continue` and runs Android lint even when tests failed, as long as every failed task was a test task, as `.github/scripts/check_compiled.py` decides, so one run reports every failing test task and any lint error.

Every Gradle job uses the enhanced cache provider of `gradle/actions/setup-gradle`, which stops the Gradle daemons before it saves, so Windows can save too. Only runs on `main` save the cache; pull requests, tags and other branches restore it without writing. Once the repository has a `GRADLE_ENCRYPTION_KEY` secret (`openssl rand -base64 16`), the cache also keeps Gradle's configuration cache, encrypted with that key. Without the secret the jobs run the same and only rebuild the configuration. The Apple job also keeps `~/.konan`, the Kotlin/Native compiler and the compiled caches of the libraries it links, under a key made of the runner's OS and architecture, the Kotlin version, the Xcode build version and a hash of `gradle/libs.versions.toml`. A push to `main` that finds no entry with that key starts from an empty `~/.konan` and saves it, so caches of older library versions are not carried forward. Pull requests only restore it, from the same key or else the newest entry for that OS, architecture, Kotlin and Xcode.

The Windows workflow builds an MSI at version 1.0.0 and one at 1.0.1 from the same commit, and writes the SHA-256 of each, the commit and the runner's Windows version and architecture to the job summary. It checks that each MSI installs for the current user: its Property table sets no `ALLUSERS`, the Word Count in its summary information says it needs no elevation, and its Manufacturer is Renkan. It then:

1. Installs 1.0.0, opens it on a new library, and checks that the library has the current schema version.
2. Replaces that library with the frozen version 23 library of `LibraryMigrationTest`, which `:shared:writeLibraryUpgradeFixture` writes, and opens 1.0.0 on it.
3. Installs 1.0.1 over 1.0.0 and checks that Windows Installer and Installed apps list only 1.0.1, then opens 1.0.1 on the library through its Start menu shortcut.
4. Uninstalls 1.0.1 and checks that nothing named Renkan is installed, that the app and its Start menu group are gone, and that the library file is unchanged.

After each install it checks that Windows Installer has the product installed for the current user in `%LOCALAPPDATA%\RenkanApp` (assignment type 0), its Installed apps entry has its product code and version, the Start menu's Renkan group holds only a Renkan shortcut that leads to that `Renkan.exe`, and nothing named Renkan is in Program Files, the Start menu for all users or on a desktop.

Each launch checks that the app accepted the library and that closing its window quits with exit code 0 and frees `library.lock`. The app takes the lock on `offline\owner.lock` when its window shows, and only after the library opened and passed its checks and any upgrade, so the job waits until another process holds that lock and then checks that `library.db` is open too. The file being open isn't enough by itself, because the app opens it before checking it. The app takes that lock before it settles its downloads against the files it finds, so each launch then copies the library as a plain file, without SQLite's locks, and waits until the copy shows the settled state: no download left being deleted, and a file of the recorded size for every kept page. Only then does it close the window, and it fails if the app lets go of the lock first. After each launch on the version 23 library, `.github/scripts/check_library_upgrade.py` checks that it has the current schema version, the same tables and indexes as the new library, SQLite's integrity and foreign key checks pass, and every row of the version 23 library is still there. Downloaded chapters are the exception: the app settles them against the files it finds when its window shows, so a page whose file is missing and a download that was being deleted may go, and a kept download's state may change, but no row may appear and no other download may go. It also checks that 1.0.1 leaves the library exactly as 1.0.0 left it. The job uploads the installer logs, the library snapshots and a capture of each window. The launch on a new library fails if its window can't be captured or doesn't show Renkan's background and logo. The other captures are best effort: a failed one only warns.

The workflow does not show:

- That Renkan installs and runs for a standard user. The job checks that the MSI asks for no elevation and installs for the current user, but the runner installs and runs it as an administrator.
- That it installs and runs on a clean computer. The runner image has its own JDK and other tools.
- What Microsoft Defender and SmartScreen do with an MSI downloaded from a release. The runner installs a file it built, quietly.
- An upgrade from an MSI that an earlier commit built. Both MSIs come from the same commit, so only the installer's upgrade and the library's schema upgrade are tested.
- What the window shows. The job reads no text in it, so a message in the window is seen only in the uploaded captures.

The Apple and Windows workflows can also be started manually from the Actions tab. A pushed `v*` tag runs the Desktop release workflow, described under [Releases](#releases).

### Checking the installed macOS app

No hosted workflow installs the macOS app, because hosted macOS runners are scarce. Before a release, run the same install and upgrade check as the Windows workflow on a Mac with a logged-in desktop:

```sh
tools/desktop/macos-installed-check.sh
```

It packages a DMG at version 1.0.0 and one at 1.0.1 from the checked-out commit, and writes the frozen version 23 library with `:shared:writeLibraryUpgradeFixture`. Before any launch it checks that this library has schema version 23 and Renkan's application ID, passes SQLite's integrity check, and holds as many rows in each table as the frozen library and each of its download cases, so an empty or unrelated file cannot pass as an upgrade. It prints the commit, the macOS version and architecture, the build JDK and the SHA-256 of each DMG. It then:

1. Mounts the 1.0.0 DMG and checks that its app is 1.0.0, built for this Mac, ad-hoc signed and sound under `codesign --verify --deep --strict`, and carries its own Java runtime. It records whether Gatekeeper rejects it. It copies the app into a scratch `Applications` folder and checks the copy the same way.
2. Opens 1.0.0 on a new library and checks that it has the current schema version.
3. Replaces that library with the version 23 library, opens 1.0.0 on it and checks the upgrade as the Windows workflow does.
4. Replaces the app with 1.0.1, checks that `library.db` did not change, opens 1.0.1 on the library and checks that it leaves the library exactly as 1.0.0 left it.

Each launch starts the app's own launcher with a scratch home, through `-Duser.home` in `JAVA_TOOL_OPTIONS`, and without `JAVA_HOME` or any JDK on `PATH`. It waits for a window on screen, activating the app as a click on its Dock icon does while none is, which can switch Spaces. It sends every event to the launched process by its PID, never to the app's path, because an event to a path that Launch Services does not see running starts another copy with the real home, and it fails if another copy of the scratch app runs. It checks that the process runs on the Java runtime inside the app, and checks that the app accepted the library: the launched process itself holds `library.lock` and `offline/owner.lock` and has `library.db` open, and its downloads have settled in a copy of the library taken while it runs. It reports that copy's check as preliminary, because the check of the closed library after it quits decides the result. It then asks the app to quit with the Apple event that the Quit menu item sends, and checks that it exits with 0, frees both locks and leaves no rollback journal, and that the closed `library.db` itself is settled. The library checks are `.github/scripts/check_library_upgrade.py`, which the Windows workflow uses too. `tools/desktop/macos_installed_check.py` asks who holds each lock with `fcntl`'s `F_GETLK`, which takes no lock, copies the library while the app runs, and lists the real library folder.

Everything the check writes goes to `build/macos-installed-check/`: the log, the library snapshots, the app's output and, when the app running the check has the Screen Recording permission, a capture of each window. Without the permission it only warns. Before the build it lists every entry under the real library folder, `~/Library/Application Support/Renkan`, with its mode, size, modification time and the SHA-256 of each file, or records that the folder is absent. It fails before the build if that folder or anything in it is a link, because the app opens and writes what a link leads to. It lists the folder again at the end, also when the check fails or its log stops taking output, and fails if anything differs, reporting that apart from any other failure. macOS itself still records the scratch app, for example in Launch Services. `RENKAN_GRADLE` replaces `tools/gradle.sh` as the command that runs Gradle, `RENKAN_UPGRADE_FIXTURE` names a version 23 library to use instead of writing one, and `RENKAN_LIBRARY_CHECKER` names another copy of the checker. The helper's tests need no app: `python3 -B -m unittest tools/desktop/test_macos_installed_check.py`.

The check does not show:

- That Gatekeeper lets a person open the app. The scratch copy is not quarantined, so macOS never asks.
- That the app runs on a Mac without a JDK. The app runs on its own runtime, but the Mac that runs the check has a JDK installed.
- That it runs for another user account, or from `/Applications`.
- An upgrade from a DMG that an earlier commit built. Both DMGs come from the same commit.
- What the window shows. It checks only that the app shows a window, and reads nothing in any capture.

### Checking the installed macOS app by hand

These checks need a person in front of the app. Use a DMG built from the release commit, downloaded or copied so that it is quarantined, on a standard macOS user account with no library yet. Keep a folder with two CBZ chapters of one title, each with at least 20 pages, and, outside that folder, a CBZ chapter of another title.

1. **First launch.** Open the DMG, drag Renkan to Applications and open it. macOS says it cannot check the app. Open System Settings → Privacy & Security, choose **Open Anyway** for Renkan and confirm. Renkan opens on an empty library. Quit it and open it again: it opens without asking.
2. **Picker.** Choose **Add CBZ file** and add the other title's chapter, then **Add folder** and add the folder. The folder is one edition with both chapters of the first title, and the other title is separate.
3. **Drops.** Drop one CBZ file from Finder on the library window, then one folder. Each is added as the picker adds it. Drop two files at once: Renkan says "Drop one file or folder at a time." and adds neither.
4. **Two reader windows.** Open both chapters of the first title. Each opens in its own window. In the first, scroll to page 8 and stop. In the second, choose **Reading mode** → **Single page** and turn to page 5.
   - Resize each window, and move it between displays if you have two. Each keeps its page.
   - Click between the windows and press Page Down in each. Only the front window moves, and it saves its new page. Turn the first back to page 8 and the second back to page 5.
   - In the first window, choose **Next chapter**. The second chapter's window comes forward, still at page 5, and the first window keeps its chapter.
   - Close the first window, quit Renkan with ⌘Q, and open it again from Applications. Open both chapters: the first opens at page 8 in a column and the second at page 5, one page at a time.
5. **Layout for a title.** Close every reader window, because opening a chapter that is open brings its window forward unchanged. Open the first title, then **More actions** → **Layout for this title…**, and choose **Two pages**, **Right to left**. Open each chapter: both open in that layout at their saved place, and close them again. Choose **Reset layout**: the chapters open in their own saved layouts again, and no place changed.
6. **Relink.** Quit Renkan, move one chapter's CBZ to another folder and open Renkan. Open the chapter: it offers **Relink**. Choose the moved file. The chapter opens at its saved page.
7. **Backups.** Open **More** → **Backups**, choose a folder, turn on encrypted copies and choose **Back up daily**. Save the recovery secret Renkan shows. Choose **Back up now**: a copy appears in the folder. Quit and open Renkan: the Keychain may ask once, and choosing **Always Allow** lets it read the secret.
8. **Restore.** Open **More** → **Check a backup** and choose a Mihon or Komikku backup. Review what it holds. For a fresh restore, use a new user account, or quit Renkan, move `~/Library/Application Support/Renkan` aside and open Renkan again. Choose the backup again, review it and confirm the fresh restore.
9. **Sources.** The desktop app lists no **Sources** or **Extension repositories**, because it has no sources yet. Before linking any file, open a title the restore added from a source: under its name it says "From a backup · " and the source's name, then "Not connected · This backup contains no pages.", and its menu offers no **Link to its source**. Its chapters offer no **Select chapters**. Then link a file to one restored chapter with **More actions** → **Link a file…**.
10. **Recovery.** Quit Renkan, move the library folder aside again and open Renkan, so the library is empty. Open **Backups** → **Recover a library**, choose the copy folder from step 7 and enter the recovery secret if it asks for it. Renkan recovers the titles and reading places, without access to files.

Record the macOS version, the Mac's architecture, the DMG's SHA-256 and the commit with the results.

## Releases

The Desktop release workflow builds the desktop installers and drafts a GitHub Release. See [ADR 0045](adr/0045-desktop-distribution-through-github-releases.md) for why releases ship this way.

| File | Built on | Signing |
| --- | --- | --- |
| `Renkan-<version>-macos-arm64.dmg` | macOS on Apple silicon | Ad-hoc, not notarized |
| `Renkan-<version>-macos-x86_64.dmg` | macOS on Intel | Ad-hoc, not notarized |
| `Renkan-<version>-windows-x64.msi` | Windows | None |
| `SHA256SUMS` | Linux, from the three files above | None |

### Cutting a release

1. Pick a commit on `main` whose checks passed.
2. Tag it `vMAJOR.MINOR.PATCH` and push the tag, for example `git tag v1.2.0 <commit>` and `git push origin v1.2.0`. The workflow passes the version without the `v` to Compose's `packageVersion`. MAJOR must be 1 to 255, MINOR 0 to 255 and PATCH 0 to 65535, because DMG and MSI packaging accept no other versions. The workflow stops before building for any other tag.
3. When the workflow finishes, open the draft release, check that it has the three installers and `SHA256SUMS`, write the release notes and publish it. Publish only once no run or rerun for the tag is still going, because a rerun that already found the draft replaces its title, notes and files.

Starting the workflow manually from the Actions tab builds the same files and attaches them to the run as artifacts. It creates no release. From a branch, the files are named `dev-<commit>` and keep the build's default version, 1.0.0.

To package a version locally, pass the same property: `./gradlew -Prenkan.packageVersion=1.2.0 :desktopApp:packageDmg`.

Every MSI has the same upgrade code, set as `upgradeUuid` in `desktopApp/build.gradle.kts`, so installing a release with a higher version upgrades the installed Renkan in place. Never change it. Windows Installer does not treat an MSI with another upgrade code as an upgrade of earlier releases, so installing it can leave two conflicting Renkan installations. See [ADR 0045](adr/0045-desktop-distribution-through-github-releases.md).

The MSI installs Renkan for the current user, without asking for administrator rights, into `%LOCALAPPDATA%\RenkanApp`, and adds Renkan to the Start menu in a Renkan group. It adds no desktop shortcut, and Installed apps lists it under publisher Renkan. The library stays in `%LOCALAPPDATA%\Renkan`, and uninstalling leaves it there. Keep `perUserInstall` as it is too. Windows Installer does not upgrade a per-user install into a per-machine one or back, so changing it after a release would also leave two Renkan installations.

### Checking a download

Download `SHA256SUMS` with the installer into the same folder.

On macOS, run this in that folder. It checks every listed file it finds and prints `OK` for each:

```sh
shasum -a 256 -c SHA256SUMS --ignore-missing
```

Confirm that the line for the installer you downloaded printed `OK`, because `--ignore-missing` skips the files you did not download.

On Windows, print the installer's hash in PowerShell and compare it with the installer's line in `SHA256SUMS`:

```powershell
(Get-FileHash .\Renkan-1.2.0-windows-x64.msi -Algorithm SHA256).Hash
Get-Content .\SHA256SUMS
```

`Get-FileHash` prints the hash in capitals and `SHA256SUMS` lists it in lower case. The two values must match apart from case.

### Opening the app

The macOS app is ad-hoc signed and not notarized, so macOS refuses to open it the first time. Drag Renkan from the DMG to Applications and open it once. When macOS says it cannot check the app, open System Settings → Privacy & Security, scroll to Security and choose Open Anyway for Renkan, then confirm. Later launches open normally.

The Windows installer is not signed. SmartScreen shows "Windows protected your PC" with an unknown publisher. Choose More info, then Run anyway. It installs for your Windows account without asking for administrator rights, and you open Renkan from the Start menu.

### Not done yet

- A Developer ID certificate for the macOS app.
- Notarization by Apple, which needs a Developer ID signature.
- Authenticode signing of the Windows installer.
