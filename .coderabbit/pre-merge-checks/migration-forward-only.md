---
id: migration-forward-only
name: Forward-only migrations
paths:
  - "shared/src/commonMain/kotlin/app/renkan/library/storage/LibrarySchema.kt"
  - "shared/src/jvmAndIosTest/kotlin/app/renkan/library/storage/LibraryMigrationTest.kt"
  - "shared/src/jvmAndIosTest/kotlin/app/renkan/library/storage/LibrarySchemaTest.kt"
mode: warning
report: platform
---

Compare `LibrarySchema.kt` and its tests with the pull request base.

Fail if any of these is true:

- The SQL of `version1`, or of a step in `migrations` that exists on the base, was
  edited, reordered or removed. Changes to Kotlin comments and indentation are
  allowed.
- The number of steps in `migrations` is no longer `LibrarySchema.VERSION` minus one.
- `LibrarySchema.VERSION` rose, and `LibraryMigrationTest` gained no test that
  upgrades a library holding rows from the version before it.
- A new `CHECK`, `UNIQUE`, `PRIMARY KEY` or `FOREIGN KEY` constraint, or a new
  `UNIQUE INDEX`, has no row in `LibrarySchemaTest` that it rejects.
- The frozen SQL or seed rows of an earlier version were edited or removed, or an
  upgrade test for an earlier version was removed or lost an assertion.

Every new version needs two edits to older upgrade tests, and both are allowed:
raising the expected `PRAGMA user_version`, and replacing `SELECT *` with the
columns that existed before the upgrade.

Name the step, constraint or fixture in the result. Pass if none of these is true,
including when the schema did not change.
