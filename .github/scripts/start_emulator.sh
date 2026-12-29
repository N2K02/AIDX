#!/usr/bin/env bash
# Starts an Android emulator on a GitHub machine and waits until it is ready.
set -euo pipefail
echo 'KERNEL=="kvm", GROUP="kvm", MODE="0666", OPTIONS+="static_node=kvm"' | sudo tee /etc/udev/rules.d/99-kvm4all.rules
sudo udevadm control --reload-rules && sudo udevadm trigger --name-match=kvm
SDK="${ANDROID_HOME:-$ANDROID_SDK_ROOT}"; TOOLS="$SDK/cmdline-tools/latest/bin"
yes | "$TOOLS/sdkmanager" --licenses >/dev/null || true
# Android 17 like the phone; Android 16 if its image can't be had.
IMAGE=$("$TOOLS/sdkmanager" --list 2>/dev/null | grep -oE 'system-images;android-37[^;|]*;google_apis;x86_64' | sort -V | tail -1 || true)
IMAGE=${IMAGE:-system-images;android-36;google_apis;x86_64}
echo "Using $IMAGE"
yes | "$TOOLS/sdkmanager" --install emulator platform-tools "$IMAGE" >/dev/null || true
export ANDROID_AVD_HOME="$HOME/.android/avd"; mkdir -p "$ANDROID_AVD_HOME"
echo no | "$TOOLS/avdmanager" create avd -n check -k "$IMAGE" -d pixel_7
sed -i '/^disk.dataPartition.size/d' "$ANDROID_AVD_HOME/check.avd/config.ini"
echo 'disk.dataPartition.size=4G' >> "$ANDROID_AVD_HOME/check.avd/config.ini"
echo "$SDK/platform-tools" >> "$GITHUB_PATH"
nohup "$SDK/emulator/emulator" -avd check -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect -memory 4096 -cores 4 > "$RUNNER_TEMP/emulator.log" 2>&1 &
ready=0; missing=0
for _ in $(seq 200); do
  if pgrep -f 'avd check' >/dev/null; then missing=0; else missing=$((missing + 1)); fi
  if [ $missing -ge 3 ]; then echo "::error::The emulator stopped"; break; fi
  if [ "$(timeout 10 "$SDK/platform-tools/adb" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; then ready=1; break; fi
  sleep 3
done
if [ $ready = 0 ]; then tail -60 "$RUNNER_TEMP/emulator.log"; exit 1; fi
"$SDK/platform-tools/adb" shell "settings put global window_animation_scale 0; settings put global transition_animation_scale 0; settings put secure immersive_mode_confirmations confirmed; input keyevent 82"
