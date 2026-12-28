#!/usr/bin/env bash
# The one check before calling work done.
set -euo pipefail
cd "$(dirname "$0")/.."

command -v java >/dev/null || { echo "Java 17 or newer is required" >&2; exit 1; }
[ -x ./gradlew ] && [ -f gradle/wrapper/gradle-wrapper.jar ] || { echo "The Gradle wrapper is missing or not executable" >&2; exit 1; }
[ -d "${ANDROID_HOME:-}" ] || { echo "ANDROID_HOME must point to an Android SDK" >&2; exit 1; }
# The host and the devbox container share ~/.gradle: an idle daemon left here holds its cache lock
# and makes Gradle builds on the other side time out.
trap './gradlew --stop -q' EXIT

echo "== Core unit tests"
./gradlew :core:test
echo "== App unit tests (Robolectric)"
./gradlew :app:testDebugUnitTest
echo "== Desktop rendering tests"
./gradlew :desktop:test
echo "== Debug APK"
./gradlew :app:assembleDebug
echo "== All checks passed"
