# ADR 0027: Backing up now, and recovering a copy made that way

## Status

Accepted on desktop. Supersedes [ADR 0025](./0025-pausing-and-moving-a-backup-schedule.md) where a paused schedule makes no copy, for copies a person asks for with **Back up now**, and [ADR 0022](./0022-scheduled-backups-in-a-renkan-format.md) where recovery offers only the copies of each schedule. The rest of both still holds.

## Context

ADR 0022 plans manual copies beside scheduled ones and leaves them alone when pruning. A person who is about to change a lot, or who sees that the last backup is old, wants a copy at once, also while the schedule is paused. A manual copy isn't a run of a schedule: its header names no schedule or run ([format v1](../backups/format-v1.md)), so a scan of the folder can't tell which schedule or device made it.

## Decision

**Back up now** writes and checks a copy to the schedule's folder with the same writer, heap reservation, free-space check and read-back as a scheduled run. It waits for a copy that has started, and a scheduled run waits for it. It runs while the schedule is paused or waiting after a failed copy, but only while the saved settings still name the schedule's records, checked before and again after reading the library. A copy that fails is reported only while the settings still name them. When the saved settings can't be read, **Back up now** makes nothing and shows the settings failure in this window without changing the schedule's records; a confirmed change by another window still stays silent.

A copy made this way is owned by no schedule, so pruning never deletes it. It counts as the last saved copy when it is newer, and it doesn't change the next due time or the wait after a failed run.

Recovery offers the copies made this way as one more group beside each schedule's copies: the newest intact one and the next intact one to fall back on, newest by the creation time in the header, with files of the same copy counted once. Groups are listed with the newest copy first. The person picks a copy by its identity in the header.

## Consequences

A copy made with **Back up now** can be recovered like a scheduled one. Because a manual copy names no schedule, copies made this way on two devices into one folder share a group and are ordered by each device's clock.

A schedule's records keep only the latest result. After a restart, a copy that had to wait for other work no longer remembers a failure before it, so until the next copy only the age of the last saved copy can raise the library's notice.
