# ADR 0050: Reading source chapters already on the desktop

## Status

Accepted for the local-only desktop release. This updates the desktop status in [ADR 0032](./0032-reading-downloaded-chapters.md). [ADR 0041](./0041-mac-host-boundary.md) still keeps source execution off on macOS.

## Context

An Android backup can name a source and include reading history without providing pages or a working source. An existing library can also hold chapters with complete or partial downloads. A page count alone does not tell the reader whether it has the images. History can show a chapter even when its edition is outside the library and its chapter list has not been loaded.

## Decision

Use the library's ability to read sources and the queue's ability to request downloads. Explain the limitation on source titles, including imports outside the library. Omit actions that need a source. Keep file linking, bookmarks and reading history available.

A bound file or a complete download of the current revision can open without asking a source. The desktop reader uses the same offline store, leases and page checks as the download manager. An incomplete copy cannot supply missing pages. If a stored page is damaged, Retry can read the local file again. The desktop offers no repair that would discard a page and require a new download.

History distinguishes a chapter its source lists, one the source dropped and one that needs no source lookup. This distinction comes from the history query so it also works for titles outside the library. Chapter order and the rules for skipping unavailable neighbours stay the same.

## Consequences

Restoring a backup does not transfer downloaded images. Reading a complete copy requires the files and their matching records on this device. A person can still manage stored copies and cancel requests while sources are unavailable.
