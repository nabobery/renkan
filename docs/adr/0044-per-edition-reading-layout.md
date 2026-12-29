# ADR 0044: A reading layout per edition

## Status

Accepted. Built: the table, reading, setting and clearing a layout, its place among the device-only tables, opening a chapter with it, and the controls on a title's page that set and reset it.

## Context

A chapter's reading position stores the mode and direction it was read in ([ADR 0002](./0002-sqlite-identity-and-forward-only-schema.md)), so each chapter reopens as it was left. A person who reads a right-to-left title in two pages has to choose that layout again in every chapter they have not opened yet. They need a way to tell the library how one title reads.

Reading positions travel in backups and Renkan's copies, and they describe reading that happened. A chosen layout says how the person wants a title shown on one screen. A layout that suits a phone held upright may not suit a desktop window, so it belongs to the device, like the settings of [ADR 0031](./0031-device-settings.md).

## Decision

### One optional layout per edition

`edition_reading_layout (edition_id, mode, direction)` is a STRICT table with at most one row per edition. `edition_id` is its primary key and refers to `edition (id)`. An edition without a row has no chosen layout. Version 24 of the schema adds the table empty, so neither a new library nor an upgraded one has a layout until the person chooses one.

Mode and direction are required and use the stored codes of `ReadingMode` and `ReadingDirection`. A CHECK admits only the pairs the reader can show:

- `continuous` with `top_to_bottom`;
- `single_page` or `two_pages` with `left_to_right`, `right_to_left` or `top_to_bottom`.

`ReadingLayout` checks the same rule in code, so a continuous layout with another direction can't be made.

Like the edition's other rows, the foreign key has no cascade, and deleting an edition that has a layout is refused. Removing an edition only hides it ([ADR 0004](./0004-device-local-file-access-and-relink.md)), so it keeps its layout, and restoring it brings the layout back.

### Storage

`LibraryReader.readingLayout(editionId)` returns the layout, or null without one. `LibraryWriter.setReadingLayout(editionId, layout)` stores it, replacing any earlier one, and refuses an edition the library doesn't have. `LibraryWriter.clearReadingLayout(editionId)` removes it, and does nothing when there is none. None of them reads or writes reading progress, completions, history or chapter positions.

### On this device only

The table stays out of backups, Renkan's own backup copies, Mihon, Komikku and Aidoku exports, merges, and any later sync. A restore or merge never writes or deletes a row of it. The inventory test lists its columns as device-only, as it does the tables of ADR 0031.

### Reset

Resetting a title's layout clears its row. It doesn't rewrite chapter history or the mode and direction saved with each chapter's position.

### Which layout a chapter opens with

When a chapter opens, its layout comes from the first of these that it has:

1. The edition's chosen layout, when it has one.
2. The layout carried from the chapter the person was just reading, when they move on to the next chapter.
3. The layout stored with the chapter's own reading position.
4. Continuous, top to bottom.

Choosing a layout for an edition, or clearing it, only changes the row. It never writes progress, so a chapter's position and furthest point stay until the person reads it again.

`LibraryController` reads the chosen layout in the same read as the chapter's progress and revisions, and gives it to the reader session when the session is made. It doesn't call `setLayout`, so opening a chapter in the chosen layout writes no position, history or furthest point. A chapter keeps opening at its own saved place, or at the start or end of the chapter it was opened from, whatever its layout. The same rule applies to the next and previous chapter, to reading new pages from a source, and after a chapter starts over or the library restarts. A chapter that is already open keeps its layout when the person chooses or resets the edition's.

### Where the person chooses it

`LibraryEdition.readingLayout` shows the chosen layout, and `LocalLibrary.setReadingLayout(editionId, layout)` sets it, or resets it with null. It is queued like the library's other changes, such as favorites. `LibraryController` keeps the layout asked for, per edition and in memory, until its write ends: the listing shows it at once, and a chapter of that edition opens with it even while earlier changes hold the queue. A write that fails, or that a closing library refuses, is forgotten, and the listing that follows shows the stored layout again. Recording a request and queueing its write happen together, so writes are saved in the order they were asked for. The write holds the lock under which a listing is read and shown, so no listing read before the write is shown after its request is forgotten.

A title's **More actions** menu has **Layout for this title…**, beside **Categories…**. It opens a dialog that says how the title's chapters open, with the reader's choices: Continuous, Single page or Two pages, then a reading direction for the paged modes, **Reset layout** and **Done**. Each choice applies at once and builds on the layout the listing shows, so a choice made after closing the dialog or leaving the title still builds on one that waits to be saved. Choosing a paged mode for a title without a layout starts it right to left, as the reader's sheet does. Each choice is a chip that takes focus and activates with Enter or Space. The menu item is disabled while the library can't be written. A dialog keeps the chapter list where it was on a small screen.

The reader's **Reading mode** sheet stays as it was: it changes only the chapter being read, and the next chapter carries that choice only when the title has no layout of its own. Setting a title's layout is a choice about the title, so it lives with the title, and the sheet keeps one meaning.

## Consequences

- A title can remember "right to left, two pages" without the person choosing it in each chapter.
- A person who moves to another device chooses each title's layout again.
- Deleting editions later would need to clear their layouts first, as it would their download rules and refresh choices.
- A chapter of a title with a layout opens in it even when it was last read in another one. The layout saved with its place stays, and it comes back if the person resets the title's layout.
- While a title has a layout, a layout chosen in the reader lasts only for the chapter being read; the next chapter opens in the title's layout again.
- Editions outside the library, such as a title from a source that was never added, have no page to choose a layout on. One they were given before they were removed still applies.
- A backup, Renkan's copies, an export or a merge never carry or change it. The storage tests check this for each of them, and no backup or export code reads the table or `LibraryEdition`.
