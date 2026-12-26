#!/bin/bash
# EarGuard v2.5（Shizuku + 通知双重保障）手工构建：aapt2 -> javac -> d8 -> zipalign -> apksigner
set -eu
set -o pipefail

PROJ="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/android-tools/sdk}}"
if [ ! -d "$SDK/build-tools" ]; then SDK=/tmp/btdev/sdk; fi
JDK="${JAVA_HOME:-$HOME/android-tools/jdk/Contents/Home}"
if [ ! -x "$JDK/bin/javac" ]; then JDK=/tmp/btdev/zulu17.70.111-ca-jdk17.0.21-macosx_aarch64/Contents/Home; fi
BT="$SDK/build-tools/34.0.0"
JAR="$SDK/platforms/android-34/android.jar"

SHIZUKU_API="$PROJ/libs/shizuku-api-13.1.5.jar"
SHIZUKU_PROVIDER="$PROJ/libs/shizuku-provider-13.1.5.jar"
SHIZUKU_AIDL="$PROJ/libs/shizuku-aidl-13.1.5.jar"

for f in "$SHIZUKU_API" "$SHIZUKU_PROVIDER" "$SHIZUKU_AIDL"; do
  if [ ! -f "$f" ]; then
    echo "!!! 缺少依赖 $f"
    exit 1
  fi
done

CP="$JAR:$SHIZUKU_API:$SHIZUKU_PROVIDER:$SHIZUKU_AIDL"

export JAVA_HOME="$JDK"
export PATH="$JDK/bin:$PATH"

OUT="$PROJ/build"
rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/gen" "$OUT/res"

echo "[1/7] 编译资源"
"$BT/aapt2" compile --dir "$PROJ/res" -o "$OUT/res/resources.zip"

echo "[2/7] 链接资源 + 生成 R.java"
"$BT/aapt2" link \
  -o "$OUT/base.apk" \
  -I "$JAR" \
  --manifest "$PROJ/AndroidManifest.xml" \
  --java "$OUT/gen" \
  --min-sdk-version 26 \
  --target-sdk-version 34 \
  -R "$OUT/res/resources.zip" \
  --auto-add-overlay

echo "[3/7] 编译 Java"
find "$PROJ/src" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
set +e
javac -source 8 -target 8 -encoding UTF-8 \
  -bootclasspath "$JAR" \
  -classpath "$CP" \
  -d "$OUT/classes" \
  @"$OUT/sources.txt" 2> "$OUT/javac.log"
JAVAC_RC=$?
set -e
grep -v 'bootstrap class path' "$OUT/javac.log" || true
if [ $JAVAC_RC -ne 0 ]; then
  echo ""
  echo "!!! javac 失败（rc=$JAVAC_RC），构建中止"
  exit 1
fi

MISSING=0
check_class() {
  if [ ! -f "$OUT/classes/com/earguard/$1.class" ]; then
    echo "!!! 缺少 $1.class，构建中止"
    MISSING=1
  fi
}
check_class MainActivity
check_class GuardEngine
check_class GuardState
check_class FallbackMediaGuard
check_class GuardTileService
check_class EarNoticeListener
check_class shizuku/IUserService
check_class shizuku/PolicyBridge
check_class shizuku/PolicyUserService
check_class shizuku/Reconciler
if [ "$MISSING" -ne 0 ]; then
  exit 1
fi

echo "[4/7] dex"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
"$BT/d8" --min-api 26 --lib "$JAR" --output "$OUT/dex" \
  @"$OUT/classes.txt" "$SHIZUKU_API" "$SHIZUKU_PROVIDER" "$SHIZUKU_AIDL"

echo "[5/7] 打包"
cd "$OUT"
cp base.apk unaligned.apk
zip -q -j unaligned.apk dex/classes.dex
for extra in dex/classes*.dex; do
  name=$(basename "$extra")
  if [ "$name" = "classes.dex" ]; then continue; fi
  zip -q -j unaligned.apk "$extra"
done
"$BT/zipalign" -f -p 4 unaligned.apk aligned.apk

echo "[6/7] 签名"
KS="${EARGUARD_KEYSTORE:-$PROJ/earguard.keystore}"
KS_PASS="${EARGUARD_STORE_PASS:-earguard}"
KEY_PASS="${EARGUARD_KEY_PASS:-earguard}"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -v -keystore "$KS" -alias earguard \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$KS_PASS" -keypass "$KEY_PASS" \
    -dname "CN=EarGuard, OU=Personal, O=Personal, L=Hangzhou, S=Zhejiang, C=CN" > /dev/null 2>&1
fi
"$BT/apksigner" sign \
  --ks "$KS" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KEY_PASS" \
  --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled true \
  --out "$PROJ/EarGuard.apk" aligned.apk

echo "[7/7] 校验"
"$BT/apksigner" verify --print-certs "$PROJ/EarGuard.apk" | head -3
echo ""
echo "OK -> $PROJ/EarGuard.apk  ($(du -h "$PROJ/EarGuard.apk" | cut -f1))"
