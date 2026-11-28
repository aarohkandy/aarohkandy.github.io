#!/bin/bash
# Builds the ant-cam phone app with the plain Android SDK tools: no Gradle, no libraries.
#   bash _antcam/build.sh            ->  _antcam/out/antcam.apk
#   bash _antcam/build.sh install    ->  also installs it on the USB-connected phone and opens it
# Needs Java 11+, build-tools 33.0.2 and platforms/android-33 under $ANDROID_HOME (default ~/Library/Android/sdk).
set -euo pipefail
cd "$(dirname "$0")"
SDK=${ANDROID_HOME:-$HOME/Library/Android/sdk}
BT=$SDK/build-tools/33.0.2 JAR=$SDK/platforms/android-33/android.jar KS=$HOME/.android/debug.keystore

java src/ant/cam/Pure.java                                    # self-check the request parsing and focus maths
rm -rf out && mkdir -p out/classes
# Compile against android.jar alone, so only APIs the phone actually has are visible (plus the stubs lambdas need).
javac -source 8 -target 8 -bootclasspath "$JAR" -cp "$BT/core-lambda-stubs.jar" -Xlint:-options -d out/classes src/ant/cam/*.java
"$BT/d8" --min-api 26 --lib "$JAR" --output out out/classes/ant/cam/*.class
"$BT/aapt2" link -o out/unsigned.apk -I "$JAR" --manifest AndroidManifest.xml
(cd out && zip -q unsigned.apk classes.dex)
"$BT/zipalign" -f 4 out/unsigned.apk out/aligned.apk
[ -f "$KS" ] || { mkdir -p "$(dirname "$KS")"; keytool -genkeypair -keystore "$KS" -storepass android -keypass android \
  -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"; }
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --out out/antcam.apk out/aligned.apk
echo "built _antcam/out/antcam.apk"
if [ "${1:-}" = install ]; then
  adb install -r out/antcam.apk
  adb shell am start -n ant.cam/.Main
fi
