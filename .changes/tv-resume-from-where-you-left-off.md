---
type: feature
area: tv-shell
---

Fire TV app: movies and episodes now remember where you stopped, even though they play in the app's own player. Close the player or press Back halfway through and the movie or series page shows its "Continue" button next to Play (the one the web app already had); it opens the episode at that spot. A movie or episode watched to near the end counts as finished. Switch off with `localStorage['native-resume']='off'` (then it behaves as before: always from the start).
