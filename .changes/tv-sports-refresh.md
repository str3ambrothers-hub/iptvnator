---
type: fix
area: tv-shell
---

Fire TV and Windows: channels in categories that have no guide (sports, where the channel name is the current game) now keep their names current. When such a category is open and its list is more than 10 minutes old, and every 10 minutes while it stays open, the app re-reads just that category and updates the names if they changed. The playing channel is not interrupted. Turn off with the `live-refresh` switch.
