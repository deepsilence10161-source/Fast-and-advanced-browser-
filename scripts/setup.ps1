$ErrorActionPreference = "Stop"
Set-Location (Join-Path $PSScriptRoot "..")
python -m venv .venv
& .venv\Scripts\python.exe -m pip install --upgrade pip
& .venv\Scripts\python.exe -m pip install -e '.[test]'
Write-Host "Next: generate independent secrets, set the two *_FILE variables, then run init and serve."
