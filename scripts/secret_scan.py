#!/usr/bin/env python3
from __future__ import annotations

import re
import subprocess
import sys
from pathlib import Path

PATTERNS = {
    "GitHub personal access token": re.compile(
        r"\b(?:github_pat_[A-Za-z0-9_]{20,}|gh[pousr]_[A-Za-z0-9]{30,})\b"
    ),
    "AWS access key": re.compile(r"\b(?:AKIA|ASIA)[A-Z0-9]{16}\b"),
    "private key": re.compile(r"-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----"),
    "Slack token": re.compile(r"\bxox[baprs]-[A-Za-z0-9-]{20,}\b"),
    "Google API key": re.compile(r"\bAIza[A-Za-z0-9_-]{35}\b"),
}
SKIP_SUFFIXES = {".png", ".jpg", ".jpeg", ".gif", ".zip", ".abb", ".pyc", ".pdf", ".gz"}


def candidates() -> list[Path]:
    result = subprocess.run(
        ["git", "ls-files", "--cached", "--others", "--exclude-standard"],
        check=True,
        capture_output=True,
        text=True,
    )
    return [Path(line) for line in result.stdout.splitlines() if line]


def main() -> int:
    findings = []
    for path in candidates():
        if (
            path.suffix.lower() in SKIP_SUFFIXES
            or not path.is_file()
            or path.stat().st_size > 2_000_000
        ):
            continue
        try:
            lines = path.read_text(encoding="utf-8").splitlines()
        except UnicodeDecodeError:
            continue
        for number, line in enumerate(lines, 1):
            for name, pattern in PATTERNS.items():
                if pattern.search(line):
                    findings.append(f"{path}:{number}: {name}")
    if findings:
        print("Potential secrets detected (values intentionally hidden):")
        print("\n".join(findings))
        return 1
    print(f"Secret scan passed: {len(candidates())} candidate files, no high-confidence secrets.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
