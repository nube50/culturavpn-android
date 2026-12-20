# Changelog

All notable user-facing changes in SimbaBox are documented here. Dates use the
local SimbaBox release calendar. Earlier history lives in git log; this file
starts at v1.8.0.

## v1.12.0 — 2026-08-13

### Added

- **Cellular backup uplink.** A new per-profile option keeps standby connections
  ready over mobile data, so if Wi-Fi or your home internet drops, the app fails
  over to cellular within seconds and returns to Wi-Fi cleanly once it is back.
  It is off by default: while on, it keeps the mobile-data session active (extra
  battery) and can use mobile data during an outage.

### Improved

- **Recovers on its own when a network silently drops large packets.** Some
  networks and links quietly discard full-size packets while letting small ones
  through, which can leave a connection frozen even though it looks up. The app
  now detects this and steps its packet size down until traffic flows again,
  then lifts the adjustment when the network changes. If it ever misbehaves on a
  particular network, it can be turned off per profile ("MTU black-hole
  recovery").

- **A brief outage at the exit no longer disturbs the local mesh.** When the
  problem is on the far side of the connection rather than nearby, the app no
  longer tears down and rebuilds its working mesh trying to "fix" it — it holds
  the mesh and re-establishes the route, so a healthy local network stays
  untouched.

- **🅱️ Plan B gives up on a silently-dead route faster.** The emergency failback
  now judges a route by whether traffic is actually coming back, not just whether
  the link looks up, so it drops a quietly-dead route and moves on sooner. The
  methods themselves stay deliberately undisclosed.

- **Clearer connection details.** The route graph and traffic chart now label
  peers by their mesh address and show mobile-data links as their own series, so
  it is easier to see what is carrying the connection.

## v1.11.1 — 2026-08-11

### Fixed

- **Switching profiles no longer freezes the app.** Stopping or switching a
  profile while the 🅱️ emergency failback was active could hang the whole app,
  leaving the VPN up but routing into a dead connection until the app was killed.
  The shutdown path was fixed and is now also time-boxed, so a stop can never
  wedge again — the VPN tears down cleanly and the next profile starts right away.

### Improved

- **In-app updates can resume and pause.** An interrupted update download now
  continues from where it stopped instead of starting over. The download dialog
  gained a Pause button (keeps the downloaded part) and a Cancel button with a
  confirmation (discards it). Old downloaded update files are cleaned up
  automatically.

- **Sharing the connection over Wi-Fi/hotspot starts faster.** Local peer
  discovery now begins seconds after the connection starts instead of waiting
  out a fixed delay, so a nearby device can join the mesh almost immediately.

## v1.11.0 — 2026-08-08

### Improved

- **🅱️ Plan B recovers reliably after the connection drops and comes back.** When
  the network is lost for a while and the app has to rebuild its mesh connection
  from scratch, the emergency failback no longer gets stuck believing it is still
  connected when it isn't — it now checks that traffic is actually flowing, drops a
  route that has gone quiet, and re-establishes within seconds. It also keeps a
  second emergency route warm so switching between them leaves no gap, and comes
  back faster after the network returns. The methods themselves stay deliberately
  undisclosed.

- **🅱️ Plan B stays connected while it moves between emergency routes.** The
  failback warms up the next route before the current one expires and hands the
  connection over without a gap, so traffic keeps flowing, and it gives up on a
  stalled route faster instead of waiting it out.

- **Updated core networking components.** The mesh and proxy cores were refreshed
  to current upstream, picking up stability and security fixes.

### Added

- **Share the connection with a device on the same Wi-Fi/hotspot.** You can now
  expose the built-in mesh node as a local peer so a laptop tethered to the phone
  can join directly — no root needed on the other device.

- **Advanced settings.** Rarely-changed options moved into a dedicated Advanced
  sub-screen so the main settings stay uncluttered.

## v1.10.2 — 2026-06-12

### Improved

- **🅱️ Plan B emergency-connectivity reliability.** Several fixes to the failback
  methods so they re-establish more reliably and bother you less when the network
  is flaky: the connection back-end no longer gets stuck on a stale entry, it
  recovers a dead route faster, and once the network upstream has clearly rate-
  limited you it stops re-asking you to confirm you're human on every network
  switch — it backs off quietly and retries on its own instead. The 🅱️ indicator
  also now shows correctly when only one failback method is configured. As always,
  the methods themselves stay deliberately undisclosed.

## v1.10.1 — 2026-06-12

### Improved

- **🅱️ Plan B recovers on its own when a fallback route goes stale.** If an
  emergency route stops carrying traffic — for example because the infrastructure
  behind it rotates — Plan B now notices the dead route right away, drops it, and
  picks up a fresh one instead of getting stuck on it. The connection
  re-establishes by itself, without you having to toggle anything. As always, the
  methods themselves stay deliberately undisclosed.

## v1.10.0 — 2026-06-11

### Added

- **Node redundancy with automatic failover.** Each proxy node (the main one
  and the RuNet one) and the configuration subscription can now hold a *list*
  of endpoints instead of a single address. If the active endpoint stops
  responding twice in a row, the app automatically moves to the next one on the
  list — seamlessly, without dropping the VPN — and quietly switches back to the
  primary once it is healthy again. One node or subscription mirror going down
  no longer takes you offline. (A "not found" answer from a subscription mirror
  counts as reachable, not a failure, so a healthy mirror is never skipped.)

### Improved

- **🅱️ Plan B is more resilient.** The emergency anti-blocking mode now
  coordinates its connection methods through a single controller: it recovers
  faster, avoids needless reconnects, and the 🅱️ badge shows which method is
  currently keeping you online. As always, the methods themselves are
  deliberately undisclosed and keep changing as blocking evolves.
- **Steadier configuration updates.** The app no longer reconnects on cosmetic
  subscription changes — only when something meaningful actually changes — so
  reconnecting no longer restarts the whole VPN for nothing.

### Fixed

- Several stability fixes in the emergency-connectivity path: faster recovery
  when every regular node is unreachable, no reconnect loops, and quicker
  switchover when a fallback method's link dies.

## v1.9.0 — 2026-06-02

### Added

- **🅱️ Plan B — emergency anti-blocking mode.** When every regular node
  (both primary and backup) is unreachable, the app automatically brings
  up additional connection methods to keep you online, and switches them
  back off once normal connectivity returns. A 🅱️ badge to the left of
  the connection indicator shows while it is active. The specific methods
  are deliberately not disclosed and keep changing as blocking evolves.
  See the in-app help chapter "🅱️ Plan B" for details.
- **NaiveProxy is now built in.** The separate external NaiveProxy plugin
  is no longer required.

### Fixed

- The start/stop button no longer hangs when switching configurations.
- The in-app updater now only offers strictly newer versions.

## v1.8.3 — 2026-04-28

### Added

- **Remote debugging over Yggdrasil.** A new "Удалённая отладка" screen
  lets the support operator connect to your device with `adb` through
  Yggdrasil — independent of Wi-Fi state, working on cellular, hotspot
  or no network. The recommended *always-on* path (root) tells `adbd`
  to listen on `0.0.0.0:5555`; the legacy *Connect-port* path is kept
  as a fallback for devices without root. The screen and its drawer
  entry are both gated behind a 5-tap easter egg on the app version
  on the About screen, and turning the toggle on shows a confirmation
  dialog explaining that support gains shell access.
- **Per-configuration logo on profile cards.** Subscription configs
  served by SimbaTask can carry a brand mark (PNG / JPG / WebP / GIF,
  up to 256 KB). The image is inlined as a base64 data URL inside
  `global.logoDataUrl`, so the card paints it next to the profile
  name without a second HTTP fetch. Cards from configs without a logo
  keep the slot hidden — there is no hardcoded image.
- **Battery optimisation prompt on first launch.** A one-shot dialog
  asks to whitelist SimbaBox so Doze doesn't kill the VPN service in
  the background.
- **Cache trim at startup.** Stale logs and old downloaded APKs that
  earlier accumulated indefinitely are pruned once on app launch.
- **Subscription pulls logging settings from the server.** New
  `global.logLevel` and `global.logBufSize` fields propagate to the
  app's preferences, so operators can dial up verbosity remotely
  without walking the user through Settings.

### Changed

- **Subscription fetch resilience.** A failed subscription poll at
  startup now surfaces the error in the UI and retries with
  exponential backoff instead of going silent until the next
  scheduled fetch.
- **App-update progress bar.** The indeterminate spinner during APK
  download is replaced with a real progress bar plus an MB / MB
  counter.
- **Always-on ADB replaces the in-app TLS pair flow.** The TLS pair
  handshake didn't survive the user-space gVisor stack reliably, so
  the in-app pair UI was dropped. The Remote Debug screen keeps an
  informational note suggesting a one-time pair on a Wi-Fi LAN if
  TLS is required — afterwards Yggdrasil-only `adb connect` works.

### Fixed

- **Logo no longer leaks across unrelated configs.** An earlier
  build of this release stamped the active subscription's logo onto
  every other profile in the same group, including unrelated
  Yggdrasil subscriptions and manually imported VLESS / VMess cards.
  Logos now live strictly on the Yggdrasil bean that owns the
  subscription; first launch of this build also wipes the legacy
  stamps so the next subscription poll repopulates each profile
  with its own value (or none).

### Developer

- New `RootShell` helper centralises one-shot `su -c` execution
  (used by Always-on ADB and the multicast tun fix), so future
  features that need root no longer have to re-implement the
  fallback chain across the various `su` binaries.

## v1.8.2 — 2026-04-24

### Added

- **«Важная информация»** — new section in the drawer for infrastructure
  news broadcast by the server. Items with `push: true` arrive as Android
  notifications; tapping one opens the article directly. Items marked
  `sticky: true` also surface as a banner above the configuration list
  on the main screen (outlined in the primary colour), tap to open,
  banner advances to the next sticky or hides after read.
- **Multiple news feeds per user.** The settings screen exposes
  `newsUrl` as a manual newline-separated list, and each subscription
  can add its own `global.configFeedUrl` that's bound to the active
  profile — switching profiles swaps the per-profile feed cleanly
  without touching shared feeds the user curated themselves. Read state
  survives profile switches via the local store's `(feedUrl, id)`
  compound key.
- **🏖 Заграничный режим** — new switch under *Always-bypass apps*
  designed for Russians abroad. When enabled, blacklisted apps
  (banking apps, Госуслуги, etc.) stay inside the VPN tunnel and are
  routed through the configuration's RU node instead of bypassing the
  VPN — so they see a Russian IP and don't block access. A 🏖 icon
  appears next to the "SimbaBox" title while the mode is on; tapping
  the title opens a short reminder on how to turn it off. Help section
  5 walks through the mechanics.
- **Optional SOCKS5 auth for proxy nodes.** Yggdrasil profiles gain
  `serverUsername` / `serverPassword` fields (and a RU counterpart)
  that the subscription delivers. When present, they're forwarded to
  the sing-box socks outbound — blank keeps the existing no-auth
  behaviour.

### Changed

- **Profile cards on the main screen keep a fixed two-line layout.**
  The traffic column stays on the top row, status/ping/error on the
  bottom row; earlier versions moved traffic into the status slot for
  profiles without a ping, so indicators jumped between rows when
  scrolling. Cards now have predictable height regardless of profile
  state.
- **Route-convergence spinner** animates on its own handler at
  ~12 fps instead of the TrafficLooper's 1 Hz cadence, and no longer
  double-prints the status row on the active profile during peer
  discovery.

### Fixed

- **News push notifications open the article.** The push already
  carried the feed and item id in extras, but MainActivity ignored
  them and dropped the user on the main screen; tapping now lands
  directly on the NewsDetailFragment.
- **Read-receipt endpoint** for arbitrary feed URLs. Previously only
  `/news.json` produced a clean `/read/<id>` sibling; any other
  `/<feed>.json` fell back to `/news/read/<id>` — pointing receipts
  at the default feed. Now every `/<feed>.json` derives
  `/<feed>/read/<id>`, matching the multi-feed server routing.
- **Toolbar title no longer truncates to `SimbaBo...`** when overseas
  mode is on. The 🏖 indicator used to occupy a full menu slot,
  squeezing the brand on narrow screens; it now lives inside the
  title view as a dedicated column so "SimbaBox" keeps its space.

### Developer

- `YggdrasilBean` serialisation bumps to v7 (adds `configFeedUrl`,
  `serverUsername`, `serverPassword`, `serverUsername2`,
  `serverPassword2`). Existing profiles deserialise unchanged; the
  new fields default to empty.

## v1.8.1 — 2026-04-22

### Added

- **Per-address support chat threads.** Each Yggdrasil profile has its own
  conversation with support, stored in its own `support_chat_<addr>.jsonl`
  in cacheDir. Switching profiles no longer mixes replies under the wrong
  identity. An in-place migration moves any pre-existing single-file
  history into the active address on first launch.
- **Infinite retry for outgoing support messages.** A process-wide queue
  drains unsent client messages every 10 s until the server acks. While a
  message is pending it shows a ⏳ icon; on delivery it flips to ✓. If the
  user switches profiles mid-flight the queue parks and resumes when they
  return to that address.
- **3-dot menu in the support chat** — *Clear chat* (wipes the local log
  and notifies the operator) and *Close request* (ends the ticket,
  disables support's log access, hides the input, and shows an
  *Open a new request* button so the user can re-open any time).
- **"Pick a Yggdrasil profile and start the VPN" placeholder** appears on
  the support screen when no Yggdrasil overlay is active, instead of
  hiding the menu entry.
- **Routing-convergence spinner next to the connection indicator.** While
  peers are UP but the overlay probe is still down (path discovery in
  progress), a small Braille-dot spinner advances next to the red square
  so users see the overlay is working on it instead of assuming it's
  dead.
- **WAN-change detection on stable interface names.** If the phone stays
  on the same Wi-Fi SSID but the upstream WAN swaps (and with it the
  IPv6 prefix or DNS servers), the app now notices and forces Yggdrasil
  peers to reconnect via fresh TCP sessions. Previously the stale
  sockets hung for ~1 minute until auto-recovery kicked in.
- **NEAR and PIVX donation addresses** on the Donate screen.
- **Subscription can update its own URL.** If the server returns a
  `subscriptionUrl` field, clients migrate to it on the next cycle —
  useful when the subscription host moves to a different Yggdrasil
  address.
- **English translations for in-app Help and Donate.** The app now ships
  `help_en.html` and `donate_en.html` and picks the right copy based on
  the device locale. Russian devices keep the original.

### Changed

- **`Close request` notifies the operator.** When the user ends a ticket
  a synthetic client message `[Пользователь закрыл запрос]` is queued
  through the retry loop so the operator's web UI can render the thread
  as *«закрыт»* without polling client state.
- **54 Russian strings moved out of the default-locale bundle.** The
  base `values/strings.xml` should be the English fallback for every
  locale without its own translation; 54 keys (support chat, Yggdrasil
  subscription, port forwarding, auto-update, always-bypass, etc.) were
  still in Russian there, so non-Russian users saw Russian for those
  elements regardless of their device language. The Russian copies now
  live in `values-ru/strings.xml`; English equivalents land in
  `values/strings.xml`. Two keys
  (`support_cleared_marker`, `support_closed_marker`) stay Russian in the
  default bundle with `translatable="false"` — they are wire constants
  matched verbatim by the operator web UI.
- **Help section 10 (Technical support) now matches actual behaviour.**
  The previous copy claimed the menu entry hides for non-Yggdrasil
  profiles and that switching configs breaks conversations; both were
  misleading. The new copy describes the placeholder screen, the
  per-address threads, the retry indicator and the 3-dot menu.

### Fixed

- **UnFocus Team copyright added to the in-app License.** The About →
  License screen previously showed only the upstream nekohasekai
  copyright (2021). It now credits both nekohasekai and UnFocus Team
  (2025–2026), and the fork chain — SagerNet →
  NekoBoxForAndroid (MatsuriDayo) → SimbaBox (UnFocus Team) — is
  described in the body.

### Developer

- Resource files backing the support chat UI
  (`bubble_client.xml`, `bubble_operator.xml`, `layout_support_request`
  panes, `menu/support_chat_menu.xml`, support colours for light and
  dark themes) are now committed to the repo. Builds from a clean
  checkout no longer require private untracked files.

## v1.8.0 — 2026-04-20

### Added

- **Technical support feature.** Opens from the burger menu when the profile
  has a configured support address (usually distributed via subscription).
  The first message is a ticket that attaches the last 1 MB of
  `simbabox.log` gzipped, so the operator gets immediate context. Subsequent
  exchanges work as a two-way chat (client bubbles right, operator left),
  polled every 15 seconds while the chat screen is open. History persists
  across app restarts. Works only with Yggdrasil profiles, since the
  conversation is keyed on the user's Yggdrasil address.
- **Embedded SSH server for remote diagnostics.** When the user has enabled
  support access (auto-enabled after a successful ticket submit) and the
  subscription supplies at least one authorized public key, an SSH server
  starts inside the app-process gVisor stack on port 2222 of the Yggdrasil
  address. Authentication is public-key only; commands are restricted to
  `log` (stream `simbabox.log`), `ping`, and `fingerprint`. No shell, no
  pty, no SFTP — access cannot escape the SimbaBox sandbox.
- **Yggdrasil port forwarding to localhost.** A new "Forwarded ports" field
  on each Yggdrasil profile lets users expose kernel services (e.g. sshd on
  Termux) over the Yggdrasil overlay without a public IP. Each
  listed port is bound inside the Yggdrasil gVisor stack and relayed to
  `127.0.0.1` on the device.
- **Copy button in the QR code dialog.** Lets users copy any shared link
  (Yggdrasil address, profile URL) to the clipboard in one tap.
- **Package name in connection logs.** `sing-box`'s router now logs the
  Android package name of each routed TCP connection, so per-app issues
  (e.g. "YouTube does not work") can be isolated by `grep` on
  `simbabox.log`.
- **Support address from subscription.** The Yggdrasil subscription format
  now carries `global.supportAddress`; clients pick it up automatically
  and the burger-menu entry appears without manual configuration.

### Changed

- **Rename log file.** `neko.log` → `simbabox.log`. The library migrates an
  existing file on first run, so history is preserved across the update.
- **Subscription refresh window.** Periodic re-check lowered from 3 hours
  to 30 minutes; the first-peer poll interval lowered from 2 s to 500 ms;
  post-failure retry lowered from 30 s to 5 s. Config changes pushed to a
  subscription now propagate to connected clients within half an hour.
- **libcore HTTP client timeouts.** Added explicit caps: overall request
  20 s, dial 10 s, TLS 10 s, response-header 10 s. Previously a hung
  overlay fetch could block the caller indefinitely.
- **In-app help (`help.html`).** Rewritten to cover the full 1.8.0 feature
  set: subscription handling, Peer Editor, STUN / Traceroute / Backup
  tools, settings (DNS, MTU, IPv6 mode, Clash API), groups and routes,
  support chat, and expanded troubleshooting. Blacklist description now
  notes the default RU app list shipped with profiles; subscription and
  Yggdrasil-configuration sections clarify that typical users don't need
  to set anything manually.

### Fixed

- **`FindConnectionOwner` returned a stub error.** sing-box's router was
  silently logging "not implemented via adapter" on every connection. The
  platform adapter now delegates to the existing Kotlin AIDL path used by
  `FindProcessInfo`, so the router actually learns package names.

### Developer

- Added `docs/timings.md` — a reference for every user-significant
  timeout/interval in the codebase, with old/new values and the commit
  that changed them. New code paths should extend this file in the same
  PR as the change.
- `libcore` gained `yggdrasil_portforward.go` (port forwarding) and
  `support_ssh.go` (SSH server). Both listen inside the Yggdrasil gVisor
  stack; no kernel networking is involved.
