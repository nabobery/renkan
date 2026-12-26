# ADR 0011: Source instances own the identity of remote editions

## Status

Proposed. [ADR 0019](./0019-imported-titles-without-pages.md) lets an import store categories for a title that is not added. [ADR 0035](./0035-refreshing-the-library-on-a-schedule.md) refreshes titles in the library on a schedule, and lets a refresh ask to download the chapters it adds.

## Context

[ADR 0002](./0002-sqlite-identity-and-forward-only-schema.md) gives series, editions and chapters app-owned IDs. [ADR 0010](./0010-extension-runtime-and-source-listing.md) makes an extension version active only when it creates the sources its repository lists. For local files, the library finds an existing chapter through its file binding. An edition from a source has no file, and before it is read it has no pages either.

What a source reports is not unique by itself. One extension can provide several sources that use the same paths for different servers. One source can be set up for two accounts on one server, and two repositories can offer the same package. Titles, chapter numbers and translations repeat. Names and order change when a source is refreshed, and page addresses can expire.

## Decision

- Give every configured source an app-owned `SourceInstanceId`. Its configuration is the package that provides it, the exact 64-bit source ID, the server the person set, and a profile. Its origin is one repository and one signer. When the source is set up or connected again, that repository must have the package active and list the source for exactly that version. The configuration never changes. Two instances of one origin cannot have the same configuration, and another server, profile or origin is another instance with its own library.
- Make the profile an app-owned ID that only says two configurations are separate. Store no account name, password, token or cookie with it. Refuse a server address with a user name, password, query or fragment. Secrets belong to platform storage under the instance ID.
- Find an edition by its instance, series key and optional edition key, and a chapter by its edition and chapter key. Keys are opaque text, stored verbatim. One with a NUL character or half of a surrogate pair is refused, because SQLite drivers cut or replace such text, and two keys could become one. A listing that repeats a chapter key is refused as a whole, and the one stored before stays. An address that expires or carries a token is not a key. The library cannot detect one, so whoever translates a source's answers must leave it out.
- Keep this mapping in its own tables, `source_instance`, `remote_edition` and `remote_chapter`. The source reference of locally imported series stays as it is and never matches a remote edition. Adding a remote edition never goes through the file import.
- Create a remote chapter without a manifest revision, pages or a file binding. The library lists it as unresolved. It can be bookmarked, but not opened or marked read or unread, until its pages are known.
- Update names, numbers, translations and order on refresh, and keep every ID. Editions of one series share its title, and the answer stored last sets it. A chapter the source no longer lists stays, marked as not listed, with its reading state. The same key later finds it again.
- Never join entries because their titles match. The library can report editions with the same title, ignoring case and spacing, so the interface can ask before adding a separate one.
- Store an answer only while the request it belongs to is current. Turning a source off or on, connecting it again, replacing its extension, or turning off or removing its repository ends its requests for good. So does replacing, removing or turning off the Keiyoushi Runtime, for every source, because the library does not know which extensions use it. Each instance records the extension and Runtime versions it could last use, and these are compared after each such change and before every commit, so undoing one, even in the same write, does not revive a request from before it. A catalog refresh, a check of the active version or a failed trial of another one ends nothing. A newer refresh of an edition, or removing the edition, ends that edition's earlier refreshes.
- Let the person read a title before adding it. Opening a chapter from a source stores its edition as not added, with the same IDs it would have in the library. Settled reading then saves progress and recent history through the writer local chapters use. Searching, opening and restoring a place save neither. A title that is not added is in neither the library nor the removed editions, counts toward neither, and cannot be a favorite, join a category or be removed. Its recent chapters still open and lead to their neighbours. Adding it later keeps its IDs, progress, marks and history, within the same source instance only.
- Let the person read a removed title again from its source too. Opening it, reading, moving to a neighbour and closing leave it removed. Settled reading is saved under the same IDs, and the title stays out of the library and recent history until the person restores it or adds it again, which shows that reading. A removed edition of local files does not open.
- Refresh only editions in the library without the person asking. Opening a title from its source may update its listing, for example to find a new chapter, through a separate request that is also allowed for a title that is removed or not added. That update changes no membership, and removing the title meanwhile ends it like any other. A refresh, and such an update, report the chapters the source listed for the first time, also those only a backup had until then. In the same write, the title's rules may ask to download them ([ADR 0035](./0035-refreshing-the-library-on-a-schedule.md)), which they never do for a title that is removed or not added.
- Let only the person bring back or reattach anything. A refresh cannot restore a removed edition. Adding it again restores its IDs. Removing a repository disconnects its sources and keeps their libraries, labels and last address. Adding the repository again connects nothing. Connecting a source again needs its instance, the connection the decision was based on, and an approved origin.

## Consequences

Progress, history and bookmarks survive a source that is renamed, reordered, turned off, removed or connected again, and two accounts never share them.

A person who sets up the same server under another address, such as after moving from HTTP to HTTPS, gets a separate library. Moving an instance to another server would need its own explicit decision.

A source that changes its keys looks like one that dropped its chapters and listed new ones. Nothing is joined automatically then.

Titles that were only read are not loaded with the library. Opening one finds it by chapter ID and loads that title alone. Removed titles are still loaded for the list of removed editions, as before.

A chapter that was opened and left without moving leaves its edition stored and shown nowhere. Nothing deletes these editions yet.

Once a repository lists a newer version of an extension, its sources can be set up or connected again only after the extension is updated. What was set up before keeps working.

A current request does not say that the extension can run. Whether its file is damaged is known only while Renkan runs, and an update may no longer create a source that was set up. Whoever asks a source checks both. The instance and its library stay either way.

Instances are never deleted, because their editions refer to them.

Searching a source, reading its chapters, storing their pages and showing sources in the interface are not part of this decision.
