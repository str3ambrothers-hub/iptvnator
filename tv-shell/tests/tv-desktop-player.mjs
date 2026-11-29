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
const web = createServer((req, res) => {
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
await page.waitForFunction(() => window.__tvDesktopBridge);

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

await browser.close();
A.close(); B.close(); web.close();
console.log(failures ? `\n${failures} check(s) failed` : '\nall checks passed');
process.exit(failures ? 1 : 0);
