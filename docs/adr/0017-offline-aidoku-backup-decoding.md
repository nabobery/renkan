# ADR 0017: Offline decoding of Aidoku backups

## Status

Proposed.

## Context

Aidoku exports a library as one document with flat tables: titles, library rows, chapters, reading history, trackers, categories and sources. Versions up to 0.4.3 wrote JSON, with times from 1970. Later versions write Apple's binary property list, with times from 2001. The version in the file is the one that made the backup, so it proves nothing about the format: renaming a JSON backup in a later version rewrites it as a property list and keeps the version. The `.aib` extension proves nothing either.

A source is named by text that means something only within one library, such as a name the person typed. Aidoku compares text as Swift does, so two spellings of one accented letter are equal there and different in a file. It has counted pages from 0 and from 1.

Aidoku can lock the library, with or without named categories, and the reading history. Backups made before 0.7.2 hold no settings. Up to 0.8.4 the locks were written as 0 and 1, and later as Booleans. Settings can also hold logins and server addresses.

## Decision

Decode both formats with streaming readers in `shared/src/commonMain/kotlin/app/renkan/backup/`, into one `AidokuSnapshot` and one `AidokuReport`. Add no serialization dependency. As in ADR 0016, decoding reads one stream, has no access to the library, the network, extensions or trackers, and throws cancellation and read failures.

- Choose the format by the first bytes in one place, `AidokuHeader`: `{`, or `bplist` and two digits. `BackupFile` reads up to eight bytes, passes them on and never tries a second format. Skip no space or byte order mark. Refuse markup by name, and read every other start as an Android backup. An Android backup can start with a line break and `{`, or with `bplist` and something other than two digits. A raw Android file whose unknown field 12 starts with `list` and two digits is refused, while the same file inside gzip decodes. No known app writes that field.
- Let a caller leave Aidoku out with `readsAidoku = false`. Such a file is then refused as `AidokuDisabled` from its first bytes alone, and never read as an Android backup.
- Call a document an Aidoku backup only if it has a date and at least one table Aidoku defines, possibly empty. Refuse one with Tachiyomi's `mangas`. Read version `00` property lists only.
- Check every offset, reference and count of a property list against the file once, before reading it, those of objects nothing reads or refers to included. Refuse objects that together are larger than the space they have, since some must overlap. Then enter only what is read, so an object that holds itself ends, and leave the text of skipped values unchecked. Count each use of a shared object as a record. Count distinct titles as their rows are read, and stop at the first one over the limit. Apply the caller's depth limit, 4 by default, and never allow more than 6. A known backup takes 4, and only skipped JSON can take more. Read strict JSON, and apply its rules to skipped values too. Refuse a JSON number of more than 512 characters. Refuse repeated keys and half of a surrogate pair in both formats.
- Refuse a known field of another type and a missing required field, named in Aidoku's words. Never put a key, name or value from the file in a problem or report.
- Keep rows in file order, every copy included, with a missing table apart from an empty one. Keep text as stored. A source key is `ImportedSourceKey.Scoped` and never equals a numbered one. Keep page numbers with an unknown base, times with their epoch, and the two dates Aidoku writes for "never" as unknown times. Only `completed` means read.
- Match references by exact text. Compare canonical text, Unicode's NFC, only for what a lock covers and to report rows Aidoku would join. Those rows stay separate and eligible, and an export to Aidoku must not contain them as they are. Each platform supplies its own `CanonicalText`. Refuse a key with more than 100 combining marks in a row, because a platform can take quadratic time to order them. Count characters the platform does not know, and all from U+10000 to U+1EFFF, as marks for this, because shared code cannot tell. Above those, only U+E0100 to U+E01EF are marks.
- Treat a key as unusable if it is blank or holds a NUL character, because the library can't store it. Withhold its row and everything that refers to it. `isUsableIdentity` is the shared check.
- Withhold a record unless the file proves that nothing hid it. A lock counts as off only if the file says so as a Boolean or as 0 or 1. With the library locked, withhold locked categories, and titles with a locked category, a category the file does not hold, no category or no library row. Withhold every title if the lock is unknown, its list is missing, or it names a saved filter or no category in the file. A lock covers every spelling of a title or category. The same goes for the history lock below. A lock also covers every title and category whose text holds a character of those two kinds, because the platform may miss another spelling of it.
- With the history locked or unknown, withhold all history, the dates a title was opened and read, and titles that are only in the history.
- Give every reason and never replace one by another. A row behind both locks keeps a reason for each, so a later answer about one lock can't show what the other hides. This decoder asks nothing and lifts no reason.
- Report history and other rows whose title or chapter is missing as unresolved. One such row can be shown, but there is nothing to apply it to.
- Only count sessions, updates, vocabulary, source lists, saved filters, source settings and all other settings. A saved filter is never eligible. Elements of skipped lists do not count as records, so only the size and depth of the file bound them. Keep an address only under ADR 0016's rules for covers.

`AidokuReport.excluded` gives the reasons for one row and throws for a group without rows of its own. `visibleMembership` also leaves out the dates a history lock hides. The snapshot itself holds everything the file says, so nothing may show or apply a row without asking the report. It also lists sources that only withheld titles use. Show a source's name only if an eligible title uses it, and at most a count of the others.

## Consequences

Many backups have no settings, so every title in them is withheld until someone answers for the locks. Asking needs its own decision.

A property list has to be read whole before it is decoded, since its index is at the end. The file and its text can then take more than twice the size limit in memory. JSON is decoded as it is read. The caller reserves memory and passes lower limits where it has less.

Synthetic tests cover both formats, on the desktop JVM, the Android host and iOS. The readers have also been checked with files written by Aidoku's own backup code from 0.4.3 and 0.5, run in a small Mac program with generated content. No export from a complete, unmodified app has been checked, which is needed to confirm settings and categories. Until then no preview or import may read Aidoku files. Unicode versions differ between platforms, so recently added characters could compare differently. Locks allow for that, but the list of rows Aidoku would join may miss some. iOS has no adapter that opens files yet.
