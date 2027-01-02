# ADR 0048: Closing the library while its database is still opening

## Status

Accepted, and amended below. Amends [ADR 0021](./0021-linking-imported-titles.md) where closing waits for a link before it waits for queued changes. The rest of ADR 0021 still holds.

## Context

ADR 0021 has closing wait for a running link, stopping one that hadn't reached the writer and waiting for one that had until its access is checked, before it waits for queued changes and closes the database. An action admitted while the database is still opening waits for that open, and its cleanup waits for the database too. When the open never finishes, closing waits for the action, the action waits for the database, and the library never closes.

## Decision

Closing keeps the steps of ADR 0021, in this order:

1. It stops links and other actions from starting and from reaching the writer, and closes the open chapters so their settled places and pending marks are saved.
2. It cancels the running action but doesn't wait for it yet.
3. It waits for queued changes to the library's organization, and for a restore or merge being written.
4. It cancels an open of the database that is still pending and waits for that open to stop.
5. Only then does it wait for the cancelled action. A link that hadn't reached the writer stops, and one that had finishes its write, its reading back and its access check, as ADR 0021 requires.
6. It closes the database last, or closes the file if the open finished anyway.

Nothing is closed by force while a lock is held.

## Consequences

Quitting while the database is still opening no longer waits for an admitted action, which can't end before the open does. A link that reached the writer still finishes before the database closes. A change to the library's organization accepted before closing still waits for the open, because it is attempted even when the database opens only during closing, and closing waits for that write. The amendment below says what that wait costs. Queued changes are now waited for before the link rather than after it. They don't depend on the link, so neither order loses one. `LibraryShutdownTest` covers an action admitted while the database never opens, and an edit accepted while it opens beside an admitted action.

## Amendment: what holds closing while the library opens

Closing waits for a pending open to stop, so it can close the file that open opened. The library's opener does file I/O that doesn't stop when it is cancelled, so an open that never finishes, such as one on a drive that stopped answering, holds closing. While an open is blocked in that I/O, a queued change to the library's organization adds nothing to closing's wait. Once the open succeeds, the change is attempted and closing also waits for that write. A change accepted before the open reaches the file keeps that open going, where closing alone would have cancelled it first. If the drive then stops answering, closing waits for it. That trade is deliberate: cancelling first would lose the change whenever the library opens late. Ending closing sooner would mean abandoning the open or closing by force, which this ADR rules out. `LibraryControllerTest` covers a change accepted while such an open is pending.
