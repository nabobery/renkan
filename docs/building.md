# Building Renkan

Renkan is a Kotlin Multiplatform project with four modules:

| Module | Contents |
| --- | --- |
| `shared` | Shared Kotlin code and the Compose Multiplatform interface |
| `androidApp` | The Android launcher |
| `desktopApp` | The desktop launcher for macOS and Windows |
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

Tests that open the bundled SQLite library live in `shared/src/jvmAndIosTest` and run on the JVM and the iOS simulator. The Android host test JVM cannot load the library's Android native code, so they are not part of `testAndroidHostTest`. Tests for indexing chapter archives and folders live in `shared/src/jvmAndAndroidTest` and run on the JVM and the Android host.

Run each task once with network access to cache its dependencies. Then repeat the same tasks with `--offline`.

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
