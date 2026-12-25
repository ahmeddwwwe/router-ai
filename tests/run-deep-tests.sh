#!/usr/bin/env bash
# Deep end-to-end tests (real HTTP server + real RouterCore path).
# Separate from the fast suite: takes ~40s (slow-scripts case is deliberate).
# Fails with a non-zero exit if fixtures are missing or the local server
# cannot open a port — no skip, no warning-only path.
set -euo pipefail
cd "$(dirname "$0")/.."
for f in tests/fixtures/zte-zxhn-h168n-v3.5-login.html \
         tests/fixtures/zte-zxhn-h168n-v3.5-login-scripts.js; do
  if [ ! -f "$f" ]; then
    echo "FIXTURE MISSING (fail, not skip): $f" >&2
    exit 2
  fi
done
export JAVA_HOME="${JAVA_HOME:-$HOME/workspace/tools/amazon-corretto-17.0.21.1.2-linux-x64}"
if [ -d "$JAVA_HOME/bin" ]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
command -v javac >/dev/null 2>&1 || { echo "javac not found (set JAVA_HOME)" >&2; exit 2; }
OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT
javac -encoding UTF-8 -d "$OUT" src/com/ahmed/routerai/RouterCore.java tests/java/com/ahmed/routerai/DeepTest.java
java -cp "$OUT" com.ahmed.routerai.DeepTest
