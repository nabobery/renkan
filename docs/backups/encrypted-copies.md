# Encrypted Renkan copies

The desktop and Android stream adapter supports the [version 1 copy](format-v1.md) with or without encryption. The desktop app offers encrypted scheduled copies when the system has a secret store, and keeps the recovery secret there ([ADR 0028](../adr/0028-desktop-recovery-secrets.md)). It writes no plain key file. Reading an encrypted copy holds it in memory until its tag is checked, so the desktop limits one to 64 MiB of copy data before encryption. Android doesn't schedule encrypted copies yet, and still needs measured memory limits for both writing and recovery.

An encrypted copy starts with the ASCII bytes `RNKENC`, CR, LF, a one-byte envelope version of 1 and a fresh 12-byte random nonce. These 21 bytes are the additional authenticated data. The rest of the file is the AES-256-GCM ciphertext followed by its 16-byte authentication tag. The entire inner stream, including its header and SHA-256 trailer, is encrypted. The adapter uses the platform [Cipher API](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/javax/crypto/Cipher.html).

The recovery secret encodes 32 random bytes as unpadded URL-safe Base64. It is the key. A person needs the exported secret on a new device. A missing secret or a failed authentication must never produce a preview or a write to the library. Authentication failure alone cannot tell a wrong key from damage.

The reader limits the ciphertext to the inner byte limit plus the tag. It authenticates the entire encrypted stream before returning any records. Measurements must include the encrypted buffer, provider working memory and plaintext alongside the decoded snapshot. No default heap allowance is implied.
