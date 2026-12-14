#!/usr/bin/env python3
from __future__ import annotations

import argparse
import asyncio
import json
import statistics
import tempfile
import time
from dataclasses import replace
from pathlib import Path

from agent_browser.config import Settings
from agent_browser.service import BrowserService


def percentile(values: list[float], fraction: float) -> float:
    ordered = sorted(values)
    position = (len(ordered) - 1) * fraction
    lower = int(position)
    upper = min(lower + 1, len(ordered) - 1)
    weight = position - lower
    return ordered[lower] * (1 - weight) + ordered[upper] * weight


async def run(args: argparse.Namespace) -> dict:
    base = Settings.from_env()
    with tempfile.TemporaryDirectory(prefix="agent-browser-benchmark-") as temporary:
        settings = replace(base, data_dir=Path(temporary), api_token=None, backup_key=None)
        service = BrowserService(settings)
        service.registry.create("benchmark")
        started = time.perf_counter()
        await service.launch("benchmark")
        cold_start_ms = (time.perf_counter() - started) * 1000
        try:
            runtime = await service.get_runtime("benchmark")
            tab = await runtime.new_tab(args.url, "benchmark")
            samples = []
            for _ in range(args.samples):
                _, _, duration = await runtime.screenshot(
                    tab["id"], full_page=False, selector=None, format="jpeg", quality=75
                )
                samples.append(duration)
            await service.detach("benchmark")
            started = time.perf_counter()
            runtime = await service.get_runtime("benchmark")
            await runtime.list_tabs()
            reconnect_ms = (time.perf_counter() - started) * 1000
            return {
                "url": args.url,
                "headless": settings.headless,
                "samples": args.samples,
                "cold_start_ms": round(cold_start_ms, 3),
                "warm_reconnect_ms": round(reconnect_ms, 3),
                "screenshot_ms": {
                    "min": round(min(samples), 3),
                    "median": round(statistics.median(samples), 3),
                    "p95": round(percentile(samples, 0.95), 3),
                    "max": round(max(samples), 3),
                },
                "note": "Local measurement only; no cross-hardware speed multiplier is inferred.",
            }
        finally:
            await service.stop("benchmark")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--url", default="about:blank")
    parser.add_argument("--samples", type=int, default=20)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    if args.samples < 5:
        parser.error("--samples must be at least 5")
    result = asyncio.run(run(args))
    rendered = json.dumps(result, indent=2)
    print(rendered)
    if args.output:
        args.output.write_text(rendered + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
