---
type: fix
area: tv-shell
---

Windows app, "Let other devices on my network open StreamBros": on a TV's own browser, movies and episodes now play in the web player. Before, the app tried to open a built-in player that only exists on the Fire TV and Windows app, covered the screen with "Opening player" and played nothing. Also, pressing an arrow key or OK on the TV remote now switches to Fire TV-style navigation (a focus ring that jumps between items) and hides the drawn pointer arrow; moving the pointer again brings the arrow back. Switch off the navigation change with `tv-browser-remote`.
