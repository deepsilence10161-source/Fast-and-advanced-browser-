# Testing

## Fast checks

```bash
pip install -e '.[test]'
ruff check src tests
pytest -m 'not browser'
python scripts/secret_scan.py
```

## Real Chromium E2E

```bash
playwright install --with-deps chromium
pytest -m browser -v
```

The browser suite launches real Chromium with a temporary custom profile and runs an actual Uvicorn HTTP listener. It verifies bearer authentication, navigation and input, screenshots, DOM/accessibility snapshots, upload containment, managed downloads, media download, network redaction/HAR, traces, manual-intervention detection, detach-without-stop, reconnect, browser restart persistence, cookies, localStorage, IndexedDB, encrypted backup/restore and tamper rejection in the unit suite.

CI uploads the JUnit report and sanitized benchmark output. The hosted Ubuntu runner cannot provide a usable Chrome sandbox, so only that ephemeral CI job sets `AGENT_BROWSER_NO_SANDBOX=true`; local and production defaults keep the sandbox enabled. Temporary profiles are deleted by the test runner only after Chrome has stopped.

## Manual acceptance on the user's real PC

The sandbox cannot prove a visible GPU-backed desktop, residential network, Tailscale path or a third-party account session. Before production use:

1. Start headful Chrome with `agent-browser launch gf-main`; confirm `chrome://version` shows the dedicated profile path.
2. Log in manually in `gf-instagram`; detach the API and confirm the window and tabs remain open.
3. Stop and relaunch only that profile; confirm the account session and expected tabs return.
4. Confirm `chrome://settings/performance` has Memory Saver disabled or essential sites in “Always keep these sites active”. There is no reliable cross-version command-line guarantee against tab discarding.
5. Connect through Tailscale from the agent machine; verify raw CDP ports are unreachable and the API requires its bearer token.
6. Test a permitted upload/download and an owned media file. Confirm artifact permissions and content.
7. Run a screenshot benchmark on the target hardware. Treat 200 ms as a measurement goal, not a portable guarantee.
8. Create, verify and restore an encrypted backup into a disposable profile before trusting nightly backups.
9. Test tunnel loss: the client must exhaust bounded retries with a safe error while local Chrome remains alive.
10. Review site terms and manually handle any CAPTCHA/checkpoint. No bot-detection acceptance claim is made.

## Performance comparison

Use `scripts/benchmark.py` against a local test page. Compare cold Chrome launch plus navigation with warm attach plus the same operation, using identical hardware, profile state and page. Report median, p95, sample count and environment; do not extrapolate a fixed “100x” claim.
