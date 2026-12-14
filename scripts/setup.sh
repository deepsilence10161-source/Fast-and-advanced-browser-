#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
python3 -m venv .venv
.venv/bin/python -m pip install --upgrade pip
.venv/bin/python -m pip install -e '.[test]'
printf 'Next: generate secrets, set the two *_FILE variables, then run agent-browser init and serve.\n'
