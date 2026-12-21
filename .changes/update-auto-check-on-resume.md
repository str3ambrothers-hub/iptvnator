---
type: fix
area: tv
---

The app now looks for a newer version every time it is brought to the front (at most every 15 minutes), not only when it starts from scratch. A Fire TV keeps the app in memory, so before this the automatic check rarely ran. "Later" holds that build back for 6 hours; a failed look (no internet) is retried next time.
