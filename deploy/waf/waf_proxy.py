"""Experimental Layer-7 OWASP-CRS-Aligned WAF Reverse Proxy (Phase 3.10 - Section XIII.2).

Supports two operational modes:
  1. `DetectionOnly`: Inspects URI path, query string, headers, and UTF-8 request body against OWASP CRS
     rule categories, records matched rule IDs and metrics, attaches `X-Waf-Detected-Rules`, and forwards
     the request without blocking (used to audit false positives on Vietnamese Unicode & business payloads).
  2. `Blocking`: Blocks requests matching attack signatures with `HTTP 403` JSON (`BLOCKED_BY_WAF`) or
     oversized bodies (`HTTP 413 PAYLOAD_TOO_LARGE`) before they reach the downstream Gateway/API.

Note: WAF is defense-in-depth at the perimeter and never replaces Spring Security JWT authentication,
RBAC, object ownership validation, or parameterized SQL queries in the backend.
"""
from __future__ import annotations

from datetime import datetime, timezone
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import re
import threading
from urllib.parse import unquote_plus, urlparse


RULES: list[tuple[str, str, re.Pattern[str]]] = [
    (
        "CRS-930100-PATH-TRAVERSAL",
        "Path traversal or sensitive OS file access attempt",
        re.compile(r"(?:\.\./|\.\.\\|%2e%2e%2f|%2e%2e\\|/etc/passwd|/etc/shadow|win\.ini|boot\.ini)", re.IGNORECASE),
    ),
    (
        "CRS-942100-SQLI",
        "SQL Injection signature detected",
        re.compile(
            r"(?:\bunion\s+all\s+select\b|\bunion\s+select\b|'\s*or\s+'?1'?\s*=\s*'?1"
            r"|;\s*drop\s+table\b|\binformation_schema\b|\bsleep\s*\(\s*\d+\s*\)|\bbenchmark\s*\()",
            re.IGNORECASE,
        ),
    ),
    (
        "CRS-941100-XSS",
        "Cross-Site Scripting (XSS) vector detected",
        re.compile(
            r"(?:<\s*script\b|javascript\s*:|onerror\s*=|onload\s*=|<\s*svg[^>]*onload|<\s*iframe\b)",
            re.IGNORECASE,
        ),
    ),
    (
        "CRS-932100-CMDI",
        "OS Command Injection pattern detected",
        re.compile(r"(?:;\s*(?:cat|whoami|uname|curl|wget)\s+|\|\s*(?:whoami|id|cat\s+/etc)|\$\(\s*(?:whoami|id)\s*\))", re.IGNORECASE),
    ),
    (
        "CRS-920100-NULLBYTE",
        "Null-byte or illegal control character injection",
        re.compile(r"(?:%00|\x00)"),
    ),
]

HOP_BY_HOP_HEADERS = {
    "connection",
    "keep-alive",
    "proxy-authenticate",
    "proxy-authorization",
    "te",
    "trailers",
    "transfer-encoding",
    "upgrade",
}


class WafRuntimeState:
    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.mode = self._normalize_mode(os.environ.get("WAF_MODE", "Blocking"))
        self.upstream_host = os.environ.get("WAF_UPSTREAM_HOST", "gatekeeper")
        self.upstream_port = int(os.environ.get("WAF_UPSTREAM_PORT", "8080"))
        self.max_body_bytes = int(os.environ.get("WAF_MAX_BODY_BYTES", str(256 * 1024)))
        self.control_enabled = os.environ.get("WAF_CONTROL_ENABLED", "false").lower() == "true"
        self.control_token = os.environ.get("WAF_CONTROL_TOKEN", "waf-test-control-token")
        self.stats = {
            "inspected_requests": 0,
            "detected_attacks": 0,
            "blocked_requests": 0,
            "detection_only_passed": 0,
            "clean_forwarded": 0,
        }

    @staticmethod
    def _normalize_mode(raw: str) -> str:
        cleaned = (raw or "Blocking").strip().lower()
        if cleaned == "detectiononly":
            return "DetectionOnly"
        if cleaned == "off":
            return "Off"
        return "Blocking"


WAF_STATE = WafRuntimeState()


def inspect_request_material(raw_path_and_query: str, user_agent: str, body_bytes: bytes) -> list[str]:
    """Return list of matched OWASP CRS rule IDs; returns [] for clean requests (including Vietnamese Unicode)."""
    raw_candidates = [raw_path_and_query, unquote_plus(raw_path_and_query), user_agent or ""]
    if body_bytes:
        if b"\x00" in body_bytes:
            return ["CRS-920100-NULLBYTE"]
        try:
            decoded_body = body_bytes.decode("utf-8")
            raw_candidates.append(decoded_body)
        except UnicodeDecodeError:
            # Binary payloads are never uploaded through Gateway in Valet Key architecture,
            # but inspect latin-1 fallback safely without crashing.
            raw_candidates.append(body_bytes.decode("latin-1", errors="ignore"))

    matched: list[str] = []
    for rule_id, _desc, pattern in RULES:
        for text in raw_candidates:
            if text and pattern.search(text):
                matched.append(rule_id)
                break
    return matched


class WafProxyHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt: str, *args) -> None:
        return

    def _send_json(self, status: int, payload: dict, extra_headers: dict[str, str] | None = None) -> None:
        raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        corr_id = self.headers.get("X-Request-Id")
        if corr_id:
            self.send_header("X-Request-Id", corr_id)
        if extra_headers:
            for k, v in extra_headers.items():
                self.send_header(k, v)
        self.end_headers()
        self.wfile.write(raw)

    def _handle_all(self) -> None:
        parsed = urlparse(self.path)
        content_len = int(self.headers.get("Content-Length", "0") or "0")

        if parsed.path == "/waf/health" and self.command == "GET":
            self._send_json(200, {"status": "UP", "component": "waf", "mode": WAF_STATE.mode})
            return

        if parsed.path == "/internal/waf-control":
            body_raw = self.rfile.read(max(0, content_len)) if content_len > 0 else b""
            if not WAF_STATE.control_enabled or (self.headers.get("X-Waf-Control-Token") or "") != WAF_STATE.control_token:
                self._send_json(403, {"code": "FORBIDDEN", "message": "WAF control disabled"})
                return
            if self.command == "GET":
                with WAF_STATE.lock:
                    self._send_json(200, {"mode": WAF_STATE.mode, "stats": dict(WAF_STATE.stats)})
                return
            cfg = json.loads(body_raw.decode("utf-8")) if body_raw else {}
            with WAF_STATE.lock:
                if "mode" in cfg:
                    WAF_STATE.mode = WAF_STATE._normalize_mode(str(cfg["mode"]))
                if cfg.get("resetStats"):
                    for k in WAF_STATE.stats:
                        WAF_STATE.stats[k] = 0
                snap = {"mode": WAF_STATE.mode, "stats": dict(WAF_STATE.stats)}
            self._send_json(200, snap)
            return

        if content_len > WAF_STATE.max_body_bytes:
            # Drain oversized body safely if reasonable, then reject with 413 JSON
            if content_len <= 2 * 1024 * 1024:
                _ = self.rfile.read(content_len)
            with WAF_STATE.lock:
                WAF_STATE.stats["inspected_requests"] += 1
                WAF_STATE.stats["blocked_requests"] += 1
            self._send_json(413, {
                "timestamp": datetime.now(timezone.utc).isoformat(),
                "status": 413,
                "code": "PAYLOAD_TOO_LARGE",
                "message": "Kích thước dữ liệu gửi lên vượt giới hạn cho phép tại tầng WAF.",
                "path": parsed.path,
                "fields": None,
            })
            return

        body_bytes = self.rfile.read(content_len) if content_len > 0 else b""
        mode = WAF_STATE.mode
        matched_rules: list[str] = []

        if mode != "Off":
            matched_rules = inspect_request_material(
                self.path,
                self.headers.get("User-Agent", ""),
                body_bytes,
            )
            with WAF_STATE.lock:
                WAF_STATE.stats["inspected_requests"] += 1
                if matched_rules:
                    WAF_STATE.stats["detected_attacks"] += 1
                    if mode == "Blocking":
                        WAF_STATE.stats["blocked_requests"] += 1
                    else:
                        WAF_STATE.stats["detection_only_passed"] += 1
                else:
                    WAF_STATE.stats["clean_forwarded"] += 1

            if matched_rules and mode == "Blocking":
                self._send_json(
                    403,
                    {
                        "timestamp": datetime.now(timezone.utc).isoformat(),
                        "status": 403,
                        "code": "BLOCKED_BY_WAF",
                        "message": f"Yêu cầu bị chặn bởi tường lửa ứng dụng web ({matched_rules[0]}).",
                        "path": parsed.path,
                        "fields": {"ruleId": matched_rules[0]},
                    },
                    extra_headers={"X-Waf-Rule": matched_rules[0]},
                )
                return

        # Forward clean (or DetectionOnly) request to downstream Gatekeeper/Gateway
        fwd_headers: dict[str, str] = {}
        for k, v in self.headers.items():
            if k.lower() not in HOP_BY_HOP_HEADERS:
                fwd_headers[k] = v
        if matched_rules and mode == "DetectionOnly":
            fwd_headers["X-Waf-Detected-Rules"] = ",".join(matched_rules)

        conn = HTTPConnection(WAF_STATE.upstream_host, WAF_STATE.upstream_port, timeout=15)
        try:
            conn.request(self.command, self.path, body=body_bytes if body_bytes else None, headers=fwd_headers)
            up_resp = conn.getresponse()
            resp_body = up_resp.read()
            self.send_response(up_resp.status)
            for hk, hv in up_resp.getheaders():
                if hk.lower() not in HOP_BY_HOP_HEADERS and hk.lower() != "content-length":
                    self.send_header(hk, hv)
            if matched_rules and mode == "DetectionOnly":
                self.send_header("X-Waf-Detected-Rules", ",".join(matched_rules))
            self.send_header("X-Waf-Mode", mode)
            self.send_header("Content-Length", str(len(resp_body)))
            self.end_headers()
            self.wfile.write(resp_body)
        except Exception:
            self._send_json(502, {
                "timestamp": datetime.now(timezone.utc).isoformat(),
                "status": 502,
                "code": "BAD_GATEWAY",
                "message": "Gateway nội bộ tạm thời không phản hồi.",
                "path": parsed.path,
                "fields": None,
            })
        finally:
            conn.close()

    do_GET = _handle_all
    do_POST = _handle_all
    do_PUT = _handle_all
    do_PATCH = _handle_all
    do_DELETE = _handle_all
    do_OPTIONS = _handle_all


def main() -> None:
    bind_host = os.environ.get("WAF_BIND_HOST", "0.0.0.0")
    bind_port = int(os.environ.get("WAF_PORT", "8080"))
    server = ThreadingHTTPServer((bind_host, bind_port), WafProxyHandler)
    print(f"WAF Reverse Proxy ({WAF_STATE.mode}) listening on {bind_host}:{bind_port}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
