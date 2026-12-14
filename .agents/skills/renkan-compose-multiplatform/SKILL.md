---
name: renkan-compose-multiplatform
description: Use when writing, modifying, or reviewing Compose Multiplatform screens, navigation state, lazy lists, keyboard or pointer inputs, or Compose UI tests in Renkan.
---

# Renkan Compose Multiplatform

Build shared Material 3 screens in `shared/src/commonMain/kotlin/app/renkan/ui/` that run consistently on Android, desktop JVM, and iOS.

## State and lifecycle

- Observe shared `LocalLibrary` and `ChapterReader` state through `StateFlow.collectAsState()` in `commonMain`. Do not import Android-only `ViewModel` or `collectAsStateWithLifecycle()` into `commonMain`.
- Preserve screen state across destination switches by wrapping removed destinations in `rememberSaveableStateHolder().SaveableStateProvider(...)` when their state should survive navigation back.
- Store only Android-Bundle-safe primitives (`String`, `Int`, `Boolean`, or primitive `List`) in `rememberSaveable` (such as `showHidden` in `LibraryScreen.kt`) or provide a custom `Saver` for sealed classes and data classes like `LibraryFilter`. Custom Kotlin types fail Android state restoration without a `Saver`.
- Wrap switched stateful screens such as `ReaderScreen` in `key(reader)` so remembered scroll, gesture, and focus state resets cleanly when changing chapters.

## Recomposition and lists

- Key every `LazyColumn` and `LazyRow` item by stable domain ID (`key = { it.id.value }`).
- Avoid large eager `Column` loops inside a single lazy item when item counts can grow unbounded.
- Guard frequent scroll, viewport, or pointer reads with `remember { derivedStateOf { ... } }` so parent composables do not recompose on every frame.
- Key every `LaunchedEffect` and `DisposableEffect` on every captured collaborator that can swap across recompositions.

## Input and accessibility

- Support both touch and desktop inputs (keyboard arrows, Page Up, Page Down, Space, Escape, mouse wheel, and drag) in `ReaderScreen.kt`, keeping `docs/building.md` in sync with actual bindings.
- Provide `contentDescription` on interactive icons and semantic roles on custom controls so screen readers and Compose UI tests can target them directly.
- Use `MaterialTheme.colorScheme` and `RenkanTheme` tokens rather than hardcoded colors. Check light and dark contrast in `RenkanColorsTest`.

## Compose UI tests

- Place Compose UI tests in `shared/src/jvmTest/kotlin/app/renkan/ui/`.
- Use `assertIsSelected()` (not toggleable state) for Material 3 `FilterChip` selection assertions.
- Verify destination round-trips (for example opening a chapter from a filtered view or tab and returning) through `RenkanApp` rather than testing `LibraryScreen` alone.
