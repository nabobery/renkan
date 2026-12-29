# ADR 0044: A reading layout per edition

## Status

Proposed. The storage is built: the table, reading, setting and clearing a layout, and its place among the device-only tables. Opening a chapter with the stored layout, and the controls that set and reset it, are not built yet.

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

When a chapter opens, a later change chooses its layout in this order:

1. The edition's chosen layout, when it has one.
2. The layout carried from the chapter the person was just reading, when they move on to the next chapter.
3. The layout stored with the chapter's own reading position.
4. Continuous, top to bottom.

Choosing a layout for an edition, or clearing it, only changes the row. It never writes progress, so a chapter's position and furthest point stay until the person reads it again.

## Consequences

- A title can remember "right to left, two pages" without the person choosing it in each chapter.
- A person who moves to another device chooses each title's layout again.
- Deleting editions later would need to clear their layouts first, as it would their download rules and refresh choices.
- Applying the layout when a chapter opens waits for the change to `LibraryController` that is in progress.
