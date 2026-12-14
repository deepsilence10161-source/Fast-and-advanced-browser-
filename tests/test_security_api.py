from __future__ import annotations

import httpx
import pytest

from agent_browser.api import create_app
from agent_browser.errors import InvalidRequest
from agent_browser.security import (
    redact_headers,
    safe_filename,
    validate_upload_path,
    validate_web_url,
)


def test_url_filename_and_header_guards(settings) -> None:
    assert validate_web_url("https://example.com/path") == "https://example.com/path"
    assert validate_web_url("about:blank") == "about:blank"
    for value in ("file:///etc/passwd", "chrome://settings", "https://user:pass@example.com"):
        with pytest.raises(InvalidRequest):
            validate_web_url(value)
    assert safe_filename("../../bad name?.mp4") == "bad-name-.mp4"
    headers = redact_headers({"Cookie": "secret", "Authorization": "secret", "Accept": "*/*"})
    assert headers == {"Cookie": "[redacted]", "Authorization": "[redacted]", "Accept": "*/*"}


def test_upload_root_containment(settings, tmp_path) -> None:
    allowed = settings.upload_roots[0] / "dummy.mp4"
    allowed.parent.mkdir(parents=True)
    allowed.write_bytes(b"video")
    assert validate_upload_path(settings, str(allowed)) == allowed
    outside = tmp_path / "outside.mp4"
    outside.write_bytes(b"video")
    with pytest.raises(InvalidRequest):
        validate_upload_path(settings, str(outside))


@pytest.mark.asyncio
async def test_api_requires_auth_and_validates_profiles(settings) -> None:
    app = create_app(settings, ensure_defaults=False)
    transport = httpx.ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
        assert (await client.get("/health")).status_code == 200
        assert (await client.get("/v1/profiles")).status_code == 401
        headers = {"Authorization": f"Bearer {settings.api_token}"}
        assert (await client.get("/v1/profiles", headers=headers)).json() == []
        response = await client.post("/v1/profiles", headers=headers, json={"name": "gf-main"})
        assert response.status_code == 201
        assert response.json()["port"] == 9222
        assert (
            await client.post("/v1/profiles", headers=headers, json={"name": "../bad"})
        ).status_code == 422
