"""Check CI runner orchestration without an Android emulator or real commands."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
RUNNER = ROOT / "android/qa/run_emulator_checks.sh"


class EmulatorRunnerTest(unittest.TestCase):
    def invoke(self, ui_code: int, isolation_code: int, relay_code: int):
        with tempfile.TemporaryDirectory() as td:
            bindir = Path(td) / "bin"
            bindir.mkdir()
            calls = Path(td) / "calls"
            commands = {
                "python3": '''#!/bin/sh
case "$1" in
  *emulator_ui_smoke.py) echo ui >> "$CALLS"; exit "$UI_CODE" ;;
  *emulator_relay_batch.py) echo relay >> "$CALLS"; exit "$RELAY_CODE" ;;
  *) exit 99 ;;
esac
''',
                "adb": '''#!/bin/sh
echo isolate >> "$CALLS"
exit "$ISOLATION_CODE"
''',
                "find": "#!/bin/sh\necho dummy-benchmark.apk\n",
            }
            for name, contents in commands.items():
                path = bindir / name
                path.write_text(contents, encoding="utf-8")
                path.chmod(0o755)
            env = os.environ.copy()
            env.update(PATH=str(bindir) + os.pathsep + env.get("PATH", ""), RUNNER_TEMP=td,
                       CALLS=str(calls), UI_CODE=str(ui_code), ISOLATION_CODE=str(isolation_code),
                       RELAY_CODE=str(relay_code))
            result = subprocess.run(["bash", str(RUNNER)], cwd=ROOT, env=env, capture_output=True, text=True, timeout=10)
            return result.returncode, calls.read_text(encoding="utf-8").splitlines()

    def test_runner_collects_both_tests_and_propagates_each_failure(self):
        for ui, isolation, relay, expected in [(0, 0, 0, 0), (7, 0, 0, 1), (0, 8, 0, 1), (0, 0, 9, 1)]:
            with self.subTest(ui=ui, isolation=isolation, relay=relay):
                code, calls = self.invoke(ui, isolation, relay)
                self.assertEqual(expected, code)
                self.assertEqual(["ui", "isolate", "relay"], calls)


if __name__ == "__main__":
    unittest.main()
