/**
 * Drives the real IPTVnator PWA (served by devserver/server.mjs) in Chromium
 * using nothing but remote-control keys, through the TV layer.
 *
 *   node tests/tv-remote.mjs [--url http://127.0.0.1:43330] [--shots dir]
 */
import { createRequire } from 'node:module';
import { mkdirSync, readdirSync, readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const { chromium } = require('@playwright/test');

const args = process.argv.slice(2);
const opt = (name, def) => {
    const i = args.indexOf(name);
    return i === -1 ? def : args[i + 1];
};
const URL_ = opt('--url', 'http://127.0.0.1:43330');
const SHOTS = opt('--shots', join(dirname(fileURLToPath(import.meta.url)), 'shots'));
const PROVIDER = opt('--provider', 'http://127.0.0.1:43331');
mkdirSync(SHOTS, { recursive: true });

const browser = await chromium.launch();
const context = await browser.newContext({ viewport: { width: 1280, height: 720 }, hasTouch: false });
// The sections below test the classic Live TV screen; the programme-guide screen has its own section at the end.
await context.addInitScript(() => { try { if (localStorage.getItem('tv-guide') === null) localStorage.setItem('tv-guide', 'off'); localStorage.setItem('tv-login', 'off'); } catch (e) { /* ignore */ } });
const page = await context.newPage();
const consoleErrors = [];
const bridgeLogs = [];
page.on('console', (msg) => {
    if (msg.type() === 'error') consoleErrors.push(msg.text());
    if (msg.text().startsWith('[tvshell] bridge.')) bridgeLogs.push(msg.text());
});
page.on('pageerror', (err) => consoleErrors.push('pageerror: ' + err.message));

let shot = 0;
async function snap(label) {
    shot += 1;
    await page.screenshot({ path: join(SHOTS, `${String(shot).padStart(2, '0')}-${label}.png`) });
}
const state = () => page.evaluate(() => window.__tvShell.state());
const focused = async () => (await state()).active;
async function key(k, times = 1, delay = 150) {
    for (let i = 0; i < times; i++) {
        await page.keyboard.press(k);
        await page.waitForTimeout(delay);
    }
    return focused();
}
let failures = 0;
function check(cond, msg) {
    if (!cond) failures += 1;
    console.log((cond ? '  ✓ ' : '  ✗ ') + msg);
}
/**
 * Explore the focus graph with the D-pad (depth-first, each element tries the
 * four directions in the order given) until the focused element matches `re`.
 */
async function reach(re, keys = ['ArrowDown', 'ArrowRight', 'ArrowUp', 'ArrowLeft'], max = 80) {
    const tried = new Map(); // element description → directions already tried from it
    const all = ['ArrowDown', 'ArrowRight', 'ArrowUp', 'ArrowLeft'];
    const order = keys.concat(all.filter((k) => !keys.includes(k)));
    for (let i = 0; i < max; i++) {
        const f = await focused();
        if (f && re.test(f)) return f;
        const done = tried.get(f) || new Set();
        const next = order.find((k) => !done.has(k)) || order[i % order.length];
        done.add(next);
        tried.set(f, done);
        await key(next);
    }
    return null;
}

console.log('1. load');
await page.goto(URL_, { waitUntil: 'networkidle' });
await page.waitForTimeout(1500);
await snap('loaded');
check(await page.evaluate(() => !!window.__tvShell), 'TV layer present');
check(await page.evaluate(() => !document.getElementById('initial-splash')), 'Angular bootstrapped');
console.log('  focused:', await focused());

console.log('1b. real Material checkbox remains reachable and visibly focused');
await page.goto(URL_ + '/workspace/sources', { waitUntil: 'networkidle' });
await page.getByRole('button', { name: /Add Stalker/i }).click();
const materialDialog = page.locator('mat-dialog-container');
const materialCheckbox = materialDialog.locator('mat-checkbox input[type="checkbox"]').first();
await materialCheckbox.waitFor({ state: 'attached' });
const advancedSettings = materialDialog.locator('details').filter({ has: page.locator('mat-checkbox') });
if (!(await advancedSettings.evaluate((details) => details.open))) await advancedSettings.locator('summary').click();
await materialCheckbox.waitFor({ state: 'visible' });
await materialDialog.locator('input[type="text"]').first().focus();
const materialFocus = await reach(/^input.*mdc-checkbox__native-control/, ['ArrowDown'], 30);
check(!!materialFocus, 'D-pad reaches the transparent native input of a visible Material checkbox');
if (materialFocus) {
    const materialInput = page.locator('mat-checkbox input[type="checkbox"]:focus');
    const checked = await materialInput.isChecked();
    check(await materialInput.evaluate((input) => {
        const style = getComputedStyle(input.closest('mat-checkbox'));
        return style.opacity !== '0' && style.outlineStyle !== 'none' && parseFloat(style.outlineWidth) > 0;
    }), 'focus ring is painted on the visible Material component');
    await key('Enter');
    check(await materialInput.isChecked() !== checked, 'OK toggles the real Material checkbox once');
    await key('Enter');
    check(await materialInput.isChecked() === checked, 'another OK restores its original state');
}
await key('Escape');

console.log('2. rail → Sources → "Add Xtream" with the D-pad only');
let f = await reach(/\[Sources\]/, ['ArrowDown']);
check(!!f, 'reached the Sources rail item: ' + f);
await key('Enter');
await page.waitForTimeout(900);
f = await reach(/Add Xtream/i, ['ArrowRight', 'ArrowDown']);
check(!!f, 'reached "Add Xtream": ' + f);
await snap('sources');
await key('Enter');
await page.waitForTimeout(900);
let st = await state();
check(st.scope === 'overlay', 'dialog opened and captured the scope (' + st.active + ')');

console.log('3. fill the Xtream form');
check(await page.evaluate(() => /Xtream/i.test((document.querySelector('.apd-method.active') || {}).textContent || '')), 'method "Xtream credentials" preselected by the "Add Xtream" card');
const fields = [
    [/title|titre/i, 'Mock portal'],
    [/server|serveur|url/i, PROVIDER],
    [/username|utilisateur/i, 'user'],
    [/password|mot de passe/i, 'pass'],
];
for (const [re, value] of fields) {
    f = await reach(new RegExp('^input.*' + re.source, 'i'), ['ArrowDown'], 12);
    check(!!f, 'field focused: ' + f);
    if (f) await page.keyboard.type(value, { delay: 5 });
}
await snap('form-filled');
// Arrows reach the page only while the caret can still move: Left at the end of the
// typed value is the browser's, Left at the start is the D-pad's (the layer stops it).
await page.evaluate(() => {
    window.__arrowSeen = 0;
    window.addEventListener('keydown', (e) => { if (e.key.startsWith('Arrow')) window.__arrowSeen += 1; });
});
await page.keyboard.press('ArrowLeft');
const passedThrough = await page.evaluate(() => window.__arrowSeen);
await page.evaluate(() => document.activeElement.setSelectionRange(0, 0));
await page.keyboard.press('ArrowLeft');
await page.waitForTimeout(200);
const takenByDpad = (await page.evaluate(() => window.__arrowSeen)) === passedThrough;
check(passedThrough === 1 && takenByDpad, 'arrows pass through a text field only while the caret can move');
f = await reach(/^button.*"Add"$|^button.*\bAdd\b/i, ['ArrowDown', 'ArrowRight', 'ArrowRight', 'ArrowRight'], 12);
check(!!f, 'submit button focused: ' + f);
await key('Enter');
await page.waitForTimeout(3500);
await snap('after-submit');
st = await state();
console.log('  url:', page.url());
check(/xtream|portal|workspace/i.test(page.url()) && st.scope === 'document', 'dialog closed, portal opened: ' + st.active);

console.log('3b. source switcher keeps its expanded combobox keyboard navigation');
await page.locator('[data-test-id="playlist-switcher-trigger"]').focus();
await key('Enter');
const switcherSearch = page.locator('app-playlist-switcher-panel input[role="combobox"]');
await switcherSearch.waitFor({ state: 'visible' });
await page.waitForFunction(() => document.activeElement?.matches('app-playlist-switcher-panel input[role="combobox"]'));
for (const arrow of ['ArrowDown', 'ArrowUp']) {
    await key(arrow);
    check(await switcherSearch.evaluate((input) => input === document.activeElement &&
        document.getElementById(input.getAttribute('aria-activedescendant'))?.getAttribute('role') === 'option'),
        arrow + ' highlights a source while focus stays in the search field');
}
await key('ArrowRight');
check(await switcherSearch.evaluate((input) => input !== document.activeElement &&
    !!document.activeElement.closest('app-playlist-switcher-panel')),
    'Right at the empty search caret boundary reaches another switcher control');
await switcherSearch.fill('sy');
await switcherSearch.focus();
await switcherSearch.evaluate((input) => input.setSelectionRange(1, 1));
await key('ArrowLeft');
check(await switcherSearch.evaluate((input) => input === document.activeElement && input.selectionStart === 0),
    'horizontal arrows still move the caret inside an expanded search');
await switcherSearch.fill('');
await key('ArrowDown');
await key('F10');
check(await page.locator('.cdk-overlay-pane [role="menu"]').count() === 1,
    'Menu opens the highlighted source actions from the search field');
if (await page.locator('.cdk-overlay-pane [role="menu"]').count()) await key('Escape');
await switcherSearch.focus();
await key('Enter');
check(await page.locator('app-playlist-switcher-panel').count() === 0, 'OK selects a source and closes the switcher');
// Keep subsequent checks useful if the regression is present.
if (await page.locator('app-playlist-switcher-panel').count()) await key('Escape');

const menuEvents = await page.evaluate(() => {
    const previous = document.activeElement;
    const button = document.createElement('button');
    button.textContent = 'Synthetic context action';
    document.body.appendChild(button);
    const events = { keyboard: 0, mouse: 0 };
    button.addEventListener('keydown', (event) => {
        if (event.key === 'ContextMenu') {
            events.keyboard += 1;
            if (events.keyboard === 1) event.preventDefault();
        }
    });
    button.addEventListener('contextmenu', (event) => { event.preventDefault(); events.mouse += 1; });
    button.focus();
    window.__tvShell.menu();
    window.__tvShell.menu();
    button.remove();
    previous.focus();
    return events;
});
check(menuEvents.keyboard === 2 && menuEvents.mouse === 1,
    'Menu honors keyboard handling and preserves the mouse fallback when unhandled');

console.log('4. browse Live TV with the D-pad');
f = await reach(/\[Live/i, ['ArrowLeft', 'ArrowDown']);
console.log('  focused:', f);
await key('Enter');
await page.waitForTimeout(1500);
await snap('live');
{
    const hideButton = await page.evaluate(() => {
        const b = document.querySelector('[data-test-id="context-hide-categories"]');
        return b ? getComputedStyle(b).display : 'none';
    });
    check(hideButton === 'none', 'TV: no button to hide the categories list (nothing would bring it back): ' + hideButton);
}
const path = [];
for (const k of ['ArrowRight', 'ArrowDown', 'ArrowDown', 'ArrowRight', 'ArrowDown', 'ArrowDown', 'ArrowDown', 'ArrowDown', 'ArrowDown', 'ArrowDown', 'ArrowDown', 'ArrowDown']) {
    path.push(k.replace('Arrow', '') + '→' + ((await key(k)) || '∅').slice(0, 60));
}
console.log('  ' + path.join('\n  '));
f = await reach(/Channel \d/i, ['ArrowRight', 'ArrowDown']);
check(!!f, 'a channel row is focusable: ' + f);
await snap('channels');
await key('Enter');
await page.waitForTimeout(2000);
await snap('channel-selected');
st = await state();
const streamUrl = await page.evaluate(() => window.__tvShell.currentStreamUrl());
console.log('  after Enter on channel:', st.active);
check(!!streamUrl, 'stream URL known for the external player: ' + streamUrl);

console.log('5. Back / Menu');
let handled = await page.evaluate(() => window.__tvShell.back());
await page.waitForTimeout(800);
console.log('  back →', handled, '| url:', page.url(), '| focused:', await focused());
await snap('after-back');
await page.evaluate(() => window.__tvShell.menu());
await page.waitForTimeout(700);
st = await state();
console.log('  menu → scope:', st.scope, '| focused:', st.active);
await snap('after-menu');
handled = await page.evaluate(() => window.__tvShell.back());
await page.waitForTimeout(500);
st = await state();
check(st.scope === 'document', 'Back closed the context menu (' + st.active + ')');

console.log('5b. Down from Advanced search in the rail reaches Settings');
{
    const searchIcon = await reach(/Advanced search/i, ['ArrowLeft', 'ArrowDown', 'ArrowUp']);
    if (searchIcon) {
        const after = await key('ArrowDown');
        check(/Open settings/i.test(after || ''), 'Down from Advanced search lands on Settings: ' + after);
    } else {
        console.log('  (no Advanced search icon on this screen; skipped)');
    }
}

console.log('6. Settings page reachable; movies/series rails');
f = await reach(/\[Open settings\]/i, ['ArrowLeft', 'ArrowDown']);
check(!!f, 'settings focused: ' + f);
await key('Enter');
await page.waitForTimeout(1200);
await snap('settings');
console.log('  focused:', await focused());
const walk = [];
for (const k of ['ArrowDown', 'ArrowDown', 'ArrowRight', 'ArrowDown', 'ArrowDown']) walk.push((await key(k)) || '∅');
console.log('  ' + walk.map((w) => w.slice(0, 70)).join('\n  '));

console.log('6b. rail Right reaches the categories; Down on the last episode stays');
{
    await page.evaluate(() => {
        const box = document.createElement('div');
        box.id = 'nav-fixture';
        box.style.cssText = 'position:fixed;inset:0;z-index:2147483000;background:#000';
        const btn = (cls, id, x, y, w = 160, h = 40, tag = 'button') =>
            `<${tag} id="${id}" class="${cls}" style="position:absolute;left:${x}px;top:${y}px;width:${w}px;height:${h}px">${id}</${tag}>`;
        box.innerHTML =
            '<nav class="app-rail">' + btn('rail-btn', 'rail-movies', 10, 400) + '</nav>' +
            '<app-workspace-context-panel>' + btn('nav-item category-item', 'cat-a', 200, 40) + btn('nav-item category-item', 'cat-b', 200, 100) + '</app-workspace-context-panel>' +
            '<main>' + btn('movie-card', 'movie-far', 900, 400, 160, 200) + '</main>' +
            '<section class="seasons-section"><div class="content-container">' +
            ['ep1', 'ep2', 'ep3'].map((id, i) => '<app-episode-item style="position:absolute;left:500px;top:' + (40 + i * 60) + 'px">' + btn('episode-item__target', id, 500, 40 + i * 60, 300, 50) + '</app-episode-item>').join('') +
            '</div></section>';
        document.body.appendChild(box);
        document.getElementById('rail-movies').focus();
    });
    await key('ArrowRight');
    const afterRight = await page.evaluate(() => document.activeElement?.id);
    check(/^cat-/.test(afterRight), 'Right from a rail icon reaches the category list, not a movie far away: ' + afterRight);
    await page.evaluate(() => document.getElementById('ep3').focus());
    await key('ArrowDown');
    const afterDown = await page.evaluate(() => document.activeElement?.id);
    check(afterDown === 'ep3', 'Down on the last episode stays on it: ' + afterDown);
    await page.evaluate(() => document.getElementById('nav-fixture')?.remove());
}

console.log('7. Back walks up to the root, then arms the exit instead of dead presses');
let armed = false;
for (let i = 0; i < 8 && !armed; i++) {
    const canGoBack = await page.evaluate(() => window.__tvShell.state().canGoBack);
    const r = await page.evaluate(() => window.__tvShell.back());
    await page.waitForTimeout(700);
    console.log('  back #' + (i + 1) + ': canGoBack=' + canGoBack + ' handled=' + r + ' url=' + new URL(page.url()).pathname);
    if (r === false) armed = true;
}
check(armed, 'Back reaches the exit prompt within a few presses');

if (consoleErrors.length) {
    console.log('console errors (' + consoleErrors.length + '):');
    for (const e of consoleErrors.slice(0, 10)) console.log('  - ' + e.slice(0, 200));
}
console.log('8. the stream handed to an external player is the source, never a fetched segment');
{
    // The request patterns of the app's engines, each after attaching a new
    // MediaSource as they do. The requests may fail (CORS, 404): tracking
    // happens when they are issued.
    const tracked = await page.evaluate(async (provider) => {
        const last = () => window.__tvShell.state().lastMediaUrl;
        const attach = () => URL.createObjectURL(new MediaSource());
        // A MediaSource really attached to an element, as the engines do.
        const open = async () => {
            const ms = new MediaSource();
            const video = document.createElement('video');
            const url = URL.createObjectURL(ms);
            const opened = new Promise((resolve) => ms.addEventListener('sourceopen', resolve, { once: true }));
            video.src = url;
            await opened;
            return { ms, video, url };
        };
        // Engine teardown: the element drops the source and the MediaSource closes.
        const detach = async ({ ms, video }) => {
            const closed = new Promise((resolve) => ms.addEventListener('sourceclose', resolve, { once: true }));
            video.removeAttribute('src');
            video.load();
            await closed;
        };
        // shaka: attach, revoke the object URL as soon as the source opens, then load.
        const shakaAttach = async () => {
            const media = await open();
            URL.revokeObjectURL(media.url);
            return media;
        };
        const xhr = (url, responseType) => {
            const r = new XMLHttpRequest();
            r.open('GET', url);
            if (responseType) r.responseType = responseType;
            try { r.send(); } catch (e) { /* ignore */ }
        };
        // Aborted at once: the request is issued (and tracked) without reaching the network.
        const get = (url, init) => fetch(url, Object.assign({ signal: AbortSignal.abort() }, init)).catch(() => null);
        const out = {};
        // hls.js / VHS: playlist as text, variant playlist, segments as arraybuffer.
        attach();
        xhr(provider + '/live/user/pass/7.m3u8');
        xhr(provider + '/hls/user/pass/7/index.m3u8');
        xhr(provider + '/hls/user/pass/7_000001.ts', 'arraybuffer');
        out.hls = last();
        // hls.js recoverMediaError: a new MediaSource, then a refresh of the variant.
        attach();
        xhr(provider + '/hls/user/pass/7/index.m3u8');
        out.hlsRecovered = last();
        // A copied URL (an EPG catch-up link) while that stream plays.
        await navigator.clipboard.writeText(provider + '/timeshift/user/pass/60/2026-10-14:08-00/7.ts').catch(() => null);
        xhr(provider + '/hls/user/pass/7/index.m3u8');
        out.afterCopy = last();
        // shaka (DASH): manifest, init segment and media segments, all through fetch.
        const dashMedia = await shakaAttach();
        get(provider + '/dash/user/pass/9.mpd');
        get(provider + '/dash/user/pass/init-v.mp4');
        get(provider + '/dash/user/pass/seg-1.m4s', { headers: { Range: 'bytes=0-99' } });
        out.dash = last();
        // A copy while that DASH channel plays (its object URL is already revoked).
        await navigator.clipboard.writeText(provider + '/timeshift/user/pass/60/2026-10-14:09-00/9.ts').catch(() => null);
        out.dashAfterCopy = last();
        // shaka MediaSource reset (codec switch): new MediaSource, next segments, manifest refresh.
        await shakaAttach();
        await detach(dashMedia); // the old MediaSource closes after the new one exists
        get(provider + '/dash/user/pass/init-a.mp4');
        get(provider + '/dash/user/pass/seg-2.m4s');
        out.dashReset = last();
        get(provider + '/dash/user/pass/9.mpd');
        out.dashRefreshed = last();
        // mpegts.js on the next channel: a new MediaSource, then the raw TS stream.
        attach();
        get(provider + '/live/user/pass/8.ts');
        out.ts = last();
        // An M3U channel whose URL has no extension (mpegts.js too).
        attach();
        get(provider + '/user/pass/10');
        out.bare = last();
        // A DASH channel whose manifest URL has no extension, after another channel.
        await shakaAttach();
        get(provider + '/c/7?format=mpd');
        get(provider + '/dash/user/pass/seg-3.m4s');
        out.dashBare = last();
        // An rtmp channel: mpegts.js fetches it (and fails); VLC can play it.
        attach();
        get('rtmp://cam.test/live/key');
        out.rtmp = last();
        // A multicast UDP channel keeps its '@'.
        attach();
        get('udp://@239.0.0.1:1234');
        out.udp = last();
        // A stream hosted on a Google CDN host.
        attach();
        get('https://storage.googleapis.com/bucket/live/index.m3u8');
        out.google = last();
        // An engine that re-attaches only once its old source has closed: the
        // session has ended, the variant refresh still matches the previous stream.
        let media = await open();
        xhr(provider + '/live/user/pass/11.m3u8');
        xhr(provider + '/hls/user/pass/11/index.m3u8');
        URL.revokeObjectURL(media.url);
        await detach(media);
        await open();
        xhr(provider + '/hls/user/pass/11/index.m3u8');
        out.closedRecovery = last();
        // hls.js recoverMediaError as it runs: revoke, drop the source and attach a
        // new MediaSource to the same element in one go; the old sourceclose comes after.
        media = await open();
        xhr(provider + '/live/user/pass/14.m3u8');
        xhr(provider + '/hls/user/pass/14/index.m3u8');
        {
            const closed = new Promise((resolve) => media.ms.addEventListener('sourceclose', resolve, { once: true }));
            URL.revokeObjectURL(media.url);
            media.video.removeAttribute('src');
            media.video.load();
            const ms = new MediaSource();
            const opened = new Promise((resolve) => ms.addEventListener('sourceopen', resolve, { once: true }));
            media.video.src = URL.createObjectURL(ms);
            await Promise.all([closed, opened]);
        }
        xhr(provider + '/hls/user/pass/14/index.m3u8');
        out.syncRecovery = last();
        // The player is torn down; "Copy stream URL" on an item that never played.
        media = await open();
        xhr(provider + '/live/user/pass/12.m3u8');
        await detach(media);
        await navigator.clipboard.writeText(provider + '/movie/user/pass/13.mkv').catch(() => null);
        out.copyAfterTeardown = last();
        return out;
    }, PROVIDER);
    const expect = (key, url, label) => check(tracked[key] === PROVIDER + url, label + ': ' + tracked[key]);
    expect('hls', '/live/user/pass/7.m3u8', 'HLS: the playlist, not a variant or a segment');
    expect('hlsRecovered', '/live/user/pass/7.m3u8', 'HLS error recovery keeps the playlist');
    expect('afterCopy', '/live/user/pass/7.m3u8', 'a copied URL does not replace the playing stream');
    expect('dash', '/dash/user/pass/9.mpd', 'DASH through fetch: the manifest, not a segment');
    expect('dashAfterCopy', '/dash/user/pass/9.mpd', 'a copied URL does not replace the playing DASH stream');
    expect('dashReset', '/dash/user/pass/9.mpd', 'a DASH MediaSource reset keeps the manifest');
    expect('dashRefreshed', '/dash/user/pass/9.mpd', 'and so does the manifest refresh after it');
    expect('ts', '/live/user/pass/8.ts', 'the next channel replaces the previous stream');
    expect('bare', '/user/pass/10', 'a stream URL without an extension is still the stream');
    expect('dashBare', '/c/7?format=mpd', 'a DASH manifest URL without an extension is the stream');
    check(tracked.rtmp === 'rtmp://cam.test/live/key', 'an rtmp stream is the stream: ' + tracked.rtmp);
    check(tracked.udp === 'udp://@239.0.0.1:1234', 'a multicast udp stream keeps its @: ' + tracked.udp);
    check(tracked.google === 'https://storage.googleapis.com/bucket/live/index.m3u8', 'a stream on a Google host is the stream: ' + tracked.google);
    expect('closedRecovery', '/live/user/pass/11.m3u8', 'recovery after the old source closed keeps the playlist');
    expect('syncRecovery', '/live/user/pass/14.m3u8', 'hls.js recovery (re-attach before the old source closes) keeps the playlist');
    expect('copyAfterTeardown', '/movie/user/pass/13.mkv', 'once the player is gone, a copied URL is the stream');
}
await page.evaluate(async (provider) => {
    await navigator.clipboard.writeText(provider + '/live/synthetic-account/synthetic-bridge-secret/42.ts');
    window.__tvShell.openExternal();
}, PROVIDER);
check(bridgeLogs.some((message) => message.includes('bridge.onUrlCopied')) &&
    bridgeLogs.some((message) => message.includes('bridge.openExternal')) &&
    bridgeLogs.every((message) => !/https?:\/\/|synthetic-bridge-secret/.test(message)),
    'browser-emulation bridge logs retain method names without stream URLs or credentials');
console.log('9. under the Android bridge: the screen follows playback, error codes, detached players');
{
    // A second page with a recording stand-in for the Android bridge (window.TvShell).
    const bridged = await context.newPage();
    await bridged.addInitScript(() => {
        window.__calls = [];
        // These checks cover the page player's own prompts; movies going straight to the built-in
        // player is checked in 9b.
        try { localStorage.setItem('native-movies', 'off'); } catch (e) { /* ignore */ }
        window.TvShell = { postMessage: (data) => { window.__calls.push(JSON.parse(data).map(String).join(' ')); } };
    });
    await bridged.goto(URL_, { waitUntil: 'networkidle' });
    await bridged.waitForTimeout(1500);
    check(await bridged.evaluate(() => window.__calls.some((c) => c.startsWith('onReady '))), 'onReady reaches the bridge');
    const r = await bridged.evaluate(async (provider) => {
        const out = {};
        const wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
        const since = () => { const n = window.__calls.length; return () => window.__calls.slice(n); };
        const video = document.createElement('video');
        video.muted = true;
        video.src = provider + '/movie/user/pass/clip.webm';
        document.body.appendChild(video);
        // (a) the screen stays on while something really plays, and only then
        let recent = since();
        await video.play().catch(() => null);
        await wait(400);
        out.playing = recent();
        recent = since();
        video.pause();
        await wait(150);
        out.paused = recent();
        // (b) a dropped connection does not offer the external player, a format it cannot play does
        recent = since();
        Object.defineProperty(video, 'error', { configurable: true, get: () => ({ code: 2 }) });
        video.dispatchEvent(new Event('error'));
        await wait(600);
        out.networkError = recent();
        recent = since();
        Object.defineProperty(video, 'error', { configurable: true, get: () => ({ code: 4 }) });
        video.dispatchEvent(new Event('error'));
        await wait(600);
        out.formatError = recent();
        // (c) the player of a page the user left is not what the remote controls
        video.dispatchEvent(new Event('play')); // the layer remembers the element
        out.attached = window.__tvShell.media('pause');
        video.remove();
        out.detached = window.__tvShell.media('playpause');
        // (d) leaving a page while it plays: the element is removed first, then pauses
        const leaving = document.createElement('video');
        leaving.muted = true;
        leaving.loop = true;
        leaving.src = provider + '/movie/user/pass/clip.webm';
        const wrapper = document.createElement('div');
        wrapper.appendChild(leaving);
        document.body.appendChild(wrapper);
        recent = since();
        await leaving.play().catch(() => null);
        await wait(400);
        out.leavingPlaying = recent();
        recent = since();
        wrapper.remove(); // Chromium pauses a removed media element; its events no longer reach the document
        await wait(400);
        out.leavingRemoved = recent();
        const engineVideo = document.createElement('video');
        const source = new MediaSource();
        const opened = new Promise((resolve) => source.addEventListener('sourceopen', resolve, { once: true }));
        engineVideo.src = URL.createObjectURL(source);
        document.body.appendChild(engineVideo);
        await opened;
        const request = new XMLHttpRequest();
        request.open('GET', provider + '/live/synthetic-account/synthetic-secret/unsupported.m3u8');
        const diagnostic = document.createElement('section');
        recent = since();
        document.body.appendChild(diagnostic);
        const issue = (code) => diagnostic.dispatchEvent(new CustomEvent('iptvnator:playback-issue', { bubbles: true, detail: { code } }));
        issue('network-error');
        await wait(150);
        out.engineNetworkError = recent();
        issue('unsupported-codec');
        await wait(150);
        out.engineFormatError = recent().filter((call) => call.startsWith('onPlaybackError '));
        out.engineNativeErrorAbsent = engineVideo.error === null;
        issue('unsupported-codec');
        await wait(150);
        out.engineDuplicateError = recent().filter((call) => call.startsWith('onPlaybackError '));
        engineVideo.dispatchEvent(new Event('loadstart'));
        issue('unsupported-codec');
        await wait(150);
        out.engineInsertedError = recent().filter((call) => call.startsWith('onPlaybackError '));
        diagnostic.remove();
        engineVideo.removeAttribute('src');
        engineVideo.load();
        engineVideo.remove();
        // A decode error may outlive the element or the load attempt that raised it.
        const failedVideo = (name) => {
            const element = document.createElement('video');
            Object.defineProperty(element, 'currentSrc', { configurable: true, value: provider + '/movie/synthetic-account/synthetic-secret/' + name + '.mp4' });
            Object.defineProperty(element, 'error', { value: { code: 4 } });
            document.body.appendChild(element);
            element.dispatchEvent(new Event('loadstart'));
            return element;
        };
        const oldPlayer = failedVideo('old');
        recent = since();
        oldPlayer.dispatchEvent(new Event('error'));
        oldPlayer.remove();
        const nextPlayer = failedVideo('replacement');
        await wait(600);
        out.removedPlayerError = recent();
        recent = since();
        nextPlayer.dispatchEvent(new Event('error'));
        nextPlayer.dispatchEvent(new Event('loadstart')); // same URL, fresh attempt
        await wait(600);
        out.retriedPlayerError = recent();
        recent = since();
        nextPlayer.dispatchEvent(new Event('error'));
        Object.defineProperty(nextPlayer, 'currentSrc', { value: provider + '/movie/synthetic-account/synthetic-secret/changed.mp4' });
        await wait(600);
        out.changedPlayerError = recent();
        recent = since();
        nextPlayer.dispatchEvent(new Event('error'));
        await wait(600);
        out.currentPlayerError = recent();
        nextPlayer.remove();
        const backgroundMedia = document.createElement('audio');
        let pauseCalls = 0;
        backgroundMedia.pause = () => { pauseCalls++; };
        document.body.appendChild(backgroundMedia);
        window.__tvShell.setForeground(false);
        out.backgroundPause = pauseCalls;
        backgroundMedia.dispatchEvent(new Event('play'));
        out.backgroundRetry = pauseCalls;
        window.__tvShell.setForeground(true);
        backgroundMedia.dispatchEvent(new Event('play'));
        out.foregroundPlay = pauseCalls;
        backgroundMedia.remove();
        return out;
    }, PROVIDER);
    check(r.playing.includes('setKeepScreenOn true'), 'playback keeps the screen on: ' + r.playing.join(' | '));
    check(r.paused.includes('setKeepScreenOn false'), 'pause lets the screen sleep again: ' + r.paused.join(' | '));
    check(!r.networkError.some((c) => c.startsWith('onPlaybackError')), 'a network error (code 2) does not offer the external player');
    check(r.formatError.some((c) => c.startsWith('onPlaybackError') && c.endsWith(' 4')), 'a format error (code 4) does: ' + r.formatError.join(' | '));
    check(r.attached === true && r.detached === false, 'a detached player is no longer the media the remote controls');
    check(r.leavingPlaying.includes('setKeepScreenOn true') && r.leavingRemoved.includes('setKeepScreenOn false'),
        'leaving a playing page lets the screen sleep: ' + r.leavingPlaying.join(' | ') + ' then ' + r.leavingRemoved.join(' | '));
    check(!r.engineNetworkError.some((call) => call.startsWith('onPlaybackError ')),
        'engine-level network errors do not offer the external player');
    check(r.engineNativeErrorAbsent && r.engineFormatError.length === 1 && r.engineFormatError[0].endsWith(' 4'),
        'an engine codec failure offers the external player without a native media error');
    check(r.engineDuplicateError.length === 1, 'the same engine failure offers the external player once');
    check(r.engineInsertedError.length === 2, 'a new load attempt can offer one prompt even when its codec diagnostic is unchanged');
    check(!r.removedPlayerError.some((call) => call.startsWith('onPlaybackError ')), 'a removed player cannot offer recovery for its replacement');
    check(!r.retriedPlayerError.some((call) => call.startsWith('onPlaybackError ')), 'a fresh attempt of the same source discards the previous delayed error');
    check(!r.changedPlayerError.some((call) => call.startsWith('onPlaybackError ')), 'changing source before loadstart also discards the old error');
    check(r.currentPlayerError.filter((call) => call.startsWith('onPlaybackError ')).length === 1, 'a current unrecovered decode error still offers one recovery prompt');
    check(r.backgroundPause === 1, 'backgrounding pauses existing media');
    check(r.backgroundRetry === 2, 'backgrounding blocks a late playback retry');
    check(r.foregroundPlay === 2, 'returning to foreground permits explicit playback');
    const bridgeFailures = [];
    bridged.on('console', (message) => {
        if (message.text().startsWith('[tvshell]')) bridgeFailures.push(message.text());
    });
    await bridged.evaluate(async (provider) => {
        window.__tvShellDebug = true;
        await navigator.clipboard.writeText(provider + '/live/synthetic-account/synthetic-bridge-secret/42.ts');
        window.TvShell.postMessage = () => { throw new Error('synthetic-bridge-secret'); };
        window.__tvShell.openExternal();
    }, PROVIDER);
    check(bridgeFailures.some((message) => message.includes('bridge.openExternal failed')) &&
        bridgeFailures.every((message) => !message.includes('synthetic-bridge-secret')),
        'bridge failure logs omit exception text that can contain credentials');
    await bridged.close();
}

console.log('9a. five quick Menu presses show the guide diagnostics, even with no guide on screen');
{
    const m = await context.newPage();
    await m.addInitScript(() => { try { localStorage.removeItem('guide-stats'); } catch (e) { /* ignore */ } window.TvShell = { postMessage: () => {} }; });
    await m.goto(URL_, { waitUntil: 'networkidle' });
    await m.waitForTimeout(1200);
    const shown = await m.evaluate(async () => {
        for (let i = 0; i < 5; i++) window.__tvShell.menu();
        await new Promise((r) => setTimeout(r, 1500));
        return [...document.querySelectorAll('div[aria-hidden="true"]')].map((d) => d.textContent).find((t) => /page memory/.test(t)) || '';
    });
    check(/page memory/.test(shown) && /guide on this device/.test(shown), 'the diagnostics box shows the guide state: ' + shown.split('\n').slice(0, 3).join(' | '));
    await m.evaluate(() => { window.__tvToggleStats(); try { localStorage.setItem('guide-stats', 'off'); } catch (e) { /* ignore */ } });
    await m.close();
}

console.log('9c. the built-in player may freeze the page\'s timers: closing it after a while still saves the movie');
{
    const slept = await context.newPage();
    await slept.addInitScript(() => {
        try { localStorage.removeItem('native-movies'); localStorage.removeItem('native-history'); } catch (e) { /* ignore */ }
        window.TvShell = { postMessage: () => {} };
    });
    await slept.goto(URL_ + '/', { waitUntil: 'domcontentloaded' });
    await slept.waitForTimeout(1500);
    const seen = await slept.evaluate(async (provider) => {
        const heard = [];
        document.addEventListener('tvshell:native-playing', (e) => heard.push(e.detail.url));
        const v = document.createElement('video');
        v.muted = true;
        v.src = provider + '/movie/user/pass/clip.webm';
        document.body.appendChild(v);
        await v.play().catch(() => null);
        await new Promise((r) => setTimeout(r, 500));
        const early = heard.length;
        window.__tvNativeClosed(0); // closed after under a second: not a viewing
        const tooShort = heard.length;
        const real = Date.now;
        Date.now = () => real() + 6000; // the clock moved on while the timers slept
        window.__tvNativeClosed(0);
        Date.now = real;
        return { early, tooShort, heard: heard.slice() };
    }, PROVIDER);
    check(seen.early === 0 && seen.tooShort === 0 && seen.heard.length === 1,
        'announced when the built-in player closes after a few seconds, not after under one: ' + JSON.stringify(seen));
    await slept.close();
}

console.log('9b. under the Android bridge: movies and episodes go straight to the built-in player');
{
    const movie = await context.newPage();
    await movie.addInitScript(() => {
        window.__calls = [];
        // Pages of one context share localStorage: undo the switch section 9 set.
        try { localStorage.removeItem('native-movies'); } catch (e) { /* ignore */ }
        window.TvShell = { postMessage: (data) => { window.__calls.push(JSON.parse(data).map(String).join(' ')); } };
    });
    await movie.goto(URL_, { waitUntil: 'networkidle' });
    await movie.waitForTimeout(1500);
    const r = await movie.evaluate(async (provider) => {
        const wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
        const out = {};
        const calls = () => window.__calls.filter((c) => /^(onSilentPlayback|onPlaybackError) /.test(c)).map((c) => c.split(' ')[0]);
        const v = document.createElement('video');
        v.muted = true;
        v.src = provider + '/movie/user/pass/clip.webm';
        document.body.appendChild(v);
        window.__nativePlaying = [];
        document.addEventListener('tvshell:native-playing', (e) => window.__nativePlaying.push(e.detail.url));
        await v.play().catch(() => null);
        await wait(600);
        out.movie = calls();
        out.confirmedEarly = window.__nativePlaying.length;
        await wait(3400);
        out.confirmed = window.__nativePlaying.slice();
        // A format error on a movie opens the built-in player instead of asking.
        const w = document.createElement('video');
        w.src = provider + '/series/user/pass/9.mkv';
        document.body.appendChild(w);
        window.__calls.length = 0;
        Object.defineProperty(w, 'error', { configurable: true, get: () => ({ code: 4 }) });
        w.dispatchEvent(new Event('play'));
        w.dispatchEvent(new Event('error'));
        await wait(1200);
        out.episode = calls();
        // Live TV keeps the prompt. (Movie players that were handed off have released their stream; clear them.)
        document.querySelectorAll('video').forEach((v) => v.remove());
        const l = document.createElement('video');
        l.src = provider + '/live/user/pass/7.m3u8';
        document.body.appendChild(l);
        window.__calls.length = 0;
        Object.defineProperty(l, 'error', { configurable: true, get: () => ({ code: 4 }) });
        l.dispatchEvent(new Event('play'));
        l.dispatchEvent(new Event('error'));
        await wait(1200);
        out.live = calls();
        // The older live form has no /live/ and no file extension: still live.
        document.querySelectorAll('video').forEach((v) => v.remove());
        const b = document.createElement('video');
        b.src = provider + '/user/pass/7';
        document.body.appendChild(b);
        window.__calls.length = 0;
        Object.defineProperty(b, 'error', { configurable: true, get: () => ({ code: 4 }) });
        b.dispatchEvent(new Event('play'));
        b.dispatchEvent(new Event('error'));
        await wait(1200);
        out.bare = calls();
        // hls.js gives the page video a blob: address; the built-in player must get the real stream.
        document.querySelectorAll('video').forEach((v) => v.remove());
        const h = document.createElement('video');
        h.src = URL.createObjectURL(new Blob(['x'], { type: 'video/mp4' }));
        document.body.appendChild(h);
        window.__calls.length = 0;
        const xr = new XMLHttpRequest();
        xr.open('GET', provider + '/live/user/pass/21.m3u8');
        xr.send();
        await wait(300);
        h.dispatchEvent(new Event('play'));
        await wait(800);
        out.blobCalls = window.__calls.filter((c) => /^onSilentPlayback /.test(c));
        return out;
    }, PROVIDER);
    check(r.blobCalls.length === 1 && !/blob:/.test(r.blobCalls[0]) && /\/live\/user\/pass\/21\.m3u8/.test(r.blobCalls[0]),
        'a blob: page source hands the real stream URL to the built-in player: ' + r.blobCalls.join(' | '));
    check(r.confirmedEarly === 0 && r.confirmed.length === 1 && /\/movie\/user\/pass\/clip\.webm/.test(r.confirmed[0]),
        'the page is told the built-in player is playing (so "recently viewed" is saved) after a few seconds: ' + r.confirmedEarly + ' / ' + r.confirmed.join(','));
    check(r.movie.join(',') === 'onSilentPlayback', 'a movie goes to the built-in player when it starts: ' + r.movie.join(','));
    check(r.episode.join(',').startsWith('onSilentPlayback') && !r.episode.join(',').includes('onPlaybackError'),
        'a format error on an episode opens the built-in player, not the prompt: ' + r.episode.join(','));
    check(r.live.join(',') === 'onSilentPlayback', 'live TV goes to the built-in player: ' + r.live.join(','));
    check(r.bare.join(',') === 'onSilentPlayback', 'a live stream without /live/ or a file extension goes there too: ' + r.bare.join(','));
    const cover = await movie.evaluate(() => {
        const had = !!document.querySelector('[data-tvshell-cover]');
        window.__tvNativeClosed();
        return [had, !!document.querySelector('[data-tvshell-cover]')];
    });
    check(cover[0] === true && cover[1] === false, 'a handed-off movie hides the page player under a cover until the built-in player closes: ' + cover.join(','));
    await movie.close();
}
console.log('9b2. native-live off: live TV keeps the page player and its prompt');
{
    const off = await context.newPage();
    await off.addInitScript(() => {
        window.__calls = [];
        try { localStorage.removeItem('native-movies'); localStorage.setItem('native-live', 'off'); } catch (e) { /* ignore */ }
        window.TvShell = { postMessage: (data) => { window.__calls.push(JSON.parse(data).map(String).join(' ')); } };
    });
    await off.goto(URL_, { waitUntil: 'networkidle' });
    await off.waitForTimeout(1500);
    const calls = await off.evaluate(async (provider) => {
        const wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
        const l = document.createElement('video');
        l.src = provider + '/live/user/pass/7.m3u8';
        document.body.appendChild(l);
        window.__calls.length = 0;
        Object.defineProperty(l, 'error', { configurable: true, get: () => ({ code: 4 }) });
        l.dispatchEvent(new Event('play'));
        l.dispatchEvent(new Event('error'));
        await wait(1200);
        return window.__calls.filter((c) => /^(onSilentPlayback|onPlaybackError) /.test(c)).map((c) => c.split(' ')[0]);
    }, PROVIDER);
    check(calls.join(',') === 'onPlaybackError', 'with native-live off, live TV keeps the prompt: ' + calls.join(','));
    await off.evaluate(() => { try { localStorage.removeItem('native-live'); } catch (e) { /* ignore */ } });
    await off.close();
}
console.log('9c. remote reaches an error screen\'s buttons and a list row\'s menu');
{
    const p = await context.newPage();
    await p.addInitScript(() => { try { localStorage.setItem('native-movies', 'off'); } catch (e) { /* ignore */ } });
    await p.goto(URL_, { waitUntil: 'networkidle' });
    await p.waitForTimeout(1500);
    await p.evaluate(() => {
        document.body.innerHTML = `
          <header style="position:fixed;left:300px;top:60px"><button id="sort">Sort</button></header>
          <nav style="position:fixed;left:0;top:100px"><a href="#a" id="rail1">Rail 1</a><br><a href="#b" id="rail2">Rail 2</a></nav>
          <main tabindex="-1" style="position:fixed;left:600px;top:400px">
            <button id="retry">Retry</button>
          </main>`;
    });
    await p.focus('#sort');
    await p.keyboard.press('ArrowDown');
    await p.waitForTimeout(300);
    const first = await p.evaluate(() => document.activeElement.id);
    check(first === 'retry', 'Down from the header reaches the error screen\'s Retry, not a rail icon: ' + first);

    await p.evaluate(() => {
        window.__menuClicks = 0;
        document.body.innerHTML = `
          <div style="position:fixed;left:100px;top:100px">
            <input id="combo" role="combobox" aria-expanded="true" aria-activedescendant="row1" value="">
            <div role="option" id="row1">Playlist <span aria-hidden="true" aria-haspopup="menu" style="display:inline-block;width:30px;height:30px" id="more">more</span></div>
          </div>`;
        document.getElementById('more').addEventListener('click', () => { window.__menuClicks++; });
    });
    await p.focus('#combo');
    await p.evaluate(() => window.__tvShell.menu()); // what the remote's Menu key calls
    await p.waitForTimeout(200);
    const clicks = await p.evaluate(() => window.__menuClicks);
    check(clicks === 1, 'Menu on the list field opens the active row\'s menu: ' + clicks);
    await p.close();
}

console.log('9d. a details screen opens on Play, and chips and "and more" are not stops');
{
    const p = await context.newPage();
    await p.addInitScript(() => { try { localStorage.setItem('native-movies', 'off'); } catch (e) { /* ignore */ } });
    await p.goto(URL_, { waitUntil: 'networkidle' });
    await p.waitForTimeout(1500);
    await p.evaluate(() => {
        (document.activeElement || document.body).blur();
        document.body.innerHTML = `
          <nav style="position:fixed;left:0;top:0"><a href="#dash" id="dash">Dashboard</a></nav>
          <main style="position:fixed;left:300px;top:200px">
            <span class="meta-chip"><button class="meta-chip__facet" id="year">2026</button></span><br>
            <button class="play-btn" id="play">Play</button>
            <button class="play-btn play-btn--secondary" id="trailer">Trailer</button><br>
            <span>Starring A</span><button class="credits__more" id="more">and more</button><br>
            <button id="fav">Favourite</button>
          </main>`;
    });
    await p.evaluate(() => window.__tvShell.back()); // nothing to close: falls back to placing focus
    await p.waitForTimeout(600);
    const start = await p.evaluate(() => document.activeElement.id);
    check(start === 'play', 'focus lands on Play, not the nearest rail button: ' + start);
    await p.keyboard.press('ArrowUp');
    await p.waitForTimeout(250);
    const up = await p.evaluate(() => document.activeElement.id);
    check(up !== 'year', 'the year chip is not a stop: ' + up);
    await p.focus('#fav');
    await p.keyboard.press('ArrowUp');
    await p.waitForTimeout(250);
    const upMore = await p.evaluate(() => document.activeElement.id);
    check(upMore !== 'more', 'the "and more" link is not a stop: ' + upMore);
    await p.close();
}

console.log('9e. a Refresh button sits beside the add button in the top bar');
{
    const p = await context.newPage();
    await p.addInitScript(() => { try { localStorage.setItem('native-movies', 'off'); } catch (e) { /* ignore */ } });
    await p.goto(URL_, { waitUntil: 'networkidle' });
    await p.waitForTimeout(1500);
    await p.evaluate(() => {
        document.body.innerHTML = `
          <div class="header-actions header-actions--leading" style="position:fixed;left:400px;top:20px">
            <button class="shortcuts-trigger" id="kbd"><mat-icon>keyboard</mat-icon></button>
            <button id="add" aria-label="Add playlist"><mat-icon>add</mat-icon></button>
          </div>`;
    });
    await p.waitForTimeout(1600);
    const info = await p.evaluate(() => {
        const b = document.querySelectorAll('[data-tvshell-refresh]');
        const add = document.getElementById('add');
        return { count: b.length, after: add.nextElementSibling === b[0], icon: b[0] && b[0].querySelector('mat-icon').textContent, label: b[0] && b[0].getAttribute('aria-label') };
    });
    check(info.count === 1 && info.after && info.icon === 'sync', 'one Refresh button follows the add button: ' + JSON.stringify(info));
    await p.focus('#add');
    await p.keyboard.press('ArrowRight');
    await p.waitForTimeout(250);
    const reached = await p.evaluate(() => document.activeElement.hasAttribute('data-tvshell-refresh'));
    check(reached, 'Right from the add button reaches Refresh');
    await p.close();
}

console.log('9f. focus moves to Play when it appears after a page change');
{
    const p = await context.newPage();
    await p.addInitScript(() => { try { localStorage.setItem('native-movies', 'off'); } catch (e) { /* ignore */ } });
    await p.goto(URL_, { waitUntil: 'networkidle' });
    await p.waitForTimeout(1500);
    await p.evaluate(() => {
        document.body.innerHTML = `
          <nav style="position:fixed;left:0;top:0"><a href="#dash" id="dash">Dashboard</a></nav>
          <main style="position:fixed;left:300px;top:200px"><button id="card">Card</button></main>`;
        document.getElementById('card').focus();
    });
    await p.evaluate(() => {
        history.pushState({}, '', '#detail');
        document.getElementById('card').remove();
        setTimeout(() => {
            document.querySelector('main').innerHTML = '<button class="play-btn" id="play">Play</button>';
        }, 900);
    });
    await p.waitForTimeout(2000);
    const id = await p.evaluate(() => document.activeElement.id);
    check(id === 'play', 'focus ends on Play although it appears after the page changed: ' + id);
    await p.close();
}

console.log('9g. a Back button on the details screen presses the top bar Back');
{
    const p = await context.newPage();
    await p.addInitScript(() => { try { localStorage.setItem('native-movies', 'off'); } catch (e) { /* ignore */ } });
    await p.goto(URL_, { waitUntil: 'networkidle' });
    await p.waitForTimeout(1500);
    await p.evaluate(() => {
        window.__topBack = 0;
        document.body.innerHTML = `
          <button data-test-id="workspace-header-back" id="top">Top back</button>
          <app-portal-detail-shell style="display:block;position:fixed;left:200px;top:100px;width:600px;height:300px">
            <div class="shell__hero"><div class="shell__hero-inner"><button class="play-btn" id="play">Play</button></div></div>
          </app-portal-detail-shell>`;
        document.getElementById('top').addEventListener('click', () => { window.__topBack++; });
    });
    await p.waitForTimeout(1600);
    const found = await p.evaluate(() => document.querySelectorAll('[data-tvshell-page-back]').length);
    check(found === 1, 'one in-page Back button appears: ' + found);
    await p.click('[data-tvshell-page-back]');
    const presses = await p.evaluate(() => window.__topBack);
    check(presses === 1, 'it presses the top bar Back: ' + presses);
    await p.evaluate(() => document.querySelector('app-portal-detail-shell').remove());
    await p.waitForTimeout(1600);
    check(await p.evaluate(() => document.querySelectorAll('[data-tvshell-page-back]').length) === 0, 'it goes away with the details screen');
    await p.close();
}

console.log('9h. a details screen hides the category list');
{
    const p = await context.newPage();
    await p.addInitScript(() => { try { localStorage.setItem('native-movies', 'off'); } catch (e) { /* ignore */ } });
    await p.goto(URL_, { waitUntil: 'networkidle' });
    await p.waitForTimeout(1500);
    await p.evaluate(() => {
        document.body.innerHTML = `
          <div class="workspace-body" style="display:grid;grid-template-columns:auto minmax(0,1fr)">
            <app-workspace-shell-context-sidebar id="cats"><button>Action</button></app-workspace-shell-context-sidebar>
            <div class="workspace-content-frame"><main id="content"></main></div>
          </div>`;
    });
    await p.waitForTimeout(600);
    const shown = () => p.evaluate(() => getComputedStyle(document.getElementById('cats')).display !== 'none');
    check(await shown(), 'categories show on a list screen');
    await p.evaluate(() => { document.getElementById('content').innerHTML = '<app-portal-detail-shell></app-portal-detail-shell>'; });
    await p.waitForTimeout(600);
    check(!(await shown()), 'categories are hidden on a details screen');
    await p.evaluate(() => { document.getElementById('content').innerHTML = ''; });
    await p.waitForTimeout(600);
    check(await shown(), 'categories come back after the details screen closes');
    await p.close();
}

console.log('9i. Back from a details screen returns to the card that opened it');
{
    const p = await context.newPage();
    await p.addInitScript(() => { try { localStorage.setItem('native-movies', 'off'); } catch (e) { /* ignore */ } });
    await p.goto(URL_, { waitUntil: 'networkidle' });
    await p.waitForTimeout(1500);
    await p.evaluate(() => {
        window.__cards = () => '<button id="c1">Movie One</button><button id="c2">Movie Two</button><button id="c3">Movie Three</button>';
        document.body.innerHTML = `
          <nav style="position:fixed;left:0;top:0"><a href="#dash" id="dash">Dashboard</a></nav>
          <main id="content" style="position:fixed;left:200px;top:100px">${window.__cards()}</main>`;
        document.getElementById('c2').focus();
    });
    await p.evaluate(() => {
        history.pushState({}, '', '#detail');
        document.getElementById('content').innerHTML = '<app-portal-detail-shell><button class="play-btn" id="play">Play</button></app-portal-detail-shell>';
    });
    await p.waitForTimeout(800);
    await p.evaluate(() => {
        history.back();
        setTimeout(() => { document.getElementById('content').innerHTML = window.__cards(); }, 500);
    });
    await p.waitForTimeout(2200);
    const id = await p.evaluate(() => document.activeElement.id);
    check(id === 'c2', 'focus returns to the card that was opened: ' + id);
    await p.close();
}

console.log('9j. player controls: the volume slider is no stop; OK on the speaker enters volume mode');
{
    const p = await context.newPage();
    await p.addInitScript(() => { try { localStorage.setItem('native-movies', 'off'); } catch (e) { /* ignore */ } });
    await p.goto(URL_, { waitUntil: 'networkidle' });
    await p.waitForTimeout(1500);
    await p.evaluate(() => {
        document.body.innerHTML = `
          <div class="player-controls__bar" style="position:fixed;left:50px;top:300px;display:flex;gap:30px;align-items:center">
            <div class="player-controls__volume" style="display:flex">
              <button id="mute">Speaker</button>
              <input id="vol" class="player-controls__slider player-controls__slider--volume" type="range" min="0" max="1" step="0.01" value="0.5" style="width:120px">
            </div>
            <button id="play">Play</button>
            <button id="full">Fullscreen</button>
          </div>`;
        window.__muteClicks = 0;
        document.getElementById('mute').addEventListener('click', () => { window.__muteClicks++; });
    });
    await p.focus('#mute');
    await p.keyboard.press('ArrowRight');
    await p.waitForTimeout(250);
    check(await p.evaluate(() => document.activeElement.id) === 'play', 'Right from the speaker skips the slider and reaches Play');
    await p.keyboard.press('ArrowRight');
    await p.waitForTimeout(250);
    check(await p.evaluate(() => document.activeElement.id) === 'full', 'Right again reaches Fullscreen');
    await p.focus('#mute');
    await p.keyboard.press('Enter');
    await p.waitForTimeout(150);
    await p.keyboard.press('ArrowRight');
    await p.keyboard.press('ArrowRight');
    await p.waitForTimeout(150);
    const vol = await p.evaluate(() => ({ v: Number(document.getElementById('vol').value), a: document.activeElement.id, m: window.__muteClicks }));
    check(Math.abs(vol.v - 0.6) < 0.001 && vol.a === 'mute' && vol.m === 0, 'OK on the speaker, then arrows, change the volume without muting: ' + JSON.stringify(vol));
    await p.keyboard.press('Enter');
    await p.waitForTimeout(100);
    const afterOk = await p.evaluate(() => ({ m: window.__muteClicks, v: Number(document.getElementById('vol').value) }));
    check(afterOk.m === 1, 'OK inside volume mode mutes: ' + JSON.stringify(afterOk));
    await p.keyboard.press('ArrowRight');
    await p.waitForTimeout(100);
    check(Math.abs(Number(await p.evaluate(() => document.getElementById('vol').value)) - 0.65) < 0.001, 'arrows still change the volume after muting');
    await p.keyboard.press('Escape');
    await p.keyboard.press('ArrowRight');
    await p.waitForTimeout(250);
    check(await p.evaluate(() => document.activeElement.id) === 'play', 'Back (Escape) leaves volume mode, and the arrows move focus again');
    await p.close();
}

console.log('10. D-pad robustness: queued repeats, snack bars, animated rails');
{
    const r = await page.evaluate(() => {
        const out = {};
        const host = document.createElement('div');
        host.innerHTML = '<div id="tvt-scroller" style="position:fixed;left:0;top:0;width:300px;height:120px;overflow:auto;scroll-behavior:smooth;background:#000;z-index:99999">'
            + Array.from({ length: 12 }, (_, i) => '<button id="tvt-b' + i + '" style="display:block;height:40px;width:200px">row ' + i + '</button>').join('') + '</div>'
            + '<div class="cdk-overlay-container"><div class="cdk-overlay-pane" style="position:fixed;right:0;bottom:0;z-index:99999"><div class="mat-mdc-snack-bar-container"><button id="tvt-close">Close</button></div></div></div>';
        document.body.appendChild(host);
        const scroller = document.getElementById('tvt-scroller');
        const press = (age) => {
            const ev = new KeyboardEvent('keydown', { key: 'ArrowDown', code: 'ArrowDown', bubbles: true, cancelable: true });
            if (age) Object.defineProperty(ev, 'timeStamp', { value: performance.now() - age });
            document.activeElement.dispatchEvent(ev);
        };
        const release = () => document.activeElement.dispatchEvent(new KeyboardEvent('keyup', { key: 'ArrowDown', code: 'ArrowDown', bubbles: true }));
        document.getElementById('tvt-b0').focus();
        press(0);
        out.afterFresh = document.activeElement.id;
        press(500); // 500 ms old, right after the previous one: a repeat that sat in the queue
        out.afterQueued = document.activeElement.id;
        release();
        press(500); // just as late, but released in between: a second press, kept
        out.afterReleased = document.activeElement.id;
        for (let i = 0; i < 3; i++) {
            release(); // three taps: a held key would wait for each move to be drawn
            press(0);
        }
        release();
        out.focusedRow = document.activeElement.id;
        out.scrollTop = scroller.scrollTop; // read at once: the scroll must not be animated
        document.getElementById('tvt-close').focus();
        out.scope = window.__tvShell.state().scope;
        host.remove();
        return out;
    });
    // A held key moves once per drawn frame: a repeat that comes before the move is on screen is
    // dropped, the next one after the frame moves again.
    const held = await page.evaluate(async () => {
        const host = document.createElement('div');
        host.innerHTML = '<div style="position:fixed;left:0;top:0;width:300px;height:400px;overflow:auto;background:#000;z-index:99999">'
            + Array.from({ length: 8 }, (_, i) => '<button id="tvt-h' + i + '" style="display:block;height:40px;width:200px">held ' + i + '</button>').join('') + '</div>';
        document.body.appendChild(host);
        await new Promise((resolve) => setTimeout(resolve, 300)); // clear of the previous arrow
        const repeat = () => document.activeElement.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', code: 'ArrowDown', bubbles: true, cancelable: true }));
        const frame = () => new Promise((resolve) => requestAnimationFrame(() => setTimeout(resolve, 0)));
        document.getElementById('tvt-h0').focus();
        const out = {};
        repeat();
        out.first = document.activeElement.id;
        repeat(); // same frame: the move above is not drawn yet
        out.sameFrame = document.activeElement.id;
        await frame();
        repeat();
        out.nextFrame = document.activeElement.id;
        document.activeElement.dispatchEvent(new KeyboardEvent('keyup', { key: 'ArrowDown', code: 'ArrowDown', bubbles: true }));
        host.remove();
        return out;
    });
    // The next row a list already rendered past the bottom edge is the next stop, at once: the list
    // moves by about a row, not by a page followed by a second look 60 ms later.
    const reach = await page.evaluate(async () => {
        const pane = document.createElement('div');
        pane.className = 'cdk-overlay-pane'; // its own scope: the app's buttons are not candidates
        pane.style.cssText = 'position:fixed;left:0;top:10px;z-index:99999';
        pane.innerHTML = '<div id="tvt-reach" style="width:300px;height:710px;overflow:auto;background:#000">'
            + Array.from({ length: 20 }, (_, i) => '<button id="tvt-n' + i + '" style="display:block;height:52px;width:200px;margin-bottom:20px">row ' + i + '</button>').join('') + '</div>';
        document.body.appendChild(pane);
        await new Promise((resolve) => setTimeout(resolve, 300)); // clear of the previous arrow
        const list = document.getElementById('tvt-reach');
        document.getElementById('tvt-n9').focus(); // its bottom at 710; the next row starts past the window
        const below = document.getElementById('tvt-n10').getBoundingClientRect().top;
        document.activeElement.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', code: 'ArrowDown', bubbles: true, cancelable: true }));
        const out = { below, focused: document.activeElement.id, scrolled: list.scrollTop, page: list.clientHeight }; // read at once
        document.activeElement.dispatchEvent(new KeyboardEvent('keyup', { key: 'ArrowDown', code: 'ArrowDown', bubbles: true }));
        await new Promise((resolve) => setTimeout(resolve, 150)); // let a second look run before the list goes
        pane.remove();
        return out;
    });
    // With nothing to land on, a page that ends in text scrolls by most of a page, while a virtual
    // list whose rendered rows ran out scrolls one row; and two repeats on the picture before its
    // controls come back move the focus once, not twice.
    const fallback = await page.evaluate(async () => {
        const settle = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
        const key = (type) => document.activeElement.dispatchEvent(new KeyboardEvent(type, { key: 'ArrowDown', code: 'ArrowDown', bubbles: true, cancelable: true }));
        const mount = (html) => {
            const pane = document.createElement('div');
            pane.className = 'cdk-overlay-pane'; // its own scope: the app's buttons are not candidates
            pane.style.cssText = 'position:fixed;left:0;top:0;z-index:99999';
            pane.innerHTML = html;
            document.body.appendChild(pane);
            return pane;
        };
        const scrollAfterDown = async (html, scrollerId, buttonId) => {
            const pane = mount(html);
            await settle(300); // clear of the previous arrow
            document.getElementById(buttonId).focus();
            key('keydown');
            const scroller = document.getElementById(scrollerId);
            const out = { scrolled: scroller.scrollTop, page: scroller.clientHeight }; // read at once
            key('keyup');
            await settle(150); // let the second look run before the scroller goes
            pane.remove();
            return out;
        };
        const text = await scrollAfterDown('<div id="tvt-text" style="width:400px;height:600px;overflow:auto;background:#000;color:#fff">'
            + '<button id="tvt-t0" style="display:block;height:40px;width:200px">only button</button><p style="height:3000px">text</p></div>', 'tvt-text', 'tvt-t0');
        const virtual = await scrollAfterDown('<cdk-virtual-scroll-viewport id="tvt-v" style="display:block;width:400px;height:600px;overflow:auto;background:#000">'
            + '<button id="tvt-v0" style="display:block;height:52px;width:200px">row</button><div style="height:3000px"></div></cdk-virtual-scroll-viewport>', 'tvt-v', 'tvt-v0');
        const pane = mount('<div class="tvt-player" style="position:relative;width:640px;height:480px;background:#000">'
            + '<video id="tvt-vid" tabindex="0" style="width:640px;height:300px;display:block"></video>'
            + '<div id="tvt-controls" style="display:none"><button id="tvt-c1" style="display:block;height:40px">c1</button><button id="tvt-c2" style="display:block;height:40px">c2</button></div></div>');
        const controls = document.getElementById('tvt-controls');
        pane.querySelector('.tvt-player').addEventListener('pointermove', () => setTimeout(() => { controls.style.display = 'block'; }, 80));
        await settle(300);
        document.getElementById('tvt-vid').focus();
        key('keydown');
        await settle(50);
        key('keydown'); // held: a repeat 50 ms later, still on the picture
        key('keyup');
        await settle(400);
        const fromPicture = document.activeElement.id;
        pane.remove();
        return { text, virtual, fromPicture };
    });
    // A rail with nothing on screen to land on: only the layer's own scroll moves it, and at once.
    const railScroll = await page.evaluate(async () => {
        const pane = document.createElement('div');
        pane.className = 'cdk-overlay-pane'; // its own scope: the app's buttons are not candidates
        pane.style.cssText = 'position:fixed;left:0;top:0;z-index:99999';
        pane.innerHTML = '<div id="tvt-rail" style="display:flex;width:300px;height:60px;overflow-x:auto;scroll-behavior:smooth;background:#000">'
            + '<button id="tvt-r0" style="flex:none;width:200px">first</button><div style="flex:none;width:2000px"></div>'
            + '<button id="tvt-r1" style="flex:none;width:200px">past the edge</button></div>';
        document.body.appendChild(pane);
        await new Promise((resolve) => setTimeout(resolve, 300)); // clear of the previous arrow
        document.getElementById('tvt-r0').focus();
        document.activeElement.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowRight', code: 'ArrowRight', bubbles: true, cancelable: true }));
        const scrolled = document.getElementById('tvt-rail').scrollLeft; // read at once: never animated
        await new Promise((resolve) => setTimeout(resolve, 150)); // let move()'s retry run before the rail goes
        pane.remove();
        return scrolled;
    });
    check(r.afterFresh === 'tvt-b1', 'a fresh arrow moves the focus: ' + r.afterFresh);
    check(r.afterQueued === 'tvt-b1', 'a queued repeat right after it is dropped: ' + r.afterQueued);
    check(r.afterReleased === 'tvt-b2', 'a second press after a keyup is kept even when late: ' + r.afterReleased);
    check(r.focusedRow === 'tvt-b5' && r.scrollTop > 0, 'a smooth-scroll rail scrolls at once (row ' + r.focusedRow + ', scrollTop ' + r.scrollTop + ')');
    check(held.first === 'tvt-h1' && held.sameFrame === 'tvt-h1', 'a held key waits for the move to be drawn: ' + held.first + ', ' + held.sameFrame);
    check(held.nextFrame === 'tvt-h2', 'the next repeat after the frame moves again: ' + held.nextFrame);
    check(reach.below > 720 && reach.focused === 'tvt-n10' && reach.scrolled > 0 && reach.scrolled < reach.page * 0.3,
        'the next row past the bottom edge is the next stop, one row down: ' + reach.focused + ', scrollTop ' + reach.scrolled);
    check(fallback.text.scrolled > fallback.text.page * 0.5, 'a page that ends in text scrolls by most of a page: scrollTop ' + fallback.text.scrolled);
    check(fallback.virtual.scrolled >= 1 && fallback.virtual.scrolled <= fallback.virtual.page * 0.3,
        'a virtual list with no row left past the fold scrolls one row: scrollTop ' + fallback.virtual.scrolled);
    check(fallback.fromPicture === 'tvt-c1', 'two repeats on the picture move the focus once: ' + fallback.fromPicture);
    check(r.scope === 'document', 'a snack bar does not become the navigation scope: ' + r.scope);
    check(railScroll > 0, 'a smooth rail with nothing on screen to land on scrolls at once: scrollLeft ' + railScroll);
}
console.log('11. OK toggles native checkbox and radio controls once without submitting');
await page.evaluate(() => {
    document.body.innerHTML = `<form id="tv-checkbox-form">
        <label><input id="tv-checkbox" type="checkbox">Synthetic option</label>
        <input id="tv-radio-a" type="radio" name="synthetic-choice" checked>
        <input id="tv-radio-b" type="radio" name="synthetic-choice">
        <button id="tv-after-radio" type="button" style="display:block">Synthetic next action</button>
    </form>`;
    window.tvControlEvents = { changes: 0, submits: 0 };
    document.querySelector('#tv-checkbox').addEventListener('change', () => window.tvControlEvents.changes++);
    document.querySelector('form').addEventListener('submit', (event) => {
        event.preventDefault();
        window.tvControlEvents.submits++;
    });
    document.querySelector('#tv-checkbox').focus();
});
await page.keyboard.press('Enter');
check(await page.locator('#tv-checkbox').isChecked(), 'OK selects a native checkbox');
await page.keyboard.press('Enter');
check(!(await page.locator('#tv-checkbox').isChecked()), 'OK clears a native checkbox');
check(await page.evaluate(() => window.tvControlEvents.changes === 2 && window.tvControlEvents.submits === 0),
    'one change per OK press and no form submission');
await page.locator('#tv-radio-b').focus();
await page.keyboard.press('Enter');
check(await page.locator('#tv-radio-b').isChecked() && !(await page.locator('#tv-radio-a').isChecked()),
    'OK selects a radio option and clears its peer');
await page.keyboard.press('ArrowDown');
check(await page.locator('#tv-after-radio').evaluate((button) => button === document.activeElement),
    'Down leaves a native radio group instead of trapping the remote');
check(await page.locator('#tv-radio-b').isChecked(), 'leaving the radio group keeps its selection');
console.log('12. visible trailer frames receive remote focus; hidden embeds stay excluded');
await page.evaluate(() => {
    document.body.innerHTML = `<div class="cdk-overlay-pane" style="position:fixed;left:0;top:0;width:640px;height:500px;flex-direction:column">
        <button id="synthetic-trailer-close" style="display:block;width:150px;height:40px">Close synthetic trailer</button>
        <iframe id="synthetic-trailer" title="Synthetic trailer" style="display:block;width:600px;height:400px"></iframe>
        <iframe id="synthetic-background" title="Synthetic background embed" hidden style="display:block;position:absolute;top:60px;left:0;width:600px;height:40px"></iframe>
    </div>`;
    const frame = document.querySelector('#synthetic-trailer');
    window.syntheticFrameArrows = 0;
    frame.contentDocument.addEventListener('keydown', (event) => {
        if (event.key === 'ArrowRight') window.syntheticFrameArrows += 1;
    });
    document.querySelector('#synthetic-trailer-close').focus();
});
await key('ArrowDown');
check(await page.locator('#synthetic-trailer').evaluate((frame) => frame === document.activeElement),
    'Down enters the visible trailer frame');
await key('ArrowRight');
check(await page.evaluate(() => window.syntheticFrameArrows === 1),
    'keys inside the frame reach its player document');
await page.locator('#synthetic-trailer-close').focus();
await key('ArrowDown');
check(await page.evaluate(() => document.querySelector('#synthetic-background').getBoundingClientRect().width > 0 &&
    document.activeElement.id === 'synthetic-trailer'),
    'hidden background frames stay excluded even when CSS gives them visible geometry');
console.log('13. transparent playback-position inputs retain remote navigation and seeking');
await page.evaluate(() => {
    document.body.innerHTML = `<div class="cdk-overlay-pane" style="position:fixed;left:0;top:0;width:640px;height:240px;flex-direction:column">
        <button id="synthetic-before-seek" style="width:150px;height:40px">Synthetic control</button>
        <app-player-timeline>
            <div class="player-controls__timeline-bar" style="position:relative;width:600px;height:28px;margin-top:30px">
                <div class="player-controls__timeline-track" aria-hidden="true" style="width:600px;height:6px;background:#888"></div>
                <input id="synthetic-seek" class="player-controls__slider--timeline" type="range" min="0" max="100" value="50" style="position:absolute;inset:0;width:100%;height:100%;opacity:0">
            </div>
        </app-player-timeline>
    </div>`;
    document.querySelector('#synthetic-before-seek').focus();
});
await key('ArrowDown');
check(await page.locator('#synthetic-seek').evaluate((input) => document.activeElement === input),
    'Down reaches the transparent playback-position input');
check(await page.locator('.player-controls__timeline-track').evaluate((track) =>
    track.classList.contains('tv-focus') && getComputedStyle(track).outlineStyle === 'solid'),
    'the visible timeline track receives the remote focus ring');
await key('ArrowRight');
check(await page.locator('#synthetic-seek').inputValue() === '51', 'Right seeks through the native range input');
console.log('14. structural dashboard cards delegate remote focus to their links');
await page.evaluate(() => {
    document.body.innerHTML = `<div class="cdk-overlay-pane" style="position:fixed;left:0;top:0;width:640px;height:400px;flex-direction:column">
        <button id="synthetic-before-card" style="width:150px;height:40px">Synthetic control</button>
        <div id="synthetic-card" class="rail__card" role="listitem" style="width:200px;height:200px;margin-top:20px">
            <a id="synthetic-card-link" href="#synthetic-title" style="display:block;width:100%;height:100%">Synthetic title</a>
        </div>
    </div>`;
    window.syntheticCardActivations = 0;
    document.querySelector('#synthetic-card-link').addEventListener('click', (event) => {
        event.preventDefault(); window.syntheticCardActivations += 1;
    });
    document.querySelector('#synthetic-before-card').focus();
});
await key('ArrowDown');
check(await page.locator('#synthetic-card-link').evaluate((link) => document.activeElement === link),
    'Down selects the dashboard link rather than its structural list-item wrapper');
await key('Enter');
check(await page.evaluate(() => window.syntheticCardActivations === 1), 'OK activates the dashboard link once');
await page.evaluate(() => {
    const card = document.querySelector('#synthetic-card');
    card.setAttribute('tabindex', '-1');
    card.focus();
});
await key('ArrowDown');
check(await page.locator('#synthetic-card-link').evaluate((link) => document.activeElement === link),
    'a programmatic landing on a structural card enters its actionable child');
console.log('15. player-loading rollback precedes the first Angular render');
const buildDir = join(dirname(fileURLToPath(import.meta.url)), '../../dist/apps/web');
const selectors = ['app-art-player', 'app-vjs-player', 'app-html-video-player'];
const engineChunks = readdirSync(buildDir).filter((name) => {
    if (!name.endsWith('.js')) return false;
    const code = readFileSync(join(buildDir, name), 'utf8');
    return selectors.some((selector) => new RegExp('selectors:\\s*\\[\\[\\s*["\'`]' + selector + '["\'`]').test(code));
});
check(engineChunks.length > 0, 'the built PWA contains discoverable web-player engine chunks');
for (const eager of [false, true]) {
    const startupContext = await browser.newContext({ serviceWorkers: 'block' });
    await startupContext.addInitScript((eager) => {
        if (eager) localStorage.setItem('iptvnator.eagerPlayerLoading', '1');
        const observer = new MutationObserver(() => {
            if (document.querySelector('app-root')?.childElementCount) {
                window.__syntheticFirstRender = performance.now();
                observer.disconnect();
            }
        });
        observer.observe(document, { childList: true, subtree: true });
    }, eager);
    const startupPage = await startupContext.newPage();
    await startupPage.goto(URL_, { waitUntil: 'networkidle' });
    await startupPage.waitForFunction(() => window.__syntheticFirstRender > 0);
    const loaded = await startupPage.evaluate(() => performance.getEntriesByType('resource')
        .filter((entry) => entry.responseEnd > 0 && entry.responseEnd <= window.__syntheticFirstRender)
        .map((entry) => new URL(entry.name).pathname.split('/').pop()));
    check(eager ? engineChunks.every((name) => loaded.includes(name)) : engineChunks.every((name) => !loaded.includes(name)),
        eager ? 'rollback loads every engine before Angular renders' : 'default startup renders before loading the engines');
    await startupContext.close();
}
console.log('16. backup export availability matches the runtime');
for (const shell of [true, false]) {
    for (const colorScheme of ['light', 'dark']) {
        const backupContext = await browser.newContext({ serviceWorkers: 'block', colorScheme });
        if (!shell) await backupContext.route('**/tvshell/tv.js', (route) => route.fulfill({ contentType: 'text/javascript', body: '' }));
        const backupPage = await backupContext.newPage();
        await backupPage.goto(URL_ + '/workspace/settings/backup', { waitUntil: 'networkidle' });
        const section = backupPage.locator('app-settings-backup-section');
        const importButton = section.getByRole('button', { name: 'Import', exact: true });
        await importButton.waitFor({ state: 'visible' });
        check(await importButton.isEnabled(), `${shell ? 'TV shell' : 'browser'} ${colorScheme} keeps backup import available`);
        const exportButton = section.getByRole('button', { name: 'Export', exact: true });
        check((await exportButton.count()) === (shell ? 0 : 1), `${shell ? 'TV shell hides unsupported export' : 'browser retains export'} in ${colorScheme}`);
        if (!shell) {
            const pendingDownload = backupPage.waitForEvent('download');
            await exportButton.click();
            const download = await pendingDownload;
            const path = await download.path();
            check(await download.failure() === null && JSON.parse(readFileSync(path, 'utf8')).kind === 'iptvnator-playlist-backup',
                `browser ${colorScheme} export writes a valid backup file`);
        }
        await backupPage.screenshot({ path: join(SHOTS, `backup-${shell ? 'tv' : 'browser'}-${colorScheme}.png`), fullPage: true });
        await backupContext.close();
    }
}
console.log('17. fullscreen navigation excludes background controls and preserves nested overlays');
await page.evaluate(() => {
    document.body.innerHTML = `<button id="synthetic-fullscreen-enter" style="position:fixed;left:10px;top:10px;z-index:10">Open synthetic player</button>
        <div id="synthetic-fullscreen" style="position:fixed;inset:0;background:#111">
            <video id="synthetic-fullscreen-video" tabindex="0" style="position:absolute;left:100px;top:100px;width:320px;height:180px"></video>
            <button id="synthetic-fullscreen-control" style="position:absolute;left:240px;top:600px">Synthetic player action</button>
        </div>
        <button id="synthetic-fullscreen-behind" style="position:fixed;left:240px;top:240px">Synthetic background action</button>`;
    document.querySelector('#synthetic-fullscreen-enter').onclick = async () => {
        await document.querySelector('#synthetic-fullscreen').requestFullscreen();
        document.querySelector('video').focus();
    };
});
await page.locator('#synthetic-fullscreen-enter').click({ force: true });
await page.waitForFunction(() => document.fullscreenElement?.id === 'synthetic-fullscreen');
await key('ArrowDown');
check(await page.evaluate(() => document.activeElement.id === 'synthetic-fullscreen-control'),
    'Down from the fullscreen picture reaches a visible player control');
check(await page.evaluate(() => Array.from(document.querySelectorAll('.tv-focus')).every((element) => document.fullscreenElement.contains(element))),
    'fullscreen focus feedback stays inside the visible fullscreen owner');
const sliderMoves = await page.evaluate(() => {
    const slider = document.createElement('input');
    slider.type = 'range';
    slider.max = '1';
    slider.step = '0.25';
    slider.value = '0.75';
    document.fullscreenElement.append(slider);
    slider.focus();
    const moves = [];
    for (const name of ['input', 'change']) {
        slider.addEventListener(name, () => moves.push([name, slider.value]));
    }
    const forward = (key) => {
        window.__tvShell.key('keydown', key);
        window.__tvShell.key('keyup', key);
    };
    forward('ArrowRight');
    forward('ArrowRight'); // already at max
    slider.addEventListener('keydown', (event) => event.preventDefault(), { once: true });
    forward('ArrowLeft'); // the page handled this press
    forward('ArrowLeft');
    slider.step = 'any';
    slider.dir = 'rtl';
    slider.value = '0.5';
    forward('ArrowRight');
    slider.remove();
    return moves;
});
check(JSON.stringify(sliderMoves) === JSON.stringify([
    ['input', '1'], ['change', '1'],
    ['input', '0.75'], ['change', '0.75'],
    ['input', '0.49'], ['change', '0.49'],
]),
    'forwarded fullscreen arrows move the range by its step and emit events only for unhandled changes');
const search = page.locator('#synthetic-fullscreen-search');
await page.evaluate(() => {
    const input = document.createElement('input');
    input.id = 'synthetic-fullscreen-search';
    input.type = 'search';
    input.value = 'test';
    document.fullscreenElement.append(input);
    input.focus();
    input.setSelectionRange(2, 2);
});
check(await page.evaluate(() => ['keydown', 'keyup'].every((type) => !window.__tvShell.key(type, 'ArrowLeft'))),
    'fullscreen search leaves caret movement to the native key');
await key('ArrowLeft');
check(await search.evaluate((input) => input.selectionStart === 1), 'the native key moves the search caret');
await search.evaluate((input) => input.remove());
await page.evaluate(() => {
    document.querySelector('#synthetic-fullscreen').insertAdjacentHTML('beforeend',
        `<div class="cdk-overlay-backdrop cdk-overlay-backdrop-showing"></div>
         <div class="cdk-overlay-pane" id="synthetic-fullscreen-menu" style="position:absolute;left:240px;top:350px">
             <div role="menu"><button id="synthetic-fullscreen-menu-action">Synthetic menu action</button></div>
         </div>`);
    document.body.insertAdjacentHTML('beforeend',
        `<div id="synthetic-background-menu" class="cdk-overlay-pane" style="position:fixed;left:240px;top:300px">
             <div role="menu"><button>Synthetic hidden menu action</button></div>
         </div>`);
    document.querySelector('video').focus();
});
await key('ArrowDown');
check(await page.evaluate(() => document.activeElement.id === 'synthetic-fullscreen-menu-action'),
    'fullscreen navigation honors its nested menu and ignores an outside overlay');
await page.evaluate(() => {
    const control = document.querySelector('#synthetic-fullscreen-control');
    control.focus();
    control.blur();
    document.querySelector('#synthetic-fullscreen-menu').remove();
    document.querySelector('.cdk-overlay-backdrop').remove();
    document.querySelector('#synthetic-background-menu').remove();
});
await page.waitForFunction(() => document.activeElement.id === 'synthetic-fullscreen-video', null, { timeout: 2000 });
await page.evaluate(async () => {
    await document.exitFullscreen();
    document.querySelector('video').focus();
});
await key('ArrowDown');
check(await page.evaluate(() => document.activeElement.id === 'synthetic-fullscreen-behind'),
    'leaving fullscreen restores navigation to the surrounding document');
await page.evaluate(() => {
    const frame = document.createElement('iframe');
    frame.id = 'synthetic-fullscreen-frame';
    document.body.append(frame);
});
await page.locator('#synthetic-fullscreen-frame').evaluate(async (frame) => {
    await frame.requestFullscreen();
    frame.focus();
});
check(await page.evaluate(() => ['ArrowRight', 'Enter'].every((key) =>
    ['keydown', 'keyup'].every((type) => !window.__tvShell.key(type, key)))),
    'a fullscreen trailer frame keeps native arrows and OK');
await page.evaluate(() => document.exitFullscreen());
console.log('18. HTML5 video without native controls is reachable from the channel row and controls');
await page.evaluate(() => {
    document.body.innerHTML = `<div class="channel-list-item" style="position:absolute;left:20px;top:100px;width:320px">
        <button id="synthetic-channel" class="channel-content" style="width:160px">Synthetic channel</button>
        <button id="synthetic-favorite">Synthetic favorite</button>
    </div>
    <button style="position:absolute;left:345px;top:100px">Unrelated action</button>
    <div class="html-video-player-shell" style="position:absolute;left:380px;top:70px;width:400px;height:250px">
        <video id="synthetic-html5-video" style="width:100%;height:100%"></video>
        <div class="player-controls__bar" style="position:absolute;bottom:10px;left:30px">
            <button id="synthetic-dock-action">Synthetic player action</button>
        </div>
    </div>`;
    document.querySelector('#synthetic-channel').focus();
});
await key('ArrowRight');
check(await page.evaluate(() => document.activeElement.id === 'synthetic-favorite'),
    'Right keeps the channel favorite reachable with the D-pad');
await key('ArrowRight');
check(await page.evaluate(() => document.activeElement.id === 'synthetic-html5-video'),
    'Right from the row action reaches the HTML5 picture instead of an unrelated button');
await page.evaluate(() => {
    document.querySelector('#synthetic-dock-action').focus();
    document.querySelector('#synthetic-html5-video').removeAttribute('tabindex');
});
await key('ArrowUp');
check(await page.evaluate(() => document.activeElement.id === 'synthetic-html5-video'),
    'Up from the controls returns to the HTML5 picture before it has a tabindex');
await page.evaluate(() => {
    const video = document.querySelector('#synthetic-html5-video');
    Object.defineProperty(video, 'duration', { value: Infinity });
    document.querySelector('.player-controls__bar').insertAdjacentHTML('beforeend',
        '<input type="range" class="player-controls__slider--timeline" max="120">');
    window.__rewindPresses = 0;
    video.addEventListener('keydown', (event) => {
        if (event.key === 'ArrowLeft') window.__rewindPresses++;
    });
    video.focus();
});
await key('ArrowLeft');
check(await page.evaluate(() => window.__rewindPresses === 1 && document.activeElement.id === 'synthetic-html5-video'),
    'Left reaches the player shortcut for raw-TS VOD with an infinite element duration');
await page.evaluate(() => {
    const video = document.querySelector('#synthetic-html5-video');
    const vendor = document.createElement('div');
    vendor.className = 'video-js';
    vendor.player = { duration: () => 120 };
    document.querySelector('.player-controls__slider--timeline').remove();
    video.before(vendor);
    vendor.append(video);
    video.focus();
});
await key('ArrowLeft');
check(await page.evaluate(() => window.__rewindPresses === 2 && document.activeElement.id === 'synthetic-html5-video'),
    'Left reaches legacy Video.js shortcuts when the engine reports a finite duration');
await page.evaluate(() => {
    document.querySelector('.video-js').player.duration = () => Infinity;
    document.querySelector('.channel-list-item').classList.add('active');
    document.querySelector('#synthetic-html5-video').focus();
});
await key('ArrowLeft');
check(await page.evaluate(() => document.activeElement.id === 'synthetic-channel'),
    'Left still returns from a live Video.js stream to the playing channel');
console.log('19. under the Android bridge: a text field reached with the D-pad keeps the keyboard closed until OK');
{
    const tvPage = await context.newPage();
    await tvPage.addInitScript(() => {
        window.__calls = [];
        window.TvShell = { postMessage: (data) => { window.__calls.push(JSON.parse(data).map(String).join(' ')); } };
    });
    await tvPage.goto(URL_, { waitUntil: 'networkidle' });
    await tvPage.waitForFunction(() => window.__tvShell);
    await tvPage.evaluate(() => {
        document.body.innerHTML = `<button id="tv-before-field" type="button" style="display:block">Synthetic action</button>
            <form id="tv-form"><input id="tv-text-field" type="text" style="display:block"></form>
            <button id="tv-after-field" type="button" style="display:block">Synthetic next action</button>`;
        window.__submissions = 0;
        document.querySelector('#tv-form').addEventListener('submit', (event) => {
            event.preventDefault();
            window.__submissions++;
        });
        document.querySelector('#tv-before-field').focus();
        window.__calls.length = 0;
    });
    const field = tvPage.locator('#tv-text-field');
    const keyboardRequests = () => tvPage.evaluate(() => window.__calls.filter((call) => call.startsWith('showKeyboard')).length);
    const press = async (k) => {
        await tvPage.keyboard.press(k);
        await tvPage.waitForTimeout(150);
    };
    await press('ArrowDown');
    check(await field.evaluate((input) => input === document.activeElement && input.readOnly),
        'D-pad focus holds a text field read-only, so the soft keyboard stays closed');
    check(await keyboardRequests() === 0, 'reaching a text field does not ask the shell for the keyboard');
    await press('Enter');
    check(await field.evaluate((input) => input === document.activeElement && !input.readOnly),
        'OK makes the held field editable and keeps its focus');
    check(await keyboardRequests() === 1, 'OK asks the shell for the keyboard once');
    check(await tvPage.evaluate(() => window.__submissions === 0), 'the first OK does not submit the form');
    await press('Enter');
    check(await tvPage.evaluate(() => window.__submissions === 1), 'the next Enter can submit the form');
    const requestsBeforeHardwareEdits = await keyboardRequests();
    await press('ArrowDown');
    check(await tvPage.evaluate(() => document.activeElement.id === 'tv-after-field' &&
        !document.querySelector('#tv-text-field').readOnly && !document.querySelector('#tv-text-field').hasAttribute('data-tv-keyboard-held')),
        'leaving the field restores it');
    await press('ArrowUp');
    check(await field.evaluate((input) => input === document.activeElement && input.readOnly), 'returning with the D-pad holds the field again');
    await tvPage.keyboard.type('ab');
    check(await field.inputValue() === 'ab' && !(await field.evaluate((input) => input.readOnly)),
        'typing on a hardware keyboard goes straight into a held field');
    for (const [key, caret, expected] of [['Backspace', 2, 'a'], ['Delete', 0, 'b']]) {
        await press('ArrowDown');
        await press('ArrowUp');
        await field.evaluate((input, position) => {
            input.value = 'ab';
            input.setSelectionRange(position, position);
        }, caret);
        await press(key);
        check(await field.inputValue() === expected, `${key} edits a held field without an initial OK`);
    }
    await press('ArrowDown');
    await press('ArrowUp');
    await context.grantPermissions(['clipboard-read', 'clipboard-write'], { origin: new URL(URL_).origin });
    await tvPage.evaluate(() => navigator.clipboard.writeText('synthetic paste'));
    await field.evaluate((input) => input.select());
    await press('ControlOrMeta+v');
    check(await field.inputValue() === 'synthetic paste', 'a paste shortcut edits a held field without an initial OK');
    await press('ArrowDown');
    await press('ArrowUp');
    await field.evaluate((input) => {
        input.select();
        input.dispatchEvent(new KeyboardEvent('keydown', {
            key: '@', ctrlKey: true, altKey: true, modifierAltGraph: true, bubbles: true,
        }));
    });
    await tvPage.keyboard.insertText('@');
    check(await field.inputValue() === '@', 'AltGr can type the first character into a held field');
    check(await keyboardRequests() === requestsBeforeHardwareEdits, 'hardware edits do not request the on-screen keyboard');
    await tvPage.close();
}
console.log('12. Live TV opens as a programme guide (TV guide mode)');
{
    await page.evaluate(() => { try { localStorage.setItem('tv-guide', 'on'); localStorage.setItem('epg-guide:only-with-epg', '0'); } catch (e) { /* ignore */ } });
    await page.goto(URL_, { waitUntil: 'networkidle' });
    await page.waitForTimeout(1500);
    const live = await reach(/\[Live/i, ['ArrowLeft', 'ArrowDown']);
    console.log('  focused:', live);
    await key('Enter');
    await page.waitForTimeout(3000);
    const first = await page.evaluate(() => ({
        guide: !!document.querySelector('.epg-guide-host'),
        categories: document.querySelectorAll('button.category-item').length,
    }));
    check(!first.guide && first.categories > 0, 'Live TV starts at the categories, not the guide: ' + JSON.stringify(first));
    await page.evaluate(() => document.querySelector('button.category-item')?.click());
    await page.waitForTimeout(3500);
    await snap('tv-guide');
    const guide = await page.evaluate(() => ({
        host: !!document.querySelector('.epg-guide-host'),
        rows: document.querySelectorAll('.epg-guide-row').length,
        action: !!document.querySelector('[data-test-id="xtream-epg-guide"]'),
        shell: document.documentElement.classList.contains('tv-shell'),
        hiddenPlayer: !!document.querySelector('.tv-guide-player-hidden') || !document.querySelector('app-web-player-view'),
    }));
    console.log('  guide:', JSON.stringify(guide));
    check(guide.host, 'Live TV opens the programme guide by itself');
    await page.waitForTimeout(1200);
    const openFocus = await page.evaluate(() => {
        const a = document.activeElement;
        return { ok: !!a?.closest?.('.epg-guide-row'), tag: a?.tagName, cls: String(a?.className).slice(0, 60), rows: document.querySelectorAll('.epg-guide-row__channel').length };
    });
    check(openFocus.ok, 'a freshly opened guide already has the focus on a channel, so OK works without pressing Right first: ' + JSON.stringify(openFocus));
    const toggle = await page.evaluate(() => {
        const box = document.querySelector('.guide-toolbar__toggle input')?.getBoundingClientRect();
        return box ? [Math.round(box.width), Math.round(box.height)] : null;
    });
    const epgOn = await page.evaluate(() => !!document.querySelector('.guide-toolbar__toggle input')?.checked);
    check(!epgOn, 'the "Only with EPG" toggle starts off in the TV app, so every channel is listed');
    check(toggle && toggle[0] > 10 && toggle[1] > 10, 'the "Only with EPG" toggle is big enough for the remote to focus: ' + JSON.stringify(toggle));
    check(guide.rows > 0, 'the guide lists channel rows: ' + guide.rows);
    {
        // What the scan found must survive leaving Live TV and coming back (the guide screen is built again).
        await page.waitForTimeout(6000);
        const before = await page.evaluate(() => ({ c: window.__tvGuideCache?.(), s: window.__tvGuideStats?.() }));
        await page.evaluate(() => window.__tvShell.back()); // the remote's Back leaves the guide
        await page.waitForTimeout(1500);
        await page.evaluate(() => document.querySelector('button.category-item')?.click());
        await page.waitForTimeout(3500);
        const after = await page.evaluate(() => ({ c: window.__tvGuideCache?.(), s: window.__tvGuideStats?.() }));
        console.log('  [reentry] before ' + JSON.stringify(before) + ' after ' + JSON.stringify(after));
        check(before.c && after.c && before.c.cached > 0 && after.c.cached >= before.c.cached,
            'the programmes found for channels are still cached when Live TV is entered again: ' + (before.c && before.c.cached) + ' -> ' + (after.c && after.c.cached));
        // What the viewer sees: the loaded count must come back at once, not start again from the rows on screen.
        const loadedB = before.s && before.s.loaded, loadedA = after.s && after.s.loaded;
        console.log('  [reentry] loaded ' + loadedB + ' -> ' + loadedA);
        check(typeof loadedB === 'number' && typeof loadedA === 'number' && loadedA >= Math.min(loadedB, 1) && loadedA >= loadedB - 1,
            'the loaded-channel count is back after entering Live TV again: ' + loadedB + ' -> ' + loadedA);
    }
    // The "Only with EPG" switch must be reachable and usable with the remote's arrow keys and OK.
    {
        await page.evaluate(() => document.querySelector('.epg-guide-row__channel')?.focus());
        const onToggle = () => page.evaluate(() => !!(document.activeElement && document.activeElement.closest && document.activeElement.closest('.guide-toolbar__toggle')));
        const trail = [];
        let reached = false;
        await page.keyboard.press('ArrowUp');
        await page.waitForTimeout(250);
        trail.push('up:' + await page.evaluate(() => { const a = document.activeElement; return a ? (a.tagName + '.' + String(a.className).slice(0, 40) + '|' + (a.getAttribute('aria-label') || '')) : 'none'; }));
        for (let i = 0; i < 6 && !reached; i++) {
            await page.keyboard.press('ArrowLeft');
            await page.waitForTimeout(250);
            reached = await onToggle();
            trail.push(await page.evaluate(() => { const a = document.activeElement; return a ? (a.tagName + '.' + String(a.className).slice(0, 40)) : 'none'; }));
        }
        console.log('  [toggle] focus trail going up: ' + JSON.stringify(trail));
        check(reached, 'the remote can reach the "Only with EPG" switch (Up from the guide, then Left)');
        if (reached) {
            const before = await page.evaluate(() => document.querySelector('.guide-toolbar__toggle input').checked);
            await page.keyboard.press('Enter');
            await page.waitForTimeout(600);
            const after = await page.evaluate(() => document.querySelector('.guide-toolbar__toggle input').checked);
            check(before !== after, 'OK on the "Only with EPG" switch flips it: ' + before + ' -> ' + after);
            await page.keyboard.press('Enter');
            await page.waitForTimeout(600);
        }
        const dis = await page.evaluate(() => document.querySelector('.guide-toolbar__toggle input')?.disabled);
        check(dis === false, 'the "Only with EPG" switch is not disabled while the scan runs: ' + dis);
        await page.evaluate(() => document.querySelector('.epg-guide-row__channel')?.focus());
    }
    const widths = await page.evaluate(() => {
        const names = document.querySelectorAll('.epg-guide-row__name b');
        if (names[0]) names[0].textContent = 'USA A Very Long Channel Name That Goes On And On And On Forever';
        return [...document.querySelectorAll('.epg-guide-row__channel-cell')].map((el) => Math.round(el.getBoundingClientRect().width));
    });
    check(widths.length > 0 && new Set(widths).size === 1, 'every channel cell is the same width, even with a very long name: ' + JSON.stringify([...new Set(widths)]));
    const trimmed = await page.evaluate(() => ['.guide-toolbar__day', '.guide-toolbar__now', '.guide-toolbar__scope', '.guide-toolbar__input', '.now-playing__actions']
        .map((q) => [q, [...document.querySelectorAll(q)].filter((el) => el.getBoundingClientRect().width > 0).length]).filter((x) => x[1] > 0));
    check(trimmed.length === 0, 'the guide hides the day/Now/category row, the search boxes and the close/collapse buttons: ' + JSON.stringify(trimmed));
    // The corner preview only exists in the Android app: in a browser the guide is unchanged.
    const previewInfo = await page.evaluate(() => ({
        capable: window.__tvShell?.previewCapable?.(),
        box: !!document.querySelector('[data-tv-preview]'),
    }));
    check(previewInfo.capable === false && !previewInfo.box, 'no corner preview outside the Android app: ' + JSON.stringify(previewInfo));
    check(guide.hiddenPlayer, 'the page player is not shown in the guide');
    // The selection box and the guide's own selection stay on the same channel, and OK plays it.
    await page.evaluate(() => document.querySelectorAll('.epg-guide-row__channel')[1]?.focus());
    await page.waitForTimeout(300);
    for (let i = 0; i < 3; i++) await key('ArrowDown', 1, 250);
    const rowOf = () => page.evaluate(() => {
        const rows = [...document.querySelectorAll('.epg-guide-row')];
        const own = (el) => (el ? rows.indexOf(el.closest('.epg-guide-row')) : -1);
        return {
            box: own(document.activeElement),
            guide: own(document.querySelector('.epg-guide-row.is-focused')),
            playing: own(document.querySelector('.epg-guide-row.is-active')),
            name: document.activeElement?.closest('.epg-guide-row')?.querySelector('.epg-guide-row__name')?.textContent?.trim() || '',
        };
    });
    const moved = await rowOf();
    console.log('  after three Downs:', JSON.stringify(moved));
    check(moved.box >= 0 && moved.box === moved.guide, 'the selection box and the guide selection are on the same row: ' + JSON.stringify(moved));
    await key('Enter');
    await page.waitForTimeout(2000);
    const played = await rowOf();
    check(played.playing === moved.box, 'OK plays the channel under the selection box: ' + JSON.stringify([moved.box, played.playing]));
    // Coming back from the built-in player lands on the channel that was playing, not the first button.
    await page.evaluate(() => {
        const first = [...document.querySelectorAll('button')].find((b) => !b.closest('.epg-guide-row') && b.offsetParent);
        if (first) first.focus();
        window.__tvNativeClosed(0);
    });
    await page.waitForTimeout(1500);
    const back = await page.evaluate(() => {
        const a = document.activeElement;
        const row = a?.closest?.('.epg-guide-row');
        return { inRow: !!row, active: !!row?.classList.contains('is-active') };
    });
    check(back.inRow && back.active, 'returning from the built-in player puts the selection on the playing channel: ' + JSON.stringify(back));
    // OK on a programme that is not on now still plays that channel's current show.
    const future = await page.evaluate(() => {
        const rows = [...document.querySelectorAll('.epg-guide-row')];
        const block = document.querySelector('.epg-guide-row__block.is-future, .epg-guide-row__block.is-past');
        if (!block) return null;
        const row = rows.indexOf(block.closest('.epg-guide-row'));
        block.click();
        return row;
    });
    if (future === null) console.log('  (no past or future programmes in the test data; click test skipped)');
    else {
        await page.waitForTimeout(2000);
        const after = await rowOf();
        check(after.playing === future, 'OK on a past/future programme plays its channel: ' + JSON.stringify([future, after.playing]));
    }
    await page.evaluate(() => window.__tvShell.back()); // the remote's Back button
    await page.waitForTimeout(1500);
    const closed = await page.evaluate(() => ({
        guide: !!document.querySelector('.epg-guide-host'),
        oldList: !!document.querySelector('app-portal-channels-list'),
        categories: document.querySelectorAll('button.category-item').length,
    }));
    check(!closed.guide && !closed.oldList && closed.categories > 0,
        'closing the guide goes back to the categories, not the old channel list: ' + JSON.stringify(closed));
    // The provider's whole-guide file (xmltv.php): once the backend has read it, a category opens with
    // its programmes from that one file (the mock lists "Show N & more" for the first category).
    await page.waitForFunction(() => window.__tvGuideBulk?.().state === 'ready', null, { timeout: 20000 }).catch(() => { /* reported below */ });
    await page.evaluate(() => document.querySelector('button.category-item')?.click());
    await page.waitForTimeout(3500);
    const bulk = await page.evaluate(() => {
        const info = window.__tvGuideBulk?.() || {};
        return {
            state: info.state, kept: info.kept, absent: info.absent, channels: info.channels,
            blocks: [...document.querySelectorAll('.epg-guide-row__block')].filter((b) => /Show \d+ & more/.test(b.textContent || '')).length,
        };
    });
    check(bulk.state === 'ready' && bulk.kept > 0 && bulk.blocks > 0, 'programmes come from the whole-guide file: ' + JSON.stringify(bulk));
    check(bulk.kept >= 6 && bulk.absent === 0, 'a channel listed under another id in the file is matched by its name: ' + JSON.stringify(bulk));
    await page.evaluate(() => window.__tvShell.back());
    await page.waitForTimeout(1000);
    await page.evaluate(() => { try { localStorage.setItem('tv-guide', 'off'); } catch (e) { /* ignore */ } });
}
console.log('14. "Loading content" screen while the provider guide file is read');
{
    const portal = page.url().match(/\/workspace\/xtreams\/[^/?#]+/);
    if (!portal) {
        check(false, 'no account page to open for the loading screen: ' + page.url());
    } else {
        const loadingPage = await context.newPage();
        let polls = 0;
        await loadingPage.route('**/guide-status', (route) => {
            polls++;
            route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ state: polls < 6 ? 'building' : 'ready' }) });
        });
        await loadingPage.goto(URL_ + portal[0] + '/live', { waitUntil: 'domcontentloaded' });
        const shown = await loadingPage.waitForSelector('#tv-loading', { timeout: 20000 }).then(() => true, () => false);
        const look = shown ? await loadingPage.evaluate(() => ({
            label: (document.querySelector('#tv-loading').textContent || '').trim(),
            logo: !!document.querySelector('#tv-loading img'),
            ring: !!document.querySelector('#tv-loading .ring'),
        })) : null;
        check(shown && look.label === 'Loading content' && look.logo && look.ring,
            'the loading screen has the logo, a spinning ring and the words: ' + JSON.stringify(look));
        const gone = await loadingPage.waitForSelector('#tv-loading', { state: 'detached', timeout: 20000 }).then(() => true, () => false);
        check(gone, 'the loading screen goes away once the guide file is ready');
        await loadingPage.close();
    }
}
console.log('14b. "Loading content" stays past 45 seconds while the guide file is still being read');
{
    const portal = page.url().match(/\/workspace\/xtreams\/[^/?#]+/);
    if (portal) {
        const slowPage = await context.newPage();
        let ready = false;
        await slowPage.route('**/guide-status', (route) => {
            route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ state: ready ? 'ready' : 'building' }) });
        });
        await slowPage.goto(URL_ + portal[0] + '/live', { waitUntil: 'domcontentloaded' });
        await slowPage.waitForSelector('#tv-loading', { timeout: 20000 });
        const ring = () => slowPage.evaluate(() => { const r = document.querySelector('#tv-loading .ring'); if (!r) return null; const c = getComputedStyle(r); return { name: c.animationName, duration: c.animationDuration, state: c.animationPlayState }; });
        const normal = await ring();
        check(normal && normal.name === 'tv-loading-spin' && normal.state === 'running', 'the loading circle is animated: ' + JSON.stringify(normal));
        await slowPage.emulateMedia({ reducedMotion: 'reduce' });
        const reduced = await ring();
        check(reduced && reduced.name === 'tv-loading-spin' && reduced.state === 'running', 'it still turns with "reduce motion" on (slower): ' + JSON.stringify(reduced));
        await slowPage.emulateMedia({ reducedMotion: 'no-preference' });
        await slowPage.waitForTimeout(50000);
        const still = await slowPage.evaluate(() => ({ up: !!document.querySelector('#tv-loading'), hint: (document.querySelector('#tv-loading') || { textContent: '' }).textContent }));
        check(still.up && /Still loading the guide/.test(still.hint), 'after 50 seconds of a guide still building the screen is up and says so: ' + JSON.stringify(still));
        ready = true;
        const gone = await slowPage.waitForSelector('#tv-loading', { state: 'detached', timeout: 20000 }).then(() => true, () => false);
        check(gone, 'it goes away once the guide is ready');
        await slowPage.close();
    }
}
console.log('14c. The guide file starts when the account opens (not only when the guide screen does)');
{
    const portal = page.url().match(/\/workspace\/xtreams\/[^/?#]+/);
    if (portal) {
        const warmPage = await context.newPage();
        const asked = [];
        warmPage.on('request', (r) => { if (/xmltv_guide_start/.test(r.url()) || /xmltv_guide_start/.test(r.postData() || '')) asked.push(r.url().replace(/(username|password)=[^&]*/g, '$1=…')); });
        await warmPage.goto(URL_ + portal[0] + '/vod', { waitUntil: 'domcontentloaded' });
        await warmPage.waitForTimeout(9000);
        check(asked.length > 0, 'the guide start was asked for while on the Movies page: ' + asked.length + ' request(s)');
        await warmPage.close();
    }
}
console.log('15. side menu: a text under every icon');
{
    const railPage = await context.newPage();
    await railPage.goto(URL_ + '/workspace/sources', { waitUntil: 'networkidle' });
    await railPage.waitForFunction(() => window.__tvShell);
    await railPage.waitForTimeout(600);
    const rail = await railPage.evaluate(() => {
        const labels = [...document.querySelectorAll('.app-rail .rail-label')];
        const shown = labels.filter((l) => l.getBoundingClientRect().width > 0 && (l.textContent || '').trim().length > 0);
        const aside = document.querySelector('.app-rail');
        return { icons: document.querySelectorAll('.app-rail a').length, labelled: shown.length, texts: shown.map((l) => l.textContent.trim()), width: Math.round(aside ? aside.getBoundingClientRect().width : 0) };
    });
    check(rail.icons > 0 && rail.labelled === rail.icons && rail.width >= 80,
        'every side-menu icon has its text and the menu is wide enough: ' + JSON.stringify(rail));
    await railPage.close();
}
console.log('16. Settings: buffer size choice');
{
    const bufPage = await context.newPage();
    await bufPage.goto(URL_ + '/workspace/settings/playback', { waitUntil: 'networkidle' });
    await bufPage.waitForFunction(() => window.__tvShell);
    await bufPage.waitForTimeout(600);
    const select = bufPage.locator('[data-test-id="select-player-buffer"]');
    check((await select.count()) === 1, 'the Buffer choice is on the Playback settings page');
    if ((await select.count()) === 1) {
        await select.click();
        await bufPage.getByRole('option', { name: 'Large', exact: true }).click();
        await bufPage.waitForTimeout(300);
        const saved = await bufPage.evaluate(() => localStorage.getItem('player-buffer'));
        check(saved === 'large', 'choosing Large is saved: ' + saved);
    }
    await bufPage.evaluate(() => localStorage.setItem('buffer-setting', 'off'));
    await bufPage.reload({ waitUntil: 'networkidle' });
    await bufPage.waitForTimeout(600);
    check((await bufPage.locator('[data-test-id="select-player-buffer"]').count()) === 0, 'the kill switch hides the Buffer choice');
    await bufPage.evaluate(() => { localStorage.removeItem('buffer-setting'); localStorage.removeItem('player-buffer'); });
    await bufPage.close();
}
console.log('17. Settings: movie sound choice');
{
    const page = await context.newPage();
    await page.goto(URL_ + '/workspace/settings/playback', { waitUntil: 'networkidle' });
    await page.waitForFunction(() => window.__tvShell);
    await page.waitForTimeout(600);
    const select = page.locator('[data-test-id="select-movie-sound"]');
    check((await select.count()) === 1, 'the Movie sound choice is on the Playback settings page');
    if ((await select.count()) === 1) {
        await select.click();
        await page.getByRole('option', { name: 'Stereo', exact: true }).click();
        await page.waitForTimeout(300);
        const saved = await page.evaluate(() => localStorage.getItem('movie-sound'));
        check(saved === 'stereo', 'choosing Stereo is saved: ' + saved);
    }
    await page.evaluate(() => localStorage.removeItem('movie-sound'));
    await page.close();
}
console.log('13. TV sign-in: only a username and a password, on the built-in servers');
{
    // A fresh browser profile: no playlists yet, so the sources page offers the "Add" cards.
    const loginContext = await browser.newContext({ viewport: { width: 1280, height: 720 }, serviceWorkers: 'block' });
    const login = await loginContext.newPage();
    await login.goto(URL_ + '/workspace/sources', { waitUntil: 'networkidle' });
    await login.waitForFunction(() => window.__tvShell);
    await login.getByRole('button', { name: /Add M3U/i }).click();
    const dlg = login.locator('mat-dialog-container');
    await dlg.waitFor({ state: 'visible' });
    await login.waitForTimeout(500);
    const seen = await dlg.evaluate((el) => ({
        heading: (el.querySelector('h2, [mat-dialog-title], .app-dialog__title')?.textContent || '').trim(),
        fields: [...el.querySelectorAll('input:not([type=checkbox])')].map((i) => i.id || i.type),
        methodTiles: el.querySelectorAll('.apd-method').length,
        signIn: [...el.querySelectorAll('button')].some((b) => /^\s*Sign in\s*$/.test(b.textContent || '')),
    }));
    check(seen.fields.join() === 'username,password' && seen.methodTiles === 0 && seen.signIn,
        'the sign-in has just a username, a password and a Sign in button: ' + JSON.stringify(seen));
    // "Use my own server": unticked hides the server fields, ticked shows two blank ones.
    const ownBox = dlg.locator('[data-test-id="own-server-checkbox"] input');
    check(await ownBox.count() === 1 && await dlg.locator('#ownServerUrl').count() === 0,
        'the own-server box is there and the server fields are hidden');
    await ownBox.check();
    await login.waitForTimeout(300);
    check(await dlg.locator('#ownServerUrl').inputValue() === '' && await dlg.locator('#ownBackupServerUrl').count() === 1,
        'ticking the own-server box shows blank server fields');
    await ownBox.uncheck();
    await login.waitForTimeout(300);
    check(await dlg.locator('#ownServerUrl').count() === 0, 'unticking hides them again');
    await loginContext.close();
}
console.log(failures ? `${failures} check(s) failed` : 'all checks passed');
process.exitCode = failures ? 1 : 0;
console.log('17. Windows app: the mouse pointer stays visible (on the TV it is hidden)');
{
    const results = {};
    const variants = { tv: {}, desktopSystem: { desktop: true, off: true }, desktopDrawn: { desktop: true } };
    for (const [name, v] of Object.entries(variants)) {
        const ctx = await browser.newContext({ viewport: { width: 1280, height: 720 } });
        await ctx.addInitScript((v) => {
            if (v.desktop) window.__STREAMBROS_DESKTOP = true;
            if (v.off) { try { localStorage.setItem('fake-pointer', 'off'); } catch (e) { /* ignore */ } }
        }, v);
        const p = await ctx.newPage();
        await p.goto(URL_ + '/');
        await p.waitForFunction(() => document.documentElement.classList.contains('tv-shell'), null, { timeout: 15000 });
        await p.waitForTimeout(800);
        await p.mouse.move(300, 200);
        await p.mouse.move(310, 210);
        await p.waitForTimeout(200);
        results[name] = await p.evaluate(() => {
            const out = {};
            for (const sel of ['app-root', 'button', 'a']) {
                const el = document.querySelector(sel);
                if (el) out[sel] = getComputedStyle(el).cursor;
            }
            out.hiddenElements = [...document.querySelectorAll('*')].filter((e) => getComputedStyle(e).cursor === 'none').length;
            const f = document.getElementById('tv-fake-pointer');
            out.drawn = f ? f.style.display + ' ' + f.style.transform : null;
            return out;
        });
        await ctx.close();
    }
    check(['app-root', 'button', 'a'].every((k) => results.tv[k] === 'none') && !results.tv.drawn, 'TV: the pointer is hidden and none is drawn: ' + JSON.stringify(results.tv));
    check(results.desktopSystem.hiddenElements === 0 && results.desktopSystem.button === 'pointer' && !results.desktopSystem.drawn, 'Windows, system pointer (switch off): never hidden: ' + JSON.stringify(results.desktopSystem));
    check(results.desktopDrawn.drawn === 'block translate(310px, 210px)', 'Windows: the app draws its own arrow at the mouse: ' + JSON.stringify(results.desktopDrawn));
}

console.log('18. a movie played in the built-in player appears under Recently viewed');
{
    const portal = page.url().match(/\/workspace\/xtreams\/[^/?#]+/) || (await page.evaluate(() => location.pathname).then((p) => p.match(/\/workspace\/xtreams\/[^/?#]+/)));
    if (!portal) {
        check(false, 'no account page to play a movie from: ' + page.url());
    } else {
        const watcher = await context.newPage();
        await watcher.addInitScript(() => {
            window.__native = [];
            window.TvShell = { postMessage: (data) => { window.__native.push(JSON.parse(data).map(String).join(' ')); } };
            try { localStorage.removeItem('native-movies'); localStorage.removeItem('native-history'); } catch (e) { /* ignore */ }
        });
        watcher.on('console', (m) => { if (/history|recent/i.test(m.text())) console.log('  [page] ' + m.text().slice(0, 160)); });
        await watcher.goto(URL_ + portal[0] + '/vod/201', { waitUntil: 'domcontentloaded' });
        await watcher.waitForTimeout(5000);
        console.log('  [list] ' + (await watcher.evaluate(() => document.body.innerText)).replace(/\s+/g, ' ').slice(0, 300));
        const card = watcher.getByText('Action Movie 1', { exact: false }).first();
        if (await card.isVisible().catch(() => false)) await card.click();
        await watcher.waitForTimeout(4000);
        console.log('  [detail] ' + (await watcher.evaluate(() => location.pathname + ' ' + document.body.innerText)).replace(/\s+/g, ' ').slice(300, 900));
        console.log('  [buttons] ' + JSON.stringify(await watcher.evaluate(() => [...document.querySelectorAll('main button, .vod-details button, app-vod-details button, [class*=detail] button')].map((b) => (b.textContent || '').trim().slice(0, 25) + '|' + (b.getAttribute('data-test-id') || '')).slice(0, 12))));
        const play = watcher.locator('button', { hasText: /play_arrow\s*Play/ }).first();
        const hasPlay = await play.isVisible().catch(() => false);
        check(hasPlay, 'the movie page has a Play button');
        if (hasPlay) {
            console.log('  [play] ' + (await play.evaluate((b) => b.outerHTML.slice(0, 200))));
            await play.click();
            await watcher.waitForTimeout(6000);
            console.log('  [diag] ' + JSON.stringify(await watcher.evaluate(() => ({
                url: location.pathname,
                native: window.__native.slice(0, 8),
                videos: [...document.querySelectorAll('video')].map((v) => ({ src: (v.currentSrc || v.src || '').slice(0, 90), paused: v.paused, err: v.error && v.error.code })),
                buttons: [...document.querySelectorAll('button')].map((b) => (b.textContent || '').trim().slice(0, 20)).filter(Boolean).slice(0, 12),
                cover: !!document.getElementById('tv-native-cover'),
            }))));
            const handed = await watcher.evaluate(() => window.__native.filter((c) => /^onSilentPlayback/.test(c)));
            check(handed.length >= 1, 'the movie went to the built-in player: ' + handed.join(' | ').slice(0, 120));
            await watcher.goto(URL_ + portal[0] + '/recent', { waitUntil: 'domcontentloaded' });
            await watcher.waitForTimeout(4000);
            const text = await watcher.evaluate(() => document.body.innerText);
            check(/Action Movie 1/.test(text), 'Recently viewed lists it: ' + text.replace(/\s+/g, ' ').slice(0, 200));
        }
        await watcher.close();
    }
}

console.log('19. A TV\'s own browser: the remote drives the app and movies stay in the web player');
{
    const ua = 'Mozilla/5.0 (Web0S; Linux/SmartTV) AppleWebKit/537.36 Chrome/79 Safari/537.36 WebAppManager';
    const ctx = await browser.newContext({ viewport: { width: 1280, height: 720 }, userAgent: ua });
    const p = await ctx.newPage();
    await p.goto(URL_ + '/');
    await p.waitForFunction(() => document.documentElement.classList.contains('tv-shell'), null, { timeout: 15000 });
    await p.waitForTimeout(800);
    await p.mouse.move(300, 200);
    await p.mouse.move(340, 240);
    const shown = await p.evaluate(() => document.getElementById('tv-fake-pointer')?.style.display);
    await p.keyboard.press('ArrowDown');
    await p.waitForTimeout(200);
    const afterKey = await p.evaluate(() => ({
        pointer: document.getElementById('tv-fake-pointer')?.style.display,
        mode: document.documentElement.classList.contains('tv-remote-mode'),
    }));
    await p.mouse.move(341, 241); // a shake of the hand: stays in remote mode
    const afterShake = await p.evaluate(() => document.getElementById('tv-fake-pointer')?.style.display);
    await p.mouse.move(700, 400); // really moved: the pointer is back
    await p.waitForTimeout(200);
    const afterMove = await p.evaluate(() => ({
        pointer: document.getElementById('tv-fake-pointer')?.style.display,
        mode: document.documentElement.classList.contains('tv-remote-mode'),
    }));
    check(shown === 'block', 'TV browser: the app draws its pointer arrow while the pointer is used: ' + shown);
    check(afterKey.pointer === 'none' && afterKey.mode, 'an arrow key switches to remote mode and hides the arrow: ' + JSON.stringify(afterKey));
    check(afterShake === 'none', 'a tiny pointer movement does not bring the arrow back: ' + afterShake);
    check(afterMove.pointer === 'block' && !afterMove.mode, 'moving the pointer for real brings it back: ' + JSON.stringify(afterMove));
    // A movie starting in the page must not be handed to a built-in player that does not exist here.
    const cover = await p.evaluate(async () => {
        const v = document.createElement('video');
        v.setAttribute('src', 'http://provider.test/movie/user/pass/101.mp4');
        document.body.appendChild(v);
        v.dispatchEvent(new Event('play'));
        await new Promise((r) => setTimeout(r, 400));
        return { cover: !!document.querySelector('[data-tvshell-cover]'), src: v.getAttribute('src') };
    });
    check(!cover.cover && !!cover.src, 'a movie is not covered by "Opening player" and keeps its stream: ' + JSON.stringify(cover));
    await ctx.close();
}

await browser.close();
