/** Fire TV app: no "App settings" entry in the menu any more; the page can ask the app to make icons / category lists bigger (tv.js side of Settings > Layout). */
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
    res.end('<!doctype html><title>Portal</title><body><aside class="app-rail"><nav><a href="/workspace/xtreams/abc-1/vod">Movies</a></nav>'
        + '<div class="rail-footer"><a class="rail-shortcut nav-item" href="/workspace/settings"><mat-icon class="mat-icon">settings</mat-icon>'
        + '<span class="rail-label">Settings</span></a></div></aside><main id="page">' + req.url + '</main><script src="/tv.js"></script></body>');
});
await new Promise((r) => srv.listen(0, '127.0.0.1', r));
const base = `http://127.0.0.1:${srv.address().port}`;
const browser = await chromium.launch();

async function run(setup) {
    const page = await browser.newPage({ viewport: { width: 1280, height: 720 } });
    await page.addInitScript(() => { window.__msgs = []; window.TvShell = { postMessage: (m) => window.__msgs.push(m) }; });
    if (setup) await page.addInitScript(setup);
    await page.goto(base + '/workspace/xtreams/abc-1/vod');
    await page.waitForTimeout(900);
    return page;
}

let page = await run(() => { localStorage.setItem('streambros-icon-scale', '1.5'); localStorage.setItem('streambros-cat-scale', '1.25'); localStorage.setItem('streambros-auto-update', 'off'); });
check(await page.locator('[data-streambros-settings]').count() === 0, 'no "App settings" entry is added to the menu any more');
check(await page.evaluate(() => window.__tvShell.isFireTv() === true), 'the Fire TV app tells the page it is the Fire TV app');
const css = await page.evaluate(() => (document.getElementById('streambros-scale-style') || {}).textContent || '');
check(/\.app-rail mat-icon[^{]*\{zoom:1\.5\}/.test(css) || /mat-icon[^}]*zoom:1\.5/.test(css), 'icons are scaled by the stored icon size');
check(/\.category-item[^}]*zoom:1\.25/.test(css), 'category lists are scaled by the stored category size');
check(await page.evaluate(() => window.__msgs.some((m) => m === '["setAutoUpdate",false]')), 'the stored "look for updates" choice is sent to the app at start');
await page.evaluate(() => { localStorage.setItem('streambros-icon-scale', '1'); window.__tvShell.applyScales(); });
check(!/mat-icon/.test(await page.evaluate(() => document.getElementById('streambros-scale-style').textContent)), 'back to Normal removes the icon scaling');
await page.close();

page = await run(() => { localStorage.setItem('streambros-icon-scale', '1.5'); document.addEventListener('DOMContentLoaded', () => document.documentElement.classList.add('streambros-phone')); });
check(await page.evaluate(() => window.__tvShell.isFireTv() === false), 'the phone app is not the Fire TV app');
check(!(await page.evaluate(() => document.getElementById('streambros-scale-style'))), 'and nothing is scaled there');
await page.close();

page = await run(() => { localStorage.setItem('streambros-icon-scale', '1.5'); localStorage.setItem('icon-scale', 'off'); });
check(!/mat-icon/.test(await page.evaluate(() => (document.getElementById('streambros-scale-style') || {}).textContent || '')), 'with the icon-scale switch off, icons are not scaled');
await page.close();

await browser.close(); srv.close();
console.log(failures ? `FAILED (${failures})` : 'all passed');
process.exit(failures ? 1 : 0);
