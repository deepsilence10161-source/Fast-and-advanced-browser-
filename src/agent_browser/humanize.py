from __future__ import annotations

import asyncio
import math
import random
from dataclasses import dataclass
from typing import Any

from playwright.async_api import Locator, Page


def bezier_point(
    start: tuple[float, float],
    control_a: tuple[float, float],
    control_b: tuple[float, float],
    end: tuple[float, float],
    t: float,
) -> tuple[float, float]:
    """Cubic Bezier point for ``0 <= t <= 1`` (pure function, unit-testable)."""
    u = 1.0 - t
    x = (
        (u**3) * start[0]
        + 3 * (u**2) * t * control_a[0]
        + 3 * u * (t**2) * control_b[0]
        + (t**3) * end[0]
    )
    y = (
        (u**3) * start[1]
        + 3 * (u**2) * t * control_a[1]
        + 3 * u * (t**2) * control_b[1]
        + (t**3) * end[1]
    )
    return x, y


def bezier_path(
    start: tuple[float, float],
    end: tuple[float, float],
    *,
    steps: int,
    rng: random.Random,
    jitter: float = 0.22,
) -> list[tuple[float, float]]:
    """Generate a curved, slightly overshooting pointer path between two points."""
    distance = math.dist(start, end)
    bend = max(12.0, distance * jitter)
    control_a = (
        start[0] + (end[0] - start[0]) * 0.33 + rng.uniform(-bend, bend),
        start[1] + (end[1] - start[1]) * 0.33 + rng.uniform(-bend, bend),
    )
    control_b = (
        start[0] + (end[0] - start[0]) * 0.72 + rng.uniform(-bend, bend),
        start[1] + (end[1] - start[1]) * 0.72 + rng.uniform(-bend * 0.5, bend * 0.5),
    )
    return [
        bezier_point(start, control_a, control_b, end, index / steps) for index in range(steps + 1)
    ]


@dataclass
class Humanizer:
    """Optional organic input layer (bezier mouse, paced keys, reel-style scroll).

    This is a *pacing* helper, not a detection bypass: it never touches
    fingerprints, navigator flags or TLS. All randomness is reproducible via seed.
    """

    seed: int | None = None
    move_delay_ms: tuple[float, float] = (6.0, 16.0)
    key_delay_ms: tuple[float, float] = (55.0, 135.0)
    click_hold_ms: tuple[float, float] = (45.0, 110.0)

    def __post_init__(self) -> None:
        self._rng = random.Random(self.seed)
        self._pointer: tuple[float, float] | None = None

    def _uniform(self, bounds: tuple[float, float]) -> float:
        return self._rng.uniform(*bounds)

    async def move_to(self, page: Page, x: float, y: float, *, steps: int | None = None) -> None:
        current = self._pointer or (self._rng.uniform(40, 160), self._rng.uniform(40, 160))
        count = steps or max(8, min(28, int(math.dist(current, (x, y)) / 55)))
        for point_x, point_y in bezier_path(current, (x, y), steps=count, rng=self._rng):
            await page.mouse.move(point_x, point_y)
            await asyncio.sleep(self._uniform(self.move_delay_ms) / 1000)
        self._pointer = (x, y)

    async def hover(self, page: Page, locator: Locator) -> bool:
        box = await locator.bounding_box()
        if not box:
            return False
        target_x = box["x"] + box["width"] * self._rng.uniform(0.3, 0.7)
        target_y = box["y"] + box["height"] * self._rng.uniform(0.3, 0.7)
        await self.move_to(page, target_x, target_y)
        return True

    async def click(
        self,
        page: Page,
        locator: Locator,
        *,
        button: str = "left",
        click_count: int = 1,
        timeout_ms: int = 30_000,
    ) -> None:
        await locator.wait_for(state="visible", timeout=timeout_ms)
        await locator.scroll_into_view_if_needed(timeout=timeout_ms)
        box = await locator.bounding_box(timeout=timeout_ms)
        if not box:
            await locator.click(
                button=button, click_count=click_count, timeout=timeout_ms
            )  # graceful fallback
            return
        target_x = box["x"] + box["width"] * self._rng.uniform(0.32, 0.68)
        target_y = box["y"] + box["height"] * self._rng.uniform(0.32, 0.68)
        await self.move_to(page, target_x, target_y)
        for _ in range(click_count):
            await page.mouse.down(button=button)
            await asyncio.sleep(self._uniform(self.click_hold_ms) / 1000)
            await page.mouse.up(button=button)
            if click_count > 1:
                await asyncio.sleep(self._rng.uniform(0.06, 0.14))

    async def type_text(
        self, page: Page, text: str, *, delay_ms: float | None = None
    ) -> None:
        if delay_ms is not None and delay_ms >= 0:
            await page.keyboard.type(text, delay=delay_ms)
            return
        for character in text:
            await page.keyboard.type(character)
            await asyncio.sleep(self._uniform(self.key_delay_ms) / 1000)

    async def scroll(
        self,
        page: Page,
        *,
        delta_y: float,
        delta_x: float = 0.0,
        steps: int = 1,
        delay_ms: float = 0.0,
    ) -> dict[str, Any]:
        step_count = max(1, min(steps, 200))
        step_y = delta_y / step_count
        step_x = delta_x / step_count
        for _ in range(step_count):
            await page.mouse.wheel(step_x, step_y)
            if delay_ms > 0:
                await asyncio.sleep(delay_ms / 1000)
        return {"steps": step_count, "delta_x": delta_x, "delta_y": delta_y}

    async def reel_scroll(self, page: Page, *, direction: int = 1) -> dict[str, Any]:
        """One natural-feeling feed swipe (used for reel/feed research loops)."""
        viewport = page.viewport_size or {"width": 1366, "height": 860}
        height = float(viewport.get("height") or 860)
        await self.scroll(
            page,
            delta_y=direction * height * self._rng.uniform(0.82, 0.98),
            steps=self._rng.randint(7, 13),
            delay_ms=self._rng.uniform(14, 34),
        )
        await asyncio.sleep(self._rng.uniform(0.25, 0.65))
        return {"direction": direction}
