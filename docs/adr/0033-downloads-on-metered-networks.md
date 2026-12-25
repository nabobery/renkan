# ADR 0033: Downloads on metered networks

## Status

Proposed. Builds on [ADR 0031](./0031-device-settings.md), which stores the settings and decides from a network's kind whether a download may run. The adapters that report the network's kind on Android and the desktop are built. The queue that stops and resumes downloads as the network changes is not built yet.

## Context

A download can move many megabytes while nobody watches it. On a phone's mobile data, or a hotspot, that costs the person money or a data allowance, so Renkan must know which networks are metered before it downloads, and must take the safe side when it can't tell.

Android reports the default network's capabilities through `ConnectivityManager`. `NET_CAPABILITY_NOT_METERED` says a network is not metered, and Ethernet has it as well as most Wi-Fi. `NET_CAPABILITY_VALIDATED` says Android's own check reached the internet, and `NET_CAPABILITY_CAPTIVE_PORTAL` says a sign-in page stands in the way. Some networks block Android's check and never become validated, although they reach the internet.

A VPN is a network of its own on top of another. From API 29, Android counts a VPN as metered unless the VPN says it is not, and takes the metered state from the networks under it when the VPN names them. Before API 29 a VPN's capabilities don't tell whether the network under it is metered.

The desktop has no signal for metered networks.

## Decision

### The rule

- **Unmetered networks only** is on by default ([ADR 0031](./0031-device-settings.md)).
- No network, or an unknown one, means wait, whatever the settings say.
- A title's rule can only be stricter than the device.
- Reading is never restricted: only downloads ask.
- When a download stops being allowed, the queue will stop the page that is running at once and spend no attempt on it, and go on when the download is allowed again.

### Android

The app asks for `ACCESS_NETWORK_STATE` in its own manifest, as it does every permission. `AndroidNetworkPolicy`'s constructor requires that permission, so lint checks it where the app makes the policy. `AndroidNetworkPolicy` reports the default network's kind as a `StateFlow`. It reads the default network once when it is made, then follows the default-network callback until it is closed. A pure mapping turns the capabilities into a kind:

1. No default network, or one without `NET_CAPABILITY_INTERNET`: none.
2. A captive portal that is not validated: unknown, so the download waits until the person signs in.
3. A VPN before API 29: metered.
4. A network with `NET_CAPABILITY_NOT_METERED`: unmetered.
5. Any other network: metered.

A network that is not validated and is not a captive portal is classified like a validated one, so a network that blocks Android's check still downloads. A download that then fails follows the usual page tries and backoff ([ADR 0030](./0030-downloads-give-way-to-reading.md)).

A VPN before API 29 counts as metered rather than unknown. With **Unmetered networks only** on it waits all the same, and a person who turned that setting off has accepted metered networks, so their downloads still run. From API 29 a VPN follows its own `NET_CAPABILITY_NOT_METERED`.

A change of capabilities names the default network and replaces the one before. The loss of a network counts only while it is the default, since the loss of an old default can arrive after the new one is reported.

### Desktop

`DesktopNetworkPolicy` always reports an unmetered network. The desktop offers only **Pause downloads**.

## Consequences

- A VPN app on API 29 or later that says it is unmetered while it runs over mobile data is believed, and downloads run over it.
- Before API 29 every VPN counts as metered, also one over Wi-Fi, so with the default setting downloads wait while it is on.
- A network that blocks Android's check is trusted to reach the internet. Failed pages on it cost attempts like any other failure.
- The source broker's requests use the default network. When the network becomes metered, some bytes can still move before the stop reaches the running page. How many will be measured on a phone.
- On the desktop, a person on a metered connection must pause downloads themselves.
