---
type: fix
area: tv-shell
---

TV app: the "Loading content" screen now waits up to three minutes for the guide file (it gave up after 45 seconds, too soon for a slow stick) and says it is still loading after 30 seconds; Back skips the wait (switch: `loading-wait-guide`).
