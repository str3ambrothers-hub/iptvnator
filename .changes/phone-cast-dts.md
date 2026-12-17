---
type: added
---
Phone app: casting a movie or episode whose sound is DTS (or TrueHD) now has sound on the TV. Before casting, the phone prepares the stream for about 10 seconds: it turns the sound into Dolby Digital (stereo) with FFmpeg libraries built into the app, and sends the film to the TV itself as an MKV stream; the video is not touched. It runs in the existing casting notification, so the phone can be locked or in a pocket. Streams without DTS still go straight to the TV as before. The TV cannot skip around inside a converted stream. Settings has a switch: "Casting: turn DTS sound into Dolby Digital on the phone so the TV can play it" (phone app only, on by default).
