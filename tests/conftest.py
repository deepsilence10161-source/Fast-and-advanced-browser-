from __future__ import annotations

from pathlib import Path

import pytest

from agent_browser.config import Settings


@pytest.fixture
def settings(tmp_path: Path) -> Settings:
    return Settings(
        data_dir=tmp_path / "data",
        api_token="unit-test-token-that-is-not-secret",
        backup_key=bytes(range(32)),
        headless=True,
        launch_timeout_seconds=10,
        command_timeout_seconds=10,
    )
