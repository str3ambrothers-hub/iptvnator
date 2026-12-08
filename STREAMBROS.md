# StreamBros project notes

Living notes for the StreamBros apps (Fire TV / Android TV app and Windows app), built from this fork of
IPTVnator. Read this first in a new session. Update it at the end of every work session.

Last updated: 2026-12-07 · latest branch: `feat/fire-native-live-tv` (Fire TV line only; stacked on `fix/tv-check-page` ← `fix/tv-browser-nav-player` ← `fix/tv-remove-debug-text` ← `fix/tv-status-dot`, not yet in master)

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
9. **Fire TV and phone work stay on separate branches at all times** (owner, 2026-12-07). The phone app lives on `feat/phone-cast` (and branches stacked on it); Fire TV work branches from the Fire TV line (`fix/tv-check-page` and what is stacked on it) and never includes phone commits. A phone change that the Fire TV app also wants is re-applied on the Fire TV line by hand, not merged across. Before dispatching a build, check `git log` of the branch for commits of the other app.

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

- **App settings entry (2026-12-07)**: the app's native settings screen (`SettingsActivity`) only opened by holding Menu/Back, which the owner's emulator and some remotes cannot do. `tv.js` now adds an "App settings" link (a clone of the page's Settings link) above it in `.rail-footer`; click posts `openSettings`. Kill switch `app-settings-link`. Test: `tv-shell/tests/app-settings-link.mjs`. Not seen on a real device yet.

## Native Live TV (Fire TV app only; `feat/fire-native-live-tv`, started 2026-12-07)
Owner's request: compete with TiviMate, whose Live TV feels smoother than our web Live TV on a Stick. Reason (reasoned, not measured): a web page redraws every row on every key press; a native list recycles a few rows. Owner chose: first version = categories + channel list with now/next + live picture; the time-grid guide stays web ("Full guide (web)" row); Fire TV app only; a Settings switch (off by default) so the web Live TV stays as the fallback. (It was first built on top of `feat/phone-cast` by mistake and then moved here; the old branch `feat/native-live-tv` is obsolete.)
- Flow: `tv.js` captures a click on the rail's Live TV link (`/xtreams/<id>/live`) and posts `openNativeLive`; `MainActivity.openNativeLive()` opens `NativeLiveActivity` when `Prefs.nativeLive()` (Settings checkbox, "Native Live TV (beta)") is on and a login is known, otherwise calls `__tvShell.liveWeb()`, which makes the click the page would have handled. "Full guide (web)" sets `NativeLiveActivity.wantWeb`; `MainActivity.onResume` then calls `liveWeb()`. Kill switch `native-live-tv`, `native-resume`.
- Login: nothing new. `WebBackend.xtream()` calls `LiveTv.remember(...)` on every Xtream `get_*` request, so the native screen reuses the page's server, username and password (`Account.toString` never prints the password). Servers: the account's server first, then `ServerPair` (main/backup the page sent); `LiveClient` tries each.
- Data (in `backend`, unit-tested by `LiveTvTest`): `LiveTv` (parse categories and streams, stream URL `.../live/user/pass/id.m3u8`, search, now/next from the guide-file answer by epg id or by name), `LiveClient` (fetch with failover), `WebBackend.liveGuide` (starts and reads the same guide-file store the web guide uses).
- Screen (`NativeLiveActivity`, views built in code, plain `ListView`s, no new libraries): categories | channels (logo through the app's `/api/image` route, now title, progress bar) | picture and details. The picture is the existing `PreviewPlayer`, started 0.7 s after the selection rests. OK = full screen in `NativePlayerActivity`; channel up/down there comes back and moves on (`takeZap`). Menu = search. Now/next refreshes every minute, and every 6 s while the guide file is still loading.
- NOT in version 1 (still in the web Live TV): time-grid guide, "Only with EPG", sports refresh, favorites and hidden categories, kept guide scans. (Version 2, below, adds the first three.) NOT verified on any device: the screen could only be compiled by the CI build; the data layer (`LiveTvTest`) and the page hook (`tests/native-live-switch.mjs`) are tested.
- **Version 2: programme grid (2026-12-07)**. Owner tried v1 on a real device: smooth, but none of the web guide's changes were in it ("feels more like a satellite TV guide"). Now `GuideGridView` (one custom view, draws only what is visible) shows channels down the left (number, logo, name up to 3 lines) and 12 hours across from the start of the current hour (`LiveTv.windowStart`), 4 dp per minute. Keys: left/right = previous/next programme (left at the first one goes to the category list), up/down = channel above/below at the same time of day, OK = full screen, Back = category list (then closes), Menu = search, channel up/down = row. Details + the live picture are on top. From the web guide it carries: 12-hour window from the current hour; "No channel information" rows; "Only with EPG" (first row under Search, off by default, saved in `Prefs.liveOnlyEpg`) with the sparse-category rule (`LiveTv.onlyWithGuide`: once the guide is read, a category where fewer than half the channels have programmes is shown whole); sports refresh (`maybeRefreshSparse`: a sparse category's names are re-read with `get_live_streams&category_id=` when the list is older than 10 min and every 10 min, only if a name changed); name wrap (3 lines); one channel-cell width; the selection stays on the channel when coming back from the player (the screen stays alive under it). Data: `WebBackend.liveGuide` for the rows on screen (+4 above, +8 below, one read at a time, kept 10 min), `WebBackend.liveCoverage` for which channels have programmes. Settings switch "Native Live TV: programme grid" (`Prefs.nativeLiveGrid`, on by default; off = the v1 list, which is still in `NativeLiveActivity`). Unit-tested: schedules, window start, selection/scroll rules, sparse rule, name refresh, coverage by name (`LiveTvTest`, `XmltvGuideTest`). NOT verified on any device (the view could only be compiled by CI). NOT in it: favorites, "Recently viewed" for channels played from this screen (the page records those; needs a page hook), hidden categories, guide day picker.
- **Preview on OK (2026-12-07, owner's request after trying the grid)**: the corner picture no longer starts after a 0.7 s dwell. First OK on a channel plays it in the corner (`startPreviewFor`, `previewId`, a ▶ before the channel name on top), OK again on that channel = full screen, OK on another channel moves the picture there; moving the selection starts nothing. Like the web guide's first-OK / second-OK. Settings switch "Native Live TV: the small picture starts on the first OK" (`Prefs.livePreviewOnOk`, on by default; off = the old dwell start). Zapping from the full-screen player still goes straight to full screen. Not tried on a device.
- **Messages removed (2026-12-07, owner's request)**: `PreviewPlayer` showed a diagnostic toast ("Preview READY playing video ... box ... view ...") 5 s after any corner picture started (web guide and native screen); it now only writes to the log. The ▶ before the channel name in the native grid is gone. Kept on purpose: the toast when a picture fails ("Preview: <error>"), the hint line under the details ("OK: picture • OK again: full screen ..."), "Switching to the other server…" and the no-audio message in the full-screen player. Ask the owner before removing those.
- **On by default (2026-12-07, owner's request)**: `Prefs.nativeLive()` now defaults to true, so a fresh install or an update that never touched the setting opens the native Live TV. Anyone who unticked it keeps it off (the saved value wins). The first Live TV open before the page has used the provider still shows the web Live TV (the login is not known yet). Switch back: untick "Native Live TV (beta)" in the app settings, or `localStorage['native-live-tv'] = 'off'`. (Earlier lines in this section that say "off by default" describe version 1.)
- **Category list slides away (2026-12-08, owner's request)**: in the grid, OK on a category or a finished search calls `hideCategories()` (list slides out left over 180 ms, then GONE so the guide widens; focus moves to the grid first). Back while hidden calls `showCategories()` (slides in, focus on the picked entry); Back again closes the screen. The details strip and the corner picture sit at the right edge so they do not move. The list is shown at start (the first focus is on All channels). Settings switch "...category list slides away..." (`Prefs.liveHideCategories`, on by default; off = the list stays). Reflow happens once at the end/start of the slide, not on every frame (cheaper on a Stick, a small jump is possible). Not tried on a device.
- Next ideas: favorites (they live in the web database, need a bridge), polish after the owner's first look, a native guide grid if the list is not enough.

- **Resume from where you left off (2026-12-08, owner's request)**: the web app already shows "Continue" (series: next/last episode with a saved position; movie: primary button state) from saved positions, but movies/episodes play in `NativePlayerActivity`, so nothing was ever saved. Now: the page (`web-player-activity.ts`, `begin`) sets `window.__tvResumeAt = {tail, seconds}` (tail = last part of the stream URL) and keeps the playing item's content info; `tv.js` `handOff`/`resumeSecondsFor` passes the seconds as a 3rd argument of `onSilentPlayback` (TvShellBridge → `MainActivity.offerForSilence(url,title,startMs)` → `NativePlayerActivity.intent(...,startMs)`); the player records position/duration in `remember()` (onStop/onDestroy; ended = full length) and `MainActivity.onResume` calls `__tvNativePosition(url,sec,dur)` → event `tvshell:native-position` → the page saves it through the normal activity `checkpoint` (95%+ = finished, and drops the page player's stale snapshot). Kill switch `localStorage['native-resume']='off'`. Tests: `tv-shell/tests/native-resume.mjs` (in CI), `web-player-activity.spec.ts` (jest not runnable here: the same logic was run in plain node). NOT verified on a device. NOT in it: phone app (separate branch `feat/phone-cast`, rule 9), VLC/external players (no position comes back), live TV (never saved).

- **Next episode button (2026-12-08, owner's request; Fire TV, `feat/fire-native-live-tv`)**: the series page already publishes the rest of the season in `window.__tvEpisodeQueue` (Windows VLC queue); now also on the Fire TV app (`serial-details-vlc-queue.ts` `enabled()`; Windows switch `vlc-next-episode`, Fire TV switch `native-next-episode`). `tv.js` `nextLinksFor` sends them (newline-joined, http(s) only, matched by file name) as the 5th argument of `onSilentPlayback` -> `MainActivity.offerForSilence(...,next[])` -> `NativePlayerActivity.intent(...,next)`. In `NativePlayerActivity`: a "Next episode" button (bottom right, above the controls) shows when <= 90 s are left of a video over 3 min (`nextDue`), stays 6 s then fades (states 0 hidden / 1 timed / 2 faded / 3 brought back by a remote key and stays); a direction/OK key on a faded button only reveals + focuses it (second OK starts it); the episode ending also starts the next (`playNext`, posted off the player callback); the finished episode is reported as watched. Reports are now a list (`NativePlayerActivity.takeReports`) so each episode's position reaches the page; `web-player-activity.ts` `adoptQueued` + `window.__tvEpisodeInfos` (published in `serial-details-playback.service.ts`) let the page save later episodes it never opened. Test: `native-resume.mjs` (queue hand-off) + node run of the adopt logic. NOT verified on a device: the fade timing, the focus/key behaviour, the button position over the controls, the auto-advance at the end. The page-only parts (queue publish on Android, adopt) are NOT on `win/vlc-resume` yet. Not for the phone app (rule 9).

- **Guide ran out at noon (2026-12-08, owner's report; Fire TV native Live TV)**: owner saw no programme information after 12:00 (it was 11:26). Cause (most likely, provider data not inspected): the guide file was kept for 8 h (`XmltvGuideStore.FRESH_MS`) whatever it contained, so a copy that ended at noon stayed in use. Now `XmltvGuide.Snapshot.typicalEndMs()` (the middle of the channels' last programme ends; saved in the file copy, format 2) and `XmltvGuideStore.runsShort`: when it is less than 12 h ahead and the copy is 30+ min old, the next read rebuilds the file in the background (the old one keeps being served); a rebuild that brought no further hours waits 3 h before the next. Tested in `XmltvGuideTest.testTypicalEndAndShortGuideRule`. If the PROVIDER's fresh file also stops at noon, this changes nothing: the web guide additionally asks the provider for each channel's own schedule (`get_simple_data_table`, up to 22 h ahead), which the native screen does not do yet (next step if needed).

- **Provider schedule per channel (2026-12-08, owner: guide still not loaded after the refresh fix)**: native grid now does what the web guide does for short rows: `LiveClient.fullEpg` (`get_simple_data_table&stream_id=`), `LiveTv.parseFullEpg` (base64 title/description, unix `start_timestamp`/`stop_timestamp`), `LiveTv.longer` (the list reaching further ahead wins). In `NativeLiveActivity.startLoadRows`: once the guide file is ready, a row whose schedule ends before now+10 h is asked (max 6 per pass, rows on screen first; rows left over come round at once, not stamped as fetched; each channel again after 30 min; kept in `providerSched`). Tested in `LiveTvTest.testProviderScheduleIsReadAndTheLongerListWins`. NOT verified on a device or against the real provider (the answer's shape is from the web code and the Xtream convention). Time zone: unix timestamps are used, not the `start` text.

- **Guide cut off (2026-12-08, owner: guide stops at 12:00/12:30 and "not loading" after two fixes)**: simulation (`/tmp/sim/Sim.java`, 30,000 channels, 24 h, 32 MB cap) shows `XmltvGuide.parse`'s size cap (`min(40 MB, heap/6)`) cuts a big file off: a channel-ordered file keeps only the first ~5,000 channels, a time-ordered one keeps every channel but only the first ~2 h (matches "abruptly ends"). The owner's channel numbers reach 29716, so the list is very large (provider file NOT inspected: unverified that it is the cause). Changes: descriptions kept only for programmes starting within 3 h of the window start (`XmltvGuide.parse`), `runsShort` ignores a truncated copy (the 30-min rebuild from `1177c9b` would have re-downloaded a huge file for nothing), `state()` reports `typicalEndMs`, and `NativeLiveActivity.updateDiag` shows a 3-line status (guide state/size/CUT SHORT/file reach; the selected channel's programme count, end and source; provider asks ok/empty/failed + last error). The status line is temporary: remove it once the guide is settled. The per-channel provider asks (`a901143`) are what cover channels the file lacks; whether they work against the real provider is what the status line will show.

- **Real finding (2026-12-08, owner's screenshot of the status line on `01440d2`)**: "Guide: ready, 1834 channels, 2306 programmes, file reaches 12:00", NOT cut short. So the cut-off theory above was WRONG for this provider: its bulk file (`xmltv.php`) is nearly empty (about one programme for 1,834 channels; the playlist has far more). The web guide worked because it asks the provider per channel. So the per-channel asks (`LiveClient.fullEpg`) are the real data source for this provider. They were sequential (6 per pass) and shown only at the end of a pass; now 3 in parallel (`providerPool`), on-screen rows first (`visibleIds`), 12 per pass, each row drawn as its answer arrives. Status line: line 1 under the hint, line 2 where the description goes when empty (row's programmes, source, provider ask counters). Still not known: whether the provider answers `get_simple_data_table` at all from this app (the counters will say). Possible next step if the provider limits parallel calls: 1-2 at a time. The disk-spool idea is NOT needed for this provider.

## Kill switches (set in the browser's localStorage to `off`)
`native-history`, `guide-keep-scans`, `guide-axis`, `desktop-player-setting`, `guide-scan-parallel`,
`guide-keep-sparse`, `desktop-lan-setting`, `vlc-next-episode`, `live-refresh`, `guide-name-wrap`, `switcher-status-check`, `tv-browser-remote`, `native-live-tv`, `app-settings-link`, `debug-text` (on = show troubleshooting toasts), plus older ones listed in the `.changes` notes.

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

- **Guide freshness check (2026-12-08, owner: "the file is huge, I don't believe it's not pulling new info")**: this sandbox cannot reach the provider, so the file was not inspected. Added: guide file kept 2 h (was 8), `Cache-Control: no-cache` on the request, and the status line now adds "whole file N prog, dd HH:mm to dd HH:mm" (every programme the download held, before the window filter) or "saved copy". If "whole file" shows a late end time but few kept programmes, our reading is wrong; if it ends at noon, the provider's file is.

- **Correction + fill (2026-12-08)**: the "bulk guide file is nearly empty" finding above was wrong for later reads: the web stats box on the same build showed 4289 channels, and the native status later showed 134783 programmes. Why the earlier read had 1834 channels is UNEXPLAINED (stale saved copy, thin provider file or a bad download are the candidates); status line now shows copy age and "saved copy" vs "downloaded this run". A copy saved by an earlier run is refreshed once when over 30 min old (`fromDisk`). Native grid now reads a wide stretch of rows (-100..+400) from the file at once; only rows near the screen are asked of the provider (`nearIds`); `schedules` cap raised to 6000.

- **Background scan of no-information rows (2026-12-08, owner: "missing the system that calls channels with no information one at a time")**: `NativeLiveActivity.startScan` (driver thread `live-scan`, `scanPool` of 2, `scanGen` bumped in `applyScope`): after a row-load pass with nothing pending, takes the category's channels with no schedule (nearest the selection first, up to 3000), reads them from the guide file in chunks of 30, asks the provider (`fullEpg`) for those still empty, draws each answer. Skips a channel asked in the last 30 min (`providerAt`). Compile-checked by parse only; NOT tried on a device. Possible issue: up to 5 provider calls at once (3 for rows near the screen + 2 scan); lower if the provider rejects them.

- **No channels until a category is picked (2026-12-08, owner's request)**: in the grid, `onLoaded` no longer picks "All channels": `awaitingPick` is true, `scope`/`shown` are empty, the status says "Pick a category on the left.", and moving focus over the category list does NOT load anything (`onItemSelected` returns while `awaitingPick`); OK on a category (or a finished search) goes through `applyScope`, which clears the flag, after which focus-browsing works as before. The "Only with EPG" toggle only flips its flag while waiting. The old list mode is unchanged. Not tried on a device.

- **Live lists read ahead (2026-12-08, owner: the dark "Loading channels…" screen on first click of Live TV must never show; the StreamBros "Loading content" screen should cover it)**: `LivePreload` (ui package; started from `ShellApp.onCreate` via `LiveTv.accountListener`, which `LiveTv.remember` calls when a different login is first seen, only when `Prefs.nativeLive()`): reads `get_live_categories` + `get_live_streams` in a thread with the same main/backup server list, keeps them 30 min. While it runs `LiveTv.listState = "loading"`, and `/guide-status` reports `building` instead of `ready`, so the existing loading screen (tv.js, which waits for ready/error; cap 180 s; Back skips) keeps waiting. `NativeLiveActivity.load` takes the preloaded lists (`LivePreload.await`, waits up to 60 s if still reading), else reads them itself as before. If the lists are older than 30 min the dark screen can still appear for a few seconds (not refreshed in the background yet). Switch: the existing Settings "Native Live TV (beta)". Not tried on a device.

- **Empty-state look (2026-12-08, owner: make "pick a category" look like the web's)**: while `awaitingPick`, the status view shows a drawn TV icon (`TvIcon`, line drawing with a play triangle, compound drawable on top) over the text "Select a category", like the web guide. Not changed: the web's category counts (badges) are not in the native list. Not tried on a device.

- **Empty state hides everything else (2026-12-08, owner's markup)**: while `awaitingPick` (and while the lists first load) `topStrip` (details + small picture) and `grid` (time line, rows, now line) are GONE; the status view with the TV icon fills the pane. `showResults` restores them. Also fixed: the icon was set as the LEFT compound drawable (it showed beside the text); it is now the TOP one. Not tried on a device.

- **12-hour clock in the native guide (2026-12-08, owner's request: "most clients do not use 24 hour clocks")**: `ClockText` (ui) formats `1:30 PM` and ranges (`1:30–2:30 PM`, `11:30 AM–12:30 PM`); used by `GuideGridView` (time ruler, programme blocks) and `NativeLiveActivity` (details line, status line). Settings checkbox "Native Live TV: guide times in a 12-hour clock" (`Prefs.liveClock12`, on by default; off = 24-hour). NOT changed: the WEB guide (Windows app and the web Live TV on the Stick) still shows 24-hour times; that page is shared with the Windows branches, so it needs its own change (ask the owner). Not tried on a device.

- **Continue did not work on the Stick (2026-12-08, owner: "no button and it starts from the beginning")**: cause found by reading the code, NOT yet confirmed on a device: the native-position handler in `web-player-activity.ts` only wrote through `PLAYBACK_ACTIVITY_EVENTS`, whose `active()` is the cross-device sync consent (`activityEnabled()`, false without a linked server), so every position from the native player was dropped. Fix: the handler now also saves through `PORTAL_PLAYBACK_POSITIONS.savePlaybackPosition` (injected optionally into `WebPlayerViewComponent`, passed to `WebPlayerActivity` as `save`) and fires `window` event `tvshell:position-saved`; `SerialDetailsPlaybackService` (`playbackPositionState.update`) and `VodDetailsPlaybackService` (`positions.trackOwned`) listen so the button appears without reopening the page. Checked only with a plain-node run of the handler (/tmp/wpa) and a new spec case; jest/nx cannot run here. The Windows VLC resume probably has the same flaw (its `__tvNativePosition` goes through the same handler): it gets this fix when the page part is merged into `win/...`.
