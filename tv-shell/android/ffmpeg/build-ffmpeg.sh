#!/bin/bash
# Builds FFmpeg's audio decoders for the phone app's built-in player (module :ffmpeg).
# Adapted from Media3 1.6.1's libraries/decoder_ffmpeg/src/main/jni/build_ffmpeg.sh (Apache-2.0):
# ARM only (phones), and only the decoders listed below.
#
# Licence: no --enable-gpl and no --enable-nonfree, so the result is FFmpeg's LGPL-2.1 build.
# Do not add either flag: the APK is handed to clients.
#
# Usage: ffmpeg/build-ffmpeg.sh <NDK path>
# Output: ffmpeg/src/main/jni/ffmpeg/android-libs/<abi>/lib{avcodec,avutil,swresample}.a
set -euo pipefail

NDK_PATH="$1"
FFMPEG_BRANCH="release/6.0"   # the version Media3 1.6.1 recommends
DECODERS=(dca truehd mlp ac3 eac3)
API=25                        # same as the app's minSdk

HERE="$(cd "$(dirname "$0")" && pwd)"
JNI="$HERE/src/main/jni"
TOOLCHAIN="$NDK_PATH/toolchains/llvm/prebuilt/linux-x86_64/bin"
test -d "$TOOLCHAIN" || { echo "No NDK toolchain at $TOOLCHAIN"; exit 1; }

if [ ! -d "$JNI/ffmpeg/.git" ]; then
  rm -rf "$JNI/ffmpeg"
  git clone --depth 1 --branch "$FFMPEG_BRANCH" https://git.ffmpeg.org/ffmpeg.git "$JNI/ffmpeg" \
    || git clone --depth 1 --branch "$FFMPEG_BRANCH" https://github.com/FFmpeg/FFmpeg.git "$JNI/ffmpeg"
fi
cd "$JNI/ffmpeg"

OPTIONS="--target-os=android --enable-static --disable-shared --disable-doc --disable-programs
  --disable-everything --disable-avdevice --disable-avformat --disable-swscale --disable-postproc
  --disable-avfilter --disable-symver --enable-swresample --extra-ldexeflags=-pie
  --disable-v4l2-m2m --disable-vulkan"
for d in "${DECODERS[@]}"; do OPTIONS="$OPTIONS --enable-decoder=$d"; done
COMMON_TOOLS=(--nm="$TOOLCHAIN/llvm-nm" --ar="$TOOLCHAIN/llvm-ar" --ranlib="$TOOLCHAIN/llvm-ranlib"
  --strip="$TOOLCHAIN/llvm-strip")
JOBS="$(nproc 2>/dev/null || echo 4)"

# shellcheck disable=SC2086
./configure --libdir=android-libs/armeabi-v7a --arch=arm --cpu=armv7-a \
  --cross-prefix="$TOOLCHAIN/armv7a-linux-androideabi$API-" "${COMMON_TOOLS[@]}" \
  --extra-cflags="-march=armv7-a -mfloat-abi=softfp" --extra-ldflags="-Wl,--fix-cortex-a8" $OPTIONS
make -j"$JOBS" && make install-libs && make clean

# shellcheck disable=SC2086
./configure --libdir=android-libs/arm64-v8a --arch=aarch64 --cpu=armv8-a \
  --cross-prefix="$TOOLCHAIN/aarch64-linux-android$API-" "${COMMON_TOOLS[@]}" $OPTIONS
make -j"$JOBS" && make install-libs && make clean

# Fail loudly if a GPL build ever sneaks in.
if grep -q 'CONFIG_GPL 1' config.h 2>/dev/null; then echo "GPL build: refused"; exit 1; fi
ls -l android-libs/*/
