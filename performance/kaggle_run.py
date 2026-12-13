"""Run reproducible Single Store Team MySQL 8 + Java 21 benchmarks inside a fresh Kaggle CPU notebook (R06 & F05).

Supports two execution modes inside Kaggle Linux CPU (`/kaggle/working`):
  1. Default single-commit phased mode (`python performance/kaggle_run.py`):
     Runs `smoke` -> `baseline` -> `main` -> `high` against the checked-out commit.
  2. Official Phase 2 Before/After A/B Comparative Suite (`python performance/kaggle_run.py --compare-ab`):
     Compares `Baseline B` (`01c069b13fcbe9352041571d82d69dc78b6e47a6`) vs verified `Phase 2 Candidate C`
     (`f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4`) under identical Kaggle CPU, MySQL 8.x, Java 21, JVM heap
     (`-Xms512m -Xmx1024m`), HikariCP pool (`Pool=20`), dataset (`2,000` catalog products), warm-up (`30s`),
     measurement (`60s`), and repetitions (`3`), across all 10 mandatory workloads (`K01`..`K10`), with full
     MySQL schema drop/recreate between baselines and strict separation of HTTP 409 business rejections from
     system errors.
"""

from __future__ import annotations

import argparse
import base64
import csv
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import platform
import secrets
import shutil
import statistics
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
import uuid

try:
    from performance.report import build_report
except ImportError:
    from report import build_report


REPO = Path(__file__).resolve().parent.parent
WORKING = Path("/kaggle/working")
HOST = "http://127.0.0.1:18080"
TOTAL_CONNECTION_BUDGET = 20
JVM_HEAP_ARGS = ("-Xms512m", "-Xmx1024m")

DEFAULT_BASELINE_A_SHA = "c9cc47a4ff007b099134cfe83c9bdab0b96f4ae8"
DEFAULT_BEFORE_B_SHA = "01c069b13fcbe9352041571d82d69dc78b6e47a6"
DEFAULT_AFTER_C_SHA = "f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4"

PHASES = (
    ("smoke", 5, 60),
    ("baseline", 10, 120),
    ("main", 30, 300),
    ("high", 60, 300),
)

KAGGLE_AB_WORKLOADS = (
    ("K01", "Catalog (page 0)", True),
    ("K02", "Product search", True),
    ("K03", "Product detail", True),
    ("K04", "Deep pagination (page 50)", True),
    ("K05", "Customer order history", True),
    ("K06", "Concurrent checkout", True),
    ("K07", "Hot-product contention (stock=50)", True),
    ("K08", "Idempotency replay", True),
    ("K09", "Mixed read/write (80/20)", True),
    ("K10_COLD", "Catalog + detail (cold / uncached)", False),
    ("K10_WARM", "Catalog + detail (warm cache)", True),
)

HOT_PRODUCT_INITIAL_STOCK = 50
DIRECT_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def run(command, cwd: Path = REPO, **kwargs):
    print("Running:", " ".join(str(part) for part in command), flush=True)
    return subprocess.run(command, check=True, cwd=cwd, **kwargs)


def output(command, cwd: Path = REPO):
    return subprocess.check_output(command, cwd=cwd, text=True, stderr=subprocess.STDOUT).strip()


def mysql(sql: str) -> str:
    return output(["mysql", "-uroot", "-N", "-e", sql])


def prepare_system():
    if not WORKING.is_dir() or getattr(os, "geteuid", lambda: -1)() != 0 or platform.system() != "Linux":
        raise RuntimeError("Only run this script as root inside a Kaggle Linux CPU notebook")
    run(["apt-get", "update", "-qq"])
    run(
        ["apt-get", "install", "-y", "mysql-server", "openjdk-21-jdk-headless"],
        env={**os.environ, "DEBIAN_FRONTEND": "noninteractive"},
    )
    java_home = Path("/usr/lib/jvm/java-21-openjdk-amd64")
    if not (java_home / "bin/java").exists():
        raise RuntimeError("JDK 21 not installed at expected Ubuntu path; inspect java -version")
    os.environ["JAVA_HOME"] = str(java_home)
    os.environ["PATH"] = f"{java_home / 'bin'}:{os.environ['PATH']}"
    req_file = REPO / "performance" / "requirements.txt"
    if req_file.is_file():
        run([sys.executable, "-m", "pip", "install", "-r", str(req_file)])
    run([sys.executable, "-m", "pip", "install", "locust==2.32.1"])
    run(["service", "mysql", "start"])


def prepare_mysql(allow_drop_reset: bool = False):
    version = mysql("SELECT VERSION()")
    if not version.startswith("8."):
        raise RuntimeError(f"Expected MySQL 8.x, found {version}")
    database_password = secrets.token_urlsafe(24)
    if allow_drop_reset:
        mysql("DROP DATABASE IF EXISTS single_store_team")
    mysql("CREATE DATABASE IF NOT EXISTS single_store_team CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci")
    existing = int(
        mysql("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='single_store_team'")
    )
    if existing:
        raise RuntimeError("single_store_team is not empty; use a fresh Kaggle session")
    for host in ("localhost", "127.0.0.1"):
        mysql(
            f"CREATE USER IF NOT EXISTS 'load_user'@'{host}' IDENTIFIED BY '{database_password}'; "
            f"ALTER USER 'load_user'@'{host}' IDENTIFIED BY '{database_password}'; "
            f"GRANT ALL PRIVILEGES ON single_store_team.* TO 'load_user'@'{host}'"
        )
    return database_password, version


def reset_mysql_database() -> None:
    """Drops and recreates `single_store_team` cleanly so consecutive baselines share zero residual DB state."""
    mysql("DROP DATABASE IF EXISTS single_store_team")
    mysql("CREATE DATABASE single_store_team CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci")


def read_internal_telemetry() -> dict:
    """Reads internal telemetry headers when exposed; returns empty dict (`None` fields) if unavailable (e.g. Baseline B)."""
    try:
        with DIRECT_OPENER.open(HOST + "/api/internal/telemetry", timeout=3) as resp:
            if resp.status != 200:
                return {}
            low = {k.lower(): v for k, v in resp.headers.items()}
    except Exception:  # noqa: BLE001
        return {}

    def to_int(key: str):
        return int(low[key]) if key in low and low[key] != "" else None

    def to_float(key: str):
        return float(low[key]) if key in low and low[key] != "" else None

    return {
        "sqlQueries": to_int("x-sql-queries"),
        "sqlTimeUs": to_int("x-sql-time-us"),
        "primarySqlQueries": to_int("x-primary-sql-queries"),
        "cacheHits": to_int("x-cache-hits"),
        "cacheMisses": to_int("x-cache-misses"),
        "cacheHitRate": to_float("x-cache-hit-rate"),
        "poolWaiting": to_int("x-pool-waiting"),
    }


def compute_telemetry_delta(tel_before: dict, tel_after: dict) -> dict:
    """Computes telemetry deltas without substituting 0 for unavailable metrics (F05.6)."""
    if not tel_before or not tel_after or tel_after.get("sqlQueries") is None:
        return {
            "telemetry_status": "NOT_AVAILABLE",
            "sql_queries": None,
            "sql_exec_ms": None,
            "cache_hits": None,
            "cache_misses": None,
            "cache_hit_ratio": None,
            "pool_waiting_end": None,
        }
    sql_delta = max(0, (tel_after.get("sqlQueries") or 0) - (tel_before.get("sqlQueries") or 0))
    sql_ms = round(max(0, (tel_after.get("sqlTimeUs") or 0) - (tel_before.get("sqlTimeUs") or 0)) / 1000.0, 2)
    hits_before = tel_before.get("cacheHits")
    hits_after = tel_after.get("cacheHits")
    miss_before = tel_before.get("cacheMisses")
    miss_after = tel_after.get("cacheMisses")
    if hits_before is not None and hits_after is not None and miss_before is not None and miss_after is not None:
        hits_d = max(0, hits_after - hits_before)
        miss_d = max(0, miss_after - miss_before)
        hit_ratio = round(hits_d / (hits_d + miss_d), 4) if (hits_d + miss_d) > 0 else None
    else:
        hits_d = None
        miss_d = None
        hit_ratio = None
    return {
        "telemetry_status": "MEASURED",
        "sql_queries": sql_delta,
        "sql_exec_ms": sql_ms,
        "cache_hits": hits_d,
        "cache_misses": miss_d,
        "cache_hit_ratio": hit_ratio,
        "pool_waiting_end": tel_after.get("poolWaiting"),
    }


def verify_mysql_correctness_invariants() -> dict:
    """R06.8.5 & F05.6: Verify DB-level stock conservation, idempotency, and referential integrity across 7 tables."""
    row = mysql(
        "SELECT "
        "(SELECT COUNT(*) FROM single_store_team.orders), "
        "(SELECT COALESCE(SUM(quantity), 0) FROM single_store_team.order_items), "
        "(SELECT COUNT(*) FROM single_store_team.products WHERE stock_quantity < 0), "
        "(SELECT COUNT(*) FROM single_store_team.order_items oi LEFT JOIN single_store_team.orders o ON o.id=oi.order_id WHERE o.id IS NULL), "
        "(SELECT COUNT(*) - COUNT(DISTINCT order_code) FROM single_store_team.orders), "
        "(SELECT COUNT(*) FROM single_store_team.order_idempotency oi LEFT JOIN single_store_team.orders o ON o.id=oi.order_id WHERE o.id IS NULL), "
        "(SELECT COUNT(*) FROM single_store_team.products p "
        " WHERE p.stock_quantity <> COALESCE((SELECT SUM(im.quantity_change) FROM single_store_team.inventory_movements im WHERE im.product_id=p.id), p.stock_quantity))"
    )
    cols = [int(x) for x in row.split("\t")]
    result = {
        "total_orders_in_db": cols[0],
        "total_order_item_quantity": cols[1],
        "negative_stock_products": cols[2],
        "orphan_order_items": cols[3],
        "duplicate_order_codes": cols[4],
        "orphan_idempotency_records": cols[5],
        "stock_movement_conservation_mismatches": cols[6],
    }
    result["all_invariants_passed"] = (
        result["negative_stock_products"] == 0
        and result["orphan_order_items"] == 0
        and result["duplicate_order_codes"] == 0
        and result["orphan_idempotency_records"] == 0
        and result["stock_movement_conservation_mismatches"] == 0
    )
    if not result["all_invariants_passed"]:
        raise RuntimeError(f"MySQL post-phase correctness invariant violated: {result}")
    return result


def build_jar_for_checkout(checkout_dir: Path) -> tuple[Path, str]:
    bootstrap_script = REPO / "scripts" / "bootstrap-maven.sh"
    if bootstrap_script.is_file():
        run(["bash", str(bootstrap_script)], cwd=checkout_dir)
    run(
        [
            "bash",
            "./mvnw",
            "-B",
            "--no-transfer-progress",
            "-Dhttp.keepAlive=false",
            "-Daether.connector.http.retryHandler.count=6",
            "-Daether.connector.http.retryHandler.interval=2000",
            "-Daether.connector.http.retryHandler.intervalMax=15000",
            "-Dmaven.test.skip=true",
            "package",
        ],
        cwd=checkout_dir,
    )
    jars = [
        item for item in (checkout_dir / "target").glob("single-store-service-*.jar")
        if not item.name.endswith(".original")
    ]
    if len(jars) != 1:
        raise RuntimeError(f"Expected one Spring Boot JAR in {checkout_dir / 'target'}, found {jars}")
    jar_path = jars[0]
    jar_sha256 = hashlib.sha256(jar_path.read_bytes()).hexdigest()
    return jar_path, jar_sha256


def launch_api_jar(
    jar_path: Path,
    log_path: Path,
    database_password: str,
    cache_enabled: bool = True,
    accepted_flyway_versions: tuple[str, ...] = ("1,2,3,4", "1,2,3"),
    jwt_secret: str | None = None,
    admin_email: str | None = None,
    admin_password: str | None = None,
):
    admin_email = admin_email or f"load-admin-{secrets.token_hex(5)}@example.com"
    admin_password = admin_password or ("Aa1!" + secrets.token_urlsafe(16))
    jwt_secret = jwt_secret or base64.b64encode(secrets.token_bytes(48)).decode("ascii")
    env = {
        **os.environ,
        "SPRING_PROFILES_ACTIVE": "mysql,benchmark",
        "SERVER_PORT": "18080",
        "DB_URL": "jdbc:mysql://127.0.0.1:3306/single_store_team?useUnicode=true&characterEncoding=UTF-8&serverTimezone=UTC&useSSL=false&allowPublicKeyRetrieval=true",
        "DB_USERNAME": "load_user",
        "DB_PASSWORD": database_password,
        "DB_POOL_MAX_SIZE": str(TOTAL_CONNECTION_BUDGET),
        "SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE": str(TOTAL_CONNECTION_BUDGET),
        "PRODUCT_CACHE_ENABLED": "true" if cache_enabled else "false",
        "SPRING_JPA_HIBERNATE_DDL_AUTO": "validate",
        "BOOTSTRAP_ADMIN_EMAIL": admin_email,
        "BOOTSTRAP_ADMIN_PASSWORD": admin_password,
        "JWT_SECRET": jwt_secret,
    }
    api_log = log_path.open("w", encoding="utf-8")
    java_bin = str(Path(os.environ["JAVA_HOME"]) / "bin/java")
    process = subprocess.Popen(
        [java_bin, *JVM_HEAP_ARGS, "-jar", str(jar_path)],
        cwd=jar_path.parent.parent,
        env=env,
        stdout=api_log,
        stderr=subprocess.STDOUT,
    )
    try:
        for _ in range(90):
            if process.poll() is not None:
                raise RuntimeError(f"API exited early; inspect {log_path}")
            try:
                with DIRECT_OPENER.open(HOST + "/api/health", timeout=2) as response:
                    if response.status == 200:
                        break
            except (urllib.error.URLError, TimeoutError):
                pass
            time.sleep(2)
        else:
            raise RuntimeError(f"API not ready after 180 seconds; inspect {log_path}")

        versions = mysql(
            "SELECT GROUP_CONCAT(version ORDER BY installed_rank) "
            "FROM single_store_team.flyway_schema_history WHERE success=1"
        )
        if versions not in accepted_flyway_versions and not versions.startswith("1,2,3,4"):
            raise RuntimeError(f"Unexpected Flyway migration history: {versions}")
        tables = int(
            mysql(
                "SELECT COUNT(*) FROM information_schema.tables "
                "WHERE table_schema='single_store_team' AND table_name IN "
                "('users','products','orders','order_items','cart_items','inventory_movements','order_idempotency')"
            )
        )
        if tables != 7:
            raise RuntimeError(f"Expected 7 core Phase 2 business tables, got {tables}")
        return process, api_log, admin_email, admin_password, versions
    except Exception:
        stop_process_cleanly(process, api_log)
        raise


def stop_process_cleanly(process, log_handle=None) -> None:
    if process is not None:
        process.terminate()
        try:
            process.wait(timeout=15)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()
    if log_handle is not None:
        log_handle.close()


def start_api(run_dir: Path, database_password: str, cache_enabled: bool = True):
    jar_path, jar_sha256 = build_jar_for_checkout(REPO)
    process, api_log, admin_email, admin_password, _ = launch_api_jar(
        jar_path, run_dir / "api.log", database_password, cache_enabled=cache_enabled
    )
    return process, api_log, admin_email, admin_password, jar_path.name, jar_sha256


def memory_gb():
    for line in Path("/proc/meminfo").read_text().splitlines():
        if line.startswith("MemTotal:"):
            return round(int(line.split()[1]) / 1024 / 1024, 2)
    return "unknown"


def api_post(path, body, expected=200, token=None, extra_headers: dict[str, str] | None = None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if extra_headers:
        headers.update(extra_headers)
    request = urllib.request.Request(
        HOST + path, data=json.dumps(body).encode("utf-8"), headers=headers, method="POST"
    )
    try:
        with DIRECT_OPENER.open(request, timeout=30) as response:
            if response.status not in ((expected,) if isinstance(expected, int) else tuple(expected)):
                raise RuntimeError(f"Setup {path}: expected {expected}, got {response.status}")
            return json.load(response)
    except urllib.error.HTTPError as error:
        raise RuntimeError(
            f"Setup {path} returned {error.code}: {error.read(300).decode('utf-8', errors='replace')}"
        ) from error


def prepare_fixtures(
    users: int,
    admin_token: str,
    public_product_ids: list[int],
    hot_product_id: int | None = None,
    deep_page_index: int = 50,
    seed_history_and_replay: bool = False,
):
    fixtures = []
    for idx in range(users):
        suffix = uuid.uuid4().hex[:16]
        email = f"load-{suffix}@example.com"
        password = "LoadCustomer@123"
        api_post(
            "/api/auth/register",
            {"fullName": "Load test customer", "email": email, "password": password},
            expected=201,
        )
        token = api_post("/api/auth/login", {"email": email, "password": password})["accessToken"]
        product = api_post(
            "/api/products",
            {
                "sku": f"LOAD-{suffix}",
                "name": "Sản phẩm tải riêng",
                "description": "Chỉ dùng trong DB kiểm thử tải",
                "price": 1000,
                "stockQuantity": 200000,
            },
            expected=201,
            token=admin_token,
        )
        replay_key = f"k08-seed-{idx}-{suffix}"
        if seed_history_and_replay:
            # Seed 2 orders per user for K05 order history + 1 committed idempotent order for K08 replay
            api_post(
                "/api/orders",
                {
                    "recipientName": "Seed History Buyer",
                    "recipientPhone": "0901234567",
                    "shippingAddress": "1 Seed St, Hanoi",
                    "items": [{"productId": product["id"], "quantity": 1}],
                },
                expected=201,
                token=token,
                extra_headers={"Idempotency-Key": replay_key},
            )
            api_post(
                "/api/orders",
                {
                    "recipientName": "Seed History Buyer 2",
                    "recipientPhone": "0901234567",
                    "shippingAddress": "2 Seed St, Hanoi",
                    "items": [{"productId": product["id"], "quantity": 1}],
                },
                expected=201,
                token=token,
                extra_headers={"Idempotency-Key": f"k05-hist-{idx}-{suffix}"},
            )
        fixtures.append(
            {
                "email": email,
                "password": password,
                "token": token,
                "product_id": product["id"],
                "hot_product_id": hot_product_id or public_product_ids[0],
                "replay_idempotency_key": replay_key,
                "replay_product_id": product["id"],
                "public_product_ids": public_product_ids,
                "deep_page_index": deep_page_index,
            }
        )
    return fixtures


def sample_host_processes_during(jvm_pid: int, stop_event: threading.Event, out_dict: dict) -> None:
    try:
        import psutil
    except ImportError:
        out_dict["measurement_status"] = "NOT_AVAILABLE"
        return

    logical_cpus = max(1, psutil.cpu_count(logical=True) or 1)
    jvm_proc = psutil.Process(jvm_pid)
    mysqld_proc = None
    for proc in psutil.process_iter(["name"]):
        try:
            if (proc.info.get("name") or "").startswith("mysqld"):
                mysqld_proc = proc
                break
        except psutil.Error:
            continue

    for p in (jvm_proc, mysqld_proc):
        if p is not None:
            try:
                p.cpu_percent(None)
            except psutil.Error:
                pass

    jvm_cpus, jvm_mems, db_cpus, db_mems, tot_mems = [], [], [], [], []
    while not stop_event.is_set():
        stop_event.wait(1.0)
        j_mem = None
        d_mem = None
        try:
            jvm_cpus.append(jvm_proc.cpu_percent(None) / logical_cpus)
            j_mem = jvm_proc.memory_info().rss / (1024 * 1024)
            jvm_mems.append(j_mem)
        except psutil.Error:
            pass
        if mysqld_proc is not None:
            try:
                db_cpus.append(mysqld_proc.cpu_percent(None) / logical_cpus)
                d_mem = mysqld_proc.memory_info().rss / (1024 * 1024)
                db_mems.append(d_mem)
            except psutil.Error:
                pass
        if j_mem is not None or d_mem is not None:
            tot_mems.append((j_mem or 0.0) + (d_mem or 0.0))

    out_dict.update({
        "measurement_status": "MEASURED" if (jvm_mems or db_mems) else "NOT_AVAILABLE",
        "jvm_cpu_host_avg_pct": round(statistics.fmean(jvm_cpus), 2) if jvm_cpus else None,
        "jvm_memory_peak_mib": round(max(jvm_mems), 2) if jvm_mems else None,
        "mysql_cpu_host_avg_pct": round(statistics.fmean(db_cpus), 2) if db_cpus else None,
        "mysql_memory_peak_mib": round(max(db_mems), 2) if db_mems else None,
        "simultaneous_jvm_plus_mysql_peak_mib": round(max(tot_mems), 2) if tot_mems else None,
        "sample_count": max(len(jvm_mems), len(db_mems)),
    })


def parse_locust_stats_csv(stats_csv_path: Path, duration_seconds: float) -> dict:
    """Extracts HTTP throughput, P50/P95/P99, system error rate, and separates HTTP 409 business rejections (F05.6)."""
    if not stats_csv_path.is_file():
        raise FileNotFoundError(f"Missing Locust stats CSV: {stats_csv_path}")
    rows_by_name: dict[str, dict] = {}
    http_rows: list[dict] = []
    with stats_csv_path.open("r", encoding="utf-8", newline="") as fh:
        for row in csv.DictReader(fh):
            name = (row.get("Name") or "").strip()
            rtype = (row.get("Type") or "").strip()
            rows_by_name[name] = row
            if name != "Aggregated" and rtype != "BIZ":
                http_rows.append(row)

    agg = rows_by_name.get("Aggregated")
    if agg is None:
        raise ValueError(f"Missing Aggregated row in {stats_csv_path}")

    biz_201 = int(float(rows_by_name["K07_BIZ_201_SUCCESS"]["Request Count"])) if "K07_BIZ_201_SUCCESS" in rows_by_name else None
    biz_409 = int(float(rows_by_name["K07_BIZ_409_REJECTED"]["Request Count"])) if "K07_BIZ_409_REJECTED" in rows_by_name else 0

    if http_rows:
        total_http = sum(int(float(r.get("Request Count") or 0)) for r in http_rows)
        sys_failures = sum(int(float(r.get("Failure Count") or 0)) for r in http_rows)
        primary_row = http_rows[0] if len(http_rows) == 1 else agg
    else:
        total_http = int(float(agg.get("Request Count") or 0))
        sys_failures = int(float(agg.get("Failure Count") or 0))
        primary_row = agg

    dur = max(0.001, float(duration_seconds))
    http_rps = round(total_http / dur, 2)
    if biz_201 is not None:
        biz_success_count = biz_201
    else:
        biz_success_count = max(0, total_http - sys_failures - biz_409)
    biz_ops_per_sec = round(biz_success_count / dur, 2)
    sys_err_pct = round((sys_failures / total_http) * 100.0, 4) if total_http > 0 else 0.0
    biz_rej_pct = round((biz_409 / total_http) * 100.0, 4) if total_http > 0 else 0.0

    def _pct_val(r: dict, col: str) -> float:
        raw = r.get(col)
        return round(float(raw), 2) if raw not in (None, "", "N/A") else 0.0

    return {
        "http_requests": total_http,
        "system_failures": sys_failures,
        "business_success_count": biz_success_count,
        "business_rejection_409_count": biz_409,
        "http_throughput_rps": http_rps,
        "successful_business_ops_per_sec": biz_ops_per_sec,
        "p50_ms": _pct_val(primary_row, "50%"),
        "p95_ms": _pct_val(primary_row, "95%"),
        "p99_ms": _pct_val(primary_row, "99%"),
        "system_error_rate_pct": sys_err_pct,
        "business_rejection_rate_pct": biz_rej_pct,
    }


def aggregate_repetitions(reps: list[dict]) -> dict:
    """Computes median and dispersion (min, max, stdev) across repetitions without hiding variance."""
    def _stat(key: str, subdict: str | None = None):
        vals = []
        for r in reps:
            src = r.get(subdict) if subdict else r
            v = src.get(key) if isinstance(src, dict) else None
            if v is not None:
                vals.append(float(v))
        if not vals:
            return None
        return {
            "median": round(statistics.median(vals), 4),
            "min": round(min(vals), 4),
            "max": round(max(vals), 4),
            "stdev": round(statistics.stdev(vals), 4) if len(vals) >= 2 else 0.0,
        }

    return {
        "repetition_count": len(reps),
        "http_throughput_rps": _stat("http_throughput_rps", "locust"),
        "successful_business_ops_per_sec": _stat("successful_business_ops_per_sec", "locust"),
        "p50_ms": _stat("p50_ms", "locust"),
        "p95_ms": _stat("p95_ms", "locust"),
        "p99_ms": _stat("p99_ms", "locust"),
        "system_error_rate_pct": _stat("system_error_rate_pct", "locust"),
        "business_rejection_rate_pct": _stat("business_rejection_rate_pct", "locust"),
        "jvm_cpu_host_avg_pct": _stat("jvm_cpu_host_avg_pct", "resources"),
        "jvm_memory_peak_mib": _stat("jvm_memory_peak_mib", "resources"),
        "mysql_cpu_host_avg_pct": _stat("mysql_cpu_host_avg_pct", "resources"),
        "mysql_memory_peak_mib": _stat("mysql_memory_peak_mib", "resources"),
        "sql_queries": _stat("sql_queries", "telemetry_delta"),
        "cache_hit_ratio": _stat("cache_hit_ratio", "telemetry_delta"),
        "all_invariants_passed": all(r["correctness"]["all_invariants_passed"] for r in reps),
    }


def format_ab_markdown_report(summary: dict) -> str:
    """Generates a self-contained Before vs After Markdown comparison report for Phase 2 Kaggle CPU acceptance."""
    before = summary["baselines"]["before_B"]
    after = summary["baselines"]["after_C"]
    cfg = summary["experimental_parameters"]
    env_info = summary["environment"]

    def _m(agg_entry: dict | None, metric: str, digits: int = 2) -> str:
        if not agg_entry:
            return "NOT_AVAILABLE"
        node = agg_entry.get(metric)
        if not node or node.get("median") is None:
            return "NOT_AVAILABLE"
        return f"{node['median']:.{digits}f}"

    def _delta(b_entry: dict | None, a_entry: dict | None, metric: str) -> str:
        b_node = (b_entry or {}).get(metric)
        a_node = (a_entry or {}).get(metric)
        if not b_node or not a_node or b_node.get("median") in (None, 0) or a_node.get("median") is None:
            return "N/A"
        pct = ((a_node["median"] - b_node["median"]) / b_node["median"]) * 100.0
        return f"{pct:+.1f}%"

    lines = [
        "# Store KTPM — Phase 2 Kaggle CPU + MySQL 8 Before/After Benchmark Report (F05)",
        "",
        "## 1. Provenance & Fixed Experimental Conditions",
        "",
        f"- **Generated UTC**: `{summary['generated_at_utc']}`",
        f"- **Environment**: `{env_info['description']}` (`{env_info['cpu_count']}` vCPUs, `{env_info['memory_gb']}` GiB RAM)",
        f"- **Java / MySQL / Locust**: `{env_info['java_version']}` · `MySQL {env_info['mysql_version']}` · `{env_info['locust_version']}`",
        f"- **JVM Heap & DB Pool**: `{cfg['jvm_heap']}` · `HikariCP Pool={cfg['total_connection_budget']}`",
        f"- **Dataset & Load**: `{cfg['catalog_products']}` catalog products · `{cfg['users']}` concurrent users · spawn rate `{cfg['spawn_rate']}/s`",
        f"- **Timing**: warm-up `{cfg['warmup_seconds']}s` · measurement `{cfg['measure_seconds']}s` × `{cfg['repetitions']}` repetitions (`{cfg['mode_tier']}`)",
        f"- **Historical Baseline A Reference**: `{DEFAULT_BASELINE_A_SHA}`",
        f"- **Before (Baseline B)**: `{before['commit_sha']}` (`JAR SHA-256: {before['artifact_jar_sha256']}`)",
        f"- **After (Phase 2 Candidate C)**: `{after['commit_sha']}` (`JAR SHA-256: {after['artifact_jar_sha256']}`)",
        "",
        "## 2. Median Throughput, P95/P99 Latency & Correctness Across K01–K10",
        "",
        "| Workload | Description | Before HTTP RPS | After HTTP RPS | Δ RPS | Before Biz Ops/s | After Biz Ops/s | Before P95 (ms) | After P95 (ms) | After Cache Hit | Invariants |",
        "|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|",
    ]
    for wid, desc, _ in KAGGLE_AB_WORKLOADS:
        bw = before["workloads"].get(wid, {}).get("summary")
        aw = after["workloads"].get(wid, {}).get("summary")
        inv_ok = (
            bool(bw and bw.get("all_invariants_passed"))
            and bool(aw and aw.get("all_invariants_passed"))
        )
        lines.append(
            f"| `{wid}` | {desc} | {_m(bw, 'http_throughput_rps')} | {_m(aw, 'http_throughput_rps')} | "
            f"{_delta(bw, aw, 'http_throughput_rps')} | {_m(bw, 'successful_business_ops_per_sec')} | "
            f"{_m(aw, 'successful_business_ops_per_sec')} | {_m(bw, 'p95_ms')} | {_m(aw, 'p95_ms')} | "
            f"{_m(aw, 'cache_hit_ratio', 4)} | `{'PASS' if inv_ok else 'CHECK'}` |"
        )
    lines.extend([
        "",
        "### 2.2. P50 / P99 Latency, Error Rate & Resource Consumption (JVM & MySQL CPU/RAM)",
        "",
        "| Workload | Before P50 (ms) | After P50 (ms) | Before P99 (ms) | After P99 (ms) | Before Sys Err % | After Sys Err % | Before JVM CPU / RAM (MiB) | After JVM CPU / RAM (MiB) | Before MySQL CPU / RAM (MiB) | After MySQL CPU / RAM (MiB) |",
        "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|",
    ])
    for wid, _, _ in KAGGLE_AB_WORKLOADS:
        bw = before["workloads"].get(wid, {}).get("summary")
        aw = after["workloads"].get(wid, {}).get("summary")
        lines.append(
            f"| `{wid}` | {_m(bw, 'p50_ms')} | {_m(aw, 'p50_ms')} | {_m(bw, 'p99_ms')} | {_m(aw, 'p99_ms')} | "
            f"{_m(bw, 'system_error_rate_pct', 4)} | {_m(aw, 'system_error_rate_pct', 4)} | "
            f"{_m(bw, 'jvm_cpu_host_avg_pct')}% / {_m(bw, 'jvm_memory_peak_mib')} | "
            f"{_m(aw, 'jvm_cpu_host_avg_pct')}% / {_m(aw, 'jvm_memory_peak_mib')} | "
            f"{_m(bw, 'mysql_cpu_host_avg_pct')}% / {_m(bw, 'mysql_memory_peak_mib')} | "
            f"{_m(aw, 'mysql_cpu_host_avg_pct')}% / {_m(aw, 'mysql_memory_peak_mib')} |"
        )
    lines.extend([
        "",
        "## 3. Correctness & Contention Notes",
        "",
        "- `K07` separates HTTP `201` order creations (`Biz Ops/s`) from valid HTTP `409` out-of-stock rejections; neither baseline allows negative stock.",
        "- `K08` replays committed `(userId, Idempotency-Key)` pairs and verifies zero extra order rows or stock deductions in MySQL.",
        "- Metrics unavailable on `Baseline B` (such as `/api/internal/telemetry` SQL/cache counters introduced in Phase 2 hardening) are reported as `NOT_AVAILABLE` (`null` in JSON), never `0`.",
        "",
    ])
    return "\n".join(lines)


def seed_ab_catalog_and_hot_product(admin_token: str, catalog_size: int) -> tuple[list[int], int]:
    keywords = ("Keyboard", "Mouse", "Monitor", "Laptop", "Headset")
    for idx in range(1, catalog_size + 1):
        kw = keywords[idx % len(keywords)]
        api_post(
            "/api/products",
            {
                "sku": f"KAGGLE-CAT-{idx:04d}",
                "name": f"{kw} Kaggle Benchmark {idx}",
                "description": "Phase 2 comparative catalog product",
                "price": 100000 + (idx * 500),
                "stockQuantity": 20000,
            },
            expected=201,
            token=admin_token,
        )
    hot = api_post(
        "/api/products",
        {
            "sku": f"KAGGLE-HOT-{uuid.uuid4().hex[:8].upper()}",
            "name": "Hot Contention Flash-Sale Item",
            "description": "Fixed stock=50 contention target for K07",
            "price": 250000,
            "stockQuantity": HOT_PRODUCT_INITIAL_STOCK,
        },
        expected=201,
        token=admin_token,
    )
    with DIRECT_OPENER.open(HOST + "/api/products?page=0&size=50", timeout=30) as response:
        public_ids = [item["id"] for item in json.load(response)["items"]]
    if not public_ids:
        raise RuntimeError("No public products returned after catalog seeding")
    return public_ids, int(hot["id"])


def reset_hot_product_stock_in_mysql(hot_product_id: int, target_stock: int = HOT_PRODUCT_INITIAL_STOCK) -> None:
    """Restores hot product stock AND records an matching ADJUSTMENT_IN movement so stock conservation stays exact."""
    cur_raw = mysql(f"SELECT stock_quantity FROM single_store_team.products WHERE id={int(hot_product_id)}")
    current_stock = int(cur_raw) if cur_raw else 0
    delta = target_stock - current_stock
    if delta == 0:
        return
    mtype = "ADJUSTMENT_IN" if delta > 0 else "ADJUSTMENT_OUT"
    mysql(
        f"START TRANSACTION; "
        f"UPDATE single_store_team.products SET stock_quantity={target_stock} WHERE id={int(hot_product_id)}; "
        f"INSERT INTO single_store_team.inventory_movements "
        f"(product_id, order_id, movement_type, quantity_change, stock_before, stock_after, reference_code, note) "
        f"VALUES ({int(hot_product_id)}, NULL, '{mtype}', {delta}, {current_stock}, {target_stock}, "
        f"'K07-RESET', 'Benchmark repetition stock reset'); "
        f"COMMIT;"
    )


def run_locust_once(
    locustfile_path: Path,
    fixture_path: Path,
    csv_prefix: Path,
    log_path: Path,
    workload_id: str,
    users: int,
    spawn_rate: int,
    seconds: int,
) -> int:
    cmd = [
        sys.executable,
        "-m",
        "locust",
        "-f",
        str(locustfile_path),
        "--headless",
        "--host",
        HOST,
        "-u",
        str(users),
        "-r",
        str(spawn_rate),
        "-t",
        f"{seconds}s",
        "--csv",
        str(csv_prefix),
    ]
    env = {
        **os.environ,
        "LOAD_FIXTURES_PATH": str(fixture_path),
        "KAGGLE_WORKLOAD_ID": workload_id,
    }
    with log_path.open("w", encoding="utf-8") as log_fh:
        completed = subprocess.run(
            cmd,
            cwd=REPO,
            env=env,
            stdout=log_fh,
            stderr=subprocess.STDOUT,
            check=False,
            timeout=seconds + 120,
        )
    return completed.returncode


def run_single_baseline_ab(
    label: str,
    commit_sha: str,
    out_dir: Path,
    database_password: str,
    args: argparse.Namespace,
) -> dict:
    out_dir.mkdir(parents=True, exist_ok=True)
    wt_dir = Path(tempfile.mkdtemp(prefix=f"kaggle-wt-{label}-"))
    subprocess.run(["git", "worktree", "remove", "--force", str(wt_dir)], cwd=REPO, check=False)
    shutil.rmtree(wt_dir, ignore_errors=True)
    run(["git", "worktree", "add", "--detach", str(wt_dir), commit_sha], cwd=REPO)

    locustfile_path = REPO / "performance" / "hotspot_locustfile.py"
    deep_page_index = max(10, (args.catalog_size // 20) - 25)
    process = None
    api_log = None
    fixture_path = None
    try:
        resolved_sha = output(["git", "rev-parse", "HEAD"], cwd=wt_dir)
        jar_path, jar_sha256 = build_jar_for_checkout(wt_dir)

        reset_mysql_database()
        shared_jwt_secret = base64.b64encode(secrets.token_bytes(48)).decode("ascii")
        process, api_log, admin_email, admin_password, flyway_versions = launch_api_jar(
            jar_path,
            out_dir / "api_warm.log",
            database_password,
            cache_enabled=True,
            jwt_secret=shared_jwt_secret,
        )
        admin_token = api_post("/api/auth/login", {"email": admin_email, "password": admin_password})["accessToken"]
        public_ids, hot_product_id = seed_ab_catalog_and_hot_product(admin_token, args.catalog_size)
        fixtures = prepare_fixtures(
            args.users,
            admin_token,
            public_ids,
            hot_product_id=hot_product_id,
            deep_page_index=deep_page_index,
            seed_history_and_replay=True,
        )
        fixture_path = out_dir / "fixtures.json"
        fixture_path.write_text(json.dumps(fixtures), encoding="utf-8")

        baseline_record = {
            "label": label,
            "requested_ref": commit_sha,
            "commit_sha": resolved_sha,
            "flyway_versions": flyway_versions,
            "artifact_jar": jar_path.name,
            "artifact_jar_sha256": jar_sha256,
            "workloads": {},
        }
        current_cache_mode = True

        for wid, desc, want_cache in KAGGLE_AB_WORKLOADS:
            if want_cache != current_cache_mode:
                stop_process_cleanly(process, api_log)
                process, api_log, _, _, _ = launch_api_jar(
                    jar_path,
                    out_dir / f"api_{'cache_on' if want_cache else 'cache_off'}.log",
                    database_password,
                    cache_enabled=want_cache,
                    jwt_secret=shared_jwt_secret,
                    admin_email=admin_email,
                    admin_password=admin_password,
                )
                current_cache_mode = want_cache

            print(f"[{label} @ {resolved_sha[:10]}] Running {wid} ({desc})", flush=True)
            w_dir = out_dir / wid
            w_dir.mkdir(parents=True, exist_ok=True)

            if wid == "K07":
                reset_hot_product_stock_in_mysql(hot_product_id, HOT_PRODUCT_INITIAL_STOCK)

            # Untimed warm-up (skipped for K10_COLD so cold/uncached behavior is genuine)
            if wid != "K10_COLD" and args.warmup_seconds > 0:
                warm_wid = "K01" if wid == "K07" else wid
                run_locust_once(
                    locustfile_path,
                    fixture_path,
                    w_dir / "warmup",
                    w_dir / "warmup.log",
                    warm_wid,
                    min(args.users, 10),
                    min(args.spawn_rate, 5),
                    args.warmup_seconds,
                )

            rep_results = []
            for rep in range(1, args.repetitions + 1):
                if wid == "K07":
                    reset_hot_product_stock_in_mysql(hot_product_id, HOT_PRODUCT_INITIAL_STOCK)
                orders_before_rep = int(mysql("SELECT COUNT(*) FROM single_store_team.orders"))
                tel_before = read_internal_telemetry()
                stop_sampler = threading.Event()
                res_stats: dict = {}
                sampler = threading.Thread(
                    target=sample_host_processes_during, args=(process.pid, stop_sampler, res_stats), daemon=True
                )
                sampler.start()
                csv_prefix = w_dir / f"rep{rep}"
                try:
                    rc = run_locust_once(
                        locustfile_path,
                        fixture_path,
                        csv_prefix,
                        w_dir / f"rep{rep}_locust.log",
                        wid,
                        args.users,
                        args.spawn_rate,
                        args.measure_seconds,
                    )
                finally:
                    stop_sampler.set()
                    sampler.join(timeout=3.0)

                if rc != 0:
                    raise RuntimeError(f"Locust failed on {label}/{wid} rep {rep} (rc={rc})")

                tel_after = read_internal_telemetry()
                invariants = verify_mysql_correctness_invariants()
                orders_after_rep = invariants["total_orders_in_db"]
                if wid == "K08" and orders_after_rep != orders_before_rep:
                    raise RuntimeError(
                        f"Idempotency replay invariant failed on {label}/K08: orders grew from {orders_before_rep} to {orders_after_rep}"
                    )
                if wid == "K07" and (orders_after_rep - orders_before_rep) > HOT_PRODUCT_INITIAL_STOCK:
                    raise RuntimeError(
                        f"Oversell invariant failed on {label}/K07: sold {orders_after_rep - orders_before_rep} > {HOT_PRODUCT_INITIAL_STOCK}"
                    )

                locust_metrics = parse_locust_stats_csv(
                    w_dir / f"rep{rep}_stats.csv", args.measure_seconds
                )
                rep_results.append({
                    "repetition": rep,
                    "locust": locust_metrics,
                    "telemetry_delta": compute_telemetry_delta(tel_before, tel_after),
                    "resources": res_stats,
                    "correctness": invariants,
                    "orders_created_delta": orders_after_rep - orders_before_rep,
                })

            baseline_record["workloads"][wid] = {
                "description": desc,
                "cache_enabled": want_cache,
                "repetitions": rep_results,
                "summary": aggregate_repetitions(rep_results),
            }
        return baseline_record
    finally:
        if fixture_path is not None:
            fixture_path.unlink(missing_ok=True)
        stop_process_cleanly(process, api_log)
        subprocess.run(["git", "worktree", "remove", "--force", str(wt_dir)], cwd=REPO, check=False)
        shutil.rmtree(wt_dir, ignore_errors=True)


def run_ab_comparison(args: argparse.Namespace) -> Path:
    if not WORKING.is_dir() or getattr(os, "geteuid", lambda: -1)() != 0 or platform.system() != "Linux":
        raise RuntimeError("Only run this script as root inside a Kaggle Linux CPU notebook")
    if output(["git", "status", "--porcelain"]):
        raise RuntimeError("Commit source changes before benchmarking; use a clean Git checkout")

    if args.quick:
        args.warmup_seconds = 5
        args.measure_seconds = 15
        args.repetitions = 1
        args.catalog_size = 400
        args.users = 10
        mode_tier = "QUICK_RUNNER_SMOKE"
    else:
        mode_tier = "OFFICIAL_KAGGLE_PHASE2_AB"

    run_dir = WORKING / "single_store_load" / ("phase2_ab_" + datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ"))
    run_dir.mkdir(parents=True, exist_ok=False)
    print(f"Kaggle Phase 2 A/B evidence directory: {run_dir}", flush=True)

    prepare_system()
    database_password, mysql_version = prepare_mysql(allow_drop_reset=True)

    before_res = run_single_baseline_ab(
        "before_B", args.before_sha, run_dir / "before_B", database_password, args
    )
    after_res = run_single_baseline_ab(
        "after_C", args.after_sha, run_dir / "after_C", database_password, args
    )

    summary = {
        "generated_at_utc": datetime.now(timezone.utc).isoformat(),
        "runner_git_commit": output(["git", "rev-parse", "HEAD"]),
        "historical_baseline_a_reference": DEFAULT_BASELINE_A_SHA,
        "environment": {
            "description": "Kaggle CPU Notebook (Linux single-VM, MySQL 8.x + Java 21, no Docker daemon)",
            "cpu_count": os.cpu_count(),
            "memory_gb": memory_gb(),
            "java_version": output(["java", "-version"]).splitlines()[0],
            "mysql_version": mysql_version,
            "locust_version": output([sys.executable, "-m", "locust", "--version"]),
            "unverified_topologies_no_docker_on_kaggle": [
                "ARCH-2-DOCKER-GATEWAY (Nginx reverse-proxy container)",
                "ARCH-3-DOCKER-BFF (Next.js standalone container)",
                "ARCH-4-MYSQL-INTEGRATED (multi-mysqld GTID Primary-Replica containers)",
                "ARCH-5-MYSQL-INTEGRATED (6-container Docker Compose cluster)",
            ],
        },
        "experimental_parameters": {
            "mode_tier": mode_tier,
            "jvm_heap": " ".join(JVM_HEAP_ARGS),
            "total_connection_budget": TOTAL_CONNECTION_BUDGET,
            "catalog_products": args.catalog_size,
            "users": args.users,
            "spawn_rate": args.spawn_rate,
            "warmup_seconds": args.warmup_seconds,
            "measure_seconds": args.measure_seconds,
            "repetitions": args.repetitions,
        },
        "baselines": {
            "before_B": before_res,
            "after_C": after_res,
        },
    }

    raw_json_path = run_dir / "ab_comparison_raw.json"
    raw_json_path.write_text(json.dumps(summary, indent=2), encoding="utf-8")
    md_report_path = run_dir / "AB_COMPARISON_REPORT.md"
    md_report_path.write_text(format_ab_markdown_report(summary), encoding="utf-8")
    print(f"Completed Phase 2 A/B benchmark. Raw JSON: {raw_json_path} | Report: {md_report_path}", flush=True)
    return run_dir


def run_phases(run_dir, metadata, admin_email, admin_password, jvm_pid: int):
    admin_token = api_post("/api/auth/login", {"email": admin_email, "password": admin_password})["accessToken"]
    for idx in range(1, 501):
        api_post(
            "/api/products",
            {
                "sku": f"KAGGLE-CAT-{idx:04d}",
                "name": f"Sản phẩm danh mục Kaggle {idx}",
                "description": "Catalog benchmark item",
                "price": 100000 + (idx * 500),
                "stockQuantity": 10000,
            },
            expected=201,
            token=admin_token,
        )

    with DIRECT_OPENER.open(HOST + "/api/products?page=0&size=20", timeout=30) as response:
        public_product_ids = [item["id"] for item in json.load(response)["items"]]
    if not public_product_ids:
        raise RuntimeError("No products available for detail GET task")

    for w in range(30):
        with DIRECT_OPENER.open(HOST + f"/api/products?page={w % 5}&size=20", timeout=10) as _:
            pass

    only_smoke = os.environ.get("LOAD_SMOKE_ONLY") == "1"
    for phase, users, seconds in PHASES:
        if only_smoke and phase != "smoke":
            break
        fixtures = prepare_fixtures(users, admin_token, public_product_ids)
        prefix = run_dir / phase
        command = [
            sys.executable,
            "-m",
            "locust",
            "-f",
            str(REPO / "performance/locustfile.py"),
            "--headless",
            "--host",
            HOST,
            "-u",
            str(users),
            "-r",
            "5",
            "-t",
            f"{seconds}s",
            "--csv",
            str(prefix),
            "--csv-full-history",
            "--html",
            str(run_dir / f"{phase}_report.html"),
        ]
        print(f"Starting {phase}: {users} users for {seconds}s", flush=True)
        fixture_path = None
        tel_before = read_internal_telemetry()
        stop_sampler = threading.Event()
        resource_stats: dict = {}
        sampler_thread = threading.Thread(
            target=sample_host_processes_during, args=(jvm_pid, stop_sampler, resource_stats), daemon=True
        )
        sampler_thread.start()
        try:
            with tempfile.NamedTemporaryFile(
                mode="w", encoding="utf-8", suffix=".json", prefix="single-store-load-fixtures-", delete=False
            ) as fixture_file:
                json.dump(fixtures, fixture_file)
                fixture_path = Path(fixture_file.name)
            env = {**os.environ, "LOAD_FIXTURES_PATH": str(fixture_path)}
            with (run_dir / f"{phase}_locust.log").open("w", encoding="utf-8") as log:
                finished = subprocess.run(
                    command, cwd=REPO, env=env, stdout=log, stderr=subprocess.STDOUT, check=False, timeout=seconds + 120
                )
        finally:
            stop_sampler.set()
            sampler_thread.join(timeout=3.0)
            if fixture_path is not None:
                fixture_path.unlink(missing_ok=True)

        tel_after = read_internal_telemetry()
        invariants = verify_mysql_correctness_invariants()

        metadata["phases"][phase] = {
            "users": users,
            "duration_seconds": seconds,
            "exit_code": finished.returncode,
            "telemetry_delta": compute_telemetry_delta(tel_before, tel_after),
            "resources": resource_stats,
            "correctness": invariants,
        }
        (run_dir / "metadata.json").write_text(json.dumps(metadata, indent=2), encoding="utf-8")
        build_report(run_dir)
        if finished.returncode:
            raise RuntimeError(f"Locust {phase} failed; inspect {phase}_locust.log and REPORT.md")
        if phase == "main":
            main_result = next(item for item in build_report(run_dir) if item["phase"] == "main")
            if main_result["failures"]:
                metadata["high_skipped_reason"] = "Main phase had failed requests"
                (run_dir / "metadata.json").write_text(json.dumps(metadata, indent=2), encoding="utf-8")
                break


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Kaggle CPU + MySQL 8 Phase 2 Load & A/B Comparative Runner")
    parser.add_argument("--compare-ab", action="store_true", help="Run Before (Baseline B) vs After (Candidate C) K01..K10 suite")
    parser.add_argument("--before-sha", default=DEFAULT_BEFORE_B_SHA, help="Full commit SHA for Baseline B (Before)")
    parser.add_argument("--after-sha", default=DEFAULT_AFTER_C_SHA, help="Full commit SHA for Phase 2 Candidate C (After)")
    parser.add_argument("--warmup-seconds", type=int, default=30, help="Untimed warm-up duration per workload (30-60s)")
    parser.add_argument("--measure-seconds", type=int, default=60, help="Measured Locust duration per repetition (60-120s)")
    parser.add_argument("--repetitions", type=int, default=3, help="Number of measured repetitions per workload (>= 3)")
    parser.add_argument("--users", type=int, default=30, help="Concurrent Locust users")
    parser.add_argument("--spawn-rate", type=int, default=10, help="Locust user spawn rate per second")
    parser.add_argument("--catalog-size", type=int, default=2000, help="Seeded catalog product count")
    parser.add_argument("--quick", action="store_true", help="Quick smoke mode to validate runner setup")
    return parser


def main(argv: list[str] | None = None):
    args = build_arg_parser().parse_args(argv)
    if args.compare_ab:
        run_ab_comparison(args)
        return

    if not WORKING.is_dir() or getattr(os, "geteuid", lambda: -1)() != 0 or platform.system() != "Linux":
        raise RuntimeError("Only run this script as root inside a Kaggle Linux CPU notebook")
    if output(["git", "status", "--porcelain"]):
        raise RuntimeError("Commit source changes before benchmarking; use a clean Git checkout")

    cache_enabled = os.environ.get("KAGGLE_CACHE_ENABLED", "1") != "0"
    with_sidecar = os.environ.get("KAGGLE_WITH_SIDECAR", "1") != "0"
    run_dir = WORKING / "single_store_load" / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    run_dir.mkdir(parents=True, exist_ok=False)
    print(f"Evidence directory: {run_dir}", flush=True)
    process = None
    sidecar_proc = None
    api_log = None
    try:
        prepare_system()
        database_password, mysql_version = prepare_mysql()
        process, api_log, admin_email, admin_password, jar_name, jar_sha256 = start_api(
            run_dir, database_password, cache_enabled=cache_enabled
        )
        if with_sidecar and (REPO / "deploy" / "sidecar" / "telemetry_collector.py").is_file():
            sidecar_env = {
                **os.environ,
                "SIDECAR_TARGET_URL": f"{HOST}/api/internal/telemetry",
                "SIDECAR_INTERVAL_SEC": "5",
                "SIDECAR_LOG_PATH": str(run_dir / "sidecar-telemetry.jsonl"),
            }
            sidecar_proc = subprocess.Popen(
                [sys.executable, str(REPO / "deploy" / "sidecar" / "telemetry_collector.py")],
                cwd=REPO,
                env=sidecar_env,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )

        metadata = {
            "started_at_utc": datetime.now(timezone.utc).isoformat(),
            "environment": "Kaggle CPU Notebook (Linux single-VM, no Docker daemon)",
            "git_commit": output(["git", "rev-parse", "HEAD"]),
            "working_tree_clean": True,
            "artifact_jar": jar_name,
            "artifact_jar_sha256": jar_sha256,
            "jvm_heap": " ".join(JVM_HEAP_ARGS),
            "total_connection_budget": TOTAL_CONNECTION_BUDGET,
            "product_cache_enabled": cache_enabled,
            "telemetry_sidecar_enabled": with_sidecar,
            "cpu_count": os.cpu_count(),
            "memory_gb": memory_gb(),
            "java_version": output(["java", "-version"]).splitlines()[0],
            "mysql_version": mysql_version,
            "locust_version": output([sys.executable, "-m", "locust", "--version"]),
            "kaggle_verified_topology": "MySQL 8.x Single-Primary + Spring Boot 3.5 (Java 21, Pool=20) + Python Telemetry Sidecar",
            "unverified_topologies_no_docker_on_kaggle": [
                "ARCH-2-DOCKER-GATEWAY (Nginx reverse-proxy container)",
                "ARCH-3-DOCKER-BFF (Next.js standalone container)",
                "ARCH-4-MYSQL-INTEGRATED (multi-mysqld GTID Primary-Replica containers)",
                "ARCH-5-MYSQL-INTEGRATED (6-container Docker Compose cluster)",
            ],
            "phases": {},
        }
        (run_dir / "metadata.json").write_text(json.dumps(metadata, indent=2), encoding="utf-8")
        run_phases(run_dir, metadata, admin_email, admin_password, process.pid)
        print(f"Finished. Download {run_dir} (CSV, HTML, metadata.json, logs, REPORT.md).", flush=True)
    finally:
        if sidecar_proc is not None:
            sidecar_proc.terminate()
            try:
                sidecar_proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                sidecar_proc.kill()
        stop_process_cleanly(process, api_log)


if __name__ == "__main__":
    main()
