from __future__ import annotations

import json
import re
import urllib.error
import urllib.request
from typing import Any

from .budget import BudgetController, ExternalCallBlockedError


class JavaEvalClient:
    """Minimal stdlib HTTP client for rag-workbench-java APIs. Strictly blocked in offline/dry-run modes."""

    def __init__(self, base_url: str, mode: str, budget: BudgetController, timeout_s: float = 120.0) -> None:
        self.base_url = base_url.rstrip("/")
        self.mode = mode
        self.budget = budget
        self.timeout_s = timeout_s

    def _request(self, method: str, path: str, payload: dict[str, Any] | None = None, *, bypass_live_gate: bool = False) -> dict[str, Any]:
        if not bypass_live_gate and self.mode != "live":
            raise ExternalCallBlockedError(f"JavaEvalClient.{path} is blocked in mode='{self.mode}'.")
        url = f"{self.base_url}{path}"
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8") if payload is not None else None
        headers = {"Content-Type": "application/json"} if body is not None else {}

        def _do() -> dict[str, Any]:
            req = urllib.request.Request(url, data=body, headers=headers, method=method)
            with urllib.request.urlopen(req, timeout=self.timeout_s) as resp:
                return json.loads(resp.read().decode("utf-8"))

        def _retryable(exc: Exception) -> bool:
            if isinstance(exc, urllib.error.HTTPError):
                return exc.code in (429, 502, 503, 504)
            return isinstance(exc, (urllib.error.URLError, TimeoutError))

        try:
            return self.budget.execute_with_retry(_do, _retryable)
        except urllib.error.HTTPError as exc:
            # Keep the HTTPError type. Never attach response text, headers or user data to logs.
            try:
                with exc:
                    error = json.loads(exc.read(8192))["error"]
                code = error["code"]
                if isinstance(code, str) and re.fullmatch(r"[A-Z][A-Z0-9_]{1,63}", code):
                    note = f"{path}: {code}"
                    status = (error.get("details") or {}).get("upstreamStatus")
                    if type(status) is int and 400 <= status <= 599:
                        note += f" upstreamStatus={status}"
                    exc.msg = note
            except (ValueError, TypeError, KeyError, AttributeError, OSError, RecursionError):
                pass  # Non-JSON errors retain the original HTTP status.
            raise

    def get_health(self, *, allow_preflight: bool = False) -> dict[str, Any]:
        return self._request("GET", "/api/health", None, bypass_live_gate=allow_preflight)

    def list_documents(self, *, allow_preflight: bool = False) -> dict[str, Any]:
        return self._request("GET", "/api/docs", None, bypass_live_gate=allow_preflight)

    def retrieve_debug(
        self,
        *,
        query: str,
        top_k: int = 10,
        enable_glossary: bool = True,
        enable_hyde: bool = False,
        enable_rerank: bool = True,
        access_role: str | None = None,
        department: str | None = None,
        doc_ids: list[str] | None = None,
    ) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "query": query,
            "topK": top_k,
            "enableGlossary": enable_glossary,
            "enableHyde": enable_hyde,
            "enableRerank": enable_rerank,
            "bypassCache": False,
        }
        if access_role:
            payload["accessRole"] = access_role
        if department:
            payload["department"] = department
        if doc_ids:
            payload["docIds"] = list(doc_ids)
        return self._request("POST", "/api/retrieve/debug", payload)

    def ask(
        self,
        *,
        question: str,
        mode: str = "deep",
        top_k: int = 5,
        access_role: str | None = None,
        department: str | None = None,
        doc_ids: list[str] | None = None,
    ) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "question": question,
            "mode": mode,
            "topK": top_k,
            "bypassCache": False,
        }
        if access_role:
            payload["accessRole"] = access_role
        if department:
            payload["department"] = department
        if doc_ids:
            payload["docIds"] = list(doc_ids)
        return self._request("POST", "/api/chat/ask", payload)
