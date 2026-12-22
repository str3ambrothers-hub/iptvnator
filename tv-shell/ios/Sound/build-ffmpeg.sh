#!/usr/bin/env bash
# Builds the few FFmpeg parts the iPhone app's sound converter needs (Mac only): sound decoders and the AC-3 encoder, as
# static libraries that go into the separate framework StreamBrosSound. LGPL 2.1 parts only: no --enable-gpl, no
# --enable-nonfree, no --enable-version3, no outside libraries; the script stops if FFmpeg says otherwise.
#   Sound/build-ffmpeg.sh iphoneos|iphonesimulator
set -euo pipefail
SDK="${1:?iphoneos or iphonesimulator}"
FFMPEG_COMMIT=573f2b81ebd97da81def2ba762e81b0328547004 # release/6.0, the same version as in the Android phone app
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="$HERE/ffmpeg/$SDK"
case "$SDK" in
  iphoneos) ARCH=arm64; MIN=-miphoneos-version-min=16.0 ;;
  iphonesimulator) ARCH=x86_64; MIN=-mios-simulator-version-min=16.0 ;;
  *) echo "unknown platform $SDK"; exit 1 ;;
esac
WORK="$(mktemp -d)"
cd "$WORK"
git init -q . && git fetch -q --depth 1 https://github.com/FFmpeg/FFmpeg.git "$FFMPEG_COMMIT" && git checkout -q FETCH_HEAD
FLAGS="-arch $ARCH $MIN -isysroot $(xcrun --sdk "$SDK" --show-sdk-path)"
./configure --prefix="$OUT" --enable-cross-compile --target-os=darwin --arch="$ARCH" --cc="$(xcrun --sdk "$SDK" -f clang)" \
  --extra-cflags="$FLAGS" --extra-ldflags="$FLAGS" \
  --disable-everything --disable-autodetect --disable-doc --disable-debug --disable-programs --disable-network \
  --disable-avformat --disable-avdevice --disable-avfilter --disable-swscale --disable-postproc \
  --disable-asm --enable-pic --enable-static --disable-shared \
  --enable-decoder=dca,truehd,mlp,mp3float,mp2float,opus,vorbis,pcm_s16le,pcm_s24le --enable-encoder=ac3 \
  > configure.log 2>&1 || { tail -40 configure.log ffbuild/config.log; exit 1; }
grep -q "^License: LGPL version 2.1 or later" configure.log || { echo "not an LGPL 2.1 build"; grep License configure.log; exit 1; }
rm -rf "$OUT"
make -j"$(sysctl -n hw.ncpu)" install > make.log 2>&1 || { grep -i error make.log | head -20; tail -20 make.log; exit 1; }
cp COPYING.LGPLv2.1 "$OUT/"
ls -la "$OUT/lib"
