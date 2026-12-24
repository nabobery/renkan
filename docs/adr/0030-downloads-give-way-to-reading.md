# ADR 0030: Downloads give way to reading

## Status

Proposed. Amends [ADR 0012](./0012-source-calls-through-a-request-broker.md) where requests for a source take turns in the order they came: requests the person makes now come before downloads. Only one source still runs at a time, never beside a trial, and the rest of ADR 0012 still holds. Openings for downloads keep the rule of ADR 0012 that another key ends an opening, which [ADR 0015](./0015-website-sources.md) replaced for reading. The stored queue of download requests is decided here too; the queue that runs them, and what wakes it, are not built yet.

## Context

ADR 0012 runs one source at a time in the isolated process ([ADR 0009](./0009-android-extensions-in-isolated-processes.md)), and [ADR 0015](./0015-website-sources.md) adds website sources to the same rule. A request for another source, or a trial, waits until every call of the source that runs is done, and requests are served in the order they came.

Downloads will ask sources for pages while nobody waits for them, one call after another and possibly for a long time. In the order of ADR 0012, a person who opens a chapter from another source would wait for a download's calls, and a download of a slow or stalled page would hold up reading for up to 90 seconds.

A download also can't hold the source for the whole chapter. The process is decided on, and waited for, while one lock is held. A download that held a source between its calls would leave a request for another source waiting with that lock, while the download's next call waited for the lock: neither would go on.

A page's address can expire. Before this decision an opening asked for its pages again only when the source refused to send an image. A server that answers an expired address with a web page, or ends a body early, left the opening with addresses that no longer work, so the pages read later through the same opening failed in the same way. **Retry** opens the chapter again, which got new addresses.

An opening for reading goes on as the source's new account after the person signs in again or changes the key, so they can read on. A download started under one account has no person to ask whether it may go on under another.

People ask for chapters to download, and rules will ask for some too, such as the next unread chapter of a title. The queue of those requests must survive a restart, keep the order the person gives it, and say why a request is not moving. A download runs for a long time while the person cancels, reorders, pauses and asks again, so a result that arrives late must never land on a request that has since changed.

## Decision

### Priority

- Every request for a source is either in the foreground or in the background, and says which each time it asks for the process. Nothing holds a source between calls. Reading, browsing, searching, covers, adding, linking and refreshing a title on request are foreground. Downloads are background. A refresh the person did not ask for will be background too.
- Foreground requests take turns in the order they reach the session's turn. One that first has to end a background call of another source can be overtaken meanwhile by one for the source already running, which only shares that source.
- A background request never waits for a source while the decision of what runs next is held. It waits outside it, and only then takes its turn when nothing has to wait.
- A background request also reads what its source needs to start, such as the extension's file and the source's key or cookies, before it takes its turn, outside the turn of any source. Keys and cookies are kept in one shared store, so a foreground start of another source may still wait while a background request reads them. In its turn it checks again whether the source may start, under the same permission and, for a download, the same account, and only then starts it. What it read is used for that one turn, and read again for a later one.
- A background request waits while a foreground request waits. It shares the source that runs when that is its own source.
- A background request for another source waits until the source the foreground used has ended, which happens 30 seconds after its last call at the latest. A pause while the person reads therefore doesn't start another process for a download and again for the next page. A source that only the background used makes room once its calls are done.
- A foreground request for another source, and a trial, end background calls at once. The call is cancelled, a response still on its way is closed, and the process makes room without waiting for it. The background caller gets `SourcePreemptedException`, which counts as neither a failure of the page nor one of the source, so nothing it tried counts against it. A background start of another source also gives way, and starts again later.
- A foreground request for the same source shares the source with the background calls and ends none of them.

### Openings for downloads

- An opening for a download keeps the permission the source had when it was opened, also when the chapter's pages were stored before and need to be listed again. A permission that changes ends it, as for reading.
- It keeps the account it was opened with. Once the source gets another account, the opening and its reads end with `AccountChangedException`, also when the account changes while the pages are first listed. They ask the source nothing more, start no source and store or establish nothing. The account is checked again just before a source starts for them and before each request, since waiting for a turn may last while the account changes. A new opening reads as the new account.
- The first complete, valid read of a page still sets its digest ([ADR 0012](./0012-source-calls-through-a-request-broker.md)), whether it was for reading or a download. Both may read the same page at once, and the later one is compared with the first.
- When reading and a download first open a chapter at the same time, both use the pages the first of them stored. A listing with another number of pages counts as changed pages, and so does a listing that arrives once those pages were replaced too.

### Listing again after a failed read

- After any failed read of a page, the next read through the same opening asks the source for the pages again: a refused image, a body that is short, longer or damaged, a web page in place of an image, or bytes other than those established. This applies to reading too, so the pages a reader loads after such a page are asked for at new addresses.
- A read that was cancelled, or ended because the foreground needed the process, lists nothing again.
- Pages listed again after another read did so already are not listed a third time.

### Download requests

`download_request` holds the queue, at most one request for each chapter.

#### One ID per request

A request has its own ID, a random lowercase UUID. A chapter asked for again after its request was cancelled or finished gets a new request with a new ID, at the end of the queue.

Asking for a chapter that already has a request keeps that request as it is: its ID, its place and its state. When a person asks for what a rule asked for, the request becomes the person's. A rule never takes a request from the person.

Only chapters of editions in the library can be asked for. Asking for a chapter that is missing or whose edition was removed is refused, and nothing in that write is stored.

#### Every change names the request and the state it was seen in

Finishing an attempt, pausing, resuming, retrying, moving, cancelling and choosing new pages each name the request's ID and the state the caller saw it in. When the request is gone or in another state, nothing changes and the caller is told. A download that finishes after its request was cancelled, paused or asked for again therefore changes nothing, because the new request has another ID and the paused one another state.

The outcome of an attempt applies only to a request that is still `queued`, so it never gets past a pause, a removal or a wait for the person. An attempt that is to be tried again also needs the edition to be in the library. A request paused and resumed while an attempt still runs keeps its ID, so the queue ends an attempt before it resumes the request.

#### Order

`position` is the person's order of the queue, counted from 0. It stays dense, from 0 to n − 1: a new request goes to the end, moving a request shifts those between its old and new place by one, and a request that is cancelled or done closes its gap. `sequence` is given once, when the request is made, and never changes: each new request gets a sequence higher than every request then in the queue. The queue is ordered by position, then sequence. Positions are not unique in the schema, because SQLite checks a unique column row by row while one `UPDATE` shifts them, and the sequence breaks any tie. Moving a request does not change its state, so the attempt that runs it can still finish it.

#### States and reasons

A request is `queued`, `waiting`, `paused` or `failed`. Every state but `queued` has a reason, and each reason belongs to one state. The schema checks both, so a word added later needs the table to be rebuilt.

| State | Reason | Meaning |
| --- | --- | --- |
| `waiting` | `sign_in_needed` | The source needs the person to sign in. |
| `waiting` | `site_not_approved` | The source needs a website the person has not approved ([ADR 0015](./0015-website-sources.md)). |
| `waiting` | `source_unavailable` | The source, its extension or its repository is missing, or its extension has not passed its trial. |
| `waiting` | `source_turned_off` | The person turned the source off. |
| `waiting` | `runtime_unsupported` | The extension needs a runtime this build cannot run ([ADR 0010](./0010-extension-runtime-and-source-listing.md)). |
| `waiting` | `account_changed` | The source has another account than the one the download began with. |
| `paused` | `by_person` | The person paused it, or paused everything. |
| `paused` | `edition_removed` | The chapter's edition was removed from the library. |
| `failed` | `retries_exhausted` | The chapter could not be opened, or a page read, within the attempts allowed. |
| `failed` | `pages_changed` | The source lists other pages than the revision the request downloads. |

A source that refuses for now makes the request wait without spending an attempt. Resuming a waiting request queues it again.

A request waiting on `account_changed` needs the person to confirm that the download may go on as the new account. Pausing one request, pausing everything and removing its edition leave such a request as it is, since it does not run anyway, so no later resume of everything or restoration lets it run under the new account. Only the person's own resume of that request, which is the confirmation, or cancelling it ends the wait. Turning a source off and its extension going missing are told apart because the person can undo the first in Renkan.

A failed attempt that will be tried again keeps the request `queued` and sets `next_attempt_at`, and the queue skips it until then. Such an attempt, and one that fails the request, count in `attempts`. Retrying a failed request queues it with no attempts spent.

A request names the revision whose pages it downloads: the chapter's current one when it is asked for, or none until the chapter's pages are first known. A foreign key through `manifest_revision (chapter_id, id)` keeps it a revision of the same chapter. A request that names no revision yet is given the one its first listing stored, once and in any state. Only a failed request can be pointed at other pages, so a late result of an attempt never lands on pages it did not download. **Use new pages** points a request that failed with `pages_changed` at the new revision and retries it.

Whether the network may be used and whether the device is full apply to the whole queue. They are kept in memory and need no reason on any request.

#### Removing an edition

Removing an edition pauses its requests that are queued, waiting or paused by the person, with the reason `edition_removed`. Failed requests stay failed. While the edition is out of the library, none of its requests is next, none can be resumed or retried, and none of its chapters can be asked for; the same holds for an edition that was never added. Once it is restored, resuming one of these requests queues it again. The edition's downloaded copies are kept, as [ADR 0004](./0004-device-local-file-access-and-relink.md) keeps files, and retention leaves them alone. Resuming everything leaves these requests paused. The queue will make this call when an edition is removed.

#### On this device only

`download_request` is device-only, like the tables of [ADR 0029](./0029-downloaded-chapters.md). Backups, Renkan's own copies, Mihon and Komikku exports and merges leave it out. A request needs a chapter, so it never makes a library count as not fresh.

## Consequences

Opening a chapter, browsing or trying an extension while a download runs waits only for the process to switch, not for the download's calls. A page that a download was receiving is asked for again later.

A download of one source waits while the person reads from another, and until that source has been unused for 30 seconds. Downloads of the source being read go on beside reading, and share its process and its 16 requests.

A source whose address expired costs one more listing per failed read.

A download that ended because of another account has to be opened again, which a later decision covers.

Ending a background call relies on cancelling it and on closing its response, as ADR 0012 describes for any call. A call the extension keeps running inside the process is ended with the process.

The order, states and reasons of download requests survive a restart, and a late result cannot change the wrong request. Every request that leaves the queue or moves rewrites the positions of those after it, which costs one `UPDATE` over the queue.

Ten fixed reasons make the queue's messages exact, at the cost of a table rebuild for an eleventh. A source that stops listing a chapter has no reason of its own; it fails with `retries_exhausted` until a later decision gives it one.
