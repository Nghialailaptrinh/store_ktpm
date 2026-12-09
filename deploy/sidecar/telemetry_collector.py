"""Lightweight Observability Sidecar (shares network_mode: 'service:api').

Scrapes runtime SQL, cache, and HikariCP telemetry headers from 127.0.0.1:8080/api/health
without adding monitoring agents or infrastructure coupling inside Java domain/application code.
"""
import json
import os
import time
import urllib.request
from datetime import datetime, timezone

TARGET_URL = os.environ.get("SIDECAR_TARGET_URL", "http://127.0.0.1:8080/api/health")
INTERVAL_SEC = max(2, int(os.environ.get("SIDECAR_INTERVAL_SEC", "10")))
OUTPUT_FILE = os.environ.get("SIDECAR_LOG_PATH", "/tmp/api-telemetry.jsonl")


def collect_once() -> dict:
    req = urllib.request.Request(TARGET_URL, method="GET")
    with urllib.request.urlopen(req, timeout=3) as resp:
        headers = {k.lower(): v for k, v in resp.headers.items()}
        body = json.loads(resp.read().decode("utf-8"))
        return {
            "timestamp": datetime.now(timezone.utc).isoformat(),
            "status": body.get("status", "UNKNOWN"),
            "sqlQueries": int(headers.get("x-telemetry-sql-queries", "0")),
            "sqlTimeMicros": int(headers.get("x-telemetry-sql-time-micros", "0")),
            "cacheHits": int(headers.get("x-telemetry-cache-hits", "0")),
            "cacheMisses": int(headers.get("x-telemetry-cache-misses", "0")),
            "cacheHitRate": float(headers.get("x-telemetry-cache-hit-rate", "0.0")),
            "poolActive": int(headers.get("x-telemetry-pool-active", "0")),
            "poolTotal": int(headers.get("x-telemetry-pool-total", "0")),
            "poolWaiting": int(headers.get("x-telemetry-pool-waiting", "0")),
        }


def main() -> None:
    while True:
        try:
            record = collect_once()
            line = json.dumps(record, ensure_ascii=False)
            print(line, flush=True)
            with open(OUTPUT_FILE, "a", encoding="utf-8") as handle:
                handle.write(line + "\n")
        except Exception as exc:  # noqa: BLE001 - sidecar must never crash primary pod
            print(json.dumps({"timestamp": datetime.now(timezone.utc).isoformat(), "sidecarError": str(exc)}), flush=True)
        time.sleep(INTERVAL_SEC)


if __name__ == "__main__":
    main()
