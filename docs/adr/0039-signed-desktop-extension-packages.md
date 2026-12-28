# ADR 0039: Signed desktop extension packages

## Status

Proposed.

## Context

[ADR 0009](./0009-android-extensions-in-isolated-processes.md) requires an APK signature over the whole Android package. A repository can also list a desktop JAR in resource field 501. JAR signatures can cover only some entries. A signed class alone proves nothing about other classes, resources or the manifest's main attributes. Published JARs put the manifest last and describe the extension in a separate XML resource.

## Decision

- Select one format per host. Android takes only the APK and keeps its scheme 2 check. Desktop takes only the JAR. Other hosts have no offer. There is no conversion or fallback. The URL locates a download under the repository's origin and redirect rules. It grants no permission to run anything.
- Bind the approval to the format, repository, package, signer, version and file digest. Open a device's library with its one format. The existing device-local activation records need no schema change. Before extending an approval on desktop, verify its retained JAR against that record. An APK approval cannot authorize a JAR.
- Keep read-only JARs by SHA-256 in a private desktop directory. Keep the previous working version locally. An old release may no longer be available to download.
- Limit the input to 4 MiB and all expanded entries together to 32 MiB. Before parsing signatures, check at most 10,000 directory records, names of at most 1,024 bytes, declared lengths, local headers, order and layout. Check actual expansion as a stream, including signature files. Limit each signature file and the XML to 1 MiB.
- Reject duplicate or conflicting paths, alternate versioned entries, nested JARs, native libraries and manifest dependencies. Accept only the version header in the JAR manifest's main section. Require the signature file's whole-manifest digest and one digest section per payload in each file.
- Use a verifying `JarFile` so a late manifest works. Read every payload to EOF and then require the same single signer, identified by the SHA-256 of the repository's stated signing certificate. Only `META-INF/MANIFEST.MF`, `META-INF/CERT.SF` and `META-INF/CERT.RSA` are signature machinery. Licenses, notices and other resources under `META-INF/` undergo the same checks as classes.
- Parse the verified UTF-8 bytes of `AndroidManifest.xml`. Require the extension feature, label, library, package, version code and name, content warning and entry classes. Never infer these from a filename or JAR manifest attribute. Match identity, version and library against the listing. Require a signed class for every declared entry point. Map warnings 0, 1 and 2 to catalog codes 1, 2 and 3. A conflicting legacy adult flag invalidates the package. A stronger warning than listed requires a decision as in ADR 0009.
- Before each start, recheck the approved digest and signer on a bounded private copy and form one immutable, ordered snapshot of verified class and resource bytes from it. A replacement can cause refusal or leave that snapshot intact. The guest gets no package path, directory or ambient class path. Inspection runs no package code.
- Report `assets/cronet-runtime.apk` as embedded Android code and keep it as an inert signed resource. Never open it as code. Source IDs remain for a confined trial to check against the listing under [ADR 0010](./0010-extension-runtime-and-source-listing.md).

## Consequences

Verification establishes who signed the payload under the repository's stated key. How a person establishes trust in the publisher remains open. Desktop support for packages that need embedded dex assets also remains open. The Keiyoushi Runtime publishes no JAR, so desktop cannot select it. Inspection supplies no execution environment or network access.
