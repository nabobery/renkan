# ADR 0012: Source calls through a request broker

## Status

Proposed. [ADR 0029](./0029-downloaded-chapters.md) keeps the pages of chapters the person downloads, so those can be read offline. [ADR 0030](./0030-downloads-give-way-to-reading.md) puts requests the person makes before downloads, where this one serves requests for a source in the order they came.

## Context

[ADR 0009](./0009-android-extensions-in-isolated-processes.md) runs extension code only in an isolated process, which has no network. [ADR 0010](./0010-extension-runtime-and-source-listing.md) lets an extension create its sources there and refuses their requests. [ADR 0011](./0011-source-instances-and-remote-editions.md) gives titles and chapters from a source their identity. Nothing yet asks a source for anything.

Published extensions build their own OkHttp client from one their app provides, and add interceptors for signing in, rate limits and changed answers. They read their settings, including an API key, as they are created. They expect to send and receive complete HTTP messages.

Android reuses one process for an isolated service, so two sources, or a source and a trial, would share it. Closing a pipe does not end a read of it that has already blocked.

## Decision

### Running a source

- Ask a source only through a process started for it from the active version of its extension. Right before each start, check again that the version is active and its repository is on, and compare the file with its SHA-256. A source gets no new trial record, because that version already passed its trial.
- Run one source at a time, and never beside a trial. A process serves one source instance with one key. It ends 30 seconds after its last call, when another instance or a trial needs its place, or when its source, extension or key changes.
- Let calls to one running source overlap, because the reader loads pages side by side. Listing a title's chapters is the exception, since extensions keep state between its steps.
- Treat every answer as untrusted: bounded in size, decoded strictly, and text that storage would refuse is refused first. A page's address is never stored, because it can expire.
- Refuse an extension that uses the Keiyoushi Runtime for now. Running one needs the Runtime beside it, which a source process does not start yet.

### Requests

- Give the extension's client a socket whose other end is Renkan. The extension's interceptors run as their author wrote them, and each resulting request crosses the process boundary as a method, an address, headers and a body. Renkan makes the request.
- Send it only to the server the person set, with the same scheme, host and port, and below its path as it is written there. Follow no redirect: the extension sees it and may ask for the next address, which is checked the same way. Only `GET`, `HEAD` and `POST` are sent.
- Refuse a path that servers may read in different ways, because one of those readings can lie outside the server's path. Dots may start a segment only as part of a plain name. A slash, backslash, dot or percent sign may not be encoded, and whatever else is encoded must be valid UTF-8 without control characters. Refuse a header whose name is not a plain HTTP token, because a server could read it as another header.
- Accept only `https://`. The build for trying local fixtures also accepts `http://` on the device itself.
- End each request after 60 seconds and each call after 90, including the time its answer or image takes to arrive, and an answer's body after 64 MiB. An answer the extension leaves unread ends with its request, so it cannot use up the 16 requests a source may have open. Cancelling ends the request at the server's connection as well as both ends of the pipe, so a read that has stalled is released. A source that has not fully answered a call by then is not asked again. Its process ends when the next source or trial needs its place, and after 30 seconds without use at the latest.

### Signing in

- Keep the key on Renkan's side. The extension gets a fixed placeholder where it expects the key. Renkan drops what the extension says about signing in and adds the key to each permitted request. Cookies are neither sent nor kept, and an answer that sets one loses that header, as does any header that repeats the key. Answer bodies are passed on unread, so a server that writes the key into one shows it to the extension.
- Encrypt each key with a key the Android Keystore does not hand out, bind it to its source instance, and keep it in a file outside backups. The library database, logs and messages never contain it. When the device loses its Keystore key, the source asks for its own again.
- Set up only extensions whose settings Renkan knows, starting with Komga. An extension does not say which of its settings is a secret, and passing one through would hand it to the extension's code. The person's server address is not treated as a secret.

### Reading

- Let a person open a chapter whose pages are not known yet. This replaces the rule in ADR 0011 that it cannot be opened. Opening asks for its pages while the reader shows that it loads, so waiting, failing and trying again look the same as for any chapter. Marking it read still needs its pages.
- Ask for a chapter's pages when it is first opened, and store their number and order as a manifest revision without digests. Read and check each image like one from an archive. The first complete, valid image sets its page's digest, and only then is the page shown. Every later read asks the library again in the same way, in a transaction that checks that the source may still be used.
- Compare every later image with that digest. The first digest is a point of comparison. It does not prove that the server sent the right page, or that this device can draw it: as with an archive, an image can pass the checks and still fail to decode. Should the server replace such an image, **Use new pages** accepts the new one.
- When an image or the number of pages differs, show nothing of it and say so. Only the person can choose **Use new pages**, which appends a revision and starts the chapter again from its first page.
- Open a known chapter without asking the source, so its place, marks and number of pages are there offline. Images are not kept, so each page then says why it cannot be shown and can be tried again.
- Ask for the pages around the view and for those the person retries, and for no others. **Retry** asks again for the pages that failed, keeps those that were read, and asks for no skipped one.
- Never ask a source for a page just to complete a chapter, also after it was resumed. For these chapters this replaces the part of item 4 of [ADR 0006](0006-reading-progress-generations-and-completion.md) that checks skipped pages at the end. The rest of that item stands, so such a chapter is completed only when every page was read and decoded in one visit.
- When the person stays at the end of such a chapter and a page failed or was not read in this visit, offer **Mark as read** over the pages without holding up reading. The person can dismiss the offer, since it covers part of the last page, and it stays away until they leave the end and reach it again. It records what marking the chapter in the library records, against the revision and generation the reader opened. It works for a title that was only browsed or was removed, which stays out of the library. Opening, restoring or resizing at the end offers nothing.
- Use one permission, as ADR 0011 describes it, and one key for all of one opening. Turning the source off, replacing its extension or changing its key ends it, and what arrives after that is not stored. **Retry** opens the chapter again.

## Consequences

A person can browse and search their own Komga server, read a title before or after adding it, and resume it, without giving the extension's code the network, the library or the key. Other extensions install and start as before, but cannot be set up.

An extension can still send what it knows, such as search text and what is being read, to the server the person set, and nowhere else. It can also show anything as a title or a page.

Switching between two sources, or trying an extension while reading, starts a process each time. A slow call of one source delays the other.

A chapter from a source that is read over two visits stays unread until the person marks it, because evidence from the earlier visit is not kept. Jumping to its last page costs only the pages around it, whatever the chapter's length.

Pages cannot be read offline. Covers, filters, sources that need a web page to sign in, servers that keep images on another host, and requests over WebSocket do not work.

A key given to one source is not shared with another. Two accounts on one server use two of the sources an extension provides, or another extension. A server moved to another address is a new source with its own library.
