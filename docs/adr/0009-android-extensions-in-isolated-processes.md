# ADR 0009: Android extensions as private files, tried in an isolated process

## Status

Proposed.

## Context

[ADR 0008](./0008-extension-repositories-with-last-good-catalogs.md) keeps the lists that repositories publish and leaves installing extensions out. An extension is an Android package with code written by a third party. The repository's stated signing key says who made it, not what it does.

Measured with synthetic packages on Android 16, code loaded into the app's process, or into an ordinary second process of the app, could change the library, delete the stored copy that recovery needs, read documents granted to the app and use the network. Code in a process declared with `android:isolatedProcess` could do none of these.

A package installed through the system can replace a working version with a broken one, and Android does not go back to a lower version without the person uninstalling it.

## Decision

- Run extension code only in an isolated process. There is no setting or fallback that runs it with the app's access. Renkan keeps networking, settings and sign-in on its side and hands over only what a function needs. A package that needs more is reported as incompatible.
- Keep packages as private, read-only files named by their SHA-256, never installed in Android. A package of the same name installed in Android is neither used nor adopted.
- Download a package only when the person asks, at most 4 MiB, under the address rules of ADR 0008. Ask before contacting each new server.
- Read a package with Android's own parser, without running its code. First require a signature of APK signature scheme 2, which covers the whole file, and at most 32 MiB of expanded content. Scheme 1 alone covers only the entries Android finds, so another reader of the same file could find unsigned code. Accept it only if its name, version, library and single signer match what the repository lists and states. No approval outweighs a mismatch.
- Ask the person to approve one version of one package from one repository with one signer. Later versions from that repository and signer need no new question, unless they declare more adult content than listed. Other bytes for the same version ask again. Removing a repository ends its approvals.
- Try every version before using it: start its entry classes once in a new process that sees only Android's own classes, and wait at most 30 seconds. Record the trial before any code runs, and make the version active in a second transaction that checks the repository again. A version that fails, hangs, ends its process or is cancelled never replaces the active one.
- Count a trial that Renkan did not finish as failed, and never repeat it without being asked. Give the package only to the first connection, because Android restarts a service whose process dies.
- Keep the version before the active one. On start, before any extension code, go back to it when the active file is missing or damaged, and then delete files no version needs. A version whose repository is off or gone is not replaced by an older one.

## Consequences

A trial shows that a package loads and starts, not that its sources work. The process provides no extension library yet, so packages that need one are reported as incompatible and cannot become active. Providing that library, listing sources and reading from them come later, and every network request then has to cross the process boundary.

Extensions that expect the app's permissions, files, settings or web views will need a function Renkan provides, or will stay incompatible.

Isolation limits what code can reach, not what it can use: it can keep a processor busy until its trial ends, and its answer is its own claim. Renkan treats that answer as untrusted text. Isolation relies on Android, so a flaw there could weaken it.

Android 8 reports the original key of a package whose signing key was rotated, and later versions report the new one. Such a package is refused on Android 8 when the repository states the new key. Android 8.0 cannot load a package with several code files in this process, so it is reported as incompatible.

The extension package files add to the app's storage until the next start removes those no version needs. Nothing here applies to the other platforms, which do not offer extensions.
