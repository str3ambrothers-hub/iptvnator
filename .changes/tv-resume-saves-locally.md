---
type: fix
area: tv-shell
---

Fire TV app: "Continue" on a movie or series page now works. Where you stopped in the app's own player was only being passed to the account-sync feature, which is off unless a server is linked, so it was thrown away. It is now saved in the app's own store (the one the page's player uses) and the page shows the Continue button as soon as you come back.
