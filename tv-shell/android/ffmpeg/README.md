# FFmpeg audio decoders (phone app only)

Lets the phone app's built-in player play sound tracks the phone has no decoder for, mainly **DTS**
(most Android phones, and most newer Samsung/LG TVs, cannot play it). The Fire TV app does not use it.

- Java + JNI: Media3 1.6.1's `decoder_ffmpeg` extension, unchanged (Apache-2.0, `LICENSE-media3`).
  The experimental video renderer was left out.
- FFmpeg: release 6.0, built by `build-ffmpeg.sh` for `arm64-v8a` and `armeabi-v7a` with only the
  `dca`, `truehd`, `mlp`, `ac3` and `eac3` decoders, **without `--enable-gpl` or `--enable-nonfree`**:
  FFmpeg's LGPL-2.1 build. The script refuses a GPL build. It ends up statically inside
  `libffmpegJNI.so`, a separate library in the APK. The phone app's licence text names it.
- Used only when needed: `Extras.extensionRendererMode()` is `EXTENSION_RENDERER_MODE_ON` in the phone
  flavour, so Media3 picks the FFmpeg renderer only for a track no device decoder supports.
- CI builds FFmpeg once and caches it (`build-tv-shell-apk.yml`, key = hash of `build-ffmpeg.sh`).
  Without the built libraries the module still compiles and the player behaves as before.

Local build: `ffmpeg/build-ffmpeg.sh <path to NDK 26.1.10909125>`, then `./gradlew :app:assemblePhoneRelease`.
