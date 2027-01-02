#!/usr/bin/env bash
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
SDK_DIR="${ANDROID_HOME:-/opt/android-sdk}"
BUILD_TOOLS_VERSION="${BUILD_TOOLS_VERSION:-35.0.0}"
PLATFORM_VERSION="${PLATFORM_VERSION:-35}"

BUILD_TOOLS="$SDK_DIR/build-tools/$BUILD_TOOLS_VERSION"
ANDROID_JAR="$SDK_DIR/platforms/android-$PLATFORM_VERSION/android.jar"

OUT_DIR="$APP_DIR/build"
GEN_DIR="$OUT_DIR/gen"
OBJ_DIR="$OUT_DIR/obj"
DEX_DIR="$OUT_DIR/dex"
TEST_OBJ_DIR="$OUT_DIR/test-obj"
RES_DIR="$APP_DIR/app/src/main/res"
JAVA_DIR="$APP_DIR/app/src/main/java"
TEST_DIR="$APP_DIR/app/src/test/java"
MANIFEST="$APP_DIR/app/src/main/AndroidManifest.xml"

VERSION_NAME="$(grep -oE 'android:versionName="[^"]+"' "$MANIFEST" | head -n 1 | cut -d'"' -f2)"
UNALIGNED_APK="$OUT_DIR/openrouter-chat-unaligned.apk"
FINAL_APK="$OUT_DIR/openrouter-chat-v${VERSION_NAME:-1.0.0}.apk"

KEYSTORE="${KEYSTORE_PATH:-$HOME/.android/debug.keystore}"
KEYSTORE_PASS="${KEYSTORE_PASS:-android}"
KEY_ALIAS="${KEY_ALIAS:-androiddebugkey}"
KEY_PASS="${KEY_PASS:-android}"

for bin in "$BUILD_TOOLS/aapt2" "$BUILD_TOOLS/d8" "$BUILD_TOOLS/zipalign" "$BUILD_TOOLS/apksigner" "$ANDROID_JAR"; do
  if [ ! -e "$bin" ]; then
    echo "Missing required Android SDK component: $bin" >&2
    exit 1
  fi
done

echo "==> Running OpenChat JVM unit tests"
rm -rf "$OUT_DIR"
mkdir -p "$GEN_DIR" "$OBJ_DIR" "$DEX_DIR" "$TEST_OBJ_DIR"
javac --release 17 -d "$TEST_OBJ_DIR" \
  "$JAVA_DIR/com/raghudinesht/openchat/Models.java" \
  "$JAVA_DIR/com/raghudinesht/openchat/ChatHelpers.java" \
  "$JAVA_DIR/com/raghudinesht/openchat/SseParser.java" \
  "$JAVA_DIR/com/raghudinesht/openchat/MarkdownParser.java" \
  "$JAVA_DIR/com/raghudinesht/openchat/WavEncoder.java" \
  "$JAVA_DIR/com/raghudinesht/openchat/SpeechUtils.java" \
  "$TEST_DIR/com/raghudinesht/openchat/OpenChatUnitTests.java"
java -cp "$TEST_OBJ_DIR" com.raghudinesht.openchat.OpenChatUnitTests

echo "==> Compiling resources with aapt2"
"$BUILD_TOOLS/aapt2" compile --dir "$RES_DIR" -o "$OUT_DIR/compiled-res.zip"

echo "==> Linking resources and generating R.java"
"$BUILD_TOOLS/aapt2" link \
  -o "$UNALIGNED_APK" \
  -I "$ANDROID_JAR" \
  --manifest "$MANIFEST" \
  --java "$GEN_DIR" \
  --min-sdk-version 33 \
  --target-sdk-version 35 \
  "$OUT_DIR/compiled-res.zip"

echo "==> Compiling Java sources"
mapfile -t JAVA_FILES < <(find "$JAVA_DIR" "$GEN_DIR" -name "*.java" | sort)
javac --release 17 -cp "$ANDROID_JAR" -d "$OBJ_DIR" "${JAVA_FILES[@]}"

echo "==> Converting bytecode to DEX with d8"
mapfile -t CLASS_FILES < <(find "$OBJ_DIR" -name "*.class" | sort)
"$BUILD_TOOLS/d8" \
  --lib "$ANDROID_JAR" \
  --min-api 33 \
  --release \
  --output "$DEX_DIR" \
  "${CLASS_FILES[@]}"

echo "==> Packaging classes.dex into APK (uncompressed)"
python3 - <<PYEOF
import zipfile
with zipfile.ZipFile("$UNALIGNED_APK", "a", compression=zipfile.ZIP_STORED) as zf:
    zf.write("$DEX_DIR/classes.dex", "classes.dex")
PYEOF

echo "==> Zipaligning APK"
"$BUILD_TOOLS/zipalign" -f -p 4 "$UNALIGNED_APK" "$OUT_DIR/openrouter-chat-aligned.apk"

if [ ! -f "$KEYSTORE" ]; then
  echo "==> Generating local signing keystore at $KEYSTORE"
  mkdir -p "$(dirname "$KEYSTORE")"
  keytool -genkeypair -v \
    -keystore "$KEYSTORE" \
    -storepass "$KEYSTORE_PASS" \
    -alias "$KEY_ALIAS" \
    -keypass "$KEY_PASS" \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi

echo "==> Signing APK with apksigner"
"$BUILD_TOOLS/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-pass "pass:$KEYSTORE_PASS" \
  --ks-key-alias "$KEY_ALIAS" \
  --key-pass "pass:$KEY_PASS" \
  --min-sdk-version 33 \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out "$FINAL_APK" \
  "$OUT_DIR/openrouter-chat-aligned.apk"

echo "==> Verifying APK signature"
"$BUILD_TOOLS/apksigner" verify --print-certs "$FINAL_APK"

echo "==> Built: $FINAL_APK ($(du -h "$FINAL_APK" | cut -f1))"
