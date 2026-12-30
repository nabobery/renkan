# ADR 0054: Refusals need the broker's evidence

## Status

Accepted. Amends [ADR 0052](./0052-source-capabilities-and-cancellation.md) on how an extension's reported denials are trusted. The rest of ADR 0052 still holds.

## Context

Renkan took an extension's word for `OriginNotApproved`, `SignInNeeded`, `NotPermitted` and `AddressRefused`. An extension could send someone to approve a site or sign in, hide **Retry**, or leave a download waiting without making a request.

## Decision

The [request broker](./0012-source-calls-through-a-request-broker.md) records refusals for configured servers and [website sources](./0015-website-sources.md). For each denial an extension reports, `SourceRelay` checks what the broker saw during the call. It checks the opening answer and each later answer, including image bodies.

| Report | What the broker must have seen |
| --- | --- |
| `OriginNotApproved` | It refused a request to a website the person hadn't approved. |
| `AddressRefused` | It rejected an address the source may not use. |
| `SignInNeeded` | The server answered `401`. |
| `NotPermitted` | The server answered `403`. |

Fetches carry no call ID, so an observation during overlapping calls to the same source counts for both. An observation before a call began cannot support it.

Without matching evidence, the relay reports a generic failure. For a website source only, the gateway can still explain that failure using a site refusal or sign-in request the broker saw during the call.

## Consequences

If an extension repeats a denial it remembers from an earlier call without a new request during this call, Renkan shows a generic failure and offers **Retry**. Renkan's own checks, such as finding a missing server key, still give their own reasons.

`SourceRelayTest` covers opening, image bodies, overlapping calls and earlier refusals. `WebsiteGatewayTest` checks which sites Renkan offers for approval and which refusals it counts.
