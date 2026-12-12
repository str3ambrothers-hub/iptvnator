/*
 * StreamBros Cast (phone build): loaded after tv.js, adds a Cast button for streams the web player plays
 * (the built-in player has its own Cast button in NativePlayerActivity).
 * The phone only tells the TV the stream address; the TV fetches and plays it itself.
 * Kill switch: localStorage 'tvshell.off.phone-cast' = '1'.
 */
(function () {
    'use strict';
    try {
        if (localStorage.getItem('tvshell.off.phone-cast') === '1') return;
    } catch (e) { /* ignore */ }

    // The StreamBros behaviours in the web app (username/password sign-in on the built-in servers, server
    // backup, big-catalogue handling, guide changes) are all switched on by this class, as in the TV app.
    // The TV look itself (cursor, remote keys, focus) comes from tv.js, which the phone build does not load.
    document.documentElement.classList.add('tv-shell');
    document.documentElement.classList.add('streambros-phone');

    // Categories: the panel of categories is a drawer on a phone, opened by an icon in the top bar. The icon now says what it is,
    // and picking Live TV, Movies or Series in the bottom bar opens the drawer straight away (it closes again once a category is picked).
    // Kill switch: localStorage 'tvshell.off.phone-categories' = '1'.
    try {
        if (localStorage.getItem('tvshell.off.phone-categories') !== '1') {
            var cs = document.createElement('style');
            cs.setAttribute('data-phone-categories', '');
            cs.textContent = '@media (max-width:640px){' +
                'html.streambros-phone .context-drawer-toggle{display:inline-flex!important;align-items:center!important;justify-content:center!important;width:auto!important;min-width:48px!important;padding:0 14px 0 8px!important;border-radius:24px!important}' +
                'html.streambros-phone .context-drawer-toggle::after{content:"Categories";font-size:14px;font-weight:500;margin-left:2px;white-space:nowrap}' +
                '}';
            (document.head || document.documentElement).appendChild(cs);

            var SECTION = /\/xtreams\/[^/]+\/(live|vod|series)\/?$/;
            document.addEventListener('click', function (e) {
                var a = e.target && e.target.closest ? e.target.closest('a') : null;
                if (!a || !a.closest('.app-rail')) return;
                var path = (a.getAttribute('href') || '').split('?')[0];
                if (!SECTION.test(path)) return;
                // The page changes first (and closes the drawer when it has finished changing), then the drawer is opened.
                // The drawer is shut by the page when a navigation ends, so it is opened only after the address
                // has been the section's for a moment (a lazy-loaded section can take a while the first time).
                var tries = 0, since = 0;
                (function openWhenReady() {
                    var toggle = document.querySelector('.context-drawer-toggle');
                    if (SECTION.test(location.pathname) && toggle && toggle.offsetParent !== null) {
                        if (!since) since = Date.now();
                        if (Date.now() - since >= 450) {
                            if (toggle.getAttribute('aria-expanded') !== 'true') toggle.click();
                            return;
                        }
                    } else {
                        since = 0;
                    }
                    if (++tries < 40) setTimeout(openWhenReady, 150);
                })();
            }, true);
        }
    } catch (e) { /* ignore */ }

    // Phone layout. The guide's keyboard-hint bar is no use on a touch screen. Turned sideways, the screen is only
    // ~400 px tall, so the guide gets what the header, the info strip and the toolbar leave over: compact those.
    // Kill switch: localStorage 'tvshell.off.phone-layout' = '1'.
    try {
        if (localStorage.getItem('tvshell.off.phone-layout') !== '1') {
            var st = document.createElement('style');
            st.setAttribute('data-phone-layout', '');
            st.textContent =
                'html.streambros-phone .epg-guide__keys{display:none!important}' +
                // tv.js draws a remote-control focus ring on whatever it focuses first; on a touch screen that is just noise.
                'html.streambros-phone .tv-focus{outline:none!important;box-shadow:none!important}' +
                // Touch pop-up tooltips sit on top of the menu bar and catch the next swipe; the names are written under the icons anyway.
                'html.streambros-phone .mat-mdc-tooltip-surface,html.streambros-phone mat-tooltip-component,html.streambros-phone .mat-mdc-tooltip-panel{display:none!important;pointer-events:none!important}' +
                // Menu links are draggable by default; a swipe that starts on one must scroll the menu instead.
                'html.streambros-phone .app-rail a,html.streambros-phone .app-rail button{-webkit-user-drag:none!important;-webkit-touch-callout:none!important;-webkit-user-select:none!important;user-select:none!important}' +
                // Portrait: the section bar (Live TV, Movies, ...) goes to the bottom, where the thumb is.
                '@media (max-width:640px){' +
                'html.streambros-phone .workspace-shell{grid-template-rows:56px minmax(0,1fr) auto auto!important}' +
                'html.streambros-phone app-workspace-shell-header{grid-row:1!important}' +
                'html.streambros-phone .workspace-body{grid-row:2!important}' +
                'html.streambros-phone app-workspace-shell-rail{grid-row:3!important}' +
                'html.streambros-phone app-workspace-shell-rail .app-rail{border-bottom:none!important;border-top:1px solid var(--mat-sys-outline-variant)}' +
                // The TV app writes the name under every icon; the phone bar does too (it scrolls sideways when
                // they do not all fit). Settings is no longer pinned over the end of the bar: it covered Advanced search.
                'html.streambros-phone:not(.rail-labels-off) app-workspace-shell-rail .app-rail{height:auto!important;min-height:58px!important;align-items:stretch!important}' +
                'html.streambros-phone:not(.rail-labels-off) app-workspace-shell-rail-links .portal-rail-link,html.streambros-phone:not(.rail-labels-off) .rail-footer .rail-shortcut{width:62px!important;height:auto!important;min-height:48px!important;padding:5px 2px!important;flex-direction:column!important;gap:2px!important;box-sizing:border-box!important;flex:0 0 auto!important}' +
                'html.streambros-phone:not(.rail-labels-off) .rail-label{display:-webkit-box!important;-webkit-box-orient:vertical;-webkit-line-clamp:2;overflow:hidden;max-width:100%;font-size:10px;line-height:1.1;font-weight:500;text-align:center;word-break:break-word}' +
                'html.streambros-phone .rail-footer{position:static!important;margin-left:0!important;padding-left:0!important;background:none!important}' +
                '}' +
                // The guide's corner picture box stays out of sight until a channel is selected into it.
                'html.streambros-phone:not(.sb-preview) .epg-guide__preview{visibility:hidden!important}' +
                // ...and the space the TV layout keeps free for it is only kept while a channel is showing there.
                'html.streambros-phone .epg-guide-host.has-preview .epg-guide__head{min-height:0!important;padding-right:0!important}' +
                'html.streambros-phone .epg-guide__preview{width:260px!important;height:146px!important}' +
                // Portrait: the picture sits above the toolbar.
                'html.streambros-phone.sb-preview .epg-guide-host.has-preview .epg-guide__head{padding-top:160px!important}' +
                '@media (orientation:landscape) and (max-height:520px){' +
                'html.streambros-phone .guide-toolbar{min-height:40px!important;padding:2px 12px!important}' +
                // The side menu is taller than a landscape phone: tighter items so more of it (Advanced search) shows; it scrolls for the rest.
                'html.streambros-phone:not(.rail-labels-off) app-workspace-shell-rail-links .portal-rail-link,html.streambros-phone:not(.rail-labels-off) .rail-footer .rail-shortcut{min-height:42px!important;padding:3px 3px!important;gap:1px!important}' +
                'html.streambros-phone:not(.rail-labels-off) .rail-label{font-size:10px!important}' +
                // Landscape: the picture sits beside the toolbar instead.
                'html.streambros-phone .epg-guide__preview{width:224px!important;height:126px!important}' +
                'html.streambros-phone.sb-preview .epg-guide-host.has-preview .epg-guide__head{padding-top:0!important;padding-right:240px!important;min-height:140px!important}' +
                'html.streambros-phone .content-container.is-guide > .video-player{max-height:56px!important;overflow:hidden!important}' +
                '}';
            (document.head || document.documentElement).appendChild(st);
        }
    } catch (e) { /* ignore */ }

    // Menu bar scrolling: the browser's own swipe handling only worked on the bar's thin edge on real phones
    // (items under the finger swallowed it), so the bar scrolls by our own drag handling instead, from anywhere on it.
    // Bottom bar in portrait scrolls sideways, side menu in landscape scrolls up and down; a tap still opens the item.
    // Kill switch: localStorage 'tvshell.off.phone-layout' = '1' (also turns off the layout above).
    try {
        if (localStorage.getItem('tvshell.off.phone-layout') !== '1') {
            var ts = document.createElement('style');
            ts.setAttribute('data-phone-rail-touch', '');
            ts.textContent = 'html.streambros-phone .app-rail,html.streambros-phone .app-rail *{touch-action:none!important}';
            (document.head || document.documentElement).appendChild(ts);
            var drag = null, lastDragAt = 0, fling = 0;
            var railAxis = function (rail) {
                // A wide, short bar (portrait, at the bottom) scrolls sideways; a tall, narrow one (landscape, at the side) up and down.
                if (rail.clientWidth > rail.clientHeight) return rail.scrollWidth > rail.clientWidth + 2 ? 'x' : null;
                return rail.scrollHeight > rail.clientHeight + 2 ? 'y' : null;
            };
            document.addEventListener('touchstart', function (e) {
                if (fling) { cancelAnimationFrame(fling); fling = 0; }
                var rail = e.target && e.target.closest ? e.target.closest('.app-rail') : null;
                if (!rail || e.touches.length !== 1) { drag = null; return; }
                var axis = railAxis(rail);
                if (!axis) { drag = null; return; }
                var t = e.touches[0];
                drag = { rail: rail, axis: axis, x: t.clientX, y: t.clientY, start: axis === 'x' ? rail.scrollLeft : rail.scrollTop, moved: false, v: 0, lastPos: axis === 'x' ? t.clientX : t.clientY, lastT: Date.now() };
            }, { capture: true, passive: true });
            document.addEventListener('touchmove', function (e) {
                if (!drag) return;
                var t = e.touches[0];
                var pos = drag.axis === 'x' ? t.clientX : t.clientY;
                var delta = pos - (drag.axis === 'x' ? drag.x : drag.y);
                if (!drag.moved && Math.abs(delta) < 8) return;
                drag.moved = true;
                if (drag.axis === 'x') drag.rail.scrollLeft = drag.start - delta; else drag.rail.scrollTop = drag.start - delta;
                var now = Date.now();
                if (now > drag.lastT) drag.v = (pos - drag.lastPos) / (now - drag.lastT);
                drag.lastPos = pos; drag.lastT = now;
                if (e.cancelable) e.preventDefault();
            }, { capture: true, passive: false });
            var endDrag = function () {
                var d = drag; drag = null;
                if (!d || !d.moved) return;
                lastDragAt = Date.now();
                var v = d.v * 16; // px per frame, then it slows down
                if (Date.now() - d.lastT > 80) return; // finger rested before lifting: no fling
                var step = function () {
                    v *= 0.95;
                    if (Math.abs(v) < 0.5) { fling = 0; return; }
                    if (d.axis === 'x') d.rail.scrollLeft -= v; else d.rail.scrollTop -= v;
                    fling = requestAnimationFrame(step);
                };
                fling = requestAnimationFrame(step);
            };
            document.addEventListener('touchend', endDrag, { capture: true, passive: true });
            document.addEventListener('touchcancel', endDrag, { capture: true, passive: true });
            // A drag that ends on an item must not also open it.
            document.addEventListener('click', function (e) {
                if (Date.now() - lastDragAt < 350 && e.target && e.target.closest && e.target.closest('.app-rail')) {
                    e.preventDefault(); e.stopPropagation();
                }
            }, true);
        }
    } catch (e) { /* ignore */ }

    // Corner preview: the box is only shown while a channel plays in it, with a Close button beside it
    // (the picture itself is drawn by the app over the page, so a button on top of it would be hidden).
    var closeBtn = null;
    setInterval(function () {
        var shell = window.__tvShell;
        var showing = !!(shell && shell.previewShowing && shell.previewShowing());
        document.documentElement.classList.toggle('sb-preview', showing);
        if (!showing) {
            if (closeBtn) { closeBtn.remove(); closeBtn = null; }
            return;
        }
        var box = document.querySelector('[data-tv-preview]');
        var r = box && box.getBoundingClientRect();
        if (!r || r.width < 8) return;
        if (!closeBtn) {
            closeBtn = document.createElement('button');
            closeBtn.id = 'sb-preview-close';
            closeBtn.textContent = '\u2715 Close';
            closeBtn.style.cssText = 'position:fixed;z-index:2147483646;padding:6px 10px;border:0;border-radius:14px;background:#000c;color:#fff;font:13px sans-serif';
            closeBtn.onclick = function () { if (shell.previewStop) shell.previewStop(); };
            document.body.appendChild(closeBtn);
        }
        closeBtn.style.top = Math.round(r.top + 6) + 'px';
        closeBtn.style.left = Math.max(4, Math.round(r.left - 78)) + 'px';
    }, 400);

    var STREAM = /(\.m3u8|\.ts|\.mp4|\.mkv|\.avi|\.mov)(\?|$)|\/(live|movie|series)\/[^/]+\/[^/]+\/\d+/i;
    var lastUrl = '';
    function note(u) {
        try {
            u = String(u);
            if (/^https?:\/\//i.test(u) && !/\/\/(127\.0\.0\.1|localhost)[:/]/.test(u) && STREAM.test(u)) {
                // Playlist chunks must not replace the manifest address.
                if (/\.ts(\?|$)/i.test(u) && /\.m3u8/i.test(lastUrl)) return;
                lastUrl = u;
            }
        } catch (e) { /* ignore */ }
    }
    var xo = XMLHttpRequest.prototype.open;
    XMLHttpRequest.prototype.open = function (m, u) { note(u); return xo.apply(this, arguments); };
    if (window.fetch) {
        var of = window.fetch;
        window.fetch = function (r) { note(r && r.url ? r.url : r); return of.apply(this, arguments); };
    }

    function video() {
        var vs = document.getElementsByTagName('video');
        for (var i = 0; i < vs.length; i++) if (vs[i].readyState > 0 || !vs[i].paused) return vs[i];
        return null;
    }
    function streamUrl() {
        var v = video();
        if (v) {
            var s = v.currentSrc || v.getAttribute('src') || '';
            if (/^https?:\/\//i.test(s) && !/\/\/(127\.0\.0\.1|localhost)[:/]/.test(s)) return s;
        }
        return lastUrl;
    }
    window.__castStreamUrl = streamUrl;

    function api(action, body) {
        return fetch('/api/cast/' + action, body
            ? { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) }
            : {}).then(function (r) { return r.json(); });
    }

    var btn, panel;
    function el(tag, css, text) {
        var e = document.createElement(tag);
        if (css) e.style.cssText = css;
        if (text) e.textContent = text;
        return e;
    }
    function close() { if (panel) { panel.remove(); panel = null; } }

    function open() {
        close();
        var url = streamUrl();
        panel = el('div', 'position:fixed;left:0;right:0;bottom:0;z-index:2147483647;background:#1b1b1f;color:#fff;font:16px sans-serif;padding:16px;border-radius:16px 16px 0 0;box-shadow:0 -4px 24px #000a;max-height:70vh;overflow:auto');
        panel.id = 'sb-cast-panel';
        panel.appendChild(el('div', 'font-weight:600;margin-bottom:8px', 'Cast to a TV'));
        var status = el('div', 'opacity:.8;margin-bottom:8px', url ? 'Searching for TVs on your Wi-Fi…' : 'Start a channel or video first, then tap Cast.');
        panel.appendChild(status);
        var list = el('div');
        panel.appendChild(list);
        var controls = el('div', 'display:flex;gap:8px;margin-top:12px');
        [['Pause / resume', 'pause'], ['Stop casting', 'stop']].forEach(function (c) {
            var b = el('button', 'flex:1;padding:12px;border-radius:8px;border:0;background:#333;color:#fff;font-size:15px', c[0]);
            b.setAttribute('data-cast-action', c[1]);
            b.onclick = function () {
                api(c[1]).then(function (r) { status.textContent = r.ok ? 'Done.' : (r.error || 'Failed'); });
            };
            controls.appendChild(b);
        });
        panel.appendChild(controls);
        var closeBtn = el('button', 'margin-top:12px;width:100%;padding:10px;border:0;background:none;color:#9cf;font-size:15px', 'Close');
        closeBtn.onclick = close;
        panel.appendChild(closeBtn);
        document.body.appendChild(panel);
        if (!url) return;
        api('devices').then(function (r) {
            var devs = (r && r.devices) || [];
            status.textContent = devs.length ? 'Tap a TV:' : 'No TVs found. Check that the phone and TV are on the same Wi-Fi, and that the TV is on.';
            devs.forEach(function (d) {
                var b = el('button', 'display:block;width:100%;text-align:left;padding:14px;margin:6px 0;border-radius:8px;border:0;background:#2d4f8f;color:#fff;font-size:16px', d.name);
                b.setAttribute('data-cast-device', d.id);
                b.onclick = function () {
                    status.textContent = 'Sending to ' + d.name + '…';
                    api('play', { id: d.id, url: streamUrl() || url, title: document.title || 'StreamBros' }).then(function (res) {
                        if (res.ok) {
                            status.textContent = 'Playing on ' + d.name + '.';
                            var v = video();
                            if (v && !v.paused) v.pause();
                        } else {
                            status.textContent = res.error || 'The TV did not accept the stream.';
                        }
                    }).catch(function () { status.textContent = 'Could not reach the cast service.'; });
                };
                list.appendChild(b);
            });
        }).catch(function () { status.textContent = 'Could not search for TVs.'; });
    }

    function tick() {
        var show = !!(video() || lastUrl) && !!document.body;
        if (show && !btn) {
            btn = el('button', 'position:fixed;right:16px;bottom:88px;z-index:2147483646;width:56px;height:56px;border-radius:28px;border:0;background:#2d4f8f;color:#fff;font-size:13px;font-weight:600;box-shadow:0 2px 10px #0008', 'Cast');
            btn.id = 'sb-cast-btn';
            btn.onclick = open;
            document.body.appendChild(btn);
        } else if (!show && btn) {
            btn.remove();
            btn = null;
        }
    }
    setInterval(tick, 1000);
})();
