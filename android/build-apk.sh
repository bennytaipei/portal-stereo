#!/bin/bash
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
BT="$SDK/build-tools/30.0.3"
ANDROID_JAR="$SDK/platforms/android-30/android.jar"
if [ ! -x "${JAVA_HOME:-}/bin/javac" ]; then
  if [ -x "/opt/homebrew/opt/openjdk@17/bin/javac" ]; then
    export JAVA_HOME="/opt/homebrew/opt/openjdk@17"
  elif [ -x "/usr/local/opt/openjdk@17/bin/javac" ]; then
    export JAVA_HOME="/usr/local/opt/openjdk@17"
  fi
fi
export PATH="$JAVA_HOME/bin:$PATH"
JAVAC="$JAVA_HOME/bin/javac"
KEYSTORE="${KEYSTORE:-$HOME/.android/debug.keystore}"

if [ ! -f "$KEYSTORE" ]; then
  mkdir -p "$(dirname "$KEYSTORE")"
  keytool -genkey -v -keystore "$KEYSTORE" -storepass android -alias androiddebugkey \
    -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
fi

BUILD="$DIR/build"
rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex"

# Compile & link resources + manifest
"$BT/aapt2" link \
  --manifest "$DIR/AndroidManifest.xml" \
  -I "$ANDROID_JAR" \
  --java "$BUILD/gen" \
  -o "$BUILD/unaligned.apk"

# Compile Java sources (target Java 8 bytecode for Android 10 d8)
"$JAVAC" \
  --release 8 \
  -cp "$ANDROID_JAR" \
  -d "$BUILD/classes" \
  $(find "$DIR/src" -name "*.java") \
  $(find "$BUILD/gen" -name "*.java" 2>/dev/null || true)

# Dex with d8
"$BT/d8" \
  --min-api 28 \
  --lib "$ANDROID_JAR" \
  --output "$BUILD/dex" \
  $(find "$BUILD/classes" -name "*.class")

# Pack classes.dex into APK
(cd "$BUILD/dex" && zip -q "$BUILD/unaligned.apk" classes.dex)

# Align & sign
"$BT/zipalign" -f 4 "$BUILD/unaligned.apk" "$BUILD/aligned.apk"
"$BT/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-pass pass:android \
  --key-pass pass:android \
  --out "$BUILD/portal-stereo.apk" \
  "$BUILD/aligned.apk"

"$BT/apksigner" verify "$BUILD/portal-stereo.apk"
ls -lh "$BUILD/portal-stereo.apk"
