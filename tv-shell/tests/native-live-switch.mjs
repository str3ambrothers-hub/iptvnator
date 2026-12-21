/** Fire TV and phone apps: the page's own Live TV is never opened; picking Live TV (or any route to it) asks the app for its native screen. */
import { createServer } from 'node:http';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
const require = createRequire(import.meta.url);
let chromium;
try { ({ chromium } = require('@playwright/test')); } catch { ({ chromium } = require('playwright')); }
const here = dirname(fileURLToPath(import.meta.url));
const js = readFileSync(join(here, '..', 'android', 'app', 'src', 'main', 'assets', 'tvshell', 'tv.js'));
let failures = 0;
const check = (c, m) => { if (!c) failures++; console.log((c ? '  ✓ ' : '  ✗ ') + m); };

const srv = createServer((req, res) => {
    if (req.url === '/tv.js') { res.writeHead(200, { 'content-type': 'application/javascript' }); res.end(js); return; }
    res.writeHead(200, { 'content-type': 'text/html' });
    res.end('<!doctype html><title>Portal</title><body><aside class="app-rail"><nav>'
        + '<a href="/workspace/xtreams/abc-1/vod">Movies</a><a href="/workspace/xtreams/abc-1/live">Live TV</a>'
        + '</nav></aside><main id="page">' + req.url + '</main><script src="/tv.js"></script></body>');
});
await new Promise((r) => srv.listen(0, '127.0.0.1', r));
const base = `http://127.0.0.1:${srv.address().port}`;
const browser = await chromium.launch();

async function run(setup) {
    const page = await browser.newPage({ viewport: { width: 1280, height: 720 } });
    await page.addInitScript(() => { window.__msgs = []; window.TvShell = { postMessage: (m) => window.__msgs.push(m) }; });
    if (setup) await page.addInitScript(setup);
    await page.goto(base + '/workspace/xtreams/abc-1/vod');
    await page.waitForTimeout(800);
    return page;
}
const asked = (page) => page.evaluate(() => window.__msgs.some((m) => /openNativeLive/.test(m)));

let page = await run();
await page.click('text=Movies');
await page.waitForTimeout(300);
check(!(await asked(page)) && page.url().endsWith('/vod'), 'other menu items are left alone');
await page.click('text=Live TV');
await page.waitForTimeout(500);
check(await asked(page), 'Live TV asks the app for the native screen');
check(page.url().endsWith('/vod'), 'and the page does not open its own Live TV');
check(!(await page.evaluate(() => typeof window.__tvShell.liveWeb === 'function')), 'there is no way back to the page\'s own Live TV');
await page.evaluate(() => { window.__msgs.length = 0; });
await page.evaluate(() => { history.pushState({}, '', '/workspace/xtreams/abc-1/live'); });
await page.waitForTimeout(600);
check(await asked(page), 'any other route into the page\'s Live TV also asks the app for the native screen');
check(page.url().endsWith('/vod'), 'and the page goes back to where it was');
await page.close();

// The old kill switch no longer brings the page's Live TV back.
page = await run(() => { try { localStorage.setItem('native-live-tv', 'off'); } catch (e) { /* ignore */ } });
await page.click('text=Live TV');
await page.waitForTimeout(500);
check(await asked(page) && page.url().endsWith('/vod'), 'the old "native-live-tv = off" switch is gone');
await page.close();

// The phone app (phone.js marks the page): touch + Cast need the page's own Live TV, so nothing is intercepted.
{
    const ph = await run(() => { document.addEventListener('DOMContentLoaded', () => document.documentElement.classList.add('streambros-phone')); });
    await ph.click('text=Live TV');
    await ph.waitForURL('**/live');
    check(!(await asked(ph)), 'phone app: Live TV opens the page\'s own Live TV, not the native screen');
    await ph.close();
}

// Not the Android app (no bridge): the page keeps its own Live TV.
{
    const plain = await browser.newPage({ viewport: { width: 1280, height: 720 } });
    await plain.goto(base + '/workspace/xtreams/abc-1/vod');
    await plain.waitForTimeout(800);
    await plain.click('text=Live TV');
    await plain.waitForURL('**/live');
    check(true, 'without the Android bridge (Windows app, TV browsers) the page opens its own Live TV');
    await plain.close();
}

await browser.close(); srv.close();
console.log(failures ? `FAILED (${failures})` : 'all passed');
process.exit(failures ? 1 : 0);
