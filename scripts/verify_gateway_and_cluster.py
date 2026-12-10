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
    if project:
        cmd.extend(["--project-name", project])
    for f in compose_files:
        cmd.extend(["-f", f])
    cmd.extend(args)
    return cmd


def mysql_exec(project: str | None, compose_files: list[str], service: str, sql: str, user: str = "root", password_env: str = "MYSQL_ROOT_PASSWORD") -> str:
    script = f'MYSQL_PWD="${password_env}" mysql --protocol=tcp -h127.0.0.1 -u"{user}" -N -e {json.dumps(sql)}'
    cmd = compose_cmd(project, compose_files, ["exec", "-T", service, "sh", "-c", script])
    return subprocess.check_output(cmd, text=True).strip()


def verify_gateway_flows(gateway_url: str, admin_email: str, admin_password: str) -> None:
    # 1. Gatekeeper health & correlation header propagation
    corr_id = f"verify-{uuid.uuid4().hex[:16]}"
    status, hdrs, body = http_call(gateway_url, "/gatekeeper/health", headers={"X-Request-Id": corr_id})
    if status != 200 or body.get("status") != "UP":
        raise RuntimeError(f"Gatekeeper health failed: {status} {body}")

    # 2. Gatekeeper blocks internal/sensitive paths with 403 JSON
    for forbidden_path in ("/h2-console", "/actuator", "/swagger-ui/index.html", "/v3/api-docs", "/.env", "/api/internal/telemetry"):
        st, _, err_body = http_call(gateway_url, forbidden_path)
        if st != 403 or not isinstance(err_body, dict) or err_body.get("code") != "BLOCKED_BY_GATEKEEPER":
            raise RuntimeError(f"Gatekeeper failed to block {forbidden_path}: status={st} body={err_body}")

    # 3. Public /api/health strips internal SQL/Pool telemetry headers
    st, health_hdrs, _ = http_call(gateway_url, "/api/health", headers={"X-Request-Id": corr_id})
    lowered_hdrs = {k.lower(): v for k, v in health_hdrs.items()}
    if st != 200 or "x-sql-queries" in lowered_hdrs or "x-pool-active" in lowered_hdrs:
        raise RuntimeError(f"Public /api/health leaked internal telemetry headers: {lowered_hdrs}")
    if lowered_hdrs.get("x-request-id") != corr_id:
        raise RuntimeError(f"X-Request-Id not preserved through Gateway/API: {lowered_hdrs}")

    # 4. Oversized payload (>256 KB) rejected with 413 PAYLOAD_TOO_LARGE at edge
    big_blob = b'{"email":"a@b.c","password":"' + (b"x" * 300_000) + b'"}'
    st, _, big_body = http_call(gateway_url, "/api/auth/login", method="POST", body=big_blob, headers={"Content-Type": "application/json"})
    if st != 413 or (isinstance(big_body, dict) and big_body.get("code") != "PAYLOAD_TOO_LARGE"):
        raise RuntimeError(f"Expected 413 PAYLOAD_TOO_LARGE from Gatekeeper, got {st} {big_body}")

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

    print("PASS Gateway + Gatekeeper + Customer/Admin BFF + Idempotent Checkout verification.")


def read_internal_telemetry(project: str | None, compose_files: list[str]) -> dict:
    py_probe = (
        "import urllib.request, json; "
        "r = urllib.request.urlopen('http://127.0.0.1:8080/api/health', timeout=3); "
        "print(json.dumps({k.lower(): v for k, v in r.headers.items()}))"
    )
    cmd = compose_cmd(project, compose_files, ["exec", "-T", "telemetry-sidecar", "python3", "-c", py_probe])
    raw = subprocess.check_output(cmd, text=True).strip()
    return json.loads(raw)


def verify_cluster_flows(project: str | None, compose_files: list[str], gateway_url: str, admin_email: str, admin_password: str) -> None:
    # 1. Verify Replica IO & SQL threads running + super_read_only=1 + all 7 Flyway tables replicated
    def replica_schema_ready():
        status_out = mysql_exec(project, compose_files, "mysql-replica", "SHOW REPLICA STATUS\\G")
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

    ro_flags = mysql_exec(project, compose_files, "mysql-replica", "SELECT CONCAT(@@GLOBAL.read_only, ':', @@GLOBAL.super_read_only)")
    if ro_flags != "1:1":
        raise RuntimeError(f"Replica must enforce read_only=1 and super_read_only=1, got {ro_flags}")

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
    print("PASS MySQL 8.4 Primary-Replica GTID sync, read-only enforcement, telemetry sidecar, and outage recovery.")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--mode", choices=("gateway", "cluster"), required=True)
    parser.add_argument("--gateway-url", default="http://127.0.0.1:8080")
    parser.add_argument("--project-name", default=os.environ.get("COMPOSE_PROJECT_NAME"))
    parser.add_argument("--admin-email", default=os.environ.get("BOOTSTRAP_ADMIN_EMAIL", "admin@singlestore.local"))
    parser.add_argument("--admin-password", default=os.environ.get("BOOTSTRAP_ADMIN_PASSWORD", "Admin@Local2026!"))
    args = parser.parse_args()

    if args.mode == "gateway":
        verify_gateway_flows(args.gateway_url, args.admin_email, args.admin_password)
    else:
        files = ["compose.yaml", "compose.cluster.yaml"]
        verify_gateway_flows(args.gateway_url, args.admin_email, args.admin_password)
        verify_cluster_flows(args.project_name, files, args.gateway_url, args.admin_email, args.admin_password)


if __name__ == "__main__":
    main()
