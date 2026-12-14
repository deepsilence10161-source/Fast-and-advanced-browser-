from __future__ import annotations

import asyncio
import base64
import json
import time
import uuid
from collections import OrderedDict
from datetime import UTC, datetime
from typing import Any

from playwright.async_api import Page, Request, Response

from .security import redact_headers


class NetworkRecorder:
    def __init__(self, *, capacity: int = 5000):
        self.capacity = capacity
        self.enabled = False
        self.include_bodies = False
        self.max_body_bytes = 1_048_576
        self._records: OrderedDict[str, dict[str, Any]] = OrderedDict()
        self._request_ids: dict[Request, str] = {}
        self._requests_by_id: dict[str, Request] = {}
        self._tasks: set[asyncio.Task] = set()
        self._pages: set[Page] = set()

    def attach(self, page: Page) -> None:
        if page in self._pages:
            return
        self._pages.add(page)
        page.on("request", self._on_request)
        page.on("response", self._on_response)
        page.on("requestfailed", self._on_failed)
        page.on("requestfinished", self._on_finished)
        page.on("close", lambda: self._pages.discard(page))

    def start(self, *, include_bodies: bool = False, max_body_bytes: int = 1_048_576) -> None:
        self._records.clear()
        self._request_ids.clear()
        self._requests_by_id.clear()
        self.include_bodies = include_bodies
        self.max_body_bytes = max_body_bytes
        self.enabled = True

    async def stop(self) -> None:
        self.enabled = False
        for identifier in list(self._records):
            self._finish(identifier)
        if self._tasks:
            await asyncio.gather(*list(self._tasks), return_exceptions=True)

    def events(self, *, limit: int = 500) -> list[dict[str, Any]]:
        return list(self._records.values())[-limit:]

    def media(self) -> list[dict[str, Any]]:
        result = []
        for record in self._records.values():
            content_type = record.get("content_type", "").lower()
            if (
                content_type.startswith(("video/", "audio/"))
                or record.get("resource_type") == "media"
            ):
                result.append(
                    {
                        "url": record["url"],
                        "content_type": content_type or None,
                        "status": record.get("status"),
                        "source": "network",
                    }
                )
        return result

    def har(self) -> dict[str, Any]:
        entries = []
        for record in self._records.values():
            request: dict[str, Any] = {
                "method": record["method"],
                "url": record["url"],
                "httpVersion": "HTTP/1.1",
                "cookies": [],
                "headers": _har_headers(record.get("request_headers", {})),
                "queryString": [],
                "headersSize": -1,
                "bodySize": -1,
            }
            if "post_data" in record:
                request["postData"] = {"mimeType": "text/plain", "text": record["post_data"]}
            content: dict[str, Any] = {
                "size": record.get("body_size", -1),
                "mimeType": record.get("content_type", ""),
            }
            if "body_base64" in record:
                content["text"] = record["body_base64"]
                content["encoding"] = "base64"
            response = {
                "status": record.get("status", 0),
                "statusText": record.get("status_text", ""),
                "httpVersion": "HTTP/1.1",
                "cookies": [],
                "headers": _har_headers(record.get("response_headers", {})),
                "content": content,
                "redirectURL": "",
                "headersSize": -1,
                "bodySize": record.get("body_size", -1),
            }
            entries.append(
                {
                    "startedDateTime": record["started_at"],
                    "time": record.get("duration_ms", 0),
                    "request": request,
                    "response": response,
                    "cache": {},
                    "timings": {"send": 0, "wait": record.get("duration_ms", 0), "receive": 0},
                }
            )
        return {
            "log": {
                "version": "1.2",
                "creator": {"name": "agent-browser", "version": "0.1.0"},
                "pages": [],
                "entries": entries,
            }
        }

    def _on_request(self, request: Request) -> None:
        if not self.enabled:
            return
        identifier = uuid.uuid4().hex
        self._request_ids[request] = identifier
        self._requests_by_id[identifier] = request
        record = {
            "id": identifier,
            "started_at": datetime.now(UTC).isoformat(),
            "started_monotonic": time.monotonic(),
            "method": request.method,
            "url": request.url,
            "resource_type": request.resource_type,
            "request_headers": redact_headers(request.headers),
        }
        if self.include_bodies and request.post_data:
            record["post_data"] = request.post_data[: self.max_body_bytes]
        self._records[identifier] = record
        while len(self._records) > self.capacity:
            old_id, _ = self._records.popitem(last=False)
            request = self._requests_by_id.pop(old_id, None)
            if request is not None:
                self._request_ids.pop(request, None)

    def _on_response(self, response: Response) -> None:
        if not self.enabled:
            return
        identifier = self._find(response.request)
        if not identifier:
            return
        record = self._records[identifier]
        record.update(
            {
                "status": response.status,
                "status_text": response.status_text,
                "response_headers": redact_headers(response.headers),
                "content_type": response.headers.get("content-type", "").split(";", 1)[0],
            }
        )
        if self.include_bodies:
            task = asyncio.create_task(self._capture_body(identifier, response))
            self._tasks.add(task)
            task.add_done_callback(self._tasks.discard)

    def _on_failed(self, request: Request) -> None:
        if not self.enabled:
            return
        identifier = self._find(request)
        if identifier:
            self._records[identifier]["failure"] = request.failure
            self._finish(identifier)
            self._forget_request(identifier, request)

    def _on_finished(self, request: Request) -> None:
        if not self.enabled:
            return
        identifier = self._find(request)
        if identifier:
            self._finish(identifier)
            self._forget_request(identifier, request)

    def _forget_request(self, identifier: str, request: Request) -> None:
        self._request_ids.pop(request, None)
        self._requests_by_id.pop(identifier, None)

    def _find(self, request: Request) -> str | None:
        return self._request_ids.get(request)

    async def _capture_body(self, identifier: str, response: Response) -> None:
        try:
            body = await response.body()
            record = self._records.get(identifier)
            if record is None:
                return
            record["body_size"] = len(body)
            if len(body) <= self.max_body_bytes:
                record["body_base64"] = base64.b64encode(body).decode("ascii")
            else:
                record["body_truncated"] = True
        except Exception as exc:
            record = self._records.get(identifier)
            if record is not None:
                record["body_error"] = type(exc).__name__
        finally:
            self._finish(identifier)

    def _finish(self, identifier: str) -> None:
        record = self._records.get(identifier)
        if record:
            started = record.pop("started_monotonic", None)
            if started is not None:
                record["duration_ms"] = round((time.monotonic() - started) * 1000, 3)


def _har_headers(headers: dict[str, str]) -> list[dict[str, str]]:
    return [{"name": key, "value": value} for key, value in headers.items()]


def har_json(recorder: NetworkRecorder) -> str:
    return json.dumps(recorder.har(), indent=2, sort_keys=True)
