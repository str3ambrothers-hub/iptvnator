/**
 * The Windows app's built-in player against the REAL packaged app, in the real Microsoft Edge (with the
 * same options the launcher gives it), playing real streams: HLS live, raw MPEG-TS live, an mp4 movie,
 * and the corner preview. The "provider" is a local server with no CORS headers, like a real one.
 *
 *   node windows-player-e2e.mjs --media <folder with 1.m3u8 seg*.ts 2.ts 3.mp4> [--app http://127.0.0.1:43329]
 */
import { createServer } from 'node:http';
import { createReadStream, statSync, existsSync, mkdtempSync } from 'node:fs';
import { createRequire } from 'node:module';
import { join, basename } from 'node:path';
import { tmpdir } from 'node:os';

const require = createRequire(import.meta.url);
const { chromium } = require('@playwright/test');
const args = process.argv.slice(2);
const opt = (n, d) => { const i = args.indexOf(n); return i < 0 ? d : args[i + 1]; };
const APP = opt('--app', 'http://127.0.0.1:43329');
const MEDIA = opt('--media', 'media');
const channel = opt('--channel', 'msedge');
let failures = 0;
const check = (c, m) => { if (!c) failures++; console.log((c ? '  ✓ ' : '  ✗ ') + m); };

const TYPES = { '.m3u8': 'application/vnd.apple.mpegurl', '.ts': 'video/mp2t', '.mp4': 'video/mp4' };
const hits = [];
const provider = createServer((req, res) => {
    const m = req.url.match(/^\/(?:live|movie|series)\/[^/]+\/[^/]+\/([^/?#]+)/);
    hits.push(req.url);
    const file = m && join(MEDIA, basename(m[1]));
    if (!file || !existsSync(file)) { res.writeHead(404); res.end('no'); return; }
    const size = statSync(file).size;
    const type = TYPES[file.slice(file.lastIndexOf('.'))] || 'application/octet-stream';
    const range = /bytes=(\d*)-(\d*)/.exec(req.headers.range || '');
    if (range) {
        const start = range[1] ? Number(range[1]) : 0;
        const end = range[2] ? Math.min(Number(range[2]), size - 1) : size - 1;
        res.writeHead(206, { 'content-type': type, 'accept-ranges': 'bytes', 'content-range': `bytes ${start}-${end}/${size}`, 'content-length': end - start + 1 });
        createReadStream(file, { start, end }).pipe(res);
    } else {
        res.writeHead(200, { 'content-type': type, 'accept-ranges': 'bytes', 'content-length': size });
        createReadStream(file).pipe(res);
    }
}); // deliberately no Access-Control-Allow-Origin
await new Promise((r) => provider.listen(0, '127.0.0.1', r));
const P = `http://127.0.0.1:${provider.address().port}`;

// The same options BrowserLauncher uses.
const profile = mkdtempSync(join(tmpdir(), 'sb-edge-'));
const context = await chromium.launchPersistentContext(profile, {
    channel,
    headless: true,
    viewport: { width: 1280, height: 720 },
    args: ['--no-first-run', '--no-default-browser-check', '--autoplay-policy=no-user-gesture-required', '--disable-web-security', '--test-type'],
});
const page = context.pages()[0] || (await context.newPage());
const logs = [];
page.on('console', (m) => logs.push(m.type() + ': ' + m.text()));
page.on('pageerror', (e) => logs.push('pageerror: ' + e.message));
page.on('requestfailed', (r) => logs.push('requestfailed: ' + r.url().slice(0, 120) + ' ' + (r.failure() || {}).errorText));
await page.addInitScript(() => {
    const orig = HTMLMediaElement.prototype.pause;
    window.__pauses = [];
    HTMLMediaElement.prototype.pause = function () { window.__pauses.push((this.id || this.tagName) + ' ' + String(new Error().stack).split('\n').slice(2, 5).join(' < ').replace(/http:\/\/[^/]+/g, '')); return orig.apply(this, arguments); };
});
await page.goto(APP + '/');
await page.waitForFunction(() => window.__tvDesktopBridge, null, { timeout: 30000 });
await page.evaluate(() => { localStorage.setItem('desktop-player', 'builtin'); localStorage.setItem('desktop-player-live', 'builtin'); localStorage.setItem('desktop-player-vod', 'builtin'); });
const send = (...m) => page.evaluate((j) => window.__tvDesktopBridge.postMessage(j), JSON.stringify(m));
console.log('browser:', await page.evaluate(() => navigator.userAgent));
console.log('codecs:', JSON.stringify(await page.evaluate(() => ({ h264: document.createElement('video').canPlayType('video/mp4; codecs="avc1.42E01E, mp4a.40.2"'), hls: document.createElement('video').canPlayType('application/vnd.apple.mpegurl'), mse: !!window.MediaSource }))));

async function playing(selector, ms) {
    try {
        await page.waitForFunction((sel) => { const v = document.querySelector(sel); return v && v.readyState >= 2 && v.currentTime > 1 && !v.paused; }, selector, { timeout: ms });
        return true;
    } catch { return false; }
}
async function why(selector) {
    return page.evaluate((sel) => {
        const v = document.querySelector(sel);
        const t = document.getElementById('tv-desktop-toast');
        return { video: v ? { readyState: v.readyState, t: v.currentTime, paused: v.paused, err: v.error && (v.error.code + ' ' + v.error.message), src: (v.currentSrc || '').slice(0, 60) } : null, toast: t && t.textContent, state: window.__tvDesktopBridge.state() };
    }, selector);
}
async function fullScreen(name, url) {
    console.log(name);
    await send('onSilentPlayback', url, name);
    const ok = await playing('#tv-desktop-player video', 25000);
    check(ok, 'plays in the built-in player');
    if (!ok) { console.log('    ' + JSON.stringify(await why('#tv-desktop-player video'))); console.log('    log: ' + logs.slice(-8).map((l) => l.slice(0, 200)).join(' | ')); console.log('    pauses: ' + JSON.stringify(await page.evaluate(() => window.__pauses.slice(-6)))); console.log('    events: ' + JSON.stringify(await page.evaluate(() => { const v = document.querySelector('#tv-desktop-player video'); return v && { dur: v.duration, ended: v.ended, muted: v.muted, vol: v.volume, rate: v.playbackRate }; }))); }
    await page.keyboard.press('Escape');
    await page.waitForTimeout(500);
}

await fullScreen('HLS live (.m3u8)', `${P}/live/u/p/1.m3u8`);
await fullScreen('raw MPEG-TS live (.ts)', `${P}/live/u/p/2.ts`);
await fullScreen('movie (.mp4)', `${P}/movie/u/p/3.mp4`);

console.log('corner preview (HLS live)');
await page.evaluate(() => { const d = document.createElement('div'); d.setAttribute('data-tv-preview', ''); d.style.cssText = 'position:fixed;left:40px;top:60px;width:320px;height:180px'; document.body.appendChild(d); });
await send('previewStart', `${P}/live/u/p/1.m3u8`, 40, 60, 320, 180, 1280);
const pv = await playing('#tv-desktop-preview', 25000);
check(pv, 'the preview plays');
if (!pv) { console.log('    ' + JSON.stringify(await why('#tv-desktop-preview'))); console.log('    log: ' + logs.slice(-8).join(' | ')); }
await send('previewStop');

await context.close();
provider.close();
console.log(failures ? `\n${failures} check(s) failed` : '\nall checks passed');
process.exit(failures ? 1 : 0);
