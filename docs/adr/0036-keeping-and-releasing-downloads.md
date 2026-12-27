# ADR 0036 — Keeping and releasing downloads

## Status

Proposed. Extends [downloaded chapters](./0029-downloaded-chapters.md) and [device settings](./0031-device-settings.md).

## Context

A completed chapter can take up space long after reading ends. Someone may also return to a chapter, want a particular translation or keep a previous version of its pages. A read mark can come without a reading date, and reading history survives a reset. Neither history nor the date a download began tells us when to release it.

## Decision

**Keep** protects one downloaded revision until the person stops keeping it. Choosing **Use new pages** leaves earlier copies alone until the replacement is complete. At that point earlier copies, including partial ones, go unless kept. This applies even with retention off. No automatic pass releases any revision of an open chapter or a removed edition.

For current copies the device starts with retention off. The person can release completed copies after a delay or keep the last N eligible completed chapters of each title in chapter order. Each edition counts separately. The reader's chapter order comes from the source. Partial, kept, bookmarked, unread, open and reread chapters are excluded and do not use up the N places. Only completion in the current [reading generation](./0006-reading-progress-generations-and-completion.md) counts. Imported read claims alone never count.

Schema version 23 adds the nullable integer `offline_copy.eligible_since` and the device-local flag `chapter_completion.rereading`. A pass first seeing a complete download with a current completion records the time in epoch milliseconds, even with retention off. A missing time never qualifies for immediate release under a delay. A clock that goes back cannot move that first observation earlier.

Opening a completed chapter again marks its current reading generation as a reread, even if it has no download yet. The mark protects copies downloaded during or after that session. **Mark as unread** starts a new generation and clears the chapter’s eligibility times in the same write. The old generation’s mark no longer applies. Recompletion starts a fresh delay. None of these operations invents a history row or moves a reading position.

The device setting `download_retention` holds one complete rule. Missing or invalid values mean off. Before changing it the app lists the copies that would go now and the bytes they occupy. A delay may already have passed when the person enables it. Confirming checks that list again in the write that saves the setting and marks the copies. A changed list requires another preview. Cancelling leaves the previous rule in force.

The app checks at startup after file reconciliation, after reading or downloading a chapter finishes, when the reader closes, and when the rule changes or a copy loses Keep. There is no timer or background job. The store excludes leases from automatic selection and holds its lease lock through marking. Explicit deletion stops a running download of that chapter first and waits for remaining leases. The queue can download the chapter again if its request stays queued. The store commits `releasing` before removing files and forgets rows only after file deletion. Startup finishes an interrupted deletion.

Storage use sums the byte counts of committed pages, overall and per edition. This includes partial and older copies and excludes the database, filesystem overhead, temporary downloads and the reader's separate spill files. Hidden titles and chapters have generic labels. The setting and download rows stay on the device.

## Consequences

A copy can outlast its delay until the next pass. A completion made before the upgrade gets its first observation after the upgrade. Time spent with retention off can count toward a later delay. A fresh download of a completed chapter gets its own clock. A failed deletion can keep occupying space until the next start.
