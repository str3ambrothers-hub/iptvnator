# StreamBros project notes

Living notes for the StreamBros apps (Fire TV / Android TV app and Windows app), built from this fork of
IPTVnator. Read this first in a new session. Update it at the end of every work session.

Last updated: 2026-12-07 · latest branch: `feat/native-live-tv` (on top of `feat/phone-cast`; phone-cast is NOT authorized to merge yet) (stacked on `fix/tv-check-page` ← `fix/tv-browser-nav-player` ← `fix/tv-remove-debug-text` ← `fix/tv-status-dot`; none of these four are in master yet)

## What this is
- **StreamBros** is a sideloaded Android/Fire TV app (`tv-shell/android`) and a Windows app (`tv-shell/desktop`),
  for private paying clients. Xtream Codes only. The main and backup servers are fixed inside the app
  (never write real server addresses, logins or provider names in this repo: it is public and
  `AGENTS.md` requires synthetic data).
- The owner is new to GitHub, uses Windows, tests on an Android Studio TV emulator and on real Fire Sticks
  (a tester helps). The owner never pastes the account password into chat.

## Standing rules (owner's)
1. **Stacked branches**: each change goes on a new branch on top of the latest one (now: branch from `master`).
2. **Kill switches** for user-visible changes (a `localStorage` key set to `off`; list below).
3. **No merge until the owner says "merge"** (the owner said it on 2026-12-05; ask again for later work).
4. **Fixed pre-release links** (below): builds overwrite the same link.
5. **Keep the VLC fallback.** No libVLC / FFmpeg inside the app (client licensing).
6. **Plain explanations** that say what is unverified. Never claim something works on a device it was not tried on.
7. Do not run two publishing builds at the same time.
8. Every user-visible change gets a note in `.changes/` (see `.changes/README.md`).

## Download links (always the newest build)
- Windows installer: https://github.com/str3ambrothers-hub/iptvnator/releases/download/streambros-windows-latest/streambros-windows-setup.exe
- Windows zip: https://github.com/str3ambrothers-hub/iptvnator/releases/download/streambros-windows-latest/streambros-windows.zip
- Fire TV APK: https://github.com/str3ambrothers-hub/iptvnator/releases/download/tv-shell-latest/streambros-tv.apk
  (an old `iptvnator-tv.apk` is still attached to that release: remove it when convenient; nothing uses it)

## How to build
- Fire TV: `gh workflow run build-tv-shell-apk.yml --ref <branch> -f create_release=true -f prerelease=true`
  (leave the two `-f` flags off to run the tests only, without touching the release).
  Runs the Java tests and the Playwright checks `tv-remote.mjs`, `tv-longlist.mjs`, `tv-desktop-player.mjs`.
- Windows: `gh workflow run build-streambros-windows.yml --ref <branch> -f publish=true`.
  Real-Edge test, bundled VLC download + checksum, smoke tests of the packaged app and the network switch.
- Builds take about 20-30 minutes. Batch changes into one build when possible.
- Local tests (set up 2026-12-04): package installs work. `pnpm install --frozen-lockfile` still fails on one dependency,
  `iptv-playlist-parser` (a GitHub tarball that this cloud box's proxy refuses: GitHub access is per repository). What worked:
  clone it (`git clone --depth 1 --branch v0.15.2-iptvnator.2 https://github.com/4gray/iptv-playlist-parser`, after asking for
  read access with the add-repository tool), make a scratch worktree of the branch, point that one dependency at the clone with
  `file:` in the scratch `package.json` only, and `pnpm install --no-frozen-lockfile` there (the electron rebuild step fails; it
  does not matter for the web and library tests). Never commit that change.
- Run library tests with `TZ=UTC npx jest --config libs/<path>/jest.config.ts <name>` (CI runs in UTC; one `ui-epg` test is
  time-zone dependent). `apps/web` jest needs Node 24.9+ (the cloud box has Node 22), so web specs are not runnable there yet;
  type-check the web app with `npx tsc -p apps/web/tsconfig.app.json --noEmit` (about 20 seconds).
- Status on `feat/windows-lan-tv`: `portal-xtream-feature` (894 tests) and `ui-epg` (427) pass; `tsc` on the web app is clean.

## Branches
All branches were merged into `master` on 2026-12-05, one at a time in chain order (`fix/windows-players` ... `feat/guide-name-wrap`,
then `fix/tv-guide-starts-at-portal-open`, already included). `master` now equals `feat/guide-name-wrap`. New work: branch from `master`.
Note: `ci.yml` on `master` was already failing before this work (older runs fail too); the TV and Windows build workflows are the real checks.

## What master contains (recent work)
- **Guide**: kept guide scans survive leaving and re-entering (kept-first pre-pass, 3-worker scan);
  8-hour keep time with a 22-hour data horizon; 12-hour rolling window that starts at the current hour;
  "Only with EPG" starts **off**; rows without programmes say "No channel information" while loading;
  sports-style categories with mostly no guide show every channel; the toggle is reachable by remote.
- **Fire TV stats box**: shows an "app build" line (`build.txt`), "guide on this device", "guide file".
- **Windows VLC**: bundled VLC 3.0.21; movies/series default to VLC, live to the built-in player;
  stale saved VLC path is forgotten; Settings > Playback has switches (full screen, subtitles, audio language,
  stay on top, close when done...). Defaults: full screen, subtitles off, **English audio**, in front,
  **close when the video ends**. The rest of the season is **queued** behind the picked episode
  (current season only).
- **TV on my network** (experiment): Settings > Playback switch (off by default, applies at next start).
  A TV or phone on the home network can open the app in its browser at the address Settings shows.
  Network clients get the plain TV-browser mode: no Windows-app flag, no VLC, and the app's own controls
  (VLC, quit, the switch) answer this PC only. The app draws its own pointer arrow on LG/Samsung browsers.

- **Connection fix** (`fix/tv-resume-connection`): the account check gives up after 15 s and restarts when the app returns to the front
  (cured the grey dot / nothing selectable after idle on the Stick).
- **Sports refresh** (`feat/sports-refresh`): a category the guide judges to have no guide (half or more of the answered rows have none/failed)
  re-reads just that category's channels when opened if older than 10 min and every 10 min while open; skips if unchanged; never touches
  the playing stream. Single click on a channel name in the Windows guide now shows the corner picture (second click: full screen).
  Failed guide rows say "No channel information".
- **Name wrap** (`feat/guide-name-wrap`): long channel names wrap to up to 3 lines in the guide (rows keep fixed height).
- **TV browser** (`fix/tv-browser-nav-player`): movies/episodes use the web player (the "built-in player" hand-off is only for Fire TV/Windows window); arrow/OK keys switch to remote mode (focus ring, drawn pointer hidden until a real pointer move). Unverified on LG/Samsung: whether the TV browser sends arrow keys to the page at all.
- **TV check page** (`fix/tv-check-page`): `http://<PC>:43329/tv-check` on the TV shows the browser name, which remote keys reach the page, and what video formats it can play. Samsung (2025 test): movie was an .mkv and the browser said the container is likely unsupported; arrow/OK buttons still did not work on the new build (reason unknown until the check page is read).
- **Status dot** (`fix/tv-status-dot`): the header source dot stayed grey on a fresh start because only the Sources page ever checked the account; the switcher now checks the active account on start and on return to front.

## Phone app with casting (planned, started 2026-12-06)
Owner's decision: a separate **Android-phone-only APK** (no iPhone) that can cast a stream to a TV, so the TV fetches and decodes it itself.
- Why: a Samsung TV's browser cannot play MKV and does not pass the remote's arrows to the page (checked with the `/tv-check` page);
  casting hands the stream to the TV's own player. Mirroring (phone decodes and re-encodes) is NOT what we want.
- Assumed (owner did not choose): target TVs are Samsung and LG first, so **DLNA/UPnP** first; Google Cast (Chromecast, Google TV) second.
  Samsung and LG TVs do not accept Google Cast. Fire TV sticks cannot be cast to by this app.
- Design: second APK from the same Gradle project (a `phone` flavor, own application id), reusing the web app and embedded backend.
  Phone mode must not turn on the TV look (`html.tv-shell`); a small `phone.js` adds a Cast button that finds the playing stream's address
  (as `tv.js` already does) and sends it to the chosen TV.
- Done (2026-12-06, branch `feat/phone-cast`): `UpnpCast.java` + tests; phone build switch `./gradlew -Pphone=true :app:assembleRelease`
  (application id `org.tvshell.iptvnator.phone`, label "StreamBros Cast", `BuildConfig.PHONE`); in phone mode `ShellSite` injects `phone.js`
  with a device-width viewport instead of `tv.js`; `CastService` + `/api/cast/{devices,play,pause,stop}` in `TvShellServer` (multicast lock);
  `phone.js` (Cast button, TV picker, pause/stop; kill switch `phone-cast`); Playwright test `tv-shell/tests/phone-cast.mjs`; workflow builds it
  and publishes the fixed link `.../releases/download/phone-cast-latest/streambros-cast.apk` (together with the TV APK publish).
- CORRECTION 2026-12-06 15:30: the owner wants the phone app to BE the Fire TV app plus Cast (categories, built-in player, sign-in, everything). So phone mode loads `tv.js` AND `phone.js` (device-width layout, not the pinned 1280); the built-in player has its own Cast button (phone build only, `NativePlayerActivity`), `phone.js` adds one for the web player. `UpnpCast.play` retries with plainer descriptions when a TV refuses, and errors name the kind of link sent (never the address). A phone-app change must never drop something the TV app has: check `STREAMBROS.md` and `tv.js` first.
- Cast 2026-12-06: the owner's Samsung answered "Resource not found" (UPnP 716) for every format when sent the provider's address directly. `CastService.playOn` now retries through `CastRelay` (a small server on the phone's Wi-Fi address that passes the stream on; playlists get absolute segment addresses); the error then reads "Direct: ... | Via phone: ...". Unknown until tried: whether the relay fixes it; if both fail the TV itself is refusing (check its "device connection manager"/access list).
- Cast keep-alive 2026-12-06: when the phone carries the stream (relay), `CastKeepAliveService` runs as a foreground service (notification with Stop, CPU + Wi-Fi lock, 8 h safety limit) so the cast survives screen-off. Casting straight to the TV needs no phone at all. Unknown until tried: battery-saver modes on some phone brands may still kill it (owner may need to set the app to "unrestricted" battery).
- Relay live reconnect 2026-12-06: owner saw the cast live stream jump back ~4 s every few minutes (clock in the video went 5:30 -> 5:34), only via the phone relay (notification on), never in the Fire TV app. Cause (probable, unconfirmed): the provider ends the connection, the relay closed the TV side too, the TV reopened and the provider restarted a few seconds behind. Fix: `CastRelay.LiveStream` reconnects to the provider itself (up to 4 tries in a row) and keeps the TV connection open (only for streams without a length and without Range; HLS playlists and movies unchanged). The casting notification shows the latest event ("Provider dropped the connection after N s; reconnected"). Tested locally with a fake provider that cuts every 2 s; not yet tried on the real TV.
- Phone rail fix 2026-12-06: owner found Advanced search missing and the icon names missing in the phone app. Cause: the app's rail names only show from 781 px wide (so never in phone portrait), and in portrait the app pins Settings over the right end of the scrolling bar, which covered Advanced search (it was in the DOM, just hidden). Fix is all in `phone.js` (kill switch `phone-layout`; also honours `rail-labels`): names under the icons in the bottom bar (bar scrolls sideways), Settings un-pinned, landscape side menu tighter (it scrolls). Rule learned: when the phone layout changes the rail, check that EVERY TV-app rail item (Dashboard, Sources, Global favorites, Recently viewed, Movies, Live TV, Series, Recently added, Advanced search, Settings) is visible and reachable. Checked in a phone-size browser on the built APK, not on a real phone.
- Phone menu swipe 2026-12-07: owner said the bar only scrolled when touching the very bottom (portrait) / very side (landscape). Reproduced with real touch events in a phone-size browser: a swipe starting on the icons did nothing, on the bar's padding it worked. Causes: Angular Material touch tooltips popped up over the bar and caught the next swipe, and the rail links are draggable (`draggable=true`). Fix in `phone.js` (kill switch `phone-layout`): tooltips hidden on the phone, `-webkit-user-drag:none` on rail links/buttons. After the fix swipes at every height of the bar (portrait) and every x of the side menu (landscape) scroll it. Lesson: test scrolling with touch swipes starting on the items themselves, not by setting scrollLeft.
- Phone menu own scroll 2026-12-07: the tooltip/drag fix was NOT enough on the real phone (owner: scroll area still tiny; landscape not working at all). So `phone.js` now scrolls the rail itself: `touch-action:none` on the rail and its items, and touchstart/move/end handlers that set scrollLeft (wide bar = portrait) or scrollTop (tall bar = landscape), small fling, and a click guard so a drag does not open the item under the finger. Bug found while testing: the first version picked the axis by overflow and scrolled sideways in landscape; the axis now follows the bar's shape (width > height = sideways). Verified with real touch events in a phone-size browser at many positions in both orientations plus a tap; not on a real phone. Same kill switch `phone-layout`. If this still fails on the phone, next step is logging touch events on the rail.
- Phone layout 2026-12-06: checked the published phone app's web part in a phone-sized test browser (extracted `www` from the APK, mock provider; Playwright with touch). Portrait: fine. Touch scrolling works in the guide, movie/series grids and settings in the test browser (a swipe tool that looked broken was the tool, not the app). Landscape: the guide was left with ~1.5 rows (rail + info strip + toolbar + hint bar). `phone.js` now adds a style (kill switch `phone-layout`): hides the keyboard-hint bar, compacts toolbar/info strip and shrinks the corner preview in landscape, hides the TV focus ring. NOT verified: real WebView touch scrolling (the owner reported it not working), the native preview overlay in landscape. If scroll still fails on the phone, ask for exact screen + rotation.
- Phone layout round 2 2026-12-06 (owner asked): portrait section bar (Live TV/Movies/...) moved to the BOTTOM (CSS in `phone.js`, phone-sized portrait only); Live TV corner preview box is hidden and takes no space until a channel is selected into it, then it shows above the toolbar with a "Close" pill beside it (`__tvShell.previewStop`, new in `tv.js`; the web page cannot put a button over the native picture). Checked in a phone-sized test browser with a stubbed native bridge (box hidden/showing, close button, bottom bar, drawer still opens). NOT checked on a real phone: bottom bar vs the system gesture bar, the real native picture's position, landscape with the preview showing.
- Preview close 2026-12-06: phone build also draws a native round ✕ button on the corner picture itself (`PreviewPlayer`, closes via `MainActivity.closePreviewFromButton` → page `__tvShell.previewStop`), in addition to the web "Close" pill. Also removed the native "Preview PLAYING video…" status toast (log only).
- (earlier note, still true) Phone mode sets `html.tv-shell` (and `streambros-phone`) from `phone.js`: that class switches on the StreamBros sign-in (username/password, built-in servers, Xtream only), server backup and the other app-side changes; the TV look/remote code in `tv.js` is not loaded. Corner preview stays off (needs `__tvShell`).
- Not done: Google Cast (needs Play services + CORS proxy for HLS), position/seek controls, auto-reconnect; nothing tested on a real TV yet.
- Unknown until tried on the owner's TVs: whether a given Samsung/LG accepts the address and format (live `.ts` and MP4 are the best bets;
  `.mkv` and `.m3u8` depend on the model). The provider must allow a second device on the same login while casting.

## Native Live TV (Fire TV app only; `feat/native-live-tv`, stacked on `feat/phone-cast`, started 2026-12-07)
Owner's request: compete with TiviMate, whose Live TV feels smoother than our web Live TV on a Stick. Reason (reasoned, not measured): a web page redraws every row on every key press; a native list recycles a few rows. Owner chose: first version = categories + channel list with now/next + preview + favorites later; the time-grid guide stays web ("Full guide (web)" row); Fire TV app only; a Settings switch (off by default) so the web Live TV stays as the fallback.
- Flow: `tv.js` captures a click on the rail's Live TV link (`/xtreams/<id>/live`), posts `openNativeLive`; `MainActivity.openNativeLive()` opens `NativeLiveActivity` when `Prefs.nativeLive()` (Settings checkbox, hidden in the phone build) and a login is known, otherwise calls `__tvShell.liveWeb()` which makes the click the page would have handled. "Full guide (web)" sets `NativeLiveActivity.wantWeb`; `MainActivity.onResume` then calls `liveWeb()`. Kill switch `native-live-tv`.
- Login: nothing new. `WebBackend.xtream()` calls `LiveTv.remember(...)` on every Xtream `get_*` request, so the native screen reuses the page's server + username + password (no password is ever printed: `Account.toString`). Servers: the account's server first, then `ServerPair` (main/backup the page sent); `LiveClient` tries each.
- Data (all in `backend`, unit-tested: `LiveTvTest`): `LiveTv` (parse categories/streams, stream URL `.../live/user/pass/id.m3u8`, search, now/next from the guide file answer by epg id or by name), `LiveClient` (fetch with failover), `WebBackend.liveGuide` (starts/reads the guide file store the web guide already uses).
- Screen (`NativeLiveActivity`, code-built views, plain `ListView`s, no new libraries): categories | channels (logo via the app's `/api/image` route, now title, progress bar) | picture + details. The picture is the existing `PreviewPlayer`, started 0.7 s after the selection rests. OK = full screen in `NativePlayerActivity`; channel up/down there comes back and moves on (`takeZap`). Menu = search. Now/next refreshed every minute and every 6 s while the guide file is still loading.
- NOT in version 1 (still in the web Live TV): time-grid guide, "Only with EPG", sports refresh, favorites/hidden categories, kept guide scans. NOT verified: everything on a device. The activity could only be compiled by the CI build; the data layer and the page hook are tested (`LiveTvTest`, `tests/native-live-switch.mjs`).
- Next ideas: favorites (they live in the web database; need a bridge), logos/now-next polish after the owner's first look, native guide grid if the list is not enough.

## Kill switches (set in the browser's localStorage to `off`)
`native-history`, `guide-keep-scans`, `guide-axis`, `desktop-player-setting`, `guide-scan-parallel`,
`guide-keep-sparse`, `desktop-lan-setting`, `vlc-next-episode`, `live-refresh`, `guide-name-wrap`, `switcher-status-check`, `tv-browser-remote`, `phone-cast`, `native-live-tv`, `debug-text` (on = show troubleshooting toasts), plus older ones listed in the `.changes` notes.

## Open items waiting on the owner's testing
- Fire TV stats box output ("guide on this device", "guide file") if the guide still does not load.
- Recently viewed on the real Stick (emulator works).
- Kept scans on the real Stick: the loaded count should come back close to where it was after re-entry.
- Sports categories; first-load guide timing; the right end of the guide late in the day.
- "No channel information" wording and "Only with EPG" off default on the Stick.
- Sports refresh: do NHL/NFL channel names update on their own? Single click on a channel name in the Windows guide: corner picture first?
- NHL stream `manifestLoadError`: unknown cause (offered to show the HTTP status in the error text; not built).
- TV browser mode on the LG (bought 2025) and Samsung (new): does it open, does the remote or pointer work,
  do live channels and movies play? Unknown until tried. If a TV never sends arrow keys to the page,
  true button navigation needs a native TV app (out of scope for now).

## Decisions and dropped ideas
- Dropped: phone/iPhone version and VLC-in-the-app ("out of scope for now").
- Casting a single show from VLC was not wanted; the goal is browsing the whole app on the TV.
- Next-episode queue is season-only and uses VLC's own titles; a "next season" jump is not built.
- Channel guide data for some channels is short because the provider sends it short (morning shows etc.).

## Known limits / risks
- Features are CI-verified (tests, smoke checks) but real-device behaviour is only known once the owner tests.
- A provider login usually allows a limited number of simultaneous streams.
- The TV browser mode keeps each device's own sign-in (typed on the TV).

## Working agreement (to save time)
- The owner batches requests into one list per build (bug / wish / question) and sends blockers immediately.
- A report gives: device, what was done, what was expected, what happened (stats box text or screenshot).
- Each build comes with a short pass/fail checklist; the owner answers pass or fail plus what was seen.
- Claude updates this file at the end of each session and when a decision changes.
