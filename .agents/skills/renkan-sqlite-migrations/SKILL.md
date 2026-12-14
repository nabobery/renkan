---
name: renkan-sqlite-migrations
description: Use when changing SQLite tables, constraints, queries, transactions, or bumping LibrarySchema.VERSION in Renkan.
---

# Renkan SQLite migrations

All local library persistence lives in `shared/src/commonMain/kotlin/app/renkan/library/storage/` using `androidx.sqlite` bundled SQLite.

## Forward-only schema rules

1. Never edit DDL statements in an already-shipped migration step inside `LibrarySchema.kt`.
2. Bump `LibrarySchema.VERSION` by one and append a new statement list to `migrations` (asserted by `migrations.size == VERSION - 1`).
3. Keep `create()` executing schema v1 followed by `migrate(from = 1)` so fresh installs and upgraded databases stay identical by construction.
4. Use `STRICT` tables with explicit `CHECK`, `UNIQUE`, and `FOREIGN KEY` constraints.
5. Keep `PRAGMA foreign_keys = ON` before `BEGIN IMMEDIATE`, and keep `pragma_foreign_key_check` inside `prepare()`.

## Single-writer and error contracts

- `LibraryDatabase` serializes all `read` and `write` calls on a single-threaded dispatcher with `busy_timeout = 0`.
- Keep all archive I/O, image decoding, and network calls outside `db.read` and `db.write` transactions.
- Never map generic `SQLiteException` at `open()` to `UnsupportedLibraryDatabaseException`. With `busy_timeout = 0`, `SQLITE_BUSY` would be misclassified as an unsupported file.
- Assume `db.write` can throw `CancellationException` after SQLite `COMMIT` if the caller cancels during the call. Callers must reconcile side effects (such as releasing platform file grants) from committed database rows, never from an exception alone.
- Guard non-critical post-action `db.read` checks (such as `LibraryController.checkOpenSession`) with explicit `try`/`catch` so a transient read failure does not permanently disable reader saving.

## Required tests for every schema change

Place storage tests in `shared/src/jvmAndIosTest/kotlin/app/renkan/library/storage/`:

1. Update `LibrarySchemaTest` version and table-list assertions, and bump `newerSchemaIsRefusedWithoutChangingTheFile` to set `PRAGMA user_version = VERSION + 1` and expect `"supports version $VERSION"`.
2. Add negative rows in `LibrarySchemaTest` proving every new `CHECK`, `PRIMARY KEY`, `UNIQUE`, and `FOREIGN KEY` constraint rejects bad data with a constraint failure, plus a positive control proving valid rows insert cleanly.
3. Add a frozen pre-upgrade database fixture in `LibraryMigrationTest` (following the verbatim DDL constant and helper pattern used by `version1`, `version3`, and `createVersion1`) proving existing rows, IDs, and foreign keys survive the upgrade and rollback leaves the old file unchanged on failure.
4. Run both `:shared:jvmTest` and `:shared:iosSimulatorArm64Test`.
