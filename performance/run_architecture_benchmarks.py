"""Reproducible Architecture Model Benchmark Runner (ARCH-0 .. ARCH-5) - F10, H10, R04, R05.

Preserves historical Phase 2 A/B/C benchmarks untouched in `performance/results/phase2_ab_c/`
and writes architecture model evaluations separately to `performance/results/arch_models/`.

Methodological guarantees (H10, R04, R05):
  1. Full 40-char Git commit SHA, clean/dirty working-tree status, diff SHA-256 (if dirty),
     and executable JAR SHA-256 recorded in provenance metadata.
  2. Two explicit benchmark modes in one runner (`--mode quick` for fast smoke/regression vs
     `--mode full` for sustained-load 30s warm-up + 60s x 3 steady-state acceptance), with
     configurable dataset sizes (`--catalog-products`, `--seed-orders`) so deep pagination
     genuinely exercises large SQL `OFFSET` scans.
  3. Honest model taxonomy:
     - `ARCH-0-H2-SINGLE`, `ARCH-1-H2-CACHED`, `ARCH-4-H2-SIMULATION`, `ARCH-5-H2-SIMULATION`
     - `ARCH-1-MYSQL-DIRECT` (isolated MySQL 8.4 + Spring Boot direct API baseline without Nginx)
     - `ARCH-2-DOCKER-GATEWAY` (same MySQL 8.4 + Spring Boot behind Nginx Gatekeeper/Gateway, W3=3 REST calls)
     - `ARCH-3-DOCKER-BFF` (same stack + Next.js Customer/Admin BFF, W3=1 BFF overview call)
     - `ARCH-4-MYSQL-INTEGRATED` (MySQL 8.4 GTID Primary-Replica Cluster, Pool=10+10, Sidecar OFF)
     - `ARCH-5-MYSQL-INTEGRATED` (MySQL 8.4 GTID Primary-Replica Cluster, Pool=10+10, Sidecar ON)
  4. Fair fixed 20-connection total HikariCP budget (`20` Single-Pool vs `10 Primary + 10 Replica`).
  5. Real per-container Docker CPU/RAM telemetry (`docker_metrics.py`) scoped strictly to the
     active Compose project, with simultaneous system-wide peak RAM and `null` (never fake `0`)
     for unavailable/disabled metrics.
  6. Database-level correctness assertions under contention: stock conservation invariant,
     persisted order count, `SUM(order_items.quantity)`, `inventory_movements` audit count,
     zero orphan `order_items`, zero negative stock, and 1-to-1 `order_idempotency` DB verification.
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

try:
    from performance.docker_metrics import ComposeResourceCollector
except ImportError:
    from docker_metrics import ComposeResourceCollector  # type: ignore[no-redef]


REPO = Path(__file__).resolve().parent.parent
SIDECAR_SCRIPT = REPO / "deploy" / "sidecar" / "telemetry_collector.py"
OUT_DIR = REPO / "performance" / "results" / "arch_models"
TOTAL_CONNECTION_BUDGET = 20

MODE_PRESETS: dict[str, dict] = {
    "quick": {
        "tier": "QUICK_REGRESSION_SMOKE",
        "warmup_sec": 2.5,
        "duration_sec": 3.0,
        "repetitions": 3,
        "cooldown_sec": 0.5,
        "catalog_products": 600,
        "seed_orders": 40,
    },
    "full": {
        "tier": "FULL_SUSTAINED_LOAD",
        "warmup_sec": 30.0,
        "duration_sec": 60.0,
        "repetitions": 3,
        "cooldown_sec": 5.0,
        "catalog_products": 2000,
        "seed_orders": 120,
    },
}

ALL_MODEL_IDS: tuple[str, ...] = (
    "ARCH-0-H2-SINGLE",
    "ARCH-1-H2-CACHED",
    "ARCH-1-MYSQL-DIRECT",
    "ARCH-2-DOCKER-GATEWAY",
    "ARCH-3-DOCKER-BFF",
    "ARCH-4-H2-SIMULATION",
    "ARCH-4-MYSQL-INTEGRATED",
    "ARCH-5-H2-SIMULATION",
    "ARCH-5-MYSQL-INTEGRATED",
)

HTTP_POOL = urllib3.PoolManager(
    num_pools=12,
    maxsize=160,
    retries=False,
    timeout=urllib3.Timeout(connect=3.0, read=15.0),
)


def git_provenance(jar_path: Path) -> dict:
    full_sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=REPO, text=True).strip()
    short_sha = full_sha[:7]
    status_porcelain = subprocess.check_output(
        ["git", "status", "--porcelain", "--untracked-files=normal"], cwd=REPO, text=True
    ).strip()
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
    return "mysql:8.4 (via Docker container; mysql CLI not installed on Windows host)"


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


def read_docker_telemetry(project_name: str, compose_files: list[str], env: dict[str, str], env_file: Path) -> dict:
    cmd = ["docker", "compose", "--env-file", str(env_file), "--project-name", project_name]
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


def docker_mysql_scalar(project_name: str, compose_files: list[str], env: dict[str, str], env_file: Path, sql: str) -> str:
    cmd = ["docker", "compose", "--env-file", str(env_file), "--project-name", project_name]
    for cf in compose_files:
        cmd.extend(["-f", cf])
    script = f'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=tcp -h127.0.0.1 -uroot -N single_store_team -e {json.dumps(sql)}'
    cmd.extend(["exec", "-T", "mysql", "sh", "-c", script])
    return subprocess.check_output(cmd, cwd=REPO, env=env, text=True).strip()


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
    http_calls_per_op: int = 1,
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
        if jvm_proc is None and sidecar_proc is None:
            return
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
    total_ops = len(latencies)
    total_http = total_ops * max(1, http_calls_per_op)
    ops_per_sec = round(total_ops / actual_dur, 2)
    return {
        "operations": total_ops,
        "requests": total_http,
        "http_calls_per_operation": max(1, http_calls_per_op),
        "duration_s": round(actual_dur, 2),
        "rps": ops_per_sec,
        "business_ops_per_sec": ops_per_sec,
        "http_rps": round(total_http / actual_dur, 2),
        "avg_ms": round(statistics.fmean(latencies), 2) if latencies else 0.0,
        "p50_ms": percentile(latencies, 50),
        "p95_ms": percentile(latencies, 95),
        "p99_ms": percentile(latencies, 99),
        "ok_read_count": ok_200,
        "successful_order_201_count": created_201,
        "business_reject_count": biz_rejects,
        "system_error_count": sys_errors,
        "system_error_pct": round((sys_errors * 100.0 / total_ops), 2) if total_ops else 0.0,
        # R04.6.5: Never report fake 0 when host psutil is not attached (e.g. Docker containers)
        "jvm_cpu_pct": round(statistics.fmean(jvm_cpu), 1) if jvm_cpu else None,
        "jvm_ram_mb": round(max(jvm_ram), 1) if jvm_ram else None,
        "sidecar_cpu_pct": round(statistics.fmean(sidecar_cpu), 2) if sidecar_cpu else None,
        "sidecar_ram_mb": round(max(sidecar_ram), 1) if sidecar_ram else None,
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
    cooldown_sec: float = 0.0,
    http_calls_per_op: int = 1,
) -> dict:
    read_tel = telemetry_reader or (lambda: read_telemetry(base_url))
    runs = []
    for rep in range(repetitions):
        if rep > 0 and cooldown_sec > 0:
            time.sleep(cooldown_sec)
        t_before = read_tel()
        res = run_single_window(duration_sec, concurrency, worker_factory(rep), jvm_proc, sidecar_proc, http_calls_per_op)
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
    catalog_products: int = 600,
    seed_orders: int = 40,
) -> tuple[dict, list[dict], list[int]]:
    st, _, _, admin_login = http_req(
        base_url, "/api/auth/login", "POST", {"email": admin_email, "password": admin_password}
    )
    if st != 200:
        raise RuntimeError(f"Seed admin login failed: {st}")
    admin_hdr = {"Authorization": f"Bearer {admin_login['accessToken']}"}

    def create_one_product(idx: int) -> int:
        st_p, _, _, prod = http_req(
            base_url,
            "/api/products",
            "POST",
            {
                "sku": f"ARCH-SKU-{idx:05d}",
                "name": f"Architecture Product {idx}",
                "description": "Benchmark catalog dataset item",
                "price": 100000 + ((idx % 500) * 1000),
                "stockQuantity": 3 if idx == catalog_products else 50000,
            },
            headers=admin_hdr,
            timeout=15.0,
        )
        if st_p != 201 or not prod:
            raise RuntimeError(f"Failed seeding product {idx}: {st_p}")
        return int(prod["id"])

    with ThreadPoolExecutor(max_workers=16) as pool:
        product_ids = sorted(pool.map(create_one_product, range(1, catalog_products + 1)))

    buyer_hdrs: list[dict] = []
    for b in range(32):
        buyer_email = f"arch-buyer-{b}-{uuid.uuid4().hex[:6]}@example.test"
        for _attempt in range(15):
            st_b, _, _, buyer_reg = http_req(
                base_url,
                "/api/auth/register",
                "POST",
                {"fullName": f"Arch Buyer {b}", "email": buyer_email, "password": "Buyer@2026!"},
            )
            if st_b == 201 and buyer_reg:
                break
            if st_b == 429:
                time.sleep(2.1)
                continue
            raise RuntimeError(f"Seed buyer register failed: {st_b}")
        else:
            raise RuntimeError("Seed buyer register exceeded rate-limit retries")
        buyer_hdrs.append({"Authorization": f"Bearer {buyer_reg['accessToken']}"})

    def create_seed_order(k: int) -> None:
        p1 = product_ids[k % len(product_ids)]
        p2 = product_ids[(k + 17) % len(product_ids)]
        items = [{"productId": p1, "quantity": 1}]
        if p2 != p1:
            items.append({"productId": p2, "quantity": 2})
        st_o, _, _, _ = http_req(
            base_url,
            "/api/orders",
            "POST",
            {
                "recipientName": f"Seed Buyer {k}",
                "recipientPhone": "0901234567",
                "shippingAddress": "144 Xuan Thuy, Hanoi",
                "items": items,
            },
            headers={**buyer_hdrs[k % len(buyer_hdrs)], "Idempotency-Key": f"seed-ord-{k}"},
        )
        if st_o != 201:
            raise RuntimeError(f"Failed seeding order {k}: {st_o}")

    for k in range(seed_orders):
        create_seed_order(k)

    return admin_hdr, buyer_hdrs, product_ids


def verify_contention_and_db_invariants(
    base_url: str,
    model_id: str,
    admin_hdr: dict,
    buyer_hdrs: list[dict],
    mysql_verifier=None,
) -> dict:
    """R05.7.4: Execute W5 contention + idempotency replay and assert stock conservation & DB invariants."""
    tag = uuid.uuid4().hex[:8].upper()
    initial_hot_stock = 10
    st_h, _, _, hot_prod = http_req(
        base_url,
        "/api/products",
        "POST",
        {
            "sku": f"HOT-{tag}",
            "name": f"Hot Contention {model_id}",
            "description": "stock=10",
            "price": 250000,
            "stockQuantity": initial_hot_stock,
        },
        headers=admin_hdr,
    )
    if st_h != 201 or not hot_prod:
        raise RuntimeError(f"Failed creating hot contention product for {model_id}: {st_h}")
    hot_product_id = int(hot_prod["id"])

    initial_idem_stock = 25
    st_i, _, _, idem_prod = http_req(
        base_url,
        "/api/products",
        "POST",
        {
            "sku": f"IDEM-{tag}",
            "name": f"Idempotency Replay {model_id}",
            "description": "stock=25",
            "price": 180000,
            "stockQuantity": initial_idem_stock,
        },
        headers=admin_hdr,
    )
    if st_i != 201 or not idem_prod:
        raise RuntimeError(f"Failed creating idempotency product for {model_id}: {st_i}")
    idem_product_id = int(idem_prod["id"])

    # 1. 40 concurrent buyers competing for initial_hot_stock = 10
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
            headers={**hdr, "Idempotency-Key": f"hot-{model_id}-{tag}-{i}"},
        )[0]

    with ThreadPoolExecutor(max_workers=40) as pool:
        statuses = list(pool.map(buy_hot, range(40)))

    # 2. 10 concurrent replays of the EXACT SAME Idempotency-Key
    replay_key = f"replay-{model_id}-{tag}"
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
                        "items": [{"productId": idem_product_id, "quantity": 1}],
                    },
                    headers={**buyer_hdrs[0], "Idempotency-Key": replay_key},
                ),
                range(10),
            )
        )

    _, _, _, hot_after = http_req(base_url, f"/api/products/{hot_product_id}")
    _, _, _, idem_after = http_req(base_url, f"/api/products/{idem_product_id}")
    def inventory_history(product_id):
        items = []
        page = 0
        while True:
            status, _, _, data = http_req(
                base_url, f"/api/admin/products/{product_id}/inventory?page={page}&size=100", headers=admin_hdr
            )
            if status != 200:
                raise RuntimeError(f"Inventory audit failed on page {page} with HTTP {status}")
            # Older reference commits returned the entire audit history as an array.
            if isinstance(data, list) and page == 0:
                return data
            items.extend(data["items"])
            if page + 1 >= data["totalPages"]:
                if len(items) != data["totalElements"]:
                    raise ValueError("Incomplete inventory audit history")
                return items
            page += 1

    hot_movements = inventory_history(hot_product_id)
    idem_movements = inventory_history(idem_product_id)

    def _mtype(entry: dict) -> str:
        return str(entry.get("type") or entry.get("movementType") or "")

    hot_sales = [m for m in (hot_movements or []) if _mtype(m) == "SALE"]
    hot_restocks = [m for m in (hot_movements or []) if _mtype(m) in ("PURCHASE", "ADJUSTMENT_IN")]
    hot_restores = [m for m in (hot_movements or []) if _mtype(m) == "SALE_REVERSAL"]

    purchased_qty = sum(-int(m["quantityChange"]) for m in hot_sales)
    valid_restock_qty = sum(int(m["quantityChange"]) for m in hot_restocks)
    valid_restored_qty = sum(int(m["quantityChange"]) for m in hot_restores)
    final_hot_stock = int(hot_after["stockQuantity"])
    expected_final_stock = initial_hot_stock + valid_restock_qty - purchased_qty + valid_restored_qty
    stock_conservation_ok = (expected_final_stock == final_hot_stock) and (final_hot_stock == 0)

    idem_sales = [m for m in (idem_movements or []) if _mtype(m) == "SALE"]
    idem_final_stock = int(idem_after["stockQuantity"])
    idem_stock_deducted = initial_idem_stock - idem_final_stock

    replay_201_count = sum(1 for r in replays if r[0] == 201)
    replay_ids = {int(r[3]["id"]) for r in replays if r[0] == 201 and r[3]}
    replay_order_id = next(iter(replay_ids)) if len(replay_ids) == 1 else None
    http_500_count = sum(1 for s in statuses if s >= 500 or s == 0) + sum(1 for r in replays if r[0] >= 500 or r[0] == 0)

    oversell_count = 0 if (final_hot_stock >= 0 and statuses.count(201) == 10 and purchased_qty == 10) else 1
    duplicate_order_count = 0 if (len(replay_ids) == 1 and idem_stock_deducted == 1 and len(idem_sales) == 1) else max(1, len(replay_ids) - 1)

    db_checks = {
        "verification_source": "API_AND_AUDIT_MOVEMENTS",
        "db_hot_orders": len(hot_sales),
        "db_hot_sold_quantity": purchased_qty,
        "db_hot_sale_movements": len(hot_sales),
        "db_orphan_order_items": None,
        "db_negative_stock_products": None,
        "db_duplicate_order_codes": None,
        "db_idempotency_rows_for_key": None,
        "db_idempotency_matches_order_id": None,
        "db_idem_sold_quantity": idem_stock_deducted,
    }

    if mysql_verifier is not None:
        sql = (
            "SELECT "
            f"(SELECT COUNT(DISTINCT order_id) FROM order_items WHERE product_id={hot_product_id}), "
            f"(SELECT COALESCE(SUM(quantity), 0) FROM order_items WHERE product_id={hot_product_id}), "
            f"(SELECT COUNT(*) FROM inventory_movements WHERE product_id={hot_product_id} AND movement_type='SALE'), "
            "(SELECT COUNT(*) FROM order_items oi LEFT JOIN orders o ON o.id=oi.order_id WHERE o.id IS NULL), "
            "(SELECT COUNT(*) FROM products WHERE stock_quantity < 0), "
            "(SELECT COUNT(*) - COUNT(DISTINCT order_code) FROM orders), "
            f"(SELECT COUNT(*) FROM order_idempotency WHERE request_key='{replay_key}'), "
            f"(SELECT COALESCE(MAX(order_id), 0) FROM order_idempotency WHERE request_key='{replay_key}'), "
            f"(SELECT COALESCE(SUM(quantity), 0) FROM order_items WHERE product_id={idem_product_id})"
        )
        cols = mysql_verifier(sql).split("\t")
        db_hot_orders = int(cols[0])
        db_hot_qty = int(cols[1])
        db_hot_mov = int(cols[2])
        db_orphans = int(cols[3])
        db_neg_stock = int(cols[4])
        db_dup_codes = int(cols[5])
        db_idem_rows = int(cols[6])
        db_idem_ord_id = int(cols[7])
        db_idem_qty = int(cols[8])
        db_checks = {
            "verification_source": "DIRECT_MYSQL_PRIMARY_SQL",
            "db_hot_orders": db_hot_orders,
            "db_hot_sold_quantity": db_hot_qty,
            "db_hot_sale_movements": db_hot_mov,
            "db_orphan_order_items": db_orphans,
            "db_negative_stock_products": db_neg_stock,
            "db_duplicate_order_codes": db_dup_codes,
            "db_idempotency_rows_for_key": db_idem_rows,
            "db_idempotency_matches_order_id": (replay_order_id is not None and db_idem_ord_id == replay_order_id),
            "db_idem_sold_quantity": db_idem_qty,
        }
        if db_hot_orders != 10 or db_hot_qty != 10 or db_hot_mov != 10 or db_neg_stock != 0:
            oversell_count = 1
        if db_idem_rows != 1 or db_idem_qty != 1 or db_dup_codes != 0 or not db_checks["db_idempotency_matches_order_id"]:
            duplicate_order_count = max(1, duplicate_order_count)

    all_invariants_ok = (
        oversell_count == 0
        and duplicate_order_count == 0
        and stock_conservation_ok
        and replay_201_count == 10
        and http_500_count == 0
        and (db_checks["db_orphan_order_items"] in (None, 0))
    )

    return {
        "hot_initial_stock": initial_hot_stock,
        "hot_10_stock_orders_201": statuses.count(201),
        "hot_10_stock_rejected_409": statuses.count(409),
        "hot_purchased_quantity": purchased_qty,
        "final_hot_stock": final_hot_stock,
        "stock_conservation_invariant_ok": stock_conservation_ok,
        "idempotency_parallel_replays_201": replay_201_count,
        "idempotency_stock_deducted": idem_stock_deducted,
        "http_500_or_transport_error_count": http_500_count,
        "oversell_count": oversell_count,
        "duplicate_order_count": duplicate_order_count,
        "all_invariants_passed": all_invariants_ok,
        "database_verification": db_checks,
    }


def evaluate_model_workloads(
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
    catalog_products: int,
    warmup_sec: float,
    duration_sec: float,
    repetitions: int,
    cooldown_sec: float,
    telemetry_reader,
    jvm_proc: psutil.Process | None = None,
    sidecar_proc: psutil.Process | None = None,
    docker_collector: ComposeResourceCollector | None = None,
    mysql_verifier=None,
    sidecar_samples: int | None = None,
) -> dict:
    # Deep page index (> 9 so it always bypasses InMemoryProductCache, and near tail of catalog so OFFSET is large!)
    max_page = max(12, (catalog_products // 20) - 1)
    deep_base_page = max(10, max_page - 3)

    # Symmetric JIT & connection pool warm-up across cached, deep-OFFSET SQL, and W3 paths
    half_warm = max(1.0, warmup_sec / 2.0)
    run_single_window(half_warm, 16, lambda _t, s: http_req(base_url, f"/api/products?page={s % 2}&size=20")[:2], None)
    run_single_window(half_warm, 16, lambda _t, s: http_req(base_url, f"/api/products?page={deep_base_page + (s % 3)}&size=20")[:2], None)
    if use_bff_for_w3:
        run_single_window(min(2.0, half_warm), 8, lambda _t, _s: http_req(base_url, "/bff/admin/overview", headers=admin_hdr)[:2], None)

    if docker_collector is not None:
        docker_collector.start()

    try:
        workloads = {}
        workloads["W1_catalog_cached_page0"] = run_repeated_workload(
            base_url,
            repetitions,
            duration_sec,
            32,
            lambda _rep: (lambda _t, _s: http_req(base_url, "/api/products?page=0&size=20")[:2]),
            jvm_proc,
            sidecar_proc,
            telemetry_reader=telemetry_reader,
            cooldown_sec=cooldown_sec,
            http_calls_per_op=1,
        )

        workloads["W2_deep_page_uncached_read"] = run_repeated_workload(
            base_url,
            repetitions,
            duration_sec,
            32,
            lambda _rep: (lambda _t, s: http_req(base_url, f"/api/products?page={deep_base_page + (s % 3)}&size=20")[:2]),
            jvm_proc,
            sidecar_proc,
            telemetry_reader=telemetry_reader,
            cooldown_sec=cooldown_sec,
            http_calls_per_op=1,
        )
        workloads["W2_deep_page_uncached_read"]["deep_page_range"] = f"{deep_base_page}..{deep_base_page + 2} (OFFSET {deep_base_page * 20}..{(deep_base_page + 2) * 20})"

        if use_bff_for_w3:
            w3_http_calls = 1

            def make_admin_worker(_rep: int):
                def admin_bff_worker(_t: int, _s: int):
                    st, ms, _, body = http_req(base_url, "/bff/admin/overview", headers=admin_hdr)
                    ok = 200 if (st == 200 and isinstance(body, dict) and body.get("degraded") is False) else 500
                    return ok, ms
                return admin_bff_worker
        else:
            w3_http_calls = 3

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
            jvm_proc,
            sidecar_proc,
            telemetry_reader=telemetry_reader,
            cooldown_sec=cooldown_sec,
            http_calls_per_op=w3_http_calls,
        )

        usable_span = min(len(product_ids), max(200, len(product_ids) - 5))

        def make_mixed_worker(rep: int):
            def mixed_worker(tid: int, seq: int):
                if (tid + seq) % 7 == 0:
                    pid = product_ids[(tid * 13 + seq) % usable_span]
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
                    return http_req(base_url, f"/api/products?page={deep_base_page}&size=20")[:2]
                return http_req(base_url, "/api/products?page=0&size=20")[:2]
            return mixed_worker

        workloads["W4_mixed_85read_15write"] = run_repeated_workload(
            base_url,
            repetitions,
            duration_sec,
            32,
            make_mixed_worker,
            jvm_proc,
            sidecar_proc,
            telemetry_reader=telemetry_reader,
            cooldown_sec=cooldown_sec,
            http_calls_per_op=1,
        )
    finally:
        docker_resources = docker_collector.stop_and_summarize() if docker_collector is not None else None

    correctness = verify_contention_and_db_invariants(
        base_url,
        model_id,
        admin_hdr,
        buyer_hdrs,
        mysql_verifier=mysql_verifier,
    )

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
        "docker_resources": docker_resources,
        "correctness": correctness,
        "sidecar_samples_collected": sidecar_samples,
    }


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
    catalog_products: int,
    seed_orders: int,
    warmup_sec: float,
    duration_sec: float,
    repetitions: int,
    cooldown_sec: float,
) -> dict:
    port = find_free_port()
    base_url = f"http://127.0.0.1:{port}"
    db_tag = f"{model_id.lower().replace('-', '_')}_{uuid.uuid4().hex[:6]}"
    primary_url = f"jdbc:h2:mem:{db_tag}_primary;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=10000"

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
        admin_hdr, buyer_hdrs, product_ids = seed_dataset(
            base_url, "admin@example.com", "Admin@123", catalog_products=catalog_products, seed_orders=seed_orders
        )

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

        result = evaluate_model_workloads(
            base_url=base_url,
            model_id=model_id,
            label=label,
            status_tag="MEASURED_H2_JVM_SIMULATION",
            primary_pool_size=primary_pool_size,
            replica_pool_size=replica_pool_size,
            use_bff_for_w3=False,
            admin_hdr=admin_hdr,
            buyer_hdrs=buyer_hdrs,
            product_ids=product_ids,
            catalog_products=catalog_products,
            warmup_sec=warmup_sec,
            duration_sec=duration_sec,
            repetitions=repetitions,
            cooldown_sec=cooldown_sec,
            telemetry_reader=lambda: read_telemetry(base_url),
            jvm_proc=ps_proc,
            sidecar_proc=sidecar_ps,
        )
        if with_sidecar and sidecar_tmp and Path(sidecar_tmp.name).exists():
            result["sidecar_samples_collected"] = len(Path(sidecar_tmp.name).read_text(encoding="utf-8").splitlines())
        return result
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


def run_docker_single_db_models(
    selected: set[str],
    catalog_products: int,
    seed_orders: int,
    warmup_sec: float,
    duration_sec: float,
    repetitions: int,
    cooldown_sec: float,
) -> dict[str, dict]:
    needed = {"ARCH-1-MYSQL-DIRECT", "ARCH-2-DOCKER-GATEWAY", "ARCH-3-DOCKER-BFF"} & selected
    if not needed:
        return {}

    project = "store-bench-gw"
    compose_files = ["compose.yaml", "compose.debug.yaml"]
    api_direct_port = 18094
    gw_port = 18095
    mysql_port = 13315
    direct_url = f"http://127.0.0.1:{api_direct_port}"
    gw_url = f"http://127.0.0.1:{gw_port}"
    admin_email = "bench-gw-admin@example.test"
    admin_pw = "Bench@GwAdmin2026!"
    logical_cpus = max(1, psutil.cpu_count(logical=True) or 1)
    runtime_img = (
        "eclipse-temurin:21-jre-alpine"
        if docker_image_exists("eclipse-temurin:21-jre-alpine")
        else "single-store-team-api:latest"
    )
    tmp_env = Path(tempfile.NamedTemporaryFile(prefix="bench-gw-", suffix=".env", delete=False).name)
    tmp_env.write_text("", encoding="utf-8")
    env = {
        **os.environ,
        "COMPOSE_PROJECT_NAME": project,
        "APP_BUILD_STAGE": "prebuilt-jar",
        "RUNTIME_BASE_IMAGE": runtime_img,
        "EDGE_SUBNET": "172.29.244.0/28",
        "GATEKEEPER_IPV4": "172.29.244.10",
        "API_HOST_PORT": str(api_direct_port),
        "FRONTEND_HOST_PORT": "13005",
        "MYSQL_HOST_PORT": str(mysql_port),
        "GATEWAY_HOST_PORT": str(gw_port),
        "CORS_ALLOWED_ORIGINS": f"http://localhost:{gw_port},http://127.0.0.1:{gw_port}",
        "DB_POOL_MAX_SIZE": str(TOTAL_CONNECTION_BUDGET),
        "MYSQL_USER": "bench_gw_user",
        "MYSQL_PASSWORD": "BenchGwPassword_2026_Safe!",
        "MYSQL_ROOT_PASSWORD": "BenchGwRootPassword_2026_Safe!",
        "JWT_SECRET": "QmVuY2hHd0p3dFNlY3JldEZvclN0b3JlS3RwbTIwMjZTYWZlS2V5Rm9yQmVuY2htYXJrMTIzNDU2",
        "BOOTSTRAP_ADMIN_EMAIL": admin_email,
        "BOOTSTRAP_ADMIN_PASSWORD": admin_pw,
    }
    base_cmd = ["docker", "compose", "--env-file", str(tmp_env), "--project-name", project, "-f", "compose.yaml", "-f", "compose.debug.yaml"]
    up_cmd = [*base_cmd, "up", "--build", "--pull", "never", "-d", "--wait", "--wait-timeout", "300"]
    down_cmd = [*base_cmd, "down", "--volumes", "--remove-orphans"]
    enabled_components = {"api", "mysql_primary", "gateway", "frontend"}

    results: dict[str, dict] = {}
    try:
        compose_up_with_retry(up_cmd, down_cmd, env)
        # Seed via direct API port so setup is fast and leaves Gatekeeper token bucket completely untouched
        admin_hdr, buyer_hdrs, product_ids = seed_dataset(
            direct_url, admin_email, admin_pw, catalog_products=catalog_products, seed_orders=seed_orders
        )
        tel_reader = lambda: read_docker_telemetry(project, compose_files, env, tmp_env)
        mysql_verifier = lambda sql: docker_mysql_scalar(project, compose_files, env, tmp_env, sql)

        if "ARCH-1-MYSQL-DIRECT" in needed:
            results["ARCH-1-MYSQL-DIRECT"] = evaluate_model_workloads(
                base_url=direct_url,
                model_id="ARCH-1-MYSQL-DIRECT",
                label="MySQL 8.4 Single-DB Direct API Baseline, No Gateway/BFF (Pool=20, W3=3-API)",
                status_tag="MEASURED_DOCKER_MYSQL_INTEGRATED",
                primary_pool_size=TOTAL_CONNECTION_BUDGET,
                replica_pool_size=0,
                use_bff_for_w3=False,
                admin_hdr=admin_hdr,
                buyer_hdrs=buyer_hdrs,
                product_ids=product_ids,
                catalog_products=catalog_products,
                warmup_sec=warmup_sec,
                duration_sec=duration_sec,
                repetitions=repetitions,
                cooldown_sec=cooldown_sec,
                telemetry_reader=tel_reader,
                docker_collector=ComposeResourceCollector(project, logical_cpus, enabled_components, 1.0),
                mysql_verifier=mysql_verifier,
            )

        if "ARCH-2-DOCKER-GATEWAY" in needed:
            results["ARCH-2-DOCKER-GATEWAY"] = evaluate_model_workloads(
                base_url=gw_url,
                model_id="ARCH-2-DOCKER-GATEWAY",
                label="MySQL 8.4 Single-DB + Nginx Gatekeeper & API Gateway (Pool=20, W3=3-API)",
                status_tag="MEASURED_DOCKER_MYSQL_INTEGRATED",
                primary_pool_size=TOTAL_CONNECTION_BUDGET,
                replica_pool_size=0,
                use_bff_for_w3=False,
                admin_hdr=admin_hdr,
                buyer_hdrs=buyer_hdrs,
                product_ids=product_ids,
                catalog_products=catalog_products,
                warmup_sec=warmup_sec,
                duration_sec=duration_sec,
                repetitions=repetitions,
                cooldown_sec=cooldown_sec,
                telemetry_reader=tel_reader,
                docker_collector=ComposeResourceCollector(project, logical_cpus, enabled_components, 1.0),
                mysql_verifier=mysql_verifier,
            )

        if "ARCH-3-DOCKER-BFF" in needed:
            results["ARCH-3-DOCKER-BFF"] = evaluate_model_workloads(
                base_url=gw_url,
                model_id="ARCH-3-DOCKER-BFF",
                label="ARCH-2 + Next.js Customer & Admin BFF (Pool=20, W3=1-BFF)",
                status_tag="MEASURED_DOCKER_MYSQL_INTEGRATED",
                primary_pool_size=TOTAL_CONNECTION_BUDGET,
                replica_pool_size=0,
                use_bff_for_w3=True,
                admin_hdr=admin_hdr,
                buyer_hdrs=buyer_hdrs,
                product_ids=product_ids,
                catalog_products=catalog_products,
                warmup_sec=warmup_sec,
                duration_sec=duration_sec,
                repetitions=repetitions,
                cooldown_sec=cooldown_sec,
                telemetry_reader=tel_reader,
                docker_collector=ComposeResourceCollector(project, logical_cpus, enabled_components, 1.0),
                mysql_verifier=mysql_verifier,
            )
        return results
    finally:
        subprocess.run(down_cmd, cwd=REPO, env=env, check=False)
        tmp_env.unlink(missing_ok=True)


def run_docker_cluster_models(
    selected: set[str],
    catalog_products: int,
    seed_orders: int,
    warmup_sec: float,
    duration_sec: float,
    repetitions: int,
    cooldown_sec: float,
) -> dict[str, dict]:
    needed = {"ARCH-4-MYSQL-INTEGRATED", "ARCH-5-MYSQL-INTEGRATED"} & selected
    if not needed:
        return {}

    project = "store-bench-cluster"
    compose_files = ["compose.yaml", "compose.cluster.yaml"]
    port = 18096
    base_url = f"http://127.0.0.1:{port}"
    admin_email = "bench-cl-admin@example.test"
    admin_pw = "Bench@ClAdmin2026!"
    half_pool = TOTAL_CONNECTION_BUDGET // 2
    logical_cpus = max(1, psutil.cpu_count(logical=True) or 1)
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
    tmp_env = Path(tempfile.NamedTemporaryFile(prefix="bench-cl-", suffix=".env", delete=False).name)
    tmp_env.write_text("", encoding="utf-8")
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
    base_cmd = ["docker", "compose", "--env-file", str(tmp_env), "--project-name", project, "-f", "compose.yaml", "-f", "compose.cluster.yaml"]
    up_cmd = [*base_cmd, "up", "--build", "--pull", "never", "-d", "--wait", "--wait-timeout", "300"]
    down_cmd = [*base_cmd, "down", "--volumes", "--remove-orphans"]
    enabled_components = {"api", "mysql_primary", "mysql_replica", "gateway", "frontend", "sidecar"}

    results: dict[str, dict] = {}
    try:
        compose_up_with_retry(up_cmd, down_cmd, env)
        tel_reader = lambda: read_docker_telemetry(project, compose_files, env, tmp_env)
        mysql_verifier = lambda sql: docker_mysql_scalar(project, compose_files, env, tmp_env, sql)

        deadline = time.time() + 30
        while time.time() < deadline:
            if tel_reader().get("replicaHealthy") is True:
                break
            time.sleep(0.5)
        else:
            raise RuntimeError("store-bench-cluster ReplicaHealthMonitor did not report replicaHealthy=True within 30s")

        admin_hdr, buyer_hdrs, product_ids = seed_dataset(
            base_url, admin_email, admin_pw, catalog_products=catalog_products, seed_orders=seed_orders
        )
        # Wait until mysql-replica catches up all seeded catalog products via GTID
        rep_sync_cmd = [
            *base_cmd, "exec", "-T", "mysql-replica", "sh", "-c",
            'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=tcp -h127.0.0.1 -uroot -N single_store_team -e "SELECT COUNT(*) FROM products"',
        ]
        sync_deadline = time.time() + 30
        while time.time() < sync_deadline:
            cnt_proc = subprocess.run(rep_sync_cmd, cwd=REPO, env=env, capture_output=True, text=True, check=False)
            if cnt_proc.returncode == 0 and cnt_proc.stdout.strip().isdigit() and int(cnt_proc.stdout.strip()) >= catalog_products:
                break
            time.sleep(0.5)

        if "ARCH-4-MYSQL-INTEGRATED" in needed:
            subprocess.run([*base_cmd, "stop", "telemetry-sidecar"], cwd=REPO, env=env, check=True)
            results["ARCH-4-MYSQL-INTEGRATED"] = evaluate_model_workloads(
                base_url=base_url,
                model_id="ARCH-4-MYSQL-INTEGRATED",
                label=f"Full Stack + MySQL 8.4 GTID Primary-Replica Cluster (Pool={half_pool}+{half_pool}, Sidecar OFF)",
                status_tag="MEASURED_DOCKER_MYSQL_INTEGRATED",
                primary_pool_size=half_pool,
                replica_pool_size=half_pool,
                use_bff_for_w3=True,
                admin_hdr=admin_hdr,
                buyer_hdrs=buyer_hdrs,
                product_ids=product_ids,
                catalog_products=catalog_products,
                warmup_sec=warmup_sec,
                duration_sec=duration_sec,
                repetitions=repetitions,
                cooldown_sec=cooldown_sec,
                telemetry_reader=tel_reader,
                docker_collector=ComposeResourceCollector(project, logical_cpus, enabled_components, 1.0),
                mysql_verifier=mysql_verifier,
            )

        if "ARCH-5-MYSQL-INTEGRATED" in needed:
            subprocess.run([*base_cmd, "start", "telemetry-sidecar"], cwd=REPO, env=env, check=True)
            arch5 = evaluate_model_workloads(
                base_url=base_url,
                model_id="ARCH-5-MYSQL-INTEGRATED",
                label=f"Full Stack + MySQL 8.4 GTID Cluster + Telemetry Sidecar (Pool={half_pool}+{half_pool}, Sidecar ON)",
                status_tag="MEASURED_DOCKER_MYSQL_INTEGRATED",
                primary_pool_size=half_pool,
                replica_pool_size=half_pool,
                use_bff_for_w3=True,
                admin_hdr=admin_hdr,
                buyer_hdrs=buyer_hdrs,
                product_ids=product_ids,
                catalog_products=catalog_products,
                warmup_sec=warmup_sec,
                duration_sec=duration_sec,
                repetitions=repetitions,
                cooldown_sec=cooldown_sec,
                telemetry_reader=tel_reader,
                docker_collector=ComposeResourceCollector(project, logical_cpus, enabled_components, 1.0),
                mysql_verifier=mysql_verifier,
            )
            wc_proc = subprocess.run(
                [*base_cmd, "exec", "-T", "telemetry-sidecar", "sh", "-c", "wc -l < /tmp/api-telemetry.jsonl"],
                cwd=REPO,
                env=env,
                capture_output=True,
                text=True,
                check=False,
            )
            arch5["sidecar_samples_collected"] = (
                int(wc_proc.stdout.strip()) if wc_proc.returncode == 0 and wc_proc.stdout.strip().isdigit() else None
            )
            results["ARCH-5-MYSQL-INTEGRATED"] = arch5
        return results
    finally:
        subprocess.run(down_cmd, cwd=REPO, env=env, check=False)
        tmp_env.unlink(missing_ok=True)


def _fmt_num(val, suffix: str = "") -> str:
    return f"{val}{suffix}" if val is not None else "N/A"


def write_markdown_report(report: dict, out_md: Path) -> None:
    prov = report["provenance"]
    env = report["environment"]
    cfg = report["methodology"]
    tier = cfg.get("benchmark_tier", "QUICK_REGRESSION_SMOKE")
    clean_str = "CLEAN" if prov["working_tree_clean"] else f"DIRTY (diff_sha256={prov['diff_sha256']})"
    lines = [
        f"# Báo cáo Thực nghiệm Các Mô hình Kiến trúc (ARCH-0 → ARCH-5) [{tier}]",
        "",
        f"- **Thời điểm chạy (UTC)**: `{report['timestamp_utc']}`",
        f"- **Chế độ thực nghiệm**: `{tier}` (Warm-up `{cfg.get('warmup_sec', cfg.get('symmetric_jit_warmup_sec', 2.5))}s` | Đo `{cfg['repetitions']}` lần × `{cfg['duration_sec_per_repetition']}s` | Cooldown `{cfg.get('cooldown_sec', 0)}s`)",
        f"- **Full Commit SHA**: `{prov['full_commit_sha']}` (`{clean_str}`)",
        f"- **Artifact JAR**: `{prov['artifact_jar']}` (`sha256={prov['artifact_jar_sha256']}`)",
        f"- **Môi trường thực thi**: `{env['os']}` | CPU `{env['logical_cpus']}` luồng | RAM `{env['ram_gib']} GiB` | `{env['java']}`",
        f"- **Cấu hình công bằng**: JVM `{cfg['jvm_heap']}` | Tổng ngân sách kết nối HikariCP cố định = `{cfg['total_connection_budget']}` (Single-Pool `20` vs Dual-Pool `10 Primary + 10 Replica`) | Dataset `{cfg['seeded_products']}` sản phẩm, `{cfg['seeded_customers']}` khách hàng, `{cfg.get('seeded_orders', 40)}` đơn hàng lịch sử",
        f"- **Ghi chú trung thực**: `{env['disclosure']}`",
        "",
        "## 1. Bảng So sánh Hiệu năng Median Steady-State, Phân tán & Đúng đắn Dữ liệu",
        "",
        "| Mô hình | Trạng thái | W1 Catalog Cached (Median RPS ± SD / P95 ms) | W2 Deep-Page Uncached (Median RPS ± SD / P95 ms) | W2 SQL (Primary / Replica) | W3 Admin Overview (Ops/s [HTTP RPS] / P95 ms) | W4 Mixed 85/15 (Median RPS ± SD / Orders 201) | Oversell / Duplicate |",
        "|---|---|---:|---:|---:|---:|---:|---:|",
    ]
    docker_resource_rows: list[str] = []
    for m in report["models"]:
        if m["status"].startswith("NOT_VERIFIED"):
            lines.append(f"| **{m['model']}** ({m['label']}) | `{m['status']}` | - | - | - | - | - | - |")
            continue
        w1 = m["workloads"]["W1_catalog_cached_page0"]
        w2 = m["workloads"]["W2_deep_page_uncached_read"]
        w3 = m["workloads"]["W3_admin_overview_experience"]
        w4 = m["workloads"]["W4_mixed_85read_15write"]
        c = m["correctness"]
        w3_ops = w3.get("business_ops_per_sec", w3["rps"])
        w3_http = w3.get("http_rps", w3["rps"])
        w3_cell = f"{w3_ops} [{w3_http}] / {w3['p95_ms']}" if w3_http != w3_ops else f"{w3_ops} / {w3['p95_ms']}"
        lines.append(
            f"| **{m['model']}** ({m['label']}) | `{m['status']}` | "
            f"{w1['rps']} ± {w1.get('rps_stdev', 0.0)} / {w1['p95_ms']} | "
            f"{w2['rps']} ± {w2.get('rps_stdev', 0.0)} / {w2['p95_ms']} | "
            f"{w2['primary_sql_delta']} / {w2['replica_sql_delta']} | "
            f"{w3_cell} | "
            f"{w4['rps']} ± {w4.get('rps_stdev', 0.0)} / {w4.get('successful_order_201_count', 0)} | "
            f"{c['oversell_count']} / {c['duplicate_order_count']} |"
        )

        dr = m.get("docker_resources")
        if isinstance(dr, dict) and dr.get("container_resources"):
            cr = dr["container_resources"]
            tot = dr.get("total_resources") or {}

            def comp_str(name: str) -> str:
                entry = cr.get(name) or {}
                st_m = entry.get("measurement_status")
                if st_m != "MEASURED":
                    return st_m or "N/A"
                return f"{_fmt_num(entry.get('cpu_avg_pct'), '%')} / {_fmt_num(entry.get('memory_peak_mib'), ' MiB')}"

            docker_resource_rows.append(
                f"| **{m['model']}** | `{dr.get('resource_measurement_status')}` (`n={dr.get('sample_count')}`) | "
                f"{comp_str('api')} | {comp_str('mysql_primary')} | {comp_str('mysql_replica')} | "
                f"{comp_str('gateway')} | {comp_str('frontend')} | {comp_str('sidecar')} | "
                f"{_fmt_num(tot.get('cpu_avg_pct'), '%')} (norm {_fmt_num(tot.get('cpu_host_normalized_avg_pct'), '%')}) / "
                f"**{_fmt_num(tot.get('memory_peak_mib'), ' MiB')}** |"
            )

    if docker_resource_rows:
        lines.extend([
            "",
            "## 2. Chi phí Tài nguyên Container Docker (CPU Avg Docker % / RAM Peak MiB — `R04`)",
            "",
            "> Quy ước: CPU mỗi container theo chuẩn Docker (`100% = 1 logical core`; có thể vượt `100%` khi dùng đa nhân). `Total Simultaneous RAM Peak` tính từ tổng bộ nhớ tại **cùng thời điểm mẫu**, không cộng các đỉnh rời rạc.",
            "",
            "| Mô hình | Trạng thái đo | API (CPU / Peak RAM) | MySQL Primary | MySQL Replica | Gateway (Nginx) | Frontend / BFF | Sidecar | Tổng Hệ thống (CPU Avg / Simultaneous Peak RAM) |",
            "|---|---|---:|---:|---:|---:|---:|---:|---:|",
            *docker_resource_rows,
        ])

    lines.append("")
    out_md.write_text("\n".join(lines), encoding="utf-8")


def main() -> None:
    parser = argparse.ArgumentParser(description="Run ARCH-0..ARCH-5 reproducible architecture benchmarks (F10, H10, R04, R05).")
    parser.add_argument("--mode", choices=("quick", "full"), default="quick", help="Preset tier: 'quick' (regression smoke) or 'full' (sustained-load 30s warmup + 60s x 3)")
    parser.add_argument("--warmup-sec", type=float, default=None, help="Override warm-up duration in seconds")
    parser.add_argument("--duration-sec", type=float, default=None, help="Override steady-state duration per repetition in seconds")
    parser.add_argument("--repetitions", type=int, default=None, help="Override number of repetitions per workload")
    parser.add_argument("--cooldown-sec", type=float, default=None, help="Override cooldown between repetitions in seconds")
    parser.add_argument("--catalog-products", type=int, default=None, help="Override seeded catalog product count")
    parser.add_argument("--seed-orders", type=int, default=None, help="Override seeded historical order count")
    parser.add_argument("--models", type=str, default=None, help="Optional comma-separated subset of model IDs to run")
    parser.add_argument("--output-stem", type=str, default=None, help="Optional output filename stem in performance/results/arch_models/")
    parser.add_argument("--skip-package", action="store_true", help="Reuse existing target/*.jar if already built")
    parser.add_argument("--skip-docker", action="store_true", help="Skip live Docker/MySQL integrated models even if Docker is active")
    args = parser.parse_args()

    preset = MODE_PRESETS[args.mode]
    warmup_sec = args.warmup_sec if args.warmup_sec is not None else preset["warmup_sec"]
    duration_sec = args.duration_sec if args.duration_sec is not None else preset["duration_sec"]
    repetitions = args.repetitions if args.repetitions is not None else preset["repetitions"]
    cooldown_sec = args.cooldown_sec if args.cooldown_sec is not None else preset["cooldown_sec"]
    catalog_products = args.catalog_products if args.catalog_products is not None else preset["catalog_products"]
    seed_orders = args.seed_orders if args.seed_orders is not None else preset["seed_orders"]
    tier_label = (
        "FULL_SUSTAINED_LOAD"
        if (args.mode == "full" and duration_sec >= 30.0 and warmup_sec >= 15.0)
        else ("CUSTOM_EXTENDED_LOAD" if duration_sec >= 10.0 else "QUICK_REGRESSION_SMOKE")
    )

    selected = set(ALL_MODEL_IDS)
    if args.models:
        requested = {m.strip() for m in args.models.split(",") if m.strip()}
        unknown = requested - set(ALL_MODEL_IDS)
        if unknown:
            raise ValueError(f"Unknown model IDs: {sorted(unknown)}. Valid: {ALL_MODEL_IDS}")
        selected = requested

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

    results_by_id: dict[str, dict] = {}
    if "ARCH-0-H2-SINGLE" in selected:
        results_by_id["ARCH-0-H2-SINGLE"] = run_jvm_model(
            jar_path, "ARCH-0-H2-SINGLE", "Single-DB Baseline, Cache OFF (Pool=20)",
            False, False, False, catalog_products, seed_orders, warmup_sec, duration_sec, repetitions, cooldown_sec
        )
    if "ARCH-1-H2-CACHED" in selected:
        results_by_id["ARCH-1-H2-CACHED"] = run_jvm_model(
            jar_path, "ARCH-1-H2-CACHED", "Single-DB Optimized, Cache ON + Batch Read (Pool=20)",
            True, False, False, catalog_products, seed_orders, warmup_sec, duration_sec, repetitions, cooldown_sec
        )
    if "ARCH-4-H2-SIMULATION" in selected:
        results_by_id["ARCH-4-H2-SIMULATION"] = run_jvm_model(
            jar_path, "ARCH-4-H2-SIMULATION", "Dual-Pool Read/Write Routing Simulation on H2 (Pool=10+10)",
            True, True, False, catalog_products, seed_orders, warmup_sec, duration_sec, repetitions, cooldown_sec
        )
    if "ARCH-5-H2-SIMULATION" in selected:
        results_by_id["ARCH-5-H2-SIMULATION"] = run_jvm_model(
            jar_path, "ARCH-5-H2-SIMULATION", "ARCH-4 Simulation + Active Python Telemetry Sidecar (Pool=10+10)",
            True, True, True, catalog_products, seed_orders, warmup_sec, duration_sec, repetitions, cooldown_sec
        )

    if docker_active:
        results_by_id.update(
            run_docker_single_db_models(selected, catalog_products, seed_orders, warmup_sec, duration_sec, repetitions, cooldown_sec)
        )
        results_by_id.update(
            run_docker_cluster_models(selected, catalog_products, seed_orders, warmup_sec, duration_sec, repetitions, cooldown_sec)
        )
    else:
        for mid, lbl in (
            ("ARCH-1-MYSQL-DIRECT", "MySQL 8.4 Single-DB Direct API Baseline, No Gateway/BFF (Pool=20)"),
            ("ARCH-2-DOCKER-GATEWAY", "MySQL 8.4 Single-DB + Nginx Gatekeeper & API Gateway (Pool=20)"),
            ("ARCH-3-DOCKER-BFF", "ARCH-2 + Next.js Customer & Admin BFF (Pool=20)"),
            ("ARCH-4-MYSQL-INTEGRATED", "Full Stack + MySQL 8.4 GTID Primary-Replica Cluster (Pool=10+10)"),
            ("ARCH-5-MYSQL-INTEGRATED", "Full Stack + MySQL 8.4 GTID Cluster + Telemetry Sidecar (Pool=10+10)"),
        ):
            if mid in selected:
                results_by_id[mid] = {"model": mid, "label": lbl, "status": "NOT_VERIFIED_DOCKER_INACTIVE"}

    ordered_models = [results_by_id[mid] for mid in ALL_MODEL_IDS if mid in results_by_id]
    deep_base = max(10, max(12, (catalog_products // 20) - 1) - 3)

    report = {
        "timestamp_utc": datetime.now(timezone.utc).isoformat(),
        "provenance": provenance,
        "methodology": {
            "mode": args.mode,
            "benchmark_tier": tier_label,
            "jvm_heap": "-Xms512m -Xmx1024m",
            "total_connection_budget": TOTAL_CONNECTION_BUDGET,
            "seeded_products": catalog_products,
            "seeded_customers": 32,
            "seeded_orders": seed_orders,
            "warmup_sec": warmup_sec,
            "cooldown_sec": cooldown_sec,
            "repetitions": repetitions,
            "duration_sec_per_repetition": duration_sec,
            "workload_distribution": {
                "W1_catalog_cached_page0": "100% GET /api/products?page=0&size=20 (32 threads, cache hit path)",
                "W2_deep_page_uncached_read": f"100% GET /api/products?page={deep_base}..{deep_base + 2}&size=20 (32 threads, OFFSET {deep_base * 20}..{(deep_base + 2) * 20}, cache bypass -> SQL Primary vs Replica)",
                "W3_admin_overview_experience": "Business operations/s: 3 sequential REST calls (ARCH-0..2) vs 1 /bff/admin/overview call (ARCH-3..5) at 16 threads",
                "W4_mixed_85read_15write": f"~85.7% catalog reads (2/3 cached page 0, 1/3 uncached page {deep_base}) + ~14.3% idempotent POST /api/orders (32 threads)",
                "W5_contention_correctness": "40 concurrent buyers competing for dedicated stock=10 SKU + 10 parallel replays of same Idempotency-Key + SQL/audit conservation invariants",
            },
        },
        "environment": {
            "os": f"{platform.system()} {platform.release()}",
            "logical_cpus": psutil.cpu_count(logical=True),
            "ram_gib": round(psutil.virtual_memory().total / (1024**3), 2),
            "java": java_version(),
            "mysql": mysql_client_version(),
            "kaggle": Path("/kaggle/working").is_dir(),
            "kaggle_status": "MEASURED_ON_KAGGLE" if Path("/kaggle/working").is_dir() else "KAGGLE_NOT_VERIFIED_IN_LOCAL_SESSION",
            "disclosure": (
                f"Benchmark tier={tier_label}. *-H2-SIMULATION models run in-process H2 MySQL-mode on the Windows host (fixed 20-connection budget) "
                "and must not be compared directly to MySQL disk durability. To isolate each architectural layer fairly on real MySQL 8.4, "
                "ARCH-1-MYSQL-DIRECT (direct API) vs ARCH-2-DOCKER-GATEWAY (Nginx) vs ARCH-3-DOCKER-BFF (1-call Next.js BFF) vs "
                "ARCH-4-MYSQL-INTEGRATED (MySQL 8.4 GTID Primary-Replica, Sidecar OFF) vs ARCH-5-MYSQL-INTEGRATED (Sidecar ON) all share the "
                "same 20-connection total HikariCP budget and identical dataset, with per-container Docker CPU/RAM sampled via `docker stats`."
            ),
        },
        "models": ordered_models,
    }

    OUT_DIR.mkdir(parents=True, exist_ok=True)
    json_name = f"{args.output_stem}.json" if args.output_stem else "arch_benchmarks.json"
    md_name = f"{args.output_stem.upper()}.md" if args.output_stem else "ARCH_COMPARISON.md"
    (OUT_DIR / json_name).write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    write_markdown_report(report, OUT_DIR / md_name)
    print((OUT_DIR / md_name).read_text(encoding="utf-8"))


if __name__ == "__main__":
    main()
