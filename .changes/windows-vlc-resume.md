---
type: feature
area: tv-shell
---

Windows app: movies and episodes opened in VLC now remember where you stopped. While VLC plays, the app asks it (on this PC only) how far in it is and saves that, so the movie or series page shows its "Continue" button and VLC opens at that spot. The rest of the season still plays behind the episode, from the start. Needs the app window to stay open while VLC plays. Switch off with `localStorage['native-resume']='off'` (VLC then opens as before).
