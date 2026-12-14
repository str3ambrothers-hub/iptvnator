/** Windows app: the check asked for from Settings, the quiet offer, and the 12-hour flag (stand-in page, stand-in app answers). */
import { createServer } from 'node:http';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
const require = createRequire(import.meta.url);
let chromium;
try { ({ chromium } = require('@playwright/test')); } catch { ({ chromium } = require('playwright')); }
const here = dirname(fileURLToPath(import.meta.url));
const js = 'window.__STREAMBROS_DESKTOP = true;\n' + readFileSync(join(here, '..', 'desktop', 'web', 'tv.js'), 'utf8');
let failures = 0;
const check = (c, m) => { if (!c) failures++; console.log((c ? '  ✓ ' : '  ✗ ') + m); };

let answers = {};
const srv = createServer((req, res) => {
    if (req.url === '/tv.js') { res.writeHead(200, { 'content-type': 'application/javascript' }); res.end(js); return; }
    if (req.url.startsWith('/api/desktop-update')) {
        const key = req.url.includes('install') ? 'install' : req.url.includes('check') ? 'check' : 'status';
        res.writeHead(200, { 'content-type': 'application/json' });
        res.end(JSON.stringify(typeof answers[key] === 'function' ? answers[key]() : answers[key]));
        return;
    }
    res.writeHead(200, { 'content-type': 'text/html' });
    res.end('<!doctype html><title>Portal</title><body><aside class="app-rail"><nav><a href="/workspace/xtreams/abc-1/vod">Movies</a></nav>'
        + '<div class="rail-footer"><a class="rail-shortcut nav-item" href="/workspace/settings"><mat-icon class="mat-icon">settings</mat-icon>'
        + '<span class="rail-label">Settings</span></a></div></aside><main id="page">x</main><script src="/tv.js"></script></body>');
});
await new Promise((r) => srv.listen(0, '127.0.0.1', r));
const base = `http://127.0.0.1:${srv.address().port}`;
const browser = await chromium.launch(process.env.PW_CHANNEL ? { channel: process.env.PW_CHANNEL } : {});
async function open(setup) {
    const page = await browser.newPage({ viewport: { width: 1280, height: 720 } });
    if (setup) await page.addInitScript(setup);
    await page.goto(base + '/workspace/xtreams/abc-1/vod');
    return page;
}
const newer = { ok: true, current: 100, latest: 200, newer: true, known: true, date: '2026-12-14 13:05 UTC', currentDate: '2026-12-01 10:00 UTC' };
const same = { ok: true, current: 200, latest: 200, newer: false, known: true, date: '2026-12-14 13:05 UTC', currentDate: '2026-12-14 13:05 UTC' };

// 12-hour flag
answers = { check: same, status: { current: 200, state: 'idle', percent: 0, message: '' } };
let page = await open();
await page.waitForTimeout(800);
check(await page.evaluate(() => window.__tvShell12h === true), 'Windows app: the 12-hour flag is set');
check(await page.locator('[data-streambros-update-link]').count() === 0, 'no extra "Updates" entry in the left menu (it lives in Settings)');
check(await page.evaluate(() => typeof window.__tvShell.checkUpdate === 'function'), 'the Settings button can ask for a check');
await page.evaluate(() => window.__tvShell.checkUpdate());
await page.waitForSelector('[data-streambros-update]');
await page.waitForFunction(() => /up to date/.test(document.querySelector('[data-streambros-update]').textContent));
check(true, 'clicking it, when up to date, says so');
await page.click('[data-streambros-update] button');
check(await page.locator('[data-streambros-update]').count() === 0, 'Close closes it');
await page.close();

// kill switch for the 12 hour clock
page = await open(() => { try { localStorage.setItem('clock-12h', 'off'); } catch (e) { /* ignore */ } });
await page.waitForTimeout(300);
check(await page.evaluate(() => !window.__tvShell12h), 'with the switch off the clock is left alone');
await page.close();

// manual: newer found, Update now goes through downloading to installing
let polls = 0;
answers = {
    check: newer,
    install: { ok: true },
    status: () => (++polls < 2 ? { current: 100, state: 'downloading', percent: 40, message: '' } : { current: 100, state: 'starting', percent: 100, message: '' }),
};
page = await open();
await page.waitForTimeout(500);
await page.evaluate(() => window.__tvShell.checkUpdate());
await page.waitForFunction(() => /Update available/.test(document.body.textContent));
check(await page.evaluate(() => /2026-12-14 13:05 UTC/.test(document.querySelector('[data-streambros-update]').textContent)), 'a newer build is offered with its date');
await page.getByText('Update now').click();
await page.waitForFunction(() => /Installing/.test(document.body.textContent), null, { timeout: 8000 });
check(true, 'Update now shows the download and then the installing message');
await page.close();

// quiet check: offers once, Later snoozes it
answers = { check: newer, status: { current: 100, state: 'idle', percent: 0, message: '' } };
page = await open();
await page.waitForFunction(() => /Update available/.test(document.body.textContent), null, { timeout: 15000 });
check(true, 'the quiet check offers a newer build by itself');
await page.getByText('Later').click();
check(await page.locator('[data-streambros-update]').count() === 0, 'Later closes it');
await page.reload();
await page.waitForTimeout(10000);
check(await page.locator('[data-streambros-update]').count() === 0, 'and it is not offered again after a reload (snoozed)');
await page.close();

// an error from the app
answers = { check: newer, install: { ok: true }, status: { current: 100, state: 'error', percent: 0, message: 'The download does not match its checksum, so it was not installed.' } };
page = await open();
await page.waitForTimeout(400);
await page.evaluate(() => window.__tvShell.checkUpdate());
await page.getByText('Update now').click();
await page.waitForFunction(() => /checksum/.test(document.body.textContent), null, { timeout: 8000 });
check(true, 'a failed download is shown with its reason');
await page.close();

// the quiet check off
answers = { check: newer, status: { current: 100, state: 'idle', percent: 0, message: '' } };
page = await open(() => { try { localStorage.setItem('win-update', 'off'); } catch (e) { /* ignore */ } });
await page.waitForTimeout(10000);
check(await page.locator('[data-streambros-update]').count() === 0, 'with the automatic check off nothing pops up');
await page.close();

await browser.close(); srv.close();
console.log(failures ? `FAILED (${failures})` : 'all passed');
process.exit(failures ? 1 : 0);
