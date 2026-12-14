/*
 * IPTVnator TV shell — remote-control layer.
 *
 * Loaded by the shell's local server before the Angular bundle (same-origin
 * script, so the app's CSP `script-src 'self'` allows it). It does not touch
 * IPTVnator's code: it only listens to key events and drives focus.
 *
 *   D-pad            → spatial navigation between the app's focusable elements
 *                      (Android's FocusFinder algorithm), with "scroll and look
 *                      again" for virtual-scroll lists.
 *   Center / Enter   → activation (native for buttons/links, synthesized click
 *                      for elements this layer made focusable, fullscreen on a
 *                      focused <video> — external player when it cannot play the
 *                      format (or video.js is in error) —,
 *                      soft keyboard on text fields).
 *   Back             → window.__tvShell.back(): closes overlays (Escape), leaves
 *                      fullscreen, goes back in history, finally asks the shell
 *                      to exit.
 *   Menu             → window.__tvShell.menu(): context menu on the focused item.
 *   Media keys       → window.__tvShell.media('playpause' | 'rewind' | ...).
 *
 * Android exposes `window.TvShell.postMessage` on the local origin. Without it
 * (plain browser) a console stub is used and F9/F10/F8/F7 emulate Back/Menu/
 * Play-Pause/External player.
 */
(function () {
    'use strict';

    if (window.__tvShell) {
        return;
    }

    var DIR = { ArrowLeft: 'left', ArrowRight: 'right', ArrowUp: 'up', ArrowDown: 'down' };
    var FOCUS_CLASS = 'tv-focus';
    var MADE_FOCUSABLE = 'data-tv-focusable';
    var MEDIA_URL_RE = /\.(m3u8|m3u|ts|mp4|mkv|avi|mov|webm|mpd|aac|mp3|flac)(\?|#|$)|\/(live|movie|movies|series|play|stream|hls|dash|radio)\//i;

    var bridge = window.TvShell || null;
    var isAndroid = !!bridge && typeof bridge.postMessage === 'function';
    // The Windows app (tv-shell/desktop): no Android bridge, but a player of its own written in JS
    // (desktop-player.js) that answers the same messages.
    var desktop = !isAndroid && !!window.__STREAMBROS_DESKTOP;
    // Windows app: the guide and lists show 12-hour times (the page reads this before it starts).
    // Kill switch: localStorage['clock-12h'] = 'off'.
    try { if (desktop && localStorage.getItem('tvshell.off.clock-12h') !== '1' && localStorage.getItem('clock-12h') !== 'off') window.__tvShell12h = true; } catch (e) { if (desktop) window.__tvShell12h = true; }
    // On some Windows PCs the system pointer is not drawn over the page, so the app draws its own arrow
    // (kill switch: localStorage['fake-pointer'] = 'off' goes back to the system pointer).
    // A TV's own browser (an LG or Samsung TV opening the Windows app over the home network): its
    // remote moves a pointer that the page does not always draw, so the app draws its own arrow there too.
    var tvBrowser = !isAndroid && !desktop && /Web0S|webOS|Tizen|SMART-?TV/i.test(navigator.userAgent || '');
    var fakePointer = (desktop || tvBrowser) && (function () { try { return localStorage.getItem('fake-pointer') !== 'off'; } catch (e) { return true; } })();
    var api = {};
    var lastRect = null; // where focus last was, for recycled/removed elements
    var lastMediaUrl = null;
    // MediaSource playback sessions (see installMediaSourceTracking): the first
    // request of a session is the stream, later ones never replace it.
    var session = null;     // { pinned, seen } while an MSE engine is attached
    var prevSession = null; // { pin, seen } of the session before it
    var lastMediaTitle = null;
    var currentVideo = null;
    var foreground = true;
    var navDepth = 0;
    var exitArmedUntil = 0;
    var lastArrowAt = 0;
    var heldArrow = null; // arrow pressed and not released yet: only its keydowns can be queued repeats
    var movePainted = true; // the last D-pad move has reached the screen (a held key waits for it)
    var keepScreenOn = false;

    // --------------------------------------------------------------- bridge
    /**
     * Tells the app which server (main or backup) the page is using and which is the other one, so
     * the built-in player can move to the other server when a stream will not load or freezes.
     * Kill switch: localStorage['server-flip'] = 'off'.
     */
    function post(json) { if (isAndroid) bridge.postMessage(json); else sendDesktop(json); }
    function pushServers() {
        var pair = null;
        try {
            if (localStorage.getItem('server-flip') !== 'off' && typeof window.__tvServers === 'function') pair = window.__tvServers();
        } catch (e) { /* none */ }
        // Buffer size chosen in Settings (Playback). Kill switch: localStorage['buffer-setting'] = 'off'.
        try {
            var level = localStorage.getItem('buffer-setting') === 'off' ? 'normal' : (localStorage.getItem('player-buffer') || 'normal');
            post(JSON.stringify(['setBuffer', level]));
        } catch (e) { /* ignore */ }
        try { post(JSON.stringify(['setServers', pair ? pair.active : '', pair ? pair.other : ''])); } catch (e) { /* ignore */ }
    }
    function native(method) {
        var args = Array.prototype.slice.call(arguments, 1);
        if (method === 'onSilentPlayback') {
            try {
                var od = window.__tvPosDebug = window.__tvPosDebug || { heard: 0, saved: 0 };
                var tl = String(args[0] || '').split('?')[0].split('/').pop();
                od.opened = tl + '@' + Math.round(Number(args[2]) || 0) + 's';
                od.openedCount = (od.openedCount || 0) + 1;
            } catch (e) { /* ignore */ }
        }
        if (isAndroid) {
            if (method === 'onSilentPlayback' || method === 'onPlaybackError' || method === 'previewStart') pushServers();
            try {
                bridge.postMessage(JSON.stringify([method].concat(args)));
            } catch (e) {
                log('bridge.' + method + ' failed');
            }
        } else if (desktop) {
            if (method === 'onSilentPlayback' || method === 'onPlaybackError' || method === 'previewStart') pushServers();
            sendDesktop(JSON.stringify([method].concat(args)));
        } else {
            log('bridge.' + method + '()');
        }
        return undefined;
    }
    /** Messages for the Windows app's player; held until desktop-player.js has loaded. */
    function sendDesktop(json) {
        if (window.__tvDesktopBridge) { window.__tvDesktopBridge.postMessage(json); return; }
        (window.__tvDesktopQueue = window.__tvDesktopQueue || []).push(json);
    }

    function log(message) {
        if (window.__tvShellDebug || !isAndroid) {
            try {
                console.log('[tvshell] ' + message);
            } catch (e) {
                /* ignore */
            }
        }
    }

    // ---------------------------------------------------------------- style
    function installStyle() {
        var style = document.createElement('style');
        style.setAttribute('data-tvshell', '');
        style.textContent =
            // A movie or series details screen takes the whole width: the category list steps aside.
            'html.tv-detail app-workspace-shell-context-sidebar{display:none!important}' +
            'html.tv-detail .workspace-body{grid-template-columns:minmax(0,1fr)!important}' +
            '.' + FOCUS_CLASS + '{outline:3px solid var(--app-focus-ring,#7cc4ff)!important;outline-offset:2px!important;' +
            'scroll-margin:32px;box-shadow:0 0 0 3px rgba(0,0,0,.55)!important;border-radius:6px}' +
            'video.' + FOCUS_CLASS + '{outline-offset:-3px!important}' +
            // In fullscreen the picture fills the screen, so a ring on it (or on the fullscreen
            // root itself) is a frame around the TV, not a focus cue. Controls inside keep theirs.
            '.' + FOCUS_CLASS + ':fullscreen,:fullscreen video.' + FOCUS_CLASS + ',' +
            '.' + FOCUS_CLASS + ':-webkit-full-screen,:-webkit-full-screen video.' + FOCUS_CLASS +
            '{outline:none!important;box-shadow:none!important}' +
            // On a TV the pointer is hidden; on a computer the mouse is a normal way to use the app.
            (desktop ?
                // Windows: always draw the pointer, whatever else in the page says (the arrow, a hand over
                // buttons and links, a text bar in fields) and keep the scrollbars.
                (fakePointer ? 'html.tv-shell,html.tv-shell *{cursor:none!important}' :
                'html.tv-shell,html.tv-shell *{cursor:default!important}' +
                'html.tv-shell button,html.tv-shell a,html.tv-shell [role="button"],html.tv-shell [role="menuitem"],html.tv-shell [role="option"],html.tv-shell [role="tab"],html.tv-shell select,html.tv-shell summary,html.tv-shell label,html.tv-shell [tabindex]:not([tabindex="-1"]){cursor:pointer!important}' +
                'html.tv-shell input:not([type="checkbox"]):not([type="radio"]):not([type="button"]),html.tv-shell textarea{cursor:text!important}')
            : 'body.tv-shell *{cursor:none!important}' +
            'body.tv-shell ::-webkit-scrollbar{width:0;height:0}') +
            (fullMotion() ? '' : LITE_MOTION_CSS);
        (document.head || document.documentElement).appendChild(style);
    }

    /** Motion a Stick pays for on every frame and a remote never needs (see the performance audit). */
    var LITE_MOTION_CSS =
        // A card, a category entry or a rail link animates its box-shadow for 180-200 ms when the
        // ring lands on it or leaves it: a style and paint pass per frame for two elements after
        // every press, on a device with no hover to need it.
        'body.tv-shell mat-card,body.tv-shell .nav-item,body.tv-shell .portal-rail-link{transition:none!important}' +
        // The LIVE dot's endless pulse restyles the page on every frame while a channel plays.
        'body.tv-shell .player-controls__live-dot{animation:none!important}' +
        // The "select a channel" placeholder bobs its icon forever: 60 compositor frames a second on
        // an idle list, and extra style work on every D-pad step while it shows.
        'body.tv-shell .empty-state-icon{animation:none!important}' +
        // Dashboard hero: the slideshow still advances every 8 s (the active dot's fill animation ends
        // and the app moves on), but as a cut: no 700 ms crossfade, no 8 s zoom of a full-width image,
        // no entrance animation, and the dot fills in one step. An idle home screen then draws about
        // one frame a second instead of sixty.
        // (Scoped to its host: the detail page's hero uses the same class names.)
        'html.tv-shell lib-dashboard-hero .hero__dot-fill::before{animation-timing-function:steps(1,end)!important}' +
        'html.tv-shell lib-dashboard-hero .hero__content{animation:none!important}' +
        'html.tv-shell lib-dashboard-hero .hero__backdrop,html.tv-shell lib-dashboard-hero .hero__backdrop-image{transition:none!important}' +
        // Blurred glass panels re-blur everything behind them on every frame they change.
        'html.tv-shell *{backdrop-filter:none!important;-webkit-backdrop-filter:none!important}';

    /** Kill switch for the motion rules: localStorage['tvshell.fullMotion'] = '1', then reload.
     *  Added in October 2026; remove it two releases later if nobody needs it. */
    function fullMotion() {
        try {
            return window.localStorage.getItem('tvshell.fullMotion') === '1';
        } catch (e) {
            return false;
        }
    }

    // ------------------------------------------------------------- geometry
    function rectOf(el) {
        var r = el.getBoundingClientRect();
        return { left: r.left, top: r.top, right: r.right, bottom: r.bottom, width: r.width, height: r.height };
    }

    // Room past the viewport edges a candidate may sit in. move() opens it in the direction of
    // travel: a virtual list keeps a few rows rendered past the fold and the next one is among them.
    var reach = { top: 0, right: 0, bottom: 0, left: 0 };

    function inView(r) {
        if (r.width < 2 || r.height < 2) return false;
        return !(r.bottom < -reach.top || r.right < -reach.left ||
            r.top > window.innerHeight + reach.bottom || r.left > window.innerWidth + reach.right);
    }

    function isVisible(el) {
        if (!el.isConnected) return false;
        // The geometry first: it rejects most of a long list before the ancestor walk and the style.
        return inView(el.getBoundingClientRect()) && isShown(el);
    }

    // Transparent native inputs retain activation while their component draws the control.
    function controlSurface(el) {
        if (el.tagName !== 'INPUT') return null;
        if (el.type === 'range' && el.classList.contains('player-controls__slider--timeline')) {
            return el.closest('.player-controls__timeline-bar');
        }
        if (!/^(checkbox|radio)$/.test(el.type)) return null;
        return el.closest('mat-checkbox,mat-radio-button,.guide-toolbar__toggle');
    }

    /** The ancestor walk and the computed style: asked only of the few elements that matter. */
    function isShown(el) {
        if (el.closest('[hidden],[inert],[aria-hidden="true"],.cdk-visually-hidden,.cdk-overlay-backdrop')) return false;
        var cs = getComputedStyle(el);
        if (cs.visibility === 'hidden' || cs.display === 'none' || cs.pointerEvents === 'none') return false;
        if (cs.opacity !== '0') return true;
        var surface = controlSurface(el);
        return !!surface && isShown(surface);
    }

    function isDisabled(el) {
        return el.disabled === true || el.getAttribute('aria-disabled') === 'true' || el.classList.contains('mat-mdc-button-disabled');
    }

    var CANDIDATE_SELECTOR = [
        'a[href]', 'button', 'input', 'select', 'textarea', 'summary', 'video', 'audio[controls]', 'iframe',
        '[tabindex]', '[contenteditable="true"]',
        '[role="button"]', '[role="link"]', '[role="option"]', '[role="menuitem"]', '[role="menuitemcheckbox"]',
        '[role="menuitemradio"]', '[role="tab"]', '[role="checkbox"]', '[role="radio"]', '[role="switch"]',
        '[role="treeitem"]', '[role="gridcell"]', '[role="slider"]', '[role="combobox"]',
        '.mat-mdc-list-item', '.mat-mdc-card', '.mat-mdc-chip', 'mat-chip', 'mat-card', '[mat-ripple]', '[matripple]', '.mat-mdc-tab'
    ].join(',');

    var INTERACTIVE_ROLE = /^(button|link|option|menuitem|menuitemcheckbox|menuitemradio|tab|checkbox|radio|switch|treeitem|gridcell|slider|combobox|textbox|searchbox|spinbutton)$/;

    var NATIVE_FOCUSABLE = /^(a|button|input|select|textarea|summary|iframe)$/i;

    function isNativelyFocusable(el) {
        if (NATIVE_FOCUSABLE.test(el.tagName)) return !(el.tagName === 'A' && !el.hasAttribute('href'));
        if (el.hasAttribute('contenteditable')) return true;
        var tabindex = el.getAttribute('tabindex');
        return tabindex !== null && Number(tabindex) >= 0;
    }

    /** Elements with an interactive role but no tabindex are made focusable. */
    function ensureFocusable(el) {
        if (isNativelyFocusable(el)) return true;
        var role = el.getAttribute('role');
        var clickable = INTERACTIVE_ROLE.test(role || '') || el.tagName === 'VIDEO' || /mat-mdc-list-item|mat-mdc-card|mat-mdc-chip|mat-mdc-tab/.test(el.className || '') ||
            /^(mat-chip|mat-card)$/i.test(el.tagName) || el.hasAttribute('mat-ripple') || el.hasAttribute('matripple');
        var tabindex = el.getAttribute('tabindex');
        if (tabindex !== null) {
            // Negative tabindex is a landing zone unless the element is an action.
            return clickable || el.hasAttribute(MADE_FOCUSABLE);
        }
        if (!clickable) return false;
        el.setAttribute('tabindex', '-1');
        el.setAttribute(MADE_FOCUSABLE, '');
        return true;
    }

    /** Overlay content that is not a place to navigate in: toasts and tooltips. */
    var TOAST_SELECTOR = '.mat-mdc-snack-bar-container,mat-snack-bar-container,[role="status"],[role="alert"],[role="tooltip"]';

    /** Topmost applicable overlay, else the fullscreen owner or the document. */
    function navigationScope() {
        var base = document.fullscreenElement || document;
        var active = document.activeElement;
        if (active && active !== document.body) {
            var pane = active.closest('.cdk-overlay-pane');
            // A snack bar's action button must not lock the D-pad into the toast while it shows.
            if (pane && base.contains(pane) && !pane.querySelector(TOAST_SELECTOR)) return pane;
        }
        var backdrop = base.querySelector('.cdk-overlay-backdrop.cdk-overlay-backdrop-showing');
        if (backdrop) {
            var panes = base.querySelectorAll('.cdk-overlay-pane');
            for (var i = panes.length - 1; i >= 0; i--) {
                if (panes[i].querySelector('[role="dialog"],mat-dialog-container,mat-bottom-sheet-container,[role="menu"],[role="listbox"]')) return panes[i];
            }
            if (panes.length) return panes[panes.length - 1];
        }
        return base;
    }

    /**
     * Controls that are not worth a D-pad stop: year, genre, country and age chips (they only open a
     * search), the "and more" link (the cast row is right below), and a rail's scroll arrows (moving
     * along the rail scrolls it). Kill switch: localStorage['tv-trim-focus'] = 'off'.
     */
    var FOCUS_NOISE = '.meta-chip__facet,.credits__more,.rail__arrow,.player-controls__slider--volume';
    var trimFocus = true;
    try { trimFocus = localStorage.getItem('tv-trim-focus') !== 'off'; } catch (err) { /* default on */ }

    /** The checks that cost: the disabled state, the ancestor walk, the style, the container test. */
    function qualifies(el) {
        if (trimFocus && el.matches(FOCUS_NOISE)) return false;
        if (isDisabled(el) || !isShown(el) || !ensureFocusable(el)) return false;
        // Landing zones (dialog container, scroll owners, detail shells)
        // are never navigation targets: their children are.
        return !isContainerFocus(el);
    }

    /** `lazy`: geometry only; the caller asks qualifies() of the element it picks. */
    function candidates(scope, exclude, lazy) {
        var nodes = scope.querySelectorAll(CANDIDATE_SELECTOR);
        var out = [];
        for (var i = 0; i < nodes.length; i++) {
            var el = nodes[i];
            if (el === exclude || !el.isConnected) continue;
            if (el.tagName === 'INPUT' && el.type === 'hidden') continue;
            var r = el.getBoundingClientRect();
            if (!inView(r)) continue;
            if (!lazy && !qualifies(el)) continue;
            out.push({ el: el, rect: { left: r.left, top: r.top, right: r.right, bottom: r.bottom, width: r.width, height: r.height } });
        }
        return out;
    }

    // Android FocusFinder (frameworks/base/core/java/android/view/FocusFinder.java)
    function killSwitchOff(name) {
        try { return localStorage.getItem(name) === 'off'; } catch (err) { return false; }
    }

    function isCandidate(src, dest, dir) {
        var cx = (src.left + src.right) / 2;
        var cy = (src.top + src.bottom) / 2;
        switch (dir) {
            case 'left': return (src.right > dest.right || src.left >= dest.right) && src.left > dest.left && dest.right <= cx;
            case 'right': return (src.left < dest.left || src.right <= dest.left) && src.right < dest.right && dest.left >= cx;
            case 'up': return (src.bottom > dest.bottom || src.top >= dest.bottom) && src.top > dest.top && dest.bottom <= cy;
            case 'down': return (src.top < dest.top || src.bottom <= dest.top) && src.bottom < dest.bottom && dest.top >= cy;
        }
        return false;
    }

    function beamsOverlap(dir, a, b) {
        if (dir === 'left' || dir === 'right') return b.bottom > a.top && b.top < a.bottom;
        return b.right > a.left && b.left < a.right;
    }

    function isToDirectionOf(dir, src, dest) {
        switch (dir) {
            case 'left': return src.left >= dest.right;
            case 'right': return src.right <= dest.left;
            case 'up': return src.top >= dest.bottom;
            case 'down': return src.bottom <= dest.top;
        }
        return false;
    }

    function majorAxisDistance(dir, src, dest) {
        var d;
        switch (dir) {
            case 'left': d = src.left - dest.right; break;
            case 'right': d = dest.left - src.right; break;
            case 'up': d = src.top - dest.bottom; break;
            default: d = dest.top - src.bottom;
        }
        return Math.max(0, d);
    }

    function majorAxisDistanceToFarEdge(dir, src, dest) {
        var d;
        switch (dir) {
            case 'left': d = src.left - dest.left; break;
            case 'right': d = dest.right - src.right; break;
            case 'up': d = src.top - dest.top; break;
            default: d = dest.bottom - src.bottom;
        }
        return Math.max(1, d);
    }

    function minorAxisDistance(dir, src, dest) {
        if (dir === 'left' || dir === 'right') return Math.abs((src.top + src.bottom) / 2 - (dest.top + dest.bottom) / 2);
        return Math.abs((src.left + src.right) / 2 - (dest.left + dest.right) / 2);
    }

    function weightedDistance(major, minor) {
        return 13 * major * major + minor * minor;
    }

    function beamBeats(dir, src, r1, r2) {
        var r1InBeam = beamsOverlap(dir, src, r1);
        var r2InBeam = beamsOverlap(dir, src, r2);
        if (r2InBeam || !r1InBeam) return false;
        if (!isToDirectionOf(dir, src, r2)) return true;
        if (dir === 'left' || dir === 'right') return true;
        return majorAxisDistance(dir, src, r1) < majorAxisDistanceToFarEdge(dir, src, r2);
    }

    function isBetterCandidate(dir, src, r1, r2) {
        if (!isCandidate(src, r1, dir)) return false;
        if (!isCandidate(src, r2, dir)) return true;
        if (beamBeats(dir, src, r1, r2)) return true;
        if (beamBeats(dir, src, r2, r1)) return false;
        return weightedDistance(majorAxisDistance(dir, src, r1), minorAxisDistance(dir, src, r1)) <
            weightedDistance(majorAxisDistance(dir, src, r2), minorAxisDistance(dir, src, r2));
    }

    function findNext(dir, srcRect, scope, exclude) {
        var list = candidates(scope, exclude, true);
        var best = null;
        for (var i = 0; i < list.length; i++) {
            var c = list[i];
            if (exclude && (exclude.contains(c.el) || c.el.contains(exclude))) {
                // nested: a card and the button inside it. Allow leaving a child
                // for its parent only when the parent is in the direction.
                if (!isCandidate(srcRect, c.rect, dir)) continue;
            }
            // The geometry first; the costly checks only for an element that would take the
            // lead. A hidden or disabled element, or a container, never takes it: the ranking is
            // the one the qualified elements alone would give (the comparator is not transitive).
            if (best === null) {
                if (isCandidate(srcRect, c.rect, dir) && qualifies(c.el)) best = c;
            } else if (isBetterCandidate(dir, srcRect, c.rect, best.rect) && qualifies(c.el)) {
                best = c;
            }
        }
        return best;
    }

    // ------------------------------------------------------------ scrolling
    function scrollableAncestor(el, dir) {
        var node = el && el !== document ? el.parentElement : null;
        var vertical = dir === 'up' || dir === 'down';
        while (node && node !== document.body && node !== document.documentElement) {
            var cs = getComputedStyle(node);
            var overflow = vertical ? cs.overflowY : cs.overflowX;
            if (/(auto|scroll|overlay)/.test(overflow)) {
                var canScroll = vertical ? node.scrollHeight > node.clientHeight + 1 : node.scrollWidth > node.clientWidth + 1;
                if (canScroll) return node;
            }
            node = node.parentElement;
        }
        return document.scrollingElement || document.documentElement;
    }

    function scrollInDirection(scroller, dir, item) {
        var before = dir === 'up' || dir === 'down' ? scroller.scrollTop : scroller.scrollLeft;
        var vertical = dir === 'up' || dir === 'down';
        // From an item of a virtual list: one item's worth, so the rows it renders next are the
        // neighbours (a page at a time lands the focus far from where it was). Else 60% of a page,
        // which is how a page that ends in text is read.
        var box = item ? item.getBoundingClientRect() : null;
        var size = box ? (vertical ? box.height : box.width) : 0;
        var amount = size >= 24 ? size : vertical ? Math.max(80, scroller.clientHeight * 0.6) : Math.max(80, scroller.clientWidth * 0.6);
        var delta = dir === 'up' || dir === 'left' ? -amount : amount;
        // Never animated: the next decision reads the rects right away, and a rail with
        // `scroll-behavior: smooth` would still be moving.
        try {
            scroller.scrollTo({ top: vertical ? before + delta : scroller.scrollTop, left: vertical ? scroller.scrollLeft : before + delta, behavior: 'instant' });
        } catch (e) {
            if (vertical) scroller.scrollTop = before + delta;
            else scroller.scrollLeft = before + delta;
        }
        var after = vertical ? scroller.scrollTop : scroller.scrollLeft;
        return after !== before;
    }

    // ---------------------------------------------------------------- focus
    function paintFocus(el) {
        el.classList.add(FOCUS_CLASS);
        var surface = controlSurface(el);
        if (surface && el.type === 'range') surface = surface.querySelector('.player-controls__timeline-track') || surface;
        if (surface) surface.classList.add(FOCUS_CLASS);
    }

    // A text field reached with the D-pad must not raise the soft keyboard: the WebView shows it
    // for any focus that follows a key press, and the next arrow then lands on the keyboard
    // instead of the next control. The field is held read-only while it only has the remote's
    // focus; OK makes it editable again and opens the keyboard (see onKeyDown). Read-only rather
    // than inputmode="none": the WebView handles OK on an editable field itself, so the page
    // would never see the key that should open the keyboard.
    var TEXT_INPUT_TYPE = /^(text|search|url|email|password|tel|number)$/;
    var KEYBOARD_HELD = 'data-tv-keyboard-held';

    function isTextField(el) {
        if (el.tagName === 'TEXTAREA') return true;
        return el.tagName === 'INPUT' && TEXT_INPUT_TYPE.test((el.getAttribute('type') || 'text').toLowerCase());
    }

    function holdKeyboard(el) {
        if (!isAndroid || !isTextField(el) || el.readOnly || el.hasAttribute(KEYBOARD_HELD)) return;
        el.setAttribute(KEYBOARD_HELD, '');
        el.readOnly = true;
        el.addEventListener('blur', releaseKeyboard, { once: true });
    }

    function releaseKeyboard(elOrEvent) {
        var el = elOrEvent && elOrEvent.target ? elOrEvent.target : elOrEvent;
        if (!el || !el.hasAttribute || !el.hasAttribute(KEYBOARD_HELD)) return false;
        el.removeAttribute(KEYBOARD_HELD);
        el.readOnly = false;
        return true;
    }

    function isHardwareEdit(event) {
        var key = event.key;
        if (key === 'Backspace' || key === 'Delete' || (key === 'Insert' && event.shiftKey)) return true;
        if (key && key.length === 1 && event.getModifierState('AltGraph')) return true;
        if ((event.ctrlKey || event.metaKey) && !event.altKey) return /^[vxyz]$/i.test(key);
        return key && key.length === 1 && !event.ctrlKey && !event.altKey && !event.metaKey;
    }

    /** OK on a text field: make a held field editable again, then open the keyboard. */
    function openKeyboard(el) {
        releaseKeyboard(el);
        // The next task: the field must be editable (and still focused) when the shell asks.
        setTimeout(function () {
            if (document.activeElement === el) native('showKeyboard');
        }, 0);
    }

    function closeKeyboardSoon(el) {
        setTimeout(function () {
            native('hideKeyboard');
            if (document.activeElement === el && el.isConnected) holdKeyboard(el);
        }, 60);
    }

    function setFocus(el, opts) {
        var previous = document.querySelectorAll('.' + FOCUS_CLASS);
        for (var i = 0; i < previous.length; i++) previous[i].classList.remove(FOCUS_CLASS);
        holdKeyboard(el);
        try {
            el.focus({ preventScroll: true });
        } catch (e) {
            el.focus();
        }
        paintFocus(el);
        try {
            el.scrollIntoView({ block: 'nearest', inline: 'nearest', behavior: 'instant' }); // never animated
        } catch (e) {
            try {
                el.scrollIntoView({ block: 'nearest', inline: 'nearest' });
            } catch (e2) {
                /* ignore */
            }
        }
        lastRect = rectOf(el);
        movePainted = false;
        requestAnimationFrame(function () {
            // This frame draws the move and fires the scroll event; the list renders the rows it
            // uncovered in the change-detection pass scheduled from it (a timer, queued before this one).
            setTimeout(function () {
                movePainted = true;
            }, 0);
        });
        if (!(opts && opts.silent)) revealPlayerControls(el);
    }

    function sourceRect() {
        var active = document.activeElement;
        if (active && active !== document.body && isVisible(active)) return rectOf(active);
        if (lastRect) return lastRect;
        return { left: -1, top: -1, right: 0, bottom: 0, width: 1, height: 1 };
    }


    /** A focus landing zone (dialog container, scroll owner, detail page) rather than an action. */
    function isContainerFocus(el) {
        if (!el || el === document.body) return false;
        if (NATIVE_FOCUSABLE.test(el.tagName) || el.tagName === 'VIDEO' || el.tagName === 'AUDIO') return false;
        var role = el.getAttribute('role');
        if (role && INTERACTIVE_ROLE.test(role)) return false;
        if (el.hasAttribute(MADE_FOCUSABLE)) return false;
        var inner = el.querySelector(CANDIDATE_SELECTOR);
        return !!inner;
    }

    function enterContainer(container) {
        var list = candidates(container, container);
        if (!list.length) return false;
        var origin = lastRect && !(lastRect.left === container.getBoundingClientRect().left && lastRect.top === container.getBoundingClientRect().top)
            ? lastRect : { left: -1e4, top: -1e4, right: -1e4, bottom: -1e4 };
        var best = null, bestScore = Infinity;
        for (var i = 0; i < list.length; i++) {
            var r = list[i].rect;
            var score = r.top * 3 + r.left; // reading order, top-left first
            if (origin.left > -1e4) {
                var dx = (r.left + r.right) / 2 - (origin.left + origin.right) / 2;
                var dy = (r.top + r.bottom) / 2 - (origin.top + origin.bottom) / 2;
                score = dx * dx + dy * dy;
            }
            if (score < bestScore) {
                bestScore = score;
                best = list[i];
            }
        }
        setFocus(best.el);
        return true;
    }

    /**
     * The entry to land on when entering the list that holds `el` from outside it: the selected
     * one, else the first. A list is the nearest ancestor (not holding `from`) with several
     * elements of `el`'s tag and first class; anything else keeps `el`.
     */
    function listEntry(el, from) {
        var token = el.classList && el.classList[0];
        if (!token || !window.CSS || !CSS.escape) return el;
        var sel = el.tagName.toLowerCase() + '.' + CSS.escape(token);
        for (var box = el.parentElement; box && box !== document.body; box = box.parentElement) {
            if (box.contains(from)) return el;
            var items = box.querySelectorAll(sel);
            if (items.length < 2) continue;
            // Only a stacked list: a toolbar (a player header's Back, Favorite, ... row) keeps the
            // nearest button, or Right would jump to its first one.
            var a = items[0].getBoundingClientRect(), b = items[1].getBoundingClientRect();
            if (b.top < a.bottom - 1) return el;
            var chosen = box.querySelector(sel + '.selected,' + sel + '.active,' + sel + '[aria-selected="true"],' +
                sel + '[aria-current]:not([aria-current="false"])');
            // The mark can sit on the entry's row instead (channel rows mark .active on the wrapper).
            for (var i = 0; !chosen && i < items.length; i++) {
                var mark = items[i].closest('.selected,.active,[aria-selected="true"]');
                if (mark && box.contains(mark) && mark !== box) chosen = items[i];
            }
            chosen = chosen || items[0];
            return chosen.isConnected && qualifies(chosen) ? chosen : el;
        }
        return el;
    }

    /**
     * The programme guide opens after a category is picked, but the focus stays on the (now hidden)
     * category entry, so OK on a channel did nothing until Right moved it into the guide. When the guide
     * appears, put the focus on its current channel. Kill switch: localStorage['guide-open-focus'] = 'off'.
     */
    var guideWasPresent = false;
    function guideOpenFocus() {
        var tries = 0;
        (function attempt() {
            var target = document.querySelector('.epg-guide-row.is-active .epg-guide-row__channel') ||
                document.querySelector('.epg-guide-row__channel[tabindex="0"]') ||
                document.querySelector('.epg-guide-row__channel');
            if (!target || !isVisible(target)) {
                if (++tries < 10) setTimeout(attempt, 250);
                return;
            }
            var a = document.activeElement;
            var guideRoot = target.closest('app-epg-guide') || target.closest('.epg-guide') || target.parentElement;
            // Anything outside the guide (the category entry just picked, a hidden control, nothing) is
            // where the focus was left by the click that opened it.
            // The guide's own frame does not count: a key pressed there is not on a channel.
            if (a && a !== document.body && a !== guideRoot && guideRoot && guideRoot.contains(a)) return;
            if (ensureFocusable(target)) setFocus(target, { silent: true });
        })();
    }
    setInterval(function () {
        var present = !!document.querySelector('.epg-guide-row');
        if (present && !guideWasPresent && !killSwitchOff('guide-open-focus')) guideOpenFocus();
        guideWasPresent = present;
    }, 400);

    function move(dir, retried) {
        var scope = navigationScope();
        var active = document.activeElement;
        if (!retried && isContainerFocus(active) && enterContainer(active)) return true;
        var exclude = active && active !== document.body ? active : null;
        var src = sourceRect();
        if (exclude && (exclude.tagName === 'VIDEO' || exclude.tagName === 'AUDIO')) {
            // The picture is huge and its controls sit inside it: navigate
            // from its centre so overlay buttons count as "above"/"below".
            var cx = (src.left + src.right) / 2, cy = (src.top + src.bottom) / 2;
            src = { left: cx - 1, top: cy - 1, right: cx + 1, bottom: cy + 1, width: 2, height: 2 };
        }
        // A row already rendered past the fold is the next stop: scrollIntoView brings it in
        // by one row, instead of a page scroll and a second look 60 ms later.
        reach[dir === 'up' ? 'top' : dir === 'down' ? 'bottom' : dir] = dir === 'up' || dir === 'down' ? window.innerHeight : window.innerWidth;
        var next;
        try {
            next = findNext(dir, src, scope, exclude);
        } finally {
            reach.top = reach.right = reach.bottom = reach.left = 0;
        }
        // A sideways step into another list (rail to categories, categories to channels) lands on
        // that list's selected entry, else its first, instead of whichever entry is level with the
        // source: the Live TV rail icon sits beside the 4th category.
        if (next && exclude && (dir === 'left' || dir === 'right')) next = { el: listEntry(next.el, exclude) };
        // Right/Down from the header, the rail or a disabled list into a main area whose only
        // targets are not level with the source (an error screen's Retry, an empty state):
        // reach them rather than the nearest rail icon.
        if (next && exclude && scope === document && (dir === 'right' || dir === 'down')) {
            var mainArea = document.querySelector('main,[role="main"]');
            if (mainArea && !mainArea.contains(exclude) && !mainArea.contains(next.el) &&
                !beamsOverlap(dir, src, next.el.getBoundingClientRect())) {
                var inMain = findNext(dir, src, mainArea, exclude);
                if (inMain) next = inMain;
            }
        }
        // Up/Down inside the left rail stays in the rail: the rail's next icon (Settings below
        // Advanced search) wins over a category or a movie that is merely nearer on screen.
        // Kill switch: localStorage['rail-vertical'] = 'off'.
        if ((dir === 'up' || dir === 'down') && exclude && exclude.closest && scope === document && !killSwitchOff('rail-vertical')) {
            var railBox = exclude.closest('.app-rail');
            if (railBox && (!next || !railBox.contains(next.el))) {
                var inRail = findNext(dir, src, railBox, exclude);
                if (inRail) next = inRail;
            }
        }
        // Right from a rail icon (Movies, Series) lands on the category list beside it, even when that
        // list is short and no entry is level with the icon; otherwise the nearest thing level with it
        // is a movie far to the right. Kill switch: localStorage['rail-to-categories'] = 'off'.
        if (dir === 'right' && exclude && exclude.closest && scope === document && !killSwitchOff('rail-to-categories') &&
            exclude.closest('.app-rail')) {
            var panel = document.querySelector('app-workspace-context-panel');
            if (panel && !panel.contains(next && next.el)) {
                var entries = Array.prototype.slice.call(panel.querySelectorAll('.category-item')).filter(function (e) { return isVisible(e) && qualifies(e); });
                var pick = null;
                for (var ci = 0; ci < entries.length && !pick; ci++) {
                    if (entries[ci].matches('.selected,.active,[aria-selected="true"]') || entries[ci].closest('.selected,.active,[aria-selected="true"]')) pick = entries[ci];
                }
                pick = pick || entries[0];
                if (pick) next = { el: pick };
            }
        }
        // Down on the last episode of a list stays there: it must not jump to the left menu, which
        // loses the place in the list. Kill switch: localStorage['episode-stay'] = 'off'.
        if (dir === 'down' && exclude && exclude.closest && scope === document && !killSwitchOff('episode-stay') &&
            exclude.closest('app-episode-item')) {
            var episodes = exclude.closest('.content-container,app-season-container,.seasons-section');
            if (episodes && (!next || !episodes.contains(next.el))) next = null;
        }
        // Channel list beside a preview player: keep the row's own actions reachable. When
        // Right leaves the row, prefer the picture over unrelated controls beside the list.
        // Left from that picture returns to the playing channel, not an overlay button in its
        // left half (the picture's centre is the source, so those count as "left" of it).
        if (dir === 'left' && exclude && exclude.tagName === 'VIDEO' && !document.fullscreenElement) {
            var playing = document.querySelector('.channel-list-item.active .channel-content');
            if (playing && qualifies(playing) && (scope === document || scope.contains(playing)) &&
                playing.getBoundingClientRect().right <= exclude.getBoundingClientRect().left + 1) {
                next = { el: playing };
            }
        }
        var row = dir === 'right' && exclude && exclude.closest && exclude.closest('.channel-list-item');
        if (row && (!next || !row.contains(next.el))) {
            var preview = activeVideo();
            if (preview && preview.isConnected && (scope === document || scope.contains(preview))) {
                var pr = preview.getBoundingClientRect();
                if (pr.width > 0 && pr.left >= row.getBoundingClientRect().right - 1 && qualifies(preview)) next = { el: preview };
            }
        }
        // The picture covers the whole player, so it never counts as "above" the controls dock and
        // Up would skip it for an overlay button in a corner. Leaving the dock upwards returns to
        // the picture instead (Down from the picture enters the dock, Up from it reaches the overlay).
        if (dir === 'up' && exclude && exclude.closest) {
            var dock = exclude.closest('.player-controls__bar');
            if (dock && (!next || !dock.contains(next.el))) {
                var shell = dock.closest('[class*="player-shell"]');
                var picture = shell && shell.querySelector('video');
                if (picture && picture.isConnected && (scope === document || scope.contains(picture)) && qualifies(picture)) next = { el: picture };
            }
        }
        if (next) {
            setFocus(next.el);
            return true;
        }
        if (!retried) {
            var scroller = scrollableAncestor(exclude || (scope === document ? document.body : scope), dir);
            var virtualList = exclude && /^cdk-virtual-scroll-viewport$/i.test(scroller && scroller.tagName);
            if (scroller && scrollInDirection(scroller, dir, virtualList ? exclude : null)) {
                // Virtual scroll renders rows asynchronously: look again shortly. A held key
                // waits for that second look as it waits for a drawn move.
                movePainted = false;
                setTimeout(function () {
                    if (!move(dir, true)) movePainted = true;
                }, 60);
                return true;
            }
        }
        return false;
    }

    function focusFirst(scope, exclude) {
        scope = scope || navigationScope();
        var list = candidates(scope, exclude || null);
        if (!list.length) return false;
        // Prefer whatever is closest to where focus last was, else top-left.
        var origin = lastRect || { left: 0, top: 0, right: 0, bottom: 0 };
        // A details screen opens on its Play button, not on whatever is nearest to the old position.
        if (scope === document) {
            for (var p = 0; p < list.length; p++) {
                if (list[p].el.classList.contains('play-btn') && !list[p].el.classList.contains('play-btn--secondary')) {
                    setFocus(list[p].el, { silent: true });
                    return true;
                }
            }
        }
        var best = null, bestScore = Infinity;
        for (var i = 0; i < list.length; i++) {
            var r = list[i].rect;
            var dx = (r.left + r.right) / 2 - (origin.left + origin.right) / 2;
            var dy = (r.top + r.bottom) / 2 - (origin.top + origin.bottom) / 2;
            var score = dx * dx + dy * dy + 1;
            // Content beats chrome: rows, cards and links over icon buttons,
            // the main area over toolbars and rails.
            var el = list[i].el;
            if (/mat-mdc-icon-button/.test(el.className || '')) score *= 3;
            if (scope === document && !el.closest('main,[role="main"],.cdk-overlay-pane')) score *= 2;
            if (el.closest(TOAST_SELECTOR)) score *= 4;
            if (score < bestScore) {
                bestScore = score;
                best = list[i];
            }
        }
        setFocus(best.el, { silent: true });
        return true;
    }

    // -------------------------------------------------- app widget handling
    // The browser still needs the key while the caret can move that way; once it
    // cannot, the D-pad leaves the field (the Android EditText behaviour).
    function caretCanMove(el, dir) {
        var start = el.selectionStart, end = el.selectionEnd;
        if (typeof start !== 'number' || typeof end !== 'number') return el.value.length > 0; // email/number: null in Chrome
        if (start !== end) return true;
        if (dir === 'left' || dir === 'up') return start > 0;
        return end < el.value.length;
    }

    /**
     * The programme guide moves its own selection with the arrows (its keyboard controller keeps one
     * row and one programme as "the selection" and plays it on OK). The remote layer moving focus
     * as well put the highlight on one channel and OK on another. So inside the guide grid the
     * guide steps; the remote layer only takes over at an edge, to reach the rail or the toolbar.
     * Kill switch: localStorage['guide-own-keys'] = 'off'.
     */
    function guideKeysOff() {
        try { return localStorage.getItem('guide-own-keys') === 'off'; } catch (err) { return false; }
    }
    function guideOwnsArrow(el, dir) {
        if (!el.hasAttribute || !el.hasAttribute('data-epg-guide-grid')) return false;
        try { if (localStorage.getItem('guide-own-keys') === 'off') return false; } catch (err) { /* default on */ }
        var isChannel = el.classList.contains('epg-guide-row__channel');
        if (dir === 'left') {
            // A programme with another one before it steps left; the first one (or the channel
            // cell) lets the remote layer go on to the channel cell or the rail.
            var before = el.previousElementSibling;
            return !isChannel && !!before && before.hasAttribute('data-epg-guide-grid');
        }
        if (dir === 'right') return true;
        var row = el.closest('.epg-guide-row');
        var viewport = el.closest('.cdk-virtual-scroll-viewport');
        if (!row || !viewport) return true;
        var rows = viewport.querySelectorAll('.epg-guide-row');
        if (dir === 'up') return !(rows[0] === row && viewport.scrollTop <= 1);
        return !(rows[rows.length - 1] === row && viewport.scrollTop + viewport.clientHeight >= viewport.scrollHeight - 1);
    }

    function passThroughArrow(el, dir) {
        if (!el || el === document.body) return false;
        if (guideOwnsArrow(el, dir)) return true;
        var horizontal = dir === 'left' || dir === 'right';
        var tag = el.tagName;
        // On the video: Left/Right stay with the app (seek); Up/Down navigate
        // to the player controls and the rest of the page (the TV remote owns
        // the volume anyway).
        // A live picture has nothing to seek: Left goes back to the list beside it (see move),
        // Right stays with the player and shows its controls.
        if (tag === 'VIDEO' || tag === 'AUDIO') return horizontal && (dir === 'right' || canSeek(el) || !!document.fullscreenElement);
        // Expanded comboboxes keep Up/Down for their active descendant; horizontal
        // arrows follow the input caret rule so the remote can reach other controls.
        var role = el.getAttribute('role');
        if (role === 'combobox' && el.getAttribute('aria-expanded') === 'true' && !horizontal) return true;
        if (tag === 'INPUT') {
            var type = (el.getAttribute('type') || 'text').toLowerCase();
            if (type === 'range') return horizontal;
            if (/^(text|search|url|email|password|tel|number)$/.test(type)) return horizontal && caretCanMove(el, dir);
            if (type === 'radio') return horizontal; // Up/Down can leave the group on a remote without Tab.
            return false;
        }
        if (tag === 'TEXTAREA') return caretCanMove(el, dir);
        if (el.isContentEditable) return true; // no value/selection to inspect
        if (role === 'slider') return horizontal;
        if (el.closest('[role="menu"],[role="menubar"],[role="listbox"],mat-option,.mat-mdc-autocomplete-panel')) return !horizontal || !!el.closest('[role="menubar"]');
        if (el.closest('.mat-mdc-slider,mat-slider')) return horizontal;
        if (el.closest('[data-tv-passthrough]')) return true;
        return false;
    }

    function canSeek(media) {
        // A shared timeline reflects the engine's seek capability, even for raw-TS VOD whose
        // video element duration is Infinity. It remains rendered during temporary buffering.
        var player = media.closest('[class*="player-shell"]');
        if (player && player.querySelector('.player-controls__slider--timeline')) return true;
        var d = media.duration;
        if (isFinite(d) && d > 0) return true;
        // Legacy Video.js keeps the corrected raw-TS duration on the player.
        var root = media.closest('.video-js');
        var engine = root && root.player;
        d = engine && typeof engine.duration === 'function' ? engine.duration() : NaN;
        return typeof d === 'number' && isFinite(d) && d > 0;
    }

    function revealPlayerControls(el) {
        var player = el.closest && el.closest('[class*="player"],[class*="controls"],video,.vjs-tech');
        if (!player) return;
        var target = player.tagName === 'VIDEO' ? player.parentElement || player : player;
        try {
            // The shared controls surface (libs/ui/playback player-controls) reveals on
            // pointermove only; a synthetic MouseEvent never reaches those listeners.
            // pointerType 'mouse': the surface ignores 'touch'.
            if (window.PointerEvent) {
                target.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse', isPrimary: true, clientX: 10, clientY: 10 }));
            }
            target.dispatchEvent(new MouseEvent('mousemove', { bubbles: true, clientX: 10, clientY: 10 })); // legacy video.js chrome
        } catch (e) {
            /* ignore */
        }
    }

    /** Tells the shell whether the screen must stay on (something plays in the document). */
    function syncKeepScreenOn(startedPlaying) {
        var playing = startedPlaying === true || anyMediaPlaying();
        if (playing === keepScreenOn) return;
        keepScreenOn = playing;
        native('setKeepScreenOn', playing);
    }

    function anyMediaPlaying() {
        var media = document.querySelectorAll('video,audio');
        for (var i = 0; i < media.length; i++) {
            if (!media[i].paused && !media[i].ended) return true;
        }
        return false;
    }

    function activeVideo() {
        // The element of a player page the user left keeps its source: playing it would be
        // ghost audio with no interface to stop it.
        if (currentVideo && !currentVideo.isConnected) currentVideo = null;
        var videos = document.querySelectorAll('video,audio');
        var best = null, bestArea = -1;
        for (var i = 0; i < videos.length; i++) {
            var v = videos[i];
            if (!v.isConnected) continue;
            var r = v.getBoundingClientRect();
            var area = r.width * r.height;
            if (!v.paused && v.readyState > 0) area += 1e9; // playing wins
            if (area > bestArea) {
                bestArea = area;
                best = v;
            }
        }
        return best || currentVideo;
    }

    // ------------------------------------------------------------ key input
    function onKeyDown(event) {
        if (event.defaultPrevented && !event.__tvshell) return;
        var dir = DIR[event.key];
        if (dir) lastDpadAt = Date.now();
        var active = document.activeElement;
        // Release before the browser performs the hardware keyboard's default editing action.
        if (active && active.hasAttribute(KEYBOARD_HELD) && isHardwareEdit(event)) {
            releaseKeyboard(active);
        }
        if (dir) {
            if (event.ctrlKey || event.altKey || event.metaKey) return;
            // A held key repeats every 50 ms, faster than a step through a long list: the
            // repeats that waited in the queue would keep moving focus after the key is released.
            var now = performance.now();
            if (heldArrow === event.key && now - lastArrowAt < 250 && now - event.timeStamp > 120) {
                event.preventDefault();
                event.stopImmediatePropagation();
                return;
            }
            if (heldArrow === event.key && !movePainted) {
                // A repeat before the previous move is drawn: input outranks rendering, so the
                // focus would run through the list unseen and jump on release. The key is
                // still down: the next repeat moves again, once this frame is out.
                event.preventDefault();
                event.stopImmediatePropagation();
                return;
            }
            heldArrow = event.key;
            lastArrowAt = now;
            if (passThroughArrow(active, dir)) {
                revealPlayerControls(active);
                return;
            }
            event.preventDefault();
            event.stopImmediatePropagation();
            if (active && (active.tagName === 'VIDEO' || active.tagName === 'AUDIO')) {
                revealPlayerControls(active);
                var player = active.closest('[class*="player-shell"]');
                var dock = dir === 'down' && player && player.querySelector('.player-controls__bar');
                if (dock && navigationScope().contains(dock)) {
                    // Let the shared dock render before spatial navigation can leave the player.
                    requestAnimationFrame(function () {
                        if (document.activeElement === active && !focusFirst(dock)) move(dir);
                    });
                    return;
                }
                if (!move(dir)) {
                    setTimeout(function () {
                        // Only if nothing moved meanwhile: a held key's later repeats are paced.
                        if (document.activeElement === active) move(dir);
                    }, 120);
                }
                return;
            }
            if (!move(dir)) {
                revealPlayerControls(active || document.body);
            }
            return;
        }
        if (event.key === 'Enter') {
            if (!active || active === document.body) {
                if (focusFirst()) {
                    event.preventDefault();
                    event.stopImmediatePropagation();
                }
                return;
            }
            if (active.tagName === 'VIDEO' || active.tagName === 'AUDIO') {
                event.preventDefault();
                event.stopImmediatePropagation();
                if (isUnplayable(active)) api.openExternal();
                else toggleFullscreen(active);
                return;
            }
            if (active.tagName === 'TEXTAREA') {
                // The first OK on a textarea reached with the D-pad opens the keyboard instead of
                // typing a new line; after that Enter behaves natively.
                if (active.hasAttribute(KEYBOARD_HELD)) {
                    event.preventDefault();
                    event.stopImmediatePropagation();
                    openKeyboard(active);
                }
                return;
            }
            if (isTextField(active)) {
                if (active.hasAttribute(KEYBOARD_HELD)) {
                    // First OK on a field reached with the D-pad: open the keyboard, don't submit.
                    event.preventDefault();
                    event.stopImmediatePropagation();
                    openKeyboard(active);
                    return;
                }
                // The keyboard is already open: this Enter is its Search/Done key. The app
                // submits it; the keyboard then closes and the field returns to the remote's focus.
                closeKeyboardSoon(active);
                return;
            }
            // Android's DPAD_CENTER maps to Enter. Native checkboxes/radios only activate
            // with Space in a browser, so handle OK explicitly and prevent form submission.
            // The programme guide's channel cell is made focusable by the remote layer, but a click on it
            // only previews; its own keyboard controller plays on OK, so leave the key to the guide.
            if (active.hasAttribute('data-epg-guide-grid') && !guideKeysOff()) return;
            if ((active.tagName === 'INPUT' && /^(checkbox|radio)$/.test(active.type)) || active.hasAttribute(MADE_FOCUSABLE)) {
                event.preventDefault();
                event.stopImmediatePropagation();
                active.click();
            }
            return;
        }
        if (!isAndroid) {
            // Browser emulation of the remote's special keys.
            // A TV's own browser (Windows app opened from an LG or Samsung TV): their remotes' Back keys
            // (webOS 461, Tizen 10009).
            if (event.key === 'F9' || ((event.keyCode === 461 || event.keyCode === 10009) && !desktop)) { event.preventDefault(); api.back(); }
            else if (event.key === 'F10') { event.preventDefault(); api.menu(); }
            else if (event.key === 'F8') { event.preventDefault(); api.media('playpause'); }
            else if (event.key === 'F7') { event.preventDefault(); api.openExternal(); }
        }
    }

    /** A format the engine cannot play (decode / not supported), unlike a dropped connection. */
    function isUnplayable(media) {
        return (media.error && media.error.code >= 3) || hasPlayerError(media);
    }

    function hasPlayerError(media) {
        var root = media.closest && media.closest('.video-js');
        if (root && root.player && typeof root.player.error === 'function') {
            try {
                return !!root.player.error();
            } catch (e) {
                return false;
            }
        }
        return false;
    }

    /** Select on the picture: go fullscreen (Back leaves it again). */
    function toggleFullscreen(media) {
        if (document.fullscreenElement) {
            document.exitFullscreen().catch(function () { /* ignore */ });
            return;
        }
        // The app owns fullscreen: its F shortcut (player-controls ControlsShortcuts) puts
        // the right surface in fullscreen for every player, dock, title and channel panel
        // included, and calls preventDefault when it handled the key. Still inside the
        // trusted Enter keydown, so requestFullscreen keeps its user activation.
        var shortcut = new KeyboardEvent('keydown', { key: 'f', code: 'KeyF', keyCode: 70, which: 70, bubbles: true, cancelable: true });
        shortcut.__tvshell = true;
        media.dispatchEvent(shortcut);
        if (shortcut.defaultPrevented) {
            setTimeout(function () { setFocus(media, { silent: true }); }, 300);
            return;
        }
        // Fallback (no shortcut owner attached): the player shell first, then vendor roots.
        var root = media.closest('[class*="player-shell"],.video-js,.art-video-player,[class*="player-container"],[class*="player__"]') || media.parentElement || media;
        var request = root.requestFullscreen || root.webkitRequestFullscreen;
        if (request) {
            try {
                var p = request.call(root);
                if (p && p.catch) p.catch(function () { /* ignore */ });
            } catch (e) {
                /* ignore */
            }
            setTimeout(function () { setFocus(media, { silent: true }); }, 300);
        } else {
            toggleMedia(media);
        }
    }

    function toggleMedia(media) {
        if (!media) return;
        if (media.paused) {
            var p = media.play();
            if (p && p.catch) p.catch(function () { /* ignore */ });
        } else {
            media.pause();
        }
    }

    // --------------------------------------------------------- public API
    api.move = function (dir) {
        return move(dir);
    };

    api.focusFirst = function () {
        return focusFirst();
    };

    /** Back button. Returns true when consumed by the page. */
    api.back = function () {
        if (exitVolumeMode()) return true;
        var active = document.activeElement;
        // Open overlay (dialog, menu, select panel, bottom sheet, popover): Escape closes it.
        var pane = document.querySelector('.cdk-overlay-pane [role="dialog"],.cdk-overlay-pane [role="menu"],.cdk-overlay-pane [role="listbox"],.cdk-overlay-pane mat-bottom-sheet-container,.cdk-overlay-pane .mat-mdc-autocomplete-panel');
        if (pane) {
            var target = active && pane.contains(active) ? active : pane;
            var ev = new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true, cancelable: true });
            ev.__tvshell = true;
            target.dispatchEvent(ev);
            document.body.dispatchEvent(new KeyboardEvent('keyup', { key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true }));
            setTimeout(function () {
                if (!document.activeElement || document.activeElement === document.body) focusFirst();
            }, 120);
            return true;
        }
        if (document.fullscreenElement) {
            document.exitFullscreen().catch(function () { /* ignore */ });
            return true;
        }
        // Focus parked on the video: leave "player mode" first. The video is
        // itself a candidate, so it is excluded here; with nothing else to land
        // on (a bare player page) Back falls through to the page-level Back.
        if (active && (active.tagName === 'VIDEO' || active.tagName === 'AUDIO')) {
            active.blur();
            lastRect = rectOf(active);
            if (focusFirst(null, active)) return true;
        }
        // The programme guide is open: Back closes it (to the category list) instead of leaving Live TV.
        // The guide listens for Escape from anywhere on the page. Kill switch: localStorage['guide-back'] = 'off'.
        var guideHead = document.querySelector('.epg-guide__head');
        if (guideHead && isVisible(guideHead) && !killSwitchOff('guide-back')) {
            var gev = new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true, cancelable: true });
            gev.__tvshell = true;
            (active && active !== document.body ? active : document.body).dispatchEvent(gev);
            scheduleRefocus();
            return true;
        }
        // The app's own page-level Back lives in the workspace header. Match it by its
        // stable hooks (component class and the test id upstream relies on), not by the
        // aria-label, which is translated and overridden on detail pages.
        var headerBack = document.querySelector('[data-tv-back],.header-back,[data-test-id="workspace-header-back"]');
        if (headerBack && isVisible(headerBack) && !isDisabled(headerBack)) {
            headerBack.click();
            scheduleRefocus();
            return true;
        }
        if (canGoBackInApp()) {
            history.back(); // popstate decrements the fallback counter
            scheduleRefocus();
            return true;
        }
        var now = Date.now();
        if (now < exitArmedUntil) {
            native('exitApp');
            return true;
        }
        exitArmedUntil = now + 2500;
        native('showExitHint');
        return false;
    };


    // ---------------------------------------------------------------- diagnostics
    /** Menu pressed five times quickly shows frame rate, memory and page size; OK toggles native live TV. */
    var diag = { el: null, raf: 0, frames: 0, since: 0, fps: 0, worst: 0, lastFrame: 0, timer: 0, presses: [] };
    /**
     * Live channels play in the built-in player too (the web player struggled on a Fire Stick).
     * Kill switch: localStorage['native-live'] = 'off' brings the page's own player back.
     */
    /** Troubleshooting messages (e.g. the "Preview: ..." notes) stay off unless localStorage['debug-text'] = 'on'. */
    function debugTextOn() {
        try { return localStorage.getItem('debug-text') === 'on'; } catch (err) { return false; }
    }
    function nativeLiveOn() {
        if (!isAndroid && !desktop) return false;
        try { return localStorage.getItem('native-live') !== 'off' && localStorage.getItem('native-movies') !== 'off'; } catch (err) { return true; }
    }
    function diagText() {
        var mem = window.performance && performance.memory;
        var heap = mem ? Math.round(mem.usedJSHeapSize / 1048576) + ' MB' : 'n/a';
        return 'FPS ' + diag.fps + '   worst frame ' + Math.round(diag.worst) + ' ms\n' +
            'JS heap ' + heap + '   DOM nodes ' + document.getElementsByTagName('*').length + '\n' +
            (diag.ids ? diag.ids + '\n' : '') +
            'Menu x5 closes';
    }
    /** Counts, in the saved catalogue, the titles that carry a TMDB / IMDb id (to judge streaming-service grouping). */
    function scanCatalogueIds() {
        diag.ids = 'IDs: scanning saved catalogue...';
        try {
            var open = indexedDB.open('iptvnator-catalogue');
            open.onerror = function () { diag.ids = 'IDs: no saved catalogue yet'; };
            open.onsuccess = function () {
                var db = open.result;
                if (!db.objectStoreNames.contains('catalogues')) { diag.ids = 'IDs: no saved catalogue yet'; return; }
                var store = db.transaction('catalogues', 'readonly').objectStore('catalogues');
                var keysReq = store.getAllKeys();
                keysReq.onsuccess = function () {
                    var lines = [];
                    var pending = 0;
                    var keys = keysReq.result.filter(function (k) { return /-(movie|series)-content$/.test(String(k)); });
                    if (!keys.length) { diag.ids = 'IDs: no movie/series catalogue saved yet'; return; }
                    keys.forEach(function (key) {
                        pending++;
                        var get = db.transaction('catalogues', 'readonly').objectStore('catalogues').get(key);
                        get.onsuccess = function () {
                            var items = (get.result && get.result.items) || [];
                            var withId = 0, withTmdb = 0;
                            for (var i = 0; i < items.length; i++) {
                                var it = items[i] || {};
                                var t = it.tmdb || it.tmdb_id;
                                if (t && String(t) !== '0') { withTmdb++; withId++; }
                                else if (it.imdb_id || it.imdb) withId++;
                            }
                            var kind = /-series-content$/.test(String(key)) ? 'series' : 'movies';
                            var tagged = 0;
                            for (var j = 0; j < items.length; j++) {
                                if (/^\s*[\[(]?[A-Za-z0-9+]{2,8}[\])]?\s*[|:\-]\s*\S/.test(String((items[j] || {}).name || ''))) tagged++;
                            }
                            var fields = items[0] ? Object.keys(items[0]).join(',') : '';
                            lines.push(kind + ' ' + items.length + ': tmdb ' + withTmdb + ', any id ' + withId + ', tagged titles ' + tagged + '\n  fields: ' + fields + '\n  e.g. ' + String((items[0] || {}).name || '').slice(0, 40));
                            if (--pending === 0) diag.ids = 'IDs\n' + lines.join('\n');
                        };
                        get.onerror = function () { if (--pending === 0) diag.ids = 'IDs: ' + (lines.join(' | ') || 'read failed'); };
                    });
                };
                keysReq.onerror = function () { diag.ids = 'IDs: read failed'; };
            };
        } catch (e) { diag.ids = 'IDs: unavailable'; }
    }
    function diagFrame(now) {
        if (!diag.el) return;
        if (diag.lastFrame) diag.worst = Math.max(diag.worst, now - diag.lastFrame);
        diag.lastFrame = now;
        diag.frames++;
        if (now - diag.since >= 1000) {
            diag.fps = Math.round(diag.frames * 1000 / (now - diag.since));
            diag.frames = 0;
            diag.since = now;
            diag.el.textContent = diagText();
            // The worst frame is over the last few seconds, not forever.
            if (++diag.ticks % 5 === 0) diag.worst = 0;
        }
        diag.raf = requestAnimationFrame(diagFrame);
    }
    function toggleDiag() {
        if (diag.el) {
            cancelAnimationFrame(diag.raf);
            diag.el.remove();
            diag.el = null;
            return;
        }
        diag.el = document.createElement('pre');
        diag.el.setAttribute('data-tvshell-diag', '');
        diag.el.style.cssText = 'position:fixed;top:12px;right:12px;z-index:2147483647;margin:0;padding:10px 14px;' +
            'background:rgba(0,0,0,.8);color:#9f9;font:14px/1.4 monospace;pointer-events:none;border-radius:6px';
        diag.frames = 0; diag.since = 0; diag.worst = 0; diag.lastFrame = 0; diag.ticks = 0; diag.ids = '';
        scanCatalogueIds();
        diag.el.textContent = diagText();
        document.body.appendChild(diag.el);
        diag.raf = requestAnimationFrame(function (now) { diag.since = now; diagFrame(now); });
    }
    function diagPress() {
        var now = Date.now();
        diag.presses = diag.presses.filter(function (t) { return now - t < 1500; });
        diag.presses.push(now);
        if (diag.presses.length < 5) return false;
        diag.presses = [];
        // Five quick Menu presses show the guide/diagnostic box (Menu never reaches the page as a key
        // on the Fire TV remote, and the guide may not be showing at all when something is wrong).
        if (typeof window.__tvToggleStats === 'function') window.__tvToggleStats(); else toggleDiag();
        return true;
    }
    /** The system is short of memory: free what the page can spare. Hook for the native side. */
    window.__tvTrim = function () {
        try { document.dispatchEvent(new CustomEvent('tvshell:trim')); } catch (err) { /* ignore */ }
    };

    /** Menu button: open the context menu of the focused element. */
    api.menu = function () {
        if (diagPress()) return true;
        var active = document.activeElement;
        if (!active || active === document.body) {
            if (!focusFirst()) return false;
            active = document.activeElement;
        }
        if (active.tagName === 'VIDEO' || active.tagName === 'AUDIO') {
            return api.openExternal();
        }
        // A combobox list (the playlist switcher) keeps focus in its search field while a row is
        // highlighted: Menu opens that row's own menu (Refresh, Info, Remove ...), as its "..." icon does.
        if (active.tagName === 'INPUT' && active.getAttribute('role') === 'combobox') {
            var rowId = active.getAttribute('aria-activedescendant');
            var row = rowId ? document.getElementById(rowId) : null;
            var rowTrigger = row && row.querySelector('[aria-haspopup="menu"]');
            if (rowTrigger) {
                rowTrigger.click();
                setTimeout(function () {
                    var pane = document.querySelector('.cdk-overlay-pane [role="menu"]');
                    var first = pane && pane.querySelector('[role="menuitem"]:not([disabled])');
                    if (first) setFocus(first, { silent: true });
                }, 150);
                return true;
            }
        }
        var keyboard = new KeyboardEvent('keydown', { key: 'ContextMenu', code: 'ContextMenu', bubbles: true, cancelable: true });
        if (active.dispatchEvent(keyboard)) {
            var r = active.getBoundingClientRect();
            var ev = new MouseEvent('contextmenu', { bubbles: true, cancelable: true, clientX: r.left + r.width / 2, clientY: r.top + r.height / 2, button: 2 });
            active.dispatchEvent(ev);
        }
        setTimeout(function () {
            var pane = document.querySelector('.cdk-overlay-pane [role="menu"]');
            if (pane) {
                var first = pane.querySelector('[role="menuitem"]:not([disabled])');
                if (first) setFocus(first, { silent: true });
            }
        }, 150);
        return true;
    };

    api.setForeground = function (on) {
        foreground = !!on;
        if (foreground) {
            // Back from standby or another app: let the page drop checks that were left waiting (see portal-status.service).
            try { window.dispatchEvent(new Event('tvshell-foreground')); } catch (e) { /* ignore */ }
            return;
        }
        document.querySelectorAll('video,audio').forEach(function (media) { if (media.hasAttribute('data-tv-desktop')) return; media.pause(); });
        // Unload cross-origin trailers immediately, before the dialog's closing animation.
        document.querySelectorAll('app-trailer-dialog iframe').forEach(function (frame) { frame.removeAttribute('src'); });
        document.querySelectorAll('app-trailer-dialog [data-test-id="trailer-dialog-close"]').forEach(function (button) { button.click(); });
    };

    /** Media keys from the remote. */
    api.media = function (action) {
        var media = activeVideo();
        if (!media || !media.isConnected) return false;
        switch (action) {
            case 'playpause': toggleMedia(media); break;
            case 'play': toggleMedia(media.paused ? media : null); break;
            case 'pause': if (!media.paused) media.pause(); break;
            case 'stop': media.pause(); try { media.currentTime = 0; } catch (e) { /* live */ } break;
            case 'rewind': try { media.currentTime = Math.max(0, media.currentTime - 15); } catch (e) { /* live */ } break;
            case 'fastforward': try { media.currentTime = media.currentTime + 30; } catch (e) { /* live */ } break;
            default: return false;
        }
        revealPlayerControls(media);
        return true;
    };

    var KEY_CODES = { ArrowLeft: 37, ArrowUp: 38, ArrowRight: 39, ArrowDown: 40, Enter: 13 };

    function stepForwardedRange(slider, key) {
        var before = slider.value;
        var increase = (key === 'ArrowRight') !== (getComputedStyle(slider).direction === 'rtl');
        if (slider.step.toLowerCase() === 'any') {
            // Chromium uses 1% of the range for an arrow press on step="any".
            var min = Number(slider.min || '0');
            var max = Number(slider.max || '100');
            var span = (isFinite(max) ? max : 100) - (isFinite(min) ? min : 0);
            slider.valueAsNumber += (increase ? 1 : -1) * Math.max(0, span) / 100;
        } else if (increase) {
            slider.stepUp();
        } else {
            slider.stepDown();
        }
        if (slider.value !== before) {
            slider.dispatchEvent(new Event('input', { bubbles: true, composed: true }));
            slider.dispatchEvent(new Event('change', { bubbles: true }));
        }
    }

    /**
     * D-pad and OK forwarded by the shell while a video is fullscreen: Chromium's fullscreen view
     * holds native focus then, so the keys never reach the page on their own. Replayed on the
     * focused element so the same handlers (this layer's, then the app's shortcuts) see them.
     */
    api.key = function (type, key) {
        var code = KEY_CODES[key];
        if (!code || (type !== 'keydown' && type !== 'keyup')) return false;
        var active = document.activeElement;
        var target = active && active !== document.body ? active : document;
        var fullscreen = document.fullscreenElement;
        var dir = DIR[key];
        if (type === 'keyup' && dir) heldArrow = null;
        // The fullscreen Android view can deliver trusted input to frames and text editors.
        if ((fullscreen && fullscreen.tagName === 'IFRAME') || target.tagName === 'IFRAME' ||
            (dir && isTextField(target) && (type === 'keyup' || passThroughArrow(target, dir)))) return false;
        var ev = new KeyboardEvent(type, { key: key, code: key, bubbles: true, cancelable: true });
        // The constructor ignores keyCode/which; players that still read them need the values.
        try {
            Object.defineProperty(ev, 'keyCode', { get: function () { return code; } });
            Object.defineProperty(ev, 'which', { get: function () { return code; } });
        } catch (e) {
            /* ignore */
        }
        var notHandled = target.dispatchEvent(ev);
        if (type !== 'keydown' || !notHandled || target === document) return true;
        // Synthetic keys do not perform the browser's native click or range action.
        if (key === 'Enter' &&
            (/^(BUTTON|A|SUMMARY)$/.test(target.tagName) || target.getAttribute('role') === 'button')) {
            target.click();
        } else if ((key === 'ArrowLeft' || key === 'ArrowRight') && target === document.activeElement &&
            target.matches('input[type="range"]:enabled') && !isDisabled(target)) {
            stepForwardedRange(target, key);
        }
        return true;
    };

    /** Hand the current stream to an external Android player (VLC, ...). */
    api.openExternal = function () {
        var url = api.currentStreamUrl();
        if (!url) {
            native('toast', 'No stream to open');
            return false;
        }
        native('openExternal', url, lastMediaTitle || document.title || '');
        return true;
    };

    /** The stream the app is (trying to) play: video.js keeps the original
     *  source on its player object even when no tech could play it. */
    function videoJsSource() {
        var roots = document.querySelectorAll('.video-js');
        for (var i = 0; i < roots.length; i++) {
            var player = roots[i].player;
            if (!player) continue;
            try {
                var src = typeof player.currentSrc === 'function' ? player.currentSrc() : '';
                if (!src && player.cache_ && player.cache_.sources && player.cache_.sources.length) src = player.cache_.sources[0].src;
                if (src && /^(https?|rtsp|rtmp):/i.test(src)) return src;
            } catch (e) {
                /* ignore */
            }
        }
        return null;
    }

    /** hls.js/MSE gives the page video a blob: address the native player cannot open; only real network URLs count. */
    function realMediaUrl(src) {
        return src && /^(https?|rtsp|rtmp):/i.test(src) ? src : '';
    }

    api.currentStreamUrl = function () {
        var fromVjs = videoJsSource();
        if (fromVjs) return fromVjs;
        var media = activeVideo();
        if (media) {
            var src = media.currentSrc || media.getAttribute('src') || '';
            if (/^(https?|rtsp|rtmp):/i.test(src)) return src;
        }
        return lastMediaUrl;
    };

    api.state = function () {
        var active = document.activeElement;
        return {
            active: active && active !== document.body ? describe(active) : null,
            lastMediaUrl: lastMediaUrl,
            navDepth: navDepth,
            canGoBack: canGoBackInApp(),
            scope: navigationScope() === document ? 'document' : 'overlay'
        };
    };

    function describe(el) {
        var label = el.getAttribute('aria-label') || el.getAttribute('placeholder') || '';
        if (!label && el.labels && el.labels.length) label = el.labels[0].textContent.trim();
        if (!label && el.getAttribute('aria-labelledby')) {
            var byId = document.getElementById(el.getAttribute('aria-labelledby'));
            if (byId) label = byId.textContent.trim();
        }
        return el.tagName.toLowerCase() + (el.id ? '#' + el.id : '') + (el.className && typeof el.className === 'string' ? '.' + el.className.trim().split(/\s+/).slice(0, 3).join('.') : '') +
            (label ? '[' + label.slice(0, 40) + ']' : '') + (el.textContent ? ' "' + el.textContent.trim().slice(0, 40) + '"' : '');
    }

    // ------------------------------------------------ media URL tracking
    // Never a stream: provider APIs, metadata, artwork, subtitles, page assets,
    // and the API hosts the page itself calls (TMDB metadata, the update check).
    var NOT_STREAM_RE = /\/(player_api|portal|get)\.php|\.(json|xml|png|jpe?g|webp|gif|svg|ico|css|js|woff2?|ttf|vtt|srt)(\?|#|$)/i;
    var NOT_STREAM_HOST_RE = /^https?:\/\/(api\.themoviedb\.org|image\.tmdb\.org|api\.github\.com)(:\d+)?([\/?#]|$)/i;
    // Schemes a stream can have; only http(s) can be one of our own files.
    var STREAM_SCHEME_RE = /^(https?|rtmps?|rtsps?|mms|udp|rtp):/i;
    // What only ever follows a playlist or manifest inside an MSE session: fMP4 /
    // CMAF / WebM segments (an .mp4 or .webm file itself plays from the element's src).
    var SEGMENT_RE = /\.(m4s|m4v|m4a|m4f|cmfv|cmfa|cmft|mp4|webm)(\?|#|$)/i;

    function remember(set, url) {
        set.delete(url);
        set.add(url);
        if (set.size > 300) set.delete(set.values().next().value);
    }

    /**
     * Records a request the page made. `authoritative`: the media element's own
     * http(s) source, which is the stream by definition.
     */
    function noteMediaUrl(url, title, authoritative) {
        if (!url || typeof url !== 'string') return;
        if (/^blob:|^data:/i.test(url)) return;
        var absolute;
        var trimmed = url.trim();
        if (STREAM_SCHEME_RE.test(trimmed) && !/^https?:/i.test(trimmed)) {
            absolute = trimmed; // as written: URL() would drop the '@' of udp://@239.0.0.1:1234
        } else {
            try {
                absolute = new URL(url, location.href).href;
            } catch (e) {
                return;
            }
        }
        if (!STREAM_SCHEME_RE.test(absolute)) return;
        if (/^https?:/i.test(absolute) && absolute.indexOf(location.origin) === 0) return; // our own files/API
        if (!authoritative && (NOT_STREAM_RE.test(absolute) || NOT_STREAM_HOST_RE.test(absolute))) return;
        var recognised = MEDIA_URL_RE.test(absolute);
        if (authoritative) {
            session = null; // a native source replaces any MediaSource session
            prevSession = null;
            setStream(absolute, title);
            return;
        }
        if (!session) {
            if (recognised) setStream(absolute, title); // no MSE engine attached: latest wins
            return;
        }
        if (session.pinned) {
            if (recognised) remember(session.seen, absolute);
            return; // a segment, a variant or a refresh of the current stream
        }
        // First request of the session. An engine that re-attached for the same
        // stream (hls.js recoverMediaError, a shaka MediaSource reset) asks for a
        // variant or a segment it already fetched: keep the stream it had.
        if (prevSession && prevSession.pin && prevSession.seen.has(absolute)) {
            session.pinned = true;
            session.seen = prevSession.seen;
            remember(session.seen, absolute);
            setStream(prevSession.pin, null);
            return;
        }
        // A segment never starts a stream: wait for the playlist, manifest or raw stream.
        if (SEGMENT_RE.test(absolute)) return;
        // Anything else is the source the engine was given, whatever its shape
        // (extension-less or .php streams included).
        session.pinned = true;
        remember(session.seen, absolute);
        setStream(absolute, title);
    }

    function setStream(url, title) {
        lastMediaUrl = url;
        if (title) lastMediaTitle = title;
    }

    function isMediaSource(obj) {
        return !!obj && ((typeof MediaSource !== 'undefined' && obj instanceof MediaSource) ||
            (typeof ManagedMediaSource !== 'undefined' && obj instanceof ManagedMediaSource));
    }

    /**
     * Every MSE engine the app uses (hls.js, video.js VHS, shaka, mpegts.js)
     * attaches a new MediaSource through URL.createObjectURL before it requests
     * the source it was given: the playlist, the DASH manifest or the raw TS
     * stream. That first request is what an external player needs; the requests
     * after it are variants, segments and refreshes. Until the new session's
     * first request, the previous stream stays available (an engine recovering
     * from an error re-attaches without asking for its source again). The
     * session ends when its MediaSource closes, i.e. when the engine detaches
     * it from the element. Revoking the object URL means nothing: shaka does
     * that as soon as the source opens, while it plays. Installed before the
     * bundle runs: shaka keeps the createObjectURL it finds when its module
     * is evaluated.
     */
    function installMediaSourceTracking() {
        var urlApi = window.URL;
        if (!urlApi || typeof urlApi.createObjectURL !== 'function') return;
        var create = urlApi.createObjectURL;
        urlApi.createObjectURL = function (obj) {
            var objectUrl = create.apply(urlApi, arguments);
            try {
                if (isMediaSource(obj)) {
                    endSession();
                    var current = session = { pinned: false, seen: new Set() };
                    obj.addEventListener('sourceclose', function () {
                        if (session === current) endSession();
                    });
                }
            } catch (e) {
                /* ignore */
            }
            return objectUrl;
        };
    }

    /** Closes the current session, keeping its stream for a recovery match. */
    function endSession() {
        if (session && session.pinned) prevSession = { pin: lastMediaUrl, seen: session.seen };
        session = null;
    }

    /** A copied stream URL: the user's pick, unless an engine is playing a stream it already has. */
    function noteCopiedUrl(url) {
        if (session && session.pinned) return; // e.g. a catch-up URL copied while live TV plays
        lastMediaUrl = url;
        if (session) {
            session.pinned = true;
            remember(session.seen, url);
        }
    }

    function installNetworkTracking() {
        installMediaSourceTracking();
        var open = XMLHttpRequest.prototype.open;
        var send = XMLHttpRequest.prototype.send;
        XMLHttpRequest.prototype.open = function (method, url) {
            try {
                this.__tvGetUrl = String(method).toUpperCase() === 'GET' ? String(url) : null;
            } catch (e) {
                /* ignore */
            }
            return open.apply(this, arguments);
        };
        // The URL is noted at send(), once the response type is known: HLS/DASH
        // engines (hls.js, video.js VHS) request playlists as text and media
        // segments as arraybuffer, and a segment is not "the stream" an external
        // player should get. (mpegts.js streams raw TS through fetch, below.)
        XMLHttpRequest.prototype.send = function () {
            try {
                var url = this.__tvGetUrl;
                var type = this.responseType;
                if (url && type !== 'arraybuffer' && type !== 'blob' && type !== 'json' && type !== 'document') noteMediaUrl(url);
            } catch (e) {
                /* ignore */
            }
            return send.apply(this, arguments);
        };
        if (window.fetch) {
            var fetchFn = window.fetch;
            window.fetch = function (input, init) {
                try {
                    var url = typeof input === 'string' ? input : input instanceof URL ? input.href : input && input.url;
                    if (!init || !init.method || String(init.method).toUpperCase() === 'GET') noteMediaUrl(url);
                } catch (e) {
                    /* ignore */
                }
                return fetchFn.apply(this, arguments);
            };
        }
        /**
         * Small live picture in the programme guide's corner (drawn by the app over the page).
         * First select on a channel: the page tunes it, the stream is shown there instead of full
         * screen. Second select on the same channel: the same stream goes to the full-screen player.
         * Kill switch: localStorage['guide-preview'] = 'off'.
         */
        var previewWanted = 0, previewActive = null, previewTimer = 0, previewWatch = 0;
        function previewOn() { return nativeLiveOn() && !killSwitchOff('guide-preview'); }
        api.previewCapable = function () { return previewOn(); };
        api.previewShowing = function () { return !!previewActive; };
        api.previewStop = function () { stopPreview(); }; // the phone app's close button
        function previewEnded() {
            previewActive = null;
            clearInterval(previewWatch);
            try { document.dispatchEvent(new CustomEvent('tv-guide-preview-ended')); } catch (err) { /* ignore */ }
        }
        function stopPreview() {
            if (!previewActive) return;
            native('previewStop');
            previewEnded();
        }
        function startPreview(v, url) {
            var box = document.querySelector('[data-tv-preview]');
            var r = box && box.getBoundingClientRect();
            if (!r || r.width < 8 || r.height < 8) return false;
            if (v) { try { v.pause(); } catch (err) { /* ignore */ } releasePageStream(v); }
            previewWanted = 0;
            previewActive = { url: url, title: document.title || '' };
            if (debugTextOn()) native('toast', 'Preview: ' + (String(url).split('?')[0].split('.').pop() || '?').slice(0, 5));
            native('previewStart', url, r.left, r.top, r.width, r.height, window.innerWidth);
            clearInterval(previewWatch);
            // The corner picture goes when the guide does.
            previewWatch = setInterval(function () {
                var b = document.querySelector('[data-tv-preview]');
                var br = b && b.isConnected && b.getBoundingClientRect(); // not isVisible(): the box is aria-hidden on purpose
                if (!br || br.width < 8 || br.height < 8) stopPreview();
            }, 400);
            return true;
        }
        /**
         * Guide diagnostics (memory, loaded channels, requests). Toggle with the Menu button while the
         * guide is open, or localStorage['guide-stats'] = 'on'. Off by default.
         */
        var statsBox = null, statsTimer = 0;
        function statsOn() { try { return localStorage.getItem('guide-stats') === 'on'; } catch (err) { return false; } }
        var backendGuide = null;
        function pollBackendGuide() {
            var base = ((window.__IPTVNATOR_CONFIG__ || {}).BACKEND_URL || '/api').replace(/\/+$/, '');
            fetch(base + '/guide-status', { cache: 'no-store' }).then(function (r) { return r.ok ? r.json() : null; })
                .then(function (j) { backendGuide = j; }, function () { backendGuide = null; });
        }
        var webBuild = null;
        function renderStats() {
            if (!statsBox) return;
            pollBackendGuide();
            var m = window.performance && performance.memory;
            var g = typeof window.__tvGuideStats === 'function' ? window.__tvGuideStats() : null;
            var c = typeof window.__tvGuideCache === 'function' ? window.__tvGuideCache() : null;
            var lines = ['page memory ' + (m ? Math.round(m.usedJSHeapSize / 1048576) + ' / ' + Math.round(m.jsHeapSizeLimit / 1048576) + ' MB' : 'n/a')];
            if (g) lines.push('channels ' + g.channels + ' | loaded ' + g.loaded + (g.empty ? ' (+' + g.empty + ' with no guide)' : '') + ' | on screen ' + g.visible + ' | waiting to save ' + g.queued, 'scan ' + (g.scanning ? 'running' : 'idle') + ' | scanned ' + g.scanned + ' | row requests ' + g.requests);
            if (c) lines.push('cache ' + c.cached + ' schedules | requests running ' + c.running + ' waiting ' + c.waiting);
            if (!backendGuide) lines.push('guide on this device: no answer yet from the app\'s own server');
            var b = typeof window.__tvGuideBulk === 'function' ? window.__tvGuideBulk() : null;
            var srv = null;
            try { srv = typeof window.__tvServers === 'function' ? window.__tvServers() : null; } catch (e) { /* none */ }
            if (srv) lines.push('server: ' + srv.role + ' (' + String(srv.active).replace(/^https?:\/\//, '') + ')');
            if (backendGuide && backendGuide.state) lines.push('guide on this device: ' + backendGuide.state + (backendGuide.channelCount ? ' (' + backendGuide.channelCount + ' channels, ' + Math.round((backendGuide.ageMs || 0) / 60000) + ' min old)' : '') + (backendGuide.error ? ' - ' + backendGuide.error : '') + '   [the line below is what the guide screen has asked for so far]');
            if (b) lines.push('guide file ' + b.state + (b.error ? ' (' + b.error + (b.retryInMs > 0 ? ', retry in ' + Math.ceil(b.retryInMs / 1000) + 's' : '') + ')' : '') + ' | ' + b.channels + ' channels in it | ' + b.kept + ' loaded here | ' + b.absent + ' not in it | ' + b.requests + ' requests' + (b.truncated ? ' | CUT SHORT' : ''));
            if (webBuild === null) { webBuild = ''; fetch('/build.txt', { cache: 'no-store' }).then(function (r) { return r.ok ? r.text() : ''; }).then(function (t) { webBuild = String(t).trim().slice(0, 60); }).catch(function () { /* none */ }); }
            var pdb = window.__tvPosDebug;
            if (pdb) lines.push('resume: shell reported ' + (pdb.fromShell || 0) + ' | page heard ' + pdb.heard + ' | saved ' + pdb.saved + ' | last ' + (pdb.lastUrl || '-') + ' @ ' + Math.round(pdb.lastSec || 0) + 's | page target ' + (pdb.target || '-') + (pdb.openedCount ? ' | opened ' + pdb.openedCount + 'x, last ' + pdb.opened : '') + (pdb.close ? ' | closed: ' + pdb.close : '') + (pdb.err ? ' | ERROR ' + pdb.err : ''));
            lines.push('app build: ' + (webBuild || 'unknown'));
            if (desktop) {
                var pt = window.__tvPointer;
                lines.push('pointer: ' + (fakePointer ? 'app arrow' : 'system') + (pt ? ' | mouse moves seen ' + pt.moves + ' | clicks ' + pt.downs + ' | at ' + pt.x + ',' + pt.y + ' | arrow in page ' + (pt.drawn ? 'yes' : 'no') : ' | not started'));
            }
            statsBox.textContent = lines.join('\n');
        }
        function setStats(on) {
            try { localStorage.setItem('guide-stats', on ? 'on' : 'off'); } catch (err) { /* ignore */ }
            clearInterval(statsTimer);
            if (!on) { if (statsBox && statsBox.parentNode) statsBox.parentNode.removeChild(statsBox); statsBox = null; return; }
            statsBox = document.createElement('div');
            statsBox.setAttribute('aria-hidden', 'true');
            statsBox.style.cssText = 'position:fixed;left:8px;bottom:8px;z-index:2147483647;pointer-events:none;white-space:pre;font:12px/1.35 monospace;color:#9f9;background:rgba(0,0,0,.75);padding:4px 8px;border-radius:4px';
            document.body.appendChild(statsBox);
            renderStats();
            statsTimer = setInterval(renderStats, 1000);
        }
        window.__tvToggleStats = function () { setStats(!statsBox); };
        if (statsOn()) setStats(true);
        document.addEventListener('keydown', function (e) {
            if (e.keyCode !== 82 && e.key !== 'Menu') return;
            if (!document.querySelector('.epg-guide__head')) return;
            e.preventDefault();
            setStats(!statsBox);
        }, true);
        document.addEventListener('tv-guide-select', function (e) {
            var intent = e && e.detail && e.detail.intent;
            clearTimeout(previewTimer);
            if (intent === 'preview' && previewOn()) {
                previewWanted = Date.now();
                // A channel that is already the active one may not play again: use what is current.
                previewTimer = setTimeout(function () {
                    if (!previewWanted || Date.now() - previewWanted > 4000) return;
                    var v = currentVideo || document.querySelector('video');
                    var url = (v && (realMediaUrl(v.currentSrc) || realMediaUrl(v.getAttribute('src')))) || api.currentStreamUrl();
                    if (url && document.querySelector('.epg-guide-row.is-active')) { if (!startPreview(v, url) && debugTextOn()) native('toast', 'Preview: no picture box'); }
                    else if (debugTextOn()) native('toast', 'Preview: no stream found yet');
                }, 1500);
                return;
            }
            previewWanted = 0;
            if (intent === 'commit' && previewActive) {
                var url = previewActive.url;
                stopPreview();
                if (claimNative(url)) handOff(currentVideo || document.createElement('video'), url);
            }
        });
        document.addEventListener('play', function (e) {
            var t = e.target;
            // The Windows app's own player lives in the page; it is the "native" player, not a page video to hand off.
            if (t && t.hasAttribute && t.hasAttribute('data-tv-desktop')) return;
            if (t && (t.tagName === 'VIDEO' || t.tagName === 'AUDIO')) {
                if (!foreground) { t.pause(); return; }
                currentVideo = t;
                noteMediaUrl(t.currentSrc || t.getAttribute('src'), null, true);
                lastMediaTitle = document.title;
                var startUrl = realMediaUrl(t.currentSrc) || realMediaUrl(t.getAttribute('src')) || api.currentStreamUrl();
                if (t.tagName === 'VIDEO' && previewWanted && Date.now() - previewWanted < 8000 && previewOn() && startUrl && startPreview(t, startUrl)) return;
                if (t.tagName === 'VIDEO' && (nativeLiveOn() || (nativeMoviesOn() && isVodUrl(startUrl))) && claimNative(startUrl)) {
                    handOff(t, startUrl);
                }
            }
        }, true);
        /**
         * Providers often allow one connection per account. A paused page video keeps its download
         * open, so the built-in player's own connection can be refused; drop the page's stream first.
         * Kill switch: localStorage['free-page-stream'] = 'off'.
         */
        function releasePageStream(v) {
            try { if (localStorage.getItem('free-page-stream') === 'off') return; } catch (err) { /* default on */ }
            try { v.pause(); v.removeAttribute('src'); v.load(); } catch (err) { /* ignore */ }
        }

        /**
         * A black cover over the page from the moment a movie or episode is handed to the built-in
         * player until it closes, so the page's own player is never seen. Removed when the shell
         * comes back to the foreground, or after a few seconds if the player never opened.
         */
        var cover = null, coverTimer = 0, coverVideo = null, nativeOpen = false;
        function showCover(v) {
            coverVideo = v || null;
            nativeOpen = true;
            if (!cover) {
                cover = document.createElement('div');
                cover.setAttribute('data-tvshell-cover', '');
                cover.style.cssText = 'position:fixed;inset:0;z-index:2147483646;background:#000;color:#9aa;' +
                    'display:flex;align-items:center;justify-content:center;font:20px sans-serif';
                cover.textContent = 'Opening player…';
                document.body.appendChild(cover);
            }
            clearTimeout(coverTimer);
            coverTimer = setTimeout(hideCover, 8000);
        }
        function hideCover() {
            clearTimeout(coverTimer);
            if (cover) { cover.remove(); cover = null; }
        }
        /**
         * Closes the page's own "Now playing" panel (the web player and its error screen), so
         * nothing of it is left to come back to. Returns whether a close button was found.
         */
        function closePagePlayer() {
            try {
                var buttons = document.querySelectorAll('button,[role="button"]');
                for (var i = 0; i < buttons.length; i++) {
                    var label = (buttons[i].getAttribute('aria-label') || buttons[i].textContent || '').trim();
                    if (/close player/i.test(label) && buttons[i].isConnected) { buttons[i].click(); return true; }
                }
            } catch (err) { /* ignore */ }
            return false;
        }
        /** The built-in player closed: drop the cover; close the page's player if it is still there. */
        var nativePlaying = null;
        function announceNativePlaying() {
            var n = nativePlaying;
            if (!n || Date.now() - n.at < 3000 || killSwitchOff('native-history')) return;
            nativePlaying = null;
            try { document.dispatchEvent(new CustomEvent('tvshell:native-playing', { detail: { url: n.url } })); } catch (err) { /* ignore */ }
        }
        /** The built-in player closed a movie or episode: tell the page where it stopped so it can save it. */
        window.__tvNativePosition = function (url, seconds, duration, closeInfo) {
            var pd = window.__tvPosDebug = window.__tvPosDebug || { heard: 0, saved: 0 };
            pd.fromShell = (pd.fromShell || 0) + 1;
            pd.lastUrl = urlTail(url);
            pd.lastSec = seconds;
            pd.close = closeInfo || '';
            if (killSwitchOff('native-resume')) return;
            try {
                document.dispatchEvent(new CustomEvent('tvshell:native-position', {
                    detail: { url: url, tail: urlTail(url), positionSeconds: seconds, durationSeconds: duration }
                }));
            } catch (err) { /* ignore */ }
        };
        window.__tvNativeClosed = function (zap) {
            announceNativePlaying();
            if (previewActive) previewEnded(); // the app dropped the corner picture when it paused
            // Channel up/down in the built-in player: play the next channel of the guide.
            if (zap) setTimeout(function () { zapChannel(zap > 0 ? 1 : -1); }, 150);
            guideReturnFocus(zap ? 900 : 250);
            // The cover may be gone already (it times out while a movie plays); the page's player
            // still has to be closed when the built-in player is.
            if (!nativeOpen) return;
            nativeOpen = false;
            coverVideo = null;
            closePagePlayer();
            hideCover();
            // The panel can render a moment late: look again for a short while.
            var tries = 0;
            var again = setInterval(function () {
                if (++tries > 8 || !document.querySelector('app-portal-detail-shell') ) { clearInterval(again); return; }
                if (closePagePlayer()) clearInterval(again);
            }, 250);
        };
        /**
         * Coming back from the built-in player, put the selection on the channel that was playing in the
         * programme guide instead of letting it fall to the first button on the page. Looks for a short
         * while because the page can render a moment after the app returns.
         * Kill switch: localStorage['guide-return-focus'] = 'off'.
         */
        function guideReturnFocus(delay) {
            if (killSwitchOff('guide-return-focus')) return;
            var tries = 0;
            function attempt() {
                var cell = document.querySelector('.epg-guide-row.is-active .epg-guide-row__channel');
                if (!cell || !isVisible(cell)) {
                    if (++tries < 8) setTimeout(attempt, 250);
                    return;
                }
                var active = document.activeElement;
                var inGuide = active && active !== document.body && active.closest && active.closest('.epg-guide-row');
                if (inGuide) return; // the selection is already in the guide: leave it
                if (ensureFocusable(cell)) setFocus(cell, { silent: true });
            }
            setTimeout(attempt, delay);
        }
        /** Plays the channel after (or before) the playing one in the programme guide, if it is open. */
        function zapChannel(dir) {
            var rows = Array.prototype.slice.call(document.querySelectorAll('.epg-guide-row'));
            var at = -1;
            for (var i = 0; i < rows.length; i++) if (rows[i].classList.contains('is-active')) { at = i; break; }
            var next = at >= 0 ? rows[at + dir] : null;
            var button = next && next.querySelector('.epg-guide-row__channel');
            if (button) button.click();
        }
        /**
         * Where the page wants this movie or episode to start (its saved position), 0 for the beginning.
         * The page names it in window.__tvResumeAt = {tail, seconds} when it opens the item; the stream is
         * matched by the last part of its address because the page and the shell may spell the rest differently.
         * Kill switch: localStorage['native-resume'] = 'off'.
         */
        function urlTail(u) {
            return String(u || '').split('?')[0].split('/').pop();
        }
        function resumeSecondsFor(url) {
            try {
                if (killSwitchOff('native-resume')) return 0;
                var r = window.__tvResumeAt;
                if (!r || !r.tail || r.tail !== urlTail(url)) return 0;
                return r.seconds > 5 ? r.seconds : 0;
            } catch (err) { return 0; }
        }
        /**
         * The episodes that follow the one being opened (the series page publishes them in window.__tvEpisodeQueue),
         * one link per line, so the built-in player can offer "Next episode" and play them in turn. Matched to the
         * opened stream by its file name. Kill switch: localStorage['native-next-episode'] = 'off'.
         */
        function nextLinksFor(url) {
            try {
                if (killSwitchOff('native-next-episode')) return '';
                var q = window.__tvEpisodeQueue;
                if (!q || !q.next || !q.next.length || !q.url || urlTail(q.url) !== urlTail(url)) return '';
                return q.next.slice(0, 60).filter(function (n) { return typeof n === 'string' && /^https?:\/\//.test(n) && n.indexOf('\n') < 0; }).join('\n');
            } catch (err) { return ''; }
        }
        function handOff(v, url) {
            showCover(v);
            try { v.pause(); } catch (err) { /* ignore */ }
            native('onSilentPlayback', url, document.title || '', resumeSecondsFor(url), nextLinksFor(url));
            // The page never sees this stream advance (the built-in player has it), so tell the page once
            // the built-in player has stayed open a few seconds: that is when "recently viewed" is saved.
            // Kill switch: localStorage['native-history'] = 'off'.
            // The Android app pauses the page's timers while its own player is in front, so the timer below
            // may only fire after the viewer is back: the same announcement is made when the built-in
            // player closes (it goes by the clock, not by the timer).
            nativePlaying = { url: url, at: Date.now() };
            setTimeout(function () { if (nativeOpen) announceNativePlaying(); }, 3500);
            // Behind the cover: close the page's player. Without a close button, at least drop its stream.
            if (!closePagePlayer()) {
                releasePageStream(v);
                // The close button may not be drawn yet at this moment: keep looking for a moment.
                var tries = 0;
                var poll = setInterval(function () {
                    if (++tries > 10 || closePagePlayer()) clearInterval(poll);
                }, 300);
            }
        }
        /**
         * The page asks for a movie or episode before it builds any player of its own: the stream goes straight to the
         * built-in player and the page never loads it. Returns true when the built-in player took it (the page then
         * mounts no player); false leaves the page to play it as before. Kill switch: localStorage['native-direct'] = 'off'.
         */
        window.__tvOpenNative = function (url, title) {
            try {
                if (!isAndroid || !foreground || !nativeMoviesOn() || killSwitchOff('native-direct')) return false;
                url = String(url || '');
                if (!/\/(movie|series)\//.test(url) || !isVodUrl(url) || !claimNative(url)) return false;
                showCover(null);
                native('onSilentPlayback', url, title || document.title || '', resumeSecondsFor(url), nextLinksFor(url));
                nativePlaying = { url: url, at: Date.now() };
                setTimeout(function () { if (nativeOpen) announceNativePlaying(); }, 3500);
                var tries = 0;
                var poll = setInterval(function () {
                    if (++tries > 10 || closePagePlayer()) clearInterval(poll);
                }, 300);
                return true;
            } catch (err) { return false; }
        };
        /** Movie and episode streams hand over as soon as the page names them, before any picture shows. */
        document.addEventListener('loadstart', function (e) {
            var v = e.target;
            if (!v || v.tagName !== 'VIDEO' || !foreground || !nativeMoviesOn()) return;
            var url = realMediaUrl(v.currentSrc) || realMediaUrl(v.getAttribute('src'));
            if (!url || !/\/(movie|series)\//.test(url) || !isVodUrl(url) || !claimNative(url)) return;
            handOff(v, url);
        }, true);
        /**
         * The page's own player never shows for a movie or episode on the Android app: the built-in player plays them,
         * and the page's player only has to start (hidden) so the hand-over can happen. It used to flash before the hand-over
         * and when the built-in player closed. If the page's player is still the one playing after a few seconds (a stream
         * the built-in player did not take), it is shown again, so nothing ever plays out of sight.
         * Kill switch: localStorage['hide-page-player'] = 'off'.
         */
        (function () {
            if (!isAndroid || killSwitchOff('hide-page-player')) return;
            var style = document.createElement('style');
            style.id = 'tv-hide-page-player';
            style.textContent = 'html.tv-hide-player app-portal-inline-player,html.tv-hide-player app-web-player-view{opacity:0!important;pointer-events:none!important}';
            (document.head || document.documentElement).appendChild(style);
            var root = document.documentElement;
            var revealed = false, playingSince = 0;
            setInterval(function () {
                var host = document.querySelector('app-portal-inline-player,app-web-player-view');
                if (!host) { revealed = false; playingSince = 0; root.classList.remove('tv-hide-player'); return; }
                if (!nativeMoviesOn() || /\/live(\/|$)/.test(location.pathname)) { root.classList.remove('tv-hide-player'); return; }
                var v = host.querySelector('video');
                var playing = !!v && !v.paused && v.readyState > 2 && v.currentTime > 1;
                if (!playing || nativeOpen) playingSince = 0;
                else if (!playingSince) playingSince = Date.now();
                else if (Date.now() - playingSince > 4000) revealed = true;
                root.classList.toggle('tv-hide-player', !revealed);
            }, 150);
        })();
        var silenceChecked = {};
        /** True once per URL per 8 s, so one tap opens the player once but a later tap opens it again. */
        function claimNative(url) {
            var now = Date.now();
            if (silenceChecked[url] && now - silenceChecked[url] < 8000) return false;
            silenceChecked[url] = now;
            return true;
        }
        /**
         * Xtream movie and episode streams live under /movie/ and /series/. A failure there (a
         * container the page cannot play, such as MKV) goes straight to the built-in player with no
         * dialog; everything else keeps the "open in another player?" prompt.
         */
        function nativeMoviesOn() {
            // A TV's own browser (Windows app opened over the home network) has no built-in player to hand over
            // to: the page's web player plays movies and episodes there.
            if (!isAndroid && !desktop) return false;
            try { return localStorage.getItem('native-movies') !== 'off'; } catch (err) { return true; }
        }
        function isVodUrl(url) {
            var path = String(url || '').split('?')[0];
            if (!path) return false;
            // Live channels stay in the page: anything under /live/, HLS playlists, raw MPEG-TS, a stream
            // with no file extension (the older /user/pass/id live form), or anything played from a
            // live screen. A movie or episode is /movie/ or /series/, or ends in a video file extension.
            if (/\/live(\/|$)/.test(location.pathname)) return false;
            if (/\/live\//.test(path) || /\.(m3u8?|ts)$/i.test(path)) return false;
            return /\/(movie|series)\//.test(path) || /\.(mkv|mp4|avi|mov|wmv|flv|webm|m4v|mpe?g)$/i.test(path);
        }
        function reportPlaybackError(url, title, code) {
            if (nativeLiveOn() || (nativeMoviesOn() && isVodUrl(url))) {
                // While the built-in player is on screen the page is in the background: its late
                // errors must not raise the old "open in another player?" dialog behind it.
                if (!foreground || !claimNative(url)) return;
                showCover(currentVideo);
                native('onSilentPlayback', url, title || '', resumeSecondsFor(url), nextLinksFor(url));
                return;
            }
            native('onPlaybackError', url, title || '', code);
        }
        var promptedFor = null, promptedRoot = null;
        /** One prompt per load attempt of a URL (the error event and the vjs-error mutation form one attempt). */
        function armPrompt(url, root) {
            if (url === promptedFor && root === promptedRoot) return false;
            promptedFor = url;
            promptedRoot = root;
            return true;
        }
        document.addEventListener('error', function (e) {
            var t = e.target;
            if (!t || !(t.tagName === 'VIDEO' || t.tagName === 'AUDIO')) return;
            var failedSource = t.currentSrc || t.getAttribute('src');
            var failedAttempt = t.__tvLoadAttempt || 0;
            // Let the player settle (video.js reports its own error afterwards).
            setTimeout(function () {
                if (!t.isConnected || activeVideo() !== t ||
                    (t.__tvLoadAttempt || 0) !== failedAttempt ||
                    (t.currentSrc || t.getAttribute('src')) !== failedSource) return;
                var url = api.currentStreamUrl();
                var code = (t.error && t.error.code) || (hasPlayerError(t) ? 4 : 0);
                // 1 = aborted, 2 = network: the connection failed, not the format; an external
                // player would fail the same way.
                if (!url || code < 3 || !armPrompt(url, t.closest ? t.closest('.video-js') : null)) return;
                lastMediaTitle = document.title;
                reportPlaybackError(url, lastMediaTitle || '', String(code));
            }, 400);
        }, true);
        /**
         * A movie whose audio the WebView cannot decode (AC3, DTS, ...) plays fine but silent, which
         * raises no error. After a few seconds of real playback, a finite, unmuted video with zero
         * decoded audio bytes is offered to the built-in player. Once per URL.
         * Kill switch: localStorage['silent-check'] = 'off'.
         */
        /**
         * Movies and episodes (finite duration) go straight to the built-in player as soon as their
         * length is known, so there is no silent start; live TV stays in the page.
         * Kill switch: localStorage['native-movies'] = 'off'.
         */
        document.addEventListener('loadedmetadata', function (e) {
            var v = e.target;
            if (!v || v.tagName !== 'VIDEO' || !foreground) return;
            if (v.hasAttribute && v.hasAttribute('data-tv-desktop')) return;
            if (!nativeMoviesOn()) return;
            if (!isFinite(v.duration) || v.duration < 120) return;
            var url = api.currentStreamUrl();
            if (!url || !isVodUrl(url) || !claimNative(url)) return;
            handOff(v, url);
        }, true);
        function watchForSilence(v) {
            if (!isAndroid && !desktop) return; // nothing to hand a silent stream to in a TV's browser
            try { if (localStorage.getItem('silent-check') === 'off') return; } catch (e) { /* default on */ }
            if (v.__tvSilenceWatch) return;
            v.__tvSilenceWatch = true;
            var startedAt = null, ticks = 0;
            var timer = setInterval(function () {
                if (!v.isConnected || ++ticks > 20) { clearInterval(timer); v.__tvSilenceWatch = false; return; }
                if (v.paused || v.seeking || v.readyState < 3) { startedAt = null; return; }
                if (startedAt === null) startedAt = v.currentTime;
                if (v.currentTime - startedAt < 5) return;
                clearInterval(timer);
                v.__tvSilenceWatch = false;
                var decoded = v.webkitAudioDecodedByteCount;
                if (typeof decoded !== 'number' || decoded > 0) return; // unsupported property or audio is flowing
                if (v.muted || v.volume === 0) return;
                if (!isFinite(v.duration) || v.duration < 120) return; // live TV and short clips: skip
                var url = api.currentStreamUrl();
                if (!url || !isVodUrl(url) || !claimNative(url)) return;
                native('onSilentPlayback', url, document.title || '', resumeSecondsFor(url), nextLinksFor(url));
            }, 1000);
        }
        // The screen stays on only while something plays (the shell holds no wake lock otherwise).
        ['playing', 'pause', 'ended', 'emptied'].forEach(function (type) {
            document.addEventListener(type, function (e) {
                var t = e.target;
                if (!t || !(t.tagName === 'VIDEO' || t.tagName === 'AUDIO')) return;
                if (t.hasAttribute && t.hasAttribute('data-tv-desktop')) return;
                if (type === 'playing' && !t.__tvKeepWatch) {
                    // Leaving a player removes its element before it pauses or empties, and the
                    // events of a detached element never reach the document: listen on it too.
                    t.__tvKeepWatch = true;
                    ['pause', 'ended', 'emptied'].forEach(function (other) {
                        t.addEventListener(other, function () { syncKeepScreenOn(false); });
                    });
                }
                if (type === 'playing' && t.tagName === 'VIDEO') dropVjsSeekBar(t);
                if (type === 'playing' && t.tagName === 'VIDEO') watchForSilence(t);
                syncKeepScreenOn(type === 'playing');
            }, true);
        });
        document.addEventListener('iptvnator:playback-issue', function (event) {
            var code = event.detail && event.detail.code;
            if (code !== 'unsupported-codec' && code !== 'unsupported-container' && code !== 'media-decode-error') return;
            var url = api.currentStreamUrl();
            var root = currentVideo && currentVideo.closest ? currentVideo.closest('.video-js') : null;
            if (!url || !armPrompt(url, root)) return;
            reportPlaybackError(url, document.title || '', '4');
        });
        // video.js never sets the <video> src when no tech accepts the source
        // (raw .ts streams): it flags its root with `vjs-error` instead.
        var vjsObserver = new MutationObserver(function (mutations) {
            for (var i = 0; i < mutations.length; i++) {
                var el = mutations[i].target;
                if (el.nodeType !== 1 || !el.classList || !el.classList.contains('video-js') || !el.classList.contains('vjs-error')) continue;
                // No error-code filter here: video.js reports a manifest the page may not read
                // (no CORS headers, the common case on a TV) as a network error, and an external
                // player, which has no CORS, is exactly what plays it.
                var url = videoJsSource();
                if (!url || !armPrompt(url, el)) continue;
                lastMediaTitle = document.title;
                reportPlaybackError(url, lastMediaTitle || '', '4');
            }
        });
        vjsObserver.observe(document.documentElement, { attributes: true, attributeFilter: ['class'], subtree: true });
        document.addEventListener('loadstart', function (e) {
            var t = e.target;
            if (t && (t.tagName === 'VIDEO' || t.tagName === 'AUDIO')) {
                t.__tvLoadAttempt = (t.__tvLoadAttempt || 0) + 1;
                currentVideo = t;
                noteMediaUrl(t.currentSrc || t.getAttribute('src'), null, true);
                promptedFor = null; // a new load attempt may prompt once more
                promptedRoot = null;
                if (t.tagName === 'VIDEO') setTimeout(function () { dropVjsSeekBar(t); }, 0);
            }
        }, true);
    }

    /** The app runs video.js with `controls: false` (it draws its own controls), yet video.js
     *  still updates the hidden seek bar every 30 ms while a stream plays (two animation frames,
     *  a layout read, a time tooltip): about a third of the main thread at Stick speed. Drop that
     *  one component once the player is ready (plugins add their buttons to the bar then); the rest
     *  of the bar stays, so Player#reset() and the control-bar plugins keep working. A player that
     *  shows its own chrome (shared controls switched off) keeps everything. */
    function dropVjsSeekBar(video) {
        var root = video.closest && video.closest('.video-js');
        var p = root && root.player;
        if (!p || p.__tvSeekBarDropped || typeof p.ready !== 'function') return;
        p.__tvSeekBarDropped = true;
        p.ready(function () {
            try {
                if (p.controls()) return;
                var bar = p.getChild('ControlBar');
                var pc = bar && bar.getChild('ProgressControl');
                if (!pc) return;
                bar.removeChild(pc);
                pc.dispose();
                bar.progressControl = undefined; // Player#resetProgressBar_ reads it
            } catch (e) {
                log('vjs seek bar: ' + e);
            }
        });
    }

    /** "Copy stream URL" is the app's documented fallback for streams the
     *  browser cannot play — on a TV that becomes "open in an external player". */
    function installClipboardHook() {
        var clip = navigator.clipboard;
        var original = clip && typeof clip.writeText === 'function' ? clip.writeText.bind(clip) : null;
        var writeText = function (text) {
            try {
                if (typeof text === 'string' && /^(https?|rtsp|rtmp|udp|rtp|mms):\/\//i.test(text.trim())) {
                    noteCopiedUrl(text.trim());
                    native('onUrlCopied', text.trim(), lastMediaTitle || document.title || '');
                }
            } catch (e) {
                /* ignore */
            }
            if (original) return original(text).catch(function () { /* clipboard may be unavailable on TV */ });
            return Promise.resolve();
        };
        try {
            if (clip) {
                Object.defineProperty(clip, 'writeText', { value: writeText, configurable: true });
            } else {
                Object.defineProperty(navigator, 'clipboard', { value: { writeText: writeText, readText: function () { return Promise.resolve(''); } }, configurable: true });
            }
        } catch (e) {
            log('clipboard hook failed: ' + e);
        }
        // Angular CDK's clipboard copies through a hidden textarea and
        // document.execCommand('copy'): that path raises a `copy` event.
        document.addEventListener('copy', function (e) {
            try {
                var t = e.target;
                var text = (t && typeof t.value === 'string' && t.value) || (window.getSelection ? window.getSelection().toString() : '');
                text = (text || '').trim();
                if (/^(https?|rtsp|rtmp|udp|rtp|mms):\/\/\S+$/i.test(text)) {
                    noteCopiedUrl(text);
                    native('onUrlCopied', text, lastMediaTitle || document.title || '');
                }
            } catch (err) {
                /* ignore */
            }
        }, true);
    }

    // ------------------------------------------------------- navigation
    /** True when the previous history entry belongs to this document (the test the
     *  workspace header uses); navDepth is the fallback without the Navigation API. */
    function canGoBackInApp() {
        var nav = window.navigation;
        if (nav && nav.currentEntry && typeof nav.entries === 'function') {
            var index = nav.currentEntry.index;
            var prev = index > 0 ? nav.entries()[index - 1] : null;
            return !!(prev && prev.sameDocument);
        }
        return navDepth > 0;
    }

    function installHistoryTracking() {
        var pushState = history.pushState;
        history.pushState = function () {
            navDepth += 1;
            rememberReturnFocus();
            var result = pushState.apply(this, arguments);
            scheduleRefocus();
            watchForPlay();
            return result;
        };
        window.addEventListener('popstate', function () {
            if (navDepth > 0) navDepth -= 1;
            scheduleRefocus();
        });
    }

    /**
     * A details screen draws its Play button a moment after the page changes (the details are fetched
     * first), by which time focus has already been placed elsewhere. For a few seconds after a page
     * change, until the D-pad is used, focus moves to the Play button as soon as it appears.
     * Kill switch: localStorage['focus-play'] = 'off'.
     */
    var lastDpadAt = 0;
    var playWatch = null;
    function watchForPlay() {
        try { if (localStorage.getItem('focus-play') === 'off') return; } catch (err) { /* default on */ }
        var stamp = Date.now();
        var ticks = 0;
        if (playWatch) clearInterval(playWatch);
        playWatch = setInterval(function () {
            if (++ticks > 40 || lastDpadAt > stamp) { clearInterval(playWatch); playWatch = null; return; }
            var buttons = document.querySelectorAll('.play-btn:not(.play-btn--secondary)');
            for (var i = 0; i < buttons.length; i++) {
                var el = buttons[i];
                if (!qualifies(el)) continue;
                if (document.activeElement !== el) setFocus(el, { silent: true });
                clearInterval(playWatch);
                playWatch = null;
                return;
            }
        }, 200);
    }

    var refocusTimer = null;
    function scheduleRefocus() {
        if (refocusTimer) clearTimeout(refocusTimer);
        refocusTimer = setTimeout(function () {
            refocusTimer = null;
            if (returnTarget && Date.now() - returnTarget.at < 15000) return; // Back is about to restore it
            var active = document.activeElement;
            if (!active || active === document.body || !active.isConnected || !isVisible(active)) {
                var scope = navigationScope();
                var picture = scope === document.fullscreenElement && scope.querySelector('video');
                // A tap releases button focus. Recover on the picture so the dock can still hide.
                if (picture && isVisible(picture) && ensureFocusable(picture)) setFocus(picture, { silent: true });
                else focusFirst(scope);
            } else if (!active.classList.contains(FOCUS_CLASS)) {
                paintFocus(active);
                lastRect = rectOf(active);
            }
        }, 350);
    }

    function installFocusMirror() {
        // Keep the ring on whatever the app focuses itself (dialog autofocus...).
        document.addEventListener('focusin', function (e) {
            var t = e.target;
            if (!t || t === document.body || t.nodeType !== 1) return;
            var previous = document.querySelectorAll('.' + FOCUS_CLASS);
            for (var i = 0; i < previous.length; i++) if (previous[i] !== t) previous[i].classList.remove(FOCUS_CLASS);
            paintFocus(t);
            lastRect = rectOf(t);
        }, true);
        // When the focused element disappears (virtual scroll recycling, route
        // change), re-establish focus near the previous position.
        var observer = new MutationObserver(function () {
            var active = document.activeElement;
            if (!active || active === document.body) scheduleRefocus();
        });
        observer.observe(document.documentElement, { childList: true, subtree: true });
    }


    // ------------------------------------------------------- refresh library button
    /**
     * A Refresh button beside "+" in the top bar. The TV has no hover and no R key, and the
     * playlist menu's refresh sits behind a search box that keeps the remote. It drops the saved
     * library (the next load fetches it again from the provider) and reloads the page.
     * Kill switch: localStorage['refresh-button'] = 'off'.
     */
    function refreshLibrary() {
        var done = false;
        function reload() { if (!done) { done = true; location.reload(); } }
        try {
            var req = indexedDB.deleteDatabase('iptvnator-catalogue');
            req.onsuccess = reload;
            req.onerror = reload;
            req.onblocked = function () { setTimeout(reload, 400); };
        } catch (err) { /* reload anyway */ }
        setTimeout(reload, 2500);
    }
    function ensureRefreshButton() {
        try { if (localStorage.getItem('refresh-button') === 'off') return; } catch (err) { /* default on */ }
        var bar = document.querySelector('.header-actions--leading');
        if (!bar || bar.querySelector('[data-tvshell-refresh]')) return;
        var add = bar.querySelector('button:not(.shortcuts-trigger)');
        if (!add) return;
        var btn = add.cloneNode(true);
        btn.setAttribute('data-tvshell-refresh', '');
        btn.removeAttribute('mat-icon-button');
        btn.setAttribute('aria-label', 'Refresh library');
        btn.setAttribute('title', 'Refresh library');
        btn.removeAttribute('aria-describedby');
        var icon = btn.querySelector('mat-icon');
        if (icon) icon.textContent = 'sync';
        btn.addEventListener('click', function (e) {
            e.preventDefault();
            e.stopPropagation();
            btn.disabled = true;
            refreshLibrary();
        });
        add.after(btn);
    }


    // ------------------------------------------------------- in-page Back button
    /**
     * A "Back" button on a details screen itself, top left above the poster, where it is easy to
     * find; the top bar's arrow is small and far away. It presses that same top-bar Back.
     * Kill switch: localStorage['page-back'] = 'off'.
     */
    function ensurePageBack() {
        try { if (localStorage.getItem('page-back') === 'off') return; } catch (err) { /* default on */ }
        var inner = document.querySelector('app-portal-detail-shell .shell__hero-inner');
        var existing = document.querySelector('[data-tvshell-page-back]');
        if (!inner) { if (existing) existing.remove(); return; }
        if (existing && inner.contains(existing)) return;
        if (existing) existing.remove();
        if (getComputedStyle(inner).position === 'static') inner.style.position = 'relative';
        var btn = document.createElement('button');
        btn.type = 'button';
        btn.setAttribute('data-tvshell-page-back', '');
        btn.setAttribute('aria-label', 'Back');
        btn.textContent = '←  Back';
        btn.style.cssText = 'position:absolute;top:14px;left:24px;z-index:6;padding:10px 20px;border:0;border-radius:10px;' +
            'background:rgba(0,0,0,.55);color:#fff;font:600 16px sans-serif;cursor:pointer';
        btn.addEventListener('click', function (e) {
            e.preventDefault();
            var top = document.querySelector('[data-test-id="workspace-header-back"]');
            if (top) top.click(); else history.back();
        });
        inner.insertBefore(btn, inner.firstChild);
    }


    // ------------------------------------------------------- full-width details
    /** Marks the page while a details screen is open, so the category list can step aside (see installStyle). */
    function syncDetailMode() {
        var on = !!document.querySelector('app-portal-detail-shell');
        try { if (localStorage.getItem('detail-fullscreen') === 'off') on = false; } catch (err) { /* default on */ }
        var root = document.documentElement;
        if (on !== root.classList.contains('tv-detail')) {
            root.classList.toggle('tv-detail', on);
            if (!on) restoreReturnFocus();
        }
    }

    /**
     * The card that had focus when a details screen opened, so Back lands on it again instead of at
     * the top left. Matched by its text (the list is redrawn when it comes back).
     * Kill switch: localStorage['return-focus'] = 'off'.
     */
    var returnTarget = null;
    function focusKey(el) {
        var text = (el.getAttribute('aria-label') || el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 120);
        return text ? el.tagName + '|' + text : '';
    }
    function rememberReturnFocus() {
        try { if (localStorage.getItem('return-focus') === 'off') return; } catch (err) { /* default on */ }
        if (document.querySelector('app-portal-detail-shell')) return; // already on a details screen
        var active = document.activeElement;
        if (!active || active === document.body || !active.closest('main,[role="main"]')) return;
        var key = focusKey(active);
        if (key) returnTarget = { key: key, at: Date.now() };
    }
    function restoreReturnFocus() {
        var target = returnTarget;
        if (!target) return;
        var stamp = Date.now();
        var ticks = 0;
        var timer = setInterval(function () {
            if (++ticks > 25 || lastDpadAt > stamp || document.querySelector('app-portal-detail-shell')) {
                clearInterval(timer);
                returnTarget = null;
                if (ticks > 25 && (!document.activeElement || document.activeElement === document.body)) focusFirst();
                return;
            }
            var list = candidates(document, null);
            for (var i = 0; i < list.length; i++) {
                if (list[i].el.closest('main,[role="main"]') && focusKey(list[i].el) === target.key) {
                    setFocus(list[i].el, { silent: true });
                    clearInterval(timer);
                    returnTarget = null;
                    return;
                }
            }
        }, 200);
    }


    // ------------------------------------------------------- player volume mode
    /**
     * The player's volume slider is no D-pad stop (it trapped Left/Right, so the buttons beyond it
     * could not be reached). OK on the speaker button starts volume mode instead: arrows change the
     * volume, OK mutes or unmutes, Back leaves it. Kill switch: localStorage['volume-mode'] = 'off'.
     */
    var volumeMode = null;
    function exitVolumeMode() {
        if (!volumeMode) return false;
        volumeMode.group.classList.remove('tv-volume-active');
        volumeMode = null;
        return true;
    }
    function installVolumeMode() {
        try { if (localStorage.getItem('volume-mode') === 'off') return; } catch (err) { /* default on */ }
        var st = document.createElement('style');
        st.textContent = '.tv-volume-active .player-controls__slider--volume{outline:3px solid #7cc4ff!important;outline-offset:3px;border-radius:6px}';
        document.head.appendChild(st);
        document.addEventListener('keydown', function (e) {
            var key = e.key;
            if (volumeMode) {
                if (/^Arrow/.test(key)) {
                    e.preventDefault();
                    e.stopImmediatePropagation();
                    var slider = volumeMode.group.querySelector('.player-controls__slider--volume');
                    if (!slider) { exitVolumeMode(); return; }
                    var up = key === 'ArrowRight' || key === 'ArrowUp';
                    var next = Math.max(0, Math.min(1, slider.valueAsNumber + (up ? 0.05 : -0.05)));
                    slider.valueAsNumber = next;
                    slider.dispatchEvent(new Event('input', { bubbles: true, composed: true }));
                    slider.dispatchEvent(new Event('change', { bubbles: true }));
                } else if (key === 'Enter') {
                    // OK inside volume mode mutes and unmutes; Back leaves the mode.
                    e.preventDefault();
                    e.stopImmediatePropagation();
                    var speaker = volumeMode.group.querySelector('button');
                    if (speaker) speaker.click();
                } else if (key === 'Escape') {
                    e.preventDefault();
                    e.stopImmediatePropagation();
                    exitVolumeMode();
                }
                return;
            }
            if (key !== 'Enter') return;
            var active = document.activeElement;
            var group = active && active.tagName === 'BUTTON' && active.closest('.player-controls__volume');
            if (!group || !group.querySelector('.player-controls__slider--volume')) return;
            e.preventDefault(); // not a mute toggle: the speaker is the way into the volume
            e.stopImmediatePropagation();
            volumeMode = { group: group };
            group.classList.add('tv-volume-active');
        }, true);
        document.addEventListener('focusin', function (e) {
            if (volumeMode && !volumeMode.group.contains(e.target)) exitVolumeMode();
        }, true);
    }

    // ------------------------------------------------------------- init
    function init() {
        document.documentElement.classList.add('tv-shell');
        if (killSwitchOff('guide-trim')) document.documentElement.classList.add('guide-trim-off');
        if (killSwitchOff('guide-row-name')) document.documentElement.classList.add('guide-rowname-off');
        if (killSwitchOff('guide-channel-width')) document.documentElement.classList.add('guide-chanwidth-off');
        if (killSwitchOff('guide-name-wrap')) document.documentElement.classList.add('guide-namewrap-off');
        if (killSwitchOff('rail-labels')) document.documentElement.classList.add('rail-labels-off');
        if (killSwitchOff('tv-categories-shown')) document.documentElement.classList.add('categories-shown-off');
        if (isAndroid) document.documentElement.classList.add('android-tv-shell');
        document.body.classList.add('tv-shell');
        installStyle();
        installNetworkTracking();
        installClipboardHook();
        installHistoryTracking();
        installFocusMirror();
        // The top bar is redrawn by Angular now and then: put the button back when it goes missing.
        setInterval(function () { ensureRefreshButton(); ensurePageBack(); }, 1000);
        setInterval(syncDetailMode, 1000);
        // In the same frame as the change, so the category list never flashes in or out.
        new MutationObserver(syncDetailMode).observe(document.documentElement, { childList: true, subtree: true });
        installVolumeMode(); // before onKeyDown, so it sees OK and the arrows first
        document.addEventListener('keydown', onKeyDown, true);
        // Keyups arrive in queue order: a keydown after one is a new press, however late it runs.
        document.addEventListener('keyup', function (e) {
            if (DIR[e.key]) heldArrow = null;
        }, true);
        window.addEventListener('blur', function () {
            heldArrow = null;
        });
        // Initial focus once Angular has rendered something.
        var attempts = 0;
        var timer = setInterval(function () {
            attempts += 1;
            var active = document.activeElement;
            if ((active && active !== document.body) || focusFirst() || attempts > 60) clearInterval(timer);
        }, 250);
        if (fakePointer) (function drawPointer() {
            var NS = 'http://www.w3.org/2000/svg';
            var svg = document.createElementNS(NS, 'svg');
            svg.id = 'tv-fake-pointer';
            svg.setAttribute('width', '22'); svg.setAttribute('height', '30'); svg.setAttribute('viewBox', '0 0 22 30');
            svg.style.cssText = 'position:fixed;left:0;top:0;z-index:2147483647;pointer-events:none;display:none;filter:drop-shadow(0 1px 1px rgba(0,0,0,.6))';
            var path = document.createElementNS(NS, 'path');
            path.setAttribute('d', 'M1.5 1.5 L1.5 22.5 L7 17.5 L10.8 26.5 L14.2 25 L10.5 16.4 L18 16.4 Z');
            path.setAttribute('fill', '#fff'); path.setAttribute('stroke', '#000'); path.setAttribute('stroke-width', '1.6'); path.setAttribute('stroke-linejoin', 'round');
            svg.appendChild(path);
            function mount() { if (!svg.isConnected) (document.body || document.documentElement).appendChild(svg); }
            var seen = window.__tvPointer = { moves: 0, x: 0, y: 0, downs: 0, drawn: false };
            var move = function (e) {
                seen.moves += 1; seen.x = e.clientX; seen.y = e.clientY; if (e.type === 'mousedown') seen.downs += 1;
                mount();
                svg.style.display = 'block'; seen.drawn = svg.isConnected;
                svg.style.transform = 'translate(' + e.clientX + 'px,' + e.clientY + 'px)';
            };
            // A TV's browser: the remote's arrow keys / OK drive the app like on a Fire TV (focus ring); the drawn
            // pointer steps aside until the pointer is really moved again. Kill switch: localStorage['tv-browser-remote'] = 'off'.
            var remoteMode = false, lastX = -1, lastY = -1;
            var remoteOn = tvBrowser && !killSwitchOff('tv-browser-remote');
            function enterRemote() {
                if (remoteMode) return;
                remoteMode = true; svg.style.display = 'none'; seen.remote = true;
                document.documentElement.classList.add('tv-remote-mode');
            }
            function leaveRemote() {
                if (!remoteMode) return;
                remoteMode = false; seen.remote = false;
                document.documentElement.classList.remove('tv-remote-mode');
            }
            if (remoteOn) {
                document.addEventListener('keydown', function (e) { if (DIR[e.key] || e.key === 'Enter') enterRemote(); }, true);
            }
            var rawMove = move;
            move = function (e) {
                if (remoteOn && remoteMode) {
                    // Hand shake and the pointer being redrawn are not a wish to point: wait for a real movement.
                    if (e.type !== 'mousedown' && Math.abs(e.clientX - lastX) + Math.abs(e.clientY - lastY) < 24) return;
                    leaveRemote();
                }
                lastX = e.clientX; lastY = e.clientY;
                rawMove(e);
            };
            document.addEventListener('mousemove', move, true);
            document.addEventListener('mousedown', move, true);
            document.addEventListener('mouseleave', function () { svg.style.display = 'none'; }, true);
            window.addEventListener('blur', function () { svg.style.display = 'none'; });
        })();
        // Windows app: tell the app's backend the window is open (it closes with the window).
        if (window.__STREAMBROS_DESKTOP) {
            (function loadDesktopPlayer() {
                var el = document.createElement('script');
                el.src = new URL('tvshell-desktop/desktop-player.js', document.baseURI).toString();
                document.head.appendChild(el);
            })();
            (function desktopWindow() {
                var base = ((window.__IPTVNATOR_CONFIG__ || {}).BACKEND_URL || '/api').replace(/\/+$/, '');
                function beat() { try { fetch(base + '/desktop-beat', { cache: 'no-store' }).catch(function () { /* ignore */ }); } catch (e) { /* ignore */ } }
                beat();
                setInterval(beat, 5000);
                document.title = 'StreamBros';
            })();
        }
        /**
         * "Loading content" screen: the first time the account opens in a run of the app, the provider's
         * guide file is read in the background (the backend starts it when the live list is asked for).
         * This covers the page with the logo and a spinning ring until that is done, so the guide is full
         * when it opens. It also waits for the playlist sync pop-up to finish. It never waits long without a reason: a ready or failed guide with no sync, Back, or 45 seconds (5 minutes while a sync runs) ends it.
         * Kill switch: localStorage['loading-screen'] = 'off'.
         */
        (function loadingScreen() {
            if (killSwitchOff('loading-screen')) return;
            var done = false, el = null, hint = null, session = 0, idleSince = 0, startedAt = 0, polling = false, syncGoneSince = 0;
            function statusUrl() {
                var base = ((window.__IPTVNATOR_CONFIG__ || {}).BACKEND_URL || '/api').replace(/\/+$/, '');
                return base + '/guide-status';
            }
            function inPortal() { return /\/workspace\/xtreams\//.test(location.pathname); }
            function show() {
                if (el) return;
                if (!document.getElementById('tv-loading-style')) {
                    var style = document.createElement('style');
                    style.id = 'tv-loading-style';
                    style.textContent = '@keyframes tv-loading-spin{to{transform:rotate(360deg)}}' +
                        // A status spinner is feedback, not decoration: with "reduce motion" it turns slowly instead of freezing.
                        '@media (prefers-reduced-motion:reduce){#tv-loading .ring{animation-duration:3s!important}}';
                    document.head.appendChild(style);
                }
                el = document.createElement('div');
                el.id = 'tv-loading';
                el.setAttribute('role', 'status');
                el.setAttribute('aria-label', 'Loading content');
                el.style.cssText = 'position:fixed;inset:0;z-index:2147483000;background:#0e1620;color:#e9eef5;' +
                    'display:flex;flex-direction:column;align-items:center;justify-content:center;gap:28px;' +
                    'font:600 22px/1.2 sans-serif;letter-spacing:.04em';
                var wheel = document.createElement('div');
                wheel.style.cssText = 'position:relative;width:200px;height:200px;display:flex;align-items:center;justify-content:center';
                var ring = document.createElement('div');
                ring.className = 'ring';
                ring.style.cssText = 'position:absolute;top:0;left:0;right:0;bottom:0;border-radius:50%;box-sizing:border-box;' +
                    'border:7px solid rgba(255,255,255,.12);border-top-color:#4c8dff;animation:tv-loading-spin 1s linear infinite;will-change:transform';
                var logo = document.createElement('img');
                try { logo.src = new URL('assets/icons/logo.png', document.baseURI).href; } catch (e) { /* no logo */ }
                logo.alt = '';
                logo.style.cssText = 'max-width:120px;max-height:120px;object-fit:contain';
                wheel.appendChild(ring);
                wheel.appendChild(logo);
                var label = document.createElement('div');
                label.textContent = 'Loading content';
                hint = document.createElement('div');
                hint.style.cssText = 'font:400 16px/1.3 sans-serif;letter-spacing:0;color:#9fb0c3;min-height:20px';
                el.appendChild(wheel);
                el.appendChild(label);
                el.appendChild(hint);
                document.body.appendChild(el);
            }
            function hide() {
                done = true;
                if (el) { el.remove(); el = null; hint = null; }
            }
            // While it is up, the remote does nothing behind it, except Back, which ends the wait.
            document.addEventListener('keydown', function (e) {
                if (!el) return;
                e.stopImmediatePropagation();
                e.preventDefault();
                if (e.key === 'Escape' || e.key === 'Backspace' || e.keyCode === 4 || e.keyCode === 27) hide();
            }, true);
            function check() {
                if (polling) return;
                polling = true;
                var mine = session;
                fetch(statusUrl(), { cache: 'no-store' }).then(function (r) { return r.ok ? r.json() : null; }).then(function (info) {
                    polling = false;
                    if (done || mine !== session) return;
                    var state = info && info.state;
                    if (!state) return hide(); // no guide status here (not the TV app): nothing to wait for
                    var now = Date.now();
                    // The playlist sync ("Syncing playlist" pop-up) is part of the wait: the screen stays
                    // until it has been gone for a moment.
                    var sync = !!document.querySelector('app-workspace-shell-import-overlay');
                    if (sync) syncGoneSince = 0; else if (!syncGoneSince) syncGoneSince = now;
                    var syncSettled = !sync && now - syncGoneSince >= 1200;
                    var guideDone = state === 'ready' || state === 'error';
                    if (state === 'idle') {
                        // The page has not asked for the live list yet: give it a few seconds to.
                        if (!idleSince) idleSince = now;
                        if (now - idleSince > 25000) guideDone = true;
                    } else {
                        idleSince = 0;
                    }
                    // Waits for the guide (slow sticks need minutes for a big one), up to three minutes; with
                    // the switch off it keeps the old 45 seconds. Kill switch: localStorage['loading-wait-guide'] = 'off'.
                    var cap = sync ? 300000 : (killSwitchOff('loading-wait-guide') ? 45000 : 180000);
                    if (now - startedAt > cap) return hide();
                    if (hint) hint.textContent = now - startedAt > 30000 ? 'Still loading the guide, this can take a minute on some devices. Back skips the wait.' : '';
                    if (guideDone && syncSettled) return hide();
                    show();
                }, function () { polling = false; if (!done) hide(); });
            }
            setInterval(function () {
                if (done) return;
                if (!inPortal()) { if (el) { el.remove(); el = null; } startedAt = 0; idleSince = 0; syncGoneSince = 0; return; }
                if (!startedAt) { startedAt = Date.now(); session++; }
                check();
            }, 600);
        })();
        log('ready (' + (isAndroid ? 'android' : 'browser emulation: F9=Back F10=Menu F8=Play/Pause F7=External') + ')');
        // Report ready only once Angular has rendered (main.ts removes
        // #initial-splash after the first paint). A bundle this engine cannot
        // parse never gets there, so the shell's watchdog shows the diagnostics
        // instead of this call hiding the splash. No cap: the shell is the cap.
        var readyTimer = setInterval(function () {
            var root = document.querySelector('app-root');
            var rendered = !document.getElementById('initial-splash') && (!root || root.childElementCount > 0);
            if (!rendered) return;
            clearInterval(readyTimer);
            native('onReady', location.href);
            // The shell kept the screen on through the splash and stops at onReady: a player
            // that started before (a restored route) says so right after.
            keepScreenOn = anyMediaPlaying();
            if (keepScreenOn) native('setKeepScreenOn', true);
        }, 250);
    }

    /**
     * "Something went wrong" tells a viewer nothing. The app logs the real reason with
     * console.error: the last few are kept and shown small under that screen, so a failure on a
     * device can be reported without a debugger. Kill switch: localStorage['error-detail'] = 'off'.
     */
    (function errorDetail() {
        try { if (localStorage.getItem('error-detail') === 'off') return; } catch (e) { /* default on */ }
        var recent = [];
        var original = console.error;
        function describe(arg) {
            if (arg && arg.message) return (arg.name || 'Error') + ': ' + arg.message + (arg.code ? ' [' + arg.code + ']' : '');
            if (typeof arg === 'object') { try { return JSON.stringify(arg).slice(0, 200); } catch (e) { return String(arg); } }
            return String(arg);
        }
        console.error = function () {
            try {
                recent.push([].map.call(arguments, describe).join(' ').slice(0, 300));
                if (recent.length > 4) recent.shift();
            } catch (e) { /* ignore */ }
            return original.apply(console, arguments);
        };
        window.addEventListener('unhandledrejection', function (e) { recent.push('Unhandled: ' + describe(e.reason).slice(0, 280)); if (recent.length > 4) recent.shift(); });
        setInterval(function () {
            var view = document.querySelector('app-playlist-error-view');
            var shown = document.getElementById('tvshell-error-detail');
            if (!view || !recent.length) { if (shown) shown.remove(); return; }
            var text = recent.join('\n');
            if (shown && shown.textContent === text) return;
            if (!shown) {
                shown = document.createElement('pre');
                shown.id = 'tvshell-error-detail';
                shown.style.cssText = 'position:fixed;left:16px;bottom:12px;z-index:5;pointer-events:none;max-width:560px;white-space:pre-wrap;word-break:break-word;font:12px/1.4 monospace;opacity:.75;text-align:left;user-select:text';
                view.appendChild(shown);
            }
            shown.textContent = text;
        }, 1000);
    })();

    // Native Live TV (Fire TV app; Settings > "Native Live TV (beta)", on unless switched off): picking Live TV in the menu
    // asks the app to open its own screen. The app answers by opening it, or (switch off, no login known yet, "Full guide")
    // by calling liveWeb() below, which makes the click the page would have handled. Kill switch: localStorage['native-live-tv'] = 'off'.
    (function () {
        if (!isAndroid || killSwitchOff('native-live-tv')) return;
        var LIVE = /\/xtreams\/[^/]+\/live\/?$/;
        var bypass = false, lastLink = null;
        function liveHref(a) { return LIVE.test((a.getAttribute('href') || '').split('?')[0]); }
        document.addEventListener('click', function (e) {
            if (bypass) return;
            var a = e.target && e.target.closest ? e.target.closest('.app-rail a') : null;
            if (!a || !liveHref(a)) return;
            lastLink = a;
            e.preventDefault();
            e.stopPropagation();
            try { post(JSON.stringify(['openNativeLive'])); } catch (err) { bypass = true; try { a.click(); } finally { bypass = false; } }
        }, true);
        api.liveWeb = function () {
            var a = lastLink && document.contains(lastLink) ? lastLink : null;
            if (!a) {
                var links = document.querySelectorAll('.app-rail a');
                for (var i = 0; i < links.length; i++) if (liveHref(links[i])) { a = links[i]; break; }
            }
            if (!a) return;
            bypass = true;
            try { a.click(); } finally { bypass = false; }
        };
    })();

    // "App settings" entry in the left menu (Fire TV app): the app's own settings screen (Native Live TV switch, page width,
    // external player...) used to open only by holding Menu/Back, which many remotes and the emulator cannot do.
    // The entry is a copy of the page's own Settings link, so it looks and focuses like its neighbours.
    // Kill switch: localStorage['app-settings-link'] = 'off'.
    (function () {
        if (!isAndroid || killSwitchOff('app-settings-link')) return;
        var scheduled = false;
        function ensure() {
            scheduled = false;
            var footer = document.querySelector('.app-rail .rail-footer');
            if (!footer || footer.querySelector('[data-streambros-settings]')) return;
            var links = footer.querySelectorAll('a.rail-shortcut');
            var model = null;
            for (var i = 0; i < links.length; i++) {
                if (/\/workspace\/settings\/?$/.test((links[i].getAttribute('href') || '').split('?')[0])) model = links[i];
            }
            if (!model) return;
            var a = model.cloneNode(true);
            a.setAttribute('data-streambros-settings', '1');
            a.setAttribute('href', '#');
            a.removeAttribute('routerLink');
            a.removeAttribute('data-test-id');
            a.setAttribute('aria-label', 'App settings');
            a.classList.remove('is-active');
            var icon = a.querySelector('mat-icon, .mat-icon');
            if (icon) icon.textContent = 'tune';
            var label = a.querySelector('.rail-label');
            if (label) label.textContent = 'App settings';
            a.addEventListener('click', function (e) {
                e.preventDefault();
                e.stopPropagation();
                try { post(JSON.stringify(['openSettings'])); } catch (err) { /* no bridge */ }
            }, true);
            footer.insertBefore(a, model);
        }
        function schedule() {
            if (scheduled) return;
            scheduled = true;
            setTimeout(ensure, 250);
        }
        function start() {
            new MutationObserver(schedule).observe(document.body, { childList: true, subtree: true });
            schedule();
        }
        if (document.body) start();
        else document.addEventListener('DOMContentLoaded', start);
    })();

    // Updates for the Windows app: a quiet check a few seconds after start (and every 6 hours while it stays open) offers a
    // newer build; an "Updates" entry in the left menu checks on demand. "Update now" downloads the installer (the app checks
    // it against the published checksum) and runs it: the app closes, is replaced and opens again by itself.
    // Kill switch for the automatic check: localStorage['win-update'] = 'off' (the menu entry stays).
    (function () {
        if (!desktop) return;
        var SNOOZE_MS = 6 * 3600 * 1000;
        var box = null;

        function call(query) {
            return fetch('/api/desktop-update?' + query, { cache: 'no-store' }).then(function (r) { return r.json(); });
        }
        function close() { if (box && box.parentNode) box.parentNode.removeChild(box); box = null; }
        function show(title, text, buttons) {
            close();
            box = document.createElement('div');
            box.setAttribute('data-streambros-update', '1');
            box.style.cssText = 'position:fixed;inset:0;z-index:2147483000;display:flex;align-items:center;justify-content:center;background:rgba(0,0,0,.55);font-family:Roboto,Arial,sans-serif';
            var card = document.createElement('div');
            card.style.cssText = 'background:#1b222b;color:#fff;border:1px solid rgba(255,255,255,.25);border-radius:12px;padding:24px 28px;min-width:340px;max-width:520px;box-shadow:0 8px 40px rgba(0,0,0,.6)';
            var h = document.createElement('div'); h.textContent = title; h.style.cssText = 'font-size:22px;margin-bottom:10px';
            var p = document.createElement('div'); p.textContent = text; p.style.cssText = 'font-size:16px;line-height:1.4;color:#c9d1dc;margin-bottom:18px;white-space:pre-line';
            var row = document.createElement('div'); row.style.cssText = 'display:flex;gap:12px;justify-content:flex-end';
            buttons.forEach(function (b) {
                var el = document.createElement('button');
                el.textContent = b.label;
                el.style.cssText = 'font-size:16px;padding:10px 20px;border-radius:8px;border:1px solid rgba(255,255,255,.35);color:#fff;cursor:pointer;background:' + (b.primary ? '#2f6fed' : '#2a323d');
                el.addEventListener('click', b.run);
                row.appendChild(el);
            });
            card.appendChild(h); card.appendChild(p); card.appendChild(row); box.appendChild(card);
            document.body.appendChild(box);
            var first = row.querySelector('button');
            if (first) try { first.focus(); } catch (e) { /* ignore */ }
        }

        function snoozed(code) {
            try { return localStorage.getItem('streambros-win-update-snooze') === code + ':' + Math.floor(Date.now() / SNOOZE_MS); } catch (e) { return false; }
        }
        function snooze(code) {
            try { localStorage.setItem('streambros-win-update-snooze', code + ':' + Math.floor(Date.now() / SNOOZE_MS)); } catch (e) { /* ignore */ }
        }

        function install() {
            show('Updating StreamBros', 'Downloading\u2026', []);
            call('install=1').then(function (r) {
                if (!r.ok) { show('Update', r.message || 'The update could not be started.', [{ label: 'Close', run: close }]); return; }
                poll();
            }).catch(function () { show('Update', 'The update could not be started.', [{ label: 'Close', run: close }]); });
        }
        function poll() {
            call('status=1').then(function (st) {
                if (st.state === 'downloading') {
                    show('Updating StreamBros', 'Downloading\u2026 ' + st.percent + '%', []);
                    setTimeout(poll, 700);
                } else if (st.state === 'starting') {
                    show('Updating StreamBros', 'Installing. StreamBros will close and open again by itself.', []);
                } else if (st.state === 'error') {
                    show('The update did not work', st.message || 'Please try again later.', [{ label: 'Close', run: close }]);
                } else {
                    setTimeout(poll, 700);
                }
            }).catch(function () {
                // The app closed to be replaced.
                show('Updating StreamBros', 'Installing. StreamBros will close and open again by itself.', []);
            });
        }

        function offer(r) {
            show('Update available', 'A newer StreamBros is ready (built ' + r.date + ').\nThe app will close and open again by itself.', [
                { label: 'Update now', primary: true, run: install },
                { label: 'Later', run: function () { snooze(r.latest); close(); } }
            ]);
        }

        function check(manual) {
            if (manual) show('Updates', 'Checking\u2026', []);
            call('check=1').then(function (r) {
                if (!r.ok) { if (manual) show('Updates', r.message || 'Could not check for updates.', [{ label: 'Close', run: close }]); return; }
                if (r.newer) {
                    if (manual || !snoozed(r.latest)) offer(r);
                    return;
                }
                if (manual) {
                    show('Updates', r.known ? 'StreamBros is up to date.\nThis copy was built ' + r.currentDate + '.'
                        : 'This copy does not know its build date, so it cannot compare. Install the latest setup once and updates will work from then on.',
                        [{ label: 'Close', run: close }]);
                }
            }).catch(function () { if (manual) show('Updates', 'Could not check for updates.', [{ label: 'Close', run: close }]); });
        }

        // "Updates" entry: a copy of the page's own Settings link, so it looks and focuses like its neighbours.
        var scheduled = false;
        function ensure() {
            scheduled = false;
            var footer = document.querySelector('.app-rail .rail-footer');
            if (!footer || footer.querySelector('[data-streambros-update-link]')) return;
            var links = footer.querySelectorAll('a.rail-shortcut');
            var model = null;
            for (var i = 0; i < links.length; i++) {
                if (/\/workspace\/settings\/?$/.test((links[i].getAttribute('href') || '').split('?')[0])) model = links[i];
            }
            if (!model) return;
            var a = model.cloneNode(true);
            a.setAttribute('data-streambros-update-link', '1');
            a.setAttribute('href', '#');
            a.removeAttribute('routerLink');
            a.removeAttribute('data-test-id');
            a.setAttribute('aria-label', 'Updates');
            a.classList.remove('is-active');
            var icon = a.querySelector('mat-icon, .mat-icon');
            if (icon) icon.textContent = 'system_update';
            var label = a.querySelector('.rail-label');
            if (label) label.textContent = 'Updates';
            a.addEventListener('click', function (e) {
                e.preventDefault();
                e.stopPropagation();
                check(true);
            }, true);
            footer.insertBefore(a, model);
        }
        function schedule() {
            if (scheduled) return;
            scheduled = true;
            setTimeout(ensure, 250);
        }
        function start() {
            new MutationObserver(schedule).observe(document.body, { childList: true, subtree: true });
            schedule();
            if (!killSwitchOff('win-update')) {
                setTimeout(function () { check(false); }, 8000);
                setInterval(function () { if (!box) check(false); }, SNOOZE_MS);
            }
        }
        if (document.body) start();
        else document.addEventListener('DOMContentLoaded', start);
    })();

    window.__tvShell = api;
    if (document.body) init();
    else document.addEventListener('DOMContentLoaded', init);
})();
