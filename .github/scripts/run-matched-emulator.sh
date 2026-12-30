#!/usr/bin/env bash
set -euo pipefail
out="${MATCHED_OUT:-$RUNNER_TEMP/matched-evidence}"
mkdir -p "$out"
test -e /dev/kvm || { echo "::error::No KVM; no benchmark measurement"; exit 1; }
sudo chown "$(id -u):$(id -g)" /dev/kvm
sdk="$ANDROID_HOME/cmdline-tools/latest/bin"
adb="$ANDROID_HOME/platform-tools/adb"
image="system-images;android-35;google_apis;x86_64"
"$sdk/sdkmanager" --install emulator "$image"
export ANDROID_USER_HOME="$RUNNER_TEMP/minidaw-matched-user"
export ANDROID_EMULATOR_HOME="$ANDROID_USER_HOME"
export ANDROID_AVD_HOME="$ANDROID_USER_HOME/avd"
avd="minidaw_matched"
avd_dir="$ANDROID_AVD_HOME/$avd.avd"
mkdir -p "$ANDROID_AVD_HOME"
printf 'no\n' | "$sdk/avdmanager" create avd --force -n "$avd" -k "$image" -p "$avd_dir" -d pixel_4
test -s "$avd_dir/config.ini"
printf 'avd.ini.encoding=UTF-8\npath=%s\npath.rel=avd/%s.avd\ntarget=android-35\n' "$avd_dir" "$avd" > "$ANDROID_AVD_HOME/$avd.ini"
"$ANDROID_HOME/emulator/emulator" -list-avds | grep -Fx "$avd"
if ! command -v pulseaudio >/dev/null || ! command -v pactl >/dev/null; then
  sudo apt-get -qq update
  sudo DEBIAN_FRONTEND=noninteractive apt-get -qq install -y pulseaudio pulseaudio-utils
fi
pulseaudio --start --exit-idle-time=-1
pactl load-module module-null-sink sink_name=minidaw_matched >/dev/null
pactl set-default-sink minidaw_matched
export ANDROID_SERIAL=emulator-5554
"$ANDROID_HOME/emulator/emulator" -accel-check
"$ANDROID_HOME/emulator/emulator" -avd "$avd" -port 5554 -accel on -no-window -no-boot-anim -no-snapshot -gpu swiftshader -cores 2 -memory 2048 -skin 1080x1920 > "$out/emulator.txt" 2>&1 &
emulator_pid=$!
collect() {
  if [[ "$(timeout -k 2 4 "$adb" get-state 2>/dev/null || :)" == device ]]; then
    timeout -k 2 8 "$adb" logcat -d -b crash -v brief > "$out/crashes.txt" 2>&1 || true
    timeout -k 2 8 "$adb" logcat -d -b events -s am_anr:I > "$out/anrs.txt" 2>&1 || true
    timeout -k 2 6 "$adb" emu kill >/dev/null 2>&1 || true
  fi
  kill "$emulator_pid" 2>/dev/null || true
}
trap collect EXIT
deadline=$((SECONDS + 240))
booted=0
while (( SECONDS < deadline )); do
  kill -0 "$emulator_pid" 2>/dev/null
  if [[ "$(timeout -k 1 3 "$adb" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || :)" == 1 ]]; then
    booted=1; break
  fi
  sleep 2
done
[[ "$booted" == 1 ]]
"$adb" shell input keyevent 82
"$adb" shell wm size 1080x1920
"$adb" shell wm density 420
"$adb" shell settings put system accelerometer_rotation 0
"$adb" shell settings put system user_rotation 1
"$adb" shell settings put secure immersive_mode_confirmations confirmed
for scale in window_animation_scale transition_animation_scale animator_duration_scale; do
  "$adb" shell settings put global "$scale" 0
done
python3 "${MATCHED_HARNESS:-.github/scripts/benchmark-optimized.py}" "$adb" \
  "$RUNNER_TEMP/matched-baseline/app-performance.apk" \
  "$RUNNER_TEMP/matched-candidate/app-performance.apk" "$out"
timeout -k 2 12 "$adb" logcat -d -b events -s am_anr:I > "$out/anrs.txt"
if grep -Eq 'am_anr[[:space:]]*:[[:space:]]*\[[0-9]+,[[:space:]]*[0-9]+,[[:space:]]*game\.papiano\.midieditor([.][A-Za-z0-9_]+)*(:[A-Za-z0-9_]+)?[[:space:]]*,' "$out/anrs.txt"; then
  echo "::error::MiniDAW process ANR in matched benchmark"
  exit 1
fi
