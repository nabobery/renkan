# ADR 0047: Adding a dropped file or folder on the desktop

## Status

Proposed. Amends [ADR 0004](./0004-device-local-file-access-and-relink.md) where access is obtained only through system pickers: on the desktop, one file or folder dropped on the library window is added too. The rest of ADR 0004 still holds.

## Context

People drag chapters from Finder or Explorer onto the window, often from a NAS or another computer's shared folder. Other comic readers such as YACReader, CDisplayEx, Mihon and Komikku open files from shares like any others. The desktop already reads unsandboxed paths in place, so a dropped path gives Renkan no access that **Add CBZ file** or **Add folder** wouldn't. What ADR 0004 protects is that the person chooses each file, that no broad storage permission is requested, and that every path is checked the same way when it is opened.

## Decision

- A drop is added by the library's own **Add CBZ file** or **Add folder** action. `DropPicker` answers that action's pick with the dropped path instead of showing the dialog, so the path is described, checked and bound in `local_file_binding` exactly as a chosen one is.
- Only the system's list of files counts. A web address, text or anything else is refused without being read, so nothing dropped is fetched.
- A path counts however the system reaches it. A file or folder on a mounted volume or a network share, a Windows UNC path (`\\server\share\…`) included, is accepted as a picked one is.
- Reading what a dropped path is, and describing it when its action picks it, happens off the window thread, on at most two threads of its own, and waits at most 15 seconds. A volume or share that doesn't answer in that time is refused with “… can't be reached. Check that its drive or network share is connected.” A lookup that fails says why: the file can't be found, Renkan isn't allowed to read it, or the system's own reason. Both lookups refuse the same way, so a share that fails only once its action picks the path ends that action as a closed dialog would and the drop shows the refusal. The thread a lookup blocks is left to finish when the system gives up, and a lookup still waiting for a thread when its drop gave up never starts, so a dead share holds no more than those two threads.
- Exactly one regular CBZ or ZIP file or one folder is accepted. A link is followed to what it leads to, as the picker follows it. More than one item, a file of another kind, and a drop while another action runs are refused before anything is read or written. Each chapter reads in a window of its own ([ADR 0046](./0046-desktop-reader-windows.md)), so an open chapter doesn't refuse a drop on the library window, just as it doesn't refuse **Add CBZ file** or **Add folder** there.
- Only an adding action takes a dropped path. A relink or a link to an imported title still opens its own dialog.
- Android and iOS add files only through their pickers.

## Consequences

Drops request no permission and bypass none of the checks of ADR 0004. A share that stops answering after its path was described can still hold the add while its pages are read, until the system gives up; the window stays responsive meanwhile. Real SMB and UNC shares aren't tested: tests stand in for them with lookups that block or fail. When a person starts **Add CBZ file** or **Add folder** at the moment a drop offers its path, that action may add the dropped item instead of opening its dialog. It adds only what was dropped.
