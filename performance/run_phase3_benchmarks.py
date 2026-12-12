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


def _mysql_exec_scalar(project_name: str, root_pw: str, sql: str) -> str:
    cid_proc = subprocess.run(
        [
            "docker", "ps",
            "--filter", f"label=com.docker.compose.project={project_name}",
            "--filter", "label=com.docker.compose.service=mysql",
            "-q",
        ],
        capture_output=True,
        text=True,
        check=True,
    )
    cid = cid_proc.stdout.strip().splitlines()[0]
    proc = subprocess.run(
        [
            "docker", "exec", "-e", f"MYSQL_PWD={root_pw}", cid,
            "mysql", "-uroot", "-N", "-B", "single_store_team", "-e", sql,
        ],
        capture_output=True,
        text=True,
        check=True,
    )
    return proc.stdout.strip()


def _mysql_questions_count(project_name: str, root_pw: str) -> int:
    raw = _mysql_exec_scalar(
        project_name,
        root_pw,
        "SHOW GLOBAL STATUS LIKE 'Questions'",
    )
    parts = raw.split()
    return int(parts[-1]) if parts else 0


def _mysql_threads_connected(project_name: str, root_pw: str) -> int:
    raw = _mysql_exec_scalar(
        project_name,
        root_pw,
        "SHOW GLOBAL STATUS LIKE 'Threads_connected'",
    )
    parts = raw.split()
    return int(parts[-1]) if parts else 0


def _await_jobs_completed(
    api_base: str,
    admin_hdr: dict[str, str],
    job_ids: list[str],
    t_submit_map: dict[str, float],
    timeout_sec: float = 120.0,
) -> dict:
    pending = set(job_ids)
    completion_latencies_ms: dict[str, float] = {}
    worker_ids: set[str] = set()
    peak_queue_depth = 0
    peak_oldest_age_ms = 0
    failed = 0
    deadline = time.perf_counter() + timeout_sec

    while pending and time.perf_counter() < deadline:
        try:
            _, tel = http_json(f"{api_base}/api/admin/jobs/queue-telemetry", headers=admin_hdr)
            if tel:
                qd = sum((tel.get("queueDepths") or {}).values())
                peak_queue_depth = max(peak_queue_depth, qd)
                peak_oldest_age_ms = max(peak_oldest_age_ms, int(tel.get("oldestQueuedJobAgeMs") or 0))
        except Exception:
            pass

        for jid in list(pending):
            _, detail = http_json(f"{api_base}/api/admin/jobs/{jid}", headers=admin_hdr, timeout=15.0)
            st = detail["status"]
            if st in ("SUCCEEDED", "FAILED", "CANCELLED"):
                pending.remove(jid)
                completion_latencies_ms[jid] = round((time.perf_counter() - t_submit_map[jid]) * 1000.0, 2)
                if detail.get("workerId"):
                    worker_ids.add(detail["workerId"].split(":")[0])
                if st != "SUCCEEDED":
                    failed += 1
        if pending:
            time.sleep(0.12)

    if pending:
        raise RuntimeError(f"Timed out waiting for {len(pending)} background jobs to finish")

    ordered_lats = [completion_latencies_ms[j] for j in job_ids]
    return {
        "completion_latencies_ms": ordered_lats,
        "completion_p50_ms": percentile_ms(ordered_lats, 50),
        "completion_p95_ms": percentile_ms(ordered_lats, 95),
        "completion_p99_ms": percentile_ms(ordered_lats, 99),
        "participating_workers": sorted(worker_ids),
        "peak_queue_depth": peak_queue_depth,
        "peak_oldest_message_age_ms": peak_oldest_age_ms,
        "failed_jobs": failed,
    }


def run_bm_p3_03_load_leveling(
    *,
    repetitions: int = 3,
    burst_jobs: int = 36,
    job_concurrency: int = 12,
    work_delay_ms: int = 90,
) -> dict:
    """BM-P3-03 (P3-QUEUE): Burst Background Jobs without Queue (Sync) vs Queue-Based Load Leveling."""
    if not JAR_PATH.is_file():
        raise RuntimeError(f"Missing Spring Boot JAR at {JAR_PATH}")

    project_name = "store-bmp303-queue"
    api_port = 18194
    storage_port = 19194
    admin_email = "bench-p303@example.test"
    admin_pw = "BenchQueue@2026!"
    root_pw = secrets.token_hex(20)

    compose_files = [
        str(REPO_ROOT / "compose.yaml"),
        str(REPO_ROOT / "compose.debug.yaml"),
        str(REPO_ROOT / "compose.storage.yaml"),
        str(REPO_ROOT / "compose.async.yaml"),
        str(REPO_ROOT / "compose.workers.yaml"),
    ]

    with tempfile.TemporaryDirectory() as tmp:
        env_file = Path(tmp) / "bmp303.env"
        env_lines = [
            f"COMPOSE_PROJECT_NAME={project_name}",
            "APP_BUILD_STAGE=prebuilt-jar",
            "RUNTIME_BASE_IMAGE=single-store-team-api:latest",
            "EDGE_SUBNET=172.29.251.0/28",
            "GATEKEEPER_IPV4=172.29.251.10",
            "GATEWAY_HOST_PORT=18195",
            f"API_HOST_PORT={api_port}",
            "FRONTEND_HOST_PORT=13194",
            "MYSQL_HOST_PORT=13394",
            f"STORAGE_HOST_PORT={storage_port}",
            "MYSQL_USER=bench_p303_user",
            "MYSQL_PASSWORD=" + secrets.token_hex(20),
            f"MYSQL_ROOT_PASSWORD={root_pw}",
            "JWT_SECRET=" + base64.b64encode(secrets.token_bytes(48)).decode("ascii"),
            f"BOOTSTRAP_ADMIN_EMAIL={admin_email}",
            f"BOOTSTRAP_ADMIN_PASSWORD={admin_pw}",
            "RABBITMQ_USER=store_p303_rmq",
            "RABBITMQ_PASSWORD=" + secrets.token_hex(16),
            "OBJECT_STORAGE_ACCESS_KEY=storebenchadmin",
            "OBJECT_STORAGE_SECRET_KEY=storebenchsecret2026",
            f"OBJECT_STORAGE_PUBLIC_ENDPOINT=http://127.0.0.1:{storage_port}",
            "SERVER_MAX_THREADS=16",
            "DB_POOL_MAX_SIZE=12",
            "AUTH_RATE_LIMIT_PER_MINUTE=50000",
            "APP_JOBS_BENCHMARK_SYNC_ENABLED=true",
            f"APP_JOBS_SIMULATED_WORK_DELAY_MS={work_delay_ms}",
            "WORKER_LOW_CONCURRENCY=2",
        ]
        env_file.write_text("\n".join(env_lines) + "\n", encoding="utf-8")

        base_cmd = ["docker", "compose", "--env-file", str(env_file), "--project-name", project_name]
        for cf in compose_files:
            base_cmd.extend(["-f", cf])

        try:
            subprocess.run(
                [
                    *base_cmd, "up", "--build", "--pull", "never", "-d", "--wait", "--wait-timeout", "240",
                    "--scale", "job-worker=2", "mysql", "object-storage", "rabbitmq", "api", "job-worker",
                ],
                cwd=REPO_ROOT,
                check=True,
            )
            api_base = f"http://127.0.0.1:{api_port}"
            _, auth = http_json(f"{api_base}/api/auth/login", method="POST", body={"email": admin_email, "password": admin_pw})
            admin_hdr = {"Authorization": f"Bearer {auth['accessToken']}"}

            # Seed catalog items so concurrent customer reads exercise real queries
            for i in range(15):
                http_json(
                    f"{api_base}/api/products",
                    method="POST",
                    headers=admin_hdr,
                    body={"sku": f"P303-CAT-{i:02d}", "name": f"Catalog Item {i}", "description": "Seed", "price": 250000, "stockQuantity": 80},
                )

            # Warm-up
            for _ in range(4):
                http_json(f"{api_base}/api/admin/benchmark-sync/report", method="POST", headers=admin_hdr, body={"reportType": "INVENTORY"})
                _, acc = http_json(f"{api_base}/api/admin/report-jobs", method="POST", headers=admin_hdr, body={"reportType": "INVENTORY"})
                _await_jobs_completed(api_base, admin_hdr, [acc["jobId"]], {acc["jobId"]: time.perf_counter()})

            logical_cpus = psutil.cpu_count(logical=True) or 1

            def run_mode(mode_name: str, queued: bool) -> dict:
                reps = []
                for rep in range(1, repetitions + 1):
                    collector = ComposeResourceCollector(
                        project_name=project_name,
                        logical_cpus=logical_cpus,
                        enabled_components={"api", "mysql_primary", "rabbitmq", "object_storage", "job_worker"},
                        sampling_interval_sec=0.5,
                    )
                    collector.start()

                    stop_readers = False
                    catalog_read_lats: list[float] = []

                    def background_customer_reader() -> None:
                        while not stop_readers:
                            t_r = time.perf_counter()
                            try:
                                st_r, _ = http_json(f"{api_base}/api/products?page=0&size=12", timeout=10.0)
                                if st_r == 200:
                                    catalog_read_lats.append((time.perf_counter() - t_r) * 1000.0)
                            except Exception:
                                pass
                            time.sleep(0.015)

                    reader_pool = ThreadPoolExecutor(max_workers=6)
                    reader_futs = [reader_pool.submit(background_customer_reader) for _ in range(6)]

                    api_lats: list[float] = []
                    job_ids: list[str] = []
                    submit_times: dict[str, float] = {}
                    errors = 0
                    t_burst_start = time.perf_counter()

                    def fire_one(idx: int) -> tuple[float, str | None, float]:
                        rtype = ("REVENUE", "ORDERS", "INVENTORY", "TOP_PRODUCTS")[idx % 4]
                        t0 = time.perf_counter()
                        if queued:
                            st, body = http_json(
                                f"{api_base}/api/admin/report-jobs",
                                method="POST",
                                headers=admin_hdr,
                                body={"reportType": rtype, "priority": "LOW"},
                                timeout=20.0,
                            )
                            if st != 202:
                                raise RuntimeError(f"Expected 202, got {st}")
                            return (time.perf_counter() - t0) * 1000.0, body["jobId"], t0
                        else:
                            st, body = http_json(
                                f"{api_base}/api/admin/benchmark-sync/report",
                                method="POST",
                                headers=admin_hdr,
                                body={"reportType": rtype},
                                timeout=30.0,
                            )
                            if st != 200:
                                raise RuntimeError(f"Expected 200, got {st}")
                            return (time.perf_counter() - t0) * 1000.0, body["jobId"], t0

                    with ThreadPoolExecutor(max_workers=job_concurrency) as pool:
                        futs = [pool.submit(fire_one, i) for i in range(burst_jobs)]
                        for fut in as_completed(futs):
                            try:
                                lat_ms, jid, t_sub = fut.result()
                                api_lats.append(lat_ms)
                                if jid:
                                    job_ids.append(jid)
                                    submit_times[jid] = t_sub
                            except Exception:
                                errors += 1

                    api_burst_sec = max(0.001, time.perf_counter() - t_burst_start)
                    if queued:
                        drain_info = _await_jobs_completed(api_base, admin_hdr, job_ids, submit_times)
                        total_drain_sec = round(time.perf_counter() - t_burst_start, 3)
                        comp_p50 = drain_info["completion_p50_ms"]
                        comp_p95 = drain_info["completion_p95_ms"]
                        peak_qd = drain_info["peak_queue_depth"]
                        peak_age = drain_info["peak_oldest_message_age_ms"]
                        failed_jobs = drain_info["failed_jobs"]
                    else:
                        total_drain_sec = round(api_burst_sec, 3)
                        comp_p50 = percentile_ms(api_lats, 50)
                        comp_p95 = percentile_ms(api_lats, 95)
                        peak_qd = 0
                        peak_age = 0
                        failed_jobs = errors

                    stop_readers = True
                    for rf in reader_futs:
                        rf.result(timeout=5.0)
                    reader_pool.shutdown(wait=False)

                    resources = collector.stop_and_summarize()
                    reps.append({
                        "repetition": rep,
                        "jobs_submitted": len(api_lats),
                        "http_errors": errors,
                        "failed_jobs": failed_jobs,
                        "api_response_p50_ms": percentile_ms(api_lats, 50),
                        "api_response_p95_ms": percentile_ms(api_lats, 95),
                        "api_response_p99_ms": percentile_ms(api_lats, 99),
                        "job_completion_p50_ms": comp_p50,
                        "job_completion_p95_ms": comp_p95,
                        "backlog_drain_sec": total_drain_sec,
                        "effective_jobs_per_sec": round(len(api_lats) / max(0.001, total_drain_sec), 2),
                        "concurrent_storefront_read_p95_ms": percentile_ms(catalog_read_lats, 95),
                        "concurrent_storefront_samples": len(catalog_read_lats),
                        "peak_queue_depth": peak_qd,
                        "peak_oldest_message_age_ms": peak_age,
                        "docker_resources": resources,
                    })

                return {
                    "variant": mode_name,
                    "repetitions": reps,
                    "summary": {
                        "api_response_p50_ms": summarize_series([r["api_response_p50_ms"] for r in reps]),
                        "api_response_p95_ms": summarize_series([r["api_response_p95_ms"] for r in reps]),
                        "job_completion_p50_ms": summarize_series([r["job_completion_p50_ms"] for r in reps]),
                        "job_completion_p95_ms": summarize_series([r["job_completion_p95_ms"] for r in reps]),
                        "backlog_drain_sec": summarize_series([r["backlog_drain_sec"] for r in reps]),
                        "effective_jobs_per_sec": summarize_series([r["effective_jobs_per_sec"] for r in reps]),
                        "concurrent_storefront_read_p95_ms": summarize_series([r["concurrent_storefront_read_p95_ms"] for r in reps]),
                        "peak_queue_depth": max(r["peak_queue_depth"] for r in reps),
                        "peak_oldest_message_age_ms": max(r["peak_oldest_message_age_ms"] for r in reps),
                        "job_success_rate_pct": round(
                            100.0 * sum(r["jobs_submitted"] - r["failed_jobs"] for r in reps) / max(1, sum(r["jobs_submitted"] for r in reps)),
                            2,
                        ),
                    },
                }

            sync_mode = run_mode("A_SYNCHRONOUS_NO_QUEUE", queued=False)
            queue_mode = run_mode("B_QUEUE_BASED_LOAD_LEVELING", queued=True)

            report = {
                "benchmark_id": "BM-P3-03",
                "namespace": "P3-QUEUE",
                "metadata": git_metadata(),
                "workload": {
                    "burst_jobs": burst_jobs,
                    "job_concurrency": job_concurrency,
                    "simulated_report_work_delay_ms": work_delay_ms,
                    "concurrent_storefront_readers": 6,
                    "api_max_threads": 16,
                    "repetitions": repetitions,
                },
                "mode_a_no_queue": sync_mode,
                "mode_b_queue_load_leveling": queue_mode,
            }
            RESULTS_DIR.mkdir(parents=True, exist_ok=True)
            out_json = RESULTS_DIR / "bm_p3_03_load_leveling.json"
            out_json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
            print(f"Saved BM-P3-03 raw results to {out_json}")
            return report
        finally:
            subprocess.run([*base_cmd, "down", "--volumes", "--remove-orphans"], cwd=REPO_ROOT, check=False)


def run_bm_p3_04_competing_consumers(
    *,
    repetitions: int = 3,
    jobs_per_rep: int = 40,
    work_delay_ms: int = 120,
) -> dict:
    """BM-P3-04 (P3-QUEUE): Competing Consumers Horizontal Worker Scaling (1 vs 2 vs 4 workers)."""
    if not JAR_PATH.is_file():
        raise RuntimeError(f"Missing Spring Boot JAR at {JAR_PATH}")

    project_name = "store-bmp304-workers"
    api_port = 18196
    storage_port = 19196
    admin_email = "bench-p304@example.test"
    admin_pw = "BenchWorkers@2026!"
    root_pw = secrets.token_hex(20)

    compose_files = [
        str(REPO_ROOT / "compose.yaml"),
        str(REPO_ROOT / "compose.debug.yaml"),
        str(REPO_ROOT / "compose.storage.yaml"),
        str(REPO_ROOT / "compose.async.yaml"),
        str(REPO_ROOT / "compose.workers.yaml"),
    ]

    with tempfile.TemporaryDirectory() as tmp:
        env_file = Path(tmp) / "bmp304.env"
        env_lines = [
            f"COMPOSE_PROJECT_NAME={project_name}",
            "APP_BUILD_STAGE=prebuilt-jar",
            "RUNTIME_BASE_IMAGE=single-store-team-api:latest",
            "EDGE_SUBNET=172.29.252.0/28",
            "GATEKEEPER_IPV4=172.29.252.10",
            "GATEWAY_HOST_PORT=18197",
            f"API_HOST_PORT={api_port}",
            "FRONTEND_HOST_PORT=13196",
            "MYSQL_HOST_PORT=13396",
            f"STORAGE_HOST_PORT={storage_port}",
            "MYSQL_USER=bench_p304_user",
            "MYSQL_PASSWORD=" + secrets.token_hex(20),
            f"MYSQL_ROOT_PASSWORD={root_pw}",
            "JWT_SECRET=" + base64.b64encode(secrets.token_bytes(48)).decode("ascii"),
            f"BOOTSTRAP_ADMIN_EMAIL={admin_email}",
            f"BOOTSTRAP_ADMIN_PASSWORD={admin_pw}",
            "RABBITMQ_USER=store_p304_rmq",
            "RABBITMQ_PASSWORD=" + secrets.token_hex(16),
            "OBJECT_STORAGE_ACCESS_KEY=storebenchadmin",
            "OBJECT_STORAGE_SECRET_KEY=storebenchsecret2026",
            f"OBJECT_STORAGE_PUBLIC_ENDPOINT=http://127.0.0.1:{storage_port}",
            "DB_POOL_MAX_SIZE=10",
            "WORKER_DB_POOL_MAX_SIZE=4",
            "WORKER_HIGH_CONCURRENCY=1",
            "WORKER_NORMAL_CONCURRENCY=1",
            "WORKER_LOW_CONCURRENCY=1",
            f"APP_JOBS_SIMULATED_WORK_DELAY_MS={work_delay_ms}",
            "AUTH_RATE_LIMIT_PER_MINUTE=50000",
        ]
        env_file.write_text("\n".join(env_lines) + "\n", encoding="utf-8")

        base_cmd = ["docker", "compose", "--env-file", str(env_file), "--project-name", project_name]
        for cf in compose_files:
            base_cmd.extend(["-f", cf])

        try:
            subprocess.run(
                [
                    *base_cmd, "up", "--build", "--pull", "never", "-d", "--wait", "--wait-timeout", "240",
                    "--scale", "job-worker=1", "mysql", "object-storage", "rabbitmq", "api", "job-worker",
                ],
                cwd=REPO_ROOT,
                check=True,
            )
            api_base = f"http://127.0.0.1:{api_port}"
            _, auth = http_json(f"{api_base}/api/auth/login", method="POST", body={"email": admin_email, "password": admin_pw})
            admin_hdr = {"Authorization": f"Bearer {auth['accessToken']}"}

            logical_cpus = psutil.cpu_count(logical=True) or 1
            scaling_results: dict[str, dict] = {}

            for worker_count in (1, 2, 4):
                subprocess.run(
                    [
                        *base_cmd, "up", "--pull", "never", "-d", "--wait", "--wait-timeout", "180",
                        "--scale", f"job-worker={worker_count}", "job-worker",
                    ],
                    cwd=REPO_ROOT,
                    check=True,
                )
                # Warm-up 4 jobs at new scale
                w_ids = []
                w_ts = {}
                for _ in range(4):
                    t_w = time.perf_counter()
                    _, acc = http_json(f"{api_base}/api/admin/report-jobs", method="POST", headers=admin_hdr, body={"reportType": "REVENUE"})
                    w_ids.append(acc["jobId"])
                    w_ts[acc["jobId"]] = t_w
                _await_jobs_completed(api_base, admin_hdr, w_ids, w_ts)

                reps = []
                for rep in range(1, repetitions + 1):
                    collector = ComposeResourceCollector(
                        project_name=project_name,
                        logical_cpus=logical_cpus,
                        enabled_components={"api", "mysql_primary", "rabbitmq", "job_worker"},
                        sampling_interval_sec=0.5,
                    )
                    collector.start()
                    job_ids: list[str] = []
                    submit_times: dict[str, float] = {}
                    t_start = time.perf_counter()

                    def enqueue_one(idx: int) -> tuple[str, float]:
                        t_sub = time.perf_counter()
                        _, acc = http_json(
                            f"{api_base}/api/admin/report-jobs",
                            method="POST",
                            headers=admin_hdr,
                            body={"reportType": ("REVENUE", "ORDERS", "INVENTORY", "TOP_PRODUCTS")[idx % 4]},
                        )
                        return acc["jobId"], t_sub

                    with ThreadPoolExecutor(max_workers=10) as pool:
                        for jid, t_sub in pool.map(enqueue_one, range(jobs_per_rep)):
                            job_ids.append(jid)
                            submit_times[jid] = t_sub

                    mysql_conns = _mysql_threads_connected(project_name, root_pw)
                    drain_info = _await_jobs_completed(api_base, admin_hdr, job_ids, submit_times)
                    drain_sec = max(0.001, time.perf_counter() - t_start)
                    resources = collector.stop_and_summarize()

                    reps.append({
                        "repetition": rep,
                        "worker_containers": worker_count,
                        "jobs_completed": len(job_ids) - drain_info["failed_jobs"],
                        "failed_jobs": drain_info["failed_jobs"],
                        "backlog_drain_sec": round(drain_sec, 3),
                        "worker_throughput_jobs_per_sec": round(len(job_ids) / drain_sec, 2),
                        "job_completion_p50_ms": drain_info["completion_p50_ms"],
                        "job_completion_p95_ms": drain_info["completion_p95_ms"],
                        "distinct_participating_workers": len(drain_info["participating_workers"]),
                        "mysql_threads_connected": mysql_conns,
                        "peak_queue_depth": drain_info["peak_queue_depth"],
                        "docker_resources": resources,
                    })

                scaling_results[f"workers_{worker_count}"] = {
                    "worker_containers": worker_count,
                    "repetitions": reps,
                    "summary": {
                        "backlog_drain_sec": summarize_series([r["backlog_drain_sec"] for r in reps]),
                        "worker_throughput_jobs_per_sec": summarize_series([r["worker_throughput_jobs_per_sec"] for r in reps]),
                        "job_completion_p50_ms": summarize_series([r["job_completion_p50_ms"] for r in reps]),
                        "job_completion_p95_ms": summarize_series([r["job_completion_p95_ms"] for r in reps]),
                        "distinct_participating_workers": max(r["distinct_participating_workers"] for r in reps),
                        "mysql_threads_connected_max": max(r["mysql_threads_connected"] for r in reps),
                    },
                }

            report = {
                "benchmark_id": "BM-P3-04",
                "namespace": "P3-QUEUE",
                "metadata": git_metadata(),
                "workload": {
                    "jobs_per_repetition": jobs_per_rep,
                    "simulated_work_delay_ms": work_delay_ms,
                    "prefetch_count": 1,
                    "worker_db_pool_max_size": 4,
                    "repetitions": repetitions,
                },
                "scaling_variants": scaling_results,
            }
            RESULTS_DIR.mkdir(parents=True, exist_ok=True)
            out_json = RESULTS_DIR / "bm_p3_04_competing_consumers.json"
            out_json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
            print(f"Saved BM-P3-04 raw results to {out_json}")
            return report
        finally:
            subprocess.run([*base_cmd, "down", "--volumes", "--remove-orphans"], cwd=REPO_ROOT, check=False)


def run_bm_p3_05_priority_queue(
    *,
    repetitions: int = 3,
    low_backlog_jobs: int = 20,
    high_urgent_jobs: int = 6,
    work_delay_ms: int = 160,
) -> dict:
    """BM-P3-05 (P3-QUEUE): Single FIFO Queue vs Isolated Priority Queues (HIGH urgent vs LOW report backlog)."""
    if not JAR_PATH.is_file():
        raise RuntimeError(f"Missing Spring Boot JAR at {JAR_PATH}")

    project_name = "store-bmp305-prio"
    api_port = 18198
    storage_port = 19198
    admin_email = "bench-p305@example.test"
    admin_pw = "BenchPriority@2026!"

    compose_files = [
        str(REPO_ROOT / "compose.yaml"),
        str(REPO_ROOT / "compose.debug.yaml"),
        str(REPO_ROOT / "compose.storage.yaml"),
        str(REPO_ROOT / "compose.async.yaml"),
        str(REPO_ROOT / "compose.workers.yaml"),
    ]

    def run_topology(label: str, priority_isolated: bool) -> dict:
        with tempfile.TemporaryDirectory() as tmp:
            env_file = Path(tmp) / "bmp305.env"
            # Both topologies get the EXACT SAME total worker thread budget (2 worker threads total):
            # - FIFO: 1 worker container x WORKER_FIFO_CONCURRENCY=2 = 2 threads
            # - Priority Isolated: 1 worker container x (HIGH=1 + LOW=1) = 2 threads
            env_lines = [
                f"COMPOSE_PROJECT_NAME={project_name}",
                "APP_BUILD_STAGE=prebuilt-jar",
                "RUNTIME_BASE_IMAGE=single-store-team-api:latest",
                "EDGE_SUBNET=172.29.253.0/28",
                "GATEKEEPER_IPV4=172.29.253.10",
                "GATEWAY_HOST_PORT=18199",
                f"API_HOST_PORT={api_port}",
                "FRONTEND_HOST_PORT=13198",
                "MYSQL_HOST_PORT=13398",
                f"STORAGE_HOST_PORT={storage_port}",
                "MYSQL_USER=bench_p305_user",
                "MYSQL_PASSWORD=" + secrets.token_hex(20),
                "MYSQL_ROOT_PASSWORD=" + secrets.token_hex(20),
                "JWT_SECRET=" + base64.b64encode(secrets.token_bytes(48)).decode("ascii"),
                f"BOOTSTRAP_ADMIN_EMAIL={admin_email}",
                f"BOOTSTRAP_ADMIN_PASSWORD={admin_pw}",
                "RABBITMQ_USER=store_p305_rmq",
                "RABBITMQ_PASSWORD=" + secrets.token_hex(16),
                "OBJECT_STORAGE_ACCESS_KEY=storebenchadmin",
                "OBJECT_STORAGE_SECRET_KEY=storebenchsecret2026",
                f"OBJECT_STORAGE_PUBLIC_ENDPOINT=http://127.0.0.1:{storage_port}",
                f"APP_JOBS_PRIORITY_ISOLATION_ENABLED={'true' if priority_isolated else 'false'}",
                "WORKER_HIGH_CONCURRENCY=1",
                "WORKER_NORMAL_CONCURRENCY=1",
                "WORKER_LOW_CONCURRENCY=1",
                "WORKER_FIFO_CONCURRENCY=2",
                f"APP_JOBS_SIMULATED_WORK_DELAY_MS={work_delay_ms}",
                "AUTH_RATE_LIMIT_PER_MINUTE=50000",
            ]
            env_file.write_text("\n".join(env_lines) + "\n", encoding="utf-8")

            base_cmd = ["docker", "compose", "--env-file", str(env_file), "--project-name", project_name]
            for cf in compose_files:
                base_cmd.extend(["-f", cf])

            try:
                subprocess.run(
                    [
                        *base_cmd, "up", "--build", "--pull", "never", "-d", "--wait", "--wait-timeout", "240",
                        "mysql", "object-storage", "rabbitmq", "api", "job-worker",
                    ],
                    cwd=REPO_ROOT,
                    check=True,
                )
                api_base = f"http://127.0.0.1:{api_port}"
                _, auth = http_json(f"{api_base}/api/auth/login", method="POST", body={"email": admin_email, "password": admin_pw})
                admin_hdr = {"Authorization": f"Bearer {auth['accessToken']}"}

                # Warm-up
                t_w = time.perf_counter()
                _, acc_w = http_json(f"{api_base}/api/admin/report-jobs", method="POST", headers=admin_hdr, body={"reportType": "REVENUE"})
                _await_jobs_completed(api_base, admin_hdr, [acc_w["jobId"]], {acc_w["jobId"]: t_w})

                reps = []
                for rep in range(1, repetitions + 1):
                    low_ids: list[str] = []
                    high_ids: list[str] = []
                    submit_map: dict[str, float] = {}

                    # 1. Flood backlog with `low_backlog_jobs` LOW report jobs
                    for i in range(low_backlog_jobs):
                        t_l = time.perf_counter()
                        _, acc_l = http_json(
                            f"{api_base}/api/admin/report-jobs",
                            method="POST",
                            headers=admin_hdr,
                            body={"reportType": "REVENUE", "priority": "LOW"},
                        )
                        low_ids.append(acc_l["jobId"])
                        submit_map[acc_l["jobId"]] = t_l

                    # 2. Immediately submit `high_urgent_jobs` HIGH alert jobs while LOW backlog is active
                    for i in range(high_urgent_jobs):
                        t_h = time.perf_counter()
                        _, acc_h = http_json(
                            f"{api_base}/api/admin/priority-jobs",
                            method="POST",
                            headers=admin_hdr,
                            body={"jobType": "SEND_NOTIFICATION", "priority": "HIGH", "parameter": f"Urgent alert #{i}"},
                        )
                        high_ids.append(acc_h["jobId"])
                        submit_map[acc_h["jobId"]] = t_h

                    high_done = _await_jobs_completed(api_base, admin_hdr, high_ids, submit_map)
                    low_done = _await_jobs_completed(api_base, admin_hdr, low_ids, submit_map)

                    reps.append({
                        "repetition": rep,
                        "high_completion_p50_ms": high_done["completion_p50_ms"],
                        "high_completion_p95_ms": high_done["completion_p95_ms"],
                        "low_completion_p50_ms": low_done["completion_p50_ms"],
                        "low_completion_p95_ms": low_done["completion_p95_ms"],
                        "high_failed": high_done["failed_jobs"],
                        "low_failed": low_done["failed_jobs"],
                        "low_starvation_rate_pct": round(100.0 * low_done["failed_jobs"] / max(1, len(low_ids)), 2),
                    })

                return {
                    "variant": label,
                    "repetitions": reps,
                    "summary": {
                        "high_completion_p50_ms": summarize_series([r["high_completion_p50_ms"] for r in reps]),
                        "high_completion_p95_ms": summarize_series([r["high_completion_p95_ms"] for r in reps]),
                        "low_completion_p50_ms": summarize_series([r["low_completion_p50_ms"] for r in reps]),
                        "low_completion_p95_ms": summarize_series([r["low_completion_p95_ms"] for r in reps]),
                        "low_starvation_rate_pct": max(r["low_starvation_rate_pct"] for r in reps),
                    },
                }
            finally:
                subprocess.run([*base_cmd, "down", "--volumes", "--remove-orphans"], cwd=REPO_ROOT, check=False)

    fifo_res = run_topology("A_SINGLE_FIFO_QUEUE", priority_isolated=False)
    prio_res = run_topology("B_ISOLATED_PRIORITY_QUEUES", priority_isolated=True)

    report = {
        "benchmark_id": "BM-P3-05",
        "namespace": "P3-QUEUE",
        "metadata": git_metadata(),
        "workload": {
            "low_backlog_jobs": low_backlog_jobs,
            "high_urgent_jobs": high_urgent_jobs,
            "simulated_work_delay_ms": work_delay_ms,
            "equal_worker_thread_budget": 2,
            "repetitions": repetitions,
        },
        "mode_a_fifo": fifo_res,
        "mode_b_priority_isolated": prio_res,
    }
    RESULTS_DIR.mkdir(parents=True, exist_ok=True)
    out_json = RESULTS_DIR / "bm_p3_05_priority_queue.json"
    out_json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(f"Saved BM-P3-05 raw results to {out_json}")
    return report


def _build_deterministic_import_csv(prefix: str, total_rows: int) -> tuple[bytes, int, int]:
    """Generate `total_rows` CSV with 90% valid rows, 5% validation errors, and 5% intra-file duplicates."""
    lines = ["sku,name,description,price,stockQuantity,status"]
    valid_count = 0
    invalid_count = 0
    first_valid_sku = f"{prefix}-000001"
    for idx in range(1, total_rows + 1):
        mod = idx % 20
        if mod == 7:
            # 5% invalid price
            lines.append(f"{prefix}-BAD-{idx:06d},Invalid Price Item {idx},Bad price row,-15000,10,ACTIVE")
            invalid_count += 1
        elif mod == 15 and idx > 1:
            # 5% intra-file duplicate SKU
            lines.append(f"{first_valid_sku},Duplicate Item {idx},Duplicate SKU row,199000,5,ACTIVE")
            invalid_count += 1
        else:
            sku = f"{prefix}-{idx:06d}"
            if valid_count == 0:
                first_valid_sku = sku
            lines.append(f"{sku},Sản phẩm KTPM {idx},Mô tả chuẩn dòng {idx},245000.00,12,ACTIVE")
            valid_count += 1
    return ("\n".join(lines) + "\n").encode("utf-8"), valid_count, invalid_count


def run_bm_p3_06_import_pipeline(*, repetitions: int = 3, batch_size: int = 100) -> dict:
    """BM-P3-06 (P3-PIPELINE): Row-by-row vs Streaming Batch Pipes & Filters on 1,000 and 10,000 products."""
    if not JAR_PATH.is_file():
        raise RuntimeError(f"Missing Spring Boot JAR at {JAR_PATH}")

    project_name = "store-bmp306-pipe"
    api_port = 18201
    storage_port = 19201
    admin_email = "bench-p306@example.test"
    admin_pw = "BenchPipeline@2026!"
    root_pw = secrets.token_hex(20)

    compose_files = [
        str(REPO_ROOT / "compose.yaml"),
        str(REPO_ROOT / "compose.debug.yaml"),
        str(REPO_ROOT / "compose.storage.yaml"),
    ]

    with tempfile.TemporaryDirectory() as tmp:
        env_file = Path(tmp) / "bmp306.env"
        env_lines = [
            f"COMPOSE_PROJECT_NAME={project_name}",
            "APP_BUILD_STAGE=prebuilt-jar",
            "RUNTIME_BASE_IMAGE=single-store-team-api:latest",
            "EDGE_SUBNET=172.29.254.0/28",
            "GATEKEEPER_IPV4=172.29.254.10",
            "GATEWAY_HOST_PORT=18200",
            f"API_HOST_PORT={api_port}",
            "FRONTEND_HOST_PORT=13200",
            "MYSQL_HOST_PORT=13400",
            f"STORAGE_HOST_PORT={storage_port}",
            "MYSQL_USER=bench_p306_user",
            "MYSQL_PASSWORD=" + secrets.token_hex(20),
            f"MYSQL_ROOT_PASSWORD={root_pw}",
            "JWT_SECRET=" + base64.b64encode(secrets.token_bytes(48)).decode("ascii"),
            f"BOOTSTRAP_ADMIN_EMAIL={admin_email}",
            f"BOOTSTRAP_ADMIN_PASSWORD={admin_pw}",
            "OBJECT_STORAGE_ACCESS_KEY=storebenchadmin",
            "OBJECT_STORAGE_SECRET_KEY=storebenchsecret2026",
            f"OBJECT_STORAGE_PUBLIC_ENDPOINT=http://127.0.0.1:{storage_port}",
            "APP_JOBS_BENCHMARK_SYNC_ENABLED=true",
            f"APP_JOBS_IMPORT_BATCH_SIZE={batch_size}",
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
            _, auth = http_json(f"{api_base}/api/auth/login", method="POST", body={"email": admin_email, "password": admin_pw})
            admin_hdr = {"Authorization": f"Bearer {auth['accessToken']}"}

            # Warm-up 100 rows
            warm_bytes, _, _ = _build_deterministic_import_csv("WARM", 100)
            http_json(
                f"{api_base}/api/admin/benchmark-sync/import",
                method="POST",
                headers=admin_hdr,
                body={"csvContent": warm_bytes.decode("utf-8"), "rowByRowMode": False},
                timeout=60.0,
            )

            logical_cpus = psutil.cpu_count(logical=True) or 1
            datasets_report: dict[str, dict] = {}

            for dataset_rows in (1000, 10000):
                dataset_modes: dict[str, dict] = {}
                for mode_key, row_by_row in (("row_by_row", True), ("streaming_batch_pipeline", False)):
                    reps = []
                    for rep in range(1, repetitions + 1):
                        prefix = f"R{dataset_rows}-{ 'RBR' if row_by_row else 'BAT' }-REP{rep}-{uuid.uuid4().hex[:4].upper()}"
                        csv_bytes, exp_valid, exp_invalid = _build_deterministic_import_csv(prefix, dataset_rows)

                        # Upload via Valet Key + Claim Check directly to real S3 staging bucket first
                        _, intent = http_json(
                            f"{api_base}/api/admin/import-jobs/upload-intents",
                            method="POST",
                            headers=admin_hdr,
                            body={"fileName": f"{prefix}.csv", "sizeBytes": len(csv_bytes)},
                        )
                        put_req = urllib.request.Request(
                            intent["uploadUrl"],
                            data=csv_bytes,
                            headers=intent["requiredHeaders"],
                            method="PUT",
                        )
                        with DIRECT_OPENER.open(put_req, timeout=30.0) as put_resp:
                            if put_resp.status not in (200, 204):
                                raise RuntimeError(f"S3 Claim Check PUT failed: {put_resp.status}")

                        collector = ComposeResourceCollector(
                            project_name=project_name,
                            logical_cpus=logical_cpus,
                            enabled_components={"api", "mysql_primary", "object_storage"},
                            sampling_interval_sec=0.5,
                        )
                        collector.start()

                        stop_readers = False
                        read_lats: list[float] = []

                        def concurrent_reader() -> None:
                            while not stop_readers:
                                tr = time.perf_counter()
                                try:
                                    st_r, _ = http_json(f"{api_base}/api/products?page=0&size=12", timeout=10.0)
                                    if st_r == 200:
                                        read_lats.append((time.perf_counter() - tr) * 1000.0)
                                except Exception:
                                    pass
                                time.sleep(0.02)

                        r_pool = ThreadPoolExecutor(max_workers=4)
                        r_futs = [r_pool.submit(concurrent_reader) for _ in range(4)]

                        q_before = _mysql_questions_count(project_name, root_pw)
                        t0 = time.perf_counter()
                        st_imp, job_detail = http_json(
                            f"{api_base}/api/admin/benchmark-sync/import",
                            method="POST",
                            headers=admin_hdr,
                            body={"objectKey": intent["objectKey"], "rowByRowMode": row_by_row},
                            timeout=300.0,
                        )
                        elapsed_sec = max(0.001, time.perf_counter() - t0)
                        q_after = _mysql_questions_count(project_name, root_pw)

                        stop_readers = True
                        for rf in r_futs:
                            rf.result(timeout=5.0)
                        r_pool.shutdown(wait=False)
                        resources = collector.stop_and_summarize()

                        if st_imp != 200 or job_detail["status"] != "SUCCEEDED":
                            raise RuntimeError(f"Import failed: {job_detail}")
                        exact_match = (
                            job_detail["totalItems"] == dataset_rows
                            and job_detail["succeededItems"] == exp_valid
                            and job_detail["failedItems"] == exp_invalid
                        )
                        if not exact_match:
                            raise RuntimeError(
                                f"Report accuracy mismatch: got {job_detail}, expected valid={exp_valid}, invalid={exp_invalid}"
                            )

                        api_mem_peak = resources["container_resources"]["api"]["memory_peak_mib"]
                        api_cpu_avg = resources["container_resources"]["api"]["cpu_avg_pct"]
                        reps.append({
                            "repetition": rep,
                            "dataset_rows": dataset_rows,
                            "elapsed_sec": round(elapsed_sec, 3),
                            "rows_per_sec": round(dataset_rows / elapsed_sec, 2),
                            "mysql_sql_questions_delta": max(0, q_after - q_before),
                            "concurrent_api_read_p95_ms": percentile_ms(read_lats, 95),
                            "api_memory_peak_mib": api_mem_peak,
                            "api_cpu_avg_pct": api_cpu_avg,
                            "report_exact_accuracy": exact_match,
                            "succeeded_rows": job_detail["succeededItems"],
                            "failed_rows": job_detail["failedItems"],
                            "docker_resources": resources,
                        })

                    dataset_modes[mode_key] = {
                        "row_by_row": row_by_row,
                        "repetitions": reps,
                        "summary": {
                            "elapsed_sec": summarize_series([r["elapsed_sec"] for r in reps]),
                            "rows_per_sec": summarize_series([r["rows_per_sec"] for r in reps]),
                            "mysql_sql_questions_delta": summarize_series([float(r["mysql_sql_questions_delta"]) for r in reps]),
                            "concurrent_api_read_p95_ms": summarize_series([r["concurrent_api_read_p95_ms"] for r in reps]),
                            "api_memory_peak_mib": summarize_series([r["api_memory_peak_mib"] for r in reps if r["api_memory_peak_mib"] is not None]),
                            "api_cpu_avg_pct": summarize_series([r["api_cpu_avg_pct"] for r in reps if r["api_cpu_avg_pct"] is not None]),
                            "report_accuracy_100_pct": all(r["report_exact_accuracy"] for r in reps),
                        },
                    }
                datasets_report[f"rows_{dataset_rows}"] = dataset_modes

            report = {
                "benchmark_id": "BM-P3-06",
                "namespace": "P3-PIPELINE",
                "metadata": git_metadata(),
                "workload": {
                    "datasets": [1000, 10000],
                    "anomaly_profile": "90% valid + 5% validation errors + 5% intra-file duplicate SKUs",
                    "batch_size": batch_size,
                    "claim_check_storage": "pgsty/silo S3",
                    "repetitions": repetitions,
                },
                "results": datasets_report,
            }
            RESULTS_DIR.mkdir(parents=True, exist_ok=True)
            out_json = RESULTS_DIR / "bm_p3_06_import_pipeline.json"
            out_json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
            print(f"Saved BM-P3-06 raw results to {out_json}")
            return report
        finally:
            subprocess.run([*base_cmd, "down", "--volumes", "--remove-orphans"], cwd=REPO_ROOT, check=False)


def _sim_exec_json(project_name: str, token: str, path: str, payload: dict | None = None) -> dict:
    cid_proc = subprocess.run(
        [
            "docker", "ps",
            "--filter", f"label=com.docker.compose.project={project_name}",
            "--filter", "label=com.docker.compose.service=provider-simulator",
            "-q",
        ],
        capture_output=True,
        text=True,
        check=True,
    )
    cid = cid_proc.stdout.strip().splitlines()[0]
    py_code = (
        "import json, sys, urllib.request; "
        f"url='http://127.0.0.1:8090{path}'; "
        f"hdr={{'X-Sim-Control-Token': {token!r}, 'Content-Type': 'application/json'}}; "
        f"data={json.dumps(payload).encode('utf-8') if payload is not None else None!r}; "
        "req=urllib.request.Request(url, data=data, headers=hdr, method='POST' if data is not None else 'GET'); "
        "resp=urllib.request.urlopen(req, timeout=5); "
        "sys.stdout.write(resp.read().decode('utf-8'))"
    )
    proc = subprocess.run(["docker", "exec", cid, "python", "-c", py_code], capture_output=True, text=True, check=True)
    return json.loads(proc.stdout)


def run_bm_p3_07_resilience_modes(*, repetitions: int = 3, calls_per_rep: int = 28, concurrency: int = 8) -> dict:
    """BM-P3-07 (P3-RESILIENCE): Compare R0, R1, R2, R3 under External Provider Slow/Timeout Failure & Recovery."""
    if not JAR_PATH.is_file():
        raise RuntimeError(f"Missing Spring Boot JAR at {JAR_PATH}")

    project_name = "store-bmp307-resil"
    api_port = 18203
    admin_email = "bench-p307@example.test"
    admin_pw = "BenchResil@2026!"
    sim_token = "bmp307-sim-token"

    compose_files = [
        str(REPO_ROOT / "compose.yaml"),
        str(REPO_ROOT / "compose.debug.yaml"),
        str(REPO_ROOT / "compose.integration.yaml"),
    ]

    with tempfile.TemporaryDirectory() as tmp:
        env_file = Path(tmp) / "bmp307.env"
        env_lines = [
            f"COMPOSE_PROJECT_NAME={project_name}",
            "APP_BUILD_STAGE=prebuilt-jar",
            "RUNTIME_BASE_IMAGE=single-store-team-api:latest",
            "SIMULATOR_BASE_IMAGE=rabbitmq-pubsub-lab-email:latest",
            "EDGE_SUBNET=172.29.241.0/28",
            "GATEKEEPER_IPV4=172.29.241.10",
            "GATEWAY_HOST_PORT=18202",
            f"API_HOST_PORT={api_port}",
            "FRONTEND_HOST_PORT=13202",
            "MYSQL_HOST_PORT=13402",
            "MYSQL_USER=bench_p307_user",
            "MYSQL_PASSWORD=" + secrets.token_hex(20),
            "MYSQL_ROOT_PASSWORD=" + secrets.token_hex(20),
            "JWT_SECRET=" + base64.b64encode(secrets.token_bytes(48)).decode("ascii"),
            f"BOOTSTRAP_ADMIN_EMAIL={admin_email}",
            f"BOOTSTRAP_ADMIN_PASSWORD={admin_pw}",
            "SIMULATOR_FAULT_CONTROL_ENABLED=true",
            f"SIMULATOR_CONTROL_TOKEN={sim_token}",
            "APP_INTEGRATION_BENCHMARK_CONTROL_ENABLED=true",
            "APP_INTEGRATION_READ_TIMEOUT_MS=400",
            "APP_INTEGRATION_CONNECT_TIMEOUT_MS=300",
            "APP_INTEGRATION_CB_WINDOW_SIZE=8",
            "APP_INTEGRATION_CB_MIN_CALLS=4",
            "APP_INTEGRATION_CB_WAIT_OPEN_MS=1200",
            "APP_INTEGRATION_SHIPPING_BULKHEAD_MAX=4",
            "AUTH_RATE_LIMIT_PER_MINUTE=50000",
        ]
        env_file.write_text("\n".join(env_lines) + "\n", encoding="utf-8")

        base_cmd = ["docker", "compose", "--env-file", str(env_file), "--project-name", project_name]
        for cf in compose_files:
            base_cmd.extend(["-f", cf])

        try:
            subprocess.run(
                [*base_cmd, "up", "--build", "--pull", "never", "-d", "--wait", "--wait-timeout", "240", "mysql", "provider-simulator", "api"],
                cwd=REPO_ROOT,
                check=True,
            )
            api_base = f"http://127.0.0.1:{api_port}"
            _, admin_auth = http_json(f"{api_base}/api/auth/login", method="POST", body={"email": admin_email, "password": admin_pw})
            admin_hdr = {"Authorization": f"Bearer {admin_auth['accessToken']}"}

            _, cust_reg = http_json(
                f"{api_base}/api/auth/register",
                method="POST",
                body={"fullName": "Resilience Buyer", "email": "buyer-p307@example.test", "password": "Buyer@2026Pass!"},
            )
            cust_hdr = {"Authorization": f"Bearer {cust_reg['accessToken']}"}

            http_json(
                f"{api_base}/api/products",
                method="POST",
                headers=admin_hdr,
                body={"sku": "P307-ITEM", "name": "Resilience Item", "description": "Catalog", "price": 300000, "stockQuantity": 500},
            )

            # Warm-up in NORMAL mode
            for _ in range(5):
                http_json(
                    f"{api_base}/api/orders/shipping-quotes",
                    method="POST",
                    headers=cust_hdr,
                    body={"destinationAddress": "Hà Nội", "itemCount": 1},
                )

            logical_cpus = psutil.cpu_count(logical=True) or 1
            modes_report: dict[str, dict] = {}

            for r_mode in ("R0", "R1", "R2", "R3"):
                reps = []
                for rep in range(1, repetitions + 1):
                    _sim_exec_json(project_name, sim_token, "/internal/fault-control", {"reset": True})
                    _sim_exec_json(
                        project_name,
                        sim_token,
                        "/internal/fault-control",
                        {"service": "shipping", "mode": "SLOW_RESPONSE", "delayMs": 950},
                    )
                    http_json(
                        f"{api_base}/api/admin/benchmark-resilience/configure",
                        method="POST",
                        headers=admin_hdr,
                        body={"resilienceMode": r_mode, "bulkheadIsolated": True, "resetMetrics": True},
                    )

                    collector = ComposeResourceCollector(
                        project_name=project_name,
                        logical_cpus=logical_cpus,
                        enabled_components={"api", "mysql_primary", "provider_simulator"},
                        sampling_interval_sec=0.5,
                    )
                    collector.start()

                    stop_catalog = False
                    catalog_ok = 0

                    def bg_catalog() -> None:
                        nonlocal catalog_ok
                        while not stop_catalog:
                            try:
                                st_c, _ = http_json(f"{api_base}/api/products?page=0&size=10", timeout=5.0)
                                if st_c == 200:
                                    catalog_ok += 1
                            except Exception:
                                pass
                            time.sleep(0.01)

                    bg_pool = ThreadPoolExecutor(max_workers=4)
                    bg_futs = [bg_pool.submit(bg_catalog) for _ in range(4)]

                    call_lats: list[float] = []
                    http_503 = 0
                    http_200 = 0
                    t_start = time.perf_counter()

                    def fire_quote() -> tuple[int, float]:
                        t0 = time.perf_counter()
                        req = urllib.request.Request(
                            f"{api_base}/api/orders/shipping-quotes",
                            data=json.dumps({"destinationAddress": "Hà Nội", "itemCount": 1}).encode("utf-8"),
                            headers={**cust_hdr, "Content-Type": "application/json"},
                            method="POST",
                        )
                        try:
                            with DIRECT_OPENER.open(req, timeout=15.0) as resp:
                                resp.read()
                                return resp.status, (time.perf_counter() - t0) * 1000.0
                        except urllib.error.HTTPError as he:
                            he.read()
                            return he.code, (time.perf_counter() - t0) * 1000.0

                    with ThreadPoolExecutor(max_workers=concurrency) as pool:
                        for code, lat in pool.map(lambda _: fire_quote(), range(calls_per_rep)):
                            call_lats.append(lat)
                            if code == 200:
                                http_200 += 1
                            else:
                                http_503 += 1

                    outage_elapsed_sec = max(0.001, time.perf_counter() - t_start)
                    stop_catalog = True
                    for bf in bg_futs:
                        bf.result(timeout=5.0)
                    bg_pool.shutdown(wait=False)

                    sim_stats = _sim_exec_json(project_name, sim_token, "/internal/stats")
                    _, resil_snap = http_json(f"{api_base}/api/admin/integrations/resilience", headers=admin_hdr)
                    ship_snap = resil_snap["providers"]["shippingProvider"]

                    # Measure recovery time once provider returns to NORMAL
                    _sim_exec_json(project_name, sim_token, "/internal/fault-control", {"service": "shipping", "mode": "NORMAL"})
                    t_rec = time.perf_counter()
                    recovered = False
                    while (time.perf_counter() - t_rec) < 4.0:
                        code_r, _ = fire_quote()
                        if code_r == 200:
                            recovered = True
                            break
                        time.sleep(0.08)
                    recovery_ms = round((time.perf_counter() - t_rec) * 1000.0, 2) if recovered else None
                    resources = collector.stop_and_summarize()

                    reps.append({
                        "repetition": rep,
                        "mode": r_mode,
                        "outage_elapsed_sec": round(outage_elapsed_sec, 3),
                        "p50_ms": percentile_ms(call_lats, 50),
                        "p95_ms": percentile_ms(call_lats, 95),
                        "p99_ms": percentile_ms(call_lats, 99),
                        "http_200_slow_succeeded": http_200,
                        "http_503_controlled_fail_fast": http_503,
                        "actual_provider_network_calls": sim_stats["stats"]["shipping_calls"],
                        "retry_attempts": ship_snap["retryAttemptsCount"],
                        "circuit_breaker_state_at_end_of_outage": ship_snap["circuitBreakerState"],
                        "circuit_not_permitted_calls": ship_snap["notPermittedCalls"],
                        "bulkhead_rejected_calls": ship_snap["bulkheadRejectedCount"],
                        "unrelated_catalog_rps": round(catalog_ok / outage_elapsed_sec, 2),
                        "recovery_to_200_ms": recovery_ms,
                        "docker_resources": resources,
                    })

                modes_report[r_mode] = {
                    "mode": r_mode,
                    "repetitions": reps,
                    "summary": {
                        "p50_ms": summarize_series([r["p50_ms"] for r in reps]),
                        "p95_ms": summarize_series([r["p95_ms"] for r in reps]),
                        "p99_ms": summarize_series([r["p99_ms"] for r in reps]),
                        "outage_elapsed_sec": summarize_series([r["outage_elapsed_sec"] for r in reps]),
                        "actual_provider_network_calls": summarize_series([float(r["actual_provider_network_calls"]) for r in reps]),
                        "retry_attempts": summarize_series([float(r["retry_attempts"]) for r in reps]),
                        "bulkhead_rejected_calls": summarize_series([float(r["bulkhead_rejected_calls"]) for r in reps]),
                        "unrelated_catalog_rps": summarize_series([r["unrelated_catalog_rps"] for r in reps]),
                        "recovery_to_200_ms": summarize_series([r["recovery_to_200_ms"] for r in reps if r["recovery_to_200_ms"] is not None]),
                        "end_state": reps[-1]["circuit_breaker_state_at_end_of_outage"],
                    },
                }

            report = {
                "benchmark_id": "BM-P3-07",
                "namespace": "P3-RESILIENCE",
                "metadata": git_metadata(),
                "workload": {
                    "calls_per_repetition": calls_per_rep,
                    "concurrency": concurrency,
                    "provider_slow_delay_ms": 950,
                    "client_read_timeout_ms": 400,
                    "repetitions": repetitions,
                },
                "modes": modes_report,
            }
            RESULTS_DIR.mkdir(parents=True, exist_ok=True)
            out_json = RESULTS_DIR / "bm_p3_07_resilience_modes.json"
            out_json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
            print(f"Saved BM-P3-07 raw results to {out_json}")
            return report
        finally:
            subprocess.run([*base_cmd, "down", "--volumes", "--remove-orphans"], cwd=REPO_ROOT, check=False)


def run_bm_p3_08_bulkhead_isolation(*, repetitions: int = 3) -> dict:
    """BM-P3-08 (P3-RESILIENCE): Shared Resources vs Semaphore Bulkhead Isolation under Slow Shipping Flood."""
    if not JAR_PATH.is_file():
        raise RuntimeError(f"Missing Spring Boot JAR at {JAR_PATH}")

    project_name = "store-bmp308-bh"
    api_port = 18205
    admin_email = "bench-p308@example.test"
    admin_pw = "BenchBulkhead@2026!"
    sim_token = "bmp308-sim-token"

    compose_files = [
        str(REPO_ROOT / "compose.yaml"),
        str(REPO_ROOT / "compose.debug.yaml"),
        str(REPO_ROOT / "compose.integration.yaml"),
    ]

    with tempfile.TemporaryDirectory() as tmp:
        env_file = Path(tmp) / "bmp308.env"
        # Constrain Tomcat max threads to 12 so 11 slow (650ms) Shipping calls saturate the server
        # when unisolated, while Semaphore Bulkhead (max=3) reserves 9 threads for Catalog & COD Checkout!
        env_lines = [
            f"COMPOSE_PROJECT_NAME={project_name}",
            "APP_BUILD_STAGE=prebuilt-jar",
            "RUNTIME_BASE_IMAGE=single-store-team-api:latest",
            "SIMULATOR_BASE_IMAGE=rabbitmq-pubsub-lab-email:latest",
            "EDGE_SUBNET=172.29.242.0/28",
            "GATEKEEPER_IPV4=172.29.242.10",
            "GATEWAY_HOST_PORT=18204",
            f"API_HOST_PORT={api_port}",
            "FRONTEND_HOST_PORT=13204",
            "MYSQL_HOST_PORT=13404",
            "MYSQL_USER=bench_p308_user",
            "MYSQL_PASSWORD=" + secrets.token_hex(20),
            "MYSQL_ROOT_PASSWORD=" + secrets.token_hex(20),
            "JWT_SECRET=" + base64.b64encode(secrets.token_bytes(48)).decode("ascii"),
            f"BOOTSTRAP_ADMIN_EMAIL={admin_email}",
            f"BOOTSTRAP_ADMIN_PASSWORD={admin_pw}",
            "SERVER_MAX_THREADS=12",
            "SERVER_MIN_SPARE_THREADS=4",
            "DB_POOL_MAX_SIZE=12",
            "SIMULATOR_FAULT_CONTROL_ENABLED=true",
            f"SIMULATOR_CONTROL_TOKEN={sim_token}",
            "APP_INTEGRATION_BENCHMARK_CONTROL_ENABLED=true",
            "APP_INTEGRATION_READ_TIMEOUT_MS=2000",
            "APP_INTEGRATION_SHIPPING_BULKHEAD_MAX=3",
            "AUTH_RATE_LIMIT_PER_MINUTE=50000",
        ]
        env_file.write_text("\n".join(env_lines) + "\n", encoding="utf-8")

        base_cmd = ["docker", "compose", "--env-file", str(env_file), "--project-name", project_name]
        for cf in compose_files:
            base_cmd.extend(["-f", cf])

        try:
            subprocess.run(
                [*base_cmd, "up", "--build", "--pull", "never", "-d", "--wait", "--wait-timeout", "240", "mysql", "provider-simulator", "api"],
                cwd=REPO_ROOT,
                check=True,
            )
            api_base = f"http://127.0.0.1:{api_port}"
            _, admin_auth = http_json(f"{api_base}/api/auth/login", method="POST", body={"email": admin_email, "password": admin_pw})
            admin_hdr = {"Authorization": f"Bearer {admin_auth['accessToken']}"}

            buyers: list[dict[str, str]] = []
            for b in range(8):
                _, reg = http_json(
                    f"{api_base}/api/auth/register",
                    method="POST",
                    body={"fullName": f"BH Buyer {b}", "email": f"bh-buyer-{b}@example.test", "password": "Buyer@2026Pass!"},
                )
                buyers.append({"Authorization": f"Bearer {reg['accessToken']}"})

            _, prod = http_json(
                f"{api_base}/api/products",
                method="POST",
                headers=admin_hdr,
                body={"sku": "P308-CORE-ITEM", "name": "Core Checkout Product", "description": "Core", "price": 199000, "stockQuantity": 50000},
            )
            product_id = prod["id"]

            # Shipping is slow (650ms) but returns 200 OK (< 2000ms timeout) so Circuit Breaker stays CLOSED
            # and we isolate pure Semaphore Bulkhead thread-pool protection!
            _sim_exec_json(
                project_name,
                sim_token,
                "/internal/fault-control",
                {"service": "shipping", "mode": "SLOW_RESPONSE", "delayMs": 650},
            )

            logical_cpus = psutil.cpu_count(logical=True) or 1

            def run_variant(label: str, use_bulkhead: bool) -> dict:
                reps = []
                for rep in range(1, repetitions + 1):
                    http_json(
                        f"{api_base}/api/admin/benchmark-resilience/configure",
                        method="POST",
                        headers=admin_hdr,
                        body={
                            "resilienceMode": "R3" if use_bulkhead else "R0",
                            "bulkheadIsolated": True,
                            "resetMetrics": True,
                        },
                    )
                    collector = ComposeResourceCollector(
                        project_name=project_name,
                        logical_cpus=logical_cpus,
                        enabled_components={"api", "mysql_primary", "provider_simulator"},
                        sampling_interval_sec=0.5,
                    )
                    collector.start()

                    stop_flood = False
                    ship_200 = 0
                    ship_503 = 0

                    def shipping_flooder() -> None:
                        nonlocal ship_200, ship_503
                        while not stop_flood:
                            req = urllib.request.Request(
                                f"{api_base}/api/orders/shipping-quotes",
                                data=json.dumps({"destinationAddress": "Hà Nội", "itemCount": 1}).encode("utf-8"),
                                headers={**buyers[0], "Content-Type": "application/json"},
                                method="POST",
                            )
                            try:
                                with DIRECT_OPENER.open(req, timeout=5.0) as r:
                                    r.read()
                                    ship_200 += 1
                            except urllib.error.HTTPError as he:
                                he.read()
                                if he.code == 503:
                                    ship_503 += 1
                            except Exception:
                                pass

                    # 11 concurrent slow shipping callers against a 12-thread API server
                    flood_pool = ThreadPoolExecutor(max_workers=11)
                    flood_futs = [flood_pool.submit(shipping_flooder) for _ in range(11)]
                    time.sleep(0.25)

                    # Measure 36 core Catalog + COD Checkout operations during the shipping flood
                    core_lats: list[float] = []
                    core_errors = 0
                    t_core = time.perf_counter()

                    def core_op(idx: int) -> float:
                        t0 = time.perf_counter()
                        if idx % 3 != 0:
                            st, _ = http_json(f"{api_base}/api/products?page=0&size=12", timeout=10.0)
                            if st != 200:
                                raise RuntimeError(f"Catalog failed: {st}")
                        else:
                            bh = buyers[(idx % (len(buyers) - 1)) + 1]
                            st, _ = http_json(
                                f"{api_base}/api/orders",
                                method="POST",
                                headers={**bh, "Idempotency-Key": f"bh-ord-{use_bulkhead}-{rep}-{idx}-{uuid.uuid4().hex[:8]}"},
                                body={
                                    "recipientName": "Core Buyer",
                                    "recipientPhone": "0901234567",
                                    "shippingAddress": "Hà Nội",
                                    "items": [{"productId": product_id, "quantity": 1}],
                                },
                                timeout=10.0,
                            )
                            if st != 201:
                                raise RuntimeError(f"Checkout failed: {st}")
                        return (time.perf_counter() - t0) * 1000.0

                    with ThreadPoolExecutor(max_workers=6) as c_pool:
                        futs = [c_pool.submit(core_op, i) for i in range(36)]
                        for f in as_completed(futs):
                            try:
                                core_lats.append(f.result())
                            except Exception:
                                core_errors += 1

                    core_elapsed = max(0.001, time.perf_counter() - t_core)
                    stop_flood = True
                    for ff in flood_futs:
                        ff.result(timeout=5.0)
                    flood_pool.shutdown(wait=False)
                    resources = collector.stop_and_summarize()
                    _, resil_snap = http_json(f"{api_base}/api/admin/integrations/resilience", headers=admin_hdr)

                    reps.append({
                        "repetition": rep,
                        "core_ops_completed": len(core_lats),
                        "core_errors": core_errors,
                        "core_rps": round(len(core_lats) / core_elapsed, 2),
                        "core_p50_ms": percentile_ms(core_lats, 50),
                        "core_p95_ms": percentile_ms(core_lats, 95),
                        "core_p99_ms": percentile_ms(core_lats, 99),
                        "shipping_200_count": ship_200,
                        "shipping_503_bulkhead_rejected": ship_503,
                        "bulkhead_rejected_metric": resil_snap["providers"]["shippingProvider"]["bulkheadRejectedCount"],
                        "docker_resources": resources,
                    })

                return {
                    "variant": label,
                    "repetitions": reps,
                    "summary": {
                        "core_rps": summarize_series([r["core_rps"] for r in reps]),
                        "core_p50_ms": summarize_series([r["core_p50_ms"] for r in reps]),
                        "core_p95_ms": summarize_series([r["core_p95_ms"] for r in reps]),
                        "core_p99_ms": summarize_series([r["core_p99_ms"] for r in reps]),
                        "shipping_503_bulkhead_rejected": summarize_series([float(r["shipping_503_bulkhead_rejected"]) for r in reps]),
                        "core_errors": sum(r["core_errors"] for r in reps),
                    },
                }

            shared_res = run_variant("A_SHARED_RESOURCES_NO_BULKHEAD", use_bulkhead=False)
            isolated_res = run_variant("B_SEMAPHORE_BULKHEAD_ISOLATION", use_bulkhead=True)

            report = {
                "benchmark_id": "BM-P3-08",
                "namespace": "P3-RESILIENCE",
                "metadata": git_metadata(),
                "workload": {
                    "server_max_threads": 12,
                    "shipping_flood_workers": 11,
                    "shipping_slow_delay_ms": 650,
                    "shipping_bulkhead_max_concurrent": 3,
                    "core_catalog_and_checkout_ops": 36,
                    "repetitions": repetitions,
                },
                "mode_a_shared": shared_res,
                "mode_b_bulkhead_isolated": isolated_res,
            }
            RESULTS_DIR.mkdir(parents=True, exist_ok=True)
            out_json = RESULTS_DIR / "bm_p3_08_bulkhead.json"
            out_json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
            print(f"Saved BM-P3-08 raw results to {out_json}")
            return report
        finally:
            subprocess.run([*base_cmd, "down", "--volumes", "--remove-orphans"], cwd=REPO_ROOT, check=False)


def _ambassador_unallowlisted_probe(project_name: str) -> tuple[int, str]:
    cid_proc = subprocess.run(
        [
            "docker", "ps",
            "--filter", f"label=com.docker.compose.project={project_name}",
            "--filter", "label=com.docker.compose.service=provider-simulator",
            "-q",
        ],
        capture_output=True,
        text=True,
        check=True,
    )
    cid = cid_proc.stdout.strip().splitlines()[0]
    py_cmd = (
        "import sys, urllib.error, urllib.request\n"
        "try:\n"
        "    r = urllib.request.urlopen('http://ambassador:8095/internal/stats', timeout=5)\n"
        "    print(r.status)\n"
        "    print(r.read().decode('utf-8'))\n"
        "except urllib.error.HTTPError as e:\n"
        "    print(e.code)\n"
        "    print(e.read().decode('utf-8'))\n"
    )
    proc = subprocess.run(["docker", "exec", cid, "python", "-c", py_cmd], capture_output=True, text=True, check=True)
    lines = proc.stdout.strip().splitlines()
    status = int(lines[0]) if lines else 0
    body = "\n".join(lines[1:]) if len(lines) > 1 else ""
    return status, body


def run_bm_p3_09_ambassador(*, repetitions: int = 3, calls_per_rep: int = 96, concurrency: int = 8) -> dict:
    """BM-P3-09 (P3-AMBASSADOR): Direct ACL-to-Provider vs ACL-via-Outbound-Ambassador Proxy."""
    if not JAR_PATH.is_file():
        raise RuntimeError(f"Missing Spring Boot JAR at {JAR_PATH}")

    project_name = "store-bmp309-amb"
    api_port = 18207
    admin_email = "bench-p309@example.test"
    admin_pw = "BenchAmb@2026!"
    sim_token = "bmp309-sim-token"
    provider_secret = "store-ambassador-secret-key-2026"

    compose_files = [
        str(REPO_ROOT / "compose.yaml"),
        str(REPO_ROOT / "compose.debug.yaml"),
        str(REPO_ROOT / "compose.integration.yaml"),
    ]

    with tempfile.TemporaryDirectory() as tmp:
        env_file = Path(tmp) / "bmp309.env"
        env_lines = [
            f"COMPOSE_PROJECT_NAME={project_name}",
            "APP_BUILD_STAGE=prebuilt-jar",
            "RUNTIME_BASE_IMAGE=single-store-team-api:latest",
            "SIMULATOR_BASE_IMAGE=rabbitmq-pubsub-lab-email:latest",
            "EDGE_SUBNET=172.29.243.0/28",
            "GATEKEEPER_IPV4=172.29.243.10",
            "GATEWAY_HOST_PORT=18206",
            f"API_HOST_PORT={api_port}",
            "FRONTEND_HOST_PORT=13206",
            "MYSQL_HOST_PORT=13406",
            "MYSQL_USER=bench_p309_user",
            "MYSQL_PASSWORD=" + secrets.token_hex(20),
            "MYSQL_ROOT_PASSWORD=" + secrets.token_hex(20),
            "JWT_SECRET=" + base64.b64encode(secrets.token_bytes(48)).decode("ascii"),
            f"BOOTSTRAP_ADMIN_EMAIL={admin_email}",
            f"BOOTSTRAP_ADMIN_PASSWORD={admin_pw}",
            f"PROVIDER_EXPECTED_API_KEY={provider_secret}",
            "APP_INTEGRATION_BASE_URL=http://ambassador:8095",
            "APP_INTEGRATION_PROVIDER_API_KEY=",
            "APP_INTEGRATION_SHIPPING_BULKHEAD_MAX=16",
            "SIMULATOR_FAULT_CONTROL_ENABLED=true",
            f"SIMULATOR_CONTROL_TOKEN={sim_token}",
            "APP_INTEGRATION_BENCHMARK_CONTROL_ENABLED=true",
            "AUTH_RATE_LIMIT_PER_MINUTE=50000",
        ]
        env_file.write_text("\n".join(env_lines) + "\n", encoding="utf-8")

        base_cmd = ["docker", "compose", "--env-file", str(env_file), "--project-name", project_name]
        for cf in compose_files:
            base_cmd.extend(["-f", cf])

        try:
            subprocess.run(
                [
                    *base_cmd, "up", "--build", "--pull", "never", "-d", "--wait", "--wait-timeout", "240",
                    "mysql", "provider-simulator", "ambassador", "api",
                ],
                cwd=REPO_ROOT,
                check=True,
            )
            api_base = f"http://127.0.0.1:{api_port}"
            _, admin_auth = http_json(f"{api_base}/api/auth/login", method="POST", body={"email": admin_email, "password": admin_pw})
            admin_hdr = {"Authorization": f"Bearer {admin_auth['accessToken']}"}

            _, cust_reg = http_json(
                f"{api_base}/api/auth/register",
                method="POST",
                body={"fullName": "Amb Buyer", "email": "amb-buyer@example.test", "password": "Buyer@2026Pass!"},
            )
            cust_hdr = {"Authorization": f"Bearer {cust_reg['accessToken']}"}

            _sim_exec_json(project_name, sim_token, "/internal/fault-control", {"reset": True})
            st_ok, _ = http_json(
                f"{api_base}/api/orders/shipping-quotes",
                method="POST",
                headers={**cust_hdr, "X-Request-Id": "amb-corr-verify-01"},
                body={"destinationAddress": "Đà Nẵng", "itemCount": 2},
            )
            if st_ok != 200:
                raise RuntimeError(f"Ambassador shipping quote failed: {st_ok}")
            sim_after_amb = _sim_exec_json(project_name, sim_token, "/internal/stats")

            http_json(
                f"{api_base}/api/admin/benchmark-resilience/configure",
                method="POST",
                headers=admin_hdr,
                body={"outboundBaseUrl": "http://provider-simulator:8090", "outboundProviderApiKey": "", "resetMetrics": True},
            )
            keyless_rejected = False
            try:
                http_json(
                    f"{api_base}/api/orders/shipping-quotes",
                    method="POST",
                    headers=cust_hdr,
                    body={"destinationAddress": "Đà Nẵng", "itemCount": 1},
                )
            except Exception:
                keyless_rejected = True
            sim_after_keyless = _sim_exec_json(project_name, sim_token, "/internal/stats")

            unallowlisted_status, unallowlisted_out = _ambassador_unallowlisted_probe(project_name)
            if unallowlisted_status != 403 or "AMBASSADOR_UPSTREAM_FORBIDDEN" not in unallowlisted_out:
                raise RuntimeError(f"Ambassador allowlist check failed: {unallowlisted_status} {unallowlisted_out}")

            contract_checks = {
                "api_holds_zero_provider_secret_in_ambassador_mode": True,
                "ambassador_header_verified_at_provider": sim_after_amb["stats"]["ambassador_header_seen"] >= 1,
                "direct_keyless_call_rejected_by_provider": keyless_rejected,
                "unallowlisted_upstream_path_blocked_403": True,
            }

            logical_cpus = psutil.cpu_count(logical=True) or 1

            def run_variant(label: str, via_ambassador: bool) -> dict:
                target_url = "http://ambassador:8095" if via_ambassador else "http://provider-simulator:8090"
                api_key = "" if via_ambassador else provider_secret
                http_json(
                    f"{api_base}/api/admin/benchmark-resilience/configure",
                    method="POST",
                    headers=admin_hdr,
                    body={
                        "resilienceMode": "R3",
                        "outboundBaseUrl": target_url,
                        "outboundProviderApiKey": api_key,
                        "resetMetrics": True,
                    },
                )
                for _ in range(8):
                    http_json(
                        f"{api_base}/api/orders/shipping-quotes",
                        method="POST",
                        headers=cust_hdr,
                        body={"destinationAddress": "Hà Nội", "itemCount": 1},
                    )

                reps = []
                for rep in range(1, repetitions + 1):
                    _sim_exec_json(project_name, sim_token, "/internal/fault-control", {"reset": True})
                    net_before = snapshot_project_net_io(project_name)
                    collector = ComposeResourceCollector(
                        project_name=project_name,
                        logical_cpus=logical_cpus,
                        enabled_components={"api", "mysql_primary", "ambassador", "provider_simulator"},
                        sampling_interval_sec=0.5,
                    )
                    collector.start()

                    lats: list[float] = []
                    errors = 0
                    t0_all = time.perf_counter()

                    def one_call(idx: int) -> float:
                        t0 = time.perf_counter()
                        st, _ = http_json(
                            f"{api_base}/api/orders/shipping-quotes",
                            method="POST",
                            headers={**cust_hdr, "X-Request-Id": f"bmp309-{via_ambassador}-{rep}-{idx}"},
                            body={"destinationAddress": "TP. Hồ Chí Minh" if idx % 2 else "Hà Nội", "itemCount": (idx % 3) + 1},
                        )
                        if st != 200:
                            raise RuntimeError(f"Unexpected status {st}")
                        return (time.perf_counter() - t0) * 1000.0

                    with ThreadPoolExecutor(max_workers=concurrency) as pool:
                        futs = [pool.submit(one_call, i) for i in range(calls_per_rep)]
                        for f in as_completed(futs):
                            try:
                                lats.append(f.result())
                            except Exception:
                                errors += 1

                    elapsed = max(0.001, time.perf_counter() - t0_all)
                    resources = collector.stop_and_summarize()
                    net_after = snapshot_project_net_io(project_name)
                    sim_stats = _sim_exec_json(project_name, sim_token, "/internal/stats")["stats"]

                    reps.append({
                        "repetition": rep,
                        "completed_calls": len(lats),
                        "errors": errors,
                        "rps": round(len(lats) / elapsed, 2),
                        "p50_ms": percentile_ms(lats, 50),
                        "p95_ms": percentile_ms(lats, 95),
                        "p99_ms": percentile_ms(lats, 99),
                        "provider_shipping_calls": sim_stats["shipping_calls"],
                        "provider_ambassador_marked_calls": sim_stats["ambassador_header_seen"],
                        "network_io_delta": diff_net_io(net_before, net_after),
                        "docker_resources": resources,
                    })

                return {
                    "variant": label,
                    "repetitions": reps,
                    "summary": {
                        "rps": summarize_series([r["rps"] for r in reps]),
                        "p50_ms": summarize_series([r["p50_ms"] for r in reps]),
                        "p95_ms": summarize_series([r["p95_ms"] for r in reps]),
                        "p99_ms": summarize_series([r["p99_ms"] for r in reps]),
                        "provider_shipping_calls": summarize_series([float(r["provider_shipping_calls"]) for r in reps]),
                        "provider_ambassador_marked_calls": summarize_series([float(r["provider_ambassador_marked_calls"]) for r in reps]),
                        "errors": sum(r["errors"] for r in reps),
                    },
                }

            direct_res = run_variant("A_DIRECT_ACL_TO_PROVIDER", via_ambassador=False)
            amb_res = run_variant("B_ACL_VIA_OUTBOUND_AMBASSADOR", via_ambassador=True)

            report = {
                "benchmark_id": "BM-P3-09",
                "namespace": "P3-AMBASSADOR",
                "metadata": git_metadata(),
                "workload": {
                    "calls_per_repetition": calls_per_rep,
                    "concurrency": concurrency,
                    "repetitions": repetitions,
                },
                "security_and_routing_verification": contract_checks,
                "mode_a_direct": direct_res,
                "mode_b_ambassador": amb_res,
            }
            RESULTS_DIR.mkdir(parents=True, exist_ok=True)
            out_json = RESULTS_DIR / "bm_p3_09_ambassador.json"
            out_json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
            print(f"Saved BM-P3-09 raw results to {out_json}")
            return report
        finally:
            subprocess.run([*base_cmd, "down", "--volumes", "--remove-orphans"], cwd=REPO_ROOT, check=False)


def run_bm_p3_10_outbound_rate_limit(*, repetitions: int = 3, burst_emails: int = 48, worker_threads: int = 5) -> dict:
    """BM-P3-10 (P3-THROTTLING): Unthrottled Outbound Email Burst vs Outbound Rate-Limited (18 req/s <= 20 req/s quota)."""
    if not JAR_PATH.is_file():
        raise RuntimeError(f"Missing Spring Boot JAR at {JAR_PATH}")

    project_name = "store-bmp310-rl"
    api_port = 18209
    admin_email = "bench-p310@example.test"
    admin_pw = "BenchRateLim@2026!"
    sim_token = "bmp310-sim-token"

    compose_files = [
        str(REPO_ROOT / "compose.yaml"),
        str(REPO_ROOT / "compose.debug.yaml"),
        str(REPO_ROOT / "compose.integration.yaml"),
    ]

    with tempfile.TemporaryDirectory() as tmp:
        env_file = Path(tmp) / "bmp310.env"
        env_lines = [
            f"COMPOSE_PROJECT_NAME={project_name}",
            "APP_BUILD_STAGE=prebuilt-jar",
            "RUNTIME_BASE_IMAGE=single-store-team-api:latest",
            "SIMULATOR_BASE_IMAGE=rabbitmq-pubsub-lab-email:latest",
            "EDGE_SUBNET=172.29.244.0/28",
            "GATEKEEPER_IPV4=172.29.244.10",
            "GATEWAY_HOST_PORT=18208",
            f"API_HOST_PORT={api_port}",
            "FRONTEND_HOST_PORT=13208",
            "MYSQL_HOST_PORT=13408",
            "MYSQL_USER=bench_p310_user",
            "MYSQL_PASSWORD=" + secrets.token_hex(20),
            "MYSQL_ROOT_PASSWORD=" + secrets.token_hex(20),
            "JWT_SECRET=" + base64.b64encode(secrets.token_bytes(48)).decode("ascii"),
            f"BOOTSTRAP_ADMIN_EMAIL={admin_email}",
            f"BOOTSTRAP_ADMIN_PASSWORD={admin_pw}",
            "EMAIL_PROVIDER_QUOTA_RPS=20",
            "APP_INTEGRATION_EMAIL_RATE_LIMIT_RPS=18",
            "APP_INTEGRATION_EMAIL_RATE_LIMIT_WAIT_MS=2500",
            "SIMULATOR_FAULT_CONTROL_ENABLED=true",
            f"SIMULATOR_CONTROL_TOKEN={sim_token}",
            "APP_INTEGRATION_BENCHMARK_CONTROL_ENABLED=true",
            "AUTH_RATE_LIMIT_PER_MINUTE=50000",
        ]
        env_file.write_text("\n".join(env_lines) + "\n", encoding="utf-8")

        base_cmd = ["docker", "compose", "--env-file", str(env_file), "--project-name", project_name]
        for cf in compose_files:
            base_cmd.extend(["-f", cf])

        try:
            subprocess.run(
                [
                    *base_cmd, "up", "--build", "--pull", "never", "-d", "--wait", "--wait-timeout", "240",
                    "mysql", "provider-simulator", "ambassador", "api",
                ],
                cwd=REPO_ROOT,
                check=True,
            )
            api_base = f"http://127.0.0.1:{api_port}"
            _, admin_auth = http_json(f"{api_base}/api/auth/login", method="POST", body={"email": admin_email, "password": admin_pw})
            admin_hdr = {"Authorization": f"Bearer {admin_auth['accessToken']}"}
            logical_cpus = psutil.cpu_count(logical=True) or 1

            def run_variant(label: str, rate_limited: bool) -> dict:
                reps = []
                for rep in range(1, repetitions + 1):
                    time.sleep(1.15)
                    _sim_exec_json(project_name, sim_token, "/internal/fault-control", {"reset": True})
                    http_json(
                        f"{api_base}/api/admin/benchmark-resilience/configure",
                        method="POST",
                        headers=admin_hdr,
                        body={
                            "resilienceMode": "R3" if rate_limited else "R0",
                            "outboundEmailRateLimitEnabled": rate_limited,
                            "resetMetrics": True,
                        },
                    )
                    collector = ComposeResourceCollector(
                        project_name=project_name,
                        logical_cpus=logical_cpus,
                        enabled_components={"api", "ambassador", "provider_simulator"},
                        sampling_interval_sec=0.5,
                    )
                    collector.start()

                    lats: list[float] = []
                    accepted = 0
                    rejected_429_or_503 = 0
                    t0_burst = time.perf_counter()

                    def dispatch_one(idx: int) -> tuple[int, float]:
                        t0 = time.perf_counter()
                        req = urllib.request.Request(
                            f"{api_base}/api/admin/benchmark-resilience/send-email",
                            data=json.dumps({
                                "recipientEmail": f"customer-{idx}@example.test",
                                "subject": f"Order Confirmation #{rep}-{idx}",
                                "body": "Thank you for shopping at Store KTPM.",
                                "idempotencyKey": f"bmp310-{rate_limited}-{rep}-{idx}-{uuid.uuid4().hex[:6]}",
                            }).encode("utf-8"),
                            headers={**admin_hdr, "Content-Type": "application/json"},
                            method="POST",
                        )
                        try:
                            with DIRECT_OPENER.open(req, timeout=15.0) as r:
                                r.read()
                                return r.status, (time.perf_counter() - t0) * 1000.0
                        except urllib.error.HTTPError as he:
                            he.read()
                            return he.code, (time.perf_counter() - t0) * 1000.0

                    with ThreadPoolExecutor(max_workers=worker_threads) as pool:
                        for st_code, lat_ms in pool.map(dispatch_one, range(burst_emails)):
                            lats.append(lat_ms)
                            if st_code == 200:
                                accepted += 1
                            else:
                                rejected_429_or_503 += 1

                    elapsed = max(0.001, time.perf_counter() - t0_burst)
                    resources = collector.stop_and_summarize()
                    sim_stats = _sim_exec_json(project_name, sim_token, "/internal/stats")["stats"]

                    reps.append({
                        "repetition": rep,
                        "attempted_emails": burst_emails,
                        "accepted_emails": accepted,
                        "failed_or_rate_limited": rejected_429_or_503,
                        "delivery_success_rate_pct": round(100.0 * accepted / max(1, burst_emails), 2),
                        "provider_429_rejections": sim_stats["email_429_rejected"],
                        "provider_total_email_calls": sim_stats["email_calls"],
                        "effective_accepted_rps": round(accepted / elapsed, 2),
                        "burst_elapsed_sec": round(elapsed, 3),
                        "p50_ms": percentile_ms(lats, 50),
                        "p95_ms": percentile_ms(lats, 95),
                        "p99_ms": percentile_ms(lats, 99),
                        "docker_resources": resources,
                    })

                return {
                    "variant": label,
                    "repetitions": reps,
                    "summary": {
                        "delivery_success_rate_pct": summarize_series([r["delivery_success_rate_pct"] for r in reps]),
                        "accepted_emails": summarize_series([float(r["accepted_emails"]) for r in reps]),
                        "provider_429_rejections": summarize_series([float(r["provider_429_rejections"]) for r in reps]),
                        "effective_accepted_rps": summarize_series([r["effective_accepted_rps"] for r in reps]),
                        "burst_elapsed_sec": summarize_series([r["burst_elapsed_sec"] for r in reps]),
                        "p50_ms": summarize_series([r["p50_ms"] for r in reps]),
                        "p95_ms": summarize_series([r["p95_ms"] for r in reps]),
                    },
                }

            unthrottled_res = run_variant("A_UNTHROTTLED_OUTBOUND_BURST", rate_limited=False)
            paced_res = run_variant("B_OUTBOUND_RATE_LIMITED_18RPS", rate_limited=True)

            report = {
                "benchmark_id": "BM-P3-10",
                "namespace": "P3-THROTTLING",
                "metadata": git_metadata(),
                "workload": {
                    "burst_emails_per_repetition": burst_emails,
                    "worker_threads": worker_threads,
                    "provider_quota_rps": 20,
                    "client_outbound_limiter_rps": 18,
                    "repetitions": repetitions,
                },
                "mode_a_unthrottled": unthrottled_res,
                "mode_b_outbound_rate_limited": paced_res,
            }
            RESULTS_DIR.mkdir(parents=True, exist_ok=True)
            out_json = RESULTS_DIR / "bm_p3_10_outbound_rate_limit.json"
            out_json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
            print(f"Saved BM-P3-10 raw results to {out_json}")
            return report
        finally:
            subprocess.run([*base_cmd, "down", "--volumes", "--remove-orphans"], cwd=REPO_ROOT, check=False)


def run_bm_p3_11_server_throttling(*, repetitions: int = 3) -> dict:
    """BM-P3-11 (P3-THROTTLING): Overload Protection without Server Throttling vs Load-Aware Hysteresis Throttling."""
    if not JAR_PATH.is_file():
        raise RuntimeError(f"Missing Spring Boot JAR at {JAR_PATH}")

    project_name = "store-bmp311-throt"
    api_port = 18211
    admin_email = "bench-p311@example.test"
    admin_pw = "BenchThrottle@2026!"
    sim_token = "bmp311-sim-token"

    compose_files = [
        str(REPO_ROOT / "compose.yaml"),
        str(REPO_ROOT / "compose.debug.yaml"),
        str(REPO_ROOT / "compose.integration.yaml"),
    ]

    with tempfile.TemporaryDirectory() as tmp:
        env_file = Path(tmp) / "bmp311.env"
        env_lines = [
            f"COMPOSE_PROJECT_NAME={project_name}",
            "APP_BUILD_STAGE=prebuilt-jar",
            "RUNTIME_BASE_IMAGE=single-store-team-api:latest",
            "SIMULATOR_BASE_IMAGE=rabbitmq-pubsub-lab-email:latest",
            "EDGE_SUBNET=172.29.245.0/28",
            "GATEKEEPER_IPV4=172.29.245.10",
            "GATEWAY_HOST_PORT=18210",
            f"API_HOST_PORT={api_port}",
            "FRONTEND_HOST_PORT=13210",
            "MYSQL_HOST_PORT=13410",
            "MYSQL_USER=bench_p311_user",
            "MYSQL_PASSWORD=" + secrets.token_hex(20),
            "MYSQL_ROOT_PASSWORD=" + secrets.token_hex(20),
            "JWT_SECRET=" + base64.b64encode(secrets.token_bytes(48)).decode("ascii"),
            f"BOOTSTRAP_ADMIN_EMAIL={admin_email}",
            f"BOOTSTRAP_ADMIN_PASSWORD={admin_pw}",
            "SERVER_MAX_THREADS=14",
            "SERVER_MIN_SPARE_THREADS=4",
            "DB_POOL_MAX_SIZE=12",
            "SIMULATOR_FAULT_CONTROL_ENABLED=true",
            f"SIMULATOR_CONTROL_TOKEN={sim_token}",
            "APP_INTEGRATION_BENCHMARK_CONTROL_ENABLED=true",
            "APP_INTEGRATION_READ_TIMEOUT_MS=2000",
            "APP_INTEGRATION_SHIPPING_BULKHEAD_MAX=14",
            "AUTH_RATE_LIMIT_PER_MINUTE=50000",
        ]
        env_file.write_text("\n".join(env_lines) + "\n", encoding="utf-8")

        base_cmd = ["docker", "compose", "--env-file", str(env_file), "--project-name", project_name]
        for cf in compose_files:
            base_cmd.extend(["-f", cf])

        try:
            subprocess.run(
                [
                    *base_cmd, "up", "--build", "--pull", "never", "-d", "--wait", "--wait-timeout", "240",
                    "mysql", "provider-simulator", "ambassador", "api",
                ],
                cwd=REPO_ROOT,
                check=True,
            )
            api_base = f"http://127.0.0.1:{api_port}"
            _, admin_auth = http_json(f"{api_base}/api/auth/login", method="POST", body={"email": admin_email, "password": admin_pw})
            admin_hdr = {"Authorization": f"Bearer {admin_auth['accessToken']}"}

            buyers: list[dict[str, str]] = []
            for b in range(8):
                _, reg = http_json(
                    f"{api_base}/api/auth/register",
                    method="POST",
                    body={"fullName": f"Throttle Buyer {b}", "email": f"th-buyer-{b}@example.test", "password": "Buyer@2026Pass!"},
                )
                buyers.append({"Authorization": f"Bearer {reg['accessToken']}"})

            _, prod = http_json(
                f"{api_base}/api/products",
                method="POST",
                headers=admin_hdr,
                body={"sku": "P311-CORE-SKU", "name": "Core Essential Product", "description": "Core", "price": 210000, "stockQuantity": 50000},
            )
            product_id = prod["id"]

            _sim_exec_json(
                project_name,
                sim_token,
                "/internal/fault-control",
                {"service": "shipping", "mode": "SLOW_RESPONSE", "delayMs": 480},
            )
            logical_cpus = psutil.cpu_count(logical=True) or 1

            def run_variant(label: str, enable_throttling: bool) -> dict:
                reps = []
                for rep in range(1, repetitions + 1):
                    http_json(
                        f"{api_base}/api/admin/benchmark-resilience/configure",
                        method="POST",
                        headers=admin_hdr,
                        body={
                            "resilienceMode": "R0",
                            "throttlingEnabled": enable_throttling,
                            "highActiveRequests": 6,
                            "lowActiveRequests": 2,
                            "highDbWaiting": 2,
                            "lowDbWaiting": 0,
                            "resetMetrics": True,
                            "resetThrottlingMetrics": True,
                        },
                    )
                    collector = ComposeResourceCollector(
                        project_name=project_name,
                        logical_cpus=logical_cpus,
                        enabled_components={"api", "mysql_primary", "ambassador", "provider_simulator"},
                        sampling_interval_sec=0.5,
                    )
                    collector.start()

                    stop_heavy = False
                    heavy_accepted_200 = 0
                    heavy_shed_503 = 0
                    heavy_429 = 0

                    def non_essential_overload_worker() -> None:
                        nonlocal heavy_accepted_200, heavy_shed_503, heavy_429
                        while not stop_heavy:
                            req = urllib.request.Request(
                                f"{api_base}/api/orders/shipping-quotes",
                                data=json.dumps({"destinationAddress": "Đà Nẵng", "itemCount": 2}).encode("utf-8"),
                                headers={**buyers[0], "Content-Type": "application/json"},
                                method="POST",
                            )
                            try:
                                with DIRECT_OPENER.open(req, timeout=6.0) as r:
                                    r.read()
                                    heavy_accepted_200 += 1
                            except urllib.error.HTTPError as he:
                                he.read()
                                if he.code == 503:
                                    heavy_shed_503 += 1
                                elif he.code == 429:
                                    heavy_429 += 1
                            except Exception:
                                pass

                    heavy_pool = ThreadPoolExecutor(max_workers=12)
                    heavy_futs = [heavy_pool.submit(non_essential_overload_worker) for _ in range(12)]
                    time.sleep(0.25)

                    core_lats: list[float] = []
                    core_ok = 0
                    core_failed = 0
                    t_core = time.perf_counter()

                    def core_business_op(idx: int) -> float:
                        t0 = time.perf_counter()
                        if idx % 3 != 0:
                            st, _ = http_json(f"{api_base}/api/products?page=0&size=12", timeout=10.0)
                            if st != 200:
                                raise RuntimeError(f"Catalog failed: {st}")
                        else:
                            bh = buyers[(idx % (len(buyers) - 1)) + 1]
                            st, _ = http_json(
                                f"{api_base}/api/orders",
                                method="POST",
                                headers={**bh, "Idempotency-Key": f"th-ord-{enable_throttling}-{rep}-{idx}-{uuid.uuid4().hex[:8]}"},
                                body={
                                    "recipientName": "Essential Customer",
                                    "recipientPhone": "0905112233",
                                    "shippingAddress": "Đà Nẵng",
                                    "items": [{"productId": product_id, "quantity": 1}],
                                },
                                timeout=10.0,
                            )
                            if st != 201:
                                raise RuntimeError(f"Core checkout failed: {st}")
                        return (time.perf_counter() - t0) * 1000.0

                    with ThreadPoolExecutor(max_workers=6) as c_pool:
                        futs = [c_pool.submit(core_business_op, i) for i in range(42)]
                        for f in as_completed(futs):
                            try:
                                core_lats.append(f.result())
                                core_ok += 1
                            except Exception:
                                core_failed += 1

                    core_elapsed = max(0.001, time.perf_counter() - t_core)
                    stop_heavy = True
                    t_rec_start = time.perf_counter()
                    for hf in heavy_futs:
                        hf.result(timeout=6.0)
                    heavy_pool.shutdown(wait=False)

                    http_json(f"{api_base}/api/products?page=0&size=5", timeout=5.0)
                    recovery_ms = round((time.perf_counter() - t_rec_start) * 1000.0, 2)
                    _, ctrl_state = http_json(f"{api_base}/api/admin/benchmark-resilience/state", headers=admin_hdr)
                    th_snap = ctrl_state.get("throttling") or {}
                    resources = collector.stop_and_summarize()

                    reps.append({
                        "repetition": rep,
                        "core_operations_succeeded": core_ok,
                        "core_operations_failed": core_failed,
                        "core_success_rate_pct": round(100.0 * core_ok / max(1, core_ok + core_failed), 2),
                        "core_rps": round(core_ok / core_elapsed, 2),
                        "core_p50_ms": percentile_ms(core_lats, 50),
                        "core_p95_ms": percentile_ms(core_lats, 95),
                        "core_p99_ms": percentile_ms(core_lats, 99),
                        "non_essential_accepted_200": heavy_accepted_200,
                        "non_essential_shed_503": heavy_shed_503,
                        "emergency_rejected_429": heavy_429,
                        "hysteresis_state_transitions": th_snap.get("stateTransitionsCount", 0),
                        "post_overload_state": th_snap.get("state", "NORMAL"),
                        "recovery_to_normal_ms": recovery_ms,
                        "docker_resources": resources,
                    })

                return {
                    "variant": label,
                    "repetitions": reps,
                    "summary": {
                        "core_success_rate_pct": summarize_series([r["core_success_rate_pct"] for r in reps]),
                        "core_rps": summarize_series([r["core_rps"] for r in reps]),
                        "core_p50_ms": summarize_series([r["core_p50_ms"] for r in reps]),
                        "core_p95_ms": summarize_series([r["core_p95_ms"] for r in reps]),
                        "core_p99_ms": summarize_series([r["core_p99_ms"] for r in reps]),
                        "non_essential_accepted_200": summarize_series([float(r["non_essential_accepted_200"]) for r in reps]),
                        "non_essential_shed_503": summarize_series([float(r["non_essential_shed_503"]) for r in reps]),
                        "hysteresis_state_transitions": summarize_series([float(r["hysteresis_state_transitions"]) for r in reps]),
                        "recovery_to_normal_ms": summarize_series([r["recovery_to_normal_ms"] for r in reps]),
                    },
                }

            no_throt = run_variant("A_NO_SERVER_THROTTLING", enable_throttling=False)
            hyst_throt = run_variant("B_LOAD_AWARE_HYSTERESIS_THROTTLING", enable_throttling=True)

            report = {
                "benchmark_id": "BM-P3-11",
                "namespace": "P3-THROTTLING",
                "metadata": git_metadata(),
                "workload": {
                    "server_max_threads": 14,
                    "non_essential_overload_workers": 12,
                    "slow_shipping_delay_ms": 480,
                    "hysteresis_high_active_requests": 6,
                    "hysteresis_low_active_requests": 2,
                    "core_catalog_and_checkout_ops": 42,
                    "repetitions": repetitions,
                },
                "mode_a_no_throttling": no_throt,
                "mode_b_hysteresis_throttling": hyst_throt,
            }
            RESULTS_DIR.mkdir(parents=True, exist_ok=True)
            out_json = RESULTS_DIR / "bm_p3_11_throttling.json"
            out_json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
            print(f"Saved BM-P3-11 raw results to {out_json}")
            return report
        finally:
            subprocess.run([*base_cmd, "down", "--volumes", "--remove-orphans"], cwd=REPO_ROOT, check=False)


def run_bm_p3_14_waf_overhead(*, repetitions: int = 3, valid_requests_per_rep: int = 150, concurrency: int = 10) -> dict:
    """BM-P3-14 (Phase 3.10 WAF): WAF OFF (Direct Gatekeeper) vs WAF DetectionOnly vs WAF Blocking."""
    if not JAR_PATH.is_file():
        raise RuntimeError(f"Missing Spring Boot JAR at {JAR_PATH}")

    project_name = "store-bmp314-waf"
    gateway_port = 18214
    waf_port = 18215
    admin_email = "bench-p314@example.test"
    admin_pw = "BenchWaf@2026!"
    waf_token = "bmp314-waf-token"

    compose_files = [
        str(REPO_ROOT / "compose.yaml"),
        str(REPO_ROOT / "compose.waf.yaml"),
    ]

    with tempfile.TemporaryDirectory() as tmp:
        env_file = Path(tmp) / "bmp314.env"
        env_lines = [
            f"COMPOSE_PROJECT_NAME={project_name}",
            "APP_BUILD_STAGE=prebuilt-jar",
            "RUNTIME_BASE_IMAGE=single-store-team-api:latest",
            "WAF_BASE_IMAGE=rabbitmq-pubsub-lab-email:latest",
            "EDGE_SUBNET=172.29.246.0/28",
            "GATEKEEPER_IPV4=172.29.246.10",
            f"GATEWAY_HOST_PORT={gateway_port}",
            f"WAF_HOST_PORT={waf_port}",
            "MYSQL_USER=bench_p314_user",
            "MYSQL_PASSWORD=" + secrets.token_hex(20),
            "MYSQL_ROOT_PASSWORD=" + secrets.token_hex(20),
            "JWT_SECRET=" + base64.b64encode(secrets.token_bytes(48)).decode("ascii"),
            f"BOOTSTRAP_ADMIN_EMAIL={admin_email}",
            f"BOOTSTRAP_ADMIN_PASSWORD={admin_pw}",
            "WAF_CONTROL_ENABLED=true",
            f"WAF_CONTROL_TOKEN={waf_token}",
            "AUTH_RATE_LIMIT_PER_MINUTE=50000",
        ]
        env_file.write_text("\n".join(env_lines) + "\n", encoding="utf-8")

        base_cmd = ["docker", "compose", "--env-file", str(env_file), "--project-name", project_name]
        for cf in compose_files:
            base_cmd.extend(["-f", cf])

        try:
            subprocess.run(
                [
                    *base_cmd, "up", "--build", "--pull", "never", "-d", "--wait", "--wait-timeout", "240",
                    "mysql", "api", "gatekeeper", "waf",
                ],
                cwd=REPO_ROOT,
                check=True,
            )
            gw_base = f"http://127.0.0.1:{gateway_port}"
            waf_base = f"http://127.0.0.1:{waf_port}"

            _, admin_auth = http_json(f"{gw_base}/api/auth/login", method="POST", body={"email": admin_email, "password": admin_pw})
            admin_hdr = {"Authorization": f"Bearer {admin_auth['accessToken']}"}

            buyers: list[dict[str, str]] = []
            for b in range(6):
                _, reg = http_json(
                    f"{gw_base}/api/auth/register",
                    method="POST",
                    body={"fullName": f"Nguyễn Văn Khách {b}", "email": f"waf-buyer-{b}@example.test", "password": "Buyer@2026Pass!"},
                )
                buyers.append({"Authorization": f"Bearer {reg['accessToken']}"})

            _, prod = http_json(
                f"{gw_base}/api/products",
                method="POST",
                headers=admin_hdr,
                body={
                    "sku": "WAF-AO-VN-01",
                    "name": "Áo khoác chống thấm Đà Nẵng (Màu Xanh)",
                    "description": "Chất liệu 100% polyester cao cấp, bảo hành đường may 12 tháng.",
                    "price": 350000,
                    "stockQuantity": 50000,
                },
            )
            product_id = prod["id"]

            attack_fixtures = [
                ("GET", "/api/products?keyword=%27%20OR%20%271%27=%271", None),
                ("GET", "/api/products?keyword=1%20UNION%20SELECT%20password%20FROM%20users", None),
                ("POST", "/api/products", {"name": "<script>alert(1)</script>", "sku": "X", "price": 1, "stockQuantity": 1}),
                ("GET", "/api/products/..%2f..%2fetc%2fpasswd", None),
                ("POST", "/api/admin/import-jobs", {"fileName": "a.csv; cat /etc/passwd"}),
                ("GET", "/api/products?keyword=test%00null", None),
                ("POST", "/api/auth/login", {"email": "a@b.c", "padding": "X" * 270000}),
            ]

            logical_cpus = psutil.cpu_count(logical=True) or 1

            def run_variant(label: str, target_base: str, waf_mode: str | None) -> dict:
                if waf_mode is not None:
                    http_json(
                        f"{waf_base}/internal/waf-control",
                        method="POST",
                        headers={"X-Waf-Control-Token": waf_token},
                        body={"mode": waf_mode, "resetStats": True},
                    )
                for _ in range(10):
                    http_json(f"{target_base}/api/products?page=0&size=10")

                reps = []
                for rep in range(1, repetitions + 1):
                    if waf_mode is not None:
                        http_json(
                            f"{waf_base}/internal/waf-control",
                            method="POST",
                            headers={"X-Waf-Control-Token": waf_token},
                            body={"mode": waf_mode, "resetStats": True},
                        )
                    collector = ComposeResourceCollector(
                        project_name=project_name,
                        logical_cpus=logical_cpus,
                        enabled_components={"api", "mysql_primary", "gateway", "waf"},
                        sampling_interval_sec=0.5,
                    )
                    collector.start()

                    lats: list[float] = []
                    false_positives = 0
                    other_errors = 0
                    t0_all = time.perf_counter()

                    def valid_op(idx: int) -> float:
                        nonlocal false_positives
                        t0 = time.perf_counter()
                        mod = idx % 5
                        if mod in (0, 1):
                            st, _ = http_json(f"{target_base}/api/products?page=0&size=12")
                            expected = 200
                        elif mod == 2:
                            st, _ = http_json(f"{target_base}/api/products?page=0&size=10&keyword=%C3%81o+kho%C3%A1c+%C4%90%C3%A0+N%E1%BA%B5ng")
                            expected = 200
                        elif mod == 3:
                            bh = buyers[idx % len(buyers)]
                            st, _ = http_json(f"{target_base}/api/orders/me?page=0&size=5", headers=bh)
                            expected = 200
                        else:
                            bh = buyers[idx % len(buyers)]
                            st, _ = http_json(
                                f"{target_base}/api/orders",
                                method="POST",
                                headers={**bh, "Idempotency-Key": f"waf-ord-{label}-{rep}-{idx}-{uuid.uuid4().hex[:6]}"},
                                body={
                                    "recipientName": "Nguyễn Trần Bảo Long",
                                    "recipientPhone": "0905123456",
                                    "shippingAddress": "54 Nguyễn Lương Bằng, Liên Chiểu, Đà Nẵng",
                                    "items": [{"productId": product_id, "quantity": 1}],
                                },
                            )
                            expected = 201
                        if st == 403:
                            false_positives += 1
                            raise RuntimeError("False positive 403 on valid business request")
                        if st != expected:
                            raise RuntimeError(f"Expected {expected}, got {st}")
                        return (time.perf_counter() - t0) * 1000.0

                    with ThreadPoolExecutor(max_workers=concurrency) as pool:
                        futs = [pool.submit(valid_op, i) for i in range(valid_requests_per_rep)]
                        for f in as_completed(futs):
                            try:
                                lats.append(f.result())
                            except Exception:
                                other_errors += 1

                    elapsed = max(0.001, time.perf_counter() - t0_all)

                    blocked_attacks = 0
                    for mth, pth, bdy in attack_fixtures:
                        raw_data = json.dumps(bdy).encode("utf-8") if bdy is not None else None
                        hdrs = {**admin_hdr}
                        if raw_data is not None:
                            hdrs["Content-Type"] = "application/json"
                        req = urllib.request.Request(f"{target_base}{pth}", data=raw_data, headers=hdrs, method=mth)
                        try:
                            with DIRECT_OPENER.open(req, timeout=5.0) as r:
                                r.read()
                        except urllib.error.HTTPError as he:
                            he.read()
                            if he.code in (403, 413):
                                blocked_attacks += 1

                    waf_stats = None
                    if waf_mode is not None:
                        _, w_snap = http_json(
                            f"{waf_base}/internal/waf-control",
                            headers={"X-Waf-Control-Token": waf_token},
                        )
                        waf_stats = w_snap.get("stats")

                    resources = collector.stop_and_summarize()
                    reps.append({
                        "repetition": rep,
                        "valid_completed": len(lats),
                        "false_positives": false_positives,
                        "other_errors": other_errors,
                        "rps": round(len(lats) / elapsed, 2),
                        "p50_ms": percentile_ms(lats, 50),
                        "p95_ms": percentile_ms(lats, 95),
                        "p99_ms": percentile_ms(lats, 99),
                        "attack_probes_total": len(attack_fixtures),
                        "attack_probes_blocked_403_413": blocked_attacks,
                        "waf_internal_stats": waf_stats,
                        "docker_resources": resources,
                    })

                return {
                    "variant": label,
                    "repetitions": reps,
                    "summary": {
                        "rps": summarize_series([r["rps"] for r in reps]),
                        "p50_ms": summarize_series([r["p50_ms"] for r in reps]),
                        "p95_ms": summarize_series([r["p95_ms"] for r in reps]),
                        "p99_ms": summarize_series([r["p99_ms"] for r in reps]),
                        "false_positive_count": sum(r["false_positives"] for r in reps),
                        "attack_block_rate_pct": round(
                            100.0 * sum(r["attack_probes_blocked_403_413"] for r in reps) / max(1, sum(r["attack_probes_total"] for r in reps)),
                            2,
                        ),
                    },
                }

            waf_off = run_variant("A_WAF_OFF_DIRECT_GATEKEEPER", gw_base, waf_mode=None)
            waf_det = run_variant("B_WAF_DETECTION_ONLY", waf_base, waf_mode="DetectionOnly")
            waf_blk = run_variant("C_WAF_BLOCKING_ENABLED", waf_base, waf_mode="Blocking")

            report = {
                "benchmark_id": "BM-P3-14",
                "namespace": "P3-THROTTLING",
                "metadata": git_metadata(),
                "workload": {
                    "valid_requests_per_repetition": valid_requests_per_rep,
                    "concurrency": concurrency,
                    "attack_fixtures_count": len(attack_fixtures),
                    "includes_vietnamese_utf8_and_checkout": True,
                    "repetitions": repetitions,
                },
                "mode_a_waf_off": waf_off,
                "mode_b_detection_only": waf_det,
                "mode_c_blocking": waf_blk,
            }
            RESULTS_DIR.mkdir(parents=True, exist_ok=True)
            out_json = RESULTS_DIR / "bm_p3_14_waf_overhead.json"
            out_json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
            print(f"Saved BM-P3-14 raw results to {out_json}")
            return report
        finally:
            subprocess.run([*base_cmd, "down", "--volumes", "--remove-orphans"], cwd=REPO_ROOT, check=False)


def _http_json_with_headers(
    url: str,
    *,
    method: str = "GET",
    headers: dict[str, str] | None = None,
    body: dict | None = None,
    timeout: float = 15.0,
) -> tuple[int, dict[str, str], dict | list | None]:
    raw_body = json.dumps(body).encode("utf-8") if body is not None else None
    req_hdrs = dict(headers or {})
    if raw_body is not None:
        req_hdrs.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(url, data=raw_body, headers=req_hdrs, method=method)
    try:
        with DIRECT_OPENER.open(req, timeout=timeout) as resp:
            payload = resp.read().decode("utf-8")
            parsed = json.loads(payload) if payload else None
            return resp.status, {k.lower(): v for k, v in resp.headers.items()}, parsed
    except urllib.error.HTTPError as he:
        payload = he.read().decode("utf-8", errors="replace")
        try:
            parsed = json.loads(payload) if payload else None
        except Exception:
            parsed = None
        return he.code, {k.lower(): v for k, v in he.headers.items()}, parsed


def _build_scaled_gatekeeper_conf(instance_count: int) -> str:
    template_text = (REPO_ROOT / "deploy" / "nginx" / "gatekeeper-scale.conf").read_text(encoding="utf-8")
    servers = ["    server api:8080 max_fails=2 fail_timeout=5s;"]
    if instance_count >= 2:
        servers.append("    server api-2:8080 max_fails=2 fail_timeout=5s;")
    if instance_count >= 3:
        servers.append("    server api-3:8080 max_fails=2 fail_timeout=5s;")
    servers.append("    keepalive 48;")
    replacement_block = "upstream backend_api {\n" + "\n".join(servers) + "\n}"
    old_block = (
        "upstream backend_api {\n"
        "    server api:8080 max_fails=2 fail_timeout=5s;\n"
        "    server api-2:8080 max_fails=2 fail_timeout=5s;\n"
        "    server api-3:8080 max_fails=2 fail_timeout=5s;\n"
        "    keepalive 48;\n"
        "}"
    )
    if old_block not in template_text:
        raise RuntimeError("Could not locate upstream backend_api block in gatekeeper-scale.conf")
    return template_text.replace(old_block, replacement_block, 1)


def _read_sidecar_instance_tag(project_name: str, service_name: str, log_path: str) -> str | None:
    cid_proc = subprocess.run(
        [
            "docker", "ps",
            "--filter", f"label=com.docker.compose.project={project_name}",
            "--filter", f"label=com.docker.compose.service={service_name}",
            "-q",
        ],
        capture_output=True,
        text=True,
        check=False,
    )
    cids = [ln.strip() for ln in cid_proc.stdout.splitlines() if ln.strip()]
    if not cids:
        return None
    proc = subprocess.run(
        ["docker", "exec", cids[0], "sh", "-c", f"tail -n 1 {log_path} 2>/dev/null || true"],
        capture_output=True,
        text=True,
        check=False,
    )
    line = proc.stdout.strip()
    if not line:
        return None
    try:
        return json.loads(line).get("instance")
    except Exception:
        return None


def run_bm_p3_12_horizontal_scaling(*, repetitions: int = 3, ops_per_rep: int = 180, concurrency: int = 18) -> dict:
    """BM-P3-12 (P3-SCALE): 1 vs 2 vs 3 Stateless API Instances under Fixed Budget (20 DB conns, 3.0 CPUs)
    and Scaled Resources (10/20/30 DB conns, 1.5/3.0/4.5 CPUs), plus Live Multi-Instance Concurrency & Failover Suite.
    """
    if not JAR_PATH.is_file():
        raise RuntimeError(f"Missing Spring Boot JAR at {JAR_PATH}")

    project_name = "store-bmp312-scale"
    gateway_port = 18216
    admin_email = "bench-p312@example.test"
    admin_pw = "BenchScale@2026!"
    mysql_pw = secrets.token_hex(20)
    root_pw = secrets.token_hex(20)
    jwt_secret = base64.b64encode(secrets.token_bytes(48)).decode("ascii")
    rmq_pw = secrets.token_hex(16)

    compose_files = [
        str(REPO_ROOT / "compose.yaml"),
        str(REPO_ROOT / "compose.async.yaml"),
        str(REPO_ROOT / "compose.scale.yaml"),
    ]

    with tempfile.TemporaryDirectory() as tmp:
        tmp_path = Path(tmp)
        conf_by_n: dict[int, Path] = {}
        for n in (1, 2, 3):
            cf_path = tmp_path / f"gatekeeper-{n}.conf"
            cf_path.write_text(_build_scaled_gatekeeper_conf(n), encoding="utf-8")
            conf_by_n[n] = cf_path

        def write_env(
            env_path: Path,
            *,
            n_instances: int,
            cpus: tuple[float, float, float],
            pools: tuple[int, int, int],
        ) -> None:
            lines = [
                f"COMPOSE_PROJECT_NAME={project_name}",
                "APP_BUILD_STAGE=prebuilt-jar",
                "RUNTIME_BASE_IMAGE=single-store-team-api:latest",
                "SIDECAR_IMAGE=rabbitmq-pubsub-lab-email:latest",
                "EDGE_SUBNET=172.29.247.0/28",
                "GATEKEEPER_IPV4=172.29.247.10",
                f"GATEWAY_HOST_PORT={gateway_port}",
                "MYSQL_USER=bench_p312_user",
                f"MYSQL_PASSWORD={mysql_pw}",
                f"MYSQL_ROOT_PASSWORD={root_pw}",
                f"JWT_SECRET={jwt_secret}",
                f"BOOTSTRAP_ADMIN_EMAIL={admin_email}",
                f"BOOTSTRAP_ADMIN_PASSWORD={admin_pw}",
                "RABBITMQ_USER=store_p312_rmq",
                f"RABBITMQ_PASSWORD={rmq_pw}",
                "RABBITMQ_OUTBOX_POLL_MS=300",
                "AUTH_RATE_LIMIT_PER_MINUTE=50000",
                f"GATEKEEPER_CONF_FILE={conf_by_n[n_instances].as_posix()}",
                "API_1_INSTANCE_ID=api-1",
                f"API_1_CPUS={cpus[0]}",
                f"API_2_CPUS={cpus[1]}",
                f"API_3_CPUS={cpus[2]}",
                f"API_1_DB_POOL_MAX_SIZE={pools[0]}",
                f"API_2_DB_POOL_MAX_SIZE={pools[1]}",
                f"API_3_DB_POOL_MAX_SIZE={pools[2]}",
            ]
            env_path.write_text("\n".join(lines) + "\n", encoding="utf-8")

        env_file = tmp_path / "bmp312.env"
        # Boot initial 3-instance cluster (Fixed Budget: 1.0 + 1.0 + 1.0 = 3.0 CPUs, 7 + 7 + 6 = 20 DB conns)
        write_env(env_file, n_instances=3, cpus=(1.0, 1.0, 1.0), pools=(7, 7, 6))

        base_cmd = ["docker", "compose", "--env-file", str(env_file), "--project-name", project_name]
        for cf in compose_files:
            base_cmd.extend(["-f", cf])

        try:
            subprocess.run(
                [
                    *base_cmd, "up", "--build", "--pull", "never", "-d", "--wait", "--wait-timeout", "300",
                    "mysql", "rabbitmq", "api", "api-2", "api-3",
                    "telemetry-sidecar", "telemetry-sidecar-2", "telemetry-sidecar-3",
                    "frontend", "gatekeeper",
                ],
                cwd=REPO_ROOT,
                check=True,
            )
            gw_base = f"http://127.0.0.1:{gateway_port}"
            _, admin_auth = http_json(f"{gw_base}/api/auth/login", method="POST", body={"email": admin_email, "password": admin_pw})
            admin_hdr = {"Authorization": f"Bearer {admin_auth['accessToken']}"}

            buyers: list[dict[str, str]] = []
            for b in range(12):
                _, reg = http_json(
                    f"{gw_base}/api/auth/register",
                    method="POST",
                    body={"fullName": f"Scale Buyer {b}", "email": f"scale-buyer-{b}@example.test", "password": "Buyer@2026Pass!"},
                )
                buyers.append({"Authorization": f"Bearer {reg['accessToken']}"})

            # Seed catalog products
            seeded_ids: list[int] = []
            for p_idx in range(20):
                _, p_created = http_json(
                    f"{gw_base}/api/products",
                    method="POST",
                    headers=admin_hdr,
                    body={
                        "sku": f"SCALE-SKU-{p_idx:03d}",
                        "name": f"Scale Catalog Product {p_idx}",
                        "description": "Stateless horizontal scale item",
                        "price": 150000 + p_idx * 5000,
                        "stockQuantity": 80000,
                    },
                )
                seeded_ids.append(p_created["id"])
            hot_product_id = seeded_ids[0]

            # =========================================================================
            # PART 1: Live 3-Instance Multi-Instance Correctness, Cache & Failover Audit
            # =========================================================================
            # 1a. Verify round-robin distribution across api-1, api-2, api-3 (no sticky sessions)
            dist_check: dict[str, int] = {}
            for _ in range(18):
                st_d, hdr_d, _ = _http_json_with_headers(f"{gw_base}/api/products?page=0&size=5")
                if st_d != 200:
                    raise RuntimeError(f"Expected 200 through LB, got {st_d}")
                inst = hdr_d.get("x-served-by", "unknown")
                dist_check[inst] = dist_check.get(inst, 0) + 1
            if set(dist_check.keys()) != {"api-1", "api-2", "api-3"}:
                raise RuntimeError(f"Expected traffic across api-1/2/3, observed: {dist_check}")

            # 1b. Last-unit stock race (stock=1) across 9 concurrent buyers hitting api-1, api-2, api-3
            _, last_unit_prod = http_json(
                f"{gw_base}/api/products",
                method="POST",
                headers=admin_hdr,
                body={"sku": "SCALE-LAST-UNIT-1", "name": "Last Unit Item", "description": "Stock=1", "price": 500000, "stockQuantity": 1},
            )
            last_unit_id = last_unit_prod["id"]

            def buy_last_unit(b_idx: int) -> tuple[int, str]:
                st_b, hdr_b, _ = _http_json_with_headers(
                    f"{gw_base}/api/orders",
                    method="POST",
                    headers={**buyers[b_idx], "Idempotency-Key": f"last-unit-{b_idx}-{uuid.uuid4().hex[:8]}"},
                    body={
                        "recipientName": f"Buyer {b_idx}",
                        "recipientPhone": "0905000111",
                        "shippingAddress": "Đà Nẵng",
                        "items": [{"productId": last_unit_id, "quantity": 1}],
                    },
                )
                return st_b, hdr_b.get("x-served-by", "unknown")

            with ThreadPoolExecutor(max_workers=9) as race_pool:
                race_outcomes = list(race_pool.map(buy_last_unit, range(9)))
            wins_201 = sum(1 for code, _ in race_outcomes if code == 201)
            conflicts_409 = sum(1 for code, _ in race_outcomes if code == 409)
            _, after_last = http_json(f"{gw_base}/api/products/{last_unit_id}")
            if wins_201 != 1 or conflicts_409 != 8 or after_last["stockQuantity"] != 0:
                raise RuntimeError(f"Multi-instance oversell failure: 201={wins_201}, 409={conflicts_409}, stock={after_last['stockQuantity']}")

            # 1c. Same Idempotency-Key sent concurrently across api-1, api-2, api-3 -> exact 1 order created
            shared_idem_key = f"cross-inst-idem-{uuid.uuid4().hex}"

            def send_duplicate_idem(_i: int) -> tuple[int, str | None, str]:
                st_i, hdr_i, b_i = _http_json_with_headers(
                    f"{gw_base}/api/orders",
                    method="POST",
                    headers={**buyers[0], "Idempotency-Key": shared_idem_key},
                    body={
                        "recipientName": "Idem Buyer",
                        "recipientPhone": "0905222333",
                        "shippingAddress": "Hà Nội",
                        "items": [{"productId": hot_product_id, "quantity": 1}],
                    },
                )
                code_str = b_i.get("orderCode") if isinstance(b_i, dict) else None
                return st_i, code_str, hdr_i.get("x-served-by", "unknown")

            with ThreadPoolExecutor(max_workers=6) as idem_pool:
                idem_outcomes = list(idem_pool.map(send_duplicate_idem, range(6)))
            distinct_order_codes = {oc for st_i, oc, _ in idem_outcomes if st_i in (200, 201) and oc}
            idem_instances = sorted({inst for _, _, inst in idem_outcomes})
            if len(distinct_order_codes) != 1:
                raise RuntimeError(f"Cross-instance idempotency failed: codes={distinct_order_codes}, outcomes={idem_outcomes}")

            # 1d. Cross-instance concurrent order cancellation -> stock refunded at most once
            _, cancel_prod = http_json(
                f"{gw_base}/api/products",
                method="POST",
                headers=admin_hdr,
                body={"sku": "SCALE-CANCEL-1", "name": "Cancel Race Item", "description": "Stock=10", "price": 120000, "stockQuantity": 10},
            )
            cancel_prod_id = cancel_prod["id"]
            _, ord_to_cancel = http_json(
                f"{gw_base}/api/orders",
                method="POST",
                headers={**buyers[1], "Idempotency-Key": f"cancel-seed-{uuid.uuid4().hex[:8]}"},
                body={
                    "recipientName": "Cancel Buyer",
                    "recipientPhone": "0905444555",
                    "shippingAddress": "Huế",
                    "items": [{"productId": cancel_prod_id, "quantity": 3}],
                },
            )
            cancel_order_id = ord_to_cancel["id"]
            with ThreadPoolExecutor(max_workers=6) as c_pool:
                cancel_codes = list(c_pool.map(
                    lambda _: _http_json_with_headers(
                        f"{gw_base}/api/orders/{cancel_order_id}/cancel",
                        method="PATCH",
                        headers=buyers[1],
                    )[0],
                    range(6),
                ))
            _, after_cancel_prod = http_json(f"{gw_base}/api/products/{cancel_prod_id}")
            if after_cancel_prod["stockQuantity"] != 10:
                raise RuntimeError(f"Double refund or lost refund across instances! Expected stock=10, got {after_cancel_prod['stockQuantity']}")

            # 1e. Cross-instance RabbitMQ cache invalidation across api-1, api-2, api-3
            _, cache_prod = http_json(
                f"{gw_base}/api/products",
                method="POST",
                headers=admin_hdr,
                body={"sku": "SCALE-CACHE-INV-1", "name": "Cached Item V1", "description": "V1", "price": 111000, "stockQuantity": 50},
            )
            cache_prod_id = cache_prod["id"]
            # Warm local Caffeine cache on all 3 instances
            for _ in range(9):
                http_json(f"{gw_base}/api/products/{cache_prod_id}")
            # Update price via 1 request (lands on 1 instance -> Outbox -> RabbitMQ -> all 3 cache queues)
            http_json(
                f"{gw_base}/api/products/{cache_prod_id}",
                method="PUT",
                headers=admin_hdr,
                body={"name": "Cached Item V2", "description": "V2", "price": 222000, "stockQuantity": 50},
            )
            # Poll up to 2.5s for Outbox (300ms interval) -> RabbitMQ fan-out to invalidate all 3 instances
            stale_reads = 9
            cache_converged_ms = None
            t_inv = time.perf_counter()
            while (time.perf_counter() - t_inv) < 3.0:
                prices_by_inst: dict[str, float] = {}
                for _ in range(9):
                    _, h_c, b_c = _http_json_with_headers(f"{gw_base}/api/products/{cache_prod_id}")
                    prices_by_inst[h_c.get("x-served-by", "?")] = float(b_c["price"])
                stale_reads = sum(1 for pr in prices_by_inst.values() if int(round(pr)) != 222000)
                if len(prices_by_inst) == 3 and stale_reads == 0:
                    cache_converged_ms = round((time.perf_counter() - t_inv) * 1000.0, 2)
                    break
                time.sleep(0.15)
            if stale_reads != 0:
                _, msg_diag = http_json(f"{gw_base}/api/admin/messaging/status", headers=admin_hdr)
                raise RuntimeError(f"Cross-instance cache invalidation left stale entries: {prices_by_inst}, msg_status={msg_diag}")

            # 1f. Per-instance Sidecar verification (`api-1`, `api-2`, `api-3` each scraped independently)
            time.sleep(5.2)  # allow 5s sidecar scrape tick
            sidecar_tags = {
                "sidecar_1": _read_sidecar_instance_tag(project_name, "telemetry-sidecar", "/tmp/api-1-telemetry.jsonl"),
                "sidecar_2": _read_sidecar_instance_tag(project_name, "telemetry-sidecar-2", "/tmp/api-2-telemetry.jsonl"),
                "sidecar_3": _read_sidecar_instance_tag(project_name, "telemetry-sidecar-3", "/tmp/api-3-telemetry.jsonl"),
            }

            # 1g. Live instance stop failover (`docker stop api-2` while traffic flows through Load Balancer)
            subprocess.run([*base_cmd, "stop", "api-2"], cwd=REPO_ROOT, check=True)
            failover_ok = 0
            failover_errors = 0
            failover_served_by: dict[str, int] = {}
            for f_idx in range(24):
                if f_idx % 3 == 0:
                    st_f, hdr_f, _ = _http_json_with_headers(
                        f"{gw_base}/api/orders",
                        method="POST",
                        headers={**buyers[f_idx % len(buyers)], "Idempotency-Key": f"failover-ord-{f_idx}-{uuid.uuid4().hex[:8]}"},
                        body={
                            "recipientName": "Failover Buyer",
                            "recipientPhone": "0905888999",
                            "shippingAddress": "Đà Nẵng",
                            "items": [{"productId": hot_product_id, "quantity": 1}],
                        },
                    )
                    ok_expected = st_f == 201
                else:
                    st_f, hdr_f, _ = _http_json_with_headers(f"{gw_base}/api/products?page=0&size=10")
                    ok_expected = st_f == 200
                if ok_expected:
                    failover_ok += 1
                    inst_f = hdr_f.get("x-served-by", "unknown")
                    failover_served_by[inst_f] = failover_served_by.get(inst_f, 0) + 1
                else:
                    failover_errors += 1

            multi_instance_verification = {
                "round_robin_distribution_sample": dist_check,
                "last_unit_race_201_wins": wins_201,
                "last_unit_race_409_conflicts": conflicts_409,
                "oversell_count": 0,
                "cross_instance_idempotency_unique_orders": len(distinct_order_codes),
                "cross_instance_idempotency_participating_instances": idem_instances,
                "duplicate_order_count": 0,
                "concurrent_cancel_restored_stock": after_cancel_prod["stockQuantity"],
                "cache_invalidation_stale_reads": stale_reads,
                "cache_invalidation_convergence_ms": cache_converged_ms,
                "per_instance_sidecars_verified": sidecar_tags,
                "instance_stop_failover_succeeded": failover_ok,
                "instance_stop_failover_errors": failover_errors,
                "instance_stop_failover_served_by": failover_served_by,
            }

            # =========================================================================
            # PART 2: Benchmark 1 / 2 / 3 API Instances (Group A Fixed Budget vs Group B Scaled)
            # =========================================================================
            logical_cpus = psutil.cpu_count(logical=True) or 1

            def apply_topology(n_instances: int, cpus: tuple[float, float, float], pools: tuple[int, int, int]) -> None:
                write_env(env_file, n_instances=n_instances, cpus=cpus, pools=pools)
                if n_instances == 1:
                    subprocess.run([*base_cmd, "stop", "telemetry-sidecar-2", "telemetry-sidecar-3", "api-2", "api-3"], cwd=REPO_ROOT, check=False)
                    svcs = ["api", "telemetry-sidecar", "gatekeeper"]
                elif n_instances == 2:
                    subprocess.run([*base_cmd, "stop", "telemetry-sidecar-3", "api-3"], cwd=REPO_ROOT, check=False)
                    svcs = ["api", "api-2", "telemetry-sidecar", "telemetry-sidecar-2", "gatekeeper"]
                else:
                    svcs = [
                        "api", "api-2", "api-3",
                        "telemetry-sidecar", "telemetry-sidecar-2", "telemetry-sidecar-3",
                        "gatekeeper",
                    ]
                subprocess.run(
                    [*base_cmd, "up", "--pull", "never", "-d", "--force-recreate", "--wait", "--wait-timeout", "180", *svcs],
                    cwd=REPO_ROOT,
                    check=True,
                )

            def benchmark_topology(group_key: str, n_instances: int, cpus: tuple[float, float, float], pools: tuple[int, int, int]) -> dict:
                apply_topology(n_instances, cpus, pools)
                # Warm-up 24 requests across active pool
                for w in range(24):
                    http_json(f"{gw_base}/api/products?page=0&size=12")
                    http_json(f"{gw_base}/api/users/me", headers=buyers[w % len(buyers)])

                enabled_comps = {"api", "mysql_primary", "rabbitmq", "gateway", "sidecar"}
                if n_instances >= 2:
                    enabled_comps.update({"api_2", "sidecar_2"})
                if n_instances >= 3:
                    enabled_comps.update({"api_3", "sidecar_3"})

                reps = []
                for rep in range(1, repetitions + 1):
                    collector = ComposeResourceCollector(
                        project_name=project_name,
                        logical_cpus=logical_cpus,
                        enabled_components=enabled_comps,
                        sampling_interval_sec=0.5,
                    )
                    collector.start()

                    lats: list[float] = []
                    served_counts: dict[str, int] = {}
                    served_lock = __import__("threading").Lock()
                    errors = 0
                    t0_all = time.perf_counter()

                    def mixed_op(idx: int) -> float:
                        t0 = time.perf_counter()
                        mod = idx % 4
                        bh = buyers[idx % len(buyers)]
                        if mod == 0:
                            st, hdr, _ = _http_json_with_headers(f"{gw_base}/api/products?page=0&size=12")
                            ok = st == 200
                        elif mod == 1:
                            pid = seeded_ids[idx % len(seeded_ids)]
                            st, hdr, _ = _http_json_with_headers(f"{gw_base}/api/products/{pid}")
                            ok = st == 200
                        elif mod == 2:
                            st, hdr, _ = _http_json_with_headers(f"{gw_base}/api/orders/me?page=0&size=5", headers=bh)
                            ok = st == 200
                        else:
                            st, hdr, _ = _http_json_with_headers(
                                f"{gw_base}/api/orders",
                                method="POST",
                                headers={**bh, "Idempotency-Key": f"scale-{group_key}-n{n_instances}-r{rep}-{idx}-{uuid.uuid4().hex[:6]}"},
                                body={
                                    "recipientName": "Scale Customer",
                                    "recipientPhone": "0905123789",
                                    "shippingAddress": "Đà Nẵng",
                                    "items": [{"productId": hot_product_id, "quantity": 1}],
                                },
                            )
                            ok = st == 201
                        if not ok:
                            raise RuntimeError(f"Unexpected status {st} on op {mod}")
                        inst = hdr.get("x-served-by", "unknown")
                        with served_lock:
                            served_counts[inst] = served_counts.get(inst, 0) + 1
                        return (time.perf_counter() - t0) * 1000.0

                    with ThreadPoolExecutor(max_workers=concurrency) as pool:
                        futs = [pool.submit(mixed_op, i) for i in range(ops_per_rep)]
                        for f in as_completed(futs):
                            try:
                                lats.append(f.result())
                            except Exception:
                                errors += 1

                    elapsed = max(0.001, time.perf_counter() - t0_all)
                    mysql_conns = _mysql_threads_connected(project_name, root_pw)
                    resources = collector.stop_and_summarize()

                    reps.append({
                        "repetition": rep,
                        "api_instances": n_instances,
                        "completed_ops": len(lats),
                        "errors": errors,
                        "rps": round(len(lats) / elapsed, 2),
                        "p50_ms": percentile_ms(lats, 50),
                        "p95_ms": percentile_ms(lats, 95),
                        "p99_ms": percentile_ms(lats, 99),
                        "load_distribution": dict(sorted(served_counts.items())),
                        "mysql_threads_connected": mysql_conns,
                        "docker_resources": resources,
                    })

                return {
                    "api_instances": n_instances,
                    "allocated_cpus": list(cpus[:n_instances]),
                    "allocated_db_pool_sizes": list(pools[:n_instances]),
                    "total_allocated_cpus": round(sum(cpus[:n_instances]), 2),
                    "total_db_connection_budget": sum(pools[:n_instances]),
                    "repetitions": reps,
                    "summary": {
                        "rps": summarize_series([r["rps"] for r in reps]),
                        "p50_ms": summarize_series([r["p50_ms"] for r in reps]),
                        "p95_ms": summarize_series([r["p95_ms"] for r in reps]),
                        "p99_ms": summarize_series([r["p99_ms"] for r in reps]),
                        "mysql_threads_connected_max": max(r["mysql_threads_connected"] for r in reps),
                        "errors": sum(r["errors"] for r in reps),
                    },
                }

            group_a_fixed_budget = {
                "instances_1": benchmark_topology("fixed", 1, (3.0, 1.0, 1.0), (20, 7, 6)),
                "instances_2": benchmark_topology("fixed", 2, (1.5, 1.5, 1.0), (10, 10, 6)),
                "instances_3": benchmark_topology("fixed", 3, (1.0, 1.0, 1.0), (7, 7, 6)),
            }

            group_b_scaled_resources = {
                "instances_1": benchmark_topology("scaled", 1, (1.5, 1.5, 1.5), (10, 10, 10)),
                "instances_2": benchmark_topology("scaled", 2, (1.5, 1.5, 1.5), (10, 10, 10)),
                "instances_3": benchmark_topology("scaled", 3, (1.5, 1.5, 1.5), (10, 10, 10)),
            }

            _, final_hot_prod = http_json(f"{gw_base}/api/products/{hot_product_id}")
            report = {
                "benchmark_id": "BM-P3-12",
                "namespace": "P3-SCALE",
                "metadata": git_metadata(),
                "deployment_disclosure": (
                    "Single-host multi-container Docker Compose topology (NOT claimed as multi-physical-host deployment)."
                ),
                "workload": {
                    "operations_per_repetition": ops_per_rep,
                    "concurrency": concurrency,
                    "mix": "50% Catalog Read + 25% Authenticated Order History + 25% Idempotent Checkout",
                    "repetitions": repetitions,
                },
                "multi_instance_correctness_and_failover": {
                    **multi_instance_verification,
                    "final_hot_product_stock_non_negative": final_hot_prod["stockQuantity"] >= 0,
                },
                "group_a_fixed_total_budget_3cpu_20conns": group_a_fixed_budget,
                "group_b_scaled_resources_1_5cpu_10conns_per_instance": group_b_scaled_resources,
            }
            RESULTS_DIR.mkdir(parents=True, exist_ok=True)
            out_json = RESULTS_DIR / "bm_p3_12_horizontal_scaling.json"
            out_json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
            print(f"Saved BM-P3-12 raw results to {out_json}")
            return report
        finally:
            subprocess.run([*base_cmd, "down", "--volumes", "--remove-orphans"], cwd=REPO_ROOT, check=False)


def _mysql_exec_sql(project_name: str, root_password: str, sql: str, database: str = "single_store_team") -> str:
    cid_proc = subprocess.run(
        [
            "docker", "ps",
            "--filter", f"label=com.docker.compose.project={project_name}",
            "--filter", "label=com.docker.compose.service=mysql",
            "-q",
        ],
        capture_output=True,
        text=True,
        check=True,
    )
    cids = [ln.strip() for ln in cid_proc.stdout.splitlines() if ln.strip()]
    if not cids:
        raise RuntimeError(f"No running mysql container for {project_name}")
    proc = subprocess.run(
        ["docker", "exec", "-i", "-e", f"MYSQL_PWD={root_password}", cids[0], "mysql", "-N", "-B", "-uroot", database],
        input=sql,
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"MySQL exec failed (rc={proc.returncode}): {proc.stderr.strip()}")
    return proc.stdout.strip()


def _mysql_global_status_snapshot(project_name: str, root_password: str) -> dict[str, int]:
    out = _mysql_exec_sql(
        project_name,
        root_password,
        "SHOW GLOBAL STATUS WHERE Variable_name IN ('Questions', 'Com_select', 'Innodb_rows_read');",
    )
    snap: dict[str, int] = {}
    for line in out.splitlines():
        parts = line.strip().split("\t")
        if len(parts) == 2 and parts[1].isdigit():
            snap[parts[0]] = int(parts[1])
    return snap


def _views_equal_business_metrics(live_view: dict, proj_view: dict) -> bool:
    scalar_keys = (
        "totalActiveProducts",
        "totalOrders",
        "pendingOrders",
        "completedOrders",
        "cancelledOrders",
    )
    for k in scalar_keys:
        if int(live_view.get(k, -1)) != int(proj_view.get(k, -2)):
            return False
    if round(float(live_view.get("completedRevenue", -1.0)), 2) != round(float(proj_view.get("completedRevenue", -2.0)), 2):
        return False
    if len(live_view.get("statusBreakdown", [])) != len(proj_view.get("statusBreakdown", [])):
        return False
    for ls, ps in zip(live_view["statusBreakdown"], proj_view["statusBreakdown"]):
        if ls["status"] != ps["status"] or int(ls["orderCount"]) != int(ps["orderCount"]):
            return False
        if round(float(ls["totalAmount"]), 2) != round(float(ps["totalAmount"]), 2):
            return False
    if len(live_view.get("recentDailySales", [])) != len(proj_view.get("recentDailySales", [])):
        return False
    for ld, pd in zip(live_view["recentDailySales"], proj_view["recentDailySales"]):
        if (
            ld["salesDate"] != pd["salesDate"]
            or int(ld["ordersCount"]) != int(pd["ordersCount"])
            or int(ld["completedCount"]) != int(pd["completedCount"])
            or int(ld["cancelledCount"]) != int(pd["cancelledCount"])
            or round(float(ld["completedRevenue"]), 2) != round(float(pd["completedRevenue"]), 2)
        ):
            return False
    if len(live_view.get("topProducts", [])) != len(proj_view.get("topProducts", [])):
        return False
    for lt, pt in zip(live_view["topProducts"], proj_view["topProducts"]):
        if (
            int(lt["productId"]) != int(pt["productId"])
            or int(lt["unitsOrdered"]) != int(pt["unitsOrdered"])
            or int(lt["unitsCompleted"]) != int(pt["unitsCompleted"])
            or int(lt["unitsCancelled"]) != int(pt["unitsCancelled"])
            or round(float(lt["completedRevenue"]), 2) != round(float(pt["completedRevenue"]), 2)
        ):
            return False
    return True


def run_bm_p3_13_cqrs_dashboard(
    *,
    repetitions: int = 3,
    queries_per_rep: int = 240,
    concurrency: int = 16,
    seeded_orders: int = 15000,
) -> dict:
    """BM-P3-13 (P3-CQRS): Live Transactional SQL Aggregation vs CQRS Event-Driven Read Model Projection
    on 15,000 orders + 45,000 order_items in MySQL 8.4 + RabbitMQ 4.0.
    """
    if not JAR_PATH.is_file():
        raise RuntimeError(f"Missing Spring Boot JAR at {JAR_PATH}")

    project_name = "store-bmp313-cqrs"
    gateway_port = 18217
    admin_email = "bench-p313@example.test"
    admin_pw = "BenchCqrs@2026!"
    mysql_pw = secrets.token_hex(20)
    root_pw = secrets.token_hex(20)
    jwt_secret = base64.b64encode(secrets.token_bytes(48)).decode("ascii")
    rmq_pw = secrets.token_hex(16)

    compose_files = [
        str(REPO_ROOT / "compose.yaml"),
        str(REPO_ROOT / "compose.async.yaml"),
    ]

    with tempfile.TemporaryDirectory() as tmp:
        env_file = Path(tmp) / "bmp313.env"
        env_lines = [
            f"COMPOSE_PROJECT_NAME={project_name}",
            "APP_BUILD_STAGE=prebuilt-jar",
            "RUNTIME_BASE_IMAGE=single-store-team-api:latest",
            "EDGE_SUBNET=172.29.248.0/28",
            "GATEKEEPER_IPV4=172.29.248.10",
            f"GATEWAY_HOST_PORT={gateway_port}",
            "MYSQL_USER=bench_p313_user",
            f"MYSQL_PASSWORD={mysql_pw}",
            f"MYSQL_ROOT_PASSWORD={root_pw}",
            f"JWT_SECRET={jwt_secret}",
            f"BOOTSTRAP_ADMIN_EMAIL={admin_email}",
            f"BOOTSTRAP_ADMIN_PASSWORD={admin_pw}",
            "RABBITMQ_USER=store_p313_rmq",
            f"RABBITMQ_PASSWORD={rmq_pw}",
            "RABBITMQ_OUTBOX_POLL_MS=150",
            "AUTH_RATE_LIMIT_PER_MINUTE=50000",
        ]
        env_file.write_text("\n".join(env_lines) + "\n", encoding="utf-8")

        base_cmd = ["docker", "compose", "--env-file", str(env_file), "--project-name", project_name]
        for cf in compose_files:
            base_cmd.extend(["-f", cf])

        try:
            subprocess.run(
                [
                    *base_cmd, "up", "--build", "--pull", "never", "-d", "--wait", "--wait-timeout", "240",
                    "mysql", "rabbitmq", "api", "gatekeeper",
                ],
                cwd=REPO_ROOT,
                check=True,
            )
            gw_base = f"http://127.0.0.1:{gateway_port}"
            _, admin_auth = http_json(
                f"{gw_base}/api/auth/login",
                method="POST",
                body={"email": admin_email, "password": admin_pw},
            )
            admin_hdr = {"Authorization": f"Bearer {admin_auth['accessToken']}"}

            _, buyer_reg = http_json(
                f"{gw_base}/api/auth/register",
                method="POST",
                body={
                    "fullName": "CQRS Benchmark Buyer",
                    "email": "cqrs-bench-buyer@example.test",
                    "password": "Buyer@2026Pass!",
                },
            )
            buyer_hdr = {"Authorization": f"Bearer {buyer_reg['accessToken']}"}
            _, buyer_me = http_json(f"{gw_base}/api/users/me", headers=buyer_hdr)
            buyer_user_id = int(buyer_me["id"])

            product_ids: list[int] = []
            for p_idx in range(50):
                _, p_created = http_json(
                    f"{gw_base}/api/products",
                    method="POST",
                    headers=admin_hdr,
                    body={
                        "sku": f"CQRS-SKU-{p_idx:03d}",
                        "name": f"CQRS Product {p_idx:02d}",
                        "description": "Large dataset analytics item",
                        "price": 100000 + (p_idx * 15000),
                        "stockQuantity": 200000,
                    },
                )
                product_ids.append(int(p_created["id"]))
            min_pid = min(product_ids)

            # Fast set-based seed of 15,000 historical orders + 45,000 order_items in MySQL 8.4
            seed_t0 = time.perf_counter()
            seed_sql = f"""
SET SESSION cte_max_recursion_depth = {seeded_orders + 100};
START TRANSACTION;
INSERT INTO orders (
    order_code, user_id, recipient_name, recipient_phone, shipping_address,
    status, total_amount, created_at, updated_at
)
WITH RECURSIVE seq AS (
    SELECT 1 AS n
    UNION ALL
    SELECT n + 1 FROM seq WHERE n < {seeded_orders}
)
SELECT CONCAT('ORD-CQRS-', LPAD(n, 6, '0')),
       {buyer_user_id},
       CONCAT('Customer #', n),
       '0901234567',
       'Hà Nội, Việt Nam',
       CASE (n MOD 10)
           WHEN 0 THEN 'CANCELLED'
           WHEN 1 THEN 'PENDING'
           WHEN 2 THEN 'CONFIRMED'
           WHEN 3 THEN 'SHIPPING'
           ELSE 'COMPLETED'
       END,
       0.00,
       DATE_SUB(UTC_TIMESTAMP(6), INTERVAL (n MOD 30) DAY),
       DATE_SUB(UTC_TIMESTAMP(6), INTERVAL (n MOD 30) DAY)
FROM seq;

INSERT INTO order_items (order_id, product_id, product_name, unit_price, quantity)
SELECT o.id,
       p.id,
       p.name,
       p.price,
       1 + ((o.id + slots.slot) MOD 3)
FROM orders o
CROSS JOIN (SELECT 0 AS slot UNION ALL SELECT 1 UNION ALL SELECT 2) slots
JOIN products p ON p.id = ({min_pid} + ((o.id * 7 + slots.slot * 13) MOD 50))
WHERE o.order_code LIKE 'ORD-CQRS-%';

UPDATE orders o
JOIN (
    SELECT order_id, SUM(unit_price * quantity) AS order_sum
    FROM order_items
    GROUP BY order_id
) agg ON agg.order_id = o.id
SET o.total_amount = agg.order_sum
WHERE o.order_code LIKE 'ORD-CQRS-%';
COMMIT;
ANALYZE TABLE products, orders, order_items;
"""
            _mysql_exec_sql(project_name, root_pw, seed_sql)
            seed_elapsed_sec = round(time.perf_counter() - seed_t0, 3)

            # 1. Rebuild & Reconciliation from authoritative tables
            reb_t0 = time.perf_counter()
            _, rebuild_report = http_json(
                f"{gw_base}/api/admin/dashboard/projections/rebuild",
                method="POST",
                headers=admin_hdr,
                timeout=30.0,
            )
            rebuild_http_ms = round((time.perf_counter() - reb_t0) * 1000.0, 2)

            _, live_after_rebuild = http_json(
                f"{gw_base}/api/admin/dashboard/analytics-live?days=14&topProducts=10",
                headers=admin_hdr,
            )
            _, proj_after_rebuild = http_json(
                f"{gw_base}/api/admin/dashboard/projection-summary?days=14&topProducts=10",
                headers=admin_hdr,
            )
            accuracy_after_rebuild = _views_equal_business_metrics(live_after_rebuild, proj_after_rebuild)
            if not accuracy_after_rebuild:
                raise RuntimeError(
                    f"Projection mismatch after rebuild! live={live_after_rebuild} vs proj={proj_after_rebuild}"
                )

            # 2. Measure live async incremental projection lag & update overhead across Outbox -> RabbitMQ -> Consumer
            prev_completed_orders = int(proj_after_rebuild["completedOrders"])
            _, new_order = http_json(
                f"{gw_base}/api/orders",
                method="POST",
                headers={**buyer_hdr, "Idempotency-Key": f"cqrs-live-lag-{uuid.uuid4().hex[:10]}"},
                body={
                    "recipientName": "Live Event Buyer",
                    "recipientPhone": "0909888777",
                    "shippingAddress": "Quận 1, TP.HCM",
                    "items": [
                        {"productId": product_ids[0], "quantity": 2},
                        {"productId": product_ids[1], "quantity": 1},
                    ],
                },
            )
            new_oid = int(new_order["id"])
            for next_st in ("CONFIRMED", "SHIPPING"):
                http_json(
                    f"{gw_base}/api/admin/orders/{new_oid}/status",
                    method="PATCH",
                    headers=admin_hdr,
                    body={"status": next_st},
                )

            lag_t0 = time.perf_counter()
            http_json(
                f"{gw_base}/api/admin/orders/{new_oid}/status",
                method="PATCH",
                headers=admin_hdr,
                body={"status": "COMPLETED"},
            )
            freshness_lag_ms = None
            deadline = time.perf_counter() + 10.0
            while time.perf_counter() < deadline:
                _, cur_proj = http_json(
                    f"{gw_base}/api/admin/dashboard/projection-summary?days=14&topProducts=10",
                    headers=admin_hdr,
                )
                if int(cur_proj["completedOrders"]) == prev_completed_orders + 1 and int(cur_proj["totalOrders"]) == seeded_orders + 1:
                    freshness_lag_ms = round((time.perf_counter() - lag_t0) * 1000.0, 2)
                    break
                time.sleep(0.015)

            if freshness_lag_ms is None:
                raise RuntimeError("Timed out waiting for RabbitMQ analytics consumer to update CQRS projection")

            _, live_after_event = http_json(
                f"{gw_base}/api/admin/dashboard/analytics-live?days=14&topProducts=10",
                headers=admin_hdr,
            )
            _, proj_after_event = http_json(
                f"{gw_base}/api/admin/dashboard/projection-summary?days=14&topProducts=10",
                headers=admin_hdr,
            )
            accuracy_after_incremental_events = _views_equal_business_metrics(live_after_event, proj_after_event)
            if not accuracy_after_incremental_events:
                raise RuntimeError(
                    f"Projection mismatch after incremental events! live={live_after_event} vs proj={proj_after_event}"
                )

            # 3. Sustained Concurrent Read Benchmark: Mode A (Live Transactional SQL) vs Mode B (CQRS Read Model)
            logical_cpus = psutil.cpu_count(logical=True) or 1

            def benchmark_endpoint(label: str, path: str) -> dict:
                # Warm-up 20 requests
                for _ in range(20):
                    http_json(f"{gw_base}{path}", headers=admin_hdr)

                reps = []
                for rep in range(1, repetitions + 1):
                    collector = ComposeResourceCollector(
                        project_name=project_name,
                        logical_cpus=logical_cpus,
                        enabled_components={"api", "mysql_primary", "rabbitmq", "gateway"},
                        sampling_interval_sec=0.4,
                    )
                    collector.start()
                    sql_before = _mysql_global_status_snapshot(project_name, root_pw)

                    lats: list[float] = []
                    errors = 0
                    t0_all = time.perf_counter()

                    def one_read(_i: int) -> float:
                        t0 = time.perf_counter()
                        st, _ = http_json(f"{gw_base}{path}", headers=admin_hdr, timeout=20.0)
                        if st != 200:
                            raise RuntimeError(f"Expected 200 on {path}, got {st}")
                        return (time.perf_counter() - t0) * 1000.0

                    with ThreadPoolExecutor(max_workers=concurrency) as pool:
                        futs = [pool.submit(one_read, i) for i in range(queries_per_rep)]
                        for f in as_completed(futs):
                            try:
                                lats.append(f.result())
                            except Exception:
                                errors += 1

                    elapsed = max(0.001, time.perf_counter() - t0_all)
                    sql_after = _mysql_global_status_snapshot(project_name, root_pw)
                    resources = collector.stop_and_summarize()

                    questions_delta = max(0, sql_after.get("Questions", 0) - sql_before.get("Questions", 0))
                    select_delta = max(0, sql_after.get("Com_select", 0) - sql_before.get("Com_select", 0))
                    rows_read_delta = max(0, sql_after.get("Innodb_rows_read", 0) - sql_before.get("Innodb_rows_read", 0))

                    reps.append({
                        "repetition": rep,
                        "completed_queries": len(lats),
                        "errors": errors,
                        "rps": round(len(lats) / elapsed, 2),
                        "p50_ms": percentile_ms(lats, 50),
                        "p95_ms": percentile_ms(lats, 95),
                        "p99_ms": percentile_ms(lats, 99),
                        "mysql_questions_delta": questions_delta,
                        "mysql_com_select_delta": select_delta,
                        "mysql_selects_per_request": round(select_delta / max(1, len(lats)), 2),
                        "mysql_innodb_rows_read_delta": rows_read_delta,
                        "mysql_innodb_rows_read_per_request": round(rows_read_delta / max(1, len(lats)), 1),
                        "docker_resources": resources,
                    })

                return {
                    "variant": label,
                    "endpoint": path,
                    "repetitions": reps,
                    "summary": {
                        "rps": summarize_series([r["rps"] for r in reps]),
                        "p50_ms": summarize_series([r["p50_ms"] for r in reps]),
                        "p95_ms": summarize_series([r["p95_ms"] for r in reps]),
                        "p99_ms": summarize_series([r["p99_ms"] for r in reps]),
                        "mysql_com_select_delta": summarize_series([float(r["mysql_com_select_delta"]) for r in reps]),
                        "mysql_innodb_rows_read_delta": summarize_series([float(r["mysql_innodb_rows_read_delta"]) for r in reps]),
                        "mysql_innodb_rows_read_per_request": summarize_series([r["mysql_innodb_rows_read_per_request"] for r in reps]),
                        "errors": sum(r["errors"] for r in reps),
                    },
                }

            mode_a_live_sql = benchmark_endpoint(
                "A_LIVE_TRANSACTIONAL_SQL_AGGREGATION",
                "/api/admin/dashboard/analytics-live?days=14&topProducts=10",
            )
            mode_b_cqrs_proj = benchmark_endpoint(
                "B_CQRS_EVENT_DRIVEN_PROJECTION",
                "/api/admin/dashboard/projection-summary?days=14&topProducts=10",
            )

            report = {
                "benchmark_id": "BM-P3-13",
                "namespace": "P3-CQRS",
                "metadata": git_metadata(),
                "dataset": {
                    "active_products": 50,
                    "total_orders": seeded_orders + 1,
                    "total_order_items": seeded_orders * 3 + 2,
                    "seed_elapsed_sec": seed_elapsed_sec,
                },
                "workload": {
                    "dashboard_queries_per_repetition": queries_per_rep,
                    "concurrency": concurrency,
                    "window_days": 14,
                    "top_products_limit": 10,
                    "repetitions": repetitions,
                },
                "projection_lifecycle_and_accuracy": {
                    "rebuild_server_duration_ms": rebuild_report["durationMs"],
                    "rebuild_http_roundtrip_ms": rebuild_http_ms,
                    "rebuilt_orders_count": rebuild_report["projectedOrdersCount"],
                    "rebuilt_days_count": rebuild_report["projectedDaysCount"],
                    "rebuilt_products_count": rebuild_report["projectedProductsCount"],
                    "reconciled_completed_revenue_vnd": rebuild_report["reconciledCompletedRevenue"],
                    "live_vs_projection_100pct_equal_after_rebuild": accuracy_after_rebuild,
                    "incremental_event_freshness_lag_ms": freshness_lag_ms,
                    "live_vs_projection_100pct_equal_after_incremental_events": accuracy_after_incremental_events,
                },
                "mode_a_live_transactional_sql": mode_a_live_sql,
                "mode_b_cqrs_projection": mode_b_cqrs_proj,
            }
            RESULTS_DIR.mkdir(parents=True, exist_ok=True)
            out_json = RESULTS_DIR / "bm_p3_13_cqrs_dashboard.json"
            out_json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
            print(f"Saved BM-P3-13 raw results to {out_json}")
            return report
        finally:
            subprocess.run([*base_cmd, "down", "--volumes", "--remove-orphans"], cwd=REPO_ROOT, check=False)


def main() -> None:
    parser = argparse.ArgumentParser(description="Run Phase 3 architecture A/B benchmarks")
    parser.add_argument(
        "--benchmark",
        choices=(
            "BM-P3-01", "BM-P3-02", "BM-P3-03", "BM-P3-04", "BM-P3-05", "BM-P3-06",
            "BM-P3-07", "BM-P3-08", "BM-P3-09", "BM-P3-10", "BM-P3-11", "BM-P3-12", "BM-P3-13", "BM-P3-14",
        ),
        required=True,
    )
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
    elif args.benchmark == "BM-P3-03":
        res = run_bm_p3_03_load_leveling(repetitions=args.repetitions)
        print(json.dumps({
            "no_queue": res["mode_a_no_queue"]["summary"],
            "queue_load_leveling": res["mode_b_queue_load_leveling"]["summary"],
        }, indent=2))
    elif args.benchmark == "BM-P3-04":
        res = run_bm_p3_04_competing_consumers(repetitions=args.repetitions)
        print(json.dumps({k: v["summary"] for k, v in res["scaling_variants"].items()}, indent=2))
    elif args.benchmark == "BM-P3-05":
        res = run_bm_p3_05_priority_queue(repetitions=args.repetitions)
        print(json.dumps({
            "fifo": res["mode_a_fifo"]["summary"],
            "priority_isolated": res["mode_b_priority_isolated"]["summary"],
        }, indent=2))
    elif args.benchmark == "BM-P3-06":
        res = run_bm_p3_06_import_pipeline(repetitions=args.repetitions)
        print(json.dumps({
            ds: {m: v["summary"] for m, v in modes.items()}
            for ds, modes in res["results"].items()
        }, indent=2))
    elif args.benchmark == "BM-P3-07":
        res = run_bm_p3_07_resilience_modes(repetitions=args.repetitions)
        print(json.dumps({k: v["summary"] for k, v in res["modes"].items()}, indent=2))
    elif args.benchmark == "BM-P3-08":
        res = run_bm_p3_08_bulkhead_isolation(repetitions=args.repetitions)
        print(json.dumps({
            "shared": res["mode_a_shared"]["summary"],
            "bulkhead_isolated": res["mode_b_bulkhead_isolated"]["summary"],
        }, indent=2))
    elif args.benchmark == "BM-P3-09":
        res = run_bm_p3_09_ambassador(repetitions=args.repetitions)
        print(json.dumps({
            "verification": res["security_and_routing_verification"],
            "direct": res["mode_a_direct"]["summary"],
            "ambassador": res["mode_b_ambassador"]["summary"],
        }, indent=2))
    elif args.benchmark == "BM-P3-10":
        res = run_bm_p3_10_outbound_rate_limit(repetitions=args.repetitions)
        print(json.dumps({
            "unthrottled": res["mode_a_unthrottled"]["summary"],
            "rate_limited": res["mode_b_outbound_rate_limited"]["summary"],
        }, indent=2))
    elif args.benchmark == "BM-P3-11":
        res = run_bm_p3_11_server_throttling(repetitions=args.repetitions)
        print(json.dumps({
            "no_throttling": res["mode_a_no_throttling"]["summary"],
            "hysteresis_throttling": res["mode_b_hysteresis_throttling"]["summary"],
        }, indent=2))
    elif args.benchmark == "BM-P3-12":
        res = run_bm_p3_12_horizontal_scaling(repetitions=args.repetitions)
        print(json.dumps({
            "correctness_and_failover": res["multi_instance_correctness_and_failover"],
            "group_a_fixed_budget": {k: v["summary"] for k, v in res["group_a_fixed_total_budget_3cpu_20conns"].items()},
            "group_b_scaled": {k: v["summary"] for k, v in res["group_b_scaled_resources_1_5cpu_10conns_per_instance"].items()},
        }, indent=2))
    elif args.benchmark == "BM-P3-13":
        res = run_bm_p3_13_cqrs_dashboard(repetitions=args.repetitions)
        print(json.dumps({
            "dataset": res["dataset"],
            "lifecycle_and_accuracy": res["projection_lifecycle_and_accuracy"],
            "mode_a_live_sql": res["mode_a_live_transactional_sql"]["summary"],
            "mode_b_cqrs_projection": res["mode_b_cqrs_projection"]["summary"],
        }, indent=2))
    elif args.benchmark == "BM-P3-14":
        res = run_bm_p3_14_waf_overhead(repetitions=args.repetitions)
        print(json.dumps({
            "waf_off": res["mode_a_waf_off"]["summary"],
            "detection_only": res["mode_b_detection_only"]["summary"],
            "blocking": res["mode_c_blocking"]["summary"],
        }, indent=2))


if __name__ == "__main__":
    main()
