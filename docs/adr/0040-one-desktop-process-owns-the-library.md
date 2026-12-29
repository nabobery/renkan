# One desktop process owns the library

## Status

Accepted. [ADR 0046](./0046-desktop-reader-windows.md) amends what closing the library window does while a chapter is open in its own window: the library window hides, and the last window to close quits through this shutdown path.

## Context

Opening the library can migrate its database, clear staged files, reconcile downloads and start scheduled backups. SQLite coordinates database writes, but a second launch could still delete a file the first window is using. The locks on the offline store and on schedule changes cover only those operations.

## Decision

The desktop launcher creates the data folder if needed and resolves its real path. Before creating any controller, it tries once to take an exclusive operating system lock on `library.lock` in that folder. Only the owner opens the library, using that same real path throughout. A symbolic link and another spelling of the same folder lead to the same lock.

If another process holds the lock, Renkan says “Renkan is already open. Use your app switcher to find it.” Dismissing the message ends the second launch. There is one library window. The second launch neither brings it forward nor sends it files or paths.

If Renkan cannot create or access the folder or take the lock because of an I/O error, it asks the person to check access to the folder and open Renkan again. Neither failure opens the database, starts background work or offers a second library or a read-only copy.

The owner keeps the channel open for the life of the application. Closing the window and choosing Quit follow the same shutdown path. The launcher waits for the library and then the offline store to close before releasing the lock, without blocking the window's event thread. If the process dies, the operating system releases the lock. The file stays in place. Renkan never rewrites or deletes it to claim ownership.

## First upgrade

An older version that does not take this lock can still be running during the first upgrade. The safeguard is to close the running app during installation. If the installer does not ask, quit the old version before replacing it. This change adds no schema migration or check for older processes.
