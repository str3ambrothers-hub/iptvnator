#!/usr/bin/env bash
# Builds a tiny LGPL-only FFmpeg command-line program for 64-bit Android phones (the phone app's DTS
# converter) and writes it to app/src/phone/jniLibs/arm64-v8a/libffmpeg.so (Android only runs programs
# shipped under a lib*.so name from the app's native-library folder).
#
# It contains only: reading TS/MKV/MP4/AVI/FLV/PS from a pipe, the audio decoders DTS/AC3/E-AC3/AAC/MP3,
# the native AC3 (Dolby Digital) and AAC encoders, copying video unchanged and writing MPEG-TS to a pipe. No GPL or "nonfree"
# parts, plain http only (no TLS), no x264/fdk-aac: the build fails if the result says otherwise.
set -euo pipefail

FFMPEG_TAG="${FFMPEG_TAG:-release/6.0}"   # the same release as the in-player decoders (ffmpeg/build-ffmpeg.sh)
API="${ANDROID_API:-25}"
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="${1:-$HERE/../app/src/phone/jniLibs/arm64-v8a/libffmpeg.so}"
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-${ANDROID_NDK_ROOT:-}}}"
[ -n "$NDK" ] && [ -d "$NDK" ] || { echo "Android NDK not found (set ANDROID_NDK_HOME)"; exit 1; }
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
WORK="${WORK:-$(mktemp -d)}"

if [ ! -d "$WORK/ffmpeg" ]; then
  git clone --depth 1 --branch "$FFMPEG_TAG" https://github.com/FFmpeg/FFmpeg.git "$WORK/ffmpeg"
fi
cd "$WORK/ffmpeg"

./configure \
  --enable-cross-compile --target-os=android --arch=aarch64 --cpu=armv8-a \
  --cc="$TC/bin/aarch64-linux-android${API}-clang" \
  --cxx="$TC/bin/aarch64-linux-android${API}-clang++" \
  --ar="$TC/bin/llvm-ar" --nm="$TC/bin/llvm-nm" --ranlib="$TC/bin/llvm-ranlib" --strip="$TC/bin/llvm-strip" \
  --disable-everything --disable-autodetect --disable-doc --disable-debug --enable-network \
  --disable-ffplay --disable-ffprobe --disable-avdevice --disable-swscale \
  --enable-small --enable-pic --enable-ffmpeg \
  --extra-cflags="-Os -fPIE" --extra-ldflags="-pie -Wl,-z,max-page-size=16384" \
  --enable-protocol=pipe,file,http,tcp \
  --enable-demuxer=mpegts,matroska,mov,avi,flv,mpegps \
  --enable-parser=h264,hevc,aac,aac_latm,ac3,dca,mlp,mpegaudio,mpeg4video,mpegvideo,vc1,vp9,av1 \
  --enable-decoder=dca,truehd,mlp,ac3,eac3,aac,mp3 \
  --enable-encoder=ac3,aac \
  --enable-muxer=mpegts,matroska,null \
  --enable-bsf=h264_mp4toannexb,hevc_mp4toannexb,extract_extradata,null \
  --enable-filter=abuffer,abuffersink,aformat,aresample,anull,null,buffer,buffersink,format

make -j"$(nproc)" ffmpeg
"$TC/bin/llvm-strip" ffmpeg

# Licence guard: this must be a plain LGPL build. (The program's own text mentions "libx264" as a preset
# file name, so the check reads the build settings instead of searching the binary for names.)
if strings ffmpeg | grep -qE -- "--enable-(gpl|nonfree|version3)"; then
  echo "ERROR: the FFmpeg build is not LGPL-only"; exit 1
fi
for flag in CONFIG_GPL CONFIG_NONFREE CONFIG_VERSION3 CONFIG_LIBX264 CONFIG_LIBX265 CONFIG_LIBFDK_AAC; do
  if grep -qE "^#define $flag 1" config.h; then echo "ERROR: $flag is on: not an LGPL-only build"; exit 1; fi
done
strings ffmpeg | grep -q "LGPL" || { echo "ERROR: no LGPL marker in the program"; exit 1; }
file ffmpeg | grep -q "ARM aarch64" || { echo "ERROR: not an arm64 program"; file ffmpeg; exit 1; }

mkdir -p "$(dirname "$OUT")"
cp ffmpeg "$OUT"
ls -l "$OUT"
