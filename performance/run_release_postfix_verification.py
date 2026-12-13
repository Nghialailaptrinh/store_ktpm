"""Post-fix quick performance & Background Job durability/fencing verification on real Docker MySQL 8.4 + RabbitMQ 4 + Silo S3 (F12).

Measures core storefront/checkout/admin workloads AND separates Background Job HTTP 202 submission throughput
(`accepted_jobs_per_sec`) from multi-worker completion throughput (`completed_jobs_per_sec`, completion latency,
backlog drain time, duplicate delivery fencing, CPU/RAM, and HikariCP waiting threads) after F01–F04 hardening.
"""

from __future__ import annotations

import argparse
import base64
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import platform
import secrets
import socket
import statistics
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
import uuid

import psutil


REPO_ROOT = Path(__file__).resolve().parent.parent
DIRECT_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


def percentile(sorted_vals: list[float], pct: float) -> float:
    if not sorted_vals:
        return 0.0
    if len(sorted_vals) == 1:
        return round(sorted_vals[0], 2)
    rank = (pct / 100.0) * (len(sorted_vals) - 1)
    lo = int(rank)
    hi = min(len(sorted_vals) - 1, lo + 1)
    frac = rank - lo
    return round(sorted_vals[lo] + (sorted_vals[hi] - sorted_vals[lo]) * frac, 2)


def http_json(
    method: str,
    url: str,
    payload: dict | None = None,
    headers: dict[str, str] | None = None,
    timeout: float = 15.0,
) -> tuple[int, dict | list | str]:
    hdrs = {"Accept": "application/json", **(headers or {})}
    body = None
    if payload is not None:
        body = json.dumps(payload).encode("utf-8")
        hdrs["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=body, headers=hdrs, method=method)
    try:
        with DIRECT_OPENER.open(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8")
            return resp.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as err:
        raw = err.read().decode("utf-8", errors="replace")
        try:
            parsed = json.loads(raw) if raw else {}
        except Exception:
            parsed = raw
        return err.code, parsed
    except (urllib.error.URLError, TimeoutError, OSError) as net_err:
        return 0, str(net_err)


def docker_mysql_exec(container: str, root_pw: str, sql: str) -> str:
    env = {**os.environ, "MYSQL_PWD": root_pw}
    out = subprocess.check_output(
        [
            "docker",
            "exec",
            "-e",
            "MYSQL_PWD",
            container,
            "mysql",
            "--protocol=tcp",
            "-h127.0.0.1",
            "-uroot",
            "-N",
            f"-e{sql}",
            "postfix_verify",
        ],
        env=env,
        text=True,
        stderr=subprocess.STDOUT,
    )
    return out.strip()


def wait_for_containers(mysql_c: str, rmq_c: str, s3_port: int, root_pw: str) -> str:
    # 1. MySQL real TCP readiness
    mysql_ver = ""
    for _ in range(60):
        try:
            mysql_ver = docker_mysql_exec(mysql_c, root_pw, "SELECT VERSION();")
            if mysql_ver:
                break
        except Exception:
            pass
        time.sleep(2)
    else:
        raise RuntimeError("MySQL container did not accept TCP queries within 120s")

    # 2. RabbitMQ readiness
    for _ in range(45):
        rc = subprocess.run(
            ["docker", "exec", rmq_c, "rabbitmq-diagnostics", "-q", "check_port_connectivity"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=False,
        ).returncode
        if rc == 0:
            break
        time.sleep(2)
    else:
        raise RuntimeError("RabbitMQ container did not become ready within 90s")

    # 3. Silo S3 readiness
    for _ in range(30):
        try:
            req = urllib.request.Request(f"http://127.0.0.1:{s3_port}/minio/health/live", method="GET")
            with DIRECT_OPENER.open(req, timeout=3) as resp:
                if resp.status == 200:
                    break
        except urllib.error.HTTPError as err:
            if err.code < 500:
                break
        except Exception:
            pass
        time.sleep(1)
    else:
        raise RuntimeError("Silo S3 container did not respond within 30s")
    return mysql_ver


def sample_processes(api_pid: int, worker_pids: list[int], stop_evt: threading.Event, out: dict) -> None:
    cpus = max(1, os.cpu_count() or 1)
    api_p = psutil.Process(api_pid)
    w_ps = [psutil.Process(pid) for pid in worker_pids]
    for p in [api_p, *w_ps]:
        try:
            p.cpu_percent(None)
        except psutil.Error:
            pass

    api_cpu, api_mem, w_cpu, w_mem = [], [], [], []
    while not stop_evt.is_set():
        stop_evt.wait(0.5)
        try:
            api_cpu.append(api_p.cpu_percent(None) / cpus)
            api_mem.append(api_p.memory_info().rss / (1024 * 1024))
        except psutil.Error:
            pass
        wc_sum = 0.0
        wm_sum = 0.0
        alive = False
        for wp in w_ps:
            try:
                wc_sum += wp.cpu_percent(None) / cpus
                wm_sum += wp.memory_info().rss / (1024 * 1024)
                alive = True
            except psutil.Error:
                pass
        if alive:
            w_cpu.append(wc_sum)
            w_mem.append(wm_sum)

    out.update({
        "api_cpu_host_avg_pct": round(statistics.fmean(api_cpu), 2) if api_cpu else 0.0,
        "api_rss_peak_mib": round(max(api_mem), 2) if api_mem else 0.0,
        "workers_cpu_host_avg_pct": round(statistics.fmean(w_cpu), 2) if w_cpu else 0.0,
        "workers_rss_peak_mib": round(max(w_mem), 2) if w_mem else 0.0,
    })


def database_sample(response: dict | None) -> tuple[int | None, int | None]:
    """HealthController.InternalTelemetryResponse, including disabled monitoring."""
    database = response.get("database") if isinstance(response, dict) else None
    if not isinstance(database, dict):
        return None, None
    primary = database.get("primary") or {}
    return database.get("totalSqlExecutions"), primary.get("waitingThreads")


def run_http_workload(
    fn,
    total_requests: int,
    concurrency: int,
    api_url: str,
    admin_token: str,
    api_pid: int,
    worker_pids: list[int],
) -> dict:
    tel_before = http_json("GET", f"{api_url}/api/internal/telemetry", headers={"Authorization": f"Bearer {admin_token}"})[1]
    stop_evt = threading.Event()
    res_box: dict = {}
    sampler = threading.Thread(target=sample_processes, args=(api_pid, worker_pids, stop_evt, res_box), daemon=True)
    sampler.start()

    latencies_ms: list[float] = []
    ok_count = 0
    err_count = 0
    t0 = time.perf_counter()
    try:
        with ThreadPoolExecutor(max_workers=concurrency) as pool:
            futs = [pool.submit(fn, idx) for idx in range(total_requests)]
            for f in as_completed(futs):
                ok, lat_ms = f.result()
                latencies_ms.append(lat_ms)
                if ok:
                    ok_count += 1
                else:
                    err_count += 1
    finally:
        elapsed = max(0.001, time.perf_counter() - t0)
        stop_evt.set()
        sampler.join(timeout=2.0)

    tel_after = http_json("GET", f"{api_url}/api/internal/telemetry", headers={"Authorization": f"Bearer {admin_token}"})[1]
    lat_sorted = sorted(latencies_ms)
    before_sql, _ = database_sample(tel_before)
    after_sql, pool_waiting = database_sample(tel_after)
    sql_delta = None
    if before_sql is not None and after_sql is not None and after_sql >= before_sql:
        sql_delta = after_sql - before_sql

    return {
        "requests": total_requests,
        "succeeded": ok_count,
        "failed": err_count,
        "duration_sec": round(elapsed, 3),
        "throughput_rps": round(ok_count / elapsed, 2),
        "p50_ms": percentile(lat_sorted, 50),
        "p95_ms": percentile(lat_sorted, 95),
        "p99_ms": percentile(lat_sorted, 99),
        "sql_queries_delta": sql_delta,
        "db_pool_waiting_end": pool_waiting,
        **res_box,
    }


def summarize_reps(reps: list[dict], metric_keys: tuple[str, ...]) -> dict:
    out: dict = {"repetitions": len(reps)}
    for k in metric_keys:
        vals = [float(r[k]) for r in reps if r.get(k) is not None]
        if vals:
            out[k] = {
                "median": round(statistics.median(vals), 2),
                "min": round(min(vals), 2),
                "max": round(max(vals), 2),
            }
    return out


def format_markdown(data: dict) -> str:
    env_i = data["environment"]
    w = data["workloads"]
    j = data["background_jobs_f12"]
    lines = [
        "# Store KTPM — Post-Fix Release Performance & Background Job Verification (F12)",
        "",
        "## 1. Provenance & Multi-Process Stack",
        "",
        f"- **Executed UTC**: `{data['generated_at_utc']}`",
        f"- **Source Commit SHA**: `{data['source_commit_sha']}`",
        f"- **Spring Boot JAR**: `{data['boot_jar']}` (`SHA-256: {data['boot_jar_sha256']}`)",
        f"- **OS / Hardware**: `{env_i['os']}` · `{env_i['logical_cpus']}` logical CPUs · `{env_i['ram_gib']}` GiB RAM",
        f"- **Runtime & Real Dependencies**: `{env_i['java_version']}` · `MySQL {env_i['mysql_version']}` · `RabbitMQ 4` · `Silo S3`",
        f"- **Process Topology**: `1 Stateless API JVM (Pool=12)` + `2 Competing Job Worker JVMs (Pool=4 each, total MySQL budget=20)`",
        f"- **Repetitions**: `{data['repetitions']}` measured repetitions per workload after untimed warm-up",
        "",
        "## 2. Storefront, Checkout, Replay & Paginated Inventory Workloads (`PF-01`..`PF-06`)",
        "",
        "| ID | Workload | Median RPS | Median P50 (ms) | Median P95 (ms) | Median P99 (ms) | Failed | API CPU % | API Peak MiB |",
        "|---|---|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for wid, meta in w.items():
        s = meta["summary"]
        lines.append(
            f"| `{wid}` | {meta['description']} | {s['throughput_rps']['median']:.2f} | "
            f"{s['p50_ms']['median']:.2f} | {s['p95_ms']['median']:.2f} | {s['p99_ms']['median']:.2f} | "
            f"{int(s['failed']['max'])} | {s['api_cpu_host_avg_pct']['median']:.2f}% | {s['api_rss_peak_mib']['max']:.1f} |"
        )

    js = j["summary"]
    waiting = js.get("db_pool_waiting_max", {})
    lines.extend([
        "",
        "## 3. Background Job Submission vs Multi-Worker Completion (`PF-07` — Post F01/F02 Hardening)",
        "",
        "> HTTP `202 Accepted` submission throughput is measured strictly separately from asynchronous multi-worker completion throughput.",
        "",
        "| Metric | Median | Min | Max | Notes |",
        "|---|---:|---:|---:|---|",
        f"| **Accepted Jobs/s (`HTTP 202` + Outbox commit)** | **{js['accepted_jobs_per_sec']['median']:.2f}** | {js['accepted_jobs_per_sec']['min']:.2f} | {js['accepted_jobs_per_sec']['max']:.2f} | Transactional `background_jobs` + `outbox_events` (`JobDispatchRequested`) |",
        f"| **Submission P95 Latency (ms)** | **{js['submit_p95_ms']['median']:.2f}** | {js['submit_p95_ms']['min']:.2f} | {js['submit_p95_ms']['max']:.2f} | API HTTP `202` latency |",
        f"| **Completed Jobs/s (`2` Competing Workers)** | **{js['completed_jobs_per_sec']['median']:.2f}** | {js['completed_jobs_per_sec']['min']:.2f} | {js['completed_jobs_per_sec']['max']:.2f} | Real S3 Claim Check CSV Import (25 rows/job) + Sales Report Export |",
        f"| **End-to-End Job Completion P50 (ms)** | **{js['completion_p50_ms']['median']:.2f}** | {js['completion_p50_ms']['min']:.2f} | {js['completion_p50_ms']['max']:.2f} | `completed_at - created_at` across all jobs in burst |",
        f"| **End-to-End Job Completion P95 (ms)** | **{js['completion_p95_ms']['median']:.2f}** | {js['completion_p95_ms']['min']:.2f} | {js['completion_p95_ms']['max']:.2f} | Includes queue wait + leased execution + S3 upload |",
        f"| **Backlog Drain Time (ms)** | **{js['backlog_drain_ms']['median']:.2f}** | {js['backlog_drain_ms']['min']:.2f} | {js['backlog_drain_ms']['max']:.2f} | Wall-clock time to drain 20-job mixed burst to `0` queued/running |",
        f"| **Peak Queue Depth in DB** | **{js['peak_active_jobs_in_db']['median']:.0f}** | {js['peak_active_jobs_in_db']['min']:.0f} | {js['peak_active_jobs_in_db']['max']:.0f} | Observed concurrent `QUEUED + RUNNING` jobs |",
        f"| **Duplicate Outbox Intents Inserted** | **{int(js['duplicate_intents_inserted']['median'])}** | {int(js['duplicate_intents_inserted']['min'])} | {int(js['duplicate_intents_inserted']['max'])} | Counts SQL inserts, not broker deliveries |",
        f"| **Additional execution attempts** | {js['additional_attempts']['median']} | {js['additional_attempts']['min']} | {js['additional_attempts']['max']} | Attempts beyond the first, including retries |",
        f"| **Failed jobs** | {js['failed_jobs']['median']} | {js['failed_jobs']['min']} | {js['failed_jobs']['max']} | Successful runs require 250 imported SKUs and 250 opening movements per burst |",
        f"| **Workers CPU Avg % / RSS Peak (MiB)** | **{js['workers_cpu_host_avg_pct']['median']:.2f}% / {js['workers_rss_peak_mib']['max']:.1f}** | - | - | Sum across `worker-1` + `worker-2` JVMs |",
        f"| **Sampled primary pool waiting threads** | {waiting.get('median', 'N/A')} | {waiting.get('min', 'N/A')} | {waiting.get('max', 'N/A')} | Per-run peak from available API samples |",
        "",
        "## 4. Database Correctness & Conservation Invariants",
        "",
        f"- **7-Table MySQL Conservation**: `{json.dumps(data['final_mysql_invariants'])}`",
        "",
    ])
    return "\n".join(lines)


def main() -> None:
    parser = argparse.ArgumentParser(description="Run F12 post-fix performance & Background Job verification")
    parser.add_argument("--repetitions", type=int, default=3)
    parser.add_argument(
        "--output-json",
        default=str(REPO_ROOT / "performance" / "results" / "release" / "postfix-regression.json"),
    )
    parser.add_argument(
        "--output-md",
        default=str(REPO_ROOT / "performance" / "results" / "release" / "POSTFIX_REGRESSION_REPORT.md"),
    )
    args = parser.parse_args()

    source_sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=REPO_ROOT, text=True).strip()
    jars = [
        p for p in (REPO_ROOT / "target").glob("single-store-service-*.jar")
        if not p.name.endswith(".original")
    ]
    if not jars:
        mvnw = str(REPO_ROOT / ("mvnw.cmd" if os.name == "nt" else "mvnw"))
        subprocess.run([mvnw, "-o", "package", "-DskipTests"], cwd=REPO_ROOT, check=True)
        jars = [p for p in (REPO_ROOT / "target").glob("single-store-service-*.jar") if not p.name.endswith(".original")]
    jar_path = jars[0]
    jar_sha256 = hashlib.sha256(jar_path.read_bytes()).hexdigest()

    suffix = secrets.token_hex(4)
    mysql_c = f"store-f12-mysql-{suffix}"
    rmq_c = f"store-f12-rmq-{suffix}"
    s3_c = f"store-f12-s3-{suffix}"
    mysql_port = free_port()
    rmq_port = free_port()
    s3_port = free_port()
    api_port = free_port()
    w1_port = free_port()
    w2_port = free_port()

    db_pw = "DbPf!" + secrets.token_hex(10)
    rmq_pw = "RmqPf!" + secrets.token_hex(10)
    s3_secret = "S3Pf!" + secrets.token_hex(12)
    admin_email = f"pf-admin-{suffix}@example.test"
    admin_pw = "AdminPf!" + secrets.token_hex(8)
    jwt_secret = base64.b64encode(secrets.token_bytes(48)).decode("ascii")

    procs: list[tuple[subprocess.Popen, object]] = []
    log_dir = REPO_ROOT / "target" / f"f12-logs-{suffix}"
    log_dir.mkdir(parents=True, exist_ok=True)

    try:
        subprocess.run(
            [
                "docker", "run", "-d", "--rm", "--name", mysql_c,
                "-e", f"MYSQL_ROOT_PASSWORD={db_pw}",
                "-e", "MYSQL_DATABASE=postfix_verify",
                "-e", "MYSQL_USER=pf_user",
                "-e", f"MYSQL_PASSWORD={db_pw}",
                "-p", f"127.0.0.1:{mysql_port}:3306",
                "mysql:8.4",
            ],
            check=True,
            stdout=subprocess.DEVNULL,
        )
        subprocess.run(
            [
                "docker", "run", "-d", "--rm", "--name", rmq_c,
                "-e", "RABBITMQ_DEFAULT_USER=pf_broker",
                "-e", f"RABBITMQ_DEFAULT_PASS={rmq_pw}",
                "-p", f"127.0.0.1:{rmq_port}:5672",
                "rabbitmq:4-management",
            ],
            check=True,
            stdout=subprocess.DEVNULL,
        )
        subprocess.run(
            [
                "docker", "run", "-d", "--rm", "--name", s3_c,
                "-e", "MINIO_ROOT_USER=silo_pf_admin",
                "-e", f"MINIO_ROOT_PASSWORD={s3_secret}",
                "-p", f"127.0.0.1:{s3_port}:9000",
                "pgsty/silo:RELEASE.2026-11-12T00-00-00Z",
                "server", "/data", "--console-address", ":9001",
            ],
            check=True,
            stdout=subprocess.DEVNULL,
        )

        mysql_ver = wait_for_containers(mysql_c, rmq_c, s3_port, db_pw)
        db_url = (
            f"jdbc:mysql://127.0.0.1:{mysql_port}/postfix_verify"
            "?useSSL=false&allowPublicKeyRetrieval=true&rewriteBatchedStatements=true&serverTimezone=UTC"
        )

        common_env = {
            **os.environ,
            "SPRING_PROFILES_ACTIVE": "mysql",
            "DB_URL": db_url,
            "DB_USERNAME": "pf_user",
            "DB_PASSWORD": db_pw,
            "JWT_SECRET": jwt_secret,
            "RABBITMQ_ENABLED": "true",
            "RABBITMQ_HOST": "127.0.0.1",
            "RABBITMQ_PORT": str(rmq_port),
            "RABBITMQ_USERNAME": "pf_broker",
            "RABBITMQ_PASSWORD": rmq_pw,
            "RABBITMQ_OUTBOX_POLL_MS": "250",
            "OBJECT_STORAGE_MODE": "s3",
            "OBJECT_STORAGE_INTERNAL_ENDPOINT": f"http://127.0.0.1:{s3_port}",
            "OBJECT_STORAGE_PUBLIC_ENDPOINT": f"http://127.0.0.1:{s3_port}",
            "OBJECT_STORAGE_ACCESS_KEY": "silo_pf_admin",
            "OBJECT_STORAGE_SECRET_KEY": s3_secret,
            "AUTH_RATE_LIMIT_PER_MINUTE": "50000",
            "APP_THROTTLING_HIGH_ACTIVE": "500",
            "APP_THROTTLING_LOW_ACTIVE": "200",
        }

        def start_jvm(name: str, port: int, heap: tuple[str, str], extra_env: dict[str, str]) -> subprocess.Popen:
            lf = (log_dir / f"{name}.log").open("w", encoding="utf-8")
            p = subprocess.Popen(
                ["java", *heap, "-jar", str(jar_path)],
                cwd=REPO_ROOT,
                env={**common_env, "SERVER_PORT": str(port), "APP_INSTANCE_ID": name, **extra_env},
                stdout=lf,
                stderr=subprocess.STDOUT,
            )
            procs.append((p, lf))
            for _ in range(60):
                if p.poll() is not None:
                    raise RuntimeError(f"{name} exited early; inspect {log_dir / (name + '.log')}")
                st, _ = http_json("GET", f"http://127.0.0.1:{port}/api/health", timeout=2.0)
                if st == 200:
                    return p
                time.sleep(1.5)
            raise RuntimeError(f"{name} did not become healthy within 90s")

        api_proc = start_jvm(
            "pf-api-1",
            api_port,
            ("-Xms512m", "-Xmx1024m"),
            {
                "DB_POOL_MAX_SIZE": "12",
                "BOOTSTRAP_ADMIN_EMAIL": admin_email,
                "BOOTSTRAP_ADMIN_PASSWORD": admin_pw,
                "APP_JOBS_WORKER_ENABLED": "false",
                "RABBITMQ_CONSUMERS_ENABLED": "true",
                "RABBITMQ_OUTBOX_POLLING_ENABLED": "true",
            },
        )
        w1_proc = start_jvm(
            "pf-worker-1",
            w1_port,
            ("-Xms256m", "-Xmx512m"),
            {
                "DB_POOL_MAX_SIZE": "4",
                "SPRING_FLYWAY_ENABLED": "false",
                "APP_JOBS_WORKER_ENABLED": "true",
                "RABBITMQ_CONSUMERS_ENABLED": "false",
                "RABBITMQ_OUTBOX_POLLING_ENABLED": "false",
            },
        )
        w2_proc = start_jvm(
            "pf-worker-2",
            w2_port,
            ("-Xms256m", "-Xmx512m"),
            {
                "DB_POOL_MAX_SIZE": "4",
                "SPRING_FLYWAY_ENABLED": "false",
                "APP_JOBS_WORKER_ENABLED": "true",
                "RABBITMQ_CONSUMERS_ENABLED": "false",
                "RABBITMQ_OUTBOX_POLLING_ENABLED": "false",
            },
        )

        api_url = f"http://127.0.0.1:{api_port}"
        worker_pids = [w1_proc.pid, w2_proc.pid]

        st, login_body = http_json("POST", f"{api_url}/api/auth/login", {"email": admin_email, "password": admin_pw})
        if st != 200 or not isinstance(login_body, dict):
            raise RuntimeError(f"Admin login failed: {st} {login_body}")
        admin_token = login_body["accessToken"]
        admin_hdr = {"Authorization": f"Bearer {admin_token}"}

        # Seed 450 catalog products + 45 inventory movements on first product + 16 customers with replay keys
        product_ids: list[int] = []
        for idx in range(1, 451):
            st, pr = http_json(
                "POST",
                f"{api_url}/api/products",
                {
                    "sku": f"PF-CAT-{idx:04d}",
                    "name": f"Product Postfix {idx}",
                    "description": "Post-fix verification catalog item",
                    "price": 120000 + idx * 100,
                    "stockQuantity": 20000,
                },
                headers=admin_hdr,
            )
            if st != 201 or not isinstance(pr, dict):
                raise RuntimeError(f"Seed product failed: {st} {pr}")
            if len(product_ids) < 32:
                product_ids.append(int(pr["id"]))

        inv_product_id = product_ids[0]
        for m in range(1, 46):
            st, _ = http_json(
                "POST",
                f"{api_url}/api/admin/products/{inv_product_id}/inventory/adjustments",
                {"quantityChange": 2, "note": f"PF batch #{m}"},
                headers=admin_hdr,
            )
            if st != 201:
                raise RuntimeError(f"Inventory adjustment seed failed: {st}")

        customers: list[dict] = []
        for c_idx in range(16):
            c_email = f"pf-buyer-{c_idx}-{suffix}@example.test"
            c_pw = f"BuyerPf!{suffix}{c_idx}"
            st, reg = http_json(
                "POST",
                f"{api_url}/api/auth/register",
                {"fullName": f"Buyer {c_idx}", "email": c_email, "password": c_pw},
            )
            if st != 201 or not isinstance(reg, dict):
                raise RuntimeError(f"Register customer failed: {st} {reg}")
            c_tok = reg["accessToken"]
            replay_key = f"pf-replay-{c_idx}-{suffix}"
            replay_payload = {
                "recipientName": f"Buyer {c_idx}",
                "recipientPhone": "0901234567",
                "shippingAddress": "144 Xuan Thuy, Hanoi",
                "items": [{"productId": product_ids[c_idx % len(product_ids)], "quantity": 1}],
            }
            st, _ = http_json(
                "POST",
                f"{api_url}/api/orders",
                replay_payload,
                headers={"Authorization": f"Bearer {c_tok}", "Idempotency-Key": replay_key},
            )
            if st != 201:
                raise RuntimeError(f"Seed replay order failed: {st}")
            customers.append({"token": c_tok, "replay_key": replay_key, "replay_payload": replay_payload})

        # Warm-up
        for w in range(40):
            http_json("GET", f"{api_url}/api/products?page={w % 5}&size=20")

        workload_defs = [
            (
                "PF-01",
                "Catalog (GET /api/products?page=0&size=20, warm cache)",
                160,
                16,
                lambda i: (
                    lambda t0: (http_json("GET", f"{api_url}/api/products?page=0&size=20")[0] == 200, (time.perf_counter() - t0) * 1000.0)
                )(time.perf_counter()),
            ),
            (
                "PF-02",
                "Deep Pagination (GET /api/products?page=18&size=20)",
                160,
                16,
                lambda i: (
                    lambda t0: (http_json("GET", f"{api_url}/api/products?page=18&size=20")[0] == 200, (time.perf_counter() - t0) * 1000.0)
                )(time.perf_counter()),
            ),
            (
                "PF-03",
                "Concurrent Checkout (POST /api/orders with Idempotency-Key)",
                96,
                12,
                lambda i: (
                    lambda t0, c=customers[i % len(customers)], pid=product_ids[(i + 3) % len(product_ids)]: (
                        http_json(
                            "POST",
                            f"{api_url}/api/orders",
                            {
                                "recipientName": "PF Buyer",
                                "recipientPhone": "0901234567",
                                "shippingAddress": "144 Xuan Thuy, Hanoi",
                                "items": [{"productId": pid, "quantity": 1}],
                            },
                            headers={"Authorization": f"Bearer {c['token']}", "Idempotency-Key": f"pf03-{uuid.uuid4()}"},
                        )[0] == 201,
                        (time.perf_counter() - t0) * 1000.0,
                    )
                )(time.perf_counter()),
            ),
            (
                "PF-04",
                "Idempotency Replay (POST /api/orders same committed key)",
                120,
                12,
                lambda i: (
                    lambda t0, c=customers[i % len(customers)]: (
                        http_json(
                            "POST",
                            f"{api_url}/api/orders",
                            c["replay_payload"],
                            headers={"Authorization": f"Bearer {c['token']}", "Idempotency-Key": c["replay_key"]},
                        )[0] in (200, 201),
                        (time.perf_counter() - t0) * 1000.0,
                    )
                )(time.perf_counter()),
            ),
            (
                "PF-05",
                "Mixed Read/Write (80% Catalog/Detail + 20% Checkout)",
                160,
                16,
                lambda i: (
                    (
                        lambda t0, pid=product_ids[i % len(product_ids)]: (
                            http_json("GET", f"{api_url}/api/products/{pid}")[0] == 200,
                            (time.perf_counter() - t0) * 1000.0,
                        )
                    )(time.perf_counter())
                    if (i % 5 != 0)
                    else (
                        lambda t0, c=customers[i % len(customers)], pid=product_ids[i % len(product_ids)]: (
                            http_json(
                                "POST",
                                f"{api_url}/api/orders",
                                {
                                    "recipientName": "PF Mixed Buyer",
                                    "recipientPhone": "0901234567",
                                    "shippingAddress": "144 Xuan Thuy, Hanoi",
                                    "items": [{"productId": pid, "quantity": 1}],
                                },
                                headers={"Authorization": f"Bearer {c['token']}", "Idempotency-Key": f"pf05-{uuid.uuid4()}"},
                            )[0] == 201,
                            (time.perf_counter() - t0) * 1000.0,
                        )
                    )(time.perf_counter())
                ),
            ),
            (
                "PF-06",
                "Paginated Inventory History (GET /api/admin/products/{id}/inventory?page=0&size=20&type=ADJUSTMENT_IN)",
                120,
                12,
                lambda i: (
                    lambda t0: (
                        http_json(
                            "GET",
                            f"{api_url}/api/admin/products/{inv_product_id}/inventory?page={i % 2}&size=20&type=ADJUSTMENT_IN",
                            headers=admin_hdr,
                        )[0] == 200,
                        (time.perf_counter() - t0) * 1000.0,
                    )
                )(time.perf_counter()),
            ),
        ]

        workloads_out: dict = {}
        for wid, desc, req_n, conc, fn in workload_defs:
            reps = []
            for rep in range(1, args.repetitions + 1):
                orders_before = int(docker_mysql_exec(mysql_c, db_pw, "SELECT COUNT(*) FROM orders;"))
                res = run_http_workload(fn, req_n, conc, api_url, admin_token, api_proc.pid, worker_pids)
                orders_after = int(docker_mysql_exec(mysql_c, db_pw, "SELECT COUNT(*) FROM orders;"))
                if wid == "PF-04" and orders_after != orders_before:
                    raise RuntimeError(f"PF-04 replay created extra orders: {orders_before} -> {orders_after}")
                reps.append(res)
            workloads_out[wid] = {
                "description": desc,
                "repetitions": reps,
                "summary": summarize_reps(
                    reps,
                    ("throughput_rps", "p50_ms", "p95_ms", "p99_ms", "failed", "api_cpu_host_avg_pct", "api_rss_peak_mib"),
                ),
            }

        # PF-07: Separate Background Job Submission (HTTP 202) vs Multi-Worker Completion (F12.2)
        job_reps = []
        report_types = ("REVENUE", "ORDERS", "INVENTORY", "TOP_PRODUCTS")
        for rep in range(1, args.repetitions + 1):
            prods_before = int(docker_mysql_exec(mysql_c, db_pw, f"SELECT COUNT(*) FROM products WHERE sku LIKE 'PFJ-R{rep}-%';"))
            assert prods_before == 0

            stop_evt = threading.Event()
            res_box: dict = {}
            sampler = threading.Thread(target=sample_processes, args=(api_proc.pid, worker_pids, stop_evt, res_box), daemon=True)
            sampler.start()

            submit_lats: list[float] = []
            job_ids: list[str] = []
            submit_lock = threading.Lock()

            def submit_one(j_idx: int) -> None:
                t_s = time.perf_counter()
                if j_idx < 10:
                    rows = ["sku,name,description,price,stockQuantity,status"]
                    for r in range(25):
                        rows.append(
                            f"PFJ-R{rep}-J{j_idx:02d}-{r:03d},Imported Item R{rep} {j_idx}-{r},ClaimCheck CSV,199000,15,ACTIVE"
                        )
                    st_j, body_j = http_json(
                        "POST",
                        f"{api_url}/api/admin/import-jobs",
                        {"csvContent": "\n".join(rows), "priority": "HIGH" if j_idx % 3 == 0 else "NORMAL"},
                        headers=admin_hdr,
                    )
                else:
                    st_j, body_j = http_json(
                        "POST",
                        f"{api_url}/api/admin/report-jobs",
                        {"reportType": report_types[j_idx % len(report_types)], "priority": "LOW"},
                        headers=admin_hdr,
                    )
                lat = (time.perf_counter() - t_s) * 1000.0
                if st_j != 202 or not isinstance(body_j, dict):
                    raise RuntimeError(f"Job submission failed: {st_j} {body_j}")
                with submit_lock:
                    submit_lats.append(lat)
                    job_ids.append(body_j["jobId"])

            t_burst_start = time.perf_counter()
            with ThreadPoolExecutor(max_workers=8) as pool:
                list(pool.map(submit_one, range(20)))
            submit_wall_sec = max(0.001, time.perf_counter() - t_burst_start)

            # Inject 4 duplicate outbox dispatch intents while workers are actively processing to exercise F01 claim_token fencing!
            dup_injected = 0
            for dup_jid in job_ids[:4]:
                dup_eid = str(uuid.uuid4())
                inserted = docker_mysql_exec(
                    mysql_c,
                    db_pw,
                    "INSERT INTO outbox_events (event_id, event_type, routing_key, schema_version, aggregate_type, aggregate_id, aggregate_version, payload, status, attempt_count) "
                    f"SELECT '{dup_eid}', event_type, routing_key, schema_version, aggregate_type, aggregate_id, 99, payload, 'PENDING', 0 "
                    f"FROM outbox_events WHERE aggregate_type='BACKGROUND_JOB' AND aggregate_id='{dup_jid}' LIMIT 1; SELECT ROW_COUNT();",
                )
                if inserted != "1":
                    raise RuntimeError("Duplicate dispatch intent was not inserted")
                dup_injected += 1

            peak_active_db = 0
            pool_wait_max = None
            quoted_ids = ",".join(f"'{jid}'" for jid in job_ids)
            while True:
                counts_raw = docker_mysql_exec(
                    mysql_c,
                    db_pw,
                    f"SELECT SUM(CASE WHEN status IN ('QUEUED','RUNNING') THEN 1 ELSE 0 END), "
                    f"SUM(CASE WHEN status='SUCCEEDED' THEN 1 ELSE 0 END), "
                    f"SUM(CASE WHEN status='FAILED' THEN 1 ELSE 0 END) "
                    f"FROM background_jobs WHERE job_id IN ({quoted_ids});",
                )
                active_n, succ_n, fail_n = [int(x or 0) for x in counts_raw.split("\t")]
                peak_active_db = max(peak_active_db, active_n)
                _, tel_now = http_json("GET", f"{api_url}/api/internal/telemetry", headers=admin_hdr)
                _, waiting = database_sample(tel_now)
                if waiting is not None:
                    pool_wait_max = waiting if pool_wait_max is None else max(pool_wait_max, waiting)
                if fail_n > 0:
                    raise RuntimeError(f"Background job failed during PF-07 rep {rep}")
                if succ_n == len(job_ids):
                    break
                if (time.perf_counter() - t_burst_start) > 60.0:
                    raise RuntimeError(f"Timeout draining 20 background jobs in rep {rep}: active={active_n}, succ={succ_n}")
                time.sleep(0.1)

            drain_wall_sec = max(0.001, time.perf_counter() - t_burst_start)
            stop_evt.set()
            sampler.join(timeout=2.0)

            # Query exact DB completion latencies (TIMESTAMPDIFF MICROSECOND / 1000) & attempt_count / lease cleanup
            lat_rows = docker_mysql_exec(
                mysql_c,
                db_pw,
                f"SELECT TIMESTAMPDIFF(MICROSECOND, created_at, completed_at) / 1000.0, attempt_count, "
                f"CASE WHEN claim_token IS NULL AND lease_expires_at IS NULL THEN 1 ELSE 0 END "
                f"FROM background_jobs WHERE job_id IN ({quoted_ids});",
            ).splitlines()
            comp_lats = []
            total_retries = 0
            for lr in lat_rows:
                ms_s, att_s, clean_s = lr.split("\t")
                comp_lats.append(max(1.0, float(ms_s)))
                att = int(att_s)
                if att > 1:
                    total_retries += att - 1
                if int(clean_s) != 1:
                    raise RuntimeError("Completed job retained non-null claim_token or lease_expires_at")

            # Verify exact imported products (10 import jobs * 25 rows = 250 SKUs) & 250 OPENING_BALANCE movements (0 duplicates!)
            imported_prods = int(docker_mysql_exec(mysql_c, db_pw, f"SELECT COUNT(*) FROM products WHERE sku LIKE 'PFJ-R{rep}-%';"))
            imported_movs = int(
                docker_mysql_exec(
                    mysql_c,
                    db_pw,
                    f"SELECT COUNT(*) FROM inventory_movements im JOIN products p ON p.id=im.product_id "
                    f"WHERE p.sku LIKE 'PFJ-R{rep}-%' AND im.movement_type='OPENING_BALANCE';",
                )
            )
            if imported_prods != 250 or imported_movs != 250:
                raise RuntimeError(f"Expected 250 imported products and 250 OPENING_BALANCE movements, got {imported_prods}/{imported_movs}")

            sub_sorted = sorted(submit_lats)
            comp_sorted = sorted(comp_lats)
            job_reps.append({
                "repetition": rep,
                "jobs_submitted": len(job_ids),
                "jobs_succeeded": succ_n,
                "failed_jobs": fail_n,
                "accepted_jobs_per_sec": round(len(job_ids) / submit_wall_sec, 2),
                "submit_p50_ms": percentile(sub_sorted, 50),
                "submit_p95_ms": percentile(sub_sorted, 95),
                "completed_jobs_per_sec": round(len(job_ids) / drain_wall_sec, 2),
                "completion_p50_ms": percentile(comp_sorted, 50),
                "completion_p95_ms": percentile(comp_sorted, 95),
                "backlog_drain_ms": round(drain_wall_sec * 1000.0, 2),
                "peak_active_jobs_in_db": peak_active_db,
                "duplicate_intents_inserted": dup_injected,
                "additional_attempts": total_retries,
                "imported_products": imported_prods,
                "opening_movements": imported_movs,
                "db_pool_waiting_max": pool_wait_max,
                **res_box,
            })

        inv_row = docker_mysql_exec(
            mysql_c,
            db_pw,
            "SELECT "
            "(SELECT COUNT(*) FROM orders), "
            "(SELECT COUNT(*) FROM products WHERE stock_quantity < 0), "
            "(SELECT COUNT(*) FROM order_items oi LEFT JOIN orders o ON o.id=oi.order_id WHERE o.id IS NULL), "
            "(SELECT COUNT(*) - COUNT(DISTINCT order_code) FROM orders), "
            "(SELECT COUNT(*) FROM products p WHERE p.stock_quantity <> COALESCE((SELECT SUM(im.quantity_change) FROM inventory_movements im WHERE im.product_id=p.id), p.stock_quantity)), "
            "(SELECT COUNT(*) FROM background_jobs WHERE status <> 'SUCCEEDED');",
        )
        tot_ord, neg_s, orph_oi, dup_oc, stock_mm, non_succ_jobs = [int(x) for x in inv_row.split("\t")]
        invariants = {
            "total_orders": tot_ord,
            "negative_stock_products": neg_s,
            "orphan_order_items": orph_oi,
            "duplicate_order_codes": dup_oc,
            "stock_movement_conservation_mismatches": stock_mm,
            "non_succeeded_background_jobs": non_succ_jobs,
            "all_invariants_passed": (neg_s == 0 and orph_oi == 0 and dup_oc == 0 and stock_mm == 0 and non_succ_jobs == 0),
        }
        if not invariants["all_invariants_passed"]:
            raise RuntimeError(f"Post-fix MySQL invariant violation: {invariants}")

        java_ver = subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT, text=True).splitlines()[0]
        output_data = {
            "benchmark_id": "BM-RELEASE-POSTFIX-F12",
            "generated_at_utc": datetime.now(timezone.utc).isoformat(),
            "source_commit_sha": source_sha,
            "boot_jar": jar_path.name,
            "boot_jar_sha256": jar_sha256,
            "repetitions": args.repetitions,
            "environment": {
                "os": f"{platform.system()} {platform.release()} ({platform.version()})",
                "logical_cpus": os.cpu_count(),
                "ram_gib": round(psutil.virtual_memory().total / (1024 ** 3), 2),
                "java_version": java_ver,
                "mysql_version": mysql_ver,
                "broker": "rabbitmq:4-management (real Docker container)",
                "object_storage": "pgsty/silo:latest (real S3-compatible Docker container)",
                "topology": "1 API JVM (-Xms512m -Xmx1024m, Pool=12) + 2 Competing Job Worker JVMs (-Xms256m -Xmx512m, Pool=4x2)",
            },
            "workloads": workloads_out,
            "background_jobs_f12": {
                "description": "20-job mixed burst per repetition (10 Claim-Check CSV Imports x 25 rows + 10 Sales Reports) + 4 extra outbox intents",
                "repetitions": job_reps,
                "summary": summarize_reps(
                    job_reps,
                    (
                        "accepted_jobs_per_sec",
                        "submit_p50_ms",
                        "submit_p95_ms",
                        "completed_jobs_per_sec",
                        "completion_p50_ms",
                        "completion_p95_ms",
                        "backlog_drain_ms",
                        "peak_active_jobs_in_db",
                        "duplicate_intents_inserted",
                        "additional_attempts",
                        "failed_jobs",
                        "workers_cpu_host_avg_pct",
                        "workers_rss_peak_mib",
                        "db_pool_waiting_max",
                    ),
                ),
            },
            "final_mysql_invariants": invariants,
        }

        out_json = Path(args.output_json)
        out_json.parent.mkdir(parents=True, exist_ok=True)
        out_json.write_text(json.dumps(output_data, indent=2), encoding="utf-8")
        out_md = Path(args.output_md)
        out_md.parent.mkdir(parents=True, exist_ok=True)
        out_md.write_text(format_markdown(output_data), encoding="utf-8")
        print(f"F12 post-fix verification succeeded! JSON: {out_json} | MD: {out_md}", flush=True)
    finally:
        for p, lf in reversed(procs):
            try:
                p.terminate()
                p.wait(timeout=10)
            except Exception:
                try:
                    p.kill()
                except Exception:
                    pass
            try:
                lf.close()
            except Exception:
                pass
        for cname in (mysql_c, rmq_c, s3_c):
            subprocess.run(["docker", "rm", "-f", cname], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)


if __name__ == "__main__":
    main()
