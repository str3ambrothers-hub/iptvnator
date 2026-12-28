# FFmpeg audio decoders

Lets the Fire TV app's built-in player play sound the device cannot: mainly **Dolby** (AC3, E-AC3) on Sticks,
TVs and soundbars that do not take it, and **DTS**.

- Java + JNI: Media3 1.6.1's `decoder_ffmpeg` extension, unchanged (Apache-2.0, `LICENSE-media3`), without the
  experimental video renderer.
- FFmpeg: release 6.0, built by `build-ffmpeg.sh` for `arm64-v8a` and `armeabi-v7a` with only the `dca`, `truehd`,
  `mlp`, `ac3` and `eac3` decoders, **without `--enable-gpl` or `--enable-nonfree`**: FFmpeg's LGPL-2.1 build. The
  script refuses a GPL build. It ends up statically inside `libffmpegJNI.so`, a separate library in the APK. The
  licence texts in Settings name it.
- When it is used (`app/src/tv/.../flavor/Extras.java`, `ui/MovieSound.java`): the Stick's own decoder or a TV or
  soundbar that says it takes Dolby comes first, so surround sound stays. FFmpeg is used when nothing else can play
  the track, after the device failed on one (until the app is closed), or always with Settings > Playback > Movie
  sound > Stereo. What FFmpeg decodes is mixed down to stereo, which every TV and soundbar plays.
- CI builds FFmpeg once and caches it (`build-tv-shell-apk.yml`, key = hash of `build-ffmpeg.sh`). Without the built
  libraries the module still compiles and the player behaves as before.

Local build: `ffmpeg/build-ffmpeg.sh <path to NDK 26.1.10909125>`, then `./gradlew :app:assembleTvRelease`.
