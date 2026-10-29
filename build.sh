#!/bin/bash
# 手工打包 EarGuard：aapt2 编资源 -> javac -> d8 -> zipalign -> apksigner
set -euo pipefail

PROJ="$(cd "$(dirname "$0")" && pwd)"
SDK=/tmp/btdev/sdk
JDK=/tmp/btdev/zulu17.70.111-ca-jdk17.0.21-macosx_aarch64/Contents/Home
BT=$SDK/build-tools/34.0.0
JAR=$SDK/platforms/android-34/android.jar

export JAVA_HOME=$JDK
export PATH=$JDK/bin:$PATH

OUT=$PROJ/build
rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/gen" "$OUT/res"

echo "[1/6] 编译资源"
"$BT/aapt2" compile --dir "$PROJ/res" -o "$OUT/res/resources.zip"

echo "[2/6] 链接资源 + 生成 R.java"
"$BT/aapt2" link \
  -o "$OUT/base.apk" \
  -I "$JAR" \
  --manifest "$PROJ/AndroidManifest.xml" \
  --java "$OUT/gen" \
  --min-sdk-version 26 \
  --target-sdk-version 33 \
  -R "$OUT/res/resources.zip" \
  --auto-add-overlay

echo "[3/6] 编译 Java"
find "$PROJ/src" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
set +e
javac -source 8 -target 8 -encoding UTF-8 \
  -bootclasspath "$JAR" \
  -classpath "$JAR" \
  -d "$OUT/classes" \
  @"$OUT/sources.txt" 2> "$OUT/javac.log"
JAVAC_RC=$?
set -e
grep -v 'bootstrap class path' "$OUT/javac.log" || true
if [ $JAVAC_RC -ne 0 ]; then
  echo ""
  echo "!!! javac 失败（rc=$JAVAC_RC），构建中止，不要使用旧的 EarGuard.apk"
  exit 1
fi
# 保险：确认关键类真的生成了
if [ ! -f "$OUT/classes/com/earguard/GuardService.class" ]; then
  echo "!!! 缺少 GuardService.class，构建中止"
  exit 1
fi

echo "[4/6] dex"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
"$BT/d8" --min-api 26 --lib "$JAR" --output "$OUT/dex" @"$OUT/classes.txt"

echo "[5/6] 打包"
cd "$OUT"
cp base.apk unaligned.apk
zip -q -j unaligned.apk dex/classes.dex
"$BT/zipalign" -f -p 4 unaligned.apk aligned.apk

echo "[6/6] 签名"
KS=$PROJ/earguard.keystore
if [ ! -f "$KS" ]; then
  keytool -genkeypair -v -keystore "$KS" -alias earguard \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass earguard -keypass earguard \
    -dname "CN=EarGuard, OU=Personal, O=Personal, L=Hangzhou, S=Zhejiang, C=CN" > /dev/null 2>&1
fi
"$BT/apksigner" sign \
  --ks "$KS" --ks-pass pass:earguard --key-pass pass:earguard \
  --v1-signing-enabled true --v2-signing-enabled true \
  --out "$PROJ/EarGuard.apk" aligned.apk

"$BT/apksigner" verify --print-certs "$PROJ/EarGuard.apk" | head -3
echo ""
echo "OK -> $PROJ/EarGuard.apk  ($(du -h "$PROJ/EarGuard.apk" | cut -f1))"
