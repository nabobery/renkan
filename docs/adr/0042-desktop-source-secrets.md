# ADR 0042: Source secrets on the desktop

## Status

Proposed. The platform-neutral core, the macOS keychain adapter and the Windows DPAPI adapter exist, and the source screens tell a store that can't answer apart from being signed out and offer Check again for it. The macOS adapter has been run against a real, temporary keychain; the Windows adapter has been tested only through a fake binding. `desktopApp` doesn't use any of it yet, so desktop sources stay off.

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

A write goes to `<name>.new`, which is synced and then moved over the file in one atomic step, and then the folder is synced where the system allows it. A save cut short leaves the secret before it, and the next write or deletion removes the leftover file. The folder is made with permissions `rwx------` and each file `rw-------` where the file system has POSIX permissions. Exactly one instance owns a folder. Its mutex serializes its reads, writes and deletions, so a renewal and a sign-out never interleave, and each runs on `Dispatchers.IO`. The mutex and the key it read belong to the instance, so a second instance on the same folder could interleave with the first. Deleting needs no key, so signing out works while the store is locked. The key is asked for only when a file exists or a secret is written. Once a load answers `Present`, the instance keeps the key in memory and doesn't ask the store again, and a key removed from the store meanwhile keeps working for that instance until the next start. A load that answers `Unavailable` keeps nothing, so every later read or write that needs the key asks the store again; what keeps that from repeating for each title is up to the callers below.

### Missing versus locked

`WrappingKeyStore.load` answers one of three things, and the store's adapter must tell them apart:

| Answer | Meaning | What `DesktopSourceSecrets` does |
| --- | --- | --- |
| `Present` | The store holds the key. | Reads and writes with it. |
| `Missing` | The store is sure it holds no key: none was made, or it is lost. | A read returns null, so the person signs in again. A write makes a new key, saves it in the store and only then encrypts with the key the save gives back: its own, or one another writer kept meanwhile. Files under the old key read as null from then on. |
| `Unavailable` | The store is locked, refused access, can't unlock its key, or can't be reached. | Every read and write throws `SourceSecretsUnavailableException`, an `IOException` that names the problem only. Nothing is written or replaced, and a later call may succeed. |

An adapter that can't tell must answer `Unavailable`, never `Missing`, since a `Missing` answer lets the next write replace the key and lose every other source's secret. A stored key of the wrong length answers `Unavailable` on both adapters, as the status mapping below shows, since neither ever replaces one.

`SourceSecretsUnavailableException` sits beside `SourceSecrets` in `jvmAndAndroidMain`, and `KeyStoreProblem` in `commonMain`, so the shared callers can tell this failure from others and the screens can say which one it was:

- `SourceGateway` turns it, from reading a server key, opening a website's session or reading the current account, into `SourceProblem.KeyStoreLocked`, `KeyStoreDenied`, `KeyStoreUnavailable` or `KeyStoreUnreadable`, with no detail and marked not started, before the path that turns other `IOException`s into `SourceProblem.SignInNeeded`. Reconnecting and changing a key let it through unchanged.
- Only Renkan says these problems. `FramedInput` reads any of them from an extension's answer as `SourceProblem.Failed`, so an extension can't make the screens tell the person to unlock their key store.
- `SourceController` shows a source whose secret could not be read for this reason as `SourceStanding.KeyStoreUnavailable(problem)`, not `KeyMissing`. The screens explain each problem in Renkan's own words and offer Check again beside it: a locked store asks the person to unlock it, after which Renkan checks again by itself, a refusal says the system key store refused Renkan and asks the person to check that they're signed in to the same user account, since neither the keychain nor DPAPI has a setting that lets Renkan in, a key Windows can't unlock says what may have caused it, and a store that can't be used only says so. A key change refused for it, and a new server whose first key couldn't be saved, use the same split; the new server is `KeyMissing`, since nothing was kept.
- A website whose sign-in could not be read is shown with the sign-in unknown, and offers Sign out, as it does when the source is off.
- Since the failure is marked not started, a refresh takes it from the first title of a source for that source's other titles, so a run asks the store once per source instance, not once per title. That holds within one stretch of a run: as [ADR 0035](./0035-refreshing-the-library-on-a-schedule.md) says, not being started isn't recorded, so a run that stopped and resumed asks such a source once more. `LibraryRefreshTest` checks this for a scheduled run through a gateway that has read no account yet.
- A download waits with `DownloadWait.SourceUnavailable`, which spends no attempt. `SourceGateway` checks the store again 15 seconds, 1 minute and then every 5 minutes after it could not answer, in one wait for every source, and once it answers counts that as a change of the sources, so the download goes on without a restart. [Checking again](#checking-again) describes that wait.

Neither deletes or replaces a secret on these paths, and signing in again while the store can't answer fails without changing anything. Signing out still works, since deleting needs no key. Android's `KeystoreSecrets` throws plain `IOException`s and never this exception, so Android behaves as before.

### Adapters

`platformWrappingKeyStore` picks the adapter by `os.name`. It reaches no store until the key is first asked for.

| System | Adapter | Where the key is |
| --- | --- | --- |
| macOS | `MacKeychainKeyStore` | A generic password in the person's login keychain, `~/Library/Keychains/login.keychain-db`, for the service `app.renkan.source-secrets` and an account that is the SHA-256 of the secrets folder's absolute path, so each install has its own. |
| Windows | `WindowsDpapiKeyStore` | `<folder>.key` beside the secrets folder, sealed with `CryptProtectData` for the signed-in user, without the machine-wide flag, with `CRYPTPROTECT_UI_FORBIDDEN` and the entropy `Renkan source secrets wrapping key`. It is written to a temporary file in the same folder, synced, and moved into place with `MoveFileEx` without `MOVEFILE_REPLACE_EXISTING`, so a key file that is there is never replaced. |
| Others | `NoWrappingKeyStore` | None. Every answer is `Unavailable`. |

Both reach the system through Java Native Access, which `jvmMain` already uses. The macOS adapter calls Security.framework's `SecKeychainOpen`, `SecKeychainGetPath`, `SecKeychainGetStatus`, `SecKeychainFindGenericPassword` and `SecKeychainAddGenericPassword`, never the `security` tool, and never changes an item. The Windows adapter shares its binding, `WindowsDataProtection`, with the backup secrets of [ADR 0028](./0028-desktop-recovery-secrets.md), which keep their own entropy.

### Status mapping

| Answer | macOS `OSStatus` | Windows error after `CryptUnprotectData` |
| --- | --- | --- |
| `Missing` | `errSecItemNotFound` from the login keychain, and nothing else | No key file, and nothing else |
| `Unavailable(Locked)` | `errSecDataNotAvailable`, `errSecDatabaseLocked`, or `errSecUserCanceled`, `errSecAuthFailed`, `errSecInteractionNotAllowed` or `errSecInteractionRequired` from a keychain that is locked | None |
| `Unavailable(Denied)` | `errSecUserCanceled`, `errSecAuthFailed`, `errSecInteractionNotAllowed` or `errSecInteractionRequired` from a keychain that isn't locked, `errSecNoAccessForItem`, `errAuthorizationDenied`, `errAuthorizationCanceled`, `errSecMissingEntitlement`, `errSecWrPerm` | `ERROR_ACCESS_DENIED`, `ERROR_CANCELLED` |
| `Unavailable(Unreadable)` | None | `NTE_BAD_KEY_STATE` |
| `Unavailable(Unavailable)` | Any other status; an item found without a password or with one that isn't 32 bytes, also when an add finds it there; a login keychain that can't be opened or confirmed; a lock state that can't be read; or Security.framework that can't be loaded | `ERROR_INVALID_DATA`, `NTE_BAD_DATA` or any other code; an empty file or one larger than 4 KiB; unsealed bytes that aren't 32; a path that isn't a regular file, a file that can't be read, or DPAPI that can't be loaded |

With interaction off, macOS 26.5 answers `errSecUserCanceled` when an item in a locked file keychain is looked up and `errSecAuthFailed` when one is added there, which an access list that refuses this build may answer too. `errSecInteractionNotAllowed` and `errSecInteractionRequired` say only that the call would have needed the person, which a locked keychain and a refusing access list both do. After any of these four, the adapter asks `SecKeychainGetStatus` whether the login keychain is locked, and answers `Locked` if it is and `Denied` if it isn't. A locked keychain still answers `errSecItemNotFound` for an item it doesn't hold, since its attributes can be read while it is locked, so `Missing` stays true there.

A save that fails throws `SourceSecretsUnavailableException` with the same problem, and with `Unavailable` where a read would have answered `Missing`, since a save never means the key is gone. A save that succeeds gives back the key the store keeps now, which `DesktopSourceSecrets` encrypts with.

#### One keychain: the login keychain

The macOS adapter keeps the key in the login keychain only. Each load and each save opens it by its path, `~/Library/Keychains/login.keychain-db` under `user.home`, with `SecKeychainOpen`, and makes its lookup, its add and any lock check with that one handle, which it releases when the call ends. The default keychain and the search list are never consulted, so a person who changes their default keychain doesn't split the install across two keys. Only the folder, `~/Library/Keychains`, is resolved to its real path. The file name stays `login.keychain-db`, and the file's attributes are read without following a link, so a login keychain that is a symbolic link is refused. The adapter keeps the file's identity, its `fileKey`, its device and inode, as found. A file without one can't be told apart and is refused. macOS always gives one, Windows never does, so the tests, which run on every desktop, pass the adapter an identity that falls back to the creation time. `SecKeychainOpen` gives a handle also for a file that isn't a keychain, so the adapter uses one only when `SecKeychainGetStatus` answers for it, `SecKeychainGetPath` gives back the same path, and the path, read again without following a link once the keychain is open, still names the same regular file. A login keychain that is missing, is a link, can't be told apart from other files, or fails any check answers `Unavailable`, never `Missing`. Tests point the adapter at another keychain through a constructor argument that only they set.

#### No automatic repair

The macOS adapter never modifies or deletes an item. `Missing` means only that the login keychain answered `errSecItemNotFound`.

An add that answers `errSecDuplicateItem` means an item appeared since the lookup, as when another Renkan window or process kept a key at the same moment. The adapter looks it up again in the same session. A valid 32-byte key there is the one the save gives back, so both writers encrypt with the same key and neither replaces the other's. A lookup that then answers anything else fails the save with what it answered, and nothing is written.

Only an item that the lookup confirms is malformed, one found without a password or with one that isn't 32 bytes, needs the person's help. It is `Unavailable` until they remove it in Keychain Access, after which the next load answers `Missing` and the next sign-in makes a new key. Removing the item loses access to every source secret it protected, so each source must be signed in to again, and it must be the item of this install: there is one item per install, under the service `app.renkan.source-secrets`, and its account is the SHA-256, in lowercase hexadecimal, of the absolute path of the install's secrets folder as UTF-8, without a trailing newline, as `printf %s <folder> | shasum -a 256` prints it. An item that holds a valid key is never one to remove, since another install or window may be using it. The screens say only that the key store can't be used, since that text is the same on every desktop.

The choice between `Locked`, `Denied` and `Unavailable` sits behind `KeychainCalls`, and the Security.framework calls behind `SecurityCalls`, so tests drive each answer through a fake.

On Windows, a key file is never replaced either. A save that finds one there, as when another Renkan window kept a key at the same moment, reads it: a valid 32-byte key is the one the save gives back, and anything else fails the save with what the read answered, or `Unavailable`, and leaves the file as it was. A file that DPAPI calls damaged, that is empty or larger than 4 KiB, or whose unsealed bytes aren't 32, reads as `Unavailable(Unavailable)`. `NTE_BAD_KEY_STATE`, which follows a password reset from outside the account and may never pass, reads as `Unavailable(Unreadable)`, as the status mapping above shows. Either way the file stays, sources wait for the store, and Check again asks it again. If it never answers, the person can't use sources until they remove `<folder>.key` by hand, which loses every source secret it protected, since Start over is only proposed.

### No prompts

No adapter call shows a system prompt, from any thread. The macOS adapter turns keychain interaction off with `SecKeychainSetUserInteractionAllowed(false)` for the length of each call, under one lock, and puts back what it was after. A call whose earlier setting can't be read, or that can't turn interaction off, is not made and answers `Unavailable`. A call whose setting can't be put back answers `Unavailable` too, whatever it returned. A locked keychain, or an item whose access list doesn't name this build, then answers `errSecInteractionNotAllowed` instead of asking for the password. The Windows adapter passes `CRYPTPROTECT_UI_FORBIDDEN`. Asking the person to unlock or allow is left to a later decision about a foreground action.

### No plaintext fallback

A desktop without a usable key store has no source secrets. There is no file, environment variable or setting that keeps a secret unencrypted, and no way to export them. The folder must sit outside the library folder and outside every backup, so neither a backup nor a copy of the library carries it.

### Ad-hoc signing

Because builds are signed ad hoc, the macOS adapter can use only the login keychain. The item's access list names the program that created it, by its code hash, and each update changes that hash. Since the adapter never prompts, the updated build is refused, which reads as `Unavailable(Denied)` while the keychain is unlocked and never as a lost key, so no secret is replaced. Which status macOS gives an updated ad-hoc build hasn't been checked; one the table doesn't list reads as `Unavailable(Unavailable)`. The person can't use sources until something lets the new build read the item, such as a foreground prompt or a Developer ID. There are no access groups to share the key with another app, and none are needed. A Developer ID would make the access list survive updates, and would need no change in this format.

## Checking the key store again, and a proposed Start over on Windows

[Telling the answers apart](#telling-the-answers-apart) and [Checking again](#checking-again) are built. Start over, and what the sections after them say of it, is not: nothing it describes changes behaviour until it is built and accepted, and the screens don't offer it.

### When it occurs

`CryptUnprotectData` answers `NTE_BAD_KEY_STATE` (`0x8009000B`) for `<folder>.key` when DPAPI can't decrypt the user's master key or the file isn't this user's. Windows doesn't say which of these it is:

- **Password reset.** Someone set the account's password without the old one, as an administrator can with `net user`, Computer Management or `lusrmgr.msc`. The master key stays sealed under the old password. [Microsoft warns](https://learn.microsoft.com/en-us/windows/win32/seccrypto/example-c-program-using-cryptprotectdata) that data protected before such a reset may not be recoverable. Whether setting the old password again brings the key back hasn't been checked, so recovery is uncertain and Renkan doesn't advise it. On a domain, DPAPI is meant to recover through the domain controller's backup key without the person's help. A change through the person's own old password, or through a password reset disk, re-encrypts the master keys and never causes this.
- **A passing failure.** Windows has logged `Master key decryption in memory failed` and then `NTE_BAD_KEY_STATE` on machines whose password never changed, a few times a day, with other calls succeeding between them ([Chromium issue 40125887](https://issues.chromium.org/issues/40125887)). Nobody has shown what causes it.
- **Another user's file.** The folder was copied from another account, or the file was sealed by someone else or with other entropy. It never passes.

A locked macOS login keychain is the other case this section covers. It passes once the person unlocks it, and the next check finds the key.

### What is kept

Everything, until the person chooses otherwise:

- `<folder>.key` is never replaced, renamed, rewritten or deleted because a load failed, however often it fails. The rules above already forbid that, and this section keeps them.
- Every `.secret` file stays where it is, and no new key is made while the old one can't be read.
- Signing out still deletes a source's file, since that needs no key.
- A load that fails keeps nothing in memory, as now, so the next check asks DPAPI again.

### Telling the answers apart

`WindowsDpapiKeyStore.problemOf` gives `NTE_BAD_KEY_STATE` a problem of its own, `KeyStoreProblem.Unreadable`. Every other code keeps the mapping above. `FramedInput` reads `Unreadable` from an extension's answer as `SourceProblem.Failed`, as it does the other three, so only Renkan can say it. The macOS adapter never answers it.

### Checking again

A check asks the key store, not a source. Before this, `SourceGateway` started one wait per source, and each wait called `secrets.read(source)`. That had two faults. Ten affected sources made ten reads every 5 minutes, all for the same key. And a source that has no secret file answers `null` before the key is asked for, so its wait ended as if the store had answered.

So `SourceSecrets` gains one store-level check, `checkKeyStore()`. `DesktopSourceSecrets` answers it under its mutex, so a check never overlaps another check, a read, a write or Start over. It returns the key it holds without asking the store, or makes one `load` and keeps the key that answers `Present`. It never reads a `.secret` file and never makes a key. Android's `KeystoreSecrets` answers `Ready`, since it never throws `SourceSecretsUnavailableException`. The check can end in three answers:

| Answer | From | What follows |
| --- | --- | --- |
| `Ready` | A key held, or `Present` | The wait ends and counts as one change of the sources. |
| `NoKey` | `Missing` | The wait ends and counts as one change of the sources. Reads answer no secret, and the next sign-in makes a key, as a first one does. |
| `Waiting(problem)` | `Unavailable(problem)`, `Unreadable` included | The wait goes on, and the screens show the problem. |

Either of two things runs the check. Neither prompts, and nothing retries inside the adapter.

- **Automatic.** `SourceGateway` keeps one wait for the whole store in place of one per source. The first source that fails with `SourceSecretsUnavailableException` starts it, and any other that fails while it runs joins it. It keeps the schedule it has for downloads: 15 seconds, 1 minute, then every 5 minutes for as long as Renkan runs, for `Unreadable` and `Locked` as for `Unavailable`. Each step is one `checkKeyStore()`, a single call on a file of at most 4 KiB, however many sources wait. When it ends it counts one change of the sources, so the screens, refreshes and downloads of every waiting source go on without a restart. `SourceController` starts it too when the screens find a source whose secret the store can't give. A check that answers `Waiting` changes only the problem the screens show for the sources already waiting, without reading any source's secret, and one that ends the wait shows the sources again.
- **Check again.** The source screens offer Check again in place of asking the person to restart Renkan. It runs the same `checkKeyStore()`, and an answer that ends the wait ends the automatic one too. One check runs at a time, and the control stays disabled until it ends. A second press within 2 seconds of the last check's end asks nothing and answers what that check did. Check again shows beside every source with `SourceStanding.KeyStoreUnavailable`, whatever the problem.

### Starting over

Only the person can give up on an unreadable key, and only on Windows. Start over appears beside Check again once Check again has answered `Waiting(Unreadable)` at least once, so a passing failure seen only in the background never offers it. It asks for confirmation and names every source that will be signed out.

Starting over sets `<folder>` and `<folder>.key` aside as `<folder>.previous` and `<folder>.previous.key`. It deletes nothing. The two sit side by side, and Windows moves one item at a time, so no single move takes both. A move cut short after the key alone would leave every `.secret` file beside a `Missing` key, and the next sign-in would make a new key and write over those files. A layout that puts both under one parent would move in one step, but installs already keep `<folder>.key` beside `<folder>`, and moving them under a parent is itself two moves. So the layout stays, and Start over leaves a durable record of what it does and moves the folder first:

1. **One at a time with secret access.** Start over runs in `DesktopSourceSecrets` under the mutex that reads, writes, deletes and checks take, so none of them runs between its steps.
2. **No key held in this run, and still unreadable at confirmation.** After the person confirms, and holding the mutex, it first looks at the key the instance holds. If it holds one, it moves nothing, asks the store nothing, and tells the person their sign-ins can be read again. Otherwise it makes one `load` and goes on only if that answers `Unreadable`. `Present` keeps the key, moves nothing, and tells the person the same. Any other answer moves nothing and shows that answer. The next section says why a key once held rules Start over out for the rest of the run.
3. **One pair aside.** If `<folder>.previous`, `<folder>.previous.key` or the record is there already, Start over moves nothing, names what is there and asks the person to deal with it first, as a separate confirmed action. `<folder>` may be there or not: a first sign-in saves the key before it makes the folder, so one cut short between the two leaves `<folder>.key` alone.
4. **The record.** It writes `<folder>.start-over` beside the folder as the key is written: a temporary file, synced, moved into place without replacing anything. A temporary file left by a write cut short is not a record. Each move below is made with `MOVEFILE_WRITE_THROUGH`, so it is on disk before the next step starts.
5. **The folder, then the key.** It sets each aside by the rule below, the folder first, then the key. The key never moves while `<folder>` is there, so no `.secret` file ever sits beside a `Missing` key.
6. **The end.** It deletes the record, holds no key, and answers. The next sign-in finds no key, answers `Missing`, and makes a new key as a first sign-in does.

**Setting an item aside.** Each of the two items, `<folder>` and then `<folder>.key`, is set aside by what is at its name and at its destination, `<folder>.previous` or `<folder>.previous.key`, as a lookup that doesn't follow links sees them:

| At its name | At its destination | What Start over does |
| --- | --- | --- |
| Something | Nothing | Moves it to the destination, without replacing anything |
| Nothing | Something | Nothing: it was moved |
| Nothing | Nothing | Nothing: there is nothing to set aside |
| Something | Something | Moves nothing of either item, and stops |

Both items are looked up before either moves. If either is in the last row, Start over moves nothing, leaves the record, and the store answers `Unavailable`. The source screens name the item in the way and ask the person to move it; Renkan deletes neither. Only something outside Renkan can put an item at a destination while the record is there, since step 3 found both destinations empty before it wrote the record, and nothing Renkan does adds one. Each automatic check asks again on its schedule, a few lookups and no call to the key store, and the first after the item is gone finishes.

**Every state while the record is there.** With the record there, these are the 16 states of `<folder>` (F), `<folder>.previous` (F′), `<folder>.key` (K) and `<folder>.previous.key` (K′), where 1 means something is at that name. Start over's own steps, cut short anywhere, leave only the states marked as reached; every other state needs something outside Renkan to add or remove an item after the record was written.

| F | F′ | K | K′ | How it arises | What finishing does |
| --- | --- | --- | --- | --- | --- |
| 1 | 0 | 1 | 0 | Reached: cut short before the first move | Moves the folder, then the key, then deletes the record |
| 1 | 0 | 1 | 1 | Outside: an item at the key's destination | Stops in the way of K′ |
| 1 | 0 | 0 | 0 | Outside: the key was removed | Moves the folder, then deletes the record |
| 1 | 0 | 0 | 1 | Outside: the key was moved aside by hand | Moves the folder, then deletes the record |
| 1 | 1 | 1 | 0 | Outside: an item at the folder's destination | Stops in the way of F′ |
| 1 | 1 | 1 | 1 | Outside | Stops in the way of F′ and K′ |
| 1 | 1 | 0 | 0 | Outside | Stops in the way of F′ |
| 1 | 1 | 0 | 1 | Outside | Stops in the way of F′ |
| 0 | 1 | 1 | 0 | Reached: cut short between the two moves | Moves the key, then deletes the record |
| 0 | 1 | 1 | 1 | Outside: an item at the key's destination | Stops in the way of K′ |
| 0 | 1 | 0 | 0 | Outside: the key was removed | Deletes the record |
| 0 | 1 | 0 | 1 | Reached: cut short after both moves | Deletes the record |
| 0 | 0 | 1 | 0 | Reached: there was no folder at confirmation, cut short before the key's move | Moves the key, then deletes the record |
| 0 | 0 | 1 | 1 | Outside: an item at the key's destination | Stops in the way of K′ |
| 0 | 0 | 0 | 0 | Outside: both were removed | Deletes the record |
| 0 | 0 | 0 | 1 | Reached: there was no folder at confirmation, cut short after the key's move | Deletes the record |

No access ever sees `.secret` files at `<folder>` beside a `Missing` key: while the record is there nothing uses the store, and finishing moves the key only once nothing is at `<folder>`. Where finishing stops, it has moved nothing, so the person only has to move the item in the way.

Without the record, Renkan never looks at `<folder>.previous` or `<folder>.previous.key`. `<folder>.key` without `<folder>` is what a first write leaves when it is cut short or fails after the key was saved and before the folder was made: reads answer no secret before the key is asked, and the next write makes the folder.

**Finishing a Start over that was cut short.** While `<folder>.start-over` is there, nothing uses the store. Before any read, write, delete, check or save, still holding the mutex, `DesktopSourceSecrets` finishes by the rule above and then deletes the record. Only then does the access go on, so a sign-in after a Start over cut short between the moves finishes the key's move, finds no key, and makes a new one; no access ever answers from a state part way through. A `Missing` key while the record is there never leads to a new key. If finishing stops, the access answers `Unavailable`, as above.

Renkan keeps the pair set aside and never reads it. Whether any step makes its key readable again, such as setting the old password, hasn't been checked, so the screens don't suggest moving it back.

### Sessions and accounts held in memory

Start over changes files, but secrets also live in memory once read: `SiteSessions` keeps each website session it opened and gives it back without reading again, `SourceGateway` keeps each server source's account token, and a running source makes requests with them. A cookie renewal is stored later through `SiteSessions.save`, and after a reset that write would find no key, make a new one and store the old account's cookies under it. So would a server key kept again as a new account.

A reset could end every affected source, drop the cached sessions and tokens, and refuse a renewal from an earlier generation of the store. That needs a generation threaded from `DesktopSourceSecrets` through `SiteSessions`, `SourceGateway` and each running source, across source sets, and it must also catch a renewal already waiting on the mutex. Start over instead runs only while nothing in memory can hold a secret, which one rule in `DesktopSourceSecrets` decides:

- **A key held is never dropped.** Once a `load` answers `Present`, or a save makes a key, the instance keeps it for the rest of the run. No read, check or Start over lets it go. So a check answers `Ready` from then on, and Start over, at step 2, moves nothing.
- **Nothing is decrypted or encrypted without that key.** A website session, a server token or a renewal holds an account's cookies or key only after a read or a write that had the key. Without one, a read of a source that has a file fails, a sign-in fails, and what is cached holds no secret: a session after signing out is empty, and a server source without a file has the token `None`.

So any recovery in a run, from an automatic check, Check again or any access, cancels a pending confirmation for the rest of that run, and the store refuses Start over even when the screens still show it. A fresh `Unreadable` can only come from a new run, which starts with nothing cached, and Start over must be offered again from a Check again in that run. The screens take the offer down, and close an open confirmation, when any check answers `Ready` or `NoKey`, but the store doesn't rely on them.

### Tests this needs

- **A renewal queued across a reset.** A fake key store answers `Unreadable`, Check again answers `Waiting(Unreadable)`, then a background check answers `Present`. A website session opens with stored cookies, and a renewal of one of them waits on the mutex. The store is set to answer `Unreadable` again, and the person confirms Start over. Start over moves nothing, asks the store nothing, and answers that the sign-ins can be read again. The renewal is stored under the old key, and a new instance over the same folder and key reads it. The same runs for a server source whose key is kept again as a new account.
- **A run that never held a key.** Start over confirmed in a run whose store always answered `Unreadable` sets the pair aside, and a sign-out before it leaves no session that writes afterwards.
- **Every state while the record is there.** For each row of the table above, over a temporary folder, the first access makes exactly the moves the row names, keeps or deletes the record as it says, and answers `Unavailable` where it stops. A new key is made only after the record is gone.
- **A key without its folder.** A first sign-in whose save of the key succeeds and whose write of the secret fails, then `Unreadable`, then Start over: the key is set aside and the next sign-in makes a new key.

### What the person sees

| Answer | Source screens | Actions |
| --- | --- | --- |
| `Locked` | The key store is locked. Unlock it, and Renkan checks again. | Check again |
| `Denied` | The system key store refused Renkan. Check that you're signed in to the same user account. | Check again |
| `Unreadable` | Windows can't unlock Renkan's key to your sign-ins. This can happen after a Windows password is reset instead of changed, and it may not be recoverable. Renkan keeps your sign-ins as they are. | Check again, then Start over |
| `Unavailable` | The key store can't be used right now. | Check again |
| `Unavailable`, with a Start over unfinished | Renkan couldn't finish starting over, because something is at `<name>`. Move it elsewhere, and Renkan finishes. | Check again |

Downloads keep waiting with `DownloadWait.SourceUnavailable`, and refreshes keep taking the failure as not started, once per source per stretch of a run, as the rules above say.

### Open questions

- Whether `Unreadable` should also cover `ERROR_INVALID_DATA` and `NTE_BAD_DATA`, which DPAPI gives for a damaged file and which never pass.
- Whether to keep the pair set aside forever, or to offer its deletion once every source was signed in to again.
- None of these Windows answers has been produced on a real machine yet. Resetting a test account's password from another administrator account would show which code a real reset gives, and whether setting the old password again brings the key back. Until that is shown, the screens give no advice about the old password.
- Whether Java's `Files.move` can pass `MOVEFILE_WRITE_THROUGH`, or Start over needs its own call through the JNA binding.

## Consequences

The desktop can keep source secrets as strongly as Android. The core is tested without the real login keychain or any system prompt, through an in-memory `WrappingKeyStore` in `jvmTest`, and each adapter's mapping through a fake binding. `MacKeychainKeyStoreTest` also runs the real `SecurityKeychain`, `loginKeychain` and `DesktopSourceSecrets` over fake keychains whose default changes from one to another and back, and checks that one key is made and no file is rewritten. The source screens' cold starts are tested by writing with `DesktopSourceSecrets`, opening a new instance over the same folder and locking the store. `MacKeychainKeyStoreRealTest` runs the real Security.framework against a keychain file it makes in a temporary folder, opens by its path, locks and deletes, only with `-Prenkan.realKeychain=true`; it never opens the login keychain.

Losing the key, as when the person deletes it from their login keychain or removes `<folder>.key`, signs every source out. Their files stay until the next sign-in replaces them. A Windows key file that can't be unsealed reads as `Unavailable(Unreadable)` when it is another user's, as after the folder moved to another user, and as `Unavailable(Unavailable)` when DPAPI calls it damaged, until it is removed.

Pending before desktop sources turn on:

- choosing where `desktopApp` keeps the folder, outside the library folder and backups, and wiring `DesktopSourceSecrets` with `platformWrappingKeyStore`;
- running the Windows adapter on Windows, including a denied store, a key file from another user and two windows that keep a key at the same moment. Its behaviour is unverified there;
- checking on macOS what an updated ad-hoc build reads from the login keychain, and deciding how the person lets it read the key, since the adapter never prompts;
