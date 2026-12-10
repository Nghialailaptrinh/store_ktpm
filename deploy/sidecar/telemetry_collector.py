"""Observability Sidecar (shares network_mode: 'service:api') - F05 & H05.

Reads the canonical internal telemetry endpoint 127.0.0.1:8080/api/internal/telemetry:
- Public /api/health never exposes internal SQL/Pool/Cache metrics.
- Never substitutes fake 0 when a metric header is missing (records None / null).
- Distinguishes 0 (measured zero), None (unavailable), and metric parse/scrape errors.
- Enforces bounded log rotation (SIDECAR_MAX_LOG_BYTES) so disk usage never grows unbounded.
- Never logs JWTs, passwords, or customer PII.
"""
import json
import os
from pathlib import Path
import socket
import time
import urllib.request
from datetime import datetime, timezone


TARGET_URL = os.environ.get("SIDECAR_TARGET_URL", "http://127.0.0.1:8080/api/internal/telemetry")
INTERVAL_SEC = max(2, int(os.environ.get("SIDECAR_INTERVAL_SEC", "10")))
OUTPUT_FILE = os.environ.get("SIDECAR_LOG_PATH", "/tmp/api-telemetry.jsonl")
MAX_LOG_BYTES = max(4096, int(os.environ.get("SIDECAR_MAX_LOG_BYTES", str(2 * 1024 * 1024))))
INSTANCE_ID = os.environ.get("SIDECAR_INSTANCE_ID", socket.gethostname())
ENVIRONMENT = os.environ.get("SIDECAR_ENV", "docker-cluster")


def parse_optional_int(headers: dict, header_name: str, errors: list) -> int | None:
    raw = headers.get(header_name.lower())
    if raw is None or raw == "":
        return None
    try:
        return int(raw)
    except ValueError:
        errors.append(f"Invalid int header {header_name}={raw!r}")
        return None


def parse_optional_float(headers: dict, header_name: str, errors: list) -> float | None:
    raw = headers.get(header_name.lower())
    if raw is None or raw == "":
        return None
    try:
        return float(raw)
    except ValueError:
        errors.append(f"Invalid float header {header_name}={raw!r}")
        return None


def parse_optional_bool(headers: dict, header_name: str, errors: list) -> bool | None:
    raw = headers.get(header_name.lower())
    if raw is None or raw == "":
        return None
    lowered = raw.strip().lower()
    if lowered == "true":
        return True
    if lowered == "false":
        return False
    errors.append(f"Invalid bool header {header_name}={raw!r}")
    return None


def parse_telemetry_response(raw_headers: dict, body_bytes: bytes) -> dict:
    headers = {k.lower(): v for k, v in raw_headers.items()}
    errors: list[str] = []
    try:
        body = json.loads(body_bytes.decode("utf-8")) if body_bytes else {}
    except Exception as exc:  # noqa: BLE001
        body = {}
        errors.append(f"Invalid JSON body: {exc}")

    record = {
        "timestamp": datetime.now(timezone.utc).isoformat(),
        "instance": INSTANCE_ID,
        "environment": ENVIRONMENT,
        "status": body.get("status", "UNKNOWN"),
        "sqlQueries": parse_optional_int(headers, "X-Sql-Queries", errors),
        "sqlTimeMicros": parse_optional_int(headers, "X-Sql-Time-Us", errors),
        "primarySqlQueries": parse_optional_int(headers, "X-Primary-Sql-Queries", errors),
        "primarySqlTimeMicros": parse_optional_int(headers, "X-Primary-Sql-Time-Us", errors),
        "replicaSqlQueries": parse_optional_int(headers, "X-Replica-Sql-Queries", errors),
        "replicaSqlTimeMicros": parse_optional_int(headers, "X-Replica-Sql-Time-Us", errors),
        "cacheHits": parse_optional_int(headers, "X-Cache-Hits", errors),
        "cacheMisses": parse_optional_int(headers, "X-Cache-Misses", errors),
        "cacheEvictions": parse_optional_int(headers, "X-Cache-Evictions", errors),
        "cacheHitRate": parse_optional_float(headers, "X-Cache-Hit-Rate", errors),
        "poolActive": parse_optional_int(headers, "X-Pool-Active", errors),
        "poolIdle": parse_optional_int(headers, "X-Pool-Idle", errors),
        "poolTotal": parse_optional_int(headers, "X-Pool-Total", errors),
        "poolWaiting": parse_optional_int(headers, "X-Pool-Waiting", errors),
        "clusterEnabled": parse_optional_bool(headers, "X-Cluster-Enabled", errors),
        "replicaPoolActive": parse_optional_int(headers, "X-Replica-Pool-Active", errors),
        "replicaPoolIdle": parse_optional_int(headers, "X-Replica-Pool-Idle", errors),
        "replicaPoolTotal": parse_optional_int(headers, "X-Replica-Pool-Total", errors),
        "replicaPoolWaiting": parse_optional_int(headers, "X-Replica-Pool-Waiting", errors),
        "replicaHealthy": parse_optional_bool(headers, "X-Replica-Healthy", errors),
        "replicaLagSeconds": parse_optional_int(headers, "X-Replica-Lag-Sec", errors),
        "metricErrors": errors if errors else None,
    }
    return record


def write_bounded_jsonl(log_path: str | Path, payload: dict, max_bytes: int = MAX_LOG_BYTES) -> None:
    target = Path(log_path)
    target.parent.mkdir(parents=True, exist_ok=True)
    line = json.dumps(payload, ensure_ascii=False) + "\n"
    encoded = line.encode("utf-8")

    if target.exists() and target.stat().st_size + len(encoded) > max_bytes:
        rotated = target.with_suffix(target.suffix + ".1")
        if rotated.exists():
            rotated.unlink()
        target.replace(rotated)

    with target.open("ab") as handle:
        handle.write(encoded)


DIRECT_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def collect_once(target_url: str = TARGET_URL) -> dict:
    req = urllib.request.Request(target_url, method="GET")
    with DIRECT_OPENER.open(req, timeout=3) as resp:
        return parse_telemetry_response(dict(resp.headers.items()), resp.read())


def main() -> None:
    while True:
        try:
            record = collect_once()
        except Exception as exc:  # noqa: BLE001 - sidecar failure must never stop primary service
            record = {
                "timestamp": datetime.now(timezone.utc).isoformat(),
                "instance": INSTANCE_ID,
                "environment": ENVIRONMENT,
                "status": "SCRAPE_ERROR",
                "sidecarError": type(exc).__name__,
            }
        print(json.dumps(record, ensure_ascii=False), flush=True)
        try:
            write_bounded_jsonl(OUTPUT_FILE, record, MAX_LOG_BYTES)
        except OSError:
            pass
        time.sleep(INTERVAL_SEC)


if __name__ == "__main__":
    main()
