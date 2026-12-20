# Renkan copy format, version 1

This is the internal, uncompressed stream described in [ADR 0022](../adr/0022-scheduled-backups-in-a-renkan-format.md). There are no released earlier versions. The first frozen file includes a series whose title is a single three-byte UTF-8 character. Keep the file and reader when a new version changes a field or its meaning.

All numbers are big-endian. Lengths and counts are nonnegative signed 32-bit integers. Times in the header are signed 64-bit milliseconds since the Unix epoch. UUIDs occupy 16 bytes in network order.

| Section | Bytes in order |
| --- | --- |
| Header | ASCII `RENKAN`, CR, LF, 32-bit version 1, copy UUID, creation time, one byte for the kind of run |
| Manual run (0) | No further header fields |
| Scheduled run (1) | Schedule UUID, positive signed 64-bit run number |
| Each row | One byte for the record kind, payload length, payload |
| End | Kind 0, payload length 156, 29 counts in record-kind order including zeros, signed 64-bit byte length of everything before kind 0, 32 raw bytes of SHA-256 over those same bytes, EOF |

## Records

[BackupTable](../../shared/src/commonMain/kotlin/app/renkan/library/storage/BackupTable.kt) defines the fields in order. A nullable field starts with one byte, 0 for absent or 1 followed by its value. Required fields have no prefix. A text value has a byte length and exactly that many bytes of strict UTF-8. Integers take eight bytes, signed. Page offsets take eight bytes in IEEE 754 binary64. Imported chapter numbers keep their original signed 32-bit bit pattern as an integer. Preserve the units in each field, including seconds where the importer kept seconds.

| Kind | Record |
| --- | --- |
| 1–5 | Series, edition, chapter, manifest revision, page |
| 6–9 | Progress, completion, bookmark, history |
| 10–11 | Category, current membership |
| 12–14 | Remote edition, chapter, chapter group |
| 15–21 | Import collection, imported source, edition, text, chapter, category, original membership |
| 22–25 | Import receipt, group, count, commit |
| 26–29 | Imported search, search, filter, filter step |

Records appear in ascending kind order. Keep the order of rows within a kind on recovery. This preserves insertion order when two reading times tie. Receipts follow commit sequence even if the device clock moved backwards.

Origins are opaque integers scoped to a single copy. Series references, remote profiles and imported sources each have their own namespace. Remote searches share a namespace with remote editions. Imported titles and searches refer to an imported source in their own collection. Matching Renkan edition and chapter IDs preserve links across the imported and remote records. An origin conveys no permission to open a file or contact a source.

Omitting notes writes an absent notes field. Omitting searches removes kinds 26–29 and imported sources that have no titles. Neither choice changes the receipts or the original counts. A copy can contain hidden titles and user-entered text. Never use a checksum as evidence that a copy belongs to this installation.
