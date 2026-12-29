# ADR 0041: Keep macOS extension execution disabled

## Status

Accepted. Desktop sources on macOS stay off for this milestone; the desktop release on macOS reads local files only.

## Context

[ADR 0039](./0039-signed-desktop-extension-packages.md) verifies desktop extension packages before any code runs. A verified package can still execute arbitrary code. [ADR 0004](./0004-device-local-file-access-and-relink.md) keeps the desktop reader's in-place file access in the parent. A source must never acquire that access, carry state to the next source, or keep running after cancellation or parent death.

The [standalone probe](../../macHost/README.md) tested a nested XPC service on macOS 26.5.2 arm64. The parent and worker were ad-hoc signed with hardened runtime. The worker had App Sandbox, JIT permission and an exception for library validation. The packaged Java 21 runtime started, and the worker could not read the parent's synthetic library file.

Two properties failed.

- A fresh worker recovered a named pasteboard marker after forced exit and removal of the prior worker's Data contents. Releasing a known board cleared only that board. The transfer also worked through ApplicationServices with a headless JVM, no java.desktop module and no direct AppKit link. This measures native process access. It does not establish which native calls a particular JAR can make.
- The worker could fork and spawn. A separate queue watching parent exit terminated the blocked worker, but its child was still alive two seconds later. An external supervisor verified an exclusive process group and stopped the two recorded processes within that window. That experiment covered one direct child known before cancellation. It gave no guarantee for descendants created later or outside the observed group.

## Decision

Keep macOS extension execution disabled. Retain package inspection and verification. Never fall back to loading an extension in the reader or an ordinary helper. Keep file access, credentials and brokered networking in the parent as required by [ADR 0012](./0012-source-calls-through-a-request-broker.md).

The tested design, a nested App Sandbox XPC worker, is rejected. App Sandbox offers no entitlement that denies process creation or named pasteboards, so changes to its entitlements or signing cannot meet the conditions below.

Reconsider execution only after the intended distribution build demonstrates all of the following.

- A fresh source cannot recover another source's state, including through OS services outside the worker container.
- The operating system prevents child creation or a trusted supervisor outside the worker can account for and terminate every descendant. A separate observer confirms termination after cancellation, parent death and a blocked call.
- The actual signing configuration supports the required runtime restrictions. All remaining permission checks have affirmative evidence, including an Apple Events result for a reachable target.
- The design is measured against the axes on which the XPC worker failed, and is not weaker on any of them: state left in OS services, descendants, and Apple Events. Termination is shown for the whole tree by the supervisor ending it, not by a watcher inside the worker observing exit.

Each condition needs a positive result on the build people download. A check that produced no failure is not evidence. These are still unresolved and carry over to any new design: Apple Events to a reachable target, system DNS outside the broker, picker grants, the signing identity actually used, and behaviour on a clean install. Supported macOS versions and CPU architectures are recorded with the results.

Directions worth measuring later, none of them approved:

- A Linux guest under Virtualization.framework. Stopping the guest ends every process in it, and nothing on the host is shared unless chosen. It costs a guest image and its runtime, memory, start-up time and maintenance. Whether an ad-hoc-signed build can use it has to be measured.
- A custom Seatbelt profile that denies process creation, the pasteboard service and networking. It is the cheapest to probe. The interface is deprecated and undocumented, so a macOS update can change it without notice.
- A separate user account with a supervisor outside it. Pasteboards are per session and files are per user, but it needs administrator installation and adds friction to installing.

A helper on another machine is out of scope, because the reader must work offline.

## Consequences

A GitHub release with an ad-hoc signature and checksum can distribute the reader while source execution stays off. The probe provides no passing execution design under this signing model. Developer ID could change library validation and publisher verification. Those checks alone would leave pasteboard access and process lifetime unresolved.

Keep the probe independent of production packaging. Use its supervisor only to measure known test processes. A successful JVM start, a cleared directory or a closed XPC connection is insufficient evidence of confinement.
