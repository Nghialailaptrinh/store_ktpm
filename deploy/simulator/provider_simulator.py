"""Standalone External Provider Simulator for Phase 3.5–3.8 (Shipping, Payment, Email, Legacy Shop).

Contract & architectural properties:
  1. Runs as an independent HTTP service (`ThreadingHTTPServer`) with distinct external JSON contracts,
     currency units (`XU` = 1/100 VND for Shipping; minor units for Payment), and status vocabularies
     (`WAITING_PICKUP`, `IN_TRANSIT`, `SUCCESS`, `RETURNED`; Vietnamese PascalCase `MaDon`, `KhachHang`,
     `TongTien`, `TrangThai` for Legacy Shop) to exercise a real Anti-Corruption Layer (ACL).
  2. Persists in-memory idempotent state for Shipments (by `order_code`) and Payment charges (by
     `X-Idempotency-Key`) so retries and `UNKNOWN` timeout reconciliations behave like real providers.
  3. Enforces a sliding-window quota (`EMAIL_QUOTA_RPS`, default 20 req/s) on `/ext/email/v1/send`,
     returning `HTTP 429` with `Retry-After: 1` when exceeded.
  4. Supports protected test-only fault injection modes (`NORMAL`, `TRANSIENT_FAILURE`,
     `PERSISTENT_FAILURE`, `SLOW_RESPONSE`, `RATE_LIMITED`) gated by `SIMULATOR_FAULT_CONTROL_ENABLED=true`
     and `X-Sim-Control-Token`.
"""
from __future__ import annotations

from collections import deque
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import threading
import time
from urllib.parse import urlparse
import uuid


VALID_MODES = {"NORMAL", "TRANSIENT_FAILURE", "PERSISTENT_FAILURE", "SLOW_RESPONSE", "RATE_LIMITED"}


class ProviderState:
    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.email_quota_rps = int(os.environ.get("EMAIL_QUOTA_RPS", "20"))
        self.expected_api_key = os.environ.get("PROVIDER_EXPECTED_API_KEY", "").strip()
        self.fault_control_enabled = os.environ.get("SIMULATOR_FAULT_CONTROL_ENABLED", "false").lower() == "true"
        self.control_token = os.environ.get("SIMULATOR_CONTROL_TOKEN", "sim-test-control-token")
        self.state_file = os.environ.get("SIMULATOR_STATE_FILE", "").strip()

        self.modes: dict[str, dict] = {
            "shipping": {"mode": "NORMAL", "delay_ms": 0, "transient_failures_left": 0},
            "payment": {"mode": "NORMAL", "delay_ms": 0, "transient_failures_left": 0},
            "email": {"mode": "NORMAL", "delay_ms": 0, "transient_failures_left": 0},
            "legacy": {"mode": "NORMAL", "delay_ms": 0, "transient_failures_left": 0},
        }
        self.stats: dict[str, int] = {
            "shipping_calls": 0,
            "payment_calls": 0,
            "email_calls": 0,
            "email_429_rejected": 0,
            "email_accepted": 0,
            "legacy_calls": 0,
            "ambassador_header_seen": 0,
        }
        self.shipments_by_order: dict[str, dict] = {}
        self.payments_by_idem_key: dict[str, dict] = {}
        self.payment_fingerprints: dict[str, list] = {}
        self.emails_by_idem_key: dict[str, dict] = {}
        self.email_timestamps: deque[float] = deque()
        self._load_persisted_state()

        self.legacy_orders: dict[str, dict] = {
            "LEG-2025-0001": {
                "MaDon": "LEG-2025-0001",
                "KhachHang": {"HoTen": "Nguyễn Văn Cũ", "DienThoai": "0912000111"},
                "TongTien": "1850000",
                "TrangThai": "HOAN_TAT",
                "NguonHeThong": "LEGACY_SHOP_V1",
                "GhiChuNoiBo": "Extra legacy field ignored by Store domain",
            },
            "LEG-2025-0002": {
                "MaDon": "LEG-2025-0002",
                "KhachHang": {"HoTen": "Trần Thị Cũ", "DienThoai": "0912000222"},
                "TongTien": "640000",
                "TrangThai": "DANG_GIAO",
                "NguonHeThong": "LEGACY_SHOP_V1",
            },
        }

    def _load_persisted_state(self) -> None:
        if not self.state_file or not os.path.isfile(self.state_file):
            return
        try:
            with open(self.state_file, "r", encoding="utf-8") as fh:
                raw = json.load(fh)
            if isinstance(raw, dict):
                self.shipments_by_order.update(raw.get("shipments_by_order") or {})
                self.payments_by_idem_key.update(raw.get("payments_by_idem_key") or {})
                self.payment_fingerprints.update(raw.get("payment_fingerprints") or {})
                self.emails_by_idem_key.update(raw.get("emails_by_idem_key") or {})
        except Exception:
            return

    def persist_locked(self) -> None:
        if not self.state_file:
            return
        parent = os.path.dirname(os.path.abspath(self.state_file))
        if parent:
            os.makedirs(parent, exist_ok=True)
        tmp_path = self.state_file + ".tmp"
        snapshot = {
            "shipments_by_order": self.shipments_by_order,
            "payments_by_idem_key": self.payments_by_idem_key,
            "payment_fingerprints": self.payment_fingerprints,
            "emails_by_idem_key": self.emails_by_idem_key,
        }
        with open(tmp_path, "w", encoding="utf-8") as fh:
            json.dump(snapshot, fh, ensure_ascii=False)
        os.replace(tmp_path, self.state_file)

    def reset_for_test(self) -> None:
        with self.lock:
            for svc in self.modes:
                self.modes[svc] = {"mode": "NORMAL", "delay_ms": 0, "transient_failures_left": 0}
            for k in self.stats:
                self.stats[k] = 0
            self.shipments_by_order.clear()
            self.payments_by_idem_key.clear()
            self.payment_fingerprints.clear()
            self.emails_by_idem_key.clear()
            self.email_timestamps.clear()
            self.persist_locked()


STATE = ProviderState()


class SimulatorHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt: str, *args) -> None:
        # Suppress per-request stdout spam during high-RPS benchmarks while preserving cleanliness
        return

    def _read_json(self) -> dict:
        length = int(self.headers.get("Content-Length", "0") or "0")
        if length <= 0:
            return {}
        raw = self.rfile.read(length).decode("utf-8")
        return json.loads(raw) if raw else {}

    def _send_json(self, status: int, payload: dict, extra_headers: dict[str, str] | None = None) -> None:
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        req_id = self.headers.get("X-Request-Id")
        if req_id:
            self.send_header("X-Request-Id", req_id)
        if extra_headers:
            for k, v in extra_headers.items():
                self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def _check_provider_auth_and_track(self, service_key: str) -> bool:
        with STATE.lock:
            STATE.stats[f"{service_key}_calls"] = STATE.stats.get(f"{service_key}_calls", 0) + 1
            if self.headers.get("X-Outbound-Ambassador") == "store-ambassador":
                STATE.stats["ambassador_header_seen"] += 1
        if STATE.expected_api_key:
            actual_key = (self.headers.get("X-Provider-Api-Key") or "").strip()
            if actual_key != STATE.expected_api_key:
                self._send_json(401, {"provider_error": "INVALID_PROVIDER_API_KEY"})
                return False
        return True

    def _apply_fault_policy(self, service_key: str, *, before_sleep_hook=None) -> bool:
        with STATE.lock:
            cfg = dict(STATE.modes.get(service_key) or {"mode": "NORMAL", "delay_ms": 0, "transient_failures_left": 0})
            mode = cfg["mode"]
            if mode == "TRANSIENT_FAILURE":
                left = int(cfg.get("transient_failures_left", 0))
                if left > 0:
                    STATE.modes[service_key]["transient_failures_left"] = left - 1
                    should_fail_transient = True
                else:
                    should_fail_transient = False
            else:
                should_fail_transient = False

        if mode == "PERSISTENT_FAILURE" or should_fail_transient:
            self._send_json(503, {"provider_error": f"{service_key.upper()}_SERVICE_UNAVAILABLE", "mode": mode})
            return False

        if mode == "RATE_LIMITED":
            self._send_json(
                429,
                {"provider_error": f"{service_key.upper()}_RATE_LIMITED"},
                extra_headers={"Retry-After": "1"},
            )
            return False

        if mode == "SLOW_RESPONSE":
            if before_sleep_hook is not None:
                before_sleep_hook()
            delay_sec = max(0.05, float(cfg.get("delay_ms") or 1500) / 1000.0)
            time.sleep(delay_sec)
        return True

    def do_GET(self) -> None:
        parsed = urlparse(self.path)
        path = parsed.path

        if path == "/health":
            self._send_json(200, {"status": "UP", "service": "external-provider-simulator"})
            return

        if path == "/internal/stats":
            if not self._authorize_control():
                return
            with STATE.lock:
                snap = {"modes": dict(STATE.modes), "stats": dict(STATE.stats)}
                snap["stats"]["settled_charges"] = sum(
                    tx["tx_state"] == "SETTLED" for tx in STATE.payments_by_idem_key.values()
                )
            self._send_json(200, snap)
            return

        if path.startswith("/ext/shipping/v1/shipments/"):
            if not self._check_provider_auth_and_track("shipping"):
                return
            if not self._apply_fault_policy("shipping"):
                return
            order_code = path.rsplit("/", 1)[-1].strip()
            with STATE.lock:
                found = STATE.shipments_by_order.get(order_code)
            if not found:
                self._send_json(404, {"provider_error": "SHIPMENT_NOT_FOUND", "order_code": order_code})
                return
            self._send_json(200, found)
            return

        if path.startswith("/ext/payment/v1/charges/by-key/"):
            if not self._check_provider_auth_and_track("payment"):
                return
            # Reconciliation endpoint intentionally stays responsive unless PERSISTENT_FAILURE is active
            with STATE.lock:
                p_mode = STATE.modes["payment"]["mode"]
            if p_mode == "PERSISTENT_FAILURE":
                self._send_json(503, {"provider_error": "PAYMENT_SERVICE_UNAVAILABLE"})
                return
            idem_key = path.rsplit("/", 1)[-1].strip()
            with STATE.lock:
                tx = STATE.payments_by_idem_key.get(idem_key)
            if not tx:
                self._send_json(404, {"provider_error": "CHARGE_NOT_FOUND", "idempotency_key": idem_key})
                return
            self._send_json(200, tx)
            return

        if path.startswith("/ext/legacy-shop/v1/orders/"):
            if not self._check_provider_auth_and_track("legacy"):
                return
            if not self._apply_fault_policy("legacy"):
                return
            ma_don = path.rsplit("/", 1)[-1].strip()
            with STATE.lock:
                legacy = STATE.legacy_orders.get(ma_don)
            if not legacy:
                self._send_json(404, {"Loi": "KHONG_TIM_THAY_DON", "MaDon": ma_don})
                return
            self._send_json(200, legacy)
            return

        self._send_json(404, {"provider_error": "UNKNOWN_ENDPOINT", "path": path})

    def do_POST(self) -> None:
        parsed = urlparse(self.path)
        path = parsed.path
        # Always drain POST request body upfront so HTTP/1.1 keep-alive connections remain cleanly framed
        # even when early auth, rate-limit (429), or fault-injection (503) responses are returned.
        body = self._read_json()

        if path == "/internal/fault-control":
            if not self._authorize_control():
                return
            payload = body
            if payload.get("reset"):
                STATE.reset_for_test()
                self._send_json(200, {"reset": True})
                return
            service = str(payload.get("service", "")).strip().lower()
            mode = str(payload.get("mode", "NORMAL")).strip().upper()
            if service not in STATE.modes or mode not in VALID_MODES:
                self._send_json(400, {"error": "Invalid service or mode"})
                return
            with STATE.lock:
                STATE.modes[service] = {
                    "mode": mode,
                    "delay_ms": int(payload.get("delayMs", 1500)),
                    "transient_failures_left": int(payload.get("transientFailures", 2)),
                }
                if "emailQuotaRps" in payload:
                    STATE.email_quota_rps = max(1, int(payload["emailQuotaRps"]))
                if "seedLegacyOrder" in payload and isinstance(payload["seedLegacyOrder"], dict):
                    lo = payload["seedLegacyOrder"]
                    STATE.legacy_orders[str(lo["MaDon"])] = lo
            self._send_json(200, {"service": service, "configured": STATE.modes[service]})
            return

        if path == "/ext/shipping/v1/fee-quote":
            if not self._check_provider_auth_and_track("shipping"):
                return
            if not self._apply_fault_policy("shipping"):
                return
            addr = str(body.get("destination_addr", "")).strip()
            item_count = max(1, int(body.get("item_count", 1)))
            if not addr:
                self._send_json(400, {"provider_error": "MISSING_DESTINATION"})
                return
            # Fee in XU (1 VND = 100 XU): base 25,000 VND + 5,000 VND per extra item
            fee_vnd = 25000 + max(0, item_count - 1) * 5000
            if "hà nội" in addr.lower() or "hanoi" in addr.lower():
                est_days = 2
            else:
                fee_vnd += 10000
                est_days = 4
            self._send_json(200, {
                "quote_ref": "QT-" + uuid.uuid4().hex[:10].upper(),
                "shipping_fee": fee_vnd * 100,
                "currency_unit": "XU",
                "estimated_delivery_days": est_days,
                "carrier_region_tag": "VN-DOMESTIC-V2",
            })
            return

        if path == "/ext/shipping/v1/shipments":
            if not self._check_provider_auth_and_track("shipping"):
                return
            if not self._apply_fault_policy("shipping"):
                return
            order_code = str(body.get("order_code", "")).strip()
            receiver = body.get("receiver_info") or {}
            if not order_code or not receiver.get("addr_text"):
                self._send_json(400, {"provider_error": "INVALID_SHIPMENT_PAYLOAD"})
                return
            with STATE.lock:
                existing = STATE.shipments_by_order.get(order_code)
                if existing is None:
                    existing = {
                        "waybill_no": "WB-" + uuid.uuid4().hex[:10].upper(),
                        "order_code": order_code,
                        "receiver_info": receiver,
                        "shipping_fee": int(body.get("shipping_fee_xu", 3000000)),
                        "currency_unit": "XU",
                        "status_code": "WAITING_PICKUP",
                        "hub_code": "HN-SORT-01",
                    }
                    STATE.shipments_by_order[order_code] = existing
                    STATE.persist_locked()
            self._send_json(200, existing)
            return

        if path.startswith("/ext/shipping/v1/shipments/") and path.endswith("/advance"):
            if not self._check_provider_auth_and_track("shipping"):
                return
            parts = path.split("/")
            order_code = parts[-2]
            next_code = str(body.get("status_code", "IN_TRANSIT")).strip().upper()
            with STATE.lock:
                shp = STATE.shipments_by_order.get(order_code)
                if not shp:
                    self._send_json(404, {"provider_error": "SHIPMENT_NOT_FOUND"})
                    return
                shp["status_code"] = next_code
                STATE.persist_locked()
            self._send_json(200, shp)
            return

        if path == "/ext/payment/v1/charges":
            if not self._check_provider_auth_and_track("payment"):
                return
            idem_key = (self.headers.get("X-Idempotency-Key") or "").strip()
            if not idem_key:
                self._send_json(400, {"provider_error": "MISSING_IDEMPOTENCY_KEY"})
                return
            order_ref = str(body.get("merchant_order_ref", "")).strip()
            amount_minor = int(body.get("charge_amount_minor", 0))
            currency = str(body.get("iso_currency", "VND")).strip().upper()
            token = str(body.get("payment_token", "tok_ok")).strip()

            if amount_minor <= 0 or currency != "VND" or not order_ref:
                self._send_json(400, {"provider_error": "INVALID_CHARGE_PARAMETERS"})
                return

            fingerprint = [order_ref, amount_minor, currency, token]
            with STATE.lock:
                prev_fp = STATE.payment_fingerprints.get(idem_key)
                if prev_fp is not None and prev_fp != fingerprint:
                    self._send_json(409, {
                        "provider_error": "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH",
                        "idempotency_key": idem_key,
                    })
                    return

            if token == "tok_decline":
                declined = {
                    "provider_tx_id": "TX-DEC-" + uuid.uuid4().hex[:10].upper(),
                    "merchant_order_ref": order_ref,
                    "approved_amount_minor": 0,
                    "iso_currency": currency,
                    "tx_state": "DECLINED",
                    "decline_code": "CARD_DECLINED_BY_ISSUER",
                }
                with STATE.lock:
                    prev_fp = STATE.payment_fingerprints.get(idem_key)
                    if prev_fp is not None and prev_fp != fingerprint:
                        self._send_json(409, {
                            "provider_error": "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH",
                            "idempotency_key": idem_key,
                        })
                        return
                    STATE.payment_fingerprints.setdefault(idem_key, fingerprint)
                    receipt = STATE.payments_by_idem_key.setdefault(idem_key, declined)
                    STATE.persist_locked()
                self._send_json(422 if receipt["tx_state"] == "DECLINED" else 200, receipt)
                return

            def record_settled_before_slow_return() -> None:
                with STATE.lock:
                    if idem_key not in STATE.payments_by_idem_key:
                        STATE.payment_fingerprints[idem_key] = fingerprint
                        STATE.payments_by_idem_key[idem_key] = {
                            "provider_tx_id": "TX-" + uuid.uuid4().hex[:12].upper(),
                            "merchant_order_ref": order_ref,
                            "approved_amount_minor": amount_minor,
                            "iso_currency": currency,
                            "tx_state": "SETTLED",
                        }
                        STATE.persist_locked()

            if not self._apply_fault_policy("payment", before_sleep_hook=record_settled_before_slow_return):
                return

            record_settled_before_slow_return()
            with STATE.lock:
                tx = STATE.payments_by_idem_key[idem_key]
            self._send_json(422 if tx["tx_state"] == "DECLINED" else 200, tx)
            return

        if path == "/ext/email/v1/send":
            if not self._check_provider_auth_and_track("email"):
                return
            if not self._apply_fault_policy("email"):
                return
            idem_key = (self.headers.get("X-Idempotency-Key") or "").strip()
            now = time.monotonic()
            with STATE.lock:
                if idem_key and idem_key in STATE.emails_by_idem_key:
                    self._send_json(200, STATE.emails_by_idem_key[idem_key])
                    return
                while STATE.email_timestamps and (now - STATE.email_timestamps[0]) >= 1.0:
                    STATE.email_timestamps.popleft()
                if len(STATE.email_timestamps) >= STATE.email_quota_rps:
                    STATE.stats["email_429_rejected"] += 1
                    self._send_json(
                        429,
                        {"provider_error": "EMAIL_QUOTA_EXCEEDED", "quota_rps": STATE.email_quota_rps},
                        extra_headers={"Retry-After": "1"},
                    )
                    return
                STATE.email_timestamps.append(now)
                STATE.stats["email_accepted"] += 1
                receipt = {
                    "message_id": "EM-" + uuid.uuid4().hex[:10].upper(),
                    "recipient": body.get("to_email"),
                    "delivery_state": "QUEUED_AT_PROVIDER",
                }
                if idem_key:
                    STATE.emails_by_idem_key[idem_key] = receipt
                    STATE.persist_locked()
            self._send_json(200, receipt)
            return

        self._send_json(404, {"provider_error": "UNKNOWN_ENDPOINT", "path": path})

    def _authorize_control(self) -> bool:
        if not STATE.fault_control_enabled:
            self._send_json(403, {"error": "Fault injection control is disabled in production profile"})
            return False
        token = (self.headers.get("X-Sim-Control-Token") or "").strip()
        if token != STATE.control_token:
            self._send_json(403, {"error": "Invalid X-Sim-Control-Token"})
            return False
        return True


def main() -> None:
    host = os.environ.get("SIMULATOR_BIND_HOST", "0.0.0.0")
    port = int(os.environ.get("SIMULATOR_PORT", "8090"))
    server = ThreadingHTTPServer((host, port), SimulatorHandler)
    print(f"External Provider Simulator listening on {host}:{port}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
