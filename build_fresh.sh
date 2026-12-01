#!/bin/bash
set -euo pipefail
ROOT="/Users/coolsmile/WorkBuddy/spaces/2026_11_17_11-24-40/小黑桌宠移植"
APP="$ROOT/fresh/app/src/main"
SDK="/Users/coolsmile/Library/Android/sdk"
BT="$SDK/build-tools/34.0.0"
AJAR="$SDK/platforms/android-34/android.jar"
OUT="$ROOT/fresh/xiaohei-pet-mac.apk"
KS="$ROOT/build/debug.keystore"
WORK="$ROOT/fresh/_build"

rm -rf "$WORK"
mkdir -p "$WORK/res" "$WORK/classes" "$WORK/dex" "$WORK/apk"

echo "== 1. aapt2 compile resources =="
"$BT/aapt2" compile --dir "$APP/res" -o "$WORK/res.zip"

echo "== 2. aapt2 link =="
"$BT/aapt2" link -o "$WORK/base.apk" -I "$AJAR" \
  --manifest "$APP/AndroidManifest.xml" \
  --java "$WORK/gen" --min-sdk-version 26 --target-sdk-version 34 \
  "$WORK/res.zip"

echo "== 3. javac =="
find "$APP/java" "$WORK/gen" -name "*.java" > "$WORK/sources.txt"
javac -source 17 -target 17 -encoding UTF-8 -classpath "$AJAR" \
  -d "$WORK/classes" @"$WORK/sources.txt" 2>&1 | head -30

echo "== 4. d8 dex =="
find "$WORK/classes" -name "*.class" > "$WORK/classes.txt"
"$BT/d8" --lib "$AJAR" --min-api 26 --output "$WORK/dex" @"$WORK/classes.txt"

echo "== 4.5 normalize wav =="
python3 "$ROOT/fresh/normalize_wav.py" "$APP/assets/web/assets/sound" || true

echo "== 5. assemble apk =="
(cd "$WORK/apk" && unzip -o -q "$WORK/base.apk")
cp "$WORK/dex/classes.dex" "$WORK/apk/classes.dex"
cp -R "$APP/assets" "$WORK/apk/assets"

rm -f "$OUT"
(cd "$WORK/apk" && zip -q -r "$OUT" .)
"$BT/zipalign" -p -f 4 "$OUT" "$OUT.aligned"
mv -f "$OUT.aligned" "$OUT"

echo "== 6. sign =="
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:xiaohei --key-pass pass:xiaohei \
  --v1-signing-enabled true --v2-signing-enabled true "$OUT"
"$BT/apksigner" verify --print-certs "$OUT" | head -10
ls -lh "$OUT"
