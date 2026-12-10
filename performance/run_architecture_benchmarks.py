"""Reproducible Architecture Model Benchmark Runner (ARCH-0 .. ARCH-5) - F10 & H10.

Preserves historical Phase 2 A/B/C benchmarks untouched in `performance/results/phase2_ab_c/`
and writes architecture model evaluations separately to `performance/results/arch_models/`.

Methodological guarantees (H10):
  1. Full 40-char Git commit SHA, clean/dirty working-tree status, diff SHA-256 (if dirty),
     and executable JAR SHA-256 recorded in provenance metadata.
  2. Honest naming distinguishing single-host H2 routing simulations (`*-H2-SIMULATION`)
     from full Docker/MySQL GTID cluster runs (`*-MYSQL-INTEGRATED` / `NOT_VERIFIED_*`).
  3. Fair connection budget: fixes total HikariCP connections = 20 across all models
     (Single-Pool = 20; Dual-Pool = 10 Primary + 10 Replica = 20 total).
  4. Symmetric JIT warm-up across BOTH cached (`page=0..1`) and uncached SQL (`page=10..11`)
     paths before measurement, eliminating cold-Hibernate JIT bias on deep-page `W2`.
  5. Multi-repetition steady-state runs (`--repetitions 3`), reporting median RPS, min/max,
     standard deviation (`rps_stdev`), separate HTTP requests vs successful business orders
     vs valid 409 rejections vs system errors, SQL execution time, and Backend vs Sidecar CPU/RAM.
"""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import hashlib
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
TOTAL_CONNECTION_BUDGET = 20
HTTP_POOL = urllib3.PoolManager(
    num_pools=8,
    maxsize=128,
    retries=False,
    timeout=urllib3.Timeout(connect=3.0, read=15.0),
)


def git_provenance(jar_path: Path) -> dict:
    full_sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=REPO, text=True).strip()
    short_sha = full_sha[:7]
    status_porcelain = subprocess.check_output(
        ["git", "status", "--porcelain", "--untracked-files=normal"], cwd=REPO, text=True
    ).strip()
    # Ignore output directory itself if re-running cleanly
    relevant_lines = [
        line for line in status_porcelain.splitlines()
        if "performance/results/arch_models/" not in line.replace("\\", "/")
    ]
    is_clean = len(relevant_lines) == 0
    diff_sha256 = None
    if not is_clean:
        diff_bytes = subprocess.check_output(["git", "diff", "HEAD"], cwd=REPO)
        diff_sha256 = hashlib.sha256(diff_bytes + ("\n".join(relevant_lines)).encode("utf-8")).hexdigest()
    jar_sha256 = hashlib.sha256(jar_path.read_bytes()).hexdigest()
    return {
        "full_commit_sha": full_sha,
        "short_commit_sha": short_sha,
        "working_tree_clean": is_clean,
        "dirty_files": relevant_lines if not is_clean else [],
        "diff_sha256": diff_sha256,
        "artifact_jar": jar_path.name,
        "artifact_jar_sha256": jar_sha256,
    }


def java_version() -> str:
    proc = subprocess.run(["java", "-version"], capture_output=True, text=True, check=False)
    first = (proc.stderr or proc.stdout).splitlines()
    return first[0].strip() if first else "unknown"


def mysql_client_version() -> str:
    proc = subprocess.run(["mysql", "--version"], capture_output=True, text=True, check=False)
    if proc.returncode == 0 and proc.stdout.strip():
        return proc.stdout.strip().splitlines()[0]
    return "not_installed_on_host (H2 2.3.232 MySQL-mode used for local JVM simulation)"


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


def parse_telemetry_headers(low: dict[str, str]) -> dict:
    def to_int(k):
        return int(low[k]) if k in low and low[k] != "" else None

    def to_float(k):
        return float(low[k]) if k in low and low[k] != "" else None

    return {
        "sqlQueries": to_int("x-sql-queries"),
        "sqlTimeUs": to_int("x-sql-time-us"),
        "primarySqlQueries": to_int("x-primary-sql-queries"),
        "primarySqlTimeUs": to_int("x-primary-sql-time-us"),
        "replicaSqlQueries": to_int("x-replica-sql-queries"),
        "replicaSqlTimeUs": to_int("x-replica-sql-time-us"),
        "cacheHits": to_int("x-cache-hits"),
        "cacheMisses": to_int("x-cache-misses"),
        "cacheHitRate": to_float("x-cache-hit-rate"),
        "poolWaiting": to_int("x-pool-waiting"),
        "replicaPoolWaiting": to_int("x-replica-pool-waiting"),
        "clusterEnabled": low.get("x-cluster-enabled") == "true",
        "replicaHealthy": (low.get("x-replica-healthy") == "true") if "x-replica-healthy" in low else None,
    }


def read_telemetry(base_url: str) -> dict:
    st, _, hdrs, _ = http_req(base_url, "/api/internal/telemetry")
    if st != 200:
        return {}
    return parse_telemetry_headers({k.lower(): v for k, v in hdrs.items()})


def read_docker_telemetry(project_name: str, compose_files: list[str], env: dict[str, str]) -> dict:
    cmd = ["docker", "compose", "--env-file", ".env.example", "--project-name", project_name]
    for cf in compose_files:
        cmd.extend(["-f", cf])
    cmd.extend(["exec", "-T", "api", "curl", "-s", "-D", "-", "-o", "/dev/null", "http://127.0.0.1:8080/api/internal/telemetry"])
    proc = subprocess.run(cmd, cwd=REPO, env=env, capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        return {}
    low: dict[str, str] = {}
    for line in proc.stdout.splitlines():
        if ":" in line:
            k, v = line.split(":", 1)
            low[k.strip().lower()] = v.strip()
    return parse_telemetry_headers(low)


def percentile(sorted_vals: list[float], pct: float) -> float:
    if not sorted_vals:
        return 0.0
    idx = min(len(sorted_vals) - 1, max(0, int(round((pct / 100.0) * (len(sorted_vals) - 1)))))
    return round(sorted_vals[idx], 2)


def run_single_window(
    duration_sec: float,
    concurrency: int,
    worker_fn,
    jvm_proc: psutil.Process | None,
    sidecar_proc: psutil.Process | None = None,
) -> dict:
    stop_at = time.perf_counter() + duration_sec
    latencies: list[float] = []
    sys_errors = 0
    biz_rejects = 0
    ok_200 = 0
    created_201 = 0
    lock = threading.Lock()
    jvm_cpu: list[float] = []
    jvm_ram: list[float] = []
    sidecar_cpu: list[float] = []
    sidecar_ram: list[float] = []

    logical_cpus = max(1, psutil.cpu_count(logical=True) or 1)
    for p in (jvm_proc, sidecar_proc):
        if p is not None:
            try:
                p.cpu_percent(None)
            except psutil.Error:
                pass

    def sampler():
        while time.perf_counter() < stop_at:
            if jvm_proc is not None:
                try:
                    jvm_cpu.append(jvm_proc.cpu_percent(None) / logical_cpus)
                    jvm_ram.append(jvm_proc.memory_info().rss / (1024 * 1024))
                except psutil.Error:
                    pass
            if sidecar_proc is not None:
                try:
                    sidecar_cpu.append(sidecar_proc.cpu_percent(None) / logical_cpus)
                    sidecar_ram.append(sidecar_proc.memory_info().rss / (1024 * 1024))
                except psutil.Error:
                    pass
            time.sleep(0.35)

    sampler_thread = threading.Thread(target=sampler, daemon=True)
    sampler_thread.start()

    def loop_worker(tid: int):
        local_lat = []
        l_200 = 0
        l_201 = 0
        l_biz = 0
        l_err = 0
        seq = 0
        while time.perf_counter() < stop_at:
            status, ms = worker_fn(tid, seq)
            seq += 1
            local_lat.append(ms)
            if status == 201:
                l_201 += 1
            elif 200 <= status < 300:
                l_200 += 1
            elif status in (409, 429):
                l_biz += 1
            else:
                l_err += 1
        with lock:
            latencies.extend(local_lat)
            nonlocal ok_200, created_201, biz_rejects, sys_errors
            ok_200 += l_200
            created_201 += l_201
            biz_rejects += l_biz
            sys_errors += l_err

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
        "ok_read_count": ok_200,
        "successful_order_201_count": created_201,
        "business_reject_count": biz_rejects,
        "system_error_count": sys_errors,
        "system_error_pct": round((sys_errors * 100.0 / total), 2) if total else 0.0,
        "jvm_cpu_pct": round(statistics.fmean(jvm_cpu), 1) if jvm_cpu else 0.0,
        "jvm_ram_mb": round(max(jvm_ram), 1) if jvm_ram else 0.0,
        "sidecar_cpu_pct": round(statistics.fmean(sidecar_cpu), 2) if sidecar_cpu else 0.0,
        "sidecar_ram_mb": round(max(sidecar_ram), 1) if sidecar_ram else 0.0,
    }


def run_repeated_workload(
    base_url: str,
    repetitions: int,
    duration_sec: float,
    concurrency: int,
    worker_factory,
    jvm_proc: psutil.Process | None,
    sidecar_proc: psutil.Process | None = None,
    telemetry_reader=None,
) -> dict:
    read_tel = telemetry_reader or (lambda: read_telemetry(base_url))
    runs = []
    for rep in range(repetitions):
        t_before = read_tel()
        res = run_single_window(duration_sec, concurrency, worker_factory(rep), jvm_proc, sidecar_proc)
        t_after = read_tel()

        p_sql = max(0, (t_after.get("primarySqlQueries") or 0) - (t_before.get("primarySqlQueries") or 0))
        r_sql = max(0, (t_after.get("replicaSqlQueries") or 0) - (t_before.get("replicaSqlQueries") or 0))
        sql_us = max(0, (t_after.get("sqlTimeUs") or 0) - (t_before.get("sqlTimeUs") or 0))
        hits_d = max(0, (t_after.get("cacheHits") or 0) - (t_before.get("cacheHits") or 0))
        miss_d = max(0, (t_after.get("cacheMisses") or 0) - (t_before.get("cacheMisses") or 0))

        res["primary_sql_delta"] = p_sql
        res["replica_sql_delta"] = r_sql
        res["sql_exec_ms"] = round(sql_us / 1000.0, 2)
        res["cache_hits_delta"] = hits_d
        res["cache_misses_delta"] = miss_d
        res["window_cache_hit_rate"] = round(hits_d / (hits_d + miss_d), 4) if (hits_d + miss_d) > 0 else None
        runs.append(res)

    ordered = sorted(runs, key=lambda r: r["rps"])
    median_run = dict(ordered[len(ordered) // 2])
    rps_values = [r["rps"] for r in runs]
    median_run["repetitions"] = repetitions
    median_run["rps_min"] = round(min(rps_values), 2)
    median_run["rps_max"] = round(max(rps_values), 2)
    median_run["rps_stdev"] = round(statistics.stdev(rps_values), 2) if len(rps_values) >= 2 else 0.0
    return median_run


def seed_dataset(
    base_url: str,
    admin_email: str = "admin@example.com",
    admin_password: str = "Admin@123",
) -> tuple[dict, list[dict], list[int], int]:
    st, _, _, admin_login = http_req(
        base_url, "/api/auth/login", "POST", {"email": admin_email, "password": admin_password}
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
                "stockQuantity": 3 if idx == 260 else 5000,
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
        for _attempt in range(12):
            st, _, _, buyer_reg = http_req(
                base_url,
                "/api/auth/register",
                "POST",
                {"fullName": f"Arch Buyer {b}", "email": buyer_email, "password": "Buyer@2026!"},
            )
            if st == 201:
                break
            if st == 429:
                time.sleep(2.1)
                continue
            raise RuntimeError(f"Seed buyer register failed: {st}")
        else:
            raise RuntimeError("Seed buyer register exceeded rate-limit retries")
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


def run_jvm_model(
    jar_path: Path,
    model_id: str,
    label: str,
    cache_enabled: bool,
    dual_db_routing: bool,
    with_sidecar: bool,
    duration_sec: float,
    repetitions: int,
) -> dict:
    port = find_free_port()
    base_url = f"http://127.0.0.1:{port}"
    db_tag = f"{model_id.lower().replace('-', '_')}_{uuid.uuid4().hex[:6]}"
    primary_url = f"jdbc:h2:mem:{db_tag}_primary;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=10000"

    # Fair connection budget (H10.12.6): Total pool size = 20 across both Single-Pool (20) and Dual-Pool (10 + 10)
    primary_pool_size = (TOTAL_CONNECTION_BUDGET // 2) if dual_db_routing else TOTAL_CONNECTION_BUDGET
    replica_pool_size = (TOTAL_CONNECTION_BUDGET // 2) if dual_db_routing else 0

    args = [
        "java",
        "-Xms512m",
        "-Xmx1024m",
        "-jar",
        str(jar_path),
        f"--server.port={port}",
        f"--spring.datasource.url={primary_url}",
        f"--spring.datasource.hikari.maximum-pool-size={primary_pool_size}",
        f"--spring.datasource.hikari.minimum-idle={min(4, primary_pool_size)}",
        "--app.seed.enabled=true",
        f"--app.cache.product.enabled={'true' if cache_enabled else 'false'}",
        "--app.security.rate-limit.max-requests-per-minute=100000",
    ]
    if dual_db_routing:
        args.extend([
            f"--app.datasource.replica.url={primary_url}",
            f"--app.datasource.replica.maximum-pool-size={replica_pool_size}",
        ])

    jvm_log = tempfile.NamedTemporaryFile(mode="w+", prefix=f"{model_id}-", suffix=".log", delete=False, encoding="utf-8")
    jvm = subprocess.Popen(args, cwd=REPO, stdout=jvm_log, stderr=subprocess.STDOUT)
    sidecar_proc = None
    sidecar_ps = None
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
                "SIDECAR_TARGET_URL": f"{base_url}/api/internal/telemetry",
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
            sidecar_ps = psutil.Process(sidecar_proc.pid)

        # Symmetric JIT Warm-up (H10.12.7): warms BOTH cached path (page 0..1) AND uncached SQL/Hibernate path (page 10..11)
        run_single_window(1.2, 16, lambda _t, s: http_req(base_url, f"/api/products?page={s % 2}&size=20")[:2], None)
        run_single_window(1.2, 16, lambda _t, s: http_req(base_url, f"/api/products?page={10 + (s % 2)}&size=20")[:2], None)

        workloads = {}

        # W1: Catalog Page 0 (Cache-eligible)
        workloads["W1_catalog_cached_page0"] = run_repeated_workload(
            base_url,
            repetitions,
            duration_sec,
            32,
            lambda _rep: (lambda _t, _s: http_req(base_url, "/api/products?page=0&size=20")[:2]),
            ps_proc,
            sidecar_ps,
        )

        # W2: Deep Pagination Page 10..12 (page > 9 bypasses InMemoryProductCache -> tests Replica vs Primary SQL directly)
        workloads["W2_deep_page_uncached_read"] = run_repeated_workload(
            base_url,
            repetitions,
            duration_sec,
            32,
            lambda _rep: (lambda _t, s: http_req(base_url, f"/api/products?page={10 + (s % 3)}&size=20")[:2]),
            ps_proc,
            sidecar_ps,
        )

        # W3: Complete Admin Dashboard Experience (summary + recent orders + low-stock)
        def make_admin_worker(_rep: int):
            def admin_bundle_worker(_t: int, _s: int):
                t0 = time.perf_counter()
                s1, _, _, _ = http_req(base_url, "/api/admin/dashboard/summary", headers=admin_hdr)
                s2, _, _, _ = http_req(base_url, "/api/admin/orders/search?page=0&size=5", headers=admin_hdr)
                s3, _, _, _ = http_req(base_url, "/api/admin/products/low-stock?threshold=5&limit=5", headers=admin_hdr)
                ms = (time.perf_counter() - t0) * 1000.0
                ok = 200 if (s1 == 200 and s2 == 200 and s3 == 200) else 500
                return ok, ms
            return admin_bundle_worker

        workloads["W3_admin_overview_experience"] = run_repeated_workload(
            base_url,
            repetitions,
            duration_sec,
            16,
            make_admin_worker,
            ps_proc,
            sidecar_ps,
        )

        # W4: Mixed 85% Read / 15% Idempotent Write
        def make_mixed_worker(rep: int):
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
                        headers={**hdr, "Idempotency-Key": f"mix-{model_id}-r{rep}-{tid}-{seq}"},
                    )[:2]
                if seq % 3 == 0:
                    return http_req(base_url, "/api/products?page=10&size=20")[:2]
                return http_req(base_url, "/api/products?page=0&size=20")[:2]
            return mixed_worker

        workloads["W4_mixed_85read_15write"] = run_repeated_workload(
            base_url,
            repetitions,
            duration_sec,
            32,
            make_mixed_worker,
            ps_proc,
            sidecar_ps,
        )

        # W5: Correctness under contention (40 buyers competing for stock=10 + 10 parallel Idempotency-Key replays)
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
            "status": "MEASURED_H2_JVM_SIMULATION",
            "pool_config": {
                "total_connection_budget": TOTAL_CONNECTION_BUDGET,
                "primary_max_pool_size": primary_pool_size,
                "replica_max_pool_size": replica_pool_size,
            },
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


def compose_up_with_retry(up_cmd: list[str], down_cmd: list[str], env: dict[str, str]) -> None:
    for attempt in range(2):
        proc = subprocess.run(up_cmd, cwd=REPO, env=env, check=False)
        if proc.returncode == 0:
            return
        if attempt == 0:
            subprocess.run(down_cmd, cwd=REPO, env=env, check=False)
            time.sleep(3.0)
    raise RuntimeError(f"Docker Compose stack failed to start after retry: {' '.join(up_cmd)}")


def docker_image_exists(tag: str) -> bool:
    proc = subprocess.run(["docker", "image", "inspect", tag], capture_output=True, text=True, check=False)
    return proc.returncode == 0


def evaluate_target_model(
    base_url: str,
    model_id: str,
    label: str,
    status_tag: str,
    primary_pool_size: int,
    replica_pool_size: int,
    use_bff_for_w3: bool,
    admin_hdr: dict,
    buyer_hdrs: list[dict],
    product_ids: list[int],
    hot_product_id: int,
    duration_sec: float,
    repetitions: int,
    telemetry_reader,
    sidecar_samples: int | None = None,
) -> dict:
    # Reset hot contention item stock back to 10 before evaluating this model
    http_req(base_url, f"/api/products/{hot_product_id}/stock", "PATCH", {"stockQuantity": 10}, headers=admin_hdr)

    # Symmetric warm-up across cached (page 0..1), uncached SQL (page 10..11), and Admin W3 path
    run_single_window(1.2, 16, lambda _t, s: http_req(base_url, f"/api/products?page={s % 2}&size=20")[:2], None)
    run_single_window(1.2, 16, lambda _t, s: http_req(base_url, f"/api/products?page={10 + (s % 2)}&size=20")[:2], None)
    if use_bff_for_w3:
        run_single_window(0.8, 8, lambda _t, _s: http_req(base_url, "/bff/admin/overview", headers=admin_hdr)[:2], None)

    workloads = {}
    workloads["W1_catalog_cached_page0"] = run_repeated_workload(
        base_url,
        repetitions,
        duration_sec,
        32,
        lambda _rep: (lambda _t, _s: http_req(base_url, "/api/products?page=0&size=20")[:2]),
        None,
        None,
        telemetry_reader=telemetry_reader,
    )
    workloads["W2_deep_page_uncached_read"] = run_repeated_workload(
        base_url,
        repetitions,
        duration_sec,
        32,
        lambda _rep: (lambda _t, s: http_req(base_url, f"/api/products?page={10 + (s % 3)}&size=20")[:2]),
        None,
        None,
        telemetry_reader=telemetry_reader,
    )

    if use_bff_for_w3:
        def make_admin_worker(_rep: int):
            def admin_bff_worker(_t: int, _s: int):
                st, ms, _, body = http_req(base_url, "/bff/admin/overview", headers=admin_hdr)
                ok = 200 if (st == 200 and isinstance(body, dict) and body.get("degraded") is False) else 500
                return ok, ms
            return admin_bff_worker
    else:
        def make_admin_worker(_rep: int):
            def admin_bundle_worker(_t: int, _s: int):
                t0 = time.perf_counter()
                s1, _, _, _ = http_req(base_url, "/api/admin/dashboard/summary", headers=admin_hdr)
                s2, _, _, _ = http_req(base_url, "/api/admin/orders/search?page=0&size=5", headers=admin_hdr)
                s3, _, _, _ = http_req(base_url, "/api/admin/products/low-stock?threshold=5&limit=5", headers=admin_hdr)
                ms = (time.perf_counter() - t0) * 1000.0
                ok = 200 if (s1 == 200 and s2 == 200 and s3 == 200) else 500
                return ok, ms
            return admin_bundle_worker

    workloads["W3_admin_overview_experience"] = run_repeated_workload(
        base_url,
        repetitions,
        duration_sec,
        16,
        make_admin_worker,
        None,
        None,
        telemetry_reader=telemetry_reader,
    )

    def make_mixed_worker(rep: int):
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
                    headers={**hdr, "Idempotency-Key": f"mix-{model_id}-r{rep}-{tid}-{seq}"},
                )[:2]
            if seq % 3 == 0:
                return http_req(base_url, "/api/products?page=10&size=20")[:2]
            return http_req(base_url, "/api/products?page=0&size=20")[:2]
        return mixed_worker

    workloads["W4_mixed_85read_15write"] = run_repeated_workload(
        base_url,
        repetitions,
        duration_sec,
        32,
        make_mixed_worker,
        None,
        None,
        telemetry_reader=telemetry_reader,
    )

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

    return {
        "model": model_id,
        "label": label,
        "status": status_tag,
        "pool_config": {
            "total_connection_budget": TOTAL_CONNECTION_BUDGET,
            "primary_max_pool_size": primary_pool_size,
            "replica_max_pool_size": replica_pool_size,
        },
        "w3_mode": "1_CALL_NEXTJS_BFF_OVERVIEW" if use_bff_for_w3 else "3_CALL_DIRECT_REST_BUNDLE",
        "workloads": workloads,
        "correctness": {
            "hot_10_stock_orders_201": statuses.count(201),
            "hot_10_stock_rejected_409": statuses.count(409),
            "final_hot_stock": hot_after["stockQuantity"],
            "oversell_count": oversell_count,
            "duplicate_order_count": duplicate_order_count,
        },
        "sidecar_samples_collected": sidecar_samples,
    }


def run_docker_gateway_and_bff_models(duration_sec: float, repetitions: int) -> tuple[dict, dict]:
    project = "store-bench-gw"
    compose_files = ["compose.yaml"]
    port = 18095
    base_url = f"http://127.0.0.1:{port}"
    admin_email = "bench-gw-admin@example.test"
    admin_pw = "Bench@GwAdmin2026!"
    runtime_img = (
        "eclipse-temurin:21-jre-alpine"
        if docker_image_exists("eclipse-temurin:21-jre-alpine")
        else "single-store-team-api:latest"
    )
    env = {
        **os.environ,
        "COMPOSE_PROJECT_NAME": project,
        "APP_BUILD_STAGE": "prebuilt-jar",
        "RUNTIME_BASE_IMAGE": runtime_img,
        "EDGE_SUBNET": "172.29.244.0/28",
        "GATEKEEPER_IPV4": "172.29.244.10",
        "GATEWAY_HOST_PORT": str(port),
        "CORS_ALLOWED_ORIGINS": f"http://localhost:{port},http://127.0.0.1:{port}",
        "DB_POOL_MAX_SIZE": str(TOTAL_CONNECTION_BUDGET),
        "MYSQL_USER": "bench_gw_user",
        "MYSQL_PASSWORD": "BenchGwPassword_2026_Safe!",
        "MYSQL_ROOT_PASSWORD": "BenchGwRootPassword_2026_Safe!",
        "JWT_SECRET": "QmVuY2hHd0p3dFNlY3JldEZvclN0b3JlS3RwbTIwMjZTYWZlS2V5Rm9yQmVuY2htYXJrMTIzNDU2",
        "BOOTSTRAP_ADMIN_EMAIL": admin_email,
        "BOOTSTRAP_ADMIN_PASSWORD": admin_pw,
    }
    up_cmd = [
        "docker", "compose", "--env-file", ".env.example", "--project-name", project,
        "-f", "compose.yaml", "up", "--build", "--pull", "never", "-d", "--wait", "--wait-timeout", "300",
    ]
    down_cmd = [
        "docker", "compose", "--env-file", ".env.example", "--project-name", project,
        "-f", "compose.yaml", "down", "--volumes", "--remove-orphans",
    ]
    try:
        compose_up_with_retry(up_cmd, down_cmd, env)
        admin_hdr, buyer_hdrs, product_ids, hot_product_id = seed_dataset(base_url, admin_email, admin_pw)
        tel_reader = lambda: read_docker_telemetry(project, compose_files, env)

        arch2 = evaluate_target_model(
            base_url,
            "ARCH-2-DOCKER-GATEWAY",
            "MySQL 8.4 Single-DB + Nginx Gatekeeper & API Gateway (Pool=20, W3=3-API)",
            "MEASURED_DOCKER_MYSQL_INTEGRATED",
            TOTAL_CONNECTION_BUDGET,
            0,
            False,
            admin_hdr,
            buyer_hdrs,
            product_ids,
            hot_product_id,
            duration_sec,
            repetitions,
            tel_reader,
        )
        arch3 = evaluate_target_model(
            base_url,
            "ARCH-3-DOCKER-BFF",
            "ARCH-2 + Next.js Customer & Admin BFF (Pool=20, W3=1-BFF)",
            "MEASURED_DOCKER_MYSQL_INTEGRATED",
            TOTAL_CONNECTION_BUDGET,
            0,
            True,
            admin_hdr,
            buyer_hdrs,
            product_ids,
            hot_product_id,
            duration_sec,
            repetitions,
            tel_reader,
        )
        return arch2, arch3
    finally:
        subprocess.run(down_cmd, cwd=REPO, env=env, check=False)


def run_docker_cluster_models(duration_sec: float, repetitions: int) -> tuple[dict, dict]:
    project = "store-bench-cluster"
    compose_files = ["compose.yaml", "compose.cluster.yaml"]
    port = 18096
    base_url = f"http://127.0.0.1:{port}"
    admin_email = "bench-cl-admin@example.test"
    admin_pw = "Bench@ClAdmin2026!"
    half_pool = TOTAL_CONNECTION_BUDGET // 2
    runtime_img = (
        "eclipse-temurin:21-jre-alpine"
        if docker_image_exists("eclipse-temurin:21-jre-alpine")
        else "single-store-team-api:latest"
    )
    sidecar_img = (
        "python:3.12-alpine"
        if docker_image_exists("python:3.12-alpine")
        else "rabbitmq-pubsub-lab-email:latest"
    )
    env = {
        **os.environ,
        "COMPOSE_PROJECT_NAME": project,
        "APP_BUILD_STAGE": "prebuilt-jar",
        "RUNTIME_BASE_IMAGE": runtime_img,
        "SIDECAR_IMAGE": sidecar_img,
        "EDGE_SUBNET": "172.29.245.0/28",
        "GATEKEEPER_IPV4": "172.29.245.10",
        "GATEWAY_HOST_PORT": str(port),
        "CORS_ALLOWED_ORIGINS": f"http://localhost:{port},http://127.0.0.1:{port}",
        "DB_POOL_MAX_SIZE": str(half_pool),
        "REPLICA_POOL_MAX_SIZE": str(half_pool),
        "MYSQL_USER": "bench_cl_user",
        "MYSQL_PASSWORD": "BenchClPassword_2026_Safe!",
        "MYSQL_ROOT_PASSWORD": "BenchClRootPassword_2026_Safe!",
        "MYSQL_REPLICA_PASSWORD": "Rep@9BenchReplicaPassword2026!",
        "JWT_SECRET": "QmVuY2hDbEp3dFNlY3JldEZvclN0b3JlS3RwbTIwMjZTYWZlS2V5Rm9yQ2x1c3RlckJlbmNoMTIz",
        "BOOTSTRAP_ADMIN_EMAIL": admin_email,
        "BOOTSTRAP_ADMIN_PASSWORD": admin_pw,
    }
    base_cmd = [
        "docker", "compose", "--env-file", ".env.example", "--project-name", project,
        "-f", "compose.yaml", "-f", "compose.cluster.yaml",
    ]
    up_cmd = [*base_cmd, "up", "--build", "--pull", "never", "-d", "--wait", "--wait-timeout", "300"]
    down_cmd = [*base_cmd, "down", "--volumes", "--remove-orphans"]
    try:
        compose_up_with_retry(up_cmd, down_cmd, env)
        tel_reader = lambda: read_docker_telemetry(project, compose_files, env)
        deadline = time.time() + 30
        while time.time() < deadline:
            if tel_reader().get("replicaHealthy") is True:
                break
            time.sleep(0.5)
        else:
            raise RuntimeError("store-bench-cluster ReplicaHealthMonitor did not report replicaHealthy=True within 30s")

        admin_hdr, buyer_hdrs, product_ids, hot_product_id = seed_dataset(base_url, admin_email, admin_pw)
        # Wait briefly for GTID replication to apply all 261 seeded products to mysql-replica
        time.sleep(1.0)

        # ARCH-4: Pause telemetry-sidecar so we isolate pure Primary-Replica GTID cluster + BFF + Gateway
        subprocess.run([*base_cmd, "stop", "telemetry-sidecar"], cwd=REPO, env=env, check=True)
        arch4 = evaluate_target_model(
            base_url,
            "ARCH-4-MYSQL-INTEGRATED",
            f"Full Stack + MySQL 8.4 GTID Primary-Replica Cluster (Pool={half_pool}+{half_pool}, W3=1-BFF)",
            "MEASURED_DOCKER_MYSQL_INTEGRATED",
            half_pool,
            half_pool,
            True,
            admin_hdr,
            buyer_hdrs,
            product_ids,
            hot_product_id,
            duration_sec,
            repetitions,
            tel_reader,
        )

        # ARCH-5: Start telemetry-sidecar and measure with active observability sidecar container
        subprocess.run([*base_cmd, "start", "telemetry-sidecar"], cwd=REPO, env=env, check=True)
        arch5 = evaluate_target_model(
            base_url,
            "ARCH-5-MYSQL-INTEGRATED",
            f"Full Stack + MySQL 8.4 GTID Cluster + Telemetry Sidecar (Pool={half_pool}+{half_pool}, W3=1-BFF)",
            "MEASURED_DOCKER_MYSQL_INTEGRATED",
            half_pool,
            half_pool,
            True,
            admin_hdr,
            buyer_hdrs,
            product_ids,
            hot_product_id,
            duration_sec,
            repetitions,
            tel_reader,
        )
        wc_proc = subprocess.run(
            [*base_cmd, "exec", "-T", "telemetry-sidecar", "sh", "-c", "wc -l < /tmp/api-telemetry.jsonl"],
            cwd=REPO,
            env=env,
            capture_output=True,
            text=True,
            check=False,
        )
        arch5["sidecar_samples_collected"] = int(wc_proc.stdout.strip()) if wc_proc.returncode == 0 and wc_proc.stdout.strip().isdigit() else 0
        return arch4, arch5
    finally:
        subprocess.run([*base_cmd, "down", "--volumes", "--remove-orphans"], cwd=REPO, env=env, check=False)


def write_markdown_report(report: dict, out_md: Path) -> None:
    prov = report["provenance"]
    env = report["environment"]
    cfg = report["methodology"]
    clean_str = "CLEAN" if prov["working_tree_clean"] else f"DIRTY (diff_sha256={prov['diff_sha256']})"
    lines = [
        "# Báo cáo Thực nghiệm Các Mô hình Kiến trúc (ARCH-0 → ARCH-5)",
        "",
        f"- **Thời điểm chạy (UTC)**: `{report['timestamp_utc']}`",
        f"- **Full Commit SHA**: `{prov['full_commit_sha']}` (`{clean_str}`)",
        f"- **Artifact JAR**: `{prov['artifact_jar']}` (`sha256={prov['artifact_jar_sha256']}`)",
        f"- **Môi trường thực thi**: `{env['os']}` | CPU `{env['logical_cpus']}` luồng | RAM `{env['ram_gib']} GiB` | `{env['java']}`",
        f"- **Cấu hình công bằng**: JVM `{cfg['jvm_heap']}` | Tổng ngân sách kết nối HikariCP cố định = `{cfg['total_connection_budget']}` (Single-Pool `20` vs Dual-Pool `10 Primary + 10 Replica`) | Dataset `{cfg['seeded_products']}` sản phẩm, `{cfg['seeded_customers']}` khách hàng | Lặp `{cfg['repetitions']}` lần × `{cfg['duration_sec_per_repetition']}s` (lấy **Median RPS** ± `stdev`)",
        f"- **Ghi chú trung thực**: `{env['disclosure']}`",
        "",
        "## 1. Bảng So sánh Kết quả Median Steady-State & Phân tán",
        "",
        "| Mô hình | Trạng thái | W1 Catalog Cached (Median RPS ± SD / P95 ms) | W2 Deep-Page Uncached (Median RPS ± SD / P95 ms) | W2 SQL (Primary / Replica) | W3 Admin Overview (Median RPS / P95 ms) | W4 Mixed 85/15 (Median RPS ± SD / Orders 201) | Oversell / Duplicate |",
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
            f"{w1['rps']} ± {w1.get('rps_stdev', 0.0)} / {w1['p95_ms']} | "
            f"{w2['rps']} ± {w2.get('rps_stdev', 0.0)} / {w2['p95_ms']} | "
            f"{w2['primary_sql_delta']} / {w2['replica_sql_delta']} | "
            f"{w3['rps']} / {w3['p95_ms']} | "
            f"{w4['rps']} ± {w4.get('rps_stdev', 0.0)} / {w4.get('successful_order_201_count', 0)} | "
            f"{c['oversell_count']} / {c['duplicate_order_count']} |"
        )
    lines.append("")
    out_md.write_text("\n".join(lines), encoding="utf-8")


def main() -> None:
    parser = argparse.ArgumentParser(description="Run ARCH-0..ARCH-5 reproducible architecture benchmarks (F10 & H10).")
    parser.add_argument("--duration-sec", type=float, default=2.5, help="Steady-state duration per repetition in seconds")
    parser.add_argument("--repetitions", type=int, default=3, help="Number of repetitions per workload to compute median & stdev")
    parser.add_argument("--skip-package", action="store_true", help="Reuse existing target/*.jar if already built")
    parser.add_argument("--skip-docker", action="store_true", help="Skip live Docker/MySQL integrated models even if Docker is active")
    args = parser.parse_args()

    mvnw = REPO / ("mvnw.cmd" if os.name == "nt" else "mvnw")
    if not args.skip_package:
        subprocess.run([str(mvnw), "-B", "-DskipTests", "package"], cwd=REPO, check=True)

    jars = sorted((REPO / "target").glob("single-store-service-*.jar"))
    jars = [j for j in jars if not j.name.endswith(".original")]
    if not jars:
        raise RuntimeError("Spring Boot executable JAR not found in target/")
    jar_path = jars[0]

    provenance = git_provenance(jar_path)
    docker_check = subprocess.run(["docker", "version"], capture_output=True, text=True, check=False)
    docker_active = (docker_check.returncode == 0) and (not args.skip_docker)

    arch0 = run_jvm_model(jar_path, "ARCH-0-H2-SINGLE", "Single-DB Baseline, Cache OFF (Pool=20)", False, False, False, args.duration_sec, args.repetitions)
    arch1 = run_jvm_model(jar_path, "ARCH-1-H2-CACHED", "Single-DB Optimized, Cache ON + Batch Read (Pool=20)", True, False, False, args.duration_sec, args.repetitions)
    arch4_sim = run_jvm_model(jar_path, "ARCH-4-H2-SIMULATION", "Dual-Pool Read/Write Routing Simulation on H2 (Pool=10+10)", True, True, False, args.duration_sec, args.repetitions)
    arch5_sim = run_jvm_model(jar_path, "ARCH-5-H2-SIMULATION", "ARCH-4 Simulation + Active Python Telemetry Sidecar (Pool=10+10)", True, True, True, args.duration_sec, args.repetitions)

    if docker_active:
        arch2_docker, arch3_docker = run_docker_gateway_and_bff_models(args.duration_sec, args.repetitions)
        arch4_mysql, arch5_mysql = run_docker_cluster_models(args.duration_sec, args.repetitions)
    else:
        arch2_docker = {
            "model": "ARCH-2-DOCKER-GATEWAY",
            "label": "ARCH-1 + Nginx Gatekeeper & API Gateway",
            "status": "NOT_VERIFIED_DOCKER_INACTIVE",
            "note": "Requires active Docker daemon (`compose.yaml`) to measure live Nginx reverse-proxy hop.",
        }
        arch3_docker = {
            "model": "ARCH-3-DOCKER-BFF",
            "label": "ARCH-2 + Next.js Customer & Admin BFF",
            "status": "NOT_VERIFIED_DOCKER_INACTIVE",
            "note": "Requires active Docker daemon (`compose.yaml`) to measure Next.js standalone BFF aggregation vs 3 direct REST calls.",
        }
        arch4_mysql = {
            "model": "ARCH-4-MYSQL-INTEGRATED",
            "label": "Full Stack + MySQL 8.4 GTID Primary-Replica Cluster",
            "status": "NOT_VERIFIED_DOCKER_INACTIVE",
            "note": "Requires active Docker daemon (`compose.yaml + compose.cluster.yaml`) or Kaggle Linux + MySQL 8.4.",
        }
        arch5_mysql = {
            "model": "ARCH-5-MYSQL-INTEGRATED",
            "label": "Full Stack + MySQL 8.4 GTID Cluster + Telemetry Sidecar",
            "status": "NOT_VERIFIED_DOCKER_INACTIVE",
            "note": "Requires active Docker daemon (`compose.yaml + compose.cluster.yaml`) or Kaggle Linux + MySQL 8.4.",
        }

    models = [arch0, arch1, arch2_docker, arch3_docker, arch4_sim, arch4_mysql, arch5_sim, arch5_mysql]

    report = {
        "timestamp_utc": datetime.now(timezone.utc).isoformat(),
        "provenance": provenance,
        "methodology": {
            "jvm_heap": "-Xms512m -Xmx1024m",
            "total_connection_budget": TOTAL_CONNECTION_BUDGET,
            "seeded_products": 261,
            "seeded_customers": 32,
            "seeded_orders": 15,
            "symmetric_jit_warmup_sec": 2.4,
            "repetitions": args.repetitions,
            "duration_sec_per_repetition": args.duration_sec,
            "workload_distribution": {
                "W1_catalog_cached_page0": "100% GET /api/products?page=0&size=20 (32 threads, cache hit path)",
                "W2_deep_page_uncached_read": "100% GET /api/products?page=10..12&size=20 (32 threads, page > 9 cache bypass -> SQL Primary vs Replica)",
                "W3_admin_overview_experience": "3 sequential REST calls per op: summary + orders/search + products/low-stock (16 threads)",
                "W4_mixed_85read_15write": "~85.7% catalog reads (2/3 cached page 0, 1/3 uncached page 10) + ~14.3% idempotent POST /api/orders (32 threads)",
                "W5_contention_correctness": "40 concurrent buyers competing for stock=10 + 10 parallel replays of same Idempotency-Key",
            },
        },
        "environment": {
            "os": f"{platform.system()} {platform.release()}",
            "logical_cpus": psutil.cpu_count(logical=True),
            "ram_gib": round(psutil.virtual_memory().total / (1024**3), 2),
            "java": java_version(),
            "mysql": mysql_client_version(),
            "kaggle": Path("/kaggle/working").is_dir(),
            "disclosure": (
                "Measured *-H2-SIMULATION models run in-process H2 MySQL-mode on a single Windows physical host (20-connection total HikariCP budget) "
                "to isolate application Cache-Aside, ReadWriteRoutingDataSource dual-pool routing, and Python Sidecar overhead. "
                "Measured *-DOCKER-* and *-MYSQL-INTEGRATED models run real Nginx 1.27 Gatekeeper/Gateway, Next.js 16 standalone BFF, "
                "Spring Boot 3.5, and MySQL 8.4 Primary-Replica GTID containers on Docker Desktop (20-connection total budget: 20 Single vs 10+10 Cluster; "
                "W3 compares 3 sequential Admin REST calls in ARCH-2 vs 1 aggregated /bff/admin/overview call in ARCH-3..ARCH-5). "
                "Single-host Docker Desktop shares one physical CPU/SSD and is distinct from multi-host WAN replication or Kaggle Linux cloud runs."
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
