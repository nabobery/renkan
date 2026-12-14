# ADR 0007: Strict, bounded extension catalog decoding with exact source IDs

## Status

Proposed.

## Context

Extension repositories publish their index as one gzip-compressed Protobuf message. The publisher's definition uses proto3 syntax. A proto3 encoder leaves out every scalar field that holds its default, so an index can omit an empty string, a zero number or an unspecified content warning, and a package whose only source has ID 0 can omit that ID. Only fields marked `optional`, message fields and the members of the package list `oneof` carry presence.

One index lists every package, its download addresses, the repository's signing key statement and the sources each package provides. A source's 64-bit ID identifies its library entries. Most published IDs exceed 2^53, so a JSON reader or JavaScript interface that converts them to floating point silently changes them. The reference Android readers reserve source ID 0 for their own local source.

## Decision

Decode the index with a small hand-written reader in `shared/src/commonMain/kotlin/app/renkan/catalog/` and inflate it in `shared/src/jvmAndAndroidMain`. Add no serialization dependency.

- Accept exactly one gzip deflate member. Check the compressed size before reading it. Ask the inflater for at most one byte more than the inflated limit still allows, so it produces no more than one byte past the limit. Damaged data the inflater meets during that same request may be reported instead of the limit; either way the index is rejected. Never size a buffer from the declared length, verify CRC-32 and size, and reject any byte after the trailer.
- Read nested records in place. Check every length against the rest of its record and every text field against the text limit before allocating. Count packages, sources per package, all sources and mirrors per source against `CatalogLimits` before decoding the next one.
- Apply the publisher's proto3 defaults. An omitted scalar decodes exactly as its written default. Keep `optional` fields null when omitted. Require the contact and resources records.
- Require exactly one of the embedded package list (field 101) and the separate list address (field 102), in either order. An embedded list that is present but empty is a catalog with no packages. Reject a blank separate list address. Record a separate list address without fetching it.
- Reject a blank package name and a blank signing key statement, whether written or omitted.
- Reject varints longer than 64 bits, field number 0, groups, undefined wire types, a declared field with the wrong wire type, a single field that appears twice and malformed UTF-8. Skip undeclared fields after checking their bounds, without decoding their contents.
- Reject two packages with one name or two sources with one ID, whether or not the records agree. Two sources that both omit their ID share ID 0 and are rejected the same way.
- Reject the whole index for any of these problems. A partly decoded catalog is never returned.
- Keep a well-formed package whose library version is not exactly `1.4` or `1.6`, which has no Android package address, declares an unknown content warning, lists no sources or has a source with ID 0. Report it as unsupported with each reason. An omitted content warning is unspecified, and neither it nor an unknown warning is treated as safe.
- Keep text verbatim. Represent a source ID as `SourceId`, a signed 64-bit value, and keep ID 0 as exactly `SourceId(0)`. Write an ID as signed decimal text wherever it leaves Kotlin, and read only that canonical form, so `007`, `+7` and `-0` are rejected rather than normalized.

## Consequences

A damaged, cut or extended download cannot replace a working catalog with a partial one, and decoding memory stays within the configured limits. This decoder is stricter than general Protobuf parsing. Where a Protobuf runtime keeps the last value of a repeated single field, merges a repeated record or keeps the last `oneof` member, this decoder rejects the index. It also rejects duplicate packages and source IDs. A repository that publishes such an index is not usable here until it is fixed. The error names the record and field.

Synthetic tests run on the JVM, the Android host and the iOS simulator. They include byte strings that the Protobuf Java runtime writes from the publisher's definition. The published index is replayed only when a local copy is supplied, because third-party catalogs are not committed. iOS has no gzip adapter yet.
