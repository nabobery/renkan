# Renkan: notes for coding agents and contributors

Renkan is an offline-first manga reader built with Kotlin Multiplatform and Compose Multiplatform for Android, macOS, Windows, Linux, and iOS. Read this file before changing code. See [the build guide](docs/building.md) for environment setup and [architecture decisions](docs/adr/README.md) for durable design choices.

## Layout

| Path | What it is | Rule |
| --- | --- | --- |
| `shared/src/commonMain` | Domain models, extension catalog decoding, searching across sources, natural page ordering, image checks, layout and completion rules, Compose UI screens. `app.renkan.backup` decodes Android and Aidoku backups, encodes Mihon and Komikku exports and Renkan's own backup copies, selects what an Aidoku export holds, and holds preview models, restore mapping and merge planning. `app.renkan.library.storage` stores the library, including imported titles, which downloaded pages are kept, which chapters are queued to download, this device's settings and its refresh runs, in SQLite. `app.renkan.library.downloads` decides whether a download may run on the current network, which platforms report through `CurrentNetwork`. `app.renkan.library.refresh` chooses which titles a refresh runs. | Keep pure Kotlin and Compose Multiplatform. Put zero `java.*`, `android.*`, or Apple types here. |
| `shared/src/jvmAndAndroidMain` | Local file access, ZIP and folder indexing, `LibraryController`, `ReaderSession`, shared resource budgets, extension repository fetching, source sessions and browsing. `SourceRelay` manages calls and fetches for a running source. `SourceBroker` checks and sends requests for sources. `HelperWire` defines the frames between Renkan and a desktop helper process. The library extensions are built against (`eu.kanade.tachiyomi`, `uy.kohesive.injekt`, `androidx.preference`) lives here, with `SourceResponder`, which answers Renkan's calls where a source's code runs. `app.renkan.backup` handles backup files, compression and staging, writes Aidoku backups, keeps scheduled copies in a chosen folder, and runs previews, restore and merge. `app.renkan.library.offline` keeps downloaded pages as private files that the library's rows decide on, downloads chapters into them through a source's openings for downloads, and reads them back for the reader. `app.renkan.library.refresh` runs refreshes of the library and decides what a scheduled job does when it starts. | Shared JVM and Android I/O only. Keep Android `Context` and AWT or Swing out. |
| `shared/src/androidMain` | `AndroidPageImaging` (`BitmapRegionDecoder` + EXIF orientation), extension package inspection, the isolated process that runs extension code and its Binder adapter, the page to sign in on a website, source keys and cookies in the Android Keystore, `AndroidNetworkPolicy` (whether the default network is metered), `RefreshJobService` (the periodic job that refreshes the library on its schedule and posts its notice), `SourceHost` (the Binder side of a running source) and `ExtensionCode` (loading a package's dex in memory) | Android-specific adapters only. |
| `shared/src/jvmMain` | `PathDocuments`, `ChapterDrops` (a file or folder dropped on the desktop window, added through the picker's own action), `DesktopPageImaging` (ImageIO + Skia), `DesktopNetworkPolicy` (always unmetered), `DesktopSourceSecrets` (one AES-GCM file per source under a key that a `WrappingKeyStore` keeps in the system key store), `HelperSupervisor` (runs a source's desktop helper behind a `HelperProcess` adapter, over a `HelperConnection`, as a `DesktopGuest`), `WindowsHelperLauncher` (that adapter on Windows), `DesktopHelperHost` (the helper JVM's entry point, which loads a version's code from its frames) and `DesktopTrial` | Desktop JVM adapters only. |
| `shared/src/iosMain` | `RenkanViewController` (`ComposeUIViewController`) | Thin Apple UI bridge only. |
| `shared/src/commonTest` | Pure unit tests (ordering, XML, image headers, layout, completion, filters) | Runs on JVM, Android host, and iOS simulator. |
| `shared/src/jvmAndIosTest` | Bundled SQLite storage, migration, and concurrency tests | Runs on JVM and iOS simulator. Android host JVM cannot load bundled Android native SQLite. |
| `shared/src/jvmAndAndroidTest` | Archive indexing, staging, picker routing, page bytes, resource budgets, and tests for `SourceRelay`, `SourceBroker` and `HelperWire` | Runs on JVM and Android host. |
| `shared/src/jvmTest` | Desktop I/O, process-death, `LibraryController`, `ReaderSession`, Compose UI tests, and `HelperSupervisor` tests against `ScriptedHelper`, a child JVM that runs no extension code | Runs on desktop JVM. |
| `shared/src/androidHostTest` | Tests of the extension client and its relay against a local server, and of how network capabilities map to a network's kind | Runs on the Android host. |
| `shared/src/androidDeviceTest` | Tests of the isolated process, sign-in page, Keystore and WebP decoding | Needs a device or emulator; see [the build guide](docs/building.md). |
| `shared/src/jvmWindowsTest` | The Windows integration test: the extension controller, desktop trial, supervisor, Windows adapter, relay and broker with a confined helper, and the hostile fixture it builds and signs at run time | Opt-in and Windows only: `:shared:windowsTest -Prenkan.windowsTest=true` after `windowsHost\build.cmd`, or the windows-host workflow. Disposable library and package store only. |
| `shared/src/capacityTest` | The restore and merge capacity harness and the folder and argument checks for scheduled backup trials. Both JVM and Android device tests compile these files through `srcDir`. | Keep platform APIs out. Run measurements only when asked. |
| `tools/capacity` | Host scripts that measure the capacity harness on an emulator and on the desktop, and summarise what they kept | Measure only when asked; everything they write stays under `build/`. |
| `tools/device`, `tools/gradle.sh` | Shell setup, Gradle runs, emulator and screen helpers for local work | Local helpers only; the build never calls them. Their tests run without a device. |
| `androidApp` | Android launcher, SAF picker and grants, `AndroidManifest.xml` | Thin launcher and OS grants only. Keep `allowBackup="false"`. |
| `desktopApp` | Desktop launcher, AWT and Swing pickers, DMG and MSI packaging | Thin launcher and window wiring only. |
| `macHost` | Standalone macOS XPC confinement probe | Use synthetic fixtures only. Live checks erase the contents of the fixed test worker's Data directory. See [the probe guide](macHost/README.md) before running them. |
| `windowsHost/` | Windows helper confinement: the launcher with its helper mode, the helper bootstrap, the trusted probe and the denial suite. | Runs extension code only in the helper mode under the lowered token, started by the Windows `HelperProcess` adapter. The probe modes run none. |
| `iosApp` | Xcode project and SwiftUI wrapper linking the static `Shared` framework | Thin Apple shell only. |

## Commands

Use a vendor JDK 21 (such as Eclipse Temurin) because Compose desktop packaging rejects Homebrew JDKs. Pin `ANDROID_HOME` (or `sdk.dir` in untracked `local.properties`) for Android tasks, and pass `--offline` once dependencies are cached. Check `gradle/libs.versions.toml` and `gradle/wrapper/gradle-wrapper.properties` for exact tool versions.

```sh
./gradlew :shared:jvmTest
./gradlew :shared:testAndroidHostTest
./gradlew :shared:iosSimulatorArm64Test -Prenkan.iosSimulator=<UDID>
./gradlew :androidApp:assembleDebug :shared:lintAndroidMain :androidApp:lintDebug
./gradlew :desktopApp:jar :desktopApp:createDistributable
```

`tools/gradle.sh` runs any of these with a JDK 21, `--offline`, a short summary and Gradle's own exit status, and `tools/device/` boots and drives an emulator; see [the helper scripts](docs/building.md#helper-scripts).

Run a focused test class during iteration:

```sh
./gradlew --offline :shared:jvmTest --tests 'app.renkan.reader.ReaderSessionTest'
```

## Rules

1. **Write the failing test first.** For storage, indexing, layout, completion, and session state changes, reproduce the defect in a test, watch it fail for the right reason, then implement the smallest fix.
2. **Wait on the explicit signal for the state you assert.** Never fix a flaky test with a longer timeout, a retry or a sleep; find the race. Poll to a deadline only when no signal exists, and keep bounded `delay(...)` for negative assertions. See [renkan-concurrency-tests](.agents/skills/renkan-concurrency-tests/SKILL.md).
3. **Keep SQLite migrations forward-only.** Never edit a released schema step in `LibrarySchema.kt`. Bump `LibrarySchema.VERSION`, append the migration so fresh creation (`v1` plus `migrate(from = 1)`) and upgraded databases stay identical, add a frozen upgrade fixture in `LibraryMigrationTest`, and add negative constraint rows in `LibrarySchemaTest`. Keep `PRAGMA foreign_keys = ON` and keep archive or network I/O outside database transactions.
4. **Enforce bounds before allocating.** Reserve decoder slots, input bytes, and decoded pixel budgets in `ResourceBudget` before opening or decoding. Validate archive headers, entry names, and inflated byte counts while streaming. Close streams, decoders, and file leases in `finally` paths on failure and cancellation.
5. **Preserve reader progress and completion invariants.** Store resume position separately from furthest progress. Leave progress untouched on open, restore, and resize. Require a user-driven final edge, a drawn terminal screen, and current-attempt validation plus decode evidence for every page before automatic completion. Reject late events from superseded revisions or older unread generations, and never save unsettled movement on close.
6. **Keep file access device-local and non-destructive.** Store platform grants and paths in `local_file_binding` rather than shared identity records. Removing an edition hides it and keeps its files and grants intact. Reconcile held Android grants against committed bindings after every import, relink, or failure.
7. **Keep private notes and attribution out of Git.** Never commit ignored local working notes (see `.gitignore`), local paths, test libraries, or credentials. Keep AI attribution and orchestration notes out of commit messages, PR descriptions, and public docs.

8. **Run extension code only where it is confined.** On Android, run it only in `TrialService`'s isolated process. Never load it in the app's process or an ordinary second one. On the desktop, run it only in a helper that `HelperSupervisor` starts through a platform confinement adapter, never through `ChildProcessLauncher`, which exists for tests and probes. Never hand the process library paths, grants, or credentials. The Keiyoushi Runtime is extension code too. Record a trial before any of a version's code runs, and keep the active version until the trial succeeds. Its requests go through `SourceBroker`, which connects only to the server the person set or the websites they approved, and adds the source's key or cookies only there. See ADRs [0009](docs/adr/0009-android-extensions-in-isolated-processes.md), [0010](docs/adr/0010-extension-runtime-and-source-listing.md), [0012](docs/adr/0012-source-calls-through-a-request-broker.md), [0015](docs/adr/0015-website-sources.md) and [0043](docs/adr/0043-desktop-helper-process-and-protocol.md).

## Repo skills

Load these repo-local skills under `.agents/skills/` when your task hits their area:

- Changing modules, dependencies, source sets, or `expect`/`actual` boundaries: [renkan-kmp-architecture](.agents/skills/renkan-kmp-architecture/SKILL.md)
- Editing Compose Multiplatform screens, navigation state, lazy lists, or UI tests: [renkan-compose-multiplatform](.agents/skills/renkan-compose-multiplatform/SKILL.md)
- Changing SQLite tables, constraints, migrations, or `SqlLibraryTransaction.kt`: [renkan-sqlite-migrations](.agents/skills/renkan-sqlite-migrations/SKILL.md)
- Changing `ReaderSession`, `ChapterCompletion`, layout, decoding, or archive indexing: [renkan-reader-invariants](.agents/skills/renkan-reader-invariants/SKILL.md)
- Writing or changing tests with coroutines, threads, background work, waits, latches, timeouts or raw SQL on a live library: [renkan-concurrency-tests](.agents/skills/renkan-concurrency-tests/SKILL.md)
- Diagnosing slow Kotlin/Native iOS simulator or framework builds (manual): [kotlin-native-ios-build](.agents/skills/kotlin-native-ios-build/SKILL.md)

## Verification and reviews

Run focused tests for every changed behavior before review, then run the applicable target tasks (`:shared:jvmTest`, `:shared:testAndroidHostTest`, `:androidApp:assembleDebug`, `:shared:lintAndroidMain`, `:androidApp:lintDebug`, `:desktopApp:jar`, and `:shared:iosSimulatorArm64Test` when `commonMain`, `iosMain`, or `jvmAndIosTest` changed). Distinguish local checks, hosted CI, and unverified targets (such as Windows MSI launch or on-device Android region decoding) in every summary.

Review substantial changes adversarially against the exact diff, affected callers, and test assertions. Verify every candidate finding against current source before editing, separate real defects from intentional choices recorded in [docs/adr/](docs/adr/README.md), and re-verify after consequential fixes.

CodeRabbit reviews pull requests with `.coderabbit.yaml` and the documents in `.coderabbit/`. When you move or rename a file or symbol that one of them names, update it in the same change. `python3 .github/scripts/check_coderabbit_references.py` reports names and paths that no longer exist, and CI runs it.
