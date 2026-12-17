# ADR 0016: Offline decoding of Mihon and Komikku backups

## Status

Proposed.

## Context

Mihon and Komikku export a library as one Protobuf message, usually compressed with gzip, in a `.tachibk` file. The file states neither the app that wrote it nor a format version, and both apps read files without gzip too. Their definitions share most fields and give no field number two meanings, but Komikku defines more, such as hidden categories, and Mihon 0.21.3 ignores sync fields that Komikku uses and Mihon 0.16 to 0.20 wrote.

Defaults are per field. A series that leaves out its library flag is in the library. Times are milliseconds in some fields and seconds in others, and 0 means the time is unknown. Komikku's database allows two series or two chapters with one key. A backup can also hold account settings, extension signing keys and private notes.

## Decision

Decode with a small streaming reader in `shared/src/commonMain/kotlin/app/renkan/backup/`, by the definitions of Mihon 0.21.3 and Komikku 1.14.2. Read gzip in `shared/src/jvmAndAndroidMain`. Add no serialization dependency. Decoding reads one stream and changes nothing: it has no access to the library, the network, extensions or trackers.

- Check every length and count against `BackupLimits` before allocating. Read through fixed buffers, and ask for at most one byte past a byte limit. Accept one gzip member with a matching CRC-32 and size and nothing after it. Return a decoded backup, or ask for its app, only after that check. A refusal can come earlier, without reading the rest. Decide between gzip and plain Protobuf by the first bytes, and never read a damaged gzip file as anything else.
- Refuse malformed wire data as ADR 0007 does, along with a missing required field, a single field that appears twice, an invalid Boolean and malformed UTF-8. Refuse a file without any field a backup defines. Throw cancellation and read failures instead of reporting a refused file.
- Keep presence apart from value. `Stated` says whether the file holds a field or its default applies.
- Keep identifiers exactly as stored. A series is its source ID and key, and a chapter is its key within the series. Never join records by title, number, name or position. Source ID 0 is the other app's own files.
- Keep times with their unit, page positions with their base and chapter numbers as the 32-bit values stored. Nothing is clamped, and a last page never implies that a chapter was read. Library membership is not Renkan's star.
- Choose the layout by fields, each in the record and with the type its app defines. Fields only Komikku defines select its layout, and naming Mihon for such a file is refused, because hidden categories would become visible. Sync fields alone need the person to name the app. A file without any difference is decoded with the app unknown. A layout is not proof of the writer.
- Keep every well-formed record in file order. Flag all records that share an identity, identical ones included, and choose none. Find them by sorting exact keys, because a file can give any number of keys one hash. `BlockedRecords` lists by position what must not be applied: every copy and what depends on it, series filed under a repeated or missing category, since that category may be hidden, and entries that merge a blocked one.
- Count what is left out by group, field and reason, without any key, name or value from the file. Name the source and history records of older formats separately, since a file with them must not be applied before those formats are supported. A file that holds nothing else is refused like any other without a field the modern format defines. Count fields that the snapshot keeps but the chosen app does not use apart from these losses. Settings, extension stores and extension data are only counted. Trackers, searches, feeds and merged entries are typed and inactive.

## Consequences

This decoder is stricter than both apps, which keep the last of several values and replace malformed text. Neither pinned app writes such files. A file from a later version decodes while its new fields are reported as unrecognised.

The decoded library stays in memory, so the limits bound it. Text can take up to twice its size in the file. The caller reserves that memory, passes lower limits where it has less, reads from a copy that does not change and closes what it opened. `CompressedBackup` closes the stream it opens.

Synthetic tests cover the format. Trackers, merged entries, feeds, custom details and gallery metadata have been checked only that way, because no sample from either app holds them. Comparing a snapshot with the library, storing it and writing a backup need their own decisions. iOS has no gzip adapter yet.
