#!/usr/bin/env bash
# 编译「虚拟屏宿主」为独立 dex，并输出到 app/src/main/assets/vdhost.dex。
# 用法：bash vdhost/build.sh
# 可用环境变量覆盖 JAVA_HOME / ANDROID_SDK。
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JAVA_HOME="${JAVA_HOME:-D:/Android/jdk-17.0.20.1+1}"
ANDROID_SDK="${ANDROID_SDK:-D:/Android/Sdk}"
BUILD_TOOLS="$ANDROID_SDK/build-tools/33.0.2"
ANDROID_JAR="$ANDROID_SDK/platforms/android-33/android.jar"

OUT="$ROOT/vdhost/build"
rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex" "$ROOT/app/src/main/assets"

"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 8 -target 8 \
    -cp "$ANDROID_JAR" -d "$OUT/classes" \
    "$ROOT/vdhost/src/com/shizuku/toolbox/vd/VdHost.java"

"$JAVA_HOME/bin/java" -cp "$BUILD_TOOLS/lib/d8.jar" com.android.tools.r8.D8 \
    --lib "$ANDROID_JAR" --output "$OUT/dex" \
    "$OUT"/classes/com/shizuku/toolbox/vd/*.class

cp "$OUT/dex/classes.dex" "$ROOT/app/src/main/assets/vdhost.dex"
echo "OK: $ROOT/app/src/main/assets/vdhost.dex ($(wc -c < "$ROOT/app/src/main/assets/vdhost.dex") bytes)"
