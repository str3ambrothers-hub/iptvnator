/** Phone build: phone.js shows a Cast button once a stream was requested, lists TVs, sends the address, pauses, stops. */
import { createServer } from 'node:http';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
const require = createRequire(import.meta.url);
let chromium;
try { ({ chromium } = require('@playwright/test')); } catch { ({ chromium } = require('playwright')); }
const here = dirname(fileURLToPath(import.meta.url));
const js = readFileSync(join(here, '..', 'android', 'app', 'src', 'main', 'assets', 'tvshell', 'phone.js'));
let failures = 0;
const check = (c, m) => { if (!c) failures++; console.log((c ? '  ✓ ' : '  ✗ ') + m); };

const calls = [];
const srv = createServer((req, res) => {
    if (req.url === '/phone.js') { res.writeHead(200, { 'content-type': 'application/javascript' }); res.end(js); return; }
    if (req.url.startsWith('/api/cast/')) {
        let b = ''; req.on('data', (d) => (b += d)); req.on('end', () => {
            const a = req.url.slice(10); calls.push({ a, b });
            res.writeHead(200, { 'content-type': 'application/json' });
            if (a === 'devices') res.end(JSON.stringify({ devices: [{ id: 'tv1', name: 'Living Room TV' }] }));
            else res.end(JSON.stringify({ ok: true }));
        }); return;
    }
    res.writeHead(200, { 'content-type': 'text/html' });
    res.end('<!doctype html><title>Show</title><body><video id="v"></video><script src="/phone.js"></script></body>');
});
await new Promise((r) => srv.listen(0, '127.0.0.1', r));
const base = `http://127.0.0.1:${srv.address().port}/`;
const browser = await chromium.launch();
const page = await browser.newPage({ viewport: { width: 390, height: 800 } });
await page.addInitScript(() => { window.__msgs = []; window.TvShell = { postMessage: (m) => window.__msgs.push(m) }; });
await page.goto(base);
await page.waitForTimeout(1500);
check(await page.evaluate(() => document.documentElement.classList.contains('tv-shell')), 'StreamBros mode class is on (login, servers)');
check((await page.evaluate(() => window.__msgs)).some((m) => m.includes('onReady')), 'tells the shell the web app is ready (else it shows a load error)');
check((await page.locator('#sb-cast-btn').count()) === 0, 'no Cast button before anything plays');
await page.evaluate(() => { fetch('http://provider.invalid/live/user/pass/123.m3u8').catch(() => {}); });
await page.waitForTimeout(1500);
check((await page.locator('#sb-cast-btn').count()) === 1, 'Cast button appears once a stream was requested');
await page.click('#sb-cast-btn');
await page.waitForSelector('[data-cast-device="tv1"]');
check(true, 'the TV is listed');
await page.click('[data-cast-device="tv1"]');
await page.waitForFunction(() => /Playing on/.test(document.getElementById('sb-cast-panel').textContent));
const play = calls.find((c) => c.a === 'play');
const body = play && JSON.parse(play.b);
check(body && body.id === 'tv1' && body.url === 'http://provider.invalid/live/user/pass/123.m3u8', 'the stream address went to the TV');
await page.click('[data-cast-action="pause"]');
await page.click('[data-cast-action="stop"]');
await page.waitForTimeout(300);
check(calls.some((c) => c.a === 'pause') && calls.some((c) => c.a === 'stop'), 'pause and stop reach the service');
await browser.close(); srv.close();
console.log(failures ? `FAILED (${failures})` : 'all passed');
process.exit(failures ? 1 : 0);
