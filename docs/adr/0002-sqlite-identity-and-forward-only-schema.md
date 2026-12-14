# ADR 0002: Bundled SQLite storage, app-owned identities, and forward-only migrations

## Status

Accepted.

## Context

A manga library needs to keep editions, multiple translations of the same chapter number, extra chapters (such as 42.5), bookmarks, categories, and reading history distinct across re-imports and restarts. Relying on filesystem paths, display titles, or chapter numbers for identity breaks when files move or two editions share filenames. Relying on OS-provided SQLite versions causes inconsistent constraint and `STRICT` table behavior across Android, desktop, and iOS.

## Decision

Use `androidx.sqlite` bundled SQLite (`sqlite-bundled`) in `shared/src/commonMain/kotlin/app/renkan/library/storage/` with `STRICT` tables, `PRAGMA foreign_keys = ON`, and app-owned logical IDs (`SeriesId`, `EditionId`, `ChapterId`, `ManifestRevisionId`, `PageId`, `CategoryId`) kept independent of filenames, titles, and chapter numbers. Store external source IDs as exact strings rather than floating-point numbers.

Serialize all reads and writes per `LibraryDatabase` instance on a serialized coroutine dispatcher (`Dispatchers.IO.limitedParallelism(1)`) with `busy_timeout = 0`. Keep all archive I/O, decoding, and external calls outside database transactions. Run schema creation, upgrades, and `pragma_foreign_key_check` inside one `BEGIN IMMEDIATE` transaction in `LibrarySchema.prepare()`.

Keep schema evolution strictly forward-only:

- Never edit a released migration step.
- Bump `LibrarySchema.VERSION` and append a new migration block.
- Construct new databases by running schema v1 followed by `migrate(from = 1)` so fresh and upgraded schemas stay identical by construction.
- Refuse databases with a higher `user_version`, a foreign `application_id`, or broken foreign keys without modifying the file.

Disable Android cloud backup (`android:allowBackup="false"`) and store Android's `library.db` in the app's no-backup directory so device-local file grants and database rows cannot drift across device restores.

## Consequences

Every supported platform runs the same SQLite engine and constraint checks, and every migration is testable from frozen prior-version fixtures in `jvmAndIosTest`. Because the Android host test JVM cannot load the bundled Android native library, SQLite suites run on desktop JVM and the iOS simulator rather than `testAndroidHostTest`. Databases upgraded to a newer schema version cannot be opened by older Renkan builds.
