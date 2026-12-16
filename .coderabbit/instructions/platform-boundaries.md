---
id: platform-boundaries
name: Platform boundaries and API levels
paths:
  - "shared/src/*Main/**"
  - "shared/build.gradle.kts"
  - "androidApp/**"
  - "desktopApp/**"
  - "iosApp/**"
  - "gradle/libs.versions.toml"
---

Spend review effort on the mistakes that hosted CI cannot catch. The Apple
workflow compiles the iOS simulator target, so a `java.*` import in `commonMain`
already fails it. No workflow compiles the `iosArm64` device target, so check code
that depends on the architecture or runs only on a device.

Check the Android API level of every `java.*`, `javax.*` and `android.*` call
added to `jvmAndAndroidMain`, `androidMain` or `androidApp`. The minimum is
`android-minSdk` in `gradle/libs.versions.toml`. CI runs Android lint on these source
sets, and its `NewApi` check fails on a direct call that the minimum version lacks.
Look for what it misses: a suppressed `NewApi` finding, a call made by a library or
by reflection, and a method that exists but behaves differently on an older
version. Report the call, the API level and the code path that reaches it. A call
guarded by `Build.VERSION.SDK_INT` is fine. So is an override of a newer framework
callback that calls `super`, because an older Android version never invokes it.

When one implementation of a shared interface changes, compare the other one:

| Interface | Android | Desktop |
| --- | --- | --- |
| `LocalDocuments` | `AndroidDocuments` | `PathDocuments` |
| `GrantStore` | `AndroidGrants` | `NoGrants` |
| `PageImaging` | `AndroidPageImaging` | `DesktopPageImaging` |
| `ChapterPicker` | `AndroidChapterPicker` | `DesktopChapterPicker` |

Report a difference that a person would notice, such as a page turned the wrong
way on one platform. Differences in mechanism are expected.

The iOS app is a library shell by decision (ADR 0001). Local import and reading
missing on iOS is not a defect.
