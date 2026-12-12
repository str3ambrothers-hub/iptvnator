/** Phone build: the categories icon is labelled, and picking Live TV / Movies / Series opens the categories drawer. */
import { createServer } from 'node:http';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
const require = createRequire(import.meta.url);
let chromium;
try { ({ chromium } = require('@playwright/test')); } catch { ({ chromium } = require('playwright')); }
const here = dirname(fileURLToPath(import.meta.url));
const js = readFileSync(join(here, '..', 'android', 'app', 'src', 'phone', 'assets', 'tvshell', 'phone.js'));
let failures = 0;
const check = (c, m) => { if (!c) failures++; console.log((c ? '  ✓ ' : '  ✗ ') + m); };

// A stand-in for the page: a bottom bar with links, the toggle icon in the header, and a drawer that closes when a navigation ends.
const page_html = `<!doctype html><title>t</title><body>
<header><button class="context-drawer-toggle" aria-expanded="false"><span class="ic">menu_open</span></button></header>
<nav class="app-rail"><a href="/xtreams/1/live">Live TV</a><a href="/xtreams/1/vod">Movies</a><a href="/xtreams/1/series">Series</a><a href="/settings">Settings</a></nav>
<script src="/phone.js"></script>
<script>
var t = document.querySelector('.context-drawer-toggle');
t.addEventListener('click', function () { t.setAttribute('aria-expanded', t.getAttribute('aria-expanded') === 'true' ? 'false' : 'true'); });
document.addEventListener('click', function (e) {
  var a = e.target.closest('a'); if (!a) return; e.preventDefault();
  // the page: the address changes, then (after the route loads) the drawer is shut
  setTimeout(function () { history.pushState({}, '', a.getAttribute('href')); setTimeout(function () { t.setAttribute('aria-expanded', 'false'); }, 120); }, 60);
});
</script></body>`;
const srv = createServer((req, res) => {
    if (req.url === '/phone.js') { res.writeHead(200, { 'content-type': 'application/javascript' }); res.end(js); return; }
    res.writeHead(200, { 'content-type': 'text/html' }); res.end(page_html);
});
await new Promise((r) => srv.listen(0, '127.0.0.1', r));
const base = `http://127.0.0.1:${srv.address().port}/`;
const browser = await chromium.launch();
const open = (page) => page.getAttribute('.context-drawer-toggle', 'aria-expanded');

let page = await browser.newPage({ viewport: { width: 390, height: 800 } });
await page.goto(base);
await page.waitForTimeout(300);
const label = await page.evaluate(() => getComputedStyle(document.querySelector('.context-drawer-toggle'), '::after').content);
check(/Categories/.test(label), 'the icon is labelled "Categories"');
for (const [name, href] of [['Live TV', 'live'], ['Movies', 'vod'], ['Series', 'series']]) {
    await page.click(`.app-rail a[href$="/${href}"]`);
    await page.waitForTimeout(1300);
    check((await open(page)) === 'true', `${name}: the categories open when the icon is picked`);
    await page.click('.context-drawer-toggle'); // the client closes it
    check((await open(page)) === 'false', `${name}: and it can be closed again`);
}
await page.click('.app-rail a[href="/settings"]');
await page.waitForTimeout(1300);
check((await open(page)) === 'false', 'other pages (Settings) do not open it');
await page.close();

page = await browser.newPage({ viewport: { width: 390, height: 800 } });
await page.addInitScript(() => { localStorage.setItem('tvshell.off.phone-categories', '1'); });
await page.goto(base);
await page.click('.app-rail a[href$="/vod"]');
await page.waitForTimeout(1300);
check((await open(page)) === 'false', 'with the switch off, nothing opens by itself');
check(!/Categories/.test(await page.evaluate(() => getComputedStyle(document.querySelector('.context-drawer-toggle'), '::after').content)), 'and the icon has no label');
await browser.close(); srv.close();
console.log(failures ? `FAILED (${failures})` : 'all passed');
process.exit(failures ? 1 : 0);
