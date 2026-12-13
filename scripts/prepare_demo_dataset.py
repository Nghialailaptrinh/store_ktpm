"""Reproducible, idempotent REST-API Demo Dataset & Live Oversell/Idempotency Verifier (T05).

Operates strictly through public REST APIs (`http://127.0.0.1:<port>` by default) without adding a second
Java seed mechanism or storing real passwords in Git:
  - `seed`: Idempotently seeds 3 demo customers, 25 products across 5 categories (including 3 low-stock
    products `stock=2,3,4` and 1 hot contention product `DEMO-HOT-010` with `stock=10`), and 10 sample
    orders across `PENDING`, `CONFIRMED`, `SHIPPING`, `COMPLETED`, `CANCELLED`.
  - `reset-hot`: Restores `DEMO-HOT-010` back to `stock=10` via Admin inventory adjustment API so
    Demo 1 can be repeated safely while preserving `inventory_movements` conservation.
  - `demo-oversell`: Resets `DEMO-HOT-010` to `stock=10`, launches 40 synchronized concurrent buyers
    each ordering 1 unit (asserts max 10 `201 Created`, 30 `409 Conflict`, 0 system errors, `stock=0`),
    and replays a winning `Idempotency-Key` 5 times concurrently to prove zero duplicate orders.
"""

from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import secrets
import sys
import threading
import urllib.error
import urllib.parse
import urllib.request
import uuid


REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_ENV_FILE = REPO_ROOT / ".env"
DEFAULT_DEMO_CREDS_FILE = REPO_ROOT / ".env.demo.local"
DIRECT_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))

HOT_CONTENTION_SKU = "DEMO-HOT-010"
HOT_CONTENTION_INITIAL_STOCK = 10

# 25 products across 5 categories: 21 regular + 3 low-stock (stock 2, 3, 4) + 1 hot contention (stock 10)
DEMO_PRODUCTS: tuple[dict, ...] = (
    # Category 1: Bàn phím (5)
    {"sku": "DEMO-KB-101", "name": "Bàn phím cơ Keychron Q1 Pro", "description": "[Danh mục: Bàn phím] Khung nhôm CNC không dây QMK/VIA", "price": 4290000, "stockQuantity": 28},
    {"sku": "DEMO-KB-102", "name": "Bàn phím cơ Leopold FC900RBT", "description": "[Danh mục: Bàn phím] Fullsize PBT Double-Shot chống ồn", "price": 3390000, "stockQuantity": 22},
    {"sku": "DEMO-KB-103", "name": "Bàn phím cơ NuPhy Halo75 V2", "description": "[Danh mục: Bàn phím] Gasket mount 3 chế độ kết nối", "price": 2990000, "stockQuantity": 30},
    {"sku": "DEMO-KB-104", "name": "Bàn phím cơ Akko MOD007B HE", "description": "[Danh mục: Bàn phím] Switch từ tính Rapid Trigger", "price": 3590000, "stockQuantity": 18},
    {"sku": "DEMO-LOW-01", "name": "Bàn phím cơ Filco Convertible 3 (Sắp hết)", "description": "[Danh mục: Bàn phím] Sản phẩm tồn kho thấp cho Demo Admin BFF", "price": 3790000, "stockQuantity": 2},
    # Category 2: Chuột (5)
    {"sku": "DEMO-MS-201", "name": "Chuột không dây Logitech MX Master 3S", "description": "[Danh mục: Chuột] Cuộn từ tính MagSpeed yên tĩnh", "price": 2490000, "stockQuantity": 35},
    {"sku": "DEMO-MS-202", "name": "Chuột gaming Logitech G Pro X Superlight 2", "description": "[Danh mục: Chuột] Siêu nhẹ 60g cảm biến HERO 2", "price": 3590000, "stockQuantity": 25},
    {"sku": "DEMO-MS-203", "name": "Chuột không dây Razer DeathAdder V3 Pro", "description": "[Danh mục: Chuột] Công thái học esports 63g", "price": 3490000, "stockQuantity": 20},
    {"sku": "DEMO-MS-204", "name": "Chuột công thái học Logitech Lift", "description": "[Danh mục: Chuột] Thiết kế dọc 57 độ bảo vệ cổ tay", "price": 1590000, "stockQuantity": 32},
    {"sku": "DEMO-LOW-02", "name": "Chuột Pulsar X2H Mini Limited (Sắp hết)", "description": "[Danh mục: Chuột] Sản phẩm tồn kho thấp cho Demo Admin BFF", "price": 2390000, "stockQuantity": 3},
    # Category 3: Màn hình (5)
    {"sku": "DEMO-MN-301", "name": "Màn hình Dell UltraSharp U2723QE 27\" 4K", "description": "[Danh mục: Màn hình] IPS Black chuẩn màu đồ họa USB-C 90W", "price": 13890000, "stockQuantity": 16},
    {"sku": "DEMO-MN-302", "name": "Màn hình LG UltraGear 27GR83Q 27\" 2K 240Hz", "description": "[Danh mục: Màn hình] IPS 240Hz 1ms chuẩn HDMI 2.1", "price": 9490000, "stockQuantity": 18},
    {"sku": "DEMO-MN-303", "name": "Màn hình Asus ProArt PA278CV 27\" 2K", "description": "[Danh mục: Màn hình] Cân màu Delta E < 2 Calman Verified", "price": 7890000, "stockQuantity": 20},
    {"sku": "DEMO-MN-304", "name": "Màn hình BenQ Coding RD240Q 24\" 16:10", "description": "[Danh mục: Màn hình] Tỷ lệ 16:10 chuyên lập trình chống phản chiếu", "price": 8290000, "stockQuantity": 15},
    {"sku": "DEMO-LOW-03", "name": "Màn hình LG DualUp 28MQ780 Ergo (Sắp hết)", "description": "[Danh mục: Màn hình] Sản phẩm tồn kho thấp cho Demo Admin BFF", "price": 13990000, "stockQuantity": 4},
    # Category 4: Âm thanh (5)
    {"sku": "DEMO-AU-401", "name": "Tai nghe Sony WH-1000XM5 ANC", "description": "[Danh mục: Âm thanh] Chống ồn chủ động 8 micro pin 30 giờ", "price": 6990000, "stockQuantity": 24},
    {"sku": "DEMO-AU-402", "name": "Tai nghe HyperX Cloud III Wireless", "description": "[Danh mục: Âm thanh] Âm thanh DTS Headphone:X pin 120 giờ", "price": 3290000, "stockQuantity": 30},
    {"sku": "DEMO-AU-403", "name": "Loa kiểm âm Edifier MR4 Studio", "description": "[Danh mục: Âm thanh] Loa 2.0 công suất 42W đáp tuyến phẳng", "price": 1890000, "stockQuantity": 26},
    {"sku": "DEMO-AU-404", "name": "Micro thu âm Elgato Wave:3 USB-C", "description": "[Danh mục: Âm thanh] Tích hợp DSP chống vỡ tiếng Clipguard", "price": 3690000, "stockQuantity": 18},
    {"sku": "DEMO-AU-405", "name": "Loa hội nghị Jabra Speak2 55", "description": "[Danh mục: Âm thanh] Thu âm đa hướng 360 độ họp trực tuyến", "price": 3590000, "stockQuantity": 20},
    # Category 5: Phụ kiện & Flash-Sale Contention Target (5)
    {"sku": "DEMO-AC-501", "name": "Docking Station Anker 575 USB-C 13-in-1", "description": "[Danh mục: Phụ kiện] Cấp nguồn 85W mở rộng đa màn hình", "price": 4290000, "stockQuantity": 22},
    {"sku": "DEMO-AC-502", "name": "Đèn treo màn hình BenQ ScreenBar Halo", "description": "[Danh mục: Phụ kiện] Chiếu sáng bất đối xứng điều khiển không dây", "price": 3990000, "stockQuantity": 25},
    {"sku": "DEMO-AC-503", "name": "Arm màn hình HumanMotion T9 Pro II", "description": "[Danh mục: Phụ kiện] Lò xo trợ lực chịu tải màn hình tới 18kg", "price": 1690000, "stockQuantity": 35},
    {"sku": "DEMO-AC-504", "name": "Ổ cứng di động SSD Samsung T7 Shield 1TB", "description": "[Danh mục: Phụ kiện] USB 3.2 Gen2 1050MB/s chống sốc IP65", "price": 2690000, "stockQuantity": 28},
    {
        "sku": HOT_CONTENTION_SKU,
        "name": "Flash Sale Keychron Custom Edition (Tồn kho 10)",
        "description": "[Danh mục: Phụ kiện] Sản phẩm cố định tồn kho = 10 phục vụ Demo 1 chống Oversell & Idempotency",
        "price": 1990000,
        "stockQuantity": HOT_CONTENTION_INITIAL_STOCK,
    },
)

DEMO_CUSTOMER_SPECS: tuple[tuple[str, str], ...] = (
    ("demo.customer1@store.local", "Khách hàng Demo 01"),
    ("demo.customer2@store.local", "Khách hàng Demo 02"),
    ("demo.customer3@store.local", "Khách hàng Demo 03"),
)

# 10 sample orders with explicit state transition chains
SAMPLE_ORDER_CHAINS: tuple[tuple[str, ...], ...] = (
    (),                                        # 1: PENDING
    (),                                        # 2: PENDING
    ("CONFIRMED",),                            # 3: CONFIRMED
    ("CONFIRMED",),                            # 4: CONFIRMED
    ("CONFIRMED", "SHIPPING"),                 # 5: SHIPPING
    ("CONFIRMED", "SHIPPING"),                 # 6: SHIPPING
    ("CONFIRMED", "SHIPPING", "COMPLETED"),    # 7: COMPLETED
    ("CONFIRMED", "SHIPPING", "COMPLETED"),    # 8: COMPLETED
    ("CONFIRMED", "SHIPPING", "COMPLETED"),    # 9: COMPLETED
    ("CANCELLED",),                            # 10: CANCELLED
)


def is_loopback_url(url: str) -> bool:
    parsed = urllib.parse.urlparse(url)
    host = (parsed.hostname or "").lower()
    return host in {"127.0.0.1", "localhost", "::1"}


def ensure_safe_demo_target(base_url: str, confirm_demo: bool) -> str:
    cleaned = base_url.rstrip("/")
    if not is_loopback_url(cleaned) and not confirm_demo:
        raise ValueError(
            f"Refusing to mutate non-loopback target '{cleaned}' without explicit --confirm-demo flag."
        )
    return cleaned


def parse_kv_file(path: Path) -> dict[str, str]:
    if not path.is_file():
        return {}
    values: dict[str, str] = {}
    for raw in path.read_text(encoding="utf-8").splitlines():
        stripped = raw.strip()
        if not stripped or stripped.startswith("#") or "=" not in stripped:
            continue
        k, _, v = stripped.partition("=")
        values[k.strip()] = v.strip()
    return values


def resolve_admin_credentials(env_file: Path) -> tuple[str, str]:
    file_vars = parse_kv_file(env_file)
    email = (
        os.environ.get("DEMO_ADMIN_EMAIL")
        or os.environ.get("BOOTSTRAP_ADMIN_EMAIL")
        or file_vars.get("BOOTSTRAP_ADMIN_EMAIL")
        or "admin@example.com"
    ).strip()
    password = (
        os.environ.get("DEMO_ADMIN_PASSWORD")
        or os.environ.get("BOOTSTRAP_ADMIN_PASSWORD")
        or file_vars.get("BOOTSTRAP_ADMIN_PASSWORD")
        or "Admin@123"
    ).strip()
    return email, password


def resolve_or_persist_demo_customer_password(creds_file: Path) -> str:
    env_pw = os.environ.get("DEMO_CUSTOMER_PASSWORD", "").strip()
    if env_pw:
        return env_pw
    existing = parse_kv_file(creds_file)
    if existing.get("DEMO_CUSTOMER_PASSWORD"):
        return existing["DEMO_CUSTOMER_PASSWORD"]
    generated = "DemoCust@9" + secrets.token_hex(8)
    lines = [
        "# Auto-generated local disposable demo customer credentials (gitignored via .env.*).",
        f"DEMO_CUSTOMER_PASSWORD={generated}",
        *(f"DEMO_CUSTOMER_{i}_EMAIL={email}" for i, (email, _) in enumerate(DEMO_CUSTOMER_SPECS, start=1)),
    ]
    creds_file.write_text("\n".join(lines) + "\n", encoding="utf-8")
    if os.name != "nt":
        try:
            creds_file.chmod(0o600)
        except OSError:
            pass
    return generated


def http_json(
    method: str,
    url: str,
    payload: dict | None = None,
    token: str | None = None,
    extra_headers: dict[str, str] | None = None,
    timeout: float = 15.0,
) -> tuple[int, dict | list | str]:
    headers = {"Accept": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if extra_headers:
        headers.update(extra_headers)
    data = None
    if payload is not None:
        data = json.dumps(payload).encode("utf-8")
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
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


def login(base_url: str, email: str, password: str) -> str:
    status, body = http_json("POST", f"{base_url}/api/auth/login", {"email": email, "password": password})
    if status != 200 or not isinstance(body, dict) or "accessToken" not in body:
        raise RuntimeError(f"Login failed for {email} (HTTP {status}): {body}")
    return str(body["accessToken"])


def ensure_customer_token(base_url: str, email: str, full_name: str, password: str) -> str:
    st_login, body_login = http_json("POST", f"{base_url}/api/auth/login", {"email": email, "password": password})
    if st_login == 200 and isinstance(body_login, dict) and "accessToken" in body_login:
        return str(body_login["accessToken"])
    st_reg, body_reg = http_json(
        "POST",
        f"{base_url}/api/auth/register",
        {"fullName": full_name, "email": email, "password": password},
    )
    if st_reg not in (200, 201, 409):
        raise RuntimeError(f"Failed to register demo customer {email} (HTTP {st_reg}): {body_reg}")
    return login(base_url, email, password)


def fetch_existing_products_by_sku(base_url: str, admin_token: str) -> dict[str, dict]:
    by_sku: dict[str, dict] = {}
    page = 0
    while page < 25:
        st, body = http_json("GET", f"{base_url}/api/admin/products?page={page}&size=100", token=admin_token)
        if st != 200 or not isinstance(body, dict):
            raise RuntimeError(f"Failed to list admin products (HTTP {st}): {body}")
        items = body.get("items") or []
        for item in items:
            if isinstance(item, dict) and item.get("sku"):
                by_sku[str(item["sku"])] = item
        if page + 1 >= int(body.get("totalPages") or 1):
            break
        page += 1
    return by_sku


def adjust_stock_to_target(base_url: str, admin_token: str, product: dict, target_stock: int, note: str) -> dict:
    current = int(product["stockQuantity"])
    delta = target_stock - current
    if delta == 0:
        return product
    pid = int(product["id"])
    st, body = http_json(
        "POST",
        f"{base_url}/api/admin/products/{pid}/inventory/adjustments",
        {"quantityChange": delta, "note": note},
        token=admin_token,
    )
    if st not in (200, 201):
        raise RuntimeError(f"Stock adjustment failed for SKU {product['sku']} (HTTP {st}): {body}")
    st_p, refreshed = http_json("GET", f"{base_url}/api/products/{pid}", token=admin_token)
    return refreshed if (st_p == 200 and isinstance(refreshed, dict)) else {**product, "stockQuantity": target_stock}


def cmd_seed(base_url: str, env_file: Path, creds_file: Path, reset_hot: bool) -> int:
    admin_email, admin_pw = resolve_admin_credentials(env_file)
    admin_token = login(base_url, admin_email, admin_pw)
    cust_pw = resolve_or_persist_demo_customer_password(creds_file)

    customer_tokens: list[str] = []
    for email, full_name in DEMO_CUSTOMER_SPECS:
        customer_tokens.append(ensure_customer_token(base_url, email, full_name, cust_pw))

    existing_by_sku = fetch_existing_products_by_sku(base_url, admin_token)
    created_products = 0
    seeded_products: dict[str, dict] = {}
    for spec in DEMO_PRODUCTS:
        sku = spec["sku"]
        if sku in existing_by_sku:
            prod = existing_by_sku[sku]
            if sku == HOT_CONTENTION_SKU and reset_hot:
                prod = adjust_stock_to_target(
                    base_url, admin_token, prod, HOT_CONTENTION_INITIAL_STOCK, "Demo seed hot-product reset"
                )
            seeded_products[sku] = prod
        else:
            st, created = http_json("POST", f"{base_url}/api/products", spec, token=admin_token)
            if st != 201 or not isinstance(created, dict):
                raise RuntimeError(f"Failed creating product {sku} (HTTP {st}): {created}")
            seeded_products[sku] = created
            created_products += 1

    # Seed up to 10 sample orders using abundant non-hot, non-low-stock products
    regular_skus = [
        p["sku"] for p in DEMO_PRODUCTS
        if not p["sku"].startswith("DEMO-LOW-") and p["sku"] != HOT_CONTENTION_SKU
    ]
    _, before_orders_page = http_json("GET", f"{base_url}/api/admin/orders?page=0&size=1", token=admin_token)
    orders_before = int(before_orders_page.get("totalElements") or 0) if isinstance(before_orders_page, dict) else 0
    for idx, transitions in enumerate(SAMPLE_ORDER_CHAINS, start=1):
        cust_tok = customer_tokens[(idx - 1) % len(customer_tokens)]
        prod_a = seeded_products[regular_skus[(idx * 2 - 2) % len(regular_skus)]]
        prod_b = seeded_products[regular_skus[(idx * 2 - 1) % len(regular_skus)]]
        idem_key = f"demo-sample-order-v1-{idx:02d}"
        st_ord, ord_body = http_json(
            "POST",
            f"{base_url}/api/orders",
            {
                "recipientName": f"Khách Demo Đơn Mẫu #{idx:02d}",
                "recipientPhone": f"09010000{idx:02d}",
                "shippingAddress": f"Số {idx * 10} Đường Cầu Giấy, Hà Nội",
                "items": [
                    {"productId": int(prod_a["id"]), "quantity": 1},
                    {"productId": int(prod_b["id"]), "quantity": 1},
                ],
            },
            token=cust_tok,
            extra_headers={"Idempotency-Key": idem_key},
        )
        if st_ord not in (200, 201) or not isinstance(ord_body, dict):
            raise RuntimeError(f"Failed seeding sample order #{idx} (HTTP {st_ord}): {ord_body}")
        current_status = str(ord_body.get("status") or "PENDING")
        order_id = int(ord_body["id"])
        if current_status == "PENDING":
            for next_status in transitions:
                st_patch, patch_body = http_json(
                    "PATCH",
                    f"{base_url}/api/admin/orders/{order_id}/status",
                    {"status": next_status},
                    token=admin_token,
                )
                if st_patch != 200:
                    raise RuntimeError(f"Failed advancing order #{order_id} -> {next_status}: {patch_body}")
    _, after_orders_page = http_json("GET", f"{base_url}/api/admin/orders?page=0&size=1", token=admin_token)
    orders_after = int(after_orders_page.get("totalElements") or 0) if isinstance(after_orders_page, dict) else orders_before
    created_orders = max(0, orders_after - orders_before)

    hot = seeded_products[HOT_CONTENTION_SKU]
    try:
        creds_display = str(creds_file.resolve().relative_to(REPO_ROOT.resolve()))
    except ValueError:
        creds_display = str(creds_file)
    print(
        json.dumps(
            {
                "status": "DEMO_DATASET_READY",
                "gateway_url": base_url,
                "admin_email": admin_email,
                "demo_customers": [email for email, _ in DEMO_CUSTOMER_SPECS],
                "demo_customer_credentials_file": creds_display,
                "total_demo_products": len(seeded_products),
                "newly_created_products": created_products,
                "low_stock_skus": ["DEMO-LOW-01", "DEMO-LOW-02", "DEMO-LOW-03"],
                "hot_contention_product": {
                    "id": hot["id"],
                    "sku": HOT_CONTENTION_SKU,
                    "stockQuantity": hot["stockQuantity"],
                },
                "sample_orders_ensured": len(SAMPLE_ORDER_CHAINS),
                "newly_created_orders": created_orders,
                "sample_csv_files": [
                    "scripts/demo/sample_products_import_60.csv",
                    "scripts/demo/sample_products_import_partial_10.csv",
                ],
            },
            indent=2,
            ensure_ascii=False,
        )
    )
    return 0


def cmd_reset_hot(base_url: str, env_file: Path, target_stock: int) -> int:
    admin_email, admin_pw = resolve_admin_credentials(env_file)
    admin_token = login(base_url, admin_email, admin_pw)
    by_sku = fetch_existing_products_by_sku(base_url, admin_token)
    if HOT_CONTENTION_SKU not in by_sku:
        raise RuntimeError(f"{HOT_CONTENTION_SKU} not found; run 'python scripts/prepare_demo_dataset.py seed' first.")
    updated = adjust_stock_to_target(
        base_url, admin_token, by_sku[HOT_CONTENTION_SKU], target_stock, "Demo 1 hot-stock reset"
    )
    print(
        json.dumps(
            {
                "status": "HOT_PRODUCT_RESET",
                "id": updated["id"],
                "sku": HOT_CONTENTION_SKU,
                "stockQuantity": updated["stockQuantity"],
            },
            indent=2,
            ensure_ascii=False,
        )
    )
    return 0


def cmd_demo_oversell(base_url: str, env_file: Path, creds_file: Path, buyers: int, initial_stock: int) -> int:
    admin_email, admin_pw = resolve_admin_credentials(env_file)
    admin_token = login(base_url, admin_email, admin_pw)
    by_sku = fetch_existing_products_by_sku(base_url, admin_token)
    if HOT_CONTENTION_SKU not in by_sku:
        cmd_seed(base_url, env_file, creds_file, reset_hot=True)
        by_sku = fetch_existing_products_by_sku(base_url, admin_token)

    hot = adjust_stock_to_target(
        base_url, admin_token, by_sku[HOT_CONTENTION_SKU], initial_stock, "Demo 1 pre-contention reset"
    )
    hot_id = int(hot["id"])

    # Prepare `buyers` distinct authenticated buyer sessions
    run_tag = uuid.uuid4().hex[:8]
    buyer_pw = resolve_or_persist_demo_customer_password(creds_file)
    buyer_tokens: list[str] = []
    for idx in range(1, buyers + 1):
        email = f"demo.flash.{run_tag}.{idx:02d}@store.local"
        buyer_tokens.append(ensure_customer_token(base_url, email, f"Flash Buyer {idx:02d}", buyer_pw))

    barrier = threading.Barrier(buyers, timeout=30)

    def attempt_purchase(b_idx: int) -> tuple[int, str, dict | list | str]:
        tok = buyer_tokens[b_idx]
        idem_key = f"demo1-flash-{run_tag}-{b_idx:02d}"
        payload = {
            "recipientName": f"Flash Buyer #{b_idx + 1:02d}",
            "recipientPhone": "0909123456",
            "shippingAddress": "144 Xuân Thủy, Cầu Giấy, Hà Nội",
            "items": [{"productId": hot_id, "quantity": 1}],
        }
        barrier.wait()
        st, body = http_json(
            "POST",
            f"{base_url}/api/orders",
            payload,
            token=tok,
            extra_headers={"Idempotency-Key": idem_key},
            timeout=20.0,
        )
        return st, idem_key, body

    with ThreadPoolExecutor(max_workers=buyers) as pool:
        outcomes = list(pool.map(attempt_purchase, range(buyers)))

    winners = [(idx, key, body) for idx, (st, key, body) in enumerate(outcomes) if st == 201 and isinstance(body, dict)]
    conflicts = [st for st, _, _ in outcomes if st == 409]
    unexpected = [(st, body) for st, _, body in outcomes if st not in (201, 409)]

    _, prod_after = http_json("GET", f"{base_url}/api/products/{hot_id}")
    final_stock = int(prod_after["stockQuantity"]) if isinstance(prod_after, dict) else -1
    distinct_order_codes = {str(w[2]["orderCode"]) for w in winners}

    # Replay the first winner's exact Idempotency-Key 5 times concurrently
    replay_verified = False
    replay_order_code = None
    if winners:
        win_idx, win_key, win_body = winners[0]
        replay_order_code = str(win_body["orderCode"])
        win_tok = buyer_tokens[win_idx]
        win_payload = {
            "recipientName": f"Flash Buyer #{win_idx + 1:02d}",
            "recipientPhone": "0909123456",
            "shippingAddress": "144 Xuân Thủy, Cầu Giấy, Hà Nội",
            "items": [{"productId": hot_id, "quantity": 1}],
        }
        with ThreadPoolExecutor(max_workers=5) as rpool:
            replays = list(
                rpool.map(
                    lambda _: http_json(
                        "POST",
                        f"{base_url}/api/orders",
                        win_payload,
                        token=win_tok,
                        extra_headers={"Idempotency-Key": win_key},
                    ),
                    range(5),
                )
            )
        replay_codes = {str(b.get("orderCode")) for st, b in replays if st in (200, 201) and isinstance(b, dict)}
        replay_verified = len(replays) == 5 and replay_codes == {replay_order_code}

    passed = (
        len(winners) == initial_stock
        and len(conflicts) == buyers - initial_stock
        and len(unexpected) == 0
        and len(distinct_order_codes) == initial_stock
        and final_stock == 0
        and replay_verified
    )

    summary = {
        "demo": "DEMO_1_OVERSELL_AND_IDEMPOTENCY",
        "passed": passed,
        "product_sku": HOT_CONTENTION_SKU,
        "initial_stock": initial_stock,
        "concurrent_buyers": buyers,
        "orders_succeeded_201": len(winners),
        "distinct_order_codes": len(distinct_order_codes),
        "out_of_stock_rejected_409": len(conflicts),
        "unexpected_errors": len(unexpected),
        "final_stock_quantity": final_stock,
        "idempotency_replay_5x_same_order_code": replay_verified,
        "sample_replayed_order_code": replay_order_code,
    }
    print(json.dumps(summary, indent=2, ensure_ascii=False))
    return 0 if passed else 2


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Prepare Store KTPM demo dataset and run live Demo 1 verification.")
    parser.add_argument(
        "command",
        choices=("seed", "reset-hot", "demo-oversell"),
        nargs="?",
        default="seed",
        help="Action to execute against the running Store KTPM stack",
    )
    parser.add_argument("--gateway-url", default="http://127.0.0.1:8080", help="Base URL of Gateway or local API")
    parser.add_argument("--env-file", type=Path, default=DEFAULT_ENV_FILE, help="Path to .env containing admin credentials")
    parser.add_argument(
        "--demo-creds-file",
        type=Path,
        default=DEFAULT_DEMO_CREDS_FILE,
        help="Gitignored file to store generated demo customer credentials",
    )
    parser.add_argument("--buyers", type=int, default=40, help="Concurrent buyers for demo-oversell (default: 40)")
    parser.add_argument("--hot-stock", type=int, default=HOT_CONTENTION_INITIAL_STOCK, help="Target hot stock (default: 10)")
    parser.add_argument("--no-reset-hot", action="store_true", help="Do not reset hot-product stock during seed")
    parser.add_argument("--confirm-demo", action="store_true", help="Allow targeting a non-loopback demo host")
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_arg_parser().parse_args(argv)
    base_url = ensure_safe_demo_target(args.gateway_url, args.confirm_demo)
    if args.command == "seed":
        return cmd_seed(base_url, args.env_file, args.demo_creds_file, reset_hot=not args.no_reset_hot)
    if args.command == "reset-hot":
        return cmd_reset_hot(base_url, args.env_file, args.hot_stock)
    return cmd_demo_oversell(base_url, args.env_file, args.demo_creds_file, args.buyers, args.hot_stock)


if __name__ == "__main__":
    raise SystemExit(main())
