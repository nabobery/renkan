# ADR 0056: The desktop helper's runtime and class loader

## Status

Proposed. Keep Windows sources off, as [ADR 0038](./0038-confining-the-windows-source-helper.md) requires.

## Context

[ADR 0010](./0010-extension-runtime-and-source-listing.md) offers extensions a small library in Android's isolated process and hides the rest of the app behind a class loader. [ADR 0043](./0043-desktop-helper-process-and-protocol.md) sends a desktop helper its version's code only in frames, and [ADR 0038](./0038-confining-the-windows-source-helper.md) confines the Windows helper. Until this change no desktop helper loaded that code. The extension library named Android's `Uri` in one signature, so it could not load on a desktop JVM.

## Decision

- Keep one extension library for both platforms in `jvmAndAndroidMain`: the `eu.kanade.tachiyomi` types, `uy.kohesive.injekt` and the `androidx.preference` stub. `Page.uri` has the type `PageUri`, which is `android.net.Uri` on Android, so compiled Android extensions find the signatures they were built against. On the desktop it is a stand-in that nothing can create. `SourceResponder` answers Renkan's calls on both platforms, and `ExtensionEntries` starts entry classes and reads a trial's failure the same way on both.
- Start a desktop helper's JVM only at `DesktopHelperHost`. Its class path is one JAR, `helper.jar`, which Gradle's `windowsHelperJar` task builds from this module's `app.renkan.source`, `app.renkan.activation` and `app.renkan.catalog` packages, `SiteOrigin`, the extension library, Kotlin's standard library, kotlinx coroutines, kotlinx serialization's core and JSON, OkHttp and Okio. It holds no Compose, SQLite, JNA or Commons Compress, so nothing on it reaches storage, the UI, the key store or native code. The task fails when those libraries resolve to another set. The helper's runtime image has the modules `java.base` and `java.logging` and no others, so, for example, `java.util.prefs` does not exist there.
- Define a version's classes from the bytes its Code frames carried, in `HelperClassLoader`, and serve its other entries as resources whose addresses lead nowhere else. No class or resource has a path. Its parent is ADR 0010's `ExtensionLibrary` over the platform class loader, so extensions see the classes they are built for and the JDK's, and no other class of Renkan's. As on Android, this keeps extensions from depending on Renkan's classes. It is no protection: code can reach any class of its JVM by reflection. What protects Renkan is that the helper holds no path, secret, grant or network of Renkan's, and that the platform confines it.
- Give a trial a network helper whose every request fails, as ADR 0009 requires, so its code runs without any network. The parent also breaks the protocol on a fetch during a trial, whoever writes it.
- Limit the Java heap to 96 MiB, metaspace to 64 MiB, the code cache to 32 MiB and direct buffers to 16 MiB. Together they stay below the Windows job's 256 MiB of committed memory. Running out of heap ends the helper (`ExitOnOutOfMemoryError`), and no heap or core dump is written.
- Keep every write but frames off standard output. HotSpot writes no fatal error report (`SuppressFatalErrorMessage`) and sends what it prints to standard error (`DisplayVMOutputToStderr`), which the Windows launcher gives the helper as no handle at all. Its ordinary messages reach a `vfprintf` hook that drops them first. The host replaces `System.out` and `System.err` with streams that discard. Code that writes to the output's file descriptor itself can still corrupt or forge frames. The parent reads those as a broken protocol or as answers it treats as untrusted.
- End the JVM with `Runtime.halt` once Renkan closes its input or asks it to end, so threads the code left behind cannot keep it running.

## Consequences

- A desktop source gets no settings yet. On Android the open's settings become the source's preferences through `ExtensionContext`, and the desktop has no `Application`, `Context` or `SharedPreferences` to carry them.
- Published desktop JARs are built against more of Android than the library offers: see [the phase 2 scope](#phase-2-scope). Providing those shims, `jsoup`, OkHttp's Brotli and Zstandard decoders and kotlinx serialization's Okio support comes with real Keiyoushi JARs in phase 2. Until then such a package fails its trial as incompatible, naming the first class it lacks.
- The memory limits are chosen, not measured with a real extension. ADR 0043 measured that `HelperCodeReader` can exhaust a 64 MiB heap with the largest code its bounds allow, which no package `JarPackageInspector` accepts can be. Phase 2 has to measure a real package's trial and source calls.
- The helper's JAR holds more of the `app.renkan.source` package than the host uses, because the task selects by package. Classes the host never touches are never loaded, and none of them holds a secret, since the helper's process has none.
- The Mac and Linux desktop have no confinement adapter, so no helper host runs there, not even in a test. `DesktopHelperChainTest` runs the host from `helper.jar` with a calm fixture built from this repository's test classes only in the Windows integration test, confined by the launcher's helper mode. Elsewhere `DesktopTrialTest` covers the parent's side against scripted helpers that run none of the code they receive, and `HelperHostTest` covers the host's frames and `HelperClassLoader` in the test's own JVM with code that no JVM can define.

## Phase 2 scope

Phase 2 runs real Keiyoushi JARs and adds the Android shims they need. This phase does not start it. A static read of two published desktop JARs, `tachiyomi-ar.despairmanga` 1.6.4 and `tachiyomi-en.heytoon` 1.6.2 from the same Keiyoushi release, lists what they name that `helper.jar` lacks. The read parsed their class files' constant pools and ran none of their code. Two packages of one release are a sample, not a survey, so phase 2 has to repeat the read over the whole repository.

| Needed | What the JARs use |
| --- | --- |
| `android.net.Uri` | As the type of `Page.uri`, so `PageUri` must be `android.net.Uri` on the desktop too, and `Uri.toString()` |
| `android.os.LocaleList` | `getDefault()`, `size()` and `get(int)` |
| `android.util.Log` | `e(String, String, Throwable)` |
| `android.app.Activity`, `android.content.Intent`, `android.os.Bundle`, `android.content.ActivityNotFoundException` | An activity that opens a source's links in the app: `onCreate(Bundle)`, `Intent.getData()`, `setAction` and `putExtra` |
| Newer extension library types | `SChapter.ContentAccess` with `Locked`, `Open`, `Scheduled` and `Unlocked`, `SChapter.Stats`, and `SManga.ContentRating`, `ExternalLink`, `ExtraInfo`, `Rating`, `ReadingMode`, `Stats` and `Tracker` |
| Libraries | `org.jsoup`, OkHttp's Brotli and Zstandard decoders, and kotlinx serialization's Okio streams |

Both JARs also carry icons below `res/` and a `resources.arsc`, which `HelperClassLoader` serves as resources and nothing reads. The link activity is started by Android only, so a shim of its classes needs no behavior. The Android library lacks the newer library types too. The APK builds of these packages were not read, but they are likely to name the same types.
