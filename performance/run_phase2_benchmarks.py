"""Reproducible Phase 2 Empirical Benchmark Suite (Baseline A vs Baseline B vs Optimized C).

Builds isolated Spring Boot fat JARs for Baseline A, Baseline B, and Optimized C via
temporary git worktrees, seeds an identical dataset (1,000 products + multi-item order
history), warms up the JVM, runs BM01-BM12 with multi-run repetitions and concurrency
scaling (1, 10, 50, 100, 200 users), collects HTTP latency percentiles, CPU/RAM via
psutil, SQL/Pool/Cache telemetry headers, and verifies post-run stock/order invariants.
"""

from __future__ import annotations

import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import json
import os
import platform
from pathlib import Path
import random
import secrets
import shutil
import statistics
import subprocess
import sys
import tempfile
import threading
import time
import uuid

import psutil
import urllib3

from compare_benchmarks import generate_comparison


REPO = Path(__file__).resolve().parent.parent
PORT = 18095
BASE_URL = f"http://127.0.0.1:{PORT}"

def resolve_short_sha(ref: str) -> str:
    return subprocess.check_output(
        ["git", "rev-parse", "--short", ref], cwd=REPO, text=True
    ).strip()


DEFAULT_BASELINE_A_SHA = "c9cc47a4ff007b099134cfe83c9bdab0b96f4ae8"
DEFAULT_BASELINE_B_SHA = "01c069b13fcbe9352041571d82d69dc78b6e47a6"
DEFAULT_CANDIDATE_C_SHA = "f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4"


def build_versions(baseline_a: str, baseline_b: str, candidate_c: str) -> list[tuple[str, str, str, bool]]:
    return [
        ("baseline_a", resolve_short_sha(baseline_a), "Baseline A – main trước tích hợp Pha 2", False),
        ("baseline_b", resolve_short_sha(baseline_b), "Baseline B – sau tích hợp 3 thành viên Tuần 1, trước tối ưu", True),
        ("optimized_c", resolve_short_sha(candidate_c), "Candidate C – bản tổng hợp hoàn chỉnh Pha 2 (DB, Index, Cache, Pool & Security)", True),
    ]

SCENARIO_META = [
    {"id": "BM01", "name": "Đọc danh sách sản phẩm"},
    {"id": "BM02", "name": "Tìm kiếm sản phẩm theo từ khóa"},
    {"id": "BM03", "name": "Đọc chi tiết sản phẩm"},
    {"id": "BM04", "name": "Phân trang dữ liệu lớn (1.000 sản phẩm)"},
    {"id": "BM05", "name": "Truy vấn lịch sử đơn hàng (40 đơn đa mặt hàng)"},
    {"id": "BM06", "name": "Nhiều người đọc cùng một sản phẩm hot"},
    {"id": "BM07", "name": "Cache Cold → Cache Warm"},
    {"id": "BM08", "name": "100 người tranh mua sản phẩm tồn kho = 10"},
    {"id": "BM09", "name": "Tạo đơn đồng thời & gửi lặp request (Idempotency)"},
    {"id": "BM10", "name": "Workload hỗn hợp 85% đọc sản phẩm / 15% đặt hàng"},
    {"id": "BM11", "name": "Admin cập nhật sản phẩm khi khách hàng đang đọc"},
    {"id": "BM12", "name": "Kiểm tra chịu tải mức cao (200 người dùng đồng thời)"},
]


def percentile(sorted_vals: list[float], pct: float) -> float:
    if not sorted_vals:
        return 0.0
    if len(sorted_vals) == 1:
        return sorted_vals[0]
    rank = (pct / 100.0) * (len(sorted_vals) - 1)
    low = int(rank)
    high = min(low + 1, len(sorted_vals) - 1)
    weight = rank - low
    return sorted_vals[low] * (1.0 - weight) + sorted_vals[high] * weight


def build_jar_for_commit(commit: str, out_jar: Path) -> None:
    if out_jar.is_file():
        print(f"[build] Reusing cached JAR for {commit}: {out_jar}", flush=True)
        return
    wt_dir = Path(tempfile.mkdtemp(prefix=f"store-ktpm-{commit}-"))
    print(f"[build] Building {commit} in temporary worktree {wt_dir}...", flush=True)
    try:
        subprocess.run(
            ["git", "worktree", "add", "--detach", str(wt_dir), commit],
            cwd=REPO, check=True, capture_output=True, text=True,
        )
        mvnw = wt_dir / ("mvnw.cmd" if os.name == "nt" else "mvnw")
        subprocess.run(
            [str(mvnw), "-B", "-q", "-DskipTests", "package"],
            cwd=wt_dir, check=True,
        )
        jars = [
            p for p in (wt_dir / "target").glob("single-store-service-*.jar")
            if not p.name.endswith(".original")
        ]
        if len(jars) != 1:
            raise RuntimeError(f"Expected 1 boot JAR for {commit}, got {jars}")
        out_jar.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(jars[0], out_jar)
    finally:
        subprocess.run(
            ["git", "worktree", "remove", "--force", str(wt_dir)],
            cwd=REPO, check=False, capture_output=True, text=True,
        )
        shutil.rmtree(wt_dir, ignore_errors=True)


class HttpBenchClient:
    def __init__(self, maxsize: int = 256):
        self.pool = urllib3.PoolManager(
            num_pools=8,
            maxsize=maxsize,
            retries=False,
            timeout=urllib3.Timeout(connect=5.0, read=25.0),
        )

    def call(self, method: str, path: str, body: dict | None = None,
             token: str | None = None, extra_headers: dict | None = None) -> tuple[int, bytes, dict, float]:
        headers = {"Accept": "application/json"}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        if extra_headers:
            headers.update(extra_headers)
        encoded = None
        if body is not None:
            headers["Content-Type"] = "application/json"
            encoded = json.dumps(body).encode("utf-8")
        t0 = time.perf_counter()
        resp = self.pool.request(method, BASE_URL + path, body=encoded, headers=headers)
        elapsed_ms = (time.perf_counter() - t0) * 1000.0
        return resp.status, resp.data, dict(resp.headers), elapsed_ms

    def close(self):
        self.pool.clear()


def read_telemetry(client: HttpBenchClient) -> dict:
    status, _, headers, _ = client.call("GET", "/api/health")
    if status != 200:
        return {}
    norm = {k.lower(): v for k, v in headers.items()}
    if "x-sql-queries" not in norm:
        return {}
    return {
        "cache_hits": int(norm.get("x-cache-hits", "0")),
        "cache_misses": int(norm.get("x-cache-misses", "0")),
        "sql_queries": int(norm.get("x-sql-queries", "0")),
        "sql_time_us": int(norm.get("x-sql-time-us", "0")),
        "pool_active": int(norm.get("x-pool-active", "0")),
        "pool_total": int(norm.get("x-pool-total", "0")),
        "pool_waiting": int(norm.get("x-pool-waiting", "0")),
    }


class ResourceSampler:
    def __init__(self, pid: int):
        self.proc = psutil.Process(pid)
        self.cpu_samples: list[float] = []
        self.ram_samples_mb: list[float] = []
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None

    def start(self):
        self.proc.cpu_percent(interval=None)
        self._thread = threading.Thread(target=self._loop, daemon=True)
        self._thread.start()

    def _loop(self):
        logical = max(1, psutil.cpu_count(logical=True) or 1)
        while not self._stop.wait(0.15):
            try:
                raw_cpu = self.proc.cpu_percent(interval=None)
                self.cpu_samples.append(min(100.0, raw_cpu / logical))
                self.ram_samples_mb.append(self.proc.memory_info().rss / (1024 * 1024))
            except psutil.Error:
                break

    def stop(self) -> tuple[float, float]:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=2.0)
        try:
            if not self.ram_samples_mb:
                self.ram_samples_mb.append(self.proc.memory_info().rss / (1024 * 1024))
        except psutil.Error:
            pass
        avg_cpu = round(statistics.mean(self.cpu_samples), 1) if self.cpu_samples else 0.0
        peak_ram = round(max(self.ram_samples_mb), 1) if self.ram_samples_mb else 0.0
        return avg_cpu, peak_ram


def execute_batch(
    client: HttpBenchClient,
    pid: int,
    concurrency: int,
    tasks: list[callable],
    allowed_statuses: set[int] = frozenset({200, 201}),
) -> dict:
    before_tel = read_telemetry(client)
    sampler = ResourceSampler(pid)
    sampler.start()

    latencies: list[float] = []
    statuses: list[int] = []
    bodies: list[bytes] = []
    lock = threading.Lock()

    def run_one(fn):
        st, data, _, lat = fn()
        with lock:
            statuses.append(st)
            latencies.append(lat)
            bodies.append(data)

    t0 = time.perf_counter()
    with ThreadPoolExecutor(max_workers=concurrency) as pool:
        list(pool.map(run_one, tasks))
    wall_s = max(0.001, time.perf_counter() - t0)

    cpu_pct, ram_mb = sampler.stop()
    after_tel = read_telemetry(client)

    lat_sorted = sorted(latencies)
    total_req = len(statuses)
    sys_errors = sum(1 for s in statuses if s not in allowed_statuses)

    sql_delta = None
    sql_ms_delta = None
    hit_rate = None
    if before_tel and after_tel:
        sql_delta = max(0, after_tel["sql_queries"] - before_tel["sql_queries"])
        sql_ms_delta = round(max(0, after_tel["sql_time_us"] - before_tel["sql_time_us"]) / 1000.0, 2)
        hits_d = max(0, after_tel["cache_hits"] - before_tel["cache_hits"])
        miss_d = max(0, after_tel["cache_misses"] - before_tel["cache_misses"])
        if hits_d + miss_d > 0:
            hit_rate = round(hits_d / (hits_d + miss_d), 4)

    return {
        "concurrency": concurrency,
        "requests": total_req,
        "duration_s": round(wall_s, 3),
        "rps": round(total_req / wall_s, 2),
        "avg_ms": round(statistics.mean(lat_sorted), 2) if lat_sorted else 0.0,
        "p50_ms": round(percentile(lat_sorted, 50), 2),
        "p95_ms": round(percentile(lat_sorted, 95), 2),
        "p99_ms": round(percentile(lat_sorted, 99), 2),
        "system_errors": sys_errors,
        "system_error_pct": round((sys_errors / total_req) * 100.0, 2) if total_req else 0.0,
        "cpu_pct": cpu_pct,
        "ram_mb": ram_mb,
        "sql_queries": sql_delta,
        "sql_exec_ms": sql_ms_delta,
        "cache_hit_rate": hit_rate,
        "pool_total": after_tel.get("pool_total") if after_tel else None,
        "statuses": statuses,
        "bodies": bodies,
    }


def repeat_median(runs: list[dict]) -> dict:
    # Pick the run with the median RPS as the representative run
    ordered = sorted(runs, key=lambda r: r["rps"])
    chosen = dict(ordered[len(ordered) // 2])
    chosen.pop("statuses", None)
    chosen.pop("bodies", None)
    chosen["repetitions"] = len(runs)
    return chosen


def seed_dataset(client: HttpBenchClient, admin_email: str, admin_password: str) -> dict:
    st, raw, _, _ = client.call("POST", "/api/auth/login", {"email": admin_email, "password": admin_password})
    if st != 200:
        raise RuntimeError(f"Admin login failed with {st}: {raw[:200]!r}")
    admin_token = json.loads(raw)["accessToken"]

    categories = ["Keyboard", "Mouse", "Monitor", "Laptop", "Headset"]
    product_ids: list[int] = []

    def create_prod(idx: int) -> int:
        cat = categories[idx % len(categories)]
        st_p, raw_p, _, _ = client.call(
            "POST",
            "/api/products",
            {
                "sku": f"BENCH-{idx:05d}",
                "name": f"{cat} Pro Series {idx}",
                "description": f"Benchmark {cat} item #{idx} high durability",
                "price": 100000 + (idx % 50) * 10000,
                "stockQuantity": 50000,
            },
            token=admin_token,
        )
        if st_p != 201:
            raise RuntimeError(f"Seed product {idx} failed: {st_p}")
        return json.loads(raw_p)["id"]

    with ThreadPoolExecutor(max_workers=16) as pool:
        product_ids = list(pool.map(create_prod, range(1, 999)))

    customers = []
    for i in range(30):
        email = f"bench-cust-{i}@store.test"
        pw = "Customer@12345"
        st_r, raw_r, _, _ = client.call("POST", "/api/auth/register", {
            "fullName": f"Bench Customer {i}", "email": email, "password": pw
        })
        if st_r != 201:
            raise RuntimeError(f"Customer register failed: {st_r}")
        customers.append({"email": email, "token": json.loads(raw_r)["accessToken"]})

    # Seed 40 multi-item orders for customer[0] so BM05 tests a realistic 20-order page
    primary_token = customers[0]["token"]
    for j in range(40):
        p1 = product_ids[(j * 2) % 100]
        p2 = product_ids[(j * 2 + 1) % 100]
        st_o, _, _, _ = client.call(
            "POST",
            "/api/orders",
            {
                "recipientName": "Primary History User",
                "recipientPhone": "0901234567",
                "shippingAddress": "100 Order History Rd",
                "items": [{"productId": p1, "quantity": 1}, {"productId": p2, "quantity": 2}],
            },
            token=primary_token,
        )
        if st_o != 201:
            raise RuntimeError(f"Seed order {j} failed: {st_o}")

    # Warm-up JVM JIT (200 mixed read requests)
    for w in range(200):
        client.call("GET", "/api/products?page=0&size=20")
        client.call("GET", f"/api/products/{product_ids[w % 20]}")

    return {
        "admin_token": admin_token,
        "product_ids": product_ids,
        "customers": customers,
    }


def benchmark_version(key: str, commit: str, label: str, has_idempotency: bool, jar_path: Path) -> dict:
    print(f"\n=== Benchmarking {label} ({commit}) ===", flush=True)
    admin_email = "admin@example.com"
    admin_password = "Admin@123"
    jwt_secret = base64.b64encode(secrets.token_bytes(48)).decode("ascii")
    db_name = f"bench_{key}_{uuid.uuid4().hex[:6]}"

    env = {
        **os.environ,
        "SERVER_PORT": str(PORT),
        "SPRING_DATASOURCE_URL": f"jdbc:h2:mem:{db_name};MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=10000",
        "APP_SEED_ENABLED": "true",
        "JWT_SECRET": jwt_secret,
        "AUTH_RATE_LIMIT_PER_MINUTE": "100000",
    }

    log_file = tempfile.NamedTemporaryFile(mode="w", suffix=f"-{key}.log", delete=False, encoding="utf-8")
    proc = subprocess.Popen(
        ["java", "-Xms512m", "-Xmx1024m", "-jar", str(jar_path)],
        cwd=REPO,
        env=env,
        stdout=log_file,
        stderr=subprocess.STDOUT,
    )
    client = HttpBenchClient(maxsize=256)

    try:
        ready = False
        for _ in range(90):
            if proc.poll() is not None:
                raise RuntimeError(f"Server {key} exited prematurely; log={log_file.name}")
            try:
                st, _, _, _ = client.call("GET", "/api/health")
                if st == 200:
                    ready = True
                    break
            except Exception:
                pass
            time.sleep(0.5)
        if not ready:
            raise RuntimeError(f"Server {key} did not become healthy")

        ctx = seed_dataset(client, admin_email, admin_password)
        admin_token = ctx["admin_token"]
        pids = ctx["product_ids"]
        customers = ctx["customers"]
        primary_token = customers[0]["token"]

        results = []

        # BM01: Read product list (50 users, 600 reqs x 3 repeats)
        bm01 = repeat_median([
            execute_batch(client, proc.pid, 50, [lambda: client.call("GET", "/api/products?page=0&size=20") for _ in range(600)])
            for _ in range(3)
        ])
        bm01["id"] = "BM01"
        results.append(bm01)

        # BM02: Search products (50 users, 500 reqs x 3 repeats)
        bm02 = repeat_median([
            execute_batch(client, proc.pid, 50, [
                (lambda kw=kw: client.call("GET", f"/api/products/search?q={kw}&page=0&size=20"))
                for kw in [random.choice(["Keyboard", "Mouse", "Monitor", "Laptop", "BENCH-001"]) for _ in range(500)]
            ])
            for _ in range(3)
        ])
        bm02["id"] = "BM02"
        results.append(bm02)

        # BM03: Product detail across 50 products (50 users, 600 reqs x 3 repeats)
        sample_50 = pids[:50]
        bm03 = repeat_median([
            execute_batch(client, proc.pid, 50, [
                (lambda pid=sample_50[i % 50]: client.call("GET", f"/api/products/{pid}"))
                for i in range(600)
            ])
            for _ in range(3)
        ])
        bm03["id"] = "BM03"
        results.append(bm03)

        # BM04: Deep pagination over 1,000 products (page=40, size=20; 50 users, 500 reqs x 3 repeats)
        bm04 = repeat_median([
            execute_batch(client, proc.pid, 50, [
                (lambda pg=(20 + (i % 25)): client.call("GET", f"/api/products?page={pg}&size=20"))
                for i in range(500)
            ])
            for _ in range(3)
        ])
        bm04["id"] = "BM04"
        results.append(bm04)

        # BM05: Order history with 40 multi-item orders (50 users, 400 reqs x 3 repeats)
        bm05 = repeat_median([
            execute_batch(client, proc.pid, 50, [
                (lambda: client.call("GET", "/api/orders/me?page=0&size=20", token=primary_token))
                for _ in range(400)
            ])
            for _ in range(3)
        ])
        bm05["id"] = "BM05"
        results.append(bm05)

        # BM06: Hot single product read (100 users, 1000 reqs x 3 repeats)
        hot_pid = pids[0]
        bm06 = repeat_median([
            execute_batch(client, proc.pid, 100, [
                (lambda: client.call("GET", f"/api/products/{hot_pid}"))
                for _ in range(1000)
            ])
            for _ in range(3)
        ])
        bm06["id"] = "BM06"
        results.append(bm06)

        # BM07: Cold -> Warm cache transition on newly created product (50 users, 500 reqs)
        _, fresh_raw, _, _ = client.call("POST", "/api/products", {
            "sku": f"COLD-{uuid.uuid4().hex[:8].upper()}",
            "name": "Cold Cache Probe Product",
            "description": "Created fresh for BM07",
            "price": 199000,
            "stockQuantity": 500,
        }, token=admin_token)
        fresh_pid = json.loads(fresh_raw)["id"]
        bm07 = execute_batch(client, proc.pid, 50, [
            (lambda: client.call("GET", f"/api/products/{fresh_pid}"))
            for _ in range(500)
        ])
        bm07.pop("statuses", None)
        bm07.pop("bodies", None)
        bm07["id"] = "BM07"
        results.append(bm07)

        # BM08: 100 buyers competing simultaneously for stock = 10
        _, lim_raw, _, _ = client.call("POST", "/api/products", {
            "sku": f"LIM10-{uuid.uuid4().hex[:6].upper()}",
            "name": "Limited Flash Sale Stock 10",
            "description": "BM08 contention item",
            "price": 299000,
            "stockQuantity": 10,
        }, token=admin_token)
        lim_pid = json.loads(lim_raw)["id"]
        barrier_100 = threading.Barrier(100)

        def compete_buy(idx: int):
            tok = customers[idx % len(customers)]["token"]
            barrier_100.wait(timeout=15)
            return client.call("POST", "/api/orders", {
                "recipientName": f"Flash Buyer {idx}",
                "recipientPhone": "0909000111",
                "shippingAddress": "Flash Sale Arena",
                "items": [{"productId": lim_pid, "quantity": 1}],
            }, token=tok, extra_headers={"Idempotency-Key": f"bm08-{key}-{idx}-{uuid.uuid4().hex[:8]}"})

        bm08_raw = execute_batch(
            client, proc.pid, 100,
            [(lambda i=i: compete_buy(i)) for i in range(100)],
            allowed_statuses={201, 409},
        )
        bm08_statuses = bm08_raw.pop("statuses")
        bm08_raw.pop("bodies")
        created_8 = sum(1 for s in bm08_statuses if s == 201)
        rejected_8 = sum(1 for s in bm08_statuses if s == 409)
        _, after_lim_raw, _, _ = client.call("GET", f"/api/products/{lim_pid}")
        final_stock_8 = json.loads(after_lim_raw)["stockQuantity"]
        bm08_raw.update({
            "id": "BM08",
            "successful_orders": created_8,
            "valid_rejections_409": rejected_8,
            "oversell_count": max(0, created_8 - 10) + (1 if final_stock_8 < 0 else 0),
            "stock_consistent": (created_8 == 10 and final_stock_8 == 0),
        })
        results.append(bm08_raw)

        # BM09: Concurrent order creation with duplicate retries (10 keys x 5 concurrent retries = 50 reqs)
        _, idem_prod_raw, _, _ = client.call("POST", "/api/products", {
            "sku": f"IDEM50-{uuid.uuid4().hex[:6].upper()}",
            "name": "Idempotency Benchmark Item",
            "description": "BM09 item",
            "price": 150000,
            "stockQuantity": 200,
        }, token=admin_token)
        idem_pid = json.loads(idem_prod_raw)["id"]
        shared_keys = [f"bm09-key-{g}-{uuid.uuid4().hex[:6]}" for g in range(10)]
        barrier_50 = threading.Barrier(50)

        def retry_order(req_idx: int):
            group = req_idx % 10
            tok = customers[group]["token"]
            ikey = shared_keys[group]
            barrier_50.wait(timeout=15)
            return client.call("POST", "/api/orders", {
                "recipientName": f"Retry Group {group}",
                "recipientPhone": "0911222333",
                "shippingAddress": f"Retry Street {group}",
                "items": [{"productId": idem_pid, "quantity": 1}],
            }, token=tok, extra_headers={"Idempotency-Key": ikey})

        bm09_raw = execute_batch(
            client, proc.pid, 50,
            [(lambda i=i: retry_order(i)) for i in range(50)],
            allowed_statuses={201, 409},
        )
        bm09_statuses = bm09_raw.pop("statuses")
        bm09_bodies = bm09_raw.pop("bodies")
        order_ids_9 = set()
        for st_code, b_raw in zip(bm09_statuses, bm09_bodies):
            if st_code == 201 and b_raw:
                order_ids_9.add(json.loads(b_raw)["id"])
        _, after_idem_raw, _, _ = client.call("GET", f"/api/products/{idem_pid}")
        stock_after_9 = json.loads(after_idem_raw)["stockQuantity"]
        deducted_9 = 200 - stock_after_9
        duplicates_9 = max(0, len(order_ids_9) - 10)
        bm09_raw.update({
            "id": "BM09",
            "successful_orders": len(order_ids_9),
            "duplicate_orders": duplicates_9,
            "stock_consistent": (deducted_9 == len(order_ids_9)) and (not has_idempotency or duplicates_9 == 0),
        })
        results.append(bm09_raw)

        # BM10: Mixed 85% product reads / 15% order writes (100 users, 600 reqs)
        mix_tasks = []
        for i in range(600):
            if i % 20 < 3:
                cust = customers[i % len(customers)]
                target_pid = pids[100 + (i % 200)]
                mix_tasks.append(lambda tok=cust["token"], p=target_pid, idx=i: client.call(
                    "POST", "/api/orders",
                    {
                        "recipientName": "Mixed Buyer",
                        "recipientPhone": "0905556666",
                        "shippingAddress": "Mixed Workload Ave",
                        "items": [{"productId": p, "quantity": 1}],
                    },
                    token=tok,
                    extra_headers={"Idempotency-Key": f"bm10-{key}-{idx}-{uuid.uuid4().hex[:6]}"},
                ))
            elif i % 4 == 0:
                mix_tasks.append(lambda p=pids[i % 30]: client.call("GET", f"/api/products/{p}"))
            else:
                mix_tasks.append(lambda: client.call("GET", "/api/products?page=0&size=20"))
        bm10 = execute_batch(client, proc.pid, 100, mix_tasks, allowed_statuses={200, 201})
        bm10.pop("statuses", None)
        bm10.pop("bodies", None)
        bm10["id"] = "BM10"
        results.append(bm10)

        # BM11: Admin updating product concurrently while customers read detail & list (50 users, 500 reqs)
        live_pid = pids[5]
        bm11_tasks = []
        for i in range(500):
            if i % 25 == 0:
                new_price = 250000 + (i * 100)
                bm11_tasks.append(lambda pr=new_price: client.call(
                    "PUT", f"/api/products/{live_pid}",
                    {
                        "name": "Live Updated Product",
                        "description": "Concurrent admin update",
                        "price": pr,
                        "stockQuantity": 5000,
                    },
                    token=admin_token,
                ))
            elif i % 2 == 0:
                bm11_tasks.append(lambda: client.call("GET", f"/api/products/{live_pid}"))
            else:
                bm11_tasks.append(lambda: client.call("GET", "/api/products?page=0&size=20"))
        bm11 = execute_batch(client, proc.pid, 50, bm11_tasks, allowed_statuses={200})
        bm11.pop("statuses", None)
        bm11.pop("bodies", None)
        bm11["id"] = "BM11"
        results.append(bm11)

        # BM12: Load scaling curve across 1, 10, 50, 100, 200 concurrent users (report 200 as primary BM12 + full curve)
        scaling_curve = []
        for users_lvl in (1, 10, 50, 100, 200):
            req_total = max(100, users_lvl * 6)
            lvl_tasks = []
            for i in range(req_total):
                if i % 10 == 0:
                    lvl_tasks.append(lambda: client.call("GET", "/api/orders/me?page=0&size=20", token=primary_token))
                elif i % 3 == 0:
                    lvl_tasks.append(lambda p=pids[i % 25]: client.call("GET", f"/api/products/{p}"))
                else:
                    lvl_tasks.append(lambda: client.call("GET", "/api/products?page=0&size=20"))
            lvl_res = execute_batch(client, proc.pid, users_lvl, lvl_tasks, allowed_statuses={200})
            lvl_res.pop("statuses", None)
            lvl_res.pop("bodies", None)
            scaling_curve.append(lvl_res)

        bm12 = dict(scaling_curve[-1])  # 200 concurrent users peak
        bm12["id"] = "BM12"
        results.append(bm12)

        print(f"[done] {key}: BM01 RPS={bm01['rps']}, BM05 RPS={bm05['rps']}, BM06 RPS={bm06['rps']}, BM12(200u) RPS={bm12['rps']}", flush=True)
        return {
            "commit": commit,
            "label": label,
            "scenarios": results,
            "scaling_curve": scaling_curve,
        }
    finally:
        client.close()
        proc.terminate()
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            proc.kill()
        log_file.close()
        Path(log_file.name).unlink(missing_ok=True)


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Run local H2 Phase 2 A/B/C exploratory benchmark suite (use kaggle_run.py --compare-ab for official MySQL 8 Kaggle evaluation)."
    )
    parser.add_argument("--baseline-a", default=DEFAULT_BASELINE_A_SHA, help="Commit SHA for historical Baseline A")
    parser.add_argument("--baseline-b", default=DEFAULT_BASELINE_B_SHA, help="Commit SHA for Before Phase 2 Baseline B")
    parser.add_argument("--candidate-c", default=DEFAULT_CANDIDATE_C_SHA, help="Commit SHA for After Phase 2 Candidate C")
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=REPO / "target" / "phase2_ab_c_rerun",
        help="Output directory for rerun JSON/CSV/Markdown (defaults to target/phase2_ab_c_rerun to preserve historical evidence)",
    )
    return parser


def main(argv: list[str] | None = None):
    args = build_arg_parser().parse_args(argv)
    versions = build_versions(args.baseline_a, args.baseline_b, args.candidate_c)
    jar_cache_dir = Path(tempfile.gettempdir()) / "store_ktpm_phase2_jars"
    results_dir = args.output_dir.resolve()
    results_dir.mkdir(parents=True, exist_ok=True)

    built_jars = {}
    for key, commit, _, _ in versions:
        jar_file = jar_cache_dir / f"{key}-{commit}.jar"
        build_jar_for_commit(commit, jar_file)
        built_jars[key] = jar_file

    java_ver = subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT, text=True).splitlines()[0]
    payload = {
        "generated_at_utc": datetime.now(timezone.utc).isoformat(),
        "environment": {
            "os": f"{platform.system()} {platform.release()}",
            "cpu_logical_cores": psutil.cpu_count(logical=True),
            "cpu_physical_cores": psutil.cpu_count(logical=False),
            "ram_total_gb": round(psutil.virtual_memory().total / (1024 ** 3), 2),
            "java_version": java_ver,
            "python_version": platform.python_version(),
            "dataset": "1,000 ACTIVE products + 30 customers + 40 multi-item orders per run (fresh isolated H2 MySQL-mode DB per version, -Xms512m -Xmx1024m)",
        },
        "scenarios": SCENARIO_META,
        "versions": {},
    }

    for key, commit, label, has_idemp in versions:
        payload["versions"][key] = benchmark_version(key, commit, label, has_idemp, built_jars[key])

    (results_dir / "raw_benchmarks.json").write_text(
        json.dumps(payload, indent=2, ensure_ascii=False),
        encoding="utf-8",
    )
    report_md = generate_comparison(results_dir)
    print("\n" + report_md)


if __name__ == "__main__":
    main()
