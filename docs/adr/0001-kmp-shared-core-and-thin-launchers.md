# ADR 0001: One shared Kotlin Multiplatform library with thin platform launchers

## Status

Accepted.

## Context

Renkan targets Android, macOS, Windows, Linux, and iOS. Duplicating storage, page ordering, layout, completion rules, and reading screens across separate native codebases would let subtle reading bugs diverge per platform. At the same time, file pickers, storage grants, image region decoders, windowing, and packaging differ materially across operating systems.

## Decision

Keep domain models, SQLite storage, page ordering, layout and completion rules, and shared Compose Multiplatform screens in one `:shared` Kotlin Multiplatform module (`shared/src/commonMain`). Keep `:androidApp`, `:desktopApp`, and `:iosApp` as thin launchers that wire OS entry points, system pickers, and platform packaging.

Split platform-specific code by source set instead of leaking OS handles into `commonMain`:

- `commonMain`: pure Kotlin and Compose Multiplatform code with no `java.*`, `android.*`, or Apple framework types.
- `jvmAndAndroidMain`: shared Java I/O, archive indexing, `LibraryController`, `ReaderSession`, and resource budgets shared by Android and desktop.
- `androidMain` and `jvmMain`: platform decoders (`AndroidPageImaging`, `DesktopPageImaging`) and desktop filesystem helpers (`PathDocuments`).
- `iosMain`: `ComposeUIViewController` bridge (`RenkanViewController`) linked into `iosApp` as a static `Shared` framework.

Build `:shared` with the AGP 9 Kotlin Multiplatform library plugin (`com.android.kotlin.multiplatform.library`) and pin all Gradle, Kotlin, Compose, and library versions in `gradle/libs.versions.toml`.

## Consequences

Core reading and storage behavior compiles and tests once across targets while Android, desktop, and iOS keep native entry points. Because `LibraryController` and `ReaderSession` currently live in `jvmAndAndroidMain`, bringing full local reading to iOS later requires extracting portable file-access and decoder contracts into `commonMain`. The iOS app currently runs as a shared library shell, and Windows runtime checks depend on the hosted Windows workflow.
