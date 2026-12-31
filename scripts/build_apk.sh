#!/usr/bin/env sh
set -e
MODE="${1:-debug}"
if [ "$MODE" = "release" ]; then
  ./gradlew :app:assembleRelease
else
  ./gradlew :app:assembleDebug
fi
echo "Build complete. Check app/build/outputs/apk/$MODE/"
