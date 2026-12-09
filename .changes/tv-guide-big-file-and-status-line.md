---
type: fix
area: tv-shell
---

Fire TV app, native Live TV: a provider with a very large guide file (tens of thousands of channels) filled the app's guide memory and was cut off, so many channels showed nothing past the first hour or two. Descriptions are now kept only for what is on now and in the next few hours (later programmes keep their title), which lets a bigger file fit, and a guide that was cut off is no longer downloaded again and again. The Live TV screen also shows a small status line (guide state, size, whether it was cut off, what the selected channel has and from where, how the provider lookups went), to help find out why a channel is empty.
