# ADR 0016: Offline decoding of Android backups

## Status

Proposed.

## Context

Mihon and Komikku export a library as one Protobuf message, usually compressed with gzip, in a `.tachibk` file. The file states neither the app that wrote it nor a format version, and both apps read files without gzip too. Their definitions share most fields and give no field number two meanings, but Komikku defines more, such as hidden categories, and Mihon 0.21.3 ignores sync fields that Komikku uses and Mihon 0.16 to 0.20 wrote.

Defaults are per field. A series that leaves out its library flag is in the library. Times are milliseconds in some fields and seconds in others, and 0 means the time is unknown. Komikku's database allows two series or two chapters with one key. A backup can also hold account settings, extension signing keys and private notes.

Early versions of Tachiyomi and its forks wrote `.proto.gz` files with the same series and chapters, but with source labels in field 100 and history in series field 102. The fields inside those two records start at 0, which Protobuf does not allow. Current apps skip both records without saying so. Some early forks also used numbers that only Komikku uses today, such as saved searches in 600, merged entries in series 600 and own titles in 800. Three TachiyomiSY versions wrote both a description and genres under series field 803.

## Decision

Decode with a small streaming reader in `shared/src/commonMain/kotlin/app/renkan/backup/`, by the definitions of Mihon 0.21.3 and Komikku 1.14.2, and read the two early records too. Read gzip in `shared/src/jvmAndAndroidMain`. Add no serialization dependency. Decoding reads one stream and changes nothing: it has no access to the library, the network, extensions or trackers.

- Check every length and count against `BackupLimits` before allocating. Read through fixed buffers, and ask for at most one byte past a byte limit. Accept one gzip member with a matching CRC-32 and size and nothing after it. Return a decoded backup, or ask for its app, only after that check. A refusal can come earlier, without reading the rest. Decide between gzip and plain Protobuf by the first bytes, and never read a damaged gzip file as anything else.
- Refuse malformed wire data as ADR 0007 does, along with a missing required field, a single field that appears twice, an invalid Boolean and malformed UTF-8. Refuse a file without any field a backup defines. Throw cancellation and read failures instead of reporting a refused file.
- Keep presence apart from value. `Stated` says whether the file holds a field or its default applies.
- Keep identifiers exactly as stored. A series is its source ID and key, and a chapter is its key within the series. Never join records by title, number, name or position. Source ID 0 is the other app's own files.
- Keep times with their unit, page positions with their base and chapter numbers as the 32-bit values stored. Nothing is clamped, and a last page never implies that a chapter was read. Library membership is not Renkan's star.
- Choose the layout by fields, each in the record and with the type its app defines. Fields only Komikku defines select its layout, and naming Mihon for such a file is refused, because hidden categories would become visible. Sync fields alone need the person to name the app. A file without any difference is decoded with the app unknown. When asking, name only the apps the file can be decoded as. A layout is not proof of the writer.
- Read field 100 as a source label and series field 102 as history when they are records, and accept field 0 in those two only. Refuse one without its source ID, chapter key or time, or with a mistyped field, instead of reading it by the modern definition. A label can lack its name, because those apps left out a blank one. Note that the file has early records apart from its app. Beside one, the fields only Komikku or Mihon defines today name no app, wherever they stand in the file. Hidden categories stay hidden and naming Mihon for them is still refused. Keep early and modern records for one source or chapter, and flag them like any repeated identity.
- Count series field 803 as ambiguous and never read it as a description or genres.
- Keep a cover address, the series' own or a custom one, only if it is HTTP or HTTPS with a valid host and no user information, exactly as stored. Accept any script and valid percent escapes after the host, but no raw space or control character. Leave out everything else, such as paths on the device, and count it unless it is blank. A kept address can hold a token and permits no request.
- Keep every well-formed record in file order. Flag all records that share an identity, identical ones included, and choose none. Find them by sorting exact keys, because a file can give any number of keys one hash. `BlockedRecords` lists by position what must not be applied: every copy and what depends on it, series filed under a repeated or missing category, since that category may be hidden, and entries that merge a blocked one.
- Count what is left out by group, field and reason, without any key, name or value from the file. A file that holds only early source labels is refused like any other without a field the modern format defines. Count fields that the snapshot keeps but the chosen app does not use apart from these losses. Settings, extension stores and extension data are only counted. Trackers, searches, feeds and merged entries are typed and inactive. Remember unknown fields on the affected search as well as in the loss count. Keep every copy in the snapshot. Unlike a title, chapter or category, a standalone search has no dependents. After validation, an import takes the first of several fully identical searches and counts each additional copy as repeated. A different presence bit or different text makes a different search.

## Consequences

This decoder is stricter than both apps, which keep the last of several values and replace malformed text. Neither pinned app writes such files. A file from a later version decodes while its new fields are reported as unrecognised.

The decoded library stays in memory, so the limits bound it. Text can take up to twice its size in the file. The caller reserves that memory, passes lower limits where it has less, reads from a copy that does not change and closes what it opened. `CompressedBackup` closes the stream it opens.

Synthetic tests cover the format. Trackers, merged entries, feeds, custom details and gallery metadata have been checked only that way, because no sample from any app holds them. Early records have also been checked with exports of TachiyomiSY 1.7.0 from one library of device files. That shows what this fork wrote. It does not show what Tachiyomi or another fork wrote, or that these apps can restore the result. A file from an early fork that has neither early record is read by the modern rules. Comparing a snapshot with the library, storing it and writing a backup need their own decisions. iOS has no gzip adapter yet.
