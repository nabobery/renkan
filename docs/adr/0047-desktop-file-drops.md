# ADR 0047: Adding a dropped file or folder on the desktop

## Status

Proposed. Amends [ADR 0004](./0004-device-local-file-access-and-relink.md) where access is obtained only through system pickers: on the desktop, one file or folder dropped on the library window is added too. The rest of ADR 0004 still holds. [ADR 0049](./0049-desktop-windows-and-drops-while-work-runs.md) supersedes it in part for drops from mounted volumes and network shares, and for how long checking a dropped path may take and what its refusals say.

## Context

People drag chapters from Finder or Explorer onto the window. The desktop already reads unsandboxed paths in place, so a dropped path gives Renkan no access that **Add CBZ file** or **Add folder** wouldn't. What ADR 0004 protects is that the person chooses each file, that no broad storage permission is requested, and that every path is checked the same way when it is opened.

## Decision

- A drop is added by the library's own **Add CBZ file** or **Add folder** action. `DropPicker` answers that action's pick with the dropped path instead of showing the dialog, so the path is described, checked and bound in `local_file_binding` exactly as a chosen one is.
- Only the system's list of files counts. A web address, text or anything else is refused without being read, so nothing dropped is fetched.
- Exactly one regular CBZ or ZIP file or one folder is accepted. A link is followed to what it leads to, as the picker follows it. More than one item, a file of another kind, and a drop while another action runs are refused before anything is read or written. Each chapter reads in a window of its own ([ADR 0046](./0046-desktop-reader-windows.md)), so an open chapter doesn't refuse a drop on the library window, just as it doesn't refuse **Add CBZ file** or **Add folder** there.
- Only an adding action takes a dropped path. A relink or a link to an imported title still opens its own dialog.
- Android and iOS add files only through their pickers.

## Consequences

Drops request no permission and bypass none of the checks of ADR 0004. When a person starts **Add CBZ file** or **Add folder** at the moment a drop offers its path, that action may add the dropped item instead of opening its dialog. It adds only what was dropped.
