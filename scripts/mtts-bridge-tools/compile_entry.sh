#!/usr/bin/env bash
# 编译命令行发声入口（stub + 源码）→ dex。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JH="${JAVA_HOME_DIR:-/nix/store/74icc1j3bvsjqs51mih1qh9gafawpdq2-openjdk-21.0.13.0.2+1}"
AJAR="${ANDROID_JAR:-/nix/store/9q5gw35wmbhblkvvnjcmi0lm648v92nv-android-sdk-platforms-35/libexec/android-sdk/platforms/android-35/android.jar}"
BT="${BT_DIR:-/nix/store/4m30dlfg4q3ls2k2vq0zckzprsx0vj4f-android-sdk-build-tools-35.0.0/libexec/android-sdk/build-tools/35.0.0}"
E="$ROOT/entry"
mkdir -p "$E/classes" "$E/dexout"
export PATH="$JH/bin:$PATH"
javac -source 8 -target 8 -bootclasspath "$AJAR" -cp "$AJAR" \
  -d "$E/classes" $(find "$E/stub" "$E/src" -name '*.java') 2>/dev/null
java -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --lib "$AJAR" --min-api 24 \
  --output "$E/dexout" $(find "$E/classes" -name '*.class')
ls -lh "$E/dexout/classes.dex"
