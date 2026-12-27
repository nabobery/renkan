# First-run introduction

## Status

Proposed. The welcome can run on its own. The app does not show it yet.

## Context

A reader with years of reading history may be opening a build with the introduction for the first time. Someone with an empty library may already have skipped it. Library contents cannot tell us who has seen the welcome.

## Decision

A launcher that offers setup supplies one `SetupController` per launch and keeps it through activity recreation. Without a controller, the app goes straight to its normal content. On an ordinary launch the controller reads `setup_completed` once while the screen shows a neutral loading message.

If the row is missing or Renkan cannot decode its value, the setting defaults to false. A false value offers the welcome. A true value skips it and survives app upgrades. If Renkan cannot read the database, it bypasses setup so the library can offer recovery.

An external share takes its usual route immediately, even during the read or the welcome. An open reader, a restore or an active picker also takes priority. The controller sets setup aside for the rest of the launch without writing completion. Consuming the share, returning from the picker or finishing a late read cannot bring the welcome back.

Skip, Back on the welcome and Finish all open the library immediately. None requires a folder, a theme choice or a permission. Renkan never asks for a battery exemption.

### Notification requests

Only the foreground Android activity may ask the system for notification permission, and only after the person chooses that action. The optional step can be skipped. Opening the welcome, finishing setup and running background jobs never trigger a request.

`notifications_requested` records a request attempt independently of completion. The activity owns the pending request and its result. Record the attempt before handing control to Android. If the activity disappears or the result is lost, check the system's current notification status on return. Never repeat a prompt automatically or infer permission from the stored flag. If the attempt cannot be recorded, leave setup skippable and offer system settings.

### Recovery

If the database cannot be read, the gate yields to normal library recovery for the rest of the launch. Dismissing the welcome updates memory first. The controller then tries to save completion in one transaction. A failed write may mean SQLite committed and the reply was lost. Renkan makes no promise that dismissal was saved and leaves the next ordinary launch to read the row.

Both switches default to false and stay in the device settings table. Neither changes download or refresh scheduling, travels in a backup or export, or counts as content when restoring into an empty library.
