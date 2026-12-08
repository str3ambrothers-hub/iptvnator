---
type: fix
area: tv-shell
---

Fire TV app, native Live TV: when the saved guide runs out before the 12 hours the grid shows (for example it stops at noon), the app now downloads a newer guide file instead of waiting out the full 8 hours. It checks at most every 30 minutes, and every 3 hours if the new file brought nothing further.
