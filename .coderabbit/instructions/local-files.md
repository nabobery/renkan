---
id: local-files
name: Local files, archives and grants
paths:
  - "shared/src/*/kotlin/app/renkan/library/access/**"
  - "shared/src/*/kotlin/app/renkan/library/index/**"
  - "shared/src/jvmAndAndroidMain/kotlin/app/renkan/library/LibraryController.kt"
  - "shared/src/jvmTest/kotlin/app/renkan/library/LibraryControllerTest.kt"
  - "shared/src/jvmAndAndroidMain/kotlin/app/renkan/reader/ReaderResources.kt"
  - "gradle/libs.versions.toml"
  - "androidApp/src/main/**"
  - "desktopApp/src/main/**"
---

Treat every archive, entry name, XML document, image and provider listing as
hostile. Follow a changed value from the picker or provider to the point where
it sizes a buffer, names a file or selects an entry. A finding needs an input a
person could realistically be given, such as a CBZ with a particular header, and
the result it causes.

- `ZipPreflight` and the `commons-compress` reader must accept the same entries
  and byte ranges. When one changes, including by a `commons-compress` upgrade,
  name an archive that the two would now read differently, or leave the point out.
- Limits must apply while bytes are streamed. A declared size is a claim by the
  file, so it can reject input early but cannot prove that the input fits.
- A SQLite commit can succeed and the caller can still see a cancellation.
  `LibraryController.settle()` therefore releases grants by comparing held grants
  with committed bindings, and keeps every grant when it cannot read the
  bindings. Report a path that releases a grant because an action failed, or that
  finishes an action without reaching `settle()`.
- Follow staged copies from `ArchiveStaging` through failure and cancellation.
  Each one must be closed on every path. Removal at the next start covers only a
  process that died.
- Renkan never deletes or rewrites a file that the person selected. Treat any
  code path that could do so as a blocking finding.

ADR 0003 and ADR 0004 accept these behaviors. Report them only when a change
makes them worse:

- Entry names that are not UTF-8 are refused.
- A damaged page is kept in sequence and shown as a failure.
- A short race remains between checking and opening a desktop path where the
  operating system has no directory-relative open.
