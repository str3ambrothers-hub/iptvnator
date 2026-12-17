---
type: added
---
Phone app: casting a movie or episode whose sound is DTS (or TrueHD) now has sound on the TV. The phone turns the sound into AAC with a small built-in FFmpeg program (stereo AAC, buffered ahead of the TV) and sends the stream to the TV itself; the video is not touched. It runs in the existing casting notification, so the phone can be locked or in a pocket. Streams without DTS still go straight to the TV as before. The TV cannot skip around inside a converted stream. Settings has a switch: "Casting: turn DTS sound into AAC on the phone so the TV can play it" (phone app only, on by default).
