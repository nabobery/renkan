# ADR 0004: Device-local file access, explicit relink, and non-destructive removal

## Status

Accepted.

## Context

Android restricts shared filesystem access to Storage Access Framework (SAF) document and tree URI grants, desktop apps read local paths (with different directory-handle support across macOS, Windows, and Linux), and users move or reorganize chapter files over time. Broad storage permissions are unnecessary, and silently overwriting chapter bindings when an unrelated file shares the same name would corrupt reading history.

## Decision

Keep platform access details inside `local_file_binding` (`access_reference`, `grant_reference`, `kind`) and obtain access only through system pickers (`AndroidChapterPicker`, `DesktopChapterPicker`) without requesting broad external-storage permissions.

- Store `local_file_binding.kind` (archive or folder) alongside `access_reference` and `grant_reference` so rescans and relinks resolve the matching document type.
- On Android, persist only URI grants referenced by committed bindings and reconcile `held - used` grants after startup and after every import, rescan, relink, or failure (including cancellation after SQLite commit).
- Stage non-seekable streams (such as pipe-backed SAF providers) into bounded private temporary files with generated names, deleting them on close and clearing orphans on startup.
- On desktop, read unsandboxed paths in place, verify regular-file and directory identity around opens (using `SecureDirectoryStream` where supported), and refuse symbolic links and special files.
- When a file moves or loses access, keep its library entry and offer explicit **Relink**. Relink automatically when page content digests prove an exact match, and prompt for confirmation before replacing a chapter with different pages; declining leaves the library unchanged.
- Make **Remove from library** non-destructive: hide the edition, never delete user files, keep grants and reading data intact, and allow **Undo**, **Restore**, or re-importing the same files to recover the original IDs.

## Consequences

Users keep their chapter IDs, bookmarks, history, and progress when moving files or undoing accidental removals, and the app needs no broad storage permission. Desktop relies on unsandboxed packaging; a future sandboxed macOS distribution would require security-scoped bookmarks in the desktop adapter. On operating systems without directory-relative opens, a narrow check-to-open race remains possible and is documented in [docs/building.md](../building.md).
