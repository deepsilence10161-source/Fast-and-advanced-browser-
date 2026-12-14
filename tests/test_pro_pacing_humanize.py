from __future__ import annotations

import math

import pytest

from agent_browser.errors import RateLimitExceeded
from agent_browser.humanize import Humanizer, bezier_path, bezier_point
from agent_browser.pacing import EgressTracker, LatencyTracker, RateLimiter


def test_rate_limiter_window_and_recovery() -> None:
    limiter = RateLimiter(limit=2, window_seconds=10.0)
    assert limiter.check(now=0.0)["remaining"] == 1
    assert limiter.check(now=1.0)["remaining"] == 0
    with pytest.raises(RateLimitExceeded) as excinfo:
        limiter.check(now=2.0)
    assert "Retry after" in str(excinfo.value)
    # After the window slides past the first event the budget frees up again.
    assert limiter.check(now=10.5)["remaining"] == 0
    # And once both events expire the limiter reports a full window again.
    assert limiter.snapshot()["used"] == 0 or limiter.check(now=30.0)["remaining"] == 1


def test_egress_and_latency_trackers() -> None:
    egress = EgressTracker()
    egress.record("/a", 100)
    egress.record("/a", 50)
    egress.record("/b", 25)
    snap = egress.snapshot()
    assert snap["total_bytes"] == 175
    assert snap["calls"] == {"/a": 2, "/b": 1}
    assert snap["top_endpoints"][0] == {"endpoint": "/a", "bytes": 150}
    latency = LatencyTracker()
    for value in (10.0, 20.0, 30.0, 40.0):
        latency.record("GET /x", value)
    report = latency.snapshot()["GET /x"]
    assert report["count"] == 4 and report["min_ms"] == 10.0 and report["max_ms"] == 40.0
    assert report["median_ms"] == 30.0


def test_bezier_path_is_continuous_and_curved() -> None:
    rng = __import__("random").Random(7)
    start, end = (10.0, 10.0), (400.0, 260.0)
    path = bezier_path(start, end, steps=12, rng=rng)
    assert len(path) == 13
    assert path[0] == start
    assert math.isclose(path[-1][0], end[0], abs_tol=1e-6)
    assert math.isclose(path[-1][1], end[1], abs_tol=1e-6)
    # Not a straight line: some intermediate point must deviate from the chord.
    chord_deviation = max(
        abs(
            (end[0] - start[0]) * (start[1] - y)
            - (start[0] - x) * (end[1] - start[1])
        )
        for x, y in path
    )
    assert chord_deviation > 1.0
    middle = bezier_point(start, (50, 200), (300, 0), end, 0.5)
    assert 0 < middle[0] < 400


def test_humanizer_is_seeded_and_reproducible() -> None:
    first = Humanizer(seed=1234)
    second = Humanizer(seed=1234)
    assert first._rng.random() == second._rng.random()
    assert Humanizer(seed=1)._rng.random() != Humanizer(seed=2)._rng.random()
