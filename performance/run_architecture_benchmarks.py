"""Reproducible Architecture Model Benchmark Runner (ARCH-0 .. ARCH-5) - F10.

Preserves historical Phase 2 A/B/C benchmarks untouched in `performance/results/phase2_ab_c/`
and writes architecture model evaluations separately to `performance/results/arch_models/`.

Models:
  ARCH-0 : Baseline Single-DB, Product Cache OFF
  ARCH-1 : Optimized Single-DB, Product Cache ON + Batch Order Read + Tuned HikariCP
  ARCH-2 : Edge Gatekeeper + API Gateway (requires live Docker Nginx stack on --gateway-url)
  ARCH-3 : BFF Aggregated Experience (requires live Next.js BFF + Gateway stack on --gateway-url)
  ARCH-4 : Primary + Read Replica Routing (separates Cache-Hit vs Cache-Miss/Deep-Page Replica reads)
  ARCH-5 : ARCH-4 + Active Python Observability Sidecar scraping telemetry concurrently
"""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import platform
import socket
import statistics
import subprocess
import sys
import tempfile
import threading
import time
import uuid

import psutil
import urllib3


REPO = Path(__file__).resolve().parent.parent
SIDECAR_SCRIPT = REPO / "deploy" / "sidecar" / "telemetry_collector.py"
OUT_DIR = REPO / "performance" / "results" / "arch_models"
HTTP_POOL = urllib3.PoolManager(
    num_pools=8,
    maxsize=128,
    retries=False,
    timeout=urllib3.Timeout(connect=3.0, read=15.0),
)


def short_sha() -> str:
    return subprocess.check_output(["git", "rev-parse", "--short", "HEAD"], cwd=REPO, text=True).strip()


def java_version() -> str:
    proc = subprocess.run(["java", "-version"], capture_output=True, text=True, check=False)
    first = (proc.stderr or proc.stdout).splitlines()
    return first[0].strip() if first else "unknown"


def http_req(base_url: str, path: str, method: str = "GET", body=None, headers: dict | None = None, timeout: float = 10.0):
    hdrs = {"Accept": "application/json"}
    if headers:
        hdrs.update(headers)
    payload = None
    if body is not None:
        payload = json.dumps(body).encode("utf-8")
        hdrs.setdefault("Content-Type", "application/json")
    url = f"{base_url.rstrip('/')}{path}"
    t0 = time.perf_counter()
    try:
        resp = HTTP_POOL.request(
            method,
            url,
            body=payload,
            headers=hdrs,
            timeout=urllib3.Timeout(connect=min(3.0, timeout), read=timeout),
        )
        elapsed_ms = (time.perf_counter() - t0) * 1000.0
        raw = resp.data.decode("utf-8") if resp.data else ""
        try:
            parsed = json.loads(raw) if raw else None
        except json.JSONDecodeError:
            parsed = None
        return resp.status, elapsed_ms, dict(resp.headers.items()), parsed
    except Exception:  # noqa: BLE001
        elapsed_ms = (time.perf_counter() - t0) * 1000.0
        return 0, elapsed_ms, {}, None


def read_telemetry(base_url: str) -> dict:
    st, _, hdrs, _ = http_req(base_url, "/api/health")
    if st != 200:
        return {}
    low = {k.lower(): v for k, v in hdrs.items()}

    def to_int(k):
        return int(low[k]) if k in low and low[k] != "" else None

    def to_float(k):
        return float(low[k]) if k in low and low[k] != "" else None

    return {
        "sqlQueries": to_int("x-sql-queries"),
        "primarySqlQueries": to_int("x-primary-sql-queries"),
        "replicaSqlQueries": to_int("x-replica-sql-queries"),
        "cacheHits": to_int("x-cache-hits"),
        "cacheMisses": to_int("x-cache-misses"),
        "cacheHitRate": to_float("x-cache-hit-rate"),
        "poolWaiting": to_int("x-pool-waiting"),
        "clusterEnabled": low.get("x-cluster-enabled") == "true",
        "replicaHealthy": (low.get("x-replica-healthy") == "true") if "x-replica-healthy" in low else None,
    }


def percentile(sorted_vals: list[float], pct: float) -> float:
    if not sorted_vals:
        return 0.0
    idx = min(len(sorted_vals) - 1, max(0, int(round((pct / 100.0) * (len(sorted_vals) - 1)))))
    return round(sorted_vals[idx], 2)


def run_steady_workload(duration_sec: float, concurrency: int, worker_fn, proc: psutil.Process | None) -> dict:
    stop_at = time.perf_counter() + duration_sec
    latencies: list[float] = []
    sys_errors = 0
    biz_rejects = 0
    ok_count = 0
    lock = threading.Lock()
    cpu_samples: list[float] = []
    ram_samples: list[float] = []

    if proc is not None:
        try:
            proc.cpu_percent(None)
        except psutil.Error:
            pass

    def sampler():
        while time.perf_counter() < stop_at:
            if proc is not None:
                try:
                    cpu_samples.append(proc.cpu_percent(None) / max(1, psutil.cpu_count(logical=True)))
                    ram_samples.append(proc.memory_info().rss / (1024 * 1024))
                except psutil.Error:
                    break
            time.sleep(0.4)

    sampler_thread = threading.Thread(target=sampler, daemon=True)
    sampler_thread.start()

    def loop_worker(tid: int):
        local_lat = []
        local_ok = 0
        local_biz = 0
        local_err = 0
        seq = 0
        while time.perf_counter() < stop_at:
            status, ms = worker_fn(tid, seq)
            seq += 1
            local_lat.append(ms)
            if 200 <= status < 300:
                local_ok += 1
            elif status in (409, 429):
                local_biz += 1
            else:
                local_err += 1
        with lock:
            latencies.extend(local_lat)
            nonlocal ok_count, biz_rejects, sys_errors
            ok_count += local_ok
            biz_rejects += local_biz
            sys_errors += local_err

    t_start = time.perf_counter()
    with ThreadPoolExecutor(max_workers=concurrency) as pool:
        futures = [pool.submit(loop_worker, i) for i in range(concurrency)]
        for f in futures:
            f.result()
    actual_dur = max(0.001, time.perf_counter() - t_start)
    sampler_thread.join(timeout=1.0)

    latencies.sort()
    total = len(latencies)
    return {
        "requests": total,
        "duration_s": round(actual_dur, 2),
        "rps": round(total / actual_dur, 2),
        "avg_ms": round(statistics.fmean(latencies), 2) if latencies else 0.0,
        "p50_ms": percentile(latencies, 50),
        "p95_ms": percentile(latencies, 95),
        "p99_ms": percentile(latencies, 99),
        "ok_count": ok_count,
        "business_reject_count": biz_rejects,
        "business_reject_pct": round((biz_rejects * 100.0 / total), 2) if total else 0.0,
        "system_error_count": sys_errors,
        "system_error_pct": round((sys_errors * 100.0 / total), 2) if total else 0.0,
        "cpu_pct": round(statistics.fmean(cpu_samples), 1) if cpu_samples else 0.0,
        "ram_mb": round(max(ram_samples), 1) if ram_samples else 0.0,
    }


def seed_dataset(base_url: str) -> tuple[dict, list[dict], list[int], int]:
    st, _, _, admin_login = http_req(
        base_url, "/api/auth/login", "POST", {"email": "admin@example.com", "password": "Admin@123"}
    )
    if st != 200:
        raise RuntimeError(f"Seed admin login failed: {st}")
    admin_hdr = {"Authorization": f"Bearer {admin_login['accessToken']}"}

    product_ids: list[int] = []
    for idx in range(1, 261):
        st, _, _, prod = http_req(
            base_url,
            "/api/products",
            "POST",
            {
                "sku": f"ARCH-SKU-{idx:04d}",
                "name": f"Architecture Product {idx}",
                "description": "Benchmark item",
                "price": 100000 + (idx * 1000),
                "stockQuantity": 3 if idx == 260 else 2000,
            },
            headers=admin_hdr,
        )
        if st != 201:
            raise RuntimeError(f"Failed seeding product {idx}: {st}")
        product_ids.append(prod["id"])

    hot_sku_res = http_req(
        base_url,
        "/api/products",
        "POST",
        {"sku": "ARCH-HOT-10", "name": "Hot Contention Item", "description": "stock=10", "price": 250000, "stockQuantity": 10},
        headers=admin_hdr,
    )
    hot_product_id = hot_sku_res[3]["id"]

    buyer_hdrs: list[dict] = []
    for b in range(32):
        buyer_email = f"arch-buyer-{b}-{uuid.uuid4().hex[:6]}@example.test"
        st, _, _, buyer_reg = http_req(
            base_url,
            "/api/auth/register",
            "POST",
            {"fullName": f"Arch Buyer {b}", "email": buyer_email, "password": "Buyer@2026!"},
        )
        if st != 201:
            raise RuntimeError(f"Seed buyer register failed: {st}")
        buyer_hdrs.append({"Authorization": f"Bearer {buyer_reg['accessToken']}"})

    for k in range(15):
        http_req(
            base_url,
            "/api/orders",
            "POST",
            {
                "recipientName": "Arch Buyer",
                "recipientPhone": "0901234567",
                "shippingAddress": "Hanoi",
                "items": [{"productId": product_ids[k], "quantity": 1}],
            },
            headers={**buyer_hdrs[k % len(buyer_hdrs)], "Idempotency-Key": f"seed-ord-{k}"},
        )
    return admin_hdr, buyer_hdrs, product_ids, hot_product_id


def find_free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def run_jvm_model(jar_path: Path, model_id: str, label: str, cache_enabled: bool, dual_db_routing: bool, with_sidecar: bool, duration_sec: float) -> dict:
    port = find_free_port()
    base_url = f"http://127.0.0.1:{port}"
    db_tag = f"{model_id.lower().replace('-', '_')}_{uuid.uuid4().hex[:6]}"
    primary_url = f"jdbc:h2:mem:{db_tag}_primary;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=10000"

    args = [
        "java",
        "-Xms512m",
        "-Xmx1024m",
        "-jar",
        str(jar_path),
        f"--server.port={port}",
        f"--spring.datasource.url={primary_url}",
        "--app.seed.enabled=true",
        f"--app.cache.product.enabled={'true' if cache_enabled else 'false'}",
        "--app.security.rate-limit.max-requests-per-minute=100000",
    ]
    if dual_db_routing:
        # Uses a shared in-memory H2 schema via second independent Hikari Replica pool to measure
        # RoutingDataSource + LazyConnectionDataSourceProxy + Primary/Replica pool isolation overhead accurately.
        args.append(f"--app.datasource.replica.url={primary_url}")

    jvm_log = tempfile.NamedTemporaryFile(mode="w+", prefix=f"{model_id}-", suffix=".log", delete=False, encoding="utf-8")
    jvm = subprocess.Popen(args, cwd=REPO, stdout=jvm_log, stderr=subprocess.STDOUT)
    sidecar_proc = None
    sidecar_tmp = None
    try:
        deadline = time.time() + 60
        while time.time() < deadline:
            if jvm.poll() is not None:
                jvm_log.flush()
                tail = Path(jvm_log.name).read_text(encoding="utf-8", errors="replace")[-1500:]
                raise RuntimeError(f"{model_id} JVM exited prematurely (code={jvm.returncode}):\n{tail}")
            st, _, _, _ = http_req(base_url, "/api/health", timeout=2.0)
            if st == 200:
                break
            time.sleep(0.4)
        else:
            jvm_log.flush()
            tail = Path(jvm_log.name).read_text(encoding="utf-8", errors="replace")[-1500:]
            raise RuntimeError(f"{model_id} JVM did not become healthy in 60s:\n{tail}")

        ps_proc = psutil.Process(jvm.pid)
        admin_hdr, buyer_hdrs, product_ids, hot_product_id = seed_dataset(base_url)

        if with_sidecar:
            sidecar_tmp = tempfile.NamedTemporaryFile(prefix="sidecar-", suffix=".jsonl", delete=False)
            sidecar_tmp.close()
            sidecar_env = {
                **os.environ,
                "SIDECAR_TARGET_URL": f"{base_url}/api/health",
                "SIDECAR_INTERVAL_SEC": "2",
                "SIDECAR_LOG_PATH": sidecar_tmp.name,
            }
            sidecar_proc = subprocess.Popen(
                [sys.executable, str(SIDECAR_SCRIPT)],
                cwd=REPO,
                env=sidecar_env,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )

        # Warm-up (1.5s)
        run_steady_workload(1.5, 16, lambda _t, s: http_req(base_url, f"/api/products?page={s % 2}&size=20")[:2], None)

        workloads = {}

        # W1: Catalog Page 0 (Cache-eligible)
        t_before = read_telemetry(base_url)
        w1 = run_steady_workload(duration_sec, 32, lambda _t, _s: http_req(base_url, "/api/products?page=0&size=20")[:2], ps_proc)
        t_after = read_telemetry(base_url)
        w1["primary_sql_delta"] = (t_after.get("primarySqlQueries") or 0) - (t_before.get("primarySqlQueries") or 0)
        w1["replica_sql_delta"] = (t_after.get("replicaSqlQueries") or 0) - (t_before.get("replicaSqlQueries") or 0)
        w1["cache_hit_rate"] = t_after.get("cacheHitRate")
        workloads["W1_catalog_cached_page0"] = w1

        # W2: Deep Pagination Page 10..12 (page > 9 bypasses InMemoryProductCache -> tests Replica vs Primary DB SQL directly!)
        t_before = read_telemetry(base_url)
        w2 = run_steady_workload(duration_sec, 32, lambda _t, s: http_req(base_url, f"/api/products?page={10 + (s % 3)}&size=20")[:2], ps_proc)
        t_after = read_telemetry(base_url)
        w2["primary_sql_delta"] = (t_after.get("primarySqlQueries") or 0) - (t_before.get("primarySqlQueries") or 0)
        w2["replica_sql_delta"] = (t_after.get("replicaSqlQueries") or 0) - (t_before.get("replicaSqlQueries") or 0)
        workloads["W2_deep_page_uncached_read"] = w2

        # W3: Admin Dashboard (3 endpoints matching Admin BFF upstream bundle: summary + recent orders + low-stock)
        t_before = read_telemetry(base_url)

        def admin_bundle_worker(_t: int, _s: int):
            t0 = time.perf_counter()
            s1, _, _, _ = http_req(base_url, "/api/admin/dashboard/summary", headers=admin_hdr)
            s2, _, _, _ = http_req(base_url, "/api/admin/orders/search?page=0&size=5", headers=admin_hdr)
            s3, _, _, _ = http_req(base_url, "/api/admin/products/low-stock?threshold=5&limit=5", headers=admin_hdr)
            ms = (time.perf_counter() - t0) * 1000.0
            ok = 200 if (s1 == 200 and s2 == 200 and s3 == 200) else 500
            return ok, ms

        w3 = run_steady_workload(duration_sec, 16, admin_bundle_worker, ps_proc)
        t_after = read_telemetry(base_url)
        w3["primary_sql_delta"] = (t_after.get("primarySqlQueries") or 0) - (t_before.get("primarySqlQueries") or 0)
        w3["replica_sql_delta"] = (t_after.get("replicaSqlQueries") or 0) - (t_before.get("replicaSqlQueries") or 0)
        workloads["W3_admin_overview_experience"] = w3

        # W4: Mixed 85% Read / 15% Idempotent Write
        t_before = read_telemetry(base_url)

        def mixed_worker(tid: int, seq: int):
            if (tid + seq) % 7 == 0:
                pid = product_ids[(tid * 7 + seq) % 200]
                hdr = buyer_hdrs[tid % len(buyer_hdrs)]
                return http_req(
                    base_url,
                    "/api/orders",
                    "POST",
                    {
                        "recipientName": "Mixed Buyer",
                        "recipientPhone": "0900000000",
                        "shippingAddress": "Hanoi",
                        "items": [{"productId": pid, "quantity": 1}],
                    },
                    headers={**hdr, "Idempotency-Key": f"mix-{model_id}-{tid}-{seq}"},
                )[:2]
            if seq % 3 == 0:
                return http_req(base_url, "/api/products?page=10&size=20")[:2]
            return http_req(base_url, "/api/products?page=0&size=20")[:2]

        w4 = run_steady_workload(duration_sec, 32, mixed_worker, ps_proc)
        t_after = read_telemetry(base_url)
        w4["primary_sql_delta"] = (t_after.get("primarySqlQueries") or 0) - (t_before.get("primarySqlQueries") or 0)
        w4["replica_sql_delta"] = (t_after.get("replicaSqlQueries") or 0) - (t_before.get("replicaSqlQueries") or 0)
        workloads["W4_mixed_85read_15write"] = w4

        # W5: Correctness under contention (40 buyers competing for stock=10 + duplicate Idempotency-Key replay)
        def buy_hot(i: int):
            hdr = buyer_hdrs[i % len(buyer_hdrs)]
            return http_req(
                base_url,
                "/api/orders",
                "POST",
                {
                    "recipientName": f"Hot {i}",
                    "recipientPhone": "0900000000",
                    "shippingAddress": "Hanoi",
                    "items": [{"productId": hot_product_id, "quantity": 1}],
                },
                headers={**hdr, "Idempotency-Key": f"hot-{model_id}-{i}"},
            )[0]

        with ThreadPoolExecutor(max_workers=40) as pool:
            statuses = list(pool.map(buy_hot, range(40)))
        _, _, _, hot_after = http_req(base_url, f"/api/products/{hot_product_id}")
        oversell_count = 1 if (hot_after["stockQuantity"] < 0 or statuses.count(201) > 10) else 0

        # Idempotent replay check (10 parallel replays with same key on buyer 0)
        replay_key = f"replay-{model_id}-{uuid.uuid4().hex[:8]}"
        with ThreadPoolExecutor(max_workers=10) as pool:
            replays = list(
                pool.map(
                    lambda _: http_req(
                        base_url,
                        "/api/orders",
                        "POST",
                        {
                            "recipientName": "Replay",
                            "recipientPhone": "0900000000",
                            "shippingAddress": "Hanoi",
                            "items": [{"productId": product_ids[0], "quantity": 1}],
                        },
                        headers={**buyer_hdrs[0], "Idempotency-Key": replay_key},
                    ),
                    range(10),
                )
            )
        replay_ids = {r[3]["id"] for r in replays if r[0] == 201 and r[3]}
        duplicate_order_count = max(0, len(replay_ids) - 1)

        sidecar_samples = 0
        if sidecar_tmp and Path(sidecar_tmp.name).exists():
            sidecar_samples = len(Path(sidecar_tmp.name).read_text(encoding="utf-8").splitlines())

        return {
            "model": model_id,
            "label": label,
            "status": "MEASURED_LOCAL_JVM_H2",
            "workloads": workloads,
            "correctness": {
                "hot_10_stock_orders_201": statuses.count(201),
                "hot_10_stock_rejected_409": statuses.count(409),
                "final_hot_stock": hot_after["stockQuantity"],
                "oversell_count": oversell_count,
                "duplicate_order_count": duplicate_order_count,
            },
            "sidecar_samples_collected": sidecar_samples if with_sidecar else None,
        }
    finally:
        if sidecar_proc is not None:
            sidecar_proc.terminate()
            try:
                sidecar_proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                sidecar_proc.kill()
        if sidecar_tmp is not None:
            for suffix in ("", ".1"):
                p = Path(sidecar_tmp.name + suffix)
                if p.exists():
                    p.unlink()
        jvm.terminate()
        try:
            jvm.wait(timeout=10)
        except subprocess.TimeoutExpired:
            jvm.kill()
        jvm_log.close()
        Path(jvm_log.name).unlink(missing_ok=True)


def write_markdown_report(report: dict, out_md: Path) -> None:
    lines = [
        "# Báo cáo Thực nghiệm Các Mô hình Kiến trúc (ARCH-0 → ARCH-5)",
        "",
        f"- **Thời điểm chạy (UTC)**: `{report['timestamp_utc']}`",
        f"- **Commit SHA**: `{report['commit_sha']}`",
        f"- **Môi trường thực thi**: `{report['environment']['os']}` | CPU `{report['environment']['logical_cpus']}` luồng | RAM `{report['environment']['ram_gib']} GiB` | `{report['environment']['java']}`",
        f"- **Ghi chú trung thực**: `{report['environment']['disclosure']}`",
        "",
        "## 1. Bảng So sánh Các Mô hình Đã Đo Trực tiếp (Steady-State)",
        "",
        "| Mô hình | Trạng thái | W1 Catalog Cached (RPS / P95 ms) | W2 Deep-Page Uncached (RPS / P95 ms) | W2 Primary / Replica SQL | W3 Admin Overview (RPS / P95 ms) | W4 Mixed 85/15 (RPS / P95 ms) | Oversell / Duplicate |",
        "|---|---|---:|---:|---:|---:|---:|---:|",
    ]
    for m in report["models"]:
        if m["status"].startswith("NOT_VERIFIED"):
            lines.append(f"| **{m['model']}** ({m['label']}) | `{m['status']}` | - | - | - | - | - | - |")
            continue
        w1 = m["workloads"]["W1_catalog_cached_page0"]
        w2 = m["workloads"]["W2_deep_page_uncached_read"]
        w3 = m["workloads"]["W3_admin_overview_experience"]
        w4 = m["workloads"]["W4_mixed_85read_15write"]
        c = m["correctness"]
        lines.append(
            f"| **{m['model']}** ({m['label']}) | `{m['status']}` | "
            f"{w1['rps']} / {w1['p95_ms']} | {w2['rps']} / {w2['p95_ms']} | "
            f"{w2['primary_sql_delta']} / {w2['replica_sql_delta']} | "
            f"{w3['rps']} / {w3['p95_ms']} | {w4['rps']} / {w4['p95_ms']} | "
            f"{c['oversell_count']} / {c['duplicate_order_count']} |"
        )
    lines.append("")
    out_md.write_text("\n".join(lines), encoding="utf-8")


def main() -> None:
    parser = argparse.ArgumentParser(description="Run ARCH-0..ARCH-5 reproducible architecture benchmarks (F10).")
    parser.add_argument("--duration-sec", type=float, default=3.5, help="Steady-state duration per workload in seconds (>=3s)")
    parser.add_argument("--skip-package", action="store_true", help="Reuse existing target/*.jar if already built")
    args = parser.parse_args()

    mvnw = REPO / ("mvnw.cmd" if os.name == "nt" else "mvnw")
    if not args.skip_package:
        subprocess.run([str(mvnw), "-B", "-DskipTests", "package"], cwd=REPO, check=True)

    jars = sorted((REPO / "target").glob("single-store-service-*.jar"))
    jars = [j for j in jars if not j.name.endswith(".original")]
    if not jars:
        raise RuntimeError("Spring Boot executable JAR not found in target/")
    jar_path = jars[0]

    docker_check = subprocess.run(["docker", "version"], capture_output=True, text=True, check=False)
    docker_active = docker_check.returncode == 0

    models = [
        run_jvm_model(jar_path, "ARCH-0", "Baseline Single-DB (Cache OFF)", False, False, False, args.duration_sec),
        run_jvm_model(jar_path, "ARCH-1", "App Optimization (Cache ON + Batch Read)", True, False, False, args.duration_sec),
        {
            "model": "ARCH-2",
            "label": "Nginx Gatekeeper + API Gateway",
            "status": "NOT_VERIFIED_DOCKER_INACTIVE" if not docker_active else "READY_FOR_DOCKER_RUN",
            "note": "Requires Docker daemon active to benchmark Nginx container hop (`compose.yaml`).",
        },
        {
            "model": "ARCH-3",
            "label": "Next.js Customer & Admin BFF",
            "status": "NOT_VERIFIED_DOCKER_INACTIVE" if not docker_active else "READY_FOR_DOCKER_RUN",
            "note": "Requires Docker Gatekeeper + Next.js standalone container + Spring Boot API running together.",
        },
        run_jvm_model(jar_path, "ARCH-4", "Dual-Pool Read/Write Routing (Primary + Replica)", True, True, False, args.duration_sec),
        run_jvm_model(jar_path, "ARCH-5", "ARCH-4 + Active Python Telemetry Sidecar", True, True, True, args.duration_sec),
    ]

    report = {
        "timestamp_utc": datetime.now(timezone.utc).isoformat(),
        "commit_sha": short_sha(),
        "environment": {
            "os": f"{platform.system()} {platform.release()}",
            "logical_cpus": psutil.cpu_count(logical=True),
            "ram_gib": round(psutil.virtual_memory().total / (1024**3), 2),
            "java": java_version(),
            "kaggle": Path("/kaggle/working").is_dir(),
            "disclosure": (
                "All measured processes ran on a single physical host sharing CPU/RAM; "
                "ARCH-4/ARCH-5 local JVM run evaluates Spring ReadWriteRoutingDataSource dual-HikariPool overhead on H2 MySQL-mode "
                "(not multi-host MySQL GTID network replication). Kaggle Linux CPU + MySQL 8.x benchmark is NOT VERIFIED locally."
            ),
        },
        "models": models,
    }

    OUT_DIR.mkdir(parents=True, exist_ok=True)
    (OUT_DIR / "arch_benchmarks.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    write_markdown_report(report, OUT_DIR / "ARCH_COMPARISON.md")
    print((OUT_DIR / "ARCH_COMPARISON.md").read_text(encoding="utf-8"))


if __name__ == "__main__":
    main()
