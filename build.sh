#!/bin/bash
# Barq Flasher build script.
# Requires: JDK 17 (JAVA_HOME) and Android SDK (ANDROID_SDK or ANDROID_HOME)
# with build-tools and platform android-34. Binary assets (libs/*.jar,
# assets/ventoy/*, launcher icons) are fetched separately — see README.
set -e
PROJ="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK:-$ANDROID_HOME}"
if [ -z "$SDK" ]; then echo "Set ANDROID_SDK to your Android SDK path"; exit 1; fi
BT="$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
OUT="$PROJ/out"
BUILD="$PROJ/build"
rm -rf "$BUILD"
mkdir -p "$BUILD/classes" "$BUILD/dex" "$OUT"

# 1) Resources + manifest
"$BT/aapt2" compile --dir "$PROJ/res" -o "$BUILD/res.zip"
"$BT/aapt2" link -o "$BUILD/app-unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$PROJ/AndroidManifest.xml" \
  --min-sdk-version 26 --target-sdk-version 34 \
  --version-code 15 --version-name 1.5.3 \
  --java "$BUILD/gen" \
  -A "$PROJ/assets" \
  "$BUILD/res.zip"

# 2) Compile Java (app + bundled open-source decompression libs)
find "$PROJ/src" "$BUILD/gen" -name '*.java' > "$BUILD/sources.txt"
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
  -cp "$PROJ/libs/commons-compress.jar:$PROJ/libs/xz.jar" \
  -d "$BUILD/classes" @"$BUILD/sources.txt"

# 3) Dex (strip unused commons-compress packages first)
mkdir -p "$BUILD/libclasses"
cd "$BUILD/libclasses"
jar xf "$PROJ/libs/commons-compress.jar"
jar xf "$PROJ/libs/xz.jar"
# TAR relies on ZIP filename codecs. LZ4 needs the shared LZ77 input classes.
rm -rf org/apache/commons/compress/archivers/{ar,arj,cpio,dump,jar,sevenz} \
       org/apache/commons/compress/compressors/{deflate,deflate64,gzip,pack200,snappy,zstandard} \
       org/apache/commons/compress/harmony \
       META-INF module-info.class
cd "$PROJ"
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output "$BUILD/dex" \
  $(find "$BUILD/classes" "$BUILD/libclasses" -name '*.class')

# 4) Package, align, sign with a local debug key (generated once, never commit)
cd "$BUILD/dex" && zip -q "$BUILD/app-unsigned.apk" classes*.dex && cd "$PROJ"
"$BT/zipalign" -f 4 "$BUILD/app-unsigned.apk" "$BUILD/app-aligned.apk"

KEYSTORE="$PROJ/debug.keystore"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -keystore "$KEYSTORE" -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Barq Flasher, O=Personal, C=QA" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
  --out "$OUT/barq-flasher.apk" "$BUILD/app-aligned.apk"
"$BT/apksigner" verify --verbose "$OUT/barq-flasher.apk"
ls -lh "$OUT/barq-flasher.apk"
