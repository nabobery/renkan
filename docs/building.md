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
| Build the Android debug APK | `./gradlew :androidApp:assembleDebug` | `androidApp/build/outputs/apk/debug/androidApp-debug.apk` |
| Install on a connected device or emulator | `./gradlew :androidApp:installDebug` | |
| Run the desktop app | `./gradlew :desktopApp:run` | |
| Package the desktop app as an app bundle on macOS or an app folder on Windows | `./gradlew :desktopApp:createDistributable` | `desktopApp/build/compose/binaries/main/app/` |
| Package the desktop app as a Windows installer, on Windows | `./gradlew :desktopApp:packageMsi` | `desktopApp/build/compose/binaries/main/msi/` |

Tests that open the bundled SQLite library live in `shared/src/jvmAndIosTest` and run on the JVM and the iOS simulator. The Android host test JVM cannot load the library's Android native code, so they are not part of `testAndroidHostTest`. Tests for indexing chapter archives and folders, for staging copies of files that cannot be read in place, and for matching system picker results to picks live in `shared/src/jvmAndAndroidTest` and run on the JVM and the Android host. Tests of the desktop file access, and tests that add, rescan and relink real files through it and an on-disk library, live in `shared/src/jvmTest`. Some of them create symbolic links and, except on Windows, a named pipe.

Run each task once with network access to cache its dependencies. Then repeat the same tasks with `--offline`.

## Local files

Android and desktop support **Add CBZ file** and **Add folder**. The iPhone and iPad app still shows an empty library.

- In a folder of chapters, each CBZ, ZIP or image subfolder becomes a chapter. Renkan skips loose images such as a cover.
- A folder containing only images becomes one chapter.
- Adding a file again keeps its chapter ID. A copy at another location gets its own ID. Use **Relink** for a file you moved.
- If you add a file and later add its folder, the other chapters join the same series. Renkan refuses the import if the files already belong to different series.

Renkan asks before updating changed pages. Choosing **Keep current** cancels the entire import, including any new chapters in the selection. If a provider is still listing a folder, wait for it to finish and try again. Renkan refuses a folder when it or a subfolder it checks exceeds 10,000 entries. Desktop listings count links and special files toward that limit and skip them during import.

### Recovering access

**Rescan** checks the contents of each chapter, even if the provider reports no file size. If Renkan cannot open a chapter, it keeps the library entry and offers **Relink**. Choose the new file or folder. Renkan asks for confirmation if the pages differ or it cannot verify a match. Chapters with unreadable page contents show **Not fully checked**.

Renkan usually skips unreadable chapters. If skipping a chapter would split a series, the entire import stops. Repair the named chapter or use **Rescan** and **Relink**, then add the folder again.

On desktop, Renkan can detect a missing chapter by its saved path directly inside the selected folder. A missing chapter in the same series does not block adding the others. Android document IDs do not reliably identify the parent of a missing file, so Android checks only entries the provider lists.

If the library database cannot be opened, the add buttons stay disabled. This can happen when a newer version of Renkan wrote the database.

### Storage and permissions

| Platform | Library location | File access |
| --- | --- | --- |
| Android | `library.db` in the app's no-backup directory | The system picker grants read access to selected documents and folders. Renkan releases a grant when no chapter needs it. Archives that cannot be read in place use a temporary copy in `staging`. |
| macOS | `~/Library/Application Support/Renkan/library.db` | The unsandboxed app reads selected paths directly. It checks the folder identity before and after opening each page. |
| Windows | `%LOCALAPPDATA%\Renkan\library.db` | The Swing chooser selects folders. If Java provides no file identity, the app cannot distinguish a replacement directory at the same path. |
| Linux | `$XDG_DATA_HOME/renkan/library.db` or `~/.local/share/renkan/library.db` | Where supported, the app opens pages relative to the directory handle it used for listing. |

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

Each pull request and each push to `main` run these workflows:

| Workflow | Runner | Checks | Runs when these change |
| --- | --- | --- | --- |
| CI | Linux | Shared tests on the JVM and the Android host, the Android debug APK and the desktop JAR | Anything |
| Apple | macOS | Shared tests on an iOS simulator, a simulator build of the iOS app and a launch check | `shared`, `iosApp`, Gradle files or the workflow |
| Windows | Windows | Shared JVM tests, the MSI package, installation and a launch check of the installed app | `shared`, `desktopApp`, Gradle files or the workflow |

The Apple and Windows workflows can also be started manually from the Actions tab.
