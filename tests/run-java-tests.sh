#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
export JAVA_HOME="${JAVA_HOME:-$HOME/workspace/tools/amazon-corretto-17.0.21.1.2-linux-x64}"
export PATH="$JAVA_HOME/bin:$PATH"
OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT
javac -encoding UTF-8 -d "$OUT" src/com/ahmed/routerai/RouterCore.java tests/java/com/ahmed/routerai/MockRouterTest.java
java -cp "$OUT" com.ahmed.routerai.MockRouterTest
