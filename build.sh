#!/bin/bash
# Manual APK build: aapt2 + javac + d8 + zipalign + apksigner (no Gradle).
# Requires JDK 17 and Android SDK with platforms;android-35 + build-tools;36.0.0.
set -euo pipefail
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
BT="$SDK/build-tools/36.0.0"
ANDROID_JAR="$SDK/platforms/android-35/android.jar"
OUT_APK="build/samsung-weather-apple-source.apk"
export JAVA_TOOL_OPTIONS="-Xmx512m -Dfile.encoding=UTF-8"
export LANG=C.UTF-8 LC_ALL=C.UTF-8
rm -rf build && mkdir -p build/compiled build/stubs build/classes build/dex build/gen
"$BT/aapt2" compile --dir res -o build/compiled/res.zip
"$BT/aapt2" link -o build/base.apk -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml -A assets --java build/gen build/compiled/res.zip
find stubs -name '*.java' > build/stub-sources.txt
javac -source 17 -target 17 -encoding UTF-8 -classpath "$ANDROID_JAR" \
  -d build/stubs @build/stub-sources.txt
find src build/gen -name '*.java' > build/sources.txt
javac -source 17 -target 17 -encoding UTF-8 \
  -classpath "$ANDROID_JAR:build/stubs" -d build/classes @build/sources.txt
"$BT/d8" --release --min-api 26 --lib "$ANDROID_JAR" --classpath build/stubs \
  --output build/dex $(find build/classes -name '*.class')
cp build/base.apk build/unsigned.apk
(cd build/dex && zip -q ../unsigned.apk classes.dex)
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk
# Ephemeral debug keystore (never commit a real keystore)
KS=build/debug.keystore
keytool -genkeypair -keystore "$KS" -alias debug -keyalg RSA -keysize 2048 \
  -validity 10000 -dname "CN=Samsung Weather Apple Source, C=CN" \
  -storepass android -keypass android >/dev/null 2>&1
"$BT/apksigner" sign --ks "$KS" --ks-key-alias debug \
  --ks-pass pass:android --key-pass pass:android \
  --out "$OUT_APK" build/aligned.apk
"$BT/apksigner" verify "$OUT_APK"
ls -lh "$OUT_APK"
echo BUILD_OK
