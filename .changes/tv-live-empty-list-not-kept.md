---
type: fix
area: tv-shell
---

Fire TV app, native Live TV: if the server briefly answers with no channels, the screen no longer keeps showing an empty "No channels here" for half an hour. It asks again, and if the server really returns nothing it says so and OK tries again.
