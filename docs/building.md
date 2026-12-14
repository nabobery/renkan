# Building Renkan

Renkan is a Kotlin Multiplatform project with three modules:

| Module | Contents |
| --- | --- |
| `shared` | Shared Kotlin code and the Compose Multiplatform interface |
| `androidApp` | The Android launcher |
| `desktopApp` | The desktop launcher, built and packaged on macOS |

## Requirements

- JDK 21. The build stops if Gradle cannot find a JDK 21 for its daemon. To package the desktop app, use a vendor build such as Eclipse Temurin, because the Compose packaging task rejects Homebrew JDKs.
- The Android SDK. Set `ANDROID_HOME`, or add `sdk.dir` to an untracked `local.properties` file. The build compiles against Android API 37.1 and downloads that platform if it is missing and the SDK licenses are accepted.

The Gradle wrapper pins Gradle 9.6.1 and checks the distribution's SHA-256 checksum before using it. Versions of Kotlin, Compose Multiplatform and the Android Gradle plugin are in `gradle/libs.versions.toml`.

## Common tasks

| Task | Command | Output |
| --- | --- | --- |
| Run the shared tests on the JVM and Android host | `./gradlew :shared:allTests` | `shared/build/reports/tests/` |
| Build the Android debug APK | `./gradlew :androidApp:assembleDebug` | `androidApp/build/outputs/apk/debug/androidApp-debug.apk` |
| Install on a connected device or emulator | `./gradlew :androidApp:installDebug` | |
| Run the desktop app | `./gradlew :desktopApp:run` | |
| Package the desktop app as a macOS app bundle | `./gradlew :desktopApp:createDistributable` | `desktopApp/build/compose/binaries/main/app/` |

Run each task once with network access to cache its dependencies. Then repeat the same tasks with `--offline`.

Continuous integration runs the shared tests and builds the Android and desktop apps on Linux for each pull request and each push to `main`.
