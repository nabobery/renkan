# ADR 0031: Device settings

## Status

Proposed. The storage and the decision of whether a download may run are built, and so are the adapters that report the network on Android and the desktop ([ADR 0033](./0033-downloads-on-metered-networks.md)). The settings screen and the queue that asks the decision are not built yet.

## Context

Downloads need settings that belong to one device: whether they may use a metered network, and whether the person paused them. Later settings, such as how often titles are checked for new chapters and how long downloaded chapters are kept, belong to the device too. Android has no app settings store, and the library database is already on every platform. Each `LibraryDatabase` instance serialises its reads and writes ([ADR 0002](./0002-sqlite-identity-and-forward-only-schema.md)), though more than one desktop launch can open the same file.

A setting of one device must not travel. A phone set to download on unmetered networks only should not pass that to a desktop through a backup, and a person restoring a backup into an empty library should not find the library counted as not empty because they changed a setting first.

A person may want one title to be stricter than the device, such as a large title that should never use mobile data even when the device allows it. Reading is never held back by any of these settings.

## Decision

### One table of settings

Settings are rows of `device_setting (key, value)`. A key is non-empty text without NUL, and a value is text. A setting without a row has its default, and so does a row whose value is not one of the setting's values: no row is written until the person changes a setting.

SQLite checks that a key is not empty and has no NUL; the writer checks which keys Renkan knows, as typed `DeviceSetting` values, and refuses any other key. A later setting adds a key in code, not a schema change. A row whose key the build does not know is left as it is and never read.

The first settings are:

- `unmetered_only`, on by default. Downloads run on unmetered networks only, which on Android is the not-metered capability, so Ethernet counts.
- `downloads_paused`, off by default. While it is on no download runs, on any platform. It is separate from pausing each request ([ADR 0030](./0030-downloads-give-way-to-reading.md)): it holds every request, including those asked for later, and keeps each request's own state.

### Stricter titles

`download_rule (edition_id, only_unmetered)` holds one rule per edition. With `only_unmetered` set the title downloads on unmetered networks only, whatever the device allows. Without it, or without a row, the title follows the device. A rule can only add this restriction and never lets a title use a network the device forbids. Only an edition in the library takes a new rule.

Removing an edition keeps its rule, as it keeps its other rows ([ADR 0004](./0004-device-local-file-access-and-relink.md)), and restoring the edition brings the rule back. The rule's foreign key has no cascade, like the edition's other rows: deleting an edition that has a rule is refused.

### When a download may run

One pure decision answers whether a download may run now, and why not. Its inputs are the network (unmetered, metered, none or unknown), `unmetered_only`, the title's rule and `downloads_paused`. It answers in this order:

1. Paused, while `downloads_paused` is on.
2. No network, or an unknown network: the download waits whatever the settings say.
3. An unmetered network: the download runs.
4. A metered network: the download waits when `unmetered_only` is on, or when the title's rule is set while the device allows metered networks. Otherwise it runs.

The desktop has no metered signal. Its adapter reports an unmetered network whenever it runs, so only **Pause downloads** applies there, and the desktop offers only that setting.

### On this device only

Both tables stay out of backups, Renkan's own backup copies, Mihon and Komikku exports and merges, and neither makes a library count as not empty for a restore. A test classifies every column of the database as portable or device-only, so a new setting table can't be backed up by accident.

## Consequences

- Settings need no store beside the library, and they commit with the library's other writes.
- A later setting needs only a key, its type and its default. A setting that needs more than one value per key, or a value per title, needs a table of its own, as titles' rules have.
- A person who moves to another device sets its settings again.
- An unreadable value falls back to its default without an error. For downloads that default is the safer one: unmetered networks only, and not paused.
