# ADR 0025: Pausing a backup schedule and moving it to another folder

## Status

Accepted on desktop. Supersedes [ADR 0022](./0022-scheduled-backups-in-a-renkan-format.md) where a schedule could only be turned off and set up again to stop copies or change its folder. The rest of ADR 0022 still holds.

## Context

Under ADR 0022 a person who wants to stop copies for a while, or send them to another folder, has to turn the schedule off and start a new one. The new schedule starts its run numbers again, and the person has to set it up a second time. A schedule may delete only copies it owns, so a schedule that changes folders must not gain deletion rights over files it didn't write there, nor keep acting on copies left in the old folder.

More than one Renkan window can use the same data folder. They share one settings file and keep no lock across processes.

## Decision

Pausing keeps the schedule's settings, records and deletion rights, and the paused flag is saved with the settings so it survives a restart. A paused schedule makes no copy, including the catch-up copy when the window comes to the front. Resuming makes at most one copy at once, if one is due.

Moving a schedule checks the new folder (it exists, can be written to, lies outside the app's data and isn't the current folder) and saves the change before the move takes effect. Until then the schedule keeps copying to the current folder, and when either step fails it stays as it was. The check runs again after any running copy, or an unfinished one, has been dealt with.

The moved schedule keeps its schedule id, settings, next due time, last success and run numbers in new records that own no copy. It never deletes a copy in the old folder or a file already in the new one, and deletes only older copies it makes in the new folder. No new folder is saved once closing has started: the last check for closing and the save happen together, so closing starts either before the check or after the save.

A copy starts only while the saved settings still name the schedule's records and it isn't paused. Before pausing, resuming or moving, a window checks that the saved settings still hold the schedule as it shows it: the same records, paused or not. When another window changed them first, it makes no change, shows the schedule as it is now and says why, so that a window that missed a move can't bring back the old folder and its deletion rights, and one that missed a pause can't resume the schedule.

Turning off keeps the behavior of ADR 0022.

## Consequences

A person can stop copies and change folders without losing the schedule's history. Copies in an old folder stay until the person removes them.

Changes to the settings are serialized across windows and processes on one data folder by the lock that [ADR 0028](0028-desktop-recovery-secrets.md) describes: setting up, pausing, resuming, moving and turning off each read the saved settings again and save them while holding it. Copies don't take that lock. A window that changes the schedule at the same moment another starts a copy, or moves it while another window finishes one, can still race. Each copy still checks its own records before it writes or deletes, so a race can make one copy too many but can't delete a copy the schedule doesn't own.
