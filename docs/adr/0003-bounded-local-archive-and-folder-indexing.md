# ADR 0003: Preflighted local archive and folder indexing with damaged-page isolation

## Status

Accepted.

## Context

Local manga chapters arrive as image folders or CBZ archives created by many different tools. Archives can contain compressed-size mismatches, traversal paths, symbolic links, huge dimensions, corrupted individual images, or Unicode filenames normalized differently across filesystems. Rejecting an entire chapter over one damaged image blocks reading valid pages, while accepting an unsafe or truncated container risks memory exhaustion or silent data loss.

## Decision

Use Apache Commons Compress (`ZipFile` with `setIgnoreLocalFileHeader(true)`) behind an explicit `ZipPreflight` pass in `shared/src/jvmAndAndroidMain/kotlin/app/renkan/library/index/`. Enforce structural safety before publishing an index:

- Require local headers, data descriptors, ZIP64 fields, and central directory records to agree so preflight and reader never interpret different byte ranges.
- Require strict UTF-8 entry names and reject path traversal, absolute paths, drive prefixes, control characters, symbolic links, encrypted entries, and empty chapters before import.
- Cap entry count (10,000 entries), per-entry and total inflated bytes, and decoded pixel counts while streaming rather than after buffering into memory.
- Sort pages with `NaturalPageOrder` (comparing ASCII digit runs by numeric value) after stabilizing folder listing order, storing raw UTF-8 entry names without Unicode normalization so NFC and NFD spellings stay distinct alongside their original entry ordinals.
- Parse `ComicInfo.xml` safely without DOCTYPE or external entity resolution, keeping publication dates separate from file modification timestamps.
- Isolate damaged individual PNG or JPEG pages in sequence (`PageFailure`) so neighboring valid pages still open while automatic chapter completion remains blocked. Record SHA-256 content digests per page so reopening verifies bytes and detects replacement even when filenames and timestamps stay unchanged.

## Consequences

Malformed containers fail closed before modifying the library, while damaged pages stay visible and recoverable in order. Strict UTF-8 decoding rejects legacy non-UTF-8 archive entry names (such as CP1252) rather than guessing an encoding. Current local indexing supports PNG and JPEG images in folders and stored or deflated CBZ archives; additional archive and image formats remain separate future work.
