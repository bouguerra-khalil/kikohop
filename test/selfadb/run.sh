#!/bin/bash
# Builds and runs the self-ADB test harness. Usage:
#   test/selfadb/run.sh vectors                 # on the Mac JVM
#   test/selfadb/run.sh connect HOST PORT ~/.android/adbkey ['shell:...']   # Mac JVM, existing paired key
#   test/selfadb/run.sh tv server PORT CODE     # on the TV via app_process (ANDROID_SERIAL set)
#   test/selfadb/run.sh tv selfpair CODE
set -euo pipefail
cd "$(dirname "$0")/../.."
SDK=/opt/homebrew/share/android-commandlinetools
JAR=$SDK/platforms/android-34/android.jar
OUT=/tmp/selfadb-test; rm -rf $OUT; mkdir -p $OUT/classes
SRC="app/src/local/yt2st/Spake2.java app/src/local/yt2st/AdbKey.java app/src/local/yt2st/AdbPairing.java app/src/local/yt2st/AdbConnection.java test/selfadb/SelfAdbTest.java"
if [ "$1" = tv ]; then
  shift
  javac -nowarn -source 11 -target 11 -cp $JAR -d $OUT/classes $SRC 2>&1 | grep -v "bootstrap\|warning" || true
  $SDK/build-tools/35.0.0/d8 --min-api 26 --lib $JAR --output $OUT $(find $OUT/classes -name '*.class')
  adb push -q $OUT/classes.dex /data/local/tmp/selfadb-test.dex
  adb shell "CLASSPATH=/data/local/tmp/selfadb-test.dex app_process /system/bin local.yt2st.SelfAdbTest $*; rm -f /data/local/tmp/selfadb-test.dex"
else
  javac -nowarn -cp $JAR -d $OUT/classes $SRC 2>&1 | grep -v "bootstrap\|warning" || true
  java -cp $OUT/classes local.yt2st.SelfAdbTest "$@"
fi
