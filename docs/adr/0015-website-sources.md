# ADR 0015: Website sources

## Status

Proposed.

## Context

[ADR 0012](./0012-source-calls-through-a-request-broker.md) lets a source reach one server: the one the person set. Most published extensions read websites instead. Such a source has its address built in, keeps its images on other hosts, and may find out only while it runs which host has an image. Some sites show more to a person who is signed in, and expect cookies for that.

The extension still runs without a network and is still not trusted. It may hide a refused request, report it as something else, or ask for an address only to learn whether it answers.

## Decision

### Approved sites

- Set up a website source without a server. Its approvals are exact origins: `https`, a host and a port. A subdomain is another origin, and there is no approval for a whole domain.
- Suggest the origins that the repository lists for the source, before any of its code runs. The person approves them while setting it up. Only the first, its own address, is chosen beforehand. Every further one is approved when the source first asks for it.
- Refuse a request to any other origin before a connection is made. Renkan's side remembers the origin, so the person is told even when the extension says nothing or something else. It shows the person at most eight per source. Nothing is retried until the person asks. Allowing a site counts as asking for the missing covers that were refused, also one that led there from an allowed site.
- Never offer an address without a public name: one given as an IP address, a local name, or one that uses plain `http`. After a name is looked up, refuse it when any of its addresses belongs to this device, its network or its carrier. The build for trying local fixtures also accepts this device. When the device uses a proxy, the proxy looks the name up, so Renkan cannot make this second check.
- Follow no redirect. The extension asks for the next address, which needs its own approval.
- Keep approvals with the source instance. Adding one leaves what is open as it is. Taking one back ends the source's permission, as turning it off does, so a chapter that was read under it must be opened again. One whose pages were never listed has nothing of it, and asks under the approvals there are. Signing out does the same to what is open. A site that is taken back stays away from a source that starts again, even when an approval of it was still on its way.
- Taking a site back does not delete the cookies that signing in took for it. They stay encrypted on the device, are sent nowhere and are not renewed. Allowing the site again uses them as they were, which the site may no longer accept. Signing out deletes them, and signing in again replaces all of the source's cookies.
- Name a website source with its language everywhere, since an extension may offer one website in several languages, each as a source of its own.

### Signing in

- Show the site's own page in a window of Renkan's process, only when the person asks for it. The page may run scripts. It gets no bridge to the app, no files, downloads, further windows, device permissions or third-party cookies, and no service worker, which would outlive it. The window always shows the current host, and shows pages only of approved origins.
- Show one such window at a time, for one source instance. Turning the device keeps it. Going back or losing the process counts as not signing in, stores nothing, and opens nothing again by itself.
- Take the cookies for each approved origin when the person says they are done. These are the ones a browser would send there, so a cookie that a site sets for its whole domain, or for its host on another port, is taken for each approved origin it covers. Delete everything web pages stored before and after each use, so two profiles of one site never meet. That covers all sites, also those in frames that were never approved, because only this window shows web pages. Use `androidx.webkit` for it: what Android itself offers leaves the caches and storage buckets that a page's script can fill. One deletion follows another, and a page opens only once the one it asked for is over. If cookies are left, or the device's web view is too old to delete everything, do not show the page and say why. A mark on the device says that a window may have left something. When its request or the whole process is lost, the next start of the app clears it, and so does the window if Android brings it back. Neither happens while a newer sign-in is open. The mark stays until a deletion succeeds. What Renkan took as the sign-in is kept apart and does not depend on it.
- Encrypt the cookies as ADR 0012 does for keys, bound to their source instance and outside backups. Only the request broker adds them, each to its own origin. What the extension says about cookies or authorization is dropped.
- Let an answer renew or remove a cookie that signing in created, and never add one. Otherwise an extension could finish a site's automated check without the person. A cookie taken for several origins is renewed and removed for all of them that are still approved, when the answer's cookie covers them and they had the same value. An answer that arrives after its site was removed, or after the source started again, changes none. The extension never sees `Set-Cookie`, nor a header that repeats a cookie long enough to be recognized. That includes cookies replaced while the request was on its way. If too many were replaced to remember, the answer is passed on without headers.
- Offer signing in when a site answers `401` and the call then fails without a reason of its own or lists nothing. Other refusals stay refusals. The source is shown as signed out once an answer ended its last cookie. No expiry is shown, because Android does not tell it. What was browsed as that sign-in ends at once, without waiting for the key store to forget the cookies. That is what the source listed, the title opened, its covers and what a search found there, also a cover address that carries a token of its own. The source is shown signed out from then on, and the extension that ran signed in is not asked again, since it may keep what it found. The source then lists its popular titles again as it asks now, and a title opened from a search goes back to the search. A link is stored only while the source still asks as the sign-in it was found with, which its write checks. Renkan says once that the sign-in ended, naming every source whose sign-in ended before the person read it, but not one signed in again since. A request admitted before can still reach the site, but nothing it answers is shown.
- Signing in ends the running source and keeps the source's permission, so the page that failed can be tried again and the open chapter can be read on. For that, this replaces the rule in ADR 0012 that another key ends an opening: the chapter asks again as the new account where its pages are, and nothing that the account before listed or sent is stored any more. What was listed before is cleared, because another account may see other titles. Signing out deletes the cookies and ends the permission. Saving a renewed cookie checks first that its session is still the current one. It happens after the answer, which does not wait for it, so a renewal can be lost when the app ends just then. One that cannot be stored is tried again with the source's next request. Until then, the source shows how it is signed in now and not what is stored, and a cookie its site ended can come back if the app ends first.

### What extensions are given

- Give extensions jsoup, which most of them are built for, and the version of kotlinx.coroutines they are built with. An older one lacks functions their compiled code calls.
- Leave out QuickJs. Its published Android library, 0.9.2, is aligned for 4 KB memory pages only, which devices with 16 KB pages do not support. An extension that needs it is told apart as unsupported.
- Let a package read its own files below `assets/`, bounded in number and size while they are read. Never offer it code, such as an `.apk`, `.dex` or `.so` file. Some packages carry a second network stack that way, which could not work without a network.
- Keep no data that a source attaches to a chapter for itself. A chapter that needs it is refused.

## Consequences

A person can browse and read a website whose extension needs only requests, and sees each host it uses. Setting one up can take several approvals. A site that picks another image host for each chapter asks often, because no approval covers a domain.

An approved site learns what the extension sends it, such as search text and what is read. The answers it sends can tell the extension who is signed in. What the sign-in page loads inside its frame does not pass the broker, and can come from hosts that were not approved. An approved site can also pass a form on to another host with a `307` or `308` answer. Android tells Renkan only after that request, so the other host receives the form, which the approved site already had. Renkan then hides that page at once and goes back. The window says so beside the site's address, before anything is entered.

Extensions that show pages in a web view of their own, change the app's web views, or solve a site's automated check do not work. Renkan does not do that for them, and says that the source needs something it does not support. Signing in on a host of its own works only where that host is approved. Renkan offers a site for approval only when the source itself asks for it, not when the sign-in page leads there. Approving it would also let the extension use that host with the cookies taken for it. An approval for signing in alone does not exist yet, so such sites stay signed out, and the window says why.

Signing in needs a web view that can delete everything its pages stored. Where it cannot, the window stays closed and asks the person to update it, and sources still work without signing in. Android tells when a deletion ended but not whether all of it succeeded, so Renkan can check only that no cookie is left.

Cookies an extension sets itself, such as one that confirms an age, are dropped, so the site may refuse some titles.

Extensions that use the Keiyoushi Runtime are still refused, both when the person sets one up and whenever a source starts, because an update can begin to need it. Either way Renkan names the Runtime as what it cannot run for reading. Some of these extensions may depend on it to sign in.

A title is refused when its source lists two chapters under one address, as [ADR 0011](./0011-source-instances-and-remote-editions.md) decides. Some sites do that when two groups released the same chapter. Settings keep their defaults. Website sources exist only on Android.
