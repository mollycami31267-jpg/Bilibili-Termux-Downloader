#!/usr/bin/env bash
# Manual APK build without Gradle network access.
#
# Why this exists: in the sandbox where this APK was first built, Java
# processes were not allowed any TCP connections, so Gradle could not
# download plugins/dependencies. This script downloads the same public
# dependencies with curl and packages the APK with aapt2 + kotlinc + d8 +
# zipalign + apksigner. The normal Gradle build (./gradlew assembleDebug)
# and the GitHub Actions workflow remain the primary build paths.
#
# Requirements: JDK 17 (JAVA_HOME), Android SDK with platform 35 and
# build-tools 35.0.0 (ANDROID_HOME), curl, unzip, zip.
# Output: build/manual/BiliDownloader-debug.apk
set -euo pipefail

cd "$(dirname "$0")"
: "${JAVA_HOME:?set JAVA_HOME to a JDK 17}"
: "${ANDROID_HOME:?set ANDROID_HOME to the Android SDK}"
export PATH="$JAVA_HOME/bin:$PATH"

BT="$ANDROID_HOME/build-tools/35.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-35/android.jar"
WORK="build/manual"
DEPS="$WORK/deps"
mkdir -p "$WORK" "$DEPS"

MAVEN="https://repo.maven.apache.org/maven2"
dl() { # dl <url> <file>
  if [ ! -s "$DEPS/$2" ]; then
    echo "Downloading $2"
    curl -fsSL --retry 3 -o "$DEPS/$2" "$1"
  fi
}

YTDL=0.18.1
dl "$MAVEN/io/github/junkfood02/youtubedl-android/library/$YTDL/library-$YTDL.aar" library.aar
dl "$MAVEN/io/github/junkfood02/youtubedl-android/ffmpeg/$YTDL/ffmpeg-$YTDL.aar" ffmpeg.aar
dl "$MAVEN/io/github/junkfood02/youtubedl-android/common/$YTDL/common-$YTDL.aar" common.aar
dl "$MAVEN/com/fasterxml/jackson/core/jackson-databind/2.11.1/jackson-databind-2.11.1.jar" jackson-databind.jar
dl "$MAVEN/com/fasterxml/jackson/core/jackson-core/2.11.1/jackson-core-2.11.1.jar" jackson-core.jar
dl "$MAVEN/com/fasterxml/jackson/core/jackson-annotations/2.11.1/jackson-annotations-2.11.1.jar" jackson-annotations.jar
dl "$MAVEN/commons-io/commons-io/2.5/commons-io-2.5.jar" commons-io.jar
dl "$MAVEN/org/apache/commons/commons-compress/1.12/commons-compress-1.12.jar" commons-compress.jar
dl "$MAVEN/org/jetbrains/kotlin/kotlin-stdlib/1.9.23/kotlin-stdlib-1.9.23.jar" kotlin-stdlib.jar
dl "$MAVEN/org/jetbrains/kotlin/kotlin-compiler-embeddable/1.9.23/kotlin-compiler-embeddable-1.9.23.jar" kotlin-compiler.jar
dl "$MAVEN/org/jetbrains/intellij/deps/trove4j/1.0.20200330/trove4j-1.0.20200330.jar" trove4j.jar
dl "$MAVEN/org/jetbrains/annotations/24.0.1/annotations-24.0.1.jar" annotations.jar
dl "$MAVEN/com/google/zxing/core/3.5.3/core-3.5.3.jar" zxing-core.jar

rm -rf "$WORK/aar" "$WORK/compiled" "$WORK/gen" "$WORK/classes" "$WORK/dex" "$WORK/staging"
mkdir -p "$WORK/aar" "$WORK/compiled" "$WORK/gen" "$WORK/classes" "$WORK/dex" "$WORK/staging/lib/arm64-v8a"
for a in library ffmpeg common; do
  mkdir -p "$WORK/aar/$a"
  unzip -q -o "$DEPS/$a.aar" -d "$WORK/aar/$a"
done
cp "$WORK/aar/library/jni/arm64-v8a/"*.so "$WORK/staging/lib/arm64-v8a/"
cp "$WORK/aar/ffmpeg/jni/arm64-v8a/"*.so "$WORK/staging/lib/arm64-v8a/"

# --- resources -------------------------------------------------------------
# Library resources: only res/raw/ytdlp is needed (its values.xml would
# clash with the app's app_name).
mkdir -p "$WORK/libres/raw"
cp "$WORK/aar/library/res/raw/ytdlp" "$WORK/libres/raw/ytdlp"

"$BT/aapt2" compile --dir app/src/main/res -o "$WORK/compiled/app.zip"
"$BT/aapt2" compile --dir "$WORK/libres" -o "$WORK/compiled/lib.zip"

# aapt2 needs a package attribute; AGP normally injects it from namespace.
sed 's|<manifest |<manifest package="com.dayue.bilidownloader" |' \
  app/src/main/AndroidManifest.xml > "$WORK/AndroidManifest.xml"

"$BT/aapt2" link \
  -o "$WORK/unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$WORK/AndroidManifest.xml" \
  --java "$WORK/gen" \
  --extra-packages com.yausername.youtubedl_android:com.yausername.ffmpeg:com.yausername.youtubedl_common \
  --min-sdk-version 26 \
  --target-sdk-version 35 \
  --version-code 4 \
  --version-name 1.3 \
  "$WORK/compiled/app.zip" "$WORK/compiled/lib.zip"

# --- compile ---------------------------------------------------------------
find "$WORK/gen" -name 'R.java' > "$WORK/r-sources.txt"
javac -cp "$ANDROID_JAR" -d "$WORK/classes" @"$WORK/r-sources.txt"

CP="$ANDROID_JAR:$WORK/aar/library/classes.jar:$WORK/aar/ffmpeg/classes.jar:$WORK/aar/common/classes.jar:$DEPS/kotlin-stdlib.jar:$DEPS/zxing-core.jar:$WORK/classes"
java -Xmx1024m \
  -cp "$DEPS/kotlin-compiler.jar:$DEPS/trove4j.jar:$DEPS/annotations.jar:$DEPS/kotlin-stdlib.jar" \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath "$CP" \
  -jvm-target 17 \
  -no-stdlib \
  -d "$WORK/classes" \
  app/src/main/java/com/dayue/bilidownloader/MainActivity.kt

# --- dex -------------------------------------------------------------------
jar cf "$WORK/app-classes.jar" -C "$WORK/classes" .
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output "$WORK/dex" \
  "$WORK/app-classes.jar" \
  "$WORK/aar/library/classes.jar" \
  "$WORK/aar/ffmpeg/classes.jar" \
  "$WORK/aar/common/classes.jar" \
  "$DEPS/jackson-databind.jar" \
  "$DEPS/jackson-core.jar" \
  "$DEPS/jackson-annotations.jar" \
  "$DEPS/commons-io.jar" \
  "$DEPS/commons-compress.jar" \
  "$DEPS/kotlin-stdlib.jar" \
  "$DEPS/zxing-core.jar"

# --- package, align, sign ---------------------------------------------------
cp "$WORK/dex/classes.dex" "$WORK/staging/classes.dex"
cp "$WORK/unsigned.apk" "$WORK/packaged.apk"
(cd "$WORK/staging" && zip -q -r ../packaged.apk classes.dex lib)
"$BT/zipalign" -p -f 4 "$WORK/packaged.apk" "$WORK/aligned.apk"

# Prefer the fixed keystore so successive builds upgrade in place on the
# user's phone (v1.1 was signed with ~/workspace/tools/bili-debug.keystore).
KEYSTORE="${BILI_KEYSTORE:-$HOME/workspace/tools/bili-debug.keystore}"
if [ ! -s "$KEYSTORE" ]; then
  KEYSTORE="$WORK/debug.keystore"
  if [ ! -s "$KEYSTORE" ]; then
    keytool -genkeypair -keystore "$KEYSTORE" \
      -storepass android -keypass android \
      -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
      -dname "CN=Android Debug,O=Android,C=US" > /dev/null 2>&1
  fi
fi
echo "Signing with: $KEYSTORE"
"$BT/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-pass pass:android --key-pass pass:android \
  --out "$WORK/BiliDownloader-debug.apk" \
  "$WORK/aligned.apk"
"$BT/apksigner" verify --verbose "$WORK/BiliDownloader-debug.apk"
echo "Built: $WORK/BiliDownloader-debug.apk"
ls -lh "$WORK/BiliDownloader-debug.apk"
