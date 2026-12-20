#!/usr/bin/env bash
# KEEL Bridge public beta manual APK pipeline:
# aapt2 -> javac -> d8 -> zipalign -> apksigner. No Gradle.
# Signing material lives outside this repo in
# ~/workspace/keel-bridge-public-signing (mode 600). Never commit it.
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-$HOME/jdk17}"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$HOME/android-sdk/build-tools/35.0.0"
AJAR="$HOME/android-sdk/platforms/android-35/android.jar"
SIGN_DIR="${KEEL_BRIDGE_SIGNING_DIR:-$HOME/workspace/keel-bridge-public-signing}"
OUT="$HOME/workspace/your_files/KEEL-Bridge-v1.1.0-beta.5.apk"
mkdir -p ../dist
rm -rf build && mkdir -p build/classes build/dex build/gen
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/unsigned.apk -I "$AJAR" \
  --manifest AndroidManifest.xml \
  --min-sdk-version 26 --target-sdk-version 35 \
  --version-code 7 --version-name 1.1.0-beta.5 \
  --java build/gen -A assets \
  build/res.zip
javac -encoding UTF-8 -source 17 -target 17 \
  -cp "$AJAR:libs/zxing-core-3.5.3.jar" -d build/classes \
  src/app/keelbridge/*.java $(find build/gen -name '*.java')
"$BT/d8" --lib "$AJAR" --min-api 26 --output build/dex \
  $(find build/classes -name '*.class') libs/zxing-core-3.5.3.jar
cd build/dex && zip -q ../unsigned.apk classes.dex && cd ../..
"$BT/zipalign" -f -P 16 4 build/unsigned.apk build/aligned.apk
KS_PASS="$(tr -d '\n' < "$SIGN_DIR/keystore-password.txt")"
"$BT/apksigner" sign --ks "$SIGN_DIR/keel-bridge-public-release.jks" \
  --ks-key-alias keel-bridge-public \
  --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --out "$OUT" build/aligned.apk
unset KS_PASS
"$BT/apksigner" verify --verbose --print-certs "$OUT" > build/verify.txt
head -12 build/verify.txt
"$BT/aapt2" dump badging "$OUT" > build/badging.txt
head -8 build/badging.txt
ls -l "$OUT"
sha256sum "$OUT"
