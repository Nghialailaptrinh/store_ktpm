"""Regression & false-positive audit tests for Phase 3.10 OWASP-CRS-aligned WAF Proxy (`deploy/waf/waf_proxy.py`).

Verifies:
  1. Safe attack fixtures (SQLi, XSS, Path Traversal, Command Injection, Null-byte) are detected accurately.
  2. Legitimate Vietnamese Unicode & Store business payloads (login, search, rich product descriptions,
     CSV import metadata, Valet Key upload intents, checkout) incur ZERO false positives (`0%`).
  3. `DetectionOnly` mode attaches `X-Waf-Detected-Rules` and forwards without blocking; `Blocking` mode
     returns `HTTP 403 BLOCKED_BY_WAF` JSON with `X-Request-Id` preserved and zero upstream hits;
     oversized payloads return `HTTP 413 PAYLOAD_TOO_LARGE` JSON.
"""
from __future__ import annotations

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import json
from pathlib import Path
import threading
import unittest
import urllib.error
import urllib.request


ROOT = Path(__file__).resolve().parents[1]
WAF_PATH = ROOT / "deploy" / "waf" / "waf_proxy.py"

spec = importlib.util.spec_from_file_location("waf_proxy", WAF_PATH)
waf = importlib.util.module_from_spec(spec)
spec.loader.exec_module(waf)

DIRECT_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


class _EchoUpstreamHandler(BaseHTTPRequestHandler):
    hits = 0

    def log_message(self, fmt, *args):
        return

    def _reply(self):
        type(self).hits += 1
        clen = int(self.headers.get("Content-Length", "0") or "0")
        body = self.rfile.read(clen) if clen > 0 else b""
        resp = json.dumps({
            "path": self.path,
            "detectedRulesHeader": self.headers.get("X-Waf-Detected-Rules"),
            "bodyLen": len(body),
        }).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(resp)))
        self.end_headers()
        self.wfile.write(resp)

    do_GET = _reply
    do_POST = _reply


class WafProxyTest(unittest.TestCase):
    def test_attack_signatures_detected(self):
        cases = [
            ("/api/products?keyword=' OR '1'='1", b"", "CRS-942100-SQLI"),
            ("/api/products?keyword=1%20UNION%20SELECT%20password%20FROM%20users", b"", "CRS-942100-SQLI"),
            ("/api/products", b'{"name":"<script>alert(1)</script>"}', "CRS-941100-XSS"),
            ("/api/products/../../etc/passwd", b"", "CRS-930100-PATH-TRAVERSAL"),
            ("/api/admin/import-jobs", b'{"fileName":"catalog.csv; cat /etc/passwd"}', "CRS-932100-CMDI"),
            ("/api/products?keyword=abc%00def", b"", "CRS-920100-NULLBYTE"),
        ]
        for path, body, expected_rule in cases:
            matched = waf.inspect_request_material(path, "Mozilla/5.0", body)
            self.assertIn(expected_rule, matched, f"Expected {expected_rule} for {path}")

    def test_vietnamese_unicode_and_valid_business_payloads_have_zero_false_positives(self):
        legitimate_cases = [
            ("/api/products?page=0&size=12&keyword=%C3%81o+kho%C3%A1c+ch%E1%BB%91ng+th%E1%BA%A5m+%C4%90%C3%A0+N%E1%BA%B5ng", b""),
            ("/api/auth/login", json.dumps({"email": "khachhang.nghia@store.vn", "password": "Strong@Password!2026"}).encode("utf-8")),
            (
                "/api/products",
                json.dumps({
                    "sku": "AO-KHOAC-VN-01",
                    "name": "Áo khoác gió 2 lớp chống tia UV & mưa nhẹ (Màu Xanh Rêu)",
                    "description": "Chất liệu 100% polyester cao cấp, khóa kéo YKK bền bỉ; đổi trả trong 7 ngày nếu lỗi nhà sản xuất.",
                    "price": 459000,
                    "stockQuantity": 120,
                }, ensure_ascii=False).encode("utf-8"),
            ),
            (
                "/api/admin/products/15/images/upload-intents",
                json.dumps({"fileName": "anh-san-pham-goc-nghieng.png", "contentType": "image/png", "sizeBytes": 245120}).encode("utf-8"),
            ),
            (
                "/api/admin/import-jobs",
                json.dumps({"objectKey": "imports/2026/danh-muc-thang-12.csv", "priority": "NORMAL"}).encode("utf-8"),
            ),
            (
                "/api/cart/checkout",
                json.dumps({
                    "recipientName": "Nguyễn Trần Bảo Long",
                    "recipientPhone": "0905123456",
                    "shippingAddress": "Số 54 Nguyễn Lương Bằng, Quận Liên Chiểu, TP. Đà Nẵng",
                }, ensure_ascii=False).encode("utf-8"),
            ),
        ]
        false_positives = 0
        for path, body in legitimate_cases:
            matched = waf.inspect_request_material(path, "Mozilla/5.0 (Windows NT 10.0; Win64; x64)", body)
            if matched:
                false_positives += 1
        self.assertEqual(false_positives, 0, "Legitimate Vietnamese & Store payloads must produce 0 false positives")

    def test_detection_only_vs_blocking_and_oversized_payload_live_proxy(self):
        _EchoUpstreamHandler.hits = 0
        upstream = ThreadingHTTPServer(("127.0.0.1", 0), _EchoUpstreamHandler)
        up_thread = threading.Thread(target=upstream.serve_forever, daemon=True)
        up_thread.start()

        waf.WAF_STATE.upstream_host = "127.0.0.1"
        waf.WAF_STATE.upstream_port = upstream.server_address[1]
        waf.WAF_STATE.max_body_bytes = 1024
        waf.WAF_STATE.mode = "DetectionOnly"

        proxy = ThreadingHTTPServer(("127.0.0.1", 0), waf.WafProxyHandler)
        px_thread = threading.Thread(target=proxy.serve_forever, daemon=True)
        px_thread.start()
        base_url = f"http://127.0.0.1:{proxy.server_address[1]}"

        try:
            # 1. DetectionOnly forwards SQLi probe with X-Waf-Detected-Rules header
            req = urllib.request.Request(
                f"{base_url}/api/products?keyword=1%27%20OR%20%271%27=%271",
                headers={"X-Request-Id": "corr-waf-det-1"},
            )
            with DIRECT_OPENER.open(req, timeout=3) as resp:
                self.assertEqual(resp.status, 200)
                self.assertIn("CRS-942100-SQLI", resp.headers.get("X-Waf-Detected-Rules", ""))
                data = json.loads(resp.read().decode("utf-8"))
                self.assertIn("CRS-942100-SQLI", data["detectedRulesHeader"])
            self.assertEqual(_EchoUpstreamHandler.hits, 1)

            # 2. Blocking mode rejects SQLi probe with 403 JSON & zero upstream hits
            waf.WAF_STATE.mode = "Blocking"
            req_block = urllib.request.Request(
                f"{base_url}/api/products?keyword=1%27%20OR%20%271%27=%271",
                headers={"X-Request-Id": "corr-waf-blk-2"},
            )
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                DIRECT_OPENER.open(req_block, timeout=3)
            self.assertEqual(ctx.exception.code, 403)
            self.assertEqual(ctx.exception.headers.get("X-Request-Id"), "corr-waf-blk-2")
            err_body = json.loads(ctx.exception.read().decode("utf-8"))
            self.assertEqual(err_body["code"], "BLOCKED_BY_WAF")
            self.assertEqual(_EchoUpstreamHandler.hits, 1)

            # 3. Oversized payload (> 1024 bytes) rejected with 413 PAYLOAD_TOO_LARGE JSON
            big_payload = json.dumps({"padding": "A" * 1500}).encode("utf-8")
            req_big = urllib.request.Request(
                f"{base_url}/api/auth/login",
                data=big_payload,
                method="POST",
                headers={"Content-Type": "application/json"},
            )
            with self.assertRaises(urllib.error.HTTPError) as ctx413:
                DIRECT_OPENER.open(req_big, timeout=3)
            self.assertEqual(ctx413.exception.code, 413)
            body413 = json.loads(ctx413.exception.read().decode("utf-8"))
            self.assertEqual(body413["code"], "PAYLOAD_TOO_LARGE")
            self.assertEqual(_EchoUpstreamHandler.hits, 1)
        finally:
            proxy.shutdown()
            proxy.server_close()
            upstream.shutdown()
            upstream.server_close()


if __name__ == "__main__":
    unittest.main()
