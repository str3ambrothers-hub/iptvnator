/** Fire TV app: the page's saved position goes to the built-in player, and where it stopped goes back to the page. */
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
    res.end('<!doctype html><title>Portal</title><body><main id="page"></main><script src="/tv.js"></script></body>');
});
await new Promise((r) => srv.listen(0, '127.0.0.1', r));
const base = `http://127.0.0.1:${srv.address().port}`;
const browser = await chromium.launch();

async function run(setup, resumeAt, queue) {
    const page = await browser.newPage({ viewport: { width: 1280, height: 720 } });
    await page.addInitScript(() => { window.__msgs = []; window.TvShell = { postMessage: (m) => window.__msgs.push(m) }; });
    if (setup) await page.addInitScript(setup);
    await page.goto(base + '/workspace/xtreams/abc-1/vod');
    await page.waitForTimeout(600);
    await page.evaluate(([r, q]) => {
        if (r) window.__tvResumeAt = r;
        if (q) window.__tvEpisodeQueue = q;
        const v = document.createElement('video');
        v.src = location.origin + '/movie/user/pass/123.mkv?x=1';
        document.getElementById('page').appendChild(v);
    }, [resumeAt, queue]);
    await page.waitForTimeout(900);
    return page;
}
const silent = (page) => page.evaluate(() => window.__msgs.map((m) => { try { return JSON.parse(m); } catch (e) { return []; } }).filter((a) => a[0] === 'onSilentPlayback'));

let page = await run(null, { tail: '123.mkv', seconds: 754 });
let s = await silent(page);
check(s.length === 1, 'the movie is handed to the built-in player');
check(s[0] && s[0][3] === 754, 'with the saved position (754 s)');
const got = await page.evaluate(() => new Promise((resolve) => {
    document.addEventListener('tvshell:native-position', (e) => resolve(e.detail));
    window.__tvNativePosition('http://x/movie/user/pass/123.mkv?x=1', 1200.5, 6000);
}));
check(got.tail === '123.mkv' && got.positionSeconds === 1200.5 && got.durationSeconds === 6000, 'where it stopped is passed back to the page');
await page.close();

page = await run(null, { tail: '999.mkv', seconds: 754 });
s = await silent(page);
check(s[0] && s[0][3] === 0, 'a position saved for another stream is not used');
await page.close();

page = await run(null, null);
s = await silent(page);
check(s[0] && s[0][3] === 0, 'with nothing saved it starts at the beginning');
await page.close();

page = await run(() => { try { localStorage.setItem('native-resume', 'off'); } catch (e) { /* ignore */ } }, { tail: '123.mkv', seconds: 754 });
s = await silent(page);
check(s[0] && s[0][3] === 0, 'with the switch off it starts at the beginning');
check(!(await page.evaluate(() => new Promise((resolve) => {
    let hit = false; document.addEventListener('tvshell:native-position', () => { hit = true; });
    window.__tvNativePosition('http://x/movie/u/p/123.mkv', 5, 60); setTimeout(() => resolve(hit), 100);
}))), 'and nothing is passed back');
await page.close();

const q = { url: 'http://h/movie/user/pass/123.mkv', next: ['http://h/series/u/p/124.mkv', 'http://h/series/u/p/125.mkv', 'javascript:alert(1)'] };
page = await run(null, null, q);
s = await silent(page);
check(s[0] && s[0][4] === 'http://h/series/u/p/124.mkv\nhttp://h/series/u/p/125.mkv', 'the episodes that follow go to the built-in player (web links only): ' + JSON.stringify(s[0] && s[0][4]));
await page.close();
page = await run(null, null, { url: 'http://h/movie/user/pass/999.mkv', next: ['http://h/series/u/p/124.mkv'] });
s = await silent(page);
check(s[0] && s[0][4] === '', 'a queue made for another episode is not used');
await page.close();
page = await run(() => { try { localStorage.setItem('native-next-episode', 'off'); } catch (e) { /* ignore */ } }, null, q);
s = await silent(page);
check(s[0] && s[0][4] === '', 'with the next-episode switch off nothing follows');
await page.close();

// The page can hand a movie or episode over before it builds any player of its own.
page = await browser.newPage({ viewport: { width: 1280, height: 720 } });
await page.addInitScript(() => { window.__msgs = []; window.TvShell = { postMessage: (m) => window.__msgs.push(m) }; });
await page.goto(base + '/workspace/xtreams/abc-1/series/5');
await page.waitForTimeout(600);
const direct = await page.evaluate(() => {
    window.__tvResumeAt = { tail: '124.mkv', seconds: 300 };
    const a = window.__tvOpenNative('http://h/series/u/p/124.mkv', 'Ep 2');
    const b = window.__tvOpenNative('http://h/series/u/p/124.mkv', 'Ep 2'); // the same tap twice opens it once
    const live = window.__tvOpenNative('http://h/live/u/p/9.ts', 'Channel');
    return { a, b, live };
});
s = await silent(page);
check(direct.a === true && s.length === 1 && s[0][1] === 'http://h/series/u/p/124.mkv' && s[0][3] === 300, 'a movie or episode goes straight to the built-in player with its saved position');
check(direct.b === false, 'the same stream is not opened twice');
check(direct.live === false, 'a live channel stays with the page');
await page.close();
page = await browser.newPage({ viewport: { width: 1280, height: 720 } });
await page.addInitScript(() => { window.__msgs = []; window.TvShell = { postMessage: (m) => window.__msgs.push(m) }; try { localStorage.setItem('native-direct', 'off'); } catch (e) { /* ignore */ } });
await page.goto(base + '/workspace/xtreams/abc-1/series/5');
await page.waitForTimeout(600);
check((await page.evaluate(() => window.__tvOpenNative('http://h/series/u/p/125.mkv', 'x'))) === false, 'with the switch off the page plays it itself');
await page.close();

await browser.close(); srv.close();
console.log(failures ? `FAILED (${failures})` : 'all passed');
process.exit(failures ? 1 : 0);
