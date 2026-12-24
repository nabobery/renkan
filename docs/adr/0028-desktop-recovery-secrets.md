# ADR 0028: Recovery secrets in the desktop's secret store

## Status

Accepted on Windows. Proposed on macOS and Linux, where the store tools are tested only through recorded commands. Supersedes [ADR 0025](./0025-pausing-and-moving-a-backup-schedule.md) where changes to a schedule from two windows on one data folder are best effort: setup, moves, turning off, pausing and resuming now hold a lock. Changing how many copies are kept doesn't, so a change to that count made in another window during a move can be lost. Copies still take no lock, and the rest of ADR 0025 still holds.

## Context

[ADR 0022](./0022-scheduled-backups-in-a-renkan-format.md) offers encrypted scheduled copies with a recovery secret that works on a new device, and fails a run rather than writing an unencrypted copy. The [envelope](../backups/encrypted-copies.md) and its reader already exist. A schedule runs every day without asking the person, so the device must keep the secret, and it must not sit in a plain file next to the schedule's records.

## Decision

Keep each encrypted schedule's recovery secret in the operating system's secret store, behind the internal `SecretStore` interface in [SecretStore.kt](../../shared/src/jvmMain/kotlin/app/renkan/backup/SecretStore.kt). The secret is saved under the schedule's ID, which isn't secret.

| System | Store | How Renkan reaches it |
| --- | --- | --- |
| Windows | DPAPI with the signed-in user's scope, without the machine-wide flag and with fixed extra entropy | `CryptProtectData` and `CryptUnprotectData` through Java Native Access, which the desktop already uses for file identities. The sealed bytes go to `backup-keys/<schedule>.dpapi` in the app's data folder. Only the same Windows user on the same machine can open them. |
| macOS | The login keychain, as a generic password for the service `app.renkan.scheduled-backups` | `/usr/bin/security`. Saving runs `security -i` and writes the command with the secret to its standard input, so the secret never appears in a process listing. Reading prints the secret to Renkan's pipe. |
| Linux | The Secret Service, such as GNOME Keyring or KWallet | `secret-tool`, which reads the secret from standard input and finds it by the attributes `application` and `schedule`. It exits 1 both when nothing matches and when the service fails, and prints a message to standard error only for a failure, so Renkan treats a lookup or removal that exits 1 silently as finding nothing. Renkan notes only whether the tool printed anything there and keeps none of it. |
| Others | None | Encryption isn't offered. |

A store counts as available when its library loads or its tool is installed. Checking writes nothing. Setup saves the secret and reads it back before it records the schedule, so the first encrypted copy always has a stored key. If the store refuses, nothing is set up. Turning a schedule off removes its secret from the store. The copies then open only with the secret the person saved. Before anything that can't be undone, Renkan records the schedule's ID, never the secret, in `secret-removals.txt` in its data folder: before turning off deletes the settings, before setup stores a new secret, and before a move stores the secret under its new name, when both names are recorded. If the record can't be written, as on a full disk, the change is refused with the settings failure and nothing changes. The settings go next, so an encrypted schedule never loses its secret while its settings remain. A name leaves the record once a read after its removal finds nothing, or once its schedule is the one the settings name, so a store that reports a removal but still holds the secret, or can't be read, keeps the name recorded. When the store fails to remove a secret, the name stays recorded, and Renkan removes it again when it next starts and before each later setup, move or turn-off. It never removes the secret of the schedule the saved settings or the window name, and it tries nothing while the settings can't be read. Turning off still succeeds without a message, because the schedule is gone and the person has nothing to do. Windows and processes on one data folder take turns through `scheduled-backups.lock` in the same folder: a file lock, which belongs to the whole process, together with a lock shared by the windows of one process. Setup, a move, turning off, pausing and resuming hold it while they read the saved settings again, check that they still name what the window shows, and record, keep or remove secrets and save or delete the settings. It isn't held while a folder is picked or a copy is made or checked. The retry only tries to take it, and skips when another window holds it, which may be waiting on the store, so starting never waits behind another window. If the lock can't be taken, as on a folder that can't be written, the change is refused with the settings failure and nothing changes, and the retry skips.

The secret is shown once after setup, and the screen's state hides it from `toString`. It never goes to a log, a message, the schedule's records or a copy, and errors from the store carry no tool output. A run whose secret is missing, doesn't match the schedule or can't be read reports `KeyUnavailable` and writes nothing. Unencrypted schedules call the store only to check an unfinished attempt, which may have been an encrypted copy made by hand, or to remove a secret recorded as left behind.

Recovery on a fresh install takes the secret the person types or pastes. A secret that is malformed or opens none of the encrypted files changes nothing and shows no contents. Recovery never reads the store.

### Pausing, moving and backing up now

Pausing and resuming ([ADR 0025](./0025-pausing-and-moving-a-backup-schedule.md)) keep the schedule's records, so its secret stays under the same name. Moving a schedule continues it in new records under a new name. The secret is saved and read back under that name before the move is saved, and removed from the old name only once it is. If the store can't keep it, the move is refused and the schedule stays in its folder. A secret that is already missing isn't made again, so the moved schedule still reports that its key is unavailable.

A copy made with **Back up now** ([ADR 0027](./0027-backing-up-now.md)) is encrypted exactly when the schedule's copies are, with the same secret, and fails the same way when the secret can't be read. Once a typed secret opens them, recovery offers such copies alongside the schedule's own, and a secret that opens only those counts as right.

### Staging

The staged snapshot ([ADR 0026](./0026-staging-large-scheduled-copies.md)) holds the portable rows unencrypted among the app's own data, like the library itself. Only the file that reaches the copy folder is encrypted, as it is written. The free-space check for that folder already includes the envelope's 37 bytes.

Writing an encrypted copy streams, but reading one doesn't. AES-GCM releases nothing until it has checked the tag at the end, so read-back, folder scans and recovery hold the whole ciphertext and the decrypted copy in memory, about three times the copy at the peak. An encrypted copy is therefore limited to 64 MiB, a quarter of the 256 MiB a copy reserves, rather than the 256 MiB of an unencrypted one. A larger encrypted copy is refused as too large after the snapshot and before anything reaches the folder, and the reader refuses a larger encrypted file it is asked to check. An envelope that authenticates each chunk as it streams would lift this limit, but it changes the file format and needs a decision of its own.

### Dependencies

No dependency is added. Java Native Access 5.18.1 is already in `jvmMain` under the Apache License 2.0, dual-licensed with the LGPL 2.1. The macOS and Linux tools ship with the system or its keyring packages and aren't bundled. Using the command-line tools avoids binding Core Foundation and libsecret through JNA, at the cost of starting a short process for each save, read and removal.

## Consequences

The desktop offers encrypted copies wherever a store is available, and only unencrypted copies with the existing warning elsewhere. A person who loses the shown secret can still make and check copies on the same device but can't recover them anywhere else.

A DPAPI-sealed file is tied to the Windows user profile. Resetting the password from outside the account, or moving the data folder to another user, makes it unreadable, and the schedule then reports that its key is unavailable.

The macOS and Linux adapters have been tested only against recorded commands. Before calling them verified, run setup, a scheduled copy, turning off and recovery on each system. Check that `security -i` accepts its input from a pipe, and that `secret-tool` prints nothing to standard error when a lookup or removal finds nothing, since any message there counts as a failure. On Linux, check that a locked keyring prompts or fails rather than hangs. A tool that runs past its deadline is stopped with the processes it started, but a child that outlives the tool and keeps its output open isn't tracked on those systems; check that none is left behind.
