# ADR 0035: Refreshing the library on a schedule

## Status

Proposed. [ADR 0011](./0011-source-instances-and-remote-editions.md) already lets titles in the library be refreshed without the person asking. This decision adds, within that rule, the schedule, the choice of titles a run refreshes and the results it keeps. The storage, the choice of titles a run refreshes, when a scheduled run is due, and the runner that refreshes the titles of a run are built, with the refresh that stores a listing, its result and the requests a rule asks for in one transaction. So are the notices and the Android job that starts scheduled runs and posts them. Jobs on the other platforms and the settings screens are not built yet.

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

The listing, the IDs of the chapters it added, the requests a rule asks for and the title's result commit in one transaction, so a run that stops never leaves a stored listing without its result, or a result without its requests.

### Which titles a run refreshes

A run refreshes titles from sources that are in the library: added, not removed and not excluded. A title in a hidden category is hidden. It is refreshed only when the person included every hidden category it belongs to, in `refresh_hidden_category (category_id)`. Only a hidden category can be included. Showing the category again leaves its row, which then changes nothing, and deleting the category deletes its row in the same write.

Titles are grouped by source instance and refreshed one source after another, in order of instance ID and edition ID, so a resumed run goes on in the same order.

### The runner

One runner refreshes the library on each device, one run at a time. A run that is stopping, also after its callers were cancelled, finishes stopping before the next one begins.

- **Joining.** A refresh asked for while one runs joins it and ends as it ends. A scheduled refresh that joins changes nothing. A refresh the person asks for that joins a scheduled one makes the rest of it the person's: it no longer waits for the schedule or its conditions, and asks its next titles in the foreground. The title being asked when it joins finishes as it began. A person who joins while a scheduled run checks its conditions gets the refresh they asked for, not the scheduled run's stop; one who joins after the scheduled run stopped starts a refresh of their own.
- **Priority.** A run nobody asked for asks each title in the background ([ADR 0030](./0030-downloads-give-way-to-reading.md)), so reading, browsing and the person's own requests come first. A call that the foreground ended, because it needed the process for another source, asks that title again once the background may go on, and the title still gets one result. At most three calls of a title end so: when the foreground ends the third, the run stops unfinished without a result for that title, so it does not count as a failure of its source, and a later refresh asks it again. A run the person joined by then goes on instead, and asks the title once more in the foreground, which the foreground does not end. A refresh the person asks for asks in the foreground, as refreshing one title on request does.
- **Conditions.** A scheduled run asks whether it is due, with the schedule, the latest finished run, the network and the battery, before it begins, again before each title, and before it asks a title again. One that is not due, waits for a condition, or finds the schedule turned off begins no run, or stops before its next title and leaves its run unfinished. The platform reports the network and whether the battery is low; the runner does not watch them during a title.
- **One title.** A title that is no longer in the library, was excluded, or is in a hidden category no longer included gets `skipped` without its source being asked. Otherwise its source is asked for its chapters, outside any transaction, and the listing, the rule's requests and the result commit in one write. A background call can wait for the foreground, so once the source is held, and again in that write, the runner reads whether the title is still refreshed; when it is not, the source is not asked, or nothing of its answer is stored, and the title gets `skipped`. A title whose source failed gets its outcome in a write of its own, which reads again whether the title is still refreshed and records `skipped` when it is not. A source that got another account during a background call is asked again. At most three calls of a title end so, and after the third the title counts as `source_failed`; the account change is the title's outcome, not its source's. The two limits count apart, so without a join a title the foreground interrupts and whose source gets another account is asked at most five times. A run the person joins asks such a title once more, in the foreground. An account that changes after the source answered, before its listing is stored, stores nothing and gives the title `source_unavailable` without asking again; that too is the title's outcome, and the next run asks it again.
- **The source of a title.** When a source can't be asked at all, because the person must sign in, a site is not approved, the extension needs the Keiyoushi Runtime, the source is turned off or the library can't use it, or the source can't be started under the permission it still has, such as when its extension's file is damaged, the extension no longer creates it or its isolated process can't be reached, its other titles in the run get the same outcome without it being asked again. A source that fails for one title, also as unavailable after its permission changed, is still asked for the next.
- **Stopping and resuming.** The run stops where it is when every call waiting for it was cancelled, as when the system ends the job that started it. A later refresh, or resuming after a restart, finds the run unfinished and goes on with the titles that have no result. It takes from the results already recorded what it learned of each source instance: a source that needed a sign-in, a site or the Keiyoushi Runtime gives that outcome to its other titles without being asked, and one recorded as turned off or unavailable does so while the library still can't use it. One that could not start is asked once more, since that is not recorded. Resuming runs as a scheduled refresh, so it waits for the schedule and its conditions; a refresh the person asks for goes on with the same run without waiting. A run whose every title has a result is only finished.

### Titles' choices

`refresh_exclusion (edition_id)` leaves a title out of every run. Only a title in the library can be excluded. Taking it back always works.

`download_rule.new_chapters` is `off` or `queue`, and `off` by default and for rules stored before. With `queue`, a refresh asks to download the chapters it adds, as a rule request ([ADR 0030](./0030-downloads-give-way-to-reading.md)), in the refresh transaction. This holds for every refresh: a scheduled or requested run, refreshing one title, and the update when a title is opened from its source. A chapter it adds is asked for only when it is unread as choosing the next unread chapters sees it, that is, not completed in its current generation and without an active read claim from a backup, and when it is neither downloaded nor requested already. A chapter that has a request keeps it. A title that is removed or not added asks for nothing, and a hidden title only when every hidden category it is in is included. Leaving a title out of runs does not stop its rule when it is refreshed on its own. Only a title in the library takes this choice. It sits beside `only_unmetered`, and setting one never changes the other.

### Removing and deleting

Removing a title keeps its exclusion, its `new_chapters` choice and its results, as it keeps its other rows ([ADR 0004](./0004-device-local-file-access-and-relink.md)). Restoring it brings back its choices. A removed title is not refreshed, and its old results go when a later run finishes. A title that leaves the library during a run, or one that was never added, gets only `skipped` in that run; a result stored before it left stays. The new tables' foreign keys do not cascade: deleting an edition that has a result or an exclusion is refused, as for its rule.

### Notices

A run is marked notified only after it finished. A run the person started posts no notice, since its results are on screen: finishing it marks it notified in the same write. A scheduled run the person joined keeps its notice. For a scheduled run, whoever posts the notice posts it under one notification ID that does not change, then marks the run notified. A run that stops between the two posts again under the same ID, which replaces the notice rather than adding a second. A finished run deleted before its notice was posted has been replaced by a newer run, whose notice covers it.

A notice uses fixed words and counts of titles that are not hidden, and never names or counts a hidden title.

### On Android

A periodic JobScheduler job starts scheduled runs. It needs no library beyond the platform, and WorkManager would add one without doing more here.

- **The job.** It has one ID that does not change. Its period is the schedule's interval. It needs an unmetered network when `refresh_unmetered_only` is on and any network otherwise, and a battery that is not low when `refresh_battery_not_low` is on. It persists across restarts, which needs `RECEIVE_BOOT_COMPLETED`, and asking for a network needs `ACCESS_NETWORK_STATE`. The shared library's manifest declares both, since its code needs them. With the schedule off the job is cancelled. The app sets the job again when it starts and after each run of the job, and a screen that changes the settings is to do the same. The job is replaced only when it differs from the pending one, so that setting it again does not start its period again. When the system refuses the job, the app logs a fixed line that names nothing of the library.
- **Conditions.** The system treats the job's conditions as hints. It may start the job without them, batch it by up to about half an hour when the app is used rarely, and stop it in Doze or after about ten minutes. So each start asks whether a run is due, and the runner asks again before each title, as above. Where Android does not say whether the battery is low, before Android 9, the app reads its level, and reads it again at each start, since the broadcasts alone may never say that a low battery recovered.
- **A start.** The start first posts the notice of a finished run that has none, then begins a due run or resumes the unfinished one. A start may be the one that creates the app's process. A stop cancels the run, which stays unfinished, and the job asks to run again only then. A run that waits for its conditions with titles left also asks to run again, also when it waits before resuming. The system chooses when. A stop gets the answer the start would give at that moment, also while the start posts its notice or cleans up, and a start that was stopped does not also report that it finished. A stop before the start read whether a run is unfinished asks to run again: a start that finds nothing to do costs little, and a lost retry costs a whole period. When a start ends or is stopped, the process that runs extensions is ended only if just the background used it and nothing uses or starts it. A source the person used stays until it was idle for its time.
- **The notice.** Notices go to one channel, "Library refresh", at low importance, under one notification ID, and a locked screen shows only that the app posted one. The job never asks for the permission to post. When the person has not given it, or has turned off the app's notices or the channel, nothing is posted and the run is still marked notified. A notice posted later, once the permission is given, would tell of a run that newer ones have replaced, and the latest results stay in the app.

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
