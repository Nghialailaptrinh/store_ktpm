"""End-to-end Docker integration verifier for F02, F03, F04, F05, F06, F07, F09.

Modes:
  --mode gateway : Verifies Nginx Gatekeeper blocking, correlation ID, payload cap,
                   Customer BFF, Admin BFF (including >50th low-stock product),
                   atomic cart increment, idempotent checkout, and zero backend port bypass.
  --mode cluster : Verifies real MySQL 8.4 Primary-Replica GTID replication, schema sync,
                   replica super_read_only write rejection, Primary vs Replica SQL telemetry
                   counters, Sidecar JSONL collection, and Replica outage fail-safe + recovery.
"""
import argparse
import json
import os
import subprocess
import time
import urllib.error
import urllib.request
import uuid


EXPECTED_TABLES = {
    "users",
    "products",
    "orders",
    "order_items",
    "cart_items",
    "inventory_movements",
    "order_idempotency",
}


DIRECT_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def http_call(base_url: str, path: str, method: str = "GET", body=None, headers: dict | None = None, timeout: int = 10):
    req_headers = dict(headers or {})
    data = None
    if body is not None:
        if isinstance(body, (bytes, bytearray)):
            data = bytes(body)
        else:
            data = json.dumps(body).encode("utf-8")
            req_headers.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(f"{base_url.rstrip('/')}{path}", data=data, headers=req_headers, method=method)
    try:
        with DIRECT_OPENER.open(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8")
            parsed = json.loads(raw) if raw else None
            return resp.status, dict(resp.headers.items()), parsed
    except urllib.error.HTTPError as err:
        raw = err.read().decode("utf-8")
        try:
            parsed = json.loads(raw) if raw else None
        except json.JSONDecodeError:
            parsed = {"raw": raw}
        return err.code, dict(err.headers.items()), parsed


def poll_until(description: str, predicate, timeout_sec: float = 45.0, interval_sec: float = 1.0):
    deadline = time.monotonic() + timeout_sec
    last_err = None
    while time.monotonic() < deadline:
        try:
            val = predicate()
            if val:
                return val
        except Exception as exc:  # noqa: BLE001
            last_err = exc
        time.sleep(interval_sec)
    raise RuntimeError(f"Timed out waiting for {description} (last_err={last_err})")


def compose_cmd(project: str | None, compose_files: list[str], args: list[str]) -> list[str]:
    cmd = ["docker", "compose"]
    env_file = os.environ.get("COMPOSE_ENV_FILE")
    if env_file:
        cmd.extend(["--env-file", env_file])
    if project:
        cmd.extend(["--project-name", project])
    for f in compose_files:
        cmd.extend(["-f", f])
    cmd.extend(args)
    return cmd


def mysql_exec(
    project: str | None,
    compose_files: list[str],
    service: str,
    sql: str,
    user: str = "root",
    password_env: str = "MYSQL_ROOT_PASSWORD",
    skip_column_names: bool = True,
) -> str:
    n_flag = "-N " if skip_column_names else ""
    script = f'MYSQL_PWD="${password_env}" mysql --protocol=tcp -h127.0.0.1 -u"{user}" {n_flag}-e {json.dumps(sql)}'
    cmd = compose_cmd(project, compose_files, ["exec", "-T", service, "sh", "-c", script])
    return subprocess.check_output(cmd, text=True).strip()


def verify_gateway_flows(gateway_url: str, admin_email: str, admin_password: str) -> None:
    # 1. Gatekeeper health & correlation header propagation
    corr_id = f"verify-{uuid.uuid4().hex[:16]}"
    status, hdrs, body = http_call(gateway_url, "/gatekeeper/health", headers={"X-Request-Id": corr_id})
    if status != 200 or body.get("status") != "UP":
        raise RuntimeError(f"Gatekeeper health failed: {status} {body}")

    # 2. Gatekeeper blocks internal/sensitive paths with 403 JSON + correlation ID + real timestamp
    for forbidden_path in ("/h2-console", "/actuator", "/swagger-ui/index.html", "/v3/api-docs", "/.env", "/api/internal/telemetry"):
        st, f_hdrs, err_body = http_call(gateway_url, forbidden_path, headers={"X-Request-Id": corr_id})
        low_fh = {k.lower(): v for k, v in f_hdrs.items()}
        if (
            st != 403
            or "application/json" not in low_fh.get("content-type", "").lower()
            or not isinstance(err_body, dict)
            or err_body.get("code") != "BLOCKED_BY_GATEKEEPER"
            or err_body.get("timestamp") in (None, "", "1970-01-01T00:00:00Z")
            or low_fh.get("x-request-id") != corr_id
        ):
            raise RuntimeError(f"Gatekeeper failed to block {forbidden_path} with valid JSON contract: status={st} hdrs={low_fh} body={err_body}")

    # 3. Public /api/health returns minimal status without any internal telemetry headers
    st, health_hdrs, _ = http_call(gateway_url, "/api/health", headers={"X-Request-Id": corr_id})
    lowered_hdrs = {k.lower(): v for k, v in health_hdrs.items()}
    leaked = [k for k in lowered_hdrs if k.startswith(("x-sql-", "x-primary-", "x-replica-", "x-pool-", "x-cache-", "x-cluster-"))]
    if st != 200 or leaked:
        raise RuntimeError(f"Public /api/health leaked internal telemetry headers {leaked}: {lowered_hdrs}")
    if lowered_hdrs.get("x-request-id") != corr_id:
        raise RuntimeError(f"X-Request-Id not preserved through Gateway/API: {lowered_hdrs}")

    # 4. Oversized payload (>256 KB) on BOTH /api/auth/login and /api/products rejected with 413 JSON + correlation ID
    big_blob = b'{"email":"a@b.c","password":"' + (b"x" * 300_000) + b'"}'
    for oversized_path in ("/api/auth/login", "/api/products"):
        st, b_hdrs, big_body = http_call(
            gateway_url,
            oversized_path,
            method="POST",
            body=big_blob,
            headers={"Content-Type": "application/json", "X-Request-Id": corr_id},
        )
        low_bh = {k.lower(): v for k, v in b_hdrs.items()}
        if (
            st != 413
            or "application/json" not in low_bh.get("content-type", "").lower()
            or not isinstance(big_body, dict)
            or big_body.get("code") != "PAYLOAD_TOO_LARGE"
            or big_body.get("timestamp") in (None, "", "1970-01-01T00:00:00Z")
            or low_bh.get("x-request-id") != corr_id
            or low_bh.get("x-content-type-options") != "nosniff"
        ):
            raise RuntimeError(f"Expected 413 PAYLOAD_TOO_LARGE JSON on {oversized_path}, got {st} hdrs={low_bh} body={big_body}")

    # 4b. Backend authentication failure passes through untouched (not intercepted/replaced by Nginx)
    st_bad, bad_hdrs, bad_auth = http_call(
        gateway_url,
        "/api/auth/login",
        method="POST",
        body={"email": "nonexistent@example.test", "password": "WrongPassword123!"},
        headers={"X-Request-Id": corr_id},
    )
    if st_bad not in (400, 401) or not isinstance(bad_auth, dict) or "code" not in bad_auth or "message" not in bad_auth:
        raise RuntimeError(f"Backend auth error response was corrupted by Gateway: {st_bad} {bad_hdrs} {bad_auth}")

    # 5. Admin login through Gateway & seed >50 products + 1 critical low-stock product (#55)
    st, _, admin_login = http_call(gateway_url, "/api/auth/login", method="POST", body={"email": admin_email, "password": admin_password})
    if st != 200 or not admin_login.get("accessToken"):
        raise RuntimeError(f"Admin login via Gateway failed: {st}")
    admin_auth = {"Authorization": f"Bearer {admin_login['accessToken']}"}

    run_tag = uuid.uuid4().hex[:6].upper()
    for idx in range(52):
        st, _, _ = http_call(
            gateway_url,
            "/api/products",
            method="POST",
            headers=admin_auth,
            body={"sku": f"GW-{run_tag}-{idx:02d}", "name": f"Gateway Bulk {idx}", "description": "ok", "price": 100000, "stockQuantity": 40},
        )
        if st != 201:
            raise RuntimeError(f"Failed creating bulk product {idx}: {st}")

    low_sku = f"GW-LOW-{run_tag}"
    st, _, low_prod = http_call(
        gateway_url,
        "/api/products",
        method="POST",
        headers=admin_auth,
        body={"sku": low_sku, "name": "Gateway Low Stock #53", "description": "low", "price": 150000, "stockQuantity": 2},
    )
    if st != 201:
        raise RuntimeError(f"Failed creating low-stock product: {st}")

    # 6. Admin BFF (/bff/admin/overview) finds low-stock product beyond first 50 products!
    st, _, admin_bff = http_call(gateway_url, "/bff/admin/overview", headers=admin_auth)
    if st != 200 or admin_bff.get("degraded") is not False:
        raise RuntimeError(f"Admin BFF failed or degraded unexpectedly: {st} {admin_bff}")
    low_skus = [p["sku"] for p in (admin_bff.get("lowStockProducts") or [])]
    if low_sku not in low_skus:
        raise RuntimeError(f"Admin BFF missed low-stock product {low_sku} beyond top 50: {low_skus}")

    # 7. Customer registration, Customer BFF, atomic increment, idempotent checkout, and RBAC denial
    cust_email = f"cust-{run_tag.lower()}@example.test"
    st, _, cust_reg = http_call(
        gateway_url,
        "/api/auth/register",
        method="POST",
        body={"fullName": "Gateway Buyer", "email": cust_email, "password": "Customer@2026!"},
    )
    if st != 201 or not cust_reg.get("accessToken"):
        raise RuntimeError(f"Customer register via Gateway failed: {st}")
    cust_auth = {"Authorization": f"Bearer {cust_reg['accessToken']}"}

    # Customer cannot access Admin BFF (403)
    st, _, _ = http_call(gateway_url, "/bff/admin/overview", headers=cust_auth)
    if st != 403:
        raise RuntimeError(f"Expected 403 when customer calls Admin BFF, got {st}")

    # Atomic cart increment + Customer BFF verification
    st, _, _ = http_call(gateway_url, f"/api/cart/items/{low_prod['id']}/increment", method="POST", headers=cust_auth, body={"quantity": 1})
    if st != 200:
        raise RuntimeError(f"Atomic cart increment failed: {st}")

    st, _, store_bff = http_call(gateway_url, "/bff/customer/storefront", headers=cust_auth)
    if st != 200 or store_bff.get("authStatus") != "AUTHENTICATED" or store_bff["cartSummary"]["totalQuantity"] != 1:
        raise RuntimeError(f"Customer BFF returned unexpected cart state: {st} {store_bff}")

    # Idempotent checkout replay via Gateway
    idem_key = f"gw-idem-{uuid.uuid4()}"
    checkout_payload = {"recipientName": "GW Buyer", "recipientPhone": "0901234567", "shippingAddress": "144 Xuan Thuy"}
    st1, _, ord1 = http_call(gateway_url, "/api/cart/checkout", method="POST", headers={**cust_auth, "Idempotency-Key": idem_key}, body=checkout_payload)
    st2, _, ord2 = http_call(gateway_url, "/api/cart/checkout", method="POST", headers={**cust_auth, "Idempotency-Key": idem_key}, body=checkout_payload)
    if st1 != 201 or st2 != 201 or ord1["id"] != ord2["id"]:
        raise RuntimeError(f"Idempotent checkout via Gateway failed: {st1}/{st2} {ord1} vs {ord2}")

    # Strong-consistency order history immediately shows the newly created order
    st, _, my_orders = http_call(gateway_url, "/api/orders/me", headers=cust_auth)
    if st != 200 or not any(o["id"] == ord1["id"] for o in my_orders.get("items", [])):
        raise RuntimeError("Newly created order missing from /api/orders/me")

    # 8. Edge rate-limiting burst on /api/auth/* returns 429 RATE_LIMITED JSON + Retry-After + X-Request-Id
    saw_429 = False
    for _ in range(30):
        st_rl, rl_hdrs, rl_body = http_call(
            gateway_url,
            "/api/auth/rate-limit-probe",
            method="GET",
            headers={"X-Request-Id": corr_id},
        )
        if st_rl == 429:
            low_rl = {k.lower(): v for k, v in rl_hdrs.items()}
            if (
                "application/json" not in low_rl.get("content-type", "").lower()
                or not isinstance(rl_body, dict)
                or rl_body.get("code") != "RATE_LIMITED"
                or rl_body.get("timestamp") in (None, "", "1970-01-01T00:00:00Z")
                or low_rl.get("x-request-id") != corr_id
                or low_rl.get("retry-after") != "60"
            ):
                raise RuntimeError(f"429 response violated Gatekeeper JSON contract: hdrs={low_rl} body={rl_body}")
            saw_429 = True
            break
    if not saw_429:
        raise RuntimeError("Gatekeeper /api/auth/ rate limiter did not trigger 429 after 30 burst requests")
    # Allow 30r/m token bucket to replenish >=2 tokens before subsequent cluster/Playwright logins
    time.sleep(4.5)

    print("PASS Gateway + Gatekeeper + Customer/Admin BFF + Idempotent Checkout verification.")


def verify_upstream_down_json(project: str, compose_files: list[str], gateway_url: str) -> None:
    corr_id = f"verify-502-504-{uuid.uuid4().hex[:10]}"
    expected_codes = {502: "BAD_GATEWAY", 504: "GATEWAY_TIMEOUT"}
    subprocess.run(compose_cmd(project, compose_files, ["stop", "api"]), check=True)
    try:
        for path, method in (("/api/products", "GET"), ("/api/auth/login", "POST")):
            st, hdrs, body = http_call(
                gateway_url,
                path,
                method=method,
                body=({} if method == "POST" else None),
                headers={"X-Request-Id": corr_id},
                timeout=15,
            )
            low = {k.lower(): v for k, v in hdrs.items()}
            if (
                st not in expected_codes
                or "application/json" not in low.get("content-type", "").lower()
                or not isinstance(body, dict)
                or body.get("code") != expected_codes[st]
                or body.get("status") != st
                or body.get("timestamp") in (None, "", "1970-01-01T00:00:00Z")
                or low.get("x-request-id") != corr_id
                or low.get("x-content-type-options") != "nosniff"
            ):
                raise RuntimeError(f"Expected 502/504 JSON contract on {path}, got status={st} hdrs={low} body={body}")
    finally:
        subprocess.run(compose_cmd(project, compose_files, ["up", "-d", "--wait", "--wait-timeout", "120", "api", "gatekeeper"]), check=True)
    print("PASS Gateway 502/504 JSON error contract on upstream outage (/api/products & /api/auth/login).")


def read_internal_telemetry(project: str | None, compose_files: list[str]) -> dict:
    py_probe = (
        "import urllib.request, json; "
        "opener = urllib.request.build_opener(urllib.request.ProxyHandler({})); "
        "r = opener.open('http://127.0.0.1:8080/api/internal/telemetry', timeout=3); "
        "print(json.dumps({k.lower(): v for k, v in r.headers.items()}))"
    )
    cmd = compose_cmd(project, compose_files, ["exec", "-T", "telemetry-sidecar", "python3", "-c", py_probe])
    raw = subprocess.check_output(cmd, text=True).strip()
    return json.loads(raw)


def verify_cluster_flows(
    project: str | None,
    compose_files: list[str],
    gateway_url: str,
    admin_email: str,
    admin_password: str,
    expect_preexisting_sku: str | None = None,
) -> None:
    # 1. Verify Replica IO & SQL threads running + super_read_only=1 + all 7 Flyway tables replicated
    def replica_schema_ready():
        status_out = mysql_exec(project, compose_files, "mysql-replica", "SHOW REPLICA STATUS\\G", skip_column_names=False)
        if "Replica_IO_Running: Yes" not in status_out or "Replica_SQL_Running: Yes" not in status_out:
            return False
        tables_out = mysql_exec(
            project,
            compose_files,
            "mysql-replica",
            "SELECT table_name FROM information_schema.tables WHERE table_schema='single_store_team'",
        )
        present = set(tables_out.splitlines())
        return EXPECTED_TABLES.issubset(present)

    poll_until("MySQL Replica GTID sync & Flyway schema replication", replica_schema_ready, timeout_sec=60.0)

    if expect_preexisting_sku:
        pre_cnt = mysql_exec(
            project,
            compose_files,
            "mysql-replica",
            f"SELECT COUNT(*) FROM single_store_team.products WHERE sku='{expect_preexisting_sku}'",
        )
        if pre_cnt != "1":
            raise RuntimeError(
                f"Existing-Primary upgrade failure (H06): pre-cluster SKU {expect_preexisting_sku} missing on mysql-replica (count={pre_cnt})"
            )

    ro_flags = mysql_exec(project, compose_files, "mysql-replica", "SELECT CONCAT(@@GLOBAL.read_only, ':', @@GLOBAL.super_read_only)")
    if ro_flags != "1:1":
        raise RuntimeError(f"Replica must enforce read_only=1 and super_read_only=1, got {ro_flags}")

    # 1b. R03: Verify bootstrap completion marker, zero leftover temporary snapshot files, and idempotent re-entry
    boot_marker = subprocess.check_output(
        compose_cmd(project, compose_files, ["exec", "-T", "mysql-replica", "cat", "/var/lib/mysql/.store_ktpm_replica_bootstrap_state"]),
        text=True,
    ).strip()
    if boot_marker != "COMPLETED":
        raise RuntimeError(f"Expected replica bootstrap state COMPLETED (R03), got {boot_marker!r}")
    leftover_snaps = subprocess.check_output(
        compose_cmd(project, compose_files, ["exec", "-T", "mysql-replica", "sh", "-c", "ls /tmp/replica-snapshot.* 2>/dev/null || true"]),
        text=True,
    ).strip()
    if leftover_snaps:
        raise RuntimeError(f"Temporary snapshot file leaked on mysql-replica (R03): {leftover_snaps}")
    subprocess.run(
        compose_cmd(project, compose_files, ["exec", "-T", "mysql-replica", "/bin/sh", "/usr/local/bin/provision-cluster.sh"]),
        check=True,
    )

    # 2. Verify Replica strictly rejects application user write attempts
    app_user = os.environ.get("MYSQL_USER", "single_store_team_user")
    reject_cmd = compose_cmd(
        project,
        compose_files,
        [
            "exec",
            "-T",
            "mysql-replica",
            "sh",
            "-c",
            f'MYSQL_PWD="$MYSQL_PASSWORD" mysql --protocol=tcp -h127.0.0.1 -u"{app_user}" single_store_team '
            '-e "DELETE FROM cart_items WHERE 1=0"',
        ],
    )
    write_attempt = subprocess.run(reject_cmd, capture_output=True, text=True, check=False)
    if write_attempt.returncode == 0:
        raise RuntimeError("SECURITY/CONSISTENCY FAILURE: mysql-replica accepted a write from application user!")

    # 3. Write a new product on Primary via Gateway and prove it replicates to mysql-replica
    st, _, admin_login = http_call(gateway_url, "/api/auth/login", method="POST", body={"email": admin_email, "password": admin_password})
    if st != 200:
        raise RuntimeError(f"Admin login failed in cluster mode: {st}")
    admin_auth = {"Authorization": f"Bearer {admin_login['accessToken']}"}

    marker_sku = f"REPL-{uuid.uuid4().hex[:8].upper()}"
    st, _, created = http_call(
        gateway_url,
        "/api/products",
        method="POST",
        headers=admin_auth,
        body={"sku": marker_sku, "name": "GTID Replicated Product", "description": "cluster", "price": 220000, "stockQuantity": 15},
    )
    if st != 201:
        raise RuntimeError(f"Product creation on Primary failed: {st}")

    poll_until(
        f"product {marker_sku} replicated to mysql-replica",
        lambda: mysql_exec(
            project,
            compose_files,
            "mysql-replica",
            f"SELECT COUNT(*) FROM single_store_team.products WHERE sku='{marker_sku}'",
        )
        == "1",
        timeout_sec=20.0,
    )

    # 4. Verify Primary vs Replica SQL telemetry counters & Sidecar JSONL output
    poll_until(
        "API ReplicaHealthMonitor marks replica healthy",
        lambda: read_internal_telemetry(project, compose_files).get("x-replica-healthy") == "true",
        timeout_sec=15.0,
    )
    before_tel = read_internal_telemetry(project, compose_files)
    # Trigger uncached deep-page catalog search (EVENTUAL -> REPLICA) and dashboard summary (EVENTUAL -> REPLICA)
    st_p, _, _ = http_call(gateway_url, "/api/products?page=10&size=5")
    st_d, _, _ = http_call(gateway_url, "/api/admin/dashboard/summary", headers=admin_auth)
    if st_p != 200 or st_d != 200:
        raise RuntimeError(f"Eventual read calls failed: {st_p}, {st_d}")

    after_tel = read_internal_telemetry(project, compose_files)
    if int(after_tel["x-replica-sql-queries"]) <= int(before_tel["x-replica-sql-queries"]):
        raise RuntimeError(f"Replica SQL counter did not increment on eventual reads: {before_tel} -> {after_tel}")

    # Verify Sidecar container wrote valid JSONL telemetry
    sidecar_tail = subprocess.check_output(
        compose_cmd(project, compose_files, ["exec", "-T", "telemetry-sidecar", "sh", "-c", "tail -n 1 /tmp/api-telemetry.jsonl"]),
        text=True,
    ).strip()
    sidecar_doc = json.loads(sidecar_tail)
    if sidecar_doc.get("status") != "UP" or sidecar_doc.get("clusterEnabled") is not True or sidecar_doc.get("sqlQueries") is None:
        raise RuntimeError(f"Telemetry Sidecar JSONL invalid: {sidecar_doc}")

    # 5. Simulate Replica outage -> writes & eventual reads (fail-safe to Primary) both continue working!
    subprocess.run(compose_cmd(project, compose_files, ["stop", "mysql-replica"]), check=True)
    try:
        st_read, _, _ = http_call(gateway_url, "/api/products?page=11&size=5")
        st_write, _, _ = http_call(
            gateway_url,
            f"/api/products/{created['id']}/stock",
            method="PATCH",
            headers=admin_auth,
            body={"stockQuantity": 14},
        )
        if st_read != 200 or st_write != 200:
            raise RuntimeError(f"System failed during Replica outage: read={st_read} write={st_write}")
        degraded_tel = read_internal_telemetry(project, compose_files)
        if degraded_tel.get("x-replica-healthy") != "false":
            raise RuntimeError(f"Expected x-replica-healthy=false during outage, got {degraded_tel}")
    finally:
        # Restart Replica and confirm GTID replication catches up the stock=14 write made during outage!
        subprocess.run(compose_cmd(project, compose_files, ["start", "mysql-replica"]), check=True)

    poll_until(
        "mysql-replica resynchronizes stock=14 after restart",
        lambda: mysql_exec(
            project,
            compose_files,
            "mysql-replica",
            f"SELECT stock_quantity FROM single_store_team.products WHERE sku='{marker_sku}'",
        )
        == "14",
        timeout_sec=45.0,
    )
    poll_until(
        "API ReplicaHealthMonitor recovers x-replica-healthy=true after outage",
        lambda: read_internal_telemetry(project, compose_files).get("x-replica-healthy") == "true",
        timeout_sec=20.0,
    )

    # 6. H02 + H07: Pause ONLY Replica SQL_THREAD (TCP & IO_THREAD stay UP) -> must mark unhealthy + preserve STRONG read-your-writes!
    lag_sku = f"H07-LAG-{uuid.uuid4().hex[:6].upper()}"
    mysql_exec(project, compose_files, "mysql-replica", "STOP REPLICA SQL_THREAD;")
    try:
        poll_until(
            "ReplicaHealthMonitor detects Replica_SQL_Running=No (H02)",
            lambda: read_internal_telemetry(project, compose_files).get("x-replica-healthy") == "false",
            timeout_sec=15.0,
        )
        st_lp, _, lag_prod = http_call(
            gateway_url,
            "/api/products",
            method="POST",
            headers=admin_auth,
            body={"sku": lag_sku, "name": "Strong Admin Catalog Product", "description": "h07", "price": 180000, "stockQuantity": 9},
        )
        if st_lp != 201:
            raise RuntimeError(f"Failed creating product while Replica SQL thread paused: {st_lp}")
        st_ap, _, admin_catalog = http_call(gateway_url, f"/api/admin/products?query={lag_sku}", headers=admin_auth)
        if st_ap != 200 or not any(p["sku"] == lag_sku for p in admin_catalog.get("items", [])):
            raise RuntimeError(f"H07 violation: /api/admin/products missed newly created product {lag_sku} during replica lag: {st_ap} {admin_catalog}")

        lag_buyer_email = f"lag-buyer-{uuid.uuid4().hex[:6]}@example.test"
        st_reg, _, lag_reg = http_call(
            gateway_url,
            "/api/auth/register",
            method="POST",
            body={"fullName": "Lag Buyer", "email": lag_buyer_email, "password": "Customer@2026!"},
        )
        if st_reg != 201:
            raise RuntimeError(f"Customer register failed while Replica SQL thread paused: {st_reg}")
        lag_cust_auth = {"Authorization": f"Bearer {lag_reg['accessToken']}"}
        st_ord, _, lag_ord = http_call(
            gateway_url,
            "/api/orders",
            method="POST",
            headers={**lag_cust_auth, "Idempotency-Key": f"lag-ord-{uuid.uuid4()}"},
            body={
                "recipientName": "Lag Buyer",
                "recipientPhone": "0901234567",
                "shippingAddress": "144 Xuan Thuy",
                "items": [{"productId": lag_prod["id"], "quantity": 1}],
            },
        )
        if st_ord != 201:
            raise RuntimeError(f"Direct order failed while Replica SQL thread paused: {st_ord}")
        st_me, _, lag_me = http_call(gateway_url, "/api/orders/me", headers=lag_cust_auth)
        if st_me != 200 or not any(o["id"] == lag_ord["id"] for o in lag_me.get("items", [])):
            raise RuntimeError(f"H07 violation: /api/orders/me missed newly created order {lag_ord['id']} during replica lag")
    finally:
        mysql_exec(project, compose_files, "mysql-replica", "START REPLICA SQL_THREAD;")

    poll_until(
        f"mysql-replica catches up {lag_sku} and ReplicaHealthMonitor recovers x-replica-healthy=true",
        lambda: (
            mysql_exec(project, compose_files, "mysql-replica", f"SELECT COUNT(*) FROM single_store_team.products WHERE sku='{lag_sku}'") == "1"
            and read_internal_telemetry(project, compose_files).get("x-replica-healthy") == "true"
        ),
        timeout_sec=25.0,
    )

    # 7. Restart mysql-replica and verify SET PERSIST super_read_only=1 + existing data survive restart (F03 & H06)
    subprocess.run(compose_cmd(project, compose_files, ["restart", "mysql-replica"]), check=True)
    poll_until("mysql-replica healthy after restart", replica_schema_ready, timeout_sec=60.0)
    ro_after_restart = mysql_exec(project, compose_files, "mysql-replica", "SELECT CONCAT(@@GLOBAL.read_only, ':', @@GLOBAL.super_read_only)")
    if ro_after_restart != "1:1":
        raise RuntimeError(f"SET PERSIST read_only/super_read_only lost after mysql-replica restart: {ro_after_restart}")
    lag_cnt_after_restart = mysql_exec(project, compose_files, "mysql-replica", f"SELECT COUNT(*) FROM single_store_team.products WHERE sku='{lag_sku}'")
    if lag_cnt_after_restart != "1":
        raise RuntimeError(f"Data lost after mysql-replica restart for {lag_sku}: count={lag_cnt_after_restart}")

    print("PASS MySQL 8.4 Primary-Replica GTID sync, H02 stopped-SQL-thread detection, H07 strong consistency, sidecar, and restart persistence.")


def seed_precluster_and_purge(
    project: str,
    gateway_url: str,
    admin_email: str,
    admin_password: str,
    precluster_sku: str,
) -> None:
    st, _, auth = http_call(
        gateway_url,
        "/api/auth/login",
        method="POST",
        body={"email": admin_email, "password": admin_password},
    )
    if st != 200:
        raise RuntimeError(f"Single-DB login failed: {st}")
    st_p, _, _ = http_call(
        gateway_url,
        "/api/products",
        method="POST",
        headers={"Authorization": f"Bearer {auth['accessToken']}"},
        body={
            "sku": precluster_sku,
            "name": "Existing Primary Pre-Cluster Product",
            "description": "H06",
            "price": 199000,
            "stockQuantity": 25,
        },
    )
    if st_p != 201:
        raise RuntimeError(f"Single-DB product seed failed: {st_p}")
    mysql_exec(project, ["compose.yaml"], "mysql", "FLUSH BINARY LOGS;")
    logs = mysql_exec(project, ["compose.yaml"], "mysql", "SHOW BINARY LOGS;").splitlines()
    latest_bin = logs[-1].split()[0]
    mysql_exec(project, ["compose.yaml"], "mysql", f"PURGE BINARY LOGS TO '{latest_bin}';")
    print(f"PASS Phase 1 seeded {precluster_sku} on Existing Single-DB Primary and purged binary logs up to {latest_bin}.")


MAX_MYSQL_REPLICA_PASSWORD_BYTES = 32


def validate_replication_password_config(env: dict[str, str] | None = None) -> None:
    """Fail fast before cluster verification if MYSQL_REPLICA_PASSWORD exceeds MySQL's 32-byte limit.

    Never truncates and never logs the password value; does not restrict MYSQL_PASSWORD or MYSQL_ROOT_PASSWORD.
    """
    source = dict(os.environ if env is None else env)
    env_file = source.get("COMPOSE_ENV_FILE")
    if env_file and os.path.isfile(env_file):
        with open(env_file, encoding="utf-8") as handle:
            for raw_line in handle:
                line = raw_line.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                key, val = line.split("=", 1)
                source.setdefault(key.strip(), val.strip().strip('"').strip("'"))
    rep_pw = source.get("MYSQL_REPLICA_PASSWORD", "")
    if not rep_pw:
        return
    byte_len = len(rep_pw.encode("utf-8"))
    if byte_len > MAX_MYSQL_REPLICA_PASSWORD_BYTES:
        raise RuntimeError(
            f"MYSQL_REPLICA_PASSWORD exceeds MySQL replication maximum length of "
            f"{MAX_MYSQL_REPLICA_PASSWORD_BYTES} bytes (got {byte_len} bytes); refusing to truncate."
        )


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--mode", choices=("gateway", "cluster", "seed-precluster-and-purge"), required=True)
    parser.add_argument("--gateway-url", default="http://127.0.0.1:8080")
    parser.add_argument("--project-name", default=os.environ.get("COMPOSE_PROJECT_NAME"))
    parser.add_argument("--admin-email", default=os.environ.get("BOOTSTRAP_ADMIN_EMAIL", "admin@singlestore.local"))
    parser.add_argument("--admin-password", default=os.environ.get("BOOTSTRAP_ADMIN_PASSWORD", "Admin@Local2026!"))
    parser.add_argument("--expect-preexisting-sku", default=None, help="Verify pre-cluster SKU survived Existing-Primary -> Cluster upgrade (H06)")
    args = parser.parse_args()

    if args.mode == "seed-precluster-and-purge":
        if not args.project_name or not args.expect_preexisting_sku:
            raise RuntimeError("--project-name and --expect-preexisting-sku are required for --mode seed-precluster-and-purge")
        seed_precluster_and_purge(
            args.project_name,
            args.gateway_url,
            args.admin_email,
            args.admin_password,
            args.expect_preexisting_sku,
        )
    elif args.mode == "gateway":
        verify_gateway_flows(args.gateway_url, args.admin_email, args.admin_password)
        if args.project_name:
            verify_upstream_down_json(args.project_name, ["compose.yaml"], args.gateway_url)
    else:
        validate_replication_password_config()
        files = ["compose.yaml", "compose.cluster.yaml"]
        verify_gateway_flows(args.gateway_url, args.admin_email, args.admin_password)
        verify_cluster_flows(
            args.project_name,
            files,
            args.gateway_url,
            args.admin_email,
            args.admin_password,
            expect_preexisting_sku=args.expect_preexisting_sku,
        )


if __name__ == "__main__":
    main()
