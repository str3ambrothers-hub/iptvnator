/** Fire TV app: an "App settings" entry next to the page's Settings link opens the app's own settings screen. */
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

let page = await run();
check(await page.locator('[data-streambros-settings]').count() === 1, 'one "App settings" entry is added to the menu footer');
check((await page.locator('[data-streambros-settings] .rail-label').textContent()) === 'App settings', 'it is labelled "App settings"');
check((await page.locator('.rail-footer a').nth(0).getAttribute('data-streambros-settings')) === '1', 'it sits above the page\'s own Settings link');
await page.evaluate(() => document.querySelector('.rail-footer').appendChild(document.createElement('i')));
await page.waitForTimeout(600);
check(await page.locator('[data-streambros-settings]').count() === 1, 'it is not added twice');
await page.click('[data-streambros-settings]');
await page.waitForTimeout(300);
check(await page.evaluate(() => window.__msgs.some((m) => /openSettings/.test(m))), 'clicking it asks the app to open its settings');
check(page.url().endsWith('/vod'), 'and the page does not navigate');
await page.evaluate(() => document.querySelector('[data-streambros-settings]').remove());
await page.waitForTimeout(700);
check(await page.locator('[data-streambros-settings]').count() === 1, 'it comes back if the page re-draws the menu');
await page.close();

page = await run(() => { try { localStorage.setItem('app-settings-link', 'off'); } catch (e) { /* ignore */ } });
check(await page.locator('[data-streambros-settings]').count() === 0, 'with the switch off, nothing is added');
await page.close();

await browser.close(); srv.close();
console.log(failures ? `FAILED (${failures})` : 'all passed');
process.exit(failures ? 1 : 0);
