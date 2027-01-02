# Encrypted Renkan copies

The desktop writes the [version 1 portable stream](format-v1.md) either directly or inside a version 2 encrypted envelope. A schedule and **Back up now** use the same choice. Both hold up to 256 MiB of library data and 1,000,000 rows. Older versions of Renkan that understand only envelope version 1 cannot open new encrypted files.

A recovery secret encodes 32 random bytes as unpadded URL-safe Base64. The desktop keeps it in the system's secret store ([ADR 0028](../adr/0028-desktop-recovery-secrets.md)). A new device needs only the file and the secret. Neither missing nor incorrect secrets produce a preview or a library write. Authentication failure alone cannot distinguish a wrong key from damage.

## Version 2

[ADR 0053](../adr/0053-streaming-encrypted-copies.md) specifies the header, key derivation and chunks. Each file has its own key. Renkan checks one 64 KiB chunk at a time and verifies the portable stream through its trailer and the exact end of the file. During recovery, only a complete, verified copy can commit.

## Version 1

The older envelope starts with the ASCII bytes `RNKENC`, CR, LF, a version byte of 1 and a 12-byte nonce. These 21 bytes are the additional authenticated data. The remaining bytes are the AES-256-GCM ciphertext followed by its 16-byte authentication tag. The decoded recovery secret is the key. The entire inner stream, including its header and SHA-256 trailer, is encrypted.

The reader still authenticates version 1 in memory before decoding it and limits the ciphertext plus tag to 64 MiB plus 16 bytes, or less if the caller has a smaller limit. Android and iOS don't schedule encrypted copies.
