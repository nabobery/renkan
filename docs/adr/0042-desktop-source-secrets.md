# ADR 0042: Source secrets on the desktop

## Status

Proposed. The platform-neutral core, the macOS keychain adapter and the Windows DPAPI adapter exist, and the source screens tell a store that can't answer apart from being signed out. The macOS adapter has been run against a real, temporary keychain; the Windows adapter has been tested only through a fake binding. `desktopApp` doesn't use any of it yet, so desktop sources stay off.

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

`SourceSecretsUnavailableException` sits beside `SourceSecrets` in `jvmAndAndroidMain`, and `KeyStoreProblem` in `commonMain`, so the shared callers can tell this failure from others and the screens can say which one it was:

- `SourceGateway` turns it, from reading a server key, opening a website's session or reading the current account, into `SourceProblem.KeyStoreLocked`, `KeyStoreDenied` or `KeyStoreUnavailable`, with no detail and marked not started, before the path that turns other `IOException`s into `SourceProblem.SignInNeeded`. Reconnecting and changing a key let it through unchanged.
- Only Renkan says these three problems. `FramedInput` reads any of them from an extension's answer as `SourceProblem.Failed`, so an extension can't make the screens tell the person to unlock their key store.
- `SourceController` shows a source whose secret could not be read for this reason as `SourceStanding.KeyStoreUnavailable(problem)`, not `KeyMissing`. The screens explain each problem in Renkan's own words: a locked store asks the person to unlock it and restart Renkan, a refusal to let Renkan use it in the key store's settings, and a store that can't be used only says so. A key change refused for it, and a new server whose first key couldn't be saved, use the same split; the new server is `KeyMissing`, since nothing was kept.
- A website whose sign-in could not be read is shown with the sign-in unknown, and offers Sign out, as it does when the source is off.
- Since the failure is not started and covers the whole source, a refresh takes it from the first title of that source for all its other titles, so the store is asked once per source, not once per title. A download waits as it does for any source that is unavailable.

Neither deletes or replaces a secret on these paths, and signing in again while the store can't answer fails without changing anything. Signing out still works, since deleting needs no key. Android's `KeystoreSecrets` throws plain `IOException`s and never this exception, so Android behaves as before.

### Adapters

`platformWrappingKeyStore` picks the adapter by `os.name`. It reaches no store until the key is first asked for.

| System | Adapter | Where the key is |
| --- | --- | --- |
| macOS | `MacKeychainKeyStore` | A generic password in the default keychain search list, normally the login keychain, for the service `app.renkan.source-secrets` and an account that is the SHA-256 of the secrets folder's absolute path, so each install has its own. |
| Windows | `WindowsDpapiKeyStore` | `<folder>.key` beside the secrets folder, sealed with `CryptProtectData` for the signed-in user, without the machine-wide flag, with `CRYPTPROTECT_UI_FORBIDDEN` and the entropy `Renkan source secrets wrapping key`. It is written to a temporary file in the same folder, synced, and moved over the old one. |
| Others | `NoWrappingKeyStore` | None. Every answer is `Unavailable`. |

Both reach the system through Java Native Access, which `jvmMain` already uses. The macOS adapter calls Security.framework's `SecKeychainFindGenericPassword`, `SecKeychainAddGenericPassword` and `SecKeychainItemModifyAttributesAndData`, never the `security` tool. The Windows adapter shares its binding, `WindowsDataProtection`, with the backup secrets of [ADR 0028](./0028-desktop-recovery-secrets.md), which keep their own entropy.

### Status mapping

| Answer | macOS `OSStatus` | Windows error after `CryptUnprotectData` |
| --- | --- | --- |
| `Missing` | `errSecItemNotFound`, or an item whose password isn't 32 bytes | No key file, `ERROR_INVALID_DATA` or `NTE_BAD_DATA`, an empty file or one larger than 4 KiB, or unsealed bytes that aren't 32 |
| `Unavailable(Locked)` | `errSecInteractionNotAllowed`, `errSecInteractionRequired`, `errSecDataNotAvailable`, `errSecDatabaseLocked`, or `errSecUserCanceled` or `errSecAuthFailed` from a keychain that is locked | None |
| `Unavailable(Denied)` | `errSecAuthFailed` or `errSecUserCanceled` from a keychain that isn't locked, `errSecNoAccessForItem`, `errAuthorizationDenied`, `errAuthorizationCanceled`, `errSecMissingEntitlement`, `errSecWrPerm` | `ERROR_ACCESS_DENIED`, `ERROR_CANCELLED` |
| `Unavailable(Unavailable)` | Any other status, or Security.framework that can't be loaded | Any other code, such as `NTE_BAD_KEY_STATE`, a path that isn't a regular file, a file that can't be read, or DPAPI that can't be loaded |

With interaction off, macOS 26.5 answers `errSecUserCanceled` when an item in a locked file keychain is looked up and `errSecAuthFailed` when one is added there, which an access list that refuses this build may answer too. After either, the adapter asks `SecKeychainGetStatus` whether the keychain, or the default keychain when it searches the list, is locked, and answers `Locked` if it is and `Denied` if it isn't. A locked keychain still answers `errSecItemNotFound` for an item it doesn't hold, since its attributes can be read while it is locked, so `Missing` stays true there.

A save that fails throws `SourceSecretsUnavailableException` with the same problem, and with `Unavailable` where a read would have answered `Missing`, since a save never means the key is gone. On macOS a save adds the item. When the add finds one already there, which another Renkan process may have made since the load, the adapter looks it up again and replaces its password only if it isn't 32 bytes; an item that holds a valid key, or one it can't read, refuses the save, so a key that may encrypt another source's secret is never replaced.

Lookup, storage and the lock check all go to one keychain: the default keychain, which `SecKeychainCopyDefault` resolves once at the start of each call. A lock state that can't be read answers `Unavailable`. The choice between `Locked`, `Denied` and `Unavailable` sits behind `KeychainCalls`, so tests drive each answer through a fake. `NTE_BAD_KEY_STATE`, which follows a password reset from outside the account, may never pass, but it can't be told from a failing store, so it never counts as a lost key; the person then can't use sources until the key file is removed by hand.

### No prompts

No adapter call shows a system prompt, from any thread. The macOS adapter turns keychain interaction off with `SecKeychainSetUserInteractionAllowed(false)` for the length of each call, under one lock, and puts back what it was after. A call whose earlier setting can't be read, or that can't turn interaction off, is not made and answers `Unavailable`. A call whose setting can't be put back answers `Unavailable` too, whatever it returned. A locked keychain, or an item whose access list doesn't name this build, then answers `errSecInteractionNotAllowed` instead of asking for the password. The Windows adapter passes `CRYPTPROTECT_UI_FORBIDDEN`. Asking the person to unlock or allow is left to a later decision about a foreground action.

### No plaintext fallback

A desktop without a usable key store has no source secrets. There is no file, environment variable or setting that keeps a secret unencrypted, and no way to export them. The folder must sit outside the library folder and outside every backup, so neither a backup nor a copy of the library carries it.

### Ad-hoc signing

Because builds are signed ad hoc, the macOS adapter can use only the login keychain. The item's access list names the program that created it, by its code hash, and each update changes that hash. Since the adapter never prompts, the updated build is refused, which reads as `Unavailable(Denied)` while the keychain is unlocked and never as a lost key, so no secret is replaced. Which status macOS gives an updated ad-hoc build hasn't been checked; one the table doesn't list reads as `Unavailable(Unavailable)`. The person can't use sources until something lets the new build read the item, such as a foreground prompt or a Developer ID. There are no access groups to share the key with another app, and none are needed. A Developer ID would make the access list survive updates, and would need no change in this format.

## Consequences

The desktop can keep source secrets as strongly as Android. The core is tested without the real login keychain or any system prompt, through an in-memory `WrappingKeyStore` in `jvmTest`, and each adapter's mapping through a fake binding. The source screens' cold starts are tested by writing with `DesktopSourceSecrets`, opening a new instance over the same folder and locking the store. `MacKeychainKeyStoreRealTest` runs the real Security.framework against a keychain file it makes in a temporary folder, locks and deletes, only with `-Prenkan.realKeychain=true`.

Losing the key, as when the person deletes it from their keychain or moves the folder to another user, signs every source out. Their files stay until the next sign-in replaces them.

Pending before desktop sources turn on:

- choosing where `desktopApp` keeps the folder, outside the library folder and backups, and wiring `DesktopSourceSecrets` with `platformWrappingKeyStore`;
- running the Windows adapter on Windows, including a denied store and a key file from another user. Its behaviour is unverified there. A key file that DPAPI calls damaged reads as `Missing`, so the next sign-in replaces it;
- checking on macOS what an updated ad-hoc build reads from the login keychain, and deciding how the person lets it read the key, since the adapter never prompts;
- a way to check the key store again from the source screens, which now ask the person to restart Renkan once it is unlocked.
