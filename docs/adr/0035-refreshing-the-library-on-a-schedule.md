# ADR 0035: Refreshing the library on a schedule

## Status

Proposed. [ADR 0011](./0011-source-instances-and-remote-editions.md) already lets titles in the library be refreshed without the person asking. This decision adds, within that rule, the schedule, the choice of titles a run refreshes and the results it keeps. The storage and the choice of titles a run refreshes are built. The scheduler and its platform jobs, the refresh that stores a listing, its result and the requests a rule asks for in one transaction, the notices and the settings screens are not built yet.

## Context

A person with many titles from sources wants to learn about new chapters without opening each title. Mihon and Komikku refresh the library on a schedule the person sets, under conditions such as an unmetered network, and let titles and categories be left out.

A refresh can stop at any point: the system ends a background job, the app is closed, or the device turns off. A run that starts again must not ask the sources again for titles it already refreshed, and must not post its notice twice. Refreshing many titles of one source at once can make that source refuse requests.

Titles in hidden categories are never named outside the app. A notice on the lock screen or in a system log is outside the app.

## Decision

### The schedule

A schedule is three device settings ([ADR 0031](./0031-device-settings.md)):

- `refresh_interval`: `off`, `12h`, `1d`, `2d`, `3d` or `7d`. It is off by default. Turning it on starts with daily.
- `refresh_unmetered_only`, on by default. Scheduled refreshes run on unmetered networks only. This is separate from `unmetered_only` for downloads: refreshing and downloading are different choices, and Mihon and Komikku keep them separate too. A title's rule to download on unmetered networks only does not apply to refreshing. With no network or an unknown network, a run waits whatever the setting says.
- `refresh_battery_not_low`, on by default. Scheduled refreshes wait while the battery is low.

These conditions hold back scheduled runs only. A refresh the person asks for is not held back by them.

### Runs

A run is a row of `refresh_run (id, trigger, started_at, finished_at, notified)`. Its trigger is `scheduled` or `manual`, and its ID is an integer that grows with each run. There is at most one unfinished run, which the schema checks. Starting a run while one is unfinished returns that run unchanged, so a refresh the person asks for joins a scheduled run in progress, and a run interrupted by the system goes on where it stopped. A run that is finished before its start, because the clock went back, is finished at its start.

Each title gets at most one result per run in `refresh_result (run_id, edition_id, outcome, new_chapters)`. The outcome is one of a fixed set of words:

- `refreshed`: the listing was stored. `new_chapters` counts the chapters it added, and may be 0 when only names or order changed.
- `sign_in_needed`, `site_not_approved`, `source_unavailable`, `source_turned_off` and `runtime_unsupported`: the source could not be asked, for the same reasons a download waits ([ADR 0030](./0030-downloads-give-way-to-reading.md)).
- `source_failed`: the source answered with an error, did not answer in time, or the network went away.
- `listing_refused`: the library refused the answer, such as a listing that repeats a chapter key.
- `skipped`: the title left the library or was excluded during the run.

Every outcome but `refreshed` has no new chapters, which the schema checks. A title's first committed result in a run stays: recording it again changes nothing. A resumed run leaves out the titles that already have a result.

Finishing a run deletes every other finished run and its results. The library keeps the latest finished run and the unfinished one, which is enough to resume and to show the latest results, and the tables do not grow.

The listing, the IDs of the chapters it added, the requests a rule asks for and the title's result commit in one transaction, so a run that stops never leaves a stored listing without its result, or a result without its requests. This is to be built with the refresh itself.

### Which titles a run refreshes

A run refreshes titles from sources that are in the library: added, not removed and not excluded. A title in a hidden category is hidden. It is refreshed only when the person included every hidden category it belongs to, in `refresh_hidden_category (category_id)`. Only a hidden category can be included. Showing the category again leaves its row, which then changes nothing, and deleting the category deletes its row in the same write.

Titles are grouped by source instance and refreshed one source after another, in order of instance ID and edition ID, so a resumed run goes on in the same order. Scheduled runs use the background priority of source requests. Both are to be built with the scheduler.

### Titles' choices

`refresh_exclusion (edition_id)` leaves a title out of every run. Only a title in the library can be excluded. Taking it back always works.

`download_rule.new_chapters` is `off` or `queue`, and `off` by default and for rules stored before. With `queue`, a refresh asks to download the chapters it adds, as a rule request ([ADR 0030](./0030-downloads-give-way-to-reading.md)), in the refresh transaction. Only a title in the library takes this choice. It sits beside `only_unmetered`, and setting one never changes the other.

### Removing and deleting

Removing a title keeps its exclusion, its `new_chapters` choice and its results, as it keeps its other rows ([ADR 0004](./0004-device-local-file-access-and-relink.md)). Restoring it brings back its choices. A removed title is not refreshed, and its old results go when a later run finishes. A title that leaves the library during a run, or one that was never added, gets only `skipped` in that run; a result stored before it left stays. The new tables' foreign keys do not cascade: deleting an edition that has a result or an exclusion is refused, as for its rule.

### Notices

A run is marked notified only after it finished. Whoever posts the notice posts it under one notification ID that does not change, then marks the run notified. A run that stops between the two posts again under the same ID, which replaces the notice rather than adding a second. A finished run deleted before its notice was posted has been replaced by a newer run, whose notice covers it.

A notice uses fixed words and counts of titles that are not hidden, and never names or counts a hidden title. Notices are to be built with the scheduler.

### Privacy

Results, logs, job inputs and failure reasons name no titles, addresses, keys or messages of a source. They carry IDs, the fixed words above and counts.

### On this device only

The four refresh tables and the `new_chapters` column stay out of backups, Renkan's own backup copies, Mihon and Komikku exports and merges. None of them makes a library count as not empty for a restore. The test that classifies every column as portable or device-only covers them.

## Consequences

- A refresh stopped by the system goes on from the next title, and asks no source again for a title whose result is stored. A title whose source answered but whose result did not commit before the stop is asked again.
- The latest results are kept until the next run finishes, then replaced. There is no history of earlier runs.
- New chapters are downloaded only for titles the person chose, and only when a download may run then.
- A person who moves to another device sets the schedule, exclusions, included categories and new chapter choices again.
- A title in two hidden categories is refreshed only when both are included. Including one category never shows titles of another hidden category.
