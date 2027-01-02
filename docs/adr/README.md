# Architecture decision records

Architecture decision records capture durable technical choices and their consequences rather than temporary delivery notes.

| ADR | Decision |
| --- | --- |
| [0001](./0001-kmp-shared-core-and-thin-launchers.md) | One shared Kotlin Multiplatform library with thin platform launchers |
| [0002](./0002-sqlite-identity-and-forward-only-schema.md) | Bundled SQLite storage, app-owned identities, and forward-only migrations |
| [0003](./0003-bounded-local-archive-and-folder-indexing.md) | Preflighted local archive and folder indexing with damaged-page isolation |
| [0004](./0004-device-local-file-access-and-relink.md) | Device-local file access, explicit relink, and non-destructive removal |
| [0005](./0005-bounded-band-decoding-and-resource-budgets.md) | Band decoding, app-wide resource budgets, and uniform EXIF orientation |
| [0006](./0006-reading-progress-generations-and-completion.md) | Separate resume and furthest progress, unread generations, and verified completion |
| [0007](./0007-strict-extension-catalog-decoding.md) | Strict, bounded extension catalog decoding with exact source IDs |
| [0008](./0008-extension-repositories-with-last-good-catalogs.md) | Extension repositories fetched on request, with guarded last-good catalogs |
| [0009](./0009-android-extensions-in-isolated-processes.md) | Android extensions kept as private files and run only in an isolated process |
| [0010](./0010-extension-runtime-and-source-listing.md) | Keiyoushi Runtime as its own package, and sources compared with their listing |
| [0011](./0011-source-instances-and-remote-editions.md) | Source instances as the identity of remote editions, and reading before adding |
| [0012](./0012-source-calls-through-a-request-broker.md) | Source calls in the isolated process, with requests and sign-in kept by the app |
| [0013](./0013-discovery-across-sources.md) | Search across sources, links, filters as data, saved searches and covers |
| [0014](./0014-still-webp-pages.md) | Still WebP pages, checked as a stream and decoded with their memory reserved |
| [0015](./0015-website-sources.md) | Website sources, with each site approved and signing in on its own page |
| [0016](./0016-offline-android-backup-decoding.md) | Mihon, Komikku and early Tachiyomi-style backups decoded offline, with losses and repeated identities reported |
| [0017](./0017-offline-aidoku-backup-decoding.md) | Aidoku backups decoded offline, with everything withheld that a lock may have hidden |
| [0018](./0018-backup-previews.md) | Checking an Android backup without importing it, with hidden titles only counted |
| [0019](./0019-imported-titles-without-pages.md) | Imported titles without pages, inactive saved searches, origins and receipts |
| [0020](./0020-merging-a-backup-into-a-collection.md) | Merging a reviewed backup into a collection, with ordered receipts and refusal on any change |
| [0021](./0021-linking-imported-titles.md) | Imported titles linked to files or one source on request, keeping their IDs, membership and claims |
| [0022](./0022-scheduled-backups-in-a-renkan-format.md) | Scheduled backups in a Renkan format and recovery into an empty library |
| [0023](./0023-android-backup-export.md) | Mihon and Komikku export, consent, saved search replay and publication requirements |
| [0024](./0024-aidoku-backup-export.md) | Aidoku export from the desktop, with page numbers from 1 and canonically equal category names left out |
| [0025](./0025-pausing-and-moving-a-backup-schedule.md) | Pausing a backup schedule and moving it to another folder, without deletion rights over either folder's existing files |
| [0026](./0026-staging-large-scheduled-copies.md) | Staging large scheduled copies and recoveries on the desktop in private files, checked as they stream |
| [0027](./0027-backing-up-now.md) | Backing up now, also while paused, with copies that no schedule deletes and that recovery offers |
| [0028](./0028-desktop-recovery-secrets.md) | Recovery secrets of encrypted desktop copies kept in the system's secret store, and a lock on schedule changes across windows. [0053](./0053-streaming-encrypted-copies.md) proposes checking encrypted copies one chunk at a time with the same recovery secret. |
| [0029](./0029-downloaded-chapters.md) | Downloaded chapters kept as private files per copy and revision, with rows that decide what is kept, two-phase deletion, leases and one owning process |
| [0030](./0030-downloads-give-way-to-reading.md) | Downloads give way to reading, an opening lists its pages again after any failed read, download requests keep their order, states and reasons on the device, a chapter downloads through its opening, which commits each page under the opening's permission and account, and one queue per process runs the requests, wakes them and holds those that kept pages as another account for the person |
| [0031](./0031-device-settings.md) | Device settings kept as checked keys on the device, outside backups, with titles that can only be stricter about metered networks |
| [0032](./0032-reading-downloaded-chapters.md) | Downloaded chapters read from their files and from their source for the rest, completing like files once complete, with Download again for damaged pages and a chapter the source stopped listing opening from a complete download |
| [0033](./0033-downloads-on-metered-networks.md) | Downloads on metered networks, with Android's default network mapped to a kind, captive portals unknown, a VPN on API 28 metered, the system default network followed on API 26 and 27, and the desktop always unmetered |
| [0034](./0034-downloading-in-the-background.md) | Downloading in the background on Android, with jobs holding the application queue and notifications that name no title |
| [0035](./0035-refreshing-the-library-on-a-schedule.md) | Refreshing the library on a schedule, one resumable run at a time with a result per title, the latest finished run kept, and titles and hidden categories chosen on the device |
| [0036](./0036-keeping-and-releasing-downloads.md) | Keeping and releasing downloads, previewing a retention rule and counting stored page bytes |
| [0037](./0037-first-run-introduction.md) | A skippable welcome on this device, with separate notification request history and priority for shares and work in progress |
| [0038](./0038-confining-the-windows-source-helper.md) | Confining the Windows source helper with an AppContainer and a job, with Windows sources kept off |
| [0039](./0039-signed-desktop-extension-packages.md) | Signed desktop extension packages, verified XML metadata and immutable class and resource bytes |
| [0040](./0040-one-desktop-process-owns-the-library.md) | One desktop process owns the library folder from startup until the offline store closes |
| [0041](./0041-mac-host-boundary.md) | Keep macOS extension execution disabled until source state and process lifetime are isolated |
| [0042](./0042-desktop-source-secrets.md) | Source secrets on the desktop, in one AES-GCM file per source under a key the system key store protects, with a locked store kept apart from a lost key (proposed) |
| [0043](./0043-desktop-helper-process-and-protocol.md) | A desktop helper process per source, a versioned frame protocol over its streams, and a supervisor that ends it without trusting it |
| [0044](./0044-per-edition-reading-layout.md) | An optional reading layout per edition, kept on this device only and chosen before the layout a chapter carries or stored |
| [0045](./0045-desktop-distribution-through-github-releases.md) | Desktop installers drafted as GitHub Releases with `SHA256SUMS`, an ad-hoc-signed DMG and an unsigned MSI that installs per user, and signing left to a future owner-controlled job |
| [0046](./0046-desktop-reader-windows.md) | A window for each chapter on the desktop, with the library window hidden while one is open and the last window quitting |
| [0047](./0047-desktop-file-drops.md) | One file or folder dropped on the desktop library window, added by the same action and checks as a picked one |
| [0048](./0048-closing-while-the-library-opens.md) | Closing the library while its database is still opening, cancelling the running action first and waiting for it only after the open ended |
| [0049](./0049-desktop-windows-and-drops-while-work-runs.md) | The library window showing for an action whose last reader window closed, no window coming back once quitting begins, and drops from network shares checked off the window thread within 15 seconds on two threads |
| [0050](./0050-desktop-source-chapters.md) | Desktop reading from files and complete downloads while source actions are unavailable |
| [0051](./0051-desktop-dialog-choices-read-within-a-time-limit.md) | What a desktop chapter dialog chose read within 15 seconds on the two threads drop lookups use, and a choice that can't be read ending its action |
| [0052](./0052-source-capabilities-and-cancellation.md) | How source availability, unsupported operations, permission denials, timeouts and cancellation determine recovery and download waits |
| [0054](./0054-refusals-need-the-brokers-evidence.md) | Which refusals an extension may report and what the request broker must have seen during the call |
| [0056](./0056-android-export-destination-capacity-and-komikku.md) | Android export into a folder Renkan creates the file in, measured before it gets limits, and Komikku offered with the desktop's date warning (proposed) |
| [0057](./0057-desktop-helper-runtime-and-class-loader.md) | One extension library for Android and the desktop, the desktop helper's one JAR, its in-memory class loader, memory limits and output kept to frames, with Android shims left to a second phase |

An accepted ADR may be superseded by a later ADR. Do not silently edit its decision to describe a different design.
