<p align="center">
  <img src="assets/renkan.svg" width="112" height="112" alt="Renkan logo">
</p>

<h1 align="center">Renkan · 連環</h1>

<p align="center">
  <strong>One library. Every device.</strong><br>
  An offline-first manga reader for Android, iOS, Windows, and macOS.
</p>

> **Renkan is in the design stage.** The features below are planned. There are no builds available yet.

## Pick up where you left off

Read a chapter on your phone during your commute, then open it on your laptop at home. Renkan aims to remember the exact page of a manga or how far you scrolled through a webtoon.

The name *Renkan* (連環) means linked rings. It reflects the idea that each device can work independently while sharing one library.

## Reading and library

| Feature | Planned support |
| --- | --- |
| Reading modes | Right-to-left and left-to-right paging, two-page spreads, and continuous vertical scrolling |
| Page controls | Pinch and double-tap to zoom, automatic border cropping, and keyboard shortcuts |
| Library | Categories, search, filters, bookmarks, reading history, and new chapter updates |
| Offline reading | Local CBZ archives and image folders, chapter downloads, and optional Wi-Fi downloads for upcoming chapters |
| Backups | Import and export of Mihon-compatible `.tachibk` backups, including migration from Komikku |
| Tracking | Optional progress updates with AniList, MyAnimeList, and MangaUpdates |

## Sync and privacy

Renkan's design keeps a local copy of your library on each device. You can read downloaded chapters offline and sync your changes when you reconnect. Reading on one device won't require another device to stay online.

Sync is optional. When enabled, it will use end-to-end encryption so only your paired devices can read library changes. You can also host your own sync relay.

| Shared across paired devices | Kept on each device |
| --- | --- |
| Library entries, categories, and bookmarks | Downloaded chapters, local files, and cached images |
| Reading position, chapter status, and history | Download rules and storage preferences |
| Tracker links and progress | Tracker credentials and source cookies |

Connecting a tracker lets Renkan send reading updates to that service separately from encrypted device sync.

## Sources and extensions

Renkan aims to support existing Mihon extensions, including those from [Keiyoushi](https://github.com/keiyoushi/extensions-source). Compatibility will vary by extension, platform, and how the app is distributed.

Renkan is an independent reader. It does not host manga or include a catalog. Readers choose their own files and sources.

## Acknowledgments

Renkan draws inspiration from Tachiyomi, [Mihon](https://github.com/mihonapp/mihon), and [Komikku](https://github.com/komikku-app/komikku). [Zoukan](https://github.com/JasperNg/zoukan) and [Dōchō](https://github.com/Grillza/docho) have helped inform the desktop and iOS designs.

## License

Renkan is licensed under the [Apache License 2.0](LICENSE). [NOTICE](NOTICE) lists the third-party code and names it includes.
