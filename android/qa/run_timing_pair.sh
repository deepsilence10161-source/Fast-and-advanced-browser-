#!/usr/bin/env bash
# CI-only paired control: two separately named, non-debuggable test packages.
# Never install debug APKs, touch a phone, uninstall, or clear app data.
set -u
: "${GITHUB_WORKSPACE:?}" "${GF_DIAGNOSTIC_APK:?}" "${GF_CONTROL_APK:?}" "${RUNNER_TEMP:?}"
cd "$GITHUB_WORKSPACE" || exit 1

# Validate both APKs and the sole emulator before any install or app action.
python3 - "$GF_DIAGNOSTIC_APK" "$GF_CONTROL_APK" <<'PY' || exit 1
import sys
from pathlib import Path
sys.path.insert(0, 'android/qa')
from emulator_relay_batch import require_disposable_ci_emulator
require_disposable_ci_emulator(Path(sys.argv[1]), 'com.gfbrowser.cibench')
require_disposable_ci_emulator(Path(sys.argv[2]), 'com.gfbrowser.cicontrol')
PY

trace_status=0
python3 android/qa/emulator_relay_batch.py --apk "$GF_DIAGNOSTIC_APK" \
  --cert "$RUNNER_TEMP/gf-diag-tls/cert.pem" --key "$RUNNER_TEMP/gf-diag-tls/key.pem" || trace_status=$?

# The two test packages cannot share their local listener; stop only the
# diagnostic package on this ephemeral emulator, without removing its data.
adb -e shell am force-stop com.gfbrowser.cibench || exit 1
python3 - "$GF_CONTROL_APK" <<'PY' || exit 1
import sys
from pathlib import Path
sys.path.insert(0, 'android/qa')
from emulator_relay_batch import require_disposable_ci_emulator
require_disposable_ci_emulator(Path(sys.argv[1]), 'com.gfbrowser.cicontrol')
PY

control_status=0
(
  cd "$GITHUB_WORKSPACE/baseline-control" || exit 1
  python3 android/qa/emulator_relay_batch.py --apk "$GF_CONTROL_APK" \
    --cert "$RUNNER_TEMP/gf-diag-tls/cert.pem" --key "$RUNNER_TEMP/gf-diag-tls/key.pem"
) || control_status=$?
printf 'Diagnostic pair exits: trace=%s control=%s\n' "$trace_status" "$control_status"
if [ "$trace_status" -ne 0 ] || [ "$control_status" -ne 0 ]; then exit 1; fi
