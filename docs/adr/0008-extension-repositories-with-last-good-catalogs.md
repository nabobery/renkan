# ADR 0008: Extension repositories with guarded last-good catalogs

## Status

Proposed.

## Context

[ADR 0007](./0007-strict-extension-catalog-decoding.md) decodes one extension index and records the address of a separate package list without fetching it. Reading from online sources first needs the repositories a person chose, kept on the device and usable offline.

A repository is a third-party server. It can be slow, fail, answer after the person removed it, redirect elsewhere, or keep its package list on another server. A redirect or list address can also point at a device on the person's own network. Storage is one SQLite database with a single writer, shared with the library.

## Decision

- Fetch a repository only when the person adds or refreshes it, or allows something it asked. Never fetch at app start, and never fetch icons, packages or other addresses in a catalog.
- Keep repositories in the library's database, opened once and shared. Give each a generated ID, so adding a removed address again makes a new repository. Store catalogs per repository: two repositories may publish the same package or source ID. Nothing in the library refers to these tables, and removing a repository deletes only its own rows.
- Run every refresh as its own job, up to eight at once, each for at most 60 seconds. Take a ticket in one transaction, fetch and decode outside any transaction, and publish in another. The ticket names the repository, its request number and its snapshot number. Publishing checks all three and that the repository is enabled, then replaces the whole catalog. Another refresh, a publication, a recorded failure, disabling and removing each end the ticket.
- A failed refresh records its reason and time and keeps the last catalog. A cancelled one records nothing: whether it was cancelled is checked once more right before the commit.
- Read what is shown from the database after the commit it reflects, including after a cancellation, because a cancellation can arrive once the commit is done.
- Accept only HTTPS addresses without credentials or a fragment. Refuse hosts that a system may read as an IP address although they look like a name.
- Follow redirects and the separate list within the repository's origin, with at most five redirects per refresh. Ask before contacting another origin, and remember the answer for that repository only.
- Refuse a redirect or list address on this device or its local network unless the repository is itself there. For another origin, check the addresses its name resolves to as well. Links within the repository's origin are not checked again: they reach the host the person added, which must still prove its name with a trusted certificate.
- Ask before replacing a catalog with one that states a different signing key. The statement is the repository's own and proves nothing about a package.
- List only extensions declared safe until the person adds other kinds of content. Show extensions this version cannot use, with the reason.
- Use the platform's HTTP client and add no dependency. Send no cookies or identifiers. Bound the body while reading it, and over TLS also bound the headers and trailers, because Android's client keeps any number of them. Android refuses cleartext traffic. A separate `fixture` build type accepts plain HTTP from the device itself, to replay test data.

## Consequences

A slow or broken repository leaves the other repositories, its own last catalog and the library as they were. More than eight stalled repositories delay the rest, for at most the deadline each.

The address check and the connection each resolve the host name. A server that changes its DNS answer between them can still lead to a local address. Closing this gap needs a client that connects to the checked address.

An abandoned connection is closed when the platform releases it, which can take the 15-second read timeout and a few seconds more. The refresh itself ends at once and does not wait for it.

Listing an extension neither installs nor trusts it, and no installed extension is recorded yet. Removing a repository says that extensions installed on the device stay. Only Android offers repositories so far. The storage and screens are shared, and the fetching code also runs on the desktop JVM, where its tests run. On iOS the bundled SQLite driver cuts text at a NUL character, so a catalog containing one would not be read back as published. Settle that before iOS offers repositories.
