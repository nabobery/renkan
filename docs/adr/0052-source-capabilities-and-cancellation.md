# ADR 0052: Source capabilities and cancellation

## Status

Accepted.

## Context

An extension may start and list titles but lack filters. A site may need approval even when the extension reports only that the request failed. A deadline and leaving a screen both cancel coroutine work. Treating them alike can leave a screen waiting forever or start the same source again without being asked.

## Decision

`SourceStanding` describes the configuration Renkan knows before a call. `SourceProblem` explains why a particular action ended without an answer. Both give the screens a `SourceStatus` for choosing the response. A ready source has no blocking status. An unsupported operation leaves other operations available.

| Status | What the person can do |
| --- | --- |
| Unsupported | Use another operation if the gap affects only one. A Keiyoushi Runtime refusal names the Runtime and offers no retry or reinstall. |
| Unavailable | Check the source, its extension or its repository. If the startup check failed, restart Renkan. A missing host stays unavailable. |
| Denied | Review the specific permission. After setup, only sites the broker observed can be allowed. Sign in again when the server asks for it. |
| Timed out | Ask for the missing part again, keeping earlier results. |
| Cancelled | Leave quietly. If the screen is still open, the person can ask again. |
| Failed | Use the specific explanation, such as a server failure or changed filters. |

The gateway preserves a known cause when calls overlap. A generic failure can take the reason the broker observed, as in [ADR 0015](./0015-website-sources.md). Screens use local wording for the operation. They never interpolate an extension's diagnostic text. Extensions cannot claim that the device denied permission, that its key store failed or that the person cancelled.

The session waits for startup's result. Within a single request, only a start withdrawn by the session manager can be prepared again automatically. A deadline inside a source becomes `TimedOut` while the caller remains active. Cancellation of the caller propagates through the gateway. Leaving or replacing a request invalidates its result. Search resumes work paused for navigation under [ADR 0013](./0013-discovery-across-sources.md). A separately cancelled call stays stopped until the person asks again.

## Amendment on evidence for a refusal

Renkan accepts an extension's report of an unapproved site or a refused address only when the broker refused that kind of request during the call. A request to sign in needs an HTTP `401` and an account refusal needs a `403`, whether the source uses websites or a configured server. Renkan checks the opening answer and the whole of each later answer, including an image body. Its own checks, such as finding that a server key is missing, still give their own reasons.

Fetches carry no call ID, so an observation during overlapping calls to the same source counts for both. An earlier observation cannot support a later call. A claim without matching evidence becomes a generic failure, which the gateway can still explain using a site refusal or sign-in request it saw during the call. After setup, only the broker supplies the sites to offer for approval.

## Consequences

`SourceFailure.notStarted` records that startup failed under a still-current permission. For an `Unsupported` result during startup, `sourceProblem()` returns `HostUnsupported`. The same result during a call stays specific to that operation. A startup timeout can still be retried.

An unsupported start, an absent host or a denied host permission gives a download the existing `SourceUnavailable` wait. A Runtime refusal gives it `RuntimeUnsupported`. Neither spends an attempt or schedules a timed retry. A gap in one operation does not block other requests for the source. Only the existing download reasons reach storage.

Android continues to run extensions only in the isolated service under [ADR 0009](./0009-android-extensions-in-isolated-processes.md) and [ADR 0012](./0012-source-calls-through-a-request-broker.md). Desktop still has no source host. The local reading and confinement decisions in [ADR 0041](./0041-mac-host-boundary.md) and ADR 0050 stand.
