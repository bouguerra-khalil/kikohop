#!/bin/bash
# Builds yt2st.apk without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner
set -euo pipefail
cd "$(dirname "$0")"
SDK=/opt/homebrew/share/android-commandlinetools
BT=$SDK/build-tools/35.0.0
JAR=$SDK/platforms/android-34/android.jar
rm -rf build && mkdir -p build/res build/gen build/classes
# Telemetry endpoint: kept out of git (Keychain service kikohop-telemetry, or env); empty = telemetry off.
TELEMETRY_URL=${KIKOHOP_TELEMETRY_URL:-$(security find-generic-password -s kikohop-telemetry -a url -w 2>/dev/null || true)}
TELEMETRY_KEY=${KIKOHOP_TELEMETRY_KEY:-$(security find-generic-password -s kikohop-telemetry -a ingest-key -w 2>/dev/null || true)}
mkdir -p build/gen/local/yt2st
cat > build/gen/local/yt2st/TelemetryConfig.java <<JAVA
package local.yt2st;
final class TelemetryConfig {
    static final String URL = "$TELEMETRY_URL";
    static final String KEY = "$TELEMETRY_KEY";
}
JAVA
$BT/aapt2 compile --dir res -o build/res/ && true
$BT/aapt2 link ${DEBUG:+--debug-mode} -I $JAR --manifest AndroidManifest.xml -o build/base.apk --java build/gen build/res/*.flat
javac -nowarn -XDstringConcat=inline -source 11 -target 11 -cp $JAR -d build/classes $(find src build/gen -name '*.java') 2>&1 | grep -v 'bootstrap class path\|^1 warning\|source value\|target value\|To suppress' || true
[ -f build/classes/local/yt2st/RedirectService.class ] || { echo "javac failed"; exit 1; }
$BT/d8 --min-api 26 --lib $JAR --output build $(find build/classes -name '*.class')
cp build/base.apk build/unsigned.apk
(cd build && zip -q unsigned.apk classes.dex)
$BT/zipalign -f 4 build/unsigned.apk build/aligned.apk
# Signing key lives outside the repo: default ../.keys/kikohop.jks next to the repo checkout.
# Override with KIKOHOP_KS / KIKOHOP_KS_PASS; otherwise the password is read from the
# macOS Keychain (service "kikohop-keystore").
KS=${KIKOHOP_KS:-../../.keys/kikohop.jks}
[ -f "$KS" ] || { echo "Keystore not found: $KS (set KIKOHOP_KS). Create one with keytool -genkeypair; a new key cannot update an installed APK."; exit 1; }
if [ -z "${KIKOHOP_KS_PASS:-}" ]; then
  KIKOHOP_KS_PASS=$(security find-generic-password -a "$USER" -s kikohop-keystore -w 2>/dev/null) \
    || { echo "Keystore password not set: export KIKOHOP_KS_PASS or add it to the Keychain (service kikohop-keystore)"; exit 1; }
fi
export KIKOHOP_KS_PASS
$BT/apksigner sign --ks "$KS" --ks-pass env:KIKOHOP_KS_PASS --out yt2st.apk build/aligned.apk
$BT/apksigner verify yt2st.apk && ls -la yt2st.apk
