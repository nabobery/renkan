---
name: renkan-kmp-architecture
description: Use when adding modules, dependencies, expect/actual declarations, platform adapters, or moving code across Renkan's shared, jvmAndAndroid, android, jvm, and ios source sets.
---

# Renkan KMP architecture

Keep shared business rules and Compose screens portable while isolating platform APIs behind small adapters.

## Source set placement

Place each file in the highest source set whose APIs it needs:

| Code | Source set | Why |
| --- | --- | --- |
| Domain models, SQLite storage, ordering, XML, image header checks, layout, completion, Compose UI | `shared/src/commonMain` | Compiles on Android, desktop JVM, and iOS |
| Local file access contracts, ZIP and folder indexing, `LibraryController`, `ReaderSession`, `ResourceBudget` | `shared/src/jvmAndAndroidMain` | Uses Java I/O and `commons-compress` shared by Android and desktop |
| `BitmapRegionDecoder` imaging | `shared/src/androidMain` | Uses Android graphics APIs |
| `PathDocuments`, ImageIO and Skia imaging | `shared/src/jvmMain` | Uses `java.nio.file`, ImageIO, and Skiko |
| `ComposeUIViewController` bridge | `shared/src/iosMain` | Uses UIKit interop |
| Activity, SAF pickers, URI grants, `Application` | `androidApp` | Android launcher lifecycle and OS permissions |
| Window, AWT and Swing pickers, desktop paths | `desktopApp` | Desktop windowing and packaging |
| SwiftUI app entry and Xcode project | `iosApp` | Apple launcher linking static `Shared` framework |

## Test source set rules

- Put pure Kotlin tests in `commonTest`.
- Put bundled SQLite tests in `jvmAndIosTest`. The Android host test JVM cannot load the bundled Android native SQLite binary.
- Put Java I/O, archive, staging, and picker-routing tests in `jvmAndAndroidTest`.
- Put Compose UI, desktop I/O, and process-death tests in `jvmTest`.

## AGP 9 and build rules

- `shared` uses `com.android.kotlin.multiplatform.library` (AGP 9), not `com.android.library` or `org.jetbrains.kotlin.android`. Keep Android config inside `kotlin { android { ... } }`.
- Pin all library and plugin versions in `gradle/libs.versions.toml`.
- Keep `commonMain` free of `java.*`, `android.*`, and `platform.*` imports so iOS compilation never breaks.
- Prefer passing narrow interfaces (`LocalDocuments`, `PageImaging`, `ChapterPages`) into shared controllers over introducing `expect`/`actual` singletons.

## Common mistakes

- Putting a SQLite test in `commonTest`: breaks `:shared:testAndroidHostTest` because native SQLite cannot load on the Android host JVM.
- Moving Android `Uri` or desktop `Path` types into `commonMain`: breaks iOS compilation and leaks device-local handles into portable models.
- Leaving `androidMain` or `iosMain` uncompiled after editing `commonMain` or `jvmAndAndroidMain`: always verify `:androidApp:assembleDebug` and `:shared:compileTestKotlinIosSimulatorArm64` (or `:shared:iosSimulatorArm64Test`).
