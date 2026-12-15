#!/usr/bin/env bash
# Runs ONLY on a throwaway CI emulator. Never hide a failure from either test.
set -u
ui_status=0
python3 android/qa/emulator_ui_smoke.py --release-like \
    --apk android/qa/apk/gf-release-like-ci.apk \
    --previous-apk android/qa/previous/app-debug.apk \
    --debug-apk android/qa/debug/app-debug.apk || ui_status=$?
# Prevent the UI-test app from sharing a listener with the benchmark app.
isolate_status=0
adb shell am force-stop com.gfbrowser || isolate_status=$?
benchmark_apk=$(find android/qa/bench-apk -name '*.apk' -print -quit)
relay_status=0
python3 android/qa/emulator_relay_batch.py --apk "$benchmark_apk" \
    --cert "$RUNNER_TEMP/gf-ci-loopback/cert.pem" \
    --key "$RUNNER_TEMP/gf-ci-loopback/key.pem" || relay_status=$?
printf 'CI test exits: ui=%s isolate=%s relay=%s\n' "$ui_status" "$isolate_status" "$relay_status"
if [ "$ui_status" -ne 0 ] || [ "$isolate_status" -ne 0 ] || [ "$relay_status" -ne 0 ]; then
    exit 1
fi
