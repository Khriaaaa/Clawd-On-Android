#!/bin/bash
# Clawd on Desk (Android) 构建脚本（纯命令行：aapt2 + javac + d8 + apksigner，qemu 转译）
set -e
cd "$(dirname "$0")"

SDK=/opt/android-sdk
BT=$SDK/build-tools/34.0.0
PLATFORM=$SDK/platforms/android-34/android.jar
Q=/usr/bin/qemu-x86_64-static
OUT=output

rm -rf "$OUT" .flat .classes .build-classes .staging
mkdir -p "$OUT" .flat .classes .build-classes .staging

echo "[1/6] aapt2 compile 资源"
for f in $(find res -type f); do
  "$Q" "$BT/aapt2" compile "$f" -o .flat/
done

echo "[2/6] aapt2 link"
FLATS=$(ls .flat/*.flat | tr '\n' ' ')
"$Q" "$BT/aapt2" link -o "$OUT/resources.apk" -I "$PLATFORM" \
  --manifest AndroidManifest.xml --java .classes \
  $FLATS --min-sdk-version 26 --target-sdk-version 34

echo "[3/6] javac 编译"
SRCS=$(find src .classes -name "*.java" | tr '\n' ' ')
javac --release 17 -classpath "$PLATFORM" -d .build-classes $SRCS

echo "[4/6] jar + d8 转 dex"
(cd .build-classes && jar cf "../$OUT/classes.jar" .)
"$BT/d8" --release --lib "$PLATFORM" --min-api 26 --output "$OUT" "$OUT/classes.jar"

echo "[5/6] 组装 APK"
unzip -qo "$OUT/resources.apk" -d .staging
mkdir -p .staging/assets
cp -r assets/* .staging/assets/
cp "$OUT/classes.dex" .staging/classes.dex
( cd .staging && zip -q -r -X "../$OUT/unsigned.zip" . -x "*.dex" -x "resources.arsc" \
  && zip -q -0 "../$OUT/unsigned.zip" classes.dex resources.arsc )
"$Q" "$BT/zipalign" -f 8 "$OUT/unsigned.zip" "$OUT/aligned.apk"

echo "[6/6] apksigner 签名"
KS=debug.keystore
[ -f "$KS" ] || keytool -genkeypair -keystore "$KS" -alias clawd -keyalg RSA -keysize 2048 \
  -validity 10000 -storepass clawd123 -keypass clawd123 -dname "CN=Clawd,O=Clawd,C=CN"
"$BT/apksigner" sign --ks "$KS" --ks-key-alias clawd \
  --ks-pass pass:clawd123 --key-pass pass:clawd123 \
  --v1-signing-enabled true --v2-signing-enabled true \
  --out "$OUT/clawd-on-desk-android.apk" "$OUT/aligned.apk"

"$BT/apksigner" verify "$OUT/clawd-on-desk-android.apk" && echo "✅ 签名验证通过"
echo "✅ 产物: $OUT/clawd-on-desk-android.apk"
ls -la "$OUT/clawd-on-desk-android.apk"
