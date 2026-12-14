# ADR 0005: Bounded band decoding, app-wide resource budgets, and uniform EXIF orientation

## Status

Accepted.

## Context

Long vertical strips (such as 1,200 by 30,000 pixels) require well over 100 MiB as a single RGBA raster and can easily exhaust mobile memory or stall frame rendering when combined with neighboring page prefetch. Platform image decoders also handle EXIF orientation tags inconsistently across Android `BitmapRegionDecoder` and Java `ImageIO`.

## Decision

Decode pages in horizontal bands sized to the viewport and sampling factor rather than materializing whole tall pages. Gate every open decoder, buffered page file, and decoded tile through one shared app-wide `ResourceBudget`:

- Android limits: 2 open decoders, 48 MiB total input bytes (32 MiB per page), 64 MiB decoded pixels including in-flight work.
- Desktop limits: 3 open decoders, 96 MiB total input bytes (64 MiB per page), 128 MiB decoded pixels including in-flight work.

Prioritize visible pages over prefetch, drop prefetch work under pressure, spill large page bytes into private temporary files while open, and downsample or surface a clear recoverable error when a page exceeds the pixel budget. Cap band height on very narrow images so scaled edges stay aligned across bands.

Parse EXIF orientation values 1 through 8 from the first EXIF block before JPEG image data, store orientation in SQLite (`page.orientation`), lay out pages by their oriented dimensions, and apply the inverse region mapping and pixel transform explicitly in `AndroidPageImaging` and `DesktopPageImaging` rather than relying on platform decoder defaults. Release every decoder, stream, file handle, and budget reservation in `finally` paths on cancellation, error, and session close.

## Consequences

Tall strips render smoothly within explicit reservation bounds on both Android and desktop, and rotated or mirrored JPEGs match in layout and pixels across platforms. On Android, transforming a rotated or mirrored band temporarily holds both the decoded and oriented bitmaps, which is accounted for in the decoded pixel budget. App-wide budgets bound reader allocations directly; total process RSS and PSS still depend on runtime and graphics driver overhead.
