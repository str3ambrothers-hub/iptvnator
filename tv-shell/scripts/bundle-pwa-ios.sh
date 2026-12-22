#!/usr/bin/env bash
# Copies a built IPTVnator PWA (dist/apps/web) and the shell's tv.js into the iPhone project's Resources.
#   tv-shell/scripts/bundle-pwa-ios.sh /path/to/iptvnator/dist/apps/web
set -euo pipefail
SRC="${1:?usage: bundle-pwa-ios.sh <dist/apps/web>}"
HERE="$(cd "$(dirname "$0")" && pwd)"
DEST="$HERE/../ios/Resources"
test -f "$SRC/index.html" || { echo "no index.html in $SRC"; exit 1; }
rm -rf "$DEST/www" "$DEST/tvshell"
mkdir -p "$DEST/www" "$DEST/tvshell"
cp -R "$SRC"/. "$DEST/www"/
rm -f "$DEST"/www/ngsw-worker.js "$DEST"/www/ngsw.json "$DEST"/www/safety-worker.js "$DEST"/www/worker-basic.min.js
cp "$HERE/../android/app/src/main/assets/tvshell/tv.js" "$DEST/tvshell/tv.js"
cp "$HERE/../android/app/src/phone/assets/tvshell/phone.js" "$DEST/tvshell/phone.js"
cp "$HERE/../ios/Sound/COPYING.LGPLv2.1" "$DEST/tvshell/FFMPEG-LGPL-2.1.txt" # shown under Settings > About
echo "bundled into $DEST ($(du -sh "$DEST" | cut -f1))"
