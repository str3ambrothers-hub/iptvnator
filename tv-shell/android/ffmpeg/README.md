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
- **Casting a DTS film** (`src/main/jni/cast_convert.c` + `cast_convert_jni.c`, Java `org.tvshell.iptvnator.ffmpeg.CastConvert`):
  reads the film from an InputStream, copies the video, decodes the sound and encodes it as AAC stereo 48 kHz
  192 kb/s (FFmpeg's own LGPL AAC encoder), writes an MPEG transport stream to an OutputStream as it goes.
  Matroska video decode times are rebuilt (Matroska stores none; TS needs them). `CastRelay.serveConverted`
  pipes it to the TV; `CastService.soundToConvert` decides (DTS/TrueHD films only, Settings switch).
  For this, FFmpeg is built with libavformat (matroska/mov/avi/mpegts demuxers, mpegts muxer), the AAC encoder,
  parsers and the h264/hevc Annex B filters; still LGPL (`--disable-network`, no external libraries).
- Host test used while writing it (not in CI): build FFmpeg 6.0 for Linux with the same options, compile
  `cast_convert*.c` into a JNI library and convert sample MKV/MP4 files (H.264 with B-frames, HEVC, DTS 2.0
  and 5.1): output decodes with no errors, decode times always increase and never pass picture times, the
  sound is present, and a receiver hanging up stops the conversion at once.
- CI builds FFmpeg once and caches it (`build-tv-shell-apk.yml`, key = hash of `build-ffmpeg.sh`).
  Without the built libraries the module still compiles and the player behaves as before.

Local build: `ffmpeg/build-ffmpeg.sh <path to NDK 26.1.10909125>`, then `./gradlew :app:assemblePhoneRelease`.
