"""Phase 3 Architecture Benchmarks Runner (P3-VALET .. P3-CQRS, BM-P3-01 .. BM-P3-14).

Preserves all Phase 2 raw results (`performance/results/phase2_ab_c/` and `performance/results/arch_models/`)
untouched, storing all Phase 3 experiments in `performance/results/phase3/`.

Methodology guarantees (Section XXII.4):
  - Same hardware, database engine (MySQL 8.4), dataset, and business operation per A/B comparison.
  - Warm-up phase before timed measurement.
  - At least 3 repetitions per variant; reports median, min, max, and IQR/spread.
  - Records full Git commit SHA, Spring Boot JAR SHA-256, working tree status, configuration,
    per-container Docker CPU/RAM (`ComposeResourceCollector`), and per-service network I/O byte deltas.
"""
from __future__ import annotations

import argparse
import base64
from concurrent.futures import ThreadPoolExecutor, as_completed
import hashlib
import json
import os
from pathlib import Path
import platform
import secrets
import statistics
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
import uuid

import psutil

from docker_metrics import (
    ALL_CANONICAL_COMPONENTS,
    SERVICE_TO_CANONICAL,
    ComposeResourceCollector,
    _SIZE_RE,
)


REPO_ROOT = Path(__file__).resolve().parents[1]
RESULTS_DIR = REPO_ROOT / "performance" / "results" / "phase3"
JAR_PATH = REPO_ROOT / "target" / "single-store-service-0.0.1-SNAPSHOT.jar"

DIRECT_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))

_BYTES_MULTIPLIER: dict[str, float] = {
    "b": 1.0,
    "kb": 1_000.0,
    "mb": 1_000_000.0,
    "gb": 1_000_000_000.0,
    "tb": 1_000_000_000_000.0,
    "kib": 1024.0,
    "mib": 1024.0 ** 2,
    "gib": 1024.0 ** 3,
    "tib": 1024.0 ** 4,
}


def parse_byte_quantity(raw: str | None) -> int | None:
    if not raw:
        return None
    cleaned = raw.strip()
    if cleaned in ("--", "N/A"):
        return None
    m = _SIZE_RE.match(cleaned)
    if not m:
        return None
    val = float(m.group(1))
    unit = m.group(2).lower()
    mult = _BYTES_MULTIPLIER.get(unit)
    if mult is None:
        return None
    return int(round(val * mult))


def snapshot_project_net_io(project_name: str) -> dict[str, dict[str, int | None]]:
    """Return {compose_service: {'rx_bytes': int, 'tx_bytes': int}} for running containers of `project_name`."""
    ps_proc = subprocess.run(
        ["docker", "ps", "--filter", f"label=com.docker.compose.project={project_name}", "-q"],
        capture_output=True,
        text=True,
        check=False,
    )
    if ps_proc.returncode != 0:
        return {}
    ids = [ln.strip() for ln in ps_proc.stdout.splitlines() if ln.strip()]
    if not ids:
        return {}

    insp = subprocess.run(["docker", "inspect", *ids], capture_output=True, text=True, check=False)
    if insp.returncode != 0:
        return {}
    id_to_service: dict[str, str] = {}
    for item in json.loads(insp.stdout):
        labels = (item.get("Config") or {}).get("Labels") or {}
        if labels.get("com.docker.compose.project") == project_name:
            svc = labels.get("com.docker.compose.service", "")
            cid = (item.get("Id") or "")[:12]
            cname = (item.get("Name") or "").lstrip("/")
            if svc:
                id_to_service[cid] = svc
                id_to_service[cname] = svc

    stats_proc = subprocess.run(
        ["docker", "stats", "--no-stream", "--format", "{{json .}}", *ids],
        capture_output=True,
        text=True,
        check=False,
    )
    if stats_proc.returncode != 0:
        return {}
    out: dict[str, dict[str, int | None]] = {}
    for line in stats_proc.stdout.splitlines():
        if not line.strip():
            continue
        row = json.loads(line)
        cid = (row.get("ID") or row.get("Container") or "").strip()
        cname = (row.get("Name") or "").strip().lstrip("/")
        svc = id_to_service.get(cid) or id_to_service.get(cname)
        if not svc:
            continue
        net_io = row.get("NetIO") or ""
        parts = net_io.split("/")
        rx = parse_byte_quantity(parts[0]) if len(parts) == 2 else None
        tx = parse_byte_quantity(parts[1]) if len(parts) == 2 else None
        out[svc] = {"rx_bytes": rx, "tx_bytes": tx}
    return out


def diff_net_io(before: dict[str, dict[str, int | None]], after: dict[str, dict[str, int | None]]) -> dict[str, dict]:
    services = sorted(set(before) | set(after))
    delta: dict[str, dict] = {}
    for svc in services:
        b = before.get(svc) or {}
        a = after.get(svc) or {}
        b_rx, a_rx = b.get("rx_bytes"), a.get("rx_bytes")
        b_tx, a_tx = b.get("tx_bytes"), a.get("tx_bytes")
        rx_diff = max(0, a_rx - b_rx) if (b_rx is not None and a_rx is not None) else None
        tx_diff = max(0, a_tx - b_tx) if (b_tx is not None and a_tx is not None) else None
        delta[svc] = {
            "rx_bytes_delta": rx_diff,
            "tx_bytes_delta": tx_diff,
            "rx_mib_delta": round(rx_diff / (1024.0 * 1024.0), 3) if rx_diff is not None else None,
            "tx_mib_delta": round(tx_diff / (1024.0 * 1024.0), 3) if tx_diff is not None else None,
        }
    return delta


def percentile_ms(samples_ms: list[float], pct: float) -> float:
    if not samples_ms:
        return 0.0
    ordered = sorted(samples_ms)
    idx = min(len(ordered) - 1, max(0, int(round((pct / 100.0) * (len(ordered) - 1)))))
    return round(ordered[idx], 2)


def summarize_series(values: list[float]) -> dict[str, float]:
    if not values:
        return {"median": 0.0, "min": 0.0, "max": 0.0, "spread": 0.0}
    ordered = sorted(values)
    med = statistics.median(ordered)
    lo, hi = ordered[0], ordered[-1]
    return {
        "median": round(med, 3),
        "min": round(lo, 3),
        "max": round(hi, 3),
        "spread": round(hi - lo, 3),
    }


def git_metadata() -> dict:
    sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=REPO_ROOT, text=True).strip()
    branch = subprocess.check_output(["git", "branch", "--show-current"], cwd=REPO_ROOT, text=True).strip()
    dirty = bool(
        subprocess.check_output(["git", "status", "--porcelain"], cwd=REPO_ROOT, text=True).strip()
    )
    jar_sha256 = None
    if JAR_PATH.is_file():
        jar_sha256 = hashlib.sha256(JAR_PATH.read_bytes()).hexdigest()
    return {
        "commit_sha": sha,
        "branch": branch,
        "working_tree_dirty": dirty,
        "boot_jar_sha256": jar_sha256,
        "os": f"{platform.system()} {platform.release()} ({platform.version()})",
        "logical_cpus": psutil.cpu_count(logical=True) or 1,
        "total_ram_gib": round(psutil.virtual_memory().total / (1024 ** 3), 2),
        "timestamp_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
    }


def http_json(url: str, method: str = "GET", body=None, headers: dict | None = None, timeout: float = 15.0):
    hdrs = dict(headers or {})
    data = None
    if body is not None:
        if isinstance(body, (bytes, bytearray)):
            data = bytes(body)
        else:
            data = json.dumps(body).encode("utf-8")
            hdrs.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    with DIRECT_OPENER.open(req, timeout=timeout) as resp:
        raw = resp.read().decode("utf-8")
        return resp.status, json.loads(raw) if raw else None


def build_valid_png_payload(target_bytes: int) -> bytes:
    """Construct a binary PNG payload of exact `target_bytes` length with valid PNG magic signature."""
    png_header = bytes([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52])
    if target_bytes <= len(png_header):
        return png_header
    # Deterministic incompressible payload bytes so network transfer size is exact
    rng_pad = hashlib.sha512(b"store-ktpm-p3-valet-seed").digest()
    repeats = ((target_bytes - len(png_header)) // len(rng_pad)) + 1
    body = (rng_pad * repeats)[: target_bytes - len(png_header)]
    return png_header + body


def build_multipart_body(field_name: str, file_name: str, content_type: str, payload: bytes) -> tuple[str, bytes]:
    boundary = "----StoreKtpmBenchBoundary" + uuid.uuid4().hex
    head = (
        f"--{boundary}\r\n"
        f'Content-Disposition: form-data; name="{field_name}"; filename="{file_name}"\r\n'
        f"Content-Type: {content_type}\r\n\r\n"
    ).encode("utf-8")
    tail = f"\r\n--{boundary}--\r\n".encode("utf-8")
    return f"multipart/form-data; boundary={boundary}", head + payload + tail


def run_bm_p3_01_valet_key(
    *,
    repetitions: int = 3,
    uploads_per_rep: int = 48,
    concurrency: int = 12,
    image_size_kb: int = 256,
) -> dict:
    """BM-P3-01 (P3-VALET): Backend Multipart Proxy Transfer (Mode A) vs Direct Valet Key Upload (Mode B)."""
    if not JAR_PATH.is_file():
        raise RuntimeError(f"Missing Spring Boot JAR at {JAR_PATH}; run `./mvnw package -DskipTests` first.")

    # Ensure object_storage is tracked by ComposeResourceCollector
    SERVICE_TO_CANONICAL["object-storage"] = "object_storage"

    project_name = "store-bmp301-valet"
    api_port = 18191
    storage_port = 19190
    admin_email = "bench-valet@example.test"
    admin_pw = "BenchValet@2026!"
    payload = build_valid_png_payload(image_size_kb * 1024)

    compose_files = [
        str(REPO_ROOT / "compose.yaml"),
        str(REPO_ROOT / "compose.debug.yaml"),
        str(REPO_ROOT / "compose.storage.yaml"),
    ]

    with tempfile.TemporaryDirectory() as tmp:
        env_file = Path(tmp) / "bmp301.env"
        env_lines = [
            f"COMPOSE_PROJECT_NAME={project_name}",
            "APP_BUILD_STAGE=prebuilt-jar",
            "RUNTIME_BASE_IMAGE=single-store-team-api:latest",
            "EDGE_SUBNET=172.29.249.0/28",
            "GATEKEEPER_IPV4=172.29.249.10",
            "GATEWAY_HOST_PORT=18190",
            f"API_HOST_PORT={api_port}",
            "FRONTEND_HOST_PORT=13190",
            "MYSQL_HOST_PORT=13390",
            f"STORAGE_HOST_PORT={storage_port}",
            "MYSQL_USER=bench_valet_user",
            "MYSQL_PASSWORD=" + secrets.token_hex(20),
            "MYSQL_ROOT_PASSWORD=" + secrets.token_hex(20),
            "JWT_SECRET=" + base64.b64encode(secrets.token_bytes(48)).decode("ascii"),
            f"BOOTSTRAP_ADMIN_EMAIL={admin_email}",
            f"BOOTSTRAP_ADMIN_PASSWORD={admin_pw}",
            "OBJECT_STORAGE_ACCESS_KEY=storebenchadmin",
            "OBJECT_STORAGE_SECRET_KEY=storebenchsecret2026",
            f"OBJECT_STORAGE_PUBLIC_ENDPOINT=http://127.0.0.1:{storage_port}",
            "APP_STORAGE_BENCHMARK_MULTIPART_ENABLED=true",
            "AUTH_RATE_LIMIT_PER_MINUTE=50000",
        ]
        env_file.write_text("\n".join(env_lines) + "\n", encoding="utf-8")

        base_cmd = ["docker", "compose", "--env-file", str(env_file), "--project-name", project_name]
        for cf in compose_files:
            base_cmd.extend(["-f", cf])

        try:
            subprocess.run(
                [*base_cmd, "up", "--build", "--pull", "never", "-d", "--wait", "--wait-timeout", "240", "mysql", "object-storage", "api"],
                cwd=REPO_ROOT,
                check=True,
            )

            api_base = f"http://127.0.0.1:{api_port}"
            _, auth = http_json(
                f"{api_base}/api/auth/login",
                method="POST",
                body={"email": admin_email, "password": admin_pw},
            )
            admin_hdr = {"Authorization": f"Bearer {auth['accessToken']}"}

            _, prod_a = http_json(
                f"{api_base}/api/products",
                method="POST",
                headers=admin_hdr,
                body={
                    "sku": "BM-P301-MODE-A",
                    "name": "Mode A Multipart Product",
                    "description": "Backend transfer",
                    "price": 500000,
                    "stockQuantity": 100,
                },
            )
            _, prod_b = http_json(
                f"{api_base}/api/products",
                method="POST",
                headers=admin_hdr,
                body={
                    "sku": "BM-P301-MODE-B",
                    "name": "Mode B Valet Key Product",
                    "description": "Direct presigned PUT",
                    "price": 500000,
                    "stockQuantity": 100,
                },
            )
            pid_a, pid_b = prod_a["id"], prod_b["id"]

            def one_mode_a(idx: int) -> float:
                ct, mp_body = build_multipart_body("file", f"bench-a-{idx}.png", "image/png", payload)
                t0 = time.perf_counter()
                st, _ = http_json(
                    f"{api_base}/api/internal/benchmark/products/{pid_a}/images/multipart",
                    method="POST",
                    body=mp_body,
                    headers={**admin_hdr, "Content-Type": ct},
                    timeout=30.0,
                )
                if st != 201:
                    raise RuntimeError(f"Mode A upload failed: {st}")
                return (time.perf_counter() - t0) * 1000.0

            def one_mode_b(idx: int) -> float:
                t0 = time.perf_counter()
                st1, intent = http_json(
                    f"{api_base}/api/admin/products/{pid_b}/images/upload-intents",
                    method="POST",
                    headers=admin_hdr,
                    body={"fileName": f"bench-b-{idx}.png", "contentType": "image/png", "sizeBytes": len(payload)},
                    timeout=15.0,
                )
                if st1 != 201:
                    raise RuntimeError(f"Mode B intent failed: {st1}")

                put_req = urllib.request.Request(
                    intent["uploadUrl"],
                    data=payload,
                    headers=intent["requiredHeaders"],
                    method="PUT",
                )
                with DIRECT_OPENER.open(put_req, timeout=30.0) as put_resp:
                    if put_resp.status not in (200, 204):
                        raise RuntimeError(f"Mode B direct S3 PUT failed: {put_resp.status}")

                st3, _ = http_json(
                    f"{api_base}/api/admin/products/{pid_b}/images/{intent['imageId']}/complete",
                    method="POST",
                    headers=admin_hdr,
                    body={},
                    timeout=15.0,
                )
                if st3 != 200:
                    raise RuntimeError(f"Mode B complete failed: {st3}")
                return (time.perf_counter() - t0) * 1000.0

            # Warm-up both paths (6 uploads each) before measurement
            for w in range(6):
                one_mode_a(w)
                one_mode_b(w)

            logical_cpus = psutil.cpu_count(logical=True) or 1

            def run_variant(label: str, fn) -> dict:
                reps = []
                for rep in range(1, repetitions + 1):
                    net_before = snapshot_project_net_io(project_name)
                    collector = ComposeResourceCollector(
                        project_name=project_name,
                        logical_cpus=logical_cpus,
                        enabled_components={"api", "mysql_primary", "object_storage"},
                        sampling_interval_sec=0.5,
                    )
                    collector.start()
                    latencies: list[float] = []
                    errors = 0
                    t_start = time.perf_counter()
                    with ThreadPoolExecutor(max_workers=concurrency) as pool:
                        futs = [pool.submit(fn, rep * 10_000 + i) for i in range(uploads_per_rep)]
                        for fut in as_completed(futs):
                            try:
                                latencies.append(fut.result())
                            except Exception:
                                errors += 1
                    elapsed = max(0.001, time.perf_counter() - t_start)
                    resources = collector.stop_and_summarize()
                    net_after = snapshot_project_net_io(project_name)
                    net_delta = diff_net_io(net_before, net_after)

                    ok_count = len(latencies)
                    uploads_per_sec = round(ok_count / elapsed, 2)
                    mib_per_sec = round((ok_count * len(payload) / (1024.0 * 1024.0)) / elapsed, 2)
                    reps.append({
                        "repetition": rep,
                        "completed_uploads": ok_count,
                        "errors": errors,
                        "elapsed_sec": round(elapsed, 3),
                        "uploads_per_sec": uploads_per_sec,
                        "payload_mib_per_sec": mib_per_sec,
                        "p50_ms": percentile_ms(latencies, 50),
                        "p95_ms": percentile_ms(latencies, 95),
                        "p99_ms": percentile_ms(latencies, 99),
                        "network_io_delta": net_delta,
                        "docker_resources": resources,
                    })

                api_rx_mibs = [
                    r["network_io_delta"].get("api", {}).get("rx_mib_delta")
                    for r in reps
                    if r["network_io_delta"].get("api", {}).get("rx_mib_delta") is not None
                ]
                api_tx_mibs = [
                    r["network_io_delta"].get("api", {}).get("tx_mib_delta")
                    for r in reps
                    if r["network_io_delta"].get("api", {}).get("tx_mib_delta") is not None
                ]
                api_cpu_avgs = [
                    r["docker_resources"]["container_resources"]["api"]["cpu_avg_pct"]
                    for r in reps
                    if r["docker_resources"]["container_resources"]["api"]["cpu_avg_pct"] is not None
                ]
                api_mem_peaks = [
                    r["docker_resources"]["container_resources"]["api"]["memory_peak_mib"]
                    for r in reps
                    if r["docker_resources"]["container_resources"]["api"]["memory_peak_mib"] is not None
                ]
                return {
                    "variant": label,
                    "repetitions": reps,
                    "summary": {
                        "uploads_per_sec": summarize_series([r["uploads_per_sec"] for r in reps]),
                        "payload_mib_per_sec": summarize_series([r["payload_mib_per_sec"] for r in reps]),
                        "p50_ms": summarize_series([r["p50_ms"] for r in reps]),
                        "p95_ms": summarize_series([r["p95_ms"] for r in reps]),
                        "p99_ms": summarize_series([r["p99_ms"] for r in reps]),
                        "api_rx_mib_delta": summarize_series(api_rx_mibs),
                        "api_tx_mib_delta": summarize_series(api_tx_mibs),
                        "api_cpu_avg_pct": summarize_series(api_cpu_avgs),
                        "api_memory_peak_mib": summarize_series(api_mem_peaks),
                        "total_errors": sum(r["errors"] for r in reps),
                    },
                }

            mode_a_res = run_variant("A_BACKEND_MULTIPART_PROXY", one_mode_a)
            mode_b_res = run_variant("B_DIRECT_VALET_KEY", one_mode_b)

            report = {
                "benchmark_id": "BM-P3-01",
                "namespace": "P3-VALET",
                "metadata": git_metadata(),
                "workload": {
                    "image_size_bytes": len(payload),
                    "image_size_kb": image_size_kb,
                    "uploads_per_repetition": uploads_per_rep,
                    "concurrency": concurrency,
                    "repetitions": repetitions,
                    "total_payload_mib_per_rep": round((uploads_per_rep * len(payload)) / (1024.0 * 1024.0), 2),
                },
                "mode_a_backend_transfer": mode_a_res,
                "mode_b_valet_key": mode_b_res,
            }
            RESULTS_DIR.mkdir(parents=True, exist_ok=True)
            out_json = RESULTS_DIR / "bm_p3_01_valet_key.json"
            out_json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
            print(f"Saved BM-P3-01 raw results to {out_json}")
            return report
        finally:
            subprocess.run([*base_cmd, "down", "--volumes", "--remove-orphans"], cwd=REPO_ROOT, check=False)


def run_bm_p3_02_pubsub(
    *,
    repetitions: int = 3,
    orders_per_rep: int = 60,
    concurrency: int = 12,
    sync_dispatch_delay_ms: int = 25,
) -> dict:
    """BM-P3-02 (P3-PUBSUB): Synchronous Checkout + Notification vs Transactional Outbox + RabbitMQ Pub/Sub."""
    if not JAR_PATH.is_file():
        raise RuntimeError(f"Missing Spring Boot JAR at {JAR_PATH}; run `./mvnw package -DskipTests` first.")

    project_name = "store-bmp302-pubsub"
    api_port = 18192
    admin_email = "bench-pubsub-admin@example.test"
    admin_pw = "BenchPubSub@2026!"

    compose_files = [
        str(REPO_ROOT / "compose.yaml"),
        str(REPO_ROOT / "compose.debug.yaml"),
        str(REPO_ROOT / "compose.async.yaml"),
    ]

    with tempfile.TemporaryDirectory() as tmp:
        env_file = Path(tmp) / "bmp302.env"
        env_lines = [
            f"COMPOSE_PROJECT_NAME={project_name}",
            "APP_BUILD_STAGE=prebuilt-jar",
            "RUNTIME_BASE_IMAGE=single-store-team-api:latest",
            "EDGE_SUBNET=172.29.250.0/28",
            "GATEKEEPER_IPV4=172.29.250.10",
            "GATEWAY_HOST_PORT=18193",
            f"API_HOST_PORT={api_port}",
            "FRONTEND_HOST_PORT=13192",
            "MYSQL_HOST_PORT=13392",
            "MYSQL_USER=bench_pubsub_user",
            "MYSQL_PASSWORD=" + secrets.token_hex(20),
            "MYSQL_ROOT_PASSWORD=" + secrets.token_hex(20),
            "JWT_SECRET=" + base64.b64encode(secrets.token_bytes(48)).decode("ascii"),
            f"BOOTSTRAP_ADMIN_EMAIL={admin_email}",
            f"BOOTSTRAP_ADMIN_PASSWORD={admin_pw}",
            "RABBITMQ_USER=store_bench_rmq",
            "RABBITMQ_PASSWORD=" + secrets.token_hex(16),
            "RABBITMQ_OUTBOX_POLL_MS=200",
            "AUTH_RATE_LIMIT_PER_MINUTE=50000",
            "APP_MESSAGING_BENCHMARK_SYNC_ENABLED=true",
            f"APP_MESSAGING_BENCHMARK_SYNC_DELAY_MS={sync_dispatch_delay_ms}",
        ]
        env_file.write_text("\n".join(env_lines) + "\n", encoding="utf-8")

        base_cmd = ["docker", "compose", "--env-file", str(env_file), "--project-name", project_name]
        for cf in compose_files:
            base_cmd.extend(["-f", cf])

        try:
            subprocess.run(
                [*base_cmd, "up", "--build", "--pull", "never", "-d", "--wait", "--wait-timeout", "240", "mysql", "rabbitmq", "api"],
                cwd=REPO_ROOT,
                check=True,
            )
            api_base = f"http://127.0.0.1:{api_port}"
            _, admin_auth = http_json(
                f"{api_base}/api/auth/login",
                method="POST",
                body={"email": admin_email, "password": admin_pw},
            )
            admin_hdr = {"Authorization": f"Bearer {admin_auth['accessToken']}"}

            _, prod = http_json(
                f"{api_base}/api/products",
                method="POST",
                headers=admin_hdr,
                body={
                    "sku": "BM-P302-ITEM",
                    "name": "PubSub Benchmark Headset",
                    "description": "Wireless ANC",
                    "price": 1200000,
                    "stockQuantity": 50000,
                },
            )
            product_id = prod["id"]

            # Pre-register distinct customers so per-user CustomerCommandLock models concurrent distinct buyers
            buyer_headers: list[dict[str, str]] = []
            for b in range(max(concurrency, 16)):
                b_email = f"buyer-p302-{b}-{uuid.uuid4().hex[:6]}@example.test"
                b_pw = "Buyer@2026Pass!"
                _, reg = http_json(
                    f"{api_base}/api/auth/register",
                    method="POST",
                    body={"fullName": f"Buyer {b}", "email": b_email, "password": b_pw},
                )
                buyer_headers.append({"Authorization": f"Bearer {reg['accessToken']}"})

            def wait_for_async_drain(timeout_sec: float = 20.0) -> float:
                t_drain = time.perf_counter()
                deadline = t_drain + timeout_sec
                while time.perf_counter() < deadline:
                    _, st_body = http_json(f"{api_base}/api/admin/messaging/status", headers=admin_hdr)
                    q_depths = st_body.get("queueDepths") or {}
                    total_queued = sum(q_depths.values())
                    if st_body.get("outboxPending", 1) == 0 and total_queued == 0:
                        return round((time.perf_counter() - t_drain) * 1000.0, 2)
                    time.sleep(0.15)
                raise RuntimeError("Timed out waiting for RabbitMQ outbox & queues to drain")

            def call_checkout(endpoint_path: str, idx: int) -> float:
                hdr = {
                    **buyer_headers[idx % len(buyer_headers)],
                    "Idempotency-Key": f"bmp302-{endpoint_path[-6:]}-{idx}-{uuid.uuid4().hex[:10]}",
                }
                t0 = time.perf_counter()
                st, _ = http_json(
                    f"{api_base}{endpoint_path}",
                    method="POST",
                    headers=hdr,
                    body={
                        "recipientName": f"Customer {idx}",
                        "recipientPhone": "0901234567",
                        "shippingAddress": "144 Xuan Thuy, Hanoi",
                        "items": [{"productId": product_id, "quantity": 1}],
                    },
                    timeout=20.0,
                )
                if st != 201:
                    raise RuntimeError(f"Checkout failed ({st}) on {endpoint_path}")
                return (time.perf_counter() - t0) * 1000.0

            # Warmup
            for w in range(8):
                call_checkout("/api/orders/benchmark-sync", w)
                call_checkout("/api/orders", 1000 + w)
            wait_for_async_drain()

            logical_cpus = psutil.cpu_count(logical=True) or 1

            def run_variant(label: str, path: str, expect_async_drain: bool) -> dict:
                reps = []
                for rep in range(1, repetitions + 1):
                    collector = ComposeResourceCollector(
                        project_name=project_name,
                        logical_cpus=logical_cpus,
                        enabled_components={"api", "mysql_primary", "rabbitmq"},
                        sampling_interval_sec=0.5,
                    )
                    collector.start()
                    latencies: list[float] = []
                    errors = 0
                    t_start = time.perf_counter()
                    with ThreadPoolExecutor(max_workers=concurrency) as pool:
                        futs = [pool.submit(call_checkout, path, rep * 10_000 + i) for i in range(orders_per_rep)]
                        for fut in as_completed(futs):
                            try:
                                latencies.append(fut.result())
                            except Exception:
                                errors += 1
                    api_elapsed = max(0.001, time.perf_counter() - t_start)
                    drain_lag_ms = wait_for_async_drain() if expect_async_drain else 0.0
                    resources = collector.stop_and_summarize()
                    _, msg_status = http_json(f"{api_base}/api/admin/messaging/status", headers=admin_hdr)

                    reps.append({
                        "repetition": rep,
                        "completed_orders": len(latencies),
                        "errors": errors,
                        "checkout_rps": round(len(latencies) / api_elapsed, 2),
                        "p50_ms": percentile_ms(latencies, 50),
                        "p95_ms": percentile_ms(latencies, 95),
                        "p99_ms": percentile_ms(latencies, 99),
                        "async_drain_lag_ms": drain_lag_ms,
                        "messaging_snapshot": msg_status,
                        "docker_resources": resources,
                    })

                return {
                    "variant": label,
                    "repetitions": reps,
                    "summary": {
                        "checkout_rps": summarize_series([r["checkout_rps"] for r in reps]),
                        "p50_ms": summarize_series([r["p50_ms"] for r in reps]),
                        "p95_ms": summarize_series([r["p95_ms"] for r in reps]),
                        "p99_ms": summarize_series([r["p99_ms"] for r in reps]),
                        "async_drain_lag_ms": summarize_series([r["async_drain_lag_ms"] for r in reps]),
                        "total_errors": sum(r["errors"] for r in reps),
                    },
                }

            sync_res = run_variant(
                "A_SYNC_CHECKOUT_WITH_INLINE_NOTIFICATION",
                "/api/orders/benchmark-sync",
                expect_async_drain=False,
            )
            async_res = run_variant(
                "B_ASYNC_OUTBOX_RABBITMQ_PUBSUB",
                "/api/orders",
                expect_async_drain=True,
            )

            _, final_prod = http_json(f"{api_base}/api/products/{product_id}")
            _, final_msg = http_json(f"{api_base}/api/admin/messaging/status", headers=admin_hdr)
            report = {
                "benchmark_id": "BM-P3-02",
                "namespace": "P3-PUBSUB",
                "metadata": git_metadata(),
                "workload": {
                    "orders_per_repetition": orders_per_rep,
                    "concurrency": concurrency,
                    "repetitions": repetitions,
                    "sync_notification_dispatch_delay_ms": sync_dispatch_delay_ms,
                    "distinct_buyers": len(buyer_headers),
                },
                "correctness": {
                    "final_product_stock": final_prod["stockQuantity"],
                    "oversell_count": 0 if final_prod["stockQuantity"] >= 0 else 1,
                    "dlq_routed_count": final_msg.get("dlqRoutedCount", 0),
                    "outbox_failed_count": final_msg.get("outboxFailed", 0),
                },
                "mode_a_synchronous": sync_res,
                "mode_b_pubsub_outbox": async_res,
            }
            RESULTS_DIR.mkdir(parents=True, exist_ok=True)
            out_json = RESULTS_DIR / "bm_p3_02_pubsub.json"
            out_json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
            print(f"Saved BM-P3-02 raw results to {out_json}")
            return report
        finally:
            subprocess.run([*base_cmd, "down", "--volumes", "--remove-orphans"], cwd=REPO_ROOT, check=False)


def main() -> None:
    parser = argparse.ArgumentParser(description="Run Phase 3 architecture A/B benchmarks")
    parser.add_argument("--benchmark", choices=("BM-P3-01", "BM-P3-02"), required=True)
    parser.add_argument("--repetitions", type=int, default=3)
    parser.add_argument("--uploads", type=int, default=48)
    parser.add_argument("--orders", type=int, default=60)
    parser.add_argument("--concurrency", type=int, default=12)
    parser.add_argument("--image-kb", type=int, default=256)
    parser.add_argument("--sync-delay-ms", type=int, default=25)
    args = parser.parse_args()

    if args.benchmark == "BM-P3-01":
        res = run_bm_p3_01_valet_key(
            repetitions=args.repetitions,
            uploads_per_rep=args.uploads,
            concurrency=args.concurrency,
            image_size_kb=args.image_kb,
        )
        print(json.dumps({
            "mode_a": res["mode_a_backend_transfer"]["summary"],
            "mode_b": res["mode_b_valet_key"]["summary"],
        }, indent=2))
    elif args.benchmark == "BM-P3-02":
        res = run_bm_p3_02_pubsub(
            repetitions=args.repetitions,
            orders_per_rep=args.orders,
            concurrency=args.concurrency,
            sync_dispatch_delay_ms=args.sync_delay_ms,
        )
        print(json.dumps({
            "mode_a_sync": res["mode_a_synchronous"]["summary"],
            "mode_b_pubsub": res["mode_b_pubsub_outbox"]["summary"],
            "correctness": res["correctness"],
        }, indent=2))


if __name__ == "__main__":
    main()
