# ADR 0053: Checking encrypted copies one chunk at a time

## Status

Proposed for desktop. Supersedes the encrypted size limit and envelope in [ADR 0028](0028-desktop-recovery-secrets.md). Its secret stores and recovery secrets stay the same.

## Context

The version 1 reader needs the entire ciphertext and plaintext to check one authentication tag. The desktop therefore admits only 64 MiB of encrypted library data within the 256 MiB heap reserved for a copy. [Staged snapshots](0026-staging-large-scheduled-copies.md) already know the encoded length and can write and recover a much larger plain copy one row at a time.

## Decision

Write version 2 for new encrypted copies, including **Back up now**. Keep the [portable stream](../backups/format-v1.md) inside it unchanged. Keep reading version 1 with its original 64 MiB ceiling and any smaller configured limit. Refuse other envelope versions before requesting a secret.

### Wire format

All integers are big-endian. The 49-byte header holds the following fields in order.

| Bytes | Value |
| ---: | --- |
| 8 | ASCII `RNKENC`, CR, LF |
| 1 | 2 |
| 32 | Fresh random salt from `SecureRandom` |
| 8 | Positive signed length of the complete portable stream in bytes |

Derive a 32-byte key with [HKDF-SHA-256](https://www.rfc-editor.org/rfc/rfc5869.html#section-2), using the 32 decoded recovery-secret bytes as input key material, the header salt and the UTF-8 string `Renkan copy v2` as info. The platform HMAC supplies extract and one expand block. The fresh salt gives each file its own key so that counters can start at zero for every copy under the same recovery secret.

Split the portable stream every 65,536 bytes, including across record boundaries. Encrypt each chunk separately with the platform [AES-256-GCM cipher](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/javax/crypto/Cipher.html). Store its ciphertext followed by its 16-byte tag. Authenticate the entire header as additional data on every chunk. The 12-byte nonce consists of three zero bytes, the eight-byte zero-based chunk index and one byte equal to 1 for the final chunk or 0 otherwise. A full last chunk is final too. There is no empty chunk or padding.

Check the length against the configured limit before reading chunks. It determines every chunk's size and final flag. Read exactly that much ciphertext and one tag per chunk, require authentication before passing its bytes to the decoder, and require EOF after the last tag. The header binds the length and salt to each chunk. The nonce binds its position and whether it ends the file. A short read, changed chunk, missing tag, wrong secret or trailing bytes cannot produce a successful read.

### Limits and recovery

64 KiB matches the staging buffer and bounds the data the provider must authenticate at once. The desktop permits up to 256 MiB of portable bytes and 1,000,000 rows, as for plain copies. At most 4,096 tags and one header add 65,585 bytes. Reserve room for both the temporary file and its published copy. Recovery still reserves the chosen file's actual size for staging. See [the measurements](../capacity/scheduled-copies.md).

An authenticated prefix proves nothing about completeness. Verify the entire copy and its inner trailer before offering it. Check the selected bytes again while staging privately. Recheck them inside the recovery transaction and roll back all rows and the receipt on any error, including failure of the last tag. Never retry as plaintext.

## Consequences

Existing secrets work without migration. An older app cannot open new encrypted copies, so keep an older intact copy separately if a downgrade is planned. The length is visible, as it already was from the file size. The snapshot in private storage stays unencrypted. Android and iOS scheduling remain disabled.
