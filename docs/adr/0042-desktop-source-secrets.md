# ADR 0042: Source secrets on the desktop

## Status

Proposed. The platform-neutral core and its seam exist. The adapters for the macOS keychain and Windows DPAPI are pending, and desktop sources stay off until they land.

## Context

A source keeps how the person signs in through `SourceSecrets`: a server source's key with its account (`ServerKey.encode`), and a website source's cookies with theirs (`SiteCookies.encode`, many lines, up to `SiteCookies.MAX_CHARS` characters of names and values plus a line per cookie). Android keeps them in `KeystoreSecrets`, which encrypts one file per source under a key the Android Keystore never hands out. The desktop has no such implementation, so it can't turn sources on.

Renkan's desktop builds are signed ad hoc, without an Apple Developer ID. That rules out Keychain access groups and the data-protection keychain. A login-keychain item's access list then names the app by its code hash, which changes with every build.

## Decision

`DesktopSourceSecrets` in `shared/src/jvmMain` keeps each source's secret as one file in a folder of its own, encrypted with AES-GCM from the JDK under one 256-bit key per install. A narrow `WrappingKeyStore` protects that key in the operating system's key store and gives it back. Nothing else holds the key, and the secret itself never reaches the key store, a command line, the clipboard, a log or a message.

### File format

The file is named by the SHA-256 of the source's ID in lowercase hexadecimal, with `.secret` added. The name tells nothing of the ID, and IDs that differ only in case get different files on a folder that ignores case.

| Bytes | Content |
| --- | --- |
| 4 | `RKSS` |
| 1 | Format version, `1` |
| 12 | A random nonce |
| rest | The secret as UTF-8, encrypted, followed by the 16-byte tag |

A secret may take up to `MAX_SECRET_BYTES`, 4,440,115 bytes as UTF-8, which is the most `SiteCookies.encode` can write for cookies a library can hold:

| Part | Bound | Characters |
| --- | --- | --- |
| Cookies | Names and values together take at most `SiteCookies.MAX_CHARS`, 16,384, and a name takes at least one, so there are at most 16,384 cookies. | 16,384 |
| Each cookie's line | The site's address, two tabs and a newline. The longest address is `https://`, a host of 253 characters, the most `SourceServer` reads, and `:65535`: 267 characters. | 16,384 × 270 = 4,423,680 |
| Frame | `site cookies 2` and a newline, a token of at most 32 characters and a newline, and `end` | 51 |

Every one of these characters is ASCII, so the bytes equal the characters. `DesktopSourceSecretsTest` builds that largest jar and checks that it encodes to exactly the cap and comes back whole. A server key has no bound in the shared code, so on the desktop it gets this cap, a limit Android doesn't have; Android keeps a key of any length.

A write with more characters than the cap fails with an `IOException` before the secret is encoded, the lock is awaited or the store is asked. One that has fewer characters but more bytes fails once encoded, before the store is asked or anything is written. A larger file is refused before it is read.

### Binding

The additional authenticated data is the 5-byte header, the purpose `source sign-in` and the source's ID as UTF-8, each of the last two after its length as four bytes. A file copied or moved to another source's name, a header changed to another version, or a key made for another purpose fails the tag and reads as no secret. An ID is checked with `requireIdentity`: one that is blank, holds a NUL character or holds half of a surrogate pair is refused, since such IDs could encode alike or be read back as another.

### Writing and access

A write goes to `<name>.new`, which is synced and then moved over the file in one atomic step, and then the folder is synced where the system allows it. A save cut short leaves the secret before it, and the next write or deletion removes the leftover file. The folder is made with permissions `rwx------` and each file `rw-------` where the file system has POSIX permissions. Exactly one instance owns a folder. Its mutex serializes its reads, writes and deletions, so a renewal and a sign-out never interleave, and each runs on `Dispatchers.IO`. The mutex and the key it read belong to the instance, so a second instance on the same folder could interleave with the first. Deleting needs no key, so signing out works while the store is locked. The key is asked for only when a file exists or a secret is written, and an instance keeps it in memory once read, so a run asks the store once. A key removed from the store during a run keeps working for that instance until the next start.

### Missing versus locked

`WrappingKeyStore.load` answers one of three things, and the store's adapter must tell them apart:

| Answer | Meaning | What `DesktopSourceSecrets` does |
| --- | --- | --- |
| `Present` | The store holds the key. | Reads and writes with it. |
| `Missing` | The store is sure it holds no key: none was made, or it is lost. | A read returns null, so the person signs in again. A write makes a new key, saves it in the store and only then encrypts with it. Files under the old key read as null from then on. |
| `Unavailable` | The store is locked, refused access, or can't be reached. | Every read and write throws `SourceSecretsUnavailableException`, an `IOException` that names the problem only. Nothing is written or replaced, and a later call may succeed. |

An adapter that can't tell must answer `Unavailable`, never `Missing`, since a `Missing` answer lets the next write replace the key and lose every other source's secret. A stored key of the wrong length counts as `Missing`.

`SourceGateway` turns any `IOException` from `secrets.read` into `SourceProblem.SignInNeeded`, so the person sees that a source needs signing in while the store is only locked. No secret is deleted or replaced on that path, and signing in again while the store is still locked fails without changing anything. Showing a locked store as such needs a change in `SourceGateway` and is left to a later decision.

### No plaintext fallback

A desktop without a usable key store has no source secrets. There is no file, environment variable or setting that keeps a secret unencrypted, and no way to export them. The folder must sit outside the library folder and outside every backup, so neither a backup nor a copy of the library carries it.

### Ad-hoc signing

Because builds are signed ad hoc, the macOS adapter can use only the login keychain. Each update changes the code hash, so macOS may ask the person whether the new build may read the key. Choosing Deny counts as `Unavailable`, not as a lost key. There are no access groups to share the key with another app, and none are needed. A Developer ID would make the access list survive updates, and would need no change in this format.

## Consequences

The desktop can keep source secrets as strongly as Android once an adapter exists, and the core is tested without the real login keychain or any system prompt, through an in-memory `WrappingKeyStore` in `jvmTest`.

Losing the key, as when the person deletes it from their keychain or moves the folder to another user, signs every source out. Their files stay until the next sign-in replaces them.

Pending before desktop sources turn on:

- the macOS adapter for the login keychain, and the Windows adapter that seals the key with DPAPI for the signed-in user, each mapping its own errors to the three answers;
- choosing where `desktopApp` keeps the folder, outside the library folder and backups;
- testing on each system that a locked or denied store reads as `Unavailable`, and what an update asks on macOS.
