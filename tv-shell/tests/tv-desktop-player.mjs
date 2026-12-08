/**
 * The Windows app's player (tv-shell/desktop/web/desktop-player.js), on its own: the messages tv.js
 * sends the native bridge open it, keys and the Back button close it and answer the page the way the
 * Fire TV app does, a stream that will not load moves to the other server, the corner preview follows
 * its box. No real video is needed: the "provider" answers 404, which is the failure to handle.
 */
import { createServer } from 'node:http';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
const require = createRequire(import.meta.url);
let chromium;
try { ({ chromium } = require('@playwright/test')); } catch { ({ chromium } = require('playwright')); }
const here = dirname(fileURLToPath(import.meta.url));
const playerJs = readFileSync(join(here, '..', 'desktop', 'web', 'desktop-player.js'));

let failures = 0;
const check = (c, m) => { if (!c) failures++; console.log((c ? '  ✓ ' : '  ✗ ') + m); };

const hits = { a: [], b: [] };
function provider(name) {
    return createServer((req, res) => { hits[name].push(req.url); res.writeHead(404); res.end('no'); });
}
const A = provider('a'); const B = provider('b');
await new Promise((r) => A.listen(0, '127.0.0.1', r));
await new Promise((r) => B.listen(0, '127.0.0.1', r));
const aOrigin = `http://127.0.0.1:${A.address().port}`;
const bOrigin = `http://127.0.0.1:${B.address().port}`;

const PAGE = `<!doctype html><html><head><meta charset="utf-8"><title>t</title></head><body style="margin:0">
<div data-tv-preview style="position:absolute;left:40px;top:60px;width:320px;height:180px"></div>
<script>
window.__STREAMBROS_DESKTOP = true;
window.calls = { fg: [], closed: [], sets: [] };
window.__tvShell = { setForeground: function (v) { window.calls.fg.push(v); } };
window.__tvNativeClosed = function (z) { window.calls.closed.push(z); };
window.__tvServerSet = function (u) { window.calls.sets.push(u); };
</script>
<script src="/tvshell-desktop/desktop-player.js"></script></body></html>`;
const vlc = { installed: false, opened: [], paths: [], goodPath: null, args: [] };
const web = createServer((req, res) => {
    if (req.url.startsWith('/api/desktop-vlc-position')) {
        res.writeHead(200, { 'content-type': 'application/json' }); res.end(JSON.stringify(vlc.positions || [])); return;
    }
    if (req.url.startsWith('/api/desktop-vlc')) {
        const u = new URL(req.url, 'http://x');
        res.writeHead(200, { 'content-type': 'application/json' });
        vlc.paths.push(u.searchParams.get('vlcPath')); vlc.args.push(u.searchParams.get('vlcArgs'));
        if (u.searchParams.has('check')) { const typed = u.searchParams.get('vlcPath'); res.end(JSON.stringify({ installed: vlc.installed && (!typed || typed === vlc.goodPath), typed: !!typed })); return; }
        if (!vlc.installed) { res.end(JSON.stringify({ ok: false, reason: 'not-installed' })); return; }
        vlc.opened.push({ url: u.searchParams.get('url'), title: u.searchParams.get('title'), cache: u.searchParams.get('cache'), next: u.searchParams.getAll('next'), start: u.searchParams.get('start'), track: u.searchParams.get('track') });
        res.end(JSON.stringify({ ok: true })); return;
    }
    if (req.url.startsWith('/tvshell-desktop/desktop-player.js')) { res.writeHead(200, { 'content-type': 'application/javascript' }); res.end(playerJs); return; }
    res.writeHead(200, { 'content-type': 'text/html' }); res.end(PAGE);
});
await new Promise((r) => web.listen(0, '127.0.0.1', r));

const browser = await chromium.launch();
const page = await browser.newPage({ viewport: { width: 1280, height: 720 } });
const send = (...m) => page.evaluate((json) => window.__tvDesktopBridge.postMessage(json), JSON.stringify(m));
const state = () => page.evaluate(() => window.__tvDesktopBridge.state());
const calls = () => page.evaluate(() => window.calls);
await page.goto(`http://127.0.0.1:${web.address().port}/`);
await page.waitForFunction(() => window.__tvDesktopBridge && window.__tvDesktopBridge.state().vlc === false);

console.log('1. full-screen player opens, takes over from the page, closes with Back');
await send('setServers', aOrigin, bOrigin);
await send('onSilentPlayback', `${aOrigin}/movie/u/p/1.mp4`, 'Some Movie');
check(await page.locator('#tv-desktop-player video').count() === 1, 'the player is on screen');
check((await calls()).fg.includes(false), 'the page was told it is in the background');
check((await page.locator('#tv-desktop-player').innerText()).includes('Some Movie'), 'it shows the title');
await page.keyboard.press('Escape');
check(await page.locator('#tv-desktop-player').count() === 0, 'Escape closes it');
let c = await calls();
check(c.closed.length === 1 && c.closed[0] === 0 && c.fg.at(-1) === true, 'the page is told: closed, no channel change, foreground again: ' + JSON.stringify(c));

console.log('2. a live channel: channel keys change channel');
await send('onSilentPlayback', `${aOrigin}/live/u/p/7.m3u8`, 'Channel 7');
await page.keyboard.press('PageDown');
c = await calls();
check(c.closed.at(-1) === 1, 'Page Down asks the page for the next channel: ' + JSON.stringify(c.closed));
await send('onSilentPlayback', `${aOrigin}/live/u/p/7.m3u8`, 'Channel 7');
await page.keyboard.press('PageUp');
c = await calls();
check(c.closed.at(-1) === -1, 'Page Up asks for the previous channel');

console.log('3. a movie keeps the keys to itself (the page under it must not react)');
await page.evaluate(() => { window.leak = 0; document.addEventListener('keydown', () => { window.leak++; }); });
await send('onSilentPlayback', `${aOrigin}/movie/u/p/1.mp4`, 'Some Movie');
await page.keyboard.press('ArrowRight');
await page.keyboard.press('Escape');
check((await page.evaluate(() => window.leak)) === 0, 'no key reached the page while the player was up');

console.log('4. a stream that will not load moves to the other server');
hits.a.length = 0; hits.b.length = 0;
await send('onSilentPlayback', `${aOrigin}/movie/u/p/2.mp4`, 'Broken');
await page.waitForFunction(() => window.calls.sets.length > 0, null, { timeout: 15000 }).catch(() => {});
c = await calls();
check(hits.a.length >= 2, 'tried the main server first (' + hits.a.length + ' requests)');
check(c.sets.includes(bOrigin), 'the page is told the backup server is now in use: ' + JSON.stringify(c.sets));
await page.waitForTimeout(4000);
check(hits.b.length >= 1 && hits.b[0].includes('/movie/u/p/2.mp4'), 'the same stream was asked of the backup server');
await page.keyboard.press('Escape');

console.log('5. the corner preview follows its box');
await send('previewStart', `${bOrigin}/live/u/p/9.m3u8`, 40, 60, 320, 180, 1280);
let r = await page.evaluate(() => { const v = document.getElementById('tv-desktop-preview'); const b = v.getBoundingClientRect(); return [b.left, b.top, b.width, b.height]; });
check(r.join() === '40,60,320,180', 'the preview sits on the box: ' + r.join());
await page.evaluate(() => { const box = document.querySelector('[data-tv-preview]'); box.style.left = '100px'; box.style.width = '400px'; });
await page.waitForTimeout(900);
r = await page.evaluate(() => { const b = document.getElementById('tv-desktop-preview').getBoundingClientRect(); return [b.left, b.width]; });
check(r[0] === 100 && r[1] === 400, 'it moves with the box: ' + r.join());
await send('previewStop');
check(await page.locator('#tv-desktop-preview').count() === 0, 'previewStop removes it');
await send('onSilentPlayback', `${aOrigin}/movie/u/p/1.mp4`, 'x');
await send('previewStart', `${aOrigin}/live/u/p/9.m3u8`, 0, 0, 100, 100, 1280);
await send('onSilentPlayback', `${aOrigin}/movie/u/p/1.mp4`, 'x');
check(await page.locator('#tv-desktop-preview').count() === 0, 'opening the full-screen player drops the preview');
await page.keyboard.press('Escape');

console.log('6. settings reach the player');
await send('setBuffer', 'large');
check((await state()).level === 'large', 'buffer level is kept');
await send('setBuffer', 'nonsense');
check((await state()).level === 'normal', 'an unknown level means normal');

console.log('7. VLC as the player');
await page.evaluate(() => localStorage.setItem('desktop-player', 'vlc'));
vlc.installed = true;
await send('setBuffer', 'large');
await send('onSilentPlayback', `${aOrigin}/movie/u/p/3.mp4`, 'In VLC');
await page.waitForFunction(() => document.getElementById('tv-desktop-toast') || true);
await page.waitForTimeout(500);
check(vlc.opened.length === 1 && vlc.opened[0].url === `${aOrigin}/movie/u/p/3.mp4` && vlc.opened[0].title === 'In VLC', 'the stream goes to VLC: ' + JSON.stringify(vlc.opened));
check(vlc.opened[0].cache === '5000', 'the buffer setting becomes VLC caching: ' + vlc.opened[0].cache);
check(await page.locator('#tv-desktop-player').count() === 0, 'the built-in player does not open');
await send('onSilentPlayback', `${aOrigin}/movie/u/p/3.mp4`, 'In VLC');
await page.waitForTimeout(300);
check(vlc.opened.length === 1, 'a repeated message does not open VLC twice');
await send('previewStart', `${aOrigin}/live/u/p/9.m3u8`, 0, 0, 100, 100, 1280);
check(await page.locator('#tv-desktop-preview').count() === 0, 'no corner preview while VLC is the player (saves a connection)');
await send('openExternal', `${aOrigin}/live/u/p/5.m3u8`, 'Ch');
await page.waitForTimeout(400);
check(vlc.opened.length === 2, '"Try another app" opens VLC');
await page.evaluate(() => localStorage.setItem('desktop-player', 'builtin'));
await send('onSilentPlayback', `${aOrigin}/movie/u/p/1.mp4`, 'Built in');
check(await page.locator('#tv-desktop-player video').count() === 1 && vlc.opened.length === 2, 'built-in setting keeps the built-in player');
await page.keyboard.press('Escape');
await page.evaluate(() => localStorage.setItem('desktop-player', 'vlc'));
vlc.installed = false;
await send('onSilentPlayback', `${aOrigin}/movie/u/p/4.mp4`, 'No VLC');
await page.waitForTimeout(500);
check(await page.locator('#tv-desktop-player').count() === 0, 'VLC chosen but missing: no silent fallback, a message instead');
await page.evaluate(() => localStorage.setItem('desktop-player', 'auto'));
await send('onSilentPlayback', `${aOrigin}/movie/u/p/6.mp4`, 'Auto');
await page.waitForFunction(() => document.querySelector('#tv-desktop-player video'), null, { timeout: 3000 }).catch(() => {});
check(await page.locator('#tv-desktop-player video').count() === 1, 'automatic without VLC falls back to the built-in player');
await page.keyboard.press('Escape');

console.log('8. Live TV and Movies/Series have their own player, and VLC can be pointed at a folder');
await page.evaluate(() => { localStorage.removeItem('desktop-player'); localStorage.setItem('desktop-player-live', 'builtin'); localStorage.setItem('desktop-player-vod', 'vlc'); });
vlc.installed = true; vlc.opened.length = 0;
await send('onSilentPlayback', `${aOrigin}/live/u/p/7.m3u8`, 'Live');
check(await page.locator('#tv-desktop-player video').count() === 1 && vlc.opened.length === 0, 'live TV uses the built-in player');
await page.keyboard.press('Escape');
await send('onSilentPlayback', `${aOrigin}/movie/u/p/7.mp4`, 'Movie');
await page.waitForTimeout(400);
check(vlc.opened.length === 1 && await page.locator('#tv-desktop-player').count() === 0, 'movies use VLC at the same time');
await send('onSilentPlayback', `${aOrigin}/series/u/p/8.mkv`, 'Episode');
await page.waitForTimeout(400);
check(vlc.opened.length === 2, 'series use the movies setting');
await send('previewStart', `${aOrigin}/live/u/p/9.m3u8`, 0, 0, 100, 100, 1280);
check(await page.locator('#tv-desktop-preview').count() === 1, 'the live preview shows when live is built-in');
await send('previewStop');
await page.evaluate(() => { localStorage.setItem('desktop-player-live', 'vlc'); localStorage.setItem('desktop-player-vod', 'builtin'); });
await send('onSilentPlayback', `${aOrigin}/live/u/p/7.m3u8`, 'Live');
await page.waitForTimeout(400);
check(vlc.opened.length === 3, 'live TV can go to VLC while movies stay built-in');
await send('onSilentPlayback', `${aOrigin}/movie/u/p/8.mp4`, 'Movie');
check(await page.locator('#tv-desktop-player video').count() === 1 && vlc.opened.length === 3, 'movies stay built-in');
await page.keyboard.press('Escape');
await page.evaluate(() => localStorage.setItem('desktop-vlc-path', 'D:\\Apps\\VLC'));
await page.evaluate(() => window.__tvDesktopRecheckVlc());
check(vlc.paths[vlc.paths.length - 1] === 'D:\\Apps\\VLC', 'the typed VLC location is sent to the backend: ' + vlc.paths[vlc.paths.length - 1]);
await page.evaluate(() => { localStorage.removeItem('desktop-vlc-path'); localStorage.removeItem('desktop-player-live'); localStorage.removeItem('desktop-player-vod'); });

console.log('9. with nothing chosen, Movies and Series start on VLC');
vlc.installed = true; vlc.opened.length = 0;
await page.evaluate(() => window.__tvDesktopRecheckVlc());
await send('onSilentPlayback', `${aOrigin}/movie/u/p/21.mp4`, 'Default movie');
await page.waitForTimeout(400);
check(vlc.opened.length === 1 && await page.locator('#tv-desktop-player').count() === 0, 'a movie goes to VLC by default');
await send('onSilentPlayback', `${aOrigin}/live/u/p/23.m3u8`, 'Default live');
await page.waitForFunction(() => document.querySelector('#tv-desktop-player video'), null, { timeout: 3000 }).catch(() => {});
check(await page.locator('#tv-desktop-player video').count() === 1 && vlc.opened.length === 1, 'live TV uses the built-in player by default, even with VLC present');
await page.keyboard.press('Escape');
vlc.installed = false;
await page.evaluate(() => window.__tvDesktopRecheckVlc());
await send('onSilentPlayback', `${aOrigin}/movie/u/p/22.mp4`, 'No VLC movie');
await page.waitForFunction(() => document.querySelector('#tv-desktop-player video'), null, { timeout: 3000 }).catch(() => {});
check(await page.locator('#tv-desktop-player video').count() === 1 && vlc.opened.length === 1, 'without VLC the default falls back to the built-in player, with no error');
await page.keyboard.press('Escape');
vlc.installed = true;
await page.evaluate(() => window.__tvDesktopRecheckVlc());

console.log('10. a saved VLC location that no longer holds VLC is forgotten when the app starts');
vlc.installed = true;
await page.evaluate(() => localStorage.setItem('desktop-vlc-path', 'C:\\Old\\VLC'));
await page.reload();
await page.waitForFunction(() => !localStorage.getItem('desktop-vlc-path'), null, { timeout: 5000 }).catch(() => {});
check(await page.evaluate(() => localStorage.getItem('desktop-vlc-path')) === null, 'the stale saved location is removed');
vlc.goodPath = 'C:\\Real\\VLC';
await page.evaluate(() => localStorage.setItem('desktop-vlc-path', 'C:\\Real\\VLC'));
await page.reload();
await page.waitForTimeout(1200);
check(await page.evaluate(() => localStorage.getItem('desktop-vlc-path')) === 'C:\\Real\\VLC', 'a saved location that still holds VLC is kept');
await page.evaluate(() => localStorage.removeItem('desktop-vlc-path'));

console.log('11. VLC options typed in Settings reach VLC');
await page.evaluate(() => { localStorage.setItem('desktop-vlc-args', '--fullscreen --audio-language=eng'); localStorage.removeItem('desktop-player-vod'); });
vlc.installed = true; vlc.opened.length = 0; vlc.args.length = 0;
await send('onSilentPlayback', `${aOrigin}/movie/u/p/31.mp4`, 'With options');
await page.waitForTimeout(500);
check(vlc.opened.length === 1 && vlc.args[vlc.args.length - 1] === '--fullscreen --audio-language=eng', 'the options are sent with the movie: ' + JSON.stringify(vlc.args));
await page.evaluate(() => localStorage.removeItem('desktop-vlc-args'));
await page.evaluate(() => localStorage.removeItem('desktop-vlc-args'));
vlc.opened.length = 0; vlc.args.length = 0;
await send('onSilentPlayback', `${aOrigin}/movie/u/p/32.mp4`, 'Defaults');
await page.waitForTimeout(500);
check(vlc.args[vlc.args.length - 1] === '--fullscreen --no-spu --audio-language=eng,en --video-on-top --play-and-exit', 'with nothing saved, VLC opens full screen, subtitles off, English audio, in front, and closes when done: ' + JSON.stringify(vlc.args));
await page.evaluate(() => localStorage.setItem('desktop-vlc-args', ''));
vlc.args.length = 0;
await send('onSilentPlayback', `${aOrigin}/movie/u/p/33.mp4`, 'No options');
await page.waitForTimeout(500);
check(vlc.args[vlc.args.length - 1] === null, 'every option switched off sends no options: ' + JSON.stringify(vlc.args));
await page.evaluate(() => localStorage.removeItem('desktop-vlc-args'));

console.log('12. the episodes after the picked one are queued in VLC');
await page.evaluate((o) => { window.__tvEpisodeQueue = { url: o + '/series/u/p/501.mkv', next: [o + '/series/u/p/502.mkv', o + '/series/u/p/503.mkv'] }; }, aOrigin);
vlc.opened.length = 0;
await send('onSilentPlayback', `${aOrigin}/series/u/p/501.mkv`, 'Episode 1');
await page.waitForTimeout(500);
check(vlc.opened.length === 1 && vlc.opened[0].next.length === 2 && vlc.opened[0].next[0].endsWith('/502.mkv') && vlc.opened[0].next[1].endsWith('/503.mkv'), 'the next two episodes are sent in order: ' + JSON.stringify(vlc.opened));
vlc.opened.length = 0;
await send('onSilentPlayback', `${aOrigin}/series/u/p/999.mkv`, 'Something else');
await page.waitForTimeout(500);
check(vlc.opened.length === 1 && vlc.opened[0].next.length === 0, 'a stream that is not the picked episode queues nothing');
await page.evaluate(() => localStorage.setItem('vlc-next-episode', 'off'));
vlc.opened.length = 0;
await send('onSilentPlayback', `${aOrigin}/series/u/p/501.mkv?x=1`, 'Episode 1 again');
await page.waitForTimeout(500);
check(vlc.opened.length === 1 && vlc.opened[0].next.length === 0, 'the kill switch sends no queue');
await page.evaluate(() => localStorage.removeItem('vlc-next-episode'));

console.log('Continue where you left off (VLC)');
await page.evaluate(() => { window.__got = []; window.__tvNativePosition = (u, p, d) => window.__got.push([u, p, d]); });
vlc.opened.length = 0;
await send('onSilentPlayback', `${aOrigin}/series/u/p/55.mkv`, 'Episode', 754);
await page.waitForTimeout(500);
check(vlc.opened.length === 1 && vlc.opened[0].start === '754' && vlc.opened[0].track === '1', 'an episode opens at the saved position and is followed: ' + JSON.stringify(vlc.opened[0]));
vlc.positions = [{ tail: '55.mkv', position: 900, length: 3000, closed: false, seq: 1 }];
await page.waitForTimeout(3200);
const got = await page.evaluate(() => window.__got);
check(got.length === 1 && got[0][0] === '55.mkv' && got[0][1] === 900 && got[0][2] === 3000, 'where VLC is gets passed to the page: ' + JSON.stringify(got));
await page.waitForTimeout(2800);
check((await page.evaluate(() => window.__got)).length === 1, 'an unchanged position is not passed again');
vlc.opened.length = 0;
await send('onSilentPlayback', `${aOrigin}/movie/u/p/56.mp4`, 'Movie');
await page.waitForTimeout(400);
check(vlc.opened[0] && !vlc.opened[0].start && vlc.opened[0].track === '1', 'with nothing saved VLC starts at the beginning');
vlc.opened.length = 0;
await send('onSilentPlayback', `${aOrigin}/live/u/p/9.m3u8`, 'Live', 0);
await page.waitForTimeout(400);
check(!vlc.opened[0] || !vlc.opened[0].track, 'live TV is not followed');
await page.evaluate(() => localStorage.setItem('native-resume', 'off'));
vlc.opened.length = 0;
await send('onSilentPlayback', `${aOrigin}/series/u/p/57.mkv`, 'Episode', 100);
await page.waitForTimeout(400);
check(vlc.opened[0] && !vlc.opened[0].start && !vlc.opened[0].track, 'with the switch off VLC is started as before');
await page.evaluate(() => localStorage.removeItem('native-resume'));

await browser.close();
A.close(); B.close(); web.close();
console.log(failures ? `\n${failures} check(s) failed` : '\nall checks passed');
process.exit(failures ? 1 : 0);
