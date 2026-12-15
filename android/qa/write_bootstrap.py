#!/usr/bin/env python3
"""Create a signed bootstrap document from private files; never print values."""
import argparse
import hashlib
import hmac
import json
import os
import time
from pathlib import Path
from urllib.parse import urlsplit


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--key-file', required=True, type=Path)
    parser.add_argument('--url-file', required=True, type=Path)
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    key = args.key_file.read_text(encoding='utf-8').strip()
    url = args.url_file.read_text(encoding='utf-8').strip()
    parsed = urlsplit(url)
    if not key or parsed.scheme.lower() != 'wss' or not parsed.hostname or parsed.username or parsed.password or parsed.fragment:
        raise SystemExit('Invalid private input; values were not displayed.')
    ts = int(time.time() * 1000)
    payload = f'bootstrap|{ts}|relay_url|{url}'.encode('utf-8')
    sig = hmac.new(key.encode('utf-8'), payload, hashlib.sha256).hexdigest()
    data = json.dumps({'url': url, 'ts': ts, 'sig': sig}, separators=(',', ':'))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    fd = os.open(str(args.output), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, 'w', encoding='utf-8') as out:
        out.write(data + '\n')
    print('Signed bootstrap file created with restricted permissions; contents not displayed.')


if __name__ == '__main__':
    main()
