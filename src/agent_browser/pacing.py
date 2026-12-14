from __future__ import annotations

import time
from collections import deque
from dataclasses import dataclass, field
from typing import Any

from .errors import RateLimitExceeded


@dataclass
class RateLimiter:
    """Sliding-window action budget shared by every profile on one API process.

    The limiter is intentionally honest: it throttles *our* client, it does not
    pretend to defeat any third-party detection system.
    """

    limit: int = 240
    window_seconds: float = 60.0
    _events: deque[float] = field(default_factory=deque)

    def _prune(self, now: float) -> None:
        cutoff = now - self.window_seconds
        while self._events and self._events[0] <= cutoff:
            self._events.popleft()

    def check(self, now: float | None = None) -> dict[str, Any]:
        now = time.monotonic() if now is None else now
        self._prune(now)
        remaining = self.limit - len(self._events)
        if remaining <= 0:
            oldest = self._events[0]
            retry_after = max(0.0, self.window_seconds - (now - oldest))
            raise RateLimitExceeded(
                f"Action budget exhausted ({self.limit} actions / "
                f"{self.window_seconds:.0f}s). Retry after {retry_after:.1f}s."
            )
        self._events.append(now)
        return {
            "limit": self.limit,
            "remaining": remaining - 1,
            "window_seconds": self.window_seconds,
        }

    def reset(self) -> None:
        self._events.clear()

    def snapshot(self) -> dict[str, Any]:
        now = time.monotonic()
        self._prune(now)
        return {
            "limit": self.limit,
            "used": len(self._events),
            "remaining": self.limit - len(self._events),
            "window_seconds": self.window_seconds,
        }


@dataclass
class EgressTracker:
    """Tracks response bytes we send to agents so they can stay inside a budget."""

    total_bytes: int = 0
    by_endpoint: dict[str, int] = field(default_factory=dict)
    calls: dict[str, int] = field(default_factory=dict)

    def record(self, endpoint: str, size: int) -> None:
        if size <= 0:
            return
        self.total_bytes += size
        self.by_endpoint[endpoint] = self.by_endpoint.get(endpoint, 0) + size
        self.calls[endpoint] = self.calls.get(endpoint, 0) + 1

    def snapshot(self) -> dict[str, Any]:
        top = sorted(self.by_endpoint.items(), key=lambda item: item[1], reverse=True)[:20]
        return {
            "total_bytes": self.total_bytes,
            "total_megabytes": round(self.total_bytes / 1_048_576, 4),
            "calls": dict(self.calls),
            "top_endpoints": [{"endpoint": name, "bytes": size} for name, size in top],
        }

    def reset(self) -> None:
        self.total_bytes = 0
        self.by_endpoint.clear()
        self.calls.clear()


@dataclass
class LatencyTracker:
    """Bounded per-endpoint latency samples for the metrics endpoint."""

    capacity: int = 2000
    samples: dict[str, deque[float]] = field(default_factory=dict)

    def record(self, endpoint: str, milliseconds: float) -> None:
        bucket = self.samples.setdefault(endpoint, deque(maxlen=self.capacity))
        bucket.append(milliseconds)

    def snapshot(self) -> dict[str, Any]:
        result: dict[str, Any] = {}
        for endpoint, values in self.samples.items():
            if not values:
                continue
            ordered = sorted(values)
            result[endpoint] = {
                "count": len(ordered),
                "min_ms": round(ordered[0], 3),
                "median_ms": round(ordered[len(ordered) // 2], 3),
                "p95_ms": round(ordered[min(len(ordered) - 1, int(len(ordered) * 0.95))], 3),
                "max_ms": round(ordered[-1], 3),
            }
        return result
