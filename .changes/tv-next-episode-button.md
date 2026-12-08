---
type: feature
area: tv-shell
---

Fire TV app: when a series episode is in its last minute and a half, a "Next episode" button appears in the corner of the built-in player. It stays a few seconds, then fades away like the playback controls. Press any button on the remote and it comes back and stays until the next episode starts or the player is closed (a direction key or OK only brings it back and highlights it; OK again starts the episode). The next episode also starts by itself when one ends, and the episodes you skip over or finish count as watched. Switch off with `localStorage['native-next-episode']='off'` (then each episode plays alone, as before).
