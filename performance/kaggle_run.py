"""Run a reproducible Single Store Team MySQL 8 + Java 21 load test inside a fresh Kaggle CPU notebook (R06).

This deliberately refuses to run outside Kaggle (`/kaggle/working` Linux root) or against an existing schema.
Because Kaggle CPU notebooks do not provide a Docker daemon, it runs MySQL 8.x, Spring Boot 3.5 (Java 21),
and optional Python Telemetry Sidecar directly as Linux processes, and explicitly records multi-container
topologies (`Nginx Gateway`, `Next.js BFF`, `MySQL Primary-Replica`) as unverified in Kaggle single-VM mode.
"""

from datetime import datetime, timezone
import base64
import hashlib
import json
import os
from pathlib import Path
import platform
import secrets
import statistics
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
import uuid

from report import build_report


REPO = Path(__file__).resolve().parent.parent
WORKING = Path("/kaggle/working")
HOST = "http://127.0.0.1:18080"
TOTAL_CONNECTION_BUDGET = 20
JVM_HEAP_ARGS = ("-Xms512m", "-Xmx1024m")
PHASES = (
    ("smoke", 5, 60),
    ("baseline", 10, 120),
    ("main", 30, 300),
    ("high", 60, 300),
)
DIRECT_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def run(command, **kwargs):
    print("Running:", " ".join(str(part) for part in command), flush=True)
    return subprocess.run(command, check=True, cwd=REPO, **kwargs)


def output(command):
    return subprocess.check_output(command, cwd=REPO, text=True, stderr=subprocess.STDOUT).strip()


def mysql(sql):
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


def prepare_mysql():
    version = mysql("SELECT VERSION()")
    if not version.startswith("8."):
        raise RuntimeError(f"Expected MySQL 8.x, found {version}")
    database_password = secrets.token_urlsafe(24)
    mysql("CREATE DATABASE IF NOT EXISTS single_store_team CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci")
    existing = int(
        mysql("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='single_store_team'")
    )
    if existing:
        raise RuntimeError("single_store_team is not empty; use a fresh Kaggle session")
    for host in ("localhost", "127.0.0.1"):
        mysql(
            f"CREATE USER IF NOT EXISTS 'load_user'@'{host}' IDENTIFIED BY '{database_password}'; "
            f"GRANT ALL PRIVILEGES ON single_store_team.* TO 'load_user'@'{host}'"
        )
    return database_password, version


def read_internal_telemetry() -> dict:
    try:
        with DIRECT_OPENER.open(HOST + "/api/internal/telemetry", timeout=3) as resp:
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


def verify_mysql_correctness_invariants() -> dict:
    """R06.8.5 & R05.7.4: Verify DB-level stock conservation, idempotency, and referential integrity."""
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


def start_api(run_dir, database_password, cache_enabled: bool = True):
    run(["bash", "./mvnw", "-B", "-Dmaven.test.skip=true", "package"])
    jars = [
        item for item in (REPO / "target").glob("single-store-service-*.jar")
        if not item.name.endswith(".original")
    ]
    if len(jars) != 1:
        raise RuntimeError(f"Expected one Spring Boot JAR, found {jars}")
    jar_path = jars[0]
    jar_sha256 = hashlib.sha256(jar_path.read_bytes()).hexdigest()

    admin_email = f"load-admin-{secrets.token_hex(5)}@example.com"
    admin_password = "Aa1!" + secrets.token_urlsafe(16)
    jwt_secret = base64.b64encode(secrets.token_bytes(48)).decode("ascii")
    env = {
        **os.environ,
        "SPRING_PROFILES_ACTIVE": "mysql,benchmark",
        "SERVER_PORT": "18080",
        "DB_URL": "jdbc:mysql://127.0.0.1:3306/single_store_team?useUnicode=true&characterEncoding=UTF-8&serverTimezone=UTC&useSSL=false&allowPublicKeyRetrieval=true",
        "DB_USERNAME": "load_user",
        "DB_PASSWORD": database_password,
        "DB_POOL_MAX_SIZE": str(TOTAL_CONNECTION_BUDGET),
        "PRODUCT_CACHE_ENABLED": "true" if cache_enabled else "false",
        "SPRING_JPA_HIBERNATE_DDL_AUTO": "validate",
        "BOOTSTRAP_ADMIN_EMAIL": admin_email,
        "BOOTSTRAP_ADMIN_PASSWORD": admin_password,
        "JWT_SECRET": jwt_secret,
    }
    api_log = (run_dir / "api.log").open("w", encoding="utf-8")
    java_bin = str(Path(os.environ["JAVA_HOME"]) / "bin/java")
    process = subprocess.Popen(
        [java_bin, *JVM_HEAP_ARGS, "-jar", str(jar_path)],
        cwd=REPO,
        env=env,
        stdout=api_log,
        stderr=subprocess.STDOUT,
    )
    try:
        for _ in range(90):
            if process.poll() is not None:
                raise RuntimeError(f"API exited early; inspect {run_dir / 'api.log'}")
            try:
                with DIRECT_OPENER.open(HOST + "/api/health", timeout=2) as response:
                    if response.status == 200:
                        break
            except (urllib.error.URLError, TimeoutError):
                pass
            time.sleep(2)
        else:
            raise RuntimeError(f"API not ready after 180 seconds; inspect {run_dir / 'api.log'}")

        versions = mysql(
            "SELECT GROUP_CONCAT(version ORDER BY installed_rank) "
            "FROM single_store_team.flyway_schema_history WHERE success=1"
        )
        if versions != "1,2,3,4":
            raise RuntimeError(f"Expected Flyway V1..V4, got: {versions}")
        tables = int(
            mysql(
                "SELECT COUNT(*) FROM information_schema.tables "
                "WHERE table_schema='single_store_team' AND table_name IN "
                "('users','products','orders','order_items','cart_items','inventory_movements','order_idempotency')"
            )
        )
        if tables != 7:
            raise RuntimeError(f"Expected 7 business tables, got {tables}")
        return process, api_log, admin_email, admin_password, jar_path.name, jar_sha256
    except Exception:
        process.terminate()
        process.wait(timeout=15)
        api_log.close()
        raise


def memory_gb():
    for line in Path("/proc/meminfo").read_text().splitlines():
        if line.startswith("MemTotal:"):
            return round(int(line.split()[1]) / 1024 / 1024, 2)
    return "unknown"


def api_post(path, body, expected=200, token=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    request = urllib.request.Request(
        HOST + path, data=json.dumps(body).encode("utf-8"), headers=headers, method="POST"
    )
    try:
        with DIRECT_OPENER.open(request, timeout=30) as response:
            if response.status != expected:
                raise RuntimeError(f"Setup {path}: expected {expected}, got {response.status}")
            return json.load(response)
    except urllib.error.HTTPError as error:
        raise RuntimeError(
            f"Setup {path} returned {error.code}: {error.read(300).decode('utf-8', errors='replace')}"
        ) from error


def prepare_fixtures(users, admin_token, public_product_ids):
    fixtures = []
    for _ in range(users):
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
                "stockQuantity": 100000,
            },
            expected=201,
            token=admin_token,
        )
        fixtures.append(
            {
                "email": email,
                "password": password,
                "token": token,
                "product_id": product["id"],
                "public_product_ids": public_product_ids,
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


def run_phases(run_dir, metadata, admin_email, admin_password, jvm_pid: int):
    admin_token = api_post("/api/auth/login", {"email": admin_email, "password": admin_password})["accessToken"]
    # Seed 500 baseline catalog items so catalog & detail queries reflect a realistic store catalog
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

    # 15s warm-up before timed Locust phases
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
        sql_delta = max(0, (tel_after.get("sqlQueries") or 0) - (tel_before.get("sqlQueries") or 0))
        sql_ms = round(max(0, (tel_after.get("sqlTimeUs") or 0) - (tel_before.get("sqlTimeUs") or 0)) / 1000.0, 2)
        hits_d = max(0, (tel_after.get("cacheHits") or 0) - (tel_before.get("cacheHits") or 0))
        miss_d = max(0, (tel_after.get("cacheMisses") or 0) - (tel_before.get("cacheMisses") or 0))
        hit_ratio = round(hits_d / (hits_d + miss_d), 4) if (hits_d + miss_d) > 0 else None
        invariants = verify_mysql_correctness_invariants()

        metadata["phases"][phase] = {
            "users": users,
            "duration_seconds": seconds,
            "exit_code": finished.returncode,
            "telemetry_delta": {
                "sql_queries": sql_delta,
                "sql_exec_ms": sql_ms,
                "cache_hits": hits_d,
                "cache_misses": miss_d,
                "cache_hit_ratio": hit_ratio,
            },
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


def main():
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
        if with_sidecar:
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
        if process is not None:
            process.terminate()
            try:
                process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
        if api_log is not None:
            api_log.close()


if __name__ == "__main__":
    main()
