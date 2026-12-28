# ADR 0041: Keep macOS extension execution disabled

## Status

Proposed.

## Context

[ADR 0039](./0039-signed-desktop-extension-packages.md) verifies desktop extension packages before any code runs. A verified package can still execute arbitrary code. [ADR 0004](./0004-device-local-file-access-and-relink.md) keeps the desktop reader's in-place file access in the parent. A source must never acquire that access, carry state to the next source, or keep running after cancellation or parent death.

The [standalone probe](../../macHost/README.md) tested a nested XPC service on macOS 26.5.2 arm64. The parent and worker were ad-hoc signed with hardened runtime. The worker had App Sandbox, JIT permission and an exception for library validation. The packaged Java 21 runtime started, and the worker could not read the parent's synthetic library file.

Two properties failed.

- A fresh worker recovered a named pasteboard marker after forced exit and removal of the prior worker's Data contents. Releasing a known board cleared only that board. The transfer also worked through ApplicationServices with a headless JVM, no java.desktop module and no direct AppKit link. This measures native process access. It does not establish which native calls a particular JAR can make.
- The worker could fork and spawn. A separate queue watching parent exit terminated the blocked worker, but its child was still alive two seconds later. An external supervisor verified an exclusive process group and stopped the two recorded processes within that window. That experiment covered one direct child known before cancellation. It gave no guarantee for descendants created later or outside the observed group.

## Decision

Keep macOS extension execution disabled. Retain package inspection and verification. Never fall back to loading an extension in the reader or an ordinary helper. Keep file access, credentials and brokered networking in the parent as required by [ADR 0012](./0012-source-calls-through-a-request-broker.md).

Reconsider execution only after the intended distribution build demonstrates all of the following.

- A fresh source cannot recover another source's state, including through OS services outside the worker container.
- The operating system prevents child creation or a trusted supervisor outside the worker can account for and terminate every descendant. A separate observer confirms termination after cancellation, parent death and a blocked call.
- The actual signing configuration supports the required runtime restrictions. All remaining permission checks have affirmative evidence, including an Apple Events result for a reachable target.

## Consequences

A GitHub release with an ad-hoc signature and checksum can distribute the reader while source execution stays off. The probe provides no passing execution design under this signing model. Developer ID could change library validation and publisher verification. Those checks alone would leave pasteboard access and process lifetime unresolved.

Keep the probe independent of production packaging. Use its supervisor only to measure known test processes. A successful JVM start, a cleared directory or a closed XPC connection is insufficient evidence of confinement.
