#!/usr/bin/env bash
# Build router-ai-demo.apk without Gradle: aapt2 + javac + d8 + zipalign + apksigner.
#
# Version: VERSION_CODE env var wins; else ./version-code.txt (single integer)
# if present; else 1. VERSION_NAME env var overrides the default name.
# Signing key: $KEYSTORE if set, else ../hidden_files/debug.keystore (outside
# the source tree). A legacy ./debug.keystore is migrated there, never
# regenerated, so the APK signing identity is preserved across the move.
# Evidence: raw build evidence is written to ../files/router-ai-evidence.txt.
set -euo pipefail
cd "$(dirname "$0")"
APP_DIR="$PWD"
GOAL_DIR="$(dirname "$APP_DIR")"
TOOLS="$HOME/workspace/tools"
export JAVA_HOME="${JAVA_HOME:-$TOOLS/amazon-corretto-17.0.21.1.2-linux-x64}"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$TOOLS/android-sdk/build-tools/34.0.0"
ANDROID_JAR="$TOOLS/android-sdk/platforms/android-34/android.jar"
OUT="${OUT:-$GOAL_DIR/files/router-ai-demo.apk}"
EVIDENCE="${EVIDENCE:-$GOAL_DIR/files/router-ai-evidence.txt}"
KEYSTORE="${KEYSTORE:-$GOAL_DIR/hidden_files/debug.keystore}"
WORK=build

die() { echo "ERROR: $*" >&2; exit 1; }

# --- Tool checks (fail early with a clear message) ---------------------------
[ -d "$JAVA_HOME" ] || die "JAVA_HOME not found: $JAVA_HOME"
for tool in javac keytool; do
  command -v "$tool" >/dev/null 2>&1 || die "required tool not on PATH: $tool (check JAVA_HOME=$JAVA_HOME)"
done
for tool in aapt2 d8 zipalign apksigner; do
  [ -x "$BT/$tool" ] || die "Android build-tool missing/not executable: $BT/$tool"
done
[ -f "$ANDROID_JAR" ] || die "android.jar not found: $ANDROID_JAR"
command -v zip >/dev/null 2>&1 || die "required tool not on PATH: zip"
command -v unzip >/dev/null 2>&1 || die "required tool not on PATH: unzip"
command -v sha256sum >/dev/null 2>&1 || die "required tool not on PATH: sha256sum"
[ -f AndroidManifest.xml ] || die "AndroidManifest.xml not found in $APP_DIR"
[ -f src/com/ahmed/routerai/MainActivity.java ] || die "MainActivity.java not found"
[ -f assets/index.html ] || die "assets/index.html not found"

# --- Version -----------------------------------------------------------------
if [ -n "${VERSION_CODE:-}" ]; then
  :
elif [ -f version-code.txt ]; then
  VERSION_CODE="$(tr -d '[:space:]' < version-code.txt)"
else
  VERSION_CODE=1
fi
case "$VERSION_CODE" in
  ''|*[!0-9]*) die "VERSION_CODE must be a positive integer, got: '$VERSION_CODE'" ;;
esac
[ "$VERSION_CODE" -ge 1 ] || die "VERSION_CODE must be >= 1, got: $VERSION_CODE"
VERSION_NAME="${VERSION_NAME:-0.1-demo}"
echo "Version: code=$VERSION_CODE name=$VERSION_NAME"

# --- Tests (before building/signing; build FAILS without node) ------------
TEST_LOG="$(mktemp)"
trap 'rm -f "$TEST_LOG"' EXIT
command -v node >/dev/null 2>&1 || die "node not found on PATH; refusing to build an untested APK"
[ -f tests/run-tests.js ] || die "tests/run-tests.js not found; refusing to build untested"
echo "Running node tests (tests/run-tests.js)..."
if node tests/run-tests.js >"$TEST_LOG" 2>&1; then
  echo "Node tests: PASS"
else
  cat "$TEST_LOG" >&2
  die "node tests failed; not building/signing"
fi
[ -f tests/user-advanced-test.js ] || die "tests/user-advanced-test.js not found; refusing to build untested"
node tests/user-advanced-test.js >>"$TEST_LOG" 2>&1 || die "advanced user test failed"
[ -f tests/report-wiring-test.js ] || die "tests/report-wiring-test.js not found; refusing to build untested"
node tests/report-wiring-test.js >>"$TEST_LOG" 2>&1 || die "diagnostic report wiring test failed"
if [ -f tests/run-java-tests.sh ]; then
  bash tests/run-java-tests.sh >>"$TEST_LOG" 2>&1 || die "java mock-router test failed"
fi
# Deep end-to-end tests are opt-in (DEEP=1): ~40s, real local HTTP server.
if [ "${DEEP:-0}" = "1" ]; then
  [ -f tests/run-deep-tests.sh ] || die "DEEP=1 but tests/run-deep-tests.sh not found"
  echo "Running deep tests (tests/run-deep-tests.sh)..."
  bash tests/run-deep-tests.sh >>"$TEST_LOG" 2>&1 || die "deep tests failed"
  echo "Deep tests: PASS"
fi

# --- Signing key (outside source tree; migrate legacy key, never replace) ---
mkdir -p "$(dirname "$KEYSTORE")"
if [ ! -f "$KEYSTORE" ] && [ -f debug.keystore ]; then
  echo "Migrating legacy ./debug.keystore -> $KEYSTORE (same key, identity preserved)"
  mv debug.keystore "$KEYSTORE"
fi
if [ ! -f "$KEYSTORE" ]; then
  echo "WARNING: no signing key at $KEYSTORE; generating a NEW debug key." >&2
  echo "WARNING: a new key changes the APK signing identity (updates over an" >&2
  echo "WARNING: APK signed with the old key will be rejected by Android)." >&2
  keytool -genkeypair -keystore "$KEYSTORE" -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi

# --- Build -------------------------------------------------------------------
rm -rf "$WORK" && mkdir -p "$WORK/classes" "$WORK/dex" "$WORK/res-compiled"

"$BT/aapt2" compile --dir res -o "$WORK/res-compiled/"
"$BT/aapt2" link -o "$WORK/app-unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml \
  -A assets \
  --min-sdk-version 24 --target-sdk-version 34 \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
  "$WORK"/res-compiled/*.flat

javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
  -d "$WORK/classes" $(find src -name "*.java")
"$BT/d8" --lib "$ANDROID_JAR" --min-api 24 --output "$WORK/dex" \
  $(find "$WORK/classes" -name "*.class")

(cd "$WORK/dex" && zip -q ../app-unsigned.apk classes.dex)
"$BT/zipalign" -f 4 "$WORK/app-unsigned.apk" "$WORK/app-aligned.apk"
"$BT/zipalign" -c -v 4 "$WORK/app-aligned.apk" >/dev/null \
  || die "zipalign verification failed for $WORK/app-aligned.apk"

mkdir -p "$(dirname "$OUT")"
# pass:android is the well-known default password of a DEBUG keystore only.
# It is documented here as a deliberate debug-only decision: this key must
# never sign a release build, and the keystore lives outside the source tree.
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
  --out "$OUT" "$WORK/app-aligned.apk"

# --- Verify + report ---------------------------------------------------------
"$BT/apksigner" verify --verbose "$OUT"
"$BT/zipalign" -c -v 4 "$OUT" >/dev/null || die "zipalign verification failed for $OUT"
"$BT/aapt2" dump badging "$OUT" | sed -n "1,8p"
APK_SHA256="$(sha256sum "$OUT" | awk '{print $1}')"
APK_SIZE="$(stat -c %s "$OUT")"
echo "APK: $OUT"
ls -lh "$OUT"
echo "Size: $APK_SIZE bytes"
echo "SHA256: $APK_SHA256"

# --- Raw evidence file -------------------------------------------------------
mkdir -p "$(dirname "$EVIDENCE")"
{
  echo "=== router-ai build evidence (raw) ==="
  echo "generated: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "apk: $OUT"
  echo "versionCode: $VERSION_CODE"
  echo "versionName: $VERSION_NAME"
  echo
  echo "--- ls -l ---"
  ls -l "$OUT"
  echo
  echo "--- size (bytes) ---"
  echo "$APK_SIZE"
  echo
  echo "--- sha256sum ---"
  sha256sum "$OUT"
  echo
  echo "--- apksigner verify --verbose --print-certs ---"
  "$BT/apksigner" verify --verbose --print-certs "$OUT" || true
  echo
  echo "--- zipalign -c -v 4 ---"
  "$BT/zipalign" -c -v 4 "$OUT" || true
  echo
  echo "--- aapt2 dump badging ---"
  "$BT/aapt2" dump badging "$OUT" || true
  echo
  echo "--- aapt2 dump permissions ---"
  "$BT/aapt2" dump permissions "$OUT" || true
  echo
  echo "--- aapt2 dump xmltree AndroidManifest.xml ---"
  "$BT/aapt2" dump xmltree "$OUT" --file AndroidManifest.xml || true
  echo
  echo "--- unzip -l ---"
  unzip -l "$OUT" || true
  echo
  echo "--- node tests (tests/run-tests.js) ---"
  cat "$TEST_LOG"
} > "$EVIDENCE"
echo "Evidence: $EVIDENCE"
