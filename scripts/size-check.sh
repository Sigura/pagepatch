#!/usr/bin/env bash
# Builds the R8 release APK and fails when it is larger than the M9 limit (15 MB, 15,000,000 bytes).
#   scripts/size-check.sh             build, then check
#   scripts/size-check.sh --no-build  check the APK of the last release build
set -euo pipefail
cd "$(dirname "$0")/.."

LIMIT=15000000
APK_DIR=app/build/outputs/apk/release

[ -x ./gradlew ] || { echo "./gradlew is missing or not executable" >&2; exit 1; }

if [ "${1:-}" != "--no-build" ]; then
  echo "== Release build (R8)"
  ./gradlew --offline :app:assembleRelease
fi

echo "== APK size"
# Unsigned when no signing config is set; the size is the same once signed, up to the signature block.
apk="$(find "$APK_DIR" -maxdepth 1 -name '*.apk' -print -quit 2>/dev/null || true)"
[ -n "$apk" ] || { echo "No release APK in $APK_DIR" >&2; exit 1; }
size=$(stat -c %s "$apk")
echo "$apk: $size bytes ($(awk "BEGIN { printf \"%.2f\", $size / 1000000 }") MB), limit $LIMIT bytes"
if [ "$size" -gt "$LIMIT" ]; then
  echo "== Too large: $((size - LIMIT)) bytes over the limit" >&2
  exit 1
fi
echo "== Size OK"
