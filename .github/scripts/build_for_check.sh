#!/usr/bin/env bash
# Builds the shrunk release for the emulator only and signs it with a key made up for this run.
set -euo pipefail
SDK="${ANDROID_HOME:-$ANDROID_SDK_ROOT}"
yes | "$SDK/cmdline-tools/latest/bin/sdkmanager" --licenses >/dev/null || true
chmod +x gradlew
for attempt in 1 2 3; do
  ./gradlew --no-daemon assembleRelease 2>&1 | tee build.log && break
  # The library servers sometimes refuse for a minute. Only that is tried again.
  { [ $attempt -lt 3 ] && grep -qE "Too Many Requests|status code 5|Could not (GET|download)" build.log; } || { grep -E '^e: |error:' build.log | head -60; exit 1; }
  sleep $((attempt * 60))
done
keytool -genkeypair -keystore "$RUNNER_TEMP/check.p12" -storetype PKCS12 -storepass android -alias check -keyalg RSA -keysize 2048 -validity 30 -dname "CN=Emulator check"
BT=$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)
"$BT/zipalign" -f -P 16 4 app/build/outputs/apk/release/app-release-unsigned.apk "$RUNNER_TEMP/aligned.apk"
"$BT/apksigner" sign --ks "$RUNNER_TEMP/check.p12" --ks-pass pass:android --out "$1" "$RUNNER_TEMP/aligned.apk"
