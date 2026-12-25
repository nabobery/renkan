# ADR 0030: Downloads give way to reading

## Status

Proposed. Amends [ADR 0012](./0012-source-calls-through-a-request-broker.md) where requests for a source take turns in the order they came: requests the person makes now come before downloads. Only one source still runs at a time, never beside a trial, and the rest of ADR 0012 still holds. Openings for downloads keep the rule of ADR 0012 that another key ends an opening, which [ADR 0015](./0015-website-sources.md) replaced for reading. Amends [ADR 0029](./0029-downloaded-chapters.md) in who commits a downloaded page and when its digest is read, as [Downloading a chapter](#downloading-a-chapter) records. The stored queue of download requests, and the queue that runs them and what wakes it, are decided here too.

## Context

ADR 0012 runs one source at a time in the isolated process ([ADR 0009](./0009-android-extensions-in-isolated-processes.md)), and [ADR 0015](./0015-website-sources.md) adds website sources to the same rule. A request for another source, or a trial, waits until every call of the source that runs is done, and requests are served in the order they came.

Downloads will ask sources for pages while nobody waits for them, one call after another and possibly for a long time. In the order of ADR 0012, a person who opens a chapter from another source would wait for a download's calls, and a download of a slow or stalled page would hold up reading for up to 90 seconds.

A download also can't hold the source for the whole chapter. The process is decided on, and waited for, while one lock is held. A download that held a source between its calls would leave a request for another source waiting with that lock, while the download's next call waited for the lock: neither would go on.

A page's address can expire. Before this decision an opening asked for its pages again only when the source refused to send an image. A server that answers an expired address with a web page, or ends a body early, left the opening with addresses that no longer work, so the pages read later through the same opening failed in the same way. **Retry** opens the chapter again, which got new addresses.

An opening for reading goes on as the source's new account after the person signs in again or changes the key, so they can read on. A download started under one account has no person to ask whether it may go on under another.

People ask for chapters to download, and rules will ask for some too, such as the next unread chapter of a title. The queue of those requests must survive a restart, keep the order the person gives it, and say why a request is not moving. A download runs for a long time while the person cancels, reorders, pauses and asks again, so a result that arrives late must never land on a request that has since changed.

A download reads the pages of a chapter through the same checks as reading and keeps each one as a file. The bytes of a page may arrive while the source still had its permission and its account, and be committed after one of them ended: the person signed out, changed the key, turned the source off, removed a site, or the extension changed. [ADR 0011](./0011-source-instances-and-remote-editions.md), [ADR 0012](./0012-source-calls-through-a-request-broker.md) and [ADR 0015](./0015-website-sources.md) store nothing that arrives after its permission or account ended, and a kept page is something stored.

A download also fails in more ways than a reader shows: a page can be damaged, the source can refuse, the person can need the process, the chapter can change, and the device can fill up. The queue has to tell these apart to decide what to do next, and some of them must not count against the chapter.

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

The outcome of an attempt applies only to a request that is still `queued`, so it never gets past a pause, a removal or a wait for the person. An attempt that is to be tried again also needs the edition to be in the library. A request paused and resumed while an attempt still runs keeps its ID, so the queue ends an attempt, and stores or drops its outcome, before it resumes the request.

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

Removing an edition pauses its requests that are queued, paused by the person, or waiting for any reason but `account_changed`, with the reason `edition_removed`. A request waiting on `account_changed` stays as it is, as the paragraph above says. Failed requests stay failed. While the edition is out of the library, none of its requests is next, none can be resumed or retried, and none of its chapters can be asked for; the same holds for an edition that was never added. Once it is restored, resuming one of these requests queues it again. The edition's downloaded copies are kept, as [ADR 0004](./0004-device-local-file-access-and-relink.md) keeps files, and retention leaves them alone. Resuming everything leaves these requests paused. Removing an edition pauses its requests in the same write that removes it, whoever removes it.

#### On this device only

`download_request` is device-only, like the tables of [ADR 0029](./0029-downloaded-chapters.md). Backups, Renkan's own copies, Mihon and Komikku exports and merges leave it out. A request needs a chapter, so it never makes a library count as not fresh.

### Downloading a chapter

One chapter is downloaded into the store of [ADR 0029](./0029-downloaded-chapters.md) through an opening for a download. [Running the queue](#running-the-queue) says which request runs next and what wakes a waiting one.

- A download asks the source nothing for a chapter that the source's last listing of its title no longer has. That holds when part of the chapter was downloaded before, and when a refresh unlists the chapter after the download began: once the source is held, and before each listing of pages or request for an image, the opening reads whether the chapter is still listed, in a short read outside any request, and ends the download when it is not. The account is checked after that read, so an account change under way is waited for and ends the opening before its request. A page whose bytes were already streaming still finishes and is kept.
- A download of a chapter opens it for a download, finds or makes the copy of the opening's revision, and keeps the pages that copy has no row for, one at a time in page order. A download that was stopped starts again at the first page without a row. Kept pages are not read again.
- Downloads reach sources through one narrow port: open a chapter for a download, read a page into a sink, keep a page, the group of sources that pause together, and a count of the changes that may let a waiting download go on. The gateway of [ADR 0012](./0012-source-calls-through-a-request-broker.md) implements it. A source read in another way can implement it without the isolated process.
- **Keeping goes through the opening.** The store writes the page, forces it to the device, reads it back against the digest the read established, and moves it into place. It then hands the commit to the opening. The opening commits in one library write that checks, while no account change can begin, that the source still has the account and the permission the opening began with, and that the copy belongs to the opening's revision. The copy's own checks follow: it is not being deleted, its revision is still the chapter's, and the page has the digest and size the library recorded. When the commit is refused, fails or is cancelled, the store reads the rows again and deletes the moved file unless a row names it. A page whose bytes arrived before the permission or account ended is not kept either. This amends [ADR 0029](./0029-downloaded-chapters.md) in two ways. The store no longer commits a page itself: whoever keeps the page commits it, and a download does so through its opening. And the store takes the page's digest from its row when the page is kept rather than when its file is begun, since the read that streams into the file may be the one that establishes it. The ordinal still comes from the row when the file is begun.
- One download at a time uses a store. The store writes one page at a time, and a page begun while another is written fails as a broken invariant.
- **How a download ends.** A download that is not cancelled and whose library and invariants hold ends in one of these outcomes, which the queue stores without reading exceptions, as the list after them says. Cancellation, a failure of the library database, and a broken invariant such as a second writer still throw.

  | Outcome | When |
  | --- | --- |
  | Complete | Every page of the revision has a row. |
  | Waiting, with a reason | The source needs signing in, asks for a site the person has not allowed, cannot be used now (turned off, connected again, signed out, a site removed, or another extension), needs the Keiyoushi Runtime, or got another account. |
  | Preempted | The person or a trial needed the source's process. |
  | Changed | The source sent other bytes, or another number of pages, than the chapter has. The copy stays as it is. |
  | Not listed | The source's last listing of the title does not have the chapter, whether it was unlisted before the download began or since. Nothing more was asked of the source. |
  | Superseded | The library has other pages for the chapter now, also when that is why a read's digest could not be stored. |
  | Released | The download is being deleted. |
  | Storage full | The device has no room for the next page and the margin. |
  | Storage unavailable | The device refused the file or gave back other bytes. |
  | Failed | A page, or the chapter's listing, failed on every try, or a page is too large in bytes or in its image's dimensions. |

- **What a request records of an outcome.** The queue stores the outcome of an attempt on the request that ran it, under the rules of [Download requests](#download-requests). The download itself changes no request.
  - Complete finishes the request.
  - Waiting is stored as `waiting` with the reason of the same name; the download reports the reasons of the request's table. Waiting on `account_changed` is the exception: the queue stores nothing, because the gateway made the request wait itself, in the write that refused the page, when it had kept a page as the account before, and one that kept none goes on as the new account. The download does not tell a source the person turned off from one that is otherwise unavailable: the queue stores `source_turned_off` when the source's row is turned off, and `source_unavailable` otherwise.
  - Preempted leaves the request `queued` and spends no attempt.
  - Changed and Superseded are stored as `failed` with `pages_changed`, which **Use new pages** retries.
  - Not listed is stored as `failed` with `retries_exhausted` until a later decision gives it a reason of its own, as the consequences below say.
  - Storage full and storage unavailable apply to the whole queue, and are kept in memory.
  - Released changes no request: whatever deleted the download decides about its request.
  - Failed keeps the request `queued` with a later `next_attempt_at`, or fails it with `retries_exhausted` once its attempts are spent.
- **Tries.** A page is tried three times. A try fails when the response is not the page (cut short, damaged, a web page, or bytes other than the digest it declared), or when the source does not answer for a reason other than those it waits for. Each failed try lists the pages again before the next, as above. The waits between tries are 2 and then 4 seconds, and they are given to the downloader, so tests take no time. Opening the chapter is tried the same way. Nothing else is tried again: a refusal waits, a preemption or a change ends the download at once, and so does a full device or a page that is too large, which fails after its first try: more bytes than a page or a read may have or the broker accepts, or an image wider, taller or with more pixels than a page may be.
- **Space.** Before a page is written, the free space must cover its declared size, or the bytes so far when the source declares none, plus a margin of 200 MiB for SQLite and the reader's spill files ([ADR 0029](./0029-downloaded-chapters.md)). The margin has not been measured on a phone yet. A full device ends the download with the page's partial file deleted.
- Cancelling a download keeps the pages kept so far and deletes the partial file of the page under way.

### Running the queue

- **One owner.** One queue per process runs the stored requests, one chapter at a time, and starts once; a second start is refused. It takes the next request in queue order, downloads it and stores the outcome of that attempt, under the request's ID and the state it was seen in, as [What a request records of an outcome](#downloading-a-chapter) says. Whatever storing the outcome returns, the attempt is over: a result that arrives for a request that changed meanwhile is dropped.
- **Checked once open.** Once the chapter is open, and before any page is kept, the queue reads the request again in a write. When it is no longer queued the attempt ends with nothing stored. When it names no revision yet, it is given the opening's, once. When it names another revision than the opening's, the attempt fails as `pages_changed` without asking for an image.
- **Retries.** A failed attempt is tried again after 1, then 5, then 30 minutes, and the fourth fails the request with `retries_exhausted`. These are starting values, not measured against real sources. The queue reads `next_attempt_at` and the attempts from the request's row, and is given its clock and its waits, so tests take no time. A changed, superseded or no longer listed chapter is not tried again, and neither is a source that refuses.
- **The source's other requests wait too.** A request that waits for its source holds that source's other queued requests back in memory, so a refusing source is asked once, until the next change of the sources. A request waiting on `account_changed` holds nothing back.
- **What wakes it.** Asking for a chapter, the person resuming a request, a change of the sources (a sign-in, a changed key, a site approved or removed, a source turned off or on again), a copy deleted, the app shown again, and the time of the next retry. The app reports each time it comes to the foreground, since a quick hide and show may leave its visibility looking unchanged. After a change of the sources, and once at every start, since a restart may have changed what a source needs, every waiting request but those waiting on `account_changed` is queued again in one write.
- **The device and the library.** A full device and one that refused a file or gave back other bytes stop the whole queue in memory, with no attempt spent. It looks again once a copy is deleted or the app is shown again, and a full device must then have more free space than the margin. When an outcome cannot be stored, the queue stops in memory too, keeps the outcome, and stores it again at the next wake before anything else starts. A resume of its request drops it, in the write that resumes it, since the resumed request has its ID and state again. After a restart the outcome is lost and the request is tried again from its first page without a row, which keeps nothing twice. A request whose chapter has a copy being deleted, as after a deletion that was interrupted, waits until the copy is gone, and the requests after it go on.
- **Only while shown.** The queue runs while the app says it is shown. Hiding it ends the download under way, which keeps its kept pages and leaves the request queued. Running in the background is not decided here.
- **What it shows.** The running request, why the whole queue stopped, and whether the download waits for its source's turn while the person or another source has the process. The port tells the last of these.
- **Ending a download.** Cancelling a request, deleting a copy and removing an edition end the running download of it first and start none meanwhile, since deleting a copy waits for its lease.

#### Confirming another account

A download that kept pages as one account goes on as another only once the person confirms it. Accounts are counted in memory, so a restart, or a new opening after a preemption, would otherwise read the next pages as the new account without anyone knowing.

Before a source gets another account, in its own write and while no page can be kept, every request of that source whose revision has a partial copy with a kept page is made to wait on `account_changed`, whatever its state. Only then does the account change. When that write fails, the account does not change and the sign-in or change of key fails, so a source with a server and a key needs nothing more. A sign-out still happens, since the person asked to stop using that account: in place of deleting the website's cookies, it keeps a fixed value in the source's secret store that says its downloads still wait to be held, and then reports the failure. That value decodes as no cookies, so the source reads as signed out and nothing of it is sent, and what the site sets while signed out does not replace it. A sign-out fails in two cases, both when the secret store fails. When that value cannot be kept either, nothing changes. When the write was stored but the cookies cannot be deleted, the requests already wait for the person and the openings of the account end, but the source stays signed in, and the person can sign out again. Before a download of the source keeps a page, the gateway reads that value once per process, under the same lock, and tries the write again. A secret that is there but can no longer be read, as after the device lost its key, counts as that value, since it may be it: such cookies hold the downloads once too, which is the safe way round, and are deleted with it. Then: once it is stored the value is deleted, the download ends and its request waits for the person; while it fails nothing is kept and the queue stops as it does when a status cannot be saved. When deleting the value fails, the next process holds the requests again and the person is asked once more, which is the safe way round. A sign-in replaces the value with its cookies only after its own write is stored. No page is kept for a request that waits on `account_changed`. A crash between the two leaves a confirmation that was not needed, which is the safe way round. A download that is open as the old account keeps nothing after the change, and one opened after it is ended when the queue reads its request once it is open. A request without a kept page is not held: nothing of the old account would be continued, so a download that the change ended before it kept a page stays queued and goes on as the new account.

A request that is no longer there cannot be held: the person may have cancelled it, before the change or while it waited. So a rule's new request for a chapter whose current revision has a partial copy with a kept page starts waiting on `account_changed`, since whose account kept that page is not known. A person's own request for it is queued, since asking for it is the confirmation, as a resume is. A request that is there keeps its state, as [One ID per request](#one-id-per-request) says.

The mark replaces a paused request's pause and a failed request's reason, since resuming or retrying either would otherwise go on as the new account. The person's resume of the request confirms the account, but only a resume of the `account_changed` wait itself: one meant for the wait the person saw before is refused. A request that had failed with `pages_changed` then runs, fails as `pages_changed` again when its pages changed, and **Use new pages** applies to it as before.

## Consequences

Opening a chapter, browsing or trying an extension while a download runs waits only for the process to switch, not for the download's calls. A page that a download was receiving is asked for again later.

A download of one source waits while the person reads from another, and until that source has been unused for 30 seconds. Downloads of the source being read go on beside reading, and share its process and its 16 requests.

A source whose address expired costs one more listing per failed read.

A download that kept pages as one account waits for the person after the account changes, also across restarts. One that kept nothing goes on as the new account.

Ending a background call relies on cancelling it and on closing its response, as ADR 0012 describes for any call. A call the extension keeps running inside the process is ended with the process.

The order, states and reasons of download requests survive a restart, and a late result cannot change the wrong request. Every request that leaves the queue or moves rewrites the positions of those after it, which costs one `UPDATE` over the queue.

Ten fixed reasons make the queue's messages exact, at the cost of a table rebuild for an eleventh. A source that stops listing a chapter has no reason of its own; it fails with `retries_exhausted` until a later decision gives it one.

A page that arrived just before the person signed out, or before a site was removed, is downloaded again later under the new account or permission. Every kept page was committed while its permission and account were still those it was read with.

A download that waits for a reason resumes only after something changes that reason. The queue has to wake it on that change, which the port's count of source changes signals.

While a read waits behind the person's reading of another source, the port says so, and the queue shows it. The signal is the same for every request in the background, which only downloads make so far.

The tries and their waits follow common practice and have not been tuned against real sources.
