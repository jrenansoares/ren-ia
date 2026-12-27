#!/usr/bin/env bash
# Emulator session for Ren on GitHub Actions (x86_64, KVM).
# Manual install + instrumentation (not connectedAndroidTest) so evidence
# files survive: connectedAndroidTest uninstalls the app and wipes the
# external files dir where screenshots/dumps live.
# Each test class runs on a fresh install state (pm clear between classes)
# and its evidence is pulled into its own ordered folder.
set -u

PKG="br.com.projetoia.app.debug"
TEST_PKG="br.com.projetoia.app.debug.test"
RUNNER="androidx.test.runner.AndroidJUnitRunner"
APP_APK=$(ls app/build/outputs/apk/github/debug/*.apk | head -1)
TEST_APK=$(ls app/build/outputs/apk/androidTest/github/debug/*.apk | head -1)
echo "APP_APK=$APP_APK TEST_APK=$TEST_APK"

adb wait-for-device
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0

mkdir -p emulator-evidencia
adb logcat -c || true
adb logcat -v time > emulator-evidencia/99-logcat-completo.txt &
LOGCAT_PID=$!

adb install -r -t "$APP_APK"
adb install -r -t "$TEST_APK"
# App in pt-BR so evidence reads in Renan's language (API 33+).
adb shell cmd locale set-app-locales "$PKG" --locales pt-BR || true

run_class() {
  local class="$1" dest="$2"
  adb shell pm clear "$PKG" >/dev/null || true
  adb shell cmd locale set-app-locales "$PKG" --locales pt-BR || true
  echo "=== $class ==="
  adb shell am instrument -w -r -e class "$class" "$TEST_PKG/$RUNNER" \
    | tee "emulator-evidencia/${dest}-resultado.txt"
  local code=${PIPESTATUS[0]}
  mkdir -p "emulator-evidencia/$dest"
  adb pull "/sdcard/Android/data/$PKG/files/emulator-evidencia/." \
    "emulator-evidencia/$dest/" || true
  adb pull "/sdcard/Android/data/$PKG/files/emulator-screenshots/." \
    "emulator-evidencia/$dest/" || true
  # am instrument exits 0 even on test failure; the result stream decides.
  if grep -qE 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed' \
      "emulator-evidencia/${dest}-resultado.txt"; then
    return 1
  fi
  return "$code"
}

SMOKE=0
EXPLORATORY=0
run_class "br.com.projetoia.app.emulator.RenEmulatorSmokeTest" "smoke" || SMOKE=1
run_class "br.com.projetoia.app.emulator.RenExploratorySessionTest" "exploratorio" || EXPLORATORY=1

kill "$LOGCAT_PID" 2>/dev/null || true
grep -E 'RenEmulatorSmoke|RenExploratory|AndroidRuntime|projetoia' \
  emulator-evidencia/99-logcat-completo.txt \
  > emulator-evidencia/98-logcat-app.txt || true
find emulator-evidencia -type f | sort

echo "smoke_exit=$SMOKE exploratory_exit=$EXPLORATORY"
# Smoke is the gate. Exploratory records evidence; its failure is reported
# in the artifact but does not mask the smoke verdict.
exit "$SMOKE"
