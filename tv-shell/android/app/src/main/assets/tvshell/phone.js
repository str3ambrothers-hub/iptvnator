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
                '@media (orientation:landscape) and (max-height:520px){' +
                'html.streambros-phone .guide-toolbar{min-height:40px!important;padding:2px 12px!important}' +
                'html.streambros-phone .content-container.is-guide > .video-player{max-height:56px!important;overflow:hidden!important}' +
                'html.streambros-phone .epg-guide__preview{width:224px!important;height:126px!important}' +
                '}';
            (document.head || document.documentElement).appendChild(st);
        }
    } catch (e) { /* ignore */ }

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
