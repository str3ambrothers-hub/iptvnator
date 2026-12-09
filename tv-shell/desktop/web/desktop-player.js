/*
 * The Windows app's stand-in for the Fire TV app's built-in player (NativePlayerActivity and
 * PreviewPlayer). tv.js sends it the same messages it sends the Fire TV app's native bridge:
 *   onSilentPlayback(url, title, startSeconds)   full-screen player (start 0 = from the beginning)
 *   previewStart(url, l, t, w, h, vw) / previewStop()   corner picture in the guide
 *   setServers(active, other)               main / backup server, so a stream that will not load can move
 *   setBuffer('normal'|'large'|'xlarge')    how far ahead to download
 *   toast, openExternal, ... (small helpers)
 * and it answers the page the way the Fire TV app does: __tvNativeClosed(zap), __tvServerSet(url).
 * Plays HLS with hls.js, raw MPEG-TS live with mpegts.js, and everything else (mp4, mkv) directly.
 */
(function () {
    'use strict';
    if (!window.__STREAMBROS_DESKTOP) return;

    var BASE = new URL('tvshell-desktop/', document.baseURI).toString();
    var servers = { active: '', other: '' };
    var level = 'normal';
    var full = null;
    var preview = null;
    var libs = {};

    // ------------------------------------------------------------------ helpers
    function loadScript(name, src) {
        if (libs[name]) return libs[name];
        libs[name] = new Promise(function (resolve, reject) {
            var el = document.createElement('script');
            el.src = BASE + src;
            el.onload = function () { resolve(true); };
            el.onerror = function () { reject(new Error('could not load ' + src)); };
            document.head.appendChild(el);
        });
        return libs[name];
    }
    function looksLive(url) { return !!url && url.indexOf('/movie/') < 0 && url.indexOf('/series/') < 0; }
    function isHls(url) { return /\.m3u8(\?|#|$)/i.test(url); }
    function isTs(url) { return /\.ts(\?|#|$)/i.test(url); }
    function origin(url) { try { return new URL(url).origin; } catch (e) { return ''; } }

    /** Troubleshooting messages stay off unless localStorage['debug-text'] = 'on'. */
    function debugTextOn() {
        try { return localStorage.getItem('debug-text') === 'on'; } catch (e) { return false; }
    }
    function toast(text, ms) {
        var el = document.getElementById('tv-desktop-toast');
        if (!el) {
            el = document.createElement('div');
            el.id = 'tv-desktop-toast';
            el.style.cssText = 'position:fixed;left:50%;bottom:48px;transform:translateX(-50%);z-index:2147483647;max-width:70vw;' +
                'padding:12px 20px;border-radius:10px;background:rgba(20,24,33,.94);color:#fff;font:500 15px/1.35 sans-serif;pointer-events:none;box-shadow:0 4px 18px rgba(0,0,0,.5)';
            document.body.appendChild(el);
        }
        el.textContent = text;
        el.style.display = 'block';
        clearTimeout(toast.timer);
        toast.timer = setTimeout(function () { el.style.display = 'none'; }, ms || 3500);
    }

    /** The same stream on the other server; null when there is none or the stream is not on the active one. */
    function otherUrl(url) {
        if (!servers.active || !servers.other || !url) return null;
        var from = servers.active.replace(/\/+$/, '');
        var to = servers.other.replace(/\/+$/, '');
        if (url.indexOf(from) !== 0) {
            // Already on the other server (a flip happened earlier): the page may not know yet.
            if (url.indexOf(to) === 0) return null;
            return null;
        }
        return to + url.slice(from.length);
    }
    function flipServers() {
        var moved = servers.other;
        servers = { active: servers.other, other: servers.active };
        try { if (typeof window.__tvServerSet === 'function') window.__tvServerSet(moved); } catch (e) { /* ignore */ }
    }

    // ------------------------------------------------------------------ one playback
    /**
     * Plays `url` in `video`; calls onFail(reason) on an error or a stall. Returns { stop() }.
     * The caller decides what a failure means (retry, move to the other server, give up).
     */
    function attach(video, url, live, onFail, onPlaying) {
        var stopped = false;
        var hls = null;
        var ts = null;
        var stallTimer = 0;
        function fail(reason) { if (!stopped) { stopped = true; var pos = live ? 0 : (video.currentTime || 0); teardown(); onFail(reason, pos); } }
        function teardown() {
            clearTimeout(stallTimer);
            try { if (hls) hls.destroy(); } catch (e) { /* ignore */ }
            try { if (ts) { ts.pause(); ts.unload(); ts.detachMediaElement(); ts.destroy(); } } catch (e) { /* ignore */ }
            hls = null; ts = null;
            try { video.removeAttribute('src'); video.load(); } catch (e) { /* ignore */ }
        }
        // A stream that sits without picture for 15 seconds counts as stuck (as on the Fire TV).
        function armStall() {
            clearTimeout(stallTimer);
            stallTimer = setTimeout(function () { fail('stalled'); }, 15000);
        }
        video.onwaiting = armStall;
        video.onstalled = armStall;
        video.onplaying = function () { clearTimeout(stallTimer); if (onPlaying) onPlaying(); };
        video.oncanplay = function () { clearTimeout(stallTimer); };
        video.onerror = function () { fail('media error ' + (video.error ? video.error.code : '?')); };
        armStall();

        var buffered = level === 'xlarge' ? 2 : (level === 'large' ? 1 : 0);
        if (isHls(url)) {
            loadScript('hls', 'hls.min.js').then(function () {
                if (stopped) return;
                var H = window.Hls;
                if (!H || !H.isSupported()) { video.src = url; video.play().catch(function () {}); return; }
                var cfg = {
                    enableWorker: true,
                    maxBufferLength: live ? [30, 40, 60][buffered] : [60, 120, 240][buffered],
                    maxMaxBufferLength: live ? [60, 60, 90][buffered] : [120, 240, 480][buffered],
                    maxBufferSize: [60, 80, 120][buffered] * 1000 * 1000,
                    backBufferLength: 30,
                    liveSyncDurationCount: [3, 5, 7][buffered],
                    manifestLoadingMaxRetry: 2,
                    levelLoadingMaxRetry: 2,
                    fragLoadingMaxRetry: 3,
                };
                hls = new H(cfg);
                hls.on(H.Events.ERROR, function (event, data) {
                    if (data && data.fatal) fail('hls ' + data.type + ' ' + (data.details || ''));
                });
                hls.loadSource(url);
                hls.attachMedia(video);
                video.play().catch(function () {});
            }, function (e) { fail(String(e && e.message || e)); });
        } else if (live && isTs(url)) {
            loadScript('mpegts', 'mpegts.js').then(function () {
                if (stopped) return;
                var M = window.mpegts;
                if (!M || !M.isSupported()) { video.src = url; video.play().catch(function () {}); return; }
                var stash = [0, 1.5, 4][buffered] * 1024 * 1024;
                ts = M.createPlayer({ type: 'mpegts', isLive: true, url: url },
                    stash ? { enableWorker: true, enableStashBuffer: true, stashInitialSize: stash, liveBufferLatencyChasing: false }
                          : { enableWorker: true, enableStashBuffer: false, liveBufferLatencyChasing: true });
                ts.on(M.Events.ERROR, function (type, detail) { fail('mpegts ' + type + ' ' + detail); });
                ts.attachMediaElement(video);
                ts.load();
                ts.play();
            }, function (e) { fail(String(e && e.message || e)); });
        } else {
            video.src = url;
            video.play().catch(function () {});
        }
        return { stop: function () { stopped = true; teardown(); } };
    }

    /**
     * Retries and server moves, like the Fire TV player: up to four tries; from the third the same
     * stream is tried on the other server, then back and forth.
     */
    function playWithRetries(video, startUrl, live, hooks) {
        var tries = 0, url = startUrl, current = null, timer = 0, closed = false, resumeAt = 0;
        function start() {
            if (closed) return;
            if (resumeAt > 2) {
                // A movie that broke part way carries on from there.
                var at = resumeAt;
                video.addEventListener('loadedmetadata', function once() { video.removeEventListener('loadedmetadata', once); try { video.currentTime = at; } catch (e) { /* ignore */ } });
            }
            current = attach(video, url, live, function (reason, pos) {
                if (closed) return;
                if (pos > 2) resumeAt = pos;
                tries += 1;
                hooks.status('Trying again (' + tries + ' of 4)...');
                if (tries >= 4) { hooks.gaveUp(reason); return; }
                if (tries >= 2) {
                    var moved = otherUrl(url);
                    if (moved) { url = moved; flipServers(); hooks.status('Trying the other server...'); }
                }
                timer = setTimeout(start, 1200 * tries);
            }, function () { hooks.playing(); });
        }
        start();
        return {
            stop: function () { closed = true; clearTimeout(timer); if (current) current.stop(); },
            retry: function () { tries = 0; closed = false; start(); },
        };
    }

    // ------------------------------------------------------------------ full screen
    function openFull(url, title) {
        closeFull(0, true);
        closePreview();
        var live = looksLive(url);
        var root = document.createElement('div');
        root.id = 'tv-desktop-player';
        root.style.cssText = 'position:fixed;inset:0;z-index:2147483000;background:#000;color:#fff;font:500 16px/1.3 sans-serif;user-select:none';
        var video = document.createElement('video');
        video.setAttribute('data-tv-desktop', '');
        video.style.cssText = 'width:100%;height:100%;background:#000;object-fit:contain';
        video.autoplay = true;
        video.playsInline = true;
        root.appendChild(video);

        var bar = document.createElement('div');
        bar.style.cssText = 'position:absolute;left:0;right:0;bottom:0;padding:18px 28px;display:flex;gap:16px;align-items:center;' +
            'background:linear-gradient(transparent,rgba(0,0,0,.85));transition:opacity .25s';
        function button(label) {
            var b = document.createElement('button');
            b.type = 'button';
            b.textContent = label;
            b.style.cssText = 'border:0;border-radius:8px;padding:8px 16px;background:rgba(255,255,255,.16);color:#fff;font:600 16px sans-serif;cursor:pointer';
            return b;
        }
        var back = button('←  Back');
        back.style.cssText += ';position:absolute;top:24px;left:24px;background:rgba(0,0,0,.7)';
        var playBtn = button('Pause');
        var seek = document.createElement('input');
        seek.type = 'range'; seek.min = '0'; seek.max = '1000'; seek.value = '0';
        seek.style.cssText = 'flex:1;display:' + (live ? 'none' : 'block');
        var clock = document.createElement('span');
        clock.style.cssText = 'min-width:120px;text-align:right;display:' + (live ? 'none' : 'block');
        var nameEl = document.createElement('span');
        nameEl.textContent = title || '';
        nameEl.style.cssText = 'flex:' + (live ? '1' : '0 1 30%') + ';overflow:hidden;text-overflow:ellipsis;white-space:nowrap;opacity:.9';
        var mute = button('Sound');
        var fs = button('Full screen');
        bar.appendChild(playBtn); bar.appendChild(nameEl); bar.appendChild(seek); bar.appendChild(clock); bar.appendChild(mute); bar.appendChild(fs);
        root.appendChild(bar);
        root.appendChild(back);
        var msg = document.createElement('div');
        msg.style.cssText = 'position:absolute;left:50%;top:50%;transform:translate(-50%,-50%);text-align:center;font:600 20px/1.5 sans-serif;text-shadow:0 2px 8px #000';
        msg.textContent = 'Loading...';
        root.appendChild(msg);
        var retryBtn = button('Try again');
        retryBtn.style.display = 'none';
        retryBtn.style.cssText += ';position:absolute;left:50%;top:62%;transform:translateX(-50%)';
        root.appendChild(retryBtn);
        document.body.appendChild(root);

        var zap = 0, hideTimer = 0;
        function showControls() {
            bar.style.opacity = '1'; back.style.opacity = '1'; root.style.cursor = '';
            clearTimeout(hideTimer);
            hideTimer = setTimeout(function () {
                if (!video.paused) { bar.style.opacity = '0'; back.style.opacity = '0'; root.style.cursor = 'none'; }
            }, 4000);
        }
        function controlsShown() { return bar.style.opacity !== '0'; }
        function fmt(s) { s = Math.max(0, Math.floor(s || 0)); var m = Math.floor(s / 60); return (m >= 60 ? Math.floor(m / 60) + ':' + String(m % 60).padStart(2, '0') : m) + ':' + String(s % 60).padStart(2, '0'); }
        var playback = playWithRetries(video, url, live, {
            status: function (t) { msg.textContent = t; msg.style.display = 'block'; retryBtn.style.display = 'none'; },
            playing: function () { msg.style.display = 'none'; retryBtn.style.display = 'none'; },
            gaveUp: function (reason) {
                msg.textContent = 'This stream will not play (' + reason + '). Try again, or go back and pick another.';
                msg.style.display = 'block'; retryBtn.style.display = 'block';
            },
        });
        retryBtn.onclick = function () { msg.textContent = 'Loading...'; retryBtn.style.display = 'none'; playback.retry(); };
        function toggle() { if (video.paused) video.play().catch(function () {}); else video.pause(); showControls(); }
        playBtn.onclick = toggle;
        video.onclick = toggle;
        video.addEventListener('play', function () { playBtn.textContent = 'Pause'; });
        video.addEventListener('pause', function () { playBtn.textContent = 'Play'; showControls(); });
        video.addEventListener('timeupdate', function () {
            if (live || !isFinite(video.duration) || !video.duration) return;
            seek.value = String(Math.round(1000 * video.currentTime / video.duration));
            clock.textContent = fmt(video.currentTime) + ' / ' + fmt(video.duration);
        });
        seek.oninput = function () { if (isFinite(video.duration)) video.currentTime = video.duration * Number(seek.value) / 1000; };
        mute.onclick = function () { video.muted = !video.muted; mute.textContent = video.muted ? 'Muted' : 'Sound'; };
        fs.onclick = function () { toggleFullscreen(); };
        back.onclick = function () { closeFull(0); };
        root.addEventListener('mousemove', showControls);
        showControls();

        function onKey(e) {
            var k = e.key;
            if (e.type !== 'keydown') { e.stopImmediatePropagation(); return; }
            var handled = true;
            if (k === 'Escape' || k === 'Backspace' || k === 'F9' || k === 'BrowserBack') closeFull(0);
            else if (live && (k === 'PageUp' || (!controlsShown() && k === 'ArrowUp'))) closeFull(-1);
            else if (live && (k === 'PageDown' || (!controlsShown() && k === 'ArrowDown'))) closeFull(1);
            else if (k === ' ' || k === 'Enter' || k === 'MediaPlayPause' || k === 'F8') { if (k === 'Enter' && !controlsShown()) showControls(); else toggle(); }
            else if (!live && k === 'ArrowLeft') { video.currentTime = Math.max(0, video.currentTime - 10); showControls(); }
            else if (!live && k === 'ArrowRight') { video.currentTime = video.currentTime + 10; showControls(); }
            else if (k === 'f' || k === 'F') toggleFullscreen();
            else if (k === 'm' || k === 'M') mute.onclick();
            else if (k === 'ArrowUp' || k === 'ArrowDown' || k === 'ArrowLeft' || k === 'ArrowRight') { showControls(); }
            else handled = false;
            // The page underneath must not react to any key while the player is up.
            e.stopImmediatePropagation();
            if (handled) e.preventDefault();
        }
        document.addEventListener('keydown', onKey, true);
        document.addEventListener('keyup', onKey, true);

        // The page's own media stops while the player is up (as when the Fire TV app leaves the page).
        try { if (window.__tvShell && window.__tvShell.setForeground) window.__tvShell.setForeground(false); } catch (e) { /* ignore */ }
        full = {
            root: root, playback: playback,
            close: function (z) {
                zap = z || 0;
                playback.stop();
                clearTimeout(hideTimer);
                document.removeEventListener('keydown', onKey, true);
                document.removeEventListener('keyup', onKey, true);
                if (document.fullscreenElement) { try { document.exitFullscreen(); } catch (e) { /* ignore */ } }
                root.remove();
            },
            zap: function () { return zap; },
        };
    }
    function toggleFullscreen() {
        try {
            if (document.fullscreenElement) document.exitFullscreen();
            else document.documentElement.requestFullscreen();
        } catch (e) { /* ignore */ }
    }
    function closeFull(zap, silent) {
        if (!full) return;
        var f = full;
        full = null;
        f.close(zap);
        if (silent) return;
        try { if (window.__tvShell && window.__tvShell.setForeground) window.__tvShell.setForeground(true); } catch (e) { /* ignore */ }
        try { if (typeof window.__tvNativeClosed === 'function') window.__tvNativeClosed(zap || 0); } catch (e) { /* ignore */ }
    }

    // ------------------------------------------------------------------ corner preview
    function closePreview() {
        if (!preview) return;
        var p = preview;
        preview = null;
        clearInterval(p.watch);
        p.playback.stop();
        p.video.remove();
    }
    function openPreview(url, left, top, width, height) {
        closePreview();
        var video = document.createElement('video');
        video.setAttribute('data-tv-desktop', '');
        video.id = 'tv-desktop-preview';
        video.autoplay = true;
        video.playsInline = true;
        video.style.cssText = 'position:fixed;z-index:2147482000;background:#000;object-fit:contain;pointer-events:none;border-radius:6px';
        function place(l, t, w, h) { video.style.left = l + 'px'; video.style.top = t + 'px'; video.style.width = w + 'px'; video.style.height = h + 'px'; }
        place(left, top, width, height);
        document.body.appendChild(video);
        var playback = playWithRetries(video, url, true, {
            status: function () {}, playing: function () {},
            gaveUp: function (reason) { if (debugTextOn()) toast('Preview would not play (' + reason + ')'); },
        });
        // Follow the picture box if the window changes size or the page scrolls.
        var watch = setInterval(function () {
            var box = document.querySelector('[data-tv-preview]');
            if (!box) return;
            var r = box.getBoundingClientRect();
            if (r.width > 8 && r.height > 8) place(r.left, r.top, r.width, r.height);
        }, 400);
        preview = { video: video, playback: playback, watch: watch };
    }

    // ------------------------------------------------------------------ VLC
    // Windows' own video playback often cannot open IPTV streams, so VLC (if installed) can play them.
    // Settings > Playback > "Video player": automatic (VLC when installed), VLC, or built-in.
    var vlcInstalled = null; // null until asked
    var vlcWhere = '';
    var lastVlc = { url: '', at: 0 };
    var lastVlcReason = '';
    function readKey(k) { try { return localStorage.getItem(k); } catch (e) { return null; } }
    function clean(m) { return m === 'vlc' || m === 'builtin' || m === 'auto' ? m : null; }
    /** Live TV and Movies/Series each have their own choice; the older single setting is the fallback. */
    function chosenMode(live) {
        return clean(readKey(live ? 'desktop-player-live' : 'desktop-player-vod')) || clean(readKey('desktop-player'));
    }
    function playerMode(live) {
        var chosen = chosenMode(live);
        if (chosen) return chosen;
        // Nothing chosen yet: Live TV uses the built-in player; Movies and Series start on VLC (the package
        // carries one), unless it is missing.
        if (live) return 'builtin';
        return vlcInstalled !== false ? 'vlc' : 'auto';
    }
    function vlcPath() { return (readKey('desktop-vlc-path') || '').trim(); }
    function api(path) { return location.origin + '/api/' + path; }
    // How VLC opens (Settings > Playback). Until something is changed there: full screen, subtitles off, English audio,
    // in front of other windows, and VLC closes when the video ends. The older default (never changed by hand) moves to this one.
    var VLC_DEFAULT_ARGS = '--fullscreen --no-spu --audio-language=eng,en --video-on-top --play-and-exit';
    var VLC_OLD_DEFAULT_ARGS = '--fullscreen --no-spu --video-on-top';
    function argsParam() { var raw = readKey('desktop-vlc-args'); var a = (raw === null || raw.trim() === VLC_OLD_DEFAULT_ARGS ? VLC_DEFAULT_ARGS : raw).trim(); return a ? '&vlcArgs=' + encodeURIComponent(a) : ''; }
    function pathParam() { var p = vlcPath(); return p ? '&vlcPath=' + encodeURIComponent(p) : ''; }
    function checkVlc(dropIfMissing) {
        return fetch(api('desktop-vlc?check=1' + pathParam()), { cache: 'no-store' }).then(function (r) { return r.json(); })
            .then(function (j) {
                // A saved location that no longer holds VLC (moved, or reinstalled elsewhere) is forgotten
                // when the app starts, so the VLC that is really there gets used.
                if (dropIfMissing === true && !j.installed && vlcPath()) {
                    try { localStorage.removeItem('desktop-vlc-path'); } catch (e) { /* ignore */ }
                    return checkVlc(false);
                }
                vlcInstalled = !!j.installed; vlcWhere = j.path || ''; return vlcInstalled;
            })
            .catch(function () { vlcInstalled = false; vlcWhere = ''; return false; });
    }
    /** Resolves true when VLC was started. */
    // The series page (Windows app) publishes the episodes that follow the one just picked; VLC then plays them in
    // turn. The picked episode's link is matched by its file name, as the page's stream can be written a little differently.
    // Kill switch: localStorage['vlc-next-episode'] = 'off'.
    function queueParam(url) {
        try {
            var q = window.__tvEpisodeQueue;
            if (!q || !q.next || !q.next.length || readKey('vlc-next-episode') === 'off') return '';
            var file = String(q.url).split('?')[0].split('/').pop();
            if (!file || String(url).indexOf(file) < 0) return '';
            return q.next.slice(0, 60).map(function (n) { return '&next=' + encodeURIComponent(n); }).join('');
        } catch (e) { return ''; }
    }
    // Continue where you left off: VLC is started at the page's saved position, and while it plays the app asks VLC
    // how far in it is and tells the page (the same message the Fire TV app sends), which saves it.
    // Kill switch: localStorage['native-resume'] = 'off'.
    var positionTimer = null;
    var positionSeq = {};
    var positionIdle = 0;
    function resumeOn() { return readKey('native-resume') !== 'off'; }
    function pollPositions() {
        fetch(api('desktop-vlc-position'), { cache: 'no-store' }).then(function (r) { return r.json(); }).then(function (list) {
            var open = false;
            (list || []).forEach(function (e) {
                if (!e.closed) open = true;
                if (positionSeq[e.tail] === e.seq) return;
                positionSeq[e.tail] = e.seq;
                if (!e.closed && typeof window.__tvNativePosition === 'function') window.__tvNativePosition(e.tail, e.position, e.length);
            });
            positionIdle = open ? 0 : positionIdle + 1;
            if (positionIdle >= 3 && positionTimer) { clearInterval(positionTimer); positionTimer = null; }
        }).catch(function () { /* try again at the next tick */ });
    }
    function trackPositions() {
        positionIdle = 0;
        if (!positionTimer) positionTimer = setInterval(pollPositions, 2500);
    }
    function openInVlc(url, title, startSeconds) {
        var cache = level === 'xlarge' ? 15000 : level === 'large' ? 5000 : 1500;
        var track = resumeOn() && !looksLive(url);
        var resume = '';
        if (track) resume = '&track=1' + (startSeconds > 5 ? '&start=' + Math.floor(startSeconds) : '');
        return fetch(api('desktop-vlc?cache=' + cache + '&title=' + encodeURIComponent(title || '') + '&url=' + encodeURIComponent(url) + pathParam() + argsParam() + queueParam(url) + resume), { cache: 'no-store' })
            .then(function (r) { return r.json(); })
            .then(function (j) { if (j && j.reason === 'not-installed') vlcInstalled = false; lastVlcReason = (j && j.reason) || ''; if (j && j.ok && track) trackPositions(); return !!(j && j.ok); })
            .catch(function () { lastVlcReason = 'no-answer'; return false; });
    }
    /** The page's own video must not keep downloading behind VLC. */
    function pausePage() {
        try { if (window.__tvShell && window.__tvShell.setForeground) { window.__tvShell.setForeground(false); window.__tvShell.setForeground(true); } } catch (e) { /* ignore */ }
        document.querySelectorAll('video,audio').forEach(function (m) { if (m.id !== 'tv-desktop-preview' && !m.hasAttribute('data-tv-desktop')) { try { m.pause(); } catch (e) { /* ignore */ } } });
    }
    function wantsVlc(live) { var m = playerMode(live); return m === 'vlc' || (m === 'auto' && vlcInstalled === true); }
    function playStream(url, title, startSeconds) {
        var mode = playerMode(looksLive(url));
        if (mode === 'builtin' || (mode === 'auto' && vlcInstalled === false)) { openFull(url, title); return; }
        var now = Date.now();
        if (lastVlc.url === url && now - lastVlc.at < 4000) { pausePage(); return; } // the page repeats itself
        lastVlc = { url: url, at: now };
        pausePage();
        openInVlc(url, title, startSeconds).then(function (ok) {
            if (ok) { if (debugTextOn()) toast('Opened in VLC'); return; }
            if (mode === 'auto' || !chosenMode(looksLive(url))) { openFull(url, title); return; }
            if (lastVlcReason === 'start-failed') toast('VLC was found but would not start. Choose the built-in player in Settings > Playback, and tell support (see the log in %LOCALAPPDATA%\\StreamBros).', 10000);
            else toast('VLC was not found (' + (lastVlcReason || 'no reason') + '). Choose the built-in player in Settings > Playback.', 8000);
        });
    }
    checkVlc(true);
    window.addEventListener('focus', function () { checkVlc(false); });
    window.addEventListener('storage', function (e) { if (e.key === 'desktop-vlc-path') checkVlc(false); });
    window.__tvDesktopRecheckVlc = checkVlc; // Settings calls this after the path is typed // VLC may have just been installed

    // ------------------------------------------------------------------ the bridge tv.js talks to
    function handle(command, args) {
        switch (command) {
            case 'onSilentPlayback': if (args[0]) playStream(String(args[0]), String(args[1] || ''), +args[2] || 0); break;
            case 'previewStart': if (args[0] && !wantsVlc(true)) openPreview(String(args[0]), +args[1] || 0, +args[2] || 0, +args[3] || 0, +args[4] || 0); break;
            case 'previewStop': closePreview(); break;
            case 'setServers': servers = { active: String(args[0] || ''), other: String(args[1] || '') }; break;
            case 'setBuffer': level = (args[0] === 'large' || args[0] === 'xlarge') ? args[0] : 'normal'; break;
            case 'toast': toast(String(args[0] || '')); break;
            case 'showExitHint': toast('Close the window to leave StreamBros.'); break;
            case 'openExternal':
                if (args[0]) {
                    var ext = String(args[0]);
                    openInVlc(ext, String(args[1] || '')).then(function (ok) {
                        if (ok) { pausePage(); toast('Opened in VLC'); return; }
                        try { if (navigator.clipboard) navigator.clipboard.writeText(ext); } catch (e) { /* ignore */ }
                        toast('VLC was not found. The stream address was copied; paste it into your player.', 6000);
                    });
                }
                break;
            default: break; // onReady, onUrlCopied, onPlaybackError, setKeepScreenOn, keyboard, exitApp, openSettings
        }
    }
    window.__tvDesktopBridge = {
        postMessage: function (json) {
            try { var m = JSON.parse(json); handle(m[0], m.slice(1)); } catch (e) { /* ignore */ }
        },
        // For tests.
        state: function () { return { full: !!full, preview: !!preview, servers: servers, level: level, vlc: vlcInstalled, vlcWhere: vlcWhere }; },
    };
    // Anything tv.js sent before this file was loaded.
    var queued = window.__tvDesktopQueue || [];
    window.__tvDesktopQueue = null;
    queued.forEach(function (json) { window.__tvDesktopBridge.postMessage(json); });
})();
