# ADR 0014: Still WebP pages

## Status

Proposed.

## Context

Many chapters hold WebP images, and sources send them. [ADR 0003](./0003-bounded-local-archive-and-folder-indexing.md) and [ADR 0005](./0005-bounded-band-decoding-and-resource-budgets.md) describe only PNG and JPEG pages, whose structure Renkan checks as bytes stream past and whose decoders keep little beyond the band on show.

WebP differs in three ways. A file may be lossy, lossless or lossy with a separate alpha plane, and the last two need memory for the whole image however small the band is. A few bytes of a lossless file can ask for tens of thousands of decoding tables. Android's decoder also reports success for a band whose data is missing and fills its rows with black or nothing.

## Decision

### What counts as a page

- Accept a file of one `VP8 ` or `VP8L` chunk, or a `VP8X` header followed by one image, with or without an `ALPH` chunk. Treat `.webp` files as pages, and recognize WebP by content under any page name.
- Report an animation as an unsupported format, an image beyond the size limits of every page as too large, and any other fault as a damaged image. The file must end where its header says. The size in that header must be even, while a chunk may have an odd size and is then followed by one zero byte. Chunks must be in order, and every header must state the same image size. This refuses some files that lenient decoders open, such as one with bytes after its end.
- Take the orientation from the first `EXIF` chunk, under the rules for JPEG, whether it comes before or after the image. Leave color profiles to the platform, which applies those it understands: Skia while it decodes on desktop, as the Java runtime does for JPEG, and Android when the page is drawn. Ignore other metadata.

### Memory

- Check the container and the headers as a stream, in memory that does not depend on the file's size. For lossless data and compressed alpha, also read the transforms, the color cache and the image that assigns groups of prefix codes to the pixels, because they decide what a decoder allocates. The check ends there. Data that breaks off later, in those codes or the pixels, is left to the decoder.
- Estimate that memory from the layout of libwebp's decoder, rounded up, and reserve it in the decoded-pixel budget before each decode. It includes the second set of decoding tables that libwebp may set aside, a record of every chunk, and what a decoder copies and expands of a color profile. A page that does not fit says it is too large.
- Let a decoder state the bytes it needs for any band beside the bytes for each pixel: copies of the file, and on desktop the whole decoded page. It takes them only while a band decodes, which is when they are reserved.

### Decoding

- On Android, decode bands with the platform's region decoder, opened for each band because it keeps a copy of the file. It starts only on even rows and columns, so cut off what it decoded too many at full size. A reduced band may start one stored pixel early.
- Before any band of a page counts, decode its last rows once. They fail when data is missing, so a shortened page fails as a whole and cannot complete a chapter.
- On desktop, decode the whole page for each band with the Skia library that Compose already bundles, and keep the band. Its decoder has no bands of its own, and another decoder would be a new dependency. For WebP on desktop, this replaces the rule in [ADR 0005](./0005-bounded-band-decoding-and-resource-budgets.md) that a tall page is never decoded whole. The rest of ADR 0005 stands, and the whole page counts in its decoded-pixel budget.

## Consequences

- Chapters added earlier gain their WebP files as changed pages at the next **Rescan**, which asks first. Nothing in the schema changes, and declining keeps the chapter as it was.
- Decoding the last rows is a guard tested against shortened files of each kind on Android 8.0 and Android 16. It does not validate the whole stream, so damage that leaves every row decodable can still be shown and count, as with JPEG.
- Large lossless and transparent pages are refused sooner than PNG or JPEG pages of the same size: on Android near 16 million pixels for a lossless page. On desktop every WebP page is limited by its whole size, and a tall one costs a full decode for each band.
- A source's image that passes the checks and then fails to decode has already set its page's digest, as [ADR 0012](./0012-source-calls-through-a-request-broker.md) describes. If the source replaces it, **Use new pages** accepts the new one.
- The estimate follows libwebp as Android 8.0 to 16 and Skia use it. A decoder that allocates differently needs another look.
- Extensions are told that the app shows `image/webp`. The iPhone and iPad app has no reader yet, so it shows no WebP pages either.
