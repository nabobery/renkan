# ADR 0030: Downloads give way to reading

## Status

Proposed. Amends [ADR 0012](./0012-source-calls-through-a-request-broker.md) where requests for a source take turns in the order they came: requests the person makes now come before downloads. Only one source still runs at a time, never beside a trial, and the rest of ADR 0012 still holds. Openings for downloads keep the rule of ADR 0012 that another key ends an opening, which [ADR 0015](./0015-website-sources.md) replaced for reading.

## Context

ADR 0012 runs one source at a time in the isolated process ([ADR 0009](./0009-android-extensions-in-isolated-processes.md)), and [ADR 0015](./0015-website-sources.md) adds website sources to the same rule. A request for another source, or a trial, waits until every call of the source that runs is done, and requests are served in the order they came.

Downloads will ask sources for pages while nobody waits for them, one call after another and possibly for a long time. In the order of ADR 0012, a person who opens a chapter from another source would wait for a download's calls, and a download of a slow or stalled page would hold up reading for up to 90 seconds.

A download also can't hold the source for the whole chapter. The process is decided on, and waited for, while one lock is held. A download that held a source between its calls would leave a request for another source waiting with that lock, while the download's next call waited for the lock: neither would go on.

A page's address can expire. Before this decision an opening asked for its pages again only when the source refused to send an image. A server that answers an expired address with a web page, or ends a body early, left the opening with addresses that no longer work, so the pages read later through the same opening failed in the same way. **Retry** opens the chapter again, which got new addresses.

An opening for reading goes on as the source's new account after the person signs in again or changes the key, so they can read on. A download started under one account has no person to ask whether it may go on under another.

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

## Consequences

Opening a chapter, browsing or trying an extension while a download runs waits only for the process to switch, not for the download's calls. A page that a download was receiving is asked for again later.

A download of one source waits while the person reads from another, and until that source has been unused for 30 seconds. Downloads of the source being read go on beside reading, and share its process and its 16 requests.

A source whose address expired costs one more listing per failed read.

A download that ended because of another account has to be opened again, which a later decision covers.

Ending a background call relies on cancelling it and on closing its response, as ADR 0012 describes for any call. A call the extension keeps running inside the process is ended with the process.
