# First-run introduction

## Status

Proposed. Android supplies the controller, and the app root shows the welcome on a device where setup was never completed.

## Context

A reader with years of reading history may be opening a build with the introduction for the first time. Someone with an empty library may already have skipped it. Library contents cannot tell us who has seen the welcome.

## Decision

A launcher that offers setup supplies one `SetupController` per launch and keeps it through activity recreation. Without a controller, the app goes straight to its normal content. On an ordinary launch the controller reads `setup_completed` once while the screen shows a neutral loading message.

If the row is missing or Renkan cannot decode its value, the setting defaults to false. A false value offers the welcome. A true value skips it and survives app upgrades. If Renkan cannot read the database, it bypasses setup so the library can offer recovery.

An external share takes its usual route immediately, even during the read or the welcome. An open reader, a restore or an active picker also takes priority. The controller sets setup aside for the rest of the launch without writing completion. Consuming the share, returning from the picker or finishing a late read cannot bring the welcome back.

Skip, Back on the welcome and Finish all open the library immediately. None requires a folder, a theme choice or a permission. Renkan never asks for a battery exemption.

### Notification requests

When notifications are off, **Next** opens an optional step about download progress and scheduled library refreshes. **Continue without notifications** finishes setup. Downloads and refreshes still run. When notifications are already on or the platform has no notification controls, the welcome offers **Finish** directly.

Only **Allow** can ask Android for permission. The resumed activity checks `POST_NOTIFICATIONS` separately from the app and channel settings. Android versions before 13 need no runtime request. When permission is already granted or unnecessary, **Open settings** lets the person unmute the app or either channel. A channel that has yet to be created counts as enabled. The queue and background jobs never ask.

The controller records `notifications_requested` independently of setup completion. It checks and sets the flag in one write so concurrent taps or activities cannot both launch. After commit it checks that the same activity is still resumed, setup is still open and permission is still missing before handing control to Android. If the commit outcome is unclear, the controller reads the flag again and leaves the request to system settings. An interrupted attempt, a failed save or a missing settings screen never prevents leaving setup.

Each activity registers its launcher unconditionally. On resume and on a result it reads the current permission and notification status. A request can end without a visible dialog or an answer. Renkan never labels that a denial, counts prompts or tries to predict whether Android will show another dialog. After a recorded attempt it offers settings if notices remain off. A late result only updates status.

### Recovery

If the database cannot be read, the gate yields to normal library recovery for the rest of the launch. Dismissing the welcome updates memory first. The controller then tries to save completion in one transaction. A failed write may mean SQLite committed and the reply was lost. Renkan makes no promise that dismissal was saved and leaves the next ordinary launch to read the row.

Both switches default to false and stay in the device settings table. Neither changes download or refresh scheduling, travels in a backup or export, or counts as content when restoring into an empty library.
