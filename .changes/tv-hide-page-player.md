---
type: fix
area: tv-shell
---

Fire TV app: the page's own video player no longer shows at all for movies and episodes (it used to flash behind the built-in player when one opened or closed). It still starts out of sight so the hand-over works; if the built-in player does not take a stream and the page's player keeps playing, it is shown again after a few seconds so nothing plays out of sight. Switch off with `localStorage['hide-page-player']='off'`.
