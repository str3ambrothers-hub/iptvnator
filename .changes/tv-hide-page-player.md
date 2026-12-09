---
type: fix
area: tv-shell
---

Fire TV app: the page's own video player no longer shows at all for movies and episodes (it used to flash behind the built-in player when one opened or closed). It still starts out of sight so the hand-over works; if the built-in player does not take a stream and the page's player keeps playing, it is shown again after a few seconds so nothing plays out of sight. Switch off with `localStorage['hide-page-player']='off'`.

Better than hiding it: on the Fire TV app a movie or episode now goes straight to the built-in player and the page never builds its own player for it (nothing is loaded twice, nothing can flash). Live TV and anything the built-in player does not take still use the page's player. Switch off with `localStorage['native-direct']='off'`.
