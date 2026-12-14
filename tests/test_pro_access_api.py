from __future__ import annotations

import httpx
import pytest

from agent_browser.api import create_app


@pytest.mark.asyncio
async def test_scoped_relay_tokens_are_profile_and_scope_bound(settings) -> None:
    app = create_app(settings, ensure_defaults=False)
    transport = httpx.ASGITransport(app=app)
    master = {"Authorization": f"Bearer {settings.api_token}"}
    async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
        await client.post("/v1/profiles", headers=master, json={"name": "gf-main"})
        await client.post("/v1/profiles", headers=master, json={"name": "gf-personal"})
        issued = await client.post(
            "/v1/access",
            headers=master,
            json={
                "profile": "gf-main",
                "label": "phone",
                "scope": "read",
                "ttl_hours": 1,
            },
        )
        assert issued.status_code == 201
        token = issued.json()["token"]
        assert token.startswith("abp_")
        device = {"Authorization": f"Bearer {token}"}

        # Scoped token sees only its own profile.
        listed = await client.get("/v1/profiles", headers=device)
        assert [item["name"] for item in listed.json()] == ["gf-main"]
        # Cannot touch another profile.
        assert (
            await client.post("/v1/profiles/gf-personal/launch", headers=device)
        ).status_code == 403
        # Read-only token cannot mutate its own profile.
        assert (await client.post("/v1/profiles/gf-main/launch", headers=device)).status_code == 403
        # Cannot read master-only endpoints.
        assert (await client.get("/v1/access", headers=device)).status_code == 403
        # Master can list and revoke.
        assert len((await client.get("/v1/access", headers=master)).json()) == 1
        revoked = await client.post("/v1/access/revoke", headers=master, json={"token": token})
        assert revoked.json() == {"revoked": True}
        assert (await client.get("/v1/profiles", headers=device)).status_code == 401
        # A random bearer token is still rejected.
        bogus = {"Authorization": "Bearer abp_not-a-real-token-value-1234567890"}
        assert (await client.get("/v1/profiles", headers=bogus)).status_code == 401


@pytest.mark.asyncio
async def test_metrics_endpoint_reports_trackers(settings) -> None:
    app = create_app(settings, ensure_defaults=False)
    transport = httpx.ASGITransport(app=app)
    headers = {"Authorization": f"Bearer {settings.api_token}"}
    async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
        response = await client.get("/v1/metrics", headers=headers)
        assert response.status_code == 200
        payload = response.json()
        assert set(payload) >= {"rate", "egress", "latency", "version"}
        assert payload["rate"]["limit"] == settings.action_rate_limit
