# ADR 0046: A window for each chapter on the desktop

## Status

Accepted. Amends [ADR 0040](./0040-one-desktop-process-owns-the-library.md) where it says that closing the window and choosing Quit follow the same shutdown path: closing the library window while a chapter is open hides it instead. Builds on the reader registry of `LibraryController`, which keeps one reader per chapter and returns the open one for a chapter asked for again. Android keeps one reader in the activity's window.

## Context

On the desktop, the library and the open chapter shared one window, so reading two chapters side by side meant closing one. The library controller already keeps separate readers, each with its own session and place, when it is built with `multipleReaders`. Several windows bring their own questions: which window gets the keyboard and the pointer, where a file dialog opens, what closing a window does to an unsettled place, and when the app has nothing left to show.

## Decision

- **One library window, and one window per reader.** The desktop builds its library with `multipleReaders`. Each reader the library lists has its own window, titled with the title and the chapter. Moving to the next or previous chapter keeps the window. Opening a chapter that is already open, from the library or as a neighbour in another window, brings that window forward and opens no other. Reader windows show only the reader, never the library's destinations.
- **Each window owns its input.** Each window is its own Compose scene, so keys, the wheel, drags and taps reach only the window the system gives them to. Inside a window, the reading mode sheet and a library question take the keyboard before the pages do. A window's saved state is kept under an id that stays with its reader and is dropped when it closes, and a chapter opened in place of another starts with fresh view, input and focus state.
- **Closing a window closes its reader.** The window's close button, **Close reader** and the reader closing all end the same way: through the library's close of that reader, which keeps its last settled place and never the movement since. A drag or swipe still under way when the window goes is not settled. Back and Escape also close it, and show the library.
- **The library window hides while a reader is open.** Closing it then hides it, and keeps what it showed. **Show library** in a reader window's Window menu brings it back. A library question that no reader window asked for brings it back too, so an action never waits on a hidden question. Closing the library window with no reader open, or closing the last reader window while the library is hidden, quits through the shutdown path of ADR 0040.
- **Dialogs belong to the window that asked.** A question from a rescan or relink started in a reader window shows in that window. Native file dialogs open over the window focused last, and over the library window once that window closes. Closing the focused reader window gives the keyboard back to the library window, or to the reader window focused before it while the library is hidden.

## Consequences

The window rules live in `shared/src/jvmMain/kotlin/app/renkan/ui/ReaderWindows.kt` and `DesktopWindowFrames.kt`. The launcher only builds the library with `multipleReaders` and hosts its library window through them. Compose UI tests stand in for native windows, so routing between real windows, raising a window and the owners of native dialogs are checked by hand on each system. Several reader windows share the reading resource budgets that one reader had, and how they are admitted, how they behave across monitors, scaling, minimizing and resizing during decoding, and how spreads redraw in them are decided separately. A backup check open in the library window still ends when a reader window opens another chapter, as ADR 0018 requires of opening a chapter.
