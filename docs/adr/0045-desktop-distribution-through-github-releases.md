# ADR 0045: Desktop distribution through GitHub Releases

## Status

Proposed.

## Context

Renkan has no Apple Developer Program membership and no code-signing certificate for macOS or Windows. Without a Developer ID certificate, Apple cannot notarize the macOS app. Without an Authenticode certificate, Windows cannot name a publisher for the installer. People still need a way to get the desktop app and to check that they received the files the project built.

## Decision

- Ship the desktop app through GitHub Releases. A pushed `v*` tag runs `.github/workflows/desktop-release.yml`. It builds an arm64 and an x86_64 DMG on macOS runners and an x64 MSI on a Windows runner, and creates a draft release. A person reviews the draft and publishes it. Running the release job again for the tag replaces the draft's files, title and notes, and fails without changes once the release is published. A manual run builds the same files as workflow artifacts and creates no release.
- Take the package version from the tag. The workflow refuses a tag that DMG or MSI packaging would reject.
- Publish `SHA256SUMS` with every release. It lists the SHA-256 of each installer. A Linux job writes it from the exact files the build jobs uploaded and checks it with `sha256sum -c`. The release job checks it again before attaching it. People check their download against it with `shasum -a 256 -c` on macOS or `Get-FileHash` on Windows. The checksums show that a download matches what the workflow built. They do not prove who built it, because the same release page serves both.
- Ship the macOS app with an ad-hoc signature. Without a signing identity, Compose's packaging ad-hoc signs the app only on an Apple silicon host. On an Intel host it removes the signature and leaves the app unsigned, so `desktopApp/build.gradle.kts` repeats Compose's signing steps after the app image is built there, with the same `codesign` options and entitlements. The DMG is built from that app image. The workflow fails if the app in the build folder or in the DMG is not ad-hoc signed or fails `codesign --verify --deep --strict`. It records Gatekeeper's rejection from `spctl --assess` without failing on it.
- Ship the Windows MSI unsigned.
- Install the Windows app for the current user only, as VS Code's user installer and Chrome's install without an administrator do. `desktopApp/build.gradle.kts` sets Compose's `windows { perUserInstall = true }`, which passes jpackage `--win-per-user-install`. The MSI then sets no `ALLUSERS`, asks for no elevation, and installs into `%LOCALAPPDATA%\RenkanApp`, from `installationPath = "RenkanApp"`, with no folder choice (`dirChooser = false`). Windows Installer records the product as installed for that user, and only that user sees it in Installed apps. Its Installed apps entry is under `HKLM`, as Windows Installer keeps it for every MSI. The folder is one level deep because a per-user jpackage MSI only adds uninstall cleanup for the folders inside the app, and Windows Installer validation (ICE64) rejects any other folder it creates in the user profile, such as `Programs` in `%LOCALAPPDATA%\Programs\Renkan`. The library stays in `%LOCALAPPDATA%\Renkan`, apart from the app. Uninstalling deletes everything in the install folder, so the app must never install there. Before this, the MSI installed per machine into `%ProgramFiles%\Renkan`, so a person without administrator rights could not install it. No release shipped that way.
- Add one Start menu entry, Renkan in a Renkan group, through `menu` and `menuGroup`. Add no desktop shortcut.
- Name `Renkan` as the vendor, so the MSI's Manufacturer and the Installed apps publisher read Renkan instead of Compose's `Unknown`. The publisher that SmartScreen shows comes only from a signature, so it stays unknown.
- Keep every MSI per user. Windows Installer upgrades a product only within the same install context, so a per-user MSI does not upgrade a per-machine install of an earlier release or the other way round. Changing the context after a release ships would leave people with two Renkan installations, as changing the upgrade code would.
- Give every MSI the upgrade code `fb1caa8e-ab62-42f6-a692-9d3bc74ad691`, which `desktopApp/build.gradle.kts` sets as Compose's `windows { upgradeUuid }`. Without it, Compose leaves jpackage to choose one. Windows Installer upgrades an installed Renkan in place only when the new MSI has the same upgrade code and a higher version. The code was chosen before any MSI shipped and never changes. Windows Installer does not treat an MSI with another code as an upgrade of earlier releases, so installing it can leave two conflicting Renkan installations.
- Only the release job may write to the repository, through `GITHUB_TOKEN` with `contents: write`. The other jobs only read. No job receives a secret other than `GITHUB_TOKEN`.

## macOS runners

The x86_64 DMG builds on GitHub's `macos-15-intel` runner. GitHub has scheduled that image for deprecation from August 2027 and for retirement in November 2027. Before then, the follow-up is to ship one universal DMG or to stop shipping x86_64.

A macOS job that no hosted runner picks up is cancelled before it starts. The Apple rerun workflow reruns such jobs once for this workflow, as it does for the Apple workflow.

## Limits of ad-hoc signing

- macOS Gatekeeper rejects the app because it is not notarized. People open it once with System Settings → Privacy & Security → Open Anyway.
- An ad-hoc signature has no stable identity. The designated requirement of each build is its own code hash. After an update, macOS treats the app as a different one, so the Keychain asks again before Renkan can read secrets an earlier version stored, such as the recovery secrets of [ADR 0028](./0028-desktop-recovery-secrets.md). Privacy grants such as folder access can also be asked for again.
- Windows SmartScreen warns that the installer comes from an unknown publisher and asks the person to choose Run anyway.
- Nothing ties a download to the project beyond the GitHub account that published the release.

## Adding signing later

Developer ID signing, notarization and Authenticode signing may be added later only as a job the owner controls: a protected environment with required reviewers that runs only for release tags. Its credentials are environment secrets that only that job can read.

Jobs that build or test contributions, such as pull request and `main` workflows, never receive signing material, and never run in that environment. A signing job signs files that an earlier job built. It does not build or test contributed code.

## Consequences

- People can install Renkan on macOS and Windows without a paid program membership, at the cost of the warnings above.
- Each release needs a person to publish the draft. A tag alone publishes nothing.
- Updates on macOS ask again for Keychain access until the app has a stable signing identity.
- Anyone can install Renkan on Windows without an administrator, but each Windows user who wants it installs it for themselves, and a computer's administrator cannot install it once for everyone.
