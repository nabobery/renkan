# ADR 0051: Desktop dialog choices read within a time limit

## Status

Accepted. Supersedes [ADR 0049](./0049-desktop-windows-and-drops-while-work-runs.md) where the desktop picker's own dialog describes its choice with no time limit, and for the wording of a drop refused while the lookup threads are busy. The rest of ADR 0049 still holds. Amended below for what the library says when a dialog's choice can't be read in time.

## Context

ADR 0049 bounded reading a dropped path, because a share that stops answering can block the reading thread for a long time and an interrupt doesn't free it. A file or folder chosen in the desktop's **Add CBZ file** or **Add folder** dialog can sit on the same share, and describing it still ran on an ordinary IO thread with no limit. The add then stayed running, and every other action waited behind it.

## Decision

- **A chapter dialog's choice is read as a dropped path is.** `PathChapterPicker` describes what the dialog chose through the same lookup as a drop: off the dialog's thread, on the two threads that drop lookups use, and for at most 15 seconds. A closed dialog reads nothing.
- **A choice that can't be read ends its action with the library's notice.** The lookup's failure is an `IOException`, so the library shows “Renkan couldn't read the files.” and the action ends. The failure carries the same reason a drop shows, such as “… can't be reached. Check that its drive or network share is connected.”, for the library to show once it describes this failure itself.
- **Dialogs and drops share one budget.** Two lookups blocked on a dead share hold both threads for dialogs as well as for drops, so a dialog's choice made meanwhile waits behind them and fails after 15 seconds. A separate budget for dialogs would let dead shares hold more IO threads. One budget keeps that bound.
- **A drop refused for a full budget names no earlier drop.** Since dialog choices now hold the same two threads, a drop refused before its lookup got a thread says “Renkan is still waiting for a drive or network share. Try again shortly.” instead of ADR 0049's “… an earlier drop's drive or network share …”.

## Consequences

The picker lives in `shared/src/jvmMain/kotlin/app/renkan/library/access/PathChapterPicker.kt`, and `DesktopChapterPicker` passes it the native dialogs. Backup and export dialogs are unchanged. Reading a chosen chapter's pages after it was described is still unbounded, as ADR 0049 says for drops. The notice is the library's general file failure until `LibraryController` describes the lookup's failure. Real SMB and UNC shares aren't tested. The tests use lookups that block.

## Amendment: the library names the timeout

The library now describes a dialog choice whose lookup timed out, instead of showing its general file failure. The lookup's failure implements `LocationTimeout`, which `LibraryController` can match from shared JVM and Android code. On a timeout the library shows:

- “A drive or network share didn't answer. Check that it's connected.” when the lookup started and got no answer;
- “Renkan is still waiting for a drive or network share. Try again shortly.” when the lookup never got a thread, because earlier lookups still hold both.

Neither message names the item or includes the system's error text. A drop still shows its own reason, which names the dropped item. Other read failures keep “Renkan couldn't read the files.”
