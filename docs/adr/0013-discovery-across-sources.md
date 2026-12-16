# ADR 0013: Finding titles across sources

## Status

Proposed.

## Context

[ADR 0012](./0012-source-calls-through-a-request-broker.md) lets a person browse one source at a time and leaves out covers and filters. A person with several sources wants to look for a title in all of them, narrow a search the way a source allows, repeat a search, and open a link to a title on a server they set up.

Only one source runs at a time, and each runs code that may fail, stall or answer for another version of itself. Extensions describe filters as objects of their own classes, change them between versions, and may load some of them from their server.

## Decision

### Searching

- Ask each usable source in turn, and show what each one found under its own name. One that fails says why and can be asked again. It neither hides nor delays what another found beyond its turn. Equal titles are never joined, because their keys mean something only within one source.
- Bind a search to each source's connection at the time. Results of a source that was turned off or connected anew leave the list. Further pages, links and opened results are asked only of the connection they came from. A chapter chosen for reading is stored first, and from then on opens like any other under the permission its source has then. Another key for a source ends the search before it is stored, since it may belong to another account. What is asked of the source meanwhile waits until the key is stored or refused. Reading and adding still need the permission that ADR 0011 describes.
- Stop the rest of a search while the person has a title from it open, since the title's source needs the one place there is, and continue it afterwards. Nothing is searched while its screen is closed, and nothing is tried again unasked.

### Links

- Open only links to a title on a server the person set up. The address is compared with each such server and translated into the title's key by what Renkan knows of the extension, so a link is never sent to a source as a search. A link to anything else is asked of no source.
- Accept text shared from another app, up to 4,096 characters, and put it into the search field. An earlier search ends, and nothing is asked until the person searches, because any app can send text.

### Filters and saved searches

- Let the isolated process describe its filters as plain data, at most 8 groups deep and with at most 20,000 filters and options in all, and send back only what the person changed. Renkan never creates or reads an object of the extension.
- Name a choice by the names of its groups, its filter and its option, not by position. Where several have one name, keep which of how many it was, so that another number of them makes it unknown. If a choice no longer fits what the source offers, the search is refused with that reason. It is never run without the choice or with another one.
- Keep saved searches per source instance, as the text and those choices. Each account set up as a source of its own has its own ones. Like the titles of a source, they stay when its key changes or its extension is updated.
- Give extensions no place for files. Filters that one loads from its server and keeps in a file are therefore missing, and the filter screen says they may be. Komga 1.6.77 does this for its libraries, genres, writers and publishers.

### Details and covers

- Show the details a source gives with a title's chapters, and store none of them. Offer its web page only when that is on the person's own server.
- Let the extension request a cover with its own client, like a page, so the request passes the same broker. Check and decode the image within the reader's limits for memory, at most 8 MiB and 40 million pixels, at the size of a list and two at a time. Keep up to 12 MiB of recent ones in memory only, beside the reader's limit for decoded pixels, so that a list never holds memory a page waits for. A cover that fails leaves an empty place.
- Show covers while browsing one source, not in a search of all, where each would start a process again.

### Chapters

- Keep a chapter's number and each of its groups as the source gave them, and give them back when its pages are asked for, because some extensions need them to find the pages. Neither is part of the chapter's identity.

## Consequences

This replaces what ADR 0012 says about covers and filters. Its other limits remain.

A search of many sources takes as long as all of them together, up to 90 seconds for each that does not answer.

A saved search can stop working when an extension renames a filter. It then says so, and the person chooses again.

Only Komga can be set up, so only its links open and only its sources are searched. Sources on public websites need rules of their own for their servers, for signing in on a web page and for images they change. They can use this search, these filters and these covers without changing them.
