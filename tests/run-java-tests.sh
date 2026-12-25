#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
export JAVA_HOME="${JAVA_HOME:-$HOME/workspace/tools/amazon-corretto-17.0.21.1.2-linux-x64}"
export PATH="$JAVA_HOME/bin:$PATH"
ANDROID_JAR="${ANDROID_JAR:-$HOME/workspace/tools/android-sdk/platforms/android-34/android.jar}"
[ -f "$ANDROID_JAR" ] || { echo "android.jar missing: $ANDROID_JAR — fast suite needs Android SDK 34 (platforms/android-34/android.jar) or ANDROID_JAR pointing to it" >&2; exit 2; }
OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT
javac -encoding UTF-8 -cp "$ANDROID_JAR" -d "$OUT" src/com/ahmed/routerai/RouterCore.java src/com/ahmed/routerai/RouterBridge.java src/com/ahmed/routerai/JsonCheck.java src/com/ahmed/routerai/DiagnosticFileProvider.java tests/java/com/ahmed/routerai/MockRouterTest.java
java -cp "$OUT:$ANDROID_JAR" com.ahmed.routerai.MockRouterTest
