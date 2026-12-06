---
type: fix
area: tv-shell
---

Fire TV and Windows: after the app sat idle or the device woke from standby, a connection check that never got an answer could leave the account's status dot grey and the content unselectable until you opened Sources. The check now gives up after 15 seconds, and the app starts a fresh check when it comes back to the front.
