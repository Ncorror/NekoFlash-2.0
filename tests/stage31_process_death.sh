#!/usr/bin/env bash
# Host-driven, unrooted Android emulator regression. Uses two real force-stops of the *preview*
# test process after durable evidence barriers. Seed must still be alive when it is killed.
set -euo pipefail
pkg=${1:?pass experimental package}
[[ "$pkg" == ru.forum.adbfastboottool.dev.engine ]] || { echo 'Refusing non-preview target' >&2; exit 2; }
qemu=$(adb shell getprop ro.kernel.qemu | tr -d '\r')
[[ "$qemu" == 1 || "$(adb shell getprop ro.boot.qemu | tr -d '\r')" == 1 ]] || { echo 'Emulator required' >&2; exit 2; }
adb shell run-as "$pkg" id >/dev/null
runner="$pkg.test/ru.forum.adbfastboottool.NekoFlashAndroidTestRunner"
method='ru.forum.adbfastboottool.Stage31RecoveryAndroidTest#safPipeAndCrashRecovery'
output=android-stage31-death
mkdir -p "$output"
# Fresh namespace, so a failed run or a prior retry cannot satisfy a new barrier.
tag=$(python3 -c 'import uuid; print(uuid.uuid4().hex)')
seed_client=
cleanup() { if [[ -n "$seed_client" ]]; then kill "$seed_client" 2>/dev/null || true; fi; }
trap cleanup EXIT
for milestone in stream receipt; do
  marker="files/qa-stage31-$tag-$milestone/ready"
  args=(-e class "$method" -e stage31Case "$milestone" -e stage31Run "$tag")
  timeout 180 adb shell am instrument -w -r "${args[@]}" -e stage31Phase seed "$runner" > "$output/$milestone-seed.txt" 2>&1 &
  seed_client=$!
  pid=
  for ((i=0; i<180; ++i)); do
    if ! kill -0 "$seed_client" 2>/dev/null; then cat "$output/$milestone-seed.txt"; echo 'Seed returned before external kill' >&2; exit 1; fi
    if candidate=$(adb exec-out run-as "$pkg" cat "$marker" 2>/dev/null) && [[ "$candidate" =~ ^[0-9]+$ ]]; then pid=$candidate; break; fi
    sleep .5
  done
  [[ -n "$pid" ]] || { cat "$output/$milestone-seed.txt"; echo 'Timed out before durable barrier' >&2; exit 1; }
  alive=$(adb shell pidof "$pkg" | tr -d '\r')
  [[ " $alive " == *" $pid "* ]] || { echo "Target PID mismatch at $milestone: $pid vs $alive" >&2; exit 1; }
  adb shell am force-stop "$pkg"
  # A normal instrumentation finish is NOT a death test.
  wait "$seed_client" || true
  seed_client=
  if grep -Eq 'OK \([0-9]+ tests?\)' "$output/$milestone-seed.txt"; then echo 'Seed completed instead of dying' >&2; exit 1; fi
  remaining=$(adb shell pidof "$pkg" | tr -d '\r' || true)
  [[ " $remaining " != *" $pid "* ]] || { echo 'Original process still alive' >&2; exit 1; }
  timeout 120 adb shell am instrument -w -r "${args[@]}" -e stage31Phase verify "$runner" > "$output/$milestone-verify.txt"
  cat "$output/$milestone-verify.txt"
  grep -Fq 'OK (1 test)' "$output/$milestone-verify.txt"
  if grep -Eq 'FAILURES|INSTRUMENTATION_FAILED|Process crashed' "$output/$milestone-verify.txt"; then exit 1; fi
  echo "PASS: real Android process $pid killed at $milestone; receipt and history checked in new process"
done
