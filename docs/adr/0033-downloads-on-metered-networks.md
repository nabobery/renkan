# ADR 0033: Downloads on metered networks

## Status

Proposed. Builds on [ADR 0031](./0031-device-settings.md), which stores the settings and decides from a network's kind whether a download may run. The adapters that report the network's kind on Android and the desktop are built. The queue that stops and resumes downloads as the network changes is not built yet.

## Context

A download can move many megabytes while nobody watches it. On a phone's mobile data, or a hotspot, that costs the person money or a data allowance, so Renkan must know which networks are metered before it downloads, and must take the safe side when it can't tell.

Android reports the default network's capabilities through `ConnectivityManager`. `NET_CAPABILITY_NOT_METERED` says a network is not metered, and Ethernet has it as well as most Wi-Fi. `NET_CAPABILITY_VALIDATED` says Android's own check reached the internet, and `NET_CAPABILITY_CAPTIVE_PORTAL` says a sign-in page stands in the way. Some networks block Android's check and never become validated, although they reach the internet.

A VPN is a network of its own on top of another. From API 28, Android sets a VPN's `NET_CAPABILITY_NOT_METERED` from the networks the VPN app says it runs over, and counts the VPN as metered when it names none. API 29 adds the VPN app's own declaration of whether it is metered.

On API 26 and 27 the default-network callback reports the system's default network, not a VPN on top of it. From API 28 the callback reports the network the app uses, VPN included.

Android installs a new callback a little after the call to register it returns, while a direct read of the active network sees the state at once. A network lost in between is never reported to the new callback, so a direct read can't say a network is usable.

The desktop has no signal for metered networks.

## Decision

### The rule

- **Unmetered networks only** is on by default ([ADR 0031](./0031-device-settings.md)).
- No network, or an unknown one, means wait, whatever the settings say.
- A title's rule can only be stricter than the device.
- Reading is never restricted: only downloads ask.
- When a download stops being allowed, the queue will stop the page that is running at once and spend no attempt on it, and go on when the download is allowed again.

### Android

The shared library asks for `ACCESS_NETWORK_STATE` in its manifest, which merges into the app's, since both `AndroidNetworkPolicy` and the scheduled refresh job ([ADR 0035](./0035-refreshing-the-library-on-a-schedule.md)) need it. `AndroidNetworkPolicy`'s constructor requires that permission, so lint checks it where the app makes the policy. `AndroidNetworkPolicy` reports the default network's kind as a `StateFlow`. It registers the default-network callback first and then reads whether there is a default network. The kind is none when there is no network, and unknown until Android first reports the default network through the callback, which it does as soon as the callback is installed. Only the callback can make the kind metered or unmetered, and any callback replaces what the read said. When the read fails, the callback is unregistered and the failure goes on to the caller. Closing it more than once unregisters once. A pure mapping turns the capabilities into a kind:

1. No default network, or one without `NET_CAPABILITY_INTERNET`: none.
2. A captive portal that is not validated: unknown, so the download waits until the person signs in.
3. A VPN before API 29: metered, by Renkan's own choice.
4. A network with `NET_CAPABILITY_NOT_METERED`: unmetered.
5. Any other network: metered.

A network that is not validated and is not a captive portal is classified like a validated one, so a network that blocks Android's check still downloads. A download that then fails follows the usual page tries and backoff ([ADR 0030](./0030-downloads-give-way-to-reading.md)).

A VPN that the callback reports before API 29, which happens on API 28, counts as metered. That is Renkan's cautious choice, not something Android forces: Renkan doesn't trust what a VPN app says about the networks under it until Android also takes the VPN's own declaration, from API 29. It counts as metered rather than unknown. With **Unmetered networks only** on it waits all the same, and a person who turned that setting off has accepted metered networks, so their downloads still run. From API 29 Renkan follows the `NET_CAPABILITY_NOT_METERED` that Android reports for the VPN.

On API 26 and 27 Renkan follows the system's default network, which the callback reports, and adds no separate way to watch a VPN. A VPN normally runs over that network. On API 28 the callback reports the VPN, and Renkan counts it as metered.

A change of capabilities names the default network and replaces the one before. The loss of a network counts only while it is the default, since the loss of an old default can arrive after the new one is reported.

### Desktop

`DesktopNetworkPolicy` always reports an unmetered network. The desktop offers only **Pause downloads**.

## Consequences

- From API 29 a VPN is as metered as Android says it is.
- On API 28 Renkan counts every VPN as metered, also one that Android reports as unmetered over Wi-Fi, so with the default setting downloads wait while it is on.
- On API 26 and 27 the system's default network decides. A VPN that routes over another network, such as mobile data while Wi-Fi is the default, is classified by the default network, so its downloads may use mobile data.
- Downloads wait for the first callback after start-up, even on a network that is already unmetered.
- A network that blocks Android's check is trusted to reach the internet. Failed pages on it cost attempts like any other failure.
- The source broker's requests use the default network. When the network becomes metered, some bytes can still move before the stop reaches the running page. How many will be measured on a phone.
- On the desktop, a person on a metered connection must pause downloads themselves.
