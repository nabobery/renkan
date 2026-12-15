# ADR 0010: The Keiyoushi Runtime and the sources an extension creates

## Status

Proposed.

## Context

[ADR 0009](./0009-android-extensions-in-isolated-processes.md) tries an extension in an isolated process that offers it Android's classes only. Published extensions are built against a library their app provides, so none of them starts there. Once one starts, nothing shows that its sources are the ones its repository lists.

Some extensions also call the Keiyoushi Runtime, a package that comes from a repository of its own with its own signer. A started Runtime registers its modules in a system property. An extension looks a module up by name and version, and refuses one that is missing, too old or no longer meant for it. The packages do not declare this need. Both must run in the same process with the same copies of the Kotlin classes they exchange.

## Decision

- Treat the Runtime as an ordinary package: the person adds its repository, approves its signer and version, and it is tried, updated, kept and removed on its own. Renkan neither bundles it nor suggests an address. Its listing names a source it does not have, so its sources are not compared. A version that registers no module does not become active.
- Start the Runtime only beside an extension whose code contains the name of that system property, only when the active Runtime may be used, and only in the extension's isolated process. A trial is recorded for both packages, and the extension becomes active only while both records hold. Removing the Runtime or turning its repository off, even for a moment, ends what runs with it. A Runtime that fails there is reported as the cause, and both packages keep their active versions.
- Report what an extension found of the Runtime from its own lookups, for the pair of versions that ran together and also when the extension failed because of them. When a refusal can concern several modules, say so instead of naming one. After either changes, say that the pair has not been tried. An extension may start without the Runtime, because it can need it for some functions only.
- Offer extensions a small library in the isolated process: the types their sources are built from, a client that refuses every request, settings kept in memory, and the Kotlin, coroutine, serialization and OkHttp classes of the app. A class loader hides the rest of the app. That keeps extensions from depending on it, while the process keeps them from its data.
- Make a version active only if it creates exactly the source IDs its repository lists for that version, each once and in the listed language. The languages the person chose limit what is shown, not what is compared. Names may differ.
- Let the person check the active version again. A check is recorded like a trial, never replaces or removes the active version, and compares sources only with a listing of the same version. What it finds is kept until Renkan ends.
- Name a module that cannot work in an isolated process as having no effect, whatever it answers. `webviewpatch` changes the WebView of the process it runs in, and Renkan never shows web pages there.

## Consequences

Extensions start and their sources are known, but nothing can be searched or read from them yet. Their requests fail, and library functions Renkan does not provide are reported by name. The provided library follows version 1.6. Extensions built for version 1.4 are accepted too, but none has been tried.

Extensions that need `webviewpatch` before signing in can be installed, but signing in to them cannot work. Running the Runtime with the app's access would be the only way to apply it, and ADR 0009 rules that out.

An extension that looks for the Runtime's property under a name built as it runs is not recognized, so it runs without the Runtime. A module that an extension asks for only later is not reported. The sources and lookups are claims of the code that ran, checked for size and against the listing.

The names and signatures of the provided library are those extensions were compiled against. Shrinking or renaming the app's classes would break them, so such a build has to keep them.
